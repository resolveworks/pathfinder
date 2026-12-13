package works.resolve.pathfinder.ui.chat

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import works.resolve.pathfinder.ai.AssistantMessage
import works.resolve.pathfinder.ai.StopReason
import works.resolve.pathfinder.ai.TextContent
import works.resolve.pathfinder.ai.ThinkingContent
import works.resolve.pathfinder.ai.ToolCall
import works.resolve.pathfinder.ai.ToolResultMessage
import works.resolve.pathfinder.ai.UserMessage
import works.resolve.pathfinder.codingagent.core.AgentSession.LiveMessage
import works.resolve.pathfinder.codingagent.core.COMPACTION_SUMMARY_PREFIX
import works.resolve.pathfinder.codingagent.core.COMPACTION_SUMMARY_SUFFIX
import works.resolve.pathfinder.codingagent.core.CompactionEntry
import works.resolve.pathfinder.codingagent.core.MessageEntry
import works.resolve.pathfinder.codingagent.core.SessionManager
import works.resolve.pathfinder.codingagent.core.SessionProjection
import works.resolve.pathfinder.codingagent.core.buildSessionProjection

internal class ChatProjectionTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val call = ToolCall("reused", "web_search", JsonObject(emptyMap()))
    private val assistant = AssistantMessage(
        content = listOf(call),
        api = testModel.api,
        provider = testModel.provider,
        model = testModel.id,
        stopReason = StopReason.TOOL_USE
    )

    @Test
    fun lengthStop_showsTruncationNoticeRegardlessOfBody() {
        val bodies = listOf(
            emptyList(),
            listOf(ThinkingContent("reasoning")),
            listOf(TextContent("partial reply")),
            listOf(call)
        )
        for (body in bodies) {
            val truncated = assistant.copy(content = body, stopReason = StopReason.LENGTH)
            val row = projectCommitted(
                listOf(LiveMessage(truncated)),
                emptyList(),
                ::parseTranscriptMarkdown
            )
                .filterIsInstance<TranscriptRow.Chat>().single()
            assertTrue(row.hasRenderableContent())
            assertTrue((row.message as AssistantMessage).showsTruncationNotice())
        }
    }

    @Test
    fun lengthStop_withToolCall_remainsVisibleOnReopen() = runTest {
        val file = temp.newFile("chat.jsonl")
        val entryId = SessionManager.open(file)
            .appendMessage(assistant.copy(stopReason = StopReason.LENGTH))
        val reopened = SessionManager.open(file)
        val rows = projectCommitted(
            reopened.buildSessionProjection().liveMessages(),
            reopened.getBranch(),
            ::parseTranscriptMarkdown
        ).filter(TranscriptRow::hasRenderableContent)

        val row = rows.filterIsInstance<TranscriptRow.Chat>().single()
        assertEquals(entryId, row.id)
        assertTrue((row.message as AssistantMessage).showsTruncationNotice())
        assertNull(rows.filterIsInstance<TranscriptRow.Tool>().single().assistantFailure)
    }

    @Test
    fun nonLengthStops_doNotShowTruncationNotice() {
        for (reason in StopReason.entries.filterNot { it == StopReason.LENGTH }) {
            val message = assistant.copy(stopReason = reason)
            val row = projectCommitted(
                listOf(LiveMessage(message)),
                emptyList(),
                ::parseTranscriptMarkdown
            )
                .filterIsInstance<TranscriptRow.Chat>().single()
            assertFalse((row.message as AssistantMessage).showsTruncationNotice())
            assertFalse(row.hasRenderableContent())
        }
    }

    @Test
    fun reusedCallId_pairsWithItsOwnTurnsResult_evenBeforeAppend() {
        val firstResult = ToolResultMessage(call.id, call.name, listOf(TextContent("first")))
        val secondResult = firstResult.copy(content = listOf(TextContent("second")))
        val entries = listOf(
            MessageEntry("a1", null, 0, assistant),
            MessageEntry("r1", "a1", 1, firstResult),
            MessageEntry("a2", "r1", 2, assistant.copy())
        )
        val live = entries.map { LiveMessage(it.message, it.id) }
        val before = projectCommitted(live, entries, ::parseTranscriptMarkdown)
            .filterIsInstance<TranscriptRow.Tool>()
        assertEquals(2, before.size)
        assertNotEquals(before[0].id, before[1].id)
        assertSame(firstResult, before[0].result)
        assertNull(before[1].result)

        val resultEntry = MessageEntry("r2", "a2", 3, secondResult)
        val liveWithResult = live + LiveMessage(secondResult)
        val beforeAppend = projectCommitted(liveWithResult, entries, ::parseTranscriptMarkdown)
        val afterAppend =
            projectCommitted(liveWithResult, entries + resultEntry, ::parseTranscriptMarkdown)
        assertEquals(beforeAppend, afterAppend)
        val settled = beforeAppend.filterIsInstance<TranscriptRow.Tool>()
        assertEquals(before.map { it.id }, settled.map { it.id })
        assertSame(firstResult, settled[0].result)
        assertSame(secondResult, settled[1].result)
    }

    @Test
    fun compactedSession_keepsRealLookalikesAndToolPairing_withoutShowingSummary() {
        val user = UserMessage.ofText(
            COMPACTION_SUMMARY_PREFIX + "summary" + COMPACTION_SUMMARY_SUFFIX,
            timestamp = 1
        )
        val entries = listOf(
            MessageEntry("dropped", null, 0, UserMessage.ofText("Older prompt")),
            MessageEntry("u1", "dropped", 1, user),
            CompactionEntry("c", "u1", 1, "summary", "u1", 100),
            MessageEntry("a1", "c", 2, assistant)
        )
        val projection = buildSessionProjection(entries)
        // The provider sees both the synthetic summary and the retained real message.
        assertEquals(listOf(user, user, assistant), projection.messages)
        val live = projection.liveMessages()
        val committed = listOf(
            TranscriptRow.Chat("u1", user),
            TranscriptRow.Compacted("c"),
            TranscriptRow.Chat("a1", assistant)
        )
        assertEquals(
            committed + TranscriptRow.Tool("a1:0", call, running = true),
            projectCommitted(live, entries, ::parseTranscriptMarkdown, setOf(call.id))
        )

        val result = ToolResultMessage(call.id, call.name, listOf(TextContent("found")))
        val pending = user.copy()
        val afterTool = live + LiveMessage(result)
        val settled = committed + TranscriptRow.Tool("a1:0", call, result)
        assertEquals(
            settled + TranscriptRow.Chat("live:${System.identityHashCode(pending)}", pending),
            projectCommitted(afterTool + LiveMessage(pending), entries, ::parseTranscriptMarkdown)
        )
        assertEquals(
            settled + TranscriptRow.Chat("u2", pending),
            projectCommitted(
                afterTool + LiveMessage(pending),
                entries + MessageEntry("u2", "a1", 3, pending),
                ::parseTranscriptMarkdown
            )
        )
    }

    @Test
    fun reusedPendingId_onlyAnimatesTheNewBatch_notAnUnansweredHistoricalCall() {
        val entries = listOf(
            MessageEntry("a1", null, 0, assistant),
            MessageEntry("u2", "a1", 1, UserMessage.ofText("Try again"))
        )
        val current = assistant.copy()
        val live = entries.map { LiveMessage(it.message, it.id) } + LiveMessage(current)
        // The current assistant's message_end has fired but its append hasn't landed.
        val rows = projectCommitted(live, entries, ::parseTranscriptMarkdown, setOf(call.id))
            .filterIsInstance<TranscriptRow.Tool>()
        assertEquals(2, rows.size)
        assertFalse(rows[0].running)
        assertTrue(rows[1].running)
        assertTrue(rows.all { it.result == null })
    }

    private fun SessionProjection.liveMessages(): List<LiveMessage> = entries.flatMap { entry ->
        entry.messages.map { LiveMessage(it, entry.sourceEntry.id) }
    }
}
