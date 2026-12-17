package works.resolve.pathfinder.tools.webfetch

import java.io.File
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import okhttp3.Call
import okhttp3.Dispatcher
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import okio.GzipSink
import okio.buffer
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import works.resolve.pathfinder.ai.ImageContent

class DocumentBodyReaderTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val server = MockWebServer().apply { start() }

    @AfterTest
    fun tearDown() = server.shutdown()

    @Test
    fun `negotiated Markdown is returned from the first GET without a browser or another request`() =
        runTest {
            val markdown = "# Title\n\n**Body**\n"
            server.enqueue(document("text/markdown; charset=utf-8", markdown))

            val result = reader().read(url())

            assertEquals(PageContent.Text(url(), null, markdown, 200), result)
            assertEquals(1, server.requestCount)
            val request = server.takeRequest()
            assertEquals("GET", request.method)
            assertEquals("text/markdown, text/html;q=0.9, */*;q=0.1", request.getHeader("Accept"))
        }

    @Test
    fun `HTML and ambiguous types defer to the browser even at a file URL`() = runTest {
        for (type in listOf(
            "text/html",
            "application/xhtml+xml",
            "application/octet-stream",
            null
        )) {
            val response = MockResponse().setBody("<html>Not the rendered page</html>")
            if (type != null) response.setHeader("Content-Type", type)
            server.enqueue(response)

            assertNull(reader().read(url("/paper.pdf")), type)
        }
    }

    @Test
    fun `only negotiation and access failures defer to the browser on the first GET`() = runTest {
        for (status in listOf(401, 403, 406, 415, 503)) {
            server.enqueue(document("text/markdown", "error").setResponseCode(status))
            assertNull(reader().read(url()), "HTTP $status")
        }
        for (status in listOf(204, 205, 404, 429, 500)) {
            server.enqueue(
                MockResponse().setResponseCode(status).setHeader("Content-Type", "text/html")
            )
            val error = assertFailsWith<WebFetchException> { reader().read(url()) }
            assertContains(error.message.orEmpty(), "HTTP $status")
        }
    }

    @Test
    fun `a file identified by the browser does not renegotiate or fall back again`() = runTest {
        server.enqueue(document("text/html", "error").setResponseCode(406))

        val error = assertFailsWith<WebFetchException> { reader().read(url(), DocumentKind.PDF) }

        assertContains(error.message.orEmpty(), "HTTP 406")
        assertNull(server.takeRequest().getHeader("Accept"))
    }

    @Test
    fun `GET uses the redirected URL and status and preserves charset and whitespace`() = runTest {
        val text = "  café\r\n\t# literal  \n\n"
        server.enqueue(redirectTo("/final.txt"))
        server.enqueue(
            MockResponse().setResponseCode(203)
                .setHeader("Content-Type", "text/plain; charset=ISO-8859-1")
                .setBody(Buffer().write(text.toByteArray(Charsets.ISO_8859_1)))
        )

        val result = reader().read(url("/start"))

        assertEquals(
            PageContent.Text(url("/final.txt"), null, text, 203, TextFormat.PLAIN),
            result
        )
        for (path in listOf("/start", "/final.txt")) {
            val request = server.takeRequest(1, SECONDS)!!
            assertEquals(path, request.path)
            assertEquals("GET", request.method)
            assertNull(request.getHeader("Cookie"))
            assertNull(request.getHeader("Authorization"))
        }
    }

    @Test
    fun `HTTP error uses the final URL and status without extracting the error body`() = runTest {
        server.enqueue(redirectTo("/gone"))
        server.enqueue(document("application/pdf", "error").setResponseCode(410))

        val error = assertFailsWith<WebFetchException> { reader().read(url(), DocumentKind.PDF) }

        assertContains(error.message.orEmpty(), "${url("/gone")}: HTTP 410")
        assertTempEmpty()
    }

    @Test
    fun `an HTML login redirect fails the PDF GET`() = runTest {
        server.enqueue(redirectTo("/login"))
        server.enqueue(document("text/html", "<html>Login</html>"))

        val error = assertFailsWith<WebFetchException> { reader().read(url(), DocumentKind.PDF) }

        assertContains(error.message.orEmpty(), "${url("/login")} (HTTP 200)")
        assertContains(error.message.orEmpty(), "text/html")
        assertTempEmpty()
    }

    @Test
    fun `the GET must explicitly identify the expected kind`() = runTest {
        for (type in listOf(null, "application/octet-stream", "application/pdf")) {
            val response = MockResponse().setBody("ordinary text")
            if (type != null) response.setHeader("Content-Type", type)
            server.enqueue(response)

            val error =
                assertFailsWith<WebFetchException> { reader().read(url(), DocumentKind.TEXT) }

            assertContains(error.message.orEmpty(), type ?: "missing Content-Type")
        }
    }

    @Test
    fun `a non HTTP redirect does not produce document content`() = runTest {
        server.enqueue(redirectTo("file:///somewhere/document.txt"))

        val error = assertFailsWith<WebFetchException> { reader().read(url(), DocumentKind.TEXT) }

        assertContains(error.message.orEmpty(), "${url()}: HTTP 302")
    }

    @Test
    fun `text rendering follows the final response type with a filename hint only for plain text`() =
        runTest {
            for ((path, type, expected) in listOf(
                Triple("/doc", "text/markdown; charset=utf-8", TextFormat.MARKDOWN),
                Triple("/README.MD?raw=true", "text/plain", TextFormat.MARKDOWN),
                Triple("/doc.txt", "text/plain", TextFormat.PLAIN),
                Triple("/Main.kt", "text/plain", TextFormat.PREFORMATTED),
                Triple("/doc.md", "application/problem+json", TextFormat.PREFORMATTED),
                Triple("/doc.md", "text/javascript", TextFormat.PREFORMATTED)
            )) {
                server.enqueue(redirectTo(path))
                server.enqueue(document(type, "# Title"))
                val result = assertIs<PageContent.Text>(reader().read(url()))
                assertEquals(expected, result.format, path)
                assertEquals("# Title", result.content)
            }
        }

    @Test
    fun `JSON is returned literally with at most one code unit beyond the output budget`() =
        runTest {
            val prefix = "  [\"" + "€".repeat(MAX_CONTENT_CHARS)
            server.enqueue(document("application/json", "$prefix\"]  \n"))

            val result = assertIs<PageContent.Text>(reader().read(url()))

            assertEquals(prefix.take(MAX_CONTENT_CHARS + 1), result.content)
            assertEquals(TextFormat.PREFORMATTED, result.format)
        }

    @Test
    fun `XML is passed through as literal text without expanding entities`() = runTest {
        val xml = "<?xml version=\"1.0\"?>\n<!DOCTYPE rss [<!ENTITY item 'example'>]>\n" +
            "<rss><item>&item;</item></rss>\n"
        server.enqueue(document("application/rss+xml", xml))

        assertEquals(
            PageContent.Text(url(), null, xml, 200, TextFormat.PREFORMATTED),
            reader().read(url())
        )
    }

    @Test
    fun `image GET returns the original bytes with the final URL status and MIME type`() = runTest {
        val png = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGP4z8AAAAMBAQDJ/pLv" +
            "AAAAAElFTkSuQmCC"
        server.enqueue(redirectTo("/final.png"))
        server.enqueue(
            MockResponse().setResponseCode(203)
                .setHeader("Content-Type", "Image/PNG; x=y")
                .setBody(Buffer().write(Base64.getDecoder().decode(png)))
        )

        val result = assertIs<PageContent.Image>(reader().read(url()))

        assertEquals(url("/final.png"), result.url)
        assertEquals(203, result.httpStatus)
        assertEquals(ImageContent(data = png, mimeType = "image/png"), result.image)
        assertTempEmpty()
    }

    @Test
    fun `image GET rejects unsupported media types and mismatched bodies`() = runTest {
        server.enqueue(document("image/gif", "GIF89a"))
        server.enqueue(document("image/png", "<html>Not an image</html>"))

        val wrongType =
            assertFailsWith<WebFetchException> { reader().read(url()) }
        val wrongBody =
            assertFailsWith<WebFetchException> { reader().read(url(), DocumentKind.IMAGE) }
        assertContains(wrongType.message.orEmpty(), "image/gif")
        assertContains(wrongBody.message.orEmpty(), "Expected a still image/png image")
    }

    @Test
    fun `image cap applies to declared length and to a streamed decoded body`() = runTest {
        val gzip = Buffer()
        GzipSink(gzip).buffer().use { sink ->
            val mib = ByteArray(1024 * 1024)
            repeat(5) { sink.write(mib) }
            sink.writeByte(0)
        }
        server.enqueue(document("image/png", "").setHeader("Content-Length", 6 * 1024 * 1024))
        server.enqueue(
            MockResponse().setHeader("Content-Type", "image/png")
                .setHeader("Content-Encoding", "gzip")
                .setChunkedBody(gzip, 8192)
        )

        repeat(2) {
            val error =
                assertFailsWith<WebFetchException> { reader().read(url(), DocumentKind.IMAGE) }
            assertContains(error.message.orEmpty(), "5 MiB fetch cap")
        }
    }

    @Test
    fun `a stateful decoder that produces no characters still has a byte cap`() = runTest {
        val shiftToAscii = "\u001b(B"
        server.enqueue(document("text/plain; charset=ISO-2022-JP", shiftToAscii.repeat(400_000)))

        val error = assertFailsWith<WebFetchException> { reader().read(url(), DocumentKind.TEXT) }

        assertContains(error.message.orEmpty(), "byte fetch cap")
    }

    @Test
    fun `PDF extraction reads the private spool and returns literal bounded text`() = runTest {
        val body = "%PDF-1.7\n..."
        val text = "  # literal\n" + "x".repeat(MAX_CONTENT_CHARS)
        server.enqueue(redirectTo("/final.pdf"))
        server.enqueue(document("application/pdf", body))
        val reader = reader(extract = { finalUrl, file ->
            assertEquals(url("/final.pdf"), finalUrl)
            assertEquals(temp.root, file.parentFile)
            assertEquals(body, file.readText())
            text
        })

        val result = reader.read(url())

        assertEquals(
            PageContent.Text(
                url("/final.pdf"),
                null,
                text.take(MAX_CONTENT_CHARS + 1),
                200,
                TextFormat.PLAIN
            ),
            result
        )
        assertTempEmpty()
    }

    @Test
    fun `PDF cap applies to declared length and to a streamed decoded body`() = runTest {
        server.enqueue(
            document("application/pdf", "").setHeader("Content-Length", 26 * 1024 * 1024)
        )
        val gzip = Buffer()
        GzipSink(gzip).buffer().use { sink ->
            val mib = ByteArray(1024 * 1024)
            repeat(25) { sink.write(mib) }
            sink.writeByte(0)
        }
        server.enqueue(
            MockResponse().setHeader("Content-Type", "application/pdf")
                .setHeader("Content-Encoding", "gzip")
                .setChunkedBody(gzip, 8192)
        )

        repeat(2) {
            val error =
                assertFailsWith<WebFetchException> { reader().read(url(), DocumentKind.PDF) }
            assertContains(error.message.orEmpty(), "25 MiB fetch cap")
            assertTempEmpty()
        }
    }

    @Test
    fun `whole call deadline still applies after headers`() = runTest {
        var configuredTimeoutNanos = 0L
        val receivedHeaders = CompletableDeferred<Unit>()
        val client = OkHttpClient.Builder()
            .readTimeout(0, MILLISECONDS)
            .eventListener(object : EventListener() {
                override fun callStart(call: Call) {
                    configuredTimeoutNanos = call.timeout().timeoutNanos()
                    call.timeout().timeout(750, MILLISECONDS)
                }

                override fun responseHeadersEnd(call: Call, response: Response) {
                    receivedHeaders.complete(Unit)
                }
            }).build()
        server.enqueue(document("text/plain", "delayed").setBodyDelay(2, SECONDS))

        val error =
            assertFailsWith<WebFetchException> { reader(client).read(url(), DocumentKind.TEXT) }

        assertTrue(receivedHeaders.isCompleted)
        assertContains(error.message.orEmpty(), "Timed out fetching ${url()} (HTTP 200)")
        assertEquals(SECONDS.toNanos(30), configuredTimeoutNanos)
        assertEquals(0, client.callTimeoutMillis)
    }

    @Test
    fun `cancellation aborts PDF body IO and removes the partial file`() = runTest {
        val bodyStarted = CompletableDeferred<Call>()
        val idle = CompletableDeferred<Unit>()
        val client = OkHttpClient.Builder()
            .dispatcher(Dispatcher().apply { idleCallback = Runnable { idle.complete(Unit) } })
            .eventListener(object : EventListener() {
                override fun responseBodyStart(call: Call) {
                    bodyStarted.complete(call)
                }
            }).build()
        server.enqueue(document("application/pdf", "x".repeat(8193)).throttleBody(8192, 2, SECONDS))
        val fetch = async { reader(client).read(url(), DocumentKind.PDF) }
        val call = bodyStarted.await()
        assertEquals(1, temp.root.listFiles()!!.size)

        fetch.cancelAndJoin()

        assertTrue(call.isCanceled())
        idle.await()
        assertTempEmpty()
    }

    @Test
    fun `cancellation before resumption removes an already downloaded PDF`() = runTest {
        val idle = CountDownLatch(1)
        val client = OkHttpClient.Builder()
            .dispatcher(Dispatcher().apply { idleCallback = Runnable { idle.countDown() } })
            .build()
        val fetch =
            async(start = CoroutineStart.UNDISPATCHED) {
                reader(client).read(url(), DocumentKind.PDF)
            }
        // Hold the response until fetch has suspended, then keep the test dispatcher
        // from delivering the resume until the callback has relinquished the file.
        server.enqueue(document("application/pdf", "ready"))
        assertTrue(idle.await(5, SECONDS))
        assertEquals(1, temp.root.listFiles()!!.size)

        fetch.cancelAndJoin()

        assertTempEmpty()
    }

    @Test
    fun `cancellation during extraction removes the PDF`() = runTest {
        val extracting = CompletableDeferred<Unit>()
        server.enqueue(document("application/pdf", "ready"))
        val reader = reader(extract = { _, file ->
            assertTrue(file.exists())
            extracting.complete(Unit)
            awaitCancellation()
        })
        val fetch = async { reader.read(url(), DocumentKind.PDF) }
        extracting.await()

        fetch.cancelAndJoin()

        assertTempEmpty()
    }

    private fun reader(
        client: OkHttpClient = OkHttpClient(),
        extract: suspend (String, File) -> String = { _, _ -> error("Unexpected PDF extraction") }
    ) = DocumentBodyReader(temp.root, client, extract)

    private fun url(path: String = "/doc"): String = server.url(path).toString()

    private fun redirectTo(path: String): MockResponse =
        MockResponse().setResponseCode(302).setHeader("Location", path)

    private fun document(type: String, body: String): MockResponse =
        MockResponse().setHeader("Content-Type", type).setBody(body)

    private fun assertTempEmpty() = assertEquals(emptyList(), temp.root.listFiles()!!.toList())
}
