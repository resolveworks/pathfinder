package works.resolve.pathfinder.tools.websearch

import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest

class SearchExecutorTest {

    private val server = MockWebServer()
    private val baseUrl = server.url("/").toString()
    private val transport = SearchTransport(OkHttpClient())
    private val query = "desert plants"
    private val arguments = JsonObject(emptyMap())

    @AfterTest
    fun tearDown() {
        server.shutdown()
    }

    private fun assertSearchPost(body: String): RecordedRequest {
        val request = assertNotNull(server.takeRequest(1, TimeUnit.SECONDS))
        assertEquals("POST", request.method)
        assertEquals("/search", request.path)
        assertEquals("application/json", request.getHeader("Content-Type")?.substringBefore(';'))
        assertEquals(
            Json.parseToJsonElement(body),
            Json.parseToJsonElement(request.body.readUtf8())
        )
        return request
    }

    @Test
    fun `Tavily posts a search and maps content to snippet`() = runBlocking<Unit> {
        server.enqueue(
            MockResponse().setBody(
                """{"results":[{"title":"Agave","url":"https://plants.example/agave","content":"Fleshy leaves"}]}"""
            )
        )
        val results = TavilySearchExecutor(transport, baseUrl).search(query, arguments, "test-key")

        val request = assertSearchPost("""{"query":"desert plants","max_results":5}""")
        assertEquals("Bearer test-key", request.getHeader("Authorization"))
        assertEquals(
            listOf(SearchResult("Agave", "https://plants.example/agave", "Fleshy leaves")),
            results
        )
    }

    @Test
    fun `Serper posts a search and keeps the five best positions`() = runBlocking<Unit> {
        server.enqueue(
            MockResponse().setBody(
                """
                {"organic":[
                  {"title":"Yucca","link":"https://plants.example/yucca","snippet":"White flowers","position":6},
                  {"title":"Ocotillo","link":"https://plants.example/ocotillo","snippet":"Red flowers","position":3},
                  {"title":"Saguaro","link":"https://plants.example/saguaro","snippet":"Tall cactus","position":1},
                  {"title":"Mesquite","link":"https://plants.example/mesquite","snippet":"Seed pods","position":5},
                  {"title":"Agave","link":"https://plants.example/agave","snippet":"Fleshy leaves","position":2},
                  {"title":"Aloe","link":"https://plants.example/aloe","snippet":"Toothed leaves","position":4}
                ]}
                """.trimIndent()
            )
        )
        val results = SerperSearchExecutor(transport, baseUrl).search(query, arguments, "test-key")

        val request = assertSearchPost("""{"q":"desert plants"}""")
        assertEquals("test-key", request.getHeader("X-API-KEY"))
        assertEquals(
            listOf(
                SearchResult("Saguaro", "https://plants.example/saguaro", "Tall cactus"),
                SearchResult("Agave", "https://plants.example/agave", "Fleshy leaves"),
                SearchResult("Ocotillo", "https://plants.example/ocotillo", "Red flowers"),
                SearchResult("Aloe", "https://plants.example/aloe", "Toothed leaves"),
                SearchResult("Mesquite", "https://plants.example/mesquite", "Seed pods")
            ),
            results
        )
    }

    @Test
    fun `Exa posts a search with text retrieval and maps text to snippet`() = runBlocking<Unit> {
        server.enqueue(
            MockResponse().setBody(
                """{"results":[{"title":"Yucca","url":"https://plants.example/yucca","text":"White flowers"}]}"""
            )
        )
        val results = ExaSearchExecutor(transport, baseUrl).search(query, arguments, "test-key")

        val request = assertSearchPost(
            """{"query":"desert plants","numResults":5,"type":"auto","contents":{"text":true}}"""
        )
        assertEquals("Bearer test-key", request.getHeader("Authorization"))
        assertEquals(
            listOf(SearchResult("Yucca", "https://plants.example/yucca", "White flowers")),
            results
        )
    }

    @Test
    fun `Tavily rejects a non-array results field`() = runBlocking<Unit> {
        server.enqueue(MockResponse().setBody("""{"results":{}}"""))

        val error = assertFailsWith<IllegalStateException> {
            TavilySearchExecutor(transport, baseUrl).search(query, arguments, "test-key")
        }
        assertEquals("Tavily search response is missing the results array", error.message)
    }

    @Test
    fun `Serper rejects an organic result without a link`() = runBlocking<Unit> {
        server.enqueue(MockResponse().setBody("""{"organic":[{"title":"Agave","position":1}]}"""))

        val error = assertFailsWith<IllegalStateException> {
            SerperSearchExecutor(transport, baseUrl).search(query, arguments, "test-key")
        }
        assertEquals("Serper search result 0 is missing a non-blank link", error.message)
    }

    @Test
    fun `Exa rejects a result with a blank title`() = runBlocking<Unit> {
        server.enqueue(
            MockResponse().setBody(
                """{"results":[{"title":" ","url":"https://plants.example/yucca"}]}"""
            )
        )

        val error = assertFailsWith<IllegalStateException> {
            ExaSearchExecutor(transport, baseUrl).search(query, arguments, "test-key")
        }
        assertEquals("Exa search result 0 is missing a non-blank title", error.message)
    }

    @Test
    fun `SearXNG uses the instance base path and only the query and JSON format`() =
        runBlocking<Unit> {
            server.enqueue(MockResponse().setBody("""{"results":[]}"""))
            val instance = SearXNGSearchExecutor.normalizeInstanceUrl(
                " ${server.url("/proxy/searxng/?language=all")} "
            )
            assertEquals(server.url("/proxy/searxng").toString(), instance)
            val searchTerm = "café + tea & cake=1"
            SearXNGSearchExecutor(transport).search(searchTerm, arguments, instance)

            val request = assertNotNull(server.takeRequest(1, TimeUnit.SECONDS))
            val url = assertNotNull(request.requestUrl)
            assertEquals("GET", request.method)
            assertEquals("/proxy/searxng/search", url.encodedPath)
            assertEquals(2, url.querySize)
            assertEquals(searchTerm, url.queryParameter("q"))
            assertEquals("json", url.queryParameter("format"))
        }

    @Test
    fun `SearXNG keeps the first five results in server order`() = runBlocking<Unit> {
        server.enqueue(
            MockResponse().setBody(
                """
                {"results":[
                  {"title":"First","url":"https://a.example","content":"Local news","score":2},
                  {"title":"Second","url":"https://b.example","score":8},
                  {"title":"Third","url":"https://c.example","score":1},
                  {"title":"Fourth","url":"https://d.example","score":6},
                  {"title":"Fifth","url":"https://e.example","score":3},
                  {"title":"Sixth","url":"https://f.example","score":99},
                  null
                ]}
                """.trimIndent()
            )
        )
        val results = SearXNGSearchExecutor(transport).search(query, arguments, baseUrl)
        assertEquals(SearchResult("First", "https://a.example", "Local news"), results.first())
        val titles = results.map { it.title }
        assertEquals(listOf("First", "Second", "Third", "Fourth", "Fifth"), titles)
    }

    @Test
    fun `SearXNG rejects a selected result with a blank url`() = runBlocking<Unit> {
        server.enqueue(
            MockResponse().setBody("""{"results":[{"title":"First","url":" "}]}""")
        )
        val error = assertFailsWith<IllegalStateException> {
            SearXNGSearchExecutor(transport).search(query, arguments, baseUrl)
        }
        assertEquals("SearXNG search result 0 is missing a non-blank url", error.message)
    }
}
