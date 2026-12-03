package works.resolve.pathfinder.ai.transport

import kotlinx.coroutines.flow.Flow
import works.resolve.pathfinder.ai.ProviderResponse

/**
 * Minimal HTTP SSE transport so request execution and event parsing stay
 * testable without a live network.
 *
 * [post] awaits headers within [TransportRequest.timeoutMs], then invokes
 * `onHeaders` once if supplied, on any HTTP status, before reading the body.
 * Neither the hook nor the body read is subject to that deadline. A failing
 * hook closes the response and propagates unchanged. Non-2xx responses throw
 * [ProviderHttpException] after reading the error body; transport failures
 * throw [NetworkException]. Collect a successful response's events within
 * the posting coroutine's lifetime. Never log headers, auth values, or bodies.
 */
interface HttpStreamingTransport {
    suspend fun post(
        request: TransportRequest,
        onHeaders: (suspend (ProviderResponse) -> Unit)? = null
    ): TransportResponse
}

data class TransportRequest(
    val url: String,
    /** Auth token sent as the Authorization Bearer credential; never logged or included in toString(). */
    val bearerToken: String?,
    val headers: Map<String, String> = emptyMap(),
    val body: ByteArray,
    val timeoutMs: Long? = null
) {
    override fun toString(): String = "TransportRequest(url=$url, bearerToken=" +
        (bearerToken?.let { "<redacted>" } ?: "null") +
        ", headers=${headers.keys}, body=<${body.size} bytes>" +
        ", timeoutMs=$timeoutMs)"

    override fun equals(other: Any?): Boolean = other is TransportRequest &&
        other.url == url &&
        other.bearerToken == bearerToken &&
        other.headers == headers &&
        other.body.contentEquals(body) &&
        other.timeoutMs == timeoutMs

    override fun hashCode(): Int {
        var result = url.hashCode()
        result = 31 * result + bearerToken.hashCode()
        result = 31 * result + headers.hashCode()
        result = 31 * result + body.contentHashCode()
        return 31 * result + timeoutMs.hashCode()
    }
}

/** One complete SSE data event; framing/UTF-8/multiline handling lives below this boundary. */
data class SseEvent(
    val data: String,
    /** SSE `event:` field name, when the server sent one. */
    val name: String? = null,
    val raw: List<String>? = null
)

data class TransportResponse(
    val status: Int,
    /** Header names lower-cased. */
    val headers: Map<String, List<String>>,
    /**
     * Already-started, single-consumer view of the live response body, not a
     * cold/restartable flow: collection consumes the stream from the point
     * the response was received. Cancelling collection closes the underlying
     * response body; collecting more than once is unsupported.
     */
    val events: Flow<SseEvent>
) {
    fun header(name: String): String? = headers[name.lowercase()]?.firstOrNull { it.isNotBlank() }
}

/** Carries status/headers/body for retry classification. Message mirrors the
 * SDK shape pi's error handling matches against: an empty body yields
 * `"<status> status code (no body)"` (see the Cerebras overflow pattern). */
class ProviderHttpException(
    val status: Int,
    val headers: Map<String, List<String>>,
    val body: String,
    /** Status line reason phrase (fetch's Response.statusText); empty on HTTP/2. */
    val statusText: String? = null
) : java.io.IOException(
    if (body.isBlank()) "$status status code (no body)" else "Provider returned HTTP $status"
) {
    fun header(name: String): String? = headers[name.lowercase()]?.firstOrNull { it.isNotBlank() }
}

/**
 * No HTTP status; always retryable. [message] mirrors the fetch failure shape
 * pi surfaces and its retry classifier matches: `"fetch failed"` for a
 * pre-header fetch rejection and `"terminated"` for a failure after response
 * headers, with the platform failure kept as [cause].
 */
open class NetworkException(cause: Throwable, message: String) : java.io.IOException(message, cause)

internal class ResponseHeadersTimeoutException(val timeoutMs: Long) :
    NetworkException(
        java.net.SocketTimeoutException("timeout"),
        "fetch failed"
    )
