package works.resolve.pathfinder.agent

import kotlinx.coroutines.flow.Flow
import works.resolve.pathfinder.ai.AssistantMessageEvent
import works.resolve.pathfinder.ai.Model
import works.resolve.pathfinder.ai.SimpleStreamOptions
import works.resolve.pathfinder.ai.TranscriptContext

/**
 * Stream function used by the agent loop (pi's `Models.streamSimple` shape).
 *
 * The loop passes a normalized transcript: the system prompt and tool
 * declarations are carried by the transcript's system messages, never by a
 * separate `systemPrompt`/`tools` context field.
 *
 * Must emit a terminal [AssistantMessageEvent.Done] or [AssistantMessageEvent.Error]
 * unless cancelled. Request failures are encoded as Error events; coroutine
 * cancellation propagates unchanged. The loop collects once and stops at the
 * first terminal event, so upstream cleanup must not depend on emit returning.
 */
fun interface StreamFn {
    fun stream(
        model: Model,
        context: TranscriptContext,
        options: SimpleStreamOptions
    ): Flow<AssistantMessageEvent>
}
