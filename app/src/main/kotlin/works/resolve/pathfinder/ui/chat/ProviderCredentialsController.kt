package works.resolve.pathfinder.ui.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import works.resolve.pathfinder.LoginProcessGuard
import works.resolve.pathfinder.R
import works.resolve.pathfinder.ai.Model
import works.resolve.pathfinder.ai.auth.AuthEvent
import works.resolve.pathfinder.ai.auth.AuthInteraction
import works.resolve.pathfinder.ai.auth.AuthMethodInfo
import works.resolve.pathfinder.ai.auth.AuthPrompt as AuthInteractionPrompt
import works.resolve.pathfinder.ai.auth.AuthType
import works.resolve.pathfinder.ai.auth.CredentialType
import works.resolve.pathfinder.ai.auth.LoginOptions
import works.resolve.pathfinder.ai.auth.ModelsError
import works.resolve.pathfinder.ai.auth.ProviderAuthService
import works.resolve.pathfinder.ai.auth.ProviderAvailability
import works.resolve.pathfinder.ai.providers.AuthPrompt
import works.resolve.pathfinder.ai.providers.ProviderCatalog

/**
 * LLM-provider credential operations and the credential-derived provider/model surfaces.
 * User-facing failures surface through [onError] as static, secret-free strings.
 */
internal class ProviderCredentialsController(
    private val scope: CoroutineScope,
    private val catalog: ProviderCatalog,
    private val authService: ProviderAuthService,
    private val getDeviceId: suspend () -> String,
    private val loginProcessGuard: LoginProcessGuard,
    private val onAvailabilityChanged: () -> Unit,
    private val onError: (message: UiString, cause: Throwable?) -> Unit
) {
    private var interactiveLogin: String? = null

    // Store locks cover individual reads and writes. Keep the resulting availability
    // update in the same order as the mutation, without blocking other providers.
    private val operations = catalog.providers.associate { it.id to Mutex() }
    private val availability = mutableMapOf<String, ProviderAvailability?>()

    /** Live credential-derived provider and model surfaces. */
    data class State(
        val providerOptions: List<ProviderOption> = emptyList(),
        val modelOptions: List<ModelOption> = emptyList()
    ) {
        // Session restoration may choose a different provider when auth is missing.
        // Don't make that choice on the basis of a failed credential read.
        val canStartChat: Boolean
            get() = modelOptions.isNotEmpty() && providerOptions.none { it.statusUnavailable }
    }

    private val _state = MutableStateFlow(State())

    /** The source of truth [ChatUiState.providerOptions]/[ChatUiState.modelOptions] mirror. */
    val state: StateFlow<State> = _state.asStateFlow()

    /**
     * Credential-filtered catalog models behind [State.modelOptions],
     * refreshed by [refresh]; model-scope resolution runs against this
     * snapshot (pi's getAvailableSnapshot analog).
     */
    var availableModels: List<Model> = emptyList()
        private set

    /** Only one destination can own the browser and foreground service at a time. */
    suspend fun login(providerId: String, method: AuthMethodInfo, interaction: AuthInteraction) {
        if (interactiveLogin != null) {
            onError(UiString(R.string.error_auth_in_progress), null)
            return
        }
        loginProcessGuard.setActive(true)
        interactiveLogin = providerId
        try {
            operations.getValue(providerId).withLock {
                try {
                    val deviceId = getDeviceId()
                    val options = LoginOptions(getDeviceId = { deviceId })
                    authService.login(providerId, method.type, interaction, options)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // OAuth failures can contain provider-supplied descriptions.
                    onError(UiString(R.string.error_auth_login), null)
                    return
                }
                // The credential is committed. Leaving the login destination must not
                // leave the chat's provider list showing the previous account.
                withContext(NonCancellable) { synchronize(providerId) }
            }
        } finally {
            interactiveLogin = null
            loginProcessGuard.setActive(false)
        }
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
    fun saveCredential(providerId: String, apiKeyInput: String, envInputs: Map<String, String>) {
        scope.launch {
            val provider = catalog.getProvider(providerId) ?: run {
                onError(UiString(R.string.error_unknown_provider), null)
                return@launch
            }
            // A key save must not race an in-flight account login.
            if (interactiveLogin == providerId) {
                onError(UiString(R.string.error_auth_in_progress), null)
                return@launch
            }
            // The first auth prompt is the API key; every other prompt fills
            // its env slot. An incomplete credential is rejected rather than
            // persisted.
            val newKey = apiKeyInput.trim()
            val env = buildMap<String, String> {
                provider.auth.prompts.drop(1).forEach { prompt ->
                    val value = envInputs[prompt.envKey]?.trim()
                    if (!value.isNullOrEmpty()) put(prompt.envKey, value)
                }
            }
            val missing = provider.missingAuthPrompts(newKey.ifEmpty { null }, env)
            if (newKey.isEmpty() || missing.isNotEmpty()) {
                onError(missingCredentialError(missing), null)
                return@launch
            }
            // The form's values answer the catalog's own prompts (in order)
            // through an in-memory interaction; the answers live only here,
            // never in UI state.
            val answers = buildList {
                provider.auth.prompts.forEachIndexed { index, prompt ->
                    add(if (index == 0) newKey else env[prompt.envKey].orEmpty())
                }
            }
            changeCredential(providerId) {
                authService.login(providerId, AuthType.API_KEY, FormAuthInteraction(answers))
            }
        }
    }

    /** Forgets the credential without changing the model recorded in any chat. */
    fun removeCredential(providerId: String) {
        scope.launch {
            changeCredential(providerId) { authService.logout(providerId) }
        }
    }

    private suspend fun changeCredential(providerId: String, change: suspend () -> Unit) {
        operations.getValue(providerId).withLock {
            try {
                change()
            } catch (e: ModelsError) {
                onError(UiString(R.string.error_credential_save), e)
                return
            }
            synchronize(providerId)
        }
    }

    private suspend fun synchronize(providerId: String) {
        readAvailability(providerId)
        publish()
    }

    suspend fun refresh() {
        for (provider in catalog.providers) {
            operations.getValue(provider.id).withLock { readAvailability(provider.id) }
        }
        // Publish from the latest per-provider results, not a local list that could
        // overwrite a sign-in completed while we were checking another provider.
        publish()
    }

    private suspend fun readAvailability(providerId: String) {
        availability[providerId] = try {
            authService.availability(providerId)
        } catch (e: ModelsError) {
            onError(UiString(R.string.error_provider_status), e)
            null
        }
    }

    private fun publish() {
        val available = mutableListOf<Model>()
        val modelOptions = mutableListOf<ModelOption>()
        val providerOptions = catalog.providers.map { provider ->
            val status = availability.getValue(provider.id)
            for (model in status?.availableModels.orEmpty()) {
                available += model
                modelOptions += ModelOption(provider.id, provider.name, model.id, model.name)
            }
            ProviderOption(
                id = provider.id,
                name = provider.name,
                configured = status?.configured == true,
                statusUnavailable = status == null,
                authType = when (status?.storedType) {
                    CredentialType.API_KEY -> AuthType.API_KEY
                    CredentialType.OAUTH -> AuthType.OAUTH
                    null -> null
                }
            )
        }
        availableModels = available
        _state.value = State(
            providerOptions.sortedWith(compareBy({ !it.statusUnavailable }, { it.name })),
            modelOptions.sortedWith(compareBy({ it.providerName }, { it.name }))
        )
        onAvailabilityChanged()
    }

    /**
     * Auth prompts for a provider's credential form, in catalog order: the
     * first prompt is the API key (secret); later prompts fill env slots.
     * Catalog data as-is — only envKey/message/secret exist on it.
     */
    fun providerAuthPrompts(providerId: String): List<AuthPrompt> =
        catalog.getProvider(providerId)?.auth?.prompts.orEmpty()

    /**
     * The provider's selectable auth methods, or an empty list for an
     * unknown provider. Never touches credentials.
     */
    fun providerAuthMethods(providerId: String): List<AuthMethodInfo> = try {
        authService.authMethods(providerId)
    } catch (e: ModelsError) {
        emptyList()
    }

    /** In-memory [AuthInteraction] answering fixed form values in order. */
    private class FormAuthInteraction(answers: List<String>) : AuthInteraction {
        private val remaining = ArrayDeque(answers)

        override suspend fun prompt(prompt: AuthInteractionPrompt): String = remaining.removeFirst()

        override suspend fun notify(event: AuthEvent) {}
    }

    /** Actionable, secret-free message naming the still-missing auth prompts. */
    private fun missingCredentialError(missing: List<AuthPrompt>): UiString = UiString(
        R.string.error_missing_credentials,
        listOf(
            missing.joinToString(", ") { prompt ->
                prompt.message.ifEmpty { prompt.envKey }
            }
        )
    )
}
