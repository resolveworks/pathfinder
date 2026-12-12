package works.resolve.pathfinder.codingagent.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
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
import works.resolve.pathfinder.ai.Models
import works.resolve.pathfinder.ai.Provider
import works.resolve.pathfinder.ai.ProviderResponse
import works.resolve.pathfinder.ai.StopReason
import works.resolve.pathfinder.ai.Tool
import works.resolve.pathfinder.ai.ToolCall
import works.resolve.pathfinder.ai.ToolResultMessage
import works.resolve.pathfinder.ai.api.OpenAiCompletionsApi
import works.resolve.pathfinder.ai.testing.FakeClock
import works.resolve.pathfinder.ai.testing.TestCatalogs
import works.resolve.pathfinder.ai.testing.fixedApiKeyAuth
import works.resolve.pathfinder.ai.transport.HttpStreamingTransport
import works.resolve.pathfinder.ai.transport.SseEvent
import works.resolve.pathfinder.ai.transport.TransportRequest
import works.resolve.pathfinder.ai.transport.TransportResponse

class AgentSessionReplayTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `reopening after aborting a partial tool call omits it from the request`() =
        replayAfterAbort(duringExecution = false)

    @Test
    fun `reopening after aborting tool execution replays the committed call and its result`() =
        replayAfterAbort(duringExecution = true)

    private fun replayAfterAbort(duringExecution: Boolean) = runTest(timeout = 10.seconds) {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = FakeClock()
        val abortPoint = CompletableDeferred<Unit>()
        val callId = "call_lookup"
        var executions = 0
        val tool = object : AgentTool {
            override val definition =
                Tool("lookup", "Look up a value", buildJsonObject { put("type", "object") })
            override val label = definition.name

            override suspend fun execute(
                toolCallId: String,
                arguments: JsonObject,
                onUpdate: AgentToolUpdateCallback
            ): AgentToolResult {
                executions++
                abortPoint.complete(Unit)
                awaitCancellation()
            }
        }
        val responses = ArrayDeque(
            listOf(
                flow {
                    val args = if (duringExecution) "{}" else "{"
                    emit(
                        SseEvent(
                            """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"$callId","type":"function",
                                "function":{"name":"lookup","arguments":"$args"}}]}}]}"""
                        )
                    )
                    if (!duringExecution) {
                        // The partial call has reached the loop; the stream has not finished.
                        abortPoint.complete(Unit)
                        awaitCancellation()
                    }
                    emit(SseEvent("""{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}"""))
                    emit(SseEvent("[DONE]"))
                },
                flowOf(
                    SseEvent(
                        """{"choices":[{"delta":{"content":"Resumed"},"finish_reason":"stop"}]}"""
                    ),
                    SseEvent("[DONE]")
                )
            )
        )
        val requests = mutableListOf<TransportRequest>()
        val transport = object : HttpStreamingTransport {
            override suspend fun post(
                request: TransportRequest,
                onHeaders: (suspend (ProviderResponse) -> Unit)?
            ): TransportResponse {
                requests.add(request)
                return TransportResponse(200, emptyMap(), responses.removeFirst())
            }
        }
        val model = TestCatalogs.GLM_5_2
        val models = Models(
            listOf(
                Provider(
                    model.provider,
                    model.name,
                    model.baseUrl,
                    fixedApiKeyAuth("test-key"),
                    listOf(model),
                    model.api,
                    OpenAiCompletionsApi(transport, clock = clock)
                )
            )
        )
        val settings = SettingsManager.inMemory(
            Settings(
                retry = RetrySettings(enabled = false),
                compaction = CompactionSettings(enabled = false)
            )
        )
        suspend fun createSession(manager: SessionManager) = createAgentSession(
            manager = manager,
            settingsManager = settings,
            models = models,
            hasConfiguredAuth = { it == model.provider },
            streamFn = modelsStreamFn(models),
            tools = listOf(tool),
            loopDispatcher = dispatcher
        ).session

        val manager = SessionManager.create(
            temp.newFolder(),
            clock = clock,
            ioDispatcher = dispatcher
        )
        val session = createSession(manager)
        val interrupted = launch { session.prompt("Look up a value") }
        abortPoint.await()
        session.abort()
        interrupted.join()
        assertTrue(interrupted.isCancelled)
        assertEquals(1, requests.size, "abort must not send another request")
        session.dispose()

        val reopened = SessionManager.open(
            checkNotNull(manager.getSessionFile()),
            clock,
            ioDispatcher = dispatcher
        )
        val history = reopened.buildSessionContext().messages
        val aborted = assertIs<AssistantMessage>(history.last())
        assertEquals(StopReason.ABORTED, aborted.stopReason)
        if (duringExecution) {
            val result = history.filterIsInstance<ToolResultMessage>().single()
            assertEquals(callId, result.toolCallId)
            assertTrue(result.isError)
        } else {
            assertEquals(callId, aborted.content.filterIsInstance<ToolCall>().single().id)
            assertTrue(history.none { it is ToolResultMessage })
        }

        val resumed = createSession(reopened)
        resumed.prompt("Continue")
        assertEquals(
            StopReason.STOP,
            assertIs<AssistantMessage>(resumed.state.value.messages.last()).stopReason
        )
        assertEquals(if (duringExecution) 1 else 0, executions)
        assertEquals(2, requests.size)
        val replay = Json.parseToJsonElement(requests.last().body.decodeToString()).jsonObject
            .getValue("messages").jsonArray.map { it.jsonObject }
            .dropWhile {
                it.getValue("role").jsonPrimitive.content in listOf("system", "developer")
            }
        val roles = replay.map { it.getValue("role").jsonPrimitive.content }
        if (duringExecution) {
            assertEquals(listOf("user", "assistant", "tool", "user"), roles)
            val call = replay[1].getValue("tool_calls").jsonArray.single().jsonObject
            assertEquals(callId, call.getValue("id").jsonPrimitive.content)
            assertEquals(callId, replay[2].getValue("tool_call_id").jsonPrimitive.content)
            assertEquals("Operation aborted", replay[2].getValue("content").jsonPrimitive.content)
        } else {
            assertEquals(listOf("user", "user"), roles)
        }
    }
}
