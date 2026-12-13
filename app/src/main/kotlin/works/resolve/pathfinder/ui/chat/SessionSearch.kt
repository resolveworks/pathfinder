package works.resolve.pathfinder.ui.chat

import java.util.IdentityHashMap
import java.util.regex.PatternSyntaxException
import works.resolve.pathfinder.ai.utils.trimJsWhitespace
import works.resolve.pathfinder.codingagent.core.SessionInfo

// ECMAScript \s for the token and phrase grammar (JVM \s omits Unicode separators).
private val searchWhitespace = Regex("""[\u0009-\u000D\p{Z}\uFEFF]+""")

private fun normalizeWhitespace(text: String): String =
    trimJsWhitespace(searchWhitespace.replace(text, " "))

private data class SearchToken(val value: String, val phrase: Boolean = false)

private fun parseSearchTokens(query: String): List<SearchToken> {
    val parts = query.split('"')
    // Unbalanced quotes fall back to whitespace tokenization, leaving quotes literal.
    val balanced = parts.size % 2 == 1
    return buildList {
        for ((index, part) in (if (balanced) parts else listOf(query)).withIndex()) {
            if (index % 2 == 1) {
                val phrase = normalizeWhitespace(part.lowercase())
                if (phrase.isNotEmpty()) add(SearchToken(phrase, phrase = true))
            } else {
                for (word in part.split(searchWhitespace)) {
                    if (word.isNotEmpty()) add(SearchToken(word.lowercase()))
                }
            }
        }
    }
}

internal class SessionSearch {
    private var summaries: List<SessionInfo> = emptyList()

    // Only keep derived text for unchanged, currently listed summaries.
    private var messageTextCache = IdentityHashMap<SessionInfo, MessageText>()

    fun onSummariesChanged(updated: List<SessionInfo>) {
        summaries = updated
        if (messageTextCache.isEmpty()) return
        val retained = IdentityHashMap<SessionInfo, MessageText>()
        for (summary in updated) {
            messageTextCache[summary]?.let { retained[summary] = it }
        }
        messageTextCache = retained
    }

    fun filterSessions(query: String): List<SessionInfo> {
        val trimmed = trimJsWhitespace(query)
        if (trimmed.startsWith("re:")) {
            val pattern = trimJsWhitespace(trimmed.substring(3))
            if (pattern.isEmpty()) return emptyList()
            val regex = try {
                Regex(pattern, RegexOption.IGNORE_CASE)
            } catch (_: PatternSyntaxException) {
                return emptyList()
            }
            return summaries.filter {
                regex.containsMatchIn(it.id) || regex.containsMatchIn(it.allMessagesText)
            }
        }

        val tokens = parseSearchTokens(trimmed)
        return if (tokens.isEmpty()) summaries else summaries.filter { matchSession(it, tokens) }
    }

    private fun matchSession(session: SessionInfo, tokens: List<SearchToken>): Boolean {
        val id = session.id.lowercase()
        return tokens.all { (value, phrase) ->
            if (value in id) return@all true
            val text = messageTextCache.getOrPut(session) {
                MessageText(session.allMessagesText.lowercase())
            }
            value in (if (phrase) text.normalized else text.lower)
        }
    }

    private class MessageText(val lower: String) {
        val normalized by lazy(LazyThreadSafetyMode.NONE) { normalizeWhitespace(lower) }
    }
}
