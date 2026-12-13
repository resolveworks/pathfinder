package works.resolve.pathfinder.ui.chat

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import works.resolve.pathfinder.codingagent.core.SessionInfo

class SessionSearchTest {
    private fun makeSession(id: String, allMessagesText: String, modified: Long = 1): SessionInfo =
        SessionInfo(
            id = id,
            path = File("/tmp/$id.jsonl"),
            createdAt = 0,
            modified = modified,
            messageCount = 1,
            firstMessage = "",
            allMessagesText = allMessagesText
        )

    private fun search(vararg sessions: SessionInfo) = SessionSearch().apply {
        onSummariesChanged(sessions.toList())
    }

    @Test
    fun filtersByQuotedPhraseWithWhitespaceNormalization() {
        val match = makeSession("a", "node\n\n\u00A0  cve was discussed")
        val search = search(match, makeSession("b", "node something else cve"))

        assertEquals(listOf(match), search.filterSessions("\"NODE\t\tCVE\""))
        assertEquals(listOf(match), search.filterSessions("a\"node cve\"discussed"))
    }

    @Test
    fun filtersByRegexOnRawFieldsAndIsCaseInsensitive() {
        val idMatch = makeSession("Brave", "unrelated")
        val messageMatch = makeSession("a", "Brave\nis great")
        val search = search(idMatch, messageMatch, makeSession("b", "bravery is not the same"))

        assertEquals(listOf(idMatch, messageMatch), search.filterSessions(" re:\\bbrave\\b "))
        assertEquals(listOf(idMatch), search.filterSessions("re:^brave$"))
        assertEquals(listOf(messageMatch), search.filterSessions("re:^brave\\nis"))
        assertEquals(emptyList<SessionInfo>(), search.filterSessions("re:^brave is"))
    }

    @Test
    fun keepsInputOrderRegardlessOfMatchPosition() {
        val filler = "lorem ipsum dolor sit amet ".repeat(400)
        val deep = makeSession("deep", "${filler}we discussed the opus model", modified = 2)
        val early = makeSession("early", "opus $filler", modified = 1)
        val scattered = makeSession("scattered", "o-p-u-s", modified = 3)
        val search = search(deep, early, scattered)

        assertEquals(listOf(deep, early), search.filterSessions("OPUS"))
        assertEquals(listOf(deep, early), search.filterSessions("\"opus\""))
        assertEquals(listOf(deep, early), search.filterSessions("re:opus"))
    }

    @Test
    fun doesNotMatchScatteredCharactersInSessionIds() {
        val match = makeSession("019e9024-aaaa-7bbb-8ccc-dddddddddddd", "unrelated")
        val search = search(match)

        assertEquals(emptyList<SessionInfo>(), search.filterSessions("1024"))
        assertEquals(listOf(match), search.filterSessions("9024-AA"))
    }

    @Test
    fun eachTokenMustMatchWithinAFieldButDifferentTokensCanMatchDifferentFields() {
        val match = makeSession("fuzzy", "search ranking")
        val search = search(match)

        assertEquals(listOf(match), search.filterSessions("FUZZY\u00A0ranking"))
        assertEquals(emptyList<SessionInfo>(), search.filterSessions("fuzzy missing"))
        assertEquals(emptyList<SessionInfo>(), search.filterSessions("fuzzysearch"))
        assertEquals(emptyList<SessionInfo>(), search.filterSessions("\"fuzzy search\""))
        assertEquals(emptyList<SessionInfo>(), search.filterSessions("re:fuzzy\\s*search"))
    }

    @Test
    fun unclosedQuotesFallBackToLiteralWhitespaceTokens() {
        val match = makeSession("a", "\"node with cve")
        val search = search(match, makeSession("b", "node cve"))

        assertEquals(listOf(match), search.filterSessions("\"node cve"))
    }

    @Test
    fun returnsEmptyListForInvalidOrEmptyRegex() {
        val search = search(makeSession("a", "brave"))

        assertEquals(emptyList<SessionInfo>(), search.filterSessions("re:("))
        assertEquals(emptyList<SessionInfo>(), search.filterSessions("re:  "))
    }

    @Test
    fun queriesWithoutTokensReturnInputUnchanged() {
        val sessions = listOf(makeSession("a", "blueberry"), makeSession("b", "blueberry"))
        val search = SessionSearch().apply { onSummariesChanged(sessions) }

        assertSame(sessions, search.filterSessions(""))
        assertSame(sessions, search.filterSessions(" \uFEFF  "))
        assertSame(sessions, search.filterSessions("\" \""))
    }

    @Test
    fun replacesCachedTextWhenASummaryWithTheSameIdChanges() {
        val original = makeSession("a", "old\n text")
        val search = search(original)

        assertEquals(listOf(original), search.filterSessions("\"old text\""))
        val updated = original.copy(allMessagesText = "new\n text")
        search.onSummariesChanged(listOf(updated))

        assertEquals(emptyList<SessionInfo>(), search.filterSessions("old"))
        assertEquals(emptyList<SessionInfo>(), search.filterSessions("\"old text\""))
        assertEquals(listOf(updated), search.filterSessions("\"new text\""))
    }
}
