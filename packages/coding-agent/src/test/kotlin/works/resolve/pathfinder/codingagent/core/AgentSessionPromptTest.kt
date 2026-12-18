package works.resolve.pathfinder.codingagent.core

import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import works.resolve.pathfinder.agent.Agent
import works.resolve.pathfinder.agent.AgentEvent
import works.resolve.pathfinder.agent.AgentTool
import works.resolve.pathfinder.agent.AgentToolResult
import works.resolve.pathfinder.agent.StreamFn
import works.resolve.pathfinder.ai.AssistantMessage
import works.resolve.pathfinder.ai.AssistantMessageEvent
import works.resolve.pathfinder.ai.ChatApi
import works.resolve.pathfinder.ai.Model
import works.resolve.pathfinder.ai.ModelThinkingLevel
import works.resolve.pathfinder.ai.Models
import works.resolve.pathfinder.ai.Provider
import works.resolve.pathfinder.ai.StopReason
import works.resolve.pathfinder.ai.SystemMessage
import works.resolve.pathfinder.ai.TextContent
import works.resolve.pathfinder.ai.ThinkingLevel
import works.resolve.pathfinder.ai.Tool
import works.resolve.pathfinder.ai.ToolCall
import works.resolve.pathfinder.ai.TranscriptContext
import works.resolve.pathfinder.ai.UserMessage
import works.resolve.pathfinder.ai.auth.ApiKeyCredential
import works.resolve.pathfinder.ai.auth.AuthResult
import works.resolve.pathfinder.ai.auth.InMemoryCredentialStore
import works.resolve.pathfinder.ai.auth.ModelAuth
import works.resolve.pathfinder.ai.testing.FauxProvider
import works.resolve.pathfinder.ai.testing.testApiKeyAuth
import works.resolve.pathfinder.ai.testing.testProviderAuth
import works.resolve.pathfinder.ai.utils.contentText
import works.resolve.pathfinder.ai.utils.getCurrentSystemPrompt
import works.resolve.pathfinder.ai.utils.getCurrentTools

internal fun preflightRuntime(
    model: Model,
    apis: Map<String, ChatApi> = emptyMap(),
    check: suspend () -> Unit
): ModelRuntime {
    val auth = testProviderAuth(
        apiKey = testApiKeyAuth { _, _ ->
            check()
            AuthResult(ModelAuth(apiKey = "test"))
        }
    )
    val provider =
        Provider(model.provider, model.name, model.baseUrl, auth, listOf(model), apis)
    return ModelRuntime(Models(listOf(provider)))
}

class AgentSessionPromptTest {

    @Test
    fun `first request uses persisted input and live selection`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val faux = FauxProvider()
        val liveModel = faux.model.copy(id = "live-selection")
        var requests = 0
        val agent = Agent(
            faux.model,
            streamFn = StreamFn { model, context, options ->
                requests++
                assertEquals(liveModel, model)
                assertEquals(ThinkingLevel.HIGH, options.reasoning)
                assertEquals(
                    listOf("edited history", "new prompt", "steering"),
                    context.messages.filterIsInstance<UserMessage>()
                        .map { contentText(it.content) }
                )
                flowOf(AssistantMessageEvent.Done(StopReason.STOP, fauxAssistant()))
            }
        )
        var onAppend: (() -> Unit)? = null
        var nextId = 0
        val manager = SessionManager.create(
            createTempDirectory("prompt-test").toFile(),
            ioDispatcher = dispatcher,
            entryIdFactory = {
                onAppend?.invoke()
                "e${nextId++}"
            }
        )
        val history = manager.appendMessage(UserMessage.ofText("old history"))
        agent.replaceTranscript(manager.buildSessionProjection().messages)
        val session = AgentSession(
            agent = agent,
            manager = manager,
            settingsManager = SettingsManager.inMemory(),
            loopDispatcher = dispatcher
        )
        manager.appendContextEdit(
            history,
            ContextEditReplacement(ContextEditableContent.Text("edited history"))
        )
        session.steer("steering")

        // The first input append runs after the Agent has taken its startup snapshot.
        onAppend = {
            onAppend = null
            agent.setModel(liveModel)
            agent.setThinkingLevel(ModelThinkingLevel.HIGH)
        }
        session.prompt("new prompt")

        assertEquals(1, requests)
    }

    @Test
    fun `switching models updates the getter and patches only the model section`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val faux = FauxProvider()
        val next = faux.model.copy(id = "next", name = "Next Model")
        val requests = mutableListOf<TranscriptContext>()
        val agent = Agent(
            faux.model,
            streamFn = StreamFn { _, context, _ ->
                requests.add(context)
                flowOf(AssistantMessageEvent.Done(StopReason.STOP, fauxAssistant()))
            }
        )
        val manager = SessionManager.create(
            createTempDirectory("prompt-test").toFile(),
            ioDispatcher = dispatcher
        )
        val session = AgentSession(
            agent = agent,
            manager = manager,
            settingsManager = SettingsManager.inMemory(),
            modelRuntime = ModelRuntime(faux.models),
            loopDispatcher = dispatcher
        )

        session.prompt("first")
        val head = requests.single().messages.filterIsInstance<SystemMessage>().single()
        assertEquals(listOf("preamble", "tools", "rules", "model"), head.sections!!.keys.toList())
        assertEquals(session.systemPrompt, getCurrentSystemPrompt(requests.single().messages))

        session.setModel(next)
        val section = "<model>\nYou are powered by the model Next Model " +
            "(id: next, provider: ${next.provider}).\n</model>"
        assertTrue(session.systemPrompt.endsWith(section))
        assertEquals(
            listOf(head),
            manager.buildSessionContext().messages.filterIsInstance<SystemMessage>()
        )

        session.prompt("second")
        session.prompt("third")
        val systemMessages = requests[1].messages.filterIsInstance<SystemMessage>()
        assertEquals(2, systemMessages.size)
        assertEquals(head, systemMessages.first())
        val patch = systemMessages.last()
        assertEquals(mapOf("model" to section), patch.sections)
        assertTrue(patch.content.isEmpty())
        assertNull(patch.toolsAdded)
        assertNull(patch.toolsRemoved)
        assertEquals(systemMessages, requests[2].messages.filterIsInstance<SystemMessage>())
        assertEquals(
            session.systemPrompt,
            getCurrentSystemPrompt(manager.buildSessionContext().messages)
        )
    }

    @Test
    fun `a tool replacement during input persistence applies to the next declaration`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val arguments = JsonObject(emptyMap())
        val executed = mutableListOf<String>()
        fun tool(version: String): AgentTool = object : AgentTool {
            override val definition = Tool("lookup", version, arguments)
            override val label = "Lookup"

            override suspend fun execute(
                toolCallId: String,
                arguments: JsonObject,
                onUpdate: (AgentToolResult) -> Unit
            ): AgentToolResult {
                executed.add(version)
                return AgentToolResult(listOf(TextContent(version)))
            }
        }
        val original = tool("original")
        val replacement = tool("replacement")
        val declared = mutableListOf<String>()
        val agent = Agent(
            FauxProvider().model,
            streamFn = StreamFn { _, context, _ ->
                declared += getCurrentTools(context.messages).single().description
                val reply = if (declared.size == 1) {
                    fauxAssistant().copy(
                        stopReason = StopReason.TOOL_USE,
                        content = listOf(ToolCall("call", "lookup", arguments))
                    )
                } else {
                    fauxAssistant()
                }
                flowOf(AssistantMessageEvent.Done(reply.stopReason, reply))
            }
        )
        var onAppend: (() -> Unit)? = null
        var nextId = 0
        val manager = SessionManager.create(
            createTempDirectory("prompt-test").toFile(),
            ioDispatcher = dispatcher,
            entryIdFactory = {
                onAppend?.invoke()
                "e${nextId++}"
            }
        )
        val session = AgentSession(
            agent = agent,
            manager = manager,
            settingsManager = SettingsManager.inMemory(),
            tools = listOf(original),
            loopDispatcher = dispatcher
        )
        onAppend = {
            onAppend = null
            session.setActiveTool("lookup", replacement)
        }
        session.prompt("look it up")

        assertEquals(listOf("original", "replacement"), declared)
        assertEquals(listOf("original"), executed)
    }

    @Test
    fun `throws when prompting without configured auth`() = runTest {
        val faux = FauxProvider(configuredAuth = false)
        val session = AgentSession(
            agent = Agent(faux.model, streamFn = modelsStreamFn(faux.models)),
            manager = SessionManager.create(
                createTempDirectory("prompt-test").toFile(),
                ioDispatcher = Dispatchers.Unconfined
            ),
            settingsManager = SettingsManager.inMemory(),
            modelRuntime = ModelRuntime(faux.models)
        )

        val error = runCatching { session.prompt("hi") }.exceptionOrNull()
        assertEquals("No API key found for ${faux.model.provider}.", error?.message)
    }

    @Test
    fun `throws when a stored api key is incomplete`() = runTest {
        val faux = FauxProvider(configuredAuth = false)
        val store = InMemoryCredentialStore()
        store.modify(faux.model.provider) { ApiKeyCredential(key = "k") }
        val models = Models(
            listOf(
                Provider(
                    id = faux.model.provider,
                    name = faux.model.provider,
                    baseUrl = faux.model.baseUrl,
                    auth = testProviderAuth(
                        apiKey = testApiKeyAuth { _, credential ->
                            credential?.env?.get("ACCOUNT")?.let {
                                AuthResult(ModelAuth(apiKey = credential.key))
                            }
                        }
                    ),
                    models = listOf(faux.model),
                    apis = emptyMap()
                )
            ),
            credentials = store
        )
        val session = AgentSession(
            agent = Agent(faux.model, streamFn = modelsStreamFn(models)),
            manager = SessionManager.create(
                createTempDirectory("prompt-test").toFile(),
                ioDispatcher = Dispatchers.Unconfined
            ),
            settingsManager = SettingsManager.inMemory(),
            modelRuntime = ModelRuntime(models)
        )

        val error = runCatching { session.prompt("hi") }.exceptionOrNull()
        assertEquals("No API key found for ${faux.model.provider}.", error?.message)
    }

    @Test
    fun `configured auth presence short-circuits resolution`() = runTest {
        val faux = FauxProvider().apply { setResponses(fauxAssistant()) }
        var checks = 0
        val runtime = preflightRuntime(faux.model) { checks++ }.apply { refresh() }
        val session = AgentSession(
            agent = Agent(faux.model, streamFn = modelsStreamFn(faux.models)),
            manager = SessionManager.create(
                createTempDirectory("prompt-test").toFile(),
                ioDispatcher = Dispatchers.Unconfined
            ),
            settingsManager = SettingsManager.inMemory(),
            modelRuntime = runtime
        )

        session.prompt("hi")

        assertEquals(1, checks)
        assertEquals(3, session.state.value.messages.size)
    }

    @Test
    fun `prompt runs the loop off the caller dispatcher`() = runTest {
        val faux = FauxProvider().apply { setResponses(fauxAssistant()) }
        val callerThread = Thread.currentThread()
        val streamThread = CompletableDeferred<Thread>()
        val stream: Flow<AssistantMessageEvent> = flow {
            streamThread.complete(Thread.currentThread())
            emit(AssistantMessageEvent.Done(StopReason.STOP, fauxAssistant()))
        }
        val session = AgentSession(
            agent = Agent(faux.model, streamFn = StreamFn { _, _, _ -> stream }),
            manager = SessionManager.create(
                createTempDirectory("prompt-test").toFile(),
                ioDispatcher = Dispatchers.Unconfined
            ),
            settingsManager = SettingsManager.inMemory(),
            modelRuntime = ModelRuntime(faux.models)
        )

        session.prompt("hi")

        assertNotEquals(callerThread, streamThread.await())
        assertFalse(session.state.value.isStreaming)
    }

    /**
     * Buffered session events: a collector stuck mid-processing neither
     * blocks the prompt loop nor loses or reorders events relative to a
     * fast collector observing the same run.
     */
    @Test
    fun `slow collectors receive every session event in order without blocking the prompt`() =
        runTest {
            val faux = FauxProvider().apply { setResponses(fauxAssistant()) }
            val session = AgentSession(
                agent = Agent(faux.model, streamFn = modelsStreamFn(faux.models)),
                manager = SessionManager.create(
                    createTempDirectory("prompt-test").toFile(),
                    ioDispatcher = Dispatchers.Unconfined
                ),
                settingsManager = SettingsManager.inMemory(),
                modelRuntime = ModelRuntime(faux.models)
            )

            val fast = CopyOnWriteArrayList<AgentEvent>()
            val slow = CopyOnWriteArrayList<AgentEvent>()
            val gate = CompletableDeferred<Unit>()
            val slowDone = CompletableDeferred<Unit>()
            val fastCollector = launch { session.events.collect { fast.add(it) } }
            val slowCollector = launch {
                session.events.collect { event ->
                    slow.add(event)
                    if (event is AgentEvent.AgentStart) gate.await()
                    if (event is AgentEvent.AgentEnd) slowDone.complete(Unit)
                }
            }
            yield() // subscribe before the run starts

            session.prompt("hi")
            assertFalse(session.state.value.isStreaming)
            assertEquals(1, slow.size)

            gate.complete(Unit)
            slowDone.await()
            slowCollector.cancelAndJoin()
            fastCollector.cancelAndJoin()
            assertEquals(fast.map { it::class.simpleName }, slow.map { it::class.simpleName })
            assertFalse(fast.isEmpty())
        }

    @Test
    fun `prompt finishing auth during a run queues into it or rejects without a queue mode`() =
        runTest {
            for (streamingBehavior in listOf(StreamingBehavior.FOLLOW_UP, null)) {
                val faux = FauxProvider()
                val bothCheckingAuth = CompletableDeferred<Unit>()
                val releaseAuth = CompletableDeferred<Unit>()
                val releaseReply = CompletableDeferred<Unit>()
                var authChecks = 0
                var requests = 0
                val session = AgentSession(
                    agent = Agent(
                        faux.model,
                        streamFn = StreamFn { _, _, _ ->
                            flow {
                                if (++requests == 1) releaseReply.await()
                                emit(AssistantMessageEvent.Done(StopReason.STOP, fauxAssistant()))
                            }
                        }
                    ),
                    manager = SessionManager.create(
                        createTempDirectory("prompt-test").toFile(),
                        ioDispatcher = Dispatchers.Unconfined
                    ),
                    settingsManager = SettingsManager.inMemory(),
                    modelRuntime = preflightRuntime(faux.model) {
                        if (++authChecks == 2) bothCheckingAuth.complete(Unit)
                        releaseAuth.await()
                    },
                    loopDispatcher = StandardTestDispatcher(testScheduler)
                )
                val first = async { session.prompt("first") }
                // Catch inside this coroutine so rejection cannot cancel the winning run.
                val second = async { runCatching { session.prompt("second", streamingBehavior) } }
                bothCheckingAuth.await()
                // Auth reserves the tree against navigation, but pi has no active run to abort yet.
                assertTrue(session.isIdle)
                session.abort()
                assertFalse(first.isCompleted)
                assertFalse(second.isCompleted)
                releaseAuth.complete(Unit)
                val submitted = second.await()
                if (streamingBehavior == null) {
                    val error = submitted.exceptionOrNull()
                    assertTrue(error is SessionBusyException)
                    assertEquals(
                        "Agent is already processing. Specify streamingBehavior ('steer' or 'followUp') to queue the message.",
                        error?.message
                    )
                } else {
                    submitted.getOrThrow()
                    assertEquals(listOf("second"), session.getFollowUpMessages())
                }
                releaseReply.complete(Unit)
                first.await()

                val users = session.state.value.messages.filterIsInstance<UserMessage>()
                assertEquals(
                    if (streamingBehavior == null) listOf("first") else listOf("first", "second"),
                    users.map { contentText(it.content) }
                )
                assertEquals(users.size, requests)
                assertTrue(session.isIdle)
            }
        }

    private fun fauxAssistant() = AssistantMessage(
        content = listOf(TextContent("hello")),
        api = FauxProvider().model.api,
        provider = FauxProvider().model.provider,
        model = FauxProvider().model.id,
        stopReason = StopReason.STOP,
        timestamp = 42L
    )
}
