package works.resolve.pathfinder.agent

import kotlin.time.Clock
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import works.resolve.pathfinder.ai.AssistantMessage
import works.resolve.pathfinder.ai.AssistantMessageEvent
import works.resolve.pathfinder.ai.Content
import works.resolve.pathfinder.ai.ImageContent
import works.resolve.pathfinder.ai.Message
import works.resolve.pathfinder.ai.Model
import works.resolve.pathfinder.ai.ModelThinkingLevel
import works.resolve.pathfinder.ai.SimpleStreamOptions
import works.resolve.pathfinder.ai.TextContent
import works.resolve.pathfinder.ai.Tool
import works.resolve.pathfinder.ai.ToolCall
import works.resolve.pathfinder.ai.ToolResultMessage
import works.resolve.pathfinder.ai.Usage
import works.resolve.pathfinder.ai.utils.ClientIdentity
import works.resolve.pathfinder.ai.utils.getCurrentSystemPrompt

/**
 * How tool calls from a single assistant message are executed.
 *
 * - [SEQUENTIAL]: each tool call is prepared, executed, and finalized before
 *   the next one starts.
 * - [PARALLEL]: calls are prepared sequentially, then allowed tools execute
 *   concurrently. `tool_execution_end` is emitted in tool completion order
 *   after each tool is finalized, while tool-result message artifacts are
 *   emitted later in assistant source order.
 */
enum class ToolExecutionMode { SEQUENTIAL, PARALLEL }

/**
 * pi's QueueMode: how a pending-message queue is drained. [wire] is the
 * persisted settings name.
 */
enum class QueueMode(val wire: String) {
    /** Every queued message is delivered in one turn. */
    ALL("all"),

    /** One message per turn (pi's default for both queues). */
    ONE_AT_A_TIME("one-at-a-time")
}

/**
 * Decodes a queue-mode wire string (settings); null for unknown values —
 * never `valueOf` untrusted input.
 */
fun queueModeFromWire(wire: String): QueueMode? = when (wire) {
    "all" -> QueueMode.ALL
    "one-at-a-time" -> QueueMode.ONE_AT_A_TIME
    else -> null
}

data class AgentLoopConfig(
    val model: Model,
    val options: SimpleStreamOptions = SimpleStreamOptions(),
    val streamFn: StreamFn,
    /** Overrides [DEFAULT_AGENT_IDENTITY] field by field when building the provider request. */
    val identity: ClientIdentity? = null,
    /**
     * Batch execution mode; a per-tool `executionMode = SEQUENTIAL` override
     * forces the whole batch sequential.
     */
    val toolExecution: ToolExecutionMode = ToolExecutionMode.PARALLEL,
    val clock: Clock = Clock.System,
    val prepareRequest: PrepareRequest? = null,
    /**
     * Invoked after `turn_end` when the loop will continue, immediately
     * before the next turn starts (pi's same-named config callback, wired
     * from the Agent's `prepareNextTurnWithContext`). May return replacement
     * context/model/thinkingLevel, or messages to append, for the next
     * provider request.
     */
    val prepareNextTurn: (suspend (PrepareNextTurnContext) -> AgentLoopTurnUpdate?)? = null,
    /** pi's getSteeringMessages: polled at loop start, after prepareNextTurn (conditionally), and after each turn. */
    val getSteeringMessages: (() -> List<Message>)? = null,
    /** pi's getFollowUpMessages: polled once the loop would otherwise stop. */
    val getFollowUpMessages: (() -> List<Message>)? = null,
    val toolResultImageProcessor: ToolResultImageProcessor? = null
)

/** Normalizes tool result images once, before the final events and transcript commit. */
fun interface ToolResultImageProcessor {
    suspend fun normalize(content: List<Content>): List<Content>
}

/**
 * Immutable public state of an [Agent], exposed as a [StateFlow].
 * [streamingMessage] is the partial message currently being streamed — of any
 * role, since user and tool-result message starts transiently occupy it too —
 * and [pendingToolCalls] the ids of tool calls whose execution has started
 * but not ended.
 *
 * Divergence from pi: `message_update` here carries only the provider delta
 * event (accurate snapshots exist only at stream boundaries), so
 * [streamingMessage] is assigned at `message_start` and committed or cleared
 * at `message_end`/`agent_end`; mid-run it holds the boundary value from
 * `message_start` rather than tracking per-delta partials. Consumers needing
 * mid-stream content fold [AgentEvent.MessageUpdate].
 */
data class AgentState(
    val model: Model,
    val messages: List<Message> = emptyList(),
    val tools: List<AgentTool> = emptyList(),
    val streamingMessage: Message? = null,
    val pendingToolCalls: Set<String> = emptySet(),
    val isStreaming: Boolean = false,
    val errorMessage: String? = null,
    val thinkingLevel: ModelThinkingLevel = ModelThinkingLevel.OFF
) {
    /**
     * Current system prompt, replayed from the transcript's system messages.
     *
     * Read-only: to change the prompt, append a system message with `content`
     * or `sections`. In the Agent's initial state, the constructor prompt
     * seeds the leading system message.
     */
    val systemPrompt: String
        get() = getCurrentSystemPrompt(messages)
}

/**
 * Final or partial result produced by a tool.
 */
data class AgentToolResult(
    /** Text or image content returned to the model. */
    val content: List<Content>,
    /** Arbitrary structured details for logs or UI rendering. */
    val details: JsonElement? = null,
    /** Usage of the final tool execution itself; not used for main LLM context accounting. */
    val usage: Usage? = null,
    /**
     * Report a failure without throwing. The model sees [content] as an error
     * result, like a thrown error, but [details] are kept for the UI and
     * programmatic callers.
     */
    val isError: Boolean = false,
    /**
     * Hint that the agent should stop after the current tool batch.
     * Early termination only happens when every finalized tool result in
     * the batch sets this to true.
     */
    val terminate: Boolean? = null
) {
    init {
        require(content.all { it is TextContent || it is ImageContent }) {
            "AgentToolResult.content may contain only TextContent or ImageContent"
        }
    }
}

/**
 * Callback tools use to stream partial execution updates. Scoped to the
 * current [AgentTool.execute] invocation; calls made after the tool settles
 * are ignored, and the loop owns serialization and lifetime of update events.
 */
typealias AgentToolUpdateCallback = (AgentToolResult) -> Unit

/** Final outcome of a tool call after hooks ran. */
data class AgentToolCallOutcome(
    val toolCall: ToolCall,
    val result: AgentToolResult,
    val isError: Boolean,
    /** Milliseconds `execute()` took, measured with a monotonic clock; absent when the tool did not run. */
    val durationMs: Long? = null
)

interface AgentTool {
    val definition: Tool

    val label: String

    /** Per-tool override of the run's execution mode; null uses the default. */
    val executionMode: ToolExecutionMode? get() = null

    /**
     * Optional one-line snippet for the `tools` section of the default
     * system prompt; tools without one are omitted from that section.
     *
     * Placement divergence: pi keeps this on its coding-agent `ToolDefinition`,
     * but pathfinder has no separate coding-agent tool layer, so [AgentTool]
     * hosts it.
     */
    val promptSnippet: String? get() = null

    /**
     * Guideline bullets appended to the default system prompt `rules`
     * section while this tool is active; see [promptSnippet] for placement.
     */
    val promptGuidelines: List<String> get() = emptyList()

    /**
     * pi's optional compatibility shim for raw tool-call arguments before
     * schema validation (types.ts); must return an object that satisfies
     * [definition.parameters].
     */
    val prepareArguments: ((JsonObject) -> JsonObject)? get() = null

    /**
     * Execute the tool call, throwing on failure instead of encoding errors
     * in [AgentToolResult.content]. Coroutine cancellation replaces pi's
     * `AbortSignal`; [onUpdate] is required — a non-streaming tool passes a
     * no-op.
     */
    suspend fun execute(
        toolCallId: String,
        arguments: JsonObject,
        onUpdate: AgentToolUpdateCallback
    ): AgentToolResult
}

/** Context snapshot passed into the low-level agent loop. */
data class AgentContext(
    /** Transcript visible to the model. */
    val messages: List<Message> = emptyList(),
    /** Tools available for execution in this run. */
    val tools: List<AgentTool> = emptyList()
)

data class PrepareRequestContext(
    val context: AgentContext,
    val model: Model,
    val thinkingLevel: ModelThinkingLevel
)

/** Replacement runtime state for this and later requests in the run; null fields keep current values. */
data class AgentRequestUpdate(
    val context: AgentContext? = null,
    val model: Model? = null,
    val thinkingLevel: ModelThinkingLevel? = null
)

/** Runs before every provider request, after pending messages have been emitted. Does not poll queues. */
typealias PrepareRequest = suspend (PrepareRequestContext) -> AgentRequestUpdate?

/** Completed-turn snapshot passed to `prepareNextTurnWithContext`. */
data class PrepareNextTurnContext(
    val message: AssistantMessage,
    val toolResults: List<ToolResultMessage>,
    val context: AgentContext,
    val newMessages: List<Message>
)

/**
 * Replacement runtime state the loop applies before the next provider request
 * (pi's `AgentLoopTurnUpdate`); null fields keep the current values.
 */
data class AgentLoopTurnUpdate(
    val context: AgentContext? = null,
    /** Messages to append before the next provider request, with normal lifecycle events. */
    val messages: List<Message>? = null,
    val model: Model? = null,
    val thinkingLevel: ModelThinkingLevel? = null
)

/**
 * Structural view of a session entry carried by [AgentEvent.EntryAppended].
 * The concrete entry type belongs to the session layer, which the agent
 * module cannot depend on.
 */
interface AppendedSessionEntry {
    val id: String
    val parentId: String?

    /** Epoch millis. */
    val timestamp: Long
}

/** Lifecycle events emitted by the agent loop. */
sealed class AgentEvent {
    object AgentStart : AgentEvent()

    /**
     * Terminal event carrying every message produced by this run, in source
     * order. [willRetry] is null when emitted by the Agent itself; the owning
     * session computes and sets it when re-emitting (abort-, retry-budget-,
     * and last-assistant-retryability-aware, like pi's session).
     */
    data class AgentEnd(val messages: List<Message>, val willRetry: Boolean? = null) : AgentEvent()

    object TurnStart : AgentEvent()

    /** Final assistant message of the turn plus its tool results in source order. */
    data class TurnEnd(
        val message: AssistantMessage,
        val toolResults: List<ToolResultMessage> = emptyList()
    ) : AgentEvent()

    /** Emitted for system, user, assistant, and tool-result messages. */
    data class MessageStart(val message: Message) : AgentEvent()

    /**
     * Only emitted for assistant messages while streaming. Carries the
     * provider's delta/boundary event itself — no partial message (see
     * [AssistantMessageEvent] for the snapshot contract).
     */
    data class MessageUpdate(val assistantMessageEvent: AssistantMessageEvent) : AgentEvent()

    data class MessageEnd(val message: Message) : AgentEvent()

    /** A session entry was appended to the conversation tree. */
    data class EntryAppended(val entry: AppendedSessionEntry) : AgentEvent()

    /**
     * [arguments] is the raw parsed JSON of the assistant call; validated
     * arguments are used only for execution.
     */
    data class ToolExecutionStart(
        val toolCallId: String,
        val toolName: String,
        val arguments: JsonObject
    ) : AgentEvent()

    data class ToolExecutionUpdate(
        val toolCallId: String,
        val toolName: String,
        /** The call's raw parsed arguments, like pi. */
        val arguments: JsonObject,
        val partialResult: AgentToolResult
    ) : AgentEvent()

    data class ToolExecutionEnd(
        val toolCallId: String,
        val toolName: String,
        val result: AgentToolResult,
        val isError: Boolean,
        /** Milliseconds `execute()` took, measured with a monotonic clock; absent when the tool did not run. */
        val durationMs: Long? = null
    ) : AgentEvent()

    /**
     * Session-level: the prompt cycle settled — the agent run and every
     * post-run continuation (retry backoff, compaction) finished, or the
     * run aborted. [aborted] records whether the cycle settled because of
     * an abort request. Emitted by the owning session after its terminal
     * `agent_end` handling; never appears in loop output.
     */
    data class AgentSettled(val aborted: Boolean) : AgentEvent()

    /**
     * Session-level: the session's effective thinking level changed (pi's
     * thinking_level_changed). Emitted by the owning session's
     * setThinkingLevel; carries the clamped effective level.
     */
    data class ThinkingLevelChanged(val level: ModelThinkingLevel) : AgentEvent()

    /**
     * Session-level: the session's pending steering/follow-up queues changed
     * (pi's queue_update). Emitted by the owning session when a message is
     * queued and again when a queued user message starts delivery; never
     * appears in loop output.
     */
    data class QueueUpdate(val steering: List<String>, val followUp: List<String>) : AgentEvent()

    /**
     * A retryable run is being retried after an exponential-backoff delay.
     * Emitted by the [Agent] facade; never appears in [runAgentLoop] output.
     */
    data class AutoRetryStart(
        val attempt: Int,
        val maxAttempts: Int,
        val delayMs: Long,
        val errorMessage: String
    ) : AgentEvent()

    /**
     * The retry sequence ended: a retried run succeeded, the budget was
     * exhausted, or the backoff was cancelled.
     */
    data class AutoRetryEnd(
        val success: Boolean,
        val attempt: Int,
        val finalError: String? = null
    ) : AgentEvent()

    /**
     * Trigger of a compaction run. [CompactionReason.MANUAL] is carried for
     * event-shape fidelity only; this port never emits it.
     */
    enum class CompactionReason { MANUAL, THRESHOLD, OVERFLOW }

    data class SummarizationSource(val reason: CompactionReason)

    /**
     * Payload of [AgentEvent.CompactionEnd]. Pi's `firstKeptEntryId` is not
     * ported: no consumer of the event in this port reads it — the retained
     * tail is available on the session tree itself.
     */
    data class CompactionResult(
        val summary: String,
        val tokensBefore: Int,
        val estimatedTokensAfter: Int,
        val usage: Usage?
    )

    /** Automatic compaction started; emitted by [AgentSession] between agent runs. */
    data class CompactionStart(val reason: CompactionReason) : AgentEvent()

    /** Compaction ended — succeeded, was aborted, or failed. */
    data class CompactionEnd(
        val reason: CompactionReason,
        val result: CompactionResult? = null,
        val aborted: Boolean,
        val willRetry: Boolean,
        val errorMessage: String? = null
    ) : AgentEvent()

    /** A summarization retry is scheduled: the summary LLM call is backed off. */
    data class SummarizationRetryScheduled(
        val attempt: Int,
        val maxAttempts: Int,
        val delayMs: Long,
        val errorMessage: String
    ) : AgentEvent()

    data class SummarizationRetryAttemptStart(val source: SummarizationSource) : AgentEvent()

    object SummarizationRetryFinished : AgentEvent()
}
