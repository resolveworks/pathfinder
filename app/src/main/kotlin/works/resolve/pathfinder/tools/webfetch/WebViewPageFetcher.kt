package works.resolve.pathfinder.tools.webfetch

import android.content.Context
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.JavaScriptExecutionException
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import androidx.webkit.WebViewFeature.JS_INJECTION_IN_FRAME_AND_WORLD
import androidx.webkit.WebViewOutcomeReceiver
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import works.resolve.pathfinder.ai.utils.lenientJson

/**
 * [PageFetcher] that renders each page in a throwaway hidden WebView and
 * uses Defuddle for HTML and reads rendered text documents as-is. "Anonymous"
 * means only that fetching runs in the app-owned `web_fetch` WebView profile —
 * kept separate from the default profile a user-facing WebView would share —
 * not network anonymity.
 * Fetches run concurrently, and a fetched page's URL and content are never
 * logged.
 *
 * The app's reader runs in an isolated world that can read the DOM even when
 * CSP sandboxing disables the page's own scripts. The extracted content is
 * still untrusted. Defuddle uses synchronous `parse()` without network-backed
 * extractors.
 */
class WebViewPageFetcher(private val context: Context) : PageFetcher {

    private val defuddleBundle: String by lazy { readDefuddleBundle() }

    override suspend fun fetch(url: String): PageContent =
        withTimeoutOrNull(LOAD_TIMEOUT_MS) { loadInHiddenWebView(url) }
            ?: throw WebFetchException("Timed out loading $url")

    private fun readDefuddleBundle(): String = try {
        context.assets.open(DEFUDDLE_ASSET_PATH).bufferedReader().use { it.readText() }
    } catch (e: Exception) {
        throw WebFetchException("Missing defuddle bundle asset '$DEFUDDLE_ASSET_PATH'", e)
    }

    private suspend fun loadInHiddenWebView(url: String): PageContent =
        withContext(Dispatchers.Main) {
            val webView = WebView(context)
            try {
                // No profile-support fallback: on a WebView without profile
                // support this fails loudly instead of sharing the default
                // profile's cookies and storage.
                WebViewCompat.setProfile(webView, PROFILE_NAME)
                webView.settings.javaScriptEnabled = true
                webView.settings.domStorageEnabled = true

                val extractionFrame = webView.installExtractionBridge()
                val loaded = CompletableDeferred<Unit>()
                // WebView surfaces only error statuses, and per resource: a
                // main-frame load that never hit onReceivedHttpError is a
                // success, and 200 is the only status a rendered document
                // load can have without one.
                var httpStatus = 200
                webView.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView, url: String) {
                        loaded.complete(Unit)
                    }

                    override fun onReceivedError(
                        view: WebView,
                        request: WebResourceRequest,
                        error: WebResourceError
                    ) {
                        // Some pages emit a spurious about:blank main-frame error
                        // alongside a successful load; only real navigations fail.
                        if (request.isForMainFrame && request.url.toString() != "about:blank") {
                            loaded.completeExceptionally(
                                WebFetchException("Failed to load $url: ${error.description}")
                            )
                        }
                    }

                    override fun onReceivedHttpError(
                        view: WebView,
                        request: WebResourceRequest,
                        errorResponse: WebResourceResponse
                    ) {
                        // Fires for every resource with a status >= 400; only
                        // the main frame's response speaks for the fetch.
                        if (request.isForMainFrame) {
                            httpStatus = errorResponse.statusCode
                        }
                    }
                }

                webView.setDownloadListener { downloadUrl, _, _, mimeType, _ ->
                    if (loaded.isCompleted) return@setDownloadListener
                    // The listener has no frame ID. Before the first page commits,
                    // only the initial navigation (including redirects) can download.
                    val committedUrl = webView.copyBackForwardList().currentItem?.url
                    if (committedUrl.isNullOrEmpty() || committedUrl == "about:blank") {
                        val type = mimeType?.takeIf { it.isNotBlank() } ?: "unknown type"
                        loaded.completeExceptionally(
                            WebFetchException(
                                "Unsupported content at $downloadUrl: download ($type)"
                            )
                        )
                    }
                }

                webView.loadUrl(url)
                loaded.await()
                // Let late-running page scripts render before reading the DOM.
                delay(PAGE_SETTLE_DELAY_MS)

                val frame = extractionFrame.filterNotNull().first()
                val encodedType = frame.evaluateSuspending(url, "document.contentType")
                val contentType = decodeString(encodedType)
                    ?: throw WebFetchException("Could not determine content type at $url")
                val kind = classifyContentType(contentType)
                val script = when (kind) {
                    DocumentKind.HTML -> defuddleBundle + "\n" + EXTRACTION_WRAPPER

                    DocumentKind.TEXT -> TEXT_EXTRACTION

                    DocumentKind.UNSUPPORTED -> throw WebFetchException(
                        "Unsupported content type at $url: $contentType"
                    )
                }
                // The page can navigate between evaluations. Don't run the script
                // if the renderer is now showing a different kind of document.
                val encoded = frame.evaluateSuspending(
                    url,
                    "if (document.contentType === ${JsonPrimitive(contentType)}) {\n$script\n}"
                )
                val finalUrl = webView.url ?: url
                if (kind == DocumentKind.HTML) {
                    parseExtraction(url, finalUrl, encoded, httpStatus)
                } else {
                    parseTextExtraction(url, finalUrl, encoded, httpStatus)
                }
            } finally {
                withContext(NonCancellable) {
                    runCatching { webView.stopLoading() }
                    runCatching { webView.destroy() }
                }
            }
        }

    private fun WebView.installExtractionBridge(): StateFlow<JavaScriptReplyProxy?> {
        if (!WebViewFeature.isFeatureSupported(JS_INJECTION_IN_FRAME_AND_WORLD)) {
            throw WebFetchException("Android WebView does not support isolated extraction")
        }
        val extractionFrame = MutableStateFlow<JavaScriptReplyProxy?>(null)
        val world = WebViewCompat.getExecutionWorld(this, EXTRACTION_WORLD)
        val listener = WebViewCompat.WebMessageListener { _, _, _, isMainFrame, proxy ->
            if (isMainFrame) extractionFrame.value = proxy
        }
        // Sandboxed documents have an opaque origin, so a host rule would miss
        // them. The bridge is only visible in the app's world.
        WebViewCompat.addWebMessageListener(this, EXTRACTION_BRIDGE, ANY_ORIGIN, world, listener)
        WebViewCompat.addJavaScriptOnEvent(
            this,
            """
            if (window === window.top && document.URL !== "about:blank") {
                $EXTRACTION_BRIDGE.postMessage("");
            }
            """.trimIndent(),
            WebViewCompat.INJECTION_EVENT_DOCUMENT_START,
            ANY_ORIGIN,
            world
        )
        return extractionFrame
    }

    private suspend fun JavaScriptReplyProxy.evaluateSuspending(
        url: String,
        script: String
    ): String = suspendCancellableCoroutine { continuation ->
        val receiver = object : WebViewOutcomeReceiver<String, JavaScriptExecutionException> {
            override fun onResult(result: String) = continuation.resume(result)

            override fun onError(error: JavaScriptExecutionException) {
                continuation.resumeWithException(
                    WebFetchException("Could not read the loaded document at $url", error)
                )
            }
        }
        executeJavaScript(script, receiver)
    }

    internal enum class DocumentKind { HTML, TEXT, UNSUPPORTED }

    companion object {

        internal fun classifyContentType(contentType: String): DocumentKind {
            val mime = contentType.toMediaTypeOrNull() ?: return DocumentKind.UNSUPPORTED
            val type = mime.type
            val subtype = mime.subtype
            return when {
                type == "text" && subtype == "html" -> DocumentKind.HTML

                type == "application" && subtype == "xhtml+xml" -> DocumentKind.HTML

                subtype.endsWith("+xml") || subtype == "xml" || subtype == "xsl" ||
                    subtype == "xml-external-parsed-entity" -> DocumentKind.UNSUPPORTED

                type == "text" || (type == "application" && subtype == "json") ||
                    subtype.endsWith("+json") -> DocumentKind.TEXT

                else -> DocumentKind.UNSUPPORTED
            }
        }

        internal fun parseTextExtraction(
            requestedUrl: String,
            finalUrl: String,
            encoded: String?,
            httpStatus: Int
        ): PageContent {
            val text = decodeString(encoded)
                ?: throw WebFetchException("No rendered text found at $requestedUrl")
            return PageContent(
                url = finalUrl,
                title = null,
                content = text,
                httpStatus = httpStatus,
                isPlainText = true
            )
        }

        private fun decodeString(encoded: String?): String? =
            (encoded?.let { lenientJson.parseToJsonElement(it) } as? JsonPrimitive)
                ?.takeIf { it.isString }?.content

        /**
         * Strictly decodes the single JSON-encoded result of the extraction
         * wrapper into a [PageContent]. Any deviation — null result,
         * non-object payload, error report, missing or non-string `markdown` —
         * throws [WebFetchException]; there are no fallbacks.
         */
        internal fun parseExtraction(
            requestedUrl: String,
            finalUrl: String,
            encoded: String?,
            httpStatus: Int
        ): PageContent {
            if (encoded == null || encoded == "null") {
                throw WebFetchException("No content extracted from $requestedUrl")
            }
            val page = lenientJson.parseToJsonElement(encoded) as? JsonObject
                ?: throw WebFetchException("Unexpected extraction result from $requestedUrl")
            (page["error"] as? JsonPrimitive)?.let {
                throw WebFetchException("$requestedUrl: ${it.content}")
            }
            if (page["error"] != null) {
                throw WebFetchException("Unexpected extraction result from $requestedUrl")
            }
            val markdown = (page["markdown"] as? JsonPrimitive)
                ?.takeIf { it.isString }
                ?: throw WebFetchException("Unexpected extraction result from $requestedUrl")
            val title = (page["title"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            return PageContent(
                url = finalUrl,
                title = title,
                content = markdown.content,
                httpStatus = httpStatus
            )
        }

        private const val PROFILE_NAME = "web_fetch"
        private const val EXTRACTION_WORLD = "pathfinder_extraction"
        private const val EXTRACTION_BRIDGE = "pathfinderReader"
        private val ANY_ORIGIN = setOf("*")
        private const val LOAD_TIMEOUT_MS = 30_000L
        private const val PAGE_SETTLE_DELAY_MS = 500L
        private const val DEFUDDLE_ASSET_PATH = "defuddle/index.js"

        // Blink's text and JSON viewers put the payload in a leading <pre>.
        // Don't read the rest of the DOM (such as the JSON viewer's controls).
        private const val TEXT_EXTRACTION =
            "(function(){const pre=document.body?.firstElementChild;" +
                "return pre instanceof HTMLPreElement && pre.childElementCount===0" +
                " ? pre.textContent : null})()"

        // Chromium JSON-encodes the return value. Catch Defuddle's exceptions
        // here; a script that throws can otherwise return the same null as no result.
        private const val EXTRACTION_WRAPPER =
            ";(function(){try{const r=new Defuddle(document,{markdown:true}).parse();" +
                "return{title:r.title,markdown:r.content}}" +
                "catch(e){return{error:String(e&&e.message||e)}}})()"
    }
}
