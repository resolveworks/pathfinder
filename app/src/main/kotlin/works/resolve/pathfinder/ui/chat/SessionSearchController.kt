package works.resolve.pathfinder.ui.chat

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import works.resolve.pathfinder.ai.utils.trimJsWhitespace
import works.resolve.pathfinder.codingagent.core.SessionInfo

internal class SessionSearchController {
    data class State(val query: String = "", val results: List<SessionInfo> = emptyList())

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private val search = SessionSearch()

    fun onQueryChange(query: String) {
        val blank = trimJsWhitespace(query).isEmpty()
        val results = if (blank) emptyList() else search.filterSessions(query)
        _state.value = State(query, results)
    }

    /** Keep active queries live on the refreshed drawer summaries without reading transcripts. */
    fun onSummariesChanged(updated: List<SessionInfo>) {
        search.onSummariesChanged(updated)
        onQueryChange(state.value.query)
    }
}
