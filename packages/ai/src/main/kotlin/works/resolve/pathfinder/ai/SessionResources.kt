package works.resolve.pathfinder.ai

import works.resolve.pathfinder.ai.api.clearStrictToolLimits

/** Releases provider resources for a session after its last request has settled. */
fun cleanupSessionResources(sessionId: String) {
    clearStrictToolLimits(sessionId)
}
