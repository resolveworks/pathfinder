package works.resolve.pathfinder.ui.chat

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import works.resolve.pathfinder.ai.UserMessage
import works.resolve.pathfinder.ai.auth.ApiKeyCredential

internal class SessionSearchViewModelTest : ChatHarnessTest() {
    @Test
    fun sessionSearch_filtersInRecentOrderAndClearsResults() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            val older = h.createSession()
            older.appendMessage(UserMessage.ofText("zebra", 1L))
            val newer = h.createSession()
            newer.appendMessage(
                UserMessage.ofText("a long unrelated preamble before mentioning zebra", 2L)
            )
            h.seedStartupDefault("zai", "glm-4.7")
            h.credentials.creds["zai"] = ApiKeyCredential("stored-key")
            val vm = h.newViewModel()
            vm.awaitState { it.status == ChatStatus.Ready && it.sessionSummariesLoaded }

            val olderId = older.getSessionId()
            val newerId = newer.getSessionId()
            suspend fun resultsFor(query: String): List<String> {
                vm.onSessionSearchQueryChange(query)
                return vm.awaitState {
                    it.sessionSearchQuery == query
                }.sessionSearchResults.map { it.id }
            }

            assertEquals(listOf(newerId, olderId), resultsFor("zebra"))
            assertEquals(listOf(newerId), resultsFor("$newerId ZEBRA"))
            assertEquals(emptyList<String>(), resultsFor("zbra"))
            assertEquals(listOf(olderId), resultsFor(olderId))
            assertEquals(emptyList<String>(), resultsFor(""))

            vm.closeForTest()
        }

    @Test
    fun sessionSearch_refiltersAnActiveQueryWhenTheSameSessionSummaryRefreshes() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            val vm = h.newViewModel()
            vm.awaitState { it.status == ChatStatus.NeedsConfiguration }
            vm.configure(apiKey = "k")
            val sessionId = vm.awaitState { it.status == ChatStatus.Ready }.activeSessionId!!

            vm.exchange(h, "Hello", "world")
            vm.awaitState { state -> state.sessionSummaries.any { "world" in it.allMessagesText } }

            val query = "\"ZEBRA FACTS\""
            vm.onSessionSearchQueryChange(query)
            assertEquals(
                emptyList<String>(),
                vm.awaitState {
                    it.sessionSearchQuery == query
                }.sessionSearchResults.map { it.id }
            )

            vm.exchange(h, "Tell me something new", "zebra\n facts")
            val refreshed = vm.awaitState {
                it.sessionSearchResults.singleOrNull()?.id == sessionId
            }
            assertEquals(query, refreshed.sessionSearchQuery)

            vm.closeForTest()
        }
}
