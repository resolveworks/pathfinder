package works.resolve.pathfinder.agent

import kotlin.test.assertFailsWith
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import works.resolve.pathfinder.ai.AssistantMessage
import works.resolve.pathfinder.ai.AssistantMessageEvent
import works.resolve.pathfinder.ai.ImageContent
import works.resolve.pathfinder.ai.Message
import works.resolve.pathfinder.ai.Model
import works.resolve.pathfinder.ai.ModelThinkingLevel
import works.resolve.pathfinder.ai.SimpleStreamOptions
import works.resolve.pathfinder.ai.StopReason
import works.resolve.pathfinder.ai.SystemMessage
import works.resolve.pathfinder.ai.TextContent
import works.resolve.pathfinder.ai.ThinkingLevel
import works.resolve.pathfinder.ai.Tool
import works.resolve.pathfinder.ai.ToolCall
import works.resolve.pathfinder.ai.ToolResultMessage
import works.resolve.pathfinder.ai.TranscriptContext
import works.resolve.pathfinder.ai.Usage
import works.resolve.pathfinder.ai.UserMessage
import works.resolve.pathfinder.ai.utils.getCurrentSystemPrompt
import works.resolve.pathfinder.ai.utils.getCurrentTools

class AgentLoopTest {

    private val model = Model(
        id = "glm-4.6",
        name = "GLM",
        api = "openai-completions",
        provider = "zai",
        baseUrl = "https://example.invalid"
    )

    private fun assistant(
        text: String = "hello",
        stopReason: StopReason = StopReason.STOP,
        errorMessage: String? = null
    ) = AssistantMessage(
        content = listOf(TextContent(text)),
        api = model.api,
        provider = model.provider,
        model = model.id,
        stopReason = stopReason,
        errorMessage = errorMessage,
        thinkingLevel = ModelThinkingLevel.OFF
    )

    private fun toolCallAssistant(
        vararg calls: ToolCall,
        stopReason: StopReason = StopReason.TOOL_USE
    ) = AssistantMessage(
        content = calls.toList(),
        api = model.api,
        provider = model.provider,
        model = model.id,
        stopReason = stopReason,
        thinkingLevel = ModelThinkingLevel.OFF
    )

    private fun scriptedStream(
        vararg messages: AssistantMessage,
        contexts: MutableList<TranscriptContext> = mutableListOf()
    ): StreamFn {
        var call = 0
        return StreamFn { _, ctx, _ ->
            contexts.add(ctx)
            val message = messages.getOrElse(call++) {
                error("unexpected provider call #${call - 1}")
            }
            flowOf(AssistantMessageEvent.Done(message.stopReason, message))
        }
    }

    /** Context whose transcript already declares the tools, so the loop announces no delta. */
    private fun toolContext(vararg tools: AgentTool): AgentContext = AgentContext(
        messages = listOf(
            SystemMessage(content = emptyList(), toolsAdded = tools.map { it.definition })
        ),
        tools = tools.toList()
    )

    private class FakeTool(
        override val definition: Tool = Tool("my_tool", "test tool", buildJsonObject {}),
        override val executionMode: ToolExecutionMode? = null,
        val prepare: ((JsonObject) -> JsonObject)? = null,
        val executeImpl: suspend (String, JsonObject, AgentToolUpdateCallback) -> AgentToolResult =
            { _, _, _ -> AgentToolResult(listOf(TextContent("ok"))) }
    ) : AgentTool {
        override val label = definition.name

        override val prepareArguments = prepare

        val executedCalls = mutableListOf<Pair<String, JsonObject>>()

        override suspend fun execute(
            toolCallId: String,
            arguments: JsonObject,
            onUpdate: AgentToolUpdateCallback
        ): AgentToolResult {
            executedCalls.add(toolCallId to arguments)
            return executeImpl(toolCallId, arguments, onUpdate)
        }
    }

    private fun typeLabels(events: List<AgentEvent>) = events.map { it::class.simpleName }

    @Test
    fun `success path emits full lifecycle in order and returns new messages`() = runTest {
        val final = assistant("hi there")
        var capturedContext: TranscriptContext? = null
        var capturedOptions: SimpleStreamOptions? = null
        val streamFn = StreamFn { m, ctx, opts ->
            assertEquals(model, m)
            capturedContext = ctx
            capturedOptions = opts
            flowOf(
                AssistantMessageEvent.Start(assistant("")),
                AssistantMessageEvent.TextDelta(0, "hi "),
                AssistantMessageEvent.TextEnd(0, "hi there", final),
                AssistantMessageEvent.Done(StopReason.STOP, final)
            )
        }
        val prompt = UserMessage.ofText("q")
        val context = AgentContext(messages = listOf(UserMessage.ofText("earlier")))

        val events = mutableListOf<AgentEvent>()
        val result =
            runAgentLoop(listOf(prompt), context, AgentLoopConfig(model, streamFn = streamFn)) {
                events.add(it)
            }

        assertEquals(
            listOf(
                "AgentStart", "TurnStart",
                "MessageStart", "MessageEnd",
                "MessageStart", "MessageUpdate", "MessageUpdate", "MessageEnd",
                "TurnEnd", "AgentEnd"
            ),
            typeLabels(events)
        )
        assertEquals(prompt, (events[2] as AgentEvent.MessageStart).message)
        assertEquals(assistant(""), (events[4] as AgentEvent.MessageStart).message)
        val updateDelta = (events[5] as AgentEvent.MessageUpdate).assistantMessageEvent
        assertEquals(AssistantMessageEvent.TextDelta(0, "hi "), updateDelta)
        val updateEnd = (events[6] as AgentEvent.MessageUpdate).assistantMessageEvent
        assertTrue(updateEnd is AssistantMessageEvent.TextEnd)
        assertEquals(final, (events[7] as AgentEvent.MessageEnd).message)
        assertEquals(
            ModelThinkingLevel.OFF,
            ((events[7] as AgentEvent.MessageEnd).message as AssistantMessage).thinkingLevel
        )
        assertEquals(final, (events[8] as AgentEvent.TurnEnd).message)
        assertEquals(listOf<Message>(prompt, final), result)
        assertEquals(listOf<Message>(prompt, final), (events[9] as AgentEvent.AgentEnd).messages)

        assertEquals(
            listOf<Message>(UserMessage.ofText("earlier"), prompt),
            capturedContext!!.messages
        )
        assertTrue(getCurrentTools(capturedContext.messages).isEmpty())
        assertEquals(
            SimpleStreamOptions(identity = DEFAULT_AGENT_IDENTITY),
            capturedOptions
        )

        assertEquals(1, context.messages.size)
    }

    @Test
    fun `multiple prompts each emit message pairs and reach the provider`() = runTest {
        val final = assistant()
        var capturedContext: TranscriptContext? = null
        val streamFn = StreamFn { _, ctx, _ ->
            capturedContext = ctx
            flowOf(AssistantMessageEvent.Done(StopReason.STOP, final))
        }
        val p1 = UserMessage.ofText("a")
        val p2 = UserMessage.ofText("b")

        val events = mutableListOf<AgentEvent>()
        val result =
            runAgentLoop(
                listOf(p1, p2),
                AgentContext(messages = emptyList()),
                AgentLoopConfig(model, streamFn = streamFn)
            ) {
                events.add(it)
            }

        assertEquals(
            listOf(
                "AgentStart", "TurnStart",
                "MessageStart", "MessageEnd", "MessageStart", "MessageEnd",
                "MessageStart", "MessageEnd", "TurnEnd", "AgentEnd"
            ),
            typeLabels(events)
        )
        assertEquals(listOf<Message>(p1, p2, final), result)
        assertEquals(listOf<Message>(p1, p2), capturedContext!!.messages)
    }

    @Test
    fun `pre-start error synthesizes message_start before message_end`() = runTest {
        val error = assistant(stopReason = StopReason.ERROR, errorMessage = "401 unauthorized")
        val streamFn = StreamFn { _, _, _ ->
            flowOf(AssistantMessageEvent.Error(StopReason.ERROR, error))
        }

        val events = mutableListOf<AgentEvent>()
        val result = runAgentLoop(
            listOf(UserMessage.ofText("q")),
            AgentContext(messages = emptyList()),
            AgentLoopConfig(model, streamFn = streamFn)
        ) { events.add(it) }

        assertEquals(
            listOf(
                "AgentStart",
                "TurnStart",
                "MessageStart",
                "MessageEnd",
                "MessageStart",
                "MessageEnd",
                "TurnEnd",
                "AgentEnd"
            ),
            typeLabels(events)
        )
        assertEquals(error, (events[4] as AgentEvent.MessageStart).message)
        assertEquals(error, (events[5] as AgentEvent.MessageEnd).message)
        assertEquals(error, (events[6] as AgentEvent.TurnEnd).message)
        val newMessages = listOf<UserMessage>(UserMessage.ofText("q")) + listOf(error)
        assertEquals(newMessages, result)
        assertEquals(newMessages, (events[7] as AgentEvent.AgentEnd).messages)
    }

    @Test
    fun `first terminal wins and upstream cleanup finishes before the message commits`() = runTest {
        val final = assistant("done")
        val lateError = assistant(stopReason = StopReason.ERROR, errorMessage = "late error")
        var cleanedUp = false
        var continuedPastTerminal = false
        val streamFn = StreamFn { _, _, _ ->
            flow {
                emit(AssistantMessageEvent.Start(assistant("")))
                emit(AssistantMessageEvent.TextDelta(0, "done"))
                try {
                    emit(AssistantMessageEvent.Done(StopReason.STOP, final))
                    continuedPastTerminal = true
                    emit(AssistantMessageEvent.Error(StopReason.ERROR, lateError))
                } finally {
                    cleanedUp = true
                }
            }
        }

        val events = mutableListOf<AgentEvent>()
        val result = runAgentLoop(
            listOf(UserMessage.ofText("q")),
            AgentContext(messages = emptyList()),
            AgentLoopConfig(model, streamFn = streamFn)
        ) { event ->
            if (event is AgentEvent.MessageEnd && event.message is AssistantMessage) {
                assertTrue(cleanedUp)
            }
            events.add(event)
        }

        assertEquals(
            listOf(
                "AgentStart", "TurnStart",
                "MessageStart", "MessageEnd",
                "MessageStart", "MessageUpdate", "MessageEnd", "TurnEnd", "AgentEnd"
            ),
            typeLabels(events)
        )
        assertFalse(continuedPastTerminal)
        assertEquals(final, (events[6] as AgentEvent.MessageEnd).message)
        assertEquals(final, result[1])
    }

    @Test
    fun `tool definitions reach the provider in first and follow-up contexts`() = runTest {
        val tool1 = FakeTool(Tool("t1", "one", buildJsonObject {}))
        val tool2 = FakeTool(Tool("t2", "two", buildJsonObject {}))
        val contexts = mutableListOf<TranscriptContext>()
        val streamFn = scriptedStream(
            toolCallAssistant(ToolCall("c1", "t1", buildJsonObject { put("a", 1) })),
            assistant("done"),
            contexts = contexts
        )
        val prompt = UserMessage.ofText("q")

        runAgentLoop(
            listOf(prompt),
            AgentContext(messages = emptyList(), tools = listOf(tool1, tool2)),
            AgentLoopConfig(model, streamFn = streamFn)
        ) { }

        assertEquals(2, contexts.size)
        assertEquals(
            listOf(tool1.definition, tool2.definition),
            getCurrentTools(contexts[0].messages)
        )
        assertEquals(
            listOf(tool1.definition, tool2.definition),
            getCurrentTools(contexts[1].messages)
        )
        assertEquals("t1", ((contexts[1].messages[3]) as ToolResultMessage).toolName)
    }

    @Test
    fun `single successful tool call emits full lifecycle and returns messages in order`() =
        runTest {
            val tool = FakeTool(
                Tool("my_tool", "d", buildJsonObject {}),
                prepare = { args ->
                    if (args.containsKey("x")) {
                        args
                    } else {
                        JsonObject(args + ("x" to kotlinx.serialization.json.JsonPrimitive(0)))
                    }
                }
            )
            val assistant1 =
                toolCallAssistant(ToolCall("c1", "my_tool", buildJsonObject { put("a", 1) }))
            val assistant2 = assistant("done")
            val streamFn = scriptedStream(assistant1, assistant2)
            val prompt = UserMessage.ofText("q")

            val events = mutableListOf<AgentEvent>()
            val result = runAgentLoop(
                listOf(prompt),
                toolContext(tool),
                AgentLoopConfig(model, streamFn = streamFn)
            ) { events.add(it) }

            assertEquals(
                listOf(
                    "AgentStart", "TurnStart",
                    "MessageStart", "MessageEnd", // prompt
                    "MessageStart", "MessageEnd", // assistant 1
                    "ToolExecutionStart", "ToolExecutionEnd",
                    "MessageStart", "MessageEnd", // tool result message
                    "TurnEnd", "TurnStart",
                    "MessageStart", "MessageEnd", // assistant 2
                    "TurnEnd", "AgentEnd"
                ),
                typeLabels(events)
            )

            val start = events[6] as AgentEvent.ToolExecutionStart
            assertEquals("c1", start.toolCallId)
            assertEquals("my_tool", start.toolName)
            assertEquals(buildJsonObject { put("a", 1) }, start.arguments)

            val end = events[7] as AgentEvent.ToolExecutionEnd
            assertEquals("c1", end.toolCallId)
            assertFalse(end.isError)
            assertEquals(listOf(TextContent("ok")), end.result.content)

            val toolResult = events[8] as AgentEvent.MessageStart
            val trm = toolResult.message as ToolResultMessage
            assertEquals("c1", trm.toolCallId)
            assertEquals("my_tool", trm.toolName)
            assertFalse(trm.isError)
            assertEquals(trm, (events[9] as AgentEvent.MessageEnd).message)

            val turnEnd1 = events[10] as AgentEvent.TurnEnd
            assertEquals(assistant1, turnEnd1.message)
            assertEquals(listOf(trm), turnEnd1.toolResults)

            val turnEnd2 = events[14] as AgentEvent.TurnEnd
            assertEquals(assistant2, turnEnd2.message)
            assertTrue(turnEnd2.toolResults.isEmpty())

            assertEquals(
                listOf(
                    "c1" to buildJsonObject {
                        put("a", 1)
                        put("x", 0)
                    }
                ),
                tool.executedCalls
            )

            assertEquals(listOf<Message>(prompt, assistant1, trm, assistant2), result)
            assertEquals(result, (events[15] as AgentEvent.AgentEnd).messages)
        }

    @Test
    fun `tool results setting terminate stop the run after the batch`() = runTest {
        // pi: "should stop after a tool batch when every tool result sets
        // terminate=true" — no second provider request.
        val tool = FakeTool(
            executeImpl = { _, _, _ ->
                AgentToolResult(listOf(TextContent("ok")), terminate = true)
            }
        )
        val assistant1 = toolCallAssistant(ToolCall("c1", "my_tool", JsonObject(emptyMap())))
        val streamFn = scriptedStream(assistant1)

        val events = mutableListOf<AgentEvent>()
        val result = runAgentLoop(
            listOf(UserMessage.ofText("q")),
            toolContext(tool),
            AgentLoopConfig(model, streamFn = streamFn)
        ) { events.add(it) }

        val labels = typeLabels(events)
        val turnEnd = labels.indexOfLast { it == "TurnEnd" }
        // The tool turn is the last turn: no TurnStart follows it.
        assertFalse(labels.drop(turnEnd + 1).contains("TurnStart"))
        assertEquals("AgentEnd", labels.last())
        assertEquals(1, tool.executedCalls.size)
        assertEquals(3, result.size) // prompt, assistant, tool result
    }

    @Test
    fun `a batch without every result terminating continues the run`() = runTest {
        // pi: "should continue after parallel tool calls when not all tool
        // results terminate".
        val tool = FakeTool(
            executeImpl = { id, _, _ ->
                AgentToolResult(
                    listOf(TextContent("ok")),
                    terminate = id == "c1"
                )
            }
        )
        val assistant1 = toolCallAssistant(
            ToolCall("c1", "my_tool", JsonObject(emptyMap())),
            ToolCall("c2", "my_tool", JsonObject(emptyMap()))
        )
        val assistant2 = assistant("done")
        val streamFn = scriptedStream(assistant1, assistant2)

        val events = mutableListOf<AgentEvent>()
        val result = runAgentLoop(
            listOf(UserMessage.ofText("q")),
            toolContext(tool),
            AgentLoopConfig(model, streamFn = streamFn)
        ) { events.add(it) }

        val labels = typeLabels(events)
        // The terminating result did not end the run: a second turn ran.
        assertTrue(labels.drop(labels.indexOfFirst { it == "TurnEnd" } + 1).contains("TurnStart"))
        assertEquals(5, result.size) // prompt, assistant, 2 tool results, final assistant
    }

    @Test
    fun `multiple tool turns continue until a response has no tool calls`() = runTest {
        val tool = FakeTool(Tool("t", "d", buildJsonObject {}))
        val a1 =
            toolCallAssistant(
                ToolCall("c1", "t", JsonObject(emptyMap())),
                ToolCall("c2", "t", JsonObject(emptyMap()))
            )
        val a2 = toolCallAssistant(ToolCall("c3", "t", JsonObject(emptyMap())))
        val a3 = assistant("done")
        val streamFn = scriptedStream(a1, a2, a3)

        val events = mutableListOf<AgentEvent>()
        val result = runAgentLoop(
            listOf(UserMessage.ofText("q")),
            toolContext(tool),
            AgentLoopConfig(model, streamFn = streamFn)
        ) { events.add(it) }

        assertEquals(3, typeLabels(events).count { it == "TurnStart" })
        val turnEnds = events.filterIsInstance<AgentEvent.TurnEnd>()
        assertEquals(listOf(2, 1, 0), turnEnds.map { it.toolResults.size })
        assertEquals(listOf("c1", "c2", "c3"), tool.executedCalls.map { it.first })
        val roles = result.map { it.role }
        assertEquals(7, result.size)
        assertEquals("c1", (result[2] as ToolResultMessage).toolCallId)
        assertEquals("c2", (result[3] as ToolResultMessage).toolCallId)
        assertEquals("c3", (result[5] as ToolResultMessage).toolCallId)
        assertTrue(roles[0].name == "USER")
    }

    @Test
    fun `assistant error stop reason never executes embedded tool calls`() = runTest {
        val tool = FakeTool()
        val message = toolCallAssistant(
            ToolCall("c1", "my_tool", JsonObject(emptyMap())),
            stopReason = StopReason.ERROR
        )
            .copy(errorMessage = "boom")
        val streamFn = scriptedStream(message)

        val events = mutableListOf<AgentEvent>()
        val result = runAgentLoop(
            listOf(UserMessage.ofText("q")),
            toolContext(tool),
            AgentLoopConfig(model, streamFn = streamFn)
        ) { events.add(it) }

        assertTrue(tool.executedCalls.isEmpty())
        assertTrue(events.none { it is AgentEvent.ToolExecutionStart })
        val turnEnd = events.filterIsInstance<AgentEvent.TurnEnd>().single()
        assertTrue(turnEnd.toolResults.isEmpty())
        assertEquals(listOf<Message>(UserMessage.ofText("q"), message), result)
        assertTrue(events.last() is AgentEvent.AgentEnd)
    }

    @Test
    fun `assistant aborted stop reason never executes embedded tool calls`() = runTest {
        val tool = FakeTool()
        val message =
            toolCallAssistant(
                ToolCall("c1", "my_tool", JsonObject(emptyMap())),
                stopReason = StopReason.ABORTED
            )
        val streamFn = scriptedStream(message)

        val events = mutableListOf<AgentEvent>()
        val result = runAgentLoop(
            listOf(UserMessage.ofText("q")),
            toolContext(tool),
            AgentLoopConfig(model, streamFn = streamFn)
        ) { events.add(it) }

        assertTrue(tool.executedCalls.isEmpty())
        assertTrue(events.none { it is AgentEvent.ToolExecutionStart })
        assertTrue(events.filterIsInstance<AgentEvent.TurnEnd>().single().toolResults.isEmpty())
        assertEquals(listOf<Message>(UserMessage.ofText("q"), message), result)
    }

    @Test
    fun `length stop reason fails every call without invoking tools`() = runTest {
        val tool = FakeTool()
        val message = toolCallAssistant(
            ToolCall("c1", "my_tool", buildJsonObject { put("a", 1) }),
            ToolCall("c2", "my_tool", buildJsonObject { put("b", 2) }),
            stopReason = StopReason.LENGTH
        )
        val streamFn = scriptedStream(message, assistant("redone"))

        val events = mutableListOf<AgentEvent>()
        val result = runAgentLoop(
            listOf(UserMessage.ofText("q")),
            toolContext(tool),
            AgentLoopConfig(model, streamFn = streamFn)
        ) { events.add(it) }

        assertTrue(tool.executedCalls.isEmpty())
        val expectedText =
            "Tool call \"my_tool\" was not executed: the response hit the output token limit, " +
                "so its arguments may be truncated. Re-issue the tool call with complete arguments."

        val starts = events.filterIsInstance<AgentEvent.ToolExecutionStart>()
        assertEquals(listOf("c1", "c2"), starts.map { it.toolCallId })
        assertEquals(buildJsonObject { put("a", 1) }, starts[0].arguments)
        assertEquals(buildJsonObject { put("b", 2) }, starts[1].arguments)

        val ends = events.filterIsInstance<AgentEvent.ToolExecutionEnd>()
        assertEquals(listOf("c1", "c2"), ends.map { it.toolCallId })
        assertTrue(ends.all { it.isError })
        assertTrue(ends.all { (it.result.content.single() as TextContent).text == expectedText })
        assertTrue(ends.all { it.result.details == JsonObject(emptyMap()) })

        val turnEnds = events.filterIsInstance<AgentEvent.TurnEnd>()
        assertEquals(2, turnEnds.size)
        assertEquals(2, turnEnds[0].toolResults.size)
        assertTrue(turnEnds[0].toolResults.all { it.isError })
        assertEquals(2, typeLabels(events).count { it == "TurnStart" })
        // The failed calls count as tool results, so the model gets a follow-up turn.
        assertEquals(5, result.size) // prompt, assistant, two tool results, follow-up assistant
        assertEquals(
            "redone",
            ((result[4] as AssistantMessage).content.single() as TextContent).text
        )
    }

    @Test
    fun `prepareArguments rejection message becomes the error result`() = runTest {
        val tool = FakeTool(
            prepare = { throw IllegalArgumentException("bad args") }
        )
        val events = mutableListOf<AgentEvent>()
        val streamFn = scriptedStream(
            toolCallAssistant(ToolCall("c1", "my_tool", JsonObject(emptyMap()))),
            assistant("done")
        )
        runAgentLoop(
            listOf(UserMessage.ofText("q")),
            toolContext(tool),
            AgentLoopConfig(model, streamFn = streamFn)
        ) { events.add(it) }

        val end = events.filterIsInstance<AgentEvent.ToolExecutionEnd>().single()
        assertTrue(end.isError)
        assertEquals("bad args", (end.result.content.single() as TextContent).text)
        assertNull(end.durationMs)
        assertTrue(tool.executedCalls.isEmpty())
    }

    private val readLikeSchema: JsonObject = buildJsonObject {
        put("type", "object")
        put(
            "properties",
            buildJsonObject {
                put(
                    "path",
                    buildJsonObject {
                        put("type", "string")
                    }
                )
                put(
                    "limit",
                    buildJsonObject {
                        put("type", "number")
                    }
                )
            }
        )
        put("required", JsonArray(listOf(JsonPrimitive("path"))))
    }

    @Test
    fun `schema validation coerces a numeric path argument and executes the tool`() = runTest {
        val tool = FakeTool(Tool("read", "d", readLikeSchema))
        val events = mutableListOf<AgentEvent>()
        val streamFn = scriptedStream(
            toolCallAssistant(
                ToolCall("c1", "read", buildJsonObject { put("path", 42) })
            ),
            assistant("done")
        )
        runAgentLoop(
            listOf(UserMessage.ofText("q")),
            toolContext(tool),
            AgentLoopConfig(model, streamFn = streamFn)
        ) { events.add(it) }

        val end = events.filterIsInstance<AgentEvent.ToolExecutionEnd>().single()
        assertFalse(end.isError)
        val executedArguments = tool.executedCalls.single().second
        assertEquals(JsonPrimitive("42"), executedArguments["path"])
        // Raw arguments stay untouched on the call.
        val start = events.filterIsInstance<AgentEvent.ToolExecutionStart>().single()
        assertEquals(JsonPrimitive(42), start.arguments["path"])
    }

    @Test
    fun `uncoercible numeric string fails with pi's validation message`() = runTest {
        val tool = FakeTool(Tool("read", "d", readLikeSchema))
        val events = mutableListOf<AgentEvent>()
        val streamFn = scriptedStream(
            toolCallAssistant(
                ToolCall(
                    "c1",
                    "read",
                    buildJsonObject {
                        put("path", "a.txt")
                        put("limit", "abc")
                    }
                )
            ),
            assistant("done")
        )
        val result = runAgentLoop(
            listOf(UserMessage.ofText("q")),
            toolContext(tool),
            AgentLoopConfig(model, streamFn = streamFn)
        ) { events.add(it) }

        val end = events.filterIsInstance<AgentEvent.ToolExecutionEnd>().single()
        assertTrue(end.isError)
        assertEquals(
            "Validation failed for tool \"read\":\n" +
                "  - limit: expected number, got string\n\n" +
                "Received arguments:\n" +
                "{\n" +
                "  \"path\": \"a.txt\",\n" +
                "  \"limit\": \"abc\"\n" +
                "}",
            (end.result.content.single() as TextContent).text
        )
        assertTrue(tool.executedCalls.isEmpty())
        // The failure teaches the model: the tool result spawns a follow-up turn.
        assertEquals(2, typeLabels(events).count { it == "TurnStart" })
        assertEquals(4, result.size)
    }

    @Test
    fun `missing required property fails with pi's multi-line message`() = runTest {
        val tool = FakeTool(Tool("read", "d", readLikeSchema))
        val events = mutableListOf<AgentEvent>()
        val streamFn = scriptedStream(
            toolCallAssistant(
                ToolCall("c1", "read", buildJsonObject { put("limit", 5) })
            ),
            assistant("done")
        )
        runAgentLoop(
            listOf(UserMessage.ofText("q")),
            toolContext(tool),
            AgentLoopConfig(model, streamFn = streamFn)
        ) { events.add(it) }

        val end = events.filterIsInstance<AgentEvent.ToolExecutionEnd>().single()
        assertTrue(end.isError)
        assertEquals(
            "Validation failed for tool \"read\":\n" +
                "  - path: missing\n\n" +
                "Received arguments:\n" +
                "{\n" +
                "  \"limit\": 5\n" +
                "}",
            (end.result.content.single() as TextContent).text
        )
        assertTrue(tool.executedCalls.isEmpty())
    }

    @Test
    fun `unknown tool produces verbatim not-found error and a follow-up turn`() = runTest {
        val tool = FakeTool()
        val events = mutableListOf<AgentEvent>()
        val streamFn = scriptedStream(
            toolCallAssistant(ToolCall("c1", "ghost", JsonObject(emptyMap()))),
            assistant("done")
        )
        val result = runAgentLoop(
            listOf(UserMessage.ofText("q")),
            toolContext(tool),
            AgentLoopConfig(model, streamFn = streamFn)
        ) { events.add(it) }

        val end = events.filterIsInstance<AgentEvent.ToolExecutionEnd>().single()
        assertTrue(end.isError)
        assertEquals("Tool ghost not found", (end.result.content.single() as TextContent).text)
        assertTrue(tool.executedCalls.isEmpty())
        assertEquals(2, typeLabels(events).count { it == "TurnStart" })
        assertEquals(4, result.size)
    }

    @Test
    fun `thrown execution failure becomes an error result and a follow-up turn`() = runTest {
        val tool = FakeTool(executeImpl = { _, _, _ -> throw IllegalStateException("boom") })
        val events = mutableListOf<AgentEvent>()
        val streamFn = scriptedStream(
            toolCallAssistant(ToolCall("c1", "my_tool", JsonObject(emptyMap()))),
            assistant("done")
        )
        val result = runAgentLoop(
            listOf(UserMessage.ofText("q")),
            toolContext(tool),
            AgentLoopConfig(model, streamFn = streamFn)
        ) { events.add(it) }

        assertEquals(1, tool.executedCalls.size)
        val end = events.filterIsInstance<AgentEvent.ToolExecutionEnd>().single()
        assertTrue(end.isError)
        assertEquals("boom", (end.result.content.single() as TextContent).text)
        assertEquals(JsonObject(emptyMap()), end.result.details)
        val trm = result[2] as ToolResultMessage
        assertTrue(trm.isError)
        assertEquals(2, typeLabels(events).count { it == "TurnStart" })
    }

    @Test
    fun `a returned isError result is a failed call and keeps its details`() = runTest {
        val details = buildJsonObject { put("partial", true) }
        val tool = FakeTool(
            executeImpl = { _, _, _ ->
                AgentToolResult(
                    content = listOf(TextContent("bad")),
                    details = details,
                    isError = true
                )
            }
        )
        val events = mutableListOf<AgentEvent>()
        val streamFn = scriptedStream(
            toolCallAssistant(ToolCall("c1", "my_tool", JsonObject(emptyMap()))),
            assistant("done")
        )
        val result = runAgentLoop(
            listOf(UserMessage.ofText("q")),
            toolContext(tool),
            AgentLoopConfig(model, streamFn = streamFn)
        ) { events.add(it) }

        val end = events.filterIsInstance<AgentEvent.ToolExecutionEnd>().single()
        assertTrue(end.isError)
        assertEquals(details, end.result.details)
        val trm = result.filterIsInstance<ToolResultMessage>().single()
        assertTrue(trm.isError)
        assertEquals(details, trm.details)
    }

    @Test
    fun `records how long execute took on the tool result excluding surrounding loop work`() =
        runTest {
            // pi #10549: the measured span covers execute() only, so a ~30 ms
            // tool stays far below the surrounding loop's own timing.
            val tool = FakeTool(
                executeImpl = { _, _, _ ->
                    Thread.sleep(30)
                    AgentToolResult(listOf(TextContent("ok")))
                }
            )
            val events = mutableListOf<AgentEvent>()
            val streamFn = scriptedStream(
                toolCallAssistant(
                    ToolCall("ran", "my_tool", JsonObject(emptyMap())),
                    // No beforeToolCall hook in this port: a missing tool is the
                    // equivalent never-executed call (pi's blocked case).
                    ToolCall("blocked", "missing_tool", JsonObject(emptyMap()))
                ),
                assistant("done")
            )
            val result = runAgentLoop(
                listOf(UserMessage.ofText("q")),
                toolContext(tool),
                AgentLoopConfig(model, streamFn = streamFn)
            ) { events.add(it) }

            val ends = events.filterIsInstance<AgentEvent.ToolExecutionEnd>()
            val results = result.filterIsInstance<ToolResultMessage>()
            val ran = ends.single { it.toolCallId == "ran" }
            val blocked = ends.single { it.toolCallId == "blocked" }
            assertEquals(ran.durationMs, results.single { it.toolCallId == "ran" }.durationMs)
            assertTrue("duration set", ran.durationMs != null)
            assertTrue("duration lower bound", ran.durationMs!! >= 25)
            assertTrue("duration upper bound", ran.durationMs!! < 100)
            assertTrue(blocked.isError)
            assertNull(blocked.durationMs)
            assertNull(results.single { it.toolCallId == "blocked" }.durationMs)
        }

    @Test
    fun `tool result fields survive message construction`() = runTest {
        val usage = Usage(input = 3, output = 5)
        val details = buildJsonObject { put("kind", "diff") }
        val content = listOf(
            TextContent("summary"),
            ImageContent(data = "aGk=", mimeType = "image/png")
        )
        val tool = FakeTool(
            executeImpl = { _, _, _ ->
                AgentToolResult(
                    content = content,
                    details = details,
                    usage = usage
                )
            }
        )
        val streamFn = scriptedStream(
            toolCallAssistant(ToolCall("c1", "my_tool", JsonObject(emptyMap()))),
            assistant("done")
        )

        val events = mutableListOf<AgentEvent>()
        val result = runAgentLoop(
            listOf(UserMessage.ofText("q")),
            toolContext(tool),
            AgentLoopConfig(model, streamFn = streamFn)
        ) { events.add(it) }

        val trm = result.filterIsInstance<ToolResultMessage>().single()
        assertEquals("c1", trm.toolCallId)
        assertEquals("my_tool", trm.toolName)
        assertEquals(content, trm.content)
        assertEquals(details, trm.details)
        assertEquals(usage, trm.usage)
        assertFalse(trm.isError)
        assertTrue("timestamp set", trm.timestamp > 0)
    }

    @Test
    fun `parallel batch starts in source order, ends in completion order, results in source order`() =
        runTest {
            val gate1 = CompletableDeferred<Unit>()
            val gate2 = CompletableDeferred<Unit>()
            val started1 = CompletableDeferred<Unit>()
            val started2 = CompletableDeferred<Unit>()
            val tool1 = FakeTool(
                Tool("t1", "d", buildJsonObject {}),
                executeImpl = { _, _, _ ->
                    started1.complete(Unit)
                    gate1.await()
                    AgentToolResult(listOf(TextContent("r1")))
                }
            )
            val tool2 = FakeTool(
                Tool("t2", "d", buildJsonObject {}),
                executeImpl = { _, _, _ ->
                    started2.complete(Unit)
                    gate2.await()
                    AgentToolResult(listOf(TextContent("r2")))
                }
            )
            val streamFn = scriptedStream(
                toolCallAssistant(
                    ToolCall("c1", "t1", JsonObject(emptyMap())),
                    ToolCall("c2", "t2", JsonObject(emptyMap()))
                ),
                assistant("done")
            )

            val events = mutableListOf<AgentEvent>()
            val mutex = Mutex()
            val job = backgroundScope.launch {
                runAgentLoop(
                    listOf(UserMessage.ofText("q")),
                    toolContext(tool1, tool2),
                    AgentLoopConfig(
                        model,
                        streamFn = streamFn,
                        toolExecution = ToolExecutionMode.PARALLEL
                    )
                ) { event -> mutex.withLock { events.add(event) } }
            }
            started1.await()
            started2.await()
            // Release the second first: its end event must precede the first's.
            gate2.complete(Unit)
            testScheduler.runCurrent()
            gate1.complete(Unit)
            job.join()

            assertEquals(
                listOf("c1", "c2"),
                events.filterIsInstance<AgentEvent.ToolExecutionStart>().map {
                    it.toolCallId
                }
            )
            assertEquals(
                listOf("c2", "c1"),
                events.filterIsInstance<AgentEvent.ToolExecutionEnd>().map {
                    it.toolCallId
                }
            )
            val trms = events.mapNotNull {
                (it as? AgentEvent.MessageStart)?.message
            }.filterIsInstance<ToolResultMessage>()
            assertEquals(listOf("c1", "c2"), trms.map { it.toolCallId })
            assertEquals(
                listOf("c1", "c2"),
                events.filterIsInstance<AgentEvent.TurnEnd>().first().toolResults.map {
                    it.toolCallId
                }
            )
            val resultMessages = (events.last() as AgentEvent.AgentEnd).messages
            assertEquals(
                listOf("c1", "c2"),
                resultMessages.filterIsInstance<ToolResultMessage>().map {
                    it.toolCallId
                }
            )
        }

    @Test
    fun `immediate validation failure does not prevent other prepared calls executing`() = runTest {
        val ok = FakeTool(Tool("t2", "d", buildJsonObject {}))
        val streamFn = scriptedStream(
            toolCallAssistant(
                ToolCall("c1", "ghost", JsonObject(emptyMap())),
                ToolCall("c2", "t2", JsonObject(emptyMap()))
            ),
            assistant("done")
        )

        val events = mutableListOf<AgentEvent>()
        val result = runAgentLoop(
            listOf(UserMessage.ofText("q")),
            toolContext(ok),
            AgentLoopConfig(model, streamFn = streamFn)
        ) { events.add(it) }

        val ends = events.filterIsInstance<AgentEvent.ToolExecutionEnd>()
        assertEquals(listOf("c1", "c2"), ends.map { it.toolCallId })
        assertEquals("Tool ghost not found", (ends[0].result.content.single() as TextContent).text)
        assertTrue(ends[0].isError)
        assertFalse(ends[1].isError)
        assertEquals(listOf("c2" to JsonObject(emptyMap())), ok.executedCalls)
        assertEquals(
            listOf("c1", "c2"),
            result.filterIsInstance<ToolResultMessage>().map {
                it.toolCallId
            }
        )
    }

    @Test
    fun `per-tool sequential execution mode serializes the whole batch`() = runTest {
        val t1Finished = CompletableDeferred<Unit>()
        val tool1 = FakeTool(
            Tool("t1", "d", buildJsonObject {}),
            executionMode = ToolExecutionMode.SEQUENTIAL,
            executeImpl = { _, _, _ ->
                AgentToolResult(listOf(TextContent("r1"))).also { t1Finished.complete(Unit) }
            }
        )
        val tool2 = FakeTool(
            Tool("t2", "d", buildJsonObject {}),
            executeImpl = { _, _, _ ->
                assertTrue("t2 must not start before t1 finished", t1Finished.isCompleted)
                AgentToolResult(listOf(TextContent("r2")))
            }
        )
        val streamFn = scriptedStream(
            toolCallAssistant(
                ToolCall("c1", "t1", JsonObject(emptyMap())),
                ToolCall("c2", "t2", JsonObject(emptyMap()))
            ),
            assistant("done")
        )

        val events = mutableListOf<AgentEvent>()
        runAgentLoop(
            listOf(UserMessage.ofText("q")),
            toolContext(tool1, tool2),
            AgentLoopConfig(model, streamFn = streamFn, toolExecution = ToolExecutionMode.PARALLEL)
        ) { events.add(it) }

        val interesting = events.dropWhile { it !is AgentEvent.ToolExecutionStart }
            .takeWhile { it !is AgentEvent.TurnEnd }
            .map { ev ->
                val id = when (ev) {
                    is AgentEvent.ToolExecutionStart -> ev.toolCallId
                    is AgentEvent.ToolExecutionEnd -> ev.toolCallId
                    is AgentEvent.MessageStart -> (ev.message as? ToolResultMessage)?.toolCallId
                    is AgentEvent.MessageEnd -> (ev.message as? ToolResultMessage)?.toolCallId
                    else -> null
                }
                ev::class.simpleName to id
            }
        assertEquals(
            listOf(
                "ToolExecutionStart" to "c1",
                "ToolExecutionEnd" to "c1",
                "MessageStart" to "c1",
                "MessageEnd" to "c1",
                "ToolExecutionStart" to "c2",
                "ToolExecutionEnd" to "c2",
                "MessageStart" to "c2",
                "MessageEnd" to "c2"
            ),
            interesting
        )
    }

    @Test
    fun `updates are emitted in callback order before the end event`() = runTest {
        val tool = FakeTool(
            executeImpl = { _, _, onUpdate ->
                onUpdate(AgentToolResult(listOf(TextContent("u1"))))
                onUpdate(AgentToolResult(listOf(TextContent("u2"))))
                AgentToolResult(listOf(TextContent("done")))
            }
        )
        val streamFn = scriptedStream(
            toolCallAssistant(ToolCall("c1", "my_tool", JsonObject(emptyMap()))),
            assistant("done")
        )

        val events = mutableListOf<AgentEvent>()
        runAgentLoop(
            listOf(UserMessage.ofText("q")),
            toolContext(tool),
            AgentLoopConfig(model, streamFn = streamFn)
        ) { events.add(it) }

        val updates = events.filterIsInstance<AgentEvent.ToolExecutionUpdate>()
        assertEquals(
            listOf("u1", "u2"),
            updates.map {
                (it.partialResult.content.single() as TextContent).text
            }
        )
        val updateIdx = events.indexOf(updates[0])
        val endIdx = events.indexOfFirst { it is AgentEvent.ToolExecutionEnd }
        val startIdx = events.indexOfFirst { it is AgentEvent.ToolExecutionStart }
        assertTrue("updates after start and before end", startIdx < updateIdx && updateIdx < endIdx)
    }

    @Test
    fun `accepted updates drain before the end event on the error path`() = runTest {
        val tool = FakeTool(
            executeImpl = { _, _, onUpdate ->
                onUpdate(AgentToolResult(listOf(TextContent("partial"))))
                throw IllegalStateException("boom")
            }
        )
        val streamFn = scriptedStream(
            toolCallAssistant(ToolCall("c1", "my_tool", JsonObject(emptyMap()))),
            assistant("done")
        )

        val events = mutableListOf<AgentEvent>()
        runAgentLoop(
            listOf(UserMessage.ofText("q")),
            toolContext(tool),
            AgentLoopConfig(model, streamFn = streamFn)
        ) { events.add(it) }

        val updateIdx = events.indexOfFirst { it is AgentEvent.ToolExecutionUpdate }
        val endIdx = events.indexOfFirst { it is AgentEvent.ToolExecutionEnd }
        assertTrue(updateIdx in 0 until endIdx)
        val end = events[endIdx] as AgentEvent.ToolExecutionEnd
        assertTrue(end.isError)
        assertEquals("boom", (end.result.content.single() as TextContent).text)
    }

    @Test
    fun `updates after tool settlement are ignored`() = runTest {
        lateinit var captured: AgentToolUpdateCallback
        val tool = FakeTool(
            executeImpl = { _, _, onUpdate ->
                captured = onUpdate
                onUpdate(AgentToolResult(listOf(TextContent("accepted"))))
                AgentToolResult(listOf(TextContent("done")))
            }
        )
        val streamFn = scriptedStream(
            toolCallAssistant(ToolCall("c1", "my_tool", JsonObject(emptyMap()))),
            assistant("done")
        )

        val events = mutableListOf<AgentEvent>()
        runAgentLoop(
            listOf(UserMessage.ofText("q")),
            toolContext(tool),
            AgentLoopConfig(model, streamFn = streamFn)
        ) { events.add(it) }

        val before = events.size
        assertEquals(1, events.count { it is AgentEvent.ToolExecutionUpdate })

        // The callback outlives the invocation; late calls must be dropped.
        captured(AgentToolResult(listOf(TextContent("late"))))
        assertEquals(before, events.size)
    }

    @Test
    fun `prepares the initial request after pending messages and can replace request state`() =
        runTest {
            val replacementModel = model.copy(id = "replacement")
            val canonical = UserMessage.ofText("canonical projection")
            val prompt = UserMessage.ofText("prompt")
            val steering = UserMessage.ofText("steering")
            val queued = ArrayDeque(listOf(steering))
            val completed = mutableListOf<Message>()
            var preparations = 0
            val result = runAgentLoop(
                listOf(prompt),
                AgentContext(),
                AgentLoopConfig(
                    model,
                    streamFn = StreamFn { requestedModel, context, options ->
                        assertSame(replacementModel, requestedModel)
                        assertEquals(listOf(canonical), context.messages)
                        assertEquals(ThinkingLevel.HIGH, options.reasoning)
                        flowOf(AssistantMessageEvent.Done(StopReason.STOP, assistant()))
                    },
                    getSteeringMessages = { listOfNotNull(queued.removeFirstOrNull()) },
                    prepareRequest = { request ->
                        preparations++
                        assertEquals(listOf(prompt, steering), completed)
                        assertEquals(completed, request.context.messages)
                        assertEquals(model, request.model)
                        assertEquals(ModelThinkingLevel.OFF, request.thinkingLevel)
                        AgentRequestUpdate(
                            context = request.context.copy(messages = listOf(canonical)),
                            model = replacementModel,
                            thinkingLevel = ModelThinkingLevel.HIGH
                        )
                    }
                )
            ) { event ->
                if (event is AgentEvent.MessageEnd) completed.add(event.message)
            }

            assertEquals(1, preparations)
            assertEquals(completed, result)
            assertEquals(listOf(prompt, steering), result.dropLast(1))
            assertEquals(ModelThinkingLevel.HIGH, (result.last() as AssistantMessage).thinkingLevel)
        }

    @Test
    fun `does not poll steering after prepareRequest`() = runTest {
        val queued = ArrayDeque<Message>()
        val lateSteering = UserMessage.ofText("late steering")
        val canonical = UserMessage.ofText("canonical projection")
        val contexts = mutableListOf<TranscriptContext>()
        var preparations = 0
        var steeringPolls = 0
        runAgentLoop(
            listOf(UserMessage.ofText("run")),
            AgentContext(),
            AgentLoopConfig(
                model,
                options = SimpleStreamOptions(reasoning = ThinkingLevel.HIGH),
                streamFn = StreamFn { _, context, options ->
                    contexts.add(context)
                    assertNull(options.reasoning)
                    flowOf(AssistantMessageEvent.Done(StopReason.STOP, assistant()))
                },
                getSteeringMessages = {
                    steeringPolls++
                    listOfNotNull(queued.removeFirstOrNull())
                },
                prepareRequest = { request ->
                    if (++preparations == 1) {
                        queued.add(lateSteering)
                        AgentRequestUpdate(
                            context = request.context.copy(messages = listOf(canonical)),
                            thinkingLevel = ModelThinkingLevel.OFF
                        )
                    } else {
                        assertEquals(lateSteering, request.context.messages.last())
                        assertEquals(ModelThinkingLevel.OFF, request.thinkingLevel)
                        null
                    }
                }
            )
        ) { }

        assertEquals(listOf(false, true), contexts.map { lateSteering in it.messages })
        assertTrue(contexts.all { it.messages.first() == canonical })
        assertEquals(2, preparations)
        assertEquals(3, steeringPolls) // Startup and the two post-turn checks.
    }

    @Test
    fun `should use prepareNextTurn snapshot before continuing`() = runTest {
        val tool = FakeTool(
            executeImpl = { _, arguments, _ ->
                AgentToolResult(
                    listOf(TextContent("echoed: ${(arguments["value"] as JsonPrimitive).content}"))
                )
            }
        )
        var llmCalls = 0
        var secondTurnSystemPrompt = ""
        var prepareCalls = 0
        var prepared = false
        val streamFn = StreamFn { _, ctx, _ ->
            llmCalls++
            if (llmCalls == 2) {
                secondTurnSystemPrompt = getCurrentSystemPrompt(ctx.messages)
            }
            val message =
                if (llmCalls == 1) {
                    toolCallAssistant(
                        ToolCall("tool-1", "my_tool", buildJsonObject { put("value", "hello") })
                    )
                } else {
                    assistant("done")
                }
            flowOf(AssistantMessageEvent.Done(message.stopReason, message))
        }
        val config = AgentLoopConfig(
            model,
            streamFn = streamFn,
            prepareNextTurn = { turn ->
                prepareCalls++
                if (prepared) return@AgentLoopConfig null
                prepared = true
                AgentLoopTurnUpdate(
                    messages = listOf(
                        SystemMessage(
                            content = listOf(TextContent("second prompt")),
                            timestamp = 1L
                        )
                    )
                )
            }
        )

        runAgentLoop(
            listOf(UserMessage.ofText("echo something")),
            AgentContext(
                messages = listOf(SystemMessage(content = listOf(TextContent("first prompt")))),
                tools = listOf(tool)
            ),
            config
        ) { }

        assertEquals(2, llmCalls)
        assertEquals(1, prepareCalls)
        assertEquals("first prompt\n\nsecond prompt", secondTurnSystemPrompt)
    }

    @Test
    fun `thinking level OFF from prepareNextTurn clears reasoning for the next turn`() = runTest {
        val capturedOptions = mutableListOf<SimpleStreamOptions>()
        var call = 0
        val streamFn = StreamFn { _, _, options ->
            capturedOptions.add(options)
            call++
            val message =
                if (call == 1) {
                    toolCallAssistant(ToolCall("c1", "my_tool", JsonObject(emptyMap())))
                } else {
                    assistant("done")
                }
            flowOf(AssistantMessageEvent.Done(message.stopReason, message))
        }

        runAgentLoop(
            listOf(UserMessage.ofText("q")),
            toolContext(FakeTool()),
            AgentLoopConfig(
                model,
                options = SimpleStreamOptions(reasoning = ThinkingLevel.HIGH),
                streamFn = streamFn,
                prepareNextTurn = { AgentLoopTurnUpdate(thinkingLevel = ModelThinkingLevel.OFF) }
            )
        ) { }

        assertEquals(
            listOf<ThinkingLevel?>(ThinkingLevel.HIGH, null),
            capturedOptions.map { it.reasoning }
        )
    }

    @Test
    fun `aborted tool turn delivers steering queued during preparation before rethrowing cancellation`() =
        runTest {
            val toolStarted = CompletableDeferred<Unit>()
            val tool = FakeTool(
                executeImpl = { _, _, _ ->
                    toolStarted.complete(Unit)
                    awaitCancellation()
                }
            )
            val prompt = UserMessage.ofText("q")
            val steering = UserMessage.ofText("steer during preparation")
            val queued = ArrayDeque<Message>()
            val prepared = SystemMessage(content = listOf(TextContent("prepare next turn")))
            val nextModel = model.copy(id = "next-model")
            val response = toolCallAssistant(ToolCall("c1", "my_tool", JsonObject(emptyMap())))
            val contexts = mutableListOf<TranscriptContext>()
            val events = mutableListOf<AgentEvent>()
            val polls = mutableListOf<AgentEvent>()
            var requestPreparations = 0
            var prepareCalls = 0
            val config = AgentLoopConfig(
                model,
                streamFn = scriptedStream(response, contexts = contexts),
                prepareRequest = {
                    requestPreparations++
                    null
                },
                prepareNextTurn = { turn ->
                    prepareCalls++
                    assertEquals(2, polls.size)
                    assertEquals(turn.toolResults.single(), turn.newMessages.last())
                    queued.addLast(steering)
                    AgentLoopTurnUpdate(messages = listOf(prepared), model = nextModel)
                },
                getSteeringMessages = {
                    polls.add(events.last())
                    listOfNotNull(queued.removeFirstOrNull())
                },
                getFollowUpMessages = { error("an aborted assistant must not poll follow-ups") }
            )

            var rethrown: CancellationException? = null
            val terminal = CompletableDeferred<Unit>()
            val releaseTerminal = CompletableDeferred<Unit>()
            val job = launch {
                try {
                    runAgentLoop(listOf(prompt), toolContext(tool), config) { event ->
                        events.add(event)
                        if (event is AgentEvent.AgentEnd) {
                            terminal.complete(Unit)
                            releaseTerminal.await()
                        }
                    }
                } catch (e: CancellationException) {
                    rethrown = e
                }
            }
            toolStarted.await()
            job.cancel(CancellationException("stop during tool"))
            terminal.await()
            assertNull(rethrown)
            releaseTerminal.complete(Unit)
            job.join()

            assertEquals("stop during tool", rethrown?.message)
            assertTrue(queued.isEmpty())
            assertEquals(1, contexts.size)
            assertEquals(1, prepareCalls)
            assertEquals(1, requestPreparations) // No provider request in the synthetic abort turn.
            assertEquals(
                listOf(
                    "AgentStart", "TurnStart",
                    "MessageStart", "MessageEnd", // prompt
                    "MessageStart", "MessageEnd", // tool-call assistant
                    "ToolExecutionStart", "ToolExecutionEnd",
                    "MessageStart", "MessageEnd", // aborted tool result
                    "TurnEnd", "TurnStart",
                    "MessageStart", "MessageEnd", // prepared system message
                    "MessageStart", "MessageEnd", // steering
                    "MessageStart", "MessageEnd", // aborted assistant
                    "TurnEnd", "AgentEnd"
                ),
                typeLabels(events)
            )
            assertEquals(listOf(events[3], events[10], events[10]), polls)

            val abortedEnd = events.filterIsInstance<AgentEvent.ToolExecutionEnd>().single()
            assertTrue(abortedEnd.isError)
            assertEquals(
                "Operation aborted",
                (abortedEnd.result.content.single() as TextContent).text
            )

            val agentEnd = events.last() as AgentEvent.AgentEnd
            val aborted = agentEnd.messages.last() as AssistantMessage
            assertEquals(StopReason.ABORTED, aborted.stopReason)
            assertEquals("Request was aborted", aborted.errorMessage)
            assertTrue(aborted.content.isEmpty())
            assertEquals(nextModel.api, aborted.api)
            assertEquals(nextModel.provider, aborted.provider)
            assertEquals(nextModel.id, aborted.model)
            assertEquals(AgentEvent.TurnEnd(aborted), events[events.lastIndex - 1])
            assertEquals(
                listOf(prepared, steering, aborted),
                events.filterIsInstance<AgentEvent.MessageStart>().takeLast(3).map { it.message }
            )
            assertEquals(
                agentEnd.messages,
                events.filterIsInstance<AgentEvent.MessageEnd>().map { it.message }
            )
            assertNull(agentEnd.willRetry)
        }

    @Test
    fun `aborted sequential and parallel batches answer every call in source order`() = runTest {
        for (mode in ToolExecutionMode.entries) {
            val paused = CompletableDeferred<Unit>()
            val releaseStart = CompletableDeferred<Unit>()
            val prepared = mutableListOf<String>()
            val tool = FakeTool(
                executionMode = mode,
                prepare = { args ->
                    prepared.add((args["id"] as JsonPrimitive).content)
                    args
                },
                executeImpl = { id, _, _ ->
                    if (id == "c2") {
                        paused.complete(Unit)
                        awaitCancellation()
                    }
                    AgentToolResult(listOf(TextContent("ok")), terminate = true)
                }
            )
            val ids = listOf("c1", "c2", "c3")
            val calls = ids.map { id ->
                ToolCall(id, tool.definition.name, buildJsonObject { put("id", id) })
            }
            val prompt = UserMessage.ofText("q")
            val steering = UserMessage.ofText("steer once")
            val remaining = UserMessage.ofText("stay queued")
            val queued = ArrayDeque<Message>()
            val response = toolCallAssistant(*calls.toTypedArray())
            val contexts = mutableListOf<TranscriptContext>()
            val events = mutableListOf<AgentEvent>()
            val polls = mutableListOf<AgentEvent>()
            val config = AgentLoopConfig(
                model,
                streamFn = scriptedStream(response, contexts = contexts),
                prepareNextTurn = {
                    assertEquals(listOf(remaining), queued.toList())
                    null
                },
                getSteeringMessages = {
                    polls.add(events.last())
                    listOfNotNull(queued.removeFirstOrNull())
                },
                getFollowUpMessages = { error("tool continuation precedes follow-ups") }
            )
            var rethrown = false
            val job = launch {
                try {
                    runAgentLoop(listOf(prompt), toolContext(tool), config) { event ->
                        events.add(event)
                        if (mode == ToolExecutionMode.PARALLEL &&
                            event is AgentEvent.ToolExecutionStart && event.toolCallId == "c2"
                        ) {
                            paused.complete(Unit)
                            releaseStart.await()
                        }
                    }
                } catch (e: CancellationException) {
                    rethrown = true
                }
            }
            paused.await()
            queued.addAll(listOf(steering, remaining))
            job.cancel()
            releaseStart.complete(Unit)
            job.join()

            assertTrue(rethrown)
            assertEquals(1, contexts.size)
            assertEquals(listOf(remaining), queued.toList())
            val starts = events.filterIsInstance<AgentEvent.ToolExecutionStart>().map {
                it.toolCallId
            }
            assertEquals(ids, starts)
            val ends = events.filterIsInstance<AgentEvent.ToolExecutionEnd>().map { it.toolCallId }
            val agentEnd = events.last() as AgentEvent.AgentEnd
            val results = agentEnd.messages.filterIsInstance<ToolResultMessage>()
            assertEquals(ids, results.map { it.toolCallId })
            val messageEnds = events.filterIsInstance<AgentEvent.MessageEnd>().map { it.message }
            assertEquals(results, messageEnds.filterIsInstance<ToolResultMessage>())
            val turns = events.filterIsInstance<AgentEvent.TurnEnd>()
            assertEquals(results, turns.first().toolResults)
            val aborted = turns.last().message
            assertEquals(StopReason.ABORTED, aborted.stopReason)
            assertEquals(listOf(events[3], turns.first()), polls)
            assertEquals(
                listOf(prompt, response) + results + listOf(steering, aborted),
                agentEnd.messages
            )
            assertEquals(agentEnd.messages, messageEnds)
            val messageEvents = listOf("MessageStart", "MessageEnd")
            val batchEvents = if (mode == ToolExecutionMode.SEQUENTIAL) {
                List(3) {
                    listOf("ToolExecutionStart", "ToolExecutionEnd") + messageEvents
                }.flatten()
            } else {
                listOf(
                    "ToolExecutionStart",
                    "ToolExecutionStart",
                    "ToolExecutionEnd",
                    "ToolExecutionStart",
                    "ToolExecutionEnd",
                    "ToolExecutionEnd"
                ) + List(3) { messageEvents }.flatten()
            }
            assertEquals(
                listOf("AgentStart", "TurnStart") + messageEvents + messageEvents + batchEvents +
                    listOf("TurnEnd", "TurnStart") + messageEvents + messageEvents +
                    listOf("TurnEnd", "AgentEnd"),
                typeLabels(events)
            )
            val texts = results.map { (it.content.single() as TextContent).text }
            if (mode == ToolExecutionMode.SEQUENTIAL) {
                assertEquals(ids, ends)
                assertEquals(listOf("c1", "c2"), prepared)
                assertEquals(listOf("c1", "c2"), tool.executedCalls.map { it.first })
                assertEquals(listOf("ok", "Operation aborted", "Operation aborted"), texts)
                assertFalse(results.first().isError)
            } else {
                assertEquals(listOf("c2", "c3", "c1"), ends)
                assertEquals(listOf("c1"), prepared)
                assertTrue(tool.executedCalls.isEmpty())
                assertEquals(List(3) { "Operation aborted" }, texts)
                assertTrue(results.first().isError)
            }
            assertTrue(results.drop(1).all { it.isError })
        }
    }

    @Test
    fun `abort after a terminating batch selects a follow-up when steering is empty`() = runTest {
        val tool = FakeTool(
            executeImpl = { _, _, _ ->
                AgentToolResult(listOf(TextContent("ok")), terminate = true)
            }
        )
        val prompt = UserMessage.ofText("q")
        val followUp = UserMessage.ofText("follow up after terminating batch")
        val response = toolCallAssistant(ToolCall("c1", "my_tool", JsonObject(emptyMap())))
        val queuePolls = mutableListOf<String>()
        val events = mutableListOf<AgentEvent>()
        val config = AgentLoopConfig(
            model,
            streamFn = scriptedStream(response),
            getSteeringMessages = {
                queuePolls.add("steering")
                emptyList()
            },
            getFollowUpMessages = {
                queuePolls.add("follow-up")
                listOf(followUp)
            }
        )
        var rethrown = false
        launch {
            val loopJob = coroutineContext.job
            try {
                runAgentLoop(listOf(prompt), toolContext(tool), config) { event ->
                    events.add(event)
                    if (event is AgentEvent.MessageEnd && event.message is ToolResultMessage) {
                        loopJob.cancel()
                    }
                }
            } catch (_: CancellationException) {
                rethrown = true
            }
        }.join()

        assertTrue(rethrown)
        assertEquals(listOf("steering", "steering", "follow-up"), queuePolls)
        val (toolTurn, finalTurn) = events.filterIsInstance<AgentEvent.TurnEnd>()
        assertFalse(toolTurn.toolResults.single().isError)
        assertEquals(StopReason.ABORTED, finalTurn.message.stopReason)
        assertEquals(
            listOf(prompt, response) + toolTurn.toolResults + listOf(followUp, finalTurn.message),
            (events.last() as AgentEvent.AgentEnd).messages
        )
    }

    @Test
    fun `unterminated streams fail without committing an assistant`() = runTest {
        for (providerEvents in listOf(
            emptyList(),
            listOf(
                AssistantMessageEvent.Start(assistant("", stopReason = StopReason.PENDING)),
                AssistantMessageEvent.TextDelta(0, "partial ")
            )
        )) {
            val events = mutableListOf<AgentEvent>()
            val prompt = UserMessage.ofText("q")
            val failure = assertFailsWith<IllegalStateException> {
                runAgentLoop(
                    listOf(prompt),
                    AgentContext(messages = emptyList()),
                    AgentLoopConfig(
                        model,
                        streamFn = StreamFn { _, _, _ ->
                            flowOf(*providerEvents.toTypedArray())
                        }
                    )
                ) { events.add(it) }
            }

            assertEquals("Assistant stream ended without a terminal event", failure.message)
            assertEquals(
                listOf(AgentEvent.MessageEnd(prompt)),
                events.filterIsInstance<AgentEvent.MessageEnd>()
            )
            assertTrue(events.none { it is AgentEvent.TurnEnd || it is AgentEvent.AgentEnd })
        }
    }

    @Test
    fun `cancellation salvages only unfinished tool arguments`() = runTest {
        val tool = FakeTool()
        val first = ToolCall("c1", tool.definition.name, buildJsonObject {})
        val second = ToolCall("c2", tool.definition.name, buildJsonObject {})
        val finished = first.copy(arguments = buildJsonObject { put("a", "replacement") })
        val scaffold = toolCallAssistant(first, second, stopReason = StopReason.PENDING)
        val boundary = scaffold.copy(content = listOf(finished, second))
        val cancelled = CancellationException("provider cancelled")
        val streamFn = StreamFn { _, _, _ ->
            flow {
                emit(AssistantMessageEvent.Start(scaffold))
                emit(AssistantMessageEvent.ToolCallDelta(0, "{\"a\":\"stale\"}"))
                emit(AssistantMessageEvent.ToolCallDelta(1, "{\"b\":\""))
                emit(AssistantMessageEvent.ToolCallEnd(0, finished, boundary))
                emit(AssistantMessageEvent.ToolCallDelta(1, "unfinished"))
                throw cancelled
            }
        }
        val prompt = UserMessage.ofText("q")
        val events = mutableListOf<AgentEvent>()
        val failure = assertFailsWith<CancellationException> {
            runAgentLoop(
                listOf(prompt),
                toolContext(tool),
                AgentLoopConfig(model, streamFn = streamFn)
            ) {
                events.add(it)
            }
        }

        assertSame(cancelled, failure)
        val aborted = events.filterIsInstance<AgentEvent.TurnEnd>().single().message
        assertEquals(StopReason.ABORTED, aborted.stopReason)
        assertEquals(
            listOf(
                finished,
                second.copy(
                    arguments = buildJsonObject {
                        put("b", "unfinished")
                    }
                )
            ),
            aborted.content
        )
        assertEquals(AgentEvent.MessageEnd(aborted), events[events.lastIndex - 2])
        assertEquals(AgentEvent.AgentEnd(listOf(prompt, aborted)), events.last())
        assertTrue(tool.executedCalls.isEmpty())
    }

    @Test
    fun `assistant prompt is declared and emitted like any other message`() = runTest {
        val final = assistant("done")
        val streamFn = scriptedStream(final)
        val prompt = assistant("previous answer")

        val events = mutableListOf<AgentEvent>()
        val result = runAgentLoop(
            listOf(prompt),
            AgentContext(messages = emptyList()),
            AgentLoopConfig(model, streamFn = streamFn)
        ) { events.add(it) }

        assertEquals(listOf<Message>(prompt, final), result)
        assertEquals(prompt, (events[2] as AgentEvent.MessageStart).message)
        assertEquals(prompt, (events[3] as AgentEvent.MessageEnd).message)
        assertEquals(
            listOf(
                "AgentStart",
                "TurnStart",
                "MessageStart",
                "MessageEnd",
                "MessageStart",
                "MessageEnd",
                "TurnEnd",
                "AgentEnd"
            ),
            typeLabels(events)
        )
    }
}
