// The file name mirrors pi's sdk.ts factory, not the result class it declares.
@file:Suppress("ktlint:standard:filename")

package works.resolve.pathfinder.codingagent.core

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import works.resolve.pathfinder.agent.Agent
import works.resolve.pathfinder.agent.AgentTool
import works.resolve.pathfinder.agent.StreamFn
import works.resolve.pathfinder.ai.Model
import works.resolve.pathfinder.ai.ModelThinkingLevel
import works.resolve.pathfinder.ai.Models
import works.resolve.pathfinder.ai.SimpleStreamOptions
import works.resolve.pathfinder.ai.clampThinkingLevel
import works.resolve.pathfinder.ai.modelThinkingLevelFromWire
import works.resolve.pathfinder.codingagent.utils.ToolImageDecoder

/**
 * Warning when the session's saved model could not be restored: the failed
 * model and, once known, the replacement that ran instead. pi's runtime
 * hands consumers a ready-made `modelFallbackMessage` string; here the
 * runtime stays presentation-free and callers phrase it in their UI layer.
 */
data class ModelFallback(
    val failedProvider: String,
    val failedModelId: String,
    val usedProvider: String? = null,
    val usedModelId: String? = null
)

class NoModelsAvailableException : IllegalStateException(formatNoModelsAvailableMessage())

/** Result of [createAgentSession]. */
data class CreateAgentSessionResult(
    val session: AgentSession,
    val modelFallback: ModelFallback?,
    /** Scope warnings collected while resolving the session’s model. */
    val diagnostics: List<ModelScopeDiagnostic> = emptyList()
)

/**
 * pi's createAgentSession (core/sdk.ts), ported as the single owner of
 * startup ordering: branch fold, model restore/fallback via
 * [findInitialModel], thinking-level resolution and clamping, agent
 * construction, transcript restoration, and configuration seeding for new
 * sessions — [AgentSession] receives an already-restored agent.
 *
 * Divergences: pi wires the stream function and resource loading inside
 * the factory; here the app owns transports, so the [StreamFn] (plus agent
 * tools and stream options) is passed in. And pi tolerates a session with
 * no resolvable model (Agent's model is optional); Pathfinder's [Agent]
 * requires one, so an empty resolution throws instead. The resource
 * loader, extensions, and convertToLlm wrapper are out of scope (AGENTS.md).
 *
 * Scoped models are resolved from the settings' enabledModels patterns
 * against the authenticated snapshot, and at startup the factory folds in
 * pi's main.ts buildSessionOptions scope precedence: when not continuing,
 * the saved default wins if it matches a scoped model, else the first
 * scoped model is used, and the chosen entry's pattern thinking level is
 * the initial thinking level.
 */
suspend fun createAgentSession(
    manager: SessionManager,
    settingsManager: SettingsManager,
    models: Models,
    /**
     * pi's ModelRuntime.hasConfiguredAuth seam: cheap configured-provider
     * presence, consulted on the session-restore path where pi does not
     * re-run auth resolution (which can refresh OAuth tokens). The app wires
     * its credential-presence projection (ProviderAuthService.isConfigured);
     * tests wire fakes.
     */
    hasConfiguredAuth: suspend (providerId: String) -> Boolean,
    streamFn: StreamFn,
    tools: List<AgentTool> = emptyList(),
    /** Custom persona replacing the built-in preamble. */
    customPrompt: String? = null,
    /** Text appended as the addendum section. */
    appendSystemPrompt: String = "",
    streamOptions: SimpleStreamOptions = SimpleStreamOptions(),
    /** Dispatcher for the session's prompt loop; see [AgentSession]. */
    loopDispatcher: CoroutineDispatcher = Dispatchers.Default,
    /** A host may resolve its effective scope separately from the persisted preferences. */
    modelScope: ResolveModelScopeResult? = null,
    toolImageDecoder: ToolImageDecoder? = null
): CreateAgentSessionResult {
    val existingSession = manager.buildSessionProjection()
    val hasExistingSession = existingSession.messages.isNotEmpty()
    val hasThinkingEntry = manager.getBranch().any { it is ThinkingLevelEntry }

    val scope = modelScope ?: settingsManager.getEnabledModels()
        ?.takeIf { it.isNotEmpty() }
        ?.let { resolveModelScope(it, models.getAvailableSnapshot()) }
        ?: ResolveModelScopeResult(emptyList(), emptyList())
    val scopedModels = scope.scopedModels

    var model: Model? = null
    var modelFallback: ModelFallback? = null
    var scopedThinkingLevel: ModelThinkingLevel? = null

    if (hasExistingSession && existingSession.model != null) {
        val restored =
            models.getModel(existingSession.model.provider, existingSession.model.modelId)
        if (restored != null && hasConfiguredAuth(restored.provider)) {
            model = restored
        }
        if (model == null) {
            modelFallback = ModelFallback(
                failedProvider = existingSession.model.provider,
                failedModelId = existingSession.model.modelId
            )
        }
    }

    if (model == null && !hasExistingSession && scopedModels.isNotEmpty()) {
        // pi's main.ts buildSessionOptions prefers the saved default when it
        // matches a scoped model, else falls back to the first scoped model;
        // the chosen entry's explicit pattern thinking level wins at startup.
        val saved = settingsManager.getDefaultProvider()?.let { provider ->
            settingsManager.getDefaultModel()?.let { models.getModel(provider, it) }
        }
        val chosen =
            scopedModels.firstOrNull { saved != null && Models.modelsAreEqual(it.model, saved) }
                ?: scopedModels.first()
        model = chosen.model
        scopedThinkingLevel = chosen.thinkingLevel
    }

    if (model == null) {
        val result = findInitialModel(
            scopedModels = scopedModels,
            isContinuing = hasExistingSession,
            defaultProvider = settingsManager.getDefaultProvider(),
            defaultModelId = settingsManager.getDefaultModel(),
            defaultThinkingLevel = settingsManager.getDefaultThinkingLevel(),
            modelThinkingLevels = settingsManager.getAllModelThinkingLevels(),
            models = models,
            hasConfiguredAuth = hasConfiguredAuth
        )
        model = result.model
        // findInitialModel's thinking level is ignored here, as in pi's
        // sdk.ts: the resolution below re-derives it from the session fold
        // and settings.
        if (model == null) {
            throw NoModelsAvailableException()
        }
        modelFallback = modelFallback?.copy(
            usedProvider = model.provider,
            usedModelId = model.id
        )
    }

    var thinkingLevel: ModelThinkingLevel? = scopedThinkingLevel
    if (hasExistingSession) {
        // Divergence: pi casts the folded string; an invalid fold falls
        // back to the default level rather than failing.
        val folded =
            if (hasThinkingEntry) {
                modelThinkingLevelFromWire(
                    existingSession.thinkingLevel
                )
            } else {
                null
            }
        thinkingLevel =
            folded ?: settingsManager.getDefaultThinkingLevel() ?: DEFAULT_THINKING_LEVEL
    }
    if (thinkingLevel == null) {
        thinkingLevel = settingsManager.getModelThinkingLevel(model.provider, model.id)
    }
    if (thinkingLevel == null) {
        thinkingLevel = settingsManager.getDefaultThinkingLevel() ?: DEFAULT_THINKING_LEVEL
    }
    thinkingLevel = clampThinkingLevel(model, thinkingLevel)

    val agent =
        Agent(
            model = model,
            streamOptions = streamOptions,
            tools = emptyList(),
            streamFn = streamFn
        )
    // pi passes initialState {systemPrompt: "", tools: []}: the prompt and
    // tool loadout are transcript state, applied by the session's
    // prompt-time loadout preparation — never seeded here. pi applies the
    // resolved thinking level in the Agent's initialState; the Agent
    // constructor has no level parameter, so it is applied right after.
    agent.setThinkingLevel(thinkingLevel)

    if (hasExistingSession) {
        if (!hasThinkingEntry) {
            manager.appendThinkingLevelChange(thinkingLevel.wire)
        }
    } else {
        manager.appendModelChange(model.provider, model.id)
        manager.appendThinkingLevelChange(thinkingLevel.wire)
    }

    val session = AgentSession(
        agent = agent,
        manager = manager,
        settingsManager = settingsManager,
        scopedModels = scopedModels,
        tools = tools,
        customPrompt = customPrompt,
        appendSystemPrompt = appendSystemPrompt,
        models = models,
        hasConfiguredAuth = hasConfiguredAuth,
        loopDispatcher = loopDispatcher,
        toolImageDecoder = toolImageDecoder
    )
    if (hasExistingSession) session.restoreTranscript(existingSession)
    return CreateAgentSessionResult(
        session = session,
        modelFallback = modelFallback,
        diagnostics = scope.diagnostics
    )
}
