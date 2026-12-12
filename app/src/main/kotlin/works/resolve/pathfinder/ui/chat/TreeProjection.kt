package works.resolve.pathfinder.ui.chat

import works.resolve.pathfinder.ai.AssistantMessage
import works.resolve.pathfinder.ai.Content
import works.resolve.pathfinder.ai.StopReason
import works.resolve.pathfinder.ai.SystemMessage
import works.resolve.pathfinder.ai.TextContent
import works.resolve.pathfinder.ai.ToolCall
import works.resolve.pathfinder.ai.ToolResultMessage
import works.resolve.pathfinder.ai.UserMessage
import works.resolve.pathfinder.ai.utils.trimJsWhitespace
import works.resolve.pathfinder.codingagent.core.MessageEntry
import works.resolve.pathfinder.codingagent.core.SessionEntry
import works.resolve.pathfinder.codingagent.core.SessionTreeNode

/**
 * Order branches by the full active path, even when the filter hides the leaf.
 * Layout uses only visible ancestors: a hidden entry's children attach to its
 * nearest visible parent. Branches indent twice (at the fork and again below
 * its children); linear chains stay flat.
 */
internal fun buildTreeRows(
    roots: List<SessionTreeNode>,
    leafId: String?,
    filter: TreeFilter
): List<TreeRow> {
    if (roots.isEmpty()) return emptyList()

    // Follow the full tree, including entries hidden by the current filter.
    val parents = HashMap<String, String?>()
    val pending = ArrayDeque(roots)
    while (pending.isNotEmpty()) {
        val node = pending.removeLast()
        parents[node.entry.id] = node.entry.parentId
        pending.addAll(node.children)
    }
    val activePathIds = HashSet<String>()
    var pathCursor = leafId
    while (pathCursor != null) {
        activePathIds += pathCursor
        pathCursor = parents[pathCursor]
    }

    fun isVisible(entry: SessionEntry): Boolean {
        if (entry !is MessageEntry) return false
        val message = entry.message
        if (filter == TreeFilter.USER_ONLY) return message is UserMessage
        if (message !is AssistantMessage || entry.id == leafId) return true
        return when (message.stopReason) {
            StopReason.STOP, StopReason.TOOL_USE -> message.content.any {
                it is TextContent && trimJsWhitespace(it.text).isNotEmpty()
            }

            else -> true
        }
    }

    // Stable sort: tree()'s timestamp order breaks ties.
    fun activeFirst(nodes: List<SessionTreeNode>): List<SessionTreeNode> =
        nodes.sortedBy { it.entry.id !in activePathIds }

    // Provider call IDs can repeat across turns and branches. Inherit the batch
    // along the actual branch, even when its assistant row is hidden.
    data class Visit(
        val node: SessionTreeNode,
        val visibleParentId: String?,
        val calls: Map<String, ToolCall>
    )

    data class VisibleEntry(val id: String, val body: TreeRowBody)

    val visibleChildren = HashMap<String?, MutableList<VisibleEntry>>()
    val flatten = ArrayDeque<Visit>()
    for (root in activeFirst(roots).asReversed()) flatten.addLast(Visit(root, null, emptyMap()))
    while (flatten.isNotEmpty()) {
        val (node, parentId, calls) = flatten.removeLast()
        val entry = node.entry
        val visible = isVisible(entry)
        if (visible) {
            visibleChildren.getOrPut(parentId) { mutableListOf() } +=
                VisibleEntry(entry.id, entry.rowBody(calls))
        }
        val batch = when (val message = (entry as? MessageEntry)?.message) {
            is UserMessage -> emptyMap()

            is AssistantMessage -> if (filter == TreeFilter.USER_ONLY ||
                message.stopReason == StopReason.ABORTED || message.stopReason == StopReason.ERROR
            ) {
                emptyMap()
            } else {
                message.content.filterIsInstance<ToolCall>().associateBy { it.id }
            }

            else -> calls
        }
        val visibleParentId = if (visible) entry.id else parentId
        for (child in activeFirst(node.children).asReversed()) {
            flatten.addLast(Visit(child, visibleParentId, batch))
        }
    }

    val visibleRoots = visibleChildren[null].orEmpty()
    val multipleRoots = visibleRoots.size > 1

    // pi computes one level deeper under the virtual root and shifts left
    // at render; rows and gutters are stored at display levels directly.
    fun displayIndent(internalIndent: Int): Int =
        if (multipleRoots) internalIndent - 1 else internalIndent

    data class Frame(
        val entry: VisibleEntry,
        val path: List<String>,
        val internalIndent: Int,
        /** True when this frame's parent branched (roots: the virtual root branched). */
        val justBranched: Boolean,
        val isRoot: Boolean,
        val connector: TreeConnector,
        val isLast: Boolean,
        val gutters: List<Int>
    )

    val rows = ArrayList<TreeRow>(parents.size)
    val stack = ArrayDeque<Frame>()
    for (index in visibleRoots.indices.reversed()) {
        val root = visibleRoots[index]
        stack.addLast(
            Frame(
                entry = root,
                path = listOf(root.id),
                internalIndent = if (multipleRoots) 1 else 0,
                justBranched = multipleRoots,
                isRoot = true,
                connector = TreeConnector.NONE,
                isLast = index == visibleRoots.lastIndex,
                gutters = emptyList()
            )
        )
    }
    while (stack.isNotEmpty()) {
        val frame = stack.removeLast()
        val children = visibleChildren[frame.entry.id].orEmpty()
        val multipleChildren = children.size > 1
        rows += TreeRow(
            id = frame.entry.id,
            path = frame.path,
            indent = displayIndent(frame.internalIndent),
            connector = frame.connector,
            gutters = frame.gutters,
            isOnActivePath = frame.entry.id in activePathIds,
            isCurrentLeaf = frame.entry.id == leafId,
            // pi's isFoldable: segment starts (roots, branch children) with
            // visible children.
            isFoldable = children.isNotEmpty() && (frame.isRoot || frame.justBranched),
            body = frame.entry.body
        )
        val childIndent = when {
            multipleChildren -> frame.internalIndent + 1
            frame.justBranched && frame.internalIndent > 0 -> frame.internalIndent + 1
            else -> frame.internalIndent
        }
        val childGutters = if (frame.connector != TreeConnector.NONE && !frame.isLast) {
            frame.gutters + maxOf(0, displayIndent(frame.internalIndent) - 1)
        } else {
            frame.gutters
        }
        for (index in children.indices.reversed()) {
            val child = children[index]
            val isLast = index == children.lastIndex
            stack.addLast(
                Frame(
                    entry = child,
                    path = frame.path + child.id,
                    internalIndent = childIndent,
                    justBranched = multipleChildren,
                    isRoot = false,
                    connector = if (multipleChildren) {
                        if (isLast) TreeConnector.ELBOW else TreeConnector.TEE
                    } else {
                        TreeConnector.NONE
                    },
                    isLast = isLast,
                    gutters = childGutters
                )
            )
        }
    }
    return rows
}

/**
 * pi's getEntryDisplayText, reduced to the roles the port knows: user and
 * assistant previews with pi's ordering and fallbacks, tool results titled
 * from their originating call, and "[system]" for the system role.
 */
private fun SessionEntry.rowBody(toolCalls: Map<String, ToolCall>): TreeRowBody {
    if (this !is MessageEntry) error("non-message entries are never visible in the tree")
    return when (val entryMessage = message) {
        is ToolResultMessage -> TreeRowBody.Tool(
            name = entryMessage.toolName,
            // pi's tree holds the originating call and formats the title at
            // render; a result whose call is not in history falls back to
            // the bare name.
            call = toolCalls[entryMessage.toolCallId]
        )

        is UserMessage -> TreeRowBody.Text(
            "You: " + normalize(extractContent(entryMessage.content))
        )

        // pi's tree selector: text first, then aborted, then error, then the
        // no-content fallback — all keep the role prefix.
        is AssistantMessage -> {
            val text = normalize(extractContent(entryMessage.content))
            when {
                text.isNotEmpty() -> TreeRowBody.Text("Assistant: $text")

                entryMessage.stopReason == StopReason.ABORTED ->
                    TreeRowBody.Muted("Assistant: (aborted)")

                entryMessage.errorMessage != null -> TreeRowBody.Error(
                    "Assistant: " +
                        normalize(entryMessage.errorMessage!!).take(ERROR_PREVIEW_MAX_LENGTH)
                )

                else -> TreeRowBody.Muted("Assistant: (no content)")
            }
        }

        is SystemMessage -> TreeRowBody.Muted("[system]")
    }
}

/** pi's extractContent: text blocks concatenated, bounded to 200 chars. */
private fun extractContent(content: List<Content>): String =
    content.filterIsInstance<TextContent>().joinToString("") { it.text }.take(EXTRACT_MAX_LENGTH)

/** pi's normalize: newlines and tabs become spaces; ends trimmed. */
private fun normalize(text: String): String = text.replace('\n', ' ').replace('\t', ' ').trim()

private const val EXTRACT_MAX_LENGTH = 200
private const val ERROR_PREVIEW_MAX_LENGTH = 80
