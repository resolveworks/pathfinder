package works.resolve.pathfinder.codingagent.core

import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import works.resolve.pathfinder.agent.Agent
import works.resolve.pathfinder.agent.AgentTool
import works.resolve.pathfinder.agent.AgentToolResult
import works.resolve.pathfinder.agent.AgentToolUpdateCallback
import works.resolve.pathfinder.agent.StreamFn
import works.resolve.pathfinder.ai.AssistantMessage
import works.resolve.pathfinder.ai.AssistantMessageEvent
import works.resolve.pathfinder.ai.Model
import works.resolve.pathfinder.ai.Models
import works.resolve.pathfinder.ai.Provider
import works.resolve.pathfinder.ai.SimpleStreamOptions
import works.resolve.pathfinder.ai.StopReason
import works.resolve.pathfinder.ai.SystemMessage
import works.resolve.pathfinder.ai.TextContent
import works.resolve.pathfinder.ai.Tool
import works.resolve.pathfinder.ai.TranscriptContext
import works.resolve.pathfinder.ai.testing.fixedApiKeyAuth
import works.resolve.pathfinder.ai.utils.getCurrentSystemPrompt
import works.resolve.pathfinder.ai.utils.getCurrentTools
import works.resolve.pathfinder.codingagent.core.SessionManager

class AgentSessionToolsTest {

    private val model = Model(
        id = "model-a",
        name = "A",
        api = "openai-completions",
        provider = "provider-a",
        baseUrl = "https://a.example.invalid"
    )

    private class FakeTool(
        override val definition: Tool,
        override val promptSnippet: String? = null,
        override val promptGuidelines: List<String> = emptyList()
    ) : AgentTool {
        override val label: String = definition.name
        override suspend fun execute(
            toolCallId: String,
            arguments: JsonObject,
            onUpdate: AgentToolUpdateCallback
        ): AgentToolResult = AgentToolResult(content = emptyList())
    }

    private fun tool(name: String, snippet: String? = "does $name") = FakeTool(
        Tool(name, "tool $name", JsonObject(emptyMap())),
        promptSnippet = snippet
    )

    private fun assistant(text: String) = AssistantMessage(
        content = listOf(TextContent(text)),
        api = model.api,
        provider = model.provider,
        model = model.id,
        stopReason = StopReason.STOP,
        timestamp = 42L
    )

    private fun okStream(): Flow<AssistantMessageEvent> = flowOf(
        AssistantMessageEvent.Start(assistant("")),
        AssistantMessageEvent.Done(StopReason.STOP, assistant("ok"))
    )

    private fun provider(): Provider = Provider(
        id = model.provider,
        name = model.provider,
        baseUrl = model.baseUrl,
        auth = fixedApiKeyAuth("k"),
        models = listOf(model),
        apis = emptyMap()
    )

    private suspend fun session(
        tools: List<AgentTool> = emptyList(),
        streamFn: (Model, TranscriptContext, SimpleStreamOptions) -> Flow<AssistantMessageEvent> =
            { _, _, _ -> okStream() }
    ): AgentSession = AgentSession(
        agent = Agent(model = model, streamFn = StreamFn(streamFn)),
        manager = SessionManager.create(
            createTempDirectory("tools-test").toFile(),
            ioDispatcher = Dispatchers.Unconfined
        ),
        settingsManager = SettingsManager.inMemory(),
        modelRuntime = ModelRuntime(Models(listOf(provider()))),
        tools = tools
    )

    @Test
    fun `setActiveToolsByName applies registry-filtered tools and records the loadout at prompt time`() =
        runTest {
            val webSearch = tool("web_search")
            val webFetch = tool("web_fetch")
            val contexts = CopyOnWriteArrayList<TranscriptContext>()
            val s = session(tools = listOf(webSearch, webFetch)) { _, context, _ ->
                contexts.add(context)
                okStream()
            }

            assertEquals(
                "registry default: all tools active, prompt built",
                listOf("web_search", "web_fetch"),
                s.getActiveToolNames()
            )
            assertEquals(
                buildSystemPrompt(listOf(webSearch, webFetch), model = model),
                s.systemPrompt
            )

            s.setActiveToolsByName(listOf("web_fetch", "nope"))

            assertEquals(
                "unknown names dropped",
                listOf("web_fetch"),
                s.getActiveToolNames()
            )
            assertEquals(
                listOf(webFetch),
                s.agent.state.value.tools
            )
            assertEquals(
                buildSystemPrompt(listOf(webFetch), model = model),
                s.systemPrompt
            )
            assertEquals("no session entry is appended", 0, s.sessionManager.getEntries().size)

            s.prompt("go")
            assertEquals(
                listOf("web_fetch"),
                getCurrentTools(contexts.single().messages).map { it.name }
            )
            assertEquals(
                buildSystemPrompt(listOf(webFetch), model = model),
                getCurrentSystemPrompt(contexts.single().messages)
            )
        }

    @Test
    fun `reordering the active tools keeps the current order and records no prompt update`() =
        runTest {
            val webSearch = tool("web_search")
            val webFetch = tool("web_fetch")
            val s = session(tools = listOf(webSearch, webFetch))

            s.prompt("first")
            val systemMessages = s.agent.state.value.messages
                .filterIsInstance<SystemMessage>()
                .size

            s.setActiveToolsByName(listOf("web_fetch", "web_search"))

            assertEquals(
                "tools that stay active keep their current order",
                listOf("web_search", "web_fetch"),
                s.getActiveToolNames()
            )
            s.prompt("second")
            assertEquals(
                "reordering the same set records no system prompt patch",
                systemMessages,
                s.agent.state.value.messages.filterIsInstance<SystemMessage>().size
            )
        }

    @Test
    fun `duplicate names are deduped`() = runTest {
        val webSearch = tool("web_search")
        val s = session(tools = listOf(webSearch))

        s.setActiveToolsByName(listOf("web_search", "web_search"))

        assertEquals(listOf("web_search"), s.getActiveToolNames())
        assertEquals(listOf(webSearch), s.agent.state.value.tools)
    }

    @Test
    fun `an empty selection still yields the persona prompt`() = runTest {
        val s = session(tools = listOf(tool("web_search")))

        s.setActiveToolsByName(emptyList())

        assertEquals(emptyList<String>(), s.getActiveToolNames())
        assertEquals(buildSystemPrompt(emptyList(), model = model), s.systemPrompt)
    }

    @Test
    fun `a branch without an entry activates all registry tools`() = runTest {
        val webSearch = tool("web_search")
        val webFetch = tool("web_fetch")

        val s = session(tools = listOf(webSearch, webFetch))

        assertEquals(listOf("web_search", "web_fetch"), s.getActiveToolNames())
        assertEquals(
            buildSystemPrompt(listOf(webSearch, webFetch), model = model),
            s.systemPrompt
        )
    }

    @Test
    fun `resume restores the loadout the transcript records`() = runTest {
        val webSearch = tool("web_search")
        val webFetch = tool("web_fetch")
        val manager = SessionManager.create(
            createTempDirectory("tools-resume-test").toFile(),
            ioDispatcher = Dispatchers.Unconfined
        )
        manager.appendMessage(
            SystemMessage(
                content = emptyList(),
                toolsAdded = listOf(
                    Tool("web_fetch", "tool web_fetch", JsonObject(emptyMap()))
                ),
                timestamp = 1L
            )
        )

        val s = AgentSession(
            agent = Agent(model = model, streamFn = StreamFn { _, _, _ -> okStream() }).apply {
                replaceTranscript(manager.buildSessionContext().messages)
            },
            manager = manager,
            settingsManager = SettingsManager.inMemory(),
            modelRuntime = ModelRuntime(Models(listOf(provider()))),
            tools = listOf(webSearch, webFetch)
        )

        assertEquals(listOf("web_fetch"), s.getActiveToolNames())
        assertEquals(buildSystemPrompt(listOf(webFetch), model = model), s.systemPrompt)
    }

    @Test
    fun `tools removed before a compaction stay inactive after resume`() = runTest {
        val webSearch = tool("web_search")
        val webFetch = tool("web_fetch")
        val manager = SessionManager.create(
            createTempDirectory("tools-compaction-test").toFile(),
            ioDispatcher = Dispatchers.Unconfined
        )
        manager.appendMessage(
            SystemMessage(
                content = emptyList(),
                toolsAdded = listOf(webSearch.definition, webFetch.definition),
                timestamp = 1L
            )
        )
        manager.appendMessage(
            SystemMessage(
                content = emptyList(),
                toolsRemoved = listOf(works.resolve.pathfinder.ai.ToolReference("web_search")),
                timestamp = 2L
            )
        )
        manager.appendMessage(works.resolve.pathfinder.ai.UserMessage.ofText("hi"))
        val kept = manager.getLeafId()!!
        manager.appendCompaction("summary", kept, 1000, null)

        val s = AgentSession(
            agent = Agent(model = model, streamFn = StreamFn { _, _, _ -> okStream() }).apply {
                replaceTranscript(manager.buildSessionContext().messages)
            },
            manager = manager,
            settingsManager = SettingsManager.inMemory(),
            modelRuntime = ModelRuntime(Models(listOf(provider()))),
            tools = listOf(webSearch, webFetch)
        )

        assertEquals(listOf("web_fetch"), s.getActiveToolNames())
    }

    @Test
    fun `tree navigation restores the target branch loadout`() = runTest {
        val webSearch = tool("web_search")
        val webFetch = tool("web_fetch")
        val manager = SessionManager.create(
            createTempDirectory("tools-tree-test").toFile(),
            ioDispatcher = Dispatchers.Unconfined
        )
        manager.appendMessage(
            SystemMessage(
                content = emptyList(),
                toolsAdded = listOf(webSearch.definition, webFetch.definition),
                timestamp = 1L
            )
        )
        manager.appendMessage(
            SystemMessage(
                content = emptyList(),
                toolsRemoved = listOf(works.resolve.pathfinder.ai.ToolReference("web_fetch")),
                timestamp = 2L
            )
        )
        manager.appendMessage(works.resolve.pathfinder.ai.UserMessage.ofText("first"))
        val target = manager.getLeafId()!!
        manager.appendMessage(
            SystemMessage(
                content = emptyList(),
                toolsAdded = listOf(webFetch.definition),
                toolsRemoved = listOf(works.resolve.pathfinder.ai.ToolReference("web_search")),
                timestamp = 3L
            )
        )

        val s = AgentSession(
            agent = Agent(model = model, streamFn = StreamFn { _, _, _ -> okStream() }).apply {
                replaceTranscript(manager.buildSessionContext().messages)
            },
            manager = manager,
            settingsManager = SettingsManager.inMemory(),
            modelRuntime = ModelRuntime(Models(listOf(provider()))),
            tools = listOf(webSearch, webFetch)
        )
        assertEquals(listOf("web_fetch"), s.getActiveToolNames())

        s.navigateTree(target)

        assertEquals(listOf("web_search"), s.getActiveToolNames())
    }

    @Test
    fun `an empty registry keeps everything inert`() = runTest {
        val s = session()

        assertEquals(emptyList<String>(), s.getActiveToolNames())
        assertEquals(buildSystemPrompt(emptyList(), model = model), s.systemPrompt)

        s.setActiveToolsByName(listOf("web_search"))
        assertEquals(
            "unknown names in an empty registry are ignored",
            emptyList<String>(),
            s.getActiveToolNames()
        )
        assertEquals(buildSystemPrompt(emptyList(), model = model), s.systemPrompt)
    }
}
