package works.resolve.pathfinder.runtime

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import works.resolve.pathfinder.agent.AgentTool
import works.resolve.pathfinder.agent.AgentToolResult
import works.resolve.pathfinder.agent.AgentToolUpdateCallback
import works.resolve.pathfinder.ai.AssistantMessage
import works.resolve.pathfinder.ai.Model
import works.resolve.pathfinder.ai.Models
import works.resolve.pathfinder.ai.ProviderResponse
import works.resolve.pathfinder.ai.SimpleStreamOptions
import works.resolve.pathfinder.ai.TextContent
import works.resolve.pathfinder.ai.Tool
import works.resolve.pathfinder.ai.UserMessage
import works.resolve.pathfinder.ai.api.OpenAICodexWebSocketSessions
import works.resolve.pathfinder.ai.auth.ApiKeyCredential
import works.resolve.pathfinder.ai.auth.AuthResolutionOverrides
import works.resolve.pathfinder.ai.auth.CatalogProviderAuth
import works.resolve.pathfinder.ai.auth.Credential
import works.resolve.pathfinder.ai.auth.CredentialInfo
import works.resolve.pathfinder.ai.auth.CredentialStore
import works.resolve.pathfinder.ai.auth.OAuthCredential
import works.resolve.pathfinder.ai.auth.ProductionCatalogAuthRegistry
import works.resolve.pathfinder.ai.auth.oauth.AppForegroundGate
import works.resolve.pathfinder.ai.auth.oauth.OAuthHttpClient
import works.resolve.pathfinder.ai.auth.oauth.OAuthHttpRequest
import works.resolve.pathfinder.ai.auth.oauth.OAuthHttpResponse
import works.resolve.pathfinder.ai.providers.CatalogProvider
import works.resolve.pathfinder.ai.providers.ProviderCatalog
import works.resolve.pathfinder.ai.testing.TestCatalogs
import works.resolve.pathfinder.ai.transport.HttpStreamingTransport
import works.resolve.pathfinder.ai.transport.SseEvent
import works.resolve.pathfinder.ai.transport.TransportRequest
import works.resolve.pathfinder.ai.transport.TransportResponse
import works.resolve.pathfinder.codingagent.core.CompactionSettings
import works.resolve.pathfinder.codingagent.core.ModelChangeEntry
import works.resolve.pathfinder.codingagent.core.PromptConfig
import works.resolve.pathfinder.codingagent.core.SessionError
import works.resolve.pathfinder.codingagent.core.SessionErrorCode
import works.resolve.pathfinder.codingagent.core.SessionManager
import works.resolve.pathfinder.codingagent.core.Settings
import works.resolve.pathfinder.codingagent.core.SettingsManager
import works.resolve.pathfinder.codingagent.core.buildSystemPrompt

class NativeAgentFactoryTest {

    @get:Rule
    val tmpFolder = TemporaryFolder()

    /** Memory-only manager; nothing touches disk until an assistant message commits. */
    private fun session(): SessionManager = runBlocking {
        SessionManager.create(tmpFolder.newFolder())
    }

    private val codexWebSocketSessions = OpenAICodexWebSocketSessions()

    /** Compaction off: URL/auth tests are single-request and not about compaction. */
    private val compactOff = CompactionSettings(
        enabled = false,
        reserveTokens = 16384,
        keepRecentTokens = 20000
    )

    private class FakeCredentialStore(initialCredential: Credential? = null) : CredentialStore {
        val credential = MutableStateFlow(initialCredential)
        var modifyCalls = 0

        override suspend fun read(providerId: String): Credential? = credential.value

        override suspend fun list(): List<CredentialInfo> =
            credential.value?.let { listOf(CredentialInfo(it.javaClass.simpleName, it.type)) }
                ?: emptyList()

        override suspend fun modify(
            providerId: String,
            update: suspend (current: Credential?) -> Credential?
        ): Credential? {
            modifyCalls++
            val next = update(credential.value)
            if (next != null) credential.value = next
            return next ?: credential.value
        }

        override suspend fun delete(providerId: String) {
            credential.value = null
        }
    }

    private class RecordingTransport(val callToolFirst: Boolean = false) : HttpStreamingTransport {
        val requests = mutableListOf<TransportRequest>()

        override suspend fun post(
            request: TransportRequest,
            onHeaders: (suspend (ProviderResponse) -> Unit)?
        ): TransportResponse {
            requests.add(request)
            onHeaders?.invoke(ProviderResponse(200, mapOf("content-type" to "text/event-stream")))
            return TransportResponse(
                status = 200,
                headers = mapOf("content-type" to listOf("text/event-stream")),
                events = if (callToolFirst && requests.size == 1) {
                    flowOf(
                        SseEvent(
                            """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call","type":"function","function":{"name":"web_search","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}"""
                        ),
                        SseEvent("[DONE]")
                    )
                } else {
                    flowOf(
                        SseEvent("""{"choices":[{"delta":{"content":"Hi"}}]}"""),
                        SseEvent(
                            """{"choices":[{"delta":{},"finish_reason":"stop"}],"usage":{"prompt_tokens":3,"completion_tokens":1}}"""
                        ),
                        SseEvent("[DONE]")
                    )
                }
            )
        }
    }

    private val catalog: ProviderCatalog = TestCatalogs.CATALOG

    private suspend fun factory(
        store: FakeCredentialStore,
        transport: RecordingTransport,
        settings: Settings = Settings(),
        promptConfig: suspend () -> PromptConfig = { PromptConfig() }
    ): NativeAgentFactory = NativeAgentFactory(
        credentials = store,
        catalog = catalog,
        transport = transport,
        webSocketSessions = codexWebSocketSessions,
        settingsManager = SettingsManager.inMemory(settings),
        promptConfig = promptConfig
    ).apply { modelRuntime.refresh() }

    private fun settings(providerId: String = "zai", modelId: String = "glm-4.7") =
        Settings(defaultProvider = providerId, defaultModel = modelId)

    @Test
    fun `an unresolvable saved default falls back to an available model`() = runBlocking {
        // pi's findInitialModel: a saved default that does not resolve is
        // skipped and the per-provider preferred model is used instead.
        val result = factory(
            FakeCredentialStore(ApiKeyCredential("k")),
            RecordingTransport(),
            settings(modelId = "gpt-4")
        ).create(session())
        assertEquals("glm-5.3", result.session.model.id)
        assertNull(result.modelFallback)

        val unknownProvider =
            factory(
                FakeCredentialStore(ApiKeyCredential("k")),
                RecordingTransport(),
                settings(providerId = "openai")
            ).create(session())
        assertEquals("glm-5.3", unknownProvider.session.model.id)
    }

    @Test
    fun `no authenticated provider rejects creation`() = runBlocking {
        val error = runCatching {
            factory(FakeCredentialStore(null), RecordingTransport(), settings())
                .create(session())
        }.exceptionOrNull()
        assertTrue(error is IllegalStateException)
    }

    @Test
    fun `the session manager's transcript seeds the agent`() = runBlocking {
        val manager = SessionManager.create(tmpFolder.newFolder())
        manager.appendMessage(UserMessage.ofText("hello"))
        manager.appendMessage(UserMessage.ofText("again"))
        val promptConfig = PromptConfig(
            customPrompt = "You are a custom research assistant.",
            appendSystemPrompt = "Prefer primary sources."
        )
        val result = factory(
            FakeCredentialStore(ApiKeyCredential("k")),
            RecordingTransport(),
            settings(),
            promptConfig = { promptConfig }
        )
            .create(manager)
        val agent = result.session
        val messages = agent.state.value.messages
        // The restored transcript is the branch fold as-is: the prompt is
        // recorded as a section patch at the next prompt, not seeded here.
        assertEquals(2, messages.size)
        assertEquals(
            "hello",
            (messages[0] as UserMessage).content.single().let {
                (it as TextContent).text
            }
        )
        assertEquals(buildSystemPrompt(emptyList(), promptConfig, agent.model), agent.systemPrompt)
        assertTrue("You are a custom research assistant." in agent.systemPrompt)
        assertTrue("Prefer primary sources." in agent.systemPrompt)
    }

    @Test
    fun `passes configured tools to created agents and defaults to none`() = runBlocking {
        val tool = object : AgentTool {
            override val definition = works.resolve.pathfinder.ai.Tool(
                "t",
                "test",
                buildJsonObject { put("type", "object") }
            )
            override val label = "t"
            override suspend fun execute(
                toolCallId: String,
                arguments: kotlinx.serialization.json.JsonObject,
                onUpdate: AgentToolUpdateCallback
            ) = AgentToolResult(content = listOf(TextContent("done")))
        }
        val withTools = NativeAgentFactory(
            credentials = FakeCredentialStore(ApiKeyCredential("k")),
            catalog = catalog,
            transport = RecordingTransport(),
            webSocketSessions = codexWebSocketSessions,
            settingsManager = SettingsManager.inMemory(settings()),
            tools = mutableListOf(tool)
        ).apply { modelRuntime.refresh() }.create(session()).session
        assertEquals(1, withTools.state.value.tools.size)

        val default = factory(
            FakeCredentialStore(ApiKeyCredential("k")),
            RecordingTransport(),
            settings()
        )
            .create(session()).session
        assertTrue(default.state.value.tools.isEmpty())
    }

    /** Fake production tool so prompt rebuild is observable. */
    private class FakeFactoryTool(
        override val definition: Tool = Tool(
            "web_search",
            "search",
            buildJsonObject { put("type", "object") }
        ),
        override val label: String = "web_search"
    ) : AgentTool {
        override suspend fun execute(
            toolCallId: String,
            arguments: kotlinx.serialization.json.JsonObject,
            onUpdate: AgentToolUpdateCallback
        ) = AgentToolResult(content = listOf(TextContent("done")))
    }

    @Test
    fun `a factory-created session can disable and re-enable configured tools by name`() =
        runBlocking {
            val webSearch = FakeFactoryTool()
            val configured = mutableListOf<AgentTool>(webSearch)
            val agent = NativeAgentFactory(
                credentials = FakeCredentialStore(ApiKeyCredential("k")),
                catalog = catalog,
                transport = RecordingTransport(),
                webSocketSessions = codexWebSocketSessions,
                settingsManager = runBlocking { SettingsManager.inMemory(settings()) },
                tools = configured
            ).apply { modelRuntime.refresh() }.create(session()).session

            assertEquals(listOf("web_search"), agent.getActiveToolNames())

            agent.setActiveToolsByName(emptyList())
            assertEquals(emptyList<String>(), agent.getActiveToolNames())
            assertEquals(emptyList<AgentTool>(), agent.state.value.tools)

            agent.setActiveToolsByName(listOf("web_search", "unknown"))
            assertEquals(listOf("web_search"), agent.getActiveToolNames())

            configured.clear()
            assertEquals(listOf("web_search"), agent.getActiveToolNames())
            agent.setActiveToolsByName(emptyList())
            agent.setActiveToolsByName(listOf("web_search"))
            assertEquals(listOf("web_search"), agent.getActiveToolNames())
        }

    @Test
    fun `prompt uses the selected model, effective base URL, and the lazily resolved current credential`() {
        runBlocking {
            val store = FakeCredentialStore(ApiKeyCredential("factory-test-key-1"))
            val transport = RecordingTransport()
            val agent = factory(store, transport, settings())
                .create(session()).session

            // Rotating the stored credential after construction must be observed
            // at prompt time: the resolver stays lazy and reads the store per request.
            store.credential.value = ApiKeyCredential("factory-test-key-2")

            agent.prompt("ping")

            val state = agent.state.value
            assertEquals(false, state.isStreaming)
            val last = state.messages.last()
            assertTrue(last is works.resolve.pathfinder.ai.AssistantMessage)
            assertEquals("Hi", (last.content.single() as TextContent).text)

            val request = transport.requests.single()
            assertEquals("https://api.z.ai/api/coding/paas/v4/chat/completions", request.url)
            assertEquals("factory-test-key-2", request.bearerToken)
            val timeoutMs = request.timeoutMs
            assertTrue(timeoutMs != null && timeoutMs > 0)

            val body = Json.parseToJsonElement(String(request.body)).jsonObject
            assertEquals("glm-4.7", body["model"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun `a configured snapshot does not authorize requests after the key disappears`() =
        runBlocking {
            val store = FakeCredentialStore(ApiKeyCredential("key"))
            val transport = RecordingTransport()
            val native = factory(store, transport, settings())
            store.credential.value = null
            val agent = native.create(session()).session
            agent.prompt("ping")
            val reply = assertIs<AssistantMessage>(agent.state.value.messages.last())
            assertEquals(works.resolve.pathfinder.ai.StopReason.ERROR, reply.stopReason)
            assertTrue("Provider is not configured: zai" in reply.errorMessage.orEmpty())
            assertTrue(transport.requests.isEmpty())
        }

    @Test
    fun `credential env and bearer header override reach the request`() {
        runBlocking {
            val store = FakeCredentialStore(
                ApiKeyCredential(
                    key = "cf-factory-test-key",
                    env = mapOf(
                        "CLOUDFLARE_ACCOUNT_ID" to "acct-9",
                        "CLOUDFLARE_GATEWAY_ID" to "gw-8"
                    )
                )
            )
            val transport = RecordingTransport()
            val agent = factory(
                store,
                transport,
                settings(
                    providerId = "cloudflare-ai-gateway",
                    modelId = "workers-ai/test-model"
                )
            )
                .create(session()).session
            agent.prompt("ping")

            val request = transport.requests.single()
            assertEquals(
                "https://gateway.test/v1/acct-9/gw-8/compat/chat/completions",
                request.url,
                "credential env must be substituted into the base URL placeholders"
            )
            assertNull(request.bearerToken)
            assertEquals("Bearer cf-factory-test-key", request.headers["cf-aig-authorization"])
            assertFalse(request.headers.containsKey("Authorization"))
            assertFalse(request.headers.containsKey("authorization"))
        }
    }

    @Test
    fun `incomplete explicit cloudflare key env is unconfigured with no api call`() {
        runBlocking {
            val store = FakeCredentialStore(null)
            val entry = catalog.getProvider("cloudflare-ai-gateway")!!
            val transport = RecordingTransport()
            val provider = entry.toRuntimeProvider(
                transport = transport,
                auth = CatalogProviderAuth(entry)
            )

            val events = Models(listOf(provider), credentials = store).stream(
                entry.model("workers-ai/test-model")!!,
                works.resolve.pathfinder.ai.Context(messages = emptyList()),
                SimpleStreamOptions(
                    apiKey = "cf-explicit-key",
                    env = mapOf("CLOUDFLARE_ACCOUNT_ID" to "acct-only")
                )
            ).toList()

            val error = events.single() as works.resolve.pathfinder.ai.AssistantMessageEvent.Error
            assertTrue(
                "Provider is not configured: cloudflare-ai-gateway" in
                    (error.error.errorMessage ?: "")
            )
            assertTrue(transport.requests.isEmpty(), "no request must be sent")
        }
    }

    @Test
    fun `explicit env overrides stored env before auth shaping`() {
        runBlocking {
            val store = FakeCredentialStore(
                ApiKeyCredential(
                    key = "cf-factory-test-key",
                    env = mapOf(
                        "CLOUDFLARE_ACCOUNT_ID" to "stored-acct",
                        "CLOUDFLARE_GATEWAY_ID" to "stored-gw"
                    )
                )
            )
            val entry = catalog.getProvider("cloudflare-ai-gateway")!!
            val transport = RecordingTransport()
            val provider = entry.toRuntimeProvider(
                transport = transport,
                auth = CatalogProviderAuth(entry)
            )
            val models = Models(listOf(provider), credentials = store)
            val auth = models.getAuth(
                entry.id,
                AuthResolutionOverrides(env = mapOf("CLOUDFLARE_ACCOUNT_ID" to "explicit-acct"))
            )!!

            assertEquals(
                mapOf(
                    "CLOUDFLARE_ACCOUNT_ID" to "explicit-acct",
                    "CLOUDFLARE_GATEWAY_ID" to "stored-gw"
                ),
                auth.env
            )
            assertEquals("Bearer cf-factory-test-key", auth.auth.headers["cf-aig-authorization"])

            models.stream(
                entry.model("workers-ai/test-model")!!,
                works.resolve.pathfinder.ai.Context(messages = emptyList()),
                SimpleStreamOptions(env = mapOf("CLOUDFLARE_ACCOUNT_ID" to "explicit-acct"))
            ).toList()
            assertEquals(
                "https://gateway.test/v1/explicit-acct/stored-gw/compat/chat/completions",
                transport.requests.single().url
            )
        }
    }

    @Test
    fun `startup and live switching preserve model base URLs`() = runBlocking {
        val firstModel = Model(
            id = "first",
            name = "First",
            api = "openai-completions",
            provider = "multi",
            baseUrl = "https://model.test/v1/"
        )
        val secondModel = firstModel.copy(
            id = "second",
            name = "Second",
            baseUrl = "https://model.test/v2/"
        )
        val entry = CatalogProvider(
            id = "multi",
            name = "Multi",
            baseUrl = "https://provider.test/v1",
            auth = works.resolve.pathfinder.ai.providers.ProviderAuth(
                prompts = listOf(
                    works.resolve.pathfinder.ai.providers.AuthPrompt("MULTI_API_KEY", "API key")
                )
            ),
            models = listOf(firstModel, secondModel)
        )
        val transport = RecordingTransport()
        val factory = NativeAgentFactory(
            FakeCredentialStore(ApiKeyCredential("k")),
            ProviderCatalog(listOf(entry)),
            transport,
            webSocketSessions = codexWebSocketSessions,
            settingsManager = SettingsManager.inMemory(
                settings(firstModel.provider, firstModel.id).copy(compaction = compactOff)
            )
        )
        factory.modelRuntime.refresh()
        val agent = factory.create(session()).session
        try {
            assertEquals(firstModel.baseUrl, agent.model.baseUrl)
            agent.prompt("ping")

            agent.setModel(factory.resolveModel(secondModel.provider, secondModel.id))
            assertEquals(secondModel.baseUrl, agent.model.baseUrl)
            agent.prompt("pong")

            assertEquals(
                listOf(
                    "https://model.test/v1/chat/completions",
                    "https://model.test/v2/chat/completions"
                ),
                transport.requests.map { it.url }
            )
        } finally {
            agent.dispose()
        }
    }

    @Test
    fun `background tool run refreshes expired OAuth before the next request`() = runBlocking {
        val gate = AppForegroundGate()
        val initial = OAuthCredential("first", "initial", Long.MAX_VALUE)
        val store = FakeCredentialStore(initial)
        val transport = RecordingTransport(callToolFirst = true)
        val http = object : OAuthHttpClient {
            override suspend fun execute(request: OAuthHttpRequest): OAuthHttpResponse {
                assertFalse(gate.foreground.value)
                assertTrue("grant_type=refresh_token" in request.body.decodeToString())
                val body =
                    """{"access_token":"second","refresh_token":"rotated","expires_in":3600}"""
                return OAuthHttpResponse(200, emptyMap(), body.toByteArray())
            }
        }
        val model = Model(
            id = "kimi",
            name = "Kimi",
            api = "openai-completions",
            provider = "kimi-coding",
            baseUrl = "https://example.invalid"
        )
        val provider =
            CatalogProvider(model.provider, "Kimi", model.baseUrl, models = listOf(model))
        val tool = object : AgentTool by FakeFactoryTool() {
            override suspend fun execute(
                toolCallId: String,
                arguments: kotlinx.serialization.json.JsonObject,
                onUpdate: AgentToolUpdateCallback
            ): AgentToolResult {
                gate.onAppBackgrounded()
                store.credential.value = initial.copy(expires = 0)
                return AgentToolResult(listOf(TextContent("done")))
            }
        }
        val agent = NativeAgentFactory(
            credentials = store,
            catalog = ProviderCatalog(listOf(provider)),
            transport = transport,
            webSocketSessions = codexWebSocketSessions,
            settingsManager = SettingsManager.inMemory(
                settings(model.provider, model.id).copy(compaction = compactOff)
            ),
            authRegistry = ProductionCatalogAuthRegistry(gate) { http },
            tools = listOf(tool)
        ).apply { modelRuntime.refresh() }.create(session()).session
        try {
            withTimeout(5_000) { agent.prompt("search") }
            assertFalse(gate.foreground.value)
            assertEquals(1, store.modifyCalls)
            assertEquals("rotated", (store.credential.value as OAuthCredential).refresh)
            assertEquals(
                listOf("Bearer first", "Bearer second"),
                transport.requests.map {
                    it.headers["Authorization"]
                }
            )
        } finally {
            agent.dispose()
        }
    }

    @Test
    fun `stored OpenRouter OAuth credential authenticates runtime request`() {
        runBlocking {
            val model = Model(
                id = "test-model",
                name = "Test Model",
                api = "openai-completions",
                provider = "openrouter",
                baseUrl = "https://openrouter.test/api/v1"
            )
            val openRouterCatalog = ProviderCatalog(
                listOf(
                    CatalogProvider(
                        id = "openrouter",
                        name = "OpenRouter",
                        baseUrl = "https://openrouter.test/api/v1",
                        auth = works.resolve.pathfinder.ai.providers.ProviderAuth(
                            label = "OpenRouter API key",
                            prompts = listOf(
                                works.resolve.pathfinder.ai.providers.AuthPrompt(
                                    "OPENROUTER_API_KEY",
                                    "Enter OpenRouter API key"
                                )
                            )
                        ),
                        models = listOf(model)
                    )
                )
            )
            val store = FakeCredentialStore(
                OAuthCredential(
                    access = "openrouter-oauth-test-key",
                    refresh = "",
                    expires = Long.MAX_VALUE
                )
            )
            val transport = RecordingTransport()
            val agent = NativeAgentFactory(
                credentials = store,
                catalog = openRouterCatalog,
                transport = transport,
                webSocketSessions = codexWebSocketSessions,
                settingsManager = runBlocking {
                    SettingsManager.inMemory(
                        Settings(
                            defaultProvider = "openrouter",
                            defaultModel = model.id,
                            compaction = compactOff
                        )
                    )
                },
                authRegistry = ProductionCatalogAuthRegistry()
            ).apply { modelRuntime.refresh() }.create(session()).session

            agent.prompt("ping")

            val request = transport.requests.single()
            assertEquals("https://openrouter.test/api/v1/chat/completions", request.url)
            assertEquals("openrouter-oauth-test-key", request.bearerToken)
            assertEquals(0, store.modifyCalls, "a permanent OpenRouter credential must not refresh")
        }
    }

    @Test
    fun `resolveModel rejects unknown providers and models and unsupported APIs`() = runBlocking {
        val model = Model("m", "M", "unsupported-api", "provider", "https://example.test")
        val entry =
            CatalogProvider(model.provider, "Provider", model.baseUrl, models = listOf(model))
        val factory = NativeAgentFactory(
            FakeCredentialStore(),
            ProviderCatalog(listOf(entry)),
            RecordingTransport(),
            webSocketSessions = codexWebSocketSessions,
            settingsManager = SettingsManager.inMemory()
        )
        assertEquals(
            "Unsupported provider: unknown",
            assertFailsWith<IllegalArgumentException> {
                factory.resolveModel("unknown", "m")
            }.message
        )
        assertEquals(
            "Unknown model 'unknown' for provider 'provider'",
            assertFailsWith<IllegalArgumentException> {
                factory.resolveModel("provider", "unknown")
            }.message
        )
        assertEquals(
            "Unsupported API 'unsupported-api' for provider 'provider' (model 'm')",
            assertFailsWith<IllegalArgumentException> {
                factory.resolveModel("provider", "m")
            }.message
        )
    }

    @Test
    fun `switching to another catalog provider routes the next prompt cross-provider`() {
        runBlocking {
            // GitHub Copilot needs a token credential for the auth check.
            val store = FakeCredentialStore(ApiKeyCredential("gh-factory-test-token"))
            val transport = RecordingTransport()
            val native = NativeAgentFactory(
                credentials = store,
                catalog = catalog,
                transport = transport,
                webSocketSessions = codexWebSocketSessions,
                settingsManager = SettingsManager.inMemory(settings())
            )
            native.modelRuntime.refresh()
            val agent = native.create(session()).session

            agent.prompt("ping") // initial provider: zai/glm-4.7
            assertEquals(
                "https://api.z.ai/api/coding/paas/v4/chat/completions",
                transport.requests[0].url
            )

            agent.setModel(native.resolveModel("github-copilot", "gpt-4.1"))
            agent.prompt("pong")

            assertEquals(2, transport.requests.size)
            val switched = transport.requests[1]
            assertEquals("https://api.individual.githubcopilot.com/chat/completions", switched.url)
            assertEquals("gh-factory-test-token", switched.bearerToken)
            val body = Json.parseToJsonElement(String(switched.body)).jsonObject
            assertEquals("gpt-4.1", body["model"]!!.jsonPrimitive.content)

            val prompt = body.getValue("messages").jsonArray.first().jsonObject
                .getValue("content").jsonPrimitive.content
            assertTrue("GPT-4.1 (id: gpt-4.1, provider: github-copilot)" in prompt)
            assertFalse("glm-4.7" in prompt)

            val state = agent.state.value
            // prompt baseline, ping, Hi, model patch, pong, reply
            assertEquals(6, state.messages.size)
            val entries = agent.sessionManager.getEntries()
            // The factory seeds model_change/thinking entries for the new
            // session, so the switch's entry is the sixth (the prompt's
            // section-patch message entry comes after them).
            assertTrue(
                entries[5] is ModelChangeEntry
            )
            assertEquals(
                "Hi",
                ((state.messages[2] as AssistantMessage).content.single() as TextContent).text
            )
        }
    }

    @Test
    fun `setModel rejects a provider without a stored credential`() {
        runBlocking {
            // The initial model must be authenticated (pi's factory rule),
            // so the credential is removed after creation instead.
            val store = FakeCredentialStore(ApiKeyCredential("zai-key"))
            val native =
                NativeAgentFactory(
                    credentials = store,
                    catalog = catalog,
                    transport = RecordingTransport(),
                    webSocketSessions = codexWebSocketSessions,
                    settingsManager = SettingsManager.inMemory(settings())
                )
            native.modelRuntime.refresh()
            val agent = native.create(session()).session
            store.credential.value = null

            val error = runCatching {
                agent.setModel(native.resolveModel("github-copilot", "gpt-4.1"))
            }.exceptionOrNull()
            assertTrue(error is IllegalStateException)
            assertTrue(
                (error as IllegalStateException).message!!.contains(
                    "No API key for github-copilot/gpt-4.1"
                )
            )
            assertEquals("glm-4.7", agent.model.id)
        }
    }

    @Test
    fun `an incomplete credential is skipped and creation falls back`() {
        runBlocking {
            // Cloudflare requires key + both gateway env values; the key
            // alone does not resolve, so the saved default is skipped for an
            // authenticated provider's preferred model.
            val store = FakeCredentialStore(ApiKeyCredential("cf-incomplete-key"))
            val transport = RecordingTransport()
            val result = factory(
                store,
                transport,
                settings(
                    providerId = "cloudflare-ai-gateway",
                    modelId = "workers-ai/test-model"
                )
            )
                .create(session())
            assertEquals(
                "zai/glm-5.3",
                "${result.session.model.provider}/${result.session.model.id}"
            )
            assertTrue(transport.requests.isEmpty(), "no request must be sent")
        }
    }

    @Test
    fun `no authenticated provider rejects session creation`() {
        runBlocking {
            // pi's factory refuses to start without a resolvable model;
            // Pathfinder's Agent requires one (AgentState.model non-null).
            val store = emptyMap<String, Credential>()
            val error = runCatching {
                NativeAgentFactory(
                    credentials = object : CredentialStore {
                        override suspend fun read(providerId: String) = store[providerId]
                        override suspend fun list() = emptyList<CredentialInfo>()
                        override suspend fun modify(
                            providerId: String,
                            update: suspend (Credential?) -> Credential?
                        ): Credential? = null
                        override suspend fun delete(providerId: String) = Unit
                    },
                    catalog = ProviderCatalog(
                        listOf(catalog.getProvider("cloudflare-ai-gateway")!!)
                    ),
                    transport = RecordingTransport(),
                    webSocketSessions = codexWebSocketSessions,
                    settingsManager = runBlocking {
                        SettingsManager.inMemory(
                            settings(
                                providerId = "cloudflare-ai-gateway",
                                modelId = "workers-ai/test-model"
                            )
                        )
                    }
                ).apply { modelRuntime.refresh() }.create(session())
            }.exceptionOrNull()
            assertTrue(error is IllegalStateException)
            assertEquals("No models available.", error!!.message)
        }
    }
}
