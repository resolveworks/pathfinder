package works.resolve.pathfinder.ui.chat

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.Badge
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.NavigationDrawerItemDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.keepScreenOn
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.ui.NavDisplay
import com.mikepenz.markdown.model.parseMarkdown
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import works.resolve.pathfinder.BuildConfig
import works.resolve.pathfinder.R
import works.resolve.pathfinder.ai.AssistantMessage
import works.resolve.pathfinder.ai.ModelThinkingLevel
import works.resolve.pathfinder.ai.TextContent
import works.resolve.pathfinder.ai.UserMessage
import works.resolve.pathfinder.ai.auth.AuthEvent
import works.resolve.pathfinder.ai.auth.AuthMethodInfo
import works.resolve.pathfinder.ai.auth.AuthPrompt
import works.resolve.pathfinder.ai.providers.AuthPrompt as CatalogAuthPrompt
import works.resolve.pathfinder.ai.utils.trimJsWhitespace
import works.resolve.pathfinder.codingagent.core.SessionInfo
import works.resolve.pathfinder.data.conversations.ConversationRun
import works.resolve.pathfinder.ui.theme.PathfinderTheme

@Composable
fun ChatRoute(viewModel: ChatViewModel, modifier: Modifier = Modifier) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val activity = LocalActivity.current
    val notifications =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    LaunchedEffect(viewModel) {
        snapshotFlow { uiState.researching }.first { it }
        val permission = Manifest.permission.POST_NOTIFICATIONS
        if (context.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED &&
            activity?.shouldShowRequestPermissionRationale(permission) == false
        ) {
            notifications.launch(permission)
        }
    }
    LaunchedEffect(viewModel) {
        viewModel.shareRequests.collect { file ->
            val uri = FileProvider.getUriForFile(
                context,
                "${BuildConfig.APPLICATION_ID}.fileprovider",
                file
            )
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "application/jsonl"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(send, null))
        }
    }
    var conversationView by key(uiState.activeSessionId, uiState.navigationEpoch) {
        rememberSaveable { mutableStateOf(ConversationView.Chat) }
    }
    // Reset only when the ViewModel requests a new root, not on recreation.
    val backStack = key(uiState.startKey, uiState.navigationEpoch) {
        rememberNavBackStack(uiState.startKey)
    }
    ChatScreen(
        uiState = uiState,
        streamingState = viewModel.streamingState,
        backStack = backStack,
        conversationView = conversationView,
        onConversationViewChange = { conversationView = it },
        onShareSession = viewModel::shareSession,
        onDraftChange = viewModel::onDraftChange,
        onSend = viewModel::send,
        onStop = viewModel::stop,
        onSelectModel = viewModel::selectModel,
        onSetStartupDefault = viewModel::saveStartupDefault,
        onToggleModelScope = viewModel::toggleModelScope,
        onSelectThinkingLevel = viewModel::selectThinkingLevel,
        onSetDefaultThinkingLevel = viewModel::setThinkingLevelDefault,
        onSaveProviderCredential = viewModel::saveProviderCredential,
        onRemoveProviderCredential = viewModel::removeProviderCredential,
        authPrompts = viewModel::providerAuthPrompts,
        authMethods = viewModel::providerAuthMethods,
        loginContent = { key, onFinished ->
            ProviderLoginRoute(key, viewModel.providerCredentials, onFinished)
        },
        onRefreshProviderStatus = viewModel::refreshProviderStatus,
        onSaveSearchProviderCredential = viewModel::saveSearchProviderCredential,
        onRemoveSearchProviderCredential = viewModel::removeSearchProviderCredential,
        onSetActiveSearchProvider = viewModel::setActiveSearchProvider,
        onRefreshSearchProviderStatus = viewModel::refreshSearchProviderStatus,
        searchAuthPrompts = viewModel::searchProviderAuthPrompts,
        onNewSession = viewModel::newSession,
        onSwitchSession = viewModel::switchSession,
        onSessionSearchQueryChange = viewModel::onSessionSearchQueryChange,
        onToggleShowThinking = viewModel::setShowThinking,
        onCustomPromptChange = viewModel::setCustomPrompt,
        onNavigateTreeEntry = viewModel::navigateToTreeEntry,
        onTreeFilterChange = viewModel::setTreeFilter,
        onDismissError = viewModel::dismissError,
        onDismissSessionWarning = viewModel::dismissSessionWarning,
        modifier = if (uiState.researching) modifier.keepScreenOn() else modifier
    )
}

@Composable
private fun ProviderLoginRoute(
    key: ProviderLoginNavKey,
    credentials: ProviderCredentialsController,
    onFinished: () -> Unit
) {
    val login = viewModel { ProviderLoginViewModel(key, credentials) }
    val flow = login.uiState.collectAsStateWithLifecycle().value
    if (flow == null) {
        LaunchedEffect(Unit) { onFinished() }
    } else {
        ProviderLoginScreen(flow = flow, onSubmit = login::submitPrompt)
    }
}

/**
 * Pure, state-hoisted chat surface. The API-key input lives exclusively in
 * Compose memory: it is never saved across process death, logged, or written
 * to any state that outlives the configuration form.
 */
@Composable
fun ChatScreen(
    uiState: ChatUiState,
    streamingState: StateFlow<StreamingUiState>,
    backStack: MutableList<NavKey>,
    conversationView: ConversationView,
    onConversationViewChange: (ConversationView) -> Unit,
    onShareSession: () -> Unit,
    onDraftChange: (String) -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
    onSelectModel: (providerId: String, modelId: String) -> Unit,
    onSetStartupDefault: (providerId: String, modelId: String) -> Unit,
    onToggleModelScope: (providerId: String, modelId: String, checked: Boolean) -> Unit,
    onSelectThinkingLevel: (ModelThinkingLevel) -> Unit,
    onSetDefaultThinkingLevel: (ModelThinkingLevel) -> Unit,
    onSaveProviderCredential: (
        providerId: String,
        apiKeyInput: String,
        envInputs: Map<String, String>
    ) -> Unit,
    onRemoveProviderCredential: (providerId: String) -> Unit,
    authPrompts: (providerId: String) -> List<CatalogAuthPrompt>,
    authMethods: (providerId: String) -> List<AuthMethodInfo>,
    loginContent: @Composable (ProviderLoginNavKey, onFinished: () -> Unit) -> Unit,
    onRefreshProviderStatus: () -> Unit,
    onSaveSearchProviderCredential: (providerId: String, apiKeyInput: String) -> Unit,
    onRemoveSearchProviderCredential: (providerId: String) -> Unit,
    onSetActiveSearchProvider: (providerId: String) -> Unit,
    onRefreshSearchProviderStatus: () -> Unit,
    searchAuthPrompts: (providerId: String) -> List<CatalogAuthPrompt>,
    onNewSession: (onCreated: (sessionId: String) -> Unit) -> Unit,
    onSwitchSession: (sessionId: String) -> Unit,
    onSessionSearchQueryChange: (query: String) -> Unit,
    onToggleShowThinking: (Boolean) -> Unit,
    onCustomPromptChange: (String) -> Unit,
    onNavigateTreeEntry: (entryId: String) -> Unit,
    onTreeFilterChange: (TreeFilter) -> Unit,
    onDismissError: (ChatUiState) -> Unit,
    onDismissSessionWarning: (UiString) -> Unit,
    modifier: Modifier = Modifier
) {
    val snackbarHostState = remember { SnackbarHostState() }
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()

    // Panel scroll state lives above the Chat/Tree switch so each view keeps
    // its own position across view toggles. A different transcript starts
    // fresh, at the top; the follow effect lands it at the bottom.
    val chatScrollState = key(uiState.activeSessionId) { rememberScrollState() }
    val treeListState = rememberLazyListState()
    // Session whose tree has been positioned on its current leaf at open.
    var positionedTreeSessionId by rememberSaveable { mutableStateOf<String?>(null) }

    val sendAndFollow: () -> Unit = {
        onSend()
        scope.launch { chatScrollState.scrollTo(chatScrollState.maxValue) }
    }

    // Resolve during composition: stringResource cannot run inside the effect.
    val errorText = uiState.error?.asText()
    LaunchedEffect(uiState.activeSessionId, uiState.error, uiState.errorRunToken) {
        if (errorText != null) {
            snackbarHostState.showSnackbar(errorText)
            onDismissError(uiState)
        }
    }

    val sessionWarning = uiState.sessionWarnings.firstOrNull()
    val warningText = sessionWarning?.asText()
    LaunchedEffect(sessionWarning, uiState.status) {
        if (sessionWarning != null && warningText != null && uiState.status == ChatStatus.Ready) {
            snackbarHostState.showSnackbar(warningText)
            onDismissSessionWarning(sessionWarning)
        }
    }

    // The tree opens positioned on the current leaf (pi's tree opens with
    // the cursor on it) once per session; later opens restore the panel's
    // own scroll position.
    LaunchedEffect(conversationView, uiState.activeSessionId, uiState.treeRows) {
        if (conversationView != ConversationView.Tree) return@LaunchedEffect
        if (positionedTreeSessionId == uiState.activeSessionId) return@LaunchedEffect
        val leafIndex = uiState.treeRows.indexOfFirst { it.isCurrentLeaf }
        if (leafIndex < 0) return@LaunchedEffect
        treeListState.scrollToItem(leafIndex)
        // scrollToItem parks the leaf at the viewport top, stranding blank
        // space when little follows it; scrolling back by the trailing gap
        // (clamped) lands the true bottom.
        val info = treeListState.layoutInfo
        val lastVisible = info.visibleItemsInfo.lastOrNull() ?: return@LaunchedEffect
        val endGap = info.viewportEndOffset - (lastVisible.offset + lastVisible.size)
        if (endGap > 0) treeListState.scrollBy(-endGap.toFloat())
        positionedTreeSessionId = uiState.activeSessionId
    }

    val popBackStack: () -> Unit = {
        if (backStack.size > 1) backStack.removeAt(backStack.lastIndex)
    }
    val chatRoot = backStack.lastOrNull() == ChatNavKey && uiState.status == ChatStatus.Ready
    val openProviders: () -> Unit = {
        // Reconcile on entry, not when returning from editing a single provider.
        onRefreshProviderStatus()
        backStack.add(ProvidersNavKey)
    }

    // Dismissal returns to the current chat. A drawer action can target a different
    // session, which may finish loading before or after the drawer closes.
    var pendingComposerFocus by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(drawerState.isOpen) {
        if (drawerState.isOpen) {
            pendingComposerFocus = uiState.activeSessionId.takeIf {
                chatRoot && conversationView == ConversationView.Chat
            }
        }
    }

    fun closeDrawer(focusSessionId: String? = null) {
        pendingComposerFocus = focusSessionId
        scope.launch { drawerState.close() }
    }

    // The tree is a view of the root, not a separate destination.
    BackHandler(enabled = chatRoot && conversationView == ConversationView.Tree) {
        onConversationViewChange(ConversationView.Chat)
    }

    val destinations = entryProvider<NavKey> {
        entry<ChatNavKey> {
            val ready = uiState.status == ChatStatus.Ready
            DestinationScaffold(
                title = stringResource(R.string.session_title),
                onOpenDrawer = if (ready) {
                    { scope.launch { drawerState.open() } }
                } else {
                    null
                },
                actions = {
                    if (ready) {
                        ConversationViewToggle(
                            view = conversationView,
                            onViewChange = onConversationViewChange
                        )
                        IconButton(onClick = onShareSession) {
                            Icon(
                                Icons.Outlined.Share,
                                stringResource(R.string.action_share_session)
                            )
                        }
                    }
                }
            ) {
                if (uiState.status == ChatStatus.Failed) {
                    FailedContent(
                        error = uiState.error ?: UiString(R.string.error_generic),
                        onOpenProviders = openProviders
                    )
                    return@DestinationScaffold
                }
                when (conversationView) {
                    ConversationView.Chat -> {
                        val composerFocus = remember { FocusRequester() }
                        val focusRequest = pendingComposerFocus?.takeIf {
                            chatRoot && it == uiState.activeSessionId &&
                                drawerState.isClosed &&
                                !drawerState.isAnimationRunning
                        }
                        LaunchedEffect(focusRequest) {
                            if (focusRequest != null) {
                                pendingComposerFocus = null
                                composerFocus.requestFocus()
                            }
                        }
                        ChatSurface(
                            uiState = uiState,
                            streamingState = streamingState,
                            onDraftChange = onDraftChange,
                            onSend = sendAndFollow,
                            onStop = onStop,
                            onSelectModel = onSelectModel,
                            onSelectThinkingLevel = onSelectThinkingLevel,
                            scrollState = chatScrollState,
                            onOpenTool = { backStack.add(ToolResultNavKey(it)) },
                            composerModifier = Modifier.focusRequester(composerFocus)
                        )
                    }

                    ConversationView.Tree -> TreePanel(
                        rows = uiState.treeRows,
                        filter = uiState.treeFilter,
                        onFilterChange = onTreeFilterChange,
                        onNavigate = { entryId ->
                            onNavigateTreeEntry(entryId)
                            // Return to the transcript even if navigation is rejected.
                            scope.launch {
                                chatScrollState.scrollTo(chatScrollState.maxValue)
                            }
                            onConversationViewChange(ConversationView.Chat)
                        },
                        listState = treeListState,
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }
        }
        entry<ToolResultNavKey> { key ->
            val row = uiState.toolRow(key)
            DestinationScaffold(
                title = row?.readerTitle ?: stringResource(R.string.session_title),
                onBack = popBackStack,
                actions = { if (row != null) OpenSourceAction(row) }
            ) {
                ToolResultScreen(row)
            }
        }
        entry<SettingsNavKey> { key ->
            DestinationScaffold(
                title = stringResource(R.string.settings_title),
                onBack = popBackStack.takeUnless { key == uiState.startKey }
            ) {
                SettingsContent(
                    defaultModel = uiState.defaultModel,
                    defaultThinkingLevel = uiState.defaultThinkingLevel,
                    showDefaultThinkingRow = uiState.availableThinkingLevels.isNotEmpty(),
                    showThinking = uiState.showThinking,
                    customPrompt = uiState.customPrompt,
                    onOpenDefaultModel = { backStack.add(DefaultModelNavKey) },
                    onOpenDefaultThinking = { backStack.add(DefaultThinkingNavKey) },
                    onOpenProviders = openProviders,
                    onOpenSearchProviders = { backStack.add(SearchProvidersNavKey) },
                    onOpenSystemPrompt = { backStack.add(SystemPromptNavKey) },
                    onToggleShowThinking = onToggleShowThinking
                )
            }
        }
        entry<SystemPromptNavKey> {
            DestinationScaffold(
                title = stringResource(R.string.settings_system_prompt),
                onBack = popBackStack
            ) {
                SystemPromptContent(
                    customPrompt = uiState.customPrompt,
                    defaultSystemPrompt = uiState.defaultSystemPrompt,
                    onCustomPromptChange = onCustomPromptChange
                )
            }
        }
        entry<DefaultModelNavKey> {
            DestinationScaffold(
                title = stringResource(R.string.settings_default_model),
                onBack = popBackStack
            ) {
                DefaultModelContent(
                    modelOptions = uiState.modelOptions,
                    defaultModel = uiState.defaultModel,
                    onSetDefault = onSetStartupDefault,
                    onOpenProviders = openProviders
                )
            }
        }
        entry<DefaultThinkingNavKey> {
            DestinationScaffold(
                title = stringResource(R.string.settings_default_thinking),
                onBack = popBackStack
            ) {
                DefaultThinkingLevelContent(
                    availableLevels = uiState.availableThinkingLevels,
                    defaultLevel = uiState.defaultThinkingLevel,
                    onSetDefault = onSetDefaultThinkingLevel
                )
            }
        }
        entry<ProvidersNavKey> { key ->
            DestinationScaffold(
                title = stringResource(R.string.providers_title),
                onBack = popBackStack.takeUnless { key == uiState.startKey }
            ) {
                ProvidersContent(
                    providerOptions = uiState.providerOptions,
                    onOpenProvider = { backStack.add(ProviderAuthNavKey(it)) }
                )
            }
        }
        entry<SearchProvidersNavKey> {
            DestinationScaffold(
                title = stringResource(R.string.search_providers_title),
                onBack = popBackStack
            ) {
                SearchProvidersContent(
                    providerOptions = uiState.searchProviderOptions,
                    activeProviderId = uiState.activeSearchProviderId,
                    onSetActive = onSetActiveSearchProvider,
                    onRefresh = onRefreshSearchProviderStatus,
                    onOpenProvider = { backStack.add(SearchProviderAuthNavKey(it)) }
                )
            }
        }
        entry<SearchProviderAuthNavKey> { key ->
            ProviderDestination(
                provider = uiState.searchProviderOptions.find { it.id == key.providerId },
                onBack = popBackStack,
                onRemove = onRemoveSearchProviderCredential
            ) { option ->
                if (option.configured) {
                    StoredProviderContent(provider = option)
                } else {
                    ProviderAuthContent(
                        prompts = searchAuthPrompts(key.providerId),
                        onSave = { apiKeyInput, _ ->
                            onSaveSearchProviderCredential(key.providerId, apiKeyInput)
                        },
                        onClose = popBackStack
                    )
                }
            }
        }
        entry<ProviderAuthNavKey> { key ->
            ProviderDestination(
                provider = uiState.providerOptions.find { it.id == key.providerId },
                onBack = popBackStack,
                onRemove = onRemoveProviderCredential
            ) { option ->
                ProviderAuthScreen(
                    provider = option,
                    methods = authMethods(key.providerId),
                    onRetry = onRefreshProviderStatus,
                    modelOptions = uiState.modelOptions,
                    scopedModelKeys = uiState.scopedModelKeys,
                    onToggleModelScope = onToggleModelScope,
                    onOpenApiKeyForm = {
                        backStack.add(ProviderApiKeyNavKey(key.providerId))
                    },
                    onBeginLogin = { method ->
                        if (backStack.lastOrNull() == key) {
                            backStack.add(ProviderLoginNavKey(key.providerId, method))
                        }
                    }
                )
            }
        }
        entry<ProviderApiKeyNavKey> { key ->
            ProviderDestination(
                provider = uiState.providerOptions.find { it.id == key.providerId },
                onBack = popBackStack,
                onRemove = onRemoveProviderCredential
            ) { option ->
                // A failed write keeps the form. A failed read after a committed
                // write goes back to the provider's recovery actions.
                val finished = option.configured || option.statusUnavailable
                LaunchedEffect(finished) {
                    if (finished && backStack.lastOrNull() == key) {
                        popBackStack()
                    }
                }
                ProviderAuthContent(
                    prompts = authPrompts(key.providerId),
                    onSave = { apiKeyInput, envInputs ->
                        onSaveProviderCredential(key.providerId, apiKeyInput, envInputs)
                    },
                    onClose = popBackStack
                )
            }
        }
        // The transient method is not part of the entry's identity across rotation.
        entry<ProviderLoginNavKey>(clazzContentKey = { "login:${it.providerId}" }) { key ->
            ProviderDestination(
                provider = uiState.providerOptions.find { it.id == key.providerId },
                onBack = popBackStack,
                onRemove = onRemoveProviderCredential
            ) {
                loginContent(key) {
                    if (backStack.lastOrNull() == key) popBackStack()
                }
            }
        }
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        // The IME resizes the whole shell — drawer included — rather than
        // individual surfaces, so nothing (the drawer's new-chat button,
        // forms, snackbars) hides behind the keyboard.
        modifier = modifier.imePadding(),
        // Session navigation is meaningless before the app is configured.
        gesturesEnabled = uiState.status == ChatStatus.Ready,
        drawerContent = {
            ChatDrawerContent(
                drawerState = drawerState,
                sessionSummaries = uiState.sessionSummaries,
                runs = uiState.runs,
                sessionSearchResults = uiState.sessionSearchResults,
                sessionSearchQuery = uiState.sessionSearchQuery,
                sessionSummariesLoaded = uiState.sessionSummariesLoaded,
                activeSessionId = uiState.activeSessionId,
                onSessionSearchQueryChange = onSessionSearchQueryChange,
                onNewSession = {
                    closeDrawer()
                    onNewSession { sessionId -> pendingComposerFocus = sessionId }
                },
                onSwitchSession = { sessionId ->
                    closeDrawer(focusSessionId = sessionId)
                    onSwitchSession(sessionId)
                },
                onOpenSettings = {
                    closeDrawer()
                    backStack.add(SettingsNavKey)
                }
            )
        }
    ) {
        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
            if (uiState.status == ChatStatus.Loading) {
                LoadingContent()
            } else {
                NavDisplay(
                    backStack = backStack,
                    onBack = popBackStack,
                    entryDecorators = listOf(
                        rememberSaveableStateHolderNavEntryDecorator(),
                        rememberViewModelStoreNavEntryDecorator()
                    ),
                    entryProvider = destinations
                )
            }
            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier.align(Alignment.BottomCenter).safeDrawingPadding()
            )
        }
    }
}

@Composable
private fun ProviderDestination(
    provider: ProviderOption?,
    onBack: () -> Unit,
    onRemove: (String) -> Unit,
    content: @Composable (ProviderOption) -> Unit
) {
    DestinationScaffold(
        title = provider?.name ?: stringResource(R.string.providers_title),
        onBack = onBack,
        actions = {
            if (provider?.canRemove == true) {
                ProviderLeaveAction(provider, onRemove = { onRemove(provider.id) })
            }
        }
    ) {
        if (provider != null) content(provider)
    }
}

@Composable
private fun ChatDrawerContent(
    drawerState: DrawerState,
    sessionSummaries: List<SessionInfo>,
    runs: Map<String, ConversationRun>,
    sessionSearchResults: List<SessionInfo>,
    sessionSearchQuery: String,
    sessionSummariesLoaded: Boolean,
    activeSessionId: String?,
    onSessionSearchQueryChange: (String) -> Unit,
    onNewSession: () -> Unit,
    onSwitchSession: (String) -> Unit,
    onOpenSettings: () -> Unit
) {
    // Material keeps the closed sheet composed. Focus properties stop at nested
    // focus targets, so the search action and list items need the same rule.
    val drawerFocus = Modifier.focusProperties {
        if (drawerState.isClosed) canFocus = false
    }
    ModalDrawerSheet(drawerState = drawerState, modifier = drawerFocus) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, top = 4.dp, bottom = 4.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(R.string.app_name),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.weight(1f)
            )
            IconButton(onClick = onOpenSettings) {
                Icon(
                    Icons.Outlined.Settings,
                    contentDescription = stringResource(R.string.settings_title)
                )
            }
        }
        HorizontalDivider()
        OutlinedTextField(
            value = sessionSearchQuery,
            onValueChange = onSessionSearchQueryChange,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            singleLine = true,
            placeholder = { Text(stringResource(R.string.session_search_hint)) },
            trailingIcon = {
                if (sessionSearchQuery.isNotEmpty()) {
                    IconButton(
                        onClick = { onSessionSearchQueryChange("") },
                        modifier = drawerFocus
                    ) {
                        Icon(
                            Icons.Filled.Close,
                            contentDescription = stringResource(R.string.search_clear)
                        )
                    }
                }
            }
        )
        val queryBlank = trimJsWhitespace(sessionSearchQuery).isEmpty()
        val listedSessions =
            if (queryBlank) sessionSummaries else sessionSearchResults
        val listState = rememberLazyListState()
        // Reset offscreen so even the first frame of a swipe shows the top.
        // New rows can otherwise move the keyed first visible item down while closed.
        if (drawerState.isClosed) {
            LaunchedEffect(listedSessions, runs) { listState.requestScrollToItem(0) }
        }
        LazyColumn(modifier = Modifier.weight(1f), state = listState) {
            // The one-time summary build has not landed yet: show a loading
            // affordance instead of an empty session list.
            if (queryBlank && !sessionSummariesLoaded) {
                item(key = "session-summaries-loading") {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(NavigationDrawerItemDefaults.ItemPadding)
                    )
                }
            }
            if (queryBlank) {
                for ((id, run) in runs) {
                    if (listedSessions.none { it.id == id }) {
                        item(key = id) {
                            SessionItem(
                                id,
                                run.prompt,
                                run,
                                activeSessionId,
                                onSwitchSession,
                                modifier = drawerFocus
                            )
                        }
                    }
                }
            }
            items(listedSessions, key = SessionInfo::id) { summary ->
                SessionItem(
                    summary.id,
                    summary.firstMessage,
                    runs[summary.id],
                    activeSessionId,
                    onSwitchSession,
                    modifier = drawerFocus
                )
            }
            if (!queryBlank && listedSessions.isEmpty()) {
                item(key = "session-search-no-results") {
                    Text(
                        text = stringResource(R.string.session_search_no_results),
                        modifier = Modifier.padding(NavigationDrawerItemDefaults.ItemPadding)
                    )
                }
            }
        }
        FilledTonalButton(
            onClick = onNewSession,
            modifier = Modifier
                .fillMaxWidth()
                .padding(NavigationDrawerItemDefaults.ItemPadding)
                .padding(vertical = 8.dp)
        ) {
            Icon(
                Icons.Default.Add,
                contentDescription = null,
                modifier = Modifier.size(ButtonDefaults.IconSize)
            )
            Spacer(Modifier.size(ButtonDefaults.IconSpacing))
            Text(stringResource(R.string.action_new_chat))
        }
    }
}

@Composable
private fun SessionItem(
    id: String,
    title: String,
    run: ConversationRun?,
    activeSessionId: String?,
    onSwitchSession: (String) -> Unit,
    modifier: Modifier
) {
    NavigationDrawerItem(
        label = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        badge = run?.let {
            {
                if (it.running) {
                    val running = stringResource(R.string.session_running)
                    Badge(
                        modifier = Modifier.semantics { stateDescription = running },
                        containerColor = if (isSystemInDarkTheme()) {
                            Color(0xFF66BB6A)
                        } else {
                            Color(0xFF2E7D32)
                        }
                    )
                } else {
                    Text(stringResource(R.string.session_failed))
                }
            }
        },
        selected = id == activeSessionId,
        onClick = { if (id != activeSessionId) onSwitchSession(id) },
        modifier = modifier.padding(NavigationDrawerItemDefaults.ItemPadding)
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DestinationScaffold(
    title: String,
    onBack: (() -> Unit)? = null,
    onOpenDrawer: (() -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {},
    content: @Composable () -> Unit
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        title,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                navigationIcon = {
                    when {
                        onOpenDrawer != null -> IconButton(onClick = onOpenDrawer) {
                            Icon(
                                Icons.Default.Menu,
                                contentDescription = stringResource(R.string.action_menu)
                            )
                        }

                        onBack != null -> IconButton(onClick = onBack) {
                            Icon(
                                Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = stringResource(R.string.action_back)
                            )
                        }
                    }
                },
                actions = actions
            )
        }
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
            content()
        }
    }
}

/**
 * Stock single-choice segmented toggle switching the chat root between its
 * transcript and session-tree views; the tree panel's All/User-only filter
 * row is the same component at full width.
 */
@Composable
private fun ConversationViewToggle(
    view: ConversationView,
    onViewChange: (ConversationView) -> Unit,
    modifier: Modifier = Modifier
) {
    SingleChoiceSegmentedButtonRow(modifier = modifier) {
        ConversationView.entries.forEachIndexed { index, entry ->
            SegmentedButton(
                selected = view == entry,
                onClick = { onViewChange(entry) },
                shape = SegmentedButtonDefaults.itemShape(index, ConversationView.entries.size),
                label = {
                    Text(
                        stringResource(
                            when (entry) {
                                ConversationView.Chat -> R.string.view_chat
                                ConversationView.Tree -> R.string.view_tree
                            }
                        )
                    )
                }
            )
        }
    }
}

@Composable
private fun LoadingContent() {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        CircularProgressIndicator()
    }
}

@Composable
private fun FailedContent(error: UiString, onOpenProviders: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = error.asText(),
            style = MaterialTheme.typography.bodyLarge,
            textAlign = TextAlign.Center
        )
        Spacer(modifier = Modifier.padding(top = 16.dp))
        Button(onClick = onOpenProviders) {
            Text(stringResource(R.string.action_configure))
        }
    }
}

private val PREVIEW_MODEL_OPTIONS = listOf(
    ModelOption(
        providerId = "anthropic",
        providerName = "Anthropic",
        modelId = "claude-sonnet-4-5",
        name = "Preview Claude Sonnet"
    ),
    ModelOption(
        providerId = "anthropic",
        providerName = "Anthropic",
        modelId = "claude-opus-4-1",
        name = "Preview Claude Opus"
    ),
    ModelOption(
        providerId = "zai",
        providerName = "Z.AI",
        modelId = "model-a",
        name = "Preview Model A"
    ),
    ModelOption(
        providerId = "zai",
        providerName = "Z.AI",
        modelId = "model-b",
        name = "Preview Model B"
    )
)

private val PREVIEW_PROVIDER_OPTIONS = listOf(
    ProviderOption("anthropic", "Anthropic", configured = true),
    ProviderOption("cloudflare-ai-gateway", "Cloudflare AI Gateway", configured = true),
    ProviderOption("openai", "OpenAI", configured = false),
    ProviderOption("zai", "Z.AI", configured = false)
)

private val PREVIEW_SEARCH_PROVIDER_OPTIONS = listOf(
    ProviderOption("brave", "Brave Search", configured = true)
)

private val PREVIEW_CLOUDFLARE_PROMPTS = listOf(
    CatalogAuthPrompt("CLOUDFLARE_API_KEY", "Enter the Cloudflare API key", secret = true),
    CatalogAuthPrompt("CLOUDFLARE_ACCOUNT_ID", "Enter the Cloudflare account ID", secret = false)
)

private val PREVIEW_AUTH_METHODS = listOf(
    AuthMethodInfo(
        works.resolve.pathfinder.ai.auth.AuthType.OAUTH,
        "Sign in with a Z.AI account",
        isSubscription = true
    ),
    AuthMethodInfo(
        works.resolve.pathfinder.ai.auth.AuthType.API_KEY,
        "Z.AI API key",
        isSubscription = false
    )
)

private val PREVIEW_SELECTED_MODEL = PREVIEW_MODEL_OPTIONS.first()

@Composable
private fun PreviewChatScreen(
    uiState: ChatUiState,
    startKey: NavKey = ChatNavKey,
    extraKeys: List<NavKey> = emptyList(),
    conversationView: ConversationView = ConversationView.Chat,
    streaming: StreamingUiState = StreamingUiState(),
    login: ProviderAuthFlow? = null,
    authPrompts: (String) -> List<CatalogAuthPrompt> = { emptyList() },
    authMethods: (String) -> List<AuthMethodInfo> = { emptyList() },
    searchAuthPrompts: (String) -> List<CatalogAuthPrompt> = { emptyList() }
) {
    PathfinderTheme {
        ChatScreen(
            uiState = uiState,
            streamingState = remember { MutableStateFlow(streaming) },
            backStack = rememberNavBackStack(startKey, *extraKeys.toTypedArray()),
            conversationView = conversationView,
            onConversationViewChange = {},
            onShareSession = {},
            onDraftChange = {},
            onSend = {},
            onStop = {},
            onSelectModel = { _, _ -> },
            onSetStartupDefault = { _, _ -> },
            onToggleModelScope = { _, _, _ -> },
            onSelectThinkingLevel = { },
            onSetDefaultThinkingLevel = { },
            onSaveProviderCredential = { _, _, _ -> },
            onRemoveProviderCredential = { },
            authPrompts = authPrompts,
            authMethods = authMethods,
            loginContent = { _, _ ->
                if (login != null) ProviderLoginScreen(login, onSubmit = {})
            },
            onRefreshProviderStatus = {},
            onSaveSearchProviderCredential = { _, _ -> },
            onRemoveSearchProviderCredential = { _ -> },
            onSetActiveSearchProvider = { _ -> },
            onRefreshSearchProviderStatus = {},
            searchAuthPrompts = searchAuthPrompts,
            onNewSession = {},
            onSwitchSession = {},
            onSessionSearchQueryChange = {},
            onToggleShowThinking = {},
            onCustomPromptChange = {},
            onNavigateTreeEntry = {},
            onTreeFilterChange = {},
            onDismissError = {},
            onDismissSessionWarning = {},
            modifier = Modifier
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun ChatScreenNeedsConfigurationPreview() {
    PreviewChatScreen(
        ChatUiState(
            status = ChatStatus.NeedsConfiguration,
            startKey = ProvidersNavKey,
            providerOptions = listOf(
                ProviderOption("zai", "Z.AI", configured = false),
                ProviderOption(
                    "cloudflare-ai-gateway",
                    "Cloudflare AI Gateway",
                    configured = false
                )
            )
        )
    )
}

@Preview(showBackground = true)
@Composable
private fun ChatScreenSettingsPreview() {
    PreviewChatScreen(
        ChatUiState(
            status = ChatStatus.Ready,
            startKey = SettingsNavKey,
            modelOptions = PREVIEW_MODEL_OPTIONS,
            selectedModel = PREVIEW_SELECTED_MODEL
        )
    )
}

@Preview(showBackground = true)
@Composable
private fun ChatScreenSettingsRootPreview() {
    PreviewChatScreen(
        uiState = ChatUiState(
            status = ChatStatus.Ready,
            modelOptions = PREVIEW_MODEL_OPTIONS,
            selectedModel = PREVIEW_SELECTED_MODEL
        ),
        extraKeys = listOf(SettingsNavKey)
    )
}

@Preview(showBackground = true)
@Composable
private fun ChatScreenProvidersPreview() {
    PreviewChatScreen(
        uiState = ChatUiState(
            status = ChatStatus.Ready,
            providerOptions = PREVIEW_PROVIDER_OPTIONS,
            modelOptions = PREVIEW_MODEL_OPTIONS,
            selectedModel = PREVIEW_SELECTED_MODEL
        ),
        extraKeys = listOf(SettingsNavKey, ProvidersNavKey)
    )
}

@Preview(showBackground = true)
@Composable
private fun ChatScreenSearchProvidersPreview() {
    PreviewChatScreen(
        uiState = ChatUiState(
            status = ChatStatus.Ready,
            providerOptions = PREVIEW_PROVIDER_OPTIONS,
            searchProviderOptions = PREVIEW_SEARCH_PROVIDER_OPTIONS,
            modelOptions = PREVIEW_MODEL_OPTIONS,
            selectedModel = PREVIEW_SELECTED_MODEL
        ),
        extraKeys = listOf(SettingsNavKey, SearchProvidersNavKey)
    )
}

@Preview(showBackground = true)
@Composable
private fun ChatScreenSearchProviderAuthPreview() {
    PreviewChatScreen(
        uiState = ChatUiState(
            status = ChatStatus.Ready,
            providerOptions = PREVIEW_PROVIDER_OPTIONS,
            searchProviderOptions = PREVIEW_SEARCH_PROVIDER_OPTIONS,
            modelOptions = PREVIEW_MODEL_OPTIONS,
            selectedModel = PREVIEW_SELECTED_MODEL
        ),
        extraKeys = listOf(
            SettingsNavKey,
            SearchProvidersNavKey,
            SearchProviderAuthNavKey("brave")
        ),
        searchAuthPrompts = { providerId ->
            if (providerId == "brave") {
                listOf(
                    CatalogAuthPrompt("BRAVE_API_KEY", "Enter Brave Search API key", secret = true)
                )
            } else {
                emptyList()
            }
        }
    )
}

@Preview(showBackground = true)
@Composable
private fun ChatScreenProviderAuthPreview() {
    PreviewChatScreen(
        uiState = ChatUiState(
            status = ChatStatus.Ready,
            providerOptions = PREVIEW_PROVIDER_OPTIONS,
            modelOptions = PREVIEW_MODEL_OPTIONS,
            selectedModel = PREVIEW_SELECTED_MODEL
        ),
        extraKeys = listOf(
            SettingsNavKey,
            ProvidersNavKey,
            ProviderAuthNavKey("cloudflare-ai-gateway")
        ),
        authPrompts = { providerId ->
            if (providerId == "cloudflare-ai-gateway") PREVIEW_CLOUDFLARE_PROMPTS else emptyList()
        },
        authMethods = { providerId ->
            if (providerId == "cloudflare-ai-gateway") {
                listOf(
                    AuthMethodInfo(
                        works.resolve.pathfinder.ai.auth.AuthType.API_KEY,
                        "Cloudflare API key",
                        isSubscription = false
                    )
                )
            } else {
                emptyList()
            }
        }
    )
}

@Preview(showBackground = true)
@Composable
private fun ChatScreenProviderModelsPreview() {
    PreviewChatScreen(
        uiState = ChatUiState(
            status = ChatStatus.Ready,
            providerOptions = PREVIEW_PROVIDER_OPTIONS,
            modelOptions = PREVIEW_MODEL_OPTIONS,
            enabledModels = listOf("anthropic/claude-sonnet-4-5"),
            selectedModel = PREVIEW_SELECTED_MODEL
        ),
        extraKeys = listOf(
            SettingsNavKey,
            ProvidersNavKey,
            ProviderAuthNavKey("anthropic")
        )
    )
}

@Preview(showBackground = true)
@Composable
private fun ChatScreenAuthMethodChoicePreview() {
    PreviewChatScreen(
        uiState = ChatUiState(
            status = ChatStatus.Ready,
            providerOptions = PREVIEW_PROVIDER_OPTIONS,
            modelOptions = PREVIEW_MODEL_OPTIONS,
            selectedModel = PREVIEW_SELECTED_MODEL
        ),
        extraKeys = listOf(SettingsNavKey, ProvidersNavKey, ProviderAuthNavKey("zai")),
        authPrompts = { providerId ->
            if (providerId == "zai") {
                listOf(CatalogAuthPrompt("ZAI_API_KEY", "Enter Z.AI API key", secret = true))
            } else {
                emptyList()
            }
        },
        authMethods = { providerId ->
            if (providerId ==
                "zai"
            ) {
                PREVIEW_AUTH_METHODS
            } else {
                emptyList()
            }
        }
    )
}

@Preview(showBackground = true)
@Composable
private fun ChatScreenAuthFlowPreview() {
    PreviewChatScreen(
        uiState = ChatUiState(
            status = ChatStatus.Ready,
            providerOptions = PREVIEW_PROVIDER_OPTIONS,
            modelOptions = PREVIEW_MODEL_OPTIONS,
            selectedModel = PREVIEW_SELECTED_MODEL
        ),
        login = ProviderAuthFlow(
            events = listOf(
                AuthEvent.Info("Open the link and sign in", emptyList()),
                AuthEvent.AuthUrl(
                    "https://auth.example.invalid/authorize",
                    "Approve the request"
                ),
                AuthEvent.DeviceCode("ABCD-1234", "https://verify.example.invalid/device"),
                AuthEvent.Progress("Waiting for approval")
            ),
            pendingPrompt = AuthPrompt.ManualCode(
                message = "Enter the code shown in the browser"
            )
        ),
        extraKeys = listOf(
            SettingsNavKey,
            ProvidersNavKey,
            ProviderAuthNavKey("zai"),
            ProviderLoginNavKey("zai")
        ),
        authMethods = { providerId ->
            if (providerId ==
                "zai"
            ) {
                PREVIEW_AUTH_METHODS
            } else {
                emptyList()
            }
        }
    )
}

private val PREVIEW_TREE_ROWS = listOf(
    TreeRow(
        id = "u1",
        parentId = null,
        indent = 0,
        connector = TreeConnector.NONE,
        gutters = emptyList(),
        isOnActivePath = true,
        isCurrentLeaf = false,
        isFoldable = false,
        body = TreeRowBody.Text("You: Hello there")
    ),
    TreeRow(
        id = "a1",
        parentId = "u1",
        indent = 0,
        connector = TreeConnector.NONE,
        gutters = emptyList(),
        isOnActivePath = true,
        isCurrentLeaf = true,
        isFoldable = false,
        body = TreeRowBody.Text("Assistant: Hi! How can I help?")
    )
)

@Preview(showBackground = true)
@Composable
private fun ChatScreenChatViewPreview() {
    PreviewChatScreen(
        ChatUiState(
            status = ChatStatus.Ready,
            modelOptions = PREVIEW_MODEL_OPTIONS,
            selectedModel = PREVIEW_SELECTED_MODEL,
            activeSessionId = "s1",
            sessionSummariesLoaded = true,
            sessionSummaries = listOf(
                SessionInfo(
                    id = "s1",
                    path = java.io.File("/tmp/s1.jsonl"),
                    createdAt = 0L,
                    modified = 0L,
                    messageCount = 1,
                    firstMessage = "Preview chat",
                    allMessagesText = "Preview chat"
                )
            ),
            messages = listOf(
                TranscriptRow.Chat("m1", UserMessage.ofText("Hello there"))
            )
        )
    )
}

@Preview(showBackground = true)
@Composable
private fun ChatScreenTreeViewPreview() {
    PreviewChatScreen(
        ChatUiState(
            status = ChatStatus.Ready,
            modelOptions = PREVIEW_MODEL_OPTIONS,
            selectedModel = PREVIEW_SELECTED_MODEL,
            activeSessionId = "s1",
            treeRows = PREVIEW_TREE_ROWS
        ),
        conversationView = ConversationView.Tree
    )
}

@Preview(showBackground = true)
@Composable
private fun ChatScreenReadyStreamingPreview() {
    PreviewChatScreen(
        ChatUiState(
            status = ChatStatus.Ready,
            modelOptions = PREVIEW_MODEL_OPTIONS,
            selectedModel = PREVIEW_SELECTED_MODEL,
            activeSessionId = "s1",
            sessionSummariesLoaded = true,
            sessionSummaries = listOf(
                SessionInfo(
                    id = "s1",
                    path = java.io.File("/tmp/s1.jsonl"),
                    createdAt = 0L,
                    modified = 0L,
                    messageCount = 2,
                    firstMessage = "Preview chat",
                    allMessagesText = "Preview chat"
                )
            ),
            messages = listOf(
                TranscriptRow.Chat("m1", UserMessage.ofText("Hello there")),
                run {
                    val message = AssistantMessage(
                        content = listOf(TextContent("Hi! How can I help?")),
                        api = "preview",
                        provider = "preview",
                        model = "preview"
                    )
                    TranscriptRow.Chat(
                        "m2",
                        message,
                        // Previews parse inline: inspection-mode rendering,
                        // like the renderer's own preview defaults.
                        buildMarkdownBlocks(message.content, ::parseMarkdown)
                    )
                }
            ),
            isStreaming = true
        ),
        streaming = StreamingUiState(
            streaming = StreamingMessageUi(
                tail = StreamingTailUi(index = 0, thinking = false, text = "Sure, ")
            )
        )
    )
}
