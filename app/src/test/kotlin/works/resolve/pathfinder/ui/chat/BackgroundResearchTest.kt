package works.resolve.pathfinder.ui.chat

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import works.resolve.pathfinder.R
import works.resolve.pathfinder.ai.auth.ApiKeyCredential
import works.resolve.pathfinder.ai.auth.OAuthCredential
import works.resolve.pathfinder.awaitResearchCompletion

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
    fun overlappingRunsShareAStartButNotStopTokens() = runTest(mainDispatcherRule.scheduler) {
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
    fun openingByTokenBeforeInitializationReattachesWithoutResubmitting() =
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
            assertEquals(1, h.streamedModels.size)
            returned.stop()
            returned.awaitState { it.runs.isEmpty() }
        }

    @Test
    fun stoppingByTokenDuringAuthPreventsALateRequest() = runTest(mainDispatcherRule.scheduler) {
        val h = configuredHarness()
        val repository = h.newRepository()
        val vm = h.newViewModel(conversations = repository)
        vm.awaitState { it.status == ChatStatus.Ready }
        // A configured snapshot bypasses preflight. Remove the credential to exercise
        // the live check used when the provider is no longer configured.
        vm.removeProviderCredential("zai")
        vm.awaitState { it.providerOptions.none { p -> p.id == "zai" && p.configured } }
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
    fun researchCompletionWaitsForCredentialCommitAfterStop() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            val rotated = OAuthCredential("new", "rotated", Long.MAX_VALUE)
            h.credentials.creds["zai"] = OAuthCredential("old", "expired", 0)
            h.oauthZai.refreshFn = { rotated }
            val refresh = CompletableDeferred<Unit>()
            val writing = CompletableDeferred<Unit>()
            val commit = CompletableDeferred<Unit>()
            h.credentials.beforeCommit = {
                writing.complete(Unit)
                commit.await()
            }
            h.scriptedStreams.add(
                h.gatedStream("reply", CompletableDeferred()).onStart {
                    refresh.await()
                    h.modelRuntime.models.getAuth("zai")
                }
            )
            val repository = h.newRepository()
            val vm = h.newViewModel(conversations = repository)
            vm.awaitState { it.status == ChatStatus.Ready }
            vm.onDraftChange("Question")
            vm.send()
            val token = vm.awaitState { it.isStreaming }.runs.values.single().token
            val protection = launch(start = CoroutineStart.UNDISPATCHED) {
                repository.awaitResearchCompletion(h.modelRuntime, repository.runs.value) {}
            }
            clearViewModel(vm)
            mainDispatcherRule.scheduler.runCurrent()
            refresh.complete(Unit)
            writing.await()
            repository.stopRun(token)
            repository.runs.first { it.isEmpty() }
            mainDispatcherRule.scheduler.runCurrent()
            assertFalse(protection.isCompleted)

            commit.complete(Unit)
            protection.join()
            assertEquals(rotated, h.credentials.read("zai"))
        }

    @Test
    fun researchCompletionWaitsForRunsStartedDuringCredentialWrite() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            h.credentials.creds["zai"] = OAuthCredential("old", "expired", 0)
            val repository = h.newRepository()
            val vm = h.newViewModel(conversations = repository)
            vm.awaitState { it.status == ChatStatus.Ready }
            val writing = CompletableDeferred<Unit>()
            val commit = CompletableDeferred<Unit>()
            h.credentials.beforeCommit = {
                writing.complete(Unit)
                commit.await()
            }
            launch { h.modelRuntime.models.getAuth("zai") }
            writing.await()
            val protection = launch(start = CoroutineStart.UNDISPATCHED) {
                repository.awaitResearchCompletion(h.modelRuntime, emptyMap()) {}
            }
            vm.onDraftChange("New question")
            vm.send()
            vm.awaitState { it.isStreaming }
            commit.complete(Unit)
            mainDispatcherRule.scheduler.runCurrent()
            assertFalse(protection.isCompleted)
            vm.stop()
            protection.join()
        }

    @Test
    fun interruptionFailsBothRunsAndRetryStartsAgain() = runTest(mainDispatcherRule.scheduler) {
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
