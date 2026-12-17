package works.resolve.pathfinder.tools.webfetch

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.pdf.PdfDocument
import androidx.pdf.PdfPasswordException
import androidx.pdf.SandboxedPdfLoader
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.util.Base64
import java.util.concurrent.TimeUnit.MILLISECONDS
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import works.resolve.pathfinder.ai.ImageContent

internal class DocumentBodyReader(
    private val tempDirectory: File,
    private val client: OkHttpClient,
    private val extractPdf: suspend (url: String, file: File) -> String
) {
    constructor(context: Context, client: OkHttpClient) : this(
        context.cacheDir,
        client,
        { url, file -> extractPdf(context, url, file) }
    )

    /**
     * Returns null for browser navigation. If the browser already identified a file,
     * require that kind and do not negotiate Markdown again.
     */
    suspend fun read(url: String, expectedKind: DocumentKind? = null): PageContent? =
        when (val result = download(url, expectedKind)) {
            null -> null

            is Download.Ready -> result.page

            is Download.Pdf -> try {
                val text = withTimeoutOrNull(EXTRACT_TIMEOUT_MS) {
                    extractPdf(result.url, result.file)
                } ?: throw WebFetchException("Timed out extracting PDF from ${result.url}")
                PageContent.Text(
                    result.url,
                    null,
                    text.take(OUTPUT_LIMIT),
                    result.status,
                    TextFormat.PLAIN
                )
            } finally {
                result.file.delete()
            }
        }

    private sealed interface Download {
        class Ready(val page: PageContent) : Download
        class Pdf(val url: String, val status: Int, val file: File) : Download
    }

    private suspend fun download(url: String, expectedKind: DocumentKind?): Download? =
        suspendCancellableCoroutine { continuation ->
            val target = url.toHttpUrlOrNull()
                ?: throw WebFetchException("Document URL must be HTTP(S)")
            val request = Request.Builder().url(target)
            if (expectedKind == null) {
                request.header("Accept", "text/markdown, text/html;q=0.9, */*;q=0.1")
            }
            val call = client.newCall(request.build())
            val timeout = client.callTimeoutMillis.toLong().takeIf { it > 0 } ?: CALL_TIMEOUT_MS
            call.timeout().timeout(minOf(timeout, CALL_TIMEOUT_MS), MILLISECONDS)
            // Keep the response and all blocking body reads on the callback. Cancellation
            // must still reach the call after headers arrive, when a read may be blocked.
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWithException(fetchFailure(url, e))
                }

                override fun onResponse(call: Call, response: Response) {
                    var download: Download? = null
                    try {
                        response.use { download = readResponse(it, expectedKind) }
                    } catch (e: Exception) {
                        (download as? Download.Pdf)?.file?.delete()
                        val source = "${response.request.url} (HTTP ${response.code})"
                        continuation.resumeWithException(
                            if (e is IOException) fetchFailure(source, e) else e
                        )
                        return
                    }
                    // The caller only owns the temp file once the continuation runs.
                    continuation.resume(download) { _, result, _ ->
                        (result as? Download.Pdf)?.file?.delete()
                    }
                }
            })
        }

    private fun readResponse(response: Response, expectedKind: DocumentKind?): Download? {
        val target = response.request.url
        val url = target.toString()
        val status = response.code
        if (!response.isSuccessful) {
            // A browser may have the right session, or the server may reject negotiation.
            if (expectedKind == null && status in BROWSER_FALLBACK_STATUSES) return null
            throw WebFetchException("Failed to fetch $url: HTTP $status")
        }
        if (status == 204 || status == 205) {
            throw WebFetchException("No content at $url: HTTP $status")
        }
        val type = response.header("Content-Type")
        val kind = classifyContentType(type)
        if (expectedKind != null && kind != expectedKind) {
            val actual = type?.takeIf { it.isNotBlank() } ?: "missing Content-Type"
            throw WebFetchException(
                "Expected $expectedKind at $url (HTTP $status), received $actual"
            )
        }
        val body = response.body
        return when (kind) {
            DocumentKind.HTML, DocumentKind.UNKNOWN -> null

            DocumentKind.TEXT -> {
                val format = textFormat(checkNotNull(body.contentType()), target)
                Download.Ready(PageContent.Text(url, null, readText(body, url), status, format))
            }

            DocumentKind.IMAGE -> Download.Ready(
                PageContent.Image(url, status, readImage(body, url))
            )

            DocumentKind.PDF -> Download.Pdf(url, status, spoolPdf(body, url))

            DocumentKind.UNSUPPORTED -> throw WebFetchException(
                "Unsupported content type at $url: $type"
            )
        }
    }

    private fun readText(body: ResponseBody, url: String): String {
        // Some charsets can consume bytes without producing chars, so the
        // StringBuilder limit alone cannot bound the amount of input read.
        val bounded = object : ForwardingSource(body.source()) {
            private var remaining = MAX_TEXT_BYTES

            override fun read(sink: Buffer, byteCount: Long): Long {
                if (remaining == 0L) {
                    throw WebFetchException(
                        "Text at $url exceeds the $MAX_TEXT_BYTES-byte fetch cap"
                    )
                }
                val count = super.read(sink, minOf(byteCount, remaining))
                if (count > 0) remaining -= count
                return count
            }
        }
        return bounded.buffer().asResponseBody(body.contentType()).charStream().use { reader ->
            buildString {
                val buffer = CharArray(4096)
                while (length < OUTPUT_LIMIT) {
                    val count = reader.read(buffer, 0, minOf(buffer.size, OUTPUT_LIMIT - length))
                    if (count < 0) break
                    append(buffer, 0, count)
                }
            }
        }
    }

    private fun readImage(body: ResponseBody, url: String): ImageContent {
        fun tooLarge() = WebFetchException("Image at $url exceeds the 5 MiB fetch cap")

        val type = body.contentType()
        val format = type?.let { StillImageFormat.fromMimeType("${it.type}/${it.subtype}") }
            ?: throw WebFetchException("Unsupported image type at $url")
        if (body.contentLength() > MAX_IMAGE_BYTES) throw tooLarge()
        val source = body.source()
        if (source.request(MAX_IMAGE_BYTES + 1)) throw tooLarge()
        val bytes = source.readByteArray()
        if (!format.matches(bytes)) {
            throw WebFetchException("Expected a still ${format.mimeType} image at $url")
        }
        return ImageContent(
            data = Base64.getEncoder().encodeToString(bytes),
            mimeType = format.mimeType
        )
    }

    private fun spoolPdf(body: ResponseBody, url: String): File {
        fun tooLarge() = WebFetchException("PDF at $url exceeds the 25 MiB fetch cap")

        if (body.contentLength() > MAX_PDF_BYTES) throw tooLarge()
        val file = File.createTempFile("webfetch", ".pdf", tempDirectory)
        try {
            val input = body.byteStream()
            file.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                var remaining = MAX_PDF_BYTES
                while (true) {
                    val count = input.read(
                        buffer,
                        0,
                        minOf(buffer.size.toLong(), remaining + 1).toInt()
                    )
                    if (count < 0) break
                    if (count > remaining) throw tooLarge()
                    output.write(buffer, 0, count)
                    remaining -= count
                }
            }
            return file
        } catch (e: Throwable) {
            file.delete()
            throw e
        }
    }

    private companion object {
        val BROWSER_FALLBACK_STATUSES = setOf(401, 403, 406, 415, 503)
        const val CALL_TIMEOUT_MS = 30_000L
        const val EXTRACT_TIMEOUT_MS = 30_000L
        const val MAX_PDF_BYTES = 25L * 1024 * 1024
        const val MAX_IMAGE_BYTES = 5L * 1024 * 1024
        const val MAX_TEXT_BYTES = 1024L * 1024

        // The extra code unit tells WebFetchTool to add its truncation marker.
        const val OUTPUT_LIMIT = MAX_CONTENT_CHARS + 1

        fun fetchFailure(source: String, e: IOException) = if (e is InterruptedIOException) {
            WebFetchException("Timed out fetching $source", e)
        } else {
            WebFetchException("Failed to fetch $source", e)
        }

        suspend fun extractPdf(context: Context, url: String, file: File): String = try {
            // Match the loader's dispatcher so its open cannot drop an acquired document
            // on a cancelled dispatcher handoff. Only the extracted string leaves this block.
            withContext(Dispatchers.IO) {
                val loader = SandboxedPdfLoader(context, Dispatchers.IO)
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                    loader.openDocument(Uri.parse(url), pfd).use { it.readBoundedText() }
                }
            }
        } catch (e: PdfPasswordException) {
            throw WebFetchException("PDF at $url requires a password", e)
        } catch (e: IOException) {
            throw WebFetchException("Failed to read PDF at $url", e)
        }

        suspend fun PdfDocument.readBoundedText(): String = buildString {
            for (page in 0 until pageCount) {
                currentCoroutineContext().ensureActive()
                val text = getPageContent(page)?.textContents ?: continue
                if (isNotEmpty()) appendBounded("\n\n")
                for ((index, item) in text.withIndex()) {
                    if (length == OUTPUT_LIMIT) break
                    if (index > 0) appendBounded("\n")
                    appendBounded(item.text)
                }
                if (length == OUTPUT_LIMIT) break
            }
        }

        fun StringBuilder.appendBounded(text: String) {
            append(text, 0, minOf(text.length, OUTPUT_LIMIT - length))
        }
    }
}
