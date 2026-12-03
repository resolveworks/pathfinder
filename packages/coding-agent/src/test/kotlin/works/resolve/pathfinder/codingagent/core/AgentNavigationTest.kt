package works.resolve.pathfinder.codingagent.core

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlin.test.assertFailsWith
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import works.resolve.pathfinder.agent.Agent
import works.resolve.pathfinder.agent.StreamFn
import works.resolve.pathfinder.ai.AssistantMessage
import works.resolve.pathfinder.ai.AssistantMessageEvent
import works.resolve.pathfinder.ai.ChatApi
import works.resolve.pathfinder.ai.Model
import works.resolve.pathfinder.ai.Models
import works.resolve.pathfinder.ai.Provider
import works.resolve.pathfinder.ai.SimpleStreamOptions
import works.resolve.pathfinder.ai.StopReason
import works.resolve.pathfinder.ai.TextContent
import works.resolve.pathfinder.ai.TranscriptContext
import works.resolve.pathfinder.ai.Usage
import works.resolve.pathfinder.ai.UserMessage
import works.resolve.pathfinder.ai.testing.FakeClock
import works.resolve.pathfinder.ai.testing.fixedApiKeyAuth

class AgentNavigationTest {

    private val model = Model(
        id = "glm-4.6",
        name = "GLM",
        api = "openai-completions",
        provider = "zai",
        baseUrl = "https://example.invalid"
    )

    private val clock = FakeClock()

    private fun models(apis: Map<String, ChatApi> = emptyMap()): Models = Models(
        listOf(
            Provider(
                model.provider,
                model.provider,
                model.baseUrl,
                auth = fixedApiKeyAuth("faux-key"),
                models = listOf(model),
                apis = apis
            )
        )
    )

    private suspend fun newManager(beforeEntryId: () -> Unit = {}): SessionManager {
        var sessions = 0
        var entries = 0
        return SessionManager.create(
            dir = createTempDirectory("nav-test").toFile(),
            clock = clock,
            idFactory = { "sess-${sessions++}" },
            ioDispatcher = Dispatchers.Unconfined,
            entryIdFactory = {
                beforeEntryId()
                "e${entries++}"
            }
        )
    }

    /** user("hello") ← assistant("branch A") ← assistant("branch B"), leaf on B. */
    private suspend fun forkedSession(
        beforeEntryId: () -> Unit = {}
    ): Pair<SessionManager, String> {
        val manager = newManager(beforeEntryId)
        manager.appendMessage(UserMessage.ofText("hello"))
        clock.advanceMillis(1)
        manager.appendMessage(assistant("branch A"))
        val branchA = manager.getLeafId()!!
        clock.advanceMillis(1)
        manager.appendMessage(assistant("branch B"))
        return manager to branchA
    }

    /** The createAgentSession factory's restore step, for preloaded managers. */
    private fun restoredAgent(streamFn: StreamFn, manager: SessionManager): Agent =
        Agent(model = model, streamFn = streamFn).apply {
            val context = manager.buildSessionContext()
            if (context.messages.isNotEmpty()) replaceTranscript(context.messages)
        }

    private fun assistant(text: String) = AssistantMessage(
        content = listOf(TextContent(text)),
        api = model.api,
        provider = model.provider,
        model = model.id,
        stopReason = StopReason.STOP,
        usage = Usage()
    )

    private fun okStream(): Flow<AssistantMessageEvent> = flowOf(
        AssistantMessageEvent.Start(assistant("")),
        AssistantMessageEvent.Done(StopReason.STOP, assistant("ok"))
    )

    @Test
    fun `navigation moves the leaf without appending entries or requesting a model`() = runTest {
        val (manager, branchA) = forkedSession()
        val entries = manager.getEntries()
        val file = checkNotNull(manager.getSessionFile())
        val originalJsonl = file.readText()
        val api = object : ChatApi {
            override fun streamSimple(
                model: Model,
                context: TranscriptContext,
                options: SimpleStreamOptions
            ): Flow<AssistantMessageEvent> = error("Navigation must not call the provider")
        }
        val session = AgentSession(
            agent = restoredAgent(
                StreamFn { _, _, _ -> error("Navigation must not call the agent stream") },
                manager
            ),
            manager = manager,
            models = models(mapOf(model.api to api)),
            settingsManager = SettingsManager.inMemory(),
            hasConfiguredAuth = { error("Navigation must not check provider auth") }
        )

        val result = session.navigateTree(branchA)

        assertEquals(AgentSession.NavigationOutcome.NAVIGATED, result.outcome)
        assertFalse(result.cancelled)
        assertNull(result.editorText)
        assertEquals(branchA, manager.getLeafId())
        assertEquals(entries, manager.getEntries())
        assertEquals(originalJsonl, file.readText())
        assertEquals(
            entries.take(2).filterIsInstance<MessageEntry>().map { it.message },
            session.agent.state.value.messages
        )
    }

    @Test
    fun `navigation projects an existing Pi branch summary and export retains it`() = runTest {
        val (original, branchA) = forkedSession()
        val abandoned = checkNotNull(original.getLeafId())
        val file = checkNotNull(original.getSessionFile())
        file.appendText(
            """{"type":"branch_summary","id":"pi-summary","parentId":"$branchA",""" +
                """"fromId":"$abandoned","timestamp":"2026-01-01T00:00:00.000Z",""" +
                """"summary":"what we found"}""" + "\n"
        )
        val manager = SessionManager.open(file, clock, ioDispatcher = Dispatchers.Unconfined)
        val summary = manager.getEntry("pi-summary") as BranchSummaryEntry
        assertEquals(abandoned, summary.fromId)
        assertEquals(branchA, summary.parentId)
        manager.branch(abandoned)
        val session = AgentSession(
            agent = restoredAgent(StreamFn { _, _, _ -> error("Unexpected stream") }, manager),
            manager = manager,
            settingsManager = SettingsManager.inMemory()
        )

        val result = session.navigateTree(summary.id)
        assertEquals(AgentSession.NavigationOutcome.NAVIGATED, result.outcome)
        assertEquals(summary.id, manager.getLeafId())
        val messages = session.agent.state.value.messages
        val projectedSummary = UserMessage.ofText(
            BRANCH_SUMMARY_PREFIX + "what we found" + BRANCH_SUMMARY_SUFFIX,
            timestamp = summary.timestamp
        )
        assertEquals(
            manager.getBranch().filterIsInstance<MessageEntry>().map { it.message } +
                projectedSummary,
            messages
        )

        val exported =
            exportSessionToJsonl(manager, checkNotNull(file.parentFile), "exported.jsonl")
        val reloaded = SessionManager.open(exported, clock, ioDispatcher = Dispatchers.Unconfined)
        assertEquals(manager.getBranch(), reloaded.getEntries())
        assertEquals(messages, reloaded.buildSessionContext().messages)
    }

    @Test
    fun `navigating to the current leaf is a no-op`() = runTest {
        val (manager, _) = forkedSession()
        val session = AgentSession(
            agent = restoredAgent(StreamFn { _, _, _ -> flow { } }, manager),
            manager = manager,
            settingsManager = SettingsManager.inMemory()
        )

        val result = session.navigateTree(manager.getLeafId()!!)
        assertFalse(result.cancelled)
        assertEquals(AgentSession.NavigationOutcome.NO_OP, result.outcome)
        assertEquals(3, session.sessionManager.getEntries().size)
    }

    @Test
    fun `user-message leaf target re-edits the interrupted prompt`() = runTest {
        val manager = newManager()
        manager.appendMessage(UserMessage.ofText("hello"))
        val userEntryId = manager.getLeafId()!!
        val session = AgentSession(
            agent = restoredAgent(StreamFn { _, _, _ -> flow { } }, manager),
            manager = manager,
            settingsManager = SettingsManager.inMemory()
        )

        val result = session.navigateTree(userEntryId)

        assertFalse(result.cancelled)
        assertEquals(AgentSession.NavigationOutcome.RE_EDIT, result.outcome)
        assertEquals("hello", result.editorText)
        assertNull(session.sessionManager.getLeafId())
    }

    @Test
    fun `user-message target moves to its parent for re-editing`() = runTest {
        val (manager, _) = forkedSession()
        val parent = manager.getLeafId()
        val target = manager.appendMessage(UserMessage.ofText("selected prompt"))
        manager.appendMessage(assistant("abandoned reply"))
        val session = AgentSession(
            agent = restoredAgent(StreamFn { _, _, _ -> error("Unexpected stream") }, manager),
            manager = manager,
            settingsManager = SettingsManager.inMemory()
        )

        val result = session.navigateTree(target)

        assertEquals(AgentSession.NavigationOutcome.RE_EDIT, result.outcome)
        assertEquals("selected prompt", result.editorText)
        assertEquals(parent, session.sessionManager.getLeafId())
        assertEquals(3, session.agent.state.value.messages.size)
    }

    @Test
    fun `navigation is rejected while a prompt preflight is in flight`() = runTest {
        val (manager, branchA) = forkedSession()
        val preflightEntered = CompletableDeferred<Unit>()
        val releasePreflight = CompletableDeferred<Unit>()
        val session = AgentSession(
            agent = restoredAgent(StreamFn { _, _, _ -> okStream() }, manager),
            manager = manager,
            models = models(),
            settingsManager = SettingsManager.inMemory(
                Settings(retry = RetrySettings(enabled = false))
            ),
            hasConfiguredAuth = {
                preflightEntered.complete(Unit)
                releasePreflight.await()
                true
            }
        )

        val prompt = launch { session.prompt("racing prompt") }
        preflightEntered.await()
        val error = runCatching { session.navigateTree(branchA) }.exceptionOrNull()
        assertEquals(
            "Wait for the current response to finish before navigating the session tree.",
            (error as? IllegalStateException)?.message
        )

        releasePreflight.complete(Unit)
        prompt.join()
        // The reservation ends with the prompt; navigation then runs.
        assertEquals(
            AgentSession.NavigationOutcome.NAVIGATED,
            session.navigateTree(branchA).outcome
        )
    }

    /** Hold the write mutex so a navigation can suspend before it moves the leaf. */
    private suspend fun withBlockedTreeWrite(
        block: suspend CoroutineScope.(AgentSession, String) -> Unit
    ) = coroutineScope {
        val writeEntered = CompletableDeferred<Unit>()
        val releaseWrite = CountDownLatch(1)
        var blockAppend = false
        val (manager, target) = forkedSession {
            if (blockAppend) {
                writeEntered.complete(Unit)
                check(releaseWrite.await(10, TimeUnit.SECONDS)) { "Timed out holding tree write" }
            }
        }
        val session = AgentSession(
            agent = restoredAgent(StreamFn { _, _, _ -> error("Unexpected stream") }, manager),
            manager = manager,
            settingsManager = SettingsManager.inMemory()
        )
        blockAppend = true
        val writer = launch(Dispatchers.IO) { manager.appendModelChange(model.provider, model.id) }
        try {
            writeEntered.await()
            block(session, target)
        } finally {
            releaseWrite.countDown()
        }
        writer.join()
    }

    @Test
    fun `navigation holds admission and blocks idle until session abort`() = runTest {
        withBlockedTreeWrite { session, target ->
            val oldLeaf = session.sessionManager.getLeafId()
            val navigation =
                async(start = CoroutineStart.UNDISPATCHED) { session.navigateTree(target) }
            val idle = launch(start = CoroutineStart.UNDISPATCHED) { session.waitForIdle() }

            assertFalse(session.isIdle)
            assertFalse(idle.isCompleted)
            assertFailsWith<IllegalStateException> { session.navigateTree(target) }
            val rejectedPrompt = assertFailsWith<IllegalStateException> { session.prompt("raced") }
            assertEquals(
                "Cannot submit a prompt while compaction is in progress. " +
                    "Wait for compaction to finish and retry.",
                rejectedPrompt.message
            )

            session.abort()
            idle.join()
            val result = navigation.await()
            assertTrue(result.cancelled)
            assertTrue(result.aborted)
            assertTrue(session.isIdle)
            assertEquals(oldLeaf, session.sessionManager.getLeafId())
        }
    }

    @Test
    fun `manual compaction aborts suspended navigation before preparation`() = runTest {
        withBlockedTreeWrite { session, target ->
            val oldLeaf = session.sessionManager.getLeafId()
            val navigation =
                async(start = CoroutineStart.UNDISPATCHED) { session.navigateTree(target) }
            assertFalse(session.isIdle)

            val failure = assertFailsWith<IllegalStateException> { session.compact() }

            assertEquals(formatNoModelSelectedMessage(), failure.message)
            assertTrue(navigation.await().aborted)
            assertTrue(session.isIdle)
            assertEquals(oldLeaf, session.sessionManager.getLeafId())
        }
    }

    @Test
    fun `caller cancellation propagates and releases navigation ownership`() = runTest {
        withBlockedTreeWrite { session, target ->
            val oldLeaf = session.sessionManager.getLeafId()
            val navigation = launch(start = CoroutineStart.UNDISPATCHED) {
                assertFailsWith<CancellationException> { session.navigateTree(target) }
            }
            assertFalse(session.isIdle)

            navigation.cancelAndJoin()

            assertTrue(session.isIdle)
            assertEquals(oldLeaf, session.sessionManager.getLeafId())
        }
    }

    @Test
    fun `retirement aborts suspended navigation and rejects new navigation`() = runTest {
        withBlockedTreeWrite { session, target ->
            val oldLeaf = session.sessionManager.getLeafId()
            val navigation =
                async(start = CoroutineStart.UNDISPATCHED) { session.navigateTree(target) }
            assertFalse(session.isIdle)

            session.dispose()

            assertTrue(navigation.await().aborted)
            assertFailsWith<CancellationException> { session.navigateTree(target) }
            assertTrue(session.isIdle)
            assertEquals(oldLeaf, session.sessionManager.getLeafId())
        }
    }

    @Test
    fun `send and instant abort commits a complete resumable session file`() = runTest {
        // Flagship scenario: an aborted first turn persists a complete file
        // (the user message creates it, the empty aborted assistant appends).
        val dir = createTempDirectory("nav-test").toFile()
        val manager = SessionManager.create(dir, clock, ioDispatcher = Dispatchers.Unconfined)
        val streams = ArrayDeque<Flow<AssistantMessageEvent>>()
        val session = AgentSession(
            agent = Agent(
                model = model,
                streamOptions = SimpleStreamOptions(),
                streamFn = StreamFn { _, _, _ -> streams.removeFirst() }
            ).apply {
                replaceTranscript(manager.buildSessionContext().messages)
            },
            manager = manager,
            settingsManager = SettingsManager.inMemory()
        )

        // Instant abort: the committed empty-content assistant message with
        // stopReason "aborted" is appended to the file the user message created.
        streams.add(
            flow {
                emit(
                    AssistantMessageEvent.Done(
                        StopReason.ABORTED,
                        AssistantMessage(
                            content = emptyList(),
                            api = model.api,
                            provider = model.provider,
                            model = model.id,
                            stopReason = StopReason.ABORTED,
                            usage = Usage()
                        )
                    )
                )
            }
        )
        session.prompt("hello")

        val file = dir.listFiles { f: File -> f.name.endsWith(".jsonl") }!!.single()
        val reopened = SessionManager.open(file, clock, ioDispatcher = Dispatchers.Unconfined)
        assertEquals(manager.getSessionId(), reopened.getSessionId())
        val aborted = reopened.getEntries().last()
        val abortedMessage = (aborted as MessageEntry).message as AssistantMessage
        assertEquals(StopReason.ABORTED, abortedMessage.stopReason)
        assertTrue(abortedMessage.content.isEmpty())
        assertEquals(reopened.getLeafId(), aborted.id)
    }
}
