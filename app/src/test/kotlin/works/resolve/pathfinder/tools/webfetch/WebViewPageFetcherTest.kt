package works.resolve.pathfinder.tools.webfetch

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import works.resolve.pathfinder.tools.webfetch.WebViewPageFetcher.DocumentKind

class WebViewPageFetcherTest {

    @Test
    fun `only HTML and XHTML use Defuddle`() {
        assertKind(
            DocumentKind.HTML,
            "text/html",
            "application/xhtml+xml",
            "Text/HTML; charset=UTF-8"
        )
    }

    @Test
    fun `plain text and JSON are read as text`() {
        assertKind(
            DocumentKind.TEXT,
            "text/plain",
            "text/plain; charset=utf-8",
            "text/markdown",
            "text/csv",
            "text/css",
            "text/javascript",
            "text/json",
            "application/json",
            "application/problem+json",
            "application/vnd.api+json",
            "model/gltf+json"
        )
    }

    @Test
    fun `XML and non-text types are unsupported`() {
        assertKind(
            DocumentKind.UNSUPPORTED,
            "text/xml",
            "text/xsl",
            "text/xml-external-parsed-entity",
            "text/example+xml",
            "application/xml",
            "application/rss+xml",
            "image/svg+xml",
            "image/png",
            "video/mp4",
            "application/octet-stream",
            "application/javascript",
            "application/pdf",
            "text/",
            ""
        )
    }

    @Test
    fun `text extraction marks plain text and preserves its body without a title`() {
        val encoded = "\"\\n  { \\\"title\\\": \\\"caf\\u00e9 <tag>&\\\" }\\t\\n\\n\""
        val page = WebViewPageFetcher.parseTextExtraction(REQUESTED_URL, FINAL_URL, encoded, 404)
        assertEquals(
            PageContent(
                FINAL_URL,
                null,
                "\n  { \"title\": \"café <tag>&\" }\t\n\n",
                404,
                isPlainText = true
            ),
            page
        )
    }

    @Test
    fun `a rendered empty string is distinct from a missing text representation`() {
        val page = WebViewPageFetcher.parseTextExtraction(REQUESTED_URL, FINAL_URL, "\"\"", 200)
        assertEquals("", page.content)
        for (encoded in listOf(null, "null", "{}", "42", "true")) {
            assertFailsWith<WebFetchException>("expected rejection of $encoded") {
                WebViewPageFetcher.parseTextExtraction(REQUESTED_URL, FINAL_URL, encoded, 200)
            }
        }
    }

    private fun assertKind(expected: DocumentKind, vararg contentTypes: String) {
        for (contentType in contentTypes) {
            assertEquals(expected, WebViewPageFetcher.classifyContentType(contentType), contentType)
        }
    }

    private companion object {
        const val REQUESTED_URL = "https://example.com/"
        const val FINAL_URL = "https://example.com/final"
    }
}
