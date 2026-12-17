package works.resolve.pathfinder.ui.chat

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.viewModelScope
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.Description
import works.resolve.pathfinder.R
import works.resolve.pathfinder.agent.Agent
import works.resolve.pathfinder.agent.AgentEvent
import works.resolve.pathfinder.agent.AgentTool
import works.resolve.pathfinder.agent.AgentToolResult
import works.resolve.pathfinder.agent.StreamFn
import works.resolve.pathfinder.ai.AssistantMessage
import works.resolve.pathfinder.ai.AssistantMessageEvent
import works.resolve.pathfinder.ai.ChatApi
import works.resolve.pathfinder.ai.Context
import works.resolve.pathfinder.ai.Message
import works.resolve.pathfinder.ai.Model
import works.resolve.pathfinder.ai.ModelThinkingLevel
import works.resolve.pathfinder.ai.Models
import works.resolve.pathfinder.ai.Provider
import works.resolve.pathfinder.ai.SimpleStreamOptions
import works.resolve.pathfinder.ai.StopReason
import works.resolve.pathfinder.ai.TextContent
import works.resolve.pathfinder.ai.ThinkingContent
import works.resolve.pathfinder.ai.Tool
import works.resolve.pathfinder.ai.ToolCall
import works.resolve.pathfinder.ai.ToolResultMessage
import works.resolve.pathfinder.ai.Usage
import works.resolve.pathfinder.ai.UserMessage
import works.resolve.pathfinder.ai.auth.ApiKeyCredential
import works.resolve.pathfinder.ai.auth.AuthEvent
import works.resolve.pathfinder.ai.auth.AuthInteraction
import works.resolve.pathfinder.ai.auth.AuthMethodInfo
import works.resolve.pathfinder.ai.auth.AuthPrompt as AuthInteractionPrompt
import works.resolve.pathfinder.ai.auth.AuthType
import works.resolve.pathfinder.ai.auth.Credential
import works.resolve.pathfinder.ai.auth.CredentialInfo
import works.resolve.pathfinder.ai.auth.CredentialStore
import works.resolve.pathfinder.ai.auth.CredentialType
import works.resolve.pathfinder.ai.auth.MapCatalogAuthRegistry
import works.resolve.pathfinder.ai.auth.ModelAuth
import works.resolve.pathfinder.ai.auth.NoopAuthContext
import works.resolve.pathfinder.ai.auth.OAuthAuth
import works.resolve.pathfinder.ai.auth.OAuthCredential
import works.resolve.pathfinder.ai.auth.ProviderAuthService
import works.resolve.pathfinder.ai.transport.HttpStreamingTransport
import works.resolve.pathfinder.ai.transport.TransportRequest
import works.resolve.pathfinder.ai.transport.TransportResponse
import works.resolve.pathfinder.codingagent.core.AgentSession
import works.resolve.pathfinder.codingagent.core.BranchSummaryEntry
import works.resolve.pathfinder.codingagent.core.MessageEntry
import works.resolve.pathfinder.codingagent.core.ModelChangeEntry
import works.resolve.pathfinder.codingagent.core.SessionError
import works.resolve.pathfinder.codingagent.core.SessionErrorCode
import works.resolve.pathfinder.codingagent.core.SessionInfo
import works.resolve.pathfinder.codingagent.core.SessionManager
import works.resolve.pathfinder.codingagent.core.ThinkingLevelEntry
import works.resolve.pathfinder.data.settings.SettingsRepository
import works.resolve.pathfinder.runtime.AgentFactory
import works.resolve.pathfinder.runtime.NativeAgentFactory
import works.resolve.pathfinder.tools.webfetch.WebFetchTool
import works.resolve.pathfinder.tools.websearch.SearchProviderService
import works.resolve.pathfinder.tools.websearch.WebSearchTool

/** Model and thinking configuration: live switches, startup defaults, model scope, and session-configuration seeding. */
internal class ModelConfigurationViewModelTest : ChatHarnessTest() {

    @Test
    fun invalidModel_andResolverValidation_areRejectedSafely() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            val vm = h.newViewModel()
            vm.awaitState { it.status == ChatStatus.NeedsConfiguration }

            // No bound session: nothing to switch, safe error.
            vm.selectModel("zai", "glm-4.7")
            vm.awaitState { it.error != null }
            assertEquals(ChatStatus.NeedsConfiguration, vm.uiState.value.status)
            assertEquals(0, h.countSessions())
            vm.dismissError()

            vm.configure(apiKey = "k")
            vm.awaitState { it.status == ChatStatus.Ready }
            val agentsBefore = h.createdAgents.size

            vm.selectModel("zai", "not-a-model")
            vm.awaitState { it.error != null }
            assertEquals(UiString(R.string.error_unknown_model), vm.uiState.value.error)
            assertEquals(agentsBefore, h.createdAgents.size)
            assertEquals("glm-5.3", vm.uiState.value.selectedModel?.modelId)
            vm.dismissError()

            h.rejectedModelIds += "glm-5.3"
            vm.selectModel("zai", "glm-5.3")
            vm.awaitState { it.error != null }
            assertEquals(agentsBefore, h.createdAgents.size)
            assertTrue(vm.uiState.value.status == ChatStatus.Ready)
            assertEquals("glm-5.3", vm.uiState.value.selectedModel?.modelId)
            assertNull(h.settingsManager.getDefaultModel())

            vm.closeForTest()
        }

    @Test
    fun settingsWriteFailure_affectsOnlyTheExplicitStartupDefaultSave() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            val vm = h.newViewModel()
            vm.awaitState { it.status == ChatStatus.NeedsConfiguration }
            vm.configure(apiKey = "k")
            vm.awaitState { it.status == ChatStatus.Ready }
            val settingsBefore = h.storedSettingsJson()

            h.failingDataStore.failWrites = true

            vm.selectModel("zai", "glm-4.7")
            mainDispatcherRule.scheduler.runCurrent()
            assertEquals("glm-4.7", vm.uiState.value.selectedModel?.modelId)
            assertNull(vm.uiState.value.error)
            assertNull(h.settingsManager.getDefaultModel())

            vm.saveStartupDefault("zai", "glm-5.2")
            val failed = vm.awaitState { it.error != null }
            assertEquals(UiString(R.string.error_settings_save), failed.error)
            assertEquals("glm-5.2", failed.selectedModel?.modelId)
            assertEquals(ChatStatus.Ready, failed.status)

            // SettingsManager keeps the failed write's value in memory.
            h.failingDataStore.failWrites = false
            assertEquals(settingsBefore, h.storedSettingsJson())

            vm.closeForTest()
        }

    @Test
    fun switchingToAFlushedSession_appendsTheMissingThinkingSeed_inPlace() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            val vm = h.newViewModel()
            vm.awaitState { it.status == ChatStatus.NeedsConfiguration }
            vm.configure(apiKey = "k")
            vm.awaitState { it.status == ChatStatus.Ready }
            val firstId = vm.uiState.value.activeSessionId!!
            vm.exchange(h, "hi", "ok")
            vm.closeForTest()

            // A pre-existing session without a thinking entry (as written by
            // an older process, hand-built here): switching to it appends the
            // clamped-default thinking_level_change in place through the
            // manager — no rewrite, no cross-session leakage.
            val other = kotlinx.coroutines.runBlocking { h.createSession() }
            kotlinx.coroutines.runBlocking {
                other.appendModelChange("zai", "glm-4.7")
                other.appendMessage(works.resolve.pathfinder.ai.UserMessage.ofText("Old", 1L))
                other.appendMessage(h.assistant("Stock").copy(timestamp = 2L))
            }
            // The switch entry point addresses listed sessions (the drawer
            // renders from the summaries), and only the one-time build lists
            // files written outside the active session — so the restarted
            // ViewModel must list it before the switch.
            val vm2 = h.newViewModel()
            vm2.awaitState {
                it.status == ChatStatus.Ready &&
                    it.activeSessionId == firstId &&
                    it.sessionSummaries.any { s -> s.id == other.getSessionId() }
            }
            val firstBefore = h.stored(firstId)!!.getEntries()

            vm2.switchSession(other.getSessionId())
            val state = vm2.awaitState { it.activeSessionId == other.getSessionId() }
            assertEquals(2, state.messages.size)
            waitUntil {
                h.stored(other.getSessionId())!!
                    .getEntries()
                    .filterIsInstance<ThinkingLevelEntry>().isNotEmpty()
            }
            assertEquals(firstBefore, h.stored(firstId)!!.getEntries())
            val reloaded = h.stored(other.getSessionId())!!
            assertEquals(2, reloaded.buildSessionContext().messages.size)
            assertEquals(
                listOf("medium"),
                reloaded.getEntries().filterIsInstance<ThinkingLevelEntry>()
                    .map { it.thinkingLevel }
            )

            vm2.closeForTest()
        }

    @Test
    fun selectModel_rejectsUnauthenticatedProvider_safely() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            val vm = h.newViewModel()
            vm.awaitState { it.status == ChatStatus.NeedsConfiguration }
            vm.configure(apiKey = "k")
            vm.awaitState { it.status == ChatStatus.Ready }
            val sessionId = vm.uiState.value.activeSessionId!!
            val entriesBefore = h.createdAgents.single().sessionManager.getEntries().size

            // A key-only credential is incomplete for Cloudflare (account/gateway
            // ids required): the provider is unconfigured, its availability
            // list is empty, and checkAuth rejects the live switch — nothing
            // appended, model unchanged.
            h.credentials.creds["cloudflare-ai-gateway"] = ApiKeyCredential("cf", emptyMap())
            vm.refreshProviderStatus()
            assertFalse(
                vm.uiState.value.providerOptions.first { o ->
                    o.id == "cloudflare-ai-gateway"
                }.configured
            )
            assertTrue(
                vm.uiState.value.modelOptions.none {
                    it.providerId == "cloudflare-ai-gateway"
                }
            )

            vm.selectModel("cloudflare-ai-gateway", "workers-ai/test-model")
            vm.awaitState { it.error != null }
            assertEquals(ChatStatus.Ready, vm.uiState.value.status)
            assertEquals("glm-5.3", vm.uiState.value.selectedModel?.modelId)
            assertEquals(entriesBefore, h.createdAgents.single().sessionManager.getEntries().size)
            assertEquals(0, h.countSessions())

            vm.closeForTest()
        }

    @Test
    fun unknownProviderSettings_deriveAvailableModel_andRejectUnknownPicks() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            h.seedStartupDefault("not-a-provider", "glm-4.7")
            h.credentials.creds["zai"] = ApiKeyCredential("stored-key")

            val vm = h.newViewModel()
            val state = vm.awaitState { it.status == ChatStatus.Ready }
            assertEquals("glm-5.3", state.selectedModel?.modelId)
            assertTrue(state.modelOptions.all { it.providerId == "zai" })
            assertTrue(state.modelOptions.isNotEmpty())

            vm.selectModel("not-a-provider", "glm-4.7")
            vm.awaitState { it.error != null }
            assertEquals(ChatStatus.Ready, vm.uiState.value.status)
            assertEquals(UiString(R.string.error_unknown_model), vm.uiState.value.error)

            vm.closeForTest()
        }

    // ---- thinking level ----

    /**
     * A new session seeds the default thinking level ("medium" default),
     * clamped to the model; the chip surfaces fold onto the live session
     * state.
     */

    @Test
    fun newSession_seedsDefaultThinkingLevel_andProjectsTheChipSurfaces() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            val vm = h.newViewModel()
            vm.awaitState { it.status == ChatStatus.NeedsConfiguration }
            vm.configure(apiKey = "k")
            val ready = vm.awaitState { it.status == ChatStatus.Ready }
            val sessionId = ready.activeSessionId!!

            // glm-5.3 has a thinkingLevelMap: low/high/max supported, the
            // "medium" default clamps up to high before seeding.
            assertEquals(ModelThinkingLevel.HIGH, ready.thinkingLevel)
            assertEquals(
                listOf(
                    ModelThinkingLevel.LOW,
                    ModelThinkingLevel.HIGH,
                    ModelThinkingLevel.MAX
                ),
                ready.availableThinkingLevels
            )
            assertNull(ready.defaultThinkingLevel)

            waitUntil { h.liveManager(sessionId).getEntries().size == 2 }
            val seeded = h.liveManager(sessionId)
            assertEquals(
                listOf("high"),
                seeded.getEntries().filterIsInstance<ThinkingLevelEntry>()
                    .map { it.thinkingLevel }
            )

            vm.closeForTest()
        }

    /**
     * One setThinkingLevel call switches the session chip, and a pick never
     * persists the default (pi persists only via a separate action). The
     * append-only-on-change entry behavior is AgentSessionThinkingTest's.
     */

    @Test
    fun selectThinkingLevel_switchesTheChip_neverPersistingTheDefault() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            val vm = h.newViewModel()
            vm.awaitState { it.status == ChatStatus.NeedsConfiguration }
            vm.configure(apiKey = "k")
            vm.awaitState { it.status == ChatStatus.Ready }

            vm.selectThinkingLevel(ModelThinkingLevel.HIGH)
            val switched = vm.awaitState { it.thinkingLevel == ModelThinkingLevel.HIGH }
            assertNull(
                "no default persisted by a pick (pi persists only via Ctrl+S)",
                switched.defaultThinkingLevel
            )
            assertNull(h.settingsManager.getDefaultThinkingLevel())

            // Re-picking the current level is a quiet no-op.
            vm.selectThinkingLevel(ModelThinkingLevel.HIGH)
            mainDispatcherRule.scheduler.advanceUntilIdle()
            assertEquals(ModelThinkingLevel.HIGH, vm.uiState.value.thinkingLevel)
            assertNull(vm.uiState.value.error)

            vm.closeForTest()
        }

    /**
     * setThinkingLevel clamps to the model's capabilities: glm-5.3's map
     * supports only low/high/max, so a minimal pick rounds up to low.
     */

    @Test
    fun selectThinkingLevel_clampsToTheModelSupportedLevels() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            val vm = h.newViewModel()
            vm.awaitState { it.status == ChatStatus.NeedsConfiguration }
            vm.configure(apiKey = "k")
            vm.awaitState { it.status == ChatStatus.Ready }

            vm.selectModel("zai", "glm-5.3")
            val switched = vm.awaitState { it.selectedModel?.modelId == "glm-5.3" }
            // The switch re-applied the session's medium clamped to the new map.
            assertEquals(ModelThinkingLevel.HIGH, switched.thinkingLevel)
            assertEquals(
                listOf(ModelThinkingLevel.LOW, ModelThinkingLevel.HIGH, ModelThinkingLevel.MAX),
                switched.availableThinkingLevels
            )

            vm.selectThinkingLevel(ModelThinkingLevel.MINIMAL)
            vm.awaitState { it.thinkingLevel == ModelThinkingLevel.LOW }

            vm.closeForTest()
        }

    /**
     * Applies to the live session clamped, but persists the requested
     * default thinking level even when the current model clamps it:
     * glm-4.7 supports at most high, so xhigh runs as high while the setting
     * stores xhigh.
     */

    @Test
    fun setThinkingLevelDefault_persistsTheRequestedLevel_andRunsItClamped() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            val vm = h.newViewModel()
            vm.awaitState { it.status == ChatStatus.NeedsConfiguration }
            vm.configure(apiKey = "k")
            vm.awaitState { it.status == ChatStatus.Ready }

            vm.setThinkingLevelDefault(ModelThinkingLevel.XHIGH)
            val defaulted = vm.awaitState { it.defaultThinkingLevel == ModelThinkingLevel.XHIGH }

            assertEquals(
                ModelThinkingLevel.XHIGH,
                h.settingsManager.getDefaultThinkingLevel()
            )
            assertEquals(
                "the session runs the clamped level",
                ModelThinkingLevel.MAX,
                defaulted.thinkingLevel
            )
            assertEquals(
                "the thinking chip projects the clamped session level",
                ModelThinkingLevel.MAX,
                h.createdAgents.last().thinkingLevel
            )

            vm.closeForTest()
        }

    /**
     * On model switch the stored global default wins over the session's
     * current level, clamped to the new model.
     */

    @Test
    fun selectModel_reappliesTheStoredDefaultThinkingLevel() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            h.seedStartupDefault("zai", "glm-4.7")
            h.credentials.creds["zai"] = ApiKeyCredential("stored-key")
            val vm = h.newViewModel()
            vm.awaitState { it.status == ChatStatus.Ready }

            vm.setThinkingLevelDefault(ModelThinkingLevel.LOW)
            vm.awaitState { it.thinkingLevel == ModelThinkingLevel.LOW }
            vm.selectThinkingLevel(ModelThinkingLevel.HIGH)
            vm.awaitState { it.thinkingLevel == ModelThinkingLevel.HIGH }

            vm.selectModel("zai", "glm-5.3")
            vm.awaitState { it.selectedModel?.modelId == "glm-5.3" }
            val reapply = vm.awaitState { it.thinkingLevel == ModelThinkingLevel.LOW }
            assertEquals(ModelThinkingLevel.LOW, reapply.thinkingLevel)

            vm.closeForTest()
        }

    /**
     * On session load the branch's recorded level wins over the global
     * default: a reload keeps it and does not re-seed over it.
     */

    @Test
    fun sessionReload_restoresTheBranchThinkingLevel() = runTest(mainDispatcherRule.scheduler) {
        val h = harness()
        val vm = h.newViewModel()
        vm.awaitState { it.status == ChatStatus.NeedsConfiguration }
        vm.configure(apiKey = "k")
        vm.awaitState { it.status == ChatStatus.Ready }
        val sessionId = vm.uiState.value.activeSessionId!!

        // Flush the session first: without an assistant message there is no
        // file, and a reload could not restore anything.
        vm.exchange(h, "Hello", "world")
        vm.selectThinkingLevel(ModelThinkingLevel.MAX)
        waitUntil { h.stored(sessionId)!!.getEntries().size == 6 }
        vm.closeForTest()

        val vm2 = h.newViewModel()
        val restored = vm2.awaitState {
            it.status == ChatStatus.Ready &&
                it.activeSessionId == sessionId
        }
        assertEquals(ModelThinkingLevel.MAX, restored.thinkingLevel)
        assertEquals(
            "the branch entry survives reload; no re-seed over it",
            listOf("high", "max"),
            h.stored(sessionId)!!.getEntries()
                .filterIsInstance<ThinkingLevelEntry>()
                .map { it.thinkingLevel }
        )

        vm2.closeForTest()
    }

    @Test
    fun savingDefault_switchesTheCurrentModel_andExtendsTheScopeForNewChats() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            h.credentials.creds["zai"] = ApiKeyCredential("stored-key")
            h.settingsManager.setEnabledModels(listOf("zai/glm-5.3"))
            val vm = h.newViewModel()
            val ready = vm.awaitState { it.status == ChatStatus.Ready }
            val session = h.createdAgents.single()
            assertEquals("glm-5.3", ready.selectedModel?.modelId)

            vm.saveStartupDefault("zai", "glm-4.7")
            val saved = vm.awaitState { it.defaultModel?.modelId == "glm-4.7" }
            assertEquals(ready.activeSessionId, saved.activeSessionId)
            assertEquals(saved.defaultModel, saved.selectedModel)
            assertEquals(
                listOf("glm-5.3", "glm-4.7"),
                session.sessionManager.getEntries().filterIsInstance<ModelChangeEntry>()
                    .map { it.modelId }
            )
            val enabled = listOf("zai/glm-5.3", "zai/glm-4.7")
            assertEquals(enabled, h.settingsManager.getEnabledModels())
            assertEquals(enabled.toSet(), saved.scopedModelKeys)
            assertEquals(
                enabled,
                session.scopedModels.map {
                    "${it.model.provider}/${it.model.id}"
                }
            )

            vm.newSession()
            val fresh = vm.awaitState { it.activeSessionId != ready.activeSessionId }
            assertEquals(saved.defaultModel, fresh.selectedModel)
            vm.closeForTest()
        }

    @Test
    fun liveSelection_doesNotExtendTheModelScope() = runTest(mainDispatcherRule.scheduler) {
        val h = harness()
        h.credentials.creds["zai"] = ApiKeyCredential("stored-key")
        val enabled = listOf("zai/glm-5.3")
        h.settingsManager.setEnabledModels(enabled)
        val vm = h.newViewModel()
        val ready = vm.awaitState { it.status == ChatStatus.Ready }
        val settingsBefore = h.storedSettingsJson()

        vm.selectModel("zai", "glm-4.7")
        val switched = vm.awaitState { it.selectedModel?.modelId == "glm-4.7" }
        assertEquals(ready.scopedModelOptions, switched.scopedModelOptions)
        assertEquals(enabled, h.settingsManager.getEnabledModels())
        assertEquals(settingsBefore, h.storedSettingsJson())
        vm.closeForTest()
    }

    @Test
    fun defaultModel_mirrorsTheSavedDefault_notTheLiveSelection() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            val vm = h.newViewModel()
            vm.awaitState { it.status == ChatStatus.NeedsConfiguration }
            vm.configure(apiKey = "k")
            val ready = vm.awaitState { it.status == ChatStatus.Ready }
            assertNull(ready.defaultModel)

            vm.selectModel("zai", "glm-4.7")
            val switched = vm.awaitState { it.selectedModel?.modelId == "glm-4.7" }
            assertNull(switched.defaultModel)
            assertNull(h.settingsManager.getDefaultProvider())
            assertNull(h.settingsManager.getDefaultModel())

            vm.saveStartupDefault("zai", "glm-5.3")
            val saved = vm.awaitState { it.defaultModel?.modelId == "glm-5.3" }
            assertEquals(saved.defaultModel, saved.selectedModel)
            assertNull(saved.enabledModels)
            assertEquals("zai", h.settingsManager.getDefaultProvider())
            assertEquals("glm-5.3", h.settingsManager.getDefaultModel())

            vm.selectModel("zai", "glm-5.2")
            val switchedAgain = vm.awaitState { it.selectedModel?.modelId == "glm-5.2" }
            assertEquals(saved.defaultModel, switchedAgain.defaultModel)
            assertEquals("glm-5.3", h.settingsManager.getDefaultModel())

            vm.closeForTest()
        }

    /**
     * Persists the ordered list; a FULL selection collapses to the unset
     * scope while an EMPTY selection persists as an empty list, as in pi
     * (the empty list behaves as no scope downstream).
     */
    @Test
    fun toggleModelScope_persistsOrderedList_fullSelectionCollapses_emptyPersistsEmpty() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            val vm = h.newViewModel()
            vm.awaitState { it.status == ChatStatus.NeedsConfiguration }
            vm.configure(apiKey = "k")
            vm.awaitState { it.status == ChatStatus.Ready }
            val all = vm.uiState.value.modelOptions
            assertTrue(all.size >= 2)

            vm.toggleModelScope(all[0].providerId, all[0].modelId, false)
            val curated = vm.awaitState { it.enabledModels != null }.enabledModels!!
            assertEquals(all.drop(1).map { "${it.providerId}/${it.modelId}" }, curated)

            // Unchecking everything persists an EMPTY list (pi's onPersist:
            // only a full selection persists as unset).
            all.drop(1).forEach { vm.toggleModelScope(it.providerId, it.modelId, false) }
            val emptied = vm.awaitState { it.enabledModels?.isEmpty() == true }
            assertEquals(emptyList<String>(), h.settingsManager.getEnabledModels())
            assertEquals(emptied.modelOptions, emptied.scopedModelOptions)

            // Re-checking one model rematerializes the explicit list.
            vm.toggleModelScope(all[1].providerId, all[1].modelId, true)
            val partial = vm.awaitState { it.enabledModels?.size == 1 }
            assertEquals(listOf("${all[1].providerId}/${all[1].modelId}"), partial.enabledModels)

            // Re-enabling every model collapses back to unset.
            all.drop(2).forEach { vm.toggleModelScope(it.providerId, it.modelId, true) }
            vm.toggleModelScope(all[0].providerId, all[0].modelId, true)
            vm.awaitState { it.enabledModels == null }
            assertNull(h.settingsManager.getEnabledModels())

            vm.closeForTest()
        }

    /**
     * A stored reference to a model that is no longer offered (its provider's
     * credential is gone) is preserved in its stored order, and a selection
     * containing one is NOT full: checking every offered model keeps the
     * list materialized (upstream's length-aware allEnabled).
     */
    @Test
    fun toggleModelScope_staleReferenceOfAnUnofferedModel_survivesAFullOfferedSelection() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            val vm = h.newViewModel()
            vm.awaitState { it.status == ChatStatus.NeedsConfiguration }
            vm.configure(apiKey = "k")
            vm.awaitState { it.status == ChatStatus.Ready }
            val all = vm.uiState.value.modelOptions
            val stale = "github-copilot/gpt-4.1" // copilot unconfigured: not offered
            assertTrue(all.none { it.key == stale })

            kotlinx.coroutines.runBlocking {
                h.settingsManager.setEnabledModels(
                    listOf(stale) + all.drop(1).map { it.key }
                )
            }
            vm.refreshProviderStatus()
            vm.awaitState { it.enabledModels?.contains(stale) == true }

            // Checking the last missing offered model enables everything
            // offered — but the stale reference keeps the selection short of
            // set equality, so the list persists with the reference kept.
            vm.toggleModelScope(all[0].providerId, all[0].modelId, true)
            val state = vm.awaitState { it.enabledModels?.contains(all[0].key) == true }
            assertTrue(state.enabledModels!!.contains(stale))
            assertEquals(h.settingsManager.getEnabledModels(), state.enabledModels)
            assertTrue(state.enabledModels!!.last() == stale)
            assertNull(state.error)

            vm.closeForTest()
        }

    @Test
    fun rememberedModelSelections_followProviderAvailabilityWithoutWarnings() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            val copilot = "github-copilot/gpt-4.1"
            val zai = "zai/glm-4.7"
            val preferences = listOf(copilot, "zai/glm-5", zai)
            h.settingsManager.setEnabledModels(preferences)
            h.credentials.creds["zai"] = ApiKeyCredential("stored-key")

            val vm = h.newViewModel()
            val ready = vm.awaitState { it.status == ChatStatus.Ready }
            val agent = h.createdAgents.single()
            assertTrue(ready.sessionWarnings.isEmpty())
            // The unavailable Z.AI id must not fuzzy-match a different model.
            assertEquals(listOf(zai), ready.scopedModelOptions.map { it.key })
            assertEquals("glm-4.7", ready.selectedModel?.modelId)
            assertEquals(listOf("glm-4.7"), agent.scopedModels.map { it.model.id })
            assertEquals(preferences, h.settingsManager.getEnabledModels())

            vm.saveProviderCredential("github-copilot", "copilot-key", emptyMap())
            val connected = vm.awaitState { it.scopedModelKeys == setOf(copilot, zai) }
            assertEquals(listOf(copilot, zai), connected.scopedModelOptions.map { it.key })
            assertEquals(listOf("gpt-4.1", "glm-4.7"), agent.scopedModels.map { it.model.id })
            assertEquals(preferences, h.settingsManager.getEnabledModels())

            vm.removeProviderCredential("github-copilot")
            val disconnected = vm.awaitState { it.scopedModelKeys == setOf(zai) }
            assertEquals(listOf(zai), disconnected.scopedModelOptions.map { it.key })
            assertEquals(ready.activeSessionId, disconnected.activeSessionId)
            assertSame(agent, h.createdAgents.single())
            assertEquals(listOf("glm-4.7"), agent.scopedModels.map { it.model.id })
            assertEquals(preferences, h.settingsManager.getEnabledModels())
            assertTrue(disconnected.sessionWarnings.isEmpty())
            assertNull(disconnected.error)

            vm.closeForTest()
        }

    @Test
    fun scopedModelOptions_followCredentialFiltering() = runTest(mainDispatcherRule.scheduler) {
        val h = harness()
        h.credentials.creds["github-copilot"] = copilotCredential(stringArray("gpt-4.1"))
        h.credentials.creds["zai"] = ApiKeyCredential("z")
        val vm = h.newViewModel()
        val state = vm.awaitState { it.status == ChatStatus.Ready }

        // Display order: GitHub Copilot before Z.AI; name sort puts
        // "glm-5-turbo" before "glm-5.2" ('-' sorts before '.').
        assertEquals(
            listOf("gpt-4.1", "glm-4.7", "glm-5-turbo", "glm-5.2", "glm-5.2-highspeed", "glm-5.3"),
            state.modelOptions.map { it.modelId }
        )
        vm.toggleModelScope("github-copilot", "gpt-4.1", false)
        vm.toggleModelScope("zai", "glm-4.7", false)
        val scoped = vm.awaitState { it.enabledModels != null }
        assertEquals(
            listOf("glm-5-turbo", "glm-5.2", "glm-5.2-highspeed", "glm-5.3"),
            scoped.scopedModelOptions.map { it.modelId }
        )

        vm.closeForTest()
    }

    /**
     * Navigation never changes the running model (pi's navigateTree
     * rebuilds only the transcript), and — because pi's classic format
     * persists no leaf pointer — a reload resumes at the last entry in file
     * order, so the resumed branch fold includes the live-switched model.
     */

    @Test
    fun navigationKeepsTheLiveModel_reloadResumesAtTheFileEndFold() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            h.seedStartupDefault("zai", "glm-4.7")
            h.credentials.creds["zai"] = ApiKeyCredential("stored-key")
            val vm = h.newViewModel()
            val ready = vm.awaitState { it.status == ChatStatus.Ready }
            val sessionId = ready.activeSessionId!!

            vm.exchange(h, "Hello", "world")
            vm.awaitState {
                it.sessionSummaries.firstOrNull { s -> s.id == sessionId }?.messageCount ==
                    3
            }
            vm.selectModel("zai", "glm-5.3")
            vm.awaitState { it.selectedModel?.modelId == "glm-5.3" }

            // Navigating back before the model_change truncates the
            // transcript but keeps the live glm-5.3 agent — no rebuild, the
            // chip still shows the running model.
            val agentsBefore = h.createdAgents.size
            val assistantEntryId = vm.uiState.value.treeRows[2].id
            vm.navigateToTreeEntry(assistantEntryId)
            vm.awaitState {
                h.liveManager(sessionId).getLeafId() == assistantEntryId
            }
            assertEquals(agentsBefore, h.createdAgents.size)
            assertEquals("glm-5.3", vm.uiState.value.selectedModel?.modelId)

            // Reload: navigation persisted nothing, so the leaf is the last
            // entry in file order — the branch fold (seed glm-4.7, then the
            // glm-5.3 model_change) seeds the running agent on glm-5.3.
            vm.closeForTest()
            val vm2 = h.newViewModel()
            val restored = vm2.awaitState {
                it.status == ChatStatus.Ready && it.activeSessionId == sessionId
            }
            assertEquals("glm-4.7", restored.defaultModel?.modelId)
            assertEquals("glm-5.3", restored.selectedModel?.modelId)

            vm2.closeForTest()
        }

    @Test
    fun modelAuthFinishingAfterReopenCannotWriteToTheOldBranch() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            h.seedStartupDefault("zai", "glm-4.7")
            h.credentials.creds["zai"] = ApiKeyCredential("stored-key")
            val vm = h.newViewModel()
            val id = vm.awaitState { it.status == ChatStatus.Ready }.activeSessionId!!
            vm.exchange(h, "First", "Answer")
            vm.awaitState { it.runs.isEmpty() && it.sessionSummaries.any { row -> row.id == id } }

            val checking = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            h.credentials.beforeRead = {
                h.credentials.beforeRead = null
                checking.complete(Unit)
                resume.await()
            }
            vm.selectModel("zai", "glm-5.3")
            checking.await()
            vm.newSession()
            vm.awaitState { it.activeSessionId != id }
            vm.switchSession(id)
            vm.awaitState { it.activeSessionId == id }
            resume.complete(Unit)
            mainDispatcherRule.scheduler.runCurrent()

            vm.exchange(h, "Next", "Reply")
            mainDispatcherRule.scheduler.advanceUntilIdle()
            val history = h.stored(id)!!
            val changes = history.getEntries().filterIsInstance<ModelChangeEntry>()
            assertEquals(listOf("glm-4.7"), changes.map { it.modelId })
            assertEquals(history.getEntries(), history.getBranch())
            assertEquals(listOf("glm-4.7", "glm-4.7"), h.streamedModels.map { it.id })
        }

    @Test
    fun newSession_startsOnTheStartupDefault_notTheResumedBranchModel() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            h.seedStartupDefault("zai", "glm-4.7")
            h.credentials.creds["zai"] = ApiKeyCredential("stored-key")

            val vm = h.newViewModel()
            vm.awaitState { it.status == ChatStatus.Ready }
            val firstId = vm.uiState.value.activeSessionId!!

            // The branch runs glm-5.3 via a live switch, then a restart
            // resumes it on the branch fold.
            vm.exchange(h, "Hello", "world")
            vm.awaitState {
                it.sessionSummaries.firstOrNull { s -> s.id == firstId }?.messageCount == 3
            }
            vm.selectModel("zai", "glm-5.3")
            vm.awaitState { it.selectedModel?.modelId == "glm-5.3" }
            val recorded = h.stored(firstId)!!.getEntries().filterIsInstance<ModelChangeEntry>()
            assertEquals(
                listOf("zai/glm-4.7", "zai/glm-5.3"),
                recorded.map {
                    "${it.provider}/${it.modelId}"
                }
            )
            vm.closeForTest()

            val vm2 = h.newViewModel()
            val reopened = vm2.awaitState {
                it.status == ChatStatus.Ready &&
                    it.activeSessionId == firstId
            }
            assertEquals("glm-5.3", reopened.selectedModel?.modelId)
            assertEquals("glm-4.7", reopened.defaultModel?.modelId)

            // The new chat starts on the saved default, not the resumed
            // branch's glm-5.3, and records it as its seed model_change.
            vm2.newSession()
            val fresh = vm2.awaitState { it.activeSessionId != firstId }
            assertEquals("glm-4.7", fresh.selectedModel?.modelId)
            assertEquals("glm-4.7", h.settingsManager.getDefaultModel())
            waitUntil {
                h.liveManager(fresh.activeSessionId!!).getEntries().isNotEmpty()
            }
            val seed = h.liveManager(fresh.activeSessionId!!)
                .getEntries().filterIsInstance<ModelChangeEntry>().single()
            assertEquals("zai", seed.provider)
            assertEquals("glm-4.7", seed.modelId)

            vm2.closeForTest()
        }

    @Test
    fun newSession_skipsAnOutOfScopeDefault() = runTest(mainDispatcherRule.scheduler) {
        val h = harness()
        val vm = h.newViewModel()
        vm.awaitState { it.status == ChatStatus.NeedsConfiguration }
        vm.configure(apiKey = "k")
        vm.awaitState { it.status == ChatStatus.Ready }
        val firstId = vm.uiState.value.activeSessionId!!

        vm.saveStartupDefault("zai", "glm-4.7")
        vm.awaitState { it.defaultModel?.modelId == "glm-4.7" }
        // Curate the scope down to glm-5.3 only.
        vm.uiState.value.modelOptions.forEach { option ->
            if (!(option.providerId == "zai" && option.modelId == "glm-5.3")) {
                vm.toggleModelScope(option.providerId, option.modelId, false)
            }
        }
        vm.awaitState {
            it.scopedModelOptions.map { option -> option.modelId } == listOf("glm-5.3")
        }

        vm.newSession()
        val fresh = vm.awaitState { it.activeSessionId != firstId }
        assertEquals("glm-5.3", fresh.selectedModel?.modelId)

        vm.closeForTest()
    }

    /** The model chip always mirrors the bound session's running model across new chats and switches. */

    @Test
    fun selectedModel_followsTheBoundSessionAcrossSwitches() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            val vm = h.newViewModel()
            vm.awaitState { it.status == ChatStatus.NeedsConfiguration }
            vm.configure(apiKey = "k")
            vm.awaitState { it.status == ChatStatus.Ready }
            val firstId = vm.uiState.value.activeSessionId!!

            // First session records a transcript, then switches to glm-5.2
            // on-branch; the fold carries the switch across loads.
            vm.exchange(h, "Hello", "world")
            vm.awaitState {
                it.sessionSummaries.firstOrNull { s -> s.id == firstId }?.messageCount == 3
            }
            vm.selectModel("zai", "glm-5.2")
            vm.awaitState { it.selectedModel?.modelId == "glm-5.2" }

            // With no saved default, the fresh chat uses the derived model
            // instead of the previous chat's live selection.
            vm.newSession()
            val fresh = vm.awaitState { it.activeSessionId != firstId }
            assertEquals("glm-5.3", fresh.selectedModel?.modelId)
            val secondId = fresh.activeSessionId!!

            // Switching back restores the branch fold; switching away again
            // re-runs the fresh session's seed — the chip follows each time.
            // (Only flushed sessions are switchable: no file, no drawer row.)
            vm.exchange(h, "Second", "reply")
            vm.awaitState {
                it.sessionSummaries.firstOrNull { s -> s.id == secondId }?.messageCount == 3
            }
            vm.switchSession(firstId)
            vm.awaitState {
                it.activeSessionId == firstId &&
                    it.selectedModel?.modelId == "glm-5.2"
            }
            vm.switchSession(secondId)
            vm.awaitState {
                it.activeSessionId == secondId &&
                    it.selectedModel?.modelId == "glm-5.3"
            }

            vm.closeForTest()
        }

    @Test
    fun unknownProviderAndStaticUnknownModel_rejectedAsUnknownModel() =
        runTest(mainDispatcherRule.scheduler) {
            val h = harness()
            // A configured Copilot credential so a credential read would
            // otherwise succeed — these must still fail statically.
            h.credentials.creds["github-copilot"] = copilotCredential(stringArray("gpt-4.1"))
            val vm = h.newViewModel()
            vm.awaitState { it.status == ChatStatus.Ready }

            vm.selectModel("no-such-provider", "gpt-4.1")
            mainDispatcherRule.scheduler.advanceUntilIdle()
            assertEquals(UiString(R.string.error_unknown_model), vm.uiState.value.error)
            vm.dismissError()

            vm.selectModel("github-copilot", "not-a-catalog-model")
            mainDispatcherRule.scheduler.advanceUntilIdle()
            assertEquals(UiString(R.string.error_unknown_model), vm.uiState.value.error)

            vm.closeForTest()
        }

    @Test
    fun persistedUnknownModelId_isNotMarkedUnavailable() = runTest(mainDispatcherRule.scheduler) {
        val h = harness()
        h.credentials.creds["github-copilot"] = copilotCredential(stringArray("gpt-4.1"))
        // A corrupt id the catalog never carried is not "unavailable for this
        // account": no availability error, the derived replacement just runs
        // (the catalog's first copilot model — pi picks registry order).
        h.seedStartupDefault("github-copilot", "corrupt-model-id")
        val vm = h.newViewModel()

        val state = vm.awaitState { it.status == ChatStatus.Ready }
        assertNull(state.error)
        assertEquals("gpt-4.1", state.selectedModel?.modelId)
        vm.closeForTest()
    }
}
