package works.resolve.pathfinder.ai.api

import kotlin.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.transformWhile
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import works.resolve.pathfinder.ai.AssistantMessage
import works.resolve.pathfinder.ai.AssistantMessageEvent
import works.resolve.pathfinder.ai.CacheControlFormat
import works.resolve.pathfinder.ai.CacheRetention
import works.resolve.pathfinder.ai.ChatApi
import works.resolve.pathfinder.ai.ChatTemplateKwargValue
import works.resolve.pathfinder.ai.Content
import works.resolve.pathfinder.ai.ContentType
import works.resolve.pathfinder.ai.InputModality
import works.resolve.pathfinder.ai.MaxTokensField
import works.resolve.pathfinder.ai.Message
import works.resolve.pathfinder.ai.MessageRole
import works.resolve.pathfinder.ai.Model
import works.resolve.pathfinder.ai.ModelThinkingLevel
import works.resolve.pathfinder.ai.OpenAiCompletionsCompat
import works.resolve.pathfinder.ai.PromptCacheKeyMode
import works.resolve.pathfinder.ai.ProviderAuthException
import works.resolve.pathfinder.ai.ProviderResponse
import works.resolve.pathfinder.ai.ProviderStreamException
import works.resolve.pathfinder.ai.SessionAffinityFormat
import works.resolve.pathfinder.ai.SimpleStreamOptions
import works.resolve.pathfinder.ai.StopReason
import works.resolve.pathfinder.ai.StreamOptions
import works.resolve.pathfinder.ai.SystemMessage
import works.resolve.pathfinder.ai.TextContent
import works.resolve.pathfinder.ai.ThinkingContent
import works.resolve.pathfinder.ai.ThinkingFormat
import works.resolve.pathfinder.ai.ThinkingLevel
import works.resolve.pathfinder.ai.ThinkingLevelMap
import works.resolve.pathfinder.ai.Tool
import works.resolve.pathfinder.ai.ToolCall
import works.resolve.pathfinder.ai.ToolChoice
import works.resolve.pathfinder.ai.TranscriptContext
import works.resolve.pathfinder.ai.Usage
import works.resolve.pathfinder.ai.api.resolveCloudflareBaseUrl
import works.resolve.pathfinder.ai.calculateCost
import works.resolve.pathfinder.ai.hasHeader
import works.resolve.pathfinder.ai.headersToRecord
import works.resolve.pathfinder.ai.mergeHeaders
import works.resolve.pathfinder.ai.toModelThinkingLevel
import works.resolve.pathfinder.ai.toThinkingLevelOrNull
import works.resolve.pathfinder.ai.transport.ProviderHttpException
import works.resolve.pathfinder.ai.transport.SseEvent
import works.resolve.pathfinder.ai.transport.TransportRequest
import works.resolve.pathfinder.ai.transport.TransportResponse
import works.resolve.pathfinder.ai.utils.ClientIdentity
import works.resolve.pathfinder.ai.utils.ProviderRetry
import works.resolve.pathfinder.ai.utils.ToolCallArgumentsStream
import works.resolve.pathfinder.ai.utils.TranscriptToolSupport
import works.resolve.pathfinder.ai.utils.applyOpenRouterReportedCost
import works.resolve.pathfinder.ai.utils.arr
import works.resolve.pathfinder.ai.utils.formatProviderError
import works.resolve.pathfinder.ai.utils.getDeclaredTools
import works.resolve.pathfinder.ai.utils.getIdentityHeaders
import works.resolve.pathfinder.ai.utils.getSystemMessageText
import works.resolve.pathfinder.ai.utils.int
import works.resolve.pathfinder.ai.utils.isOpenRouterModel
import works.resolve.pathfinder.ai.utils.lenientJson
import works.resolve.pathfinder.ai.utils.long
import works.resolve.pathfinder.ai.utils.normalizeProviderError
import works.resolve.pathfinder.ai.utils.obj
import works.resolve.pathfinder.ai.utils.optionsToString
import works.resolve.pathfinder.ai.utils.redactedSecret
import works.resolve.pathfinder.ai.utils.renderSystemMessageUpdate
import works.resolve.pathfinder.ai.utils.resolveSamplingParams
import works.resolve.pathfinder.ai.utils.resolveTranscript
import works.resolve.pathfinder.ai.utils.resolveTranscriptTools
import works.resolve.pathfinder.ai.utils.sanitizeSurrogates
import works.resolve.pathfinder.ai.utils.shortHash
import works.resolve.pathfinder.ai.utils.str
import works.resolve.pathfinder.ai.utils.strOrNull
import works.resolve.pathfinder.ai.utils.strictBooleanOrNull
import works.resolve.pathfinder.ai.utils.strictDoubleOrNull
import works.resolve.pathfinder.ai.utils.string
import works.resolve.pathfinder.ai.utils.stringOrNull
import works.resolve.pathfinder.ai.utils.trimJsWhitespace
import works.resolve.pathfinder.ai.utils.truthyString
import works.resolve.pathfinder.ai.utils.withCauseDetail
import works.resolve.pathfinder.telemetry.TelemetryContext

data class OpenAiCompletionsOptions(
    val apiKey: String? = null,
    val sessionId: String? = null,
    val temperature: Double? = null,
    val maxTokens: Int? = null,
    /** Requested thinking level; null disables reasoning. */
    val reasoningEffort: ModelThinkingLevel? = null,
    /** Tool selection forwarded as the Chat Completions `tool_choice` param. */
    val toolChoice: ToolChoice? = null,
    /** Prompt-cache retention preference; null resolves from env/default. */
    val cacheRetention: CacheRetention? = null,
    val timeoutMs: Long? = null,
    val maxRetries: Int = 0,
    val maxRetryDelayMs: Long = StreamOptions.DEFAULT_MAX_RETRY_DELAY_MS,
    /** Per-request provider env; credential values are merged in. */
    val env: Map<String, String> = emptyMap(),
    /** Explicit request headers; merged over resolved auth headers. */
    val headers: Map<String, String?> = emptyMap(),
    /** How the request identifies the calling app. */
    val identity: ClientIdentity? = null,
    /** Per-level thinking token budgets for models with [OpenAiCompletionsCompat.thinkingTokenBudgetField]. */
    val thinkingBudgets: Map<ThinkingLevel, Int> = emptyMap(),
    /**
     * Replaces the request params object before serialization when it
     * returns non-null. Receives full message content; installers must not
     * log it. Never included in toString().
     */
    val onPayload: (suspend (payload: JsonObject, model: Model) -> JsonObject?)? = null,
    /**
     * Invoked after response headers arrive (2xx only — the SDK path throws
     * before the hook on non-2xx). Never included in toString().
     */
    val onResponse: (suspend (response: ProviderResponse, model: Model) -> Unit)? = null,
    /**
     * Merged into the params object last so custom keys override the named
     * request fields. Merged over [Model.samplingParams] and the effective
     * [Model.samplingParamsByThinkingLevel] entry by [resolveSamplingParams].
     * Only keys appear in toString().
     */
    val samplingParams: Map<String, JsonElement>? = null,
    /**
     * Explicit parent context for telemetry produced by this logical request.
     * Dormant: carried for shape fidelity, preserved through the streamSimple
     * conversion. Presence boolean only in toString().
     */
    val telemetry: TelemetryContext? = null
) {
    override fun toString(): String = optionsToString(
        "OpenAiCompletionsOptions",
        "apiKey" to redactedSecret(apiKey),
        "sessionId" to sessionId,
        "temperature" to temperature,
        "maxTokens" to maxTokens,
        "reasoningEffort" to reasoningEffort,
        "toolChoice" to toolChoice,
        "cacheRetention" to cacheRetention,
        "timeoutMs" to timeoutMs,
        "maxRetries" to maxRetries,
        "maxRetryDelayMs" to maxRetryDelayMs,
        "env" to env.keys,
        "headers" to headers.keys,
        "onPayload" to (onPayload != null),
        "onResponse" to (onResponse != null),
        "samplingParams" to samplingParams?.keys,
        "telemetry" to (telemetry != null)
    )
}

/**
 * OpenAI Chat Completions streaming adapter.
 *
 * Like pi's stream(), failures after the stream starts are encoded as an
 * [AssistantMessageEvent.Error] carrying the partial message, not thrown.
 * Unparseable SSE data payloads are protocol errors; null and non-object
 * chunks are skipped, like pi's `if (!chunk || typeof chunk !== "object")`.
 */
class OpenAiCompletionsApi(
    private val transport: works.resolve.pathfinder.ai.transport.HttpStreamingTransport,
    private val retry: ProviderRetry = ProviderRetry(),
    private val clock: Clock = Clock.System
) : ChatApi {

    override fun streamSimple(
        model: Model,
        context: TranscriptContext,
        options: SimpleStreamOptions
    ): Flow<AssistantMessageEvent> {
        getClientApiKey(model.provider, options.apiKey, options.headers)

        val clamped = options.reasoning?.let {
            works.resolve.pathfinder.ai.clampThinkingLevel(model, it.toModelThinkingLevel())
        }
        val effort = if (clamped == ModelThinkingLevel.OFF) null else clamped
        val maxTokens = works.resolve.pathfinder.ai.utils.clampMaxTokensToContext(
            model,
            context,
            options.maxTokens ?: model.maxTokens
        )
        return stream(
            model,
            context,
            options.toStreamOptions(effort).copy(maxTokens = maxTokens)
        )
    }

    fun stream(
        model: Model,
        context: TranscriptContext,
        options: OpenAiCompletionsOptions
    ): Flow<AssistantMessageEvent> = flow {
        val startedAtMs = clock.now().toEpochMilliseconds()
        val normalizedContext =
            resolveTranscript(context, model.compat.supportsMidConvoSystemMessages)
        val state = StreamingState(model, startedAtMs)
        try {
            // Header-based auth (e.g. Cloudflare's cf-aig-authorization)
            // stands in for an apiKey.
            val hasAuthHeader = hasHeader(options.headers, "authorization") ||
                hasHeader(options.headers, "cf-aig-authorization")
            val apiKey = options.apiKey
                ?: if (hasAuthHeader) {
                    null
                } else {
                    throw ProviderAuthException(
                        "No API key for provider: ${model.provider}"
                    )
                }

            val grammarToolInputProperties = createGrammarToolInputProperties(
                getDeclaredTools(normalizedContext.messages),
                model.compat.supportsOpenAIGrammarTools
            )
            var params = OpenAiCompletionsPayload.buildRequestBody(
                model,
                normalizedContext,
                options,
                grammarToolInputProperties = grammarToolInputProperties
            )
            options.onPayload?.let { hook -> hook(params, model)?.let { params = it } }
            val body = params
                .toString()
                .toByteArray(Charsets.UTF_8)

            // The always-sent Accept header is merged last and can never be
            // overridden by request headers.
            val cacheRetention = OpenAiResponsesApi.resolveCacheRetention(
                options.cacheRetention,
                options.env
            )
            val cacheSessionId =
                if (cacheRetention == CacheRetention.NONE) null else options.sessionId
            val mergedHeaders = mergeHeaders(
                mergeHeaders(
                    mergeHeaders(
                        mergeHeaders(
                            mergeHeaders(
                                getIdentityHeaders(model, options.identity),
                                model.headers
                            ),
                            copilotDynamicHeadersFor(model, normalizedContext)
                        ),
                        sessionAffinityHeaders(model, cacheSessionId)
                    ),
                    options.headers
                ),
                mapOf("Accept" to "text/event-stream")
            ).filterValues { it != null }.mapValues { it.value!! }
            val url = resolveCloudflareBaseUrl(model.baseUrl, options.env)
                .trimEnd('/') + "/chat/completions"
            val request = TransportRequest(
                url = url,
                bearerToken = apiKey,
                headers = mergedHeaders,
                body = body,
                timeoutMs = options.timeoutMs
            )

            // Retries only cover failures before SSE content begins; once the
            // response starts the request is never retried.
            val response = retry.retryProviderRequest<TransportResponse>(
                options.maxRetries,
                options.maxRetryDelayMs,
                onErrorResponse = { options.onResponse?.invoke(it, model) }
            ) {
                transport.post(request)
            }

            options.onResponse?.invoke(
                ProviderResponse(response.status, headersToRecord(response.headers)),
                model
            )

            emitAll(state.start())

            // [DONE] is a per-element stop, so truncation is the break
            // mechanism: abandoning collection right after the terminal chunk
            // cancels the transport call promptly (upstream, the SDK ends its
            // own stream at [DONE]).
            emitAll(
                response.events.transformWhile { event ->
                    processSseEvent(event, model, state, grammarToolInputProperties)
                        ?.let { emitAll(it) }
                    !state.done
                }
            )

            emitAll(state.finish())

            if (!state.hasFinishReason && !model.compat.supportsFinishReason) {
                state.stopReason =
                    if (state.hasToolCalls()) StopReason.TOOL_USE else StopReason.STOP
            }
            state.flagOpenRouterEmptyStop()
            if (state.stopReason == StopReason.ERROR) {
                throw ProviderStreamException(
                    state.errorMessage ?: "Provider returned an error stop reason"
                )
            }
            if ((model.compat.supportsFinishReason && !state.hasFinishReason) ||
                state.stopReason == StopReason.PENDING
            ) {
                throw ProviderStreamException("Stream ended without finish_reason")
            }

            emit(AssistantMessageEvent.Done(state.stopReason, state.snapshot()))
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            state.applyStreamedReplayData()
            val finalMessage = state.snapshot().copy(
                stopReason = StopReason.ERROR,
                errorMessage = formatProviderError(error)
            )
            emit(AssistantMessageEvent.Error(finalMessage.stopReason, finalMessage))
        }
    }

    /** Returns the block events to emit; null marks the stream complete (`[DONE]`). */
    private fun processSseEvent(
        event: SseEvent,
        model: Model,
        state: StreamingState,
        grammarToolInputProperties: Map<String, String>
    ): List<AssistantMessageEvent>? {
        if (event.data.trim() == DONE) {
            state.markDone()
            return null
        }
        val chunk = try {
            lenientJson.parseToJsonElement(event.data)
        } catch (error: Exception) {
            throw ProviderStreamException(
                "Malformed SSE JSON payload: ${error.message ?: error::class.simpleName}"
            )
        }
        checkOpenAiSseError(event.name, chunk)
        if (chunk !is JsonObject) {
            // pi skips null and non-object chunks (some OpenAI-compatible
            // providers send `data: null` keep-alives); only unparseable
            // payloads above are protocol errors.
            return emptyList()
        }

        chunk.truthyString("id")
            ?.takeIf { state.responseId == null }
            ?.let { state.responseId = it }
        chunk.string("model")
            ?.takeIf { it.isNotEmpty() && it != model.id && state.responseModel == null }
            ?.let { state.responseModel = it }

        chunk.obj("usage")?.let { state.usage = parseChunkUsage(it, model) }

        val choice = chunk.arr("choices")?.firstOrNull() as? JsonObject
            ?: return emptyList()

        // Fallback: some providers return usage in choice.usage.
        if (chunk["usage"] == null) {
            choice.obj("usage")?.let { state.usage = parseChunkUsage(it, model) }
        }

        state.recordFinishReason(choice)

        val delta = choice.obj("delta") ?: return emptyList()

        val events = mutableListOf<AssistantMessageEvent>()

        // Reasoning arrives in reasoning_content (llama.cpp-style), reasoning,
        // or reasoning_text; the first non-empty field wins so duplicated
        // fields do not double-count. opencode-go stores the delta field
        // "reasoning" under the signature "reasoning_content" — the field it
        // accepts on replay.
        for (field in OPENAI_COMPLETIONS_REASONING_FIELDS) {
            val value = delta.string(field)
            if (!value.isNullOrEmpty()) {
                val thinkingSignature =
                    if (model.provider == "opencode-go" &&
                        field == "reasoning"
                    ) {
                        "reasoning_content"
                    } else {
                        field
                    }
                events += state.appendThinking(value, thinkingSignature)
                break
            }
        }

        delta.truthyString("reasoning_opaque")?.let { events += state.appendReasoningOpaque(it) }
        delta.arr("reasoning_details")?.forEach { element ->
            parseOpenAiReasoningDetail(element)?.let { events += state.appendReasoningDetail(it) }
        }

        // Reasoning is handled before content: some proxies (e.g. LiteLLM)
        // aggregate reasoning and answer into one delta, and the thinking
        // block must precede the text block.
        delta["content"].strOrNull()?.takeIf { it.isNotEmpty() }?.let {
            events +=
                state.appendText(it)
        }

        delta.arr("tool_calls")?.forEach { element ->
            (element as? JsonObject)?.let {
                events += state.appendToolCallDelta(it, grammarToolInputProperties)
            }
        }
        return events
    }

    private fun parseChunkUsage(raw: JsonObject, model: Model): Usage {
        val promptTokens = raw.int("prompt_tokens") ?: 0
        val details = raw.obj("prompt_tokens_details")
        val cacheReadTokens = details?.int("cached_tokens")
            ?: raw.int("prompt_cache_hit_tokens")
            ?: raw.int("cached_tokens")
            ?: 0
        val cacheWriteTokens = details?.int("cache_write_tokens") ?: 0
        val outputTokens = raw.int("completion_tokens") ?: 0
        val reasoningTokens = raw.obj("completion_tokens_details")?.int("reasoning_tokens")
            ?.takeUnless { it == 0 } ?: raw.int("reasoning_tokens") ?: 0

        // cached_tokens counts cache-read hits; do not subtract cache writes
        // from it.
        val input = maxOf(0, promptTokens - cacheReadTokens - cacheWriteTokens)
        val usage = Usage(
            input = input,
            output = outputTokens,
            cacheRead = cacheReadTokens,
            cacheWrite = cacheWriteTokens,
            reasoning = reasoningTokens,
            totalTokens = input + outputTokens + cacheReadTokens + cacheWriteTokens
        )
        val catalogUsage = usage.copy(cost = calculateCost(model, usage))
        return if (isOpenRouterModel(model)) {
            applyOpenRouterReportedCost(catalogUsage, raw)
        } else {
            catalogUsage
        }
    }

    private fun formatProviderError(error: Exception): String = when (error) {
        is ProviderHttpException -> withOpenRouterRawMetadata(
            formatProviderError(normalizeProviderError(error)),
            error.body?.let(::parseHttpErrorBody)?.obj("error")
        )

        is OpenAiSseApiException -> withOpenRouterRawMetadata(
            error.message,
            error.body as? JsonObject
        )

        is ProviderStreamException -> error.message ?: "Provider stream error"

        else -> withCauseDetail(error)
    }

    private fun parseHttpErrorBody(body: String): JsonObject? = try {
        lenientJson.parseToJsonElement(body) as? JsonObject
    } catch (_: Exception) {
        null
    }

    private fun withOpenRouterRawMetadata(message: String, errorBody: JsonObject?): String {
        // The HTTP formatter may already have included the raw metadata in the body.
        val raw = errorBody?.obj("metadata")?.get("raw").strOrNull()
        return if (!raw.isNullOrEmpty() && raw !in message) "$message\n$raw" else message
    }

    private companion object {
        const val DONE = "[DONE]"
    }
}

private class OpenAiSseApiException(override val message: String, val body: JsonElement) :
    Exception(message)

/** The SDK's legacy SSE decoder raises API errors before dispatching JSON events to pi. */
internal fun checkOpenAiSseError(eventName: String?, data: JsonElement) {
    if (eventName?.startsWith("thread.") == true) return
    val nestedError = (data as? JsonObject)?.get("error")
    val body = if (eventName == "error") {
        nestedError?.takeUnless { it is JsonNull } ?: data
    } else {
        nestedError?.takeIf { it.isTruthyErrorValue() } ?: return
    }
    val detail = (body as? JsonObject)?.get("message")
    val message = when {
        detail != null && detail.isTruthyErrorValue() -> detail.stringOrNull() ?: detail.toString()
        body.isTruthyErrorValue() -> body.toString()
        else -> "(no status code or body)"
    }
    throw OpenAiSseApiException(message, body)
}

private fun JsonElement.isTruthyErrorValue(): Boolean = when (this) {
    JsonNull -> false

    is JsonPrimitive -> if (isString) {
        content.isNotEmpty()
    } else {
        strictBooleanOrNull() ?: (strictDoubleOrNull()?.let { it != 0.0 && !it.isNaN() } == true)
    }

    else -> true
}

private fun sessionAffinityHeaders(model: Model, cacheSessionId: String?): Map<String, String> {
    if (cacheSessionId == null || !model.compat.sendSessionAffinityHeaders) return emptyMap()
    val format = model.compat.sessionAffinityFormat
        ?: detectSessionAffinityFormat(model)
    return when (format) {
        SessionAffinityFormat.OPENROUTER -> mapOf("x-session-id" to cacheSessionId)

        SessionAffinityFormat.OPENAI, SessionAffinityFormat.OPENAI_NOSESSION -> buildMap {
            if (format == SessionAffinityFormat.OPENAI) put("session_id", cacheSessionId)
            put("x-client-request-id", cacheSessionId)
            put("x-session-affinity", cacheSessionId)
        }
    }
}

private suspend fun kotlinx.coroutines.flow.FlowCollector<AssistantMessageEvent>.emitAll(
    events: List<AssistantMessageEvent>
) {
    for (event in events) emit(event)
}

/**
 * Accumulates streamed content into block events. Snapshots materialize
 * only at boundaries — the message start, each block's start/end, done, and
 * the error path — while deltas append into per-block builders; immutable
 * content values are cached per block and reused while unchanged, so a
 * boundary snapshot re-renders only the blocks a delta landed in.
 * Streamed `tool_calls[].function.arguments` fragments feed one
 * [ToolCallArgumentsStream] per call, whose partial arguments replace the
 * block's at every fragment and whose finished text is parsed once at the
 * end, exactly like upstream. `custom` tool-call input
 * accumulates raw fragments through [GrammarToolInputJsonBuffer], which
 * yields the JSON-encoded delta view while the accumulated input is stored
 * as the arguments object's sole property.
 */
internal class StreamingState(private val model: Model, private val timestampMs: Long) {
    private sealed interface Block {
        data object Text : Block
        data object Thinking : Block
        data class Tool(val accumulator: ToolCallAccumulator) : Block
    }

    internal class ToolCallAccumulator {
        var id: String = ""
        var name: String = ""
        val argumentsStream = ToolCallArgumentsStream()
        var arguments: JsonObject = JsonObject(emptyMap())
        var argumentsError: String? = null

        /** Grammar input buffer for `custom` tool calls; null for function calls. */
        var customInput: CustomToolInput? = null
    }

    /** Grammar input property and JSON buffer for `custom` tool calls. */
    internal class CustomToolInput(
        val property: String,
        val jsonBuffer: GrammarToolInputJsonBuffer = GrammarToolInputJsonBuffer()
    )

    private fun appendCustomToolCallInput(
        accumulator: ToolCallAccumulator,
        inputDelta: String
    ): String? {
        val customInput = accumulator.customInput ?: return null
        val delta = appendGrammarToolInputJsonDelta(
            customInput.jsonBuffer,
            customInput.property,
            inputDelta
        )
        accumulator.arguments =
            buildJsonObject { put(customInput.property, customInput.jsonBuffer.input) }
        return delta
    }

    private fun closeCustomToolCallInput(accumulator: ToolCallAccumulator): String? {
        val customInput = accumulator.customInput ?: return null
        val delta = closeGrammarToolInputJson(
            customInput.jsonBuffer,
            customInput.property,
            null
        )
        accumulator.arguments =
            buildJsonObject { put(customInput.property, customInput.jsonBuffer.input) }
        return delta
    }

    private val blocks = mutableListOf<Block>()

    /** Cached rendered content per block index; null when stale. */
    private val builtBlocks = mutableListOf<Content?>()

    private var textIndex = -1
    private var thinkingIndex = -1
    private val toolByIndex = mutableMapOf<Int, Int>() // stream index -> block index
    private val toolById = mutableMapOf<String, Int>()

    private val text = StringBuilder()
    private val thinking = StringBuilder()
    private var thinkingSignature: String? = null

    // Replay metadata is serialized only when the thinking block is finalized.
    private var streamedReasoningDetails: MutableList<JsonObject>? = null
    private var streamedReasoningField: String? = null
    private var streamedReasoningOpaque: String? = null

    private val isOpenRouter = isOpenRouterModel(model)
    private var nativeFinishReason: String? = null

    var usage: Usage = Usage()
    var stopReason: StopReason = StopReason.PENDING
    var errorMessage: String? = null
    var rawStopReason: String? = null
    var responseId: String? = null
    var responseModel: String? = null
    var hasFinishReason: Boolean = false

    /** Set when the `[DONE]` marker arrives; collection stops promptly after. */
    var done: Boolean = false
        private set

    fun markDone() {
        done = true
    }

    fun recordFinishReason(choice: JsonObject) {
        if (isOpenRouter) {
            // A trailing chunk may repeat finish_reason without the native reason.
            nativeFinishReason = choice.truthyString("native_finish_reason") ?: nativeFinishReason
        }
        val raw = choice.truthyString("finish_reason") ?: return
        val (reason, error) = mapStopReason(raw)
        val distinctNativeReason = nativeFinishReason?.takeUnless { it == raw }
        rawStopReason = distinctNativeReason?.let { "$raw.$it" } ?: raw
        stopReason = reason
        if (error != null) {
            errorMessage =
                distinctNativeReason?.let { "$error (native_finish_reason: $it)" } ?: error
        }
        hasFinishReason = true
    }

    fun flagOpenRouterEmptyStop() {
        val native = nativeFinishReason ?: return
        if (stopReason != StopReason.STOP ||
            !native.equals("malformed_response", ignoreCase = true)
        ) {
            return
        }
        if (trimJsWhitespace(text.toString()).isNotEmpty() || hasToolCalls()) return
        stopReason = StopReason.ERROR
        errorMessage = "OpenRouter returned an empty response (native_finish_reason: $native)"
    }

    private fun mapStopReason(reason: String): Pair<StopReason, String?> = when (reason) {
        "stop", "end" -> StopReason.STOP to null
        "length" -> StopReason.LENGTH to null
        "function_call", "tool_calls" -> StopReason.TOOL_USE to null
        "content_filter" -> StopReason.ERROR to "Provider finish_reason: content_filter"
        "network_error" -> StopReason.ERROR to "Provider finish_reason: network_error"
        else -> StopReason.ERROR to "Provider finish_reason: $reason"
    }

    fun start(): List<AssistantMessageEvent> = listOf(AssistantMessageEvent.Start(snapshot()))

    private fun addBlock(block: Block) {
        blocks.add(block)
        builtBlocks.add(null)
    }

    private fun invalidate(index: Int) {
        builtBlocks[index] = null
    }

    fun hasToolCalls(): Boolean = blocks.any { it is Block.Tool }

    fun appendText(delta: String): List<AssistantMessageEvent> {
        val events = mutableListOf<AssistantMessageEvent>()
        if (textIndex == -1) {
            textIndex = blocks.size
            addBlock(Block.Text)
            events.add(AssistantMessageEvent.TextStart(textIndex, snapshot()))
        }
        text.append(delta)
        invalidate(textIndex)
        events.add(AssistantMessageEvent.TextDelta(textIndex, delta))
        return events
    }

    fun appendThinking(delta: String, signature: String): List<AssistantMessageEvent> {
        val events = ensureThinkingBlock(signature)
        streamedReasoningField = signature
        thinking.append(delta)
        invalidate(thinkingIndex)
        events.add(AssistantMessageEvent.ThinkingDelta(thinkingIndex, delta))
        return events
    }

    private fun ensureThinkingBlock(signature: String): MutableList<AssistantMessageEvent> {
        val events = mutableListOf<AssistantMessageEvent>()
        if (thinkingIndex == -1) {
            thinkingIndex = blocks.size
            addBlock(Block.Thinking)
            thinkingSignature = signature
            events.add(AssistantMessageEvent.ThinkingStart(thinkingIndex, snapshot()))
        }
        return events
    }

    fun appendReasoningDetail(detail: JsonObject): List<AssistantMessageEvent> {
        val events = ensureThinkingBlock("")
        val details = streamedReasoningDetails ?: mutableListOf<JsonObject>().also {
            streamedReasoningDetails = it
        }
        appendOpenAiReasoningDetail(details, detail)
        return events
    }

    fun appendReasoningOpaque(opaque: String): List<AssistantMessageEvent> {
        val events = ensureThinkingBlock("")
        // Copilot replays the latest opaque segment with the concatenated reasoning text.
        streamedReasoningOpaque = opaque
        return events
    }

    fun applyStreamedReplayData() {
        val signature = streamedReasoningDetails?.let {
            CompletionsThinkingSignature.Details(JsonArray(it))
        } ?: streamedReasoningOpaque?.let {
            CompletionsThinkingSignature.Opaque(streamedReasoningField, it)
        } ?: return
        thinkingSignature = encodeThinkingSignature(signature)
        invalidate(thinkingIndex)
    }

    fun appendToolCallDelta(
        delta: JsonObject,
        grammarToolInputProperties: Map<String, String>
    ): List<AssistantMessageEvent> {
        val events = mutableListOf<AssistantMessageEvent>()
        val streamIndex = delta.long("index")?.toInt()
        val id = delta.str("id")
        val function = delta.obj("function")
        val custom = delta.obj("custom")
        val name = function?.get("name").strOrNull() ?: custom?.get("name").strOrNull() ?: ""

        var blockIndex = streamIndex?.let { toolByIndex[it] }
        if (blockIndex == null && id != null && id.isNotEmpty()) blockIndex = toolById[id]
        if (blockIndex == null) {
            blockIndex = blocks.size
            val accumulator = ToolCallAccumulator()
            // The start snapshot is emitted with the scaffold (id/name) in
            // place, like pi's block creation.
            accumulator.id = id.orEmpty()
            accumulator.name = name
            // The "input" fallback should not be taken for declared tools;
            // for a made-up tool it at least keeps the input stashable.
            if (custom != null && function == null) {
                val customInputProperty = grammarToolInputProperties[name] ?: "input"
                accumulator.arguments = buildJsonObject { put(customInputProperty, "") }
                accumulator.customInput = CustomToolInput(customInputProperty)
            }
            addBlock(Block.Tool(accumulator))
            events.add(AssistantMessageEvent.ToolCallStart(blockIndex, snapshot()))
        }
        if (streamIndex != null) toolByIndex[streamIndex] = blockIndex
        if (id != null && id.isNotEmpty()) toolById[id] = blockIndex

        val accumulator = (blocks[blockIndex] as Block.Tool).accumulator
        if (id != null && id.isNotEmpty() && accumulator.id.isEmpty()) accumulator.id = id
        if (name.isNotEmpty() && accumulator.name.isEmpty()) accumulator.name = name
        if (custom != null && function == null && accumulator.customInput == null) {
            val customInputProperty = grammarToolInputProperties[accumulator.name] ?: "input"
            accumulator.arguments = buildJsonObject { put(customInputProperty, "") }
            accumulator.customInput = CustomToolInput(customInputProperty)
        }

        var argDelta = ""
        val arguments = function?.get("arguments").strOrNull()
        if (!arguments.isNullOrEmpty()) {
            argDelta = arguments
            accumulator.arguments = accumulator.argumentsStream.append(arguments)
        } else {
            val input = custom?.get("input").strOrNull()
            if (!input.isNullOrEmpty()) {
                argDelta = appendCustomToolCallInput(accumulator, input) ?: ""
            }
        }
        invalidate(blockIndex)

        events.add(AssistantMessageEvent.ToolCallDelta(blockIndex, argDelta))
        return events
    }

    /** Emits the terminal event for every open block, exactly once per block. */
    fun finish(): List<AssistantMessageEvent> {
        applyStreamedReplayData()
        val events = mutableListOf<AssistantMessageEvent>()
        blocks.forEachIndexed { index, block ->
            when (block) {
                Block.Text -> events.add(
                    AssistantMessageEvent.TextEnd(index, text.toString(), snapshot())
                )

                Block.Thinking -> events.add(
                    AssistantMessageEvent.ThinkingEnd(index, thinking.toString(), snapshot())
                )

                is Block.Tool -> {
                    val accumulator = block.accumulator
                    if (accumulator.customInput != null) {
                        closeCustomToolCallInput(accumulator)?.let { delta ->
                            events.add(AssistantMessageEvent.ToolCallDelta(index, delta))
                        }
                    } else {
                        val parsed = accumulator.argumentsStream.finish()
                        accumulator.arguments = parsed.arguments
                        accumulator.argumentsError = parsed.argumentsError
                    }
                    invalidate(index)
                    events.add(
                        AssistantMessageEvent.ToolCallEnd(
                            index,
                            toolCallOf(accumulator),
                            snapshot()
                        )
                    )
                }
            }
        }
        return events
    }

    private fun toolCallOf(accumulator: ToolCallAccumulator): ToolCall = ToolCall(
        id = accumulator.id,
        name = accumulator.name,
        arguments = accumulator.arguments,
        argumentsError = accumulator.argumentsError
    )

    fun snapshot(): AssistantMessage = AssistantMessage(
        content = blocks.indices.map { index ->
            builtBlocks[index] ?: when (blocks[index]) {
                Block.Text -> TextContent(text.toString())
                Block.Thinking -> ThinkingContent(thinking.toString(), thinkingSignature)
                is Block.Tool -> toolCallOf((blocks[index] as Block.Tool).accumulator)
            }.also { builtBlocks[index] = it }
        },
        api = model.api,
        provider = model.provider,
        model = model.id,
        usage = usage,
        stopReason = stopReason,
        errorMessage = errorMessage,
        rawStopReason = rawStopReason,
        responseId = responseId,
        responseModel = responseModel,
        timestamp = timestampMs
    )
}

object OpenAiCompletionsPayload {

    fun buildRequestBody(
        model: Model,
        context: TranscriptContext,
        options: OpenAiCompletionsOptions,
        compat: OpenAiCompletionsCompat = model.compat,
        cacheRetention: CacheRetention = OpenAiResponsesApi.resolveCacheRetention(
            options.cacheRetention,
            options.env
        ),
        grammarToolInputProperties: Map<String, String> = createGrammarToolInputProperties(
            getDeclaredTools(context.messages),
            compat.supportsOpenAIGrammarTools
        )
    ): JsonObject {
        val body = mutableMapOf<String, JsonElement>()
        body["model"] = JsonPrimitive(model.id)
        val messages =
            convertMessages(model, context, compat, grammarToolInputProperties).toMutableList()
        val cacheControl = getCompatCacheControl(compat, cacheRetention)
        body["stream"] = JsonPrimitive(true)

        val sendPromptCacheKey =
            (
                compat.promptCacheKeyMode == PromptCacheKeyMode.ENABLED ||
                    (
                        compat.promptCacheKeyMode == PromptCacheKeyMode.AUTO &&
                            (
                                model.baseUrl.contains("api.openai.com") ||
                                    (
                                        cacheRetention == CacheRetention.LONG &&
                                            compat.supportsLongCacheRetention
                                        )
                                )
                        )
                ) &&
                cacheRetention != CacheRetention.NONE
        if (sendPromptCacheKey) {
            clampOpenAIPromptCacheKey(options.sessionId)?.let {
                body["prompt_cache_key"] = JsonPrimitive(it)
            }
        }
        if (cacheRetention == CacheRetention.LONG && compat.supportsLongCacheRetention) {
            body["prompt_cache_retention"] = JsonPrimitive("24h")
        }

        if (compat.supportsUsageInStreaming) {
            body["stream_options"] = buildJsonObject { put("include_usage", true) }
        }
        if (compat.supportsStore) {
            body["store"] = JsonPrimitive(false)
        }

        options.maxTokens?.let { maxTokens ->
            val field = when (compat.maxTokensField) {
                MaxTokensField.MAX_TOKENS -> "max_tokens"
                MaxTokensField.MAX_COMPLETION_TOKENS -> "max_completion_tokens"
            }
            body[field] = JsonPrimitive(maxTokens)
        }
        options.temperature?.let { body["temperature"] = JsonPrimitive(it) }

        val transcriptTools = resolveTranscriptTools(
            context.messages,
            if (compat.supportsMidConvoSystemMessages && compat.supportsMidConvoToolAdditions) {
                TranscriptToolSupport.ADDITIONS
            } else {
                TranscriptToolSupport.NONE
            }
        )
        val tools: MutableList<JsonObject>? = if (transcriptTools.requestTools.isNotEmpty()) {
            transcriptTools.requestTools.map { convertTool(it, compat) }.toMutableList().also {
                if (compat.zaiToolStream) {
                    body["tool_stream"] = JsonPrimitive(true)
                }
            }
        } else if (compat.requiresToolsWithToolHistory && hasToolHistory(context.messages)) {
            mutableListOf()
        } else {
            null
        }
        if (cacheControl != null) {
            applyAnthropicCacheControl(messages, tools, cacheControl)
        }
        body["messages"] = JsonArray(messages.toList())
        tools?.let { body["tools"] = JsonArray(it.toList()) }

        mapToolChoice(options.toolChoice)?.let { body["tool_choice"] = it }

        model.compat.vllmPriority?.let { body["priority"] = JsonPrimitive(it) }

        applyThinking(model, options, compat)?.let { body.putAll(it) }
        compat.thinkingTokenBudgetField?.let { field ->
            resolveClampedThinkingBudget(model, options)?.let { budget ->
                body[field.wire] = JsonPrimitive(budget)
            }
        }

        resolveSamplingParams(
            model,
            options.reasoningEffort ?: ModelThinkingLevel.OFF,
            options.samplingParams
        )?.let { body.putAll(it) }

        return JsonObject(body)
    }

    private fun mapToolChoice(choice: ToolChoice?): JsonElement? = when (choice) {
        null -> null

        ToolChoice.Auto -> JsonPrimitive("auto")

        ToolChoice.None -> JsonPrimitive("none")

        ToolChoice.Any, ToolChoice.Required -> JsonPrimitive("required")

        is ToolChoice.Function -> buildJsonObject {
            put("type", "function")
            put("function", buildJsonObject { put("name", choice.name) })
        }
    }

    private fun resolveClampedThinkingBudget(
        model: Model,
        options: OpenAiCompletionsOptions
    ): Int? {
        if (!model.reasoning) return null
        val level = options.reasoningEffort?.toThinkingLevelOrNull() ?: return null
        val budget = thinkingBudgetForLevel(level, options.thinkingBudgets)
        return clampThinkingBudgetToAnswerRoom(budget, options.maxTokens ?: model.maxTokens)
            .takeIf { it > 0 }
    }

    private fun applyThinking(
        model: Model,
        options: OpenAiCompletionsOptions,
        compat: OpenAiCompletionsCompat
    ): Map<String, JsonElement>? {
        if (!model.reasoning) return null
        // Direct OFF never enables reasoning; it is equivalent to no effort.
        val effort = options.reasoningEffort?.takeIf { it != ModelThinkingLevel.OFF }
        val map = model.thinkingLevelMap

        /**
         * Unspecified passes the level through; an explicit null entry omits
         * the field.
         *
         * Divergence (unreachable via [streamSimple]): in pi's zai/baseten
         * branches an explicit null omits the field (typeof check), matching
         * this behavior — but its qwen/deepseek/together/openrouter/plain
         * branches fall back to the raw level name (`map[level] ?? level`).
         * Those branches can only see an explicitly-null level through a
         * direct `stream()` call here, because [streamSimple] clamps through
         * `getSupportedThinkingLevels`, which never selects an explicit-null
         * level; a direct caller passing one diverges (field omitted instead
         * of the raw level name).
         */
        fun mappedEffort(level: ModelThinkingLevel): String? {
            if (map == null) return level.name.lowercase()
            return if (map.isSpecified(level)) map.forLevel(level) else level.name.lowercase()
        }

        /** True only for an explicit null OFF entry in the level map. */
        val explicitNullOff = map?.isSpecified(ModelThinkingLevel.OFF) == true &&
            map.forLevel(ModelThinkingLevel.OFF) == null

        fun effortParam(): Pair<String, JsonElement>? =
            mappedEffort(effort!!)?.let { "reasoning_effort" to JsonPrimitive(it) }

        when (compat.thinkingFormat) {
            ThinkingFormat.ZAI -> {
                val thinking = if (effort != null) {
                    buildJsonObject {
                        put("type", "enabled")
                        put("clear_thinking", false)
                    }
                } else {
                    buildJsonObject { put("type", "disabled") }
                }
                val params = mutableListOf<Pair<String, JsonElement>>("thinking" to thinking)
                if (effort != null && compat.supportsReasoningEffort) {
                    effortParam()?.let { params.add(it) }
                }
                return params.toMap()
            }

            ThinkingFormat.QWEN -> {
                val params =
                    mutableListOf<Pair<String, JsonElement>>(
                        "enable_thinking" to JsonPrimitive(effort != null)
                    )
                if (effort != null && compat.supportsReasoningEffort) {
                    effortParam()?.let { params.add(it) }
                }
                return params.toMap()
            }

            ThinkingFormat.DEEPSEEK, ThinkingFormat.ANT_LING -> {
                val params = mutableListOf<Pair<String, JsonElement>>()
                val thinking = if (effort != null) {
                    "enabled"
                } else if (!explicitNullOff) {
                    "disabled"
                } else {
                    null
                }
                thinking?.let { params.add("thinking" to buildJsonObject { put("type", it) }) }
                if (effort != null && compat.supportsReasoningEffort) {
                    effortParam()?.let { params.add(it) }
                }
                return params.toMap()
            }

            ThinkingFormat.OPENROUTER -> {
                val offEffort = map?.takeIf { it.isSpecified(ModelThinkingLevel.OFF) }
                    ?.forLevel(ModelThinkingLevel.OFF)
                val effortValue = when {
                    effort != null -> mappedEffort(effort)
                    !explicitNullOff -> offEffort ?: "none"
                    else -> null
                }
                return effortValue?.let {
                    mapOf("reasoning" to buildJsonObject { put("effort", it) })
                }
            }

            ThinkingFormat.TOGETHER -> {
                val params = mutableListOf<Pair<String, JsonElement>>(
                    "reasoning" to buildJsonObject { put("enabled", effort != null) }
                )
                if (effort != null && compat.supportsReasoningEffort) {
                    effortParam()?.let { params.add(it) }
                }
                return params.toMap()
            }

            ThinkingFormat.BASETEN -> {
                val params = mutableListOf<Pair<String, JsonElement>>()
                buildChatTemplateValues(compat, effort, map)?.let {
                    params.add("chat_template_args" to it)
                }
                if (compat.supportsReasoningEffort) {
                    // With null effort, only the mapped OFF entry is sent; no fallback.
                    val value = if (effort != null) {
                        mappedEffort(effort)
                    } else {
                        map?.takeIf { it.isSpecified(ModelThinkingLevel.OFF) }
                            ?.forLevel(ModelThinkingLevel.OFF)
                    }
                    value?.let { params.add("reasoning_effort" to JsonPrimitive(it)) }
                }
                return params.toMap()
            }

            ThinkingFormat.OPENAI -> {
                if (!compat.supportsReasoningEffort) return null
                if (effort != null) {
                    return effortParam()?.let { mapOf(it) }
                }
                // Only an explicitly mapped non-null off value is sent.
                val off = if (map?.isSpecified(ModelThinkingLevel.OFF) == true) {
                    map.forLevel(ModelThinkingLevel.OFF)
                } else {
                    null
                }
                return off?.let { mapOf("reasoning_effort" to JsonPrimitive(it)) }
            }
        }
    }

    private fun buildChatTemplateValues(
        compat: OpenAiCompletionsCompat,
        effort: ModelThinkingLevel?,
        map: ThinkingLevelMap?
    ): JsonObject? {
        fun resolve(value: ChatTemplateKwargValue): JsonElement? = when (value) {
            is ChatTemplateKwargValue.Scalar -> value.value

            is ChatTemplateKwargValue.Ref -> {
                if (effort == null && value.omitWhenOff) return@resolve null
                when (value.varName) {
                    "thinking.enabled" -> JsonPrimitive(effort != null)

                    "thinking.budget" -> null

                    // thinking budgets unsupported here
                    "thinking.effort" -> {
                        if (effort != null) {
                            // Explicit null mapping omits; unspecified falls back to the level name.
                            val mapped = if (map?.isSpecified(effort) == true) {
                                map.forLevel(effort)
                            } else {
                                effort.name.lowercase()
                            }
                            mapped?.let { JsonPrimitive(it) }
                        } else {
                            // No effort: only an explicitly mapped OFF string is sent.
                            map?.takeIf { it.isSpecified(ModelThinkingLevel.OFF) }
                                ?.forLevel(ModelThinkingLevel.OFF)
                                ?.let { JsonPrimitive(it) as JsonElement }
                        }
                    }

                    else -> null
                }
            }
        }

        val resolved = compat.chatTemplateArgs.mapNotNull { (k, v) ->
            resolve(v)?.let { k to it }
        }
        return resolved.toMap().takeIf { it.isNotEmpty() }?.let { JsonObject(it) }
    }

    internal data class OpenAiCompatCacheControl(val type: String, val ttl: String?) {
        fun toJson(): JsonObject = buildJsonObject {
            put("type", type)
            ttl?.let { put("ttl", it) }
        }
    }

    internal fun getCompatCacheControl(
        compat: OpenAiCompletionsCompat,
        cacheRetention: CacheRetention
    ): OpenAiCompatCacheControl? {
        if (compat.cacheControlFormat != CacheControlFormat.ANTHROPIC ||
            cacheRetention == CacheRetention.NONE
        ) {
            return null
        }
        val ttl = if (cacheRetention == CacheRetention.LONG &&
            compat.supportsLongCacheRetention
        ) {
            "1h"
        } else {
            null
        }
        return OpenAiCompatCacheControl(type = "ephemeral", ttl = ttl)
    }

    /**
     * pi mutates the converted payload objects in place; the immutable JSON
     * values are rebuilt here instead.
     */
    internal fun applyAnthropicCacheControl(
        messages: MutableList<JsonObject>,
        tools: MutableList<JsonObject>?,
        cacheControl: OpenAiCompatCacheControl
    ) {
        addCacheControlToSystemPrompt(messages, cacheControl)
        addCacheControlToLastTool(tools, cacheControl)
        addCacheControlToLastConversationMessage(messages, cacheControl)
    }

    /** Only the first system/developer message is considered; no fallback when it has no markable text. */
    private fun addCacheControlToSystemPrompt(
        messages: MutableList<JsonObject>,
        cacheControl: OpenAiCompatCacheControl
    ) {
        val index = messages.indexOfFirst { message ->
            message.str("role") == "system" || message.str("role") == "developer"
        }
        if (index >= 0) {
            addCacheControlToTextContent(messages, index, cacheControl)
        }
    }

    private fun addCacheControlToLastConversationMessage(
        messages: MutableList<JsonObject>,
        cacheControl: OpenAiCompatCacheControl
    ) {
        for (i in messages.indices.reversed()) {
            val role = messages[i].str("role")
            if (role == "user" || role == "assistant" || role == "tool") {
                if (addCacheControlToTextContent(messages, i, cacheControl)) {
                    return
                }
            }
        }
    }

    private fun addCacheControlToLastTool(
        tools: MutableList<JsonObject>?,
        cacheControl: OpenAiCompatCacheControl
    ) {
        if (tools.isNullOrEmpty()) return
        tools[tools.size - 1] =
            JsonObject(tools.last() + ("cache_control" to cacheControl.toJson()))
    }

    /**
     * Anthropic cache_control attaches to text content parts, not messages:
     * string content is rewritten to a single text part, array content is
     * marked on its last text part, and empty/absent text is not markable.
     */
    private fun addCacheControlToTextContent(
        messages: MutableList<JsonObject>,
        index: Int,
        cacheControl: OpenAiCompatCacheControl
    ): Boolean {
        val message = messages[index]
        return when (val content = message["content"] ?: return false) {
            is JsonPrimitive -> {
                val text = content.contentOrNull
                if (text == null || text.isEmpty()) return false
                messages[index] = JsonObject(
                    message + (
                        "content" to JsonArray(
                            listOf(
                                buildJsonObject {
                                    put("type", "text")
                                    put("text", text)
                                    put("cache_control", cacheControl.toJson())
                                }
                            )
                        )
                        )
                )
                true
            }

            is JsonArray -> {
                for (j in content.indices.reversed()) {
                    val part = content[j]
                    if (part is JsonObject && part.str("type") == "text") {
                        val newContent = content.toMutableList().also {
                            it[j] = JsonObject(part + ("cache_control" to cacheControl.toJson()))
                        }
                        messages[index] = JsonObject(message + ("content" to JsonArray(newContent)))
                        return true
                    }
                }
                false
            }

            else -> false
        }
    }

    fun convertMessages(
        model: Model,
        context: TranscriptContext,
        compat: OpenAiCompletionsCompat = model.compat,
        grammarToolInputProperties: Map<String, String> = emptyMap()
    ): List<JsonObject> {
        val normalizedContext = resolveTranscript(context, compat.supportsMidConvoSystemMessages)
        val params = mutableListOf<JsonObject>()
        val transcriptTools = resolveTranscriptTools(
            normalizedContext.messages,
            if (compat.supportsMidConvoSystemMessages && compat.supportsMidConvoToolAdditions) {
                TranscriptToolSupport.ADDITIONS
            } else {
                TranscriptToolSupport.NONE
            }
        )
        val supportsDeveloperRole = compat.supportsDeveloperRole
            ?: (model.provider == "openai" || model.baseUrl.contains("api.openai.com"))
        val instructionRole = if (model.reasoning && supportsDeveloperRole) {
            "developer"
        } else {
            "system"
        }

        val messages =
            transformMessages(normalizedContext.messages, model) { id, _ ->
                normalizeToolCallId(id, model.provider)
            }
        var i = 0
        var systemIndex = 0
        var lastRole: MessageRole? = null
        while (i < messages.size) {
            val msg = messages[i]
            // Some providers don't allow user messages directly after tool results.
            if (compat.requiresAssistantAfterToolResult &&
                lastRole == MessageRole.TOOL_RESULT &&
                msg.role == MessageRole.USER
            ) {
                params.add(
                    buildJsonObject {
                        put("role", "assistant")
                        put("content", "I have processed the tool results.")
                    }
                )
            }
            when (msg.role) {
                MessageRole.SYSTEM -> {
                    val system = msg as SystemMessage
                    // transformMessages keeps system messages in order, so their position matches the transcript.
                    val addedTools =
                        if (systemIndex++ >= transcriptTools.foldedSystemMessages) {
                            system.toolsAdded.orEmpty()
                        } else {
                            emptyList()
                        }
                    if (addedTools.isNotEmpty()) {
                        // Kimi accepts a system message with a bare `tools` array and no content.
                        params.add(
                            buildJsonObject {
                                put("role", "system")
                                put("tools", JsonArray(addedTools.map { convertTool(it, compat) }))
                            }
                        )
                    }
                    val text =
                        if (i ==
                            0
                        ) {
                            getSystemMessageText(system)
                        } else {
                            renderSystemMessageUpdate(system)
                        }
                    if (text.isNotEmpty()) {
                        params.add(
                            buildJsonObject {
                                put("role", instructionRole)
                                put("content", sanitizeSurrogates(text))
                            }
                        )
                    }
                }

                MessageRole.USER ->
                    convertUserMessage(msg as works.resolve.pathfinder.ai.UserMessage)
                        ?.let { params.add(it) }

                MessageRole.ASSISTANT ->
                    convertAssistantMessage(
                        model,
                        msg as works.resolve.pathfinder.ai.AssistantMessage,
                        compat,
                        grammarToolInputProperties
                    )
                        ?.let { params.add(it) }

                MessageRole.TOOL_RESULT -> {
                    var j = i
                    val imageParts = mutableListOf<JsonElement>()
                    val supportsImage = model.input.contains(InputModality.IMAGE)
                    while (j < messages.size && messages[j].role == MessageRole.TOOL_RESULT) {
                        val toolMsg = messages[j] as works.resolve.pathfinder.ai.ToolResultMessage
                        val textResult = toolMsg.content
                            .filter { it.type == ContentType.TEXT }
                            .joinToString("\n") {
                                (it as works.resolve.pathfinder.ai.TextContent).text
                            }
                        val hasImages = toolMsg.content.any { it.type == ContentType.IMAGE }
                        val hasText = trimJsWhitespace(textResult).isNotEmpty()
                        val toolResultText = when {
                            hasText -> textResult
                            hasImages -> "(see attached image)"
                            else -> "(no tool output)"
                        }
                        val toolMessage = mutableMapOf<String, JsonElement>(
                            "role" to JsonPrimitive("tool"),
                            "content" to JsonPrimitive(sanitizeSurrogates(toolResultText)),
                            "tool_call_id" to JsonPrimitive(toolMsg.toolCallId)
                        )
                        if (compat.requiresToolResultName && toolMsg.toolName.isNotEmpty()) {
                            toolMessage["name"] = JsonPrimitive(toolMsg.toolName)
                        }
                        params.add(JsonObject(toolMessage))
                        if (supportsImage) {
                            toolMsg.content
                                .filter { it.type == ContentType.IMAGE }
                                .map { it as works.resolve.pathfinder.ai.ImageContent }
                                .forEach { imageParts.add(imagePart(it)) }
                        }
                        j++
                    }
                    i = j - 1
                    if (imageParts.isNotEmpty()) {
                        if (compat.requiresAssistantAfterToolResult) {
                            params.add(
                                buildJsonObject {
                                    put("role", "assistant")
                                    put("content", "I have processed the tool results.")
                                }
                            )
                        }
                        params.add(
                            buildJsonObject {
                                put("role", "user")
                                put(
                                    "content",
                                    buildJsonArray {
                                        add(
                                            buildJsonObject {
                                                put("type", "text")
                                                put("text", "Attached image(s) from tool result:")
                                            }
                                        )
                                        imageParts.forEach { add(it) }
                                    }
                                )
                            }
                        )
                        lastRole = MessageRole.USER
                    } else {
                        lastRole = MessageRole.TOOL_RESULT
                    }
                    i++
                    continue
                }
            }
            lastRole = msg.role
            i++
        }
        return params
    }

    /**
     * Splits pipe-separated ids coming from Responses-style providers
     * (`{call_id}|{item_id}`), where item ids can be 400+ chars of special
     * chars, and recombines them as `{callId}_{itemId}` so multiple tool
     * calls sharing a call_id stay unique. Results longer than 40 chars (the
     * OpenAI limit) are truncated with a hash suffix. Plain ids are truncated
     * to 40 chars only for provider "openai".
     */
    private fun normalizeToolCallId(id: String, provider: String): String {
        if ("|" in id) {
            val separatorIndex = id.indexOf("|")
            val callId = id.substring(0, separatorIndex).replace(Regex("[^a-zA-Z0-9_-]"), "_")
            val itemId = id.substring(separatorIndex + 1).replace(Regex("[^a-zA-Z0-9_-]"), "_")
            val combinedId = if (itemId.isNotEmpty()) "${callId}_$itemId" else callId
            if (combinedId.length <= 40) return combinedId
            val hash = shortHash(id).take(8)
            val prefix = callId.take(maxOf(1, 40 - hash.length - 1))
            return "${prefix}_$hash"
        }

        if (provider == "openai") return if (id.length > 40) id.take(40) else id
        return id
    }

    /** Each block keeps its wire slot; text and images interleave like pi's part mapping. */
    private fun convertUserMessage(msg: works.resolve.pathfinder.ai.UserMessage): JsonObject? {
        if (msg.content.isEmpty()) return null
        return buildJsonObject {
            put("role", "user")
            put(
                "content",
                buildJsonArray {
                    msg.content.forEach { item ->
                        if (item is works.resolve.pathfinder.ai.TextContent) {
                            add(
                                buildJsonObject {
                                    put("type", "text")
                                    put("text", sanitizeSurrogates(item.text))
                                }
                            )
                        } else {
                            add(imagePart(item as works.resolve.pathfinder.ai.ImageContent))
                        }
                    }
                }
            )
        }
    }

    private fun imagePart(image: works.resolve.pathfinder.ai.ImageContent): JsonObject =
        buildJsonObject {
            put("type", "image_url")
            put(
                "image_url",
                buildJsonObject {
                    put("url", "data:${image.mimeType};base64,${image.data}")
                }
            )
        }

    /** Returns null for assistant messages with no content and no tool calls. */
    private fun convertAssistantMessage(
        model: Model,
        msg: works.resolve.pathfinder.ai.AssistantMessage,
        compat: OpenAiCompletionsCompat,
        grammarToolInputProperties: Map<String, String>
    ): JsonObject? {
        val assistant = mutableMapOf<String, JsonElement>()

        val text = sanitizeSurrogates(
            msg.content.filter { it.type == ContentType.TEXT }
                .map { (it as works.resolve.pathfinder.ai.TextContent).text }
                .filter { it.isNotBlank() }
                .joinToString("")
        )

        val thinkingBlocks = msg.content.filter { it.type == ContentType.THINKING }
            .map { it as works.resolve.pathfinder.ai.ThinkingContent }
        val nonEmptyThinking = thinkingBlocks.filter { trimJsWhitespace(it.thinking).isNotEmpty() }
        val toolCalls = msg.content.filter { it.type == ContentType.TOOL_CALL }
            .map { it as works.resolve.pathfinder.ai.ToolCall }

        val reasoningReplay = resolveReasoningReplay(thinkingBlocks, toolCalls)

        if (compat.requiresThinkingAsText && nonEmptyThinking.isNotEmpty()) {
            val thinkingText =
                sanitizeSurrogates(nonEmptyThinking.joinToString("\n\n") { it.thinking })
            val parts = buildJsonArray {
                add(
                    buildJsonObject {
                        put("type", "text")
                        put("text", thinkingText)
                    }
                )
                if (text.isNotEmpty()) {
                    add(
                        buildJsonObject {
                            put("type", "text")
                            put("text", text)
                        }
                    )
                }
            }
            assistant["content"] = parts
        } else if (text.isNotEmpty()) {
            // Plain string content is the standard format; block arrays make
            // some models mirror the structure literally.
            assistant["content"] = JsonPrimitive(text)
        } else {
            assistant["content"] =
                if (compat.requiresAssistantAfterToolResult ||
                    compat.requiresNonNullAssistantContent
                ) {
                    JsonPrimitive("")
                } else {
                    JsonNull
                }
        }

        if (!compat.requiresThinkingAsText && nonEmptyThinking.isNotEmpty()) {
            var field = when (reasoningReplay) {
                is CompletionsThinkingSignature.Field -> reasoningReplay.field
                is CompletionsThinkingSignature.Opaque -> reasoningReplay.field
                else -> null
            }
            if (model.provider == "opencode-go" && field == "reasoning") {
                field = "reasoning_content"
            }
            if (field != null) {
                assistant[field] =
                    JsonPrimitive(nonEmptyThinking.joinToString("\n") { it.thinking })
            }
        }

        if (toolCalls.isNotEmpty()) {
            assistant["tool_calls"] = JsonArray(
                toolCalls.map { call ->
                    val customInputProperty = grammarToolInputProperties[call.name]
                    if (customInputProperty != null) {
                        buildJsonObject {
                            put("id", call.id)
                            put("type", "custom")
                            put(
                                "custom",
                                buildJsonObject {
                                    put("name", call.name)
                                    put(
                                        "input",
                                        sanitizeSurrogates(
                                            getGrammarToolInput(
                                                call.name,
                                                call.arguments,
                                                customInputProperty
                                            )
                                        )
                                    )
                                }
                            )
                        }
                    } else {
                        buildJsonObject {
                            put("id", call.id)
                            put("type", "function")
                            put(
                                "function",
                                buildJsonObject {
                                    put("name", call.name)
                                    put("arguments", JsonPrimitive(call.arguments.toString()))
                                }
                            )
                        }
                    }
                }
            )
        }

        when (reasoningReplay) {
            is CompletionsThinkingSignature.Details -> assistant["reasoning_details"] =
                reasoningReplay.details

            is CompletionsThinkingSignature.Opaque -> assistant["reasoning_opaque"] =
                JsonPrimitive(reasoningReplay.opaque)

            else -> Unit
        }

        // DeepSeek-style endpoints reject replayed assistant messages without
        // reasoning_content when the model reasons; send an empty string.
        if (compat.requiresReasoningContentOnAssistantMessages &&
            model.reasoning &&
            !assistant.containsKey("reasoning_content")
        ) {
            assistant["reasoning_content"] = JsonPrimitive("")
        }

        val content = assistant["content"]
        val hasContent = when (content) {
            is JsonPrimitive -> content.isString && content.content.isNotEmpty()
            is JsonArray -> content.isNotEmpty()
            else -> false
        }
        if (!hasContent && !assistant.containsKey("tool_calls")) {
            return null
        }
        return JsonObject(mapOf("role" to JsonPrimitive("assistant")) + assistant)
    }

    private fun convertTool(tool: Tool, compat: OpenAiCompletionsCompat): JsonObject {
        val grammar = resolveGrammarConstrainedSampling(tool, compat.supportsOpenAIGrammarTools)
        if (grammar != null) {
            return buildJsonObject {
                put("type", "custom")
                put(
                    "custom",
                    buildJsonObject {
                        put("name", tool.name)
                        put("description", tool.description)
                        put(
                            "format",
                            buildJsonObject {
                                put("type", "grammar")
                                put(
                                    "grammar",
                                    buildJsonObject {
                                        put(
                                            "syntax",
                                            if (grammar.format == GrammarConstrainedFormat.LARK) {
                                                "lark"
                                            } else {
                                                "regex"
                                            }
                                        )
                                        put("definition", grammar.definition)
                                    }
                                )
                            }
                        )
                    }
                )
            }
        }
        val strict = resolveJsonSchemaStrictSampling(tool, compat.supportsStrictMode)
        return buildJsonObject {
            put("type", "function")
            put(
                "function",
                buildJsonObject {
                    put("name", tool.name)
                    put("description", tool.description)
                    put("parameters", getJsonSchemaToolParameters(tool, strict))
                    // Some providers reject unknown fields.
                    if (compat.supportsStrictMode) put("strict", strict ?: false)
                }
            )
        }
    }

    private fun hasToolHistory(messages: List<Message>): Boolean = messages.any { msg ->
        msg.role == MessageRole.TOOL_RESULT ||
            (msg as? works.resolve.pathfinder.ai.AssistantMessage)?.content?.any {
                it.type ==
                    ContentType.TOOL_CALL
            } ==
            true
    }
}
