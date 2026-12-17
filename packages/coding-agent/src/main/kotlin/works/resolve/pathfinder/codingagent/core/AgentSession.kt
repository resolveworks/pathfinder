package works.resolve.pathfinder.codingagent.core

import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.put
import works.resolve.pathfinder.agent.Agent
import works.resolve.pathfinder.agent.AgentContext
import works.resolve.pathfinder.agent.AgentEvent
import works.resolve.pathfinder.agent.AgentLoopTurnUpdate
import works.resolve.pathfinder.agent.AgentRequestUpdate
import works.resolve.pathfinder.agent.AgentState
import works.resolve.pathfinder.agent.AgentTool
import works.resolve.pathfinder.agent.PrepareNextTurnContext
import works.resolve.pathfinder.agent.QueueMode
import works.resolve.pathfinder.agent.ToolResultImageProcessor
import works.resolve.pathfinder.ai.AssistantMessage
import works.resolve.pathfinder.ai.Message
import works.resolve.pathfinder.ai.MessageRole
import works.resolve.pathfinder.ai.Model
import works.resolve.pathfinder.ai.ModelThinkingLevel
import works.resolve.pathfinder.ai.Models
import works.resolve.pathfinder.ai.StopReason
import works.resolve.pathfinder.ai.SystemMessage
import works.resolve.pathfinder.ai.ToolCall
import works.resolve.pathfinder.ai.ToolResultMessage
import works.resolve.pathfinder.ai.UserMessage
import works.resolve.pathfinder.ai.clampThinkingLevel
import works.resolve.pathfinder.ai.cleanupSessionResources
import works.resolve.pathfinder.ai.getSupportedThinkingLevels
import works.resolve.pathfinder.ai.modelThinkingLevelFromWire
import works.resolve.pathfinder.ai.utils.Retry
import works.resolve.pathfinder.ai.utils.RetryCallbacks
import works.resolve.pathfinder.ai.utils.RetryPolicy
import works.resolve.pathfinder.ai.utils.calculateContextTokens
import works.resolve.pathfinder.ai.utils.contentText
import works.resolve.pathfinder.ai.utils.getCurrentSystemMessage
import works.resolve.pathfinder.ai.utils.getCurrentTools
import works.resolve.pathfinder.ai.utils.isContextOverflow
import works.resolve.pathfinder.ai.utils.isRecoverableLength
import works.resolve.pathfinder.ai.utils.retryDelayMs
import works.resolve.pathfinder.codingagent.core.compaction.CompactionErrorCode
import works.resolve.pathfinder.codingagent.core.compaction.CompactionPreparation
import works.resolve.pathfinder.codingagent.core.compaction.CompactionResult as CompactionOutcome
import works.resolve.pathfinder.codingagent.core.compaction.compact
import works.resolve.pathfinder.codingagent.core.compaction.estimateContextTokens
import works.resolve.pathfinder.codingagent.core.compaction.estimateProjectedContextTokens
import works.resolve.pathfinder.codingagent.core.compaction.estimateTokens
import works.resolve.pathfinder.codingagent.core.compaction.prepareCompaction
import works.resolve.pathfinder.codingagent.core.compaction.shouldCompact
import works.resolve.pathfinder.codingagent.utils.ToolImageDecoder
import works.resolve.pathfinder.codingagent.utils.normalizeToolResultImages

/** pi's scopedModels entry (the `--models` flag list): a model plus an optional explicit thinking level. */
data class ScopedModel(val model: Model, val thinkingLevel: ModelThinkingLevel? = null)

/** pi's PromptOptions.streamingBehavior: how prompt() queues while a run is active. */
enum class StreamingBehavior { STEER, FOLLOW_UP }

/** An expected admission refusal, not an internal state invariant failure. */
class SessionBusyException(message: String) : IllegalStateException(message)

/** Snapshot of the session's pending-message queues (pi's queue_update payload / clearQueue return). */
data class QueuedMessages(
    val steering: List<String> = emptyList(),
    val followUp: List<String> = emptyList()
)

/**
 * Prompt-orchestration facade over [Agent]: owns the session tree via
 * [sessionManager] (the single tree + persistence owner), creates user
 * messages from prompt text, and runs the agent plus the post-run
 * continuation loop, including turn auto-retry and automatic compaction.
 *
 * Layering mirrors pi: [Agent] keeps only the single-run
 * prompt/continue/abort primitives, and everything session-scoped — retry
 * counter lifetime across continues, event emission, tree persistence
 * points — lives here. The system prompt and tool loadout are transcript
 * state (mid-conversation system messages): each request records desired
 * prompt changes as a section-patch system message, and tool changes are
 * declared by the agent loop. Like pi, a storage failure propagates out of the
 * event sink and fails the run: the [Agent] awaits the sink inline, so a
 * failed append surfaces from [prompt].
 *
 * The manager serializes individual tree writes. A model selection can span
 * multiple writes, all of which must finish before another session takes over.
 */
class AgentSession(
    val agent: Agent,
    /** Session tree and persistence owner. */
    private val manager: SessionManager,
    /** Live settings source; effective retry/compaction/thinking defaults are read at each decision point. */
    val settingsManager: SettingsManager,
    /** Scoped models for cycling (pi's --models flag); see [scopedModels]. */
    scopedModels: List<ScopedModel> = emptyList(),
    /** Tools available for per-session activation. */
    private val tools: List<AgentTool> = emptyList(),
    /** Custom persona replacing the built-in preamble (pi's customPrompt). */
    customPrompt: String? = null,
    /** Text appended as the addendum section (pi's appendSystemPrompt). */
    appendSystemPrompt: String = "",
    /** Provider stack for compaction summarization; null disables automatic compaction. */
    private val models: Models? = null,
    /**
     * pi's ModelRuntime.hasConfiguredAuth seam: cheap credential presence,
     * checked before resolving auth (which can refresh OAuth tokens).
     */
    private val hasConfiguredAuth: suspend (providerId: String) -> Boolean = { false },
    /** Injectable backoff sleep so tests never wait. */
    private val sleep: suspend (Long) -> Unit = { delay(it) },
    /** Wall clock for minting message timestamps. */
    private val clock: Clock = Clock.System,
    /** Dispatcher for the prompt loop; Default keeps the loop off the caller (app: Main). */
    private val loopDispatcher: CoroutineDispatcher = Dispatchers.Default,
    toolImageDecoder: ToolImageDecoder? = null
) {
    /** Read-only session tree view (upstream's ReadonlySessionManager Pick type; unlike upstream, the mutable manager stays private). */
    val sessionManager: ReadonlySessionManager get() = manager

    private var _scopedModels: List<ScopedModel> = scopedModels

    /** pi's scopedModels getter: scoped models for cycling, settable via [setScopedModels]. */
    val scopedModels: List<ScopedModel> get() = _scopedModels

    /** pi's setScopedModels. */
    fun setScopedModels(scopedModels: List<ScopedModel>) {
        _scopedModels = scopedModels
    }

    val model: Model get() = agent.model

    val thinkingLevel: ModelThinkingLevel get() = agent.thinkingLevel

    val state: StateFlow<AgentState> get() = agent.state

    data class LiveMessage(val message: Message, val sourceEntryId: String? = null)

    data class LiveTranscript(val messages: List<LiveMessage>, val pendingToolCalls: Set<String>)

    /** The live transcript, with source IDs for messages coming from the session tree. */
    fun getLiveTranscript(): LiveTranscript = synchronized(lock) {
        val live = state.value
        LiveTranscript(
            live.messages.map { LiveMessage(it, entryIdsByMessage[it]) },
            live.pendingToolCalls
        )
    }

    /** Guards the busy flags and controller slots; all critical sections are brief and non-suspending. */
    private val lock = Any()

    /** Non-null once we have closed admission, completed after disconnect and cleanup. Guarded by [lock]. */
    private var retirement: CompletableDeferred<Unit>? = null

    // pi's model and thinking changes are synchronous after auth. Here both
    // settings and history writes can suspend partway through a selection.
    private val selectionWrites = Mutex()

    private val _isStreaming = MutableStateFlow(false)

    /**
     * pi's isStreaming: true while the prompt cycle is active — the agent
     * run plus every post-run continuation (retry backoff, inter-run
     * compaction) — false once the cycle settles ([AgentEvent.AgentSettled]).
     * Unlike [AgentState.isStreaming], which covers a single agent run, this
     * stays true across retry backoff and inter-continuation compaction.
     */
    val isStreaming: StateFlow<Boolean> = _isStreaming.asStateFlow()

    /** pi's _isAgentRunActive; mirrored into [isStreaming]. */
    @Volatile
    private var agentRunActive = false

    /**
     * Tree navigation cannot start while a prompt is checking auth and has yet to claim
     * the run slot. Guarded by [lock].
     */
    private var promptPreflightCount = 0

    /** pi's _isEmittingAgentSettled: see [deferredSettledActions]. */
    @Volatile
    private var isEmittingAgentSettled = false

    /** pi's _deferredSettledActions: prompts submitted by `agent_settled` listeners. Guarded by [lock]. */
    private val deferredSettledActions = mutableListOf<suspend () -> Unit>()

    /** pi's _idleWaitPromise: created on demand by [waitForIdle], cleared when idle. Guarded by [lock]. */
    private var idleWait: CompletableDeferred<Unit>? = null

    /**
     * pi's _agentRunAbortRequested: set by [abort] while a run is active,
     * consumed by the post-run abort-window checks (retry, post-run
     * compaction, continuation) and cleared when the next cycle starts.
     * Volatile: abort() writes it from an arbitrary coroutine while the
     * cycle reads it from the loop dispatcher. The mid-run compaction hook
     * ([compactBeforeNextAssistantResponse]) deliberately does not consult
     * it — pi's hook ignores the run's abort signal.
     */
    @Volatile
    private var agentRunAbortRequested = false

    /** Job for the active cycle's agent runs and backoff sleeps. Guarded by [lock]. */
    private var promptJob: Job? = null

    /**
     * 1-indexed auto-retry attempt counter, reset only on a successful
     * assistant response, final failure, a cancelled backoff, or an aborted
     * run — it survives continuation runs.
     */
    private var retryAttempt = 0

    /** Last assistant message of the current run, consumed by post-run handling. */
    private var lastAssistantMessage: AssistantMessage? = null

    /** Stateful classifier for transient provider errors. */
    private val retryClassifier = Retry()

    /** Provenance for the installed projection and messages appended since. Guarded by [lock]. */
    private val entryIdsByMessage = IdentityHashMap<Message, String>()

    /**
     * True once an overflow compact-and-retry has been attempted for the
     * current turn; reset when a user message starts or a non-error/
     * non-length assistant message completes.
     */
    private var overflowRecoveryAttempted = false

    /** pi's _steeringMessages: pending steering texts for UI display; removed when delivered. */
    private val steeringMessages = mutableListOf<String>()

    /** pi's _followUpMessages: pending follow-up texts for UI display; removed when delivered. */
    private val followUpMessages = mutableListOf<String>()

    /**
     * Manual compaction, pre-prompt compaction, and tree navigation each run
     * under a tracked child job so [abort] can cancel and await them. In-cycle
     * automatic compaction is cancelled through the prompt job it lives in,
     * so only its marker is tracked here.
     */
    @Volatile
    private var manualCompactionJob: Job? = null

    @Volatile
    private var prePromptCompactionJob: Job? = null

    @Volatile
    private var autoCompactionInProgress = false

    @Volatile
    private var navigationJob: Job? = null

    /** Navigation shares compaction's busy slot even without summary generation. */
    val isCompacting: Boolean
        get() = manualCompactionJob != null ||
            prePromptCompactionJob != null ||
            autoCompactionInProgress ||
            navigationJob != null

    val isIdle: Boolean get() = !agentRunActive && !isCompacting

    @Volatile
    private var promptConfig = PromptConfig(
        customPrompt = customPrompt,
        appendSystemPrompt = appendSystemPrompt
    )

    @Volatile
    private var toolRegistry: Map<String, AgentTool> = tools.associateBy { it.definition.name }

    private val _events = MutableSharedFlow<AgentEvent>(extraBufferCapacity = EVENT_BUFFER_CAPACITY)

    /**
     * Session lifecycle events in emission order: the agent's loop events
     * re-emitted, interleaved with session-level events (auto-retry,
     * compaction). Internal state is reduced before an event is emitted, so
     * observers always see the already-reduced state.
     *
     * Same zero-replay, buffered contract as [Agent.events]: an event
     * emitted with no subscribers is dropped, and slow external collectors
     * are decoupled from emission (bounded buffer, SUSPEND overflow — never
     * drop), so observers must subscribe before starting a prompt to
     * observe all of its events; the already-reduced [state] is complete
     * regardless of subscription timing.
     */
    val events: SharedFlow<AgentEvent> = _events.asSharedFlow()

    init {
        // A synchronous sink avoids flow-subscription races with prompt().
        agent.attachEventSink { event -> processEvent(event) }
        if (toolImageDecoder != null) {
            agent.toolResultImageProcessor = ToolResultImageProcessor { content ->
                normalizeToolResultImages(
                    content,
                    toolImageDecoder,
                    model.inputLimits?.images?.resize
                )
            }
        }
        // A transcript loadout overrides the full registry default; the
        // app can then narrow it via setActiveToolsByName.
        if (tools.isNotEmpty()) {
            agent.setTools(resolveTools(tools.map { it.definition.name }))
        }
        restoreToolsFromTranscript()
        syncQueueModesFromSettings()
        installAgentRequestProjection()
        installAgentNextTurnRefresh()
    }

    private fun installAgentRequestProjection() {
        val previousPrepareRequest = agent.prepareRequest
        agent.prepareRequest = { request ->
            val projection = manager.buildSessionProjection()
            val state = agent.state.value
            // Input delivery may suspend. Keep the executors that produced the
            // persisted declarations even if an app setting changed during delivery.
            val canonicalContext = request.context.copy(messages = projection.messages)
            val previous = previousPrepareRequest?.invoke(
                request.copy(
                    context = canonicalContext,
                    model = state.model,
                    thinkingLevel = state.thinkingLevel
                )
            )
            val live = agent.state.value
            AgentRequestUpdate(
                context = previous?.context ?: canonicalContext,
                model = previous?.model ?: live.model,
                thinkingLevel = previous?.thinkingLevel ?: live.thinkingLevel
            )
        }
    }

    /**
     * Compact and prepare any prompt/loadout patch before the next turn emits
     * its inputs. This checkpoint also runs in the post-abort tail: pi's
     * compaction has its own abort controller, independent of the run's.
     */
    private fun installAgentNextTurnRefresh() {
        agent.prepareNextTurnWithContext = { turn ->
            val context = compactBeforeNextAssistantResponse(turn.context)
            val state = agent.state.value
            val updateMessage = prepareSystemPromptUpdate(state, context.messages)
            AgentLoopTurnUpdate(
                context = context.copy(tools = state.tools),
                messages = updateMessage?.let(::listOf),
                model = state.model,
                thinkingLevel = state.thinkingLevel
            )
        }
    }

    /**
     * pi's _compactBeforeNextAssistantResponse: when the turn's context
     * crosses the compaction threshold, run auto compaction ("threshold"
     * reason) and rebuild the context from the agent transcript. Like pi's
     * hook, no abort state is consulted — the run's signal does not gate
     * the checkpoint, so it also fires inside the loop's post-abort tail
     * (see [installAgentNextTurnRefresh]).
     */
    private suspend fun compactBeforeNextAssistantResponse(context: AgentContext): AgentContext {
        val projection = manager.buildSessionProjection()
        if (!exceedsCompactionThreshold(projection)) {
            return context.copy(messages = projection.messages)
        }
        runAutoCompaction(AgentEvent.CompactionReason.THRESHOLD, willRetry = false)
        return context.copy(messages = manager.buildSessionProjection().messages)
    }

    /** Whether [projection] exceeds the compaction threshold of the current model. */
    private fun exceedsCompactionThreshold(projection: SessionProjection): Boolean {
        if (model.contextWindow <= 0) return false
        return shouldCompact(
            estimateProjectedContextTokens(projection, manager.getBranch()).tokens,
            model.contextWindow,
            settingsManager.getCompactionSettings(model)
        )
    }

    /** pi's _findLastAssistantMessage: last assistant on the current branch context. */
    private fun findLastAssistantMessage(): AssistantMessage? =
        agent.state.value.messages.lastOrNull { it is AssistantMessage } as AssistantMessage?

    /**
     * pi's _recordThinkingLevel (#11451): tree navigation can leave the latest
     * `thinking_level_change` on another branch, so record the live level on
     * the branch a prompt will extend when it implies a different one. The
     * recorded level is compared after clamping to the current model, so a
     * level clamped on resume (e.g. `xhigh` running as `high`) is not
     * recorded over the requested one.
     */
    private suspend fun recordThinkingLevel() {
        val recorded = manager.getBranch().lastOrNull { it is ThinkingLevelEntry }
            as ThinkingLevelEntry? ?: return
        val recordedLevel = modelThinkingLevelFromWire(recorded.thinkingLevel) ?: return
        val available = getSupportedThinkingLevels(model)
        val effective = if (recordedLevel in available) {
            recordedLevel
        } else {
            clampThinkingLevel(model, recordedLevel)
        }
        if (effective == thinkingLevel) return
        manager.appendThinkingLevelChange(thinkingLevel.wire)
    }

    /** Current effective system prompt, including changes not yet sent to the model. */
    val systemPrompt: String get() {
        val state = agent.state.value
        return buildSystemPrompt(state.tools, promptConfig, state.model)
    }

    fun getActiveToolNames(): List<String> = agent.state.value.tools.map { it.definition.name }

    /**
     * Set active tools by name: only tools in the registry can be enabled
     * and unknown names are ignored. The active tools are a set — tools that
     * stay active keep their current order and newly active ones are
     * appended ([applyToolLoadout]) — so reordering the same names does not
     * change the prompt. Input preparation records the desired prompt and
     * tool declaration changes as system patches. The declarations restore
     * the loadout on reload and navigation.
     */
    fun setActiveToolsByName(toolNames: List<String>) {
        agent.setTools(applyToolLoadout(toolNames))
    }

    /**
     * Install or replace an app-owned active tool, or unregister it when [tool] is null.
     * Replaces the instance rather than modifying it: in-flight requests and tool batches
     * retain the old instance in their context snapshot.
     */
    fun setActiveTool(name: String, tool: AgentTool?) = synchronized(lock) {
        require(tool == null || tool.definition.name == name)
        toolRegistry = if (tool == null) toolRegistry - name else toolRegistry + (name to tool)
        val names = getActiveToolNames()
        setActiveToolsByName(if (tool == null) names - name else names + name)
    }

    private fun resolveTools(toolNames: List<String>): List<AgentTool> =
        toolNames.mapNotNull(toolRegistry::get)

    /**
     * pi's _applyToolLoadout: resolve [toolNames] to registered tools as a
     * set — tools that stay active keep their current order, newly active
     * ones are appended, duplicates collapse (#11495).
     */
    private fun applyToolLoadout(toolNames: List<String>): List<AgentTool> {
        val requested = toolNames.toSet()
        val kept = getActiveToolNames().filter { it in requested }
        return resolveTools((kept + requested).distinct())
    }

    /** The loop adds the tool declaration delta to the prompt section patch. */
    private fun prepareSystemPromptUpdate(
        state: AgentState,
        messages: List<Message> = state.messages
    ): SystemMessage? = diffSystemPromptSections(
        getCurrentSystemMessage(messages)?.sections ?: emptyMap(),
        buildSystemPromptSections(state.tools, promptConfig, state.model)
    )?.let { sections ->
        SystemMessage(
            content = emptyList(),
            sections = sections,
            timestamp = clock.now().toEpochMilliseconds()
        )
    }

    /**
     * pi's _restoreToolsFromTranscript: restore the active tool loadout the
     * session transcript declares, if it declares one. A leading system
     * message without tool declarations restores an empty loadout (pi
     * transcripts always declare their tools); the constructor's default
     * loadout applies only when the transcript has no system message.
     *
     * All system messages on the branch are replayed, including those before
     * a compaction: the branch's later loadout changes and removals still
     * apply, so tools removed before a compaction stay inactive.
     */
    private fun restoreToolsFromTranscript() {
        val systemMessages = manager.getBranch()
            .mapNotNull { (it as? MessageEntry)?.message as? SystemMessage }
        if (systemMessages.isEmpty()) return
        val toolNames = getCurrentTools(systemMessages)
            .map { it.name }
            .filter(toolRegistry::containsKey)
        agent.setTools(applyToolLoadout(toolNames))
    }

    /**
     * Submit one prompt: the user message is created here (persisted to the
     * session tree on its message_end), and the agent run plus post-run
     * continuation loop execute in a single job so [abort] cancels runs and
     * backoff alike. The app supplies its saved [customPrompt] at submission;
     * only a new run adopts it, never steering or follow-up messages.
     *
     * While a prompt cycle is active, pi's classification applies: with
     * [streamingBehavior] the text is queued as steering (delivered before
     * the next provider request) or as a follow-up (delivered once the run
     * settles, via the post-run continuation); without it, the submit is
     * rejected. A submit skips auth if the session is already running and
     * rechecks the run slot after auth. A message queued as the cycle settles
     * can be left for the next run's queue polls.
     *
     * Guards, in pi's order: manual compaction or tree navigation in
     * progress, then the active prompt cycle. Auth reserves the context against
     * tree navigation via [promptPreflightCount]. The run slot is claimed before
     * pre-prompt compaction, so an abort there stops the run at its first `agent_start`.
     *
     * A prompt submitted while [AgentEvent.AgentSettled] is being emitted is
     * deferred and run once the settlement finishes (pi's
     * _deferredSettledActions).
     *
     * @throws SessionBusyException when manual compaction or tree navigation
     *   is running, or a prompt cycle is active and
     *   [streamingBehavior] was not specified.
     * @throws CancellationException when the session is retiring, the
     *   cycle is aborted, or the caller is cancelled. An active agent run
     *   commits its terminal state before cancellation propagates. An abort landing
     *   during pre-prompt compaction cancels that compaction, then stops the run at
     *   `agent_start` (see [runPrePromptCompaction]).
     */
    suspend fun prompt(
        text: String,
        streamingBehavior: StreamingBehavior? = null,
        customPrompt: String? = promptConfig.customPrompt
    ) {
        val needsAuthCheck = synchronized(lock) {
            ensureAcceptingWork()
            if (isEmittingAgentSettled) {
                deferredSettledActions.add { prompt(text, streamingBehavior, customPrompt) }
                return
            }
            if (manualCompactionJob != null || navigationJob != null) {
                throw SessionBusyException(COMPACTION_IN_PROGRESS)
            }
            if (agentRunActive) {
                false
            } else {
                promptPreflightCount++
                true
            }
        }
        val started = if (needsAuthCheck) {
            try {
                validateModelAndAuth()
                // Auth can suspend across a run starting or disposal. Check admission and claim atomically.
                synchronized(lock) {
                    ensureAcceptingWork()
                    if (agentRunActive) {
                        false
                    } else {
                        promptConfig = promptConfig.copy(customPrompt = customPrompt)
                        agentRunAbortRequested = false
                        agentRunActive = true
                        _isStreaming.value = true
                        true
                    }
                }
            } finally {
                synchronized(lock) { promptPreflightCount-- }
            }
        } else {
            false
        }
        if (!started) {
            when (streamingBehavior) {
                StreamingBehavior.FOLLOW_UP -> queueFollowUp(text)

                StreamingBehavior.STEER -> queueSteer(text)

                null -> throw SessionBusyException(
                    "Agent is already processing. Specify streamingBehavior ('steer' or 'followUp') to queue the message."
                )
            }
            return
        }

        val promptMessages = try {
            // Aborted responses may still need compaction before the next prompt.
            findLastAssistantMessage()?.let { runPrePromptCompaction(it) }
            recordThinkingLevel()

            val promptMessage = UserMessage.ofText(text, clock.now().toEpochMilliseconds())
            val updateMessage = prepareSystemPromptUpdate(agent.state.value)
            listOfNotNull(updateMessage, promptMessage)
        } catch (e: Throwable) {
            releaseRunSlot()
            resolveIdleWaitIfIdle()
            throw e
        }

        var aborted = false
        val runStarted = AtomicBoolean(false)
        try {
            // The loop runs on loopDispatcher: prompt() is Main-friendly in the app
            // (per-token reduce, event emission, and tool execution leave the
            // UI thread) while staying dispatcher-agnostic in tests. Tools
            // requiring Main (WebView fetch) dispatch internally. Cancellation
            // and the promptJob lifecycle are unchanged — withContext forwards
            // both caller cancellation and abort() cancellation.
            withContext(loopDispatcher) {
                coroutineScope {
                    // Lazily started so promptJob is published before the job
                    // can run anything (abort guarantee).
                    val job = launch(start = CoroutineStart.LAZY) {
                        runStarted.set(true)
                        runAgentPrompt(promptMessages)
                    }
                    synchronized(lock) { promptJob = job }
                    job.start()

                    job.join()
                    aborted = job.isCancelled
                }
            }
        } finally {
            // Once launched, runAgentPrompt owns release. A new run may already be
            // active by the time this caller resumes from the loop dispatcher.
            if (!runStarted.get()) {
                releaseRunSlot()
                resolveIdleWaitIfIdle()
            }
        }
        if (aborted) throw CancellationException("Prompt aborted")
    }

    private suspend fun validateModelAndAuth() {
        // The model is non-null by construction. Sessions without a provider stack have no auth seam.
        val stack = models ?: return
        if (hasConfiguredAuth(model.provider) || stack.checkAuth(model.provider) != null) return
        val message = if (stack.isUsingOAuth(model.provider)) {
            "Authentication failed for \"${model.provider}\". " +
                "Credentials may have expired or network is unavailable."
        } else {
            formatNoApiKeyFoundMessage(model.provider)
        }
        throw SessionError(SessionErrorCode.AUTH, message)
    }

    private fun releaseRunSlot() {
        synchronized(lock) {
            promptJob = null
            agentRunActive = false
            _isStreaming.value = false
        }
    }

    /**
     * pi's _deferredSettledActions: prompts submitted while `agent_settled`
     * was being emitted run once the emission finished, outside the
     * settlement's [NonCancellable] tail. A cancelled caller drops them: the
     * deferred prompt is submitted from its own coroutine, so it cannot run
     * once that coroutine is gone.
     */
    private suspend fun drainDeferredSettledActions() {
        while (true) {
            val action = synchronized(lock) {
                if (deferredSettledActions.isEmpty()) return
                deferredSettledActions.removeAt(0)
            }
            action()
        }
    }

    private fun resolveIdleWaitIfIdle() {
        val waiter = synchronized(lock) {
            if (!isIdle) return
            idleWait.also { idleWait = null } ?: return
        }
        waiter.complete(Unit)
    }

    /**
     * The pre-prompt compaction checkpoint, under a tracked child job (pi
     * registers its _autoCompactionAbortController for the preflight path):
     * [abort] cancels and awaits the compaction through the job. pi's
     * _runAutoCompaction swallows the abort into compaction_end{aborted}
     * and returns false, so its prompt still proceeds — here too, caller
     * cancellation rethrows while a session abort of the compaction does
     * not stop this prompt.
     */
    private suspend fun runPrePromptCompaction(lastAssistant: AssistantMessage) {
        val controller = Job(currentCoroutineContext()[Job]).also { job ->
            prePromptCompactionJob = job
        }
        try {
            withContext(controller) { checkCompaction(lastAssistant, skipAbortedCheck = false) }
        } catch (e: CancellationException) {
            // Only the tracked controller was aborted (pi's
            // abortCompaction); the aborted compaction_end was already
            // emitted. pi's prompt continues past the cancelled checkpoint.
            currentCoroutineContext().ensureActive()
        } finally {
            prePromptCompactionJob = null
            // withContext treats the controller as the block's parent job;
            // complete it so it does not outlive the caller.
            controller.complete()
        }
    }

    /**
     * Queue a steering message while a run is active (pi's steer). Delivered
     * after the current assistant turn finishes executing its tool calls,
     * before the next provider request.
     */
    suspend fun steer(text: String) {
        queueSteer(text)
    }

    /**
     * Queue a follow-up message to be processed after the run settles (pi's
     * followUp). Delivered only when the agent has no more tool calls or
     * steering messages.
     */
    suspend fun followUp(text: String) {
        queueFollowUp(text)
    }

    /** pi's _queueSteer: mirror the text for UI display, enqueue on the agent, announce. */
    private suspend fun queueSteer(text: String) {
        val message = UserMessage.ofText(text, clock.now().toEpochMilliseconds())
        val update: AgentEvent.QueueUpdate
        synchronized(lock) {
            ensureAcceptingWork()
            steeringMessages.add(text)
            agent.steer(message)
            update = queueUpdateSnapshot()
        }
        _events.emit(update)
    }

    /** pi's _queueFollowUp. */
    private suspend fun queueFollowUp(text: String) {
        val message = UserMessage.ofText(text, clock.now().toEpochMilliseconds())
        val update: AgentEvent.QueueUpdate
        synchronized(lock) {
            ensureAcceptingWork()
            followUpMessages.add(text)
            agent.followUp(message)
            update = queueUpdateSnapshot()
        }
        _events.emit(update)
    }

    private fun queueUpdateSnapshot() = AgentEvent.QueueUpdate(
        steering = steeringMessages.toList(),
        followUp = followUpMessages.toList()
    )

    /**
     * Clear all queued messages and return them (pi's clearQueue), announcing
     * the emptied queues. Useful for restoring to the editor when the user
     * aborts.
     */
    suspend fun clearQueue(): QueuedMessages {
        val cleared: QueuedMessages
        val update: AgentEvent.QueueUpdate
        synchronized(lock) {
            cleared = QueuedMessages(steeringMessages.toList(), followUpMessages.toList())
            steeringMessages.clear()
            followUpMessages.clear()
            agent.clearAllQueues()
            update = queueUpdateSnapshot()
        }
        _events.emit(update)
        return cleared
    }

    /** Number of pending messages, steering and follow-up combined. */
    val pendingMessageCount: Int
        get() = synchronized(lock) { steeringMessages.size + followUpMessages.size }

    /** Pending steering messages, in queue order. */
    fun getSteeringMessages(): List<String> = synchronized(lock) { steeringMessages.toList() }

    /** Pending follow-up messages, in queue order. */
    fun getFollowUpMessages(): List<String> = synchronized(lock) { followUpMessages.toList() }

    private fun syncQueueModesFromSettings() {
        agent.steeringMode = settingsManager.getSteeringMode()
        agent.followUpMode = settingsManager.getFollowUpMode()
    }

    /** Set the steering message mode and persist it. */
    suspend fun setSteeringMode(mode: QueueMode) {
        agent.steeringMode = mode
        settingsManager.setSteeringMode(mode)
    }

    /** Set the follow-up message mode and persist it. */
    suspend fun setFollowUpMode(mode: QueueMode) {
        agent.followUpMode = mode
        settingsManager.setFollowUpMode(mode)
    }

    /**
     * pi's _runAgentPrompt: the prompt cycle — one agent run plus the
     * post-run continuation loop (retries, auto-compaction). The run slot is
     * already claimed by [prompt] before pre-prompt compaction, so [isStreaming]
     * stays busy across retry backoff and inter-continuation compaction, and
     * the cycle settles ([AgentEvent.AgentSettled]) in the finally even when
     * aborted.
     */
    private suspend fun runAgentPrompt(messages: List<Message>) {
        try {
            agent.prompt(messages)
            while (handlePostAgentRun()) {
                if (agentRunAbortRequested) break
                agent.continueRun()
            }
        } catch (e: CancellationException) {
            // pi's _runAgentPrompt finally: an aborted run finalizes an
            // outstanding retry attempt (an abort during the backoff sleep
            // already did).
            finishCancelledRetry()
            throw e
        } finally {
            withContext(NonCancellable) {
                val settled = synchronized(lock) {
                    isEmittingAgentSettled = true
                    AgentEvent.AgentSettled(aborted = agentRunAbortRequested).also {
                        releaseRunSlot()
                    }
                }
                try {
                    _events.emit(settled)
                } finally {
                    isEmittingAgentSettled = false
                }
            }
            // pi's _emitAgentSettled ordering: settle, then run the deferred
            // submits outside NonCancellable, then expose idle.
            try {
                if (currentCoroutineContext().isActive) drainDeferredSettledActions()
            } finally {
                resolveIdleWaitIfIdle()
            }
        }
    }

    /**
     * pi's abort: request abortion of the active prompt cycle, cancel
     * in-flight retry backoff (through the prompt job), manual compaction,
     * pre-prompt auto-compaction, and tree navigation, then await idle.
     * In-cycle automatic compaction is cancelled through the prompt job it
     * lives in. May be called from any coroutine outside the cycle it aborts.
     *
     * During run preparation after auth, the loop job may not be published yet.
     * In that case the abort flag stops the loop at agent_start, and waitForIdle
     * still waits for settlement.
     */
    suspend fun abort() {
        val jobs = synchronized(lock) {
            val jobs = listOfNotNull(
                promptJob,
                manualCompactionJob,
                prePromptCompactionJob,
                navigationJob
            )
            if (agentRunActive) agentRunAbortRequested = true
            // Mark the current Agent run aborted before it can settle and hand off its slot.
            agent.abort()
            jobs
        }
        // The retry sleep is part of the prompt job, outside the Agent's own job.
        jobs.forEach { it.cancel() }
        jobs.forEach { it.join() }
        waitForIdle()
    }

    /** Suspend until no agent run, compaction, or tree navigation is active. */
    suspend fun waitForIdle() {
        // The idle check and waiter registration are one critical section: a
        // resolve must either observe this waiter or the check must observe idle.
        val waiter = synchronized(lock) {
            if (isIdle) return
            idleWait ?: CompletableDeferred<Unit>().also { idleWait = it }
        }
        waiter.await()
    }

    /** Call under [lock] when admitting work that can use the agent or session resources. */
    private fun ensureAcceptingWork() {
        if (retirement != null) throw CancellationException("Session disposed")
    }

    /**
     * Close admission before settling the active run so its terminal events still reach the tree.
     * Auth preflights need not settle: they can no longer start a run or commit a selection.
     */
    suspend fun dispose() = withContext(NonCancellable) {
        val completion = CompletableDeferred<Unit>()
        val previous = synchronized(lock) {
            retirement.also {
                if (it == null) {
                    retirement = completion
                    deferredSettledActions.clear()
                }
            }
        }
        if (previous != null) {
            previous.await()
            return@withContext
        }
        try {
            abort()
            selectionWrites.withLock { /* Drain a selection admitted before retirement. */ }
            agent.attachEventSink {}
            agent.prepareRequest = null
            agent.prepareNextTurnWithContext = null
            agent.toolResultImageProcessor = null
            cleanupSessionResources(manager.getSessionId(), models)
        } finally {
            completion.complete(Unit)
        }
    }

    private suspend fun commitSelection(change: suspend () -> Unit) {
        selectionWrites.withLock {
            synchronized(lock) { ensureAcceptingWork() }
            change()
        }
    }

    /**
     * Select the model for subsequent prompts: auth for the target provider
     * is validated first, then the agent's model is swapped and a
     * `model_change` entry is appended as a child of the current leaf — so a
     * switch between prompts splits the tree like any other entry, and the
     * active-path projection restores the model on reload.
     *
     * There is no idle guard: [Agent.prepareRequest] reads the live selection
     * for the next provider request. A session without a [models] stack
     * (previews) cannot switch.
     *
     * Like pi's setModel, a thinking level is re-applied for the new model:
     * a per-model override, else the global default, else the session's
     * current level, clamped to the new model's capabilities. Persists to
     * global defaults only when [persist] is true; persistence never
     * implicitly persists the resulting thinking level.
     *
     * @throws IllegalStateException when the provider is unregistered or
     *   unauthenticated.
     */
    suspend fun setModel(model: Model, persist: Boolean = false) {
        val models = this.models
            ?: throw IllegalStateException("No model stack available for setModel")
        if (models.checkAuth(model.provider) == null) {
            throw IllegalStateException("No API key for ${model.provider}/${model.id}")
        }
        commitSelection {
            val thinkingLevel = getThinkingLevelForModelSwitch(model)
            agent.setModel(model)
            manager.appendModelChange(model.provider, model.id)
            if (persist) {
                settingsManager.setDefaultModelAndProvider(model.provider, model.id)
                addPersistedDefaultToNonEmptyScope(model)
            }
            applyThinkingLevel(thinkingLevel, persist = false)
        }
    }

    /** pi's _addPersistedDefaultToNonEmptyScope. */
    private suspend fun addPersistedDefaultToNonEmptyScope(model: Model) {
        if (_scopedModels.isEmpty()) return
        if (_scopedModels.any { Models.modelsAreEqual(it.model, model) }) return

        _scopedModels = _scopedModels + ScopedModel(model)

        val enabledModels = settingsManager.getEnabledModels()
        if (enabledModels.isNullOrEmpty()) return

        val modelReference = "${model.provider}/${model.id}"
        if (enabledModels.any { it.equals(modelReference, ignoreCase = true) }) return
        settingsManager.setEnabledModels(enabledModels + modelReference)
    }

    /**
     * Select the thinking level for subsequent prompts: the requested level
     * is clamped to what the current model supports, and a
     * `thinking_level_change` entry is appended (child of the current leaf,
     * like a model_change) only when the effective level actually changes.
     * Persists the requested (unclamped) level to global defaults only when
     * [persist] is true.
     *
     * Like [setModel], this takes effect at the next request boundary.
     */
    suspend fun setThinkingLevel(level: ModelThinkingLevel, persist: Boolean = false) {
        commitSelection { applyThinkingLevel(level, persist) }
    }

    private suspend fun applyThinkingLevel(level: ModelThinkingLevel, persist: Boolean) {
        val available = getSupportedThinkingLevels(agent.model)
        val effective = if (available.contains(
                level
            )
        ) {
            level
        } else {
            clampThinkingLevel(agent.model, level)
        }
        val previous = agent.thinkingLevel
        agent.setThinkingLevel(effective)
        if (persist) {
            settingsManager.setDefaultThinkingLevel(level)
        }
        if (effective != previous) {
            manager.appendThinkingLevelChange(effective.wire)
            _events.emit(AgentEvent.ThinkingLevelChanged(effective))
        }
    }

    /** pi's _getThinkingLevelForModelSwitch: explicit scoped level, then a
     * per-model override for the target model, then the global default, then
     * the session's current level. */
    private fun getThinkingLevelForModelSwitch(
        targetModel: Model?,
        explicitLevel: ModelThinkingLevel? = null
    ): ModelThinkingLevel {
        if (explicitLevel != null) {
            return explicitLevel
        }
        if (targetModel != null) {
            settingsManager.getModelThinkingLevel(targetModel.provider, targetModel.id)?.let {
                return it
            }
        }
        return settingsManager.getDefaultThinkingLevel() ?: thinkingLevel
    }

    // ---- tree navigation ----

    /** What [navigateTree] did with the request. */
    enum class NavigationOutcome {
        /** The leaf moved to (or past) the target. */
        NAVIGATED,

        /** A user-message target: the leaf moved to its parent and the
         * text is returned for re-editing. */
        RE_EDIT,

        /** A target that is already the leaf and stays there. */
        NO_OP
    }

    /** Result of [navigateTree]. */
    data class NavigationResult(
        val outcome: NavigationOutcome = NavigationOutcome.NAVIGATED,
        /** Re-edit text for a user-message target (goes to the editor only when empty). */
        val editorText: String? = null,
        val cancelled: Boolean = false,
        val aborted: Boolean = false
    )

    /**
     * Navigate to a different node in the session tree, staying in the same
     * session (unlike fork). A session [abort] returns an aborted result;
     * cancellation of the caller propagates.
     *
     * A user-message target re-edits instead of moving the leaf onto it:
     * the leaf moves to the target's parent (or root) and the text is
     * returned as [NavigationResult.editorText]
     * ([NavigationOutcome.RE_EDIT]), including when the prompt is the
     * current leaf. A non-user target already at the leaf is a no-op.
     *
     * @throws SessionBusyException when a prompt cycle, prompt preflight,
     *   compaction, or another navigation is running.
     * @throws IllegalArgumentException when [targetId] does not exist.
     */
    suspend fun navigateTree(targetId: String): NavigationResult {
        val parentJob = currentCoroutineContext()[Job]
        val controller = synchronized(lock) {
            ensureAcceptingWork()
            if (agentRunActive || promptPreflightCount > 0) {
                throw SessionBusyException(
                    "Wait for the current response to finish before navigating the session tree."
                )
            }
            if (isCompacting) {
                throw SessionBusyException(
                    "Wait for the current compaction or tree navigation to finish before " +
                        "navigating the session tree."
                )
            }
            Job(parentJob).also { navigationJob = it }
        }

        try {
            return withContext(controller) { navigateTreeBody(targetId) }
        } catch (e: CancellationException) {
            // Caller cancellation propagates; session abort only cancels the child job.
            currentCoroutineContext().ensureActive()
            return NavigationResult(cancelled = true, aborted = true)
        } finally {
            navigationJob = null
            // withContext treats the controller as the block's parent job;
            // complete it so it does not outlive the caller.
            controller.complete()
            resolveIdleWaitIfIdle()
        }
    }

    private suspend fun navigateTreeBody(targetId: String): NavigationResult {
        val oldLeafId = manager.getLeafId()
        val targetEntry = manager.getEntry(targetId)
            ?: throw IllegalArgumentException("Entry $targetId not found")
        val userMessage = (targetEntry as? MessageEntry)?.message as? UserMessage
        val newLeafId = if (userMessage != null) targetEntry.parentId else targetId
        if (targetId == oldLeafId && newLeafId == targetId) {
            return NavigationResult(outcome = NavigationOutcome.NO_OP)
        }
        val editorText = userMessage?.let { contentText(it.content, "") }

        if (newLeafId == null) {
            manager.resetLeaf()
        } else {
            manager.branch(newLeafId)
        }

        restoreTranscript(manager.buildSessionProjection())
        // pi's _restoreToolsFromTranscript: the target's transcript
        // declares the loadout at that point in the tree.
        restoreToolsFromTranscript()

        return NavigationResult(
            outcome = if (userMessage != null) {
                NavigationOutcome.RE_EDIT
            } else {
                NavigationOutcome.NAVIGATED
            },
            editorText = editorText
        )
    }

    /**
     * pi's _handleAgentEvent: re-emit the loop event to [events] first —
     * computing [AgentEvent.AgentEnd.willRetry] on the re-emission — then
     * run session-level tracking: message persistence and
     * last-assistant-message capture for post-run handling. Listeners thus
     * hear `message_end` even when the subsequent append fails, and the
     * success `auto_retry_end` follows the triggering `message_end`.
     *
     * A user message starting delivery is first removed from the pending-
     * queue mirrors (steering checked first, exact text match) and the
     * emptied queue announced — before the message_start is re-emitted, so
     * the UI sees the updated queue state (pi's order).
     */
    private suspend fun processEvent(event: AgentEvent) {
        // An abort requested while the run was starting, e.g. during the
        // pre-prompt compaction, stops it here: agent_start is emitted before
        // the first request, with the run's job already published.
        if (event is AgentEvent.AgentStart && agentRunAbortRequested) agent.abort()
        when (event) {
            is AgentEvent.MessageStart -> {
                val userMessage = event.message as? UserMessage
                if (userMessage != null) {
                    // A user message starting a turn also clears the one-shot
                    // overflow recovery budget.
                    overflowRecoveryAttempted = false
                    var update: AgentEvent.QueueUpdate? = null
                    val messageText = contentText(userMessage.content, "")
                    if (messageText.isNotEmpty()) {
                        synchronized(lock) {
                            val steeringIndex = steeringMessages.indexOfFirst { it == messageText }
                            if (steeringIndex != -1) {
                                steeringMessages.removeAt(steeringIndex)
                            } else {
                                val followUpIndex = followUpMessages.indexOfFirst {
                                    it ==
                                        messageText
                                }
                                if (followUpIndex == -1) return@synchronized
                                followUpMessages.removeAt(followUpIndex)
                            }
                            update = queueUpdateSnapshot()
                        }
                    }
                    update?.let { _events.emit(it) }
                }
            }

            else -> Unit
        }
        _events.emit(
            if (event is AgentEvent.AgentEnd) {
                event.copy(willRetry = willRetryAfterAgentEnd(event))
            } else {
                event
            }
        )
        if (event is AgentEvent.MessageEnd) {
            // The tree is the persistence unit and is append-only, so
            // messages later removed from agent state (auto-retry,
            // overflow recovery) stay in history. A storage failure here
            // fails the run (pi parity).
            val entryId = manager.appendMessage(event.message)
            synchronized(lock) { entryIdsByMessage[event.message] = entryId }
            val assistant = event.message as? AssistantMessage ?: return
            lastAssistantMessage = assistant
            if (assistant.stopReason != StopReason.ERROR &&
                assistant.stopReason != StopReason.LENGTH
            ) {
                overflowRecoveryAttempted = false
            }
            // Reset the retry counter at the successful message's
            // completion, not at post-run.
            if (assistant.stopReason != StopReason.ERROR && retryAttempt > 0) {
                _events.emit(AgentEvent.AutoRetryEnd(success = true, attempt = retryAttempt))
                retryAttempt = 0
            }
        }
    }

    /**
     * pi's _willRetryAfterAgentEnd: abort-aware, retry-budget-aware, and
     * last-assistant-retryability-aware prediction of whether the session
     * will continue the run after this `agent_end`.
     */
    private fun willRetryAfterAgentEnd(event: AgentEvent.AgentEnd): Boolean {
        if (agentRunAbortRequested) return false
        val settings = settingsManager.getRetrySettings()
        if (!settings.enabled || retryAttempt >= settings.maxRetries) {
            return false
        }
        val lastAssistant = event.messages.lastOrNull {
            it is AssistantMessage
        } as AssistantMessage?
        return lastAssistant != null && isRetryableError(lastAssistant)
    }

    // ---- post-run handling ----

    /**
     * pi's _handlePostAgentRun: consumes [lastAssistantMessage]; when the
     * final assistant message is a retryable error and the retry can be
     * prepared, returns true so the caller continues the agent. Otherwise,
     * when the run still errored after retries, emits `auto_retry_end{success:false}`
     * with the final error and resets the counter, then dispatches automatic
     * compaction. Every phase consults [agentRunAbortRequested] at pi's
     * checkpoints, so an abort landing after `agent_end` skips retry and
     * compaction entirely.
     */
    private suspend fun handlePostAgentRun(): Boolean {
        val msg = lastAssistantMessage
        lastAssistantMessage = null

        if (agentRunAbortRequested) {
            finishCancelledRetry()
            return false
        }
        if (msg == null) return agent.hasQueuedMessages()

        if (isRetryableError(msg) && prepareRetry(msg)) {
            if (agentRunAbortRequested) finishCancelledRetry()
            return !agentRunAbortRequested
        }
        if (agentRunAbortRequested) {
            finishCancelledRetry()
            return false
        }

        if (msg.stopReason == StopReason.ERROR && retryAttempt > 0) {
            _events.emit(
                AgentEvent.AutoRetryEnd(
                    success = false,
                    attempt = retryAttempt,
                    finalError = msg.errorMessage
                )
            )
            retryAttempt = 0
        }

        if (checkCompaction(msg)) {
            return !agentRunAbortRequested
        }

        // The agent loop drains both queues before emitting agent_end. Any
        // messages here were queued while the post-run phases ran (or during
        // the run's tail) and need a continuation, which continueRun()
        // delivers from whichever queue holds them.
        return !agentRunAbortRequested && agent.hasQueuedMessages()
    }

    // ---- automatic compaction ----

    private fun cachedEntryId(message: Message): String? =
        synchronized(lock) { entryIdsByMessage[message] }

    /** Map a message object, including a projected copy, to its source entry id. */
    private fun findPersistedMessageEntryId(message: Message): String? {
        cachedEntryId(message)?.let { return it }
        for (entry in manager.getBranch().asReversed()) {
            if (entry is MessageEntry && entry.message === message) return entry.id
        }

        var messageIndex = agent.state.value.messages.indexOfFirst { it === message }
        if (messageIndex < 0) return null
        for (entry in manager.buildSessionProjection().entries) {
            if (messageIndex < entry.messages.size) {
                synchronized(lock) { entryIdsByMessage[message] = entry.sourceEntry.id }
                return entry.sourceEntry.id
            }
            messageIndex -= entry.messages.size
        }
        return null
    }

    /**
     * Persistently omit a failed attempt and its tool results from model
     * context. Results are found in the projected context, so the pair stays
     * together whether the attempt comes from the current run or a resumed
     * session. An unpaired result fails the next request (#11227).
     */
    private suspend fun omitRecoveryAttempt(message: AssistantMessage) {
        val toolCallIds = message.content
            .filterIsInstance<ToolCall>()
            .map { it.id }
            .toSet()
        // A context edit replaces the projected copy, so match it by source
        // entry as well.
        val entryId = findPersistedMessageEntryId(message)
        val messages = agent.state.value.messages
        val index = messages.indexOfFirst { candidate ->
            candidate === message || (entryId != null && cachedEntryId(candidate) == entryId)
        }
        val toolResults = mutableListOf<Message>()
        for (candidate in if (index < 0) emptyList() else messages.drop(index + 1)) {
            if (candidate is AssistantMessage) break
            if (candidate is ToolResultMessage && candidate.toolCallId in toolCallIds) {
                toolResults.add(candidate)
            }
        }
        val targets = listOf<Message>(message) + toolResults
        val targetIds = targets.map(::findPersistedMessageEntryId)
        val unresolvedProjectedTarget = targets.withIndex().any { (targetIndex, target) ->
            targetIds[targetIndex] == null && messages.any { it === target }
        }
        if (unresolvedProjectedTarget) {
            throw IllegalStateException(
                "Cannot persist recovery omission because a projected message has no source entry"
            )
        }
        for (targetId in targetIds) {
            if (targetId == null) continue
            val editId = manager.appendContextEdit(targetId, null)
            manager.getEntry(editId)?.let { _events.emit(AgentEvent.EntryAppended(it)) }
        }
        refreshFinalizedContext()
    }

    internal fun restoreTranscript(projection: SessionProjection) {
        installTranscript(projection, agent::replaceTranscript)
    }

    private fun refreshFinalizedContext(): SessionProjection =
        manager.buildSessionProjection().also { installTranscript(it, agent::setMessages) }

    private fun installTranscript(
        projection: SessionProjection,
        replaceMessages: (List<Message>) -> Unit
    ) = synchronized(lock) {
        // Publish provenance before notifying state observers. StateFlow retains
        // the old instances if the entire transcript compares equal.
        val previous = agent.state.value.messages
        val messages = (if (previous == projection.messages) previous else projection.messages)
            .iterator()
        entryIdsByMessage.clear()
        for (entry in projection.entries) {
            repeat(entry.messages.size) {
                entryIdsByMessage[messages.next()] = entry.sourceEntry.id
            }
        }
        replaceMessages(projection.messages)
    }

    /**
     * Dispatch automatic compaction after a run.
     *
     * Cases: (1) overflow with retry — a context-overflow error or
     * recoverable length stop is removed from agent state, compacted, and
     * the turn retried once; (2) overflow without retry — a successful
     * response exceeded the context window; (3) threshold — direct or
     * estimated context usage crossed the configured threshold. Cases 2 and
     * 3 compact without retry.
     *
     * @return Whether the post-run loop should continue the agent (overflow
     *   recovery).
     */
    internal suspend fun checkCompaction(
        assistantMessage: AssistantMessage,
        skipAbortedCheck: Boolean = true
    ): Boolean {
        val compactionSettings = settingsManager.getCompactionSettings(model)
        if (!compactionSettings.enabled) return false

        // Skip if message was aborted (user cancelled) - unless the pre-prompt
        // check asked for aborted messages too.
        if (skipAbortedCheck && assistantMessage.stopReason == StopReason.ABORTED) return false

        if (models == null) return false

        val contextWindow = model.contextWindow

        // Skip overflow checks when the message came from a different model:
        // an overflow error from a model the user switched away from must
        // not compact for the new model.
        val sameModel =
            assistantMessage.provider == model.provider && assistantMessage.model == model.id

        // Skip when this assistant message predates the latest compaction
        // boundary: stale pre-compaction usage/errors must not retrigger
        // compaction on the first prompt after one just finished.
        val compactionEntry = getLatestCompactionEntry(manager.getBranch())
        if (compactionEntry != null && assistantMessage.timestamp <= compactionEntry.timestamp) {
            return false
        }

        // Cases 1 and 2: context overflow. The projection decides whether
        // this attempt's usage still describes the context; edits after it
        // invalidate window-based detection, while an explicit overflow error
        // remains recoverable only while the attempt itself is still retained.
        val projection = manager.buildSessionProjection()
        val branch = manager.getBranch()
        val assistantEntryId = findPersistedMessageEntryId(assistantMessage)
        val assistantIsProjected = assistantEntryId == null ||
            projection.entries.any { entry ->
                entry.sourceEntry.id == assistantEntryId &&
                    entry.messages.any { it.role == MessageRole.ASSISTANT }
            }
        val assistantIndex =
            if (assistantEntryId != null) {
                branch.indexOfFirst { it.id == assistantEntryId }
            } else {
                -1
            }
        val entriesAfterAssistant = if (assistantIndex < 0) {
            emptyList()
        } else {
            branch.subList(assistantIndex + 1, branch.size)
        }
        val hasPostAssistantContextEdit =
            entriesAfterAssistant.any { it is ContextEditEntry }
        val latestAssistantEdit = entriesAfterAssistant
            .filterIsInstance<ContextEditEntry>()
            .lastOrNull { it.targetId == assistantEntryId }
        val assistantRetainedForExplicitRecovery = assistantEntryId == null ||
            (
                entriesAfterAssistant.none { it is CompactionEntry } &&
                    (latestAssistantEdit == null || latestAssistantEdit.replacement != null)
                )
        val assistantUsageMatchesProjection =
            assistantIsProjected && !hasPostAssistantContextEdit
        val explicitOverflow =
            assistantMessage.stopReason == StopReason.ERROR && isContextOverflow(assistantMessage)
        val contextOverflow = sameModel &&
            (
                (explicitOverflow && assistantRetainedForExplicitRecovery) ||
                    (
                        assistantUsageMatchesProjection &&
                            isContextOverflow(assistantMessage, contextWindow)
                        )
                )
        val recoverableLength =
            sameModel && assistantIsProjected &&
                isRecoverableLength(assistantMessage, model.maxTokens)
        if (contextOverflow || recoverableLength) {
            val willRetry = assistantMessage.stopReason != StopReason.STOP

            // Case 2: the response completed successfully. Compact, but do
            // not retry — agent.continue() cannot continue from a completed
            // assistant response.
            if (!willRetry) {
                return runAutoCompaction(AgentEvent.CompactionReason.OVERFLOW, willRetry = false)
            }

            if (overflowRecoveryAttempted) {
                _events.emit(
                    AgentEvent.CompactionEnd(
                        reason = AgentEvent.CompactionReason.OVERFLOW,
                        aborted = false,
                        willRetry = false,
                        errorMessage = if (contextOverflow) {
                            OVERFLOW_RECOVERY_FAILED
                        } else {
                            TRUNCATED_RECOVERY_FAILED
                        }
                    )
                )
                return false
            }

            // Case 1: remove the failed or truncated message and the tool
            // results answering its calls from agent state, compact, and
            // retry once. The pair stays together whether the attempt comes
            // from this run or a resumed session; an unpaired result would
            // fail every later request.
            overflowRecoveryAttempted = true
            omitRecoveryAttempt(assistantMessage)
            return runAutoCompaction(AgentEvent.CompactionReason.OVERFLOW, willRetry)
        }

        // Case 3: threshold compaction without retry. With context edits
        // the projection decides both content and trustworthy usage; otherwise
        // error or all-zero usage estimates from message sizes, and usage-backed
        // estimates additionally verify the usage source is post-compaction
        // (kept pre-compaction messages carry stale, larger usage).
        val hasContextEdits =
            projection.entries.any { it.sourceEntry is ContextEditEntry }
        val directContextTokens = calculateContextTokens(assistantMessage.usage)
        val contextTokens: Int
        if (hasContextEdits) {
            contextTokens = estimateProjectedContextTokens(projection, branch).tokens
        } else if (assistantMessage.stopReason == StopReason.ERROR || directContextTokens == 0) {
            val messages = agent.state.value.messages
            val estimate = estimateContextTokens(messages)
            if (estimate.lastUsageIndex != null) {
                val usageMsg = messages[estimate.lastUsageIndex!!]
                if (
                    compactionEntry != null &&
                    usageMsg is AssistantMessage &&
                    usageMsg.timestamp <= compactionEntry.timestamp
                ) {
                    return false
                }
            }
            contextTokens = estimate.tokens
        } else {
            contextTokens = directContextTokens
        }
        if (shouldCompact(contextTokens, contextWindow, compactionSettings)) {
            return runAutoCompaction(AgentEvent.CompactionReason.THRESHOLD, willRetry = false)
        }
        return false
    }

    /**
     * Execute threshold or overflow compaction (pi's _runAutoCompaction).
     *
     * Divergence: pi signals abort through a dedicated auto-compaction
     * AbortController; here the in-cycle path (the post-run continuation or
     * the mid-run hook) is cancelled through the prompt job it lives in —
     * plain cancellation, with the aborted `compaction_end` emitted under
     * [NonCancellable] before rethrowing — and the pre-prompt preflight
     * path runs under its own tracked job (see [runPrePromptCompaction] for
     * where that rethrow lands).
     *
     * @return Whether the post-run loop should continue the agent.
     */
    private suspend fun runAutoCompaction(
        reason: AgentEvent.CompactionReason,
        willRetry: Boolean
    ): Boolean {
        if (models == null) return false
        val pathEntries = manager.getBranch()
        val preparation = when (
            val outcome = prepareCompaction(
                pathEntries,
                settingsManager.getCompactionSettings(model)
            )
        ) {
            is CompactionOutcome.Err -> return false
            is CompactionOutcome.Ok -> outcome.value ?: return false
        }
        // pi registers its abort controller before emitting compaction_start
        // so a concurrent navigation observes the in-progress marker; like
        // pi, the marker is cleared only after the `compaction_end`
        // emission (in the finally).
        autoCompactionInProgress = true
        try {
            _events.emit(AgentEvent.CompactionStart(reason))
            val run =
                runCompactionCore(reason, willRetry, customInstructions = null, preparation) {}
            if (run !is CompactionRunResult.Success) {
                if (run is CompactionRunResult.Failure && !run.aborted) {
                    _events.emit(
                        AgentEvent.CompactionEnd(
                            reason = reason,
                            aborted = false,
                            willRetry = false,
                            errorMessage = compactionFailureMessage(reason, run.error)
                        )
                    )
                }
                return false
            }
        } finally {
            autoCompactionInProgress = false
        }

        if (willRetry) {
            return true
        }

        // Auto-compaction can complete while follow-up/steering/custom
        // messages are waiting. Continue once so queued messages are
        // delivered.
        return agent.hasQueuedMessages()
    }

    private sealed interface CompactionRunResult {
        data class Success(val result: AgentEvent.CompactionResult) : CompactionRunResult

        /** [aborted] failures already had their `compaction_end` emitted; others did not. */
        data class Failure(val aborted: Boolean, val error: String?) : CompactionRunResult
    }

    /**
     * Shared compaction machinery for the automatic and manual paths (pi's
     * `_runDefaultCompaction` callers): streams the summary, appends the
     * compaction entry, rebuilds the transcript, and emits the success
     * `compaction_end`. [clearInProgress] runs immediately before every
     * emitted `compaction_end` — pi's manual path exposes idle state before
     * notifying `compaction_end` listeners, while the automatic path clears
     * only afterwards; the no-op/auto split lives with the callers.
     * Failures are returned unemitted so each caller formats its own failure
     * event. Cancellation emits the terminal event for the actual commit
     * outcome under [NonCancellable], then rethrows.
     */
    private suspend fun runCompactionCore(
        reason: AgentEvent.CompactionReason,
        willRetry: Boolean,
        customInstructions: String?,
        preparation: CompactionPreparation,
        clearInProgress: () -> Unit
    ): CompactionRunResult {
        val summarizationModels = models!!
        var committed: AgentEvent.CompactionResult? = null
        try {
            val compactResult = when (
                val outcome = compact(
                    preparation,
                    summarizationModels,
                    model,
                    customInstructions = customInstructions,
                    // The summary request reasons at the level the user
                    // selected, when the summarization model supports it.
                    thinkingLevel = agent.thinkingLevel,
                    retry = retryPolicy(),
                    callbacks = summarizationRetryCallbacks(
                        AgentEvent.SummarizationSource(reason)
                    ),
                    clock = clock
                )
            ) {
                is CompactionOutcome.Err -> {
                    val raw = outcome.error.message ?: "compaction failed"
                    if (outcome.error.code == CompactionErrorCode.ABORTED) {
                        clearInProgress()
                        _events.emit(
                            AgentEvent.CompactionEnd(
                                reason = reason,
                                aborted = true,
                                willRetry = false
                            )
                        )
                        return CompactionRunResult.Failure(aborted = true, error = null)
                    }
                    return CompactionRunResult.Failure(aborted = false, error = raw)
                }

                is CompactionOutcome.Ok -> outcome.value
            }

            manager.appendCompaction(
                summary = compactResult.summary,
                firstKeptEntryId = compactResult.firstKeptEntryId,
                tokensBefore = compactResult.tokensBefore,
                usage = compactResult.usage
            ) {
                // A cancelled dispatcher return can hide the successful append, so
                // install the projection in the commit section, not after the return.
                val projection = refreshFinalizedContext()
                committed = AgentEvent.CompactionResult(
                    summary = compactResult.summary,
                    tokensBefore = compactResult.tokensBefore,
                    estimatedTokensAfter = projection.messages.sumOf { estimateTokens(it) },
                    usage = compactResult.usage
                )
            }
        } catch (e: CancellationException) {
            emitCompactionCompletion(reason, committed, willRetry, clearInProgress)
            throw e
        } catch (e: Exception) {
            return CompactionRunResult.Failure(
                aborted = false,
                error =
                    e.message ?: "compaction failed"
            )
        }

        val result = checkNotNull(committed)
        emitCompactionCompletion(reason, result, willRetry, clearInProgress)
        currentCoroutineContext().ensureActive()
        return CompactionRunResult.Success(result)
    }

    private suspend fun emitCompactionCompletion(
        reason: AgentEvent.CompactionReason,
        result: AgentEvent.CompactionResult?,
        willRetry: Boolean,
        clearInProgress: () -> Unit
    ) = withContext(NonCancellable) {
        clearInProgress()
        _events.emit(
            AgentEvent.CompactionEnd(
                reason = reason,
                result = result,
                aborted = result == null,
                willRetry = result != null && willRetry
            )
        )
    }

    /**
     * Manually compact the session context (pi's compact: the `/compact`
     * entry point). Aborts the current agent operation first — including an
     * in-flight navigation — and awaits idle. Manual compaction never retries
     * or continues the interrupted agent turn.
     *
     * Divergence: pi signals manual-compaction abort through an
     * AbortController; here the body runs under a tracked child job so a
     * session [abort] (or a second compact) cancels it, with cancellation
     * rethrown as in the rest of the port.
     *
     * @throws IllegalStateException when no provider stack is configured, the
     *   branch is already compacted or too small to compact, or compaction
     *   fails — after the failure `compaction_end` is emitted.
     */
    suspend fun compact(customInstructions: String? = null): AgentEvent.CompactionResult {
        abort()
        val parentJob = currentCoroutineContext()[Job]
        val controller = synchronized(lock) {
            ensureAcceptingWork()
            Job(parentJob).also { manualCompactionJob = it }
        }
        val clearInProgress = {
            synchronized(lock) {
                if (manualCompactionJob === controller) manualCompactionJob = null
            }
            resolveIdleWaitIfIdle()
        }
        try {
            return withContext(controller) { compactBody(customInstructions, clearInProgress) }
        } finally {
            clearInProgress()
            // withContext treats the controller as the block's parent job;
            // complete it so it does not outlive the caller.
            controller.complete()
        }
    }

    private suspend fun compactBody(
        customInstructions: String?,
        clearInProgress: () -> Unit
    ): AgentEvent.CompactionResult {
        try {
            _events.emit(AgentEvent.CompactionStart(AgentEvent.CompactionReason.MANUAL))

            val preparation = try {
                if (models == null) {
                    throw IllegalStateException(formatNoModelSelectedMessage())
                }
                val pathEntries = manager.getBranch()
                when (
                    val outcome =
                        prepareCompaction(pathEntries, settingsManager.getCompactionSettings(model))
                ) {
                    is CompactionOutcome.Err ->
                        throw IllegalStateException(outcome.error.message ?: "compaction failed")

                    is CompactionOutcome.Ok -> outcome.value
                } ?: run {
                    val lastEntry = pathEntries.lastOrNull()
                    if (lastEntry is CompactionEntry) {
                        throw IllegalStateException("Already compacted")
                    }
                    throw IllegalStateException("Nothing to compact (session too small)")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                clearInProgress()
                _events.emit(
                    AgentEvent.CompactionEnd(
                        reason = AgentEvent.CompactionReason.MANUAL,
                        aborted = false,
                        willRetry = false,
                        errorMessage = "Compaction failed: ${e.message}"
                    )
                )
                throw e
            }

            return when (
                val run = runCompactionCore(
                    AgentEvent.CompactionReason.MANUAL,
                    willRetry = false,
                    customInstructions,
                    preparation,
                    clearInProgress
                )
            ) {
                is CompactionRunResult.Success -> run.result

                is CompactionRunResult.Failure -> {
                    if (!run.aborted) {
                        clearInProgress()
                        _events.emit(
                            AgentEvent.CompactionEnd(
                                reason = AgentEvent.CompactionReason.MANUAL,
                                aborted = false,
                                willRetry = false,
                                errorMessage = "Compaction failed: ${run.error}"
                            )
                        )
                    }
                    throw IllegalStateException(run.error ?: "Compaction cancelled")
                }
            }
        } finally {
            clearInProgress()
        }
    }

    /** Live retry policy for agent backoff and the summarization calls. */
    private fun retryPolicy(): RetryPolicy {
        val settings = settingsManager.getRetrySettings()
        return RetryPolicy(
            enabled = settings.enabled,
            maxRetries = settings.maxRetries,
            baseDelayMs = settings.baseDelayMs,
            maxAgentDelayMs = settings.maxAgentDelayMs
        )
    }

    /**
     * Retry callbacks for the summary LLM calls: shared schedule/finish
     * events plus the per-source attempt-start event.
     */
    private fun summarizationRetryCallbacks(
        source: AgentEvent.SummarizationSource
    ): RetryCallbacks = RetryCallbacks(
        onRetryScheduled = { attempt, maxAttempts, delayMs, errorMessage ->
            _events.emit(
                AgentEvent.SummarizationRetryScheduled(
                    attempt,
                    maxAttempts,
                    delayMs,
                    errorMessage
                )
            )
        },
        onRetryAttemptStart = {
            _events.emit(AgentEvent.SummarizationRetryAttemptStart(source))
        },
        onRetryFinished = { _, _, _ ->
            _events.emit(AgentEvent.SummarizationRetryFinished)
        }
    )

    private fun compactionFailureMessage(
        reason: AgentEvent.CompactionReason,
        message: String?
    ): String = if (reason == AgentEvent.CompactionReason.OVERFLOW) {
        "Context overflow recovery failed: $message"
    } else {
        "Auto-compaction failed: $message"
    }

    /**
     * Context overflow errors are not retryable (compaction's job); every
     * other retryable assistant error is. Overflow classification sizes the
     * message by its own model's context window, falling back to the live
     * model (pi's _modelForMessage).
     */
    private fun isRetryableError(message: AssistantMessage): Boolean {
        val contextWindow = (modelForMessage(message) ?: model).contextWindow
        if (isContextOverflow(message, contextWindow)) return false
        return retryClassifier.isRetryableAssistantError(message)
    }

    /** pi's _modelForMessage: the live model when it produced [message], else nothing to size it by. */
    private fun modelForMessage(message: AssistantMessage): Model? =
        model.takeIf { it.provider == message.provider && it.id == message.model }

    /**
     * pi's _finishCancelledRetry: terminal retry event for an aborted run;
     * a no-op when no attempt is outstanding. Emitted under [NonCancellable]
     * — the caller is cancelled.
     */
    private suspend fun finishCancelledRetry() {
        if (retryAttempt == 0) return
        val attempt = retryAttempt
        retryAttempt = 0
        withContext(NonCancellable) {
            _events.emit(
                AgentEvent.AutoRetryEnd(
                    success = false,
                    attempt = attempt,
                    finalError = RETRY_CANCELLED
                )
            )
        }
    }

    /**
     * Prepare a retry of [message] with exponential backoff. Returns true
     * when the caller should continue the agent.
     *
     * Divergence: pi sleeps through a dedicated retry AbortController; here
     * abort is plain cancellation of the prompt coroutine, so the sleep's
     * [CancellationException] is caught to emit the terminal
     * `auto_retry_end{success:false, "Retry cancelled"}` under
     * [NonCancellable] before rethrowing.
     */
    private suspend fun prepareRetry(message: AssistantMessage): Boolean {
        val policy = retryPolicy()
        if (!policy.enabled) return false

        retryAttempt++
        if (retryAttempt > policy.maxRetries) {
            // Preserve the completed attempt count so post-run handling can
            // emit the final failure.
            retryAttempt--
            return false
        }

        // pi's retryDelayMs caps the exponential backoff.
        val delayMs = retryDelayMs(policy, retryAttempt)

        _events.emit(
            AgentEvent.AutoRetryStart(
                attempt = retryAttempt,
                maxAttempts = policy.maxRetries,
                delayMs = delayMs,
                errorMessage = message.errorMessage ?: "Unknown error"
            )
        )

        // Keep the failed attempt in raw history while durably omitting it
        // from model projection.
        omitRecoveryAttempt(message)

        try {
            sleep(delayMs)
        } catch (e: CancellationException) {
            finishCancelledRetry()
            throw e
        }

        return true
    }

    private companion object {
        /** Bounded emit buffer decoupling slow external collectors from the prompt loop. */
        const val EVENT_BUFFER_CAPACITY = 64

        const val RETRY_CANCELLED = "Retry cancelled"

        const val COMPACTION_IN_PROGRESS =
            "Cannot submit a prompt while compaction is in progress. Wait for compaction to finish and retry."

        const val OVERFLOW_RECOVERY_FAILED =
            "Context overflow recovery failed after one compact-and-retry attempt. Try reducing context or switching to a larger-context model."
        const val TRUNCATED_RECOVERY_FAILED =
            "Truncated response recovery failed after one compact-and-retry attempt."
    }
}
