package works.resolve.pathfinder.data.conversations

import androidx.annotation.MainThread
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import works.resolve.pathfinder.ai.utils.uuidv7
import works.resolve.pathfinder.codingagent.core.SessionError
import works.resolve.pathfinder.codingagent.core.SessionErrorCode
import works.resolve.pathfinder.codingagent.core.SessionInfo
import works.resolve.pathfinder.codingagent.core.SessionManager
import works.resolve.pathfinder.data.settings.SettingsRepository
import works.resolve.pathfinder.runtime.AgentFactory

/** The prompt is a temporary drawer title until the first persisted summary is available. */
data class ConversationRun(val prompt: String, val running: Boolean, val token: String = uuidv7())

/** Session ownership lasts beyond a screen. Only the runtime writes conversation history. */
@MainThread
class ConversationRepository(
    private val sessionsDir: File,
    private val settings: SettingsRepository,
    private val factory: AgentFactory,
    processScope: CoroutineScope,
    private val startResearch: () -> Boolean,
    private val idFactory: () -> String = ::uuidv7,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    private val scope = processScope + Dispatchers.Main.immediate
    private val selection = Mutex()
    private val summaryReads = Mutex()
    private val _summaries = MutableStateFlow<List<SessionInfo>?>(null)
    val summaries = _summaries.asStateFlow()

    private val _runs = MutableStateFlow<Map<String, ConversationRun>>(emptyMap())
    val runs = _runs.asStateFlow()

    private val live = mutableMapOf<String, LiveConversation>()
    internal var current: LiveConversation? = null
        private set

    init {
        scope.launch {
            summaryReads.withLock {
                _summaries.value = SessionManager.list(sessionsDir, ioDispatcher = ioDispatcher)
            }
        }
    }

    internal suspend fun resume(activeId: String?): LiveConversation = selection.withLock {
        current ?: activate(resolveSession(activeId))
    }

    internal suspend fun create(): LiveConversation = selection.withLock {
        activate(newManager())
    }

    internal suspend fun open(id: String): LiveConversation? = selection.withLock {
        live[id]?.let { existing ->
            if (existing !== current) {
                persistSelection(id)
                select(existing)
            }
            return existing
        }
        val file = summaries.value?.firstOrNull { it.id == id }?.path ?: return null
        activate(openSession(file) ?: return null)
    }

    /** A persona change rebuilds the agent over the same tree, never during a prompt. */
    internal suspend fun rebuild(conversation: LiveConversation): LiveConversation? =
        selection.withLock(owner = conversation) {
            if (current !== conversation || !conversation.canRelease) return null
            activate(conversation.manager)
        }

    internal enum class SendResult { SENT, BUSY, START_FAILED }

    internal fun send(conversation: LiveConversation, text: String): SendResult {
        // Only a rebuild of this very agent can invalidate it during send. In particular,
        // another conversation releasing its resources must not block a prompt here.
        if (current !== conversation || selection.holdsLock(conversation)) return SendResult.BUSY
        if (conversation.busy) {
            // Only a live stream can accept steering. Don't enqueue a second auth preflight
            // or send into a run that lost foreground protection and is still settling.
            if (!conversation.agent.isStreaming.value ||
                runs.value[conversation.id]?.running != true
            ) {
                return SendResult.BUSY
            }
        } else {
            // Start synchronously from the visible send action, never from a lifecycle callback.
            if (runs.value.values.none { it.running } && !startResearch()) {
                return SendResult.START_FAILED
            }
            conversation.dismissFailure()
            _runs.value += conversation.id to ConversationRun(text, running = true)
        }
        conversation.send(text)
        return SendResult.SENT
    }

    /** Stale notification actions must not target a later prompt in the same conversation. */
    internal fun sessionForRun(token: String): String? =
        runs.value.entries.firstOrNull { it.value.running && it.value.token == token }?.key

    internal fun stopRun(token: String) {
        val id = sessionForRun(token) ?: return
        live[id]?.stop()
    }

    internal fun interruptResearch() {
        // The service must stop immediately. A new send cannot rely on its protection
        // while the interrupted sessions finish their terminal writes.
        val active = runs.value.filterValues { it.running }
        _runs.value += active.mapValues { it.value.copy(running = false) }
        active.keys.forEach { id -> live[id]?.interrupt() }
    }

    internal fun dismissFailure(conversation: LiveConversation) {
        if (conversation.progress.value.failure == null) return
        conversation.dismissFailure()
        if (!conversation.busy) _runs.value -= conversation.id
    }

    internal fun forEachLive(action: (LiveConversation) -> Unit) = live.values.forEach(action)

    internal class InvalidConfiguration(cause: Exception) : Exception(cause)
    internal class SelectionWriteFailed(cause: Exception) : Exception(cause)

    private suspend fun persistSelection(id: String) {
        try {
            settings.setActiveSessionId(id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw SelectionWriteFailed(e)
        }
    }

    private suspend fun activate(manager: SessionManager): LiveConversation {
        val result = try {
            factory.create(manager)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw InvalidConfiguration(e)
        }
        try {
            persistSelection(manager.getSessionId())
        } catch (e: Exception) {
            result.session.dispose()
            throw e
        }
        val incoming = LiveConversation(
            manager,
            result,
            scope,
            onAssistantStart = { refreshSummary(it, onlyIfMissing = true) },
            onSettled = ::onSettled
        )
        select(incoming)
        return incoming
    }

    private suspend fun select(incoming: LiveConversation) {
        val outgoing = current
        current = incoming
        if (outgoing != null) releaseIfIdle(outgoing)
        live[incoming.id] = incoming
    }

    private fun onSettled(conversation: LiveConversation) {
        val id = conversation.id
        val run = _runs.value[id] ?: return
        if (conversation.progress.value.failure == null) {
            _runs.value -= id
        } else {
            _runs.value += id to run.copy(running = false)
        }
        refreshSummary(conversation, onlyIfMissing = false)
        if (current === conversation) return
        scope.launch {
            // Switching back and final disposal compete for the same writer. Check
            // selection inside the lock, not when the run first reported idle.
            selection.withLock { releaseIfIdle(conversation) }
        }
    }

    private suspend fun releaseIfIdle(conversation: LiveConversation) {
        if (conversation === current || !conversation.canRelease) return
        if (!live.remove(conversation.id, conversation)) return
        try {
            conversation.dispose()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            logger.warn("session_cleanup_failed")
        }
    }

    private suspend fun newManager() = SessionManager.create(
        sessionsDir,
        idFactory = idFactory,
        ioDispatcher = ioDispatcher
    )

    // A selected but never-flushed conversation has no file. Fall back by file mtime,
    // not the message-derived timestamp used for sorting the drawer.
    private suspend fun resolveSession(activeId: String?): SessionManager {
        if (activeId != null) {
            SessionManager.findSessionById(sessionsDir, activeId, ioDispatcher)
                ?.let { file -> openSession(file)?.let { return it } }
        }
        SessionManager.findMostRecentSession(sessionsDir, ioDispatcher)
            ?.let { file -> openSession(file)?.let { return it } }
        return newManager()
    }

    private suspend fun openSession(file: File): SessionManager? = try {
        SessionManager.open(file, idFactory = idFactory, ioDispatcher = ioDispatcher)
    } catch (e: SessionError) {
        if (e.code == SessionErrorCode.STORAGE) throw e
        logger.warn("session_open_skipped: file={}", file.name, e)
        null
    }

    private fun refreshSummary(conversation: LiveConversation, onlyIfMissing: Boolean) {
        val file = conversation.manager.getSessionFile() ?: return
        scope.launch {
            // A late directory scan or first-message read must not overwrite a completed run.
            summaryReads.withLock {
                val rows = summaries.value.orEmpty()
                if (onlyIfMissing && rows.any { it.id == conversation.id }) return@withLock
                val info = SessionManager.buildSessionInfo(file, ioDispatcher) ?: return@withLock
                _summaries.value = (rows.filterNot { it.id == info.id } + info)
                    .sortedByDescending { it.modified }
            }
        }
    }

    private companion object {
        val logger = LoggerFactory.getLogger(ConversationRepository::class.java)
    }
}
