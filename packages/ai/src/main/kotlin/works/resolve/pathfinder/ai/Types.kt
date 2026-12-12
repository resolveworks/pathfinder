package works.resolve.pathfinder.ai

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import works.resolve.pathfinder.ai.api.OpenAiCompletionsOptions
import works.resolve.pathfinder.ai.utils.AssistantMessageDiagnostic
import works.resolve.pathfinder.ai.utils.ClientIdentity
import works.resolve.pathfinder.ai.utils.ClientIdentityTarget
import works.resolve.pathfinder.ai.utils.optionsToString
import works.resolve.pathfinder.ai.utils.redactedSecret
import works.resolve.pathfinder.telemetry.TelemetrySpan

/**
 * Twin of pi's `packages/ai/src/types.ts` (one file upstream; sections here
 * follow its order): thinking levels, cache retention and transport, content
 * and message types, usage/tool-choice/context/tool/constrained-sampling,
 * the assistant-message event protocol and stream options, the model shape
 * with cost and compat settings, and the [ChatApi] stream contract
 * (upstream `ProviderStreams.streamSimple`).
 */

enum class ThinkingLevel { MINIMAL, LOW, MEDIUM, HIGH, XHIGH, MAX }

/** Opaque per-model sampling parameters; adapters merge them into the request body. */
typealias SamplingParams = Map<String, JsonElement>

typealias SamplingParamsByThinkingLevel = Map<ModelThinkingLevel, SamplingParams>

/**
 * Thinking level including "off". [wire] is the persisted wire name
 * (`thinking_level_change` session entries and settings).
 */
enum class ModelThinkingLevel(val wire: String) {
    OFF("off"),
    MINIMAL("minimal"),
    LOW("low"),
    MEDIUM("medium"),
    HIGH("high"),
    XHIGH("xhigh"),
    MAX("max")
}

/**
 * Decodes a thinking-level wire string (session entries, settings); null
 * for unknown values — never `valueOf` untrusted input.
 */
fun modelThinkingLevelFromWire(wire: String): ModelThinkingLevel? = when (wire) {
    "off" -> ModelThinkingLevel.OFF
    "minimal" -> ModelThinkingLevel.MINIMAL
    "low" -> ModelThinkingLevel.LOW
    "medium" -> ModelThinkingLevel.MEDIUM
    "high" -> ModelThinkingLevel.HIGH
    "xhigh" -> ModelThinkingLevel.XHIGH
    "max" -> ModelThinkingLevel.MAX
    else -> null
}

/**
 * Mapping up is total — every [ThinkingLevel] names exactly one
 * [ModelThinkingLevel]. Explicit `when` (not `valueOf(name)`) so a new
 * upstream level forces an update here instead of failing at runtime.
 */
fun ThinkingLevel.toModelThinkingLevel(): ModelThinkingLevel = when (this) {
    ThinkingLevel.MINIMAL -> ModelThinkingLevel.MINIMAL
    ThinkingLevel.LOW -> ModelThinkingLevel.LOW
    ThinkingLevel.MEDIUM -> ModelThinkingLevel.MEDIUM
    ThinkingLevel.HIGH -> ModelThinkingLevel.HIGH
    ThinkingLevel.XHIGH -> ModelThinkingLevel.XHIGH
    ThinkingLevel.MAX -> ModelThinkingLevel.MAX
}

/**
 * Down direction of the `"off" | ThinkingLevel` union: OFF has no
 * [ThinkingLevel], so it maps to null and callers decide what "off" means
 * at their boundary.
 */
fun ModelThinkingLevel.toThinkingLevelOrNull(): ThinkingLevel? = when (this) {
    ModelThinkingLevel.OFF -> null
    ModelThinkingLevel.MINIMAL -> ThinkingLevel.MINIMAL
    ModelThinkingLevel.LOW -> ThinkingLevel.LOW
    ModelThinkingLevel.MEDIUM -> ThinkingLevel.MEDIUM
    ModelThinkingLevel.HIGH -> ThinkingLevel.HIGH
    ModelThinkingLevel.XHIGH -> ThinkingLevel.XHIGH
    ModelThinkingLevel.MAX -> ThinkingLevel.MAX
}

enum class CacheRetention { SHORT, LONG, NONE }

/**
 * Only the Codex adapter consumes the transport choice; other APIs ignore
 * it. AUTO is WebSocket-first with per-session SSE fallback.
 */
enum class Transport { SSE, WEBSOCKET, WEBSOCKET_CACHED, AUTO }

sealed class Content {
    abstract val type: ContentType
}

enum class ContentType { TEXT, THINKING, IMAGE, TOOL_CALL }

data class TextContent(
    val text: String,
    /**
     * Opaque thought-signature replay data Google attaches to a text part;
     * only meaningful for the same provider/model.
     */
    val textSignature: String? = null
) : Content() {
    override val type: ContentType get() = ContentType.TEXT
}

data class ThinkingContent(
    val thinking: String,
    /** Provider-specific opaque reasoning replay data (e.g. which wire field it came from). */
    val thinkingSignature: String? = null,
    /** True for Anthropic redacted_thinking blocks: opaque replay-only payload. */
    val redacted: Boolean = false
) : Content() {
    override val type: ContentType get() = ContentType.THINKING
}

data class ImageContent(
    /** Base64 encoded image data. */
    val data: String,
    val mimeType: String
) : Content() {
    override val type: ContentType get() = ContentType.IMAGE
}

data class ToolCall(
    val id: String,
    val name: String,
    /** Parsed JSON arguments object, accumulated from streamed fragments or replayed as-is. */
    val arguments: JsonObject,
    /**
     * Opaque thought-signature replay data Google attaches to a functionCall
     * part; only meaningful for the same provider/model.
     */
    val thoughtSignature: String? = null,
    /** OpenAI Responses namespace for dynamically loaded or namespaced tools. */
    val namespace: String? = null,
    /**
     * Set when the model's complete arguments text was not a valid JSON object.
     * [arguments] is then empty; describes the problem and includes the text the
     * model sent, so tool argument validation can report it back to the model.
     */
    val argumentsError: String? = null
) : Content() {
    override val type: ContentType get() = ContentType.TOOL_CALL
}

sealed class Message {
    abstract val role: MessageRole
    abstract val timestamp: Long
}

enum class MessageRole { SYSTEM, USER, ASSISTANT, TOOL_RESULT }

/**
 * System instructions and tool declarations at one point in the transcript.
 *
 * The leading system message is the system prompt. Later system messages change it:
 * [content] adds instructions from that point on, [sections] replace or remove named
 * prompt sections, and [toolsAdded]/[toolsRemoved] change the tool set. Replaying
 * every system message in order yields the current prompt and tools. Providers that
 * accept system messages mid-conversation send each one in place; other providers
 * rebuild the leading system message from the replayed state.
 *
 * Reduction: pi's content is `string | TextContent[]`; the port always stores the
 * structured form (an empty list for the plain empty string).
 */
data class SystemMessage(
    /** Instruction text. On the leading message this is the base prompt; later, additional instructions. */
    val content: List<TextContent>,
    /**
     * Named, ordered prompt sections rendered verbatim after [content]. The leading message
     * declares them; later messages replace sections by name, and a null value removes one.
     */
    val sections: Map<String, String?>? = null,
    /** Complete definitions of tools that become available at this point. */
    val toolsAdded: List<Tool>? = null,
    /** Tools that stop being available at this point. */
    val toolsRemoved: List<ToolReference>? = null,
    override val timestamp: Long = 0L
) : Message() {
    override val role: MessageRole get() = MessageRole.SYSTEM
}

data class UserMessage(
    // Reduction: pi's content also allows a plain string; the port accepts
    // only the structured array form — use [ofText] for the plain-string shape.
    val content: List<Content>,
    override val timestamp: Long = 0L
) : Message() {
    override val role: MessageRole get() = MessageRole.USER

    companion object {
        fun ofText(text: String, timestamp: Long = 0L) =
            UserMessage(listOf(TextContent(text)), timestamp)
    }
}

data class AssistantMessage(
    val content: List<Content>,
    /** API implementation identifier, e.g. "openai-completions". */
    val api: String,
    val provider: String,
    val model: String,
    val usage: Usage = Usage(),
    val stopReason: StopReason = StopReason.PENDING,
    val errorMessage: String? = null,
    val rawStopReason: String? = null,
    val responseId: String? = null,
    val responseModel: String? = null,
    /** Exact provider-native effort level used for this response. Absent for legacy or unmanaged responses. */
    val providerThinkingLevel: String? = null,
    /** Pi thinking level the agent loop requested for this response. Absent outside the agent loop. */
    val thinkingLevel: ModelThinkingLevel? = null,
    /** Redacted provider/runtime diagnostics for failures and recoveries. */
    val diagnostics: List<AssistantMessageDiagnostic> = emptyList(),
    /** Codex end-of-turn flag from the terminal response. */
    val endTurn: Boolean? = null,
    /** Unix timestamp in milliseconds when the request started. */
    override val timestamp: Long = 0L,
    /**
     * Milliseconds from [timestamp] until the response ended, measured with a monotonic clock. Set by
     * [Models.stream] on the final message of a response it saw start; absent for legacy messages.
     */
    val durationMs: Long? = null
) : Message() {
    override val role: MessageRole get() = MessageRole.ASSISTANT
}

data class ToolResultMessage(
    val toolCallId: String,
    val toolName: String,
    val content: List<Content>,
    /**
     * Arbitrary structured runtime/UI metadata attached to the result,
     * preserved verbatim; not a wire field — no provider adapter reads it.
     */
    val details: JsonElement? = null,
    /**
     * Usage from the tool execution itself, if available; not part of main
     * LLM context accounting.
     */
    val usage: Usage? = null,
    val isError: Boolean = false,
    override val timestamp: Long = 0L,
    /** Milliseconds the tool's execution took, measured with a monotonic clock. */
    val durationMs: Long? = null
) : Message() {
    override val role: MessageRole get() = MessageRole.TOOL_RESULT
}

data class Usage(
    val input: Int = 0,
    val output: Int = 0,
    val cacheRead: Int = 0,
    val cacheWrite: Int = 0,
    /**
     * Subset of `cacheWrite` written with 1h retention; only Anthropic
     * reports this split — non-Anthropic adapters leave it at 0.
     */
    val cacheWrite1h: Int = 0,
    val reasoning: Int = 0,
    val totalTokens: Int = 0,
    val cost: Cost = Cost()
)

data class Cost(
    val input: Double = 0.0,
    val output: Double = 0.0,
    val cacheRead: Double = 0.0,
    val cacheWrite: Double = 0.0,
    val total: Double = 0.0,
    /**
     * True when [total] is the billed cost reported by the provider; false when it is a
     * catalog estimate. Absent also means false.
     */
    val totalFromProvider: Boolean = false
)

/** pi's ai StopReason; the classic stack never produces DEFERRED (only the un-ported harness does). */
enum class StopReason { PENDING, STOP, LENGTH, TOOL_USE, ERROR, ABORTED, DEFERRED }

/** OpenAI grammar variants for constrained sampling. */
enum class GrammarFormat { OPENAI_LARK, OPENAI_REGEX }

typealias GrammarVariants = Map<GrammarFormat, String>

enum class StrictJsonSchemaMode { PREFER, REQUIRE }

/**
 * Optional provider-side constrained sampling configs for a tool. The
 * `json_schema` value roughly maps to the concept of `strict` in APIs
 * which is implemented as json-schema constrained sampling by APIs;
 * grammar variants let callers provide provider-specific encodings of the
 * same intended language.
 *
 * pi models three states (unset, explicit `false`, config) in one union on
 * `Tool.constrainedSampling`; here unset is `null` and `false` is
 * [Disabled].
 */
sealed interface ConstrainedSamplingConfig {
    data object Disabled : ConstrainedSamplingConfig

    data class JsonSchema(val strict: StrictJsonSchemaMode) : ConstrainedSamplingConfig

    data class Grammar(val variants: Map<GrammarFormat, String>) : ConstrainedSamplingConfig
}

/** Tool definition; parameters is a JSON Schema object. */
data class Tool(
    val name: String,
    val description: String,
    val parameters: JsonElement,
    val constrainedSampling: ConstrainedSamplingConfig? = null
)

/** A reference to a tool by name; the tool's definition is carried elsewhere in the transcript. */
data class ToolReference(val name: String)

/**
 * Narrow tool-selection union for the simple API. The full union
 * ([ToolChoice]) is accepted only by the OpenAI-completions options.
 */
sealed interface SimpleToolChoice {
    data object Auto : SimpleToolChoice
    data object None : SimpleToolChoice
}

fun SimpleToolChoice.toToolChoice(): ToolChoice = when (this) {
    SimpleToolChoice.Auto -> ToolChoice.Auto
    SimpleToolChoice.None -> ToolChoice.None
}

/**
 * Full tool-selection union (OpenAI's ChatCompletionToolChoiceOption:
 * "auto" | "none" | "required" | {type:"function"...}). Also carried by
 * provider-specific options types whose pi counterparts define their own
 * broader unions. The simple API must not accept these values; it uses
 * [SimpleToolChoice].
 */
sealed interface ToolChoice {
    data object Auto : ToolChoice
    data object None : ToolChoice
    data object Any : ToolChoice
    data object Required : ToolChoice

    /** Force a specific named function tool. */
    data class Function(val name: String) : ToolChoice
}

data class Context(
    val systemPrompt: String? = null,
    val messages: List<Message>,
    val tools: List<Tool> = emptyList()
)

/**
 * Normalized request context passed to providers and API implementations. The
 * prompt and tool declarations are carried by the transcript's system messages.
 * Only [normalizeContext] produces this type, so a raw [Context] cannot reach
 * provider code by accident.
 */
class TranscriptContext internal constructor(val messages: List<Message>)

/**
 * A successful stream emits `Start` first, then block events, and
 * terminates with `Done`. A stream may terminate directly with `Error`
 * when request setup fails before generation starts; after `Start`,
 * failures also terminate with `Error`. `Done` and `Error` are mutually
 * exclusive terminal events, and updates and `Done` never appear before
 * `Start`.
 *
 * Divergence from pi's `partial` contract: upstream pushes the same live
 * mutable response object onto every event (cheap there — reference
 * sharing plus V8 rope strings), so each event observes the fully
 * accumulated message. An immutable port cannot copy that without
 * materializing the whole message per delta, quadratic in output length.
 * Here delta events carry only `contentIndex` and `delta`; accurate
 * snapshots ride the boundary events — [Start], the block `Start`/`End`
 * events, [Done], and [Error] (whose snapshot includes everything
 * accumulated before the failure). Mid-stream content must be folded from
 * the deltas; a fold is append-only per open block except tool-call
 * arguments, which are provider-shaped (Google sends one complete-args
 * delta after a complete `ToolCallStart` scaffold; OpenAI/Anthropic/Mistral
 * stream argument fragments) — take tool arguments from the deltas when
 * any arrived, else from the start scaffold.
 *
 * Text and thinking blocks are empty when their `*_start` event is emitted
 * and grow only through their corresponding `*_delta` events until the
 * authoritative `*_end` (whose snapshot and `content` are final).
 * Redacted thinking may be complete at start and emit no deltas. Tool-call
 * arguments at `ToolCallStart` are provider-specific; `ToolCallDelta`
 * carries subsequent JSON updates.
 *
 * Coroutine cancellation is not a failure: cancelling the collecting
 * coroutine propagates normally (the flow simply stops emitting) and no
 * `Error` event is produced.
 */
sealed class AssistantMessageEvent {

    /**
     * The message/block start and end events, which carry an accurate
     * snapshot of the message as of the boundary (see the class contract).
     */
    sealed interface Boundary {
        val partial: AssistantMessage
    }

    data class Start(override val partial: AssistantMessage) :
        AssistantMessageEvent(),
        Boundary

    data class TextStart(val contentIndex: Int, override val partial: AssistantMessage) :
        AssistantMessageEvent(),
        Boundary

    data class TextDelta(val contentIndex: Int, val delta: String) : AssistantMessageEvent()

    data class TextEnd(
        val contentIndex: Int,
        val content: String,
        override val partial: AssistantMessage
    ) : AssistantMessageEvent(),
        Boundary

    data class ThinkingStart(val contentIndex: Int, override val partial: AssistantMessage) :
        AssistantMessageEvent(),
        Boundary

    data class ThinkingDelta(val contentIndex: Int, val delta: String) : AssistantMessageEvent()

    data class ThinkingEnd(
        val contentIndex: Int,
        val content: String,
        override val partial: AssistantMessage
    ) : AssistantMessageEvent(),
        Boundary

    data class ToolCallStart(val contentIndex: Int, override val partial: AssistantMessage) :
        AssistantMessageEvent(),
        Boundary

    data class ToolCallDelta(val contentIndex: Int, val delta: String) : AssistantMessageEvent()

    data class ToolCallEnd(
        val contentIndex: Int,
        val toolCall: ToolCall,
        override val partial: AssistantMessage
    ) : AssistantMessageEvent(),
        Boundary

    data class Done(val reason: StopReason, val message: AssistantMessage) :
        AssistantMessageEvent()

    data class Error(
        val reason: StopReason,
        /** Final assistant message with stopReason ABORTED/ERROR and errorMessage set. */
        val error: AssistantMessage
    ) : AssistantMessageEvent()
}

data class ProviderResponse(val status: Int, val headers: Map<String, String>)

/**
 * Flattens multi-valued HTTP response headers into the single-value map
 * passed to `onResponse` hooks; repeated values are joined with ", " to
 * match WHATWG fetch header-value combining. Names arrive already
 * lower-cased from the transport.
 */
fun headersToRecord(headers: Map<String, List<String>>): Map<String, String> =
    headers.mapValues { (_, values) -> values.joinToString(", ") }

data class StreamOptions(
    /** Explicit API key; when absent the provider's credential resolver is used. Never included in toString(). */
    val apiKey: String? = null,
    /** Session identifier usable for affinity/sticky routing. */
    val sessionId: String? = null,
    /**
     * Do not use or record server-side continuation state for this request
     * (for example Anthropic message threads). Providers that do not keep
     * continuation state ignore it.
     */
    val disableContinuation: Boolean? = null,
    /** How the request identifies the calling app: `User-Agent` and provider attribution headers. */
    val identity: ClientIdentity? = null,
    val temperature: Double? = null,
    val maxTokens: Int? = null,
    val timeoutMs: Long? = null,
    val maxRetries: Int = 0,
    /** Cap on server-requested retry delays; delays above this fail immediately. 0 disables. */
    val maxRetryDelayMs: Long = DEFAULT_MAX_RETRY_DELAY_MS,
    /**
     * Explicit parent span for telemetry produced by this logical request.
     * Presence boolean only in toString().
     */
    val telemetry: TelemetrySpan? = null
) {
    override fun toString(): String = optionsToString(
        "StreamOptions",
        "apiKey" to redactedSecret(apiKey),
        "sessionId" to sessionId,
        "disableContinuation" to disableContinuation,
        "temperature" to temperature,
        "maxTokens" to maxTokens,
        "timeoutMs" to timeoutMs,
        "maxRetries" to maxRetries,
        "maxRetryDelayMs" to maxRetryDelayMs,
        "telemetry" to (telemetry != null)
    )

    companion object {
        const val DEFAULT_MAX_RETRY_DELAY_MS = 60_000L
    }
}

/** Provider-neutral request options used by the models-level stream entry point. */
data class SimpleStreamOptions(
    val apiKey: String? = null,
    val sessionId: String? = null,
    /**
     * Do not use or record server-side continuation state for this request
     * (for example Anthropic message threads). Providers that do not keep
     * continuation state ignore it.
     */
    val disableContinuation: Boolean? = null,
    /** How the request identifies the calling app: `User-Agent` and provider attribution headers. */
    val identity: ClientIdentity? = null,
    val temperature: Double? = null,
    val maxTokens: Int? = null,
    val reasoning: ThinkingLevel? = null,
    /**
     * Narrow tool choice: the full union lives only on completions-level
     * options; pi's `deferred` flag is not represented.
     */
    val toolChoice: SimpleToolChoice? = null,
    val timeoutMs: Long? = null,
    val maxRetries: Int = 0,
    val maxRetryDelayMs: Long = StreamOptions.DEFAULT_MAX_RETRY_DELAY_MS,
    /** Prompt-cache retention preference; null resolves from env/default. */
    val cacheRetention: CacheRetention? = null,
    /** Per-request provider env; credential values are merged in. */
    val env: Map<String, String> = emptyMap(),
    /** Explicit request headers; merged over resolved auth headers. */
    val headers: Map<String, String?> = emptyMap(),
    /** Per-level thinking token budgets; consumed by budget-based adapters. */
    val thinkingBudgets: Map<ThinkingLevel, Int> = emptyMap(),
    /**
     * Inspects or replaces the request payload before it is serialized and
     * sent; returning null keeps it unchanged. Receives full message content
     * — installers must not log it. Never included in toString().
     */
    val onPayload: (suspend (payload: JsonObject, model: Model) -> JsonObject?)? = null,
    /**
     * Observes HTTP responses, including failed retry attempts. Coverage and
     * header availability depend on the adapter. Successful responses are
     * reported before their body stream is consumed.
     */
    val onResponse: (suspend (response: ProviderResponse, model: Model) -> Unit)? = null,
    /**
     * Arbitrary sampling parameters merged into the request body as-is,
     * after the named request fields, so keys here override them. Lets
     * custom OpenAI-compatible servers (llama.cpp, vLLM, SGLang, ...)
     * receive parameters pi does not model. Applied only by
     * OpenAI-compatible adapters; other APIs ignore it. Only keys (never
     * values) may appear in toString().
     */
    val samplingParams: SamplingParams? = null,
    /**
     * Transport selection for providers that support more than SSE. Only the
     * Codex adapter consumes it; other APIs ignore it. Null defaults to the
     * adapter's effective default (Codex: [Transport.AUTO]).
     */
    val transport: Transport? = null,
    /** WebSocket handshake timeout. Only the Codex adapter consumes it; other APIs ignore it. */
    val websocketConnectTimeoutMs: Long? = null,
    /**
     * Explicit parent span for telemetry produced by this logical request.
     * Preserved (same object) through every conversion. Presence boolean only in toString().
     */
    val telemetry: TelemetrySpan? = null
) {
    override fun toString(): String = optionsToString(
        "SimpleStreamOptions",
        "apiKey" to redactedSecret(apiKey),
        "sessionId" to sessionId,
        "disableContinuation" to disableContinuation,
        "temperature" to temperature,
        "maxTokens" to maxTokens,
        "reasoning" to reasoning,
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
        "transport" to transport,
        "websocketConnectTimeoutMs" to websocketConnectTimeoutMs,
        "telemetry" to (telemetry != null)
    )

    fun toStreamOptions(reasoningEffort: ModelThinkingLevel?): OpenAiCompletionsOptions =
        OpenAiCompletionsOptions(
            apiKey = apiKey,
            sessionId = sessionId,
            identity = identity,
            temperature = temperature,
            maxTokens = maxTokens,
            reasoningEffort = reasoningEffort,
            toolChoice = toolChoice?.toToolChoice(),
            cacheRetention = cacheRetention,
            timeoutMs = timeoutMs,
            maxRetries = maxRetries,
            maxRetryDelayMs = maxRetryDelayMs,
            env = env,
            headers = headers,
            thinkingBudgets = thinkingBudgets,
            onPayload = onPayload,
            onResponse = onResponse,
            samplingParams = samplingParams,
            telemetry = telemetry
        )
}

/**
 * Merges provider headers: [override] wins case-insensitively per header
 * name, and a null override value removes the header entirely.
 *
 * Upstream keeps this logic private per API file; the shared helper here is
 * an accepted pathfinder centralization.
 */
fun mergeHeaders(base: Map<String, String?>, override: Map<String, String?>): Map<String, String?> {
    if (base.isEmpty() && override.isEmpty()) return emptyMap()
    val merged = LinkedHashMap(base)
    for ((name, value) in override) {
        val lowerName = name.lowercase()
        merged.keys.filter { it.lowercase() == lowerName }.forEach { merged.remove(it) }
        merged[name] = value
    }
    return merged
}

/**
 * True when [headers] sets a non-blank value for [name] (case-insensitive).
 *
 * Upstream keeps this logic private per API file; the shared helper here is
 * an accepted pathfinder centralization.
 */
fun hasHeader(headers: Map<String, String?>, name: String): Boolean =
    headers.any { it.key.lowercase() == name && !it.value.isNullOrBlank() }

enum class InputModality { TEXT, IMAGE }

@Serializable
data class ModelImageResizeOptions(
    val maxWidth: Int? = null,
    val maxHeight: Int? = null,
    /** Exclusive limit on the base64-encoded payload, not the decoded file. */
    val maxBytes: Int? = null,
    val jpegQuality: Int? = null
)

@Serializable
data class ModelImageInputLimits(val resize: ModelImageResizeOptions? = null)

@Serializable
data class ModelInputLimits(val images: ModelImageInputLimits? = null)

data class Model(
    val id: String,
    val name: String,
    val api: String,
    override val provider: String,
    override val baseUrl: String,
    val reasoning: Boolean = false,
    val thinkingLevelMap: ThinkingLevelMap? = null,
    val input: List<InputModality> = listOf(InputModality.TEXT),
    val cost: ModelCost = ModelCost(),
    val contextWindow: Int = 4096,
    val maxTokens: Int = 4096,
    val compat: OpenAiCompletionsCompat = OpenAiCompletionsCompat(),
    val anthropicCompat: AnthropicMessagesCompat = AnthropicMessagesCompat(),
    val responsesCompat: OpenAiResponsesCompat? = null,
    val mistralCompat: MistralConversationsCompat = MistralConversationsCompat(),
    val headers: Map<String, String> = emptyMap(),
    /**
     * Default sampling parameters for this model, merged under per-request
     * [SimpleStreamOptions.samplingParams] keys and applied only by
     * OpenAI-compatible adapters. Not carried by the generated model catalog.
     */
    val samplingParams: SamplingParams? = null,
    /** Sampling parameter overrides selected by the effective pi thinking level. */
    val samplingParamsByThinkingLevel: SamplingParamsByThinkingLevel? = null,
    val googleCompat: GoogleCompat = GoogleCompat(),
    val inputLimits: ModelInputLimits? = null
) : ClientIdentityTarget

/** Per-million-token reference rates. */
interface ModelCostRates {
    val input: Double
    val output: Double
    val cacheRead: Double
    val cacheWrite: Double
}

data class ModelCost(
    override val input: Double = 0.0,
    override val output: Double = 0.0,
    override val cacheRead: Double = 0.0,
    override val cacheWrite: Double = 0.0,
    val tiers: List<ModelCostTier> = emptyList()
) : ModelCostRates

/**
 * A rate set applied to the full request when total input usage exceeds
 * [inputTokensAbove].
 */
data class ModelCostTier(
    override val input: Double,
    override val output: Double,
    override val cacheRead: Double,
    override val cacheWrite: Double,
    val inputTokensAbove: Int
) : ModelCostRates

/** How the provider expects the max output token limit to be spelled. */
enum class MaxTokensField { MAX_COMPLETION_TOKENS, MAX_TOKENS }

enum class ThinkingFormat { OPENAI, ZAI, QWEN, DEEPSEEK, BASETEN, OPENROUTER, ANT_LING, TOGETHER }

enum class ThinkingTokenBudgetField(val wire: String) {
    THINKING_BUDGET("thinking_budget")
}

/** Only "anthropic" exists upstream; the single-member enum keeps pi's value domain. */
enum class CacheControlFormat { ANTHROPIC }

/** Most endpoint-specific compatibility is supplied by the generated catalog. */
data class OpenAiCompletionsCompat(
    val supportsStore: Boolean = true,
    /** Null detects OpenAI's own API after endpoint resolution. */
    val supportsDeveloperRole: Boolean? = null,
    val supportsReasoningEffort: Boolean = true,
    val supportsUsageInStreaming: Boolean = true,
    val supportsFinishReason: Boolean = true,
    val maxTokensField: MaxTokensField = MaxTokensField.MAX_COMPLETION_TOKENS,
    val requiresToolResultName: Boolean = false,
    val requiresAssistantAfterToolResult: Boolean = false,
    val requiresNonNullAssistantContent: Boolean = false,
    /** Send `tools: []` for tool history when no tools are currently declared. */
    val requiresToolsWithToolHistory: Boolean = false,
    val requiresThinkingAsText: Boolean = false,
    val thinkingFormat: ThinkingFormat = ThinkingFormat.OPENAI,
    /** Top-level reasoning budget field when reasoning and answer tokens share the output limit. */
    val thinkingTokenBudgetField: ThinkingTokenBudgetField? = null,
    /** ZAI tool-call streaming flag (`tool_stream: true`). */
    val zaiToolStream: Boolean = false,
    /** Baseten chat_template_args: template kwargs before $var resolution. */
    val chatTemplateArgs: Map<String, ChatTemplateKwargValue> = emptyMap(),
    /** Whether to send session-affinity data from `options.sessionId`. */
    val sendSessionAffinityHeaders: Boolean = false,
    /** null means auto-detect (openrouter vs openai). */
    val sessionAffinityFormat: SessionAffinityFormat? = null,
    /** Controls the `prompt_cache_key` request field. Default: auto. */
    val promptCacheKeyMode: PromptCacheKeyMode = PromptCacheKeyMode.AUTO,
    /** Whether `prompt_cache_retention: "24h"` is supported. */
    val supportsLongCacheRetention: Boolean = true,
    val supportsStrictMode: Boolean = false,
    val supportsOpenAIGrammarTools: Boolean = false,
    /** Whether the exact model accepts system or developer messages after the conversation has started. Default: false; the generated model catalog enables it for verified models. */
    val supportsMidConvoSystemMessages: Boolean = false,
    /** Whether system messages can introduce additional tools mid-conversation. Requires [supportsMidConvoSystemMessages]. Default: false. */
    val supportsMidConvoToolAdditions: Boolean = false,
    /** "anthropic" enables Anthropic-style cache_control emission; null disables it. */
    val cacheControlFormat: CacheControlFormat? = null,
    /**
     * For DeepSeek-style reasoning models, replayed assistant messages carry
     * `reasoning_content: ""` when no reasoning was set; some providers reject
     * assistant messages without it.
     */
    val requiresReasoningContentOnAssistantMessages: Boolean = false,
    /**
     * vLLM scheduler priority sent as the top-level `priority` request field
     * (lower values are handled earlier; server default 0). Only meaningful
     * when vLLM runs with `--scheduling-policy priority`; useful for keeping
     * background/batch work from stalling interactive sessions. Off by
     * default; not set on the generated catalog.
     */
    val vllmPriority: Int? = null
)

data class OpenAiResponsesCompat(
    val supportsDeveloperRole: Boolean = true,
    /** Whether the exact model accepts developer or system messages after the conversation has started. Default: false. */
    val supportsMidConvoSystemMessages: Boolean = false,
    /** null means auto-detect from provider/baseUrl. */
    val sessionAffinityFormat: SessionAffinityFormat? = null,
    /** Controls the `prompt_cache_key` request field. Default: auto. */
    val promptCacheKeyMode: PromptCacheKeyMode = PromptCacheKeyMode.AUTO,
    val supportsLongCacheRetention: Boolean = true,
    /** null means unset; each adapter applies its own default (codex and
     * azure true, openai-responses false), as pi does per-API. */
    val supportsStrictMode: Boolean? = null,
    val supportsOpenAIGrammarTools: Boolean = false,
    val supportsAdditionalTools: Boolean = false,
    val supportsToolSearch: Boolean = false,
    val supportsExplicitPromptCacheMode: Boolean = false,
    /** Whether to send the `max_output_tokens` param. */
    val supportsMaxOutputTokens: Boolean = true,
    /** Whether the exact model accepts mid-conversation `configuration_update` items carrying the reasoning effort. Default: false. */
    val supportsMidConvoEffort: Boolean = false
)

data class AnthropicMessagesCompat(
    val supportsEagerToolInputStreaming: Boolean = true,
    val supportsLongCacheRetention: Boolean = true,
    val sendSessionAffinityHeaders: Boolean = false,
    val supportsCacheControlOnTools: Boolean = true,
    val supportsTemperature: Boolean = true,
    val allowEmptySignature: Boolean = false,
    val supportsStrictTools: Boolean = false,
    /** null = unset, true/false explicit. */
    val forceAdaptiveThinking: Boolean? = null,
    /** Whether the exact model transport supports effort-only system messages and thinking binding controls. Default: false. */
    val supportsMidConvoEffort: Boolean = false,
    /** Session-affinity format. `"openrouter"` sends `x-session-id`; when unset, sends `x-session-affinity`. */
    val sessionAffinityFormat: SessionAffinityFormat? = null,
    /** Whether the exact model accepts system-role messages inside the conversation. Default: false. */
    val supportsMidConvoSystemMessages: Boolean = false,
    /** Whether the exact model accepts mid-conversation `tool_addition` blocks with inline tool definitions (`inline-tools-2026-09-15`) and `tool_removal` blocks. Requires [supportsMidConvoSystemMessages]. Default: false. */
    val supportsMidConvoToolChanges: Boolean = false,
    /**
     * Whether the endpoint supports Anthropic message threads. Null defaults to
     * enabled for Anthropic's own endpoint, regardless of provider ID.
     */
    val supportsMessageThreads: Boolean? = null,
    /**
     * Models Anthropic accepts in `fallbacks` for server-side refusal fallback,
     * with local pricing metadata for returned fallback responses. When empty,
     * callers must omit `fallbacks`; Anthropic rejects the field for models
     * with no permitted fallback targets.
     */
    val allowedFallbackModels: List<AnthropicAllowedFallbackModel> = emptyList()
)

/** Compatibility settings for the Mistral chat API. */
data class MistralConversationsCompat(
    /** Whether the exact model accepts system messages after the conversation has started. Default: false. */
    val supportsMidConvoSystemMessages: Boolean = false,
    val supportsStrictMode: Boolean = false
)

data class GoogleCompat(
    /** Null detects strict tool sampling from the Gemini version in the model ID. */
    val supportsStrictMode: Boolean? = null
)

fun anthropicCompatOf(model: Model): AnthropicMessagesCompat = model.anthropicCompat

/**
 * One server-side fallback target. Only [model] goes on the wire in
 * `fallbacks`; [provider] and [cost] are local metadata for usage attribution
 * when the server serves the fallback model.
 */
data class AnthropicAllowedFallbackModel(
    val provider: String,
    val model: String,
    val cost: ModelCost
)

/**
 * Maps thinking levels to provider-specific reasoning-effort strings with
 * three-state semantics: a key present with a non-null string maps the
 * level to that effort; a key present with `null` marks the level
 * explicitly unsupported; a missing key means unspecified
 * (default-supported).
 */
class ThinkingLevelMap private constructor(private val levels: Map<ModelThinkingLevel, String?>) {

    fun isSpecified(level: ModelThinkingLevel): Boolean = levels.containsKey(level)

    fun forLevel(level: ModelThinkingLevel): String? = levels[level]

    override fun equals(other: Any?): Boolean = other is ThinkingLevelMap && other.levels == levels
    override fun hashCode(): Int = levels.hashCode()
    override fun toString(): String = "ThinkingLevelMap($levels)"

    companion object {
        fun of(vararg pairs: Pair<ModelThinkingLevel, String?>): ThinkingLevelMap =
            ThinkingLevelMap(linkedMapOf(*pairs))
    }
}

/** A chat-template kwarg value: a plain JSON scalar or a `$var` reference resolved at request time. */
sealed interface ChatTemplateKwargValue {
    data class Scalar(val value: JsonElement) : ChatTemplateKwargValue

    /** `$var` reference. [varName] is e.g. "thinking.enabled". */
    data class Ref(val varName: String, val omitWhenOff: Boolean = false) : ChatTemplateKwargValue

    companion object {
        fun of(value: String): ChatTemplateKwargValue = Scalar(JsonPrimitive(value))
        fun of(value: Double): ChatTemplateKwargValue = Scalar(JsonPrimitive(value))
        fun of(value: Boolean): ChatTemplateKwargValue = Scalar(JsonPrimitive(value))
        fun ofNull(): ChatTemplateKwargValue = Scalar(JsonNull)
    }
}

enum class SessionAffinityFormat { OPENAI, OPENAI_NOSESSION, OPENROUTER }

/** `auto` and `enabled` send `prompt_cache_key` whenever caching is active; `disabled` never sends it. */
enum class PromptCacheKeyMode { AUTO, ENABLED, DISABLED }

/**
 * The uniform stream contract every API adapter module implements (pi
 * `ProviderStreams.streamSimple`).
 *
 * pi's contract allows direct `streamSimple()` calls to throw synchronously
 * when request auth is missing; once a stream is returned, request/model/
 * runtime failures are encoded in the stream itself rather than thrown.
 * [Models.stream] converts these setup throws into terminal error events,
 * as pi's lazyStream does.
 */
interface ChatApi {
    fun streamSimple(
        model: Model,
        context: TranscriptContext,
        options: SimpleStreamOptions = SimpleStreamOptions()
    ): Flow<AssistantMessageEvent>
}

/*
 * The exceptions below are pathfinder-side encodings of upstream behavior
 * (pi throws plain errors inline in its adapters and exports no exception
 * types); they live next to the [ChatApi] contract they serve.
 */

/** Thrown internally by streaming implementations; surfaced as an error event. */
class ProviderStreamException(message: String, val stopReason: StopReason = StopReason.ERROR) :
    Exception(message)

class ProviderAuthException(message: String) : Exception(message)
