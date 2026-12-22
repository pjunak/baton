package eu.junak.baton.ui.console

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import eu.junak.baton.core.model.Action
import eu.junak.baton.core.model.LoopMode
import eu.junak.baton.core.model.PlayerState
import eu.junak.baton.core.model.ShuffleMode
import eu.junak.baton.core.model.Track
import eu.junak.baton.core.network.MediaUrls
import eu.junak.baton.core.network.api.LibraryApi
import eu.junak.baton.core.sync.ConnectionStatus
import eu.junak.baton.core.sync.SyncClient
import eu.junak.baton.settings.AppPreferences
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject
import kotlin.time.TimeSource

/**
 * The console: reconciles to the server's live [eu.junak.baton.core.model.PlayerState]
 * via [SyncClient], resolves track metadata for the now-playing card and the queue,
 * and sends transport/volume/seek/shuffle/loop actions back. The server is the sole
 * writer of state; everything here is either a projection of it or a command to it.
 *
 * Playback position is *dead-reckoned*: the server only reports `positionMs` at
 * discrete moments (seek, track change, pause), so we snap our clock to each report
 * and tick it forward locally while playing — the seek bar then moves smoothly
 * without flooding the socket with position queries.
 */
@HiltViewModel
@OptIn(ExperimentalCoroutinesApi::class)
class ConsoleViewModel @Inject constructor(
    private val syncClient: SyncClient,
    private val libraryApi: LibraryApi,
    private val mediaUrls: MediaUrls,
    private val appPreferences: AppPreferences,
) : ViewModel() {

    /** One queue slot: the server's track id plus its resolved metadata (null if unknown/deleted). */
    data class QueueEntry(val trackId: Int, val track: Track?)

    data class UiState(
        val status: ConnectionStatus = ConnectionStatus.DISCONNECTED,
        /** Why the last connection attempt failed — banner detail while disconnected. */
        val failureDetail: String? = null,
        val connected: Boolean = false,
        val keepConsoleAwake: Boolean = false,
        val nowPlaying: Track? = null,
        val coverUrl: String? = null,
        val positionMs: Int = 0,
        val durationMs: Int = 0,
        val loop: LoopMode = LoopMode.OFF,
        val shuffle: ShuffleMode = ShuffleMode.OFF,
        val queue: List<QueueEntry> = emptyList(),
        val queueLoadFailed: Boolean = false,
    )

    private val trackCache = mutableMapOf<Int, Track>()
    private val nowPlaying = MutableStateFlow<Track?>(null)
    /** Metadata-only subscription for the dock; it must not start the Console position ticker. */
    val currentTrack: StateFlow<Track?> = nowPlaying.asStateFlow()
    private data class QueueDetails(val rows: List<QueueEntry>, val failed: Boolean = false)
    private val queueEntries = MutableStateFlow(QueueDetails(emptyList()))
    private val queueRetry = MutableStateFlow(0)

    fun retryQueue() {
        queueRetry.value++
    }

    /** Dead-reckoned position: snapped to the server on each report, ticked locally between. */
    private val position = MutableStateFlow(0)

    private data class PositionClock(
        val baseMs: Int,
        val playing: Boolean,
        val durationMs: Int,
    )

    /**
     * The clock exists only while [uiState] has a lifecycle-active collector. Paused playback is
     * a single value rather than a sleeping loop, and monotonic elapsed time keeps the display
     * accurate if Android delays a tick. `stateIn(WhileSubscribed)` below tears the flow down when
     * the Console leaves composition or the activity stops.
     */
    private val displayedPosition: Flow<Int> =
        combine(
            position,
            syncClient.state.map(::activePlaying).distinctUntilChanged(),
            nowPlaying,
        ) { baseMs, playing, track ->
            PositionClock(
                baseMs = baseMs,
                playing = playing,
                durationMs = ((track?.lengthS ?: 0.0) * 1000).toInt(),
            )
        }
            .distinctUntilChanged()
            .flatMapLatest { clock ->
                if (!clock.playing || clock.durationMs <= 0) {
                    flowOf(
                        if (clock.durationMs > 0) clock.baseMs.coerceAtMost(clock.durationMs)
                        else clock.baseMs.coerceAtLeast(0),
                    )
                } else {
                    flow {
                        val startedAt = TimeSource.Monotonic.markNow()
                        emit(clock.baseMs.coerceAtMost(clock.durationMs))
                        while (currentCoroutineContext().isActive) {
                            delay(TICK_MS)
                            val elapsedMs = startedAt.elapsedNow().inWholeMilliseconds
                            emit((clock.baseMs + elapsedMs).coerceAtMost(clock.durationMs.toLong()).toInt())
                        }
                    }
                }
            }

    val uiState: StateFlow<UiState> =
        combine(
            syncClient.status,
            syncClient.state,
            nowPlaying,
            queueEntries,
            displayedPosition,
        ) { status, state, track, queue, posMs ->
            UiState(
                status = status,
                connected = status == ConnectionStatus.CONNECTED,
                nowPlaying = track,
                coverUrl = track?.id?.let(mediaUrls::cover),
                positionMs = posMs,
                durationMs = ((track?.lengthS ?: 0.0) * 1000).toInt(),
                loop = state?.ambient?.loop ?: LoopMode.OFF,
                shuffle = state?.ambient?.shuffle ?: ShuffleMode.OFF,
                queue = queue.rows,
                queueLoadFailed = queue.failed,
            )
        }
            .combine(appPreferences.keepConsoleAwake) { ui, keepAwake ->
                ui.copy(keepConsoleAwake = keepAwake)
            }
            .combine(syncClient.lastFailure) { ui, failure -> ui.copy(failureDetail = failure) }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), UiState())

    init {
        observeCurrentTrack()
        observeQueue()
        observeServerPosition()
    }

    /** The lane actually on the outputs: an interrupt overrides ambient while it's active,
     *  so the now-playing card, seek bar and clock must follow it — not just ambient. */
    private fun activeTrackId(state: PlayerState?): Int? =
        state?.interrupt?.currentTrackId ?: state?.ambient?.currentTrackId

    private fun activePosition(state: PlayerState?): Int =
        state?.interrupt?.positionMs ?: state?.ambient?.positionMs ?: 0

    private fun activePlaying(state: PlayerState?): Boolean =
        state?.interrupt != null || state?.isPlaying == true

    private fun observeCurrentTrack() {
        viewModelScope.launch {
            syncClient.state
                .map { activeTrackId(it) }
                .distinctUntilChanged()
                .collectLatest { trackId ->
                    nowPlaying.value = trackCache[trackId]
                    nowPlaying.value = trackId?.let { resolveTrack(it) }
                }
        }
    }

    private fun observeQueue() {
        viewModelScope.launch {
            combine(syncClient.liveState, queueRetry) { live, attempt ->
                live?.ambient?.queue to attempt
            }.distinctUntilChanged().collectLatest { (ids, _) ->
                if (ids == null) return@collectLatest
                queueEntries.value = QueueDetails(ids.map { QueueEntry(it, trackCache[it]) })
                queueEntries.value = resolveQueue(ids)
            }
        }
    }

    /** Snap the local clock whenever the server reports a fresh position (seek, track change, pause). */
    private fun observeServerPosition() {
        viewModelScope.launch {
            syncClient.state
                .map { activeTrackId(it) to activePosition(it) }
                .distinctUntilChanged()
                .collect { position.value = it.second }
        }
    }

    private suspend fun resolveTrack(id: Int): Track? {
        trackCache[id]?.let { return it }
        return runCatching { libraryApi.track(id) }.getOrNull()?.also { trackCache[id] = it }
    }

    /** Preserve every slot while fetching distinct misses within the server limit. */
    private suspend fun resolveQueue(ids: List<Int>): QueueDetails {
        var failed = false
        for (batch in queueRequests(ids, trackCache.keys)) {
            try {
                libraryApi.tracks(batch.joinToString(",")).forEach { trackCache[it.id] = it }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Leave placeholders for this batch and still fetch the rest.
                failed = true
            }
        }
        return QueueDetails(ids.map { QueueEntry(it, trackCache[it]) }, failed)
    }

    // --- transport --------------------------------------------------------

    fun skipNext() = syncClient.send(Action.AmbientSkipNext())

    fun skipPrevious() = syncClient.send(Action.AmbientSkipPrev)

    fun seekTo(positionMs: Int) {
        val clamped = positionMs.coerceAtLeast(0)
        val live = syncClient.liveState.value ?: return
        if (syncClient.send(seekAction(live, clamped))) position.value = clamped
    }

    fun cycleShuffle() {
        // Two-state: the server's shuffle enum is off/random ("weighted" was
        // removed backend-side — sending it got validation-rejected).
        val next = when (uiState.value.shuffle) {
            ShuffleMode.OFF -> ShuffleMode.RANDOM
            ShuffleMode.RANDOM -> ShuffleMode.OFF
        }
        syncClient.send(Action.AmbientSetShuffle(next))
    }

    fun cycleLoop() {
        val next = when (uiState.value.loop) {
            LoopMode.OFF -> LoopMode.FOLLOW
            LoopMode.FOLLOW -> LoopMode.QUEUE
            LoopMode.QUEUE -> LoopMode.TRACK
            LoopMode.TRACK -> LoopMode.OFF
        }
        syncClient.send(Action.AmbientSetLoop(next))
    }

    fun clearQueue() = syncClient.send(Action.AmbientClearQueue)

    /** Play an exact queue slot now; the server atomically preserves only its tail. */
    fun jumpToQueue(index: Int, expectedQueue: List<Int>) {
        val ids = syncClient.liveState.value?.ambient?.queue ?: return
        if (ids != expectedQueue || index !in ids.indices) return
        syncClient.send(Action.AmbientJumpQueue(position = index, expectedQueue = ids))
    }

    /** Remove the slot at [index] — index-based so duplicate track ids in the queue stay unambiguous. */
    fun removeFromQueue(index: Int, expectedQueue: List<Int>) {
        val ids = syncClient.liveState.value?.ambient?.queue ?: return
        if (ids != expectedQueue || index !in ids.indices) return
        syncClient.send(Action.AmbientSetQueue(ids.toMutableList().apply { removeAt(index) }, expectedQueue = ids))
    }

    /** Move one queue slot while preserving duplicates and every other slot's order. */
    fun moveQueueItem(fromIndex: Int, toIndex: Int, expectedQueue: List<Int>? = null) {
        val ids = syncClient.liveState.value?.ambient?.queue ?: return
        if (syncClient.status.value != ConnectionStatus.CONNECTED) return
        val reordered = moveQueueSlot(ids, fromIndex, toIndex, expectedQueue) ?: return
        syncClient.send(Action.AmbientSetQueue(reordered, expectedQueue = ids))
    }

    /** Cover-art URL for a track id (used by queue rows). */
    fun coverUrl(trackId: Int): String? = mediaUrls.cover(trackId)

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
        const val TICK_MS = 500L
    }
}

/** The seek bar follows the interrupt while one is active, so a seek targets that lane. */
internal fun seekAction(state: PlayerState?, positionMs: Int): Action =
    if (state?.interrupt != null) Action.InterruptSeek(positionMs) else Action.AmbientSeek(positionMs)

/** Pure index-based reorder so repeated track ids remain distinct queue slots. */
internal fun moveQueueSlot(ids: List<Int>, fromIndex: Int, toIndex: Int, expectedQueue: List<Int>? = null): List<Int>? {
    if (expectedQueue != null && ids != expectedQueue) return null
    if (fromIndex !in ids.indices || toIndex !in ids.indices || fromIndex == toIndex) return null
    return ids.toMutableList().apply { add(toIndex, removeAt(fromIndex)) }
}

internal fun queueRequests(ids: List<Int>, cached: Set<Int>): List<List<Int>> =
    ids.filterNot { it in cached }.distinct().chunked(500)
