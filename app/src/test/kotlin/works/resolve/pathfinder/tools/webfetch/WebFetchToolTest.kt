package works.resolve.pathfinder.tools.webfetch

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import works.resolve.pathfinder.agent.AgentToolResult
import works.resolve.pathfinder.ai.Content
import works.resolve.pathfinder.ai.ImageContent
import works.resolve.pathfinder.ai.TextContent
import works.resolve.pathfinder.ai.ToolCall
import works.resolve.pathfinder.ai.utils.int
import works.resolve.pathfinder.ai.utils.string
import works.resolve.pathfinder.ai.utils.validateToolArguments

class WebFetchToolTest {

    private var page: PageContent =
        PageContent.Text("https://example.com/", "Example", "Hello world", 200)
    private var error: Exception? = null

    private val tool = WebFetchTool { _ ->
        error?.let { throw it }
        page
    }

    private fun validateArguments(arguments: JsonObject): JsonObject = validateToolArguments(
        tool.definition,
        ToolCall(id = "call-1", name = WebFetchTool.NAME, arguments = arguments)
    )

    private fun resultText(result: AgentToolResult): String =
        (result.content.single() as TextContent).text

    private fun args(url: String? = null): JsonObject = buildJsonObject {
        url?.let { put("url", it) }
    }

    @Test
    fun `definition carries name description and schema`() {
        assertEquals("web_fetch", WebFetchTool.NAME)
        assertEquals("web_fetch", tool.definition.name)
        assertEquals(
            "Fetch webpages, PDFs, XML, plain text, or still JPEG, PNG, or WebP images.",
            tool.definition.description
        )
        val params = tool.definition.parameters as JsonObject
        assertTrue(params["required"].toString().contains("url"))
        assertTrue(
            ((params["properties"] as JsonObject)["url"] as JsonObject)["type"].toString().contains(
                "string"
            )
        )
        assertEquals("Web Fetch", tool.label)
        assertTrue(tool.promptSnippet.contains("specific URL"))
        assertEquals(2, tool.promptGuidelines.size)
    }

    @Test
    fun `schema validation rejects missing url with pi's message`() {
        val error = assertFailsWith<IllegalArgumentException> {
            validateArguments(args())
        }
        assertTrue(error.message!!.startsWith("Validation failed for tool \"web_fetch\""))
        assertTrue(error.message!!.contains("url: missing"))
    }

    @Test
    fun `schema validation coerces a numeric url to a string`() {
        val validated = validateArguments(buildJsonObject { put("url", 3) })
        assertEquals("3", validated["url"]!!.jsonPrimitive.content)
    }

    @Test
    fun `execute rejects invalid non-http and relative urls`() {
        for (url in listOf("not a url", "ftp://example.com/", "/relative/path", "example.com")) {
            assertFailsWith<IllegalArgumentException>("expected rejection of '$url'") {
                runBlocking { tool.execute("call-1", args(url)) {} }
            }
        }
    }

    @Test
    fun `execute accepts absolute http and https urls`() {
        for (url in listOf(
            "https://example.com/",
            "http://example.com/path?q=1",
            "HTTPS://EXAMPLE.COM/"
        )) {
            runBlocking { tool.execute("call-1", args(url)) {} }
        }
    }

    @Test
    fun `execute returns title source and markdown`() = runBlocking {
        val result = tool.execute("call-1", args("https://example.com/")) {}
        assertEquals("# Example\n\nSource: https://example.com/\n\nHello world", resultText(result))
        val details = result.details as JsonObject
        assertEquals(200, details.int("status"))
        assertEquals("Example", details.string("title"))
        assertEquals("MARKDOWN", details.string("format"))
        assertEquals(11, details.int("charCount"))
        assertEquals("Hello world", resultText(result).substring(details.int("bodyStart")!!))
    }

    @Test
    fun `execute returns literal text with the final URL and details`() = runBlocking {
        val requestedUrl = "https://example.com/"
        val finalUrl = "https://example.com/missing"
        val body = "\n  # Heading\n\t{ \"body\": \"*literal* `<tag>&`\" }  \n\n"
        page = PageContent.Text(finalUrl, null, body, 203, TextFormat.PLAIN)

        val result = tool.execute("call-1", args(requestedUrl)) {}
        assertEquals("Source: $finalUrl\n\n$body", resultText(result))
        val details = result.details as JsonObject
        assertEquals(203, details.int("status"))
        assertEquals(finalUrl, details.string("url"))
        assertEquals("PLAIN", details.string("format"))
        assertEquals(body.length, details.int("charCount"))
    }

    @Test
    fun `execute returns a source and an image content block`() = runBlocking {
        val finalUrl = "https://example.com/image.jpeg"
        val image = ImageContent(data = "aW1n", mimeType = "image/jpeg")
        page = PageContent.Image(finalUrl, 203, image)

        val result = tool.execute("call-1", args("https://example.com/")) {}

        assertEquals(listOf<Content>(TextContent("Source: $finalUrl"), image), result.content)
        val details = result.details as JsonObject
        assertEquals(203, details.int("status"))
        assertEquals(finalUrl, details.string("url"))
        assertNull(details.int("charCount"))
    }

    @Test
    fun `execute reports no readable content for a blank body`() = runBlocking {
        for (format in TextFormat.entries) {
            page = PageContent.Text("https://example.com/final", "Empty", "", 200, format)
            val result = tool.execute("call-1", args("https://example.com/")) {}
            assertEquals(
                "No readable content found at https://example.com/final.",
                resultText(result)
            )
            assertEquals(0, (result.details as JsonObject).int("charCount"))
        }
    }

    @Test
    fun `execute preserves whitespace-only literal content`() = runBlocking {
        page =
            PageContent.Text("https://example.com/final", null, " \t\r\n", 200, TextFormat.PLAIN)
        val result = tool.execute("call-1", args("https://example.com/")) {}
        assertEquals("Source: https://example.com/final\n\n \t\r\n", resultText(result))
        assertEquals(0, (result.details as JsonObject).int("charCount"))
    }

    @Test
    fun `execute truncates both oversized markdown and plain text bodies`() = runBlocking {
        val prefix = "  " + "x".repeat(49_997) + "\t"
        for (format in TextFormat.entries) {
            page =
                PageContent.Text("https://example.com/", null, prefix + "omitted", 200, format)
            val result = tool.execute("call-1", args("https://example.com/")) {}
            val text = resultText(result)
            assertEquals(MAX_CONTENT_CHARS, (result.details as JsonObject).int("charCount"))
            assertEquals("Source: https://example.com/\n\n$prefix\n\n[Content truncated]", text)
        }
    }

    @Test
    fun `parseExtraction decodes markdown title and unicode`() {
        val encoded = "{\"title\":\"Título — “quoted”\\nline\"," +
            "\"markdown\":\"# Heading\\n\\nSome *markdown* with \\u00e9 and \\\"quotes\\\"\"}"
        val page = WebViewPageFetcher.parseExtraction(
            "https://example.com/final",
            encoded,
            203
        )
        assertEquals("https://example.com/final", page.url)
        assertEquals(203, page.httpStatus)
        assertEquals("Título — “quoted”\nline", page.title)
        assertEquals("# Heading\n\nSome *markdown* with é and \"quotes\"", page.content)
        assertEquals(TextFormat.MARKDOWN, page.format)
    }

    @Test
    fun `parseExtraction maps absent title to null`() {
        val page = WebViewPageFetcher.parseExtraction(
            "https://example.com/",
            "{\"markdown\":\"Body\"}",
            200
        )
        assertNull(page.title)
        assertEquals("Body", page.content)
    }

    @Test
    fun `parseExtraction surfaces wrapper errors with the requested url`() {
        val e = assertFailsWith<WebFetchException> {
            WebViewPageFetcher.parseExtraction(
                "https://example.com/",
                "{\"error\":\"boom\"}",
                200
            )
        }
        assertEquals("https://example.com/: boom", e.message)
    }

    @Test
    fun `parseExtraction rejects null and null-literal results`() {
        for (encoded in listOf<String?>(null, "null")) {
            assertFailsWith<WebFetchException> {
                WebViewPageFetcher.parseExtraction(
                    "https://example.com/",
                    encoded,
                    200
                )
            }
        }
    }

    @Test
    fun `parseExtraction rejects non-object payloads`() {
        assertFailsWith<WebFetchException> {
            WebViewPageFetcher.parseExtraction(
                "https://example.com/",
                "\"just a string\"",
                200
            )
        }
    }

    @Test
    fun `parseExtraction rejects missing and non-string markdown`() {
        for (encoded in listOf(
            "{\"title\":\"T\"}",
            "{\"markdown\":42}",
            "{\"markdown\":null}",
            "[1,2]"
        )) {
            assertFailsWith<WebFetchException>("expected rejection of $encoded") {
                WebViewPageFetcher.parseExtraction(
                    "https://example.com/",
                    encoded,
                    200
                )
            }
        }
    }

    @Test
    fun `execute propagates fetch failures`() {
        error = WebFetchException("Failed to load https://example.com/")
        assertFailsWith<WebFetchException> {
            runBlocking { tool.execute("call-1", args("https://example.com/")) {} }
        }
    }
}
