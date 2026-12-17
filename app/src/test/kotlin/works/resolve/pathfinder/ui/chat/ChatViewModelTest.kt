package works.resolve.pathfinder.ui.chat

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.viewModelScope
import com.mikepenz.markdown.model.State
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.receiveAsFlow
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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.Description
import works.resolve.pathfinder.R
import works.resolve.pathfinder.agent.Agent
import works.resolve.pathfinder.agent.AgentEvent
import works.resolve.pathfinder.agent.AgentTool
import works.resolve.pathfinder.agent.AgentToolResult
import works.resolve.pathfinder.agent.StreamFn
import works.resolve.pathfinder.ai.AssistantMessage
import works.resolve.pathfinder.ai.AssistantMessageEvent
import works.resolve.pathfinder.ai.Content
import works.resolve.pathfinder.ai.Message
import works.resolve.pathfinder.ai.Model
import works.resolve.pathfinder.ai.ModelThinkingLevel
import works.resolve.pathfinder.ai.StopReason
import works.resolve.pathfinder.ai.SystemMessage
import works.resolve.pathfinder.ai.TextContent
import works.resolve.pathfinder.ai.ThinkingContent
import works.resolve.pathfinder.ai.Tool
import works.resolve.pathfinder.ai.ToolCall
import works.resolve.pathfinder.ai.ToolResultMessage
import works.resolve.pathfinder.ai.Usage
import works.resolve.pathfinder.ai.UserMessage
import works.resolve.pathfinder.ai.auth.ApiKeyCredential
import works.resolve.pathfinder.ai.auth.AuthMethodInfo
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
import works.resolve.pathfinder.codingagent.core.AgentSession
import works.resolve.pathfinder.codingagent.core.COMPACTION_SUMMARY_PREFIX
import works.resolve.pathfinder.codingagent.core.COMPACTION_SUMMARY_SUFFIX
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
import works.resolve.pathfinder.tools.websearch.SearchProviderService
import works.resolve.pathfinder.tools.websearch.WebSearchTool

/** Core chat behavior: initialization, send/stream, session lifecycle, tree navigation, and transcript projection. */
internal class ChatViewModelTest : ChatHarnessTest() {

    @Test
    fun showThinking_persists_andInitProjectsPersistedValue() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            val vm = h.newViewModel()
            vm.awaitState { it.status == ChatStatus.NeedsConfiguration }
            assertFalse(vm.uiState.value.showThinking)

            vm.setShowThinking(true)
            vm.awaitState { it.showThinking }
            assertTrue(h.settings.currentSettings().showThinking)
            assertNull(vm.uiState.value.error)

            h.failingDataStore.failWrites = true
            vm.setShowThinking(false)
            vm.awaitState { it.error != null }
            assertTrue(vm.uiState.value.showThinking)
            assertTrue(h.settings.currentSettings().showThinking)
            vm.dismissError()

            // setShowThinking is display-only: configuration is unaffected.
            h.failingDataStore.failWrites = false
            vm.configure(apiKey = "k")
            vm.awaitState { it.status == ChatStatus.Ready }
            vm.setShowThinking(false)
            vm.awaitState { !it.showThinking }
            assertFalse(h.settings.currentSettings().showThinking)

            vm.configure(modelId = "glm-5.3")
            vm.awaitState { it.selectedModel?.modelId == "glm-5.3" }
            assertFalse(vm.uiState.value.showThinking)

            vm.closeForTest()

            h.settings.setShowThinking(true)
            val vm2 = h.newViewModel()
            vm2.awaitState { it.status == ChatStatus.Ready }
            assertTrue(vm2.uiState.value.showThinking)
            vm2.closeForTest()
        }

    @Test
    fun personaEditsBeforeFirstSendPreserveModelAndSelectionHistory() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            h.credentials.creds["zai"] = ApiKeyCredential("k")
            h.seedStartupDefault("zai", "glm-4.7")
            val vm = h.newViewModel()
            val id = vm.awaitState { it.status == ChatStatus.Ready }.activeSessionId!!
            vm.selectModel("zai", "glm-5.3")
            vm.awaitState { it.selectedModel?.modelId == "glm-5.3" }
            mainDispatcherRule.scheduler.advanceUntilIdle()
            val selection = h.liveManager(id).getEntries()

            for (edit in listOf("Short", "Short answers")) {
                vm.setCustomPrompt(edit)
                vm.awaitState { it.customPrompt == edit }
                mainDispatcherRule.scheduler.advanceUntilIdle()
            }
            vm.exchange(h, "Question", "Answer")
            assertEquals("glm-5.3", h.streamedModels.single().id)
            val entries = h.stored(id)!!.getBranch()
            assertEquals(selection, entries.filterNot { it is MessageEntry })
            val head = entries.filterIsInstance<MessageEntry>().first().message as SystemMessage
            assertEquals("Short answers", head.sections?.get("preamble"))
        }

    @Test
    fun personaEditsApplyToTheNextRunNotSteering() = runTest(mainDispatcherRule.scheduler) {
        val h = harness()
        h.credentials.creds["zai"] = ApiKeyCredential("k")
        val vm = h.newViewModel()
        val id = vm.awaitState { it.status == ChatStatus.Ready }.activeSessionId!!
        val gate = CompletableDeferred<Unit>()
        h.scriptedStreams.add(h.gatedStream("first", gate))
        h.scriptedStreams.add(h.gatedStream("steered", gate))
        vm.onDraftChange("Question")
        vm.send()
        vm.awaitStreaming { it.streaming != null }
        vm.setCustomPrompt("Short answers")
        vm.awaitState { it.customPrompt == "Short answers" }
        vm.onDraftChange("Steer")
        vm.send()
        vm.awaitState { it.queued.steering.isNotEmpty() }
        gate.complete(Unit)
        vm.awaitState { it.runs.isEmpty() }
        suspend fun patches() = h.stored(id)!!.buildSessionContext().messages
            .filterIsInstance<SystemMessage>().drop(1).map { it.sections }
        assertTrue(patches().isEmpty())

        vm.exchange(h, "Next", "Reply")
        mainDispatcherRule.scheduler.advanceUntilIdle()
        assertEquals(listOf(mapOf("preamble" to "Short answers")), patches())
    }

    @Test
    fun resetSignal_followsSuccessfulIntents_andNeverGetsStale() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            val vm = h.newViewModel()
            vm.awaitState { it.status == ChatStatus.NeedsConfiguration }

            // While unconfigured the reset signal pins the forced first-run root.
            assertEquals(ProvidersNavKey, vm.uiState.value.startKey)

            vm.saveProviderCredential("zai", "k", emptyMap())
            val configured = vm.awaitState { it.status == ChatStatus.Ready }
            assertEquals(ChatNavKey, configured.startKey)
            assertEquals("glm-5.3", configured.selectedModel?.modelId)
            assertTrue(configured.navigationEpoch >= 1L)
            val firstId = configured.activeSessionId!!

            // A session exists on disk only after its first user message;
            // switching back requires a flushed file.
            vm.exchange(h, "Hello", "world")

            vm.newSession()
            val secondId = vm.awaitState { it.activeSessionId != firstId }.activeSessionId!!
            assertTrue(vm.uiState.value.navigationEpoch >= 2L)

            vm.switchSession(firstId)
            val switched = vm.awaitState { it.activeSessionId == firstId }
            assertEquals(ChatNavKey, switched.startKey)
            assertTrue(switched.navigationEpoch >= 3L)

            vm.newSession()
            val created = vm.awaitState { it.activeSessionId !in setOf(firstId, secondId) }
            assertEquals(ChatNavKey, created.startKey)
            assertTrue(created.navigationEpoch >= 4L)

            // A live model switch is NOT navigation: no epoch bump or stack reset.
            val epochBefore = vm.uiState.value.navigationEpoch
            vm.selectModel("zai", "glm-5.3")
            val switched2 = vm.awaitState { it.selectedModel?.modelId == "glm-5.3" }
            assertEquals(epochBefore, switched2.navigationEpoch)
            assertEquals(ChatNavKey, switched2.startKey)

            // Status changes stay atomic with the signal.
            vm.uiState.value.let {
                assertTrue(
                    it.status != ChatStatus.NeedsConfiguration ||
                        it.startKey == ProvidersNavKey
                )
            }

            vm.closeForTest()
        }

    @Test
    fun configure_createsSession_andGoesReady() = runTest(mainDispatcherRule.scheduler) {
        val h = harness()
        val vm = h.newViewModel()
        vm.awaitState { it.status == ChatStatus.NeedsConfiguration }

        vm.configure(apiKey = "SECRET-KEY-123")

        val state = vm.awaitState { it.status == ChatStatus.Ready }
        assertEquals(ChatNavKey, state.startKey)
        assertTrue(state.navigationEpoch >= 1L)
        assertNotNull(state.activeSessionId)
        assertTrue(state.providerOptions.first { o -> o.id == "zai" }.configured)
        assertEquals("glm-5.3", state.selectedModel?.modelId)
        assertFalse(state.toString().contains("SECRET-KEY-123"))
        // Lazy creation: the fresh session has no file and no drawer row yet.
        assertEquals(0, h.countSessions())

        // The derived initial model is NOT persisted as the startup default —
        // but the active session id is.
        assertNull(h.settingsManager.getDefaultProvider())
        assertNull(h.settingsManager.getDefaultModel())
        assertEquals(state.activeSessionId, h.settings.currentSettings().activeSessionId)

        vm.closeForTest()
    }

    @Test
    fun send_streamsPersists_andDerivesTitle() = runTest(mainDispatcherRule.scheduler) {
        val h = harness()
        val vm = h.newViewModel()
        vm.awaitState { it.status == ChatStatus.NeedsConfiguration }
        vm.configure(apiKey = "k")
        vm.awaitState { it.status == ChatStatus.Ready }

        val gate = CompletableDeferred<Unit>()
        h.scriptedStreams.add(h.gatedStream("world", gate))

        vm.onDraftChange("  Hello  ")
        assertTrue(vm.uiState.value.canSend)
        vm.send()

        vm.awaitState { it.isStreaming }
        vm.awaitStreaming { it.streaming != null }
        val mid = vm.uiState.value
        assertEquals(2, mid.messages.size)
        assertEquals("Hello", mid.messages[1].singleText())
        assertTrue(mid.messages[1].message() is UserMessage)
        assertFalse(mid.canSend)
        assertEquals("", mid.draft)

        gate.complete(Unit)

        vm.awaitState { !it.isStreaming && it.messages.size == 3 }
        val done = vm.uiState.value
        assertNull(vm.streamingState.value.streaming)
        assertEquals("world", done.messages[2].singleText())
        assertTrue(done.messages[2].message() is AssistantMessage)
        assertNull(done.error)

        vm.awaitState {
            it.sessionSummaries.firstOrNull()?.firstMessage == "Hello" &&
                it.sessionSummaries.firstOrNull()?.messageCount == 3
        }
        vm.onDraftChange("next")
        assertTrue(vm.uiState.value.canSend)

        vm.closeForTest()
    }

    @Test
    fun send_whileStreaming_queuesSteering_andSurfacesQueuedState() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            val vm = h.newViewModel()
            vm.awaitState { it.status == ChatStatus.NeedsConfiguration }
            vm.configure(apiKey = "k")
            vm.awaitState { it.status == ChatStatus.Ready }

            val gate = CompletableDeferred<Unit>()
            h.scriptedStreams.add(h.gatedStream("first reply", gate))
            h.scriptedStreams.add(
                h.gatedStream(
                    "steered reply",
                    CompletableDeferred<Unit>().apply { complete(Unit) }
                )
            )

            vm.onDraftChange("Hello")
            vm.send()
            vm.awaitState { it.isStreaming }

            // The composer stays usable mid-run: submitting routes to
            // prompt(steer) instead of being dropped.
            vm.onDraftChange("steer this")
            assertTrue(vm.uiState.value.canSend)
            vm.send()
            vm.awaitState { it.queued.steering == listOf("steer this") }

            gate.complete(Unit)

            val done = vm.awaitState { !it.isStreaming && it.messages.size == 5 }
            // The steering message was delivered as a transcript row (after
            // the first reply, before the steered response)...
            assertEquals("steer this", done.messages[3].singleText())
            assertTrue(done.messages[3].message() is UserMessage)
            assertEquals("steered reply", done.messages[4].singleText())
            assertTrue(done.messages[4].message() is AssistantMessage)
            // ...and the queued rows cleared once delivery began.
            assertTrue(done.queued.steering.isEmpty())
            assertNull(done.error)

            vm.closeForTest()
        }

    @Test
    fun streamingUpdates_reuseUnchangedCommittedProjection() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            val vm = h.newViewModel()
            vm.awaitState { it.status == ChatStatus.NeedsConfiguration }
            vm.configure(apiKey = "k")
            vm.awaitState { it.status == ChatStatus.Ready }

            val releaseSecondChunk = CompletableDeferred<Unit>()
            val releaseDone = CompletableDeferred<Unit>()
            h.scriptedStreams.add(
                flow {
                    val started = h.assistant("")
                    emit(AssistantMessageEvent.Start(started))
                    emit(
                        AssistantMessageEvent.TextStart(
                            0,
                            started.copy(content = listOf(TextContent("")))
                        )
                    )
                    emit(AssistantMessageEvent.TextDelta(0, "first"))
                    releaseSecondChunk.await()
                    emit(AssistantMessageEvent.TextDelta(0, " second"))
                    releaseDone.await()
                    emit(
                        AssistantMessageEvent.Done(
                            StopReason.STOP,
                            started.copy(content = listOf(TextContent("first second")))
                        )
                    )
                }
            )

            vm.onDraftChange("Hello")
            vm.send()
            vm.awaitStreaming { it.streaming?.tail?.text == "first" }
            val committed = vm.uiState.value.messages

            releaseSecondChunk.complete(Unit)
            vm.awaitStreaming { it.streaming?.tail?.text == "first second" }
            assertSame(committed, vm.uiState.value.messages)

            releaseDone.complete(Unit)
            vm.awaitState { !it.isStreaming }
            vm.closeForTest()
        }

    @Test
    fun recreatedScreenReattachesBetweenDeltasWithoutRestartingTheRun() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            h.credentials.creds["zai"] = ApiKeyCredential("stored-key")
            val conversations = h.newRepository()
            val first = h.newViewModel(conversations = conversations)
            val id = first.awaitState { it.status == ChatStatus.Ready }.activeSessionId!!
            val events = Channel<AssistantMessageEvent>()
            h.scriptedStreams.add(events.receiveAsFlow())
            first.onDraftChange("Hello")
            first.send()
            events.send(AssistantMessageEvent.Start(h.assistant("")))
            val empty = h.assistant("").copy(content = listOf(TextContent("")))
            events.send(AssistantMessageEvent.TextStart(0, empty))
            events.send(AssistantMessageEvent.TextDelta(0, "one"))
            first.awaitStreaming { it.streaming?.tail?.text == "one" }

            clearViewModel(first)
            events.send(AssistantMessageEvent.TextDelta(0, " two"))
            mainDispatcherRule.scheduler.runCurrent()
            val second = h.newViewModel(conversations = conversations)
            val state = second.awaitState { it.status == ChatStatus.Ready }
            assertEquals(id, state.activeSessionId)
            assertTrue(state.isStreaming)
            assertEquals("one two", second.streamingState.value.streaming?.tail?.text)
            events.send(AssistantMessageEvent.TextDelta(0, " three"))
            second.awaitStreaming { it.streaming?.tail?.text == "one two three" }
            events.send(AssistantMessageEvent.Done(StopReason.STOP, h.assistant("one two three")))
            events.close()

            val done = second.awaitState { !it.isStreaming && it.messages.size == 3 }
            assertEquals("one two three", done.messages.last().singleText())
            assertNull(second.streamingState.value.streaming)
            assertEquals(1, h.createdManagers.size)
            assertEquals(1, h.streamedModels.size)
            assertEquals(3, h.stored(id)!!.getEntries().filterIsInstance<MessageEntry>().size)
            second.closeForTest()
        }

    @Test
    fun reattachedScreenCanSeeTheQueueAndStopTheExistingRun() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            h.credentials.creds["zai"] = ApiKeyCredential("stored-key")
            val conversations = h.newRepository()
            val first = h.newViewModel(conversations = conversations)
            first.awaitState { it.status == ChatStatus.Ready }
            h.scriptedStreams.add(h.gatedStream("never", CompletableDeferred()))
            first.onDraftChange("Hello")
            first.send()
            first.awaitStreaming { it.streaming != null }
            first.onDraftChange("Steer")
            first.send()
            val queue = first.awaitState { it.queued.steering == listOf("Steer") }.queued
            clearViewModel(first)

            val second = h.newViewModel(conversations = conversations)
            val state = second.awaitState { it.status == ChatStatus.Ready }
            assertEquals(queue, state.queued)
            second.stop()
            val stopped = second.awaitState { !it.isStreaming && it.messages.size == 3 }
            assertNotNull(stopped.messages.last().errorMessage())
            assertEquals(1, h.streamedModels.size)
            second.closeForTest()
        }

    @Test
    fun runFinishesAndUpdatesSummariesWithoutAScreen() = runTest(mainDispatcherRule.scheduler) {
        val h = harness()
        h.credentials.creds["zai"] = ApiKeyCredential("stored-key")
        val conversations = h.newRepository()
        val first = h.newViewModel(conversations = conversations)
        val id = first.awaitState { it.status == ChatStatus.Ready }.activeSessionId
        val gate = CompletableDeferred<Unit>()
        h.scriptedStreams.add(h.gatedStream("done", gate))
        first.onDraftChange("Hello")
        first.send()
        first.awaitState { it.isStreaming && it.sessionSummaries.singleOrNull()?.messageCount == 2 }
        clearViewModel(first)
        gate.complete(Unit)
        withTimeout(5_000) {
            conversations.summaries.first { it?.singleOrNull()?.messageCount == 3 }
        }
        val second = h.newViewModel(conversations = conversations)
        val state = second.awaitState { it.status == ChatStatus.Ready }
        assertEquals(id, state.activeSessionId)
        assertFalse(state.isStreaming)
        assertEquals("done", state.messages.last().singleText())
        assertEquals(1, h.createdAgents.size)
        second.closeForTest()
    }

    @Test
    fun abort_showsTheAbortedRow_andListsTheSession() = runTest(mainDispatcherRule.scheduler) {
        val h = harness()
        val vm = h.newViewModel()
        vm.awaitState { it.status == ChatStatus.NeedsConfiguration }
        vm.configure(apiKey = "k")
        vm.awaitState { it.status == ChatStatus.Ready }

        val gate = CompletableDeferred<Unit>()
        h.scriptedStreams.add(h.gatedStream("never", gate))
        vm.onDraftChange("Hello")
        vm.send()
        vm.awaitState { it.isStreaming }

        vm.stop()

        vm.awaitState { !it.isStreaming && it.messages.size == 3 }
        val state = vm.uiState.value
        assertEquals(ChatStatus.Ready, state.status)
        assertTrue(state.messages[2].message() is AssistantMessage)
        assertNotNull(state.messages[2].errorMessage())
        val sessionId = state.activeSessionId!!
        vm.awaitState {
            it.sessionSummaries.firstOrNull { s -> s.id == sessionId }?.messageCount ==
                3
        }

        vm.closeForTest()
    }

    /**
     * VM wiring only — trigger thresholds, summarization, and entry
     * persistence are AgentCompactionTest's: CompactionStart/End drive the
     * transient status, and a compaction entry in the tree projects as a
     * marker row on the next transcript projection.
     */

    @Test
    fun compactionEvents_projectStatus_andMarkerRow() = runTest(mainDispatcherRule.scheduler) {
        val h = harness()
        val vm = h.newViewModel()
        vm.awaitState { it.status == ChatStatus.NeedsConfiguration }
        vm.configure(apiKey = "k")
        vm.awaitState { it.status == ChatStatus.Ready }

        vm.exchange(h, "Hello", "world")
        val session = h.createdAgents.single()

        session.agent.processEvent(
            AgentEvent.CompactionStart(AgentEvent.CompactionReason.THRESHOLD)
        )
        vm.awaitState { it.isCompacting }

        h.liveManager(vm.uiState.value.activeSessionId!!).appendCompaction(
            summary = "SUMMARY",
            firstKeptEntryId = session.sessionManager.getLeafId()!!,
            tokensBefore = 190_010,
            usage = null
        )
        session.agent.processEvent(
            AgentEvent.CompactionEnd(
                AgentEvent.CompactionReason.THRESHOLD,
                aborted = false,
                willRetry = false
            )
        )
        vm.awaitState { !it.isCompacting }

        // The marker joins the transcript on the next projection (in
        // production the post-compaction transcript rebuild triggers it).
        val followUp = h.assistant("after")
        session.agent.processEvent(AgentEvent.MessageStart(followUp))
        session.agent.processEvent(AgentEvent.MessageEnd(followUp))
        vm.awaitState { it.messages.any { m -> m is TranscriptRow.Compacted } }

        vm.closeForTest()
    }

    @Test
    fun reopenedRepeatedCompaction_keepsOnlyRealMessagesAndDividers_whenNavigatingBranches() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            val manager = h.createSession()
            val older = manager.appendMessage(UserMessage.ofText("Older prompt"))
            val fork = manager.appendMessage(h.assistant("Older reply"))
            val alternate = manager.appendMessage(UserMessage.ofText("Alternate question"))
            val alternateReply = manager.appendMessage(h.assistant("Alternate reply"))
            manager.branch(fork)
            val lookalike = COMPACTION_SUMMARY_PREFIX + "second" + COMPACTION_SUMMARY_SUFFIX
            val kept = manager.appendMessage(UserMessage.ofText(lookalike))
            val keptReply = manager.appendMessage(h.assistant("Kept reply"))
            manager.appendCompaction("first", kept, 100, usage = null)
            val first = manager.getLeafId()!!
            val newer = manager.appendMessage(UserMessage.ofText("Newer prompt"))
            val newerReply = manager.appendMessage(h.assistant("Newer reply"))
            manager.appendCompaction("second", kept, 150, usage = null)
            val second = manager.getLeafId()!!
            val latest = manager.appendMessage(UserMessage.ofText("Latest prompt"))
            val latestReply = manager.appendMessage(h.assistant("Latest reply"))
            h.credentials.creds["zai"] = ApiKeyCredential("stored-key")
            h.settings.setActiveSessionId(manager.getSessionId())

            val vm = h.newViewModel()
            fun ChatUiState.transcript() = messages.map { row ->
                row.id to if (row is TranscriptRow.Compacted) null else row.singleText()
            }
            suspend fun navigate(id: String): ChatUiState {
                vm.navigateToTreeEntry(id)
                return vm.awaitState {
                    it.treeRows.any { row -> row.id == id && row.isCurrentLeaf }
                }
            }

            val firstRows = listOf(
                kept to lookalike,
                keptReply to "Kept reply",
                first to null,
                newer to "Newer prompt",
                newerReply to "Newer reply"
            )
            val secondRows = firstRows + listOf(
                second to null,
                latest to "Latest prompt",
                latestReply to "Latest reply"
            )
            val reopened = vm.awaitState { it.status == ChatStatus.Ready }
            assertEquals(secondRows, reopened.transcript())

            assertEquals(firstRows, navigate(newerReply).transcript())
            assertEquals(
                listOf(
                    older to "Older prompt",
                    fork to "Older reply",
                    alternate to "Alternate question",
                    alternateReply to "Alternate reply"
                ),
                navigate(alternateReply).transcript()
            )
            assertEquals(secondRows, navigate(latestReply).transcript())
            vm.closeForTest()
        }

    @Test
    fun autoRetry_removesErrorFromAgentTranscript_butKeepsItInSession() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            val vm = h.newViewModel()
            vm.awaitState { it.status == ChatStatus.NeedsConfiguration }
            vm.configure(apiKey = "k")
            vm.awaitState { it.status == ChatStatus.Ready }

            h.scriptedStreams.add(h.errorStream(h.assistant("", StopReason.ERROR, "terminated")))
            h.scriptedStreams.add(
                h.gatedStream(
                    "recovered",
                    CompletableDeferred<Unit>().apply {
                        complete(Unit)
                    }
                )
            )
            vm.onDraftChange("Hello")
            vm.send()

            vm.awaitState { !it.isStreaming && it.messages.size == 3 }
            val state = vm.uiState.value
            assertNull(state.retryStatus)
            assertTrue(state.messages[2].message() is AssistantMessage)
            assertNull(state.messages[2].errorMessage())

            val sessionId = state.activeSessionId!!
            vm.awaitState {
                it.sessionSummaries.firstOrNull { s -> s.id == sessionId }?.messageCount ==
                    4
            }

            vm.closeForTest()
        }

    @Test
    fun isStreaming_spansRetryBackoff() = runTest(mainDispatcherRule.scheduler) {
        val h = harness()
        val vm = h.newViewModel()
        vm.awaitState { it.status == ChatStatus.NeedsConfiguration }
        vm.configure(apiKey = "k")
        vm.awaitState { it.status == ChatStatus.Ready }

        h.scriptedStreams.add(h.errorStream(h.assistant("", StopReason.ERROR, "terminated")))
        h.scriptedStreams.add(
            h.gatedStream(
                "recovered",
                CompletableDeferred<Unit>().apply { complete(Unit) }
            )
        )
        vm.onDraftChange("Hello")
        vm.send()

        // Session-level run-active state (pi's session isStreaming) keeps
        // the UI busy across the retry backoff, where the agent's own
        // per-run flag already reports idle.
        vm.awaitState { it.isStreaming && it.retryStatus != null }

        vm.awaitState { !it.isStreaming && it.messages.size == 3 && it.retryStatus == null }
        val state = vm.uiState.value
        assertTrue(state.messages[2].message() is AssistantMessage)
        vm.closeForTest()
    }

    @Test
    fun streamError_surfacesError_andPersists() = runTest(mainDispatcherRule.scheduler) {
        val h = harness()
        val vm = h.newViewModel()
        vm.awaitState { it.status == ChatStatus.NeedsConfiguration }
        vm.configure(apiKey = "k")
        vm.awaitState { it.status == ChatStatus.Ready }

        h.scriptedStreams.add(h.errorStream(h.assistant("", StopReason.ERROR, "boom")))
        vm.onDraftChange("Hello")
        vm.send()

        vm.awaitState { !it.isStreaming && it.messages.size == 3 }
        val state = vm.uiState.value
        // Agent-run errors render as transcript rows only (pi's contract);
        // the snackbar error stays reserved for ViewModel-sourced failures.
        assertNull(state.error)
        assertNotNull(state.messages[2].errorMessage())
        val sessionId = state.activeSessionId!!
        vm.awaitState {
            it.sessionSummaries.firstOrNull { s -> s.id == sessionId }?.messageCount ==
                3
        }

        vm.onDraftChange("Again")
        vm.awaitState { it.canSend }
        h.scriptedStreams.add(
            h.gatedStream(
                "fine",
                CompletableDeferred<Unit>().apply {
                    complete(Unit)
                }
            )
        )
        vm.send()
        vm.awaitState { !it.isStreaming && it.messages.size == 5 }
        assertNull(vm.uiState.value.error)
        assertNull(vm.uiState.value.messages[4].errorMessage())

        vm.closeForTest()
    }

    @Test
    fun restart_restoresActiveSession_andTranscript() = runTest(mainDispatcherRule.scheduler) {
        val h = harness()
        val vm = h.newViewModel()
        vm.awaitState { it.status == ChatStatus.NeedsConfiguration }
        vm.configure(apiKey = "k")
        vm.awaitState { it.status == ChatStatus.Ready }

        val gate = CompletableDeferred<Unit>().apply { complete(Unit) }
        h.scriptedStreams.add(h.gatedStream("world", gate))
        vm.onDraftChange("Hello")
        vm.send()
        vm.awaitState { !it.isStreaming && it.messages.size == 3 }
        val originalId = vm.uiState.value.activeSessionId
        vm.awaitState {
            it.sessionSummaries.firstOrNull { s -> s.id == originalId }?.messageCount ==
                3
        }
        vm.closeForTest()

        val vm2 = h.newViewModel()
        val state = vm2.awaitState { it.status == ChatStatus.Ready }
        assertEquals(originalId, state.activeSessionId)
        assertEquals(3, state.messages.size)
        // Summaries land asynchronously after Ready; wait for the build.
        vm2.awaitState { it.sessionSummaries.any { s -> s.id == originalId } }
        assertEquals(
            "Hello",
            vm2.uiState.value.sessionSummaries.first { it.id == originalId!! }.firstMessage
        )

        vm2.closeForTest()
    }

    @Test
    fun newAndSwitchSession_swapTranscripts() = runTest(mainDispatcherRule.scheduler) {
        val h = harness()
        val vm = h.newViewModel()
        vm.awaitState { it.status == ChatStatus.NeedsConfiguration }
        vm.configure(apiKey = "k")
        vm.awaitState { it.status == ChatStatus.Ready }
        val firstId = vm.uiState.value.activeSessionId!!

        val gate = CompletableDeferred<Unit>().apply { complete(Unit) }
        h.scriptedStreams.add(h.gatedStream("world", gate))
        vm.onDraftChange("Hello")
        vm.send()
        vm.awaitState { !it.isStreaming && it.messages.size == 3 }
        vm.awaitState {
            it.sessionSummaries.firstOrNull { s -> s.id == firstId }?.messageCount == 3
        }

        val created = CompletableDeferred<String>()
        vm.newSession { created.complete(it) }
        val sessionId = created.await()
        assertNotEquals(firstId, sessionId)
        val fresh = vm.awaitState { it.activeSessionId == sessionId }
        assertTrue(fresh.messages.isEmpty())
        assertNull(vm.streamingState.value.streaming)
        // Only the flushed session is listed: the new one is absent until its
        // first user message commits.
        assertEquals(1, fresh.sessionSummaries.size)
        assertEquals(firstId, fresh.sessionSummaries.single().id)
        assertTrue(fresh.sessionSummaries.none { it.id == fresh.activeSessionId })

        vm.switchSession(firstId)
        val restored = vm.awaitState { it.activeSessionId == firstId && it.messages.size == 3 }
        assertEquals("Hello", restored.messages[1].singleText())

        vm.closeForTest()
    }

    @Test
    fun draftsArePerSession_andBlankDraftsDoNotLinger() = runTest(mainDispatcherRule.scheduler) {
        val h = harness()
        val vm = h.newViewModel()
        vm.awaitState { it.status == ChatStatus.NeedsConfiguration }
        vm.configure(apiKey = "k")
        vm.awaitState { it.status == ChatStatus.Ready }
        val firstId = vm.uiState.value.activeSessionId!!

        // Only flushed sessions can be switched to, so both sides of the
        // draft dance get an exchange first.
        vm.exchange(h, "Hello", "world")
        vm.awaitState {
            it.sessionSummaries.firstOrNull { s -> s.id == firstId }?.messageCount == 3
        }

        vm.onDraftChange("typed in first")
        vm.newSession()
        val secondId = vm.awaitState { it.activeSessionId != firstId }.activeSessionId!!
        assertEquals("", vm.uiState.value.draft)

        vm.exchange(h, "Second", "reply")
        vm.awaitState {
            it.sessionSummaries.firstOrNull { s -> s.id == secondId }?.messageCount == 3
        }

        vm.onDraftChange("typed in second")
        vm.switchSession(firstId)
        assertEquals("typed in first", vm.awaitState { it.activeSessionId == firstId }.draft)

        vm.switchSession(secondId)
        val secondAgain = vm.awaitState { it.activeSessionId == secondId }
        assertEquals("typed in second", secondAgain.draft)

        // Clearing the input leaves no draft to restore later.
        vm.onDraftChange("")
        vm.switchSession(firstId)
        vm.awaitState { it.activeSessionId == firstId }
        vm.switchSession(secondId)
        assertEquals("", vm.awaitState { it.activeSessionId == secondId }.draft)

        vm.closeForTest()
    }

    @Test
    fun treeReEditDraft_staysWithItsSession_acrossSwitch() = runTest(mainDispatcherRule.scheduler) {
        val h = harness()
        val vm = h.newViewModel()
        vm.awaitState { it.status == ChatStatus.NeedsConfiguration }
        vm.configure(apiKey = "k")
        vm.awaitState { it.status == ChatStatus.Ready }
        val sessionId = vm.uiState.value.activeSessionId!!

        vm.exchange(h, "Hello", "world")
        vm.awaitState {
            it.sessionSummaries.firstOrNull { s -> s.id == sessionId }?.messageCount ==
                3
        }
        val userEntryId = vm.uiState.value.treeRows
            .first {
                it.isOnActivePath &&
                    (it.body as? TreeRowBody.Text)?.preview?.startsWith("You:") == true
            }
            .id
        vm.navigateToTreeEntry(userEntryId)
        vm.awaitState { it.draft == "Hello" }

        vm.newSession()
        vm.awaitState { it.activeSessionId != sessionId }
        assertEquals("", vm.uiState.value.draft)

        vm.switchSession(sessionId)
        assertEquals("Hello", vm.awaitState { it.activeSessionId == sessionId }.draft)

        vm.closeForTest()
    }

    @Test
    fun parallelToolRows_stopSpinningIndividually_beforeResultsCommit() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            val vm = h.newViewModel()
            vm.awaitState { it.status == ChatStatus.NeedsConfiguration }
            vm.configure(apiKey = "k")
            vm.awaitState { it.status == ChatStatus.Ready }
            vm.exchange(h, "Hello", "world")

            val session = h.createdAgents.single()
            val args = JsonObject(emptyMap())
            val call = h.assistant("Checking the weather.", StopReason.TOOL_USE).copy(
                content = listOf(
                    ThinkingContent("Weather is external; use the tool."),
                    TextContent("Checking the weather."),
                    ToolCall("call-1", "get_weather", args),
                    ToolCall("call-2", "get_weather", args)
                )
            )
            session.agent.processEvent(AgentEvent.MessageStart(call))
            session.agent.processEvent(AgentEvent.MessageEnd(call))

            val before = vm.awaitState { it.toolRows.size == 2 }.toolRows
            assertEquals(listOf("call-1", "call-2"), before.map { it.call.id })
            assertTrue(before.none { it.running || it.result != null })

            for (row in before) {
                session.agent.processEvent(
                    AgentEvent.ToolExecutionStart(row.call.id, "get_weather", args)
                )
            }
            val running = vm.awaitState { it.toolRows.count { row -> row.running } == 2 }.toolRows
            assertTrue(running.all { it.result == null })

            // The second call finishes first. Its result won't be committed
            // until the first call finishes too, but its spinner stops now.
            val errorContent = listOf(TextContent("boom"), TextContent("exit 1"))
            session.agent.processEvent(
                AgentEvent.ToolExecutionEnd(
                    "call-2",
                    "get_weather",
                    AgentToolResult(errorContent),
                    isError = true
                )
            )
            val partial = vm.awaitState {
                it.toolRows.map { row -> row.running } ==
                    listOf(true, false)
            }.toolRows
            assertTrue(partial.all { it.result == null })
            assertEquals(running.map { it.id }, partial.map { it.id })

            val okContent = listOf(TextContent("  21°C, sunny\n  wind 3 m/s"))
            session.agent.processEvent(
                AgentEvent.ToolExecutionEnd(
                    "call-1",
                    "get_weather",
                    AgentToolResult(okContent),
                    isError = false
                )
            )
            val ended = vm.awaitState { it.toolRows.none { row -> row.running } }.toolRows
            assertTrue(ended.all { it.result == null })
            assertEquals(running.map { it.id }, ended.map { it.id })

            val ok = ToolResultMessage("call-1", "get_weather", okContent)
            val failed = ToolResultMessage("call-2", "get_weather", errorContent, isError = true)
            for (result in listOf(ok, failed)) {
                session.agent.processEvent(AgentEvent.MessageStart(result))
                session.agent.processEvent(AgentEvent.MessageEnd(result))
            }
            val settled = vm.awaitState { it.toolRows.all { row -> row.result != null } }.toolRows
            assertEquals(running.map { it.id }, settled.map { it.id })
            assertEquals(listOf(ok, failed), settled.map { it.result })
            assertTrue(settled.none { it.running })
            assertEquals(6, vm.uiState.value.messages.size)

            vm.closeForTest()
        }

    @Test
    fun incompleteAssistantCalls_stayTerminal_duringLaterRunAndAfterResume() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            val vm = h.newViewModel()
            vm.awaitState { it.status == ChatStatus.NeedsConfiguration }
            vm.configure(apiKey = "k")
            val sessionId = vm.awaitState { it.status == ChatStatus.Ready }.activeSessionId
            val call = ToolCall("reused", "get_weather", JsonObject(emptyMap()))
            val started = CompletableDeferred<Unit>()
            h.scriptedStreams.add(
                flow {
                    val assistant = h.assistant("")
                    emit(AssistantMessageEvent.Start(assistant))
                    emit(
                        AssistantMessageEvent.ToolCallStart(
                            0,
                            assistant.copy(content = listOf(call))
                        )
                    )
                    started.complete(Unit)
                    kotlinx.coroutines.awaitCancellation()
                }
            )
            vm.onDraftChange("Try a tool")
            vm.send()
            started.await()
            vm.stop()
            val interrupted = vm.awaitState {
                !it.isStreaming && it.toolRows.size == 1
            }.toolRows.single()
            assertEquals(StopReason.ABORTED, interrupted.assistantFailure)
            assertFalse(interrupted.running)
            assertNull(interrupted.result)

            h.scriptedStreams.add(
                h.errorStream(
                    h.assistant("", StopReason.ERROR, "boom").copy(content = listOf(call))
                )
            )
            vm.onDraftChange("Try again")
            vm.send()
            val terminal = vm.awaitState { !it.isStreaming && it.toolRows.size == 2 }.toolRows
            assertEquals(
                listOf(StopReason.ABORTED, StopReason.ERROR),
                terminal.map {
                    it.assistantFailure
                }
            )
            assertTrue(terminal.none { it.running || it.result != null })

            val gate = CompletableDeferred<Unit>()
            h.scriptedStreams.add(h.gatedStream("done", gate))
            vm.onDraftChange("Later run")
            vm.send()
            assertEquals(terminal, vm.awaitState { it.isStreaming }.toolRows)
            gate.complete(Unit)
            vm.awaitState { !it.isStreaming }
            vm.closeForTest()

            val resumed = h.newViewModel()
            val restored = resumed.awaitState { it.status == ChatStatus.Ready }
            assertEquals(sessionId, restored.activeSessionId)
            assertEquals(terminal, restored.toolRows)
            resumed.closeForTest()
        }

    private val ChatUiState.toolRows: List<TranscriptRow.Tool>
        get() = messages.filterIsInstance<TranscriptRow.Tool>()

    @Test
    fun titledToolRows_carryParsedInput() = runTest(mainDispatcherRule.scheduler) {
        val h = harness()
        val vm = h.newViewModel()
        vm.awaitState { it.status == ChatStatus.NeedsConfiguration }
        vm.configure(apiKey = "k")
        vm.awaitState { it.status == ChatStatus.Ready }
        vm.awaitState { !it.isStreaming && it.activeSessionId != null }

        val session = h.createdAgents.single()
        val call = AssistantMessage(
            content = listOf(
                ToolCall(
                    id = "call-1",
                    name = WebSearchTool.NAME,
                    arguments = buildJsonObject { put("query", "kotlin flow") }
                ),
                ToolCall(
                    id = "call-2",
                    name = WebFetchTool.NAME,
                    arguments = buildJsonObject { put("url", "https://example.com") }
                ),
                // Spec'd tool with a missing key argument: title falls back
                // to the bare name.
                ToolCall(
                    id = "call-3",
                    name = WebFetchTool.NAME,
                    arguments = buildJsonObject { put("other", true) }
                )
            ),
            api = testModel.api,
            provider = "zai",
            model = "glm-4.7",
            timestamp = System.nanoTime()
        )
        session.agent.processEvent(AgentEvent.MessageStart(call))
        session.agent.processEvent(AgentEvent.MessageEnd(call))
        waitUntil { vm.uiState.value.messages.size == 4 }

        val rows = vm.uiState.value.messages.filterIsInstance<TranscriptRow.Tool>()
        assertEquals(listOf("call-1", "call-2", "call-3"), rows.map { it.call.id })
        assertEquals(
            // Rows carry each call's arguments as-is; titles read the key
            // argument at render, a missing one (call-3) falling back to
            // the bare name.
            listOf(
                buildJsonObject { put("query", "kotlin flow") },
                buildJsonObject { put("url", "https://example.com") },
                buildJsonObject { put("other", true) }
            ),
            rows.map { it.call.arguments }
        )

        val searchResult = ToolResultMessage(
            toolCallId = "call-1",
            toolName = WebSearchTool.NAME,
            content = listOf(TextContent("1. Kotlin flows")),
            timestamp = System.nanoTime()
        )
        session.agent.processEvent(AgentEvent.MessageStart(searchResult))
        session.agent.processEvent(AgentEvent.MessageEnd(searchResult))
        waitUntil {
            vm.uiState.value.messages.filterIsInstance<TranscriptRow.Tool>()
                .first { it.call.id == "call-1" }.result != null
        }

        // The title side stays on the call after the result joins.
        val settled = vm.uiState.value.messages
            .filterIsInstance<TranscriptRow.Tool>()
            .single { it.call.id == "call-1" }
        assertEquals(buildJsonObject { put("query", "kotlin flow") }, settled.call.arguments)

        vm.closeForTest()
    }

    @Test
    fun missingSessionAndBlankSend_doNotInterruptStreaming() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            val vm = h.newViewModel()
            vm.awaitState { it.status == ChatStatus.NeedsConfiguration }
            vm.configure(apiKey = "k")
            vm.awaitState { it.status == ChatStatus.Ready }

            val gate = CompletableDeferred<Unit>()
            h.scriptedStreams.add(h.gatedStream("world", gate))
            vm.onDraftChange("Hello")
            vm.send()
            vm.awaitState { it.isStreaming }
            val sessionId = vm.uiState.value.activeSessionId
            vm.switchSession("other")
            vm.awaitState { it.error?.res == R.string.error_session_missing }
            assertEquals(sessionId, vm.uiState.value.activeSessionId)
            vm.dismissError()

            // A live model switch is NOT busy-rejected: a mid-stream pick applies
            // to the next prompt.
            vm.selectModel("zai", "glm-5.3")
            mainDispatcherRule.scheduler.advanceUntilIdle()
            assertNull(vm.uiState.value.error)
            assertEquals("glm-5.3", vm.uiState.value.selectedModel?.modelId)
            assertTrue(vm.uiState.value.isStreaming)

            vm.onDraftChange("   ")
            assertFalse(vm.uiState.value.canSend)
            vm.send()
            assertEquals(2, vm.uiState.value.messages.size)

            gate.complete(Unit)
            vm.awaitState { !it.isStreaming && it.messages.size == 3 }
            // Wait for the final persistence before tearing the scope down.
            vm.awaitState {
                it.sessionSummaries.firstOrNull { s -> s.id == sessionId }?.messageCount ==
                    3
            }

            vm.closeForTest()
        }

    @Test
    fun switchAfterCompletion_keepsTranscriptsSeparated() = runTest(mainDispatcherRule.scheduler) {
        val h = harness()
        val vm = h.newViewModel()
        vm.awaitState { it.status == ChatStatus.NeedsConfiguration }
        vm.configure(apiKey = "k")
        vm.awaitState { it.status == ChatStatus.Ready }
        val firstId = vm.uiState.value.activeSessionId!!

        // Stream completes; the persistence job for the final assistant
        // message may still be pending when a new session is requested.
        val gate = CompletableDeferred<Unit>().apply { complete(Unit) }
        h.scriptedStreams.add(h.gatedStream("world", gate))
        vm.onDraftChange("Hello")
        vm.send()
        vm.awaitState { !it.isStreaming && it.messages.size == 3 }

        vm.newSession()
        val state = vm.awaitState { it.activeSessionId != firstId }
        val secondId = state.activeSessionId!!

        // The finished transcript stays with the old session; the freshly
        // adopted one starts empty and unlisted (never flushed).
        assertTrue(state.messages.isEmpty())
        assertEquals(3, state.sessionSummaries.first { s -> s.id == firstId }.messageCount)

        h.scriptedStreams.add(
            h.gatedStream(
                "second",
                CompletableDeferred<Unit>().apply {
                    complete(Unit)
                }
            )
        )
        vm.onDraftChange("Second")
        vm.send()
        vm.awaitState { !it.isStreaming && it.messages.size == 3 }
        vm.awaitState {
            it.sessionSummaries.firstOrNull { s -> s.id == secondId }?.messageCount == 3
        }

        vm.closeForTest()
    }

    @Test
    fun initFactoryFailure_isFailed_neverReady_andRejectedConfigNotPersisted() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            h.seedStartupDefault("zai", "glm-4.7")
            h.credentials.creds["zai"] = ApiKeyCredential("stored-key")
            h.rejectAll = true

            val vm = h.newViewModel()
            val state = vm.awaitState { it.status != ChatStatus.Loading }
            assertEquals(ChatStatus.Failed, state.status)
            assertEquals(R.string.error_config_invalid, state.error?.res)
            assertNull(state.activeSessionId)
            assertNull(h.settings.currentSettings().activeSessionId)
            vm.closeForTest()

            // Restart after a factory-rejected model: the invalid selection was
            // never persisted.
            val h2 = harness()
            val vm2 = h2.newViewModel()
            vm2.awaitState { it.status == ChatStatus.NeedsConfiguration }
            vm2.configure(apiKey = "k")
            vm2.awaitState { it.status == ChatStatus.Ready }
            h2.rejectedModelIds += "glm-5.2"
            vm2.selectModel("zai", "glm-5.2")
            vm2.awaitState { it.error != null }
            assertEquals("glm-5.3", vm2.uiState.value.selectedModel?.modelId)
            vm2.closeForTest()

            val vm3 = h2.newViewModel()
            val state3 = vm3.awaitState { it.status == ChatStatus.Ready }
            assertNull(state3.error)
            assertEquals("glm-5.3", state3.selectedModel?.modelId)
            vm3.closeForTest()
        }

    @Test
    fun sameTimestampMessages_getDistinctKeys() = runTest(mainDispatcherRule.scheduler) {
        val h = harness()
        val manager = kotlinx.coroutines.runBlocking { h.createSession() }
        kotlinx.coroutines.runBlocking {
            manager.appendMessage(works.resolve.pathfinder.ai.UserMessage.ofText("Hello", 123L))
            manager.appendMessage(h.assistant("World").copy(timestamp = 123L))
        }
        h.seedStartupDefault("zai", "glm-4.7")
        h.settings.setActiveSessionId(manager.getSessionId())
        h.credentials.creds["zai"] = ApiKeyCredential("stored-key")

        val vm = h.newViewModel()
        val state = vm.awaitState { it.status == ChatStatus.Ready }
        assertEquals(2, state.messages.size)
        val keys = state.messages.map { it.id }
        assertEquals(2, keys.toSet().size)

        vm.closeForTest()
    }

    @Test
    fun sessionWarnings_replacePendingNotices_butDeduplicateAcrossAdoptions() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            val missing = h.createSession()
            missing.appendMessage(UserMessage.ofText("Hello from a saved session"))
            missing.appendModelChange("gone", "removed-model")
            val signedOut = h.createSession()
            signedOut.appendMessage(UserMessage.ofText("Hello from another session"))
            signedOut.appendModelChange("openai", "gpt-4o")
            val sameFallback = h.createSession()
            sameFallback.appendMessage(UserMessage.ofText("Hello from a third session"))
            sameFallback.appendModelChange("gone", "removed-model")
            h.credentials.creds["zai"] = ApiKeyCredential("stored-key")
            h.settings.setActiveSessionId(missing.getSessionId())
            h.settingsManager.setEnabledModels(listOf("does-not-match-a-scoped-model"))

            val vm = h.newViewModel()
            val first = vm.awaitState { it.status == ChatStatus.Ready && it.sessionSummariesLoaded }
            assertEquals(missing.getSessionId(), first.activeSessionId)
            assertNull(first.error)
            assertEquals(
                listOf(R.string.warning_model_scope, R.string.error_model_restore_using),
                first.sessionWarnings.map { it.res }
            )
            assertEquals("gone/removed-model", first.sessionWarnings.last().args.first())

            // Switch before the snackbar finishes: neither queued notice follows the session.
            vm.switchSession(signedOut.getSessionId())
            val next = vm.awaitState { it.activeSessionId == signedOut.getSessionId() }
            val warningResources = next.sessionWarnings.map { it.res }
            assertEquals(listOf(R.string.error_model_restore_using), warningResources)
            assertEquals("openai/gpt-4o", next.sessionWarnings.single().args.first())

            // The first adoption already reported both diagnostics, even without dismissal.
            vm.switchSession(sameFallback.getSessionId())
            val repeated = vm.awaitState { it.activeSessionId == sameFallback.getSessionId() }
            assertTrue(repeated.sessionWarnings.isEmpty())
            vm.closeForTest()
        }

    @Test
    fun sessionWarnings_failedAdoptionKeepsCurrentNotices_andDoesNotMarkNewOnes() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            val current = h.createSession()
            current.appendMessage(UserMessage.ofText("Current conversation"))
            current.appendModelChange("gone", "first-model")
            val target = h.createSession()
            target.appendMessage(UserMessage.ofText("Target conversation"))
            target.appendModelChange("gone", "second-model")
            h.credentials.creds["zai"] = ApiKeyCredential("stored-key")
            h.settings.setActiveSessionId(current.getSessionId())

            val vm = h.newViewModel()
            val first = vm.awaitState { it.status == ChatStatus.Ready && it.sessionSummariesLoaded }
            val currentWarning = first.sessionWarnings.single()
            assertEquals("gone/first-model", currentWarning.args.first())

            h.failingDataStore.failWrites = true
            vm.switchSession(target.getSessionId())
            val failed = vm.awaitState { it.error?.res == R.string.error_settings_save }
            assertEquals(current.getSessionId(), failed.activeSessionId)
            assertEquals(listOf(currentWarning), failed.sessionWarnings)

            h.failingDataStore.failWrites = false
            vm.switchSession(target.getSessionId())
            val adopted = vm.awaitState { it.activeSessionId == target.getSessionId() }
            val warnedModels = adopted.sessionWarnings.map { it.args.first() }
            assertEquals(listOf("gone/second-model"), warnedModels)
            vm.dismissSessionWarning(adopted.sessionWarnings.single())
            vm.awaitState { it.sessionWarnings.isEmpty() }
            vm.closeForTest()
        }

    @Test
    fun initActiveSessionWriteFailure_isFailed_neverReady() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            h.seedStartupDefault("zai", "glm-4.7")
            h.credentials.creds["zai"] = ApiKeyCredential("stored-key")
            h.failingDataStore.failWrites = true

            val vm = h.newViewModel()
            val state = vm.awaitState { it.status != ChatStatus.Loading }
            assertEquals(ChatStatus.Failed, state.status)
            assertNotNull(state.error)
            assertNull(state.activeSessionId)
            assertNull(h.settings.currentSettings().activeSessionId)
            assertTrue(state.messages.isEmpty())

            vm.closeForTest()
        }

    @Test
    fun newSession_isAbsentFromSummaries_untilTheFirstUserMessageCommits() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            val vm = h.newViewModel()
            vm.awaitState { it.status == ChatStatus.NeedsConfiguration }
            vm.configure(apiKey = "k")
            vm.awaitState { it.status == ChatStatus.Ready }
            val firstId = vm.uiState.value.activeSessionId!!
            // The background build has landed — with zero rows for a fresh app.
            vm.awaitState { it.sessionSummariesLoaded }
            assertEquals(0, vm.uiState.value.sessionSummaries.size)

            vm.exchange(h, "Hello", "world")
            vm.awaitState { it.sessionSummaries.size == 1 }
            val listed = vm.uiState.value.sessionSummaries.single()
            assertEquals(firstId, listed.id)
            assertEquals(3, listed.messageCount)
            assertEquals("Hello", listed.firstMessage)

            // A new chat has no drawer row until its first user message.
            vm.newSession()
            val fresh = vm.awaitState { it.activeSessionId != firstId }
            assertEquals(1, fresh.sessionSummaries.size)
            assertTrue(fresh.sessionSummaries.none { it.id == fresh.activeSessionId })

            // The first user message creates the file and the row, before the
            // assistant response completes.
            val gate = CompletableDeferred<Unit>()
            h.scriptedStreams.add(h.gatedStream("never", gate))
            vm.onDraftChange("Second")
            vm.send()
            vm.awaitState { it.isStreaming }
            vm.awaitState {
                it.sessionSummaries.any { s ->
                    s.id == fresh.activeSessionId && s.messageCount == 2
                }
            }
            vm.stop()
            vm.awaitState {
                it.sessionSummaries.any { s ->
                    s.id == fresh.activeSessionId && s.messageCount == 3
                }
            }

            vm.closeForTest()
        }

    @Test
    fun storageFailure_fromPrompt_surfacesSaveError_andTheNextPromptStillWorks() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            val vm = h.newViewModel()
            vm.awaitState { it.status == ChatStatus.NeedsConfiguration }
            vm.configure(apiKey = "k")
            vm.awaitState { it.status == ChatStatus.Ready }
            val sessionId = vm.uiState.value.activeSessionId!!

            // The directory becomes read-only: the first user message's file
            // creation fails inside prompt() and the run fails.
            h.denyWrites = true
            h.scriptedStreams.add(
                h.gatedStream(
                    "world",
                    CompletableDeferred<Unit>().apply {
                        complete(Unit)
                    }
                )
            )
            vm.onDraftChange("Hello")
            vm.send()
            vm.awaitState { it.error != null && !it.isStreaming }
            assertEquals(UiString(R.string.error_session_save), vm.uiState.value.error)
            assertNull(h.stored(sessionId))

            // The in-memory tree kept the run's entries; the next prompt
            // works and the recovery flush writes everything.
            h.denyWrites = false
            vm.dismissError()
            h.scriptedStreams.add(
                h.gatedStream(
                    "fine",
                    CompletableDeferred<Unit>().apply {
                        complete(Unit)
                    }
                )
            )
            vm.onDraftChange("Again")
            vm.send()
            vm.awaitState { !it.isStreaming && it.messages.size >= 4 }
            assertNull(vm.uiState.value.error)
        }

    // ---- tree navigation ----

    @Test
    fun navigateToAssistantEntry_truncatesTranscript_andRoundtripPreservesBranches() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            val vm = h.newViewModel()
            vm.awaitState { it.status == ChatStatus.NeedsConfiguration }
            vm.configure(apiKey = "k")
            vm.awaitState { it.status == ChatStatus.Ready }
            val sessionId = vm.uiState.value.activeSessionId!!

            vm.exchange(h, "Hello", "world")
            vm.exchange(h, "Again", "fine")
            vm.awaitState {
                it.sessionSummaries.firstOrNull { s -> s.id == sessionId }?.messageCount ==
                    5
            }
            assertEquals(5, vm.uiState.value.treeRows.size)
            assertTrue(vm.uiState.value.treeRows.last().isCurrentLeaf)

            // Transcript truncates to the root..entry path; tree rows keep every
            // entry.
            val assistantEntryId = vm.uiState.value.treeRows[2].id
            vm.navigateToTreeEntry(assistantEntryId)
            val truncated = vm.awaitState { it.messages.size == 3 }
            assertEquals(5, truncated.treeRows.size)
            assertEquals(assistantEntryId, truncated.treeRows.first { it.isCurrentLeaf }.id)
            assertTrue(truncated.treeRows[0].isOnActivePath)
            assertFalse(truncated.treeRows[4].isOnActivePath)
            assertEquals("world", truncated.messages[2].singleText())

            // A new exchange from here forks: the new user message becomes a
            // sibling of the old one under the same assistant entry.
            vm.exchange(h, "Third", "forked")
            vm.awaitState {
                it.messages.size == 5 &&
                    it.sessionSummaries.firstOrNull { s -> s.id == sessionId }?.messageCount == 7
            }

            vm.closeForTest()
            val vm2 = h.newViewModel()
            val restored = vm2.awaitState {
                it.status == ChatStatus.Ready &&
                    it.activeSessionId == sessionId
            }
            // The reload resumes at the last entry in file order: the fork's
            // branch, with every entry still in the tree panel.
            assertEquals(5, restored.messages.size)
            assertEquals("Third", restored.messages[3].singleText())
            assertEquals(7, restored.treeRows.size)
            vm2.closeForTest()
        }

    @Test
    fun navigateToUserMessage_restoresDraft_andNextSendForksAsSibling() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            val vm = h.newViewModel()
            vm.awaitState { it.status == ChatStatus.NeedsConfiguration }
            vm.configure(apiKey = "k")
            vm.awaitState { it.status == ChatStatus.Ready }
            val sessionId = vm.uiState.value.activeSessionId!!

            vm.exchange(h, "Hello", "world")
            vm.awaitState {
                it.sessionSummaries.firstOrNull { s -> s.id == sessionId }?.messageCount ==
                    3
            }

            // Re-edit: the leaf resets onto the prompt baseline entry (the
            // first user message's parent); the tree keeps every entry.
            val userEntryId = vm.uiState.value.treeRows[1].id
            vm.navigateToTreeEntry(userEntryId)
            val reedit = vm.awaitState { it.draft == "Hello" }
            assertEquals(1, reedit.messages.size)
            assertEquals(3, reedit.treeRows.size)
            assertTrue(reedit.canSend)

            // The next send appends as a sibling under the prompt baseline,
            // not a child of the old exchange.
            vm.exchange(h, "Hello edited", "rewritten")
            val resent = vm.awaitState {
                it.messages.size == 3 &&
                    it.sessionSummaries.firstOrNull { s -> s.id == sessionId }?.messageCount == 5
            }
            assertEquals("Hello edited", resent.messages[1].singleText())

            val rows = vm.uiState.value.treeRows
            assertEquals(5, rows.size)
            assertTrue(rows[1].isCurrentLeaf || rows[2].isCurrentLeaf)
            // The re-edit forked as a sibling of the original user message,
            // the active branch sorting first.
            assertEquals(rows[0].id, rows[1].parentId)
            assertEquals(rows[0].id, rows[3].parentId)

            vm.closeForTest()
        }

    @Test
    fun navigateToUserMessage_preservesNonBlankDraft() = runTest(mainDispatcherRule.scheduler) {
        val h = harness()
        val vm = h.newViewModel()
        vm.awaitState { it.status == ChatStatus.NeedsConfiguration }
        vm.configure(apiKey = "k")
        vm.awaitState { it.status == ChatStatus.Ready }

        vm.exchange(h, "Hello", "world")
        vm.awaitState { it.treeRows.size == 3 }

        vm.onDraftChange("half-typed draft")
        val userEntryId = vm.uiState.value.treeRows[1].id
        vm.navigateToTreeEntry(userEntryId)

        // Navigation loads the re-edit text only into an empty draft; a typed
        // draft is never clobbered.
        val state = vm.awaitState { it.messages.size == 1 }
        assertEquals("half-typed draft", state.draft)

        vm.closeForTest()
    }

    @Test
    fun navigateToCurrentLeaf_orUnknownEntry_isRejectedSafely() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            val vm = h.newViewModel()
            vm.awaitState { it.status == ChatStatus.NeedsConfiguration }
            vm.configure(apiKey = "k")
            vm.awaitState { it.status == ChatStatus.Ready }

            vm.exchange(h, "Hello", "world")
            val leafId = vm.uiState.value.treeRows.last().id

            vm.navigateToTreeEntry(leafId)
            vm.awaitState { it.error == UiString(R.string.error_already_at_point) }
            assertEquals(3, vm.uiState.value.messages.size)
            vm.dismissError()

            vm.navigateToTreeEntry("no-such-entry")
            vm.awaitState { it.error != null }
            assertEquals(3, vm.uiState.value.messages.size)

            vm.closeForTest()
        }

    @Test
    fun navigateWhileStreaming_isBusyRejected() = runTest(mainDispatcherRule.scheduler) {
        val h = harness()
        val vm = h.newViewModel()
        vm.awaitState { it.status == ChatStatus.NeedsConfiguration }
        vm.configure(apiKey = "k")
        vm.awaitState { it.status == ChatStatus.Ready }

        vm.exchange(h, "Hello", "world")
        val firstEntry = vm.uiState.value.treeRows[0].id

        val gate = CompletableDeferred<Unit>()
        h.scriptedStreams.add(h.gatedStream("slow", gate))
        vm.onDraftChange("Second")
        vm.send()
        vm.awaitState { it.isStreaming }

        vm.navigateToTreeEntry(firstEntry)
        vm.awaitState { it.error != null }
        assertEquals(4, vm.uiState.value.messages.size) // user message already committed
        vm.dismissError()

        gate.complete(Unit)
        vm.awaitState { !it.isStreaming && it.messages.size == 5 }
        vm.awaitState { it.sessionSummaries.firstOrNull()?.messageCount == 5 }

        vm.closeForTest()
    }

    @Test
    fun setTreeFilter_reprojectsRowsInMemory() = runTest(mainDispatcherRule.scheduler) {
        val h = harness()
        val vm = h.newViewModel()
        vm.awaitState { it.status == ChatStatus.NeedsConfiguration }
        vm.configure(apiKey = "k")
        vm.awaitState { it.status == ChatStatus.Ready }

        vm.exchange(h, "Hello", "world")
        vm.setTreeFilter(TreeFilter.USER_ONLY)
        val filtered = vm.awaitState { it.treeFilter == TreeFilter.USER_ONLY }.treeRows
        assertEquals(1, filtered.size)
        assertEquals("You: Hello", (filtered[0].body as TreeRowBody.Text).preview)
        vm.setTreeFilter(TreeFilter.DEFAULT)
        assertEquals(3, vm.uiState.value.treeRows.size)

        vm.closeForTest()
    }

    // ---- thinking block projection ----

    private fun TranscriptRow.message(): Message = (this as TranscriptRow.Chat).message

    private fun TranscriptRow.assistant(): AssistantMessage = message() as AssistantMessage

    private fun TranscriptRow.singleText(): String = when (val m = message()) {
        is UserMessage -> m.content.textContent()
        is AssistantMessage -> m.content.textContent()
        is ToolResultMessage -> m.content.textContent()
        is SystemMessage -> m.content.joinToString("") { it.text }
    }

    private fun TranscriptRow.errorMessage(): String? = assistant().errorMessage

    private fun AssistantMessage.singleText(): String = content.textContent()

    @Test
    fun projection_carriesRuntimeContent_verbatim() = runTest(mainDispatcherRule.scheduler) {
        val h = harness()
        val vm = h.newViewModel()
        vm.awaitState { it.status == ChatStatus.NeedsConfiguration }
        vm.configure(apiKey = "k")
        vm.awaitState { it.status == ChatStatus.Ready }

        val assistant = h.assistant("").copy(
            content = listOf(
                ThinkingContent("alpha"),
                ThinkingContent("beta"),
                TextContent("first"),
                ThinkingContent("   "),
                TextContent("  "),
                TextContent("second"),
                ThinkingContent(" lone ")
            )
        )
        val session = h.createdAgents.last()
        val user = works.resolve.pathfinder.ai.UserMessage.ofText("hi")
        // Committed through the agent event sink: AgentSession appends
        // every MessageEnd to the tree in order.
        session.agent.processEvent(AgentEvent.MessageEnd(user))
        session.agent.processEvent(AgentEvent.MessageStart(assistant))
        session.agent.processEvent(AgentEvent.MessageEnd(assistant))

        val state = vm.awaitState { it.messages.size == 2 }
        // The projection passes the runtime message through untouched;
        // thinking-run merging and blank-part dropping are render-time
        // (pi's component does them there too).
        assertEquals(
            assistant,
            (state.messages[1] as TranscriptRow.Chat).message
        )
        assertEquals(user, (state.messages[0] as TranscriptRow.Chat).message)
        // The display preference is untouched by projection.
        assertEquals(state.showThinking, h.settings.currentSettings().showThinking)

        vm.closeForTest()
    }

    @Test
    fun streamingThinkingRunStaysTogetherAcrossBoundariesAndCommit() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            val vm = h.newViewModel()
            vm.awaitState { it.status == ChatStatus.NeedsConfiguration }
            vm.configure(apiKey = "k")
            vm.awaitState { it.status == ChatStatus.Ready }

            val events = Channel<AssistantMessageEvent>()
            h.scriptedStreams.add(events.receiveAsFlow())
            vm.onDraftChange("hi")
            vm.send()

            fun partial(vararg parts: Content) = h.assistant("").copy(content = parts.toList())
            suspend fun awaitTail(text: String): StreamingMessageUi =
                vm.awaitStreaming { it.streaming?.tail?.text == text }.streaming!!

            val empty = ThinkingContent("")
            val blank = ThinkingContent(" \n\t\uFEFF")
            val first = ThinkingContent(blank.thinking + "  Initial \n")
            val final = ThinkingContent(" Final\n next ")
            events.send(AssistantMessageEvent.Start(partial()))
            events.send(AssistantMessageEvent.ThinkingStart(0, partial(empty)))
            events.send(AssistantMessageEvent.ThinkingDelta(0, blank.thinking))
            mainDispatcherRule.scheduler.runCurrent()
            val invisible = vm.streamingState.value.streaming!!
            assertFalse(invisible.hasBody)
            assertNull(invisible.tail)
            assertTrue(invisible.blocks.isEmpty())

            events.send(AssistantMessageEvent.ThinkingDelta(0, "  Initial \n"))
            val initial = awaitTail("Initial")
            val initialTail = initial.tail!!
            assertTrue(initial.hasBody)
            assertTrue(initialTail.thinking)
            assertTrue(initial.blocks.isEmpty())

            events.send(AssistantMessageEvent.ThinkingEnd(0, first.thinking, partial(first)))
            events.send(AssistantMessageEvent.ThinkingStart(1, partial(first, empty)))
            events.send(AssistantMessageEvent.ThinkingDelta(1, blank.thinking))
            events.send(AssistantMessageEvent.ThinkingEnd(1, blank.thinking, partial(first, blank)))
            events.send(AssistantMessageEvent.ThinkingStart(2, partial(first, blank, empty)))
            mainDispatcherRule.scheduler.runCurrent()
            val opened = vm.streamingState.value.streaming!!
            assertTrue(opened.blocks.isEmpty())
            assertEquals(initialTail, opened.tail)

            events.send(AssistantMessageEvent.ThinkingDelta(2, "  Draft\n"))
            val draft = awaitTail("Initial\n\nDraft")
            assertTrue(draft.blocks.isEmpty())
            assertEquals(initialTail.index, draft.tail?.index)
            assertSame(initialTail.revision, draft.tail?.revision)

            events.send(AssistantMessageEvent.ThinkingDelta(2, " next  "))
            val expanded = awaitTail("Initial\n\nDraft\n next")
            assertSame(draft.blocks, expanded.blocks)
            assertSame(initialTail.revision, expanded.tail?.revision)

            events.send(
                AssistantMessageEvent.ThinkingEnd(2, final.thinking, partial(first, blank, final))
            )
            val corrected = awaitTail("Initial\n\nFinal\n next")
            assertTrue(corrected.blocks.isEmpty())
            assertEquals(initialTail.index, corrected.tail?.index)
            assertNotEquals(initialTail.revision, corrected.tail?.revision)

            events.send(
                AssistantMessageEvent.TextStart(3, partial(first, blank, final, TextContent("")))
            )
            events.send(AssistantMessageEvent.TextDelta(3, "Answer"))
            val withAnswer = awaitTail("Answer")
            assertFalse(withAnswer.tail!!.thinking)
            val thought = withAnswer.blocks.single() as MarkdownBlock.Thinking
            assertEquals("Initial\n\nFinal\n next", (thought.state as State.Success).content)

            events.send(
                AssistantMessageEvent.Done(
                    StopReason.STOP,
                    partial(first, blank, final, TextContent("Answer"))
                )
            )
            events.close()
            val done = vm.awaitState { !it.isStreaming }
            assertNull(vm.streamingState.value.streaming)
            val blocks = (done.messages.last() as TranscriptRow.Chat).blocks
            assertEquals(2, blocks.size)
            assertEquals(thought, blocks[0])
            assertEquals(
                "Answer",
                ((blocks[1] as MarkdownBlock.Text).state as State.Success).content
            )
            vm.closeForTest()
        }
}
