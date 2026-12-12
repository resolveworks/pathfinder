package works.resolve.pathfinder.ai.api

import works.resolve.pathfinder.ai.ThinkingLevel

internal const val MIN_ANSWER_TOKENS = 1024

internal val DEFAULT_THINKING_BUDGETS = mapOf(
    ThinkingLevel.MINIMAL to 1024,
    ThinkingLevel.LOW to 2048,
    ThinkingLevel.MEDIUM to 8192,
    ThinkingLevel.HIGH to 16384
)

/** Xhigh/max have no budget entries, so they clamp to high before lookup. */
internal fun clampReasoning(level: ThinkingLevel): ThinkingLevel = when (level) {
    ThinkingLevel.XHIGH, ThinkingLevel.MAX -> ThinkingLevel.HIGH
    else -> level
}

internal fun thinkingBudgetForLevel(
    level: ThinkingLevel,
    customBudgets: Map<ThinkingLevel, Int> = emptyMap()
): Int {
    val clamped = clampReasoning(level)
    return customBudgets[clamped] ?: DEFAULT_THINKING_BUDGETS.getValue(clamped)
}

internal fun clampThinkingBudgetToAnswerRoom(thinkingBudget: Int, ceiling: Int): Int =
    minOf(thinkingBudget, ceiling.coerceAtLeast(MIN_ANSWER_TOKENS) - MIN_ANSWER_TOKENS)

internal fun adjustMaxTokensForThinking(
    baseMaxTokens: Int?,
    modelMaxTokens: Int,
    reasoningLevel: ThinkingLevel,
    customBudgets: Map<ThinkingLevel, Int> = emptyMap()
): Pair<Int, Int> {
    var thinkingBudget = thinkingBudgetForLevel(reasoningLevel, customBudgets)
    val maxTokens = if (baseMaxTokens == null) {
        modelMaxTokens
    } else {
        minOf(baseMaxTokens + thinkingBudget, modelMaxTokens)
    }
    if (maxTokens <= thinkingBudget) {
        thinkingBudget = clampThinkingBudgetToAnswerRoom(thinkingBudget, maxTokens)
    }
    return maxTokens to thinkingBudget
}
