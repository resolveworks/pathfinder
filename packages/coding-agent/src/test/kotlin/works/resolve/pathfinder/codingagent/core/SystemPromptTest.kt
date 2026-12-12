package works.resolve.pathfinder.codingagent.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import works.resolve.pathfinder.agent.AgentTool
import works.resolve.pathfinder.agent.AgentToolResult
import works.resolve.pathfinder.agent.AgentToolUpdateCallback
import works.resolve.pathfinder.ai.Model
import works.resolve.pathfinder.ai.TextContent
import works.resolve.pathfinder.ai.Tool

class SystemPromptTest {

    private class FakeTool(
        val name: String,
        override val promptSnippet: String? = null,
        override val promptGuidelines: List<String> = emptyList()
    ) : AgentTool {
        override val definition =
            Tool(name, "$name tool", buildJsonObject { put("type", "object") })
        override val label = name

        override suspend fun execute(
            toolCallId: String,
            arguments: JsonObject,
            onUpdate: AgentToolUpdateCallback
        ) = AgentToolResult(content = listOf(TextContent("ok")))
    }

    @Test
    fun `empty active tools still yield the preamble`() {
        val persona =
            "You are an expert research assistant operating inside pathfinder, " +
                "a research agent harness. You help users by searching the web, " +
                "fetching pages, and synthesizing information."
        assertEquals(
            persona + "\n\n" +
                "<tools>\n" +
                "(none)\n" +
                "</tools>\n" +
                "\n" +
                "<rules>\n" +
                "- Be concise in your responses\n" +
                "- Show file paths clearly when working with files\n" +
                "</rules>",
            buildSystemPrompt(emptyList())
        )
    }

    @Test
    fun `tools without snippets render none and only always-on guidelines`() {
        val prompt = buildSystemPrompt(listOf(FakeTool("web_search")))
        assertEquals(
            "You are an expert research assistant operating inside pathfinder, " +
                "a research agent harness. " +
                "You help users by searching the web, fetching pages, " +
                "and synthesizing information.\n\n" +
                "<tools>\n" +
                "(none)\n" +
                "</tools>\n" +
                "\n" +
                "<rules>\n" +
                "- Be concise in your responses\n" +
                "- Show file paths clearly when working with files\n" +
                "</rules>",
            prompt
        )
    }

    @Test
    fun `mixed tools list only snippet-bearing tools`() {
        val prompt = buildSystemPrompt(
            listOf(
                FakeTool("web_search", promptSnippet = "Search the web"),
                FakeTool("web_fetch")
            )
        )
        assertEquals(
            "You are an expert research assistant operating inside pathfinder, " +
                "a research agent harness. " +
                "You help users by searching the web, fetching pages, " +
                "and synthesizing information.\n\n" +
                "<tools>\n" +
                "- web_search: Search the web\n" +
                "</tools>\n" +
                "\n" +
                "<rules>\n" +
                "- Be concise in your responses\n" +
                "- Show file paths clearly when working with files\n" +
                "</rules>",
            prompt
        )
    }

    @Test
    fun `tool guidelines come first in tool order and are deduped keeping first occurrence`() {
        val prompt = buildSystemPrompt(
            listOf(
                FakeTool(
                    "web_search",
                    promptSnippet = "Search the web",
                    promptGuidelines = listOf("Cite sources", "  Cite sources  ", "", "   ")
                ),
                FakeTool(
                    "web_fetch",
                    promptSnippet = "Fetch a URL",
                    promptGuidelines = listOf("Cite sources", "Prefer web_fetch over guessing URLs")
                )
            )
        )
        assertEquals(
            "You are an expert research assistant operating inside pathfinder, " +
                "a research agent harness. " +
                "You help users by searching the web, fetching pages, " +
                "and synthesizing information.\n\n" +
                "<tools>\n" +
                "- web_search: Search the web\n" +
                "- web_fetch: Fetch a URL\n" +
                "</tools>\n" +
                "\n" +
                "<rules>\n" +
                "- Cite sources\n" +
                "- Prefer web_fetch over guessing URLs\n" +
                "- Be concise in your responses\n" +
                "- Show file paths clearly when working with files\n" +
                "</rules>",
            prompt
        )
    }

    @Test
    fun `always-on guidelines dedupe against tool guidelines`() {
        val prompt = buildSystemPrompt(
            listOf(
                FakeTool("web_search", promptGuidelines = listOf("Be concise in your responses"))
            )
        )
        assertEquals(
            "You are an expert research assistant operating inside pathfinder, " +
                "a research agent harness. " +
                "You help users by searching the web, fetching pages, " +
                "and synthesizing information.\n\n" +
                "<tools>\n" +
                "(none)\n" +
                "</tools>\n" +
                "\n" +
                "<rules>\n" +
                "- Be concise in your responses\n" +
                "- Show file paths clearly when working with files\n" +
                "</rules>",
            prompt
        )
    }

    @Test
    fun `whitespace-only snippet is kept verbatim like pi truthiness`() {
        val prompt = buildSystemPrompt(
            listOf(
                FakeTool("web_search", promptSnippet = "   "),
                FakeTool("web_fetch", promptSnippet = "Fetch a URL")
            )
        )
        assertEquals(
            "You are an expert research assistant operating inside pathfinder, " +
                "a research agent harness. " +
                "You help users by searching the web, fetching pages, " +
                "and synthesizing information.\n\n" +
                "<tools>\n" +
                "- web_search:    \n" +
                "- web_fetch: Fetch a URL\n" +
                "</tools>\n" +
                "\n" +
                "<rules>\n" +
                "- Be concise in your responses\n" +
                "- Show file paths clearly when working with files\n" +
                "</rules>",
            prompt
        )
    }

    @Test
    fun `multi-line snippet is preserved verbatim`() {
        val prompt = buildSystemPrompt(
            listOf(FakeTool("web_search", promptSnippet = "Search\n  the   web\r\nfor facts  "))
        )
        assertEquals(
            "You are an expert research assistant operating inside pathfinder, " +
                "a research agent harness. " +
                "You help users by searching the web, fetching pages, " +
                "and synthesizing information.\n\n" +
                "<tools>\n" +
                "- web_search: Search\n  the   web\r\nfor facts  \n" +
                "</tools>\n" +
                "\n" +
                "<rules>\n" +
                "- Be concise in your responses\n" +
                "- Show file paths clearly when working with files\n" +
                "</rules>",
            prompt
        )
    }

    @Test
    fun `custom prompt replaces only the preamble`() {
        val prompt = buildSystemPrompt(
            listOf(FakeTool("web_search", promptSnippet = "Search the web")),
            PromptConfig(customPrompt = "You are a custom research assistant.")
        )
        assertEquals(
            "You are a custom research assistant.\n\n" +
                "<tools>\n" +
                "- web_search: Search the web\n" +
                "</tools>\n" +
                "\n" +
                "<rules>\n" +
                "- Be concise in your responses\n" +
                "- Show file paths clearly when working with files\n" +
                "</rules>",
            prompt
        )
    }

    @Test
    fun `append prompt emits the addendum after rules`() {
        val prompt = buildSystemPrompt(
            emptyList(),
            PromptConfig(appendSystemPrompt = "Prefer primary sources.")
        )
        assertEquals(
            "You are an expert research assistant operating inside pathfinder, " +
                "a research agent harness. " +
                "You help users by searching the web, fetching pages, " +
                "and synthesizing information.\n\n" +
                "<tools>\n" +
                "(none)\n" +
                "</tools>\n" +
                "\n" +
                "<rules>\n" +
                "- Be concise in your responses\n" +
                "- Show file paths clearly when working with files\n" +
                "</rules>\n" +
                "\n" +
                "<addendum>\n" +
                "Prefer primary sources.\n" +
                "</addendum>",
            prompt
        )
    }

    @Test
    fun `names the model after the addendum and omits a duplicate id`() {
        val model = Model(
            id = "qwen/qwen4-35b-a3b",
            name = "Qwen4 35B A3B",
            provider = "openrouter",
            api = "openai-completions",
            baseUrl = "https://example.invalid"
        )
        val config = PromptConfig(
            customPrompt = "You are a custom research assistant.",
            appendSystemPrompt = "Prefer primary sources."
        )
        val sections = buildSystemPromptSections(emptyList(), config, model)

        assertEquals(
            listOf("preamble", "tools", "rules", "addendum", "model"),
            sections.keys.toList()
        )
        assertEquals(config.customPrompt, sections["preamble"])
        assertEquals(
            "<model>\nYou are powered by the model Qwen4 35B A3B " +
                "(id: qwen/qwen4-35b-a3b, provider: openrouter).\n</model>",
            sections["model"]
        )
        assertEquals(
            "<model>\nYou are powered by the model qwen/qwen4-35b-a3b (provider: openrouter).\n</model>",
            buildSystemPromptSections(emptyList(), model = model.copy(name = model.id))["model"]
        )
    }
}
