package works.resolve.pathfinder.ui.chat

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import works.resolve.pathfinder.ai.AssistantMessage
import works.resolve.pathfinder.ai.StopReason
import works.resolve.pathfinder.ai.SystemMessage
import works.resolve.pathfinder.ai.TextContent
import works.resolve.pathfinder.ai.ToolCall
import works.resolve.pathfinder.ai.ToolResultMessage
import works.resolve.pathfinder.ai.UserMessage
import works.resolve.pathfinder.codingagent.core.MessageEntry
import works.resolve.pathfinder.codingagent.core.SessionEntry
import works.resolve.pathfinder.codingagent.core.SessionTreeNode

class TreeProjectionTest {

    private var clock = 0L

    private fun user(text: String) = UserMessage.ofText(text, clock++)

    private fun systemMessage() =
        SystemMessage(content = listOf(TextContent("You are terse")), timestamp = clock++)
    private fun assistant(
        text: String,
        error: String? = null,
        stopReason: StopReason = StopReason.STOP
    ) = AssistantMessage(
        content = if (text.isEmpty()) emptyList() else listOf(TextContent(text)),
        api = "openai-completions",
        provider = "zai",
        model = "glm-4.7",
        stopReason = stopReason,
        errorMessage = error,
        timestamp = clock++
    )

    private fun assistantCalling(vararg calls: ToolCall) = AssistantMessage(
        content = calls.toList(),
        api = "openai-completions",
        provider = "zai",
        model = "glm-4.7",
        stopReason = StopReason.TOOL_USE,
        timestamp = clock++
    )

    private fun toolResult(id: String, toolName: String) = ToolResultMessage(
        toolCallId = id,
        toolName = toolName,
        content = listOf(TextContent("result text")),
        timestamp = clock++
    )

    private fun entry(id: String, parent: String?, message: works.resolve.pathfinder.ai.Message) =
        MessageEntry(id, parentId = parent, timestamp = clock++, message = message)

    private fun rows(
        tree: List<SessionTreeNode>,
        leafId: String?,
        filter: TreeFilter = TreeFilter.DEFAULT
    ) = buildTreeRows(tree, leafId, filter)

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

    @Test
    fun `empty conversation yields no rows`() {
        assertTrue(rows(emptyList(), null).isEmpty())
    }

    @Test
    fun `linear chain keeps order - all rows on active path`() {
        val u1 = entry("u1", null, user("first"))
        val a1 = entry("a1", "u1", assistant("answer one"))
        val u2 = entry("u2", "a1", user("second"))
        val a2 = entry("a2", "u2", assistant("answer two"))
        val conversation = buildTree(listOf(u1, a1, u2, a2)) to "a2"

        val result = rows(conversation.first, conversation.second)
        assertEquals(listOf("u1", "a1", "u2", "a2"), result.map { it.id })
        result.forEach { assertTrue(it.isOnActivePath) }
        assertEquals(listOf(true, false, false, false), result.map { it.isFoldable })
        assertEquals("a2", result.last().id)
        assertTrue(result.last().isCurrentLeaf)
        assertFalse(result.first().isCurrentLeaf)
        assertEquals(listOf("u1"), result[0].path)
        assertEquals(listOf("u1", "a1", "u2", "a2"), result[3].path)
        assertEquals(
            listOf("You", "Assistant", "You", "Assistant"),
            result.map {
                (it.body as TreeRowBody.Text).preview.substringBefore(":")
            }
        )
    }

    @Test
    fun `fork after branch - active branch first with tee, old branch last with elbow`() {
        val u1 = entry("u1", null, user("hello"))
        val a1 = entry("a1", "u1", assistant("old answer"))
        val u2 = entry("u2", "a1", user("follow-up"))
        val a2 = entry("a2", "u1", assistant("new answer"))
        val conversation = buildTree(listOf(u1, a1, u2, a2)) to "a2"

        val result = rows(conversation.first, conversation.second)
        assertEquals(listOf("u1", "a2", "a1", "u2"), result.map { it.id })
        assertTrue(result[0].isFoldable)
        assertTrue(result[1].isCurrentLeaf)
        assertFalse(result[1].isFoldable)
        assertEquals(setOf("u1", "a2"), result.filter { it.isOnActivePath }.map { it.id }.toSet())
        assertEquals(listOf("u1", "a1", "u2"), result[3].path)
    }

    @Test
    fun `forked branches keep the active chain first and dead branches foldable`() {
        val r = entry("r", null, user("root"))
        val b2 = entry("b2", "r", assistant("dead end"))
        val b1 = entry("b1", "r", assistant("active"))
        val c1 = entry("c1", "b1", assistant("continuation"))
        val d1 = entry("d1", "c1", assistant("more"))
        val conversation = buildTree(listOf(r, b2, b1, c1, d1)) to "d1"

        val result = rows(conversation.first, conversation.second)
        assertEquals(listOf("r", "b1", "c1", "d1", "b2"), result.map { it.id })
        assertEquals(
            listOf(true, true, false, false, false),
            result.map { it.isFoldable }
        )
    }

    @Test
    fun `user_only filter keeps user rows and recomputes the visual structure`() {
        val u1 = entry("u1", null, user("first"))
        val a1 = entry("a1", "u1", assistant("one"))
        val u2 = entry("u2", "a1", user("second"))
        val a2 = entry("a2", "u2", assistant("two"))
        val u2b = entry("u2b", "u1", user("first-edited"))
        val conversation = buildTree(listOf(u1, a1, u2, a2, u2b)) to "u2b"

        val all = rows(conversation.first, conversation.second, TreeFilter.DEFAULT)
        assertEquals(listOf("u1", "u2b", "a1", "u2", "a2"), all.map { it.id })

        val filtered = rows(conversation.first, conversation.second, TreeFilter.USER_ONLY)
        assertEquals(listOf("u1", "u2b", "u2"), filtered.map { it.id })
        assertEquals(
            listOf("You: first", "You: first-edited", "You: second"),
            filtered.map {
                (it.body as TreeRowBody.Text).preview
            }
        )
        assertTrue(filtered[0].isFoldable)
        assertTrue(filtered[1].isCurrentLeaf)
        // Paths skip hidden ancestors.
        assertEquals(listOf("u1", "u2"), filtered[2].path)
    }

    @Test
    fun `multiple roots behave as children of a virtual branching root`() {
        val r1 = entry("r1", null, user("hello"))
        val a1 = entry("a1", "r1", assistant("world"))
        val r2 = entry("r2", null, user("hello edited"))
        val a2 = entry("a2", "r2", assistant("rewritten"))
        val conversation = buildTree(listOf(r1, a1, r2, a2)) to "a2"

        val result = rows(conversation.first, conversation.second)
        assertEquals(listOf("r2", "a2", "r1", "a1"), result.map { it.id })
        assertEquals(listOf(true, false, true, false), result.map { it.isFoldable })
        assertEquals(setOf("r2", "a2"), result.filter { it.isOnActivePath }.map { it.id }.toSet())
    }

    @Test
    fun `previews - role prefix, normalization, bounding, empty, aborted and error`() {
        val multiline = entry("m", null, user("  line one\n   line two  \n\nline three  "))
        val blocks = entry(
            "b",
            "m",
            UserMessage(listOf(TextContent("alpha"), TextContent("beta")), clock++)
        )
        val long = entry("l", "b", user("x".repeat(300)))
        val emptyUser = entry("eu", "l", user(""))
        val system = entry("sys", "eu", systemMessage())
        val empty = entry("e", "sys", assistant(""))
        val aborted = entry("ab", "e", assistant("", stopReason = StopReason.ABORTED))
        val failed = entry("f", "ab", assistant("", "boom happened", StopReason.ERROR))
        val erroredWithText =
            entry("t", "f", assistant("ignored", "boom happened", StopReason.ERROR))
        val conversation =
            buildTree(
                listOf(
                    multiline,
                    blocks,
                    long,
                    emptyUser,
                    system,
                    empty,
                    aborted,
                    failed,
                    erroredWithText
                )
            ) to "t"

        val result = rows(conversation.first, conversation.second)
        fun previewAt(i: Int) = (result[i].body as TreeRowBody.Text).preview
        // pi's normalize only replaces newlines/tabs and trims: internal
        // whitespace runs survive.
        assertEquals("You: line one    line two    line three", previewAt(0))
        // pi's extractContent concatenates text blocks with no separator.
        assertEquals("You: alphabeta", previewAt(1))
        assertEquals("You: " + "x".repeat(200), previewAt(2))
        // pi keeps the bare prefix for an empty user message.
        assertEquals("You: ", previewAt(3))
        assertEquals(TreeRowBody.Muted("[system]"), result[4].body)
        assertFalse(result.any { it.id == "e" })
        assertEquals(TreeRowBody.Muted("Assistant: (aborted)"), result[5].body)
        assertEquals(TreeRowBody.Error("Assistant: boom happened"), result[6].body)
        // pi's order: text content wins over the error message.
        assertEquals("Assistant: ignored", previewAt(7))
    }

    @Test
    fun `tool result rows title from the originating call`() {
        val call = ToolCall(
            id = "t1",
            name = "web_search",
            arguments = buildJsonObject { put("query", "kotlin compose") }
        )
        val u1 = entry("u1", null, user("look it up"))
        val a1 = entry("a1", "u1", assistantCalling(call))
        val t1 = entry("t1", "a1", toolResult("t1", "web_search"))
        val a2 = entry("a2", "t1", assistant("done"))
        val conversation = buildTree(listOf(u1, a1, t1, a2)) to "a2"

        val result = rows(conversation.first, conversation.second)
        assertEquals(
            TreeRowBody.Tool("web_search", call),
            result.first { it.id == "t1" }.body
        )
        assertEquals(listOf("u1", "t1", "a2"), result.map { it.id })
        assertEquals(listOf("u1", "t1"), result[1].path)

        val leaf = rows(conversation.first, "a1").single { it.isCurrentLeaf }
        assertEquals(TreeRowBody.Muted("Assistant: (no content)"), leaf.body)
    }

    @Test
    fun `visibility checks all text blocks and preserves exceptional stops`() {
        val blank = entry("blank", null, assistant(" \n\uFEFF"))
        val mixed = entry(
            "mixed",
            "blank",
            assistant("", stopReason = StopReason.TOOL_USE).copy(
                content = listOf(TextContent(" ".repeat(201)), TextContent("visible"))
            )
        )
        val limited = entry("limited", "mixed", assistant("", stopReason = StopReason.LENGTH))
        val end = entry("end", "limited", user("continue"))
        val result = rows(buildTree(listOf(blank, mixed, limited, end)), "end")
        assertEquals(listOf("mixed", "limited", "end"), result.map { it.id })
    }

    @Test
    fun `reused call ids keep titles and search matches local to each turn and branch`() {
        fun search(query: String) = ToolCall(
            "shared",
            "web_search",
            buildJsonObject { put("query", query) }
        )
        val first = search("alpha")
        val next = search("beta")
        val sibling = search("gamma")
        val tree = buildTree(
            listOf(
                entry("u", null, user("look it up")),
                entry("a1", "u", assistantCalling(first)),
                entry("t1", "a1", toolResult("shared", "web_search")),
                entry("a2", "t1", assistantCalling(next)),
                entry("t2", "a2", toolResult("shared", "web_search")),
                entry("a3", "u", assistantCalling(sibling)),
                entry("t3", "a3", toolResult("shared", "web_search"))
            )
        )
        for (leaf in listOf("t2", "t3")) {
            val result = rows(tree, leaf)
            val tools = result.associate { it.id to it.body }
            assertEquals(TreeRowBody.Tool("web_search", first), tools["t1"])
            assertEquals(TreeRowBody.Tool("web_search", next), tools["t2"])
            assertEquals(TreeRowBody.Tool("web_search", sibling), tools["t3"])
            assertEquals("t2", filterTreeRows(result, "beta", emptySet()).single().id)
        }
    }

    @Test
    fun `system messages preserve a tool batch but a user or assistant starts a new one`() {
        val call = ToolCall("c", "web_fetch", JsonObject(emptyMap()))
        val tree = buildTree(
            listOf(
                entry("a", null, assistantCalling(call)),
                entry("sys", "a", systemMessage()),
                entry("t", "sys", toolResult("c", "web_fetch")),
                entry("u", "a", user("new prompt")),
                entry("tu", "u", toolResult("c", "web_fetch")),
                entry("other", "a", assistant("done")),
                entry("ta", "other", toolResult("c", "web_fetch"))
            )
        )
        val tools = rows(tree, "t").associate { it.id to it.body }
        assertEquals(TreeRowBody.Tool("web_fetch", call), tools["t"])
        assertEquals(TreeRowBody.Tool("web_fetch"), tools["tu"])
        assertEquals(TreeRowBody.Tool("web_fetch"), tools["ta"])
    }

    @Test
    fun `tool rows without a usable call keep the bare tool name`() {
        // Known tool, but no key argument: no parsed input.
        val badJson = entry(
            "t1",
            "a1",
            toolResult("t1", "web_search").copy(content = emptyList())
        )
        // Unknown tool: no title spec regardless of arguments.
        val unknown = entry("t2", "t1", toolResult("t2", "mystery_tool"))
        // Orphaned result: the originating call never committed.
        val orphan = entry("t3", "t2", toolResult("t9", "web_fetch"))
        val conversation = buildTree(
            listOf(
                entry("u1", null, user("q")),
                entry(
                    "a1",
                    "u1",
                    assistantCalling(
                        ToolCall("t1", "web_search", JsonObject(emptyMap())),
                        ToolCall("t2", "mystery_tool", buildJsonObject { put("x", 1) })
                    )
                ),
                badJson,
                unknown,
                orphan
            )
        ) to "t3"

        val result = rows(conversation.first, conversation.second)
        val t1Body = result.first { it.id == "t1" }.body as TreeRowBody.Tool
        assertEquals("web_search", t1Body.name)
        assertEquals("t1", t1Body.call?.id)
        assertEquals(JsonObject(emptyMap()), t1Body.call?.arguments)
        val t2Body = result.first { it.id == "t2" }.body as TreeRowBody.Tool
        assertEquals("mystery_tool", t2Body.name)
        assertEquals(buildJsonObject { put("x", 1) }, t2Body.call?.arguments)
        // Orphaned result: the originating call never committed.
        assertEquals(TreeRowBody.Tool("web_fetch", null), result.first { it.id == "t3" }.body)
    }

    @Test
    fun `orphan entries become roots`() {
        val o = entry("orphan", "missing", user("orphaned"))
        val r = entry("r", null, user("root"))
        val conversation = buildTree(listOf(r, o)) to "r"

        val result = rows(conversation.first, conversation.second)
        assertEquals(setOf("r", "orphan"), result.map { it.id }.toSet())
        assertTrue(result.first { it.id == "orphan" }.path == listOf("orphan"))
    }
}
