package works.resolve.pathfinder.ui.chat

import com.mikepenz.markdown.model.State
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import works.resolve.pathfinder.ai.TextContent
import works.resolve.pathfinder.ai.ThinkingContent
import works.resolve.pathfinder.ai.ToolCall

internal class TranscriptMarkdownTest {
    @Test
    fun groupsThinkingPartsAcrossBlanksButNotTextOrToolCalls() {
        val blocks = buildMarkdownBlocks(
            listOf(
                ThinkingContent(" \uFEFFfirst\n  "),
                ThinkingContent(" \n\t "),
                ThinkingContent("\n second\nline\t"),
                TextContent("answer"),
                ThinkingContent(" third "),
                TextContent("  "),
                ThinkingContent(" fourth "),
                ToolCall("call", "search", buildJsonObject {}),
                ThinkingContent(" fifth ")
            ),
            ::parseTranscriptMarkdown
        )

        assertEquals(
            listOf(
                MarkdownBlock.Thinking::class,
                MarkdownBlock.Text::class,
                MarkdownBlock.Thinking::class,
                MarkdownBlock.Thinking::class,
                MarkdownBlock.Thinking::class
            ),
            blocks.map { it::class }
        )
        assertEquals(
            listOf("first\n\nsecond\nline", "answer", "third", "fourth", "fifth"),
            blocks.map { (it.state as State.Success).content }
        )
    }

    @Test
    fun omitsAnEntirelyBlankRun() {
        val blocks = buildMarkdownBlocks(
            listOf(ThinkingContent(""), ThinkingContent(" \n\uFEFF\t")),
            ::parseTranscriptMarkdown
        )

        assertTrue(blocks.isEmpty())
    }
}
