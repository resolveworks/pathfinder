package works.resolve.pathfinder.ui.chat

import androidx.compose.runtime.Immutable
import androidx.navigation3.runtime.NavKey
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import works.resolve.pathfinder.ai.Message
import works.resolve.pathfinder.ai.ModelThinkingLevel
import works.resolve.pathfinder.ai.StopReason
import works.resolve.pathfinder.ai.ToolCall
import works.resolve.pathfinder.ai.ToolResultMessage
import works.resolve.pathfinder.ai.auth.AuthEvent
import works.resolve.pathfinder.ai.auth.AuthMethodInfo
import works.resolve.pathfinder.ai.auth.AuthPrompt
import works.resolve.pathfinder.ai.auth.AuthType
import works.resolve.pathfinder.codingagent.core.SessionInfo
import works.resolve.pathfinder.data.conversations.ConversationRun
import works.resolve.pathfinder.tools.websearch.SearchProviderService

/** Which conversation surface the chat root shows: the transcript or the session tree. */
enum class ConversationView {
    Chat,
    Tree
}

/**
 * One renderable transcript row: a compaction-cut marker, or a runtime
 * message with its stable entry id as the list key. Bodies render directly
 * from the runtime message (pi's components consume runtime messages the
 * same way). Rows are @Immutable by the projection's snapshot contract:
 * every update publishes a fresh row; runtime messages are read-only data
 * classes never mutated in place.
 */
@Immutable
sealed interface TranscriptRow {
    val id: String

    data class Compacted(override val id: String) : TranscriptRow

    data class Chat(
        override val id: String,
        val message: Message,
        /** Assistant markdown pre-parsed by the projection; empty for other roles. */
        val blocks: List<MarkdownBlock> = emptyList()
    ) : TranscriptRow

    data class Tool(
        override val id: String,
        val call: ToolCall,
        val result: ToolResultMessage? = null,
        val running: Boolean = false,
        /** A call from an aborted or failed assistant response was never executed. */
        val assistantFailure: StopReason? = null
    ) : TranscriptRow
}

@Serializable
data object ChatNavKey : NavKey

/** Call IDs can repeat. Resolve the row in the transcript instead of saving its payload. */
@Serializable
data class ToolResultNavKey(val rowId: String) : NavKey

@Serializable
data object SettingsNavKey : NavKey

@Serializable
data object DefaultModelNavKey : NavKey

@Serializable
data object DefaultThinkingNavKey : NavKey

/** The system prompt editor; the prompt setting's own screen. */
@Serializable
data object SystemPromptNavKey : NavKey

@Serializable
data object ProvidersNavKey : NavKey

@Serializable
data object SearchProvidersNavKey : NavKey

@Serializable
data class SearchProviderAuthNavKey(val providerId: String) : NavKey

@Serializable
data class ProviderAuthNavKey(val providerId: String) : NavKey

/** The API-key credential form, pushed on top of a provider's method choice. */
@Serializable
data class ProviderApiKeyNavKey(val providerId: String) : NavKey

/** Rotation retains the entry ViewModel. Restoring a key alone must not restart OAuth. */
@Serializable
data class ProviderLoginNavKey(
    val providerId: String,
    @Transient val method: AuthMethodInfo? = null
) : NavKey

data class AutoRetryStatus(val attempt: Int, val maxAttempts: Int)

/**
 * Pending queued messages projected from queue_update events: texts waiting
 * for delivery as steering (next provider request) or follow-ups (next run).
 */
@Immutable
data class QueuedMessagesUi(
    val steering: List<String> = emptyList(),
    val followUp: List<String> = emptyList()
)

/** Outcome of the initial load of settings, credentials, and sessions. */
enum class ChatStatus {
    Loading,

    /** No valid provider/model/key configuration; the settings form is forced. */
    NeedsConfiguration,
    Ready,
    Failed
}

/** One row per catalog provider on the providers screen. */
data class ProviderOption(
    val id: String,
    val name: String,
    /** Whether the provider has usable configuration. */
    val configured: Boolean,
    /** Stored model credential, even when incomplete or missing its OAuth handler. */
    val authType: AuthType? = null,
    /** Unknown is not signed out: allow explicit deletion without decoding the credential. */
    val statusUnavailable: Boolean = false,
    val canRemove: Boolean = authType != null || statusUnavailable
)

/** Display labels only: runtime models can carry request headers that must not enter UI state. */
data class ModelOption(
    val providerId: String,
    val providerName: String,
    val modelId: String,
    val name: String
) {
    val key: String get() = "$providerId/$modelId"
}

/**
 * An in-flight login's ordered [AuthEvent]s and pending prompt. Contains only non-secret
 * event metadata; access/refresh tokens and manual codes never enter this
 * state.
 */
data class ProviderAuthFlow(
    val events: List<AuthEvent> = emptyList(),
    val pendingPrompt: AuthPrompt? = null
)

internal val AuthEvent.DeviceCode.offersBrowser: Boolean
    get() = openBrowserOnConfirm ?: true

internal val AuthEvent.DeviceCode.offersCodeCopy: Boolean
    get() = copyCodeOnConfirm ?: true

/**
 * Immutable projection of the chat screen state — the ViewModel publishes a
 * fresh snapshot per change and never mutates one in place. Contains no
 * credentials or
 * secrets (only per-provider [ProviderOption.configured] flags and no
 * provider-request options); transcript rows carry the runtime messages
 * themselves, projected as-is.
 *
 * Per-chunk streaming surfaces live in [StreamingUiState] instead, so a
 * streamed token republishes only the streaming row's inputs.
 *
 * Navigation is signaled from this state rather than commanded: the UI owns
 * the Nav3 back stack and resets it to [startKey] whenever [startKey] or
 * [navigationEpoch] changes, so the forced first-run provider step is a
 * single-entry dead end until configuration completes.
 */
@Immutable
data class ChatUiState(
    val status: ChatStatus = ChatStatus.Loading,
    /** Root of the Nav3 back stack; the stack must contain exactly this after a reset. */
    val startKey: NavKey = ChatNavKey,
    /** Monotonic reset signal: any change tells the UI to rebuild the stack to [startKey]. */
    val navigationEpoch: Long = 0,
    /** All catalog providers with live auth status, unreadable sign-ins first. */
    val providerOptions: List<ProviderOption> = emptyList(),
    /** All catalog search providers with live auth status, name-sorted. */
    val searchProviderOptions: List<ProviderOption> = emptyList(),
    val activeSearchProviderId: String = SearchProviderService.DEFAULT_PROVIDER_ID,
    /**
     * Models of configured providers only, sorted by provider then model
     * name; the scope curator's universe.
     */
    val modelOptions: List<ModelOption> = emptyList(),
    /**
     * Mirror of the stored `enabledModels` scope; null = no curated scope
     * (everything checked). An empty list is preserved as written and
     * behaves as no scope downstream.
     */
    val enabledModels: List<String>? = null,
    /**
     * The stored scope resolved against the available models, as
     * `provider/id` keys; null = no curated scope (everything shown).
     */
    val scopedModelKeys: Set<String>? = null,
    /** The bound session's live model, independent of the startup default. */
    val selectedModel: ModelOption? = null,
    /**
     * Persisted startup default model, resolved through the catalog; null
     * when unset or no longer resolvable. Unlike [selectedModel], it never
     * follows the live session or the branch fold.
     */
    val defaultModel: ModelOption? = null,
    /** The live thinking level of the bound session, or null when unbound. */
    val thinkingLevel: ModelThinkingLevel? = null,
    /** Thinking levels the current model supports; drives the thinking chip's visibility and the picker rows. */
    val availableThinkingLevels: List<ModelThinkingLevel> = emptyList(),
    /** The persisted default thinking level. */
    val defaultThinkingLevel: ModelThinkingLevel? = null,
    val activeSessionId: String? = null,
    val runs: Map<String, ConversationRun> = emptyMap(),
    val sessionSummaries: List<SessionInfo> = emptyList(),
    /** False until the one-time background summary build lands; true even when the list is empty. */
    val sessionSummariesLoaded: Boolean = false,
    /** Drawer search over the current session summaries. */
    val sessionSearchQuery: String = "",
    val sessionSearchResults: List<SessionInfo> = emptyList(),
    val messages: List<TranscriptRow> = emptyList(),
    val draft: String = "",
    val isStreaming: Boolean = false,
    /** Pending queued messages (see [QueuedMessagesUi]); submitted while a run was active. */
    val queued: QueuedMessagesUi = QueuedMessagesUi(),
    /** Transient auto-retry backoff status; null when not retrying. */
    val retryStatus: AutoRetryStatus? = null,
    val isCompacting: Boolean = false,
    /** Display-only; never affects the agent. */
    val showThinking: Boolean = false,
    /** Persisted custom system prompt; empty keeps the built-in persona. */
    val customPrompt: String = "",
    /** The built-in persona; seeds the editor while [customPrompt] is empty. */
    val defaultSystemPrompt: String = "",
    /** Flattened tree rows of the active session's conversation (see TreeProjection.kt). */
    val treeRows: List<TreeRow> = emptyList(),
    /** In-memory tree-panel filter (never persisted). */
    val treeFilter: TreeFilter = TreeFilter.DEFAULT,
    val sessionWarnings: List<UiString> = emptyList(),
    val screenError: UiString? = null,
    val conversationError: UiString? = null
) {
    /** Provider response errors stay in the transcript. Only transient failures use a snackbar. */
    val error: UiString? get() = screenError ?: conversationError

    // Two consecutive attempts can fail with exactly the same message.
    val errorRunToken: String? get() {
        if (screenError != null || conversationError == null) return null
        return runs[activeSessionId]?.token
    }

    val researching: Boolean get() = runs.values.any { it.running }

    val canSend: Boolean
        get() = status == ChatStatus.Ready && draft.isNotBlank()

    val scopedModelOptions: List<ModelOption>
        get() {
            val keys = scopedModelKeys ?: return modelOptions
            return modelOptions.filter { it.key in keys }
        }
}

/**
 * The transcript's per-chunk streaming projection, deliberately outside
 * [ChatUiState]: a streamed token changes only these fields, and a dedicated
 * flow lets the streaming row (its sole reader, [ConversationContent]) be
 * the only thing that recomposes per chunk. Instances copy the same
 * reference-stability discipline as the committed projection — unchanged
 * fields keep their instances across token updates.
 */
@Immutable
data class StreamingUiState(
    /** Delta fold of the streaming assistant message (see ChatViewModel); null while nothing streams. */
    val streaming: StreamingMessageUi? = null
)

/**
 * One in-flight assistant message as folded from provider boundary events
 * and deltas: [blocks] are the pre-parsed finalized parts (everything before
 * the growing tail), [tail] the growing text block or thinking run,
 * [hasBody] whether anything renders before the placeholder bridge kicks in,
 * and [errorMessage] a provider stop error surfaced at a boundary.
 */
@Immutable
data class StreamingMessageUi(
    val blocks: List<MarkdownBlock> = emptyList(),
    val tail: StreamingTailUi? = null,
    val hasBody: Boolean = false,
    val errorMessage: String? = null
)

/**
 * [index] starts the text block or thinking run. [revision] resets the
 * append-only parser when a boundary changes already streamed content.
 */
@Immutable
data class StreamingTailUi(
    val index: Int,
    val thinking: Boolean,
    val text: String,
    val revision: Any = Unit
)
