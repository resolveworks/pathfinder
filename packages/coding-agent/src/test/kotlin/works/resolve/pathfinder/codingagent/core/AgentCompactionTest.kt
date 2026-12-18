package works.resolve.pathfinder.codingagent.core

import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import works.resolve.pathfinder.agent.Agent
import works.resolve.pathfinder.agent.AgentEvent
import works.resolve.pathfinder.agent.StreamFn
import works.resolve.pathfinder.ai.AssistantMessage
import works.resolve.pathfinder.ai.AssistantMessageEvent
import works.resolve.pathfinder.ai.ChatApi
import works.resolve.pathfinder.ai.Model
import works.resolve.pathfinder.ai.Models
import works.resolve.pathfinder.ai.Provider
import works.resolve.pathfinder.ai.SimpleStreamOptions
import works.resolve.pathfinder.ai.StopReason
import works.resolve.pathfinder.ai.SystemMessage
import works.resolve.pathfinder.ai.TextContent
import works.resolve.pathfinder.ai.ToolCall
import works.resolve.pathfinder.ai.ToolResultMessage
import works.resolve.pathfinder.ai.TranscriptContext
import works.resolve.pathfinder.ai.Usage
import works.resolve.pathfinder.ai.UserMessage
import works.resolve.pathfinder.ai.testing.fixedApiKeyAuth
import works.resolve.pathfinder.codingagent.core.CompactionEntry
import works.resolve.pathfinder.codingagent.core.CompactionSettings
import works.resolve.pathfinder.codingagent.core.ContextEditEntry
import works.resolve.pathfinder.codingagent.core.RetrySettings
import works.resolve.pathfinder.codingagent.core.SessionManager
import works.resolve.pathfinder.codingagent.core.createCompactionSummaryMessage

class AgentCompactionTest {

    private val longPrompt = "x".repeat(60_000)

    private val model = Model(
        id = "glm-4.6",
        name = "GLM",
        api = "openai-completions",
        provider = "zai",
        baseUrl = "https://example.invalid",
        contextWindow = 200_000,
        maxTokens = 8_192
    )

    private fun assistant(
        text: String = "hello",
        stopReason: StopReason = StopReason.STOP,
        errorMessage: String? = null,
        usage: Usage = Usage(),
        timestamp: Long = System.currentTimeMillis(),
        provider: String = model.provider,
        modelId: String = model.id
    ) = AssistantMessage(
        content = if (text.isEmpty()) emptyList() else listOf(TextContent(text)),
        api = model.api,
        provider = provider,
        model = modelId,
        stopReason = stopReason,
        errorMessage = errorMessage,
        usage = usage,
        timestamp = timestamp
    )

    private class FauxApi : ChatApi {
        val responses = ArrayDeque<AssistantMessage>()
        var gate: CompletableDeferred<Unit>? = null

        override fun streamSimple(
            model: Model,
            context: TranscriptContext,
            options: SimpleStreamOptions
        ): Flow<AssistantMessageEvent> = flow {
            gate?.await()
            val response = responses.removeFirstOrNull()
                ?: error("No faux summary response queued")
            if (response.stopReason == StopReason.ERROR ||
                response.stopReason == StopReason.ABORTED
            ) {
                emit(AssistantMessageEvent.Error(response.stopReason, response))
            } else {
                emit(AssistantMessageEvent.Done(response.stopReason, response))
            }
        }
    }

    private fun fauxModels(): Pair<FauxApi, Models> {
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
        return api to models
    }

    /**
     * A session pre-seeded with one large prior exchange so the cut lands
     * on each prompt's user message with a non-empty summarize range.
     */
    private suspend fun seededManager(): SessionManager {
        val manager = SessionManager.create(
            createTempDirectory("compaction-test").toFile(),
            ioDispatcher = kotlinx.coroutines.Dispatchers.Unconfined
        )
        manager.appendMessage(UserMessage.ofText(longPrompt))
        manager.appendMessage(assistant("prior turn"))
        return manager
    }

    private class ScriptedStreams {
        val streams = ArrayDeque<Flow<AssistantMessageEvent>>()
        val seenContexts = CopyOnWriteArrayList<List<works.resolve.pathfinder.ai.Message>>()
        val streamFn = StreamFn { _, context, _ ->
            seenContexts.add(context.messages)
            streams.removeFirstOrNull() ?: flow { awaitCancellation() }
        }
    }

    private suspend fun session(
        streams: ScriptedStreams,
        models: Models?,
        // The synthetic prompts are large so the cut lands on the user
        // message with a non-empty summarize range; pi returns no
        // preparation when nothing would be summarized.
        compactionSettings: CompactionSettings =
            CompactionSettings(enabled = true, reserveTokens = 16_384, keepRecentTokens = 10_000),
        retrySettings: RetrySettings = RetrySettings(enabled = false),
        sleep: suspend (Long) -> Unit = { }
    ): AgentSession {
        // The createAgentSession factory's restore step, for the preloaded
        // manager (pi: the factory restores the transcript into the agent).
        val manager = seededManager()
        return AgentSession(
            agent = Agent(model = model, streamFn = streams.streamFn).apply {
                replaceTranscript(manager.buildSessionContext().messages)
            },
            manager = manager,
            settingsManager = SettingsManager.inMemory(
                Settings(retry = retrySettings, compaction = compactionSettings)
            ),
            modelRuntime = models?.let(::ModelRuntime),
            sleep = sleep
        )
    }

    private suspend fun collectEvents(agent: AgentSession): MutableList<AgentEvent> =
        kotlinx.coroutines.coroutineScope {
            val events = mutableListOf<AgentEvent>()
            val collector = launch { agent.events.toList(events) }
            yield()
            agent.prompt(longPrompt)
            collector.cancelAndJoin()
            events
        }

    private suspend fun eventsWhile(
        agent: AgentSession,
        block: suspend () -> Unit
    ): MutableList<AgentEvent> = kotlinx.coroutines.coroutineScope {
        val events = mutableListOf<AgentEvent>()
        val collector = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            agent.events.toList(events)
        }
        block()
        yield()
        collector.cancelAndJoin()
        events
    }

    private suspend fun sessionWithManager(
        manager: SessionManager,
        models: Models,
        streams: ScriptedStreams,
        compactionSettings: CompactionSettings
    ): AgentSession = AgentSession(
        agent = Agent(model = model, streamFn = streams.streamFn).apply {
            replaceTranscript(manager.buildSessionContext().messages)
        },
        manager = manager,
        settingsManager = SettingsManager.inMemory(
            Settings(
                retry = RetrySettings(enabled = false),
                compaction = compactionSettings
            )
        ),
        modelRuntime = ModelRuntime(models)
    )

    @Test
    fun `threshold usage triggers compaction, rebuild, and a full end event`() = runTest {
        val (api, models) = fauxModels()
        val streams = ScriptedStreams().apply {
            streams.add(
                flowOf(
                    AssistantMessageEvent.Start(assistant("")),
                    AssistantMessageEvent.Done(
                        StopReason.STOP,
                        assistant(
                            "long",
                            usage = Usage(input = 190_000, output = 10, totalTokens = 190_010)
                        )
                    )
                )
            )
        }
        api.responses.add(
            assistant("SUMMARY", usage = Usage(input = 100, output = 50, totalTokens = 150))
        )
        val agent = session(streams, models)

        val events = collectEvents(agent)

        val start = events.filterIsInstance<AgentEvent.CompactionStart>().single()
        assertEquals(AgentEvent.CompactionReason.THRESHOLD, start.reason)
        val end = events.filterIsInstance<AgentEvent.CompactionEnd>().single()
        assertEquals(AgentEvent.CompactionReason.THRESHOLD, end.reason)
        assertFalse(end.aborted)
        assertFalse(end.willRetry)
        assertNull(end.errorMessage)
        val result = end.result!!
        assertEquals("SUMMARY", result.summary)
        assertEquals(190_010, result.tokensBefore)
        assertTrue(result.estimatedTokensAfter < result.tokensBefore)
        assertEquals(150, result.usage!!.totalTokens)

        assertEquals(1, streams.seenContexts.size)
        val entries = agent.sessionManager.getBranch()
        val compaction = entries.last() as CompactionEntry
        assertEquals("SUMMARY", compaction.summary)
        assertEquals(
            agent.sessionManager.getEntries()[3].id,
            compaction.firstKeptEntryId
        )
        val rebuilt = agent.state.value.messages
        // Replayed system message + summary message + the kept entries
        // (prompt user + assistant).
        assertEquals(4, rebuilt.size)
        val replay = rebuilt.first() as SystemMessage
        assertEquals(compaction.systemMessage, replay)
        val summaryMessage = rebuilt[1] as UserMessage
        val sourced = agent.getLiveTranscript().messages
        assertEquals(rebuilt, sourced.map { it.message })
        assertEquals(
            listOf(compaction.id, compaction.id, compaction.firstKeptEntryId, compaction.parentId),
            sourced.map { it.sourceEntryId }
        )
        assertEquals(
            createCompactionSummaryMessage(
                "SUMMARY",
                compaction.tokensBefore,
                summaryMessage.timestamp
            ),
            summaryMessage
        )
    }

    @Test
    fun `threshold estimate path compacts on zero-usage error responses`() = runTest {
        val (api, models) = fauxModels()
        val bigTail = "x".repeat(900_000) // estimate ≫ threshold without usage (chars/4 heuristic)
        val streams = ScriptedStreams().apply {
            streams.add(
                flowOf(
                    AssistantMessageEvent.Error(
                        StopReason.ERROR,
                        assistant("", StopReason.ERROR, "boom")
                    )
                )
            )
        }
        // Previous assistant with huge text gives a pure-size estimate.
        val seed = SessionManager.create(
            createTempDirectory("compaction-test").toFile(),
            ioDispatcher = kotlinx.coroutines.Dispatchers.Unconfined
        )
        seed.appendMessage(UserMessage.ofText("hi", 1L))
        seed.appendMessage(assistant(bigTail, timestamp = 2L))
        api.responses.add(assistant("SUMMARY"))
        val agent = AgentSession(
            agent = Agent(model = model, streamFn = streams.streamFn).apply {
                replaceTranscript(seed.buildSessionContext().messages)
            },
            manager = seed,
            settingsManager = SettingsManager.inMemory(
                Settings(retry = RetrySettings(enabled = false))
            ),
            modelRuntime = ModelRuntime(models)
        )

        val events = collectEvents(agent)

        assertEquals(
            AgentEvent.CompactionReason.THRESHOLD,
            events.filterIsInstance<AgentEvent.CompactionStart>().single().reason
        )
        assertTrue(events.filterIsInstance<AgentEvent.CompactionEnd>().single().result != null)
    }

    @Test
    fun `disabled compaction settings never compact`() = runTest {
        val streams = ScriptedStreams().apply {
            streams.add(
                flowOf(
                    AssistantMessageEvent.Done(
                        StopReason.STOP,
                        assistant(
                            "long",
                            usage = Usage(input = 190_000, output = 10, totalTokens = 190_010)
                        )
                    )
                )
            )
        }
        val agent =
            session(
                streams,
                null,
                CompactionSettings(
                    enabled = false,
                    reserveTokens = 16_384,
                    keepRecentTokens = 20_000
                )
            )

        val events = collectEvents(agent)

        assertTrue(events.filterIsInstance<AgentEvent.CompactionStart>().isEmpty())
        assertTrue(events.filterIsInstance<AgentEvent.CompactionEnd>().isEmpty())
    }

    private fun overflowError() =
        assistant("", StopReason.ERROR, "prompt is too long: 300000 tokens > 200000 maximum")

    @Test
    fun `overflow error compacts once and retries the turn, second overflow fails without looping`() =
        runTest {
            val (api, models) = fauxModels()
            val streams = ScriptedStreams().apply {
                streams.add(flowOf(AssistantMessageEvent.Error(StopReason.ERROR, overflowError())))
                // The retried turn overflows again: recovery must give up. The
                // message is created lazily with an explicitly post-compaction
                // timestamp so the pre-compaction-boundary guard cannot swallow
                // it when wall-clock and the appended entry share a millisecond.
                streams.add(
                    flow {
                        emit(
                            AssistantMessageEvent.Error(
                                StopReason.ERROR,
                                overflowError().copy(
                                    timestamp = System.currentTimeMillis() + 10_000
                                )
                            )
                        )
                    }
                )
            }
            // Recovery advances past the omitted attempt, splitting the turn:
            // history and turn-prefix summaries are separate requests.
            api.responses.add(assistant("SUMMARY"))
            api.responses.add(assistant("PREFIX"))
            val agent = session(streams, models)

            val events = collectEvents(agent)
            val ends = events.filterIsInstance<AgentEvent.CompactionEnd>()
            assertEquals(2, ends.size)
            val recovery = ends[0]
            assertEquals(AgentEvent.CompactionReason.OVERFLOW, recovery.reason)
            assertTrue(recovery.willRetry)
            assertFalse(recovery.aborted)
            assertNotNull(recovery.result)
            val failure = ends[1]
            assertEquals(AgentEvent.CompactionReason.OVERFLOW, failure.reason)
            assertFalse(failure.willRetry)
            assertFalse(failure.aborted)
            assertNull(failure.result)
            assertEquals(
                "Context overflow recovery failed after one compact-and-retry attempt. " +
                    "Try reducing context or switching to a larger-context model.",
                failure.errorMessage
            )
            assertEquals(2, streams.seenContexts.size)
            // The first overflow error is removed before the retry; the second stays as
            // the final message.
            val last = agent.state.value.messages.last() as AssistantMessage
            assertEquals(overflowError().errorMessage, last.errorMessage)
        }

    @Test
    fun `overflow retry strips the restored trailing error after the rebuild`() = runTest {
        val (api, models) = fauxModels()
        val streams = ScriptedStreams().apply {
            streams.add(flowOf(AssistantMessageEvent.Error(StopReason.ERROR, overflowError())))
            streams.add(
                flowOf(
                    AssistantMessageEvent.Start(assistant("")),
                    AssistantMessageEvent.Done(StopReason.STOP, assistant("recovered"))
                )
            )
        }
        api.responses.add(assistant("SUMMARY"))
        api.responses.add(assistant("PREFIX"))
        val agent = session(streams, models)

        val events = collectEvents(agent)

        val end = events.filterIsInstance<AgentEvent.CompactionEnd>().single()
        assertTrue(end.willRetry)
        val last = agent.state.value.messages.last() as AssistantMessage
        assertEquals("recovered", (last.content.single() as TextContent).text)
        // The overflow error was removed twice: pre-compaction and post-rebuild.
        val retryContext = streams.seenContexts[1]
        assertFalse(
            retryContext.any { it is AssistantMessage && it.stopReason == StopReason.ERROR }
        )
    }

    @Test
    fun `recoverable length stop triggers overflow recovery with willRetry`() = runTest {
        val (api, models) = fauxModels()
        val streams = ScriptedStreams().apply {
            streams.add(
                flowOf(
                    AssistantMessageEvent.Done(
                        StopReason.LENGTH,
                        assistant(
                            "partial",
                            stopReason = StopReason.LENGTH,
                            usage = Usage(input = 100, output = 16)
                        )
                    )
                )
            )
            streams.add(flowOf(AssistantMessageEvent.Done(StopReason.STOP, assistant("full"))))
        }
        api.responses.add(assistant("SUMMARY"))
        api.responses.add(assistant("PREFIX"))
        val agent = session(streams, models)

        val events = collectEvents(agent)

        val end = events.filterIsInstance<AgentEvent.CompactionEnd>().single()
        assertEquals(AgentEvent.CompactionReason.OVERFLOW, end.reason)
        assertTrue(end.willRetry)
        assertEquals(2, streams.seenContexts.size)
    }

    @Test
    fun `does not compact from usage belonging to a boundary-omitted assistant`() = runTest {
        val (api, models) = fauxModels()
        val manager = SessionManager.create(
            createTempDirectory("omitted-usage-test").toFile(),
            ioDispatcher = kotlinx.coroutines.Dispatchers.Unconfined
        )
        manager.appendMessage(UserMessage.ofText("small prompt"))
        val response = assistant(
            "short response",
            usage = Usage(input = 195_000, output = 1, totalTokens = 195_001)
        )
        val responseId = manager.appendMessage(response)
        manager.appendContextEdit(responseId, null)
        val session = sessionWithManager(
            manager,
            models,
            ScriptedStreams(),
            CompactionSettings(enabled = true, reserveTokens = 10_000, keepRecentTokens = 1)
        )

        val events = eventsWhile(session) { session.checkCompaction(response) }

        assertTrue(events.filterIsInstance<AgentEvent.CompactionStart>().isEmpty())
        assertEquals(0, api.responses.size)
    }

    @Test
    fun `does not trigger successful-response overflow from usage captured before a boundary edit`() =
        runTest {
            val (api, models) = fauxModels()
            val manager = SessionManager.create(
                createTempDirectory("post-edit-overflow-test").toFile(),
                ioDispatcher = kotlinx.coroutines.Dispatchers.Unconfined
            )
            val userId = manager.appendMessage(
                UserMessage.ofText("large input that is later omitted")
            )
            val response = assistant(
                "done",
                usage = Usage(input = 250_000, output = 1, totalTokens = 250_001)
            )
            manager.appendMessage(response)
            manager.appendContextEdit(userId, null)
            val session = sessionWithManager(
                manager,
                models,
                ScriptedStreams(),
                CompactionSettings(enabled = true, reserveTokens = 0, keepRecentTokens = 1)
            )

            val events = eventsWhile(session) { session.checkCompaction(response) }

            assertTrue(events.filterIsInstance<AgentEvent.CompactionStart>().isEmpty())
            assertEquals(0, api.responses.size)
        }

    @Test
    fun `omits a recoverable projected replacement by its source entry ID`() = runTest {
        val (api, models) = fauxModels()
        val manager = SessionManager.create(
            createTempDirectory("projected-replacement-test").toFile(),
            ioDispatcher = kotlinx.coroutines.Dispatchers.Unconfined
        )
        manager.appendMessage(UserMessage.ofText("x".repeat(5_000)))
        val partial = assistant(
            "original partial",
            stopReason = StopReason.LENGTH,
            usage = Usage(input = 100, output = 16)
        )
        val partialId = manager.appendMessage(partial)
        manager.appendContextEdit(
            partialId,
            ContextEditReplacement(ContextEditableContent.Text("edited partial"))
        )
        api.responses.add(assistant("SUMMARY"))
        val session = sessionWithManager(
            manager,
            models,
            ScriptedStreams(),
            CompactionSettings(enabled = true, reserveTokens = 0, keepRecentTokens = 1)
        )

        val events = eventsWhile(session) { session.checkCompaction(partial) }

        assertEquals(
            AgentEvent.CompactionReason.OVERFLOW,
            events.filterIsInstance<AgentEvent.CompactionStart>().single().reason
        )
        val latestEdit = manager.getBranch()
            .filterIsInstance<ContextEditEntry>()
            .last { it.targetId == partialId }
        assertNull(latestEdit.replacement)
    }

    @Test
    fun `recovers an explicit overflow error after a retained boundary replacement`() = runTest {
        val (api, models) = fauxModels()
        val manager = SessionManager.create(
            createTempDirectory("retained-overflow-test").toFile(),
            ioDispatcher = kotlinx.coroutines.Dispatchers.Unconfined
        )
        manager.appendMessage(UserMessage.ofText("x".repeat(5_000)))
        val overflow = assistant(
            "",
            stopReason = StopReason.ERROR,
            errorMessage = "prompt is too long",
            usage = Usage(input = 100, output = 0)
        )
        val overflowId = manager.appendMessage(overflow)
        manager.appendContextEdit(
            overflowId,
            ContextEditReplacement(ContextEditableContent.Text("retained error"))
        )
        api.responses.add(assistant("SUMMARY"))
        val session = sessionWithManager(
            manager,
            models,
            ScriptedStreams(),
            CompactionSettings(enabled = true, reserveTokens = 0, keepRecentTokens = 1)
        )

        val events = eventsWhile(session) { session.checkCompaction(overflow) }

        val start = events.filterIsInstance<AgentEvent.CompactionStart>().single()
        assertEquals(AgentEvent.CompactionReason.OVERFLOW, start.reason)
        assertTrue(events.filterIsInstance<AgentEvent.CompactionEnd>().single().willRetry)
        val latestEdit = manager.getBranch()
            .filterIsInstance<ContextEditEntry>()
            .last { it.targetId == overflowId }
        assertNull(latestEdit.replacement)
    }

    @Test
    fun `resumed length stop recovery omits the truncated call and its tool result`() = runTest {
        val (api, models) = fauxModels()
        val manager = SessionManager.create(
            createTempDirectory("recovery-omit-test").toFile(),
            ioDispatcher = kotlinx.coroutines.Dispatchers.Unconfined
        )
        manager.appendMessage(UserMessage.ofText(longPrompt))
        manager.appendMessage(assistant("prior turn"))
        manager.appendMessage(UserMessage.ofText("check status"))
        val truncated = AssistantMessage(
            content = listOf(ToolCall("call_truncated", "bash", JsonObject(emptyMap()))),
            api = model.api,
            provider = model.provider,
            model = model.id,
            stopReason = StopReason.LENGTH,
            usage = Usage(input = 100, output = 16),
            timestamp = System.currentTimeMillis()
        )
        manager.appendMessage(truncated)
        manager.appendMessage(
            ToolResultMessage(
                toolCallId = "call_truncated",
                toolName = "bash",
                content = listOf(TextContent("Not executed: output token limit reached.")),
                isError = true,
                timestamp = System.currentTimeMillis()
            )
        )
        val streams = ScriptedStreams().apply {
            streams.add(flowOf(AssistantMessageEvent.Done(StopReason.STOP, assistant("done"))))
        }
        api.responses.add(assistant("SUMMARY"))
        val session = AgentSession(
            agent = Agent(model = model, streamFn = streams.streamFn).apply {
                replaceTranscript(manager.buildSessionContext().messages)
            },
            manager = manager,
            settingsManager = SettingsManager.inMemory(
                Settings(
                    retry = RetrySettings(enabled = false),
                    compaction = CompactionSettings(
                        enabled = true,
                        reserveTokens = 16_384,
                        keepRecentTokens = 10_000
                    )
                )
            ),
            modelRuntime = ModelRuntime(models)
        )

        session.prompt("continue")

        val requestMessages = streams.seenContexts.single()
        assertFalse(requestMessages.any { it is ToolResultMessage })
        assertFalse(
            requestMessages.any {
                it is AssistantMessage && it.stopReason == StopReason.LENGTH
            }
        )
    }

    @Test
    fun `recovery omits the edited tool pair on the selected branch even when projections compare equal`() =
        runTest {
            val (api, models) = fauxModels()
            val manager = SessionManager.create(
                createTempDirectory("recovery-branch-test").toFile(),
                ioDispatcher = kotlinx.coroutines.Dispatchers.Unconfined
            )
            val userId = manager.appendMessage(UserMessage.ofText(longPrompt))
            val truncated = assistant(
                "",
                stopReason = StopReason.LENGTH,
                usage = Usage(input = 100, output = 16)
            ).copy(content = listOf(ToolCall("call_truncated", "bash", JsonObject(emptyMap()))))
            val result = ToolResultMessage(
                toolCallId = "call_truncated",
                toolName = "bash",
                content = listOf(TextContent("Not executed: output token limit reached.")),
                isError = true,
                timestamp = truncated.timestamp
            )
            suspend fun appendAttempt(attempt: AssistantMessage): Pair<String, String> {
                val attemptId = manager.appendMessage(attempt)
                val resultId = manager.appendMessage(result.copy())
                // Content edits create distinct projected objects without changing their values.
                manager.appendContextEdit(
                    attemptId,
                    ContextEditReplacement(ContextEditableContent.Blocks(attempt.content))
                )
                manager.appendContextEdit(
                    resultId,
                    ContextEditReplacement(ContextEditableContent.Blocks(result.content))
                )
                return attemptId to resultId
            }
            appendAttempt(truncated.copy())
            val oldLeafId = checkNotNull(manager.getLeafId())
            manager.branch(userId)
            val (attemptId, resultId) = appendAttempt(truncated)
            val targetLeafId = checkNotNull(manager.getLeafId())
            val session = sessionWithManager(
                manager,
                models,
                ScriptedStreams(),
                CompactionSettings(enabled = true, reserveTokens = 0, keepRecentTokens = 1)
            )
            session.navigateTree(oldLeafId)
            val previousMessages = session.state.value.messages
            session.navigateTree(targetLeafId)
            assertEquals(previousMessages, session.state.value.messages)
            api.responses.add(assistant("SUMMARY"))

            // Post-run recovery can still hold the raw assistant object after a projection refresh.
            session.checkCompaction(truncated)

            val omissions = manager.getBranch().filterIsInstance<ContextEditEntry>()
                .filter { it.replacement == null }
            assertEquals(listOf(attemptId, resultId), omissions.map { it.targetId })
            assertFalse(session.state.value.messages.any { it is ToolResultMessage })
        }

    @Test
    fun `recovery omission persists as context edits and stays out after a reload`() = runTest {
        val dir = createTempDirectory("recovery-reload-test").toFile()
        val manager = SessionManager.create(
            dir,
            ioDispatcher = kotlinx.coroutines.Dispatchers.Unconfined
        )
        manager.appendMessage(UserMessage.ofText(longPrompt))
        manager.appendMessage(assistant("prior turn"))
        manager.appendMessage(UserMessage.ofText("check status"))
        val truncated = AssistantMessage(
            content = listOf(ToolCall("call_truncated", "bash", JsonObject(emptyMap()))),
            api = model.api,
            provider = model.provider,
            model = model.id,
            stopReason = StopReason.LENGTH,
            usage = Usage(input = 100, output = 16),
            timestamp = System.currentTimeMillis()
        )
        val truncatedId = manager.appendMessage(truncated)
        val resultId = manager.appendMessage(
            ToolResultMessage(
                toolCallId = "call_truncated",
                toolName = "bash",
                content = listOf(TextContent("Not executed: output token limit reached.")),
                isError = true,
                timestamp = System.currentTimeMillis()
            )
        )
        val (api, models) = fauxModels()
        val streams = ScriptedStreams().apply {
            streams.add(flowOf(AssistantMessageEvent.Done(StopReason.STOP, assistant("done"))))
        }
        api.responses.add(assistant("SUMMARY"))
        val session = AgentSession(
            agent = Agent(model = model, streamFn = streams.streamFn).apply {
                replaceTranscript(manager.buildSessionContext().messages)
            },
            manager = manager,
            settingsManager = SettingsManager.inMemory(
                Settings(
                    retry = RetrySettings(enabled = false),
                    compaction = CompactionSettings(
                        enabled = true,
                        reserveTokens = 16_384,
                        keepRecentTokens = 10_000
                    )
                )
            ),
            modelRuntime = ModelRuntime(models)
        )

        val events = collectEvents(session)

        val appended = events.filterIsInstance<AgentEvent.EntryAppended>()
            .map { it.entry }
            .filterIsInstance<ContextEditEntry>()
        assertEquals(setOf(truncatedId, resultId), appended.map { it.targetId }.toSet())
        assertEquals(
            setOf(truncatedId, resultId),
            manager.getBranch().filterIsInstance<ContextEditEntry>()
                .map { it.targetId }
                .toSet()
        )
        val firstRequest = streams.seenContexts.single()
        assertFalse(firstRequest.any { it is ToolResultMessage })
        assertFalse(
            firstRequest.any {
                it is AssistantMessage && it.stopReason == StopReason.LENGTH
            }
        )

        val reopened = SessionManager.open(
            manager.getSessionFile()!!,
            ioDispatcher = kotlinx.coroutines.Dispatchers.Unconfined
        )
        assertEquals(
            setOf(truncatedId, resultId),
            reopened.getBranch().filterIsInstance<ContextEditEntry>()
                .map { it.targetId }
                .toSet()
        )
        // The compaction retained both failed entries; only the persisted edits
        // keep them out of the restored context.
        assertTrue(reopened.buildContextEntries().any { it.id == truncatedId })
        assertTrue(reopened.buildContextEntries().any { it.id == resultId })
        val restored = reopened.buildSessionContext().messages
        assertFalse(restored.any { it is ToolResultMessage })
        assertFalse(restored.any { it is AssistantMessage && it.stopReason == StopReason.LENGTH })

        val resumedStreams = ScriptedStreams().apply {
            this.streams.add(
                flowOf(AssistantMessageEvent.Done(StopReason.STOP, assistant("next")))
            )
        }
        val resumed = AgentSession(
            agent = Agent(model = model, streamFn = resumedStreams.streamFn).apply {
                replaceTranscript(restored)
            },
            manager = reopened,
            settingsManager = SettingsManager.inMemory(
                Settings(retry = RetrySettings(enabled = false))
            ),
            modelRuntime = ModelRuntime(models)
        )
        resumed.prompt("next")
        val reloadedRequest = resumedStreams.seenContexts.single()
        assertFalse(reloadedRequest.any { it is ToolResultMessage })
        assertFalse(
            reloadedRequest.any { it is AssistantMessage && it.stopReason == StopReason.LENGTH }
        )
    }

    @Test
    fun `overflow error from a different model never compacts`() = runTest {
        val (_, models) = fauxModels()
        val streams = ScriptedStreams().apply {
            streams.add(
                flowOf(
                    AssistantMessageEvent.Error(
                        StopReason.ERROR,
                        overflowError().copy(provider = "other", model = "opus")
                    )
                )
            )
        }
        val agent = session(streams, models)

        val events = collectEvents(agent)

        assertTrue(events.filterIsInstance<AgentEvent.CompactionStart>().isEmpty())
        assertTrue(events.filterIsInstance<AgentEvent.CompactionEnd>().isEmpty())
    }

    @Test
    fun `aborted messages skip compaction`() = runTest {
        val (_, models) = fauxModels()
        val streams = ScriptedStreams().apply {
            streams.add(
                flowOf(
                    AssistantMessageEvent.Error(
                        StopReason.ABORTED,
                        assistant("", StopReason.ABORTED)
                    )
                )
            )
        }
        val agent = session(streams, models)

        val events = collectEvents(agent)

        assertTrue(events.filterIsInstance<AgentEvent.CompactionStart>().isEmpty())
    }

    @Test
    fun `stale pre-compaction usage does not retrigger after a compaction`() = runTest {
        val (api, models) = fauxModels()
        val streams = ScriptedStreams().apply {
            streams.add(
                flowOf(
                    AssistantMessageEvent.Done(
                        StopReason.STOP,
                        assistant(
                            "long",
                            usage = Usage(input = 190_000, output = 10, totalTokens = 190_010)
                        )
                    )
                )
            )
            // The zero-usage error estimate falls back to the retained
            // (pre-compaction) assistant's huge usage, which must not compact again.
            streams.add(
                flowOf(
                    AssistantMessageEvent.Error(
                        StopReason.ERROR,
                        assistant("", StopReason.ERROR, "boom")
                    )
                )
            )
        }
        api.responses.add(assistant("SUMMARY"))
        val agent = session(streams, models)

        val events = kotlinx.coroutines.coroutineScope {
            val collected = mutableListOf<AgentEvent>()
            val collector = launch { agent.events.toList(collected) }
            yield()
            agent.prompt(longPrompt)
            agent.prompt(longPrompt)
            collector.cancelAndJoin()
            collected
        }

        assertEquals(1, events.filterIsInstance<AgentEvent.CompactionStart>().size)
        assertEquals(1, events.filterIsInstance<AgentEvent.CompactionEnd>().size)
    }

    @Test
    fun `summarization failure emits the formatted threshold failure event`() = runTest {
        val (api, models) = fauxModels()
        val streams = ScriptedStreams().apply {
            streams.add(
                flowOf(
                    AssistantMessageEvent.Done(
                        StopReason.STOP,
                        assistant(
                            "long",
                            usage = Usage(input = 190_000, output = 10, totalTokens = 190_010)
                        )
                    )
                )
            )
        }
        api.responses.add(assistant("", StopReason.ERROR, "boom"))
        val agent = session(streams, models)

        val events = collectEvents(agent)

        val end = events.filterIsInstance<AgentEvent.CompactionEnd>().single()
        assertFalse(end.aborted)
        assertNull(end.result)
        assertEquals("Auto-compaction failed: Summarization failed: boom", end.errorMessage)
        assertTrue(
            agent.sessionManager.getBranch().none {
                it is works.resolve.pathfinder.codingagent.core.CompactionEntry
            }
        )
    }

    @Test
    fun `prompt is rejected while compaction is in progress`() = runTest {
        // pi's prompt() guard is armed by manual compact() before it emits
        // compaction_start; auto compaction is not guarded by prompt().
        val (api, models) = fauxModels()
        val seed = SessionManager.create(
            createTempDirectory("compaction-test").toFile(),
            ioDispatcher = kotlinx.coroutines.Dispatchers.Unconfined
        )
        seed.appendMessage(UserMessage.ofText("hi", 1L))
        seed.appendMessage(assistant("x".repeat(900_000), timestamp = 2L))
        api.responses.add(assistant("SUMMARY"))
        val gate = CompletableDeferred<Unit>()
        api.gate = gate
        val agent = AgentSession(
            agent = Agent(model = model, streamFn = ScriptedStreams().streamFn).apply {
                replaceTranscript(seed.buildSessionContext().messages)
            },
            manager = seed,
            settingsManager = SettingsManager.inMemory(
                Settings(retry = RetrySettings(enabled = false))
            ),
            modelRuntime = ModelRuntime(models)
        )

        val events = mutableListOf<AgentEvent>()
        val collector = launch { agent.events.toList(events) }
        yield()
        val run = launch { agent.compact() }
        while (!events.any { it is AgentEvent.CompactionStart }) yield()
        try {
            agent.prompt("second")
            org.junit.Assert.fail("expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertEquals(
                "Cannot submit a prompt while compaction is in progress. Wait for compaction " +
                    "to finish and retry.",
                e.message
            )
        }
        gate.complete(Unit)
        run.join()
        collector.cancelAndJoin()
        assertTrue(events.any { it is AgentEvent.CompactionEnd })
    }

    @Test
    fun `summarization retries map to the retry events`() = runTest {
        val (api, models) = fauxModels()
        val streams = ScriptedStreams().apply {
            streams.add(
                flowOf(
                    AssistantMessageEvent.Done(
                        StopReason.STOP,
                        assistant(
                            "long",
                            usage = Usage(input = 190_000, output = 10, totalTokens = 190_010)
                        )
                    )
                )
            )
        }
        api.responses.add(assistant("", StopReason.ERROR, "terminated"))
        api.responses.add(assistant("SUMMARY"))
        val delays = mutableListOf<Long>()
        val agent = session(
            streams,
            models,
            retrySettings = RetrySettings(enabled = true, maxRetries = 3, baseDelayMs = 2000),
            sleep = { delays.add(it) }
        )

        val events = collectEvents(agent)

        val scheduled = events.filterIsInstance<AgentEvent.SummarizationRetryScheduled>().single()
        assertEquals(1, scheduled.attempt)
        assertEquals(3, scheduled.maxAttempts)
        assertEquals(2000L, scheduled.delayMs)
        assertEquals("terminated", scheduled.errorMessage)
        assertEquals(
            listOf(
                AgentEvent.SummarizationSource(AgentEvent.CompactionReason.THRESHOLD)
            ),
            events.filterIsInstance<AgentEvent.SummarizationRetryAttemptStart>().map { it.source }
        )
        assertEquals(1, events.filterIsInstance<AgentEvent.SummarizationRetryFinished>().size)
        assertTrue(events.filterIsInstance<AgentEvent.CompactionEnd>().single().result != null)
    }
}
