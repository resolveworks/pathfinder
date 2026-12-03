package works.resolve.pathfinder.ui.chat

import android.content.ClipData
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.contextmenu.builder.item
import androidx.compose.foundation.text.contextmenu.modifier.appendTextContextMenuComponents
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.rememberSelectionState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mikepenz.markdown.annotator.annotatorSettings
import com.mikepenz.markdown.compose.components.MarkdownComponent
import com.mikepenz.markdown.compose.components.markdownComponents
import com.mikepenz.markdown.compose.elements.MarkdownTable
import com.mikepenz.markdown.compose.elements.MarkdownTableHeader
import com.mikepenz.markdown.compose.elements.MarkdownTableRow
import com.mikepenz.markdown.m3.Markdown
import com.mikepenz.markdown.m3.markdownColor
import com.mikepenz.markdown.m3.markdownTypography
import com.mikepenz.markdown.model.DefaultMarkdownAnimation
import com.mikepenz.markdown.model.State
import com.mikepenz.markdown.model.StreamingMarkdownState
import com.mikepenz.markdown.model.rememberStreamingMarkdownState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import works.resolve.pathfinder.R
import works.resolve.pathfinder.ai.AssistantMessage
import works.resolve.pathfinder.ai.Content
import works.resolve.pathfinder.ai.SystemMessage
import works.resolve.pathfinder.ai.TextContent
import works.resolve.pathfinder.ai.ThinkingContent
import works.resolve.pathfinder.ai.ToolCall
import works.resolve.pathfinder.ai.ToolResultMessage
import works.resolve.pathfinder.ai.UserMessage
import works.resolve.pathfinder.ai.utils.int
import works.resolve.pathfinder.ai.utils.strictBoolean
import works.resolve.pathfinder.ai.utils.truthyString
import works.resolve.pathfinder.tools.webfetch.WebFetchTool
import works.resolve.pathfinder.tools.websearch.WebSearchTool
import works.resolve.pathfinder.ui.theme.PathfinderTheme

private const val STREAMING_PLACEHOLDER = "…"

/**
 * Collapsed preview cap. pi's terminal fallback (FALLBACK_PREVIEW_LINES)
 * shows 10 rows; preview lines here render as markdown or monospace body
 * in a narrow column, which reads far taller than a terminal row, so the
 * cap halves.
 */
private const val TOOL_OUTPUT_PREVIEW_LINES = 5

@Composable
internal fun ConversationContent(
    uiState: ChatUiState,
    streamingState: StateFlow<StreamingUiState>,
    scrollState: ScrollState,
    modifier: Modifier = Modifier
) {
    // Collected here — the streaming row's scope — so per-chunk updates
    // recompose nothing above this composable.
    val streaming by streamingState.collectAsStateWithLifecycle()
    // Follow the bottom: content growth re-pins the bottom edge only when
    // the reader was already there. There is no follow flag to lose —
    // "was at bottom" is judged against the content's previous size at
    // each growth, so neither user scrolls nor our own scrolls corrupt it.
    val followThreshold = with(LocalDensity.current) { 48.dp.roundToPx() }
    LaunchedEffect(scrollState) {
        var end = 0
        snapshotFlow { scrollState.maxValue }.collect { max ->
            val wasAtBottom = scrollState.value >= end - followThreshold
            end = max
            if (wasAtBottom && !scrollState.isScrollInProgress) {
                scrollState.scrollTo(max)
            }
        }
    }
    val messageCount = uiState.messages.size
    val renderableMessages = remember(uiState.messages) {
        uiState.messages.filter(TranscriptRow::hasRenderableContent)
    }

    // Expansion is per tool call — pi's Ctrl+O exposed as a tap on the row.
    // Ephemeral state resolved against the live rows, so a stale id (session
    // switch, branch navigation) simply matches nothing.
    var expandedToolIds by rememberSaveable(
        stateSaver = listSaver(save = { it.toList() }, restore = { it.toSet() })
    ) { mutableStateOf(setOf<String>()) }

    // Narrowed reads so the item lambdas capture only stable primitives;
    // capturing uiState would re-invalidate every visible row per token.
    val isStreaming = uiState.isStreaming
    val showThinking = uiState.showThinking

    Box(modifier = modifier.fillMaxSize()) {
        if (messageCount == 0 && streaming.streaming == null) {
            EmptyStateText(text = stringResource(R.string.chat_empty))
        }
        // An eager column, not a LazyList: the scroll position is pixels
        // from the top, so content growing below the reader cannot move
        // them. minHeight + Bottom keeps short transcripts glued to the
        // bottom edge like any chat view.
        val density = LocalDensity.current
        var viewportHeight by remember { mutableStateOf(0.dp) }
        Column(
            modifier = Modifier
                .fillMaxSize()
                .onSizeChanged { viewportHeight = with(density) { it.height.toDp() } }
                .verticalScroll(scrollState)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = viewportHeight)
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.Bottom)
            ) {
                renderableMessages.forEach { row ->
                    key(row.id) {
                        when (row) {
                            is TranscriptRow.Compacted -> CompactedDivider()

                            is TranscriptRow.Tool -> {
                                val callId = row.call.id
                                ToolCallItem(
                                    call = row.call,
                                    result = row.result,
                                    running = row.result == null && isStreaming,
                                    expanded = callId in expandedToolIds,
                                    onToggleExpanded = {
                                        expandedToolIds = expandedToolIds.let {
                                            if (callId in it) it - callId else it + callId
                                        }
                                    }
                                )
                            }

                            is TranscriptRow.Chat -> when (val message = row.message) {
                                is UserMessage -> UserMessageItem(message)

                                is AssistantMessage -> AssistantMessageItem(
                                    message = message,
                                    blocks = row.blocks,
                                    showThinking = showThinking
                                )

                                // The projection never emits result messages as rows:
                                // they render through their call's Tool row.
                                is ToolResultMessage -> Unit

                                is SystemMessage -> Unit
                            }
                        }
                    }
                }
                streaming.streaming?.let { streaming ->
                    StreamingAssistantMessageItem(
                        streaming = streaming,
                        showThinking = showThinking
                    )
                }
            }
        }
    }
}

/** Marks a compaction cut; the summary itself lives in LLM context only. */
@Composable
private fun CompactedDivider() {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        HorizontalDivider(modifier = Modifier.weight(1f))
        Text(
            text = stringResource(R.string.chat_compacted),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 12.dp)
        )
        HorizontalDivider(modifier = Modifier.weight(1f))
    }
}

/**
 * Whether the row renders at all: pi renders tool-call-only assistant
 * messages as zero lines (the executions show as their own tool rows), so
 * they are filtered out here; an error keeps its row.
 */
internal fun TranscriptRow.hasRenderableContent(): Boolean = when (this) {
    is TranscriptRow.Compacted -> true

    is TranscriptRow.Tool -> true

    is TranscriptRow.Chat -> when (val message = this.message) {
        is AssistantMessage -> message.errorMessage != null || blocks.isNotEmpty()
        else -> true
    }
}

/**
 * User message: a right-aligned bubble, as in modern chat apps. The start
 * padding caps the bubble width so short messages stay compact and long
 * ones never span the full row.
 */
@Composable
private fun UserMessageItem(message: UserMessage, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 48.dp),
        horizontalArrangement = Arrangement.End
    ) {
        Surface(
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.secondaryContainer
        ) {
            // pi renders user markdown literally (markers preserved, not
            // parsed), so the bubble stays plain text.
            val text = remember(message.content) { message.content.textContent() }
            CopyableMessage(text = text) {
                Text(
                    text = text,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
                )
            }
        }
    }
}

/**
 * Disables the renderer's text-size animation: it exists for image loads,
 * none load here, and in a token stream it makes every line wrap lag and
 * settle instead of landing with its frame.
 */
private val noTextSizeAnimation = DefaultMarkdownAnimation(animateTextSize = { this })

/**
 * Table cells wrap instead of the renderer's default single ellipsized
 * line. Its columns are a fixed 160.dp wide, so on a phone screen long cell
 * text stays cut off even when the table pans horizontally — scrolling
 * reveals more columns, never the truncated text. Only the cell text
 * layout changes; column widths, scrolling, styling, and table semantics
 * stay the renderer's.
 */
private val wrappingTableCells: MarkdownComponent = { model ->
    val annotator = annotatorSettings()
    MarkdownTable(
        content = model.content,
        node = model.node,
        style = model.typography.table,
        annotatorSettings = annotator,
        headerBlock = { content, header, tableWidth, style ->
            MarkdownTableHeader(
                content = content,
                header = header,
                tableWidth = tableWidth,
                style = style,
                maxLines = Int.MAX_VALUE,
                annotatorSettings = annotator
            )
        },
        rowBlock = { content, row, tableWidth, style ->
            MarkdownTableRow(
                content = content,
                header = row,
                tableWidth = tableWidth,
                style = style,
                maxLines = Int.MAX_VALUE,
                annotatorSettings = annotator
            )
        }
    )
}

/**
 * The renderer's `markdownTypography()` defaults map h1–h3 to the display
 * styles (57/45/36sp) — sized for full-screen surfaces, dwarfing the 16sp
 * transcript body. Headings here compress onto the title/body sizes, close
 * enough to the body that hierarchy comes as much from weight as size
 * (pi's transcript does the same in the terminal, where all text is one
 * size). No two levels share both size and weight: h1 22 bold, h2 16 bold,
 * h3 16 medium, h4 14 bold, h5 14 medium, h6 14 regular. Everything but
 * the headings keeps the library defaults.
 */
@Composable
private fun transcriptMarkdownTypography() = markdownTypography(
    h1 = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
    h2 = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
    h3 = MaterialTheme.typography.titleMedium,
    h4 = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
    h5 = MaterialTheme.typography.titleSmall,
    h6 = MaterialTheme.typography.bodyMedium
)

private val transcriptMarkdownComponents = markdownComponents(table = wrappingTableCells)

/**
 * The transcript's markdown rendering policy in one place: full width, no
 * text-size animation ([noTextSizeAnimation]), wrapping table cells
 * ([transcriptMarkdownComponents]), the compressed heading ladder
 * ([transcriptMarkdownTypography]), and default colors unless
 * [text] overrides the text color — thinking blocks and tool output pass
 * the outline/onSurfaceVariant tone (pi's shown-thinking look, dimmer than
 * the answer text). The overloads follow the renderer's entry points:
 * pre-parsed [State] for committed blocks and tool output, the streaming
 * state for the growing tail.
 */
@Composable
private fun TranscriptMarkdown(state: State, text: Color? = null) {
    Markdown(
        state = state,
        colors = if (text == null) markdownColor() else markdownColor(text = text),
        typography = transcriptMarkdownTypography(),
        animations = noTextSizeAnimation,
        components = transcriptMarkdownComponents,
        modifier = Modifier.fillMaxWidth()
    )
}

@Composable
private fun TranscriptMarkdown(
    streamingMarkdownState: StreamingMarkdownState,
    text: Color? = null
) {
    Markdown(
        streamingMarkdownState = streamingMarkdownState,
        colors = if (text == null) markdownColor() else markdownColor(text = text),
        typography = transcriptMarkdownTypography(),
        animations = noTextSizeAnimation,
        components = transcriptMarkdownComponents,
        modifier = Modifier.fillMaxWidth()
    )
}

/** Rendered markdown blocks shared by committed and streaming rows. */
@Composable
private fun MarkdownBlocks(blocks: List<MarkdownBlock>, showThinking: Boolean) {
    blocks.forEach { block ->
        when (block) {
            is MarkdownBlock.Text -> TranscriptMarkdown(state = block.state)

            is MarkdownBlock.Thinking -> if (showThinking) {
                TranscriptMarkdown(
                    state = block.state,
                    text = MaterialTheme.colorScheme.outline
                )
            } else {
                ThinkingLabel(active = false)
            }
        }
    }
}

/**
 * Committed assistant message: plain full-width markdown with no container,
 * so it reads like a reply rather than a bubble. Blocks arrive pre-parsed
 * from the projection (see [TranscriptMarkdownCache]) and render in order (pi's
 * AssistantMessageComponent does the same single pass). With showThinking
 * on, thinking blocks render inline (pi's shown state); with it off they
 * collapse to [ThinkingLabel] (pi's hidden state). An error renders below
 * the body in error color.
 */
@Composable
private fun AssistantMessageItem(
    message: AssistantMessage,
    blocks: List<MarkdownBlock>,
    showThinking: Boolean,
    modifier: Modifier = Modifier
) {
    val text = remember(message.content) { message.content.textContent() }
    CopyableMessage(text = text, modifier = modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            MarkdownBlocks(blocks, showThinking)
            message.errorMessage?.let { error ->
                Text(
                    text = error,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error
                )
            }
        }
    }
}

private object CopyMessageMenuKey

@Composable
private fun CopyableMessage(
    text: String,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    val selection = rememberSelectionState()
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val label = stringResource(R.string.chat_copy_message)
    SelectionContainer(
        state = selection,
        // Extend the selection toolbar instead of competing for its long press.
        modifier = if (text.isNotBlank()) {
            modifier.appendTextContextMenuComponents {
                item(key = CopyMessageMenuKey, label = label) {
                    scope.launch {
                        clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(null, text)))
                    }
                    selection.clear()
                    close()
                }
            }
        } else {
            modifier
        },
        content = content
    )
}

/**
 * The streaming assistant row: finalized parts render pre-parsed like a
 * committed message, while the growing tail part renders through the
 * renderer's append-only streaming state (re-parsing just the unstable
 * tail, keyed by its part index so a new tail starts a fresh state). With
 * nothing visible yet — pi renders tool-call-only assistant messages as
 * zero lines (the executions show as their own rows) — the placeholder
 * bridges until the call commits and its tool row appears.
 */
@Composable
private fun StreamingAssistantMessageItem(streaming: StreamingMessageUi, showThinking: Boolean) {
    SelectionContainer(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            MarkdownBlocks(streaming.blocks, showThinking)
            if (streaming.hasBody || streaming.errorMessage != null) {
                streaming.tail?.let { tail ->
                    key(tail.index) {
                        if (tail.thinking) {
                            if (showThinking) {
                                StreamingMarkdownBlock(text = tail.text, thinking = true)
                            } else {
                                ThinkingLabel(active = true)
                            }
                        } else {
                            StreamingMarkdownBlock(text = tail.text, thinking = false)
                        }
                    }
                }
            } else {
                StreamingMarkdownBlock(text = STREAMING_PLACEHOLDER, thinking = false)
            }
            streaming.errorMessage?.let { error ->
                Text(
                    text = error,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error
                )
            }
        }
    }
}

/**
 * The growing tail of a streaming message, fed into the renderer's
 * append-only streaming state: each update re-parses only the new suffix
 * of the document, not the whole text.
 */
@Composable
private fun StreamingMarkdownBlock(text: String, thinking: Boolean) {
    val streamingState = rememberStreamingMarkdownState()
    // Message updates grow the part's text in place, so only the new
    // suffix is appended; a shorter or equal text means nothing new.
    LaunchedEffect(text) {
        val appended = streamingState.content.length
        if (text.length > appended) {
            streamingState.append(text.substring(appended))
        }
    }
    TranscriptMarkdown(
        streamingMarkdownState = streamingState,
        text = if (thinking) MaterialTheme.colorScheme.outline else null
    )
}

internal enum class ToolResultFormat {
    MONO,

    MARKDOWN
}

internal object ToolResultRenderers {
    fun formatFor(toolName: String, details: JsonElement?): ToolResultFormat = when (toolName) {
        WebSearchTool.NAME -> ToolResultFormat.MARKDOWN

        WebFetchTool.NAME -> {
            val plainText =
                (details as? JsonObject).strictBoolean(WebFetchTool.PLAIN_TEXT_DETAIL) == true
            if (plainText) ToolResultFormat.MONO else ToolResultFormat.MARKDOWN
        }

        else -> ToolResultFormat.MONO
    }
}

/**
 * Row title, in pi's renderCall grammar: tool name followed by the key
 * argument, plain concatenation. A missing spec or a missing/empty key
 * argument leaves the bare tool name.
 */
@Composable
internal fun toolCallTitle(call: ToolCall): String {
    return when (call.name) {
        WebSearchTool.NAME -> {
            val query = call.arguments.truthyString("query") ?: return call.name
            stringResource(R.string.tool_title_searched_for, query)
        }

        WebFetchTool.NAME -> {
            val url = call.arguments.truthyString("url") ?: return call.name
            stringResource(R.string.tool_title_fetched, url)
        }

        else -> call.name
    }
}

/**
 * The tree's history-shaped variant, like pi's tree fallback: a result whose
 * call is not in history titles by its result's bare name.
 */
@Composable
internal fun toolCallTitle(call: ToolCall?, fallbackName: String?): String =
    if (call == null) fallbackName ?: "tool" else toolCallTitle(call)

/**
 * Shared tool-call header: the row title with the trailing "Failed" label
 * on errors. The title stays on one line; the output below the header
 * carries the content.
 */
@Composable
private fun ToolHeader(call: ToolCall, isError: Boolean) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Text(
            text = toolCallTitle(call),
            style = MaterialTheme.typography.labelLarge,
            color = if (isError) MaterialTheme.colorScheme.error else Color.Unspecified,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        if (isError) {
            Text(
                text = stringResource(R.string.tool_status_failed),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error
            )
        }
    }
}

/**
 * Tool-specific summary line under the header, from the result's details —
 * the channel pi's renderResult renderers draw from. Web search reports
 * its result count, web fetch its HTTP status; null when the tool reports
 * nothing.
 */
@Composable
private fun toolResultSummary(result: ToolResultMessage): String? = when (result.toolName) {
    WebSearchTool.NAME -> (result.details as? JsonObject).int("resultCount")?.let { count ->
        pluralStringResource(R.plurals.tool_summary_results, count, count)
    }

    WebFetchTool.NAME -> (result.details as? JsonObject).int("status")?.let { status ->
        stringResource(R.string.tool_summary_http_status, status)
    }

    else -> null
}

/**
 * One tool execution as a tonal container, distinct from conversation
 * text: the row title (the call's key argument, else the tool name) and a
 * spinner while running (the call committed but its result has not, and
 * the run is still live — pi's component spins between its start and end
 * events). A committed call renders its output below the title
 * ([ToolOutputBody]); the row's tap toggles expansion (pi's Ctrl+O).
 * Error coloring is a native adaptation (pi signals errors through the
 * shell, not text color).
 */
@Composable
private fun ToolCallItem(
    call: ToolCall,
    result: ToolResultMessage?,
    running: Boolean,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    modifier: Modifier = Modifier
) {
    val output = result?.content?.textContent()?.takeIf { it.isNotEmpty() }
    val isError = result?.isError == true
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = modifier.fillMaxWidth()
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            // The whole row is the expand action's touch target.
            modifier = if (output != null) {
                Modifier.clickable(
                    onClickLabel = stringResource(
                        if (expanded) {
                            R.string.tool_output_collapse
                        } else {
                            R.string.tool_output_expand
                        }
                    )
                ) {
                    onToggleExpanded()
                }
            } else {
                Modifier
            }.padding(horizontal = 12.dp, vertical = 10.dp)
        ) {
            Column(modifier = Modifier.weight(1f)) {
                ToolHeader(call = call, isError = isError)
                if (result != null) {
                    toolResultSummary(result)?.let { summary ->
                        Text(
                            text = summary,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    output?.let {
                        ToolOutputBody(
                            format = ToolResultRenderers.formatFor(call.name, result.details),
                            output = it,
                            expanded = expanded,
                            isError = isError
                        )
                    }
                }
            }
            if (running) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp
                )
            }
        }
    }
}

/**
 * The committed output under the call: collapsed, pi's fallback preview —
 * the first [TOOL_OUTPUT_PREVIEW_LINES] source lines — expanded, the whole
 * output in place. Both states render in the output's own format, so
 * expanding only reveals more of the same rendering; the
 * remaining-lines notice is its own muted line (pi tones its notice down
 * separately from the output). Parsing is synchronous and content-keyed
 * like the committed blocks': the renderer's MarkdownState renders a blank
 * Loading frame first, which would flash the row on every expand.
 */
@Composable
private fun ToolOutputBody(
    format: ToolResultFormat,
    output: String,
    expanded: Boolean,
    isError: Boolean
) {
    val contentColor = if (isError) {
        MaterialTheme.colorScheme.error
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    val lines = remember(output) { output.split("\n") }
    val visible = if (expanded) lines.size else minOf(lines.size, TOOL_OUTPUT_PREVIEW_LINES)
    val remaining = lines.size - visible
    val text = remember(output, visible) { lines.take(visible).joinToString("\n") }
    Column(
        verticalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        when (format) {
            ToolResultFormat.MARKDOWN -> TranscriptMarkdown(
                state = remember(text) { parseTranscriptMarkdown(text) },
                text = contentColor
            )

            ToolResultFormat.MONO -> Text(
                text = text,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = contentColor
            )
        }
        if (remaining > 0) {
            Text(
                text = stringResource(R.string.tool_output_more_lines, remaining),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/**
 * pi's hidden thinking state as a non-interactive label line: spinner on
 * the left while the run streams, a static label once committed. Same
 * tone as the thinking text itself; showing thinking is the setting's
 * job, never a per-block interaction.
 */
@Composable
private fun ThinkingLabel(active: Boolean) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.padding(vertical = 2.dp)
    ) {
        if (active) {
            CircularProgressIndicator(
                strokeWidth = 1.5.dp,
                modifier = Modifier.size(14.dp),
                color = MaterialTheme.colorScheme.outline
            )
        }
        Text(
            text = if (active) {
                stringResource(R.string.thinking_label)
            } else {
                stringResource(R.string.thought_label)
            },
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.outline
        )
    }
}

/**
 * Full text output of a message: text parts joined with newlines. No
 * truncation at the projection boundary — the viewer scrolls the whole
 * text. (Tree previews normalize whitespace, so their join is equivalent.)
 */
internal fun List<Content>.textContent(): String =
    filterIsInstance<TextContent>().joinToString("\n") { it.text }

@Preview(showBackground = true)
@Composable
private fun ConversationContentThinkingPreview() {
    PathfinderTheme {
        val uiState = ChatUiState(
            status = ChatStatus.Ready,
            // The setting's on-mode renders reasoning inline (pi's shown
            // state), streaming as it arrives.
            showThinking = true,
            messages = listOf(
                TranscriptRow.Chat("m1", UserMessage.ofText("What is 2 + 2?")),
                run {
                    val message = AssistantMessage(
                        content = listOf(
                            ThinkingContent(
                                "The user asks a simple arithmetic question. *2 + 2* equals " +
                                    "**4** — no tools needed."
                            ),
                            TextContent("2 + 2 = **4**."),
                            ThinkingContent(
                                "Answered directly; offering the derivation seems unnecessary."
                            )
                        ),
                        api = "preview",
                        provider = "preview",
                        model = "preview",
                        usage = works.resolve.pathfinder.ai.Usage()
                    )
                    TranscriptRow.Chat(
                        "m2",
                        message,
                        // Previews parse inline through the shared parser:
                        // inspection-mode rendering without per-call
                        // flavour/parser construction.
                        buildMarkdownBlocks(message.content, ::parseTranscriptMarkdown)
                    )
                },
                TranscriptRow.Tool(
                    "m3:t1",
                    ToolCall(
                        id = "t1",
                        name = "web_search",
                        arguments = buildJsonObject { put("query", "arithmetic") }
                    ),
                    ToolResultMessage(
                        toolCallId = "t1",
                        toolName = "web_search",
                        content = listOf(
                            TextContent("1. Arithmetic — Wikipedia\n2. Addition — Wikipedia")
                        )
                    )
                )
            )
        )
        ConversationContent(
            uiState = uiState,
            streamingState = remember { MutableStateFlow(StreamingUiState()) },
            scrollState = rememberScrollState()
        )
    }
}
