package works.resolve.pathfinder.data.conversations

import androidx.annotation.MainThread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import org.slf4j.LoggerFactory
import works.resolve.pathfinder.agent.AgentEvent
import works.resolve.pathfinder.ai.AssistantMessage
import works.resolve.pathfinder.ai.AssistantMessageEvent
import works.resolve.pathfinder.ai.TextContent
import works.resolve.pathfinder.ai.ThinkingContent
import works.resolve.pathfinder.ai.auth.ModelsError
import works.resolve.pathfinder.ai.auth.ModelsErrorCode
import works.resolve.pathfinder.codingagent.core.CreateAgentSessionResult
import works.resolve.pathfinder.codingagent.core.SessionBusyException
import works.resolve.pathfinder.codingagent.core.SessionError
import works.resolve.pathfinder.codingagent.core.SessionErrorCode
import works.resolve.pathfinder.codingagent.core.StreamingBehavior

/** Retains the parts of the zero-replay event stream that a returning screen cannot read from AgentState. */
@MainThread
internal class LiveConversation(
    val result: CreateAgentSessionResult,
    parent: CoroutineScope,
    private val onAssistantStart: (LiveConversation) -> Unit,
    private val onSettled: (LiveConversation) -> Unit
) {
    enum class Failure { AUTH, BUSY, SAVE, INTERRUPTED }

    data class Progress(
        val queue: AgentEvent.QueueUpdate = AgentEvent.QueueUpdate(emptyList(), emptyList()),
        val retry: AgentEvent.AutoRetryStart? = null,
        val compacting: Boolean = false,
        val treeRevision: Long = 0,
        val failure: Failure? = null
    )

    val agent = result.session
    val id = agent.sessionManager.getSessionId()
    private val scope = parent + SupervisorJob(parent.coroutineContext[Job])
    private val _progress = MutableStateFlow(Progress())
    val progress = _progress.asStateFlow()

    // isStreaming covers retry and compaction but starts only after the suspending auth check.
    private val pendingPrompts = mutableSetOf<Job>()
    val busy: Boolean get() = pendingPrompts.isNotEmpty() || agent.isStreaming.value

    // Pending steering and preflight/storage failures have no durable representation.
    val canRelease: Boolean
        get() = !busy && agent.pendingMessageCount == 0 && progress.value.failure == null

    data class StreamingMessage(val boundary: AssistantMessage, val tail: String)

    private var boundary: AssistantMessage? = null
    private var tail = StringBuilder()
    private val revision = MutableStateFlow(0L)

    // Conflate before copying the growing tail. With no screen observing, deltas only append.
    val streaming = revision.map { boundary?.let { StreamingMessage(it, tail.toString()) } }

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            agent.events.collect(::onEvent)
        }
    }

    fun send(text: String, customPrompt: String) {
        val behavior = if (agent.isStreaming.value) StreamingBehavior.STEER else null
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            pendingPrompts += coroutineContext.job
            try {
                agent.prompt(text, behavior, customPrompt)
            } catch (e: SessionBusyException) {
                fail(Failure.BUSY)
            } catch (e: ModelsError) {
                if (e.code != ModelsErrorCode.AUTH && e.code != ModelsErrorCode.OAUTH) throw e
                fail(Failure.AUTH)
            } catch (e: SessionError) {
                when (e.code) {
                    SessionErrorCode.AUTH -> fail(Failure.AUTH)
                    SessionErrorCode.STORAGE -> fail(Failure.SAVE)
                    else -> throw e
                }
            } finally {
                pendingPrompts -= coroutineContext.job
                if (!busy) onSettled(this@LiveConversation)
            }
        }
    }

    private fun fail(failure: Failure) {
        logger.error("prompt_failed: {}", failure)
        _progress.update { it.copy(failure = failure) }
    }

    fun dismissFailure() {
        _progress.update { it.copy(failure = null) }
    }

    fun interrupt() {
        _progress.update { it.copy(failure = Failure.INTERRUPTED) }
        stop()
    }

    fun stop() {
        // AgentSession.abort cannot see a prompt still suspended in its auth preflight.
        if (!agent.isStreaming.value) pendingPrompts.toList().forEach { it.cancel() }
        scope.launch(start = CoroutineStart.UNDISPATCHED) { agent.abort() }
    }

    suspend fun dispose() {
        try {
            agent.dispose()
        } finally {
            scope.cancel()
        }
    }

    private fun onEvent(event: AgentEvent) {
        when (event) {
            is AgentEvent.AutoRetryStart -> _progress.update { it.copy(retry = event) }

            is AgentEvent.AutoRetryEnd -> _progress.update { it.copy(retry = null) }

            is AgentEvent.QueueUpdate -> _progress.update { it.copy(queue = event) }

            is AgentEvent.CompactionStart -> _progress.update { it.copy(compacting = true) }

            is AgentEvent.CompactionEnd -> _progress.update {
                it.copy(compacting = false, treeRevision = it.treeRevision + 1)
            }

            is AgentEvent.MessageStart -> {
                val message = event.message as? AssistantMessage ?: return
                seed(message)
                // The first user message has flushed by the following assistant start.
                onAssistantStart(this)
            }

            is AgentEvent.MessageUpdate -> when (val update = event.assistantMessageEvent) {
                is AssistantMessageEvent.Boundary -> seed(update.partial)
                is AssistantMessageEvent.TextDelta -> append(update.contentIndex, update.delta)
                is AssistantMessageEvent.ThinkingDelta -> append(update.contentIndex, update.delta)
                else -> Unit
            }

            // message_end precedes the tree append; turn_end supplies the final entry ids.
            is AgentEvent.MessageEnd -> {
                _progress.update { it.copy(treeRevision = it.treeRevision + 1) }
                seed(null)
            }

            is AgentEvent.TurnEnd -> _progress.update {
                it.copy(treeRevision = it.treeRevision + 1)
            }

            else -> Unit
        }
    }

    private fun seed(partial: AssistantMessage?) {
        boundary = partial
        tail = StringBuilder()
        when (val last = partial?.content?.lastOrNull()) {
            is TextContent -> tail.append(last.text)
            is ThinkingContent -> tail.append(last.thinking)
            else -> Unit
        }
        revision.value++
    }

    private fun append(index: Int, delta: String) {
        if (index != boundary?.content?.lastIndex) return
        tail.append(delta)
        revision.value++
    }

    private companion object {
        val logger = LoggerFactory.getLogger(LiveConversation::class.java)
    }
}
