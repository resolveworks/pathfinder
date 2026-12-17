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

/** Session ownership lasts beyond a screen. Only the runtime writes conversation history. */
@MainThread
class ConversationRepository(
    private val sessionsDir: File,
    private val settings: SettingsRepository,
    private val factory: AgentFactory,
    processScope: CoroutineScope,
    private val idFactory: () -> String = ::uuidv7,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    private val scope = processScope + Dispatchers.Main.immediate
    private val selection = Mutex()
    private val summaryReads = Mutex()
    private val _summaries = MutableStateFlow<List<SessionInfo>?>(null)
    val summaries = _summaries.asStateFlow()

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
        current?.takeIf { it.id == id }?.let { return it }
        val file = summaries.value?.firstOrNull { it.id == id }?.path ?: return null
        activate(openSession(file) ?: return null)
    }

    /** A persona change rebuilds the agent over the same tree, never during a prompt. */
    internal suspend fun rebuild(conversation: LiveConversation): LiveConversation? =
        selection.withLock {
            if (current !== conversation || conversation.busy) return null
            activate(conversation.manager)
        }

    internal fun send(conversation: LiveConversation, text: String): Boolean {
        if (selection.isLocked || current !== conversation) return false
        conversation.send(text)
        return true
    }

    internal class Busy : Exception()
    internal class InvalidConfiguration(cause: Exception) : Exception(cause)
    internal class SelectionWriteFailed(cause: Exception) : Exception(cause)

    private suspend fun activate(manager: SessionManager): LiveConversation {
        if (current?.busy == true) throw Busy()
        val result = try {
            factory.create(manager)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw InvalidConfiguration(e)
        }
        try {
            settings.setActiveSessionId(manager.getSessionId())
        } catch (e: CancellationException) {
            result.session.dispose()
            throw e
        } catch (e: Exception) {
            result.session.dispose()
            throw SelectionWriteFailed(e)
        }
        current?.dispose()
        return LiveConversation(manager, result, scope, ::refreshSummary).also { current = it }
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
