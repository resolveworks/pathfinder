package works.resolve.pathfinder.ai.transport

import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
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
    fun `a slow SSE collector pauses body reads`() = runTest {
        MockWebServer().use { server ->
            // Two frames before enough padding to require more than one reader chunk.
            server.enqueue(
                MockResponse().setBody(
                    "data: first\n\ndata: second\n\n: ${"x".repeat(32_768)}\n\ndata: third"
                )
            )
            val observed = CallEvents()
            val client = OkHttpClient.Builder().eventListener(observed).build()
            val transport = OkHttpTransport(client, StandardTestDispatcher(testScheduler))
            val response = transport.post(request(server).copy(timeoutMs = null))
            val resumeCollector = CompletableDeferred<Unit>()
            val collected = mutableListOf<String>()
            val collector = launch {
                response.events.collect {
                    collected += it.data
                    if (collected.size == 1) resumeCollector.await()
                }
            }
            testScheduler.runCurrent()
            assertEquals(listOf("first"), collected)
            assertFalse(observed.bodyEnded.get())

            resumeCollector.complete(Unit)
            collector.join()
            assertEquals(listOf("first", "second", "third"), collected)
            assertTrue(observed.bodyEnded.get())
        }
    }

    @Test
    fun `truncated SSE body delivers completed frames then a network error`(): Unit = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse().setBody("data: first\n\ndata: " + "x".repeat(32_768))
                    .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
            )
            val collected = mutableListOf<SseEvent>()
            val error = assertFailsWith<NetworkException> {
                withTimeout(3_000) { transport().post(request(server)).events.toList(collected) }
            }
            assertEquals(listOf("first"), collected.map { it.data })
            assertEquals("terminated", error.message)
            assertIs<IOException>(error.cause)
        }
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
    fun `truncated HTTP error retains status and body read failure separately`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse().setResponseCode(429).setHeader("Retry-After-Ms", "1200")
                    .setBody("too many requests")
                    .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
            )
            val observed = CallEvents()
            val client = OkHttpClient.Builder().eventListener(observed).build()
            val error = assertFailsWith<ProviderHttpException> {
                withTimeout(3_000) { OkHttpTransport(client).post(request(server)) }
            }
            assertEquals(429, error.status)
            assertEquals("1200", error.header("retry-after-ms"))
            assertNull(error.body)
            assertEquals("429 terminated", error.message)
            val failure = assertIs<NetworkException>(error.cause)
            assertEquals("terminated", failure.message)
            assertIs<IOException>(failure.cause)
            assertTrue(observed.released.get())
        }
    }

    @Test
    fun `cancelling while reading an HTTP error cancels the call and propagates cancellation`() =
        runBlocking {
            MockWebServer().use { server ->
                server.enqueue(
                    MockResponse().setResponseCode(503).setBody("x".repeat(16_384))
                        .throttleBody(1024, 500, TimeUnit.MILLISECONDS)
                )
                val observed = CallEvents()
                val client = OkHttpClient.Builder().eventListener(observed).build()
                val reader = async { OkHttpTransport(client).post(request(server)) }
                withTimeout(3_000) { observed.firstBodyRead.await() }
                reader.cancel(CancellationException("caller cancelled"))
                val failure = assertFailsWith<CancellationException> {
                    withTimeout(3_000) { reader.await() }
                }
                assertEquals("caller cancelled", failure.message)
                assertTrue(observed.canceled.get())
                assertTrue(observed.released.get())
            }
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
    fun `headers hook precedes the error body and outlives the deadline`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse().setResponseCode(401).setBody("unauthorized")
                    .setBodyDelay(750, TimeUnit.MILLISECONDS)
            )
            val observed = CallEvents()
            val transport = OkHttpTransport(OkHttpClient.Builder().eventListener(observed).build())
            var hooks = 0
            val error = assertFailsWith<ProviderHttpException> {
                withTimeout(3_000) {
                    transport.post(request(server).copy(timeoutMs = 500)) {
                        hooks++
                        assertEquals(401, it.status)
                        assertFalse(observed.firstBodyRead.isCompleted)
                        delay(600)
                        assertFalse(observed.firstBodyRead.isCompleted)
                    }
                }
            }
            assertEquals(1, hooks)
            assertEquals("unauthorized", error.body)
            assertTrue(observed.firstBodyRead.isCompleted)
        }
    }

    @Test
    fun `throwing from the headers hook cancels both success and error responses`() = runBlocking {
        MockWebServer().use { server ->
            for (status in listOf(200, 401)) {
                server.enqueue(MockResponse().setResponseCode(status).setBody("ignored"))
                val observed = CallEvents()
                val client = OkHttpClient.Builder().eventListener(observed).build()
                val transport = OkHttpTransport(client)
                val failure = IllegalStateException("hook rejected response")
                val error = assertFailsWith<IllegalStateException> {
                    transport.post(request(server)) {
                        assertEquals(status, it.status)
                        assertFalse(observed.firstBodyRead.isCompleted)
                        throw failure
                    }
                }
                assertSame(failure, error)
                assertTrue(observed.canceled.get())
                assertTrue(observed.released.get())
            }
        }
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
            val timeout = assertFailsWith<ResponseHeadersTimeoutException> {
                withTimeout(2_000) {
                    transport().post(request(server).copy(timeoutMs = 100)) {
                        error("no response headers")
                    }
                }
            }
            assertEquals(100L, timeout.timeoutMs)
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
                val observed = CallEvents()
                val client = OkHttpClient.Builder().eventListener(observed).build()
                val transport = OkHttpTransport(client)
                assertEquals(
                    "x",
                    withTimeout(2_000) { transport.post(request(server)).events.first().data }
                )
                assertTrue(observed.canceled.get())
                assertTrue(observed.released.get())
            }
        }

    private class CallEvents : EventListener() {
        val firstBodyRead = CompletableDeferred<Unit>()
        val bodyEnded = AtomicBoolean()
        val canceled = AtomicBoolean()
        val released = AtomicBoolean()

        override fun responseBodyStart(call: Call) {
            firstBodyRead.complete(Unit)
        }

        override fun responseBodyEnd(call: Call, byteCount: Long) {
            bodyEnded.set(true)
        }

        override fun canceled(call: Call) {
            canceled.set(true)
        }

        override fun connectionReleased(call: Call, connection: okhttp3.Connection) {
            released.set(true)
        }
    }
}
