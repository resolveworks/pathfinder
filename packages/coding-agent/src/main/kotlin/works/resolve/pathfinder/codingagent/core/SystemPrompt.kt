package works.resolve.pathfinder.codingagent.core

import works.resolve.pathfinder.agent.AgentTool
import works.resolve.pathfinder.ai.Model
import works.resolve.pathfinder.ai.SystemMessage
import works.resolve.pathfinder.ai.utils.getSystemMessageText

/** Ordered sections for [SystemMessage.sections]; only `preamble` is untagged. */
typealias SystemPromptSections = Map<String, String>

data class PromptConfig(val customPrompt: String? = null, val appendSystemPrompt: String = "")

const val DEFAULT_PREAMBLE =
    "You are an expert research assistant operating inside pathfinder, a research agent harness. " +
        "You help users by searching the web, fetching pages, and synthesizing information. " +
        "Format your responses for a narrow mobile screen."

private fun buildRules(activeTools: List<AgentTool>): String {
    val rules = mutableListOf<String>()
    val seen = HashSet<String>()
    fun addRule(rule: String) {
        val normalized = rule.trim()
        if (normalized.isEmpty() || !seen.add(normalized)) return
        rules.add(normalized)
    }

    for (tool in activeTools) {
        for (guideline in tool.promptGuidelines) {
            addRule(guideline)
        }
    }
    addRule("Be concise in your responses")
    addRule("Show file paths clearly when working with files")
    return rules.joinToString("\n") { "- $it" }
}

private fun wrapSection(name: String, content: String): String = "<$name>\n$content\n</$name>"

private fun renderModel(model: Model): String = with(model) {
    val details = if (name == id) "provider: $provider" else "id: $id, provider: $provider"
    "You are powered by the model $name ($details)."
}

/** Pathfinder's persona replaces only `preamble`, not the generated sections. */
fun buildSystemPromptSections(
    activeTools: List<AgentTool>,
    config: PromptConfig = PromptConfig(),
    model: Model? = null
): SystemPromptSections {
    val visibleTools = activeTools.mapNotNull { tool ->
        tool.promptSnippet?.takeIf { it.isNotEmpty() }?.let { tool.definition.name to it }
    }
    val toolsList =
        if (visibleTools.isNotEmpty()) {
            visibleTools.joinToString("\n") { (name, snippet) -> "- $name: $snippet" }
        } else {
            "(none)"
        }

    return buildMap {
        put("preamble", config.customPrompt?.takeIf { it.isNotEmpty() } ?: DEFAULT_PREAMBLE)
        put("tools", wrapSection("tools", toolsList))
        put("rules", wrapSection("rules", buildRules(activeTools)))
        if (config.appendSystemPrompt.isNotEmpty()) {
            put("addendum", wrapSection("addendum", config.appendSystemPrompt))
        }
        if (model != null) put("model", wrapSection("model", renderModel(model)))
    }
}

fun buildSystemPrompt(
    activeTools: List<AgentTool>,
    config: PromptConfig = PromptConfig(),
    model: Model? = null
): String = getSystemMessageText(
    SystemMessage(
        content = emptyList(),
        sections = buildSystemPromptSections(activeTools, config, model)
    )
)

/** Null values in the patch remove a section; a null patch means no change. */
fun diffSystemPromptSections(
    previous: Map<String, String?>,
    current: SystemPromptSections
): Map<String, String?>? {
    val patch = LinkedHashMap<String, String?>()
    for ((name, text) in current) {
        if (previous[name] != text) patch[name] = text
    }
    for (name in previous.keys) {
        if (!current.containsKey(name)) patch[name] = null
    }
    return if (patch.isEmpty()) null else patch
}
