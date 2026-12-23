package eu.junak.baton.core.sync

import eu.junak.baton.core.model.Action
import eu.junak.baton.core.model.PlayerState
import eu.junak.baton.core.model.ServerMessage
import eu.junak.baton.core.network.NetworkMonitor
import eu.junak.baton.core.network.ServerConfig
import eu.junak.baton.core.network.auth.AuthRepository
import eu.junak.baton.core.network.auth.SessionCheck
import eu.junak.baton.core.network.data.NetworkStore
import eu.junak.baton.core.network.url.ServerUrl
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.min
import kotlin.math.pow

internal fun shouldAcceptStateChange(current: PlayerState?, incoming: PlayerState): Boolean =
    current == null || incoming.revision >= current.revision

/**
 * Owns the WebSocket to the server and exposes the canonical [PlayerState] as a
 * [StateFlow] the rest of the app reconciles to. Mirrors the protocol in the
 * music backend's `clients/README.md`:
 *
 * 1. connect → server pushes a `state_snapshot`
 * 2. we `register` with our stable client_id (so the operator can designate this
 *    device as an output)
 * 3. every `state_changed` replaces local state; `sfx_fired` / `error` are
 *    surfaced as one-shot events
 *
 * Reconnects with exponential backoff, and immediately when [NetworkMonitor]
 * reports connectivity is back — no attempt is made while the device has no
 * validated network (it could only fail; at app open that failure used to
 * surface as a spurious "Unable to resolve host" toast). Transport failures
 * are represented by [status] (the Console banner) plus [lastFailure], never
 * by [errors] — that flow carries only server-reported protocol errors. The
 * shared OkHttp client carries the session cookie, so the upgrade is
 * authenticated automatically.
 */
@Singleton
class SyncClient internal constructor(
    private val sockets: WebSocket.Factory,
    private val baseUrl: () -> HttpUrl?,
    private val clientId: () -> String,
    private val online: StateFlow<Boolean>,
    private val checkSession: suspend () -> SessionCheck,
    private val json: Json,
    private val scope: CoroutineScope,
) {
    @Inject constructor(
        okHttpClient: OkHttpClient,
        serverConfig: ServerConfig,
        networkStore: NetworkStore,
        networkMonitor: NetworkMonitor,
        authRepository: AuthRepository,
        json: Json,
    ) : this(
        okHttpClient, serverConfig::baseUrlOrNull, { networkStore.clientId }, networkMonitor.online,
        authRepository::checkSession, json, CoroutineScope(SupervisorJob() + Dispatchers.IO),
    )

    private val _state = MutableStateFlow<PlayerState?>(null)

    /** Latest canonical state, or null before the first snapshot. */
    val state: StateFlow<PlayerState?> = _state.asStateFlow()

    private val _liveState = MutableStateFlow<PlayerState?>(null)

    /** Audio permission comes only from a snapshot on the current connection. */
    val liveState: StateFlow<PlayerState?> = _liveState.asStateFlow()

    private val _connectionEpoch = MutableStateFlow(0)

    /** Bumped for every connection attempt. Consumers pair it with [liveState]
     *  to tell a new connection's first snapshot from a mid-connection update:
     *  the transient disconnected `null` can be conflated away under a busy
     *  collector, but the epoch carried by the latest value cannot. */
    val connectionEpoch: StateFlow<Int> = _connectionEpoch.asStateFlow()

    private val _status = MutableStateFlow(ConnectionStatus.DISCONNECTED)
    val status: StateFlow<ConnectionStatus> = _status.asStateFlow()

    private val _sfxEvents = MutableSharedFlow<ServerMessage.SfxFired>(extraBufferCapacity = EVENT_BUFFER)

    /** Transient fire-and-forget SFX events (the speaker role plays them). */
    val sfxEvents: SharedFlow<ServerMessage.SfxFired> = _sfxEvents.asSharedFlow()

    private val _errors = MutableSharedFlow<String>(extraBufferCapacity = EVENT_BUFFER)

    /** Server-reported error frames (e.g. a rejected action), for toasts.
     *  Transport failures do NOT pass through here — see [lastFailure]. */
    val errors: SharedFlow<String> = _errors.asSharedFlow()

    private val _lastFailure = MutableStateFlow<String?>(null)

    /** Why the last connection attempt failed (null once connected or after a
     *  fresh connect/disconnect). Persistent-failure diagnostic for the
     *  Console's disconnected banner — a wrong URL or a down server stays
     *  explained without toasting every self-healing reconnect attempt. */
    val lastFailure: StateFlow<String?> = _lastFailure.asStateFlow()

    private val _signInNeeded = MutableStateFlow(false)

    /** The server confirmed that this device's session is gone, and the socket
     *  is closed. This is state rather than an event, so it reaches a screen
     *  that was closed or in the background; only [onSignedIn] clears it. */
    val signInNeeded: StateFlow<Boolean> = _signInNeeded.asStateFlow()

    /** The server listed this device on the current connection. It lists
     *  devices only for signed-in clients; everyone else sees an empty list. */
    private var signedIn = false

    private var sessionCheck: Job? = null

    @Volatile private var webSocket: WebSocket? = null

    /** True between [connect] and [disconnect]: the app wants a live socket,
     *  so reconnect machinery (backoff, network-regain) may act. */
    @Volatile private var wantConnected = false

    @Volatile private var deviceName: String = "Baton"

    @Volatile private var reconnectAttempts = 0

    private var reconnectJob: Job? = null

    init {
        // The moment a validated network (re)appears, connect NOW instead of
        // sleeping out whatever backoff accumulated while offline. This is
        // what makes app-open and Wi-Fi->cell handovers feel instant.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            online.collect { available ->
                if (available && wantConnected && _status.value != ConnectionStatus.CONNECTED) {
                    reconnectNow()
                }
            }
        }
    }

    /** Open the socket and keep it alive (reconnecting) until [disconnect]. */
    @Synchronized
    fun connect(deviceName: String) {
        this.deviceName = deviceName
        wantConnected = true
        _lastFailure.value = null
        reconnectAttempts = 0
        reconnectJob?.cancel()
        openSocket()
    }

    @Synchronized
    fun disconnect() {
        wantConnected = false
        _lastFailure.value = null
        reconnectJob?.cancel()
        reconnectJob = null
        sessionCheck?.cancel()
        webSocket?.close(NORMAL_CLOSURE, null)
        webSocket = null
        _liveState.value = null
        _status.value = ConnectionStatus.DISCONNECTED
    }

    /** A fresh sign-in succeeded; the caller may connect again. */
    fun onSignedIn() {
        _signInNeeded.value = false
    }

    private fun loseSession() {
        _signInNeeded.value = true
        disconnect()
    }

    /** A dead cookie does not fail the socket: the server lets it in as a guest
     *  and never says so. Ask over REST, and act only on a definite answer that
     *  still concerns this connection. */
    private fun askAboutSession(socket: WebSocket, afterMs: Long) {
        sessionCheck?.cancel()
        sessionCheck = scope.launch {
            delay(afterMs)
            var answer = checkSession()
            while (answer == SessionCheck.UNKNOWN) {
                delay(UNANSWERED_RETRY_MS)
                answer = checkSession()
            }
            synchronized(this@SyncClient) {
                if (answer == SessionCheck.SIGNED_OUT && isCurrent(socket) && !signedIn) loseSession()
            }
        }
    }

    /** Send a typed action over the socket. Returns false if not connected. */
    @Synchronized
    fun send(action: Action): Boolean {
        val socket = webSocket
        if (socket == null || _liveState.value == null || _status.value != ConnectionStatus.CONNECTED) {
            _errors.tryEmit("Waiting for the server. Try the action again when connected.")
            return false
        }
        if (socket.send(json.encodeToString(Action.serializer(), action))) return true
        _errors.tryEmit("Action was not sent. Reconnecting.")
        retire(socket)
        return false
    }

    private fun retire(socket: WebSocket) {
        if (!isCurrent(socket)) return
        webSocket = null
        _liveState.value = null
        _status.value = ConnectionStatus.DISCONNECTED
        socket.cancel()
        scheduleReconnect()
    }

    fun setDeviceVolume(deviceId: String, volume: Double) {
        send(Action.SetDeviceVolume(deviceId, volume.coerceIn(0.0, 1.0)))
    }

    @Synchronized
    private fun openSocket() {
        if (!wantConnected) return
        _liveState.value = null
        _connectionEpoch.value += 1
        signedIn = false
        sessionCheck?.cancel()
        webSocket?.cancel()
        webSocket = null
        val base = baseUrl()
        if (base == null) {
            _status.value = ConnectionStatus.DISCONNECTED
            return
        }
        _status.value = ConnectionStatus.CONNECTING
        if (!online.value) {
            // No validated network: an attempt now can only fail (the spurious
            // "Unable to resolve host" at app open). Stay in CONNECTING; the
            // network-regain collector fires the real attempt the moment the
            // network is up, with the backoff loop kept as a safety net.
            scheduleReconnect()
            return
        }
        val request = Request.Builder().url(ServerUrl.wsUrl(base)).build()
        webSocket = sockets.newWebSocket(request, Listener())
    }

    private fun scheduleReconnect() {
        if (!wantConnected) return
        reconnectJob?.cancel()
        val backoff = (BASE_BACKOFF_MS * 2.0.pow(reconnectAttempts)).toLong()
        reconnectAttempts++
        reconnectJob = scope.launch {
            delay(min(MAX_BACKOFF_MS, backoff))
            if (wantConnected) openSocket()
        }
    }

    /** Skip any pending backoff and try again right away (network just came back). */
    @Synchronized
    private fun reconnectNow() {
        if (!wantConnected) return
        reconnectAttempts = 0
        reconnectJob?.cancel()
        openSocket()
    }

    /** True iff [socket] is still the one this client owns — a superseded
     *  socket's late callbacks must not touch shared state (stale snapshots
     *  overwriting fresh ones, rogue reconnect scheduling). */
    private fun isCurrent(socket: WebSocket): Boolean = socket === webSocket

    private inner class Listener : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) = synchronized(this@SyncClient) {
            if (!isCurrent(webSocket)) {
                webSocket.cancel()
                return
            }
            val register = Action.Register(name = deviceName, clientId = clientId())
            if (!webSocket.send(json.encodeToString(Action.serializer(), register))) {
                _lastFailure.value = "Registration could not be sent"
                retire(webSocket)
                return
            }
            askAboutSession(webSocket, LISTED_WITHIN_MS)
        }

        override fun onMessage(webSocket: WebSocket, text: String): Unit = synchronized(this@SyncClient) {
            if (!isCurrent(webSocket)) return
            val message = try {
                json.decodeFromString(ServerMessage.serializer(), text)
            } catch (e: IllegalArgumentException) {
                _errors.tryEmit("Unparseable message from server: ${e.message}")
                return
            }
            when (message) {
                is ServerMessage.StateSnapshot -> acceptState(message.state)
                is ServerMessage.StateChanged -> acceptState(message.state)
                is ServerMessage.SfxFired -> _sfxEvents.tryEmit(message)
                is ServerMessage.Error -> {
                    _errors.tryEmit(message.detail)
                    if (message.code in SESSION_LOST) {
                        loseSession()
                    } else if (!signedIn) {
                        askAboutSession(webSocket, 0) // possibly refused as a guest
                    }
                }
            }
        }

        private fun acceptState(incoming: PlayerState) {
            // liveState is cleared at each attempt. A restarted server may have
            // a lower first revision than the last one shown while offline.
            if (!shouldAcceptStateChange(_liveState.value, incoming)) return
            reconnectAttempts = 0
            _lastFailure.value = null
            _state.value = incoming
            _liveState.value = incoming
            _status.value = ConnectionStatus.CONNECTED
            if (!signedIn && incoming.connectedDevices.any { it.deviceId == clientId() }) {
                signedIn = true
                sessionCheck?.cancel()
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = synchronized(this@SyncClient) {
            if (!isCurrent(webSocket)) return
            _liveState.value = null
            _status.value = ConnectionStatus.DISCONNECTED
            if (!webSocket.close(NORMAL_CLOSURE, null)) retire(webSocket)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = synchronized(this@SyncClient) {
            retire(webSocket)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = synchronized(this@SyncClient) {
            if (!isCurrent(webSocket)) return
            _lastFailure.value = t.message ?: "Connection lost"
            retire(webSocket)
        }
    }

    private companion object {
        const val NORMAL_CLOSURE = 1000
        const val BASE_BACKOFF_MS = 1_000L
        const val MAX_BACKOFF_MS = 30_000L
        const val EVENT_BUFFER = 16

        /** How long a registered device may stay unlisted before we ask. */
        const val LISTED_WITHIN_MS = 3_000L
        const val UNANSWERED_RETRY_MS = 30_000L
        val SESSION_LOST = setOf("session_expired", "session_revoked")
    }
}
