package works.resolve.pathfinder.ui.chat

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Test
import works.resolve.pathfinder.tools.webfetch.WebFetchTool
import works.resolve.pathfinder.tools.websearch.WebSearchTool

class ToolResultRenderersTest {
    private val plainTextDetails = buildJsonObject { put(WebFetchTool.PLAIN_TEXT_DETAIL, true) }

    @Test
    fun `web_search renders as markdown even with the fetch marker`() {
        assertEquals(
            ToolResultFormat.MARKDOWN,
            ToolResultRenderers.formatFor(WebSearchTool.NAME, plainTextDetails)
        )
    }

    @Test
    fun `web_fetch renders as monospace with the plain text marker`() {
        assertEquals(
            ToolResultFormat.MONO,
            ToolResultRenderers.formatFor(WebFetchTool.NAME, plainTextDetails)
        )
    }

    @Test
    fun `web_fetch renders as markdown without a boolean true marker`() {
        for (details in listOf(
            null,
            buildJsonObject { put("status", 200) },
            buildJsonObject { put(WebFetchTool.PLAIN_TEXT_DETAIL, false) },
            buildJsonObject { put(WebFetchTool.PLAIN_TEXT_DETAIL, "true") }
        )) {
            assertEquals(
                ToolResultFormat.MARKDOWN,
                ToolResultRenderers.formatFor(WebFetchTool.NAME, details)
            )
        }
    }

    @Test
    fun `other tools retain the monospace fallback`() {
        assertEquals(ToolResultFormat.MONO, ToolResultRenderers.formatFor("some_future_tool", null))
    }
}
