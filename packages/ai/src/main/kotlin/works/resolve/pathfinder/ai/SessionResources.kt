package works.resolve.pathfinder.ai

import kotlinx.coroutines.CancellationException
import works.resolve.pathfinder.ai.api.clearStrictToolLimits

internal interface SessionResourceCleanup {
    suspend fun cleanupSessionResources(sessionId: String)
}

/**
 * Release only this session's resources after its last request has settled.
 * Strict-tool limits are process-wide; continuation state belongs to the injected APIs.
 */
suspend fun cleanupSessionResources(sessionId: String, models: Models? = null) {
    clearStrictToolLimits(sessionId)
    var failure: Exception? = null
    for (api in models?.sessionResourceCleanups.orEmpty()) {
        try {
            api.cleanupSessionResources(sessionId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (failure == null) failure = Exception("Failed to cleanup session resources")
            failure.addSuppressed(e)
        }
    }
    if (failure != null) throw failure
}
