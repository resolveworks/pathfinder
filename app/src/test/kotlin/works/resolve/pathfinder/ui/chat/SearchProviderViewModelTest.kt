package works.resolve.pathfinder.ui.chat

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.viewModelScope
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.Description
import works.resolve.pathfinder.agent.Agent
import works.resolve.pathfinder.agent.AgentEvent
import works.resolve.pathfinder.agent.AgentTool
import works.resolve.pathfinder.agent.AgentToolResult
import works.resolve.pathfinder.agent.StreamFn
import works.resolve.pathfinder.ai.AssistantMessage
import works.resolve.pathfinder.ai.AssistantMessageEvent
import works.resolve.pathfinder.ai.ChatApi
import works.resolve.pathfinder.ai.Context
import works.resolve.pathfinder.ai.Message
import works.resolve.pathfinder.ai.Model
import works.resolve.pathfinder.ai.ModelThinkingLevel
import works.resolve.pathfinder.ai.Models
import works.resolve.pathfinder.ai.Provider
import works.resolve.pathfinder.ai.SimpleStreamOptions
import works.resolve.pathfinder.ai.StopReason
import works.resolve.pathfinder.ai.TextContent
import works.resolve.pathfinder.ai.ThinkingContent
import works.resolve.pathfinder.ai.Tool
import works.resolve.pathfinder.ai.ToolCall
import works.resolve.pathfinder.ai.ToolResultMessage
import works.resolve.pathfinder.ai.Usage
import works.resolve.pathfinder.ai.UserMessage
import works.resolve.pathfinder.ai.auth.AuthEvent
import works.resolve.pathfinder.ai.auth.AuthInteraction
import works.resolve.pathfinder.ai.auth.AuthMethodInfo
import works.resolve.pathfinder.ai.auth.AuthPrompt as AuthInteractionPrompt
import works.resolve.pathfinder.ai.auth.AuthType
import works.resolve.pathfinder.ai.auth.Credential
import works.resolve.pathfinder.ai.auth.CredentialInfo
import works.resolve.pathfinder.ai.auth.CredentialStore
import works.resolve.pathfinder.ai.auth.CredentialType
import works.resolve.pathfinder.ai.auth.MapCatalogAuthRegistry
import works.resolve.pathfinder.ai.auth.ModelAuth
import works.resolve.pathfinder.ai.auth.NoopAuthContext
import works.resolve.pathfinder.ai.auth.OAuthAuth
import works.resolve.pathfinder.ai.auth.OAuthCredential
import works.resolve.pathfinder.ai.auth.ProviderAuthService
import works.resolve.pathfinder.ai.transport.HttpStreamingTransport
import works.resolve.pathfinder.ai.transport.TransportRequest
import works.resolve.pathfinder.ai.transport.TransportResponse
import works.resolve.pathfinder.ai.utils.obj
import works.resolve.pathfinder.codingagent.core.AgentSession
import works.resolve.pathfinder.codingagent.core.BranchSummaryEntry
import works.resolve.pathfinder.codingagent.core.MessageEntry
import works.resolve.pathfinder.codingagent.core.ModelChangeEntry
import works.resolve.pathfinder.codingagent.core.SessionError
import works.resolve.pathfinder.codingagent.core.SessionErrorCode
import works.resolve.pathfinder.codingagent.core.SessionInfo
import works.resolve.pathfinder.codingagent.core.SessionManager
import works.resolve.pathfinder.codingagent.core.ThinkingLevelEntry
import works.resolve.pathfinder.data.settings.SettingsRepository
import works.resolve.pathfinder.runtime.AgentFactory
import works.resolve.pathfinder.runtime.NativeAgentFactory
import works.resolve.pathfinder.tools.webfetch.WebFetchTool
import works.resolve.pathfinder.tools.websearch.BraveSearchExecutor
import works.resolve.pathfinder.tools.websearch.SearchProviderService
import works.resolve.pathfinder.tools.websearch.SearchTransport
import works.resolve.pathfinder.tools.websearch.TavilySearchExecutor
import works.resolve.pathfinder.tools.websearch.WebSearchTool

internal class SearchProviderViewModelTest : ChatHarnessTest() {

    @Test
    fun searchInit_unconfiguredBraveRow_andWebSearchAbsent() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            val vm = h.newViewModel()
            vm.awaitState { it.status == ChatStatus.NeedsConfiguration }

            // A search provider row alone does not satisfy LLM first-run
            // configuration.
            assertEquals(
                listOf(
                    ProviderOption(
                        SearchProviderService.BRAVE_PROVIDER_ID,
                        "Brave Search",
                        configured = false
                    ),
                    ProviderOption(
                        SearchProviderService.EXA_PROVIDER_ID,
                        "Exa",
                        configured = false
                    ),
                    ProviderOption(
                        SearchProviderService.SEARXNG_PROVIDER_ID,
                        "SearXNG",
                        configured = false
                    ),
                    ProviderOption(
                        SearchProviderService.SERPER_PROVIDER_ID,
                        "Serper",
                        configured = false
                    ),
                    ProviderOption(
                        SearchProviderService.TAVILY_PROVIDER_ID,
                        "Tavily",
                        configured = false
                    )
                ),
                vm.uiState.value.searchProviderOptions
            )
            assertEquals(0, h.createdAgents.size)

            val prompts = vm.searchProviderAuthPrompts(SearchProviderService.BRAVE_PROVIDER_ID)
            assertEquals(1, prompts.size)
            assertTrue(prompts.single().secret)
            assertTrue(prompts.single().message.contains("Brave Search API key"))
            assertTrue(vm.searchProviderAuthPrompts("nope").isEmpty())

            vm.configure(apiKey = "k")
            vm.awaitState { it.status == ChatStatus.Ready }
            val agent = h.createdAgents.single()
            assertFalse(WebSearchTool.NAME in agent.getActiveToolNames())

            vm.closeForTest()
        }

    @Test
    fun preStoredSearchKey_enablesWebSearch_beforeFirstReadySession() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            h.searchProviders.saveApiKey(SearchProviderService.BRAVE_PROVIDER_ID, "brave-key")
            val vm = h.newViewModel()
            vm.awaitState { it.status == ChatStatus.NeedsConfiguration }

            // Search credentials never satisfy LLM first-run configuration.
            assertEquals(ChatStatus.NeedsConfiguration, vm.uiState.value.status)
            val brave = vm.uiState.value.searchProviderOptions.single {
                it.id == SearchProviderService.BRAVE_PROVIDER_ID
            }
            assertTrue(brave.configured)
            assertTrue(brave.canRemove)

            vm.configure(apiKey = "k")
            vm.awaitState { it.status == ChatStatus.Ready }
            val names = h.createdAgents.single().getActiveToolNames()
            assertEquals(WebSearchTool.NAME, names.last())
            assertEquals(1, names.count { it == WebSearchTool.NAME })

            vm.closeForTest()
        }

    @Test
    fun searchSave_blankAndFailedSaves_neverConfigure() = runTest(mainDispatcherRule.scheduler) {
        val h = harness()
        val vm = h.newViewModel()
        vm.awaitState { it.status == ChatStatus.NeedsConfiguration }
        vm.configure(apiKey = "k")
        vm.awaitState { it.status == ChatStatus.Ready }
        val agent = h.createdAgents.single()

        vm.saveSearchProviderCredential(SearchProviderService.BRAVE_PROVIDER_ID, "   ")
        vm.awaitState { it.error != null }
        assertFalse(
            vm.uiState.value.searchProviderOptions.single {
                it.id ==
                    SearchProviderService.BRAVE_PROVIDER_ID
            }.configured
        )
        assertNull(h.searchProviders.apiKey(SearchProviderService.BRAVE_PROVIDER_ID))
        vm.dismissError()

        vm.saveSearchProviderCredential("nope", "k")
        vm.awaitState { it.error != null }
        assertFalse(
            vm.uiState.value.searchProviderOptions.single {
                it.id ==
                    SearchProviderService.BRAVE_PROVIDER_ID
            }.configured
        )
        vm.dismissError()

        h.credentials.failWrites = true
        vm.saveSearchProviderCredential(SearchProviderService.BRAVE_PROVIDER_ID, "brave-key")
        vm.awaitState { it.error != null }
        assertFalse(
            vm.uiState.value.searchProviderOptions.single {
                it.id ==
                    SearchProviderService.BRAVE_PROVIDER_ID
            }.configured
        )
        assertFalse(WebSearchTool.NAME in agent.getActiveToolNames())
        vm.dismissError()
        h.credentials.failWrites = false

        // Confirmed save enables web_search on the SAME session.
        vm.saveSearchProviderCredential(SearchProviderService.BRAVE_PROVIDER_ID, "brave-key")
        vm.awaitState {
            it.searchProviderOptions.single {
                it.id ==
                    SearchProviderService.BRAVE_PROVIDER_ID
            }.configured
        }
        assertEquals(
            "brave-key",
            h.searchProviders.apiKey(SearchProviderService.BRAVE_PROVIDER_ID)
        )
        assertEquals(1, h.createdAgents.size)
        assertTrue(WebSearchTool.NAME in agent.getActiveToolNames())
        assertFalse(vm.uiState.value.toString().contains("brave-key"))

        vm.saveSearchProviderCredential(
            SearchProviderService.BRAVE_PROVIDER_ID,
            "brave-key-2"
        )
        waitUntil {
            h.searchProviders.apiKey(SearchProviderService.BRAVE_PROVIDER_ID) == "brave-key-2"
        }

        vm.closeForTest()
    }

    @Test
    fun searchRemove_deletesKey_andDisablesWebSearch() = runTest(mainDispatcherRule.scheduler) {
        val h = harness()
        val vm = h.newViewModel()
        vm.awaitState { it.status == ChatStatus.NeedsConfiguration }
        vm.configure(apiKey = "k")
        vm.awaitState { it.status == ChatStatus.Ready }
        val agent = h.createdAgents.single()

        vm.saveSearchProviderCredential(SearchProviderService.BRAVE_PROVIDER_ID, "brave-key")
        vm.awaitState {
            it.searchProviderOptions.single {
                it.id ==
                    SearchProviderService.BRAVE_PROVIDER_ID
            }.configured
        }
        assertTrue(WebSearchTool.NAME in agent.getActiveToolNames())

        vm.removeSearchProviderCredential(SearchProviderService.BRAVE_PROVIDER_ID)
        vm.awaitState {
            !it.searchProviderOptions.single {
                it.id ==
                    SearchProviderService.BRAVE_PROVIDER_ID
            }.configured
        }
        assertNull(h.searchProviders.apiKey(SearchProviderService.BRAVE_PROVIDER_ID))
        assertFalse(WebSearchTool.NAME in agent.getActiveToolNames())
        assertEquals(1, h.createdAgents.size)

        vm.closeForTest()
    }

    @Test
    fun searchStatusReadFailure_degradesWithoutBreakingReady() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            val vm = h.newViewModel()
            vm.awaitState { it.status == ChatStatus.NeedsConfiguration }
            vm.configure(apiKey = "k")
            vm.awaitState { it.status == ChatStatus.Ready }
            val agent = h.createdAgents.single()
            vm.saveSearchProviderCredential(SearchProviderService.BRAVE_PROVIDER_ID, "brave-key")
            vm.awaitState {
                it.searchProviderOptions.single {
                    it.id ==
                        SearchProviderService.BRAVE_PROVIDER_ID
                }.configured
            }
            assertTrue(WebSearchTool.NAME in agent.getActiveToolNames())

            // A credential read failure degrades search with a safe error; chat
            // stays Ready.
            h.credentials.failWrites = true
            vm.refreshSearchProviderStatus()
            vm.awaitState { it.error != null }
            assertFalse(
                vm.uiState.value.searchProviderOptions.single {
                    it.id ==
                        SearchProviderService.BRAVE_PROVIDER_ID
                }.configured
            )
            assertFalse(WebSearchTool.NAME in agent.getActiveToolNames())
            assertEquals(ChatStatus.Ready, vm.uiState.value.status)
            assertFalse(vm.uiState.value.toString().contains("brave-key"))
            vm.dismissError()
            h.credentials.failWrites = false
            // The failed refresh left the stored key intact.
            assertEquals(
                "brave-key",
                h.searchProviders.apiKey(SearchProviderService.BRAVE_PROVIDER_ID)
            )

            vm.refreshSearchProviderStatus()
            vm.awaitState {
                it.searchProviderOptions.single {
                    it.id ==
                        SearchProviderService.BRAVE_PROVIDER_ID
                }.configured
            }
            assertTrue(WebSearchTool.NAME in agent.getActiveToolNames())

            vm.closeForTest()
        }

    @Test
    fun searchEnabled_newSession_agentCreatedWithWebSearchActive() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            val vm = h.newViewModel()
            vm.awaitState { it.status == ChatStatus.NeedsConfiguration }
            vm.configure(apiKey = "k")
            vm.awaitState { it.status == ChatStatus.Ready }
            val firstId = vm.uiState.value.activeSessionId!!
            vm.saveSearchProviderCredential(SearchProviderService.BRAVE_PROVIDER_ID, "brave-key")
            vm.awaitState {
                it.searchProviderOptions.single {
                    it.id ==
                        SearchProviderService.BRAVE_PROVIDER_ID
                }.configured
            }
            assertTrue(WebSearchTool.NAME in h.createdAgents.single().getActiveToolNames())

            // Binding a new session synchronizes web_search.
            vm.newSession()
            vm.awaitState { it.activeSessionId != firstId }
            val newAgent = h.createdAgents.single { it !== h.createdAgents.first() }
            assertEquals(1, newAgent.getActiveToolNames().count { it == WebSearchTool.NAME })
            assertEquals(WebSearchTool.NAME, newAgent.getActiveToolNames().last())

            vm.closeForTest()
        }

    @Test
    fun searchSwitchMidStream_keepsAdvertisedExecutorUntilNextRequest() =
        runTest(mainDispatcherRule.scheduler) {
            MockWebServer().use { server ->
                val h = harness()
                val braveId = SearchProviderService.BRAVE_PROVIDER_ID
                val tavilyId = SearchProviderService.TAVILY_PROVIDER_ID
                h.searchProviders.saveApiKey(braveId, "initial-brave-key")
                h.searchProviders.saveApiKey(tavilyId, "tavily-key")
                val transport = SearchTransport(OkHttpClient())
                val baseUrl = server.url("/").toString()
                val vm = h.newViewModel(
                    listOf(
                        BraveSearchExecutor(transport, baseUrl),
                        TavilySearchExecutor(transport, baseUrl)
                    )
                )
                vm.awaitState { it.status == ChatStatus.NeedsConfiguration }
                vm.configure(apiKey = "k")
                vm.awaitState { it.status == ChatStatus.Ready }
                val session = h.createdAgents.single()

                val finishResponse = CompletableDeferred<Unit>()
                val call = ToolCall(
                    id = "brave-call",
                    name = WebSearchTool.NAME,
                    arguments = buildJsonObject {
                        put("query", "kotlin")
                        put("freshness", "pw")
                    }
                )
                h.scriptedStreams.add(
                    flow {
                        emit(AssistantMessageEvent.Start(h.assistant("")))
                        finishResponse.await()
                        emit(
                            AssistantMessageEvent.Done(
                                StopReason.TOOL_USE,
                                h.assistant("", StopReason.TOOL_USE).copy(content = listOf(call))
                            )
                        )
                    }
                )
                h.scriptedStreams.add(
                    flowOf(AssistantMessageEvent.Done(StopReason.STOP, h.assistant("done")))
                )
                server.enqueue(MockResponse().setBody("""{"web":{"results":[]}}"""))
                vm.onDraftChange("Search the web")
                vm.send()
                waitUntil { h.streamedTools.isNotEmpty() }
                val first = h.streamedTools.single().single { it.name == WebSearchTool.NAME }
                assertTrue(first.description.contains("Brave"))
                assertEquals(
                    setOf("query", "freshness"),
                    (first.parameters as JsonObject).obj("properties")?.keys
                )

                vm.setActiveSearchProvider(tavilyId)
                waitUntil {
                    val active = session.state.value.tools.single {
                        it.definition.name == WebSearchTool.NAME
                    }
                    active.definition.description.contains("Tavily")
                }
                h.searchProviders.saveApiKey(braveId, "rotated-brave-key")
                finishResponse.complete(Unit)
                waitUntil { h.streamedTools.size == 2 && session.isIdle }

                val messages = session.state.value.messages
                val result = messages.filterIsInstance<ToolResultMessage>().single()
                assertFalse(result.isError)
                val noResults = TextContent("No results found for \"kotlin\".")
                assertEquals(listOf(noResults), result.content)
                val request = checkNotNull(server.takeRequest(1, TimeUnit.SECONDS))
                val url = checkNotNull(request.requestUrl)
                assertEquals("/res/v1/web/search", url.encodedPath)
                assertEquals("pw", url.queryParameter("freshness"))
                assertEquals("rotated-brave-key", request.getHeader("X-Subscription-Token"))

                val next = h.streamedTools.last().single { it.name == WebSearchTool.NAME }
                assertTrue(next.description.contains("Tavily"))
                val nextProperties = (next.parameters as JsonObject).obj("properties")
                assertEquals(setOf("query"), nextProperties?.keys)

                vm.closeForTest()
            }
        }
}
