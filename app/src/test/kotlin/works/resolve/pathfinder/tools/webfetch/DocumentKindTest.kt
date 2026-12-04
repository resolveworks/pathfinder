package works.resolve.pathfinder.tools.webfetch

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class DocumentKindTest {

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
    fun `only PDF media type identifies a PDF`() {
        assertKind(DocumentKind.PDF, "application/pdf", "Application/PDF; version=1.7")
    }

    @Test
    fun `XML documents and feeds are read as text`() {
        assertKind(
            DocumentKind.TEXT,
            "text/xml",
            "text/example+xml",
            "Application/XML; charset=utf-8",
            "application/rss+xml",
            "application/atom+xml"
        )
    }

    @Test
    fun `JPEG PNG and WebP can be read as images`() {
        assertKind(DocumentKind.IMAGE, "image/jpeg", "image/png", "Image/WebP; x=y")
    }

    @Test
    fun `other image and non-document types are unsupported`() {
        assertKind(
            DocumentKind.UNSUPPORTED,
            "text/xsl",
            "text/xml-external-parsed-entity",
            "image/svg+xml",
            "image/gif",
            "image/avif",
            "video/mp4",
            "application/javascript",
            "text/"
        )
    }

    @Test
    fun `a PDF text or image response does not need to commit and an HTML response does`() {
        for (committed in listOf(false, true)) {
            assertEquals(DocumentKind.PDF, classify("application/pdf", committed = committed))
            assertEquals(DocumentKind.TEXT, classify("application/json", committed = committed))
            assertEquals(DocumentKind.TEXT, classify("application/xml", committed = committed))
            assertEquals(DocumentKind.IMAGE, classify("image/png", committed = committed))
        }
        assertEquals(DocumentKind.HTML, classify("text/html", committed = true))
        assertFailsWith<WebFetchException> { classify("text/html", committed = false) }
    }

    @Test
    fun `a filename never decides whether a URL is a PDF`() {
        assertEquals(
            DocumentKind.HTML,
            classifyNavigationResponse(
                "https://example.com/letter.pdf",
                200,
                false,
                true,
                "text/html"
            )
        )
        assertEquals(DocumentKind.PDF, classify("application/pdf", committed = false))
    }

    @Test
    fun `HTTP errors and responses without a body never go to the body reader`() {
        for (status in listOf(204, 205, 302, 401, 403, 429, 500)) {
            val error = assertFailsWith<WebFetchException> {
                classify("application/pdf", status = status)
            }
            assertContains(error.message.orEmpty(), "HTTP $status")
        }
        assertFailsWith<WebFetchException> { classify("application/pdf", status = 0) }
        assertFailsWith<WebFetchException> {
            classifyNavigationResponse(
                URL,
                200,
                isErrorPage = true,
                didCommit = true,
                "application/pdf"
            )
        }
    }

    @Test
    fun `missing or generic headers need a committed document to infer a type`() {
        for (type in listOf(
            null,
            "",
            "application/octet-stream",
            "binary/octet-stream",
            "unknown/unknown"
        )) {
            assertEquals(DocumentKind.UNKNOWN, classify(type, committed = true))
            assertFailsWith<WebFetchException> { classify(type, committed = false) }
        }
        assertFailsWith<WebFetchException> { classify("application/zip", committed = true) }
    }

    @Test
    fun `a viewer wrapper or PDF document type does not identify a file`() {
        assertEquals(DocumentKind.HTML, inferDocumentKind("text/html", isViewer = false))
        assertEquals(DocumentKind.TEXT, inferDocumentKind("text/plain", isViewer = false))
        assertEquals(DocumentKind.UNKNOWN, inferDocumentKind("text/html", isViewer = true))
        assertEquals(DocumentKind.UNKNOWN, inferDocumentKind("application/pdf", isViewer = false))
    }

    private fun classify(type: String?, committed: Boolean = false, status: Int = 200) =
        classifyNavigationResponse(URL, status, isErrorPage = false, didCommit = committed, type)

    private fun assertKind(expected: DocumentKind, vararg contentTypes: String) {
        for (contentType in contentTypes) {
            assertEquals(expected, classifyContentType(contentType), contentType)
        }
    }

    private companion object {
        const val URL = "https://example.com/document?id=1"
    }
}
