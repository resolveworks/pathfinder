package works.resolve.pathfinder.tools.webfetch

import okhttp3.HttpUrl
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull

internal enum class DocumentKind { HTML, TEXT, PDF, IMAGE, UNKNOWN, UNSUPPORTED }

enum class TextFormat { MARKDOWN, PLAIN, PREFORMATTED }

/** Raw file hosts often serve Markdown and source files as text/plain. */
internal fun textFormat(type: MediaType, url: HttpUrl): TextFormat = when (type.subtype) {
    "markdown", "x-markdown" -> TextFormat.MARKDOWN

    "plain" -> when (url.pathSegments.last().substringAfterLast('.', "").lowercase()) {
        "md", "markdown", "mdown" -> TextFormat.MARKDOWN

        "json", "xml", "csv", "yaml", "yml", "toml", "css", "html", "js", "ts", "jsx", "tsx",
        "kt", "kts", "java", "py", "rb", "go", "rs", "c", "h", "cpp", "cs", "sh", "sql", "swift" ->
            TextFormat.PREFORMATTED

        else -> TextFormat.PLAIN
    }

    else -> TextFormat.PREFORMATTED
}

internal fun classifyContentType(contentType: String?): DocumentKind {
    if (contentType.isNullOrBlank()) return DocumentKind.UNKNOWN
    val mime = contentType.trim().toMediaTypeOrNull() ?: return DocumentKind.UNSUPPORTED
    val type = mime.type
    val subtype = mime.subtype
    return when {
        type == "text" && subtype == "html" -> DocumentKind.HTML

        type == "application" && subtype == "xhtml+xml" -> DocumentKind.HTML

        type == "application" && subtype == "pdf" -> DocumentKind.PDF

        subtype == "octet-stream" || subtype == "unknown" || subtype == "*" -> DocumentKind.UNKNOWN

        StillImageFormat.fromMimeType("$type/$subtype") != null -> DocumentKind.IMAGE

        (type == "application" || type == "text") &&
            (subtype == "xml" || subtype.endsWith("+xml")) -> DocumentKind.TEXT

        subtype == "xsl" || subtype == "xml-external-parsed-entity" -> DocumentKind.UNSUPPORTED

        type == "text" || (type == "application" && subtype == "json") ||
            subtype.endsWith("+json") -> DocumentKind.TEXT

        else -> DocumentKind.UNSUPPORTED
    }
}

internal fun classifyNavigationResponse(
    url: String,
    status: Int,
    isErrorPage: Boolean,
    didCommit: Boolean,
    contentType: String?
): DocumentKind {
    if (status >= 100 && status !in 200..299) {
        throw WebFetchException("Failed to load $url: HTTP $status")
    }
    if (isErrorPage || status !in 200..299) {
        throw WebFetchException("Navigation failed for $url")
    }
    if (status == 204 || status == 205) {
        throw WebFetchException("No content at $url: HTTP $status")
    }
    return when (val kind = classifyContentType(contentType)) {
        DocumentKind.TEXT, DocumentKind.PDF, DocumentKind.IMAGE -> kind

        DocumentKind.HTML, DocumentKind.UNKNOWN -> {
            if (!didCommit) {
                throw WebFetchException(
                    "Unsupported content at $url: navigation did not produce a readable document"
                )
            }
            kind
        }

        DocumentKind.UNSUPPORTED ->
            throw WebFetchException("Unsupported content type at $url: $contentType")
    }
}

internal fun inferDocumentKind(contentType: String, isViewer: Boolean): DocumentKind =
    when (val kind = classifyContentType(contentType)) {
        DocumentKind.HTML, DocumentKind.TEXT -> if (isViewer) DocumentKind.UNKNOWN else kind
        else -> DocumentKind.UNKNOWN
    }
