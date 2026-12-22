package eu.junak.baton.ui.session

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import eu.junak.baton.core.model.Action
import eu.junak.baton.core.network.api.InterruptTemplate
import eu.junak.baton.core.network.api.ModeDetail
import eu.junak.baton.core.network.api.ModeSummary
import eu.junak.baton.core.network.api.ModeUpdate
import eu.junak.baton.core.network.api.ModesApi
import eu.junak.baton.core.network.api.PlaylistMeta
import eu.junak.baton.core.network.api.PlaylistsApi
import eu.junak.baton.core.network.api.PresetManifest
import eu.junak.baton.core.sync.ConnectionStatus
import eu.junak.baton.core.sync.SyncClient
import java.util.UUID
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * The Session tab — the DM's live-firing surface, mirroring the web Console's
 * per-mode panels: mode (scene) switching, one-tap **cues**, the active mode's
 * **soundboard** (tap = fire once, long-press = start a repeating loop), **EQ
 * preset** toggles, pre-configured **interrupts**, and live status for the
 * interrupt lane + looping SFX.
 *
 * Reads are REST ([ModesApi]/[PlaylistsApi]: mode list, the active mode's
 * detail + presets + playlists); every playback mutation is a WebSocket
 * [Action]. The active mode's multi-speaker setting is a REST mode update whose
 * effect returns through PlayerState like everything else. The
 * server owns all state — active mode/presets, the interrupt and the loops are
 * read straight off the PlayerState, so this stays in lockstep with the web
 * client and other remotes.
 */
@HiltViewModel
class SessionViewModel @Inject constructor(
    private val syncClient: SyncClient,
    private val modesApi: ModesApi,
    private val playlistsApi: PlaylistsApi,
) : ViewModel() {

    data class ModeItem(val id: String, val name: String, val active: Boolean)
    data class SoundItem(val name: String, val file: String, val icon: String?)
    data class SoundCategory(val name: String, val items: List<SoundItem>)
    data class LoopItem(val id: String, val name: String)
    data class CueItem(val id: String, val name: String, val description: String?)
    data class PresetItem(val id: String, val name: String, val active: Boolean)

    /** One fireable interrupt template. `detail` is the human meta line;
     *  `canFire` is false when its reference no longer resolves (missing
     *  playlist / no default soundboard) — shown instead of firing nothing. */
    data class InterruptItem(
        val name: String,
        val detail: String,
        val canFire: Boolean,
        val template: InterruptTemplate,
        val playlistId: Int?,
    )

    data class UiState(
        val connected: Boolean = false,
        val modes: List<ModeItem> = emptyList(),
        val activeModeId: String? = null,
        /** The active mode lets several speakers play together. */
        val multipleOutputs: Boolean = false,
        val savingOutputs: Boolean = false,
        val loadFailed: Boolean = false,
        val saveFailed: Boolean = false,
        val cues: List<CueItem> = emptyList(),
        val soundboardId: String? = null,
        val soundboardName: String? = null,
        val soundCategories: List<SoundCategory> = emptyList(),
        val presets: List<PresetItem> = emptyList(),
        val interrupts: List<InterruptItem> = emptyList(),
        val interruptActive: Boolean = false,
        val loops: List<LoopItem> = emptyList(),
    )

    private val refresh = MutableStateFlow(0)
    private val modeData = MutableStateFlow(ModeData())
    private val saveFailure = MutableStateFlow<String?>(null)
    private val savingOutputs = MutableStateFlow(false)

    val uiState: StateFlow<UiState> =
        combine(
            syncClient.status,
            syncClient.liveState,
            modeData,
            savingOutputs,
            saveFailure,
        ) { status, state, loaded, saving, failedMode ->
            val activeModeId = state?.activeModeId
            val data = loaded.takeIf { it.request?.id == activeModeId &&
                it.request?.revision == state?.presetRevision &&
                it.request?.epoch == syncClient.connectionEpoch.value } ?: ModeData()
            val detail = data.detail
            val board = detail?.let { d ->
                val id = state?.activeSoundboardId ?: d.defaultSoundboard
                id?.let { d.soundboards[it] } ?: d.soundboards.values.firstOrNull()
            }
            val activePresetIds = state?.activePresetIds.orEmpty().toSet()
            val playlistIdByName = playlistIdsByName(data.playlists)
            UiState(
                connected = status == ConnectionStatus.CONNECTED,
                modes = loaded.modes.map { ModeItem(it.id, it.name, it.id == activeModeId) },
                activeModeId = activeModeId,
                multipleOutputs = state?.multipleOutputs == true,
                savingOutputs = saving,
                loadFailed = data.failed,
                saveFailed = failedMode != null && failedMode == activeModeId,
                cues = detail?.cues?.values
                    ?.map { CueItem(it.id, it.name, it.description) }
                    ?.sortedBy { it.name }
                    .orEmpty(),
                soundboardId = board?.id,
                soundboardName = board?.name ?: board?.id,
                soundCategories = board?.categories?.map { cat ->
                    SoundCategory(cat.name, cat.items.map { SoundItem(it.name, it.file, it.icon) })
                } ?: emptyList(),
                presets = data.presets.map { PresetItem(it.id, it.name, it.id in activePresetIds) },
                interrupts = detail?.interrupts
                    ?.map { interruptItem(it, playlistIdByName, detail.defaultSoundboard) }
                    .orEmpty(),
                interruptActive = state?.interrupt != null,
                loops = state?.loopingSfx?.map { LoopItem(it.id, it.name) } ?: emptyList(),
            )
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), UiState())

    init {
        viewModelScope.launch {
            val requests = combine(syncClient.liveState, syncClient.connectionEpoch, refresh) { state, epoch, attempt ->
                state?.let { ModeRequest(it.activeModeId, it.presetRevision, epoch, attempt) }
            }
            loadSessionModes(requests, modesApi, playlistsApi) { modeData.value = it }
        }
    }

    fun retry() {
        saveFailure.value = null
        refresh.value++
    }

    private fun isCurrentMode(): Boolean {
        val state = syncClient.liveState.value ?: return false
        val request = modeData.value.request ?: return false
        return request.id != null && request.id == state.activeModeId &&
            request.id == uiState.value.activeModeId && request.revision == state.presetRevision &&
            request.epoch == syncClient.connectionEpoch.value && request.attempt == refresh.value
    }

    private fun interruptItem(
        template: InterruptTemplate,
        playlistIdByName: Map<String, Int>,
        defaultSoundboard: String?,
    ): InterruptItem {
        val playlistId = template.playlist?.let(playlistIdByName::get)
        val canFire: Boolean
        val detail: String
        when {
            template.playlist != null -> {
                canFire = playlistId != null
                detail = if (playlistId == null) {
                    "playlist \"${template.playlist}\" is missing"
                } else {
                    buildString {
                        append("playlist · ${template.playlist}")
                        template.duckTo?.let { append(" · ducks to ${(it * 100).roundToInt()}%") }
                    }
                }
            }
            template.soundboardItem != null -> {
                canFire = defaultSoundboard != null
                detail = if (defaultSoundboard == null) {
                    "needs a default soundboard"
                } else {
                    "sfx · ${template.soundboardItem}"
                }
            }
            else -> {
                canFire = false
                detail = "empty template"
            }
        }
        return InterruptItem(template.name, detail, canFire, template, playlistId)
    }

    /** Tap a mode to activate it; tap the active one again to clear back to no mode. */
    fun toggleMode(id: String) {
        val current = syncClient.state.value?.activeModeId
        syncClient.send(Action.SetActiveMode(if (current == id) null else id))
    }

    /** Save the active mode's speaker policy; the switch follows PlayerState. */
    fun setMultipleOutputs(enabled: Boolean) {
        if (!isCurrentMode()) return
        val modeId = syncClient.liveState.value?.activeModeId ?: return
        if (savingOutputs.value) return
        savingOutputs.value = true
        viewModelScope.launch {
            saveFailure.value = null
            try {
                modesApi.update(modeId, ModeUpdate(multipleOutputs = enabled))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                saveFailure.value = modeId
            } finally {
                savingOutputs.value = false
            }
        }
    }

    fun fireCue(id: String) = isCurrentMode() && syncClient.send(Action.FireCue(id))

    fun fireSfx(file: String) {
        if (!isCurrentMode()) return
        val board = uiState.value.soundboardId ?: return
        syncClient.send(Action.FireSfx(soundboardId = board, itemPath = file))
    }

    /** Start a server-driven repeating SFX (shows on every client's loops panel). */
    fun startLoop(name: String, file: String, intervalS: Double) {
        if (!isCurrentMode()) return
        val board = uiState.value.soundboardId ?: return
        syncClient.send(
            Action.StartLoop(
                id = UUID.randomUUID().toString(),
                name = name,
                soundboardId = board,
                itemPath = file,
                intervalS = intervalS,
            ),
        )
    }

    fun togglePreset(id: String) {
        if (!isCurrentMode()) return
        val active = syncClient.state.value?.activePresetIds.orEmpty()
        val next = if (id in active) active - id else active + id
        syncClient.send(Action.SetActivePresets(next))
    }

    fun clearPresets() = isCurrentMode() && syncClient.send(Action.SetActivePresets(emptyList()))

    fun fireInterrupt(item: InterruptItem) {
        if (!isCurrentMode()) return
        val template = item.template
        val sfxItem = template.soundboardItem
        when {
            item.playlistId != null -> syncClient.send(
                Action.FireInterruptPlaylist(
                    playlistId = item.playlistId,
                    returnToAmbient = template.returnToAmbient,
                    fadeInMs = template.fadeInMs,
                    fadeOutMs = template.fadeOutMs,
                    duckTo = template.duckTo,
                ),
            )
            sfxItem != null -> {
                val board = modeData.value.detail?.defaultSoundboard ?: return
                syncClient.send(Action.FireSfx(soundboardId = board, itemPath = sfxItem))
            }
        }
    }

    fun cancelInterrupt() = syncClient.send(Action.CancelInterrupt)

    fun stopLoop(id: String) = syncClient.send(Action.StopLoop(id))

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
    }
}

internal data class ModeRequest(val id: String?, val revision: Int, val epoch: Int, val attempt: Int)

internal data class ModeData(
    val request: ModeRequest? = null,
    val modes: List<ModeSummary> = emptyList(),
    val detail: ModeDetail? = null,
    val presets: List<PresetManifest> = emptyList(),
    val playlists: List<PlaylistMeta> = emptyList(),
    val failed: Boolean = false,
)

internal fun playlistIdsByName(playlists: List<PlaylistMeta>): Map<String, Int> =
    playlists.groupBy { it.name }.mapValues { (_, matches) -> matches.minOf { it.id } }

internal suspend fun loadSessionModes(
    requests: Flow<ModeRequest?>,
    modesApi: ModesApi,
    playlistsApi: PlaylistsApi,
    publish: (ModeData) -> Unit,
) {
    var modes = emptyList<ModeSummary>()
    requests.distinctUntilChanged().collectLatest { request ->
        publish(ModeData(request, modes))
        if (request == null) return@collectLatest
        val id = request.id
        val result = coroutineScope {
            val list = async { sessionResult { modesApi.list() } }
            val detail = async { id?.let { sessionResult { modesApi.detail(it) } } }
            val presets = async { id?.let { sessionResult { modesApi.presets(it) } } }
            val playlists = async { id?.let { sessionResult { playlistsApi.list(it) } } }
            val summaries = list.await()
            val mode = detail.await()?.takeIf { it.id == id }
            val manifests = presets.await()
            val references = playlists.await()
            modes = summaries ?: modes
            ModeData(
                request, modes, mode, manifests.orEmpty(), references.orEmpty(),
                failed = summaries == null || (id != null && (mode == null || manifests == null || references == null)),
            )
        }
        publish(result)
    }
}

private suspend fun <T> sessionResult(fetch: suspend () -> T): T? = try {
    fetch()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    null // Exposed as a retryable failure alongside the data that did load.
}
