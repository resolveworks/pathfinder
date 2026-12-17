package works.resolve.pathfinder.tools.webfetch

import android.content.Context
import android.webkit.ConsoleMessage
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.JavaScriptExecutionException
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.Navigation
import androidx.webkit.NavigationListener
import androidx.webkit.NavigationState
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import androidx.webkit.WebViewFeature.JS_INJECTION_IN_FRAME_AND_WORLD
import androidx.webkit.WebViewFeature.MULTI_PROFILE
import androidx.webkit.WebViewFeature.NAVIGATION_GET_RESPONSE_HEADERS
import androidx.webkit.WebViewFeature.NAVIGATION_LISTENER
import androidx.webkit.WebViewFeature.NAVIGATION_LISTENER_NAVIGATION_STATE
import androidx.webkit.WebViewOutcomeReceiver
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import works.resolve.pathfinder.ai.utils.lenientJson
import works.resolve.pathfinder.ai.utils.normalizedHttpUrlOrNull
import works.resolve.pathfinder.ai.utils.str

class WebViewPageFetcher(private val context: Context, client: OkHttpClient) : PageFetcher {

    private val bodyReader = DocumentBodyReader(context, client)
    private val defuddleBundle: String by lazy { readDefuddleBundle() }

    override suspend fun fetch(url: String): PageContent {
        bodyReader.read(url)?.let { return it }
        val result = withTimeoutOrNull(LOAD_TIMEOUT_MS) { loadInHiddenWebView(url) }
            ?: throw WebFetchException("Timed out loading or reading $url in Android WebView")
        return when (result) {
            is BrowserRead.Rendered -> result.page
            is BrowserRead.File -> checkNotNull(bodyReader.read(result.url, result.kind))
        }
    }

    private fun readDefuddleBundle(): String = try {
        context.assets.open(DEFUDDLE_ASSET_PATH).bufferedReader().use { it.readText() }
    } catch (e: Exception) {
        throw WebFetchException("Missing defuddle bundle asset '$DEFUDDLE_ASSET_PATH'", e)
    }

    private suspend fun loadInHiddenWebView(url: String): BrowserRead =
        withContext(Dispatchers.Main) {
            if (!WebViewFeature.isFeatureSupported(MULTI_PROFILE)) {
                throw WebFetchException("Android WebView does not support a separate fetch profile")
            }
            if (!WebViewFeature.isFeatureSupported(NAVIGATION_LISTENER) ||
                !WebViewFeature.isFeatureSupported(NAVIGATION_LISTENER_NAVIGATION_STATE) ||
                !WebViewFeature.isFeatureSupported(NAVIGATION_GET_RESPONSE_HEADERS)
            ) {
                throw WebFetchException("Update Android WebView to read navigation responses")
            }
            val webView = WebView(context)
            try {
                WebViewCompat.setProfile(webView, PROFILE_NAME)
                webView.settings.javaScriptEnabled = true
                webView.settings.domStorageEnabled = true
                webView.webChromeClient = object : WebChromeClient() {
                    override fun onConsoleMessage(consoleMessage: ConsoleMessage) = true
                }

                val supportsReader = WebViewFeature.isFeatureSupported(
                    JS_INJECTION_IN_FRAME_AND_WORLD
                )
                val frames = if (supportsReader) webView.installExtractionBridge() else null
                val completed = CompletableDeferred<NavigationState>()
                val invalidated = CompletableDeferred<Nothing>()
                var initialNavigation: Navigation? = null
                val listener = object : NavigationListener {
                    override fun onNavigationStarted(navigationState: NavigationState) {
                        if (navigationState.isSameDocument) return
                        if (navigationState.url == "about:blank") return
                        if (initialNavigation == null && !navigationState.wasInitiatedByPage()) {
                            initialNavigation = navigationState.navigation
                        } else if (initialNavigation != null) {
                            // Redirects keep the navigation ID. A new cross-document
                            // load cannot supply a DOM for the response we were waiting for.
                            invalidated.completeExceptionally(
                                WebFetchException("The main document changed while reading $url")
                            )
                        }
                    }

                    override fun onNavigationCompleted(navigationState: NavigationState) {
                        if (navigationState.navigation == initialNavigation) {
                            completed.complete(navigationState)
                        }
                    }
                }
                WebViewCompat.addNavigationListener(webView, listener)
                webView.webViewClient = object : WebViewClient() {
                    override fun onRenderProcessGone(
                        view: WebView,
                        detail: RenderProcessGoneDetail
                    ): Boolean {
                        val error = WebFetchException("WebView renderer closed while reading $url")
                        completed.completeExceptionally(error)
                        invalidated.completeExceptionally(error)
                        return true
                    }
                }

                // No DownloadListener: it cannot identify the main frame. Completion
                // includes navigation responses that did not commit, such as downloads.
                webView.loadUrl(url)
                readNavigation(completed.await(), frames, invalidated)
            } finally {
                withContext(NonCancellable) {
                    try {
                        webView.stopLoading()
                    } finally {
                        webView.destroy()
                    }
                }
            }
        }

    private suspend fun readNavigation(
        state: NavigationState,
        frames: MutableStateFlow<ExtractionFrame?>?,
        invalidated: CompletableDeferred<Nothing>
    ): BrowserRead {
        val url = normalizedHttpUrlOrNull(state.url)
            ?: throw WebFetchException("The navigation did not end at an HTTP(S) URL")
        val status = state.statusCode
        val type = state.responseHeaders?.entries
            ?.firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }?.value
        val kind = classifyNavigationResponse(
            url,
            status,
            state.didCommitErrorPage(),
            state.didCommit(),
            type
        )
        if (kind == DocumentKind.TEXT || kind == DocumentKind.PDF || kind == DocumentKind.IMAGE) {
            return BrowserRead.File(url, kind)
        }

        if (frames == null) {
            throw WebFetchException("Android WebView does not support isolated document reading")
        }
        return coroutineScope {
            val reading = async { readCommittedDocument(url, status, kind, frames) }
            try {
                select {
                    invalidated.onAwait { it }
                    reading.onAwait { it }
                }
            } finally {
                reading.cancel()
            }
        }
    }

    private suspend fun readCommittedDocument(
        url: String,
        status: Int,
        kind: DocumentKind,
        frames: MutableStateFlow<ExtractionFrame?>
    ): BrowserRead {
        val frame = frames.filterNotNull().first { it.url == url }
        if (kind == DocumentKind.UNKNOWN) {
            when (inferDocumentKind(frame.contentType, frame.isViewer)) {
                DocumentKind.TEXT -> return BrowserRead.File(url, DocumentKind.TEXT)
                DocumentKind.HTML -> Unit
                else -> throw WebFetchException("Unknown content type at $url")
            }
        } else if (classifyContentType(frame.contentType) != DocumentKind.HTML) {
            throw WebFetchException("No rendered HTML document found at $url")
        }

        // Allow late-running page scripts to render after DOMContentLoaded.
        delay(PAGE_SETTLE_DELAY_MS)
        val script = """
            if (globalThis.pathfinderDocument === ${JsonPrimitive(frame.documentId)} &&
                document.contentType === ${JsonPrimitive(frame.contentType)} &&
                document.readyState !== "loading") {
                $defuddleBundle
                $EXTRACTION_WRAPPER
            }
        """.trimIndent()
        val encoded = frame.proxy.evaluateSuspending(url, script)
        return BrowserRead.Rendered(parseExtraction(url, encoded, status))
    }

    private fun WebView.installExtractionBridge(): MutableStateFlow<ExtractionFrame?> {
        val frames = MutableStateFlow<ExtractionFrame?>(null)
        val world = WebViewCompat.getExecutionWorld(this, EXTRACTION_WORLD)
        val listener = WebViewCompat.WebMessageListener { _, message, _, isMainFrame, proxy ->
            if (!isMainFrame) return@WebMessageListener
            val payload = lenientJson.parseToJsonElement(message.data.orEmpty()) as? JsonObject
                ?: return@WebMessageListener
            val url = payload.str("url")?.let(::normalizedHttpUrlOrNull)
                ?: return@WebMessageListener
            val id = payload.str("id") ?: return@WebMessageListener
            val type = payload.str("type") ?: return@WebMessageListener
            val isViewer = payload["viewer"] == JsonPrimitive(true)
            frames.value = ExtractionFrame(url, id, type, isViewer, proxy)
        }
        // Sandboxed documents can have opaque origins. Only the app's world can
        // access the bridge or the per-document ID; subframe messages are ignored.
        WebViewCompat.addWebMessageListener(this, EXTRACTION_BRIDGE, ANY_ORIGIN, world, listener)
        WebViewCompat.addJavaScriptOnEvent(
            this,
            """
            if (window === window.top) {
                globalThis.pathfinderResponseUrl = document.URL;
                globalThis.pathfinderDocument = Math.random().toString(36);
            }
            """.trimIndent(),
            WebViewCompat.INJECTION_EVENT_DOCUMENT_START,
            ANY_ORIGIN,
            world
        )
        WebViewCompat.addJavaScriptOnEvent(
            this,
            """
            if (window === window.top && globalThis.pathfinderDocument) {
                const body = document.body;
                const viewer = body?.children.length === 1 &&
                    body.firstElementChild.matches(
                        "embed, object, iframe, img, video, audio, pdf-viewer"
                    );
                $EXTRACTION_BRIDGE.postMessage(JSON.stringify({
                    url: globalThis.pathfinderResponseUrl,
                    id: globalThis.pathfinderDocument,
                    type: document.contentType,
                    viewer
                }));
            }
            """.trimIndent(),
            WebViewCompat.INJECTION_EVENT_DOCUMENT_END,
            ANY_ORIGIN,
            world
        )
        return frames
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

    private class ExtractionFrame(
        val url: String,
        val documentId: String,
        val contentType: String,
        val isViewer: Boolean,
        val proxy: JavaScriptReplyProxy
    )

    private sealed interface BrowserRead {
        class Rendered(val page: PageContent) : BrowserRead
        class File(val url: String, val kind: DocumentKind) : BrowserRead
    }

    companion object {
        internal fun parseExtraction(
            url: String,
            encoded: String?,
            httpStatus: Int
        ): PageContent.Text {
            if (encoded == null || encoded == "null") {
                throw WebFetchException("No content extracted from $url")
            }
            val page = lenientJson.parseToJsonElement(encoded) as? JsonObject
                ?: throw WebFetchException("Unexpected extraction result from $url")
            (page["error"] as? JsonPrimitive)?.let {
                throw WebFetchException("$url: ${it.content}")
            }
            if (page["error"] != null) {
                throw WebFetchException("Unexpected extraction result from $url")
            }
            val markdown = (page["markdown"] as? JsonPrimitive)
                ?.takeIf { it.isString }
                ?: throw WebFetchException("Unexpected extraction result from $url")
            val title = (page["title"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            return PageContent.Text(
                url = url,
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

        // The extra code unit signals truncation without sending the full DOM result over IPC.
        private const val EXTRACTION_WRAPPER =
            ";(function(){try{const r=new Defuddle(document,{markdown:true}).parse();" +
                "return{title:r.title,markdown:r.content.slice(0,${MAX_CONTENT_CHARS + 1})}}" +
                "catch(e){return{error:String(e&&e.message||e)}}})()"
    }
}
