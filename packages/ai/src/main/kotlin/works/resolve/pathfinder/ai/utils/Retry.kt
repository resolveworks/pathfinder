package works.resolve.pathfinder.ai.utils

import kotlin.math.pow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import works.resolve.pathfinder.ai.AssistantMessage
import works.resolve.pathfinder.ai.StopReason

private fun buildProviderErrorPattern(patterns: List<String>): Regex =
    Regex(patterns.joinToString("|"), setOf(RegexOption.IGNORE_CASE))

private val NON_RETRYABLE_PROVIDER_LIMIT_ERROR_PATTERN = buildProviderErrorPattern(
    listOf(
        // OpenCode Go/free-tier limits returned as 429 JSON error types by OpenCode's
        // Zen API. These are subscription/account limits, not transient throttles.
        "GoUsageLimitError",
        "FreeUsageLimitError",

        // OpenCode Go subscription-limit text asks users to enable available-balance
        // usage after rolling/weekly/monthly limits are reached.
        "Monthly usage limit reached",
        "available balance",

        // Generic quota/budget/billing exhaustion. `insufficient_quota` is OpenAI's
        // quota/billing error code; the other strings cover common gateway wording.
        "insufficient_quota",
        "out of budget",
        "quota exceeded",
        "billing",

        // Sign in with ChatGPT: the subscription's shared usage limit, which resets
        // after hours rather than seconds.
        "subscription_sharing_usage_limit_exceeded",
        // Sign in with ChatGPT on a ChatGPT Business plan: a usage limit set by the
        // workspace admin. Only the admin can raise it.
        "subscription_sharing_workplace_individual_usage_limit_exceeded",

        // Zhipu/Z.ai (open.bigmodel.cn) error code 1308: the plan's usage limit is
        // reached, sent as HTTP 429. It resets after hours, not seconds (#11537).
        "\"code\"\\s*:\\s*\"?1308(?![0-9])",

        // Plan allowances and unavailable models can also arrive as HTTP 429.
        "reached (?:your monthly|today's) .*?(?:allowance|limit)",
        "Monthly Google AI Ultra allowance reached",
        "is not available on the Google AI Ultra plan"
    )
)

private val RETRYABLE_PROVIDER_ERROR_PATTERN = buildProviderErrorPattern(
    listOf(
        // Generic provider load, HTTP status, and server-side transient failures.
        "overloaded",
        "server_busy",
        "servers are currently busy",
        "currently experiencing high demand",
        "model is at capacity",
        // A request that waited too long in the provider's queue, e.g. sference's "waited 73.4s in
        // queue, reaching this model's admission ceiling of 60s; retry after the hinted delay".
        "admission ceiling",
        "rate.?limit",
        "too many requests",
        // formatBedrockError uses this prefix for ThrottlingException.
        "^throttling error:",
        // OpenAI 429 `slow_down` (Codex) and Alibaba Qwen throttle wording (#12240, #2952).
        "rate increased too quickly",
        // Status codes must not be part of a longer word or number, e.g. a request id or byte count (#11057).
        // 520, 524 and 525 are Cloudflare's: an unknown error, a timeout, and a failed TLS
        // handshake between Cloudflare and the provider's origin, usually while it restarts.
        "(?<![a-z0-9])(?:429|500|502|503|504|520|524|525)(?![a-z0-9])",
        // Also matches "The service is temporarily unavailable" (#10965).
        "service.?(?:is.?)?(?:temporarily.?)?unavailable",
        // Gateway wording such as "The provider is temporarily unavailable. Retry shortly." (#12227).
        // "temporarily" is required: a plain "provider unavailable" is often a lasting routing error.
        "provider.?(?:is.?)?temporarily.?unavailable",
        "server.?error",
        "internal.?error",

        // Wrapper/provider text for transient upstream failures, including OpenRouter
        // "Provider returned error" responses (#2264) and gateway wording such as
        // "The upstream provider returned an error" (#10842).
        "provider.?returned.?(?:an.?)?error",
        // Anthropic's internal error, which it sends as HTTP 500 before streaming and as an event
        // without a status once the stream has started, e.g. {"type":"error","error":{"type":
        // "api_error","message":"Unable to complete this request right now. Please try again."}}.
        // Gateways that copy Anthropic's format use it for their own upstream failures as well.
        "\"type\"\\s*:\\s*\"api_error\"",
        "exceeded request buffer limit while retrying upstream",
        // Gateway failure relaying the upstream response stream, sent as an OpenAI
        // Responses `response.failed` event without an error code (#10920).
        "unable to forward upstream",
        // Other gateway upstream failures relayed as `response.failed` error codes (#10920).
        "upstream.?request.?failed",
        "upstream_stream_read_error",
        "stream was interrupted",
        "http/?2 stream failed",
        // e.g. "upstream_error: upstream SSE stream failed" (#12605).
        "upstream.?sse.?stream.?failed",

        // Network, proxy, and fetch transport failures. This includes OpenAI Codex
        // raw-fetch failures such as "upstream connect", "connection refused", and
        // "reset before headers" (#733), plus OpenRouter connection drops (#3317).
        "network.?error",
        "connection.?error",
        "connection.?refused",
        "connection.?lost",
        // A gateway's mid-stream drop, e.g. "Connection closed." (#12064).
        "connection.?closed",
        "other side closed",
        "fetch failed",
        // node-fetch system errors, e.g. the Google ADC OAuth token refresh used by
        // google-vertex. The reason is often empty (#10996).
        "request to \\S+ failed, reason:",
        "getaddrinfo",
        // Bare Node socket error codes, e.g. "read ECONNRESET", "write EPIPE", or
        // "connect ETIMEDOUT 1.2.3.4:443" when a transport reports only the code (#12128).
        // The codes must not be part of a longer identifier.
        "(?<![a-z0-9_])(?:ECONNRESET|ECONNABORTED|ECONNREFUSED|ETIMEDOUT|EPIPE)(?![a-z0-9_])",
        "connection reset by peer",
        "ENOTFOUND",
        "EAI_AGAIN",
        "upstream.?connect",
        "reset before headers",
        "socket hang up",
        "socket connection was closed",
        "timed? out",
        "timeout",
        "terminated",

        // WebSocket transports can report close/error text instead of HTTP/fetch text.
        "websocket.?closed",
        "websocket.?error",
        // Codex 60-minute WebSocket lifetime limit, as code `websocket_connection_limit_reached` or as
        // text "Responses websocket connection limit reached". A retry opens a fresh connection (#12124).
        "websocket.?connection.?limit.?reached",

        // Premature stream endings from SDKs and transports. Anthropic can throw
        // "stream ended without ..." and "Anthropic stream ended before message_stop"
        // (#4433); Bedrock/Smithy can throw an HTTP/2 no-response error (#3594).
        "ended without",
        "stream ended before message_stop",
        "stream ended before a terminal response event",
        "http2 request did not get a response",
        // An OpenAI-compatible stream that ended with `finish_reason: "error"`, which OpenRouter
        // sends when its provider fails mid-stream; see `mapStopReason` in openai-completions.ts.
        "provider finish_reason: error",
        // Mistral's `finish_reason: "error"` for a transient server failure; see `mapChatStopReason`
        // in mistral-conversations.ts (#10487).
        "provider stopped with: error",
        // Gemini's transient `MALFORMED_RESPONSE` stop on native google-generative-ai and google-vertex
        // adapters (#12622).
        "provider stopped with: malformed_response",
        // OpenRouter: "Provider returned an empty response", and its wrapper for a provider that
        // gave up, e.g. "Upstream error from Relace: The model stopped before completing the response."
        "returned an empty response",
        "stopped before completing the response",
        // Codex CLI mid-stream disconnect, relayed by proxies that wrap the Codex CLI,
        // e.g. "stream disconnected before completion: stream closed before response.completed" (#11057).
        "stream disconnected before completion",
        // Magpie gateway relaying a dropped upstream Anthropic stream, e.g.
        // "Claude Code's stream from Anthropic was cut short after the reply had begun" (#11879).
        "cut short after the reply had begun",
        // Gateway mid-stream failures relayed as SSE `event: error` frames without a
        // status code, e.g. "The provider ended the response before it was complete." (#12227).
        "ended the response before it was complete",
        "connection to the provider was reset",
        "reported a failure while generating the response",
        // Node ERR_HTTP2_STREAM_CANCEL: the HTTP/2 session died before the request was
        // sent, e.g. after the Bedrock SDK's 5-minute session timeout (#10379).
        "pending stream has been canceled",

        // Provider-requested retry delay cap failures should flow through the outer
        // retry policy so callers can surface/abort the backoff (#1123).
        "retry delay",

        // Explicit retry guidance emitted mid-stream by OpenAI Responses and Bedrock
        // stream exceptions (#6019).
        "you can retry your request",
        "try your request again",
        "please retry your request",
        // recursive: "Unable to process request. Repeat the request later."
        "repeat the request later",

        // gRPC based providers (e.g. NVIDIA NIM)
        "ResourceExhausted",

        // Sign in with ChatGPT: usage or user data temporarily unavailable. Usage
        // failures can arrive mid-stream without an HTTP 503 in the message.
        "subscription_sharing_usage_unavailable",
        "subscription_sharing_user_unavailable"
    )
)

/**
 * Retry policy: bounded attempts with exponential backoff (`baseDelayMs * 2^(attempt-1)`).
 * [maxAgentDelayMs] caps each computed delay and defaults to 60 seconds.
 * Matches `settings.retry` (`enabled`, `maxRetries`, `baseDelayMs`, `maxAgentDelayMs`) in
 * coding-agent.
 */
data class RetryPolicy(
    val enabled: Boolean,
    /** Max retry attempts (0 = no retries). The initial call never counts as a retry. */
    val maxRetries: Int,
    /** Base delay in ms. Per-attempt delay is `baseDelayMs * 2^(attempt-1)` before jitter. */
    val baseDelayMs: Long,
    /** Optional cap for agent-level retry delays in ms. Defaults to 60 seconds. */
    val maxAgentDelayMs: Long? = null
)

const val DEFAULT_MAX_AGENT_RETRY_DELAY_MS: Long = 60_000

/**
 * Per-attempt exponential backoff (`baseDelayMs * 2^(attempt-1)`), capped by
 * [RetryPolicy.maxAgentDelayMs]. The raw delay is computed in double precision so
 * large attempt counts saturate at the cap instead of wrapping.
 */
fun retryDelayMs(policy: RetryPolicy, attempt: Int): Long {
    val delay = policy.baseDelayMs.toDouble() * 2.0.pow(maxOf(0, attempt - 1))
    val cap = (policy.maxAgentDelayMs ?: DEFAULT_MAX_AGENT_RETRY_DELAY_MS).toDouble()
    return minOf(delay, cap).toLong()
}

/** Optional callbacks emitted by [Retry.retryAssistantCall] around each retry. */
data class RetryCallbacks(
    /** Emitted before the backoff sleep of each retry attempt (1-indexed). */
    val onRetryScheduled: (
        suspend (attempt: Int, maxAttempts: Int, delayMs: Long, errorMessage: String) -> Unit
    )? = null,
    /** Emitted after the backoff sleep, immediately before the retried call starts. */
    val onRetryAttemptStart: (suspend () -> Unit)? = null,
    /** Emitted once when the loop ends: success if a later call completed normally. */
    val onRetryFinished: (
        suspend (
            success: Boolean,
            attempt: Int,
            finalError: String?
        ) -> Unit
    )? = null
)

/**
 * Sleep is injectable so tests never wait.
 *
 * Divergence: upstream takes an `AbortSignal` and its `sleep` rejects on abort, while
 * this codebase expresses abort as plain coroutine cancellation (AgentLoop surfaces
 * aborts as ABORTED AssistantMessages, not exceptions); the abort path is a caught
 * [CancellationException] around the backoff sleep, and the final callback still
 * fires via [NonCancellable].
 */
class Retry(private val sleep: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) }) {
    /**
     * Run a single assistant-producing call with bounded retry on transient errors.
     *
     * Behavior:
     * - A successful response is returned immediately. Aborts are terminal and never
     *   retried, but reported as unsuccessful if they happen after a retry was scheduled.
     *   Aborts during the backoff sleep are normalized to an aborted `AssistantMessage`
     *   too, so callers do not need to care when cancellation happened.
     * - A non-retryable error (per [isRetryableAssistantError], including quota/billing
     *   exhaustion) is returned immediately so deterministic errors fail fast.
     * - Otherwise retries up to `maxRetries` times with exponential backoff, emitting
     *   `onRetryScheduled` before each sleep, `onRetryAttemptStart` after each sleep
     *   before the retried call starts, and `onRetryFinished` once at the end (whether
     *   the loop ends in success, exhausted retries, or an aborted backoff).
     *
     * When `policy` is null or disabled, the first response is returned unchanged
     * (equivalent to calling `produce()` directly).
     */
    suspend fun retryAssistantCall(
        produce: suspend () -> AssistantMessage,
        policy: RetryPolicy?,
        callbacks: RetryCallbacks? = null
    ): AssistantMessage {
        val maxAttempts = if (policy?.enabled == true) policy.maxRetries else 0

        var attempt = 0
        var lastRetry: Pair<Int, String>? = null
        while (true) {
            val response = produce()

            if (response.stopReason == StopReason.ABORTED) {
                if (lastRetry !=
                    null
                ) {
                    callbacks?.onRetryFinished?.invoke(false, lastRetry.first, null)
                }
                return response
            }

            if (response.stopReason != StopReason.ERROR) {
                if (lastRetry !=
                    null
                ) {
                    callbacks?.onRetryFinished?.invoke(true, lastRetry.first, null)
                }
                return response
            }

            if (attempt >= maxAttempts || !isRetryableAssistantError(response)) {
                if (lastRetry !=
                    null
                ) {
                    callbacks?.onRetryFinished?.invoke(
                        false,
                        lastRetry.first,
                        response.errorMessage
                    )
                }
                return response
            }

            attempt++
            val errorMessage = response.errorMessage ?: "Unknown error"
            lastRetry = attempt to errorMessage
            val delayMs = retryDelayMs(policy!!, attempt)
            callbacks?.onRetryScheduled?.invoke(attempt, maxAttempts, delayMs, errorMessage)

            try {
                sleep(delayMs)
            } catch (error: Throwable) {
                withContext(NonCancellable) {
                    callbacks?.onRetryFinished?.invoke(false, attempt, errorMessage)
                }
                if (error !is CancellationException) throw error
                return response.copy(stopReason = StopReason.ABORTED, errorMessage = null)
            }
            callbacks?.onRetryAttemptStart?.invoke()
        }
    }

    /**
     * Classifies whether a failed assistant message looks like a transient provider
     * or transport error, so callers can decide if the last assistant turn should be
     * restarted.
     *
     * This does not implement retry policy. Callers should first handle context
     * overflow separately, then apply their own retry budget, backoff, and reporting
     * before restarting the assistant turn.
     */
    fun isRetryableAssistantError(message: AssistantMessage): Boolean {
        if (message.stopReason != StopReason.ERROR) return false
        val errorMessage = message.errorMessage ?: return false
        if (NON_RETRYABLE_PROVIDER_LIMIT_ERROR_PATTERN.containsMatchIn(errorMessage)) return false
        return RETRYABLE_PROVIDER_ERROR_PATTERN.containsMatchIn(errorMessage)
    }
}
