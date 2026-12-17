package works.resolve.pathfinder.tools.websearch

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import works.resolve.pathfinder.ai.TextContent
import works.resolve.pathfinder.ai.ToolCall
import works.resolve.pathfinder.ai.utils.arr
import works.resolve.pathfinder.ai.utils.string
import works.resolve.pathfinder.ai.utils.validateToolArguments

class WebSearchToolTest {

    private val server = MockWebServer()
    private val client = OkHttpClient()

    private var key: String? = "test-key"

    private fun braveExecutor(): BraveSearchExecutor =
        BraveSearchExecutor(SearchTransport(client), server.url("/").toString().removeSuffix("/"))

    private fun tool(): WebSearchTool = WebSearchTool(
        executor = braveExecutor(),
        credentialFor = { key }
    )

    private fun resultText(result: works.resolve.pathfinder.agent.AgentToolResult): String =
        (result.content.single() as TextContent).text

    private fun args(query: String? = null, freshness: String? = null): JsonObject =
        buildJsonObject {
            query?.let { put("query", it) }
            freshness?.let { put("freshness", it) }
        }

    @AfterTest
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `definition carries chosen name description and schema`() {
        val tool = tool()
        assertEquals("web_search", WebSearchTool.NAME)
        assertEquals("web_search", tool.definition.name)
        assertEquals(
            "Search the web with Brave and return the top results as markdown.",
            tool.definition.description
        )
        val params = tool.definition.parameters as JsonObject
        val required = params["required"].toString()
        assertTrue(required.contains("query"))
        val freshness = (params["properties"] as JsonObject)["freshness"].toString()
        assertTrue(freshness.contains("pd") && freshness.contains("py"))
        assertEquals("Web Search", tool.label)
        assertEquals(1, tool.promptGuidelines.size)
        assertTrue(tool.promptSnippet.contains("Search the web"))
    }

    private fun WebSearchTool.prepare(arguments: JsonObject): JsonObject = validateToolArguments(
        definition,
        ToolCall(id = "t1", name = definition.name, arguments = arguments)
    )

    @Test
    fun `schema validation rejects missing query and coerces mistyped ones`() {
        val tool = tool()
        val missing = assertFailsWith<IllegalArgumentException> { tool.prepare(args()) }
        assertTrue(missing.message!!.contains("query: missing"))
        // pi coerces a numeric query to a string instead of rejecting it.
        assertEquals(
            "5",
            tool.prepare(buildJsonObject { put("query", 5) })["query"]!!.jsonPrimitive.content
        )
        tool.prepare(args(query = "  "))
    }

    @Test
    fun `schema validation rejects invalid freshness and accepts valid ones`() {
        val tool = tool()
        val invalid = assertFailsWith<IllegalArgumentException> {
            tool.prepare(args(query = "q", freshness = "po"))
        }
        assertTrue(
            invalid.message!!.contains("expected one of [\"pd\",\"pw\",\"pm\",\"py\"]")
        )
        for (f in BraveSearchExecutor.FRESHNESS_VALUES) {
            tool.prepare(args(query = "q", freshness = f))
        }
        tool.prepare(args(query = "q"))
    }

    @Test
    fun `sends chosen request shape and headers`() = runBlocking<Unit> {
        server.enqueue(
            MockResponse().setBody("""{"web":{"results":[]}}""")
        )
        tool().execute("t1", tool().prepare(args(query = "kotlin coroutines")), {})

        val recorded = server.takeRequest()
        assertEquals("GET", recorded.method)
        val path = recorded.path!!
        assertTrue(path.startsWith("/res/v1/web/search?"))
        assertTrue(path.contains("q=kotlin+coroutines"))
        assertTrue(path.contains("count=5"))
        assertTrue(!path.contains("extra_snippets"))
        assertTrue(!path.contains("freshness"))
        assertEquals("test-key", recorded.getHeader("X-Subscription-Token"))
        assertEquals("application/json", recorded.getHeader("Accept"))
    }

    @Test
    fun `includes freshness parameter when provided`() = runBlocking<Unit> {
        server.enqueue(MockResponse().setBody("""{"web":{"results":[]}}"""))
        tool().execute("t1", tool().prepare(args(query = "q", freshness = "pw")), {})
        assertTrue(server.takeRequest().path!!.contains("freshness=pw"))
    }

    @Test
    fun `formats results as web_fetch-shaped markdown blocks ignoring extra snippets`() =
        runBlocking<Unit> {
            server.enqueue(
                MockResponse().setBody(
                    """
                {"web":{"results":[
                  {"title":"First","url":"https://a.example","description":"Desc one","extra_snippets":["s1","s2"]},
                  {"title":"Second","url":"https://b.example"},
                  {"title":"Third","url":"https://c.example","description":""}
                ]}}
                    """.trimIndent()
                )
            )
            val result = tool().execute("t1", tool().prepare(args(query = "q")), {})
            assertEquals(
                "## First\n\nSource: https://a.example\n\nDesc one\n\n" +
                    "## Second\n\nSource: https://b.example\n\n" +
                    "## Third\n\nSource: https://c.example",
                resultText(result)
            )
            val hits = (result.details as JsonObject).arr("results")!!
            assertEquals(3, hits.size)
            val first = hits.first() as JsonObject
            assertEquals("First", first.string("title"))
            assertEquals("https://a.example", first.string("url"))
            assertEquals("Desc one", first.string("snippet"))
        }

    @Test
    fun `Brave search with omitted web or empty results returns no matches`() = runBlocking<Unit> {
        for (body in listOf(
            """{"type":"search","query":{"original":"nothing"},"mixed":{"main":[]}}""",
            """{"web":{"results":[]}}"""
        )) {
            server.enqueue(MockResponse().setBody(body))
            val result = tool().execute("t1", tool().prepare(args(query = "nothing")), {})
            assertEquals("No results found for \"nothing\".", resultText(result))
            assertFalse(result.isError)
            assertEquals(0, (result.details as JsonObject).arr("results")?.size)
        }
    }

    @Test
    fun `Brave rejects malformed responses rather than reporting no matches`() = runBlocking<Unit> {
        for (body in listOf("{}", """{"type":"search","web":{}}""")) {
            server.enqueue(MockResponse().setBody(body))
            val malformed = assertFailsWith<IllegalStateException> {
                tool().execute("t2", tool().prepare(args(query = "nothing")), {})
            }
            assertEquals(
                "Brave search response is missing the web.results array",
                malformed.message
            )
        }
    }

    @Test
    fun `Brave returns the first 429 as a tool error without retrying`() = runBlocking<Unit> {
        server.enqueue(MockResponse().setResponseCode(429).setBody("rate limited"))
        server.enqueue(MockResponse().setBody("""{"web":{"results":[]}}"""))
        val result = tool().execute("t1", tool().prepare(args(query = "q")), {})
        assertEquals("Search failed (429): rate limited", resultText(result))
        assertTrue(result.isError)
        assertEquals(1, server.requestCount)
        assertEquals("{}", result.details.toString())
    }

    @Test
    fun `non-2xx body is capped and empty body falls back to status text`() = runBlocking<Unit> {
        server.enqueue(MockResponse().setResponseCode(500).setBody("x".repeat(10_000)))
        var text = resultText(tool().execute("t1", tool().prepare(args(query = "q")), {}))
        assertTrue(text.startsWith("Search failed (500): x"))
        assertTrue(text.length < 5000)
        assertTrue(text.contains("truncated"))

        server.enqueue(MockResponse().setResponseCode(503).setBody(""))
        text = resultText(tool().execute("t2", tool().prepare(args(query = "q")), {}))
        // OkHttp supplies a reason phrase for the status code.
        assertTrue(text.startsWith("Search failed (503): "))
    }

    @Test
    fun `missing api key returns stable message without a request`() = runBlocking<Unit> {
        val tool = tool()
        key = null
        val result = tool.execute("t1", tool.prepare(args(query = "q")), {})
        assertEquals("Error: No Brave Search API key is configured.", resultText(result))
        assertTrue(result.isError)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `network failure throws IOException`() {
        val url = server.url("/").toString().removeSuffix("/")
        server.shutdown()
        val executor = BraveSearchExecutor(SearchTransport(client), url)
        val tool = WebSearchTool(
            executor = executor,
            credentialFor = { key }
        )
        runBlocking {
            assertFailsWith<java.io.IOException> {
                tool.execute("t1", tool.prepare(args(query = "q")), {})
            }
        }
    }

    @Test
    fun `cancellation rethrows CancellationException instead of returning aborted content`() =
        runBlocking<Unit> {
            server.enqueue(
                MockResponse()
                    .setBody("""{"web":{"results":[]}}""")
                    .setHeadersDelay(10, java.util.concurrent.TimeUnit.SECONDS)
            )
            // Run execute on IO so the runBlocking thread can block in takeRequest
            // while the request is dispatched (single-threaded event loop would
            // otherwise never start the call).
            val job = async(Dispatchers.IO) {
                tool().execute("t1", tool().prepare(args(query = "q")), {})
            }
            // Deterministically wait until the request is in flight before canceling.
            assertTrue(server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS) != null)
            job.cancelAndJoin()
            assertTrue(job.isCancelled)
            try {
                job.await()
                kotlin.test.fail("expected CancellationException")
            } catch (_: CancellationException) {
            }
        }
}
