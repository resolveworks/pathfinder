package works.resolve.pathfinder.ai.transport

import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy

class OkHttpTransportTest {

    private fun transport() = OkHttpTransport()

    private fun request(server: MockWebServer, body: String = """{"x":1}""") = TransportRequest(
        url = server.url("/v1/chat/completions").toString(),
        bearerToken = "secret-token",
        headers = mapOf("Accept" to "text/event-stream"),
        body = body.toByteArray(),
        timeoutMs = 10_000
    )

    @Test
    fun `posts json body with bearer auth and receives sse events`() {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody("data: {\"a\":1}\r\n\r\ndata: [DONE]\r\n\r\n")
        )
        server.start()
        val events = runBlocking {
            val response = transport().post(request(server))
            assertEquals(200, response.status)
            assertEquals("text/event-stream", response.header("Content-Type"))
            response.events.toList()
        }
        assertEquals(listOf("""{"a":1}""", "[DONE]"), events.map { it.data })

        val recorded = server.takeRequest()
        assertEquals("/v1/chat/completions", recorded.path)
        assertEquals("POST", recorded.method)
        assertEquals("Bearer secret-token", recorded.getHeader("Authorization"))
        assertEquals("application/json", recorded.getHeader("Content-Type"))
        assertEquals("""{"x":1}""", recorded.body.readUtf8())
        server.shutdown()
    }

    @Test
    fun `reads multiline fragmented UTF-8 SSE with mixed delimiters`() {
        val server = MockWebServer()
        val body = "\uFEFF: comment\revent: update\r\ndata: å🌱\ndata: line2\r\rdata: second\n\n"
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setChunkedBody(body, 1)
        )
        server.start()
        val events = runBlocking { transport().post(request(server)).events.toList() }
        assertEquals(
            listOf(
                SseEvent(
                    "å🌱\nline2",
                    "update",
                    listOf(": comment", "event: update", "data: å🌱", "data: line2")
                ),
                SseEvent("second", raw = listOf("data: second"))
            ),
            events
        )
        server.shutdown()
    }

    @Test
    fun `non-2xx surfaces as ProviderHttpException with full body and headers`() {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(429)
                .setHeader("Retry-After-Ms", "1200")
                .setBody("x".repeat(10_000))
        )
        server.start()
        val error = assertFailsWith<ProviderHttpException> {
            runBlocking { transport().post(request(server)) }
        }
        assertEquals(429, error.status)
        assertEquals("1200", error.header("retry-after-ms"))
        // The transport captures the whole body like pi's `response.text()`;
        // truncation for display is the error-body normalizer's job.
        assertEquals("x".repeat(10_000), error.body)
        assertTrue(works.resolve.pathfinder.ai.utils.ProviderRetry().isRetryable(error))
        server.shutdown()
    }

    @Test
    fun `connection failure surfaces as retryable NetworkException`() {
        val server = MockWebServer()
        server.start()
        val url = server.url("/x").toString()
        server.shutdown()
        val error = assertFailsWith<NetworkException> {
            runBlocking {
                transport().post(
                    TransportRequest(
                        url = url,
                        bearerToken = "k",
                        body = ByteArray(0),
                        timeoutMs = 5_000
                    )
                )
            }
        }
        assertEquals("fetch failed", error.message)
        assertTrue(works.resolve.pathfinder.ai.utils.ProviderRetry().isRetryable(error))
    }

    @Test
    fun `cancelling event collection closes the connection promptly`() {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody("data: one\n\n")
                .setSocketPolicy(SocketPolicy.KEEP_OPEN)
        )
        server.start()
        runBlocking {
            val response = transport().post(request(server))
            val first = withTimeout(5_000) { response.events.first() }
            assertEquals("one", first.data)
            val remaining = withTimeout(2_000) { response.events.toList() }
            assertTrue(remaining.isEmpty(), "stream must be closed after collection stops")
        }
        server.shutdown()
    }

    @Test
    fun `cancelling post before headers cancels the call`() {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setSocketPolicy(SocketPolicy.NO_RESPONSE)
        )
        server.start()
        runBlocking {
            // Run on IO so blocking takeRequest below doesn't starve the
            // runBlocking event loop this coroutine would otherwise share.
            val job = launch(Dispatchers.IO) {
                transport().post(request(server))
            }
            // Deterministic barrier: block until the request reaches the server,
            // then cancel while the server is withholding the response.
            assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
            job.cancel()
            withTimeout(2_000) { job.join() }
        }
        server.shutdown()
    }

    @Test
    fun `request headers replace the default Authorization header`() {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody("data: ok\n\n")
        )
        server.start()
        runBlocking {
            transport().post(
                TransportRequest(
                    url = server.url("/v1/chat/completions").toString(),
                    bearerToken = "secret-token",
                    headers = mapOf(
                        "Authorization" to "Basic custom",
                        "cf-aig-authorization" to "Bearer gateway-token"
                    ),
                    body = "{}".toByteArray()
                )
            ).events.toList()
        }
        val recorded = server.takeRequest()
        assertEquals("Basic custom", recorded.getHeader("Authorization"))
        assertEquals("Bearer gateway-token", recorded.getHeader("cf-aig-authorization"))
        server.shutdown()
    }

    @Test
    fun `no auth header when bearer token absent`() {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody("data: ok\n\n")
        )
        server.start()
        runBlocking {
            transport().post(
                TransportRequest(
                    url = server.url("/v1/chat/completions").toString(),
                    bearerToken = null,
                    body = "{}".toByteArray()
                )
            ).events.toList()
        }
        assertNull(server.takeRequest().getHeader("Authorization"))
        server.shutdown()
    }

    @Test
    fun `clean EOF flushes an unterminated terminal SSE frame`() {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse().setChunkedBody("data: one\n\nevent: terminal\rdata: [DONE]", 1)
            )
            val events = runBlocking {
                withTimeout(2_000) { transport().post(request(server)).events.toList() }
            }
            assertEquals(listOf("one", "[DONE]"), events.map { it.data })
            assertEquals("terminal", events.last().name)
        }
    }

    @Test
    fun `provider timeout stops at headers and does not limit reads`(): Unit = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse().setBody("data: ok\n\n").setBodyDelay(750, TimeUnit.MILLISECONDS)
            )
            val response = transport().post(request(server).copy(timeoutMs = 500))
            assertEquals("ok", response.events.first().data)

            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            assertFailsWith<NetworkException> {
                withTimeout(2_000) { transport().post(request(server).copy(timeoutMs = 100)) }
            }
        }
    }

    @Test
    fun `ending collection early cancels a throttled body instead of waiting for EOF`() =
        runBlocking {
            MockWebServer().use { server ->
                server.enqueue(
                    MockResponse().setBody(
                        "data: x\n\n".repeat(512)
                    ).throttleBody(16, 50, TimeUnit.MILLISECONDS)
                )
                assertEquals(
                    "x",
                    withTimeout(2_000) { transport().post(request(server)).events.first().data }
                )
            }
        }
}
