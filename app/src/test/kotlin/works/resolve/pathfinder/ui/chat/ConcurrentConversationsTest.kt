package works.resolve.pathfinder.ui.chat

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import works.resolve.pathfinder.R
import works.resolve.pathfinder.agent.AgentEvent
import works.resolve.pathfinder.agent.AgentTool
import works.resolve.pathfinder.agent.AgentToolResult
import works.resolve.pathfinder.agent.AgentToolUpdateCallback
import works.resolve.pathfinder.ai.AssistantMessage
import works.resolve.pathfinder.ai.AssistantMessageEvent
import works.resolve.pathfinder.ai.StopReason
import works.resolve.pathfinder.ai.TextContent
import works.resolve.pathfinder.ai.Tool
import works.resolve.pathfinder.ai.ToolCall
import works.resolve.pathfinder.ai.auth.ApiKeyCredential
import works.resolve.pathfinder.codingagent.core.MessageEntry

internal class ConcurrentConversationsTest : ChatHarnessTest() {
    private suspend fun ChatHarness.configuredChat(): ChatViewModel {
        credentials.creds["zai"] = ApiKeyCredential("stored-key")
        val vm = newViewModel()
        vm.awaitState { it.status == ChatStatus.Ready }
        return vm
    }

    private fun ChatViewModel.submit(text: String) {
        onDraftChange(text)
        send()
    }

    private suspend fun ChatViewModel.createChat(): String {
        val before = uiState.value.activeSessionId
        newSession()
        return awaitState { it.activeSessionId != before }.activeSessionId!!
    }

    private suspend fun ChatViewModel.select(id: String): ChatUiState {
        switchSession(id)
        return awaitState { it.activeSessionId == id }
    }

    @Test
    fun reattachesMidBlockAndStopsOnlyTheSelectedRunOnTheSameProvider() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            val vm = h.configuredChat()
            val a = vm.uiState.value.activeSessionId!!
            val events = Channel<AssistantMessageEvent>()
            h.scriptedStreams.add(events.receiveAsFlow())
            vm.submit("A")
            events.send(AssistantMessageEvent.Start(h.assistant("")))
            val empty = h.assistant("").copy(content = listOf(TextContent("")))
            events.send(AssistantMessageEvent.TextStart(0, empty))
            val prefix = "abc".repeat(10_000)
            events.send(AssistantMessageEvent.TextDelta(0, prefix))
            vm.awaitStreaming { it.streaming?.tail?.text == prefix }
            vm.onDraftChange("Draft A")

            val b = vm.createChat()
            assertNotEquals(a, b)
            assertFalse(vm.uiState.value.isStreaming)
            assertNull(vm.streamingState.value.streaming)
            h.scriptedStreams.add(h.gatedStream("never", CompletableDeferred()))
            vm.submit("B")
            vm.awaitStreaming { it.streaming != null }
            vm.submit("Steer B")
            vm.awaitState { it.queued.steering == listOf("Steer B") }
            vm.onDraftChange("Draft B")
            events.send(AssistantMessageEvent.TextDelta(0, " middle"))
            mainDispatcherRule.scheduler.runCurrent()
            assertNull(vm.streamingState.value.streaming?.tail)

            val returned = vm.select(a)
            assertEquals(setOf(a, b), returned.runs.keys)
            assertTrue(returned.runs.values.all { it.running })
            assertTrue(returned.queued.steering.isEmpty())
            assertEquals("Draft A", returned.draft)
            assertEquals("$prefix middle", vm.streamingState.value.streaming?.tail?.text)
            val second = vm.select(b)
            assertEquals("Draft B", second.draft)
            assertEquals(listOf("Steer B"), second.queued.steering)
            vm.stop()
            val stopped = vm.awaitState { !it.isStreaming && it.runs.keys == setOf(a) }
            assertEquals(StopReason.ABORTED, stopped.lastAssistant.stopReason)

            assertTrue(vm.select(a).isStreaming)
            val full = "$prefix middle end"
            events.send(AssistantMessageEvent.TextDelta(0, " end"))
            vm.awaitStreaming { it.streaming?.tail?.text == full }
            events.send(AssistantMessageEvent.Done(StopReason.STOP, h.assistant(full)))
            events.close()
            val done = vm.awaitState { it.runs.isEmpty() && it.messages.size == 3 }
            assertEquals(listOf(TextContent(full)), done.lastAssistant.content)
            assertEquals(listOf(a, b), h.createdManagers.map { it.getSessionId() })
            assertEquals(listOf("zai", "zai"), h.streamedModels.map { it.provider })
            assertEquals(3, h.stored(a)!!.getEntries().filterIsInstance<MessageEntry>().size)
            vm.closeForTest()
        }

    @Test
    fun toolFinishesOffscreenAndItsReleasedSessionReopensFromHistory() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            val vm = h.configuredChat()
            val a = vm.uiState.value.activeSessionId!!
            val release = CompletableDeferred<Unit>()
            val tool = object : AgentTool {
                override val label = "lookup"
                override val definition =
                    Tool(label, label, buildJsonObject { put("type", "object") })
                override suspend fun execute(
                    toolCallId: String,
                    arguments: JsonObject,
                    onUpdate: AgentToolUpdateCallback
                ): AgentToolResult {
                    release.await()
                    return AgentToolResult(listOf(TextContent("A result")))
                }
            }
            h.createdAgents.single().setActiveTool(tool.label, tool)
            val call = ToolCall("call", tool.label, JsonObject(emptyMap()))
            val response = h.assistant("", StopReason.TOOL_USE).copy(content = listOf(call))
            h.scriptedStreams.add(flowOf(AssistantMessageEvent.Done(StopReason.TOOL_USE, response)))
            vm.submit("Use tool")
            vm.awaitState { it.messages.filterIsInstance<TranscriptRow.Tool>().any { it.running } }
            val b = vm.createChat()
            val gate = CompletableDeferred<Unit>()
            h.scriptedStreams.add(h.gatedStream("B response", gate))
            vm.submit("B")
            vm.awaitStreaming { it.streaming != null }
            h.scriptedStreams.add(
                flowOf(AssistantMessageEvent.Done(StopReason.STOP, h.assistant("finished A")))
            )
            release.complete(Unit)
            val updated = vm.awaitState { state ->
                state.runs.keys == setOf(b) && state.sessionSummaries.any {
                    it.id == a && "finished A" in it.allMessagesText
                }
            }
            assertEquals(b, updated.activeSessionId)
            assertTrue(updated.isStreaming)
            assertTrue(updated.messages.none { it is TranscriptRow.Tool })
            val reopened = vm.select(a)
            val row = reopened.messages.filterIsInstance<TranscriptRow.Tool>().single()
            assertEquals(listOf(TextContent("A result")), row.result?.content)
            assertEquals(listOf(TextContent("finished A")), reopened.lastAssistant.content)
            assertEquals(listOf(a, b, a), h.createdManagers.map { it.getSessionId() })
            gate.complete(Unit)
            vm.awaitState { it.runs.isEmpty() }
            vm.closeForTest()
        }

    @Test
    fun retryAndCompactionStayOnTheirConversation() = runTest(mainDispatcherRule.scheduler) {
        val h = harness()
        val vm = h.configuredChat()
        val a = vm.uiState.value.activeSessionId!!
        val session = h.createdAgents.single()
        h.scriptedStreams.add(h.errorStream(h.assistant("", StopReason.ERROR, "terminated")))
        vm.submit("A")
        val retry = vm.awaitState { it.retryStatus != null }.retryStatus
        val b = vm.createChat()
        assertNull(vm.uiState.value.retryStatus)
        h.scriptedStreams.add(h.gatedStream("B", CompletableDeferred()))
        vm.submit("B")
        vm.awaitStreaming { it.streaming != null }
        assertEquals(retry, vm.select(a).retryStatus)
        val gate = CompletableDeferred<Unit>()
        h.scriptedStreams.add(h.gatedStream("recovered", gate))
        vm.awaitStreaming { it.streaming != null }
        session.agent.processEvent(
            AgentEvent.CompactionStart(AgentEvent.CompactionReason.THRESHOLD)
        )
        vm.awaitState { it.isCompacting }
        assertFalse(vm.select(b).isCompacting)
        vm.stop()
        vm.awaitState { !it.isStreaming }
        assertTrue(vm.select(a).isCompacting)
        session.agent.processEvent(
            AgentEvent.CompactionEnd(
                AgentEvent.CompactionReason.THRESHOLD,
                aborted = false,
                willRetry = false
            )
        )
        gate.complete(Unit)
        vm.awaitState { !it.isCompacting && it.retryStatus == null && it.runs.isEmpty() }
        vm.closeForTest()
    }

    @Test
    fun failedSelectionDoesNotDisposeOrDuplicateAnUnlistedRun() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            val vm = h.configuredChat()
            val a = vm.uiState.value.activeSessionId!!
            val events = Channel<AssistantMessageEvent>()
            h.scriptedStreams.add(events.receiveAsFlow())
            vm.submit("Before headers")
            vm.awaitState { it.isStreaming && it.runs[a]?.prompt == "Before headers" }
            val b = vm.createChat()
            assertTrue(vm.uiState.value.sessionSummaries.isEmpty())
            h.failingDataStore.failWrites = true
            vm.switchSession(a)
            val failed = vm.awaitState { it.error?.res == R.string.error_settings_save }
            assertEquals(b, failed.activeSessionId)
            assertTrue(failed.runs.getValue(a).running)
            h.failingDataStore.failWrites = false
            val returned = vm.select(a)
            assertNull(returned.error)
            assertTrue(returned.isStreaming)
            assertEquals(2, h.createdManagers.size)
            vm.stop()
            vm.awaitState { it.runs.isEmpty() }
            vm.closeForTest()
        }

    @Test
    fun credentialReadFailureClearsOnRetryWithoutDismissingTheSnackbar() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            val vm = h.configuredChat()
            h.credentials.failWrites = true
            vm.submit("First")
            val rejected = vm.awaitState { it.error != null }
            assertEquals(R.string.error_prompt_auth, rejected.error?.res)
            assertTrue(h.streamedModels.isEmpty())
            assertTrue(rejected.messages.isEmpty())

            h.credentials.failWrites = false
            vm.submit("Retry")
            val retry = vm.awaitState { it.isStreaming }
            assertNull(retry.error)
            vm.stop()
            vm.awaitState { it.runs.isEmpty() }
        }

    @Test
    fun dismissingAScreenErrorDoesNotDiscardTheConversationFailure() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            val vm = h.configuredChat()
            h.credentials.failWrites = true
            vm.submit("Question")
            val failure = vm.awaitState { it.error != null }.error
            h.credentials.failWrites = false
            vm.switchSession("missing")
            vm.awaitState { it.error?.res == R.string.error_session_missing }
            vm.dismissError()
            mainDispatcherRule.scheduler.runCurrent()
            assertEquals(failure, vm.uiState.value.error)
            vm.dismissError()
            vm.awaitState { it.error == null && it.runs.isEmpty() }
        }

    @Test
    fun failedAuthDuringSessionCreationKeepsTheCurrentChat() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            val vm = h.configuredChat()
            val id = vm.uiState.value.activeSessionId
            h.credentials.failWrites = true
            vm.newSession()
            val failed = vm.awaitState { it.error != null }
            assertEquals(R.string.error_provider_status, failed.error?.res)
            assertEquals(id, failed.activeSessionId)
            assertEquals(id, h.settings.currentSettings().activeSessionId)
        }

    @Test
    fun failedRetryHasItsOwnSnackbarEvenWhenTheMessageIsUnchanged() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            val vm = h.configuredChat()
            h.credentials.failWrites = true
            vm.submit("First")
            val first = vm.awaitState { it.error != null && it.runs.isNotEmpty() }
            vm.submit("Retry")
            vm.awaitState { it.error == first.error && it.runs != first.runs }
            vm.dismissError(first)
            mainDispatcherRule.scheduler.runCurrent()
            assertEquals(first.error, vm.uiState.value.error)
        }

    @Test
    fun lateSnackbarDismissalCannotClearAnotherChatsIdenticalError() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            val vm = h.configuredChat()
            h.credentials.failWrites = true
            vm.submit("A")
            val first = vm.awaitState { it.error != null }
            h.credentials.failWrites = false
            val b = vm.createChat()
            h.credentials.failWrites = true
            vm.submit("B")
            vm.awaitState { it.error == first.error && it.runs[b]?.running == false }
            vm.dismissError(first)
            mainDispatcherRule.scheduler.runCurrent()
            assertEquals(first.error, vm.uiState.value.error)
            assertTrue(b in vm.uiState.value.runs)
        }

    @Test
    fun offscreenSaveErrorStaysOnItsConversationUntilDismissed() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            val vm = h.configuredChat()
            val a = vm.uiState.value.activeSessionId!!
            val gate = CompletableDeferred<Unit>()
            h.scriptedStreams.add(h.gatedStream("finish", gate))
            vm.submit("A")
            vm.awaitState { it.sessionSummaries.any { row -> row.id == a } }
            val b = vm.createChat()
            h.scriptedStreams.add(h.gatedStream("B", CompletableDeferred()))
            vm.submit("B")
            vm.awaitStreaming { it.streaming != null }

            // Prevent the final append to A without affecting the other session file.
            assertTrue(h.liveManager(a).getSessionFile()!!.delete())
            gate.complete(Unit)
            val failed = vm.awaitState { it.runs[a]?.running == false }
            assertEquals(b, failed.activeSessionId)
            assertNull(failed.error)
            assertTrue(failed.isStreaming)
            assertEquals(R.string.error_session_save, vm.select(a).error?.res)
            assertNull(vm.select(b).error)
            assertEquals(R.string.error_session_save, vm.select(a).error?.res)
            vm.dismissError()
            vm.awaitState { it.error == null && a !in it.runs }
            vm.select(b)
            vm.stop()
            vm.awaitState { it.runs.isEmpty() }
            vm.closeForTest()
        }

    private val ChatUiState.lastAssistant: AssistantMessage
        get() = (messages.last() as TranscriptRow.Chat).message as AssistantMessage
}
