package works.resolve.pathfinder.codingagent.core

import kotlin.test.assertFailsWith
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import works.resolve.pathfinder.agent.Agent
import works.resolve.pathfinder.agent.AgentTool
import works.resolve.pathfinder.agent.AgentToolResult
import works.resolve.pathfinder.agent.AgentToolUpdateCallback
import works.resolve.pathfinder.agent.StreamFn
import works.resolve.pathfinder.ai.AnthropicMessagesCompat
import works.resolve.pathfinder.ai.AssistantMessage
import works.resolve.pathfinder.ai.CacheRetention
import works.resolve.pathfinder.ai.ConstrainedSamplingConfig
import works.resolve.pathfinder.ai.Model
import works.resolve.pathfinder.ai.Models
import works.resolve.pathfinder.ai.Provider
import works.resolve.pathfinder.ai.ProviderResponse
import works.resolve.pathfinder.ai.SimpleStreamOptions
import works.resolve.pathfinder.ai.StopReason
import works.resolve.pathfinder.ai.StrictJsonSchemaMode
import works.resolve.pathfinder.ai.Tool
import works.resolve.pathfinder.ai.UserMessage
import works.resolve.pathfinder.ai.api.AnthropicMessagesApi
import works.resolve.pathfinder.ai.testing.fixedApiKeyAuth
import works.resolve.pathfinder.ai.transport.HttpStreamingTransport
import works.resolve.pathfinder.ai.transport.ProviderHttpException
import works.resolve.pathfinder.ai.transport.SseEvent
import works.resolve.pathfinder.ai.transport.TransportRequest
import works.resolve.pathfinder.ai.transport.TransportResponse

class AgentSessionDisposeTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val model = Model(
        id = "claude-test",
        name = "Claude Test",
        api = "anthropic-messages",
        provider = "anthropic",
        baseUrl = "https://example.invalid",
        anthropicCompat = AnthropicMessagesCompat(supportsStrictTools = true)
    )

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `auth preflight cannot start a prompt after disposal`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val authEntered = CompletableDeferred<Unit>()
        val releaseAuth = CompletableDeferred<Unit>()
        val manager = SessionManager.create(temp.root, ioDispatcher = dispatcher)
        var requests = 0
        val session = AgentSession(
            agent = Agent(
                model = model,
                streamFn = StreamFn { _, _, _ ->
                    requests++
                    flowOf()
                }
            ),
            manager = manager,
            settingsManager = SettingsManager.inMemory(),
            models = Models(emptyList()),
            hasConfiguredAuth = {
                authEntered.complete(Unit)
                releaseAuth.await()
                true
            },
            loopDispatcher = dispatcher
        )
        val prompt = launch { session.prompt("Waiting for auth") }
        authEntered.await()
        assertTrue(session.isIdle)

        val disposal = launch { session.dispose() }
        runCurrent()
        assertTrue("disposal need not wait for auth", disposal.isCompleted)

        releaseAuth.complete(Unit)
        prompt.join()
        assertTrue(prompt.isCancelled)
        assertFailsWith<CancellationException> { session.prompt("After disposal") }
        assertEquals(0, requests)
        assertTrue(session.state.value.messages.isEmpty())
        assertTrue(manager.getBranch().isEmpty())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `disposal persists the aborted turn even if the disposer is cancelled`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val requestEntered = CompletableDeferred<Unit>()
        val requestAborting = CompletableDeferred<Unit>()
        val settleRequest = CompletableDeferred<Unit>()
        val manager = SessionManager.create(temp.root, ioDispatcher = dispatcher)
        val session = AgentSession(
            agent = Agent(
                model = model,
                streamFn = StreamFn { _, _, _ ->
                    flow {
                        try {
                            requestEntered.complete(Unit)
                            awaitCancellation()
                        } finally {
                            withContext(NonCancellable) {
                                requestAborting.complete(Unit)
                                settleRequest.await()
                            }
                        }
                    }
                }
            ),
            manager = manager,
            settingsManager = SettingsManager.inMemory(),
            loopDispatcher = dispatcher
        )
        val prompt = launch { session.prompt("First") }
        requestEntered.await()
        val disposal = launch { session.dispose() }
        requestAborting.await()
        disposal.cancel()
        try {
            runCurrent()
            assertFalse("disposal must wait for the active turn", disposal.isCompleted)
            assertFailsWith<CancellationException> {
                session.prompt("Too late", StreamingBehavior.STEER)
            }
        } finally {
            settleRequest.complete(Unit)
        }
        disposal.join()
        prompt.join()
        assertTrue(prompt.isCancelled)
        assertNull(session.agent.prepareNextTurnWithContext)
        val reopened = SessionManager.open(
            requireNotNull(manager.getSessionFile()),
            ioDispatcher = dispatcher
        )
        val messages = reopened.buildSessionContext().messages
        assertEquals(1, messages.filterIsInstance<UserMessage>().size)
        assertEquals(StopReason.ABORTED, (messages.last() as AssistantMessage).stopReason)
    }

    @Test
    fun `disposing a session makes its reopened conversation try strict tools again`() = runTest {
        val strictAttempts = mutableListOf<Boolean?>()
        val api = AnthropicMessagesApi(object : HttpStreamingTransport {
            override suspend fun post(
                request: TransportRequest,
                onHeaders: (suspend (ProviderResponse) -> Unit)?
            ): TransportResponse {
                val tool = Json.parseToJsonElement(request.body.decodeToString())
                    .jsonObject.getValue("tools").jsonArray.single().jsonObject
                strictAttempts += tool["strict"]?.jsonPrimitive?.booleanOrNull
                val status = if (strictAttempts.size == 1) 400 else 200
                onHeaders?.invoke(ProviderResponse(status, emptyMap()))
                if (status == 400) {
                    throw ProviderHttpException(
                        status = 400,
                        headers = emptyMap(),
                        body = """
                            {"type":"error","error":{"type":"invalid_request_error",
                            "message":"The compiled grammar is too large"}}
                        """.trimIndent()
                    )
                }
                return anthropicReply("msg_test")
            }
        })
        val tool = object : AgentTool {
            override val definition = Tool(
                name = "lookup",
                description = "Look up a value",
                parameters = Json.parseToJsonElement(
                    """{"type":"object","properties":{"query":{"type":"string"}},"required":["query"]}"""
                ),
                constrainedSampling = ConstrainedSamplingConfig.JsonSchema(
                    StrictJsonSchemaMode.PREFER
                )
            )
            override val label = definition.name

            override suspend fun execute(
                toolCallId: String,
                arguments: JsonObject,
                onUpdate: AgentToolUpdateCallback
            ): AgentToolResult = error("unexpected tool call")
        }
        val dispatcher = StandardTestDispatcher(testScheduler)
        suspend fun createSession(manager: SessionManager) = AgentSession(
            agent = Agent(
                model = model,
                streamOptions = SimpleStreamOptions(
                    apiKey = "test-key",
                    sessionId = manager.getSessionId(),
                    cacheRetention = CacheRetention.NONE
                ),
                streamFn = StreamFn(api::streamSimple)
            ).also { it.replaceTranscript(manager.buildSessionContext().messages) },
            manager = manager,
            settingsManager = SettingsManager.inMemory(),
            tools = listOf(tool),
            loopDispatcher = dispatcher
        )

        val manager = SessionManager.create(temp.root, ioDispatcher = dispatcher)
        val session = createSession(manager)
        try {
            session.completePrompt("First")
            session.completePrompt("Next")
            assertEquals(listOf(true, null, null), strictAttempts)
        } finally {
            session.dispose()
        }

        val reopened = createSession(
            SessionManager.open(requireNotNull(manager.getSessionFile()), ioDispatcher = dispatcher)
        )
        try {
            reopened.completePrompt("After reopening")
            assertEquals(listOf(true, null, null, true), strictAttempts)
        } finally {
            reopened.dispose()
        }
    }

    @Test
    fun `disposing a session clears only its Anthropic message thread`() = runTest {
        val fixture = ThreadSessions(StandardTestDispatcher(testScheduler))
        val manager = fixture.newManager()
        fixture.withSession(fixture.newManager()) {
            completePrompt("Other session")
            fixture.withSession(manager) {
                completePrompt("First")
                completePrompt("Next")
            }
            completePrompt("Other session follow-up")
            fixture.withSession(fixture.reopen(manager)) {
                completePrompt("After reopening")
            }
        }

        assertEquals(
            listOf("create", "create", "continue", "continue", "create"),
            fixture.threadTypes
        )
        assertEquals("msg_2", fixture.previousMessageId(2))
        assertEquals("msg_1", fixture.previousMessageId(3))
        assertEquals(5, fixture.requests.last().getValue("messages").jsonArray.size)
    }

    @Test
    fun `disposing a session clears its Anthropic message thread rejection`() = runTest {
        val fixture =
            ThreadSessions(StandardTestDispatcher(testScheduler), rejectFirstThread = true)
        val manager = fixture.newManager()
        fixture.withSession(manager) {
            completePrompt("Threads rejected")
            completePrompt("Still off")
        }
        fixture.withSession(fixture.reopen(manager)) {
            completePrompt("After reopening")
        }

        assertEquals(listOf("create", null, null, "create"), fixture.threadTypes)
    }

    private inner class ThreadSessions(
        private val dispatcher: CoroutineDispatcher,
        private val rejectFirstThread: Boolean = false
    ) : HttpStreamingTransport {
        private val threadModel = model.copy(
            anthropicCompat = AnthropicMessagesCompat(supportsMessageThreads = true)
        )
        private val models = Models(
            listOf(
                Provider(
                    id = threadModel.provider,
                    name = "Anthropic",
                    baseUrl = threadModel.baseUrl,
                    auth = fixedApiKeyAuth("test-key"),
                    models = listOf(threadModel),
                    apiId = threadModel.api,
                    api = AnthropicMessagesApi(this)
                )
            )
        )
        val requests = mutableListOf<JsonObject>()
        val threadTypes get() = requests.map { threadField(it, "type") }

        fun previousMessageId(index: Int) = threadField(requests[index], "previous_message_id")

        private fun threadField(body: JsonObject, key: String) =
            body["thread"]?.jsonObject?.get(key)?.jsonPrimitive?.content

        override suspend fun post(
            request: TransportRequest,
            onHeaders: (suspend (ProviderResponse) -> Unit)?
        ): TransportResponse {
            requests += Json.parseToJsonElement(request.body.decodeToString()).jsonObject
            if (rejectFirstThread && requests.size == 1) {
                throw ProviderHttpException(
                    status = 400,
                    headers = emptyMap(),
                    body = """
                        {"type":"error","error":{"type":"invalid_request_error",
                        "message":"Thread unsupported","details":{"error_code":"thread_unsupported_request"}}}
                    """.trimIndent()
                )
            }
            onHeaders?.invoke(ProviderResponse(200, emptyMap()))
            return anthropicReply("msg_${requests.size}")
        }

        suspend fun newManager() = SessionManager.create(temp.root, ioDispatcher = dispatcher)

        suspend fun reopen(manager: SessionManager) = SessionManager.open(
            requireNotNull(manager.getSessionFile()),
            ioDispatcher = dispatcher
        ).also { assertEquals(manager.getSessionId(), it.getSessionId()) }

        suspend fun withSession(manager: SessionManager, block: suspend AgentSession.() -> Unit) {
            val session = createAgentSession(
                manager = manager,
                settingsManager = SettingsManager.inMemory(
                    Settings(compaction = CompactionSettings(enabled = false))
                ),
                models = models,
                hasConfiguredAuth = models::hasConfiguredAuth,
                streamFn = modelsStreamFn(models),
                streamOptions = SimpleStreamOptions(
                    sessionId = manager.getSessionId(),
                    cacheRetention = CacheRetention.SHORT
                ),
                loopDispatcher = dispatcher
            ).session
            try {
                session.block()
            } finally {
                session.dispose()
            }
        }
    }

    private suspend fun AgentSession.completePrompt(text: String) {
        prompt(text)
        val reply = state.value.messages.last() as AssistantMessage
        assertEquals(reply.errorMessage, StopReason.STOP, reply.stopReason)
    }

    private fun anthropicReply(id: String) = TransportResponse(
        status = 200,
        headers = emptyMap(),
        events = flowOf(
            SseEvent(
                """{"type":"message_start","message":{"id":"$id","usage":{}}}""",
                name = "message_start"
            ),
            SseEvent(
                """{"index":0,"content_block":{"type":"text","text":"ok"}}""",
                name = "content_block_start"
            ),
            SseEvent("""{"index":0}""", name = "content_block_stop"),
            SseEvent(
                """{"type":"message_delta","delta":{"stop_reason":"end_turn"}}""",
                name = "message_delta"
            ),
            SseEvent("""{"type":"message_stop"}""", name = "message_stop")
        )
    )
}
