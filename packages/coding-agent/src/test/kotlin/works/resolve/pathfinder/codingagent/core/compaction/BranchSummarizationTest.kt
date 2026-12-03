package works.resolve.pathfinder.codingagent.core.compaction

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import works.resolve.pathfinder.ai.AssistantMessage
import works.resolve.pathfinder.ai.AssistantMessageEvent
import works.resolve.pathfinder.ai.ChatApi
import works.resolve.pathfinder.ai.Cost
import works.resolve.pathfinder.ai.Message
import works.resolve.pathfinder.ai.Model
import works.resolve.pathfinder.ai.ModelThinkingLevel
import works.resolve.pathfinder.ai.Models
import works.resolve.pathfinder.ai.Provider
import works.resolve.pathfinder.ai.SimpleStreamOptions
import works.resolve.pathfinder.ai.StopReason
import works.resolve.pathfinder.ai.SystemMessage
import works.resolve.pathfinder.ai.TextContent
import works.resolve.pathfinder.ai.ThinkingLevel
import works.resolve.pathfinder.ai.ToolResultMessage
import works.resolve.pathfinder.ai.TranscriptContext
import works.resolve.pathfinder.ai.Usage
import works.resolve.pathfinder.ai.UserMessage
import works.resolve.pathfinder.ai.testing.FakeClock
import works.resolve.pathfinder.ai.testing.fixedApiKeyAuth
import works.resolve.pathfinder.ai.utils.getSystemMessageText
import works.resolve.pathfinder.codingagent.core.BRANCH_SUMMARY_PREFIX
import works.resolve.pathfinder.codingagent.core.BRANCH_SUMMARY_SUFFIX
import works.resolve.pathfinder.codingagent.core.BranchSummaryEntry
import works.resolve.pathfinder.codingagent.core.COMPACTION_SUMMARY_PREFIX
import works.resolve.pathfinder.codingagent.core.CompactionEntry
import works.resolve.pathfinder.codingagent.core.ContextEditEntry
import works.resolve.pathfinder.codingagent.core.ContextEditReplacement
import works.resolve.pathfinder.codingagent.core.ContextEditableContent
import works.resolve.pathfinder.codingagent.core.MessageEntry
import works.resolve.pathfinder.codingagent.core.ModelChangeEntry
import works.resolve.pathfinder.codingagent.core.ReadonlySessionManager
import works.resolve.pathfinder.codingagent.core.SessionContext
import works.resolve.pathfinder.codingagent.core.SessionEntry
import works.resolve.pathfinder.codingagent.core.SessionProjection
import works.resolve.pathfinder.codingagent.core.SessionTreeNode
import works.resolve.pathfinder.codingagent.core.buildContextEntries
import works.resolve.pathfinder.codingagent.core.buildSessionContext
import works.resolve.pathfinder.codingagent.core.buildSessionProjection

class BranchSummarizationTest {

    private var nextId = 0

    private fun createId(): String = "entry-${nextId++}"

    private fun user(text: String) = UserMessage.ofText(text, timestamp = nextId.toLong())

    private fun assistant(text: String): AssistantMessage = AssistantMessage(
        content = listOf(TextContent(text)),
        api = "anthropic-messages",
        provider = "anthropic",
        model = "claude-sonnet-4-5",
        usage = Usage(
            input = 1,
            output = 1,
            reasoning = 0,
            totalTokens = 2,
            cost = Cost(0.0, 0.0, 0.0, 0.0, 0.0)
        ),
        stopReason = StopReason.STOP,
        timestamp = nextId.toLong()
    )

    private fun messageEntry(message: Message, parentId: String? = null) = MessageEntry(
        id = createId(),
        parentId = parentId,
        timestamp = nextId.toLong(),
        message = message
    )

    private fun branchSummaryEntry(summary: String, parentId: String?, fromId: String) =
        BranchSummaryEntry(
            id = createId(),
            parentId = parentId,
            timestamp = nextId.toLong(),
            fromId = fromId,
            summary = summary
        )

    @Test
    fun `collects nothing when there is no old leaf`() {
        val root = messageEntry(user("root"))
        val session = sessionOf(listOf(root), root.id)
        val result =
            collectEntriesForBranchSummary(session, oldLeafId = null, newLeafId = root.id)
        assertTrue(result.entries.isEmpty())
        assertNull(result.commonAncestorId)
    }

    @Test
    fun `collects the abandoned branch up to the deepest common ancestor`() {
        val root = messageEntry(user("root"))
        val a1 = messageEntry(user("a1"), root.id)
        val a2 = messageEntry(assistant("a2"), a1.id)
        val b1 = messageEntry(user("b1"), root.id)
        val session = sessionOf(listOf(root, a1, a2, b1), b1.id)

        val result =
            collectEntriesForBranchSummary(session, oldLeafId = a2.id, newLeafId = b1.id)

        assertEquals(root.id, result.commonAncestorId)
        assertEquals(listOf<SessionEntry>(a1, a2), result.entries)
    }

    @Test
    fun `navigating to an ancestor summarizes only the entries after it`() {
        val root = messageEntry(user("root"))
        val a1 = messageEntry(user("a1"), root.id)
        val a2 = messageEntry(assistant("a2"), a1.id)
        val session = sessionOf(listOf(root, a1, a2), a2.id)

        val result =
            collectEntriesForBranchSummary(session, oldLeafId = a2.id, newLeafId = a1.id)

        assertEquals(a1.id, result.commonAncestorId)
        assertEquals(listOf<SessionEntry>(a2), result.entries)
    }

    @Test
    fun `navigating to the root summarizes the entire old branch including compaction`() {
        val root = messageEntry(user("root"))
        val compaction = CompactionEntry(createId(), root.id, 0L, "summary", root.id, 100)
        val reply = messageEntry(assistant("reply"), compaction.id)
        val entries = listOf(root, compaction, reply)
        val session = sessionOf(entries, reply.id)

        val result = collectEntriesForBranchSummary(session, oldLeafId = reply.id, newLeafId = null)

        assertNull(result.commonAncestorId)
        assertEquals(entries, result.entries)
    }

    @Test
    fun `navigating to the current leaf collects nothing`() {
        val root = messageEntry(user("root"))
        val a1 = messageEntry(user("a1"), root.id)
        val session = sessionOf(listOf(root, a1), a1.id)

        val result =
            collectEntriesForBranchSummary(session, oldLeafId = a1.id, newLeafId = a1.id)

        assertEquals(a1.id, result.commonAncestorId)
        assertTrue(result.entries.isEmpty())
    }

    @Test
    fun `dangling parent ids truncate the branch walk instead of failing`() {
        val root = messageEntry(user("root"))
        val orphan = messageEntry(user("orphan"), parentId = "missing")
        val session = sessionOf(listOf(root, orphan), root.id)

        val result =
            collectEntriesForBranchSummary(session, oldLeafId = orphan.id, newLeafId = root.id)

        assertNull(result.commonAncestorId)
        assertEquals(listOf<SessionEntry>(orphan), result.entries)
    }

    @Test
    fun `preparation projects message branch_summary and compaction entries`() {
        val root = messageEntry(user("root"))
        val summary = branchSummaryEntry("explored elsewhere", root.id, fromId = "elsewhere")
        val entries = listOf(
            root,
            summary,
            messageEntry(assistant("answer"), summary.id),
            CompactionEntry(
                id = createId(),
                parentId = null,
                timestamp = 0,
                summary = "compacted",
                firstKeptEntryId = root.id,
                tokensBefore = 10
            ),
            ModelChangeEntry(createId(), null, 0, provider = "p", modelId = "m")
        )

        val preparation = prepareBranchEntries(entries, tokenBudget = 0)

        assertEquals(4, preparation.messages.size)
        assertEquals(
            user("root").content,
            preparation.messages[0].let {
                (it as UserMessage).content
            }
        )
        val branch = preparation.messages[1] as UserMessage
        assertTrue(
            (branch.content[0] as TextContent).text.startsWith(
                BRANCH_SUMMARY_PREFIX.trimStart().substringBefore("<")
            )
        )
        assertTrue((branch.content[0] as TextContent).text.contains("explored elsewhere"))
        assertTrue((branch.content[0] as TextContent).text.endsWith(BRANCH_SUMMARY_SUFFIX))
        assertEquals(
            "answer",
            ((preparation.messages[2] as AssistantMessage).content[0] as TextContent).text
        )
        val compaction = preparation.messages[3] as UserMessage
        assertTrue((compaction.content[0] as TextContent).text.contains("compacted"))
        assertTrue(
            (compaction.content[0] as TextContent).text.startsWith(
                COMPACTION_SUMMARY_PREFIX.trimStart().substringBefore("<")
            )
        )
        // Entry-level estimates (pi's summary roles): root 1 + branch summary 5
        // + answer 2 + compaction 3, each ceil(length / 4).
        assertEquals(11, preparation.totalTokens)
    }

    @Test
    fun `preparation applies context edits to branch entries`() {
        val root = messageEntry(user("Investigate login"))
        val failed = messageEntry(assistant("FAILED_ATTEMPT"), root.id)
        val omit = ContextEditEntry(
            id = createId(),
            parentId = failed.id,
            timestamp = nextId.toLong(),
            targetId = failed.id,
            replacement = null
        )
        val ok = messageEntry(assistant("ORIGINAL_TEXT"), omit.id)
        val replace = ContextEditEntry(
            id = createId(),
            parentId = ok.id,
            timestamp = nextId.toLong(),
            targetId = ok.id,
            replacement = ContextEditReplacement(ContextEditableContent.Text("REPLACED_TEXT"))
        )

        val preparation = prepareBranchEntries(listOf(root, failed, omit, ok, replace))
        val serialized = preparation.messages.joinToString("\n") {
            (it as? UserMessage)?.content?.joinToString("") { block ->
                (block as? TextContent)?.text.orEmpty()
            } ?: ((it as AssistantMessage).content[0] as TextContent).text
        }

        assertTrue(serialized.contains("Investigate login"))
        assertFalse(serialized.contains("FAILED_ATTEMPT"))
        assertFalse(serialized.contains("ORIGINAL_TEXT"))
        assertTrue(serialized.contains("REPLACED_TEXT"))
    }

    @Test
    fun `preparation skips tool result messages`() {
        val root = messageEntry(user("root"))
        val toolResult = messageEntry(
            ToolResultMessage(
                toolCallId = "c1",
                toolName = "read",
                content = listOf(TextContent("ok")),
                isError = false
            ),
            root.id
        )
        val preparation = prepareBranchEntries(listOf(root, toolResult), tokenBudget = 0)
        assertEquals(1, preparation.messages.size)
    }

    @Test
    fun `token budget keeps the newest messages and stops`() {
        // ~100 tokens per message under the compaction estimator's char/4 heuristic.
        val big = "x".repeat(400)
        val e1 = messageEntry(user(big))
        val e2 = messageEntry(user(big), e1.id)
        val e3 = messageEntry(user("tiny"), e2.id)

        val preparation = prepareBranchEntries(listOf(e1, e2, e3), tokenBudget = 60)

        // Walking newest-first, only the tiny message fits the budget.
        assertEquals(1, preparation.messages.size)
        assertEquals(
            "tiny",
            ((preparation.messages[0] as UserMessage).content[0] as TextContent).text
        )
    }

    @Test
    fun `branch summary over budget is kept while under ninety percent`() {
        val big = "x".repeat(400) // ~50 tokens
        val userEntry = messageEntry(user(big))
        val summary = branchSummaryEntry(big.padEnd(500, 'y'), userEntry.id, fromId = "x")

        // Budget 60: the branch summary (125 tokens at summary/4) exceeds it,
        // but the running total is 0 < 54 (90%), so it is kept and the walk
        // stops — the older user message is dropped.
        val preparation = prepareBranchEntries(listOf(userEntry, summary), tokenBudget = 60)

        assertEquals(1, preparation.messages.size)
        val projected = preparation.messages[0] as UserMessage
        assertTrue((projected.content[0] as TextContent).text.contains(BRANCH_SUMMARY_SUFFIX))
    }

    private class FauxApi : ChatApi {
        val seenContexts = mutableListOf<TranscriptContext>()
        val seenOptions = mutableListOf<SimpleStreamOptions>()
        val responses = ArrayDeque<AssistantMessage>()

        override fun streamSimple(
            model: Model,
            context: TranscriptContext,
            options: SimpleStreamOptions
        ): Flow<AssistantMessageEvent> = flow {
            seenContexts += context
            seenOptions += options
            val response = responses.removeFirstOrNull()
                ?: error("No faux completeSimple response queued")
            if (response.stopReason == StopReason.ERROR ||
                response.stopReason == StopReason.ABORTED
            ) {
                emit(AssistantMessageEvent.Error(response.stopReason, response))
            } else {
                emit(AssistantMessageEvent.Done(response.stopReason, response))
            }
        }
    }

    private var fauxCount = 0

    private class Faux(val api: FauxApi, val models: Models, val model: Model)

    private fun createFaux(reasoning: Boolean = false): Faux {
        val api = FauxApi()
        val providerId = "faux-${++fauxCount}"
        val model = Model(
            id = "faux-model",
            name = "Faux",
            api = "faux-api",
            provider = providerId,
            baseUrl = "https://faux.test",
            reasoning = reasoning,
            contextWindow = 200000,
            maxTokens = 8192
        )
        return Faux(
            api,
            Models(
                listOf(
                    Provider(
                        providerId,
                        providerId,
                        "https://faux.test",
                        auth = fixedApiKeyAuth("faux-key"),
                        models = listOf(model),
                        apis = mapOf("faux-api" to api)
                    )
                )
            ),
            model
        )
    }

    private fun fauxAssistantMessage(
        text: String,
        stopReason: StopReason = StopReason.STOP,
        errorMessage: String? = null
    ): AssistantMessage = AssistantMessage(
        content = listOf(TextContent(text)),
        api = "faux-api",
        provider = "faux",
        model = "faux-model",
        usage = Usage(
            input = 10,
            output = 5,
            reasoning = 0,
            totalTokens = 15,
            cost = Cost(0.0, 0.0, 0.0, 0.0, 0.0)
        ),
        stopReason = stopReason,
        errorMessage = errorMessage
    )

    private fun promptText(context: TranscriptContext): String =
        ((context.messages[1] as UserMessage).content[0] as TextContent).text

    @Test
    fun `generates a branch summary with the fixed prompt format`() = runTest {
        val faux = createFaux()
        faux.api.responses += fauxAssistantMessage("## Goal\nship it")
        val entries = listOf(messageEntry(user("explore the widget")))
        val clock = FakeClock(1000)

        val result = generateBranchSummary(
            entries,
            GenerateBranchSummaryOptions(models = faux.models, model = faux.model, clock = clock)
        )

        val ok = assertIs<BranchSummaryCallResult.Ok>(result)
        assertEquals(
            "$BRANCH_SUMMARY_PREAMBLE## Goal\nship it",
            ok.value.summary
        )
        assertEquals(15, ok.value.usage?.totalTokens)

        assertEquals(
            SUMMARIZATION_SYSTEM_PROMPT,
            getSystemMessageText(faux.api.seenContexts[0].messages[0] as SystemMessage)
        )
        val expectedPrompt =
            "<conversation>\n[User]: explore the widget\n</conversation>\n\n$BRANCH_SUMMARY_PROMPT"
        assertEquals(expectedPrompt, promptText(faux.api.seenContexts[0]))
        assertEquals(1000, (faux.api.seenContexts[0].messages[1] as UserMessage).timestamp)
    }

    @Test
    fun `passes thinking level only for reasoning-capable models`() = runTest {
        val entries = listOf(messageEntry(user("m")))

        val reasoning = createFaux(reasoning = true)
        reasoning.api.responses += fauxAssistantMessage("s")
        generateBranchSummary(
            entries,
            GenerateBranchSummaryOptions(
                models = reasoning.models,
                model = reasoning.model,
                thinkingLevel = ModelThinkingLevel.XHIGH
            )
        )
        assertEquals(ThinkingLevel.XHIGH, reasoning.api.seenOptions[0].reasoning)

        val off = createFaux(reasoning = true)
        off.api.responses += fauxAssistantMessage("s")
        generateBranchSummary(
            entries,
            GenerateBranchSummaryOptions(
                models = off.models,
                model = off.model,
                thinkingLevel = ModelThinkingLevel.OFF
            )
        )
        assertNull(off.api.seenOptions[0].reasoning)

        val nonReasoning = createFaux()
        nonReasoning.api.responses += fauxAssistantMessage("s")
        generateBranchSummary(
            entries,
            GenerateBranchSummaryOptions(
                models = nonReasoning.models,
                model = nonReasoning.model,
                thinkingLevel = ModelThinkingLevel.XHIGH
            )
        )
        assertNull(nonReasoning.api.seenOptions[0].reasoning)
    }

    @Test
    fun `custom instructions append or replace the fixed prompt`() = runTest {
        val faux = createFaux()
        faux.api.responses += fauxAssistantMessage("s")
        faux.api.responses += fauxAssistantMessage("s2")
        val entries = listOf(messageEntry(user("m")))

        generateBranchSummary(
            entries,
            GenerateBranchSummaryOptions(
                models = faux.models,
                model = faux.model,
                customInstructions = "focus on tests"
            )
        )
        assertTrue(
            promptText(
                faux.api.seenContexts[0]
            ).endsWith("$BRANCH_SUMMARY_PROMPT\n\nAdditional focus: focus on tests")
        )

        generateBranchSummary(
            entries,
            GenerateBranchSummaryOptions(
                models = faux.models,
                model = faux.model,
                customInstructions = "custom prompt",
                replaceInstructions = true
            )
        )
        assertTrue(
            promptText(faux.api.seenContexts[1]).endsWith("</conversation>\n\ncustom prompt")
        )
    }

    @Test
    fun `returns placeholder without an llm call when nothing to summarize`() = runTest {
        val faux = createFaux()
        val result = generateBranchSummary(
            listOf(ModelChangeEntry(createId(), null, 0, provider = "p", modelId = "m")),
            GenerateBranchSummaryOptions(models = faux.models, model = faux.model)
        )
        val ok = assertIs<BranchSummaryCallResult.Ok>(result)
        assertEquals("No content to summarize", ok.value.summary)
        assertTrue(faux.api.seenContexts.isEmpty())
    }

    @Test
    fun `maps aborted and error stop reasons to branch summary errors`() = runTest {
        val faux = createFaux()
        val entries = listOf(messageEntry(user("m")))

        faux.api.responses +=
            fauxAssistantMessage("x", stopReason = StopReason.ABORTED, errorMessage = "cancelled")
        val aborted = assertIs<BranchSummaryCallResult.Err>(
            generateBranchSummary(
                entries,
                GenerateBranchSummaryOptions(models = faux.models, model = faux.model)
            )
        )
        assertEquals(BranchSummaryErrorCode.ABORTED, aborted.error.code)
        assertEquals("cancelled", aborted.error.message.orEmpty())

        faux.api.responses +=
            fauxAssistantMessage("x", stopReason = StopReason.ERROR, errorMessage = "boom")
        val failed = assertIs<BranchSummaryCallResult.Err>(
            generateBranchSummary(
                entries,
                GenerateBranchSummaryOptions(models = faux.models, model = faux.model)
            )
        )
        assertEquals(BranchSummaryErrorCode.SUMMARIZATION_FAILED, failed.error.code)
        assertTrue(failed.error.message.orEmpty().startsWith("Branch summarization failed: boom"))
    }

    @Test
    fun `branch summary entries project a wrapped branch-summary context message`() {
        val root = messageEntry(user("root"))
        val summary = branchSummaryEntry("what we found", root.id, fromId = "gone")
        val tail = messageEntry(user("back home"), summary.id)

        val messages = buildSessionContext(listOf(root, summary, tail)).messages

        assertEquals(3, messages.size)
        val projected = messages[1] as UserMessage
        val text = (projected.content[0] as TextContent).text
        assertTrue(
            text.startsWith(
                "The following is a summary of a branch that this conversation came back from:"
            )
        )
        assertTrue(text.contains("what we found"))
        assertTrue(text.endsWith(BRANCH_SUMMARY_SUFFIX))
        assertEquals(summary.timestamp, projected.timestamp)
    }

    @Test
    fun `empty branch summary entries project nothing`() {
        val root = messageEntry(user("root"))
        val summary = branchSummaryEntry("", root.id, fromId = "gone")
        val messages = buildSessionContext(listOf(root, summary)).messages
        assertEquals(1, messages.size)
    }

    /** Read-only fake over fixed entries, for the pure collection walks. */
    private fun sessionOf(entries: List<SessionEntry>, leafId: String?): ReadonlySessionManager =
        object : ReadonlySessionManager {
            override fun getSessionId(): String = ""

            override fun getSessionFile(): File? = null

            override fun getEntries(): List<SessionEntry> = entries

            override fun getLeafId(): String? = leafId

            override fun getLeafEntry(): SessionEntry? = leafId?.let(::getEntry)

            override fun getEntry(id: String): SessionEntry? = entries.firstOrNull { it.id == id }

            override fun getBranch(fromId: String?): List<SessionEntry> {
                val byId = entries.associateBy { it.id }
                val path = ArrayList<SessionEntry>()
                var cursor = byId[fromId ?: leafId]
                while (cursor != null) {
                    path.add(cursor)
                    cursor = cursor.parentId?.let(byId::get)
                }
                path.reverse()
                return path
            }

            override fun buildContextEntries(): List<SessionEntry> =
                buildContextEntries(entries, leafId)

            override fun buildSessionContext(): SessionContext =
                buildSessionContext(entries, leafId)

            override fun buildSessionProjection(): SessionProjection =
                buildSessionProjection(entries, leafId)

            override fun getTree(): List<SessionTreeNode> = buildTree(entries)
        }

    /** pi's tree-selector.test.ts buildTree: nodes over a flat entry list. */
    private fun buildTree(entries: List<SessionEntry>): List<SessionTreeNode> {
        val byId = entries.associateBy { it.id }
        val children = HashMap<String, MutableList<SessionEntry>>()
        val roots = ArrayList<SessionEntry>()
        for (entry in entries) {
            val parent = entry.parentId?.let(byId::get)
            if (parent == null) {
                roots += entry
            } else {
                children.getOrPut(parent.id) { mutableListOf() } += entry
            }
        }
        fun nodeOf(entry: SessionEntry): SessionTreeNode =
            SessionTreeNode(entry, (children[entry.id] ?: emptyList()).map(::nodeOf))
        return roots.map(::nodeOf)
    }
}
