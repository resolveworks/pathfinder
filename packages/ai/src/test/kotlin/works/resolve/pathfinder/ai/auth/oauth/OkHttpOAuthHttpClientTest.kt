package works.resolve.pathfinder.ai.auth.oauth

import java.io.IOException
import java.net.InetAddress
import java.net.ProtocolException
import java.net.ServerSocket
import java.net.SocketException
import java.net.SocketTimeoutException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy

class OkHttpOAuthHttpClientTest {

    private fun request(url: String, timeoutMs: Int = 5_000) = OAuthHttpRequest(
        method = "POST",
        url = url,
        headers = mapOf("content-type" to "application/json"),
        body = "{\"code\":\"c\"}".toByteArray(),
        timeoutMs = timeoutMs
    )

    @Test
    fun `posts body, returns status, lower-cased headers, and full body`() {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse()
                    .setResponseCode(403)
                    .setHeader("Content-Type", "application/json")
                    .setHeader("Retry-After", "10")
                    .setBody("{\"error_description\":\"expired code value\"}")
            )
            server.start()
            val response = runBlocking {
                OkHttpOAuthHttpClient().execute(
                    request(server.url("/api/v1/auth/keys").toString())
                )
            }

            assertEquals(403, response.status)
            assertEquals(listOf("application/json"), response.headers["content-type"])
            assertEquals(listOf("10"), response.headers["retry-after"])
            assertTrue(response.body.decodeToString().contains("expired"))

            val recorded = server.takeRequest()
            assertEquals("POST", recorded.method)
            assertEquals("/api/v1/auth/keys", recorded.path)
            assertEquals("{\"code\":\"c\"}", recorded.body.readUtf8())
            assertEquals("application/json", recorded.getHeader("Content-Type"))
        }
    }

    @Test
    fun `get requests carry no body`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
            server.start()
            val response = runBlocking {
                OkHttpOAuthHttpClient().execute(
                    OAuthHttpRequest(
                        method = "GET",
                        url = server.url("/copilot_internal/v2/token").toString(),
                        headers = mapOf("Accept" to "application/json"),
                        body = ByteArray(0),
                        timeoutMs = 5_000
                    )
                )
            }
            assertEquals(200, response.status)

            val recorded = server.takeRequest()
            assertEquals("GET", recorded.method)
            assertEquals(0, recorded.bodySize)
        }
    }

    @Test
    fun `response bodies are read unbounded`() {
        val bigBody = "x".repeat(200 * 1024) // well past any sane token payload
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(200).setBody(bigBody))
            server.start()
            val response = runBlocking {
                OkHttpOAuthHttpClient().execute(request(server.url("/big").toString()))
            }
            assertEquals(bigBody.length, response.body.decodeToString().length)
        }
    }

    @Test
    fun `whole-exchange deadline expiry surfaces as SocketTimeoutException`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            server.start()
            assertFailsWith<SocketTimeoutException> {
                runBlocking {
                    withTimeout(5.seconds) {
                        OkHttpOAuthHttpClient().execute(
                            request(server.url("/stall").toString(), timeoutMs = 300)
                        )
                    }
                }
            }
        }
    }

    @Test
    fun `whole-exchange deadline expires during a stalled response body`() {
        MockWebServer().use { server ->
            // Advertise more bytes than are sent, and leave the socket open.
            server.enqueue(MockResponse().setBody("{").setHeader("Content-Length", 10))
            assertFailsWith<SocketTimeoutException> {
                runBlocking {
                    withTimeout(5.seconds) {
                        OkHttpOAuthHttpClient().execute(
                            request(server.url("/stall-body").toString(), timeoutMs = 1_000)
                        )
                    }
                }
            }
        }
    }

    @Test
    fun `truncated response body surfaces the protocol failure`() {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse().setBody("{\"key\":\"token\"}")
                    .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
            )
            assertFailsWith<ProtocolException> {
                runBlocking {
                    withTimeout(5.seconds) {
                        OkHttpOAuthHttpClient().execute(
                            request(server.url("/truncated").toString())
                        )
                    }
                }
            }
        }
    }

    @Test
    fun `coroutine cancellation propagates and closes the socket after partial response`() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5_000
            runBlocking {
                val partialResponseSent = CompletableDeferred<Unit>()
                val peer = async(Dispatchers.IO) {
                    server.accept().use { socket ->
                        socket.soTimeout = 5_000
                        val input = socket.getInputStream().bufferedReader()
                        while (!input.readLine().isNullOrEmpty()) {
                            // Discard request headers before responding.
                        }
                        socket.getOutputStream().apply {
                            write("HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\n{".toByteArray())
                            flush()
                        }
                        partialResponseSent.complete(Unit)
                        // Closing with unread response bytes can reset the connection instead of ending it with EOF.
                        try {
                            assertEquals(-1, input.read())
                        } catch (_: SocketException) {
                        }
                    }
                }
                val url = "http://127.0.0.1:${server.localPort}/stall-body"
                val pending = async {
                    OkHttpOAuthHttpClient().execute(
                        request(url, timeoutMs = 15_000).copy(method = "GET", body = ByteArray(0))
                    )
                }
                withTimeout(5.seconds) {
                    partialResponseSent.await()
                    val cancellation = CancellationException("Login cancelled")
                    pending.cancel(cancellation)
                    assertEquals(
                        cancellation.message,
                        assertFailsWith<CancellationException> { pending.await() }.message
                    )
                    peer.await()
                }
            }
        }
    }

    @Test
    fun `connection failure surfaces as IOException`() {
        MockWebServer().use { server ->
            server.start()
            val url = server.url("/gone").toString()
            server.shutdown()
            assertFailsWith<IOException> {
                runBlocking { OkHttpOAuthHttpClient().execute(request(url)) }
            }
        }
    }

    @Test
    fun `toString redacts bodies`() {
        val req = request("https://openrouter.ai/")
        assertTrue("code" !in req.toString())
        assertTrue("body=<12 bytes>" in req.toString())
        val res = OAuthHttpResponse(200, emptyMap(), "secret-key".toByteArray())
        assertTrue("secret-key" !in res.toString())
        assertTrue("body=<10 bytes>" in res.toString())
    }

    @Test
    fun `toString redacts URL query, fragment, and user-info secrets`() {
        val secret = "or-v1-supersecret"
        val url =
            "https://openrouter.ai/api/v1/auth/keys?code=$secret&token=abc123#frag-$secret"
        val request = OAuthHttpRequest("POST", url, emptyMap(), ByteArray(0), 30_000)
        val rendered = request.toString()

        assertTrue(secret !in rendered)
        assertTrue("abc123" !in rendered)
        assertTrue("frag-" !in rendered)
        assertTrue("url=https://openrouter.ai/api/v1/auth/keys" in rendered)

        val withUserInfo = OAuthHttpRequest(
            "POST",
            "https://user:pass123@openrouter.ai/api/v1/auth/keys",
            emptyMap(),
            ByteArray(0),
            30_000
        )
        assertTrue("pass123" !in withUserInfo.toString())
        assertTrue("user:pass123@" !in withUserInfo.toString())
        assertTrue("url=https://openrouter.ai/api/v1/auth/keys" in withUserInfo.toString())

        val ported = OAuthHttpRequest(
            "POST",
            "http://127.0.0.1:8080/callback?code=$secret",
            emptyMap(),
            ByteArray(0),
            30_000
        )
        assertTrue("url=http://127.0.0.1:8080/callback" in ported.toString())
        assertTrue(secret !in ported.toString())

        val garbage = OAuthHttpRequest("POST", "not a url at all", emptyMap(), ByteArray(0), 30_000)
        assertTrue("url=<redacted-url>" in garbage.toString())
    }
}
