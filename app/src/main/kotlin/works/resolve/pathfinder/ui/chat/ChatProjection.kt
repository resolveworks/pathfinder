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
import works.resolve.pathfinder.codingagent.core.CompactionEntry
import works.resolve.pathfinder.codingagent.core.MessageEntry
import works.resolve.pathfinder.codingagent.core.SessionEntry

/**
 * Project the active branch, excluding messages removed from agent state by
 * auto-retry or recovery even though the append-only tree still holds them.
 */
internal fun projectCommitted(
    liveMessages: List<Message>,
    pathEntries: List<SessionEntry>,
    parse: (String) -> State,
    pendingToolCalls: Set<String> = emptySet()
): List<TranscriptRow> {
    val unappended = Collections.newSetFromMap(IdentityHashMap<Message, Boolean>())
    unappended.addAll(liveMessages)
    val projected = mutableListOf<TranscriptRow>()
    // IDs can repeat in later turns. Only the current assistant's unmatched
    // rows can receive results (or be marked running).
    val batch = mutableMapOf<String, Int>()
    fun projectMessage(message: Message, rowId: String) {
        when (message) {
            is AssistantMessage -> {
                batch.clear()
                projected.add(
                    TranscriptRow.Chat(rowId, message, buildMarkdownBlocks(message.content, parse))
                )
                val failure = message.stopReason.takeIf {
                    it == StopReason.ABORTED || it == StopReason.ERROR
                }
                message.content.forEachIndexed { index, part ->
                    if (part is ToolCall) {
                        if (failure == null) batch[part.id] = projected.size
                        projected.add(
                            TranscriptRow.Tool("$rowId:$index", part, assistantFailure = failure)
                        )
                    }
                }
            }

            is ToolResultMessage -> batch.remove(message.toolCallId)?.let { index ->
                val row = projected[index] as TranscriptRow.Tool
                projected[index] = row.copy(result = message)
            }

            is UserMessage -> {
                batch.clear()
                projected.add(TranscriptRow.Chat(rowId, message))
            }

            is SystemMessage -> projected.add(TranscriptRow.Chat(rowId, message))
        }
    }

    for (entry in pathEntries) {
        when {
            entry is CompactionEntry -> projected.add(TranscriptRow.Compacted(entry.id))

            entry is MessageEntry && unappended.remove(entry.message) ->
                projectMessage(entry.message, entry.id)
        }
    }
    // The session emits message_end before appending. Include the live tail
    // in the same pass so a result can update its call before it has an entry.
    for (message in liveMessages) {
        if (message !is SystemMessage && unappended.contains(message)) {
            projectMessage(message, "live:${System.identityHashCode(message)}")
        }
    }
    for (callId in pendingToolCalls) {
        batch[callId]?.let { index ->
            val row = projected[index] as TranscriptRow.Tool
            projected[index] = row.copy(running = true)
        }
    }
    return projected
}
