package works.resolve.pathfinder.ai.api

private val STRICT_TOOL_LIMIT_ERROR_MESSAGES = listOf(
    "The compiled grammar is too large",
    "Too many strict tools (",
    "Schemas contains too many parameters with union types ("
)

internal fun isStrictToolLimitErrorMessage(message: String): Boolean =
    STRICT_TOOL_LIMIT_ERROR_MESSAGES.any { message.contains(it) }

// Keep downgraded tool definitions stable across turns for prompt-cache reuse.
// The cap also bounds state for callers that don't clean up their sessions.
private const val MAX_SESSIONS_OVER_STRICT_TOOL_LIMITS = 10_000
private val sessionsOverStrictToolLimits = LinkedHashSet<String>()

internal fun hasExceededStrictToolLimits(sessionId: String?): Boolean =
    sessionId != null && synchronized(sessionsOverStrictToolLimits) {
        sessionId in sessionsOverStrictToolLimits
    }

internal fun markStrictToolLimitsExceeded(sessionId: String?) {
    if (sessionId == null) return
    synchronized(sessionsOverStrictToolLimits) {
        sessionsOverStrictToolLimits.add(sessionId)
        if (sessionsOverStrictToolLimits.size > MAX_SESSIONS_OVER_STRICT_TOOL_LIMITS) {
            sessionsOverStrictToolLimits.remove(sessionsOverStrictToolLimits.first())
        }
    }
}

internal fun clearStrictToolLimits(sessionId: String) {
    synchronized(sessionsOverStrictToolLimits) { sessionsOverStrictToolLimits.remove(sessionId) }
}
