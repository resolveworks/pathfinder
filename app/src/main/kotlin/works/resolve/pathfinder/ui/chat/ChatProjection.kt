package works.resolve.pathfinder.ui.chat

import com.mikepenz.markdown.model.State
import java.util.Collections
import java.util.IdentityHashMap
import works.resolve.pathfinder.ai.AssistantMessage
import works.resolve.pathfinder.ai.Message
import works.resolve.pathfinder.ai.StopReason
import works.resolve.pathfinder.ai.SystemMessage
import works.resolve.pathfinder.ai.ToolCall
import works.resolve.pathfinder.ai.ToolResultMessage
import works.resolve.pathfinder.ai.UserMessage
import works.resolve.pathfinder.codingagent.core.AgentSession.LiveMessage
import works.resolve.pathfinder.codingagent.core.CompactionEntry
import works.resolve.pathfinder.codingagent.core.MessageEntry
import works.resolve.pathfinder.codingagent.core.SessionEntry

/**
 * Project the active branch, excluding messages removed from agent state by
 * auto-retry or recovery even though the append-only tree still holds them.
 */
internal fun projectCommitted(
    liveMessages: List<LiveMessage>,
    pathEntries: List<SessionEntry>,
    parse: (String) -> State,
    pendingToolCalls: Set<String> = emptySet()
): List<TranscriptRow> {
    val byEntryId = HashMap<String, Message>()
    val unappended = Collections.newSetFromMap(IdentityHashMap<Message, Boolean>())
    // Pair in transcript order, not display order. Provider call IDs can
    // repeat, even across otherwise identical assistant messages.
    val results = IdentityHashMap<AssistantMessage, MutableMap<String, ToolResultMessage>>()
    var current: AssistantMessage? = null
    for ((message, sourceEntryId) in liveMessages) {
        if (sourceEntryId == null) unappended.add(message) else byEntryId[sourceEntryId] = message
        when (message) {
            is AssistantMessage -> current = message

            is UserMessage -> current = null

            is SystemMessage -> Unit

            is ToolResultMessage -> current?.let { owner ->
                results.getOrPut(owner) { mutableMapOf() }.putIfAbsent(message.toolCallId, message)
            }
        }
    }

    val projected = mutableListOf<TranscriptRow>()
    fun projectMessage(message: Message, rowId: String) {
        if (message is ToolResultMessage) return
        if (message !is AssistantMessage) {
            projected.add(TranscriptRow.Chat(rowId, message))
            return
        }
        projected.add(
            TranscriptRow.Chat(rowId, message, buildMarkdownBlocks(message.content, parse))
        )
        val failure = message.stopReason.takeIf {
            it == StopReason.ABORTED || it == StopReason.ERROR
        }
        val batch = results[message]
        message.content.forEachIndexed { index, part ->
            if (part is ToolCall) {
                val result = if (failure == null) batch?.remove(part.id) else null
                val running = failure == null && result == null &&
                    message === current && part.id in pendingToolCalls
                projected.add(TranscriptRow.Tool("$rowId:$index", part, result, running, failure))
            }
        }
    }

    for (entry in pathEntries) {
        when (entry) {
            is CompactionEntry -> projected.add(TranscriptRow.Compacted(entry.id))

            is MessageEntry -> {
                // The tree append can become visible before its source ID is indexed.
                val message = byEntryId[entry.id] ?: entry.message.takeIf { unappended.remove(it) }
                if (message != null) projectMessage(message, entry.id)
            }

            else -> Unit
        }
    }
    // A just-ended message may not have an entry ID yet. Summaries do have
    // source IDs, but come from non-message entries and aren't chat bubbles.
    for ((message) in liveMessages) {
        if (message !is SystemMessage && unappended.contains(message)) {
            projectMessage(message, "live:${System.identityHashCode(message)}")
        }
    }
    return projected
}
