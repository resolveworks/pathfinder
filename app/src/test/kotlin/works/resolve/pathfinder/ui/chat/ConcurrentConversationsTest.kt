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
import works.resolve.pathfinder.agent.AgentTool
import works.resolve.pathfinder.agent.AgentToolResult
import works.resolve.pathfinder.agent.AgentToolUpdateCallback
import works.resolve.pathfinder.ai.AssistantMessage
import works.resolve.pathfinder.ai.AssistantMessageEvent
import works.resolve.pathfinder.ai.StopReason
import works.resolve.pathfinder.ai.TextContent
import works.resolve.pathfinder.ai.Tool
import works.resolve.pathfinder.ai.ToolCall
import works.resolve.pathfinder.ai.ToolResultMessage
import works.resolve.pathfinder.ai.Usage
import works.resolve.pathfinder.ai.auth.ApiKeyCredential
import works.resolve.pathfinder.ai.transport.SseEvent
import works.resolve.pathfinder.codingagent.core.CompactionEntry

internal class ConcurrentConversationsTest : ChatHarnessTest() {
    private suspend fun ChatHarness.configuredChat(): ChatViewModel {
        credentials.creds["zai"] = ApiKeyCredential("stored-key")
        val vm = newViewModel()
        vm.awaitState { it.status == ChatStatus.Ready }
        return vm
    }

    private suspend fun ChatViewModel.removeKey() {
        removeProviderCredential("zai")
        awaitState { it.modelOptions.isEmpty() }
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
            assertEquals(listOf("zai", "zai"), h.streamedModels.map { it.provider })
            val history = h.stored(a)!!
            assertEquals(history.getEntries(), history.getBranch())
            val displayed = done.messages.map { (it as TranscriptRow.Chat).message }
            assertEquals(displayed, history.buildSessionContext().messages)
            vm.closeForTest()
        }

    @Test
    fun toolFinishesOffscreenAndItsSavedResultMatchesTheReopenedChat() =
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
            val saved = h.stored(a)!!.buildSessionContext().messages
            assertEquals(row.result, saved.filterIsInstance<ToolResultMessage>().single())
            assertEquals(reopened.lastAssistant, saved.last())
            gate.complete(Unit)
            vm.awaitState { it.runs.isEmpty() }
            vm.closeForTest()
        }

    @Test
    fun retryRecoversWhileAnotherChatStreams() = runTest(mainDispatcherRule.scheduler) {
        val h = harness()
        val vm = h.configuredChat()
        val a = vm.uiState.value.activeSessionId!!
        h.scriptedStreams.add(h.errorStream(h.assistant("", StopReason.ERROR, "terminated")))
        vm.submit("A")
        val retry = vm.awaitState { it.retryStatus != null }.retryStatus
        val b = vm.createChat()
        assertNull(vm.uiState.value.retryStatus)
        h.scriptedStreams.add(h.gatedStream("B", CompletableDeferred()))
        vm.submit("B")
        vm.awaitStreaming { it.streaming != null }
        assertEquals(retry, vm.select(a).retryStatus)
        h.scriptedStreams.add(h.gatedStream("recovered", CompletableDeferred(Unit)))
        val done = vm.awaitState { it.retryStatus == null && it.runs.keys == setOf(b) }
        assertEquals(listOf(TextContent("recovered")), done.lastAssistant.content)
        assertTrue(vm.select(b).isStreaming)
        vm.stop()
        vm.awaitState { it.runs.isEmpty() }
    }

    @Test
    fun anotherChatCanFinishWhileTheFirstIsCompacting() = runTest(mainDispatcherRule.scheduler) {
        val h = harness()
        val vm = h.configuredChat()
        val a = vm.uiState.value.activeSessionId!!
        vm.exchange(h, "First question", "First answer")
        val events = Channel<SseEvent>()
        h.summaryEvents = events.receiveAsFlow()
        // Keep the latest turn large enough to leave the first exchange for summarization.
        val window = h.streamedModels.single().contextWindow
        val usage = Usage(input = window, totalTokens = window)
        val reply = h.assistant("Second answer").copy(usage = usage)
        h.scriptedStreams.add(flowOf(AssistantMessageEvent.Done(StopReason.STOP, reply)))
        vm.submit("x".repeat(100_000))
        vm.awaitState { it.isCompacting }
        events.send(SseEvent("""{"choices":[{"delta":{"content":"First turn summary"}}]}"""))

        vm.createChat()
        assertFalse(vm.uiState.value.isCompacting)
        vm.exchange(h, "B", "B answer")
        val other = vm.awaitState { it.runs.keys == setOf(a) }
        assertEquals(listOf(TextContent("B answer")), other.lastAssistant.content)
        assertFalse(other.isCompacting)
        assertTrue(vm.select(a).isCompacting)
        events.send(SseEvent("""{"choices":[{"delta":{},"finish_reason":"stop"}]}"""))
        events.send(SseEvent("[DONE]"))
        events.close()
        val done = vm.awaitState { !it.isCompacting && it.runs.isEmpty() }
        assertTrue(done.messages.any { it is TranscriptRow.Compacted })
        val summary = h.stored(a)!!.getBranch().filterIsInstance<CompactionEntry>().single()
        assertTrue("First turn summary" in summary.summary)
    }

    @Test
    fun failedSelectionPreservesTheOriginalUnlistedStream() =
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
            events.send(AssistantMessageEvent.Done(StopReason.STOP, h.assistant("Original reply")))
            events.close()
            val done = vm.awaitState { it.runs.isEmpty() }
            assertEquals(listOf(TextContent("Original reply")), done.lastAssistant.content)
            assertEquals(1, h.streamedModels.size)
            vm.closeForTest()
        }

    @Test
    fun credentialReadFailureClearsOnRetryWithoutDismissingTheSnackbar() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            val vm = h.configuredChat()
            vm.removeKey()
            h.credentials.failWrites = true
            vm.submit("First")
            val rejected = vm.awaitState { it.error != null }
            assertEquals(R.string.error_prompt_auth, rejected.error?.res)
            assertTrue(h.streamedModels.isEmpty())
            assertTrue(rejected.messages.isEmpty())

            h.credentials.failWrites = false
            // Auth appeared since the last snapshot: preflight must check the store.
            h.credentials.creds["zai"] = ApiKeyCredential("restored")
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
            vm.removeKey()
            vm.submit("Question")
            val failure = vm.awaitState { it.error != null }.error
            vm.switchSession("missing")
            vm.awaitState { it.error?.res == R.string.error_session_missing }
            vm.dismissError()
            mainDispatcherRule.scheduler.runCurrent()
            assertEquals(failure, vm.uiState.value.error)
            vm.dismissError()
            vm.awaitState { it.error == null && it.runs.isEmpty() }
        }

    @Test
    fun newChatsUseThePickerSnapshotWithoutRereadingCredentials() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            h.settingsManager.setEnabledModels(listOf("github-copilot/gpt-4.1"))
            val vm = h.configuredChat()
            h.credentials.beforeRead = { provider ->
                if (provider != "github-copilot") error("Unexpected read for $provider")
            }
            vm.saveProviderCredential("github-copilot", "key", emptyMap())
            vm.awaitState { it.scopedModelKeys == setOf("github-copilot/gpt-4.1") }
            val scoped = vm.createChat()
            assertEquals("github-copilot", vm.uiState.value.selectedModel?.providerId)
            vm.removeProviderCredential("github-copilot")
            vm.awaitState { it.modelOptions.none { m -> m.providerId == "github-copilot" } }
            h.credentials.beforeRead = { error("Unexpected read for $it") }
            val fallback = vm.createChat()
            assertNotEquals(scoped, fallback)
            assertEquals("zai", vm.uiState.value.selectedModel?.providerId)
            assertEquals(fallback, h.settings.currentSettings().activeSessionId)
            assertNull(vm.uiState.value.error)
        }

    @Test
    fun failedRetryHasItsOwnSnackbarEvenWhenTheMessageIsUnchanged() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            val vm = h.configuredChat()
            vm.removeKey()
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
            vm.removeKey()
            vm.submit("A")
            val first = vm.awaitState { it.error != null }
            vm.saveProviderCredential("zai", "key", emptyMap())
            vm.awaitState { it.modelOptions.isNotEmpty() }
            val b = vm.createChat()
            vm.removeKey()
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
            val listed = vm.awaitState { it.sessionSummaries.any { row -> row.id == a } }
            val b = vm.createChat()
            h.scriptedStreams.add(h.gatedStream("B", CompletableDeferred()))
            vm.submit("B")
            vm.awaitStreaming { it.streaming != null }

            // Prevent the final append to A without affecting the other session file.
            assertTrue(listed.sessionSummaries.single { it.id == a }.path.delete())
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
