package works.resolve.pathfinder.ai.providers

import kotlinx.coroutines.flow.Flow
import works.resolve.pathfinder.ai.AssistantMessageEvent
import works.resolve.pathfinder.ai.ChatApi
import works.resolve.pathfinder.ai.Model
import works.resolve.pathfinder.ai.SessionResourceCleanup
import works.resolve.pathfinder.ai.SimpleStreamOptions
import works.resolve.pathfinder.ai.TranscriptContext

private const val CLOUDFLARE_ACCOUNT_ID = "CLOUDFLARE_ACCOUNT_ID"
private const val CLOUDFLARE_GATEWAY_ID = "CLOUDFLARE_GATEWAY_ID"

internal fun resolveCloudflareModel(model: Model, env: Map<String, String>): Model {
    val baseUrl = model.baseUrl
        .replace(
            "{$CLOUDFLARE_ACCOUNT_ID}",
            env[CLOUDFLARE_ACCOUNT_ID] ?: "{$CLOUDFLARE_ACCOUNT_ID}"
        )
        .replace(
            "{$CLOUDFLARE_GATEWAY_ID}",
            env[CLOUDFLARE_GATEWAY_ID] ?: "{$CLOUDFLARE_GATEWAY_ID}"
        )
    return if (baseUrl == model.baseUrl) model else model.copy(baseUrl = baseUrl)
}

internal fun cloudflareStreams(streams: ChatApi): ChatApi =
    object : ChatApi, SessionResourceCleanup {
        override fun streamSimple(
            model: Model,
            context: TranscriptContext,
            options: SimpleStreamOptions
        ): Flow<AssistantMessageEvent> =
            streams.streamSimple(resolveCloudflareModel(model, options.env), context, options)

        override suspend fun cleanupSessionResources(sessionId: String) {
            (streams as? SessionResourceCleanup)?.cleanupSessionResources(sessionId)
        }
    }
