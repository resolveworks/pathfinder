package works.resolve.pathfinder.ui.chat

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import works.resolve.pathfinder.ai.ToolCall
import works.resolve.pathfinder.ai.ToolResultMessage
import works.resolve.pathfinder.ai.utils.int
import works.resolve.pathfinder.tools.webfetch.PageContent
import works.resolve.pathfinder.tools.webfetch.WebFetchTool
import works.resolve.pathfinder.tools.websearch.WebSearchTool

class ToolResultsTest {
    private val call = ToolCall(
        "same-id",
        WebFetchTool.NAME,
        buildJsonObject { put("url", "https://example.com/path?q=1") }
    )

    @Test
    fun `reader uses the transcript row rather than the provider call ID`() {
        val first = TranscriptRow.Tool("a:1", call)
        val second = TranscriptRow.Tool("b:1", call)
        val state = ChatUiState(messages = listOf(first, second))
        assertEquals(second, state.toolRow(ToolResultNavKey("b:1")))
        assertNull(state.toolRow(ToolResultNavKey("missing")))
    }

    @Test
    fun `reader shows only the document body and the final host after redirects`() = runTest {
        val body = "# Heading\n\nSource: keep this\n\n🌍"
        val tool = WebFetchTool {
            PageContent.Text("https://final.example/doc", "Title\n\nSource: not a URL", body, 200)
        }
        val output = tool.execute(call.id, call.arguments) {}
        val result = ToolResultMessage(call.id, call.name, output.content, output.details)
        val row = TranscriptRow.Tool("a:0", call, result)
        assertEquals("example.com/path?q=1", row.headline)
        assertEquals("final.example", row.readerTitle)
        assertEquals(body, result.fetchedBody())
        assertEquals(body.length - 1, (output.details as JsonObject).int("charCount"))
    }

    @Test
    fun `search query is the headline and reader title`() {
        val query = "Android architecture"
        val search = ToolCall("id", WebSearchTool.NAME, buildJsonObject { put("query", query) })
        val row = TranscriptRow.Tool("a:0", search)
        assertEquals(query, row.headline)
        assertEquals(query, row.readerTitle)
    }
}
