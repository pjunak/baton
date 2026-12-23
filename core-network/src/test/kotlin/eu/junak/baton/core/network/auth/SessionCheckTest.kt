package eu.junak.baton.core.network.auth

import eu.junak.baton.core.network.api.UserInfo
import java.io.IOException
import java.net.SocketTimeoutException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerializationException
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response

class SessionCheckTest {
    private fun answerTo(me: suspend () -> UserInfo) = runBlocking { checkSession(me) }

    private fun http(code: Int) = HttpException(Response.error<UserInfo>(code, "".toResponseBody()))

    @Test
    fun `only a 401 means signed out`() {
        assertEquals(SessionCheck.SIGNED_IN, answerTo { UserInfo(1, "operator") })
        assertEquals(SessionCheck.SIGNED_OUT, answerTo { throw http(401) })
        for (failure in listOf(
            http(403), http(500), http(502), http(503),
            SocketTimeoutException(), IOException("connection reset"),
            SerializationException("a captive portal's page"),
        )) {
            assertEquals(failure.toString(), SessionCheck.UNKNOWN, answerTo { throw failure })
        }
    }
}
