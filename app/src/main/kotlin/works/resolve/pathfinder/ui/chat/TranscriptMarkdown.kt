package works.resolve.pathfinder.ui.chat

import androidx.compose.runtime.Immutable
import com.mikepenz.markdown.model.State
import com.mikepenz.markdown.model.parseMarkdown
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.parser.MarkdownParser
import works.resolve.pathfinder.ai.Content
import works.resolve.pathfinder.ai.TextContent
import works.resolve.pathfinder.ai.ThinkingContent
import works.resolve.pathfinder.ai.utils.trimJsWhitespace

/**
 * One renderable markdown block of a finalized (no longer growing) part
 * list, pre-parsed so composition never waits on parsing.
 */
@Immutable
sealed interface MarkdownBlock {
    /** The parsed markdown of the block. */
    val state: State

    /** Body text. */
    @Immutable
    data class Text(override val state: State) : MarkdownBlock

    /** One merged run of consecutive thinking parts. */
    @Immutable
    data class Thinking(override val state: State) : MarkdownBlock
}

internal const val THINKING_PART_SEPARATOR = "\n\n"

internal fun joinThinkingParts(content: List<Content>, start: Int, endExclusive: Int): String =
    buildString {
        for (index in start until endExclusive) {
            val text = trimJsWhitespace((content[index] as ThinkingContent).thinking)
            if (text.isEmpty()) continue
            if (isNotEmpty()) append(THINKING_PART_SEPARATOR)
            append(text)
        }
    }

/**
 * Renderable markdown blocks of [content], in order: consecutive thinking
 * parts merge into one block and blank parts drop (pi's
 * AssistantMessageComponent does the same single pass). [parse] must not
 * suspend.
 */
internal fun buildMarkdownBlocks(
    content: List<Content>,
    parse: (String) -> State
): List<MarkdownBlock> {
    val blocks = mutableListOf<MarkdownBlock>()
    var index = 0
    while (index < content.size) {
        when (val part = content[index]) {
            is TextContent -> {
                part.text.takeIf { it.isNotBlank() }?.let {
                    blocks.add(MarkdownBlock.Text(parse(it)))
                }
                index++
            }

            is ThinkingContent -> {
                val runStart = index
                while (index < content.size && content[index] is ThinkingContent) {
                    index++
                }
                val merged = joinThinkingParts(content, runStart, index)
                if (merged.isNotEmpty()) {
                    blocks.add(MarkdownBlock.Thinking(parse(merged)))
                }
            }

            else -> index++
        }
    }
    return blocks
}

/**
 * One shared flavour/parser pair behind every synchronous parse: the
 * renderer's `parseMarkdown` defaults construct fresh instances per call,
 * and both are stateless and reusable.
 */
private val transcriptFlavour = GFMFlavourDescriptor()
private val transcriptParser = MarkdownParser(transcriptFlavour)

internal fun parseTranscriptMarkdown(content: String): State =
    parseMarkdown(content, flavour = transcriptFlavour, parser = transcriptParser)

/**
 * Content-keyed parse cache for transcript markdown.
 *
 * The renderer's `Markdown(content)` entry point parses asynchronously per
 * composed instance: rows blank until their parse lands, re-parse on every
 * LazyColumn recycle, and re-parse on every recomposition (its default
 * flavour/parser arguments are fresh, never-equal instances). Handing the
 * renderer pre-parsed states instead makes parsing a projection concern —
 * once per content, completed before publication.
 */
internal class TranscriptMarkdownCache {
    private val parsed = HashMap<String, State>()

    /**
     * Confined to the ViewModel's serialized flow: every caller runs on the
     * main dispatcher except the single Default-dispatched bulk prefetch,
     * and each call completes without suspending, so accesses never
     * interleave.
     */
    fun parse(content: String): State = parsed.getOrPut(content) {
        parseTranscriptMarkdown(content)
    }

    /** Bounded by the active session's text: dropped on session switch. */
    fun clear() {
        parsed.clear()
    }
}
