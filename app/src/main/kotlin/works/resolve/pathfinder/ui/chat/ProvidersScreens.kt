package works.resolve.pathfinder.ui.chat

import android.content.ClipData
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import works.resolve.pathfinder.R
import works.resolve.pathfinder.ai.auth.AuthEvent
import works.resolve.pathfinder.ai.auth.AuthMethodInfo
import works.resolve.pathfinder.ai.auth.AuthPrompt
import works.resolve.pathfinder.ai.auth.AuthType
import works.resolve.pathfinder.ai.providers.AuthPrompt as CatalogAuthPrompt
import works.resolve.pathfinder.ui.openInCustomTab

/** Providers screen (pi's /login list). */
@Composable
internal fun ProvidersContent(
    providerOptions: List<ProviderOption>,
    onOpenProvider: (providerId: String) -> Unit
) {
    ProviderListContent(
        providerOptions = providerOptions,
        searchHint = stringResource(R.string.provider_search_hint),
        onOpenProvider = onOpenProvider
    )
}

/** Search-providers screen (Settings ▸ Search providers): API-key auth only. */
@Composable
internal fun SearchProvidersContent(
    providerOptions: List<ProviderOption>,
    activeProviderId: String,
    onSetActive: (providerId: String) -> Unit,
    onRefresh: () -> Unit,
    onOpenProvider: (providerId: String) -> Unit
) {
    LaunchedEffect(Unit) { onRefresh() }
    ProviderListContent(
        providerOptions = providerOptions,
        searchHint = stringResource(R.string.search_provider_search_hint),
        activeProviderId = activeProviderId,
        onSetActive = onSetActive,
        onOpenProvider = onOpenProvider
    )
}

@Composable
private fun ProviderListContent(
    providerOptions: List<ProviderOption>,
    searchHint: String,
    onOpenProvider: (providerId: String) -> Unit,
    activeProviderId: String? = null,
    onSetActive: (providerId: String) -> Unit = {}
) {
    var query by rememberSaveable { mutableStateOf("") }
    val activeDescription = stringResource(R.string.search_provider_active)
    val filtered = providerOptions.filter { option ->
        val q = query.trim()
        q.isEmpty() || option.name.contains(q, ignoreCase = true) ||
            option.id.contains(q, ignoreCase = true)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            label = { Text(searchHint) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        if (filtered.isEmpty()) {
            Text(
                text = stringResource(R.string.no_matching_providers),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            LazyColumn {
                items(filtered, key = ProviderOption::id) { option ->
                    val status = when {
                        option.statusUnavailable -> R.string.provider_status_unavailable
                        option.configured -> R.string.provider_status_configured
                        else -> R.string.provider_status_unconfigured
                    }
                    ListItem(
                        headlineContent = { Text(option.name) },
                        supportingContent = { Text(option.id) },
                        leadingContent = activeProviderId?.let {
                            {
                                RadioButton(
                                    selected = option.id == activeProviderId,
                                    onClick = { onSetActive(option.id) },
                                    modifier = Modifier.semantics {
                                        contentDescription = activeDescription
                                    }
                                )
                            }
                        },
                        trailingContent = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = stringResource(status),
                                    color = if (option.configured) {
                                        MaterialTheme.colorScheme.secondary
                                    } else {
                                        MaterialTheme.colorScheme.outline
                                    },
                                    style = MaterialTheme.typography.labelMedium
                                )
                                Icon(
                                    Icons.AutoMirrored.Filled.KeyboardArrowRight,
                                    contentDescription = null
                                )
                            }
                        },
                        modifier = Modifier.clickable { onOpenProvider(option.id) }
                    )
                    HorizontalDivider()
                }
            }
        }
    }
}

/**
 * Credential form for one provider (pi's auth dialog): one field per catalog
 * prompt — the first is the credential itself, masked when its prompt is
 * secret (an API key) and plain otherwise (e.g. SearXNG's instance URL);
 * later prompts fill env slots. Inputs live in plain Compose memory only: never saved across process
 * death, never logged. The form is popped (and its inputs disposed) only
 * after the save is confirmed — the provider flipping to configured in the
 * surrounding entry — so a failed save retains them for correction.
 */
@Composable
internal fun ProviderAuthContent(
    prompts: List<CatalogAuthPrompt>,
    onSave: (apiKeyInput: String, envInputs: Map<String, String>) -> Unit,
    onClose: () -> Unit
) {
    var apiKeyInput by remember { mutableStateOf("") }
    val envInputs = remember(prompts) { mutableStateMapOf<String, String>() }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        prompts.forEachIndexed { index, prompt ->
            val isCredential = index == 0
            OutlinedTextField(
                value = if (isCredential) apiKeyInput else envInputs[prompt.envKey].orEmpty(),
                onValueChange = {
                    if (isCredential) apiKeyInput = it else envInputs[prompt.envKey] = it
                },
                label = { Text(prompt.message) },
                visualTransformation = if (prompt.secret) {
                    PasswordVisualTransformation()
                } else {
                    VisualTransformation.None
                },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = { onSave(apiKeyInput, envInputs.toMap()) }
            ) {
                Text(stringResource(R.string.action_save))
            }
            TextButton(onClick = onClose) { Text(stringResource(R.string.action_cancel)) }
        }
    }
}

/**
 * The provider's page: with usable configuration, the signed-in state (its
 * model-scope curator — the leave action, pi's /logout, lives in the top
 * bar as [ProviderLeaveAction]); otherwise the provider's login methods
 * (pi's /login method selection) — an API-key method opens the credential
 * form ([ProviderApiKeyNavKey]), any other begins its login
 * ([ProviderLoginNavKey]). The page follows the credential, so saving or
 * signing out swaps its content in place.
 */
@Composable
internal fun ProviderAuthScreen(
    provider: ProviderOption,
    methods: List<AuthMethodInfo>,
    onRetry: () -> Unit,
    onOpenApiKeyForm: () -> Unit,
    onBeginLogin: (method: AuthMethodInfo) -> Unit,
    modelOptions: List<ModelOption> = emptyList(),
    /** The curated scope's resolved model keys; null = everything checked. */
    scopedModelKeys: Set<String>? = null,
    onToggleModelScope: (providerId: String, modelId: String, checked: Boolean) -> Unit =
        { _, _, _ -> }
) {
    if (provider.statusUnavailable) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(stringResource(R.string.provider_status_recovery))
            Button(onClick = onRetry) { Text(stringResource(R.string.action_retry)) }
        }
        return
    }

    if (provider.configured) {
        StoredProviderContent(
            provider = provider,
            modelOptions = modelOptions,
            scopedModelKeys = scopedModelKeys,
            onToggleModelScope = onToggleModelScope
        )
        return
    }

    if (methods.isEmpty()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(24.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = stringResource(R.string.auth_no_methods),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
        }
        return
    }

    AuthMethodSelectorContent(
        methods = methods,
        onSelect = { method ->
            if (method.type == AuthType.API_KEY) {
                onOpenApiKeyForm()
            } else {
                onBeginLogin(method)
            }
        }
    )
}

/**
 * The signed-in state's body: the model-scope curator, nothing else — the
 * leave action lives in the top bar ([ProviderLeaveAction]); once the
 * credential is gone the surrounding page flips back to its login
 * surfaces.
 *
 * The curator lives here because [modelOptions] covers configured
 * providers only: the list vanishes with the credential and never renders
 * for search providers (no chat models).
 */
@Composable
internal fun StoredProviderContent(
    provider: ProviderOption,
    modelOptions: List<ModelOption> = emptyList(),
    scopedModelKeys: Set<String>? = null,
    onToggleModelScope: (providerId: String, modelId: String, checked: Boolean) -> Unit =
        { _, _, _ -> }
) {
    val models = modelOptions.filter { it.providerId == provider.id }
    var query by rememberSaveable { mutableStateOf("") }
    val trimmed = query.trim()
    val visibleModels = if (trimmed.isEmpty()) {
        models
    } else {
        models.filter { option ->
            option.name.contains(trimmed, ignoreCase = true) ||
                option.modelId.contains(trimmed, ignoreCase = true)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        if (models.isNotEmpty()) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                placeholder = { Text(stringResource(R.string.search_hint)) },
                trailingIcon = {
                    if (query.isNotEmpty()) {
                        IconButton(onClick = { query = "" }) {
                            Icon(
                                Icons.Filled.Close,
                                contentDescription = stringResource(R.string.search_clear)
                            )
                        }
                    }
                }
            )
            if (visibleModels.isEmpty()) {
                Text(
                    text = stringResource(R.string.models_search_no_matches),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                Column {
                    visibleModels.forEach { option ->
                        val checked = scopedModelKeys?.contains(option.key) ?: true
                        ListItem(
                            headlineContent = { Text(option.name) },
                            supportingContent = { Text(option.modelId) },
                            trailingContent = {
                                Checkbox(
                                    checked = checked,
                                    onCheckedChange = {
                                        onToggleModelScope(
                                            option.providerId,
                                            option.modelId,
                                            it
                                        )
                                    }
                                )
                            },
                            modifier = Modifier.clickable {
                                onToggleModelScope(option.providerId, option.modelId, !checked)
                            }
                        )
                        HorizontalDivider()
                    }
                }
            }
        }
    }
}

/**
 * The stored credential's single leave action (pi's /logout), carried by
 * the top bar beside the provider's own name. It labels the stored
 * credential kind ("Log out" for accounts, "Forget provider" for API
 * keys) and confirms before removing; the page below follows the
 * credential and swaps back to its login surfaces.
 */
@Composable
internal fun ProviderLeaveAction(provider: ProviderOption, onRemove: () -> Unit) {
    var confirmRemove by remember { mutableStateOf(false) }
    val isAccount = provider.authType == AuthType.OAUTH
    val removeLabel =
        if (isAccount) R.string.action_sign_out else R.string.action_remove_provider

    TextButton(
        onClick = { confirmRemove = true },
        colors = ButtonDefaults.textButtonColors(
            contentColor = MaterialTheme.colorScheme.error
        )
    ) {
        Text(stringResource(removeLabel))
    }

    if (confirmRemove) {
        val name = provider.name
        AlertDialog(
            onDismissRequest = { confirmRemove = false },
            title = { Text(stringResource(removeLabel)) },
            text = {
                val messageRes = if (isAccount) {
                    R.string.sign_out_confirm
                } else {
                    R.string.remove_provider_confirm
                }
                Text(stringResource(messageRes, name))
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmRemove = false
                        onRemove()
                    },
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.error
                    )
                ) {
                    Text(stringResource(removeLabel))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmRemove = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }
}

/** pi's auth-type selector; the top bar already names the provider. */
@Composable
private fun AuthMethodSelectorContent(
    methods: List<AuthMethodInfo>,
    onSelect: (method: AuthMethodInfo) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp)
    ) {
        methods.forEach { method ->
            ListItem(
                headlineContent = { Text(method.label) },
                supportingContent = {
                    Text(
                        stringResource(
                            if (method.isSubscription) {
                                R.string.auth_method_account
                            } else {
                                R.string.auth_method_api_key
                            }
                        )
                    )
                },
                trailingContent = {
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null)
                },
                modifier = Modifier.clickable { onSelect(method) }
            )
            HorizontalDivider()
        }
    }
}

/**
 * The in-flight login's own destination (pi's login dialog): events and
 * prompts keep their upstream shapes and ordering, but the phone UI
 * presents only the current action (browser button, device code, or live
 * prompt). Terminal-oriented raw URLs, progress transcripts, and the raced
 * manual-code fallback are intentionally not rendered.
 */
@Composable
internal fun ProviderLoginScreen(flow: ProviderAuthFlow, onSubmit: (answer: String) -> Unit) {
    val context = LocalContext.current
    val browserEvent = flow.events.lastOrNull {
        it is AuthEvent.AuthUrl || it is AuthEvent.DeviceCode
    }
    val infoEvent = flow.events.filterIsInstance<AuthEvent.Info>().lastOrNull()
    val prompt = flow.pendingPrompt?.takeUnless { it is AuthPrompt.ManualCode }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        when {
            browserEvent != null -> AuthEventItem(
                event = browserEvent,
                onOpenUri = context::openInCustomTab
            )

            prompt != null -> AuthPromptItem(prompt = prompt, onSubmit = onSubmit)

            infoEvent != null -> AuthEventItem(
                event = infoEvent,
                onOpenUri = context::openInCustomTab
            )

            // No event yet: the login itself is starting (e.g. the
            // device-code request); a bare loading cue until it lands.
            else -> Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator(
                    strokeWidth = 2.dp,
                    modifier = Modifier.size(24.dp)
                )
            }
        }
    }
}

/** One actionable login event, without exposing its raw URL. */
@Composable
private fun AuthEventItem(event: AuthEvent, onOpenUri: (url: String) -> Unit) {
    when (event) {
        is AuthEvent.Info -> {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(event.message, style = MaterialTheme.typography.bodyMedium)
                event.links.forEach { link ->
                    FilledTonalButton(onClick = { onOpenUri(link.url) }) {
                        Text(link.label ?: stringResource(R.string.auth_more_info))
                    }
                }
            }
        }

        is AuthEvent.AuthUrl -> {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.auth_continue_browser),
                    style = MaterialTheme.typography.bodyMedium
                )
                Button(onClick = { onOpenUri(event.url) }) {
                    Text(stringResource(R.string.auth_open_browser))
                }
            }
        }

        is AuthEvent.DeviceCode -> {
            val clipboard = LocalClipboard.current
            val scope = rememberCoroutineScope()
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.auth_continue_browser),
                    style = MaterialTheme.typography.bodyMedium
                )
                Text(
                    text = stringResource(R.string.auth_user_code, event.userCode),
                    style = MaterialTheme.typography.titleMedium
                )
                if (!event.offersBrowser) {
                    Text(event.verificationUri, style = MaterialTheme.typography.bodySmall)
                }
                if (event.offersBrowser) {
                    Button(onClick = { onOpenUri(event.verificationUri) }) {
                        Text(stringResource(R.string.auth_open_browser))
                    }
                }
                if (event.offersCodeCopy) {
                    FilledTonalButton(
                        onClick = {
                            scope.launch {
                                clipboard.setClipEntry(
                                    ClipEntry(ClipData.newPlainText(null, event.userCode))
                                )
                            }
                        }
                    ) {
                        Text(stringResource(R.string.auth_copy_code))
                    }
                }
            }
        }

        is AuthEvent.Progress -> Unit
    }
}

/**
 * [AuthPrompt.ManualCode] is pi's fallback for completing the flow in a
 * remote browser (raced against the callback server); the login screen
 * filters it because Pathfinder's browser runs on the same device.
 */
@Composable
private fun AuthPromptItem(prompt: AuthPrompt, onSubmit: (answer: String) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        when (prompt) {
            is AuthPrompt.Select -> {
                prompt.options.forEach { option ->
                    ListItem(
                        headlineContent = { Text(option.label) },
                        supportingContent = option.description?.let { desc -> { Text(desc) } },
                        modifier = Modifier.clickable { onSubmit(option.id) }
                    )
                    HorizontalDivider()
                }
            }

            // MANUAL_CODE is filtered upstream; a total when keeps a new
            // prompt kind from crashing — it renders as plain text input.
            is AuthPrompt.Text -> AuthPromptField(
                message = prompt.message,
                placeholder = prompt.placeholder,
                secret = false,
                onSubmit = onSubmit
            )

            is AuthPrompt.Secret -> AuthPromptField(
                message = prompt.message,
                placeholder = prompt.placeholder,
                secret = true,
                onSubmit = onSubmit
            )

            is AuthPrompt.ManualCode -> AuthPromptField(
                message = prompt.message,
                placeholder = prompt.placeholder,
                secret = false,
                onSubmit = onSubmit
            )
        }
    }
}

/** Ephemeral answer field, keyed by the prompt so a new prompt resets it; never rememberSaveable. */
@Composable
private fun AuthPromptField(
    message: String,
    placeholder: String?,
    secret: Boolean,
    onSubmit: (answer: String) -> Unit
) {
    var answer by remember(message) { mutableStateOf("") }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = answer,
            onValueChange = { answer = it },
            label = { Text(message) },
            placeholder = { placeholder?.let { Text(it) } },
            visualTransformation = if (secret) {
                PasswordVisualTransformation()
            } else {
                VisualTransformation.None
            },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { onSubmit(answer) }),
            modifier = Modifier.fillMaxWidth()
        )
        Button(onClick = { onSubmit(answer) }) {
            Text(stringResource(R.string.action_submit))
        }
    }
}
