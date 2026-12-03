package works.resolve.pathfinder.agent

import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertFailsWith
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import works.resolve.pathfinder.ai.AssistantMessage
import works.resolve.pathfinder.ai.AssistantMessageEvent
import works.resolve.pathfinder.ai.Message
import works.resolve.pathfinder.ai.Model
import works.resolve.pathfinder.ai.ModelThinkingLevel
import works.resolve.pathfinder.ai.SimpleStreamOptions
import works.resolve.pathfinder.ai.StopReason
import works.resolve.pathfinder.ai.SystemMessage
import works.resolve.pathfinder.ai.TextContent
import works.resolve.pathfinder.ai.Tool
import works.resolve.pathfinder.ai.ToolCall
import works.resolve.pathfinder.ai.ToolResultMessage
import works.resolve.pathfinder.ai.Transport
import works.resolve.pathfinder.ai.UserMessage
import works.resolve.pathfinder.ai.utils.ClientAttribution
import works.resolve.pathfinder.ai.utils.ClientAttributionSetting
import works.resolve.pathfinder.ai.utils.ClientIdentity
import works.resolve.pathfinder.ai.utils.PATHFINDER_ATTRIBUTION
import works.resolve.pathfinder.ai.utils.UserAgentMode

class AgentTest {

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
        timestamp = 42L,
        thinkingLevel = ModelThinkingLevel.OFF
    )

    private fun okStream(): Flow<AssistantMessageEvent> = flowOf(
        AssistantMessageEvent.Start(assistant(text = "")),
        AssistantMessageEvent.TextDelta(0, "he"),
        AssistantMessageEvent.Done(StopReason.STOP, assistant(text = "hello"))
    )

    /** Stream that starts but never terminates; only cancellation ends it. */
    private fun hangingStream(): Flow<AssistantMessageEvent> = flow {
        emit(AssistantMessageEvent.Start(assistant(text = "")))
        awaitCancellation()
    }

    private fun agent(
        streamOptions: SimpleStreamOptions = SimpleStreamOptions(),
        tools: List<AgentTool> = emptyList(),
        streamFn: StreamFn
    ) = Agent(
        model = model,
        systemPrompt = "be brief",
        streamOptions = streamOptions,
        tools = tools,
        streamFn = streamFn
    )

    @Test
    fun `fresh agent exposes default state`() {
        val agent = Agent(model, streamFn = StreamFn { _, _, _ -> okStream() })

        val state = agent.state.value
        assertEquals("", state.systemPrompt)
        assertEquals(model, state.model)
        assertEquals(ModelThinkingLevel.OFF, state.thinkingLevel)
        assertTrue(state.tools.isEmpty())
        assertTrue(state.messages.isEmpty())
        assertFalse(state.isStreaming)
        assertNull(state.streamingMessage)
        assertTrue(state.pendingToolCalls.isEmpty())
        assertNull(state.errorMessage)
    }

    @Test
    fun `constructor system prompt seeds the leading system message`() {
        val agent =
            Agent(model, "You are a helpful assistant.", SimpleStreamOptions()) { _, _, _ ->
                okStream()
            }

        assertEquals("You are a helpful assistant.", agent.state.value.systemPrompt)
        assertEquals(model, agent.state.value.model)
        assertEquals(ModelThinkingLevel.OFF, agent.state.value.thinkingLevel)
        val leading = agent.state.value.messages.single() as SystemMessage
        assertEquals(
            "You are a helpful assistant.",
            (leading.content.single() as TextContent).text
        )

        agent.setThinkingLevel(ModelThinkingLevel.LOW)
        assertEquals(ModelThinkingLevel.LOW, agent.state.value.thinkingLevel)
    }

    @Test
    fun `successful prompt reduces state and emits events in order`() = runTest {
        val contexts = CopyOnWriteArrayList<List<Message>>()
        val streamFn = StreamFn { _, context, _ ->
            contexts.add(context.messages)
            okStream()
        }
        val agent = agent(streamFn = streamFn)

        val events = mutableListOf<AgentEvent>()
        val collector = launch { agent.events.toList(events) }
        yield() // let the collector subscribe before the run starts

        agent.prompt(listOf(UserMessage.ofText("hi")))
        collector.cancelAndJoin()

        val types = events.map { it::class.simpleName }
        assertEquals(
            listOf(
                "AgentStart", "TurnStart",
                "MessageStart", "MessageEnd", // user
                "MessageStart", "MessageUpdate", "MessageEnd", // assistant
                "TurnEnd", "AgentEnd"
            ),
            types
        )

        val final = agent.state.value
        assertEquals(3, final.messages.size)
        assertEquals(
            "hi",
            ((final.messages[1] as UserMessage).content.single() as TextContent).text
        )
        val reply = final.messages[2] as AssistantMessage
        assertEquals("hello", (reply.content.single() as TextContent).text)
        assertEquals(StopReason.STOP, reply.stopReason)
        assertNull(final.streamingMessage)
        assertFalse(final.isStreaming)
        assertNull(final.errorMessage)

        fun textOf(msg: Message) = when (msg) {
            is SystemMessage -> (msg.content.single() as TextContent).text
            is UserMessage -> (msg.content.single() as TextContent).text
            is AssistantMessage -> (msg.content.single() as TextContent).text
            else -> "tool-result"
        }
        agent.prompt(listOf(UserMessage.ofText("again")))
        val texts = contexts.map { ctx -> ctx.map(::textOf) }
        assertEquals(
            listOf(
                listOf("be brief", "hi"),
                listOf("be brief", "hi", "hello", "again")
            ),
            texts
        )
    }

    @Test
    fun `observer sees already-reduced state`() = runTest {
        val agent = agent { _, _, _ -> okStream() }
        val sawAssistantEnd = CompletableDeferred<AgentState>()
        val collector = launch {
            agent.events.collect { event ->
                if (event is AgentEvent.MessageEnd && event.message is AssistantMessage) {
                    sawAssistantEnd.complete(agent.state.value)
                }
            }
        }
        yield() // subscribe before the run starts

        agent.prompt(listOf(UserMessage.ofText("hi")))
        val observed = sawAssistantEnd.await()
        assertTrue(observed.messages.any { it is AssistantMessage })
        assertNull(observed.streamingMessage)
        assertTrue(observed.isStreaming)
        collector.cancelAndJoin()
    }

    @Test
    fun `events have no replay, mutators emit nothing, and cancelled collectors stop receiving`() =
        runTest {
            val agent = agent(streamFn = StreamFn { _, _, _ -> okStream() })

            val received = CopyOnWriteArrayList<AgentEvent>()
            val collector = launch { agent.events.collect { received.add(it) } }
            yield() // subscribe before asserting
            assertTrue("no initial event on subscribe", received.isEmpty())

            // State mutators do not emit events.
            agent.setTools(emptyList())
            assertTrue(received.isEmpty())

            agent.prompt(listOf(UserMessage.ofText("hi")))
            assertTrue(received.isNotEmpty())
            val countAfterFirstRun = received.size

            collector.cancelAndJoin()
            agent.prompt(listOf(UserMessage.ofText("again")))
            assertEquals(countAfterFirstRun, received.size)
            // Unsubscribed observers do not affect reduction.
            assertEquals(5, agent.state.value.messages.size)
        }

    @Test
    fun `replace and reset transcript copy caller lists while idle`() = runTest {
        // Gate on provider start, not merely isStreaming, so the run is
        // deterministically established.
        val providerStarted = CompletableDeferred<Unit>()
        val agent = Agent(model, null, SimpleStreamOptions()) { _, _, _ ->
            providerStarted.complete(Unit)
            hangingStream()
        }
        val callerList = mutableListOf<Message>(UserMessage.ofText("seed"))
        agent.replaceTranscript(callerList)

        callerList.clear()
        assertEquals(1, agent.state.value.messages.size)

        agent.resetTranscript()
        assertTrue(agent.state.value.messages.isEmpty())
        assertNull(agent.state.value.errorMessage)

        val job = launch { agent.prompt(listOf(UserMessage.ofText("hi"))) }
        agent.state.first { it.isStreaming }
        try {
            agent.replaceTranscript(emptyList())
            fail("expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("while a prompt is running"))
        }
        try {
            agent.resetTranscript()
            fail("expected IllegalStateException")
        } catch (_: IllegalStateException) {
        }
        providerStarted.await()
        job.cancelAndJoin()
        assertEquals(2, agent.state.value.messages.size)
        assertEquals(
            StopReason.ABORTED,
            (agent.state.value.messages[1] as AssistantMessage).stopReason
        )
    }

    @Test
    fun `concurrent prompt is rejected`() = runTest {
        val providerStarted = CompletableDeferred<Unit>()
        val agent = Agent(model, null, SimpleStreamOptions()) { _, _, _ ->
            providerStarted.complete(Unit)
            hangingStream()
        }
        val job = launch { agent.prompt(listOf(UserMessage.ofText("first"))) }
        providerStarted.await()
        agent.state.first { it.isStreaming }

        try {
            agent.prompt(listOf(UserMessage.ofText("second")))
            fail("expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("already processing"))
        }

        agent.abort()
        job.join()
        assertFalse(agent.state.value.isStreaming)
    }

    @Test
    fun `continueRun while a prompt is streaming is rejected`() = runTest {
        val providerStarted = CompletableDeferred<Unit>()
        val agent = Agent(model, null, SimpleStreamOptions()) { _, _, _ ->
            providerStarted.complete(Unit)
            hangingStream()
        }
        val job = launch { agent.prompt(listOf(UserMessage.ofText("first"))) }
        providerStarted.await()
        agent.state.first { it.isStreaming }

        try {
            agent.continueRun()
            fail("expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("already processing"))
        }

        agent.abort()
        job.join()
        assertFalse(agent.state.value.isStreaming)
    }

    @Test
    fun `continueRun streams a follow-up assistant from the committed transcript`() = runTest {
        val contexts = CopyOnWriteArrayList<List<Message>>()
        val agent = agent(
            streamFn = StreamFn { _, context, _ ->
                contexts.add(context.messages)
                okStream()
            }
        )
        // Seeded like pi's continue(): the committed tail is a user message.
        agent.replaceTranscript(listOf(UserMessage.ofText("hi")))

        agent.continueRun()

        // The continuation adds no prompt messages: the provider sees exactly
        // the committed transcript.
        fun textOf(msg: Message) = when (msg) {
            is UserMessage -> (msg.content.single() as TextContent).text
            is AssistantMessage -> (msg.content.single() as TextContent).text
            else -> "tool-result"
        }
        assertEquals(listOf(listOf("hi")), contexts.map { ctx -> ctx.map(::textOf) })
        val final = agent.state.value
        assertEquals(2, final.messages.size)
        val reply = final.messages[1] as AssistantMessage
        assertEquals("hello", (reply.content.single() as TextContent).text)
        assertFalse(final.isStreaming)
    }

    @Test
    fun `continueRun merges startup tool changes into a queued system patch`() = runTest {
        val tool = fakeTool("echo")
        val existing = UserMessage.ofText("retry me")
        val patch = SystemMessage(content = listOf(TextContent("queued patch")))
        val persisted = mutableListOf<Message>()
        val expectedPatch = patch.copy(toolsAdded = listOf(tool.definition))
        val agent = Agent(
            model,
            tools = listOf(tool),
            streamFn = StreamFn { _, context, _ ->
                assertEquals(listOf(existing, expectedPatch), context.messages)
                okStream()
            }
        )
        agent.replaceTranscript(listOf(existing))
        agent.steer(patch)
        agent.attachEventSink { event ->
            if (event is AgentEvent.MessageEnd) persisted.add(event.message)
        }
        var preparations = 0
        agent.prepareRequest = { request ->
            preparations++
            assertEquals(listOf(expectedPatch), persisted)
            assertEquals(listOf(existing, expectedPatch), request.context.messages)
            null
        }

        agent.continueRun()

        assertEquals(1, preparations)
        assertEquals(listOf(expectedPatch, assistant()), persisted)
    }

    @Test
    fun `continueRun on an empty transcript is rejected`() = runTest {
        var streams = 0
        val agent = agent(
            streamFn = StreamFn { _, _, _ ->
                streams++
                okStream()
            }
        )

        try {
            agent.continueRun()
            fail("expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertEquals("No messages to continue from", e.message)
        }
        assertEquals(0, streams)
        // The seeded prompt-only system message is not continuable.
        assertEquals(1, agent.state.value.messages.size)
        assertFalse(agent.state.value.isStreaming)
    }

    @Test
    fun `continueRun from an assistant tail without queued messages is rejected`() = runTest {
        var streams = 0
        val agent = agent(
            streamFn = StreamFn { _, _, _ ->
                streams++
                okStream()
            }
        )
        // Upstream drains steer()/followUp() queues from an assistant tail;
        // those queues are unported, so the tail is never continuable.
        agent.replaceTranscript(listOf(UserMessage.ofText("hi"), assistant()))

        try {
            agent.continueRun()
            fail("expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertEquals("Cannot continue from message role: assistant", e.message)
        }
        assertEquals(0, streams)
        assertEquals(2, agent.state.value.messages.size)
        assertFalse(agent.state.value.isStreaming)
    }

    @Test
    fun `continueRun from a tool-result tail streams a follow-up assistant`() = runTest {
        val contexts = CopyOnWriteArrayList<List<Message>>()
        val agent = agent(
            streamFn = StreamFn { _, context, _ ->
                contexts.add(context.messages)
                okStream()
            }
        )
        agent.replaceTranscript(
            listOf(
                UserMessage.ofText("weather?"),
                assistant(text = "", stopReason = StopReason.TOOL_USE),
                toolResult("call-1")
            )
        )

        agent.continueRun()

        // The continuation adds no prompt messages: the provider sees exactly
        // the committed transcript.
        assertEquals(1, contexts.size)
        assertEquals(3, contexts.single().size)
        val final = agent.state.value
        assertEquals(4, final.messages.size)
        assertTrue(final.messages.last() is AssistantMessage)
        assertFalse(final.isStreaming)
    }

    @Test
    fun `unexpected throw synthesizes ERROR message with the cause's message`() = runTest {
        val agent = agent(
            streamFn = StreamFn { _, _, _ ->
                throw RuntimeException("boom with key sk-supersecret")
            },
            streamOptions = SimpleStreamOptions(apiKey = "sk-supersecret")
        )

        val failureTypes = mutableListOf<String>()
        val done = CompletableDeferred<Unit>()
        val collector = launch {
            agent.events.collect {
                failureTypes.add(it::class.simpleName!!)
                if (it is AgentEvent.AgentEnd) done.complete(Unit)
            }
        }
        yield() // subscribe before the run starts

        // Ordinary failures resolve normally rather than throwing.
        agent.prompt(listOf(UserMessage.ofText("hi")))
        done.await() // buffered delivery: drain before cancelling
        collector.cancelAndJoin()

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
            failureTypes
        )

        val final = agent.state.value
        assertFalse(final.isStreaming)
        assertEquals(3, final.messages.size)
        val error = final.messages[2] as AssistantMessage
        assertEquals(StopReason.ERROR, error.stopReason)
        assertEquals("boom with key sk-supersecret", error.errorMessage)
        assertEquals("boom with key sk-supersecret", final.errorMessage)
    }

    @Test
    fun `provider error errorMessage is cleared by the next successful run`() = runTest {
        var call = 0
        val error =
            assistant(text = "", stopReason = StopReason.ERROR, errorMessage = "500 upstream")
        val agent = agent(
            streamFn = StreamFn { _, _, _ ->
                call++
                if (call ==
                    1
                ) {
                    flowOf(AssistantMessageEvent.Error(StopReason.ERROR, error))
                } else {
                    okStream()
                }
            }
        )

        agent.prompt(listOf(UserMessage.ofText("hi")))
        assertEquals("500 upstream", agent.state.value.errorMessage)

        agent.prompt(listOf(UserMessage.ofText("again")))
        assertNull(agent.state.value.errorMessage)
        assertEquals(5, agent.state.value.messages.size)
    }

    @Test
    fun `abort while idle is a no-op`() = runTest {
        val agent = agent(streamFn = StreamFn { _, _, _ -> okStream() })
        agent.abort() // must not throw
        assertFalse(agent.state.value.isStreaming)
    }

    @Test
    fun `agent forwards auto transport when none is set`() = runTest {
        val transports = mutableListOf<Transport?>()
        val agent = Agent(model) { _, _, options ->
            transports.add(options.transport)
            okStream()
        }

        agent.prompt(listOf(UserMessage.ofText("hello")))
        assertEquals(listOf(Transport.AUTO), transports)
    }

    @Test
    fun `agent preserves explicit sse transport`() = runTest {
        val transports = mutableListOf<Transport?>()
        val streamOptions = SimpleStreamOptions(transport = Transport.SSE)
        val agent = Agent(model, streamOptions = streamOptions) { _, _, options ->
            transports.add(options.transport)
            okStream()
        }

        agent.prompt(listOf(UserMessage.ofText("hello")))
        assertEquals(listOf(Transport.SSE), transports)
    }

    @Test
    fun `sessionId configured on stream options reaches the stream function`() = runTest {
        val receivedSessionIds = CopyOnWriteArrayList<String?>()
        val agent = agent(
            streamOptions = SimpleStreamOptions(sessionId = "session-abc"),
            streamFn = StreamFn { _, _, options ->
                receivedSessionIds.add(options.sessionId)
                okStream()
            }
        )

        agent.prompt(listOf(UserMessage.ofText("hello")))
        assertEquals(listOf("session-abc"), receivedSessionIds)
    }

    private fun fakeTool(name: String): AgentTool = object : AgentTool {
        override val definition =
            Tool(name, "fake $name", buildJsonObject { put("type", "object") })
        override val label = name
        override suspend fun execute(
            toolCallId: String,
            arguments: JsonObject,
            onUpdate: AgentToolUpdateCallback
        ) = AgentToolResult(content = listOf(TextContent("done")))
    }

    private fun toolResult(id: String) = ToolResultMessage(
        toolCallId = id,
        toolName = "get_weather",
        content = listOf(TextContent("sunny")),
        timestamp = 43L
    )

    @Test
    fun `state holds configured tools as a copied snapshot`() {
        val tools = mutableListOf(fakeTool("a"))
        val agent = agent(streamFn = StreamFn { _, _, _ -> okStream() }, tools = tools)
        assertEquals(1, agent.state.value.tools.size)
        tools.add(fakeTool("b"))
        assertEquals(1, agent.state.value.tools.size)
    }

    @Test
    fun `pendingToolCalls populate before start observers and clear before end observers`() =
        runTest {
            val agent = agent(streamFn = StreamFn { _, _, _ -> okStream() })
            val observed = CompletableDeferred<String>()
            val collector = launch {
                agent.events.collect { event ->
                    when (event) {
                        is AgentEvent.ToolExecutionStart ->
                            observed.complete(agent.state.value.pendingToolCalls.single())

                        is AgentEvent.ToolExecutionEnd -> {
                            assertTrue(event.toolCallId !in agent.state.value.pendingToolCalls)
                        }

                        else -> Unit
                    }
                }
            }
            yield() // subscribe before driving the reduction

            agent.processEvent(
                AgentEvent.ToolExecutionStart("call-1", "get_weather", JsonObject(emptyMap()))
            )
            assertEquals("call-1", observed.await())
            agent.processEvent(
                AgentEvent.ToolExecutionEnd(
                    "call-1",
                    "get_weather",
                    AgentToolResult(content = listOf(TextContent("sunny"))),
                    isError = false
                )
            )
            assertTrue(agent.state.value.pendingToolCalls.isEmpty())
            collector.cancelAndJoin()
        }

    @Test
    fun `parallel tool completion cannot lose pending ids`() = runTest {
        val agent = agent(streamFn = StreamFn { _, _, _ -> okStream() })
        coroutineScope {
            repeat(50) { i ->
                launch {
                    agent.processEvent(
                        AgentEvent.ToolExecutionStart("id-$i", "t", JsonObject(emptyMap()))
                    )
                }
            }
        }
        assertEquals(50, agent.state.value.pendingToolCalls.size)
        coroutineScope {
            repeat(50) { i ->
                launch {
                    agent.processEvent(
                        AgentEvent.ToolExecutionEnd(
                            "id-$i",
                            "t",
                            AgentToolResult(content = emptyList()),
                            isError = false
                        )
                    )
                }
            }
        }
        assertTrue(agent.state.value.pendingToolCalls.isEmpty())
    }

    @Test
    fun `tool result message_end commits exactly once and clears streaming`() = runTest {
        val agent = agent(streamFn = StreamFn { _, _, _ -> okStream() })
        val result = toolResult("call-1")
        agent.processEvent(AgentEvent.MessageStart(result))
        assertEquals(result, agent.state.value.streamingMessage)
        agent.processEvent(AgentEvent.MessageEnd(result))
        val messages = agent.state.value.messages
        assertEquals(2, messages.size)
        assertEquals(result, messages.last())
        assertNull(agent.state.value.streamingMessage)
    }

    @Test
    fun `run end clears pending tool calls and streaming message on abort`() = runTest {
        val providerStarted = CompletableDeferred<Unit>()
        val agent = Agent(model, null, SimpleStreamOptions()) { _, _, _ ->
            providerStarted.complete(Unit)
            hangingStream()
        }
        val job = launch { agent.prompt(listOf(UserMessage.ofText("hi"))) }
        providerStarted.await()
        // Seed runtime-owned state mid-run, as parallel tool events would.
        agent.processEvent(AgentEvent.ToolExecutionStart("call-1", "t", JsonObject(emptyMap())))
        agent.abort()
        job.join()
        val final = agent.state.value
        assertTrue(final.pendingToolCalls.isEmpty())
        assertNull(final.streamingMessage)
        assertFalse(final.isStreaming)
    }

    @Test
    fun `abort during tool execution commits the aborted assistant message and sets errorMessage`() =
        runTest {
            val toolStarted = CompletableDeferred<Unit>()
            val tool = object : AgentTool {
                override val definition =
                    Tool("slow_tool", "slow tool", buildJsonObject { put("type", "object") })
                override val label = "slow_tool"
                override suspend fun execute(
                    toolCallId: String,
                    arguments: JsonObject,
                    onUpdate: AgentToolUpdateCallback
                ): AgentToolResult {
                    toolStarted.complete(Unit)
                    awaitCancellation()
                }
            }
            val toolUse = assistant(text = "", stopReason = StopReason.TOOL_USE).copy(
                content = listOf(ToolCall("call-1", "slow_tool", JsonObject(emptyMap())))
            )
            var prepareCalls = 0
            val agent = Agent(
                model,
                null,
                SimpleStreamOptions(),
                tools = listOf(tool)
            ) { _, _, _ -> flowOf(AssistantMessageEvent.Done(StopReason.TOOL_USE, toolUse)) }
            agent.prepareNextTurnWithContext = {
                prepareCalls++
                null
            }

            val events = CopyOnWriteArrayList<AgentEvent>()
            agent.attachEventSink { events.add(it) }

            val job = launch { agent.prompt(listOf(UserMessage.ofText("run tool"))) }
            toolStarted.await()
            agent.abort()
            job.join()

            // The session hook fired for the aborted run's extra turn.
            assertEquals(1, prepareCalls)
            assertEquals(2, events.count { it is AgentEvent.TurnStart })
            assertEquals(1, events.count { it is AgentEvent.AgentEnd })
            assertNull((events.last() as AgentEvent.AgentEnd).willRetry)

            val state = agent.state.value
            assertFalse(state.isStreaming)
            assertEquals("Request was aborted", state.errorMessage)
            val aborted = state.messages.last() as AssistantMessage
            assertEquals(StopReason.ABORTED, aborted.stopReason)
            assertEquals("Request was aborted", aborted.errorMessage)
        }

    /**
     * The port's abort contract: unlike pi, whose prompt() resolves normally
     * after an abort, cancellation rethrows — with the dedicated "Prompt
     * aborted" message, only after the loop committed its terminal state.
     */
    @Test
    fun `abort rethrows the Prompt aborted cancellation from prompt`() = runTest {
        val entered = CompletableDeferred<Unit>()
        val hanging = flow<AssistantMessageEvent> {
            emit(AssistantMessageEvent.Start(assistant(text = "")))
            entered.complete(Unit)
            awaitCancellation()
        }
        val agent = Agent(model, streamFn = StreamFn { _, _, _ -> hanging })

        val failure = CompletableDeferred<Throwable>()
        val run = launch {
            try {
                agent.prompt(listOf(UserMessage.ofText("hi")))
            } catch (e: Throwable) {
                failure.complete(e)
            }
        }
        entered.await()
        agent.abort()
        val error = failure.await()
        run.join()

        assertTrue(error is CancellationException)
        assertEquals("Prompt aborted", error.message)
        assertFalse(agent.state.value.isStreaming)
    }

    /**
     * The run's job is published before isStreaming can become observable,
     * so an abort fired at that exact moment reaches it — the LAZY-start
     * publication invariant.
     */
    @Test
    fun `abort at the first observable isStreaming reaches the published run job`() = runTest {
        val agent = Agent(model, streamFn = StreamFn { _, _, _ -> hangingStream() })

        val failure = CompletableDeferred<Throwable>()
        val run = launch {
            try {
                agent.prompt(listOf(UserMessage.ofText("hi")))
            } catch (e: Throwable) {
                failure.complete(e)
            }
        }
        agent.state.first { it.isStreaming }
        agent.abort()
        val error = failure.await()
        run.join()

        assertTrue(error is CancellationException)
        assertEquals("Prompt aborted", error.message)
        assertFalse(agent.state.value.isStreaming)
    }

    @Test
    fun `abort waits for the AgentEnd sink and does not synthesize a second lifecycle`() = runTest {
        val agent = Agent(model, streamFn = StreamFn { _, _, _ -> okStream() })
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val events = mutableListOf<AgentEvent>()
        agent.attachEventSink { event ->
            if (event is AgentEvent.AgentEnd) {
                entered.complete(Unit)
                release.await()
            }
            events.add(event)
        }
        val run = launch {
            assertFailsWith<CancellationException> {
                agent.prompt(listOf(UserMessage.ofText("hi")))
            }
        }

        entered.await()
        try {
            agent.abort()
            yield()
            assertTrue(agent.state.value.isStreaming)
            assertFalse(run.isCompleted)
            assertTrue(events.none { it is AgentEvent.AgentEnd })
        } finally {
            release.complete(Unit)
        }
        run.join()

        assertFalse(agent.state.value.isStreaming)
        assertEquals(1, events.count { it is AgentEvent.AgentEnd })
        assertEquals(1, events.count { it is AgentEvent.TurnEnd })
        assertEquals(
            listOf(assistant()),
            agent.state.value.messages.filterIsInstance<AssistantMessage>()
        )
        assertEquals(AgentEvent.AgentEnd(agent.state.value.messages), events.last())
    }

    @Test
    fun `abort during request preparation settles without calling the provider`() = runTest {
        val entered = CompletableDeferred<Unit>()
        val prompt = UserMessage.ofText("hi")
        val agent = Agent(model, streamFn = StreamFn { _, _, _ -> error("unexpected request") })
        agent.prepareRequest = {
            entered.complete(Unit)
            awaitCancellation()
        }
        val events = mutableListOf<AgentEvent>()
        agent.attachEventSink { events.add(it) }
        val run = launch {
            val failure = assertFailsWith<CancellationException> { agent.prompt(listOf(prompt)) }
            assertEquals("Prompt aborted", failure.message)
            val aborted = agent.state.value.messages.filterIsInstance<AssistantMessage>().single()
            assertEquals(StopReason.ABORTED, aborted.stopReason)
            assertEquals(listOf(prompt, aborted), agent.state.value.messages)
            assertEquals(
                listOf(AgentEvent.TurnEnd(aborted)),
                events.filterIsInstance<AgentEvent.TurnEnd>()
            )
            assertEquals(1, events.count { it is AgentEvent.AgentEnd })
            assertTrue(events.last() is AgentEvent.AgentEnd)
            assertFalse(agent.state.value.isStreaming)
        }

        entered.await()
        agent.abort()
        run.join()
    }

    @Test
    fun `prompt rethrows provider cancellation after committing the aborted partial`() = runTest {
        val cancelled = CancellationException("provider cancelled")
        val partial = assistant("", stopReason = StopReason.PENDING)
        val streamFn = StreamFn { _, _, _ ->
            flow {
                emit(AssistantMessageEvent.Start(partial))
                emit(AssistantMessageEvent.TextDelta(0, "partial"))
                throw cancelled
            }
        }
        val agent = Agent(model, streamFn = streamFn)
        val events = mutableListOf<AgentEvent>()
        agent.attachEventSink { events.add(it) }

        val failure = assertFailsWith<CancellationException> {
            agent.prompt(listOf(UserMessage.ofText("hi")))
        }

        // Coroutine stack-trace recovery may wrap the exception at await().
        assertTrue(generateSequence<Throwable>(failure) { it.cause }.any { it === cancelled })
        val state = agent.state.value
        val aborted = state.messages.filterIsInstance<AssistantMessage>().single()
        assertEquals(StopReason.ABORTED, aborted.stopReason)
        assertEquals(listOf(TextContent("partial")), aborted.content)
        assertEquals(
            AgentEvent.AgentEnd(state.messages),
            events.filterIsInstance<AgentEvent.AgentEnd>().single()
        )
        assertEquals(AgentEvent.TurnEnd(aborted), events[events.lastIndex - 1])
        assertFalse(state.isStreaming)
    }

    @Test
    fun `unterminated tool stream fails the run without executing the partial call`() = runTest {
        var executions = 0
        val tool = object : AgentTool {
            override val definition = Tool("test_tool", "test tool", buildJsonObject {})
            override val label = definition.name

            override suspend fun execute(
                toolCallId: String,
                arguments: JsonObject,
                onUpdate: AgentToolUpdateCallback
            ): AgentToolResult {
                executions++
                return AgentToolResult(emptyList(), terminate = true)
            }
        }
        val call = ToolCall("c1", tool.definition.name, buildJsonObject {})
        val partial = assistant(stopReason = StopReason.PENDING).copy(content = listOf(call))
        val agent = agent(
            tools = listOf(tool),
            streamFn = StreamFn { _, _, _ ->
                flowOf(
                    AssistantMessageEvent.Start(partial),
                    AssistantMessageEvent.ToolCallStart(0, partial),
                    AssistantMessageEvent.ToolCallDelta(0, "{}")
                )
            }
        )
        val events = mutableListOf<AgentEvent>()
        agent.attachEventSink { events.add(it) }

        agent.prompt(listOf(UserMessage.ofText("hi")))

        assertEquals(0, executions)
        assertTrue(events.none { it is AgentEvent.ToolExecutionStart })
        val failure = agent.state.value.messages.filterIsInstance<AssistantMessage>().single()
        assertEquals(StopReason.ERROR, failure.stopReason)
        assertEquals("Assistant stream ended without a terminal event", failure.errorMessage)
        assertEquals(AgentEvent.TurnEnd(failure), events[events.lastIndex - 1])
        assertEquals(AgentEvent.AgentEnd(listOf(failure)), events.last())
        assertFalse(agent.state.value.isStreaming)
    }

    /**
     * pi's runWithLifecycle awaits its failure handler for every loop throw,
     * including after agent_end: a listener throwing during agent_end gets a
     * second message lifecycle and a second agent_end, and the prompt still
     * resolves.
     */
    @Test
    fun `listener failure after agent_end emits pi's second lifecycle`() = runTest {
        val agent = agent(streamFn = StreamFn { _, _, _ -> okStream() })
        var agentEnds = 0
        agent.attachEventSink { event ->
            if (event is AgentEvent.AgentEnd) {
                agentEnds++
                if (agentEnds == 1) throw IllegalStateException("sink boom")
            }
        }

        val events = CopyOnWriteArrayList<AgentEvent>()
        val secondAgentEnd = CompletableDeferred<Unit>()
        var seenEnds = 0
        val collector = launch {
            agent.events.collect { event ->
                events.add(event)
                if (event is AgentEvent.AgentEnd) {
                    seenEnds++
                    if (seenEnds == 2) secondAgentEnd.complete(Unit)
                }
            }
        }
        yield() // subscribe before the run starts

        agent.prompt(listOf(UserMessage.ofText("hi")))
        secondAgentEnd.await() // buffered delivery: drain before cancelling
        collector.cancelAndJoin()

        assertEquals(2, agentEnds)
        assertEquals(2, events.count { it is AgentEvent.AgentEnd })
        assertEquals(
            listOf(
                "AgentStart", "TurnStart",
                "MessageStart", "MessageEnd", // user
                "MessageStart", "MessageUpdate", "MessageEnd", // assistant
                "TurnEnd", "AgentEnd",
                "MessageStart", "MessageEnd", // synthesized failure
                "TurnEnd", "AgentEnd"
            ),
            events.map { it::class.simpleName }
        )

        val state = agent.state.value
        assertFalse(state.isStreaming)
        assertEquals(4, state.messages.size)
        val failure = state.messages.last() as AssistantMessage
        assertEquals(StopReason.ERROR, failure.stopReason)
        assertEquals("sink boom", failure.errorMessage)
        assertEquals("sink boom", state.errorMessage)
    }

    @Test
    fun `successful run end clears seeded pending tool calls`() = runTest {
        val agent = agent(streamFn = StreamFn { _, _, _ -> okStream() })
        agent.processEvent(AgentEvent.ToolExecutionStart("call-1", "t", JsonObject(emptyMap())))
        agent.prompt(listOf(UserMessage.ofText("hi")))
        assertTrue(agent.state.value.pendingToolCalls.isEmpty())
        assertNull(agent.state.value.streamingMessage)
    }

    @Test
    fun `full tool run persists user toolCall toolResult and follow-up assistant in source order`() =
        runTest {
            val tool = fakeTool("get_weather")
            val toolUse = assistant(text = "", stopReason = StopReason.TOOL_USE).copy(
                content = listOf(ToolCall("call-1", "get_weather", JsonObject(emptyMap())))
            )
            var call = 0
            val agent = agent(
                tools = listOf(tool),
                streamFn = StreamFn { _, _, _ ->
                    call++
                    if (call == 1) {
                        flowOf(AssistantMessageEvent.Done(StopReason.TOOL_USE, toolUse))
                    } else {
                        flowOf(
                            AssistantMessageEvent.Start(assistant(text = "")),
                            AssistantMessageEvent.Done(
                                StopReason.STOP,
                                assistant(text = "It is sunny")
                            )
                        )
                    }
                }
            )

            val pendingAtAgentEnd = CompletableDeferred<Set<String>>()
            val events = mutableListOf<AgentEvent>()
            val collector = launch {
                agent.events.collect { event ->
                    events.add(event)
                    if (event is AgentEvent.AgentEnd) {
                        pendingAtAgentEnd.complete(agent.state.value.pendingToolCalls)
                    }
                }
            }
            yield() // subscribe before the run starts

            agent.prompt(listOf(UserMessage.ofText("weather?")))
            collector.cancelAndJoin()

            val final = agent.state.value
            assertEquals(5, final.messages.size)
            assertTrue(final.messages[0] is SystemMessage)
            assertTrue(final.messages[1] is UserMessage)
            val toolCallMessage = final.messages[2] as AssistantMessage
            assertEquals(StopReason.TOOL_USE, toolCallMessage.stopReason)
            assertEquals("call-1", (toolCallMessage.content.single() as ToolCall).id)
            val toolResult = final.messages[3] as ToolResultMessage
            assertEquals("call-1", toolResult.toolCallId)
            assertEquals("get_weather", toolResult.toolName)
            val followUp = final.messages[4] as AssistantMessage
            assertEquals("It is sunny", (followUp.content.single() as TextContent).text)
            assertNull(final.streamingMessage)
            assertFalse(final.isStreaming)

            assertTrue(pendingAtAgentEnd.await().isEmpty())
            val toolStarts = events.filterIsInstance<AgentEvent.ToolExecutionStart>()
            val toolEnds = events.filterIsInstance<AgentEvent.ToolExecutionEnd>()
            assertEquals(listOf("call-1"), toolStarts.map { it.toolCallId })
            assertEquals(listOf("call-1"), toolEnds.map { it.toolCallId })
        }

    @Test
    fun `tool updates after the run settles are ignored`() = runTest {
        lateinit var delayedUpdate: AgentToolUpdateCallback
        val tool = object : AgentTool {
            override val definition =
                Tool(
                    "delayed_tool",
                    "captures progress callbacks",
                    buildJsonObject {
                        put("type", "object")
                    }
                )
            override val label = "delayed_tool"
            override suspend fun execute(
                toolCallId: String,
                arguments: JsonObject,
                onUpdate: AgentToolUpdateCallback
            ): AgentToolResult {
                delayedUpdate = onUpdate
                onUpdate(AgentToolResult(content = listOf(TextContent("running"))))
                return AgentToolResult(content = listOf(TextContent("ok")))
            }
        }
        val toolUse = assistant(text = "", stopReason = StopReason.TOOL_USE).copy(
            content = listOf(ToolCall("call-1", "delayed_tool", JsonObject(emptyMap())))
        )
        var call = 0
        val agent = agent(
            tools = listOf(tool),
            streamFn = StreamFn { _, _, _ ->
                call++
                if (call ==
                    1
                ) {
                    flowOf(AssistantMessageEvent.Done(StopReason.TOOL_USE, toolUse))
                } else {
                    okStream()
                }
            }
        )

        val events = CopyOnWriteArrayList<AgentEvent>()
        val collector = launch { agent.events.collect { events.add(it) } }
        yield() // subscribe before the run starts

        agent.prompt(listOf(UserMessage.ofText("run tool")))
        yield() // let the collector drain the run's tail
        val countAfterPrompt = events.size
        assertEquals(1, events.count { it is AgentEvent.ToolExecutionUpdate })

        // The callback outlives the invocation; late calls must be dropped
        // without throwing.
        delayedUpdate(AgentToolResult(content = listOf(TextContent("late"))))
        yield()
        assertEquals(countAfterPrompt, events.size)
        collector.cancelAndJoin()
    }

    @Test
    fun `settled parallel tool update is ignored while another tool still runs`() = runTest {
        val slowStarted = CompletableDeferred<Unit>()
        val settledEnded = CompletableDeferred<Unit>()
        val releaseSlow = CompletableDeferred<Unit>()
        lateinit var settledUpdate: AgentToolUpdateCallback
        val settledTool = object : AgentTool {
            override val definition =
                Tool(
                    "settled_tool",
                    "settles immediately",
                    buildJsonObject {
                        put("type", "object")
                    }
                )
            override val label = "settled_tool"
            override suspend fun execute(
                toolCallId: String,
                arguments: JsonObject,
                onUpdate: AgentToolUpdateCallback
            ): AgentToolResult {
                settledUpdate = onUpdate
                return AgentToolResult(content = listOf(TextContent("done")))
            }
        }
        val slowTool = object : AgentTool {
            override val definition =
                Tool("slow_tool", "keeps the run active", buildJsonObject { put("type", "object") })
            override val label = "slow_tool"
            override suspend fun execute(
                toolCallId: String,
                arguments: JsonObject,
                onUpdate: AgentToolUpdateCallback
            ): AgentToolResult {
                slowStarted.complete(Unit)
                releaseSlow.await()
                return AgentToolResult(content = listOf(TextContent("done")))
            }
        }
        val toolUse = assistant(text = "", stopReason = StopReason.TOOL_USE).copy(
            content = listOf(
                ToolCall("call-1", "settled_tool", JsonObject(emptyMap())),
                ToolCall("call-2", "slow_tool", JsonObject(emptyMap()))
            )
        )
        var call = 0
        val agent = agent(
            tools = listOf(settledTool, slowTool),
            streamFn = StreamFn { _, _, _ ->
                call++
                if (call ==
                    1
                ) {
                    flowOf(AssistantMessageEvent.Done(StopReason.TOOL_USE, toolUse))
                } else {
                    okStream()
                }
            }
        )

        val events = CopyOnWriteArrayList<AgentEvent>()
        val collector = launch {
            agent.events.collect { event ->
                events.add(event)
                if (event is AgentEvent.ToolExecutionEnd && event.toolCallId == "call-1") {
                    settledEnded.complete(Unit)
                }
            }
        }
        yield() // subscribe before the run starts

        val job = launch { agent.prompt(listOf(UserMessage.ofText("run tools"))) }
        slowStarted.await()
        settledEnded.await()
        val countBeforeLateUpdate = events.size

        // The settled tool's late update must be dropped even though the run
        // is still active through the slow tool.
        settledUpdate(AgentToolResult(content = listOf(TextContent("late"))))
        yield()
        assertEquals(countBeforeLateUpdate, events.size)

        releaseSlow.complete(Unit)
        job.join()
        assertEquals(0, events.count { it is AgentEvent.ToolExecutionUpdate })
        assertEquals(
            listOf("call-1", "call-2"),
            events.filterIsInstance<AgentEvent.ToolExecutionEnd>().map { it.toolCallId }
        )
        collector.cancelAndJoin()
    }

    /**
     * Port of pi's "should await async subscribers before prompt resolves":
     * the session event sink is pi's awaited listener, so a sink suspended
     * on `agent_end` keeps the run (and isStreaming) active until it settles.
     */
    @Test
    fun `prompt awaits a suspended event sink before resolving`() = runTest {
        val barrier = CompletableDeferred<Unit>()
        var sinkFinished = false
        val agent = agent(streamFn = StreamFn { _, _, _ -> okStream() })
        agent.attachEventSink { event ->
            if (event is AgentEvent.AgentEnd) {
                barrier.await()
                sinkFinished = true
            }
        }

        val job = launch { agent.prompt(listOf(UserMessage.ofText("hi"))) }
        repeat(10) { yield() }
        assertFalse(job.isCompleted)
        assertFalse(sinkFinished)
        assertTrue(agent.state.value.isStreaming)

        barrier.complete(Unit)
        job.join()
        assertTrue(sinkFinished)
        assertFalse(agent.state.value.isStreaming)
    }

    /**
     * Divergence from pi's synchronous listeners: external SharedFlow
     * collectors are decoupled by a bounded buffer, so a collector stuck
     * mid-processing neither blocks the run nor loses/reorders events.
     */
    @Test
    fun `slow collectors receive every event in order without backpressuring the run`() = runTest {
        val agent = agent(streamFn = StreamFn { _, _, _ -> okStream() })

        val received = CopyOnWriteArrayList<AgentEvent>()
        val gate = CompletableDeferred<Unit>()
        val done = CompletableDeferred<Unit>()
        val collector = launch {
            agent.events.collect { event ->
                received.add(event)
                if (event is AgentEvent.AgentStart) gate.await()
                if (event is AgentEvent.AgentEnd) done.complete(Unit)
            }
        }
        yield() // subscribe before the run starts

        agent.prompt(listOf(UserMessage.ofText("hi")))
        // The run completed although the collector is still stuck on the
        // first event: emission was not backpressured by collector speed.
        assertFalse(agent.state.value.isStreaming)
        assertEquals(1, received.size)

        gate.complete(Unit)
        done.await()
        collector.cancelAndJoin()
        assertEquals(
            listOf(
                "AgentStart", "TurnStart",
                "MessageStart", "MessageEnd", // user
                "MessageStart", "MessageUpdate", "MessageEnd", // assistant
                "TurnEnd", "AgentEnd"
            ),
            received.map { it::class.simpleName }
        )
    }

    @Test
    fun `attributes requests to pathfinder by default and merges a configured identity over it`() =
        runTest {
            val received = mutableListOf<ClientIdentity?>()
            val agent = agent(
                streamFn = StreamFn { _, _, options ->
                    received.add(options.identity)
                    okStream()
                }
            )

            agent.prompt(listOf(UserMessage.ofText("hello")))
            val acme = ClientAttribution(name = "acme", url = "https://acme.example")
            agent.identity = ClientIdentity(
                userAgent = UserAgentMode.Short,
                attribution = ClientAttributionSetting.On(acme)
            )
            agent.prompt(listOf(UserMessage.ofText("hello again")))
            agent.identity = ClientIdentity(userAgent = UserAgentMode.Short)
            agent.prompt(listOf(UserMessage.ofText("and again")))

            val pathfinder = ClientAttributionSetting.On(PATHFINDER_ATTRIBUTION)
            assertEquals(
                listOf(
                    ClientIdentity(attribution = pathfinder),
                    ClientIdentity(
                        attribution = ClientAttributionSetting.On(acme),
                        userAgent = UserAgentMode.Short
                    ),
                    ClientIdentity(attribution = pathfinder, userAgent = UserAgentMode.Short)
                ),
                received
            )
        }
}
