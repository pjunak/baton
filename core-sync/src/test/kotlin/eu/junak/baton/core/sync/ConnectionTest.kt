package eu.junak.baton.core.sync

import eu.junak.baton.core.model.Action
import eu.junak.baton.core.model.ProtocolJson
import eu.junak.baton.core.network.auth.SessionCheck
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionTest {
    @Test
    fun registrationAndCurrentSnapshotGateEverySend() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val sockets = mutableListOf<FakeSocket>()
        val factory = object : WebSocket.Factory {
            override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket =
                FakeSocket(request, listener).also { sockets.add(it) }
        }
        val client = SyncClient(
            factory, { "https://music.test/".toHttpUrl() }, { "phone" }, MutableStateFlow(true),
            { SessionCheck.UNKNOWN }, ProtocolJson, scope,
        )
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
