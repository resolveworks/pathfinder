package works.resolve.pathfinder.ui.chat

import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mikepenz.markdown.model.State
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import works.resolve.pathfinder.LoginProcessGuard
import works.resolve.pathfinder.R
import works.resolve.pathfinder.agent.AgentState
import works.resolve.pathfinder.ai.AssistantMessage
import works.resolve.pathfinder.ai.Message
import works.resolve.pathfinder.ai.Model
import works.resolve.pathfinder.ai.ModelThinkingLevel
import works.resolve.pathfinder.ai.TextContent
import works.resolve.pathfinder.ai.ThinkingContent
import works.resolve.pathfinder.ai.auth.AuthMethodInfo
import works.resolve.pathfinder.ai.auth.ProviderAuthService
import works.resolve.pathfinder.ai.auth.oauth.AppForegroundGate
import works.resolve.pathfinder.ai.getSupportedThinkingLevels
import works.resolve.pathfinder.ai.providers.AuthPrompt
import works.resolve.pathfinder.ai.providers.ProviderCatalog
import works.resolve.pathfinder.ai.utils.trimJsWhitespace
import works.resolve.pathfinder.codingagent.core.AgentSession
import works.resolve.pathfinder.codingagent.core.CreateAgentSessionResult
import works.resolve.pathfinder.codingagent.core.ReadonlySessionManager
import works.resolve.pathfinder.codingagent.core.SessionError
import works.resolve.pathfinder.codingagent.core.SettingsManager
import works.resolve.pathfinder.codingagent.core.exportSessionToJsonl
import works.resolve.pathfinder.data.conversations.ConversationRepository
import works.resolve.pathfinder.data.conversations.LiveConversation
import works.resolve.pathfinder.data.settings.SettingsRepository
import works.resolve.pathfinder.tools.websearch.SearchProviderService
import works.resolve.pathfinder.tools.websearch.WebSearchTool

/**
 * Projects the selected conversation and configuration into [ChatUiState].
 * Only the streaming row observes the per-chunk [streamingState].
 *
 * Navigation is state, not effects: intents that complete configuration set
 * [ChatUiState.startKey] (and bump [ChatUiState.navigationEpoch]) atomically
 * with the rest of the state, and the UI layer resets its Nav3 back stack to
 * [ChatUiState.startKey] whenever either field changes.
 */
class ChatViewModel(
    private val settingsStore: SettingsRepository,
    /** Shared process-wide settings manager: the only writer of runtime settings fields. */
    private val settingsManager: SettingsManager,
    private val catalog: ProviderCatalog,
    private val authService: ProviderAuthService,
    private val conversations: ConversationRepository,
    /** Disposable cache where pi-style exports are staged before sharing. */
    private val shareCacheDir: File,
    private val sessionIoDispatcher: CoroutineDispatcher = Dispatchers.IO,
    /** Process-wide scope for teardown work that must outlive this ViewModel. */
    private val processScope: CoroutineScope,
    /** Resolves a provider/model pair to the effective request model; throwing input is surfaced as a safe unknown-model error. */
    private val modelResolver: (providerId: String, modelId: String) -> Model,
    /**
     * Process-wide foreground state (Android platform glue; pi has no
     * foreground concept), driven from MainActivity lifecycle; the OAuth
     * flows gate loopback waits and network work on it.
     */
    private val appForegroundGate: AppForegroundGate,
    /** Keeps the process in the foreground-service state for an OAuth login's browser leg. */
    private val loginProcessGuard: LoginProcessGuard,
    private val searchProviderService: SearchProviderService,
    webSearchTools: Map<String, WebSearchTool>,
    /** The built-in persona; shown by the editor while no custom prompt is stored. */
    private val defaultSystemPrompt: String,
    /** Where bulk transcript parses run; the test harness keeps them on virtual time. */
    private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default
) : ViewModel() {

    private val _uiState = MutableStateFlow(ChatUiState(defaultSystemPrompt = defaultSystemPrompt))

    /**
     * Per-chunk streaming projection (see [StreamingUiState]): a StateFlow
     * conflates like the old whole-state republish did, and only the
     * transcript content observes it, so a token updates the streaming row
     * alone.
     */
    private val _streamingState = MutableStateFlow(StreamingUiState())

    val streamingState: StateFlow<StreamingUiState> = _streamingState.asStateFlow()

    /** Staged export files awaiting the system share sheet (one-shot view effect). */
    private val _shareRequests = MutableSharedFlow<File>()

    val shareRequests: SharedFlow<File> = _shareRequests.asSharedFlow()

    private val loginController = ProviderLoginController(
        scope = viewModelScope,
        authService = authService,
        getDeviceId = settingsStore::deviceId,
        loginProcessGuard = loginProcessGuard,
        onLoginSucceeded = { onCredentialStored() },
        onLoginFailed = { setError(UiString(R.string.error_auth_login)) }
    )

    private val providerCredentials = ProviderCredentialsController(
        viewModelScope,
        catalog,
        authService,
        loginController::busy,
        ::onCredentialStored,
        ::onProviderAvailabilityChanged,
        ::setError
    )

    private val modelSettings = ModelSettingsController(
        viewModelScope,
        settingsManager,
        catalog,
        modelResolver,
        { agent },
        { providerCredentials.state.value.modelOptions },
        providerCredentials::availableModels,
        ::reprojectTreeRows,
        ::setError,
        ::setWarning
    )

    private val searchProviders = SearchProviderController(
        scope = viewModelScope,
        service = searchProviderService,
        toolsByProvider = webSearchTools,
        onError = { message, cause -> setError(message, cause) }
    )

    private val sessionSearch = SessionSearchController()

    val uiState: StateFlow<ChatUiState> =
        combine(
            combine(
                _uiState,
                loginController.flow,
                searchProviders.state,
                sessionSearch.state
            ) { base, authFlow, searchProviders, sessionSearch ->
                base.copy(
                    authFlow = authFlow,
                    searchProviderOptions = searchProviders.options,
                    activeSearchProviderId = searchProviders.activeProviderId,
                    sessionSearchQuery = sessionSearch.query,
                    sessionSearchResults = sessionSearch.results
                )
            },
            providerCredentials.state,
            modelSettings.state
        ) { base, credentials, modelSettings ->
            base.copy(
                providerOptions = credentials.providerOptions,
                modelOptions = credentials.modelOptions,
                defaultModel = modelSettings.defaultModel,
                defaultThinkingLevel = modelSettings.defaultThinkingLevel,
                enabledModels = modelSettings.enabledModels,
                scopedModelKeys = modelSettings.scopedModelKeys
            )
        }
            .stateIn(viewModelScope, SharingStarted.Eagerly, _uiState.value)

    /**
     * Runtime model settings (startup default, thinking default, model
     * scope) live on the shared [settingsManager]; the running model lives
     * on the bound [AgentSession] — its branch fold at load,
     * [ModelSettingsController.selectModel] thereafter. App-owned values (active session id,
     * show-thinking, system prompt) flow through [settingsStore].
     */
    private var conversation: LiveConversation? = null
    private val agent: AgentSession? get() = conversation?.agent
    private var observation: Job? = null

    /** Read view over the bound session's tree (pi's ReadonlySessionManager); null while none is bound. */
    private val activeSession: ReadonlySessionManager?
        get() = agent?.sessionManager

    /** Agent transcript and pending executions used for the latest transcript projection. */
    private var observedAgentMessages: List<Message>? = null
    private var observedPendingToolCalls: Set<String> = emptySet()

    /** Agent model instance behind the latest [ChatUiState.selectedModel] projection. */
    private var observedAgentModel: Model? = null

    /** Transcript parse cache (see [TranscriptMarkdownCache]). */
    private var transcriptMarkdown = TranscriptMarkdownCache()

    /**
     * Unsent input per session, synced only at [adopt] boundaries:
     * the outgoing draft is stashed under its session, the incoming session's
     * draft is loaded. Divergence from pi, whose single process-global editor
     * survives session switches: drafts must stay with their conversation —
     * especially tree re-edit text, which belongs to the node it came from.
     */
    private val sessionDrafts = mutableMapOf<String, String>()
    private val reportedSessionWarnings = mutableSetOf<UiString>()

    private val initialization = viewModelScope.launch { initialize() }

    init {
        viewModelScope.launch {
            conversations.runs.collect { runs -> _uiState.update { it.copy(runs = runs) } }
        }
        viewModelScope.launch {
            conversations.summaries.collect { summaries ->
                if (summaries == null) return@collect
                _uiState.update {
                    it.copy(sessionSummaries = summaries, sessionSummariesLoaded = true)
                }
                sessionSearch.onSummariesChanged(summaries)
            }
        }
        viewModelScope.launch {
            searchProviders.state
                // A recreated screen must not disable live tools before credentials load.
                .filter { it.options.isNotEmpty() }
                .map { it.activeProviderId to it.activeConfigured }
                .distinctUntilChanged()
                .collect {
                    conversations.forEachLive { searchProviders.applyTo(it.agent) }
                }
        }
        // Prompt changes apply like pi's restart: rebuild the agent over the
        // same manager so the transcript replays and the next request records
        // a section-patch system message. The initial snapshot is already
        // applied when the session is created.
        viewModelScope.launch {
            settingsStore.settings
                .map { it.customPrompt }
                .distinctUntilChanged()
                .drop(1)
                .collect { recreateAgentForPromptChange() }
        }
    }

    // ---- intents ----

    fun onDraftChange(text: String) {
        _uiState.update { it.copy(draft = text) }
    }

    fun dismissSessionWarning(warning: UiString) {
        _uiState.update { it.copy(sessionWarnings = it.sessionWarnings - warning) }
    }

    fun dismissError() {
        conversation?.let(conversations::dismissFailure)
        _uiState.update { it.copy(error = null) }
    }

    /**
     * Switches the model for the next provider request and records the change
     * on the session branch, without changing the startup default or scope.
     */
    fun selectModel(providerId: String, modelId: String) {
        modelSettings.selectModel(providerId, modelId, persist = false)
    }

    fun saveStartupDefault(providerId: String, modelId: String) {
        modelSettings.selectModel(providerId, modelId, persist = true)
    }

    /**
     * Curates which models the picker offers (all of them while no scope
     * is stored); never touches the running model. A FULL selection
     * persists as the unset scope; an EMPTY selection persists as an empty
     * list (which behaves as no scope downstream), as in pi.
     */
    fun toggleModelScope(providerId: String, modelId: String, checked: Boolean) {
        modelSettings.toggleModelScope(providerId, modelId, checked)
    }

    /**
     * Switches the live session's thinking level for the next provider request.
     * To also persist the default, use [setThinkingLevelDefault].
     */
    fun selectThinkingLevel(level: ModelThinkingLevel) {
        modelSettings.selectThinkingLevel(level)
    }

    /**
     * Persists the default thinking level. With a live session this is one
     * gesture (pi's order): switch the session and persist the REQUESTED
     * level after, so a failed write leaves the session switched and a
     * clamped run still stores what was asked. The stored default seeds
     * sessions without a recorded branch level (the createAgentSession
     * factory) and is re-applied on model switches by the session itself
     * ([AgentSession.setModel]).
     */
    fun setThinkingLevelDefault(level: ModelThinkingLevel) {
        modelSettings.setThinkingLevelDefault(level)
    }

    /**
     * Saves a fresh credential for [providerId]: every prompt's input is its
     * value and a complete save replaces the stored credential wholesale —
     * values are never merged with what was stored. Blank/missing required
     * values are rejected with an error naming the missing prompts.
     *
     * Not busy-rejected: the agent resolves the credential once per request,
     * so changing it mid-stream only affects the next request.
     */
    fun saveProviderCredential(
        providerId: String,
        apiKeyInput: String,
        envInputs: Map<String, String>
    ) = providerCredentials.saveCredential(providerId, apiKeyInput, envInputs)

    /**
     * Forgets the credential for [providerId]. Never tears down sessions or
     * the agent (credentials are read per request); only the derived status
     * surfaces are refreshed.
     */
    fun removeProviderCredential(providerId: String) =
        providerCredentials.removeCredential(providerId)

    /** Re-reads credentials and recomputes the derived provider/model surfaces. */
    fun refreshProviderStatus() {
        viewModelScope.launch {
            try {
                refreshCredentialSurfaces()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                setError(UiString(R.string.error_credential_save), e)
            }
        }
    }

    /**
     * Auth prompts for a provider's credential form, in catalog order: the
     * first prompt is the API key (secret); later prompts fill env slots.
     * Catalog data as-is — only envKey/message/secret exist on it.
     */
    fun providerAuthPrompts(providerId: String): List<AuthPrompt> =
        providerCredentials.providerAuthPrompts(providerId)

    /**
     * The provider's selectable auth methods, or an empty list for an
     * unknown provider. Never touches credentials.
     */
    fun providerAuthMethods(providerId: String): List<AuthMethodInfo> =
        providerCredentials.providerAuthMethods(providerId)

    /** Auth prompts for a search provider's credential form (empty for unknown providers). */
    fun searchProviderAuthPrompts(providerId: String): List<AuthPrompt> =
        searchProviders.authPrompts(providerId)

    /**
     * Stores a web-search provider's credential; a confirmed non-blank save
     * for the active provider enables web_search for subsequent model requests.
     */
    fun saveSearchProviderCredential(providerId: String, apiKeyInput: String) =
        searchProviders.saveCredential(providerId, apiKeyInput)

    /** Deletes a search provider's stored key. */
    fun removeSearchProviderCredential(providerId: String) =
        searchProviders.removeCredential(providerId)

    /** Persists the active search provider for subsequent model requests. */
    fun setActiveSearchProvider(providerId: String) = searchProviders.setActive(providerId)

    /**
     * Re-reads search credentials and recomputes the derived surfaces, like
     * [refreshProviderStatus] for LLM providers. A read failure degrades
     * search to unconfigured/disabled with a safe error.
     */
    fun refreshSearchProviderStatus() {
        viewModelScope.launch { searchProviders.refresh() }
    }

    /** Persists the show-thinking display preference; safe mid-stream (display-only). */
    fun setShowThinking(enabled: Boolean) {
        viewModelScope.launch {
            try {
                settingsStore.setShowThinking(enabled)
                _uiState.update { it.copy(showThinking = enabled) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                setError(UiString(R.string.error_settings_save), e)
            }
        }
    }

    /** Persists the custom system prompt; not applied mid-run (see the settings collector). */
    fun setCustomPrompt(customPrompt: String) {
        viewModelScope.launch {
            try {
                settingsStore.setCustomPrompt(customPrompt)
                _uiState.update { it.copy(customPrompt = customPrompt) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                setError(UiString(R.string.error_settings_save), e)
            }
        }
    }

    fun send() {
        val state = _uiState.value
        val current = conversation ?: return
        if (!state.canSend) return
        when (conversations.send(current, state.draft.trim())) {
            ConversationRepository.SendResult.SENT -> _uiState.update { it.copy(draft = "") }

            ConversationRepository.SendResult.BUSY -> setError(UiString(R.string.error_busy))

            ConversationRepository.SendResult.START_FAILED -> setError(
                UiString(R.string.error_research_start)
            )
        }
    }

    fun stop() {
        conversation?.stop()
    }

    /**
     * Navigates the conversation tree to [id]. Busy-rejected while
     * streaming; selecting the current leaf or an unknown id surfaces a
     * safe error. A user message target re-edits — including when it is
     * the current leaf: the leaf moves to its parent (or resets to root)
     * and its text is restored into the draft, so the next send forks as a
     * sibling. Any other target moves the leaf to that entry.
     */
    fun navigateToTreeEntry(id: String) {
        viewModelScope.launch {
            val session = agent ?: return@launch
            if (session.isStreaming.value) {
                setError(UiString(R.string.error_busy))
                return@launch
            }
            val result = try {
                session.navigateTree(id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: IllegalStateException) {
                setError(UiString(R.string.error_busy))
                return@launch
            } catch (e: IllegalArgumentException) {
                setError(UiString(R.string.error_entry_missing))
                return@launch
            } catch (e: SessionError) {
                setError(UiString(R.string.error_session_save), e)
                return@launch
            }
            if (result.cancelled) return@launch
            if (result.outcome == AgentSession.NavigationOutcome.NO_OP) {
                setError(UiString(R.string.error_already_at_point))
                return@launch
            }
            val manager = session.sessionManager
            // The manager is a live view, so these read the post-navigation
            // state; navigation requires an idle loop, so nothing mutates
            // between them and the publish below. The branch's parses
            // prefetch off the main thread, like session activation.
            //
            // Navigation never changes the running model: pi's navigateTree
            // rebuilds only the transcript. A branch's folded model re-applies
            // at the next session load, not on navigation.
            val cache = transcriptMarkdown
            val rows = withContext(defaultDispatcher) { session.projectCommittedTranscript(cache) }
            if (agent !== session) return@launch
            _uiState.update {
                it.copy(
                    // A typed draft is never clobbered by navigation; the
                    // re-edit text lands only in an empty draft.
                    draft = if (it.draft.isBlank()) result.editorText ?: it.draft else it.draft,
                    messages = rows,
                    treeRows = buildTreeRows(
                        manager.getTree(),
                        manager.getLeafId(),
                        it.treeFilter
                    )
                )
            }
        }
    }

    /** Switches the tree-panel filter (in-memory only) and re-projects the rows. */
    fun setTreeFilter(filter: TreeFilter) {
        _uiState.update {
            it.copy(treeFilter = filter, treeRows = treeRows(filter))
        }
    }

    /**
     * pi's /export: [exportSessionToJsonl] stages the active branch as a
     * fresh single-branch session (new header, no abandoned branches) in
     * the share cache and publishes it on [shareRequests]. Snapshot-based,
     * so it works while a response streams.
     */
    fun shareSession() {
        val session = activeSession ?: return
        viewModelScope.launch {
            try {
                val file = withContext(sessionIoDispatcher) {
                    exportSessionToJsonl(session, shareCacheDir)
                }
                _shareRequests.emit(file)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                setError(UiString(R.string.error_session_share), e)
            }
        }
    }

    /** Filters the current session summaries without re-reading their transcripts. */
    fun onSessionSearchQueryChange(query: String) = sessionSearch.onQueryChange(query)

    fun newSession(onCreated: (String) -> Unit = {}) {
        viewModelScope.launch {
            val created = adopt(R.string.error_session_create) { conversations.create() }
            if (created != null) onCreated(created.id)
        }
    }

    fun openRun(token: String) {
        conversations.sessionForRun(token)?.let(::switchSession)
    }

    fun switchSession(sessionId: String) {
        viewModelScope.launch {
            // A notification may arrive before a recreated Activity has reattached.
            initialization.join()
            adopt(R.string.error_session_load) {
                conversations.open(sessionId) ?: run {
                    setError(UiString(R.string.error_session_missing))
                    null
                }
            }
        }
    }

    // ---- initialization ----

    private suspend fun initialize() {
        try {
            val appSettings = settingsStore.currentSettings()
            val runtime = settingsManager.getSettings()
            refreshCredentialSurfaces()

            // Removing the last credential must not hide an already running conversation.
            if (conversations.current == null &&
                providerCredentials.state.value.modelOptions.isEmpty()
            ) {
                _uiState.update {
                    it.copy(
                        status = ChatStatus.NeedsConfiguration,
                        startKey = ProvidersNavKey,
                        showThinking = appSettings.showThinking,
                        customPrompt = appSettings.customPrompt
                    )
                }
                return
            }

            // A saved default known to the catalog but absent from the
            // credential-filtered set surfaces a safe error while the
            // derived replacement runs; a corrupt/unknown model id is NOT
            // "unavailable" and adds no error.
            val defaultProvider = runtime.defaultProvider
            val defaultModelId = runtime.defaultModel
            val defaultAvailable = providerCredentials.state.value.modelOptions.any {
                it.providerId == defaultProvider && it.modelId == defaultModelId
            }
            if (!defaultAvailable && !defaultProvider.isNullOrBlank() &&
                !defaultModelId.isNullOrBlank() &&
                catalog.getProvider(defaultProvider)?.model(defaultModelId) != null
            ) {
                setError(UiString(R.string.error_model_unavailable))
            }

            val initial =
                adopt(R.string.error_init) { conversations.resume(appSettings.activeSessionId) }
            if (initial == null) {
                _uiState.update { it.copy(status = ChatStatus.Failed) }
                return
            }
            _uiState.update {
                it.copy(
                    status = ChatStatus.Ready,
                    showThinking = appSettings.showThinking,
                    customPrompt = appSettings.customPrompt
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            setError(UiString(R.string.error_init), e)
            _uiState.update { it.copy(status = ChatStatus.Failed) }
        }
    }

    private suspend fun adopt(
        @StringRes error: Int,
        resetNavigation: Boolean = true,
        load: suspend () -> LiveConversation?
    ): LiveConversation? {
        val incoming = try {
            load() ?: return null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val message = when (e) {
                is ConversationRepository.InvalidConfiguration -> R.string.error_config_invalid
                is ConversationRepository.SelectionWriteFailed -> R.string.error_settings_save
                else -> error
            }
            setError(UiString(message), e)
            return null
        }

        // A running conversation can advance during prefetch. Use an isolated cache and
        // project the live snapshot again on Main when attaching the observers.
        val cache = TranscriptMarkdownCache()
        withContext(defaultDispatcher) { incoming.agent.projectCommittedTranscript(cache) }
        if (conversations.current !== incoming) return null
        val outgoing = _uiState.value
        outgoing.activeSessionId?.let { id ->
            if (outgoing.draft.isBlank()) {
                sessionDrafts.remove(id)
            } else {
                sessionDrafts[id] = outgoing.draft
            }
        }
        transcriptMarkdown = cache
        val warnings = takeUnreportedSessionWarnings(incoming.result)
        val manager = incoming.agent.sessionManager
        // Keep binding and selection in one Main turn: a frame must never render the
        // incoming transcript with the outgoing conversation's scroll state.
        if (outgoing.activeSessionId != null && outgoing.activeSessionId != incoming.id) {
            _uiState.update { it.copy(error = null) }
        }
        bind(incoming)
        _uiState.update {
            it.copy(
                activeSessionId = incoming.id,
                sessionWarnings = warnings,
                startKey = if (resetNavigation) ChatNavKey else it.startKey,
                navigationEpoch = if (resetNavigation) {
                    it.navigationEpoch + 1
                } else {
                    it.navigationEpoch
                },
                treeRows = buildTreeRows(manager.getTree(), manager.getLeafId(), it.treeFilter),
                draft = sessionDrafts[incoming.id].orEmpty()
            )
        }
        return incoming
    }

    // Adoption marks diagnostics reported, even if a snackbar never finishes.
    // Only the pending display list is replaced when another runtime is adopted.
    private fun takeUnreportedSessionWarnings(result: CreateAgentSessionResult): List<UiString> =
        buildList {
            for (diagnostic in result.diagnostics) {
                add(UiString(R.string.warning_model_scope, listOf(diagnostic.message)))
            }
            result.modelFallback?.let { fallback ->
                val failed = "${fallback.failedProvider}/${fallback.failedModelId}"
                if (fallback.usedProvider != null) {
                    add(
                        UiString(
                            R.string.error_model_restore_using,
                            listOf(failed, "${fallback.usedProvider}/${fallback.usedModelId}")
                        )
                    )
                }
            }
        }.filter(reportedSessionWarnings::add).onEach { logger.warn(it.toString()) }

    /**
     * Rebuilds the bound session's agent for a prompt change, pi's restart
     * equivalent. A change during a run is skipped: it lands at the next
     * adoption (session switch or app restart), like pi's restart semantics.
     * Binding the rebuild re-applies web_search credential gating.
     */
    private suspend fun recreateAgentForPromptChange() {
        val current = conversation ?: return
        adopt(R.string.error_config_invalid, resetNavigation = false) {
            conversations.rebuild(current)
        }
    }

    private fun bind(incoming: LiveConversation) {
        observation?.cancel()
        conversation = incoming
        searchProviders.applyTo(incoming.agent)
        observedAgentMessages = null
        observedPendingToolCalls = emptySet()
        observedAgentModel = null
        observation = viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            launch(start = CoroutineStart.UNDISPATCHED) {
                incoming.agent.state.collect(::onAgentState)
            }
            launch(start = CoroutineStart.UNDISPATCHED) {
                incoming.agent.isStreaming.collect { active ->
                    _uiState.update { it.copy(isStreaming = active) }
                }
            }
            launch(start = CoroutineStart.UNDISPATCHED) {
                observeProgress(incoming)
            }
            launch(start = CoroutineStart.UNDISPATCHED) {
                observeStreaming(incoming)
            }
        }
    }

    private suspend fun observeProgress(incoming: LiveConversation) {
        var revision = incoming.progress.value.treeRevision
        incoming.progress.collect { progress ->
            val refresh = revision != progress.treeRevision
            revision = progress.treeRevision
            val failure = when (progress.failure) {
                LiveConversation.Failure.INTERRUPTED -> UiString(
                    R.string.error_research_interrupted
                )

                LiveConversation.Failure.AUTH -> UiString(R.string.error_prompt_auth)

                LiveConversation.Failure.BUSY -> UiString(R.string.error_already_streaming)

                LiveConversation.Failure.SAVE -> UiString(R.string.error_session_save)

                null -> null
            }
            _uiState.update {
                it.copy(
                    queued = QueuedMessagesUi(progress.queue.steering, progress.queue.followUp),
                    retryStatus = progress.retry?.let { retry ->
                        AutoRetryStatus(retry.attempt, retry.maxAttempts)
                    },
                    isCompacting = progress.compacting,
                    messages = if (refresh) projectCommittedFromLiveState() else it.messages,
                    treeRows = if (refresh) treeRows(it.treeFilter) else it.treeRows,
                    error = failure ?: it.error
                )
            }
        }
    }

    private suspend fun observeStreaming(incoming: LiveConversation) {
        var projection: StreamingProjection? = null
        incoming.streaming.collect { message ->
            if (message == null) {
                projection = null
                _streamingState.value = StreamingUiState()
            } else {
                val renderer = projection ?: StreamingProjection(transcriptMarkdown::parse)
                projection = renderer
                _streamingState.value = StreamingUiState(renderer.render(message))
            }
        }
    }

    /** Tree rows over the bound session's current entries and leaf. */
    private fun treeRows(filter: TreeFilter): List<TreeRow> {
        val manager = activeSession ?: return emptyList()
        return buildTreeRows(
            manager.getTree(),
            manager.getLeafId(),
            filter
        )
    }

    /**
     * Re-projects from the same state/tree intersection as [onAgentState], so
     * observing both paths is idempotent rather than append-incremental.
     * Ordering: the agent reduces `message_end` into state before the
     * session re-emits the session event, but the session appends to the
     * conversation only after that re-emission (pi's order), so a
     * message_end projection can see a tree without the newest message,
     * which uses a temporary key until the append settles.
     */
    private fun projectCommittedFromLiveState(): List<TranscriptRow> =
        agent?.projectCommittedTranscript().orEmpty()

    private fun AgentSession.projectCommittedTranscript(
        cache: TranscriptMarkdownCache = transcriptMarkdown
    ): List<TranscriptRow> {
        val live = getLiveTranscript()
        return projectCommitted(
            live.messages,
            sessionManager.getBranch(),
            cache::parse,
            live.pendingToolCalls
        )
    }

    private fun onAgentState(state: AgentState) {
        // Streaming chunks leave both inputs alone, but tool start/end can
        // change pending executions without changing the transcript list.
        val committedProjection = if (state.messages !== observedAgentMessages ||
            state.pendingToolCalls != observedPendingToolCalls
        ) {
            projectCommittedFromLiveState()
        } else {
            null
        }
        observedAgentMessages = state.messages
        observedPendingToolCalls = state.pendingToolCalls
        // Same reference-stability trick for the model chip: the model
        // instance changes only on setModel, so neither the catalog
        // projection nor the thinking-level lookup runs per token.
        val modelChanged = state.model !== observedAgentModel
        val modelProjection = if (modelChanged) modelSettings.modelOption(state.model) else null
        val thinkingLevels = if (modelChanged) getSupportedThinkingLevels(state.model) else null
        observedAgentModel = state.model
        _uiState.update {
            it.copy(
                messages = committedProjection ?: it.messages,
                selectedModel = modelProjection ?: it.selectedModel,
                thinkingLevel = state.thinkingLevel,
                availableThinkingLevels = thinkingLevels ?: it.availableThinkingLevels
            )
        }
    }

    // ---- intent internals ----

    /** Re-projects tree rows after a session-applied model/thinking change. */
    private fun reprojectTreeRows() {
        _uiState.update { it.copy(treeRows = treeRows(it.treeFilter)) }
    }

    /**
     * Shared post-login success path: refreshes every credential-derived
     * surface — the provider flipping to configured is what closes the
     * credential form — and, while still unconfigured, completes
     * configuration with the resolved initial model and enters the chat
     * directly.
     */
    private suspend fun onCredentialStored() {
        refreshCredentialSurfaces()
        if (_uiState.value.status == ChatStatus.NeedsConfiguration &&
            providerCredentials.state.value.modelOptions.isNotEmpty()
        ) {
            adopt(R.string.error_session_create) {
                conversations.resume(settingsStore.currentSettings().activeSessionId)
            } ?: return
            _uiState.update {
                it.copy(
                    status = ChatStatus.Ready,
                    startKey = ChatNavKey,
                    navigationEpoch = it.navigationEpoch + 1
                )
            }
        }
    }

    /**
     * Best-effort analogue of pi's process-exit credential settle: a detached
     * OAuth refresh may have already spent the single-use refresh token, so
     * start waiting for its write. Android has no deterministic process-exit
     * hook; the process may die first.
     */
    override fun onCleared() {
        val ownerJob = viewModelScope.coroutineContext[Job]
        processScope.launch {
            // Android cancels the scope before onCleared; wait for its work to settle.
            ownerJob?.join()
            authService.settleCredentialWrites()
        }
    }

    // ---- app foreground tracking (Android platform glue for OAuth gating) ----

    /** Whether the app's activity is currently resumed. */
    val appForegrounded: StateFlow<Boolean> get() = appForegroundGate.foreground

    /** Forwarded from MainActivity.onResume. */
    fun onAppForegrounded() = appForegroundGate.onAppForegrounded()

    /** Forwarded from MainActivity.onPause. */
    fun onAppBackgrounded() = appForegroundGate.onAppBackgrounded()

    // ---- interactive provider login (OAuth/account flows) ----

    /**
     * Starts the selected method's login flow in [loginController] (one
     * login at a time). API-key credentials are never started here — they
     * go through the all-fields form ([saveProviderCredential]). Returns
     * false (with an error set) when rejected, so callers gate navigation
     * on it.
     */
    fun beginProviderAuthLogin(providerId: String, method: AuthMethodInfo): Boolean {
        if (isAuthProviderBusy()) {
            setError(UiString(R.string.error_auth_in_progress))
            return false
        }
        if (providerCredentials.providerAuthMethods(providerId).none { it.type == method.type }) {
            setError(UiString(R.string.error_unknown_provider))
            return false
        }
        loginController.begin(providerId, method)
        return true
    }

    /**
     * Answers the pending login prompt. The answer crosses straight into
     * the suspended login coroutine; it is never stored in UI state, saved,
     * or logged. A no-op when no prompt is pending.
     */
    fun submitAuthPrompt(answer: String) = loginController.submitPrompt(answer)

    /**
     * Cancels the in-flight login: the login coroutine and any pending
     * prompt are cancelled, no credential is mutated. A no-op when no flow
     * is active.
     */
    fun cancelProviderAuthLogin() = loginController.cancel()

    private fun isAuthProviderBusy(): Boolean = loginController.busy

    /**
     * Search status first: a provider read failure must not leave it
     * stale, and it must be fresh before any agent creation follows.
     * Search credentials never contribute to the LLM first-run
     * configuration — `search_`-namespaced keys are not catalog
     * provider credentials.
     */
    private suspend fun refreshCredentialSurfaces() {
        searchProviders.refresh()
        providerCredentials.refresh()
    }

    private fun onProviderAvailabilityChanged() {
        modelSettings.projectSettings()
    }

    // ---- helpers ----

    private fun setError(message: UiString, cause: Throwable? = null) {
        _uiState.update { it.copy(error = message) }
        logger.error(message.toString(), cause)
    }

    /** Non-failing notice on the same snackbar surface as [setError]. */
    private fun setWarning(message: UiString) {
        _uiState.update { it.copy(error = message) }
        logger.warn(message.toString())
    }

    private companion object {
        private val logger = LoggerFactory.getLogger(ChatViewModel::class.java)
    }
}

/**
 * Boundaries re-seed from authoritative snapshots. Only the last part
 * receives deltas; if it's thinking, the whole contiguous run stays in
 * the tail so opening the next thinking part doesn't add another row.
 * Earlier parts pick up any interleaved updates at the next boundary.
 */
private class StreamingProjection(private val parse: (String) -> State) {
    private var blocks: List<MarkdownBlock> = emptyList()
    private var tailIndex = -1
    private var tailStart = -1
    private var tailThinking = false
    private var thinkingPrefix = ""
    private var boundary: AssistantMessage? = null
    private var tailText = ""
    private var tailRevision = Any()
    private var errorMessage: String? = null

    private fun onBoundary(partial: AssistantMessage, text: String) {
        val content = partial.content
        val last = content.lastOrNull()
        val nextIndex = when (last) {
            is TextContent, is ThinkingContent -> content.lastIndex
            else -> -1
        }
        var nextStart = nextIndex
        if (last is ThinkingContent) {
            while (nextStart > 0 && content[nextStart - 1] is ThinkingContent) nextStart--
        }
        val previous = if (nextStart == tailStart && (last is ThinkingContent) == tailThinking) {
            projectedTailText()
        } else {
            null
        }

        blocks = buildMarkdownBlocks(
            if (nextStart >= 0) content.subList(0, nextStart) else content,
            parse
        )
        tailIndex = nextIndex
        tailStart = nextStart
        tailThinking = last is ThinkingContent
        thinkingPrefix = if (tailThinking) joinThinkingParts(content, tailStart, tailIndex) else ""
        tailText = text
        errorMessage = partial.errorMessage

        // An authoritative snapshot can replace rather than extend a tail.
        if (previous == null || !projectedTailText().startsWith(previous)) tailRevision = Any()
    }

    private fun projectedTailText(): String {
        val text = tailText
        if (!tailThinking) return text
        val trimmed = trimJsWhitespace(text)
        return when {
            trimmed.isEmpty() -> thinkingPrefix
            thinkingPrefix.isEmpty() -> trimmed
            else -> thinkingPrefix + THINKING_PART_SEPARATOR + trimmed
        }
    }

    fun render(message: LiveConversation.StreamingMessage): StreamingMessageUi {
        if (message.boundary !== boundary) {
            boundary = message.boundary
            onBoundary(message.boundary, message.tail)
        } else {
            tailText = message.tail
        }
        val text = projectedTailText()
        val visibleTail = if (tailThinking) text.isNotEmpty() else text.isNotBlank()
        return StreamingMessageUi(
            blocks = blocks,
            tail = if (tailIndex >= 0 && (!tailThinking || visibleTail)) {
                StreamingTailUi(tailStart, tailThinking, text, tailRevision)
            } else {
                null
            },
            hasBody = blocks.isNotEmpty() || visibleTail,
            errorMessage = errorMessage
        )
    }
}
