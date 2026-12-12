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
import works.resolve.pathfinder.codingagent.core.CompactionEntry
import works.resolve.pathfinder.codingagent.core.MessageEntry
import works.resolve.pathfinder.codingagent.core.SessionManager
import works.resolve.pathfinder.codingagent.core.buildSessionContext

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
            val row = projectCommitted(listOf(truncated), emptyList(), ::parseTranscriptMarkdown)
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
            reopened.buildSessionContext().messages,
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
            val row = projectCommitted(listOf(message), emptyList(), ::parseTranscriptMarkdown)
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
        val live = entries.map { it.message }
        val before = projectCommitted(live, entries, ::parseTranscriptMarkdown)
            .filterIsInstance<TranscriptRow.Tool>()
        assertEquals(2, before.size)
        assertNotEquals(before[0].id, before[1].id)
        assertSame(firstResult, before[0].result)
        assertNull(before[1].result)

        val resultEntry = MessageEntry("r2", "a2", 3, secondResult)
        val liveWithResult = live + secondResult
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
    fun compactedSession_pairsTheActiveBatchWithItsResultBeforeAppend() {
        val entries = listOf(
            MessageEntry("u1", null, 0, UserMessage.ofText("Check")),
            CompactionEntry("c", "u1", 1, "summary", "u1", 100),
            MessageEntry("a1", "c", 2, assistant)
        )
        val live = buildSessionContext(entries).messages
        val running = projectCommitted(live, entries, ::parseTranscriptMarkdown, setOf(call.id))
            .filterIsInstance<TranscriptRow.Tool>().single()
        assertTrue(running.running)

        val result = ToolResultMessage(call.id, call.name, listOf(TextContent("found")))
        val settled = projectCommitted(live + result, entries, ::parseTranscriptMarkdown)
            .filterIsInstance<TranscriptRow.Tool>().single()
        assertEquals(running.copy(running = false, result = result), settled)
    }

    @Test
    fun reusedPendingId_onlyAnimatesTheNewBatch_notAnUnansweredHistoricalCall() {
        val entries = listOf(
            MessageEntry("a1", null, 0, assistant),
            MessageEntry("u2", "a1", 1, UserMessage.ofText("Try again"))
        )
        val current = assistant.copy()
        val live = entries.map { it.message } + current
        // The current assistant's message_end has fired but its append hasn't landed.
        val rows = projectCommitted(live, entries, ::parseTranscriptMarkdown, setOf(call.id))
            .filterIsInstance<TranscriptRow.Tool>()
        assertEquals(2, rows.size)
        assertFalse(rows[0].running)
        assertTrue(rows[1].running)
        assertTrue(rows.all { it.result == null })
    }
}
