package eu.junak.baton.core.sync

import eu.junak.baton.core.model.Action
import eu.junak.baton.core.model.ProtocolJson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionTest {
    private class Socket(private val request: Request, val listener: WebSocketListener) : WebSocket {
        var accepting = true
        val frames = mutableListOf<String>()
        override fun request() = request
        override fun queueSize() = 0L
        override fun send(text: String) = accepting && frames.add(text)
        override fun send(bytes: ByteString) = error("unexpected binary message")
        override fun close(code: Int, reason: String?) = true
        override fun cancel() { accepting = false }

        fun open() = listener.onOpen(
            this, Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(101).message("Switching Protocols").build(),
        )

        fun state(revision: Int, active: Boolean = false) {
            val ids = if (active) """["phone"]""" else "[]"
            listener.onMessage(this, """{"type":"state_changed","state":{"revision":$revision,"active_output_device_ids":$ids}}""")
        }
    }

    @Test
    fun registrationAndCurrentSnapshotGateEverySend() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val sockets = mutableListOf<Socket>()
        val factory = object : WebSocket.Factory {
            override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket =
                Socket(request, listener).also { sockets.add(it) }
        }
        val client = SyncClient(factory, { "https://music.test/".toHttpUrl() }, { "phone" }, MutableStateFlow(true), ProtocolJson, scope)
        try {
            client.connect("Phone")
            val first = sockets.last()
            first.open()
            assertTrue(first.frames.single().contains("register"))
            assertFalse(client.send(Action.Resume))
            assertEquals(ConnectionStatus.CONNECTING, client.status.value)
            first.state(10)
            assertTrue(client.send(Action.Resume))
            first.state(10, active = true)
            first.state(9)
            assertEquals(listOf("phone"), client.liveState.value?.activeOutputDeviceIds)
            client.connect("Phone")
            val next = sockets.last()
            next.open()
            first.state(20)
            assertNull(client.liveState.value)
            assertFalse(client.send(Action.Pause))
            next.listener.onMessage(next, """{"type":"state_snapshot","state":{"revision":1}}""")
            assertEquals(1, client.liveState.value?.revision)
            assertEquals(1, next.frames.size)
            next.accepting = false
            assertFalse(client.send(Action.Resume))
            assertNull(client.liveState.value)
            assertEquals(ConnectionStatus.DISCONNECTED, client.status.value)
            client.connect("Phone")
            val rejected = sockets.last()
            rejected.accepting = false
            rejected.open()
            rejected.state(12)
            assertNull(client.liveState.value)
            assertEquals(ConnectionStatus.DISCONNECTED, client.status.value)
        } finally {
            client.disconnect()
            scope.cancel()
        }
    }
}
