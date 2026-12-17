package works.resolve.pathfinder.ai.providers

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import works.resolve.pathfinder.ai.AnthropicAllowedFallbackModel
import works.resolve.pathfinder.ai.AnthropicMessagesCompat
import works.resolve.pathfinder.ai.CacheControlFormat
import works.resolve.pathfinder.ai.ChatTemplateKwargValue
import works.resolve.pathfinder.ai.GoogleCompat
import works.resolve.pathfinder.ai.InputModality
import works.resolve.pathfinder.ai.MaxTokensField
import works.resolve.pathfinder.ai.MistralConversationsCompat
import works.resolve.pathfinder.ai.Model
import works.resolve.pathfinder.ai.ModelCost
import works.resolve.pathfinder.ai.ModelCostTier
import works.resolve.pathfinder.ai.ModelInputLimits
import works.resolve.pathfinder.ai.ModelThinkingLevel
import works.resolve.pathfinder.ai.OpenAiCompletionsCompat
import works.resolve.pathfinder.ai.OpenAiResponsesCompat
import works.resolve.pathfinder.ai.PromptCacheKeyMode
import works.resolve.pathfinder.ai.Provider
import works.resolve.pathfinder.ai.ResolvedAuth
import works.resolve.pathfinder.ai.SessionAffinityFormat
import works.resolve.pathfinder.ai.ThinkingFormat
import works.resolve.pathfinder.ai.ThinkingLevelMap
import works.resolve.pathfinder.ai.ThinkingTokenBudgetField
import works.resolve.pathfinder.ai.api.AzureOpenAiCompletionsChatApi
import works.resolve.pathfinder.ai.api.ChatApiRegistry
import works.resolve.pathfinder.ai.api.OpenAICodexWebSocketSessions
import works.resolve.pathfinder.ai.auth.Credential
import works.resolve.pathfinder.ai.auth.ModelAuth
import works.resolve.pathfinder.ai.auth.ProviderAuth as RuntimeProviderAuth
import works.resolve.pathfinder.ai.filterCatalogModels
import works.resolve.pathfinder.ai.transport.HttpStreamingTransport
import works.resolve.pathfinder.ai.transport.WebSocketStreamingTransport
import works.resolve.pathfinder.ai.utils.ProviderRetry
import works.resolve.pathfinder.ai.utils.arr
import works.resolve.pathfinder.ai.utils.boolean
import works.resolve.pathfinder.ai.utils.lenientJson
import works.resolve.pathfinder.ai.utils.obj
import works.resolve.pathfinder.ai.utils.str
import works.resolve.pathfinder.ai.utils.string

data class AuthPrompt(val envKey: String, val message: String, val secret: Boolean = true)

/** OAuth capability metadata only; flow wiring lives in
 * [works.resolve.pathfinder.ai.auth.CatalogAuthRegistry]. A null
 * [loginLabel] means the OAuth provider's [name]. */
data class ProviderOAuth(
    val name: String,
    val loginLabel: String? = null,
    val isSubscription: Boolean = false
)

data class ProviderAuth(
    val label: String? = null,
    val oauth: ProviderOAuth? = null,
    val prompts: List<AuthPrompt> = emptyList()
)

/**
 * A provider as described by the generated models-catalog asset. Pure data;
 * the transport/API pair is injected when a runtime [Provider] is built.
 * [bearerHeaderName] is Cloudflare AI Gateway's `cf-aig-authorization`,
 * resolved into a request header rather than an apiKey.
 */
class CatalogProvider(
    val id: String,
    val name: String,
    val baseUrl: String,
    val bearerHeaderName: String? = null,
    val auth: ProviderAuth = ProviderAuth(),
    val models: List<Model>
) {
    fun model(id: String): Model? = models.firstOrNull { it.id == id }

    /** Distinct model API ids, including APIs with no Kotlin implementation. */
    val apis: Set<String> get() = models.mapTo(mutableSetOf()) { it.api }

    // Gateway's catalog can temporarily lose its Workers AI models without losing the API.
    private val runtimeApis: Set<String> get() = when (id) {
        "cloudflare-ai-gateway" -> setOf(
            ChatApiRegistry.ANTHROPIC_MESSAGES,
            ChatApiRegistry.OPENAI_COMPLETIONS,
            ChatApiRegistry.OPENAI_RESPONSES
        )

        "cloudflare-workers-ai" -> setOf(ChatApiRegistry.OPENAI_COMPLETIONS)

        else -> apis
    }

    /**
     * Auth prompts still missing values: the first prompt maps to the API
     * key ([key]), later prompts to their [env] slot. Empty means the
     * credential is complete. Values are never echoed — only prompt
     * metadata is. A value counts as missing only when null or empty:
     * resolution treats whitespace-only values as present (JS truthiness,
     * pi's `credential?.key` / per-field `!== undefined`), so prompting
     * must agree or a resolvable credential would be re-prompted.
     */
    fun missingAuthPrompts(key: String?, env: Map<String, String>): List<AuthPrompt> {
        val missing = auth.prompts.mapIndexedNotNull { index, prompt ->
            val value = if (index == 0) key else env[prompt.envKey]
            if (value.isNullOrEmpty()) prompt else null
        }.toMutableList()
        // OAuth-only providers have no key prompts; their OAuth state is
        // evaluated separately by ProviderAuthService and the auth registry.
        if (auth.prompts.isEmpty() && key.isNullOrEmpty()) {
            missing += AuthPrompt("API_KEY", "API key")
        }
        return missing
    }

    fun isCredentialComplete(key: String?, env: Map<String, String>): Boolean =
        missingAuthPrompts(key, env).isEmpty()

    /**
     * Cloudflare AI Gateway authenticates via its named bearer header, so its
     * credential becomes a `Bearer <key>` header with the default
     * Authorization/x-api-key paths removed and no apiKey; ordinary providers
     * resolve to a plain apiKey.
     */
    fun toModelAuth(key: String, env: Map<String, String>): ModelAuth {
        val bearerHeaderName = bearerHeaderName
            ?: return ModelAuth(apiKey = key)
        return ModelAuth(
            headers = mapOf(
                bearerHeaderName to "Bearer $key",
                "Authorization" to null,
                "x-api-key" to null
            )
        )
    }

    /** [toModelAuth] projected onto the models-layer [ResolvedAuth] shape. */
    fun toResolvedAuth(key: String, env: Map<String, String>): ResolvedAuth {
        val auth = toModelAuth(key, env)
        return ResolvedAuth(
            apiKey = auth.apiKey,
            env = env,
            headers = auth.headers,
            baseUrl = auth.baseUrl
        )
    }

    /**
     * Builds the runtime provider, wiring an API implementation per model API
     * id; an unknown id stays absent from [Provider.apis] so the models layer
     * reports a clear unsupported-API error. Base-URL overrides are not
     * stamped here: callers stream an effective model created once via
     * `Model.copy(baseUrl = ...)`.
     */
    fun toRuntimeProvider(
        transport: HttpStreamingTransport,
        auth: RuntimeProviderAuth,
        retry: ProviderRetry = ProviderRetry(),
        webSocketTransport: WebSocketStreamingTransport? = null,
        webSocketSessions: OpenAICodexWebSocketSessions? = null,
        filterModels: ((List<Model>, Credential?) -> List<Model>)? =
            { available, credential -> filterCatalogModels(this, credential) }
    ): Provider = Provider(
        id = id,
        name = name,
        baseUrl = baseUrl,
        auth = auth,
        models = models,
        apis = runtimeApis.mapNotNull { apiId ->
            ChatApiRegistry.create(
                apiId,
                transport,
                retry,
                webSocketTransport,
                webSocketSessions
            )?.let { api ->
                val wrapped = when {
                    id == "azure" && apiId == ChatApiRegistry.OPENAI_COMPLETIONS ->
                        AzureOpenAiCompletionsChatApi(api)

                    id == "cloudflare-ai-gateway" || id == "cloudflare-workers-ai" ->
                        cloudflareStreams(api)

                    else -> api
                }
                apiId to wrapped
            }
        }.toMap(),
        filterModels = filterModels
    )
}

/**
 * The parsed models-catalog asset. Parsing is lenient about unknown object
 * fields, with one deliberate exception: unknown `compat` keys fail at parse,
 * because the generator emits pi's compat flags verbatim and silently
 * dropping them hides upstream drift. Unknown enum values also fail fast —
 * the asset ships inside the APK, so a mismatch is a build bug, not a
 * runtime condition to paper over.
 */
class ProviderCatalog(val providers: List<CatalogProvider>) {

    fun getProvider(id: String): CatalogProvider? = providers.firstOrNull { it.id == id }

    fun getModel(providerId: String, modelId: String): Model? =
        getProvider(providerId)?.model(modelId)

    companion object {
        fun parse(text: String): ProviderCatalog = try {
            rejectUnknownCompatKeys(text)
            ProviderCatalog(
                json.decodeFromString<CatalogDto>(text).providers.map { it.toDomain() }
            )
        } catch (error: SerializationException) {
            throw IllegalArgumentException("Malformed model catalog: ${error.message}", error)
        }

        @OptIn(ExperimentalSerializationApi::class)
        private fun rejectUnknownCompatKeys(text: String) {
            val root = json.parseToJsonElement(text) as? JsonObject ?: return
            for (provider in root.arr("providers") ?: return) {
                val providerObj = provider as? JsonObject ?: continue
                val providerId = providerObj.str("id") ?: "?"
                for (model in providerObj.arr("models") ?: continue) {
                    val modelObj = model as? JsonObject ?: continue
                    val compat = modelObj.obj("compat") ?: continue
                    val modelId = modelObj.str("id") ?: "?"
                    for (key in compat.keys) {
                        if (key !in COMPAT_KEYS) {
                            throw IllegalArgumentException(
                                "Unknown compat key \"$key\" for model $providerId/$modelId; " +
                                    "port the flag (pi packages/ai/src/types.ts) and extend CompatDto"
                            )
                        }
                    }
                }
            }
        }

        private val json = lenientJson

        /** Derived from [CompatDto]'s serializer so this check cannot drift
         * from the DTO. */
        @OptIn(ExperimentalSerializationApi::class)
        private val COMPAT_KEYS = CompatDto.serializer().descriptor.let { d ->
            (0 until d.elementsCount).map { d.getElementName(it) }.toSet()
        }
    }
}

/**
 * Deliberate divergence from pi, which never normalizes base URLs (only
 * pi-messages.ts strips trailing slashes at join time): Pathfinder normalizes
 * once here, and NativeAgentFactory applies it before requests are built.
 */
fun normalizeBaseUrl(url: String): String {
    val effective = url.trim().trimEnd('/')
    if (effective.isEmpty()) {
        throw IllegalArgumentException("baseUrl must not be blank")
    }
    return effective
}

@Serializable
private data class CatalogDto(
    val piRevision: String? = null,
    val providers: List<ProviderDto> = emptyList()
)

@Serializable
private data class ProviderDto(
    val id: String,
    val name: String,
    val baseUrl: String = "",
    val auth: AuthDto? = null,
    val bearerHeaderName: String? = null,
    val models: List<ModelDto> = emptyList()
) {
    fun toDomain(): CatalogProvider = CatalogProvider(
        id = id,
        name = name,
        baseUrl = baseUrl,
        bearerHeaderName = bearerHeaderName,
        auth = auth?.toDomain() ?: ProviderAuth(),
        models = models.map { it.toDomain(this) }
    )
}

@Serializable
private data class AuthDto(
    val label: String? = null,
    val oauth: OAuthDto? = null,
    val prompts: List<PromptDto> = emptyList()
) {
    fun toDomain() = ProviderAuth(
        label = label,
        oauth = oauth?.toDomain(),
        prompts = prompts.map { it.toDomain() }
    )
}

@Serializable
private data class OAuthDto(
    val name: String,
    val loginLabel: String? = null,
    val isSubscription: Boolean = false
) {
    fun toDomain() = ProviderOAuth(name, loginLabel, isSubscription)
}

@Serializable
private data class PromptDto(
    val envKey: String,
    val message: String = "",
    val secret: Boolean = true
) {
    fun toDomain() = AuthPrompt(envKey = envKey, message = message, secret = secret)
}

@Serializable
private data class ModelDto(
    val id: String,
    val name: String,
    val api: String,
    val provider: String = "",
    val baseUrl: String = "",
    val reasoning: Boolean = false,
    /** Nullable map values keep the absent-vs-explicit-null distinction. */
    val thinkingLevelMap: Map<String, String?>? = null,
    val input: List<String> = listOf("text"),
    val inputLimits: ModelInputLimits? = null,
    val cost: CostDto = CostDto(),
    val contextWindow: Int,
    val maxTokens: Int,
    val compat: CompatDto = CompatDto(),
    val headers: Map<String, String> = emptyMap()
) {
    fun toDomain(owner: ProviderDto): Model {
        val resolvedProvider = provider.ifEmpty { owner.id }
        val effectiveBaseUrl = baseUrl.ifEmpty { owner.baseUrl }
        val isOpenRouter = resolvedProvider == "openrouter" ||
            effectiveBaseUrl.contains("openrouter.ai")
        val detectedCacheControlFormat =
            if (resolvedProvider == "openrouter" && id.startsWith("anthropic/")) {
                CacheControlFormat.ANTHROPIC
            } else {
                null
            }
        return Model(
            id = id,
            name = name,
            api = api,
            provider = resolvedProvider,
            baseUrl = effectiveBaseUrl,
            reasoning = reasoning,
            thinkingLevelMap = thinkingLevelMap?.let {
                parseThinkingLevelMap(it, "${owner.id}/$id")
            },
            input = input.map { parseInputModality(it, "${owner.id}/$id") },
            inputLimits = inputLimits,
            cost = cost.toDomain(),
            contextWindow = contextWindow,
            maxTokens = maxTokens,
            compat = compat.toDomain("${owner.id}/$id", detectedCacheControlFormat),
            anthropicCompat = compat.toAnthropicDomain(
                where = "${owner.id}/$id",
                isOpenRouter = isOpenRouter
            ),
            responsesCompat = if (api in
                RESPONSES_FAMILY_APIS
            ) {
                compat.toResponsesDomain("${owner.id}/$id")
            } else {
                null
            },
            mistralCompat = if (api == "mistral-conversations") {
                MistralConversationsCompat(
                    supportsMidConvoSystemMessages =
                        compat.supportsMidConvoSystemMessages ?: false,
                    supportsStrictMode = compat.supportsStrictMode ?: false
                )
            } else {
                MistralConversationsCompat()
            },
            headers = headers,
            googleCompat = if (api == "google-generative-ai") {
                GoogleCompat(supportsStrictMode = compat.supportsStrictMode)
            } else {
                GoogleCompat()
            }
        )
    }

    private companion object {
        /** Only Responses-family APIs carry [OpenAiResponsesCompat]. */
        val RESPONSES_FAMILY_APIS = setOf(
            "openai-responses",
            "openai-codex-responses",
            "azure-openai-responses"
        )
    }
}

@Serializable
private data class AllowedFallbackModelDto(
    val provider: String,
    val model: String,
    val cost: CostDto = CostDto()
) {
    fun toDomain() = AnthropicAllowedFallbackModel(provider, model, cost.toDomain())
}

@Serializable
private data class CostDto(
    val input: Double = 0.0,
    val output: Double = 0.0,
    val cacheRead: Double = 0.0,
    val cacheWrite: Double = 0.0,
    val tiers: List<CostTierDto> = emptyList()
) {
    fun toDomain() = ModelCost(input, output, cacheRead, cacheWrite, tiers.map { it.toDomain() })
}

@Serializable
private data class CostTierDto(
    val input: Double,
    val output: Double,
    val cacheRead: Double,
    val cacheWrite: Double,
    val inputTokensAbove: Int
) {
    fun toDomain() = ModelCostTier(input, output, cacheRead, cacheWrite, inputTokensAbove)
}

@Serializable
private data class CompatDto(
    val supportsStore: Boolean? = null,
    val supportsDeveloperRole: Boolean? = null,
    val supportsReasoningEffort: Boolean? = null,
    val supportsUsageInStreaming: Boolean? = null,
    val supportsFinishReason: Boolean? = null,
    val maxTokensField: String? = null,
    val requiresToolResultName: Boolean? = null,
    val requiresAssistantAfterToolResult: Boolean? = null,
    val requiresNonNullAssistantContent: Boolean? = null,
    val requiresToolsWithToolHistory: Boolean? = null,
    val requiresThinkingAsText: Boolean? = null,
    val thinkingFormat: String? = null,
    val thinkingTokenBudgetField: String? = null,
    val zaiToolStream: Boolean? = null,
    val chatTemplateArgs: Map<String, kotlinx.serialization.json.JsonElement>? = null,
    // Consumed via [Model.anthropicCompat] (toAnthropicDomain), not the
    // completions compat.
    val supportsEagerToolInputStreaming: Boolean? = null,
    val supportsLongCacheRetention: Boolean? = null,
    val sendSessionAffinityHeaders: Boolean? = null,
    val supportsCacheControlOnTools: Boolean? = null,
    val supportsTemperature: Boolean? = null,
    val allowEmptySignature: Boolean? = null,
    val supportsStrictTools: Boolean? = null,
    val forceAdaptiveThinking: Boolean? = null,
    val allowedFallbackModels: List<AllowedFallbackModelDto>? = null,
    val supportsMidConvoEffort: Boolean? = null,
    val supportsMidConvoSystemMessages: Boolean? = null,
    val supportsMidConvoToolAdditions: Boolean? = null,
    val supportsMidConvoToolChanges: Boolean? = null,
    val supportsMessageThreads: Boolean? = null,
    val supportsStrictMode: Boolean? = null,
    val supportsOpenAIGrammarTools: Boolean? = null,
    val cacheControlFormat: String? = null,
    val sessionAffinityFormat: String? = null,
    val promptCacheKeyMode: String? = null,
    val supportsAdditionalTools: Boolean? = null,
    val supportsToolSearch: Boolean? = null,
    val supportsExplicitPromptCacheMode: Boolean? = null,
    val supportsMaxOutputTokens: Boolean? = null,
    val requiresReasoningContentOnAssistantMessages: Boolean? = null,
    val vllmPriority: Int? = null
) {
    fun toDomain(where: String, detectedCacheControlFormat: CacheControlFormat?) =
        OpenAiCompletionsCompat(
            supportsStore = supportsStore ?: true,
            supportsDeveloperRole = supportsDeveloperRole,
            supportsReasoningEffort = supportsReasoningEffort ?: true,
            supportsUsageInStreaming = supportsUsageInStreaming ?: true,
            supportsFinishReason = supportsFinishReason ?: true,
            maxTokensField = maxTokensField?.let { parseMaxTokensField(it, where) }
                ?: MaxTokensField.MAX_COMPLETION_TOKENS,
            requiresToolResultName = requiresToolResultName ?: false,
            requiresAssistantAfterToolResult = requiresAssistantAfterToolResult ?: false,
            requiresNonNullAssistantContent = requiresNonNullAssistantContent ?: false,
            requiresToolsWithToolHistory = requiresToolsWithToolHistory ?: false,
            requiresThinkingAsText = requiresThinkingAsText ?: false,
            thinkingFormat =
                thinkingFormat?.let { parseThinkingFormat(it, where) } ?: ThinkingFormat.OPENAI,
            thinkingTokenBudgetField = thinkingTokenBudgetField?.let { value ->
                ThinkingTokenBudgetField.entries.firstOrNull { it.wire == value }
                    ?: throw IllegalArgumentException(
                        "Unknown thinkingTokenBudgetField '$value' for $where"
                    )
            },
            zaiToolStream = zaiToolStream ?: false,
            chatTemplateArgs = chatTemplateArgs
                ?.mapValues { (_, value) ->
                    parseChatTemplateKwarg(value, "$where.chatTemplateArgs")
                }
                ?: emptyMap(),
            sendSessionAffinityHeaders = sendSessionAffinityHeaders ?: false,
            sessionAffinityFormat = sessionAffinityFormat?.let {
                parseSessionAffinityFormat(it, where)
            },
            promptCacheKeyMode = promptCacheKeyMode?.let {
                parsePromptCacheKeyMode(it, where)
            } ?: PromptCacheKeyMode.AUTO,
            supportsLongCacheRetention = supportsLongCacheRetention ?: true,
            supportsStrictMode = supportsStrictMode ?: false,
            supportsOpenAIGrammarTools = supportsOpenAIGrammarTools ?: false,
            supportsMidConvoSystemMessages = supportsMidConvoSystemMessages ?: false,
            supportsMidConvoToolAdditions = supportsMidConvoToolAdditions ?: false,
            cacheControlFormat = cacheControlFormat
                ?.let { parseCacheControlFormat(it, where) }
                ?: detectedCacheControlFormat,
            requiresReasoningContentOnAssistantMessages =
                requiresReasoningContentOnAssistantMessages ?: false,
            vllmPriority = vllmPriority
        )

    /** Per-field defaults mirror pi's adapter getCompat functions; fields
     * whose defaults differ per API stay null and the adapters default
     * them ([supportsStrictMode]: codex/azure true, openai-responses
     * false). */
    fun toResponsesDomain(where: String) = OpenAiResponsesCompat(
        supportsDeveloperRole = supportsDeveloperRole ?: true,
        supportsMidConvoSystemMessages = supportsMidConvoSystemMessages ?: false,
        sessionAffinityFormat = sessionAffinityFormat?.let {
            parseSessionAffinityFormat(it, where)
        },
        promptCacheKeyMode = promptCacheKeyMode?.let {
            parsePromptCacheKeyMode(it, where)
        } ?: PromptCacheKeyMode.AUTO,
        supportsLongCacheRetention = supportsLongCacheRetention ?: true,
        supportsStrictMode = supportsStrictMode,
        supportsOpenAIGrammarTools = supportsOpenAIGrammarTools ?: false,
        supportsAdditionalTools = supportsAdditionalTools ?: false,
        supportsToolSearch = supportsToolSearch ?: false,
        supportsExplicitPromptCacheMode = supportsExplicitPromptCacheMode ?: false,
        supportsMaxOutputTokens = supportsMaxOutputTokens ?: true,
        supportsMidConvoEffort = supportsMidConvoEffort ?: false
    )

    /** Per-field defaults mirror pi's getAnthropicCompat. */
    fun toAnthropicDomain(where: String, isOpenRouter: Boolean) = AnthropicMessagesCompat(
        supportsEagerToolInputStreaming = supportsEagerToolInputStreaming ?: true,
        supportsLongCacheRetention = supportsLongCacheRetention ?: true,
        sendSessionAffinityHeaders = sendSessionAffinityHeaders ?: isOpenRouter,
        supportsCacheControlOnTools = supportsCacheControlOnTools ?: true,
        supportsTemperature = supportsTemperature ?: true,
        allowEmptySignature = allowEmptySignature ?: false,
        supportsStrictTools = supportsStrictTools ?: false,
        forceAdaptiveThinking = forceAdaptiveThinking,
        allowedFallbackModels = allowedFallbackModels?.map { it.toDomain() } ?: emptyList(),
        supportsMidConvoEffort = supportsMidConvoEffort ?: false,
        sessionAffinityFormat = sessionAffinityFormat
            ?.let { parseSessionAffinityFormat(it, where) }
            ?: if (isOpenRouter) SessionAffinityFormat.OPENROUTER else null,
        supportsMidConvoSystemMessages = supportsMidConvoSystemMessages ?: false,
        supportsMidConvoToolChanges = supportsMidConvoToolChanges ?: false,
        supportsMessageThreads = supportsMessageThreads
    )
}

private fun parseCacheControlFormat(value: String, where: String): CacheControlFormat =
    when (value) {
        "anthropic" -> CacheControlFormat.ANTHROPIC
        else -> throw IllegalArgumentException("Unknown cache control format '$value' for $where")
    }

private fun parseSessionAffinityFormat(value: String, where: String): SessionAffinityFormat =
    when (value) {
        "openai" -> SessionAffinityFormat.OPENAI

        "openai-nosession" -> SessionAffinityFormat.OPENAI_NOSESSION

        "openrouter" -> SessionAffinityFormat.OPENROUTER

        else -> throw IllegalArgumentException(
            "Unknown session affinity format '$value' for $where"
        )
    }

private fun parsePromptCacheKeyMode(value: String, where: String): PromptCacheKeyMode =
    when (value) {
        "auto" -> PromptCacheKeyMode.AUTO

        "enabled" -> PromptCacheKeyMode.ENABLED

        "disabled" -> PromptCacheKeyMode.DISABLED

        else -> throw IllegalArgumentException(
            "Unknown prompt cache key mode '$value' for $where"
        )
    }

private fun parseInputModality(value: String, where: String): InputModality = when (value) {
    "text" -> InputModality.TEXT
    "image" -> InputModality.IMAGE
    else -> throw IllegalArgumentException("Unknown input modality '$value' for $where")
}

private fun parseThinkingFormat(value: String, where: String): ThinkingFormat = when (value) {
    "openai" -> ThinkingFormat.OPENAI
    "zai" -> ThinkingFormat.ZAI
    "qwen" -> ThinkingFormat.QWEN
    "deepseek" -> ThinkingFormat.DEEPSEEK
    "openrouter" -> ThinkingFormat.OPENROUTER
    "together" -> ThinkingFormat.TOGETHER
    "ant-ling" -> ThinkingFormat.ANT_LING
    "baseten" -> ThinkingFormat.BASETEN
    else -> throw IllegalArgumentException("Unknown thinkingFormat '$value' for $where")
}

private fun parseMaxTokensField(value: String, where: String): MaxTokensField = when (value) {
    "max_tokens" -> MaxTokensField.MAX_TOKENS
    "max_completion_tokens" -> MaxTokensField.MAX_COMPLETION_TOKENS
    else -> throw IllegalArgumentException("Unknown maxTokensField '$value' for $where")
}

private fun parseThinkingLevel(value: String, where: String): ModelThinkingLevel = try {
    ModelThinkingLevel.valueOf(value.uppercase())
} catch (_: IllegalArgumentException) {
    throw IllegalArgumentException("Unknown thinking level '$value' for $where")
}

private fun parseThinkingLevelMap(raw: Map<String, String?>, where: String): ThinkingLevelMap {
    val pairs = raw.entries
        .map { (key, value) -> parseThinkingLevel(key, where) to value }
        .toTypedArray()
    return ThinkingLevelMap.of(*pairs)
}

private fun parseChatTemplateKwarg(
    value: kotlinx.serialization.json.JsonElement,
    where: String
): ChatTemplateKwargValue {
    if (value is JsonObject && value.containsKey("\$var")) {
        val varName = value.string("\$var")
        if (varName == null) {
            throw IllegalArgumentException("Malformed \$var reference for $where")
        }
        val omitWhenOff = value.boolean("omitWhenOff") ?: false
        return ChatTemplateKwargValue.Ref(varName = varName, omitWhenOff = omitWhenOff)
    }
    return ChatTemplateKwargValue.Scalar(value)
}
