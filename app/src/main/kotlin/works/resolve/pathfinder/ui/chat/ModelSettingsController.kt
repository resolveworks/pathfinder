package works.resolve.pathfinder.ui.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import works.resolve.pathfinder.R
import works.resolve.pathfinder.ai.Model
import works.resolve.pathfinder.ai.ModelThinkingLevel
import works.resolve.pathfinder.ai.providers.ProviderCatalog
import works.resolve.pathfinder.codingagent.core.AgentSession
import works.resolve.pathfinder.codingagent.core.SessionError
import works.resolve.pathfinder.codingagent.core.SettingsManager
import works.resolve.pathfinder.runtime.resolvePickerModelScope

/**
 * Model/thinking-settings ownership: the startup default, thinking default,
 * and model scope, plus the live session's model/thinking switches (pi's
 * picker gestures). Runs in [scope]; failures surface through [onError].
 */
internal class ModelSettingsController(
    private val scope: CoroutineScope,
    private val settingsManager: SettingsManager,
    private val catalog: ProviderCatalog,
    /** Resolves a provider/model pair to the effective request model; throwing input is surfaced as a safe unknown-model error. */
    private val modelResolver: (providerId: String, modelId: String) -> Model,
    /** The bound session; null while none is bound. */
    private val agent: () -> AgentSession?,
    /** The credential-derived surfaces scope curation resolves against (the credentials controller's live snapshot). */
    private val modelOptions: () -> List<ModelOption>,
    private val availableModels: () -> List<Model>,
    /** Re-projects tree rows after a session-applied model/thinking change. */
    private val onSessionApplied: () -> Unit,
    private val onError: (message: UiString, cause: Throwable?) -> Unit,
    /** Non-failing notices shown on the same snackbar surface. */
    private val onWarning: (message: UiString) -> Unit
) {
    /** Persisted model settings projection ([ChatUiState.defaultModel] and friends mirror this). */
    data class State(
        val defaultModel: ModelOption? = null,
        val defaultThinkingLevel: ModelThinkingLevel? = null,
        val enabledModels: List<String>? = null,
        /** [enabledModels] resolved against the available models; null = no curated scope. */
        val scopedModelKeys: Set<String>? = null
    )

    private val _state = MutableStateFlow(State())

    val state: StateFlow<State> = _state.asStateFlow()

    fun selectModel(providerId: String, modelId: String, persist: Boolean) {
        scope.launch { selectModelInternal(providerId, modelId, persist) }
    }

    fun toggleModelScope(providerId: String, modelId: String, checked: Boolean) {
        scope.launch { toggleModelScopeInternal(providerId, modelId, checked) }
    }

    /**
     * Switches the live session's thinking level for the next provider request.
     * To also persist the default, use [setThinkingLevelDefault].
     */
    fun selectThinkingLevel(level: ModelThinkingLevel) {
        scope.launch {
            val session = agent() ?: return@launch
            try {
                session.setThinkingLevel(level)
            } catch (e: CancellationException) {
                throw e
            } catch (e: SessionError) {
                onError(UiString(R.string.error_session_save), e)
                return@launch
            } catch (e: Exception) {
                onError(UiString(R.string.error_thinking_switch), e)
                return@launch
            }
            onSessionApplied()
        }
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
        scope.launch {
            val session = agent()
            if (session != null) {
                try {
                    session.setThinkingLevel(level, persist = true)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: SessionError) {
                    onError(UiString(R.string.error_session_save), e)
                    return@launch
                } catch (e: Exception) {
                    onError(UiString(R.string.error_thinking_switch), e)
                    return@launch
                }
            } else {
                try {
                    settingsManager.setDefaultThinkingLevel(level)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    onError(UiString(R.string.error_settings_save), e)
                    return@launch
                }
            }
            surfaceSettingsErrors()
            projectSettings()
            if (session != null) {
                onSessionApplied()
            }
        }
    }

    /** Catalog display projection of a live session's model; null when unknown. */
    fun modelOption(model: Model): ModelOption? = selectedModelProjection(model)

    private suspend fun selectModelInternal(providerId: String, modelId: String, persist: Boolean) {
        val session = agent()
        if (session == null) {
            if (persist) return saveDefaultWithoutSession(providerId, modelId)
            onError(UiString(R.string.error_config_invalid), null)
            return
        }
        val model = try {
            modelResolver(providerId, modelId.trim())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onError(UiString(R.string.error_unknown_model), e)
            return
        }
        // No availability pre-check: the picker only offers
        // credential-filtered models (pi's split), and setModel validates
        // auth itself.
        try {
            session.setModel(model, persist = persist)
        } catch (e: CancellationException) {
            throw e
        } catch (e: SessionError) {
            // The switch precedes model_change, and settings may already be
            // saved if the later thinking_level_change append failed.
            onError(UiString(R.string.error_session_save), e)
        } catch (e: Exception) {
            onError(UiString(R.string.error_model_switch), e)
            return
        }
        if (persist) {
            surfaceSettingsErrors()
            projectSettings()
        }
        // The chip follows the agent's state emission; the branch entries
        // need a separate tree projection.
        onSessionApplied()
    }

    private suspend fun saveDefaultWithoutSession(providerId: String, modelId: String) {
        try {
            settingsManager.setDefaultModelAndProvider(providerId, modelId.trim())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onError(UiString(R.string.error_settings_save), e)
            return
        }
        surfaceSettingsErrors()
        projectSettings()
    }

    private suspend fun toggleModelScopeInternal(
        providerId: String,
        modelId: String,
        checked: Boolean
    ) {
        val modelOptions = modelOptions()
        val reference = "$providerId/$modelId"
        // The curated list is written in display order; an absent scope
        // materializes as "everything currently offered" on first edit.
        val displayOrder = modelOptions.map(ModelOption::key)
        val storedList = settingsManager.getEnabledModels()
        val current = storedList?.toSet() ?: displayOrder.toSet()
        val next = if (checked) current + reference else current - reference
        val stored = storedList.orEmpty()
        // Preserve stored references not currently displayed (e.g. of a
        // provider whose credential was removed) in their stored order.
        val ordered =
            displayOrder.filter { it in next } + stored.filter { it !in displayOrder && it in next }
        // As in pi: a FULL selection persists as the unset scope, but an
        // EMPTY selection persists as an empty list (which behaves as no
        // scope downstream). Fullness is set equality — preserved stale
        // references keep the list materialized.
        val availableKeys = displayOrder.toSet()
        val fullSelection = availableKeys.isNotEmpty() &&
            next.size == availableKeys.size && next.all { it in availableKeys }
        val scope = if (fullSelection) null else ordered
        try {
            settingsManager.setEnabledModels(scope)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onError(UiString(R.string.error_settings_save), e)
            return
        }
        surfaceSettingsErrors()
        projectSettings(reportScopeWarnings = true)
    }

    /** Refreshes the picker and bound session from the same effective scope. */
    fun projectSettings(reportScopeWarnings: Boolean = false) {
        val settings = settingsManager.getSettings()
        val defaultModel = settings
            .takeIf { !it.defaultProvider.isNullOrBlank() && !it.defaultModel.isNullOrBlank() }
            ?.let { selectedModelProjection(it.defaultProvider!!, it.defaultModel!!) }
        val resolved = settings.enabledModels
            ?.takeIf { it.isNotEmpty() }
            ?.let { resolvePickerModelScope(it, catalog, availableModels()) }
        val scopedModels = resolved?.scopedModels.orEmpty()
        agent()?.setScopedModels(scopedModels)
        _state.update {
            State(
                defaultModel = defaultModel,
                defaultThinkingLevel = settings.defaultThinkingLevel,
                enabledModels = settings.enabledModels,
                scopedModelKeys = scopedModels.takeIf { it.isNotEmpty() }
                    ?.mapTo(mutableSetOf()) { "${it.model.provider}/${it.model.id}" }
            )
        }
        if (reportScopeWarnings) {
            resolved?.diagnostics?.forEach { diagnostic ->
                onWarning(UiString(R.string.warning_model_scope, listOf(diagnostic.message)))
            }
        }
    }

    /** Catalog display projection of a provider/model pair; null when unknown. */
    private fun selectedModelProjection(providerId: String, modelId: String): ModelOption? {
        val provider = catalog.getProvider(providerId) ?: return null
        if (modelId.isBlank()) return null
        val model = provider.model(modelId) ?: return null
        return ModelOption(
            providerId = provider.id,
            providerName = provider.name,
            modelId = model.id,
            name = model.name
        )
    }

    private fun selectedModelProjection(model: Model): ModelOption? =
        selectedModelProjection(model.provider, model.id)

    /**
     * The shared settings manager records write failures instead of
     * throwing (pi's SettingsManager.save); drain them after mutations and
     * surface each as a safe settings error.
     */
    private fun surfaceSettingsErrors() {
        for (error in settingsManager.drainErrors()) {
            onError(UiString(R.string.error_settings_save), error)
        }
    }
}
