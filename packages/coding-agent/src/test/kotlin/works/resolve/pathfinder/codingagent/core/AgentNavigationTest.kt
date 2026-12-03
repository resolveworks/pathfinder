package works.resolve.pathfinder.codingagent.core

import java.io.File
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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
import works.resolve.pathfinder.codingagent.core.BranchSummaryEntry
import works.resolve.pathfinder.codingagent.core.MessageEntry
import works.resolve.pathfinder.codingagent.core.RetrySettings
import works.resolve.pathfinder.codingagent.core.SessionManager
import works.resolve.pathfinder.codingagent.core.compaction.BranchSummaryError
import works.resolve.pathfinder.codingagent.core.createBranchSummaryMessage

class AgentNavigationTest {

    private val model = Model(
        id = "glm-4.6",
        name = "GLM",
        api = "openai-completions",
        provider = "zai",
        baseUrl = "https://example.invalid"
    )

    private val clock = FakeClock()

    private class FauxApi : ChatApi {
        val responses = ArrayDeque<AssistantMessage>()
        val seenPrompts = java.util.concurrent.CopyOnWriteArrayList<String>()
        override fun streamSimple(
            model: Model,
            context: TranscriptContext,
            options: SimpleStreamOptions
        ): Flow<AssistantMessageEvent> = flow {
            seenPrompts.add(
                context.messages.mapNotNull { message ->
                    (message as? UserMessage)?.content?.singleOrNull()
                        ?.let { (it as? TextContent)?.text }
                }.joinToString("\n")
            )
            val response = responses.removeFirstOrNull() ?: error("No faux summary response queued")
            emit(AssistantMessageEvent.Done(response.stopReason, response))
        }
    }

    private suspend fun newManager(): SessionManager {
        var sessions = 0
        var entries = 0
        return SessionManager.create(
            dir = createTempDirectory("nav-test").toFile(),
            clock = clock,
            idFactory = { "sess-${sessions++}" },
            ioDispatcher = Dispatchers.Unconfined,
            entryIdFactory = { "e${entries++}" }
        )
    }

    /** user("hello") ← assistant("branch A") ← assistant("branch B"), leaf on B. */
    private suspend fun forkedSession(): Pair<SessionManager, String> {
        val manager = newManager()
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

    private fun summaryResponse(text: String) = AssistantMessage(
        content = listOf(TextContent(text)),
        api = model.api,
        provider = model.provider,
        model = model.id,
        stopReason = StopReason.STOP
    )

    private fun okStream(): Flow<AssistantMessageEvent> = flowOf(
        AssistantMessageEvent.Start(assistant("")),
        AssistantMessageEvent.Done(StopReason.STOP, assistant("ok"))
    )

    /**
     * user("hello") ← assistant(huge "branch A") ← assistant("branch B"),
     * leaf on B; the huge middle entry makes the branch-summary token
     * budget observable.
     */
    private suspend fun heavyForkedSession(): Pair<SessionManager, String> {
        val manager = newManager()
        manager.appendMessage(UserMessage.ofText("hello"))
        val user = manager.getLeafId()!!
        clock.advanceMillis(1)
        manager.appendMessage(assistant("branch A:" + "a".repeat(380_000)))
        clock.advanceMillis(1)
        manager.appendMessage(assistant("branch B"))
        return manager to user
    }

    @Test
    fun `branch summary reserveTokens comes from the branchSummary settings`() = runTest {
        // The default reserve fits the whole abandoned branch, while a
        // reserve leaving a ~10-token budget keeps only the trailing entry.
        val wide = model.copy(contextWindow = 128_000)
        val sessions = mutableListOf<String>()
        for (reserveTokens in listOf<Long?>(null, 127_990L)) {
            val api = FauxApi().apply { responses.add(summaryResponse("## Goal\nexplore")) }
            val models = Models(
                listOf(
                    Provider(
                        wide.provider,
                        wide.provider,
                        "https://faux.test",
                        auth = fixedApiKeyAuth("faux-key"),
                        models = listOf(wide),
                        apis = mapOf(wide.api to api)
                    )
                )
            )
            val (manager, userEntryId) = heavyForkedSession()
            val session = AgentSession(
                agent = Agent(model = wide, streamFn = StreamFn { _, _, _ -> flow { } }).apply {
                    replaceTranscript(manager.buildSessionContext().messages)
                },
                manager = manager,
                models = models,
                settingsManager = SettingsManager.inMemory(
                    Settings(
                        retry = RetrySettings(enabled = false),
                        branchSummary = reserveTokens?.let {
                            BranchSummarySettings(reserveTokens = it)
                        }
                    )
                )
            )

            val result = session.navigateTree(
                userEntryId,
                AgentSession.NavigateTreeOptions(summarize = true)
            )
            assertNotNull(result.summaryEntry)
            sessions.add(api.seenPrompts.single())
        }

        assertTrue("branch A" in sessions[0])
        assertTrue("branch B" in sessions[0])
        assertTrue("branch B" in sessions[1])
        assertTrue(
            "the settings-derived reserve truncates the summarized range",
            "branch A" !in sessions[1]
        )
    }

    @Test
    fun `navigation with summarize appends a branch summary on the target`() = runTest {
        val api = FauxApi().apply { responses.add(summaryResponse("## Goal\nexplore")) }
        val models = Models(
            listOf(
                Provider(
                    model.provider,
                    model.provider,
                    "https://faux.test",
                    auth = fixedApiKeyAuth("faux-key"),
                    models = listOf(model),
                    apis = mapOf(model.api to api)
                )
            )
        )
        val (manager, branchA) = forkedSession()
        val oldLeaf = manager.getLeafId()
        val session = AgentSession(
            agent = restoredAgent(StreamFn { _, _, _ -> flow { } }, manager),
            manager = manager,
            models = models,
            settingsManager = SettingsManager.inMemory(
                Settings(retry = RetrySettings(enabled = false))
            )
        )

        val result = session.navigateTree(
            branchA,
            AgentSession.NavigateTreeOptions(summarize = true)
        )

        assertNull(result.editorText)
        assertTrue(!result.cancelled)
        val summary = result.summaryEntry
        assertNotNull(summary)

        assertEquals(branchA, summary!!.parentId)
        assertEquals(oldLeaf, summary.fromId)
        assertTrue(summary.summary.contains("## Goal"))
        assertEquals(summary.id, session.sessionManager.getLeafId())
        assertTrue("branch B" in api.seenPrompts.single())
        assertTrue("branch A" !in api.seenPrompts.single())

        val context = buildSessionContext(session.sessionManager.getBranch()).messages
        val projected =
            createBranchSummaryMessage(summary.summary, summary.fromId, summary.timestamp)
        val projectedContent = (projected as UserMessage).content
        assertTrue(
            context.any { msg ->
                msg is UserMessage && msg.content == projectedContent
            }
        )
        assertTrue(
            context.none { msg ->
                msg is AssistantMessage &&
                    msg.content.any { c -> c is TextContent && c.text == "branch B" }
            }
        )
    }

    @Test
    fun `navigation without summarize moves the leaf`() = runTest {
        val (manager, branchA) = forkedSession()
        val session = AgentSession(
            agent = restoredAgent(StreamFn { _, _, _ -> flow { } }, manager),
            manager = manager,
            settingsManager = SettingsManager.inMemory(
                Settings(retry = RetrySettings(enabled = false))
            )
        )

        val result = session.navigateTree(branchA)

        assertNull(result.summaryEntry)
        assertEquals(branchA, session.sessionManager.getLeafId())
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
        assertTrue(!result.cancelled)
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

        assertTrue(!result.cancelled)
        assertEquals(AgentSession.NavigationOutcome.RE_EDIT, result.outcome)
        assertEquals("hello", result.editorText)
        assertNull(session.sessionManager.getLeafId())
    }

    @Test
    fun `summarizing a user target includes the selected prompt even at the root`() = runTest {
        val api = FauxApi()
        val models = Models(
            listOf(
                Provider(
                    model.provider,
                    model.provider,
                    "https://faux.test",
                    auth = fixedApiKeyAuth("faux-key"),
                    models = listOf(model),
                    apis = mapOf(model.api to api)
                )
            )
        )
        for (rootTarget in listOf(false, true)) {
            api.responses.add(summaryResponse("summary"))
            val manager = newManager()
            val parentId = if (rootTarget) {
                null
            } else {
                manager.appendMessage(UserMessage.ofText("retained greeting"))
                manager.appendMessage(assistant("retained reply"))
            }
            val target = manager.appendMessage(UserMessage.ofText("selected prompt"))
            val oldLeafId = manager.appendMessage(assistant("abandoned reply"))
            val session = AgentSession(
                agent = restoredAgent(StreamFn { _, _, _ -> flow { } }, manager),
                manager = manager,
                models = models,
                settingsManager = SettingsManager.inMemory()
            )

            val result = session.navigateTree(
                target,
                AgentSession.NavigateTreeOptions(summarize = true)
            )

            assertEquals(AgentSession.NavigationOutcome.RE_EDIT, result.outcome)
            assertEquals("selected prompt", result.editorText)
            assertNotNull(result.summaryEntry)
            assertEquals(parentId, result.summaryEntry!!.parentId)
            assertEquals(oldLeafId, result.summaryEntry.fromId)
            val prompt = api.seenPrompts.last()
            assertTrue("[User]: selected prompt" in prompt)
            assertTrue("[Assistant]: abandoned reply" in prompt)
            assertTrue("retained" !in prompt)
        }
    }

    @Test
    fun `user-message target re-edits and returns the editor text`() = runTest {
        val (manager, _) = forkedSession()
        val session = AgentSession(
            agent = restoredAgent(StreamFn { _, _, _ -> flow { } }, manager),
            manager = manager,
            settingsManager = SettingsManager.inMemory()
        )

        val userEntryId = manager.getEntries().first { it.parentId == null }.id
        val result = session.navigateTree(userEntryId)

        assertEquals("hello", result.editorText)
        assertNull(session.sessionManager.getLeafId())
    }

    @Test
    fun `summarize without a provider stack is rejected`() = runTest {
        val (manager, branchA) = forkedSession()
        val session = AgentSession(
            agent = restoredAgent(StreamFn { _, _, _ -> flow { } }, manager),
            manager = manager,
            settingsManager = SettingsManager.inMemory()
        )
        try {
            session.navigateTree(branchA, AgentSession.NavigateTreeOptions(summarize = true))
            throw AssertionError("expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertEquals("No model available for summarization", e.message)
        }
    }

    @Test
    fun `failing summarization leaves the tree untouched`() = runTest {
        val api = FauxApi().apply {
            responses.add(
                AssistantMessage(
                    content = emptyList(),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    stopReason = StopReason.ERROR,
                    errorMessage = "provider down"
                )
            )
        }
        val models = Models(
            listOf(
                Provider(
                    model.provider,
                    model.provider,
                    "https://faux.test",
                    auth = fixedApiKeyAuth("faux-key"),
                    models = listOf(model),
                    apis = mapOf(model.api to api)
                )
            )
        )
        val (manager, branchA) = forkedSession()
        val oldLeaf = manager.getLeafId()
        val session = AgentSession(
            agent = restoredAgent(StreamFn { _, _, _ -> flow { } }, manager),
            manager = manager,
            models = models,
            settingsManager = SettingsManager.inMemory(
                Settings(retry = RetrySettings(enabled = false))
            )
        )

        try {
            session.navigateTree(branchA, AgentSession.NavigateTreeOptions(summarize = true))
            throw AssertionError("expected failure")
        } catch (e: BranchSummaryError) {
            assertEquals(
                "provider down",
                e.message?.substringAfter("Branch summarization failed: ")
            )
        }
        assertTrue(session.sessionManager.getEntries().none { it is BranchSummaryEntry })
        assertEquals(oldLeaf, session.sessionManager.getLeafId())
    }

    @Test
    fun `navigation is rejected while a prompt preflight is in flight`() = runTest {
        val (manager, branchA) = forkedSession()
        val preflightEntered = CompletableDeferred<Unit>()
        val releasePreflight = CompletableDeferred<Unit>()
        val session = AgentSession(
            agent = restoredAgent(StreamFn { _, _, _ -> okStream() }, manager),
            manager = manager,
            models = Models(
                listOf(
                    Provider(
                        model.provider,
                        model.provider,
                        "https://faux.test",
                        auth = fixedApiKeyAuth("faux-key"),
                        models = listOf(model),
                        apis = emptyMap()
                    )
                )
            ),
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
