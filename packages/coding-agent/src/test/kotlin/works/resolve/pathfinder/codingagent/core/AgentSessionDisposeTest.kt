package works.resolve.pathfinder.codingagent.core

import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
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
import works.resolve.pathfinder.ai.SimpleStreamOptions
import works.resolve.pathfinder.ai.StopReason
import works.resolve.pathfinder.ai.StrictJsonSchemaMode
import works.resolve.pathfinder.ai.Tool
import works.resolve.pathfinder.ai.api.AnthropicMessagesApi
import works.resolve.pathfinder.ai.transport.HttpStreamingTransport
import works.resolve.pathfinder.ai.transport.ProviderHttpException
import works.resolve.pathfinder.ai.transport.SseEvent
import works.resolve.pathfinder.ai.transport.TransportRequest
import works.resolve.pathfinder.ai.transport.TransportResponse

class AgentSessionDisposeTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `disposing a session makes its reopened conversation try strict tools again`() = runTest {
        val strictAttempts = mutableListOf<Boolean?>()
        val api = AnthropicMessagesApi(object : HttpStreamingTransport {
            override suspend fun post(request: TransportRequest): TransportResponse {
                val tool = Json.parseToJsonElement(request.body.decodeToString())
                    .jsonObject.getValue("tools").jsonArray.single().jsonObject
                strictAttempts += tool["strict"]?.jsonPrimitive?.booleanOrNull
                if (strictAttempts.size == 1) {
                    throw ProviderHttpException(
                        status = 400,
                        headers = emptyMap(),
                        body = """
                            {"type":"error","error":{"type":"invalid_request_error",
                            "message":"The compiled grammar is too large"}}
                        """.trimIndent()
                    )
                }
                return TransportResponse(
                    status = 200,
                    headers = emptyMap(),
                    events = flowOf(
                        SseEvent(
                            """{"type":"message_start","message":{"id":"msg_test","usage":{}}}""",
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
        })
        val model = Model(
            id = "claude-test",
            name = "Claude Test",
            api = "anthropic-messages",
            provider = "anthropic",
            baseUrl = "https://example.invalid",
            anthropicCompat = AnthropicMessagesCompat(supportsStrictTools = true)
        )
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

        suspend fun AgentSession.completePrompt(text: String) {
            prompt(text)
            val reply = state.value.messages.last() as AssistantMessage
            assertEquals(reply.errorMessage, StopReason.STOP, reply.stopReason)
        }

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
}
