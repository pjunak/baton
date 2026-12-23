package eu.junak.baton.core.sync

import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString

/** A socket whose server side is played by the test. */
internal class FakeSocket(private val request: Request, val listener: WebSocketListener) : WebSocket {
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
