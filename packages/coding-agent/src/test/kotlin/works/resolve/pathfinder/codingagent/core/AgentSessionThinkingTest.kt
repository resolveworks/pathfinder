package works.resolve.pathfinder.codingagent.core

import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.createTempDirectory
import kotlin.test.assertFailsWith
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import works.resolve.pathfinder.agent.Agent
import works.resolve.pathfinder.agent.AgentEvent
import works.resolve.pathfinder.agent.StreamFn
import works.resolve.pathfinder.ai.AssistantMessage
import works.resolve.pathfinder.ai.AssistantMessageEvent
import works.resolve.pathfinder.ai.Model
import works.resolve.pathfinder.ai.ModelThinkingLevel
import works.resolve.pathfinder.ai.Models
import works.resolve.pathfinder.ai.Provider
import works.resolve.pathfinder.ai.SimpleStreamOptions
import works.resolve.pathfinder.ai.StopReason
import works.resolve.pathfinder.ai.TextContent
import works.resolve.pathfinder.ai.ThinkingLevel
import works.resolve.pathfinder.ai.ThinkingLevelMap
import works.resolve.pathfinder.ai.UserMessage
import works.resolve.pathfinder.ai.testing.fixedApiKeyAuth
import works.resolve.pathfinder.codingagent.core.SessionManager
import works.resolve.pathfinder.codingagent.core.ThinkingLevelEntry

class AgentSessionThinkingTest {

    private val reasoningModel = Model(
        id = "model-a",
        name = "A",
        api = "openai-completions",
        provider = "provider-a",
        baseUrl = "https://a.example.invalid",
        reasoning = true
    )

    /** pi's xhigh/max thinkingLevelMap shape (explicit null = unsupported). */
    private val extendedModel = reasoningModel.copy(
        id = "model-extended",
        thinkingLevelMap = ThinkingLevelMap.of(
            ModelThinkingLevel.OFF to null,
            ModelThinkingLevel.MINIMAL to null,
            ModelThinkingLevel.LOW to "low",
            ModelThinkingLevel.MEDIUM to null,
            ModelThinkingLevel.HIGH to "high",
            ModelThinkingLevel.XHIGH to null,
            ModelThinkingLevel.MAX to "max"
        )
    )

    private val plainModel = reasoningModel.copy(id = "model-plain", reasoning = false)

    private fun assistant(model: Model, text: String) = AssistantMessage(
        content = listOf(TextContent(text)),
        api = model.api,
        provider = model.provider,
        model = model.id,
        stopReason = StopReason.STOP,
        timestamp = 42L
    )

    private fun okStream(model: Model): Flow<AssistantMessageEvent> = flowOf(
        AssistantMessageEvent.Start(assistant(model, "")),
        AssistantMessageEvent.Done(StopReason.STOP, assistant(model, "ok"))
    )

    private fun provider(model: Model): Provider = Provider(
        id = model.provider,
        name = model.provider,
        baseUrl = model.baseUrl,
        auth = fixedApiKeyAuth("k"),
        models = listOf(model),
        apis = emptyMap() // StreamFn is scripted; no request flows through Models
    )

    private suspend fun session(
        model: Model,
        sessionManager: SessionManager? = null,
        settingsManager: SettingsManager? = null,
        streamFn: (
            Model,
            works.resolve.pathfinder.ai.TranscriptContext,
            SimpleStreamOptions
        ) -> Flow<AssistantMessageEvent> =
            { m, _, _ -> okStream(m) }
    ): AgentSession = AgentSession(
        agent = Agent(model = model, streamFn = StreamFn(streamFn)),
        manager = sessionManager ?: newManager(),
        settingsManager = settingsManager ?: SettingsManager.inMemory(),
        modelRuntime = ModelRuntime(Models(listOf(provider(model))))
    )

    private suspend fun newManager(): SessionManager = SessionManager.create(
        createTempDirectory("thinking-test").toFile(),
        ioDispatcher = Dispatchers.Unconfined
    )

    @Test
    fun `setThinkingLevel clamps to a non-reasoning model's off`() = runTest {
        val s = session(plainModel)

        s.setThinkingLevel(ModelThinkingLevel.HIGH)

        assertEquals(ModelThinkingLevel.OFF, s.thinkingLevel)
        assertEquals(
            "no thinking_level_change when the clamped level is unchanged",
            0,
            s.sessionManager.getEntries().size
        )
    }

    @Test
    fun `setThinkingLevel appends thinking_level_change only when the level changes`() = runTest {
        val s = session(reasoningModel)

        s.setThinkingLevel(ModelThinkingLevel.MEDIUM)
        s.setThinkingLevel(ModelThinkingLevel.MEDIUM)

        assertEquals(ModelThinkingLevel.MEDIUM, s.thinkingLevel)
        assertEquals(1, s.sessionManager.getEntries().size)
        val entry = s.sessionManager.getEntries().single() as ThinkingLevelEntry
        assertEquals("medium", entry.thinkingLevel)
        assertNull("the entry is a root when the leaf is unset", entry.parentId)
        assertEquals(entry.id, s.sessionManager.getLeafId())

        s.setThinkingLevel(ModelThinkingLevel.HIGH)
        val second = s.sessionManager.getEntries()[1] as ThinkingLevelEntry
        assertEquals("high", second.thinkingLevel)
        assertEquals("the second entry chains under the first", entry.id, second.parentId)
        assertEquals(second.id, s.sessionManager.getLeafId())
    }

    @Test
    fun `setThinkingLevel emits thinking_level_changed with the clamped level only on change`() =
        runTest {
            val s = session(extendedModel)
            val events = mutableListOf<AgentEvent>()
            val collector = launch { s.events.toList(events) }
            yield()

            yield()
            s.setThinkingLevel(ModelThinkingLevel.MEDIUM)
            // medium is unsupported by the map: the event carries the
            // clamped effective level, like pi.
            yield()
            s.setThinkingLevel(ModelThinkingLevel.HIGH)
            yield()
            s.setThinkingLevel(ModelThinkingLevel.MAX)
            yield()

            collector.cancelAndJoin()
            assertEquals(
                listOf(ModelThinkingLevel.HIGH, ModelThinkingLevel.MAX),
                events.filterIsInstance<AgentEvent.ThinkingLevelChanged>().map { it.level }
            )
        }

    /**
     * pi's _recordThinkingLevel (#11451): navigation can leave the latest
     * thinking_level_change on the abandoned branch, so the next prompt
     * records the live level on the branch it extends.
     */
    @Test
    fun `a prompt records the live thinking level after tree navigation`() = runTest {
        val manager = newManager()
        manager.appendMessage(UserMessage.ofText("hello"))
        manager.appendThinkingLevelChange("low")
        manager.appendMessage(assistant(reasoningModel, "branch A"))
        val branchA = manager.getLeafId()!!
        manager.appendThinkingLevelChange("high")
        manager.appendMessage(assistant(reasoningModel, "branch B"))

        val s = session(reasoningModel, manager)
        // The live level comes from the abandoned branch; navigation leaves
        // the agent's thinking level untouched.
        s.agent.setThinkingLevel(ModelThinkingLevel.HIGH)

        s.navigateTree(branchA)
        s.prompt("next")

        val thinkingEntries = manager.getBranch().filterIsInstance<ThinkingLevelEntry>()
        assertEquals(
            listOf("low", "high"),
            thinkingEntries.map { it.thinkingLevel }
        )
        assertEquals(
            "the appended record chains under the navigation target",
            branchA,
            thinkingEntries.last().parentId
        )
    }

    @Test
    fun `a prompt does not re-record a clamped thinking level`() = runTest {
        val manager = newManager()
        manager.appendMessage(UserMessage.ofText("hello"))
        manager.appendThinkingLevelChange("xhigh")
        manager.appendMessage(assistant(extendedModel, "branch A"))

        val s = session(extendedModel, manager)
        // extendedModel does not support xhigh; it runs as the clamped max.
        s.agent.setThinkingLevel(ModelThinkingLevel.MAX)

        s.prompt("next")

        assertEquals(
            listOf("xhigh"),
            manager.getBranch().filterIsInstance<ThinkingLevelEntry>().map { it.thinkingLevel }
        )
    }

    /** Clamping rounds up to the nearest supported level first, then down. */
    @Test
    fun `unavailable levels clamp up to the nearest supported level`() = runTest {
        val s = session(extendedModel)

        s.setThinkingLevel(ModelThinkingLevel.MEDIUM)
        assertEquals(ModelThinkingLevel.HIGH, s.thinkingLevel)

        s.setThinkingLevel(ModelThinkingLevel.OFF)
        assertEquals(ModelThinkingLevel.LOW, s.thinkingLevel)
        assertEquals(
            "each actual change appends its clamped level",
            listOf("high", "low"),
            s.sessionManager.getEntries().filterIsInstance<ThinkingLevelEntry>().map {
                it.thinkingLevel
            }
        )
    }

    @Test
    fun `the model's thinkingLevelMap shapes the available levels`() = runTest {
        val s = session(reasoningModel)
        assertEquals(
            listOf(
                ModelThinkingLevel.OFF,
                ModelThinkingLevel.MINIMAL,
                ModelThinkingLevel.LOW,
                ModelThinkingLevel.MEDIUM,
                ModelThinkingLevel.HIGH
            ),
            works.resolve.pathfinder.ai.getSupportedThinkingLevels(s.model)
        )

        val extended = session(extendedModel)
        assertEquals(
            listOf(ModelThinkingLevel.LOW, ModelThinkingLevel.HIGH, ModelThinkingLevel.MAX),
            works.resolve.pathfinder.ai.getSupportedThinkingLevels(extended.model)
        )
    }

    /** Fold-based restore and clamping moved to the createAgentSession
     *  factory (CreateAgentSessionTest). */
    @Test
    fun `the per-run reasoning follows the run-start level and off sends none`() = runTest {
        val requestReasoning = CopyOnWriteArrayList<ThinkingLevel?>()
        lateinit var s: AgentSession
        s = session(reasoningModel) { m, _, options ->
            flow {
                // The UI equivalent: a level pick while the response streams.
                s.setThinkingLevel(ModelThinkingLevel.HIGH)
                requestReasoning.add(options.reasoning)
                okStream(m).collect { emit(it) }
            }
        }

        s.setThinkingLevel(ModelThinkingLevel.MEDIUM)
        s.prompt("first")
        s.prompt("second")

        assertEquals(listOf(ThinkingLevel.MEDIUM, ThinkingLevel.HIGH), requestReasoning)

        s.setThinkingLevel(ModelThinkingLevel.OFF)
        s.prompt("third")
        assertEquals(listOf(ThinkingLevel.MEDIUM, ThinkingLevel.HIGH, null), requestReasoning)
    }

    // ---- model-switch thinking level (pi's _getThinkingLevelForModelSwitch; upstream has no direct tests) ----

    @Test
    fun `disposal waits for both selection entries once a model change starts`() = runTest {
        val manager = SessionManager.create(
            createTempDirectory("thinking-test").toFile(),
            ioDispatcher = StandardTestDispatcher(testScheduler)
        )
        val s = session(
            reasoningModel,
            manager,
            SettingsManager.inMemory(Settings(defaultThinkingLevel = ModelThinkingLevel.HIGH))
        )
        val next = reasoningModel.copy(id = "model-b")
        launch(start = CoroutineStart.UNDISPATCHED) { s.setModel(next) }
        assertEquals(next, s.model)

        s.dispose()

        val branch = manager.getBranch()
        assertEquals(next.id, branch.filterIsInstance<ModelChangeEntry>().single().modelId)
        assertEquals("high", branch.filterIsInstance<ThinkingLevelEntry>().single().thinkingLevel)
        assertFailsWith<CancellationException> { s.setThinkingLevel(ModelThinkingLevel.LOW) }
    }

    @Test
    fun `a per-model override beats the global default on model switch`() = runTest {
        val modelTwo = reasoningModel.copy(id = "model-b")
        val s = session(
            reasoningModel,
            settingsManager = SettingsManager.inMemory(
                Settings(
                    defaultThinkingLevel = ModelThinkingLevel.LOW,
                    modelThinkingLevels =
                        mapOf("${modelTwo.provider}/${modelTwo.id}" to ModelThinkingLevel.HIGH)
                )
            )
        )

        s.setModel(modelTwo)

        assertEquals(ModelThinkingLevel.HIGH, s.thinkingLevel)
    }

    @Test
    fun `the global default beats the current session level on model switch`() = runTest {
        val modelTwo = reasoningModel.copy(id = "model-b")
        val s = session(
            reasoningModel,
            settingsManager = SettingsManager.inMemory(
                Settings(defaultThinkingLevel = ModelThinkingLevel.LOW)
            )
        )

        s.setThinkingLevel(ModelThinkingLevel.HIGH)
        s.setModel(modelTwo)

        assertEquals(ModelThinkingLevel.LOW, s.thinkingLevel)
    }

    @Test
    fun `persisting a thinking level stores the requested level even when clamped for the session`() =
        runTest {
            // extendedModel's map marks medium unsupported; it clamps up to high.
            val s = session(extendedModel)

            s.setThinkingLevel(ModelThinkingLevel.MEDIUM, persist = true)

            assertEquals(ModelThinkingLevel.HIGH, s.thinkingLevel)
            assertEquals(ModelThinkingLevel.MEDIUM, s.settingsManager.getDefaultThinkingLevel())
        }

    @Test
    fun `a session-only thinking level change writes nothing to settings`() = runTest {
        val settingsManager = SettingsManager.inMemory(
            Settings(defaultThinkingLevel = ModelThinkingLevel.LOW)
        )
        val s = session(reasoningModel, settingsManager = settingsManager)

        s.setThinkingLevel(ModelThinkingLevel.HIGH)

        assertEquals(ModelThinkingLevel.HIGH, s.thinkingLevel)
        assertEquals(ModelThinkingLevel.LOW, settingsManager.getDefaultThinkingLevel())
    }

    @Test
    fun `persisting a model does not persist a thinking level`() = runTest {
        val modelTwo = reasoningModel.copy(id = "model-b")
        val settingsManager = SettingsManager.inMemory()
        val s = session(reasoningModel, settingsManager = settingsManager)

        s.setThinkingLevel(ModelThinkingLevel.HIGH)
        s.setModel(modelTwo, persist = true)

        assertEquals(
            "the current session level is re-applied",
            ModelThinkingLevel.HIGH,
            s.thinkingLevel
        )
        assertNull(
            "model persistence never rewrites the thinking default",
            settingsManager.getDefaultThinkingLevel()
        )
    }
}
