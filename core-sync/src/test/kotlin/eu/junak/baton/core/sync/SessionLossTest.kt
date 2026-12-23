package eu.junak.baton.core.sync

import eu.junak.baton.core.model.Action
import eu.junak.baton.core.model.ProtocolJson
import eu.junak.baton.core.network.auth.SessionCheck
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.WebSocket
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The frames are Music's own examples (`contracts/fixtures/session-frames.examples.json`). */
@OptIn(ExperimentalCoroutinesApi::class)
class SessionLossTest {
    private val examples: JsonObject = ProtocolJson.parseToJsonElement(
        checkNotNull(javaClass.getResource("/session-frames.examples.json")).readText(),
    ).jsonObject

    private val sockets = mutableListOf<FakeSocket>()
    private var asked = 0
    private var answer: suspend () -> SessionCheck = { SessionCheck.SIGNED_OUT }

    private fun TestScope.connected(): SyncClient {
        val client = SyncClient(
            WebSocket.Factory { request, listener -> FakeSocket(request, listener).also(sockets::add) },
            { "https://music.test/".toHttpUrl() }, { "phone" }, MutableStateFlow(true),
            { asked++; answer() }, ProtocolJson, backgroundScope,
        )
        client.connect("Phone")
        sockets.last().open()
        sockets.last().receive("before_register")
        return client
    }

    private fun FakeSocket.receive(example: String) = listener.onMessage(this, examples.getValue(example).toString())

    private fun SyncClient.assertKept() {
        assertFalse(signInNeeded.value)
        assertEquals(ConnectionStatus.CONNECTED, status.value)
    }

    private fun SyncClient.assertLost() {
        assertTrue(signInNeeded.value)
        assertEquals(ConnectionStatus.DISCONNECTED, status.value)
    }

    @Test
    fun `a listed device is signed in and never asks`() = runTest {
        val client = connected()
        sockets.last().receive("registered_signed_in")
        advanceTimeBy(60_000)
        assertEquals(0, asked)
        client.assertKept()
    }

    @Test
    fun `an unlisted device asks after a while and a 401 ends the session`() = runTest {
        val client = connected()
        sockets.last().receive("registered_as_guest")
        runCurrent()
        // An empty list alone proves nothing: registration may still be on its way.
        assertEquals(0, asked)
        client.assertKept()
        advanceTimeBy(5_000)
        assertEquals(1, asked)
        client.assertLost()
        // No reconnecting as a guest, and the need stays until the next sign-in.
        advanceTimeBy(120_000)
        assertEquals(1, sockets.size)
        client.assertLost()
        client.onSignedIn()
        assertFalse(client.signInNeeded.value)
    }

    @Test
    fun `no answer keeps the session and asks again`() = runTest {
        answer = { SessionCheck.UNKNOWN }
        val client = connected()
        advanceTimeBy(25_000)
        assertEquals(1, asked)
        client.assertKept()
        answer = { SessionCheck.SIGNED_OUT }
        advanceTimeBy(30_000)
        client.assertLost()
    }

    @Test
    fun `a valid session is kept even while the device is unlisted`() = runTest {
        answer = { SessionCheck.SIGNED_IN }
        val client = connected()
        advanceTimeBy(120_000)
        assertEquals(1, asked)
        client.assertKept()
    }

    @Test
    fun `a refused action asks at once`() = runTest {
        val client = connected()
        assertTrue(client.send(Action.Resume))
        sockets.last().receive("refused_as_guest")
        runCurrent()
        client.assertLost()
    }

    @Test
    fun `a refused action of a listed device is only an error`() = runTest {
        val client = connected()
        sockets.last().receive("registered_signed_in")
        sockets.last().receive("refused_as_guest")
        advanceTimeBy(60_000)
        assertEquals(0, asked)
        client.assertKept()
    }

    @Test
    fun `a coded session message needs no question`() = runTest {
        val client = connected()
        sockets.last().receive("registered_signed_in")
        sockets.last().receive("session_expired")
        client.assertLost()
        assertEquals(0, asked)
    }

    @Test
    fun `an answer about an earlier connection is ignored`() = runTest {
        val late = CompletableDeferred<SessionCheck>()
        // Like a request that has already left: cancelling cannot stop its answer.
        answer = { withContext(NonCancellable) { late.await() } }
        val client = connected()
        advanceTimeBy(5_000)
        assertEquals(1, asked)
        client.connect("Phone")
        sockets.last().open()
        sockets.last().receive("before_register")
        late.complete(SessionCheck.SIGNED_OUT)
        runCurrent()
        client.assertKept()
        sockets.last().receive("registered_signed_in")
        advanceTimeBy(60_000)
        client.assertKept()
    }
}
