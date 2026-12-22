package eu.junak.baton.feature.playback

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaPlayer
import android.net.wifi.WifiManager
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaStyleNotificationHelper
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import dagger.hilt.android.AndroidEntryPoint
import eu.junak.baton.core.model.Action
import eu.junak.baton.core.model.PlayerState
import eu.junak.baton.core.model.ServerMessage
import eu.junak.baton.core.model.Track
import eu.junak.baton.core.model.deviceVolume
import eu.junak.baton.core.network.CoverArtLoader
import eu.junak.baton.core.network.MediaUrls
import eu.junak.baton.core.network.api.LibraryApi
import eu.junak.baton.core.network.api.ModesApi
import eu.junak.baton.core.sync.SyncClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import javax.inject.Inject
import kotlin.math.abs

/**
 * The phone-as-speaker engine: a foreground service hosting an [ExoPlayer] that
 * *reconciles* to the server's [PlayerState] — it never drives playback itself.
 * Per `clients/README.md`: the interrupt lane overrides ambient, stream the active
 * track, and seek only on a track change or a big position jump. Gated by
 * [PlaybackController.enabled]; when that goes false the service stops itself.
 * A dropped socket alone does NOT stop it: the service rides it out paused but
 * still foreground ([holdThroughDisconnect]), because its user-initiated start
 * is what grants background audio under Android 17 — a replacement service
 * started from the background would play silence.
 *
 * Presents as a real media session: a MediaStyle notification (lock screen /
 * notification shade / hardware media buttons all included) whose transport
 * controls route to the SERVER, not the local player — pressing pause on the
 * lock screen pauses the whole room, exactly like the Console button. That's
 * [RemotePlayer]'s job: it wraps the reconciling ExoPlayer and intercepts every
 * transport command into a server action; the local player only ever *mirrors*
 * the server state that comes back. "Stop" (leave the speaker role) rides along
 * as a session custom command so Android 13+'s system controls show it too.
 */
@OptIn(UnstableApi::class)
@AndroidEntryPoint
class PlaybackService : Service() {

    @Inject lateinit var syncClient: SyncClient
    @Inject lateinit var mediaUrls: MediaUrls
    @Inject lateinit var libraryApi: LibraryApi
    @Inject lateinit var modesApi: ModesApi
    @Inject lateinit var playbackController: PlaybackController
    @Inject lateinit var coverArtLoader: CoverArtLoader

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var player: ExoPlayer? = null
    private var mediaSession: MediaSession? = null
    private var loadedTrackId: Int? = null
    private var lastPositionEpoch: Int = -1
    private val audioYield = AudioYield()

    /** The last state [reconcile] saw and when it arrived, to count the server clock forward. */
    private var lastState: PlayerState? = null
    private var stateReceivedAt: Long = 0L

    /** Bounds the disconnect hold; while active the service is paused-but-foreground. */
    private var graceJob: Job? = null
    private var holdWakeLock: PowerManager.WakeLock? = null
    private var holdWifiLock: WifiManager.WifiLock? = null
    private val presetAudioProcessor = PresetAudioProcessor()
    private val presetResolver by lazy { PresetResolver(modesApi::presets) }

    /** Live one-shot SFX players (fire-and-forget, layered over the music); each frees itself on end. */
    private val sfxPlayers = mutableListOf<MediaPlayer>()

    /** Track metadata + cover-art caches for the notification/session, plus the
     *  last (track, playing) we posted. Art entries can be null = "no art". */
    private val trackCache = mutableMapOf<Int, Track>()
    private val artCache = mutableMapOf<Int, CoverArt>()
    private var notifiedTrackId: Int? = null
    private var notifiedPlaying: Boolean = false
    private var notifiedReconnecting: Boolean = false

    private class CoverArt(val bytes: ByteArray, val bitmap: Bitmap)

    /**
     * The player the media session sees. Transport commands become server actions
     * (the server broadcasts, [reconcile] applies the result to the real player);
     * expose read access and only the transport operations routed above.
     * Local stop, seek, repeat, shuffle and queue edits must never diverge from Music.
     * Next/previous are force-advertised — the local player holds a single item,
     * which would otherwise hide the skip buttons the whole app exists for.
     */
    private inner class RemotePlayer(local: Player) : ForwardingPlayer(local) {
        override fun setPlayWhenReady(playWhenReady: Boolean) {
            if (playWhenReady) requestPlay() else syncClient.send(Action.Pause)
        }

        override fun play() = requestPlay()

        override fun pause() = setPlayWhenReady(false)

        override fun seekToNext() {
            syncClient.send(Action.AmbientSkipNext())
        }

        override fun seekToNextMediaItem() = seekToNext()

        override fun seekToPrevious() {
            syncClient.send(Action.AmbientSkipPrev)
        }

        override fun seekToPreviousMediaItem() = seekToPrevious()

        override fun getAvailableCommands(): Player.Commands =
            Player.Commands.Builder()
                .addAll(
                    Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
                    Player.COMMAND_GET_TIMELINE,
                    Player.COMMAND_GET_METADATA,
                    Player.COMMAND_PLAY_PAUSE,
                    Player.COMMAND_SEEK_TO_NEXT,
                    Player.COMMAND_SEEK_TO_PREVIOUS,
                )
                .build()

        override fun isCommandAvailable(command: Int): Boolean =
            getAvailableCommands().contains(command)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        val renderersFactory = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioOutputPlaybackParams: Boolean,
            ): AudioSink = DefaultAudioSink.Builder(context)
                .setAudioProcessors(arrayOf<AudioProcessor>(presetAudioProcessor))
                .build()
        }
        val exo = ExoPlayer.Builder(this, renderersFactory)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                /* handleAudioFocus = */ true,
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
        exo.addListener(
            object : Player.Listener {
                override fun onPlayerError(error: PlaybackException) {
                    loadedTrackId = null
                    playbackController.releaseFailedOutput()
                    Log.e(TAG, "Phone output playback failed", error)
                }

                override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                    // Permanent focus loss and unplugged headphones; transient
                    // losses (calls) only suppress playback and resume by themselves.
                    if (!playWhenReady &&
                        (
                            reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS ||
                                reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY
                            )
                    ) {
                        yieldAudio()
                    }
                }
            },
        )
        player = exo
        mediaSession = buildMediaSession(exo)

        scope.launch {
            combine(syncClient.liveState, playbackController.enabled, ::Pair).collect { (state, enabled) ->
                if (state !== lastState) {
                    lastState = state
                    stateReceivedAt = SystemClock.elapsedRealtime()
                }
                reconcile(state, enabled)
            }
        }

        // Active ids are canonical state; the full racks are guest-readable
        // REST manifests. Refetch on the dedicated content revision so live
        // authoring updates an unchanged active id on this output too.
        scope.launch {
            var installedModeId: String? = null
            combine(syncClient.liveState, playbackController.enabled) { state, enabled ->
                if (!enabled || state == null || !isCanonicalOutput(state, playbackController.deviceId)) {
                    null
                } else {
                    PresetSelection(
                        modeId = state.activeModeId,
                        presetIds = state.activePresetIds,
                        presetRevision = state.presetRevision,
                    )
                }
            }.distinctUntilChanged().collectLatest { selection ->
                if (selection == null) {
                    installedModeId = null
                    presetResolver.clear()
                    presetAudioProcessor.setEffects(emptyList())
                    return@collectLatest
                }
                if (selection.modeId != installedModeId) {
                    // Never let a previous mode's rack leak while its successor
                    // is being fetched.
                    presetAudioProcessor.setEffects(emptyList())
                    installedModeId = selection.modeId
                }
                try {
                    presetAudioProcessor.setEffects(presetResolver.resolve(selection))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    presetAudioProcessor.setEffects(emptyList())
                    Log.e(TAG, "Failed to resolve active EQ presets; using dry playback", failure)
                }
            }
        }

        // Fire-and-forget SFX: play each broadcast sound over the music while we're an output.
        scope.launch {
            syncClient.sfxEvents.collect { fireSfx(it) }
        }
    }

    private fun buildMediaSession(exo: ExoPlayer): MediaSession {
        val stopCommand = SessionCommand(CUSTOM_ACTION_STOP, Bundle.EMPTY)
        val callback = object : MediaSession.Callback {
            override fun onConnect(
                session: MediaSession,
                controller: MediaSession.ControllerInfo,
            ): MediaSession.ConnectionResult =
                MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                    .setAvailableSessionCommands(
                        MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS
                            .buildUpon()
                            .add(stopCommand)
                            .build(),
                    )
                    .build()

            override fun onCustomCommand(
                session: MediaSession,
                controller: MediaSession.ControllerInfo,
                customCommand: SessionCommand,
                args: Bundle,
            ): ListenableFuture<SessionResult> {
                if (customCommand.customAction == CUSTOM_ACTION_STOP) {
                    playbackController.setEnabled(false)
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
                return super.onCustomCommand(session, controller, customCommand, args)
            }
        }
        return MediaSession.Builder(this, RemotePlayer(exo))
            .setId("baton")
            .setCallback(callback)
            .setCustomLayout(
                listOf(
                    CommandButton.Builder()
                        .setDisplayName(getString(R.string.playback_stop_speaker))
                        .setIconResId(R.drawable.ic_stat_stop)
                        .setSessionCommand(stopCommand)
                        .build(),
                ),
            )
            .apply { openAppIntent()?.let(::setSessionActivity) }
            .build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Notification transport → server actions (the local player only mirrors the server).
        when (intent?.action) {
            ACTION_STOP -> {
                playbackController.setEnabled(false)
                return START_NOT_STICKY
            }
            ACTION_PLAY_PAUSE -> {
                if (syncClient.state.value?.isPlaying == true && !audioYield.yielded) {
                    syncClient.send(Action.Pause)
                } else {
                    requestPlay()
                }
                return START_NOT_STICKY
            }
            ACTION_NEXT -> {
                syncClient.send(Action.AmbientSkipNext())
                return START_NOT_STICKY
            }
            ACTION_PREV -> {
                syncClient.send(Action.AmbientSkipPrev)
                return START_NOT_STICKY
            }
        }
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
        )
        return START_NOT_STICKY
    }

    /**
     * Map server state onto the local player — see clients/README.md. Crucially this is
     * *edge-triggered*: volume is applied on every emission (cheap and glitch-free), but the
     * player is only re-seeked when the track changes or `position_epoch` changed. That is the
     * documented seek contract: the server re-stamps `position_ms` on EVERY broadcast (it
     * materializes the ticking clock), so comparing positions both misses small deliberate
     * seeks and mis-fires hard catch-up seeks after buffer drift — the epoch counter is bumped
     * only on real moves (play, seek, skip, loop restart, interrupt fire/advance/end).
     */
    private fun reconcile(state: PlayerState?, enabled: Boolean) {
        val player = this.player ?: return
        if (!enabled) {
            stopEverything()
            return
        }
        if (state == null || !isCanonicalOutput(state, playbackController.deviceId)) {
            holdThroughDisconnect(player)
            return
        }
        endHold()

        presetAudioProcessor.setBypassed(state.interrupt != null)
        val outputVolume = outputVolume(state)
        player.volume = outputVolume.toFloat().coerceIn(0f, 1f)

        val interrupt = state.interrupt
        val trackId = interrupt?.currentTrackId ?: state.ambient.currentTrackId
        val serverPlaying = interrupt != null || state.isPlaying
        val playing = audioYield.onState(serverPlaying)
        val reportedMs = (interrupt?.positionMs ?: state.ambient.positionMs).toLong()
        // The server stamps the position when it broadcasts; count the time
        // since, so a late start (reclaiming the audio) lands where the room is.
        val positionMs = if (serverPlaying && state === lastState) {
            reportedMs + (SystemClock.elapsedRealtime() - stateReceivedAt)
        } else {
            reportedMs
        }
        maybeRefreshNotification(trackId, playing, reconnecting = false)
        val url = trackId?.let(mediaUrls::stream)

        if (trackId == null || url == null) {
            if (loadedTrackId != null) {
                player.stop()
                loadedTrackId = null
            }
            player.playWhenReady = false
            return
        }

        if (trackId != loadedTrackId) {
            player.setMediaItem(mediaItemFor(trackId, url))
            player.prepare()
            player.seekTo(positionMs)
            loadedTrackId = trackId
            lastPositionEpoch = state.positionEpoch
        } else if (state.positionEpoch != lastPositionEpoch) {
            // A deliberate server-side move — seek exactly, even a small hop
            // (the operator nudging 1s back must not be swallowed by a
            // drift threshold). Same-position no-ops are skipped only to
            // avoid a pointless rebuffer.
            lastPositionEpoch = state.positionEpoch
            if (abs(player.currentPosition - positionMs) > SAME_POSITION_SLACK_MS) {
                player.seekTo(positionMs)
            }
        }
        player.playWhenReady = playing
    }

    /**
     * Another app took the audio for good, or headphones were unplugged; see
     * [AudioYield]. ExoPlayer has already paused and released audio focus.
     */
    private fun yieldAudio() {
        if (audioYield.onAudioLost(syncClient.liveState.value)) syncClient.send(Action.Pause)
        releaseAllSfx()
        maybeRefreshNotification(notifiedTrackId, playing = false, reconnecting = notifiedReconnecting)
    }

    /** A deliberate play from this phone: reclaim yielded audio, then resume the server. */
    private fun requestPlay() {
        if (audioYield.yielded) {
            audioYield.onLocalPlay()
            // The local player sat paused while the server clock ran on.
            lastPositionEpoch = -1
            reconcile(syncClient.liveState.value, playbackController.enabled.value)
        }
        syncClient.send(Action.Resume)
    }

    /**
     * Transport loss, or membership the disconnect pruned server-side (the
     * controller is rejoining): pause in place and KEEP the foreground service.
     * Stopping it here would discard this service's user-initiated start —
     * under Android 17's background audio hardening (API 37) a replacement
     * started from the background has no while-in-use capability and plays
     * silence. The hold is bounded: if live membership doesn't return within
     * [DISCONNECT_GRACE_MS] the role is released, which stops the service
     * through the normal enabled=false path. Bounded wake + Wi-Fi locks keep
     * OkHttp's reconnect machinery actually running with the screen off —
     * ExoPlayer's own WAKE_MODE_NETWORK locks lapse once playback pauses.
     */
    private fun holdThroughDisconnect(player: ExoPlayer) {
        player.playWhenReady = false
        // The server clock keeps ticking while we're paused; an unchanged
        // position_epoch would resume us from the stale pre-disconnect
        // position, so force the next live snapshot down the catch-up-seek path.
        lastPositionEpoch = -1
        maybeRefreshNotification(notifiedTrackId, playing = false, reconnecting = true)
        if (graceJob?.isActive == true) return
        acquireHoldLocks()
        graceJob = scope.launch {
            delay(DISCONNECT_GRACE_MS)
            playbackController.setEnabled(false)
        }
    }

    private fun endHold() {
        graceJob?.cancel()
        graceJob = null
        releaseHoldLocks()
    }

    // The partial wake lock (keeps OkHttp's reconnect timers running) and the
    // foreground service do the real work. DEPRECATION: on Android 14+ a
    // WIFI_MODE_FULL_HIGH_PERF lock downgrades to an ordinary full Wi-Fi lock —
    // a best-effort request to keep Wi-Fi up, kept because its replacement
    // (LOW_LATENCY) only applies while the app is visible, which is exactly
    // when we don't need it.
    @Suppress("DEPRECATION")
    private fun acquireHoldLocks() {
        if (holdWakeLock == null) {
            holdWakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, HOLD_LOCK_TAG)
                .apply { acquire(DISCONNECT_GRACE_MS + HOLD_LOCK_SLACK_MS) }
        }
        if (holdWifiLock == null) {
            holdWifiLock = applicationContext.getSystemService(WifiManager::class.java)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, HOLD_LOCK_TAG)
                .apply { acquire() }
        }
    }

    private fun releaseHoldLocks() {
        holdWakeLock?.takeIf { it.isHeld }?.release()
        holdWakeLock = null
        holdWifiLock?.takeIf { it.isHeld }?.release()
        holdWifiLock = null
    }

    private fun stopEverything() {
        endHold()
        player?.let {
            it.playWhenReady = false
            it.stop()
        }
        loadedTrackId = null
        audioYield.reset()
        presetAudioProcessor.setEffects(emptyList())
        presetResolver.clear()
        releaseAllSfx()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /**
     * Play one broadcast SFX as a transient [MediaPlayer] layered over the music — only while this
     * phone is a live output. Volume is the event level × this device's canonical server volume.
     * Each player frees itself on completion/error, so overlapping SFX simply stack.
     */
    private fun fireSfx(event: ServerMessage.SfxFired) {
        if (!playbackController.enabled.value || audioYield.yielded) return
        val state = syncClient.liveState.value ?: return
        if (!isCanonicalOutput(state, playbackController.deviceId)) return
        val url = mediaUrls.sfx(event.itemPath) ?: return
        val outputVolume = outputVolume(state)
        val vol = (event.volume.toFloat() * outputVolume.toFloat()).coerceIn(0f, 1f)

        val mp = MediaPlayer()
        mp.setAudioAttributes(
            android.media.AudioAttributes.Builder()
                .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build(),
        )
        mp.setVolume(vol, vol)
        mp.setOnPreparedListener {
            if (playbackController.enabled.value &&
                isCanonicalOutput(syncClient.liveState.value, playbackController.deviceId)
            ) {
                it.start()
            } else {
                releaseSfx(it)
            }
        }
        mp.setOnCompletionListener { releaseSfx(it) }
        mp.setOnErrorListener { p, _, _ ->
            releaseSfx(p)
            true
        }
        sfxPlayers.add(mp)
        runCatching {
            mp.setDataSource(url)
            mp.prepareAsync()
        }.onFailure { releaseSfx(mp) }
    }

    private fun outputVolume(state: PlayerState): Double =
        state.deviceVolume(playbackController.deviceId)

    private fun releaseSfx(mp: MediaPlayer) {
        mp.release()
        sfxPlayers.remove(mp)
    }

    private fun releaseAllSfx() {
        sfxPlayers.forEach { it.release() }
        sfxPlayers.clear()
    }

    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.playback_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply { description = getString(R.string.playback_channel_description) }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    /**
     * Re-post the notification when the track or play state changes. Title/artist and
     * cover art resolve lazily; when they land, the notification is re-posted AND the
     * session's media item is enriched (same URI, richer metadata — media3 applies
     * that seamlessly, no rebuffer), which is what feeds the lock-screen widget and
     * Android 13+'s system media controls.
     */
    private fun maybeRefreshNotification(trackId: Int?, playing: Boolean, reconnecting: Boolean) {
        if (trackId == notifiedTrackId && playing == notifiedPlaying && reconnecting == notifiedReconnecting) return
        notifiedTrackId = trackId
        notifiedPlaying = playing
        notifiedReconnecting = reconnecting
        postNotification()
        // While holding through a disconnect there is no server to fetch from;
        // a failed art fetch would be cached as "no art" and never retried.
        if (trackId == null || reconnecting) return
        if (trackCache[trackId] != null && artCache.containsKey(trackId)) {
            pushSessionMetadata(trackId)
            return
        }
        scope.launch {
            if (trackCache[trackId] == null) {
                runCatching { libraryApi.track(trackId) }.getOrNull()?.let { trackCache[trackId] = it }
            }
            if (!artCache.containsKey(trackId)) {
                if (artCache.size >= ART_CACHE_MAX) {
                    artCache.keys.take(artCache.size - ART_CACHE_MAX + 1).forEach(artCache::remove)
                }
                fetchCoverArt(trackId)?.let { artCache[trackId] = it }
            }
            if (notifiedTrackId == trackId) {
                pushSessionMetadata(trackId)
                postNotification()
            }
        }
    }

    /** Fetch + decode the track's cover art; null for "server has none" or any failure. */
    private suspend fun fetchCoverArt(trackId: Int): CoverArt? {
        val bytes = coverArtLoader.coverBytes(trackId) ?: return null
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        return CoverArt(bytes, bitmap)
    }

    /** Re-stamp the loaded media item with the metadata we now have — the session
     *  (lock screen, system controls, watches, Android Auto) reads it from there. */
    private fun pushSessionMetadata(trackId: Int) {
        val player = this.player ?: return
        if (loadedTrackId != trackId || player.mediaItemCount == 0) return
        val url = mediaUrls.stream(trackId) ?: return
        player.replaceMediaItem(0, mediaItemFor(trackId, url))
    }

    private fun mediaItemFor(trackId: Int, url: String): MediaItem {
        val track = trackCache[trackId]
        val art = artCache[trackId]
        val metadata = MediaMetadata.Builder()
            .setTitle(
                track?.effectiveTitle?.takeIf { it.isNotBlank() }
                    ?: getString(R.string.playback_speaker_title),
            )
            .setArtist(track?.artist?.takeIf { it.isNotBlank() })
            .setAlbumTitle(track?.album?.takeIf { it.isNotBlank() })
            .apply {
                if (art != null) setArtworkData(art.bytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
            }
            .build()
        return MediaItem.Builder()
            .setUri(url)
            .setMediaId(trackId.toString())
            .setMediaMetadata(metadata)
            .build()
    }

    private fun postNotification() {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildNotification())
    }

    private fun openAppIntent(): PendingIntent? =
        // Launch the app on tap without depending on :app — resolve its launcher intent by package.
        packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(this, 1, it, PendingIntent.FLAG_IMMUTABLE)
        }

    private fun buildNotification(): Notification {
        val track = notifiedTrackId?.let { trackCache[it] }
        val art = notifiedTrackId?.let { artCache[it] }
        val playing = notifiedPlaying
        val title = track?.effectiveTitle?.takeIf { it.isNotBlank() }
            ?: getString(R.string.playback_speaker_title)
        val unknownArtist = getString(R.string.playback_unknown_artist)
        val text = when {
            notifiedReconnecting -> getString(R.string.playback_reconnecting)
            track == null -> getString(R.string.playback_phone_audio)
            playing -> track.artist.ifBlank { unknownArtist }
            else -> getString(R.string.playback_paused, track.artist.ifBlank { unknownArtist })
        }
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_stat_baton)
            .setLargeIcon(art?.bitmap)
            .setOngoing(true)
            .setShowWhen(false)
            .setContentIntent(openAppIntent())
            // Actions for pre-13 renderers; Android 13+ derives its buttons from the
            // media session (RemotePlayer's commands + the Stop custom command).
            .addAction(
                android.R.drawable.ic_media_previous,
                getString(R.string.playback_previous),
                serviceAction(ACTION_PREV, 2),
            )
            .addAction(
                if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
                getString(if (playing) R.string.playback_pause else R.string.playback_play),
                serviceAction(ACTION_PLAY_PAUSE, 3),
            )
            .addAction(
                android.R.drawable.ic_media_next,
                getString(R.string.playback_next),
                serviceAction(ACTION_NEXT, 4),
            )
            .addAction(
                R.drawable.ic_stat_stop,
                getString(R.string.playback_stop),
                serviceAction(ACTION_STOP, 0),
            )
        mediaSession?.let {
            builder.setStyle(
                MediaStyleNotificationHelper.MediaStyle(it).setShowActionsInCompactView(0, 1, 2),
            )
        }
        return builder.build()
    }

    private fun serviceAction(action: String, requestCode: Int): PendingIntent =
        PendingIntent.getService(
            this,
            requestCode,
            Intent(this, PlaybackService::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE,
        )

    override fun onDestroy() {
        scope.cancel()
        endHold()
        releaseAllSfx()
        mediaSession?.release()
        mediaSession = null
        player?.release()
        player = null
        super.onDestroy()
    }

    private companion object {
        const val CHANNEL_ID = "baton_playback"
        const val NOTIFICATION_ID = 1001
        const val ACTION_STOP = "eu.junak.baton.feature.playback.STOP"
        const val ACTION_PLAY_PAUSE = "eu.junak.baton.feature.playback.PLAY_PAUSE"
        const val ACTION_NEXT = "eu.junak.baton.feature.playback.NEXT"
        const val ACTION_PREV = "eu.junak.baton.feature.playback.PREV"
        const val CUSTOM_ACTION_STOP = "eu.junak.baton.feature.playback.STOP_SPEAKER"
        const val SAME_POSITION_SLACK_MS = 250L
        const val ART_CACHE_MAX = 6

        /** How long a disconnected speaker stays paused-but-foreground before
         *  releasing the role (Android allows a mediaPlayback service to ride
         *  out transient failures for up to ~10 minutes). */
        const val DISCONNECT_GRACE_MS = 5 * 60_000L
        const val HOLD_LOCK_SLACK_MS = 10_000L
        const val HOLD_LOCK_TAG = "baton:reconnect-hold"
        const val TAG = "PlaybackService"
    }
}
