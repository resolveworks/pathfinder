package works.resolve.pathfinder.codingagent.core.compaction

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import works.resolve.pathfinder.ai.AssistantMessage
import works.resolve.pathfinder.ai.ImageContent
import works.resolve.pathfinder.ai.StopReason
import works.resolve.pathfinder.ai.SystemMessage
import works.resolve.pathfinder.ai.TextContent
import works.resolve.pathfinder.ai.ThinkingContent
import works.resolve.pathfinder.ai.ToolCall
import works.resolve.pathfinder.ai.ToolResultMessage
import works.resolve.pathfinder.ai.Usage
import works.resolve.pathfinder.ai.UserMessage
import works.resolve.pathfinder.ai.utils.MAX_SAFE_INTEGER
import works.resolve.pathfinder.ai.utils.calculateContextTokens
import works.resolve.pathfinder.codingagent.core.BranchSummaryEntry
import works.resolve.pathfinder.codingagent.core.MessageEntry
import works.resolve.pathfinder.codingagent.core.SessionEntry
import works.resolve.pathfinder.codingagent.core.buildSessionProjection
import works.resolve.pathfinder.codingagent.core.createBranchSummaryMessage

class CompactionTest {

    private var nextId = 0

    private fun createId(): String = "entry-${nextId++}"

    private fun createMockUsage(input: Int, output: Int, cacheRead: Int = 0, cacheWrite: Int = 0) =
        Usage(
            input = input,
            output = output,
            cacheRead = cacheRead,
            cacheWrite = cacheWrite,
            totalTokens = input + output + cacheRead + cacheWrite
        )

    private fun createUserMessage(text: String): UserMessage = UserMessage.ofText(text)

    private fun createAssistantMessage(
        text: String,
        usage: Usage = createMockUsage(100, 50)
    ): AssistantMessage = AssistantMessage(
        content = listOf(TextContent(text)),
        api = "anthropic-messages",
        provider = "anthropic",
        model = "claude-sonnet-4-5",
        usage = usage,
        stopReason = StopReason.STOP
    )

    private fun createMessageEntry(
        message: works.resolve.pathfinder.ai.Message,
        parentId: String? = null
    ) = MessageEntry(
        id = createId(),
        parentId = parentId,
        timestamp = nextId.toLong(),
        message = message
    )

    @Test
    fun `calculates total context tokens from usage`() {
        assertEquals(1800, calculateContextTokens(createMockUsage(1000, 500, 200, 100)))
        assertEquals(0, calculateContextTokens(createMockUsage(0, 0, 0, 0)))
    }

    @Test
    fun `checks compaction threshold`() {
        val settings =
            CompactionSettings(enabled = true, reserveTokens = 10000, keepRecentTokens = 20000)
        assertTrue(shouldCompact(95000, 100000, settings))
        assertFalse(shouldCompact(89000, 100000, settings))
        assertFalse(shouldCompact(95000, 100000, settings.copy(enabled = false)))
    }

    @Test
    fun `wide reserve budget preserves the strict compaction threshold`() {
        val settings = DEFAULT_COMPACTION_SETTINGS.copy(reserveTokens = Int.MAX_VALUE.toLong())
        assertFalse(shouldCompact(0, Int.MAX_VALUE, settings))
        assertTrue(shouldCompact(0, Int.MAX_VALUE, settings.copy(reserveTokens = 2_147_483_648L)))
        assertTrue(shouldCompact(1, 100_000, settings.copy(reserveTokens = MAX_SAFE_INTEGER)))
    }

    @Test
    fun `wide recent budget can retain the entire branch`() {
        val first = createMessageEntry(createUserMessage("Earlier request"))
        val latest = createMessageEntry(createUserMessage("Latest request"), first.id)
        val entries = listOf(first, latest)

        val result =
            prepareCompaction(entries, DEFAULT_COMPACTION_SETTINGS.copy(keepRecentTokens = 1))
        assertEquals(latest.id, (result as CompactionResult.Ok).value?.firstKeptEntryId)
        assertEquals(
            CompactionResult.Ok(null),
            prepareCompaction(
                entries,
                DEFAULT_COMPACTION_SETTINGS.copy(keepRecentTokens = MAX_SAFE_INTEGER)
            )
        )
    }

    @Test
    fun `projected cut walk can reach a budget wider than Int`() {
        // Reuse the same text: 16 messages of 2^27 estimated tokens reach 2^31.
        val chunk = TextContent("x".repeat(65_536))
        val message = UserMessage(content = List(8_192) { chunk })
        val entries = buildList<MessageEntry> {
            repeat(17) { add(createMessageEntry(message, lastOrNull()?.id)) }
        }
        val projectedEntries = buildSessionProjection(entries).entries
        val budget = 2_147_483_648L
        val expected = CutPointResult(1, -1, false)

        assertEquals(
            expected,
            findProjectedCutPoint(projectedEntries, 0, projectedEntries.size, budget)
        )
    }

    @Test
    fun `keeps the tool call before oversized trailing tool results`() {
        val oldUser = createMessageEntry(createUserMessage("old history"))
        val oldAssistant = createMessageEntry(createAssistantMessage("old answer"), oldUser.id)
        val currentUser =
            createMessageEntry(createUserMessage("read the large file"), oldAssistant.id)
        val toolCall = createMessageEntry(
            createAssistantMessage("").copy(
                content = listOf(
                    ToolCall("call-1", "read", buildJsonObject { put("path", "big.txt") })
                ),
                stopReason = StopReason.TOOL_USE
            ),
            currentUser.id
        )
        val toolResult = createMessageEntry(
            ToolResultMessage("call-1", "read", listOf(TextContent("x".repeat(8000)))),
            toolCall.id
        )

        val result = prepareCompaction(
            listOf(oldUser, oldAssistant, currentUser, toolCall, toolResult),
            DEFAULT_COMPACTION_SETTINGS.copy(keepRecentTokens = 1000)
        )
        val preparation = assertNotNull((result as CompactionResult.Ok).value)
        assertEquals(toolCall.id, preparation.firstKeptEntryId)
        assertTrue(preparation.isSplitTurn)
        assertEquals(listOf(oldUser.message, oldAssistant.message), preparation.messagesToSummarize)
        assertEquals(listOf(currentUser.message), preparation.turnPrefixMessages)
    }

    @Test
    fun `system messages count tokens but are never cut points`() {
        val user0 = createMessageEntry(createUserMessage("a"))
        val system = createMessageEntry(
            SystemMessage(content = listOf(TextContent("x".repeat(4000)))),
            user0.id
        )
        val user1 = createMessageEntry(createUserMessage("b"), system.id)

        val result = prepareCompaction(
            listOf(user0, system, user1),
            DEFAULT_COMPACTION_SETTINGS.copy(keepRecentTokens = 100)
        )
        val preparation = assertNotNull((result as CompactionResult.Ok).value)
        assertEquals(user1.id, preparation.firstKeptEntryId)
        assertEquals(listOf(user0.message), preparation.messagesToSummarize)
        assertEquals(1002, preparation.tokensBefore)
    }

    @Test
    fun `budgets a branch summary by raw length but passes its wrapper to summarization`() {
        val user0 = createMessageEntry(createUserMessage("a"))
        val branch = BranchSummaryEntry(
            id = createId(),
            parentId = user0.id,
            timestamp = nextId.toLong(),
            fromId = "gone",
            summary = "x".repeat(400)
        )
        val user1 = createMessageEntry(createUserMessage("b"), branch.id)
        val entries = listOf<SessionEntry>(user0, branch, user1)

        // The entire conversation is 1 + 100 + 1 tokens before provider conversion.
        assertEquals(
            CompactionResult.Ok(null),
            prepareCompaction(entries, DEFAULT_COMPACTION_SETTINGS.copy(keepRecentTokens = 103))
        )
        val cutAtSummary =
            prepareCompaction(entries, DEFAULT_COMPACTION_SETTINGS.copy(keepRecentTokens = 101))
        assertEquals(branch.id, (cutAtSummary as CompactionResult.Ok).value?.firstKeptEntryId)

        val result =
            prepareCompaction(entries, DEFAULT_COMPACTION_SETTINGS.copy(keepRecentTokens = 1))
        val preparation = assertNotNull((result as CompactionResult.Ok).value)
        assertEquals(user1.id, preparation.firstKeptEntryId)
        assertEquals(102, preparation.tokensBefore)
        assertEquals(
            listOf(
                user0.message,
                createBranchSummaryMessage(branch.summary, branch.fromId, branch.timestamp)
            ),
            preparation.messagesToSummarize
        )
    }

    @Test
    fun `estimates tokens and context usage across supported message roles`() {
        val usage = createMockUsage(10, 5, 3, 2)
        val assistant = createAssistantMessage("assistant", usage)
        val assistantWithThinkingAndTool = assistant.copy(
            content = listOf(
                ThinkingContent("thinking"),
                ToolCall(
                    id = "call-1",
                    name = "read",
                    arguments = buildJsonObject { put("path", "file.ts") }
                )
            )
        )
        val toolResultWithImage = ToolResultMessage(
            toolCallId = "call-1",
            toolName = "read",
            content = listOf(
                TextContent("tool text"),
                ImageContent(data = "abc", mimeType = "image/png")
            )
        )

        assertTrue(estimateTokens(UserMessage.ofText("plain user")) > 0)
        assertTrue(estimateTokens(assistantWithThinkingAndTool) > 0)
        assertTrue(estimateTokens(toolResultWithImage) > 1000)
        assertEquals(
            1000,
            estimateTokens(SystemMessage(content = listOf(TextContent("x".repeat(4000)))))
        )

        assertEquals(
            usage,
            getLastAssistantUsage(
                listOf(
                    createMessageEntry(createUserMessage("user")),
                    createMessageEntry(assistant)
                )
            )
        )
        assertNull(
            getLastAssistantUsage(
                listOf(
                    createMessageEntry(assistant.copy(stopReason = StopReason.ABORTED)),
                    createMessageEntry(assistant.copy(stopReason = StopReason.ERROR))
                )
            )
        )
        assertEquals(
            usage,
            getLastAssistantUsage(
                listOf(
                    createMessageEntry(createUserMessage("user")),
                    createMessageEntry(assistant),
                    createMessageEntry(createAssistantMessage("partial", createMockUsage(0, 0)))
                )
            )
        )

        assertNull(estimateContextTokens(listOf(createUserMessage("no usage"))).lastUsageIndex)
        val withTail = estimateContextTokens(listOf(assistant, createUserMessage("tail")))
        assertEquals(20, withTail.usageTokens)
        assertEquals(0, withTail.lastUsageIndex)
        val estimate = estimateContextTokens(
            listOf(
                createUserMessage("Hello"),
                assistant,
                createUserMessage("continue"),
                createAssistantMessage("Partial thinking", createMockUsage(0, 0))
            )
        )
        assertEquals(20, estimate.usageTokens)
        assertEquals(1, estimate.lastUsageIndex)
        assertTrue(estimate.trailingTokens > 0)
        assertEquals(20 + estimate.trailingTokens, estimate.tokens)
    }

    @Test
    fun `serializes conversation with truncated tool results`() {
        val longContent = "x".repeat(5000)
        val messages = listOf(
            ToolResultMessage(
                toolCallId = "tc1",
                toolName = "read",
                content = listOf(TextContent(longContent))
            )
        )
        val result = serializeConversation(messages)
        assertTrue("[Tool result]:" in result)
        assertTrue("[... 3000 more characters truncated]" in result)
    }

    @Test
    fun `truncates tool results without splitting a surrogate pair`() {
        val prefix = "x".repeat(1999)
        val messages = listOf(
            ToolResultMessage(
                toolCallId = "tc1",
                toolName = "read",
                content = listOf(TextContent(prefix + "\uD83D\uDE00" + "y".repeat(3000)))
            )
        )

        val result = serializeConversation(messages)

        assertTrue(
            result.startsWith("[Tool result]: $prefix\n\n[... 3001 more characters truncated]")
        )
    }

    @Test
    fun `serializes conversation without thinking`() {
        val assistant = AssistantMessage(
            content = listOf(
                ThinkingContent("private reasoning"),
                TextContent("visible reply"),
                ToolCall(
                    id = "t1",
                    name = "read",
                    arguments = buildJsonObject { put("path", "file.ts") }
                )
            ),
            api = "anthropic-messages",
            provider = "anthropic",
            model = "claude-sonnet-4-5",
            stopReason = StopReason.STOP
        )
        val result = serializeConversation(listOf(UserMessage.ofText("hi"), assistant))
        assertEquals(
            "[User]: hi\n\n" +
                "[Assistant]: visible reply\n\n" +
                """[Assistant tool calls]: read(path="file.ts")""",
            result
        )
    }

    @Test
    fun `summarization system prompt matches upstream verbatim`() {
        assertEquals(
            "You are a context summarization assistant. Your task is to read a " +
                "conversation between a user and an AI assistant, then produce a " +
                "structured summary " +
                "following the exact format specified.\n" +
                "\n" +
                "Do NOT continue the conversation. Do NOT respond to any questions in the " +
                "conversation. ONLY output the structured summary.",
            SUMMARIZATION_SYSTEM_PROMPT
        )
        assertNotEquals("", SUMMARIZATION_SYSTEM_PROMPT)
    }

    @Test
    fun `default settings match upstream`() {
        assertEquals(
            CompactionSettings(enabled = true, reserveTokens = 16384, keepRecentTokens = 20000),
            DEFAULT_COMPACTION_SETTINGS
        )
    }
}
