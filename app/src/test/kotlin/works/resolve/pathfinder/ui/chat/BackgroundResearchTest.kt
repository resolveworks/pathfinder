package works.resolve.pathfinder.ui.chat

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import works.resolve.pathfinder.R
import works.resolve.pathfinder.ai.auth.ApiKeyCredential

internal class BackgroundResearchTest : ChatHarnessTest() {
    private fun configuredHarness() = harness().apply {
        credentials.creds["zai"] = ApiKeyCredential("stored-key")
    }

    @Test
    fun deniedStartKeepsTheDraftAndDoesNotSubmitAPrompt() = runTest(mainDispatcherRule.scheduler) {
        val h = configuredHarness()
        val repository = h.newRepository { false }
        val vm = h.newViewModel(conversations = repository)
        vm.awaitState { it.status == ChatStatus.Ready }
        vm.onDraftChange("Question")
        vm.send()
        val state = vm.awaitState { it.error?.res == R.string.error_research_start }
        assertEquals("Question", state.draft)
        assertTrue(state.messages.isEmpty())
        assertTrue(repository.runs.value.isEmpty())
        assertTrue(h.streamedModels.isEmpty())
    }

    @Test
    fun oneServiceAndIndependentNotificationStops() = runTest(mainDispatcherRule.scheduler) {
        val h = configuredHarness()
        var starts = 0
        val repository = h.newRepository {
            starts++
            true
        }
        val vm = h.newViewModel(conversations = repository)
        val a = vm.awaitState { it.status == ChatStatus.Ready }.activeSessionId!!
        vm.onDraftChange("A")
        vm.send()
        val token = vm.awaitState { it.isStreaming }.runs.getValue(a).token
        vm.newSession()
        val b = vm.awaitState { it.activeSessionId != a }.activeSessionId!!
        vm.onDraftChange("B")
        vm.send()
        vm.awaitState { it.isStreaming && it.runs.size == 2 }
        clearViewModel(vm)
        assertEquals(1, starts)
        repository.stopRun(token)
        mainDispatcherRule.scheduler.runCurrent()
        assertEquals(setOf(b), repository.runs.value.keys)

        val returned = h.newViewModel(conversations = repository)
        returned.switchSession(a)
        returned.awaitState { it.status == ChatStatus.Ready && it.activeSessionId == a }
        returned.onDraftChange("A again")
        returned.send()
        returned.awaitState { it.isStreaming && it.runs.size == 2 }
        repository.stopRun(token)
        mainDispatcherRule.scheduler.runCurrent()
        assertTrue(returned.uiState.value.isStreaming)
        assertEquals(3, h.streamedModels.size)
        assertEquals(1, starts)
        repository.stopRun(repository.runs.value.getValue(b).token)
        returned.stop()
        returned.awaitState { it.runs.isEmpty() }
        returned.onDraftChange("New batch")
        returned.send()
        returned.awaitState { it.isStreaming }
        assertEquals(2, starts)
        returned.stop()
        returned.awaitState { it.runs.isEmpty() }
    }

    @Test
    fun notificationOpensTheLiveWriterBeforeScreenInitialization() =
        runTest(mainDispatcherRule.scheduler) {
            val h = configuredHarness()
            val repository = h.newRepository()
            val vm = h.newViewModel(conversations = repository)
            val a = vm.awaitState { it.status == ChatStatus.Ready }.activeSessionId!!
            h.scriptedStreams.add(h.gatedStream("done", CompletableDeferred()))
            vm.onDraftChange("A")
            vm.send()
            vm.awaitStreaming { it.streaming != null }
            val token = repository.runs.value.getValue(a).token
            vm.newSession()
            vm.awaitState { it.activeSessionId != a }
            clearViewModel(vm)

            val returned = h.newViewModel(conversations = repository)
            returned.openRun(token)
            returned.awaitState {
                it.status == ChatStatus.Ready && it.activeSessionId == a &&
                    it.isStreaming
            }
            returned.awaitStreaming { it.streaming != null }
            assertEquals(2, h.createdManagers.size)
            assertEquals(1, h.streamedModels.size)
            returned.stop()
            returned.awaitState { it.runs.isEmpty() }
        }

    @Test
    fun notificationStopDuringAuthPreventsALateRequest() = runTest(mainDispatcherRule.scheduler) {
        val h = configuredHarness()
        val repository = h.newRepository()
        val vm = h.newViewModel(conversations = repository)
        vm.awaitState { it.status == ChatStatus.Ready }
        val auth = CompletableDeferred<Unit>()
        h.credentials.beforeRead = { auth.await() }
        vm.onDraftChange("Question")
        vm.send()
        val waiting = vm.awaitState { it.runs.isNotEmpty() }
        assertFalse(waiting.isStreaming)
        repository.stopRun(waiting.runs.values.single().token)
        vm.awaitState { it.runs.isEmpty() }
        auth.complete(Unit)
        mainDispatcherRule.scheduler.runCurrent()
        assertTrue(h.streamedModels.isEmpty())
    }

    @Test
    fun timeoutStopsAllRunsAndReleasesProtection() = runTest(mainDispatcherRule.scheduler) {
        val h = configuredHarness()
        var starts = 0
        val repository = h.newRepository {
            starts++
            true
        }
        val vm = h.newViewModel(conversations = repository)
        val a = vm.awaitState { it.status == ChatStatus.Ready }.activeSessionId!!
        vm.onDraftChange("A")
        vm.send()
        vm.awaitState { it.isStreaming }
        vm.newSession()
        vm.awaitState { it.activeSessionId != a }
        vm.onDraftChange("B")
        vm.send()
        vm.awaitState { it.isStreaming && it.runs.size == 2 }
        repository.interruptResearch()
        val failed = vm.awaitState { state ->
            !state.isStreaming && state.runs.values.none { it.running }
        }
        assertEquals(2, failed.runs.size)
        assertEquals(R.string.error_research_interrupted, failed.error?.res)
        vm.switchSession(a)
        val other = vm.awaitState { it.activeSessionId == a }
        assertEquals(R.string.error_research_interrupted, other.error?.res)
        vm.onDraftChange("Retry")
        vm.send()
        vm.awaitState { it.isStreaming }
        assertEquals(2, starts)
        vm.stop()
        vm.awaitState { it.runs.values.none { run -> run.running } }
    }
}
