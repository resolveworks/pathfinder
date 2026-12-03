package works.resolve.pathfinder.runtime

import works.resolve.pathfinder.ai.Model
import works.resolve.pathfinder.ai.providers.ProviderCatalog
import works.resolve.pathfinder.codingagent.core.ResolveModelScopeResult
import works.resolve.pathfinder.codingagent.core.resolveModelScope

internal fun resolvePickerModelScope(
    preferences: List<String>,
    catalog: ProviderCatalog,
    availableModels: List<Model>
): ResolveModelScopeResult {
    val availableProviders = availableModels.mapTo(hashSetOf()) { it.provider }
    val availableKeys = availableModels.mapTo(hashSetOf()) { "${it.provider}/${it.id}".lowercase() }
    val active = preferences.filter { pattern ->
        val reference = pattern.trim()
        val providerId = reference.substringBefore('/', missingDelimiterValue = "").lowercase()
        val provider = catalog.getProvider(providerId) ?: return@filter true
        if (providerId !in availableProviders) return@filter false
        if (reference.lowercase() in availableKeys) return@filter true

        // Picker entries are literal. A missing selection must not warn or fuzzy-match
        // a different model. Leave explicit pi pattern syntax to the shared resolver.
        val id = reference.substringAfter('/')
        provider.models.none { it.id.equals(id, ignoreCase = true) } && id.any { it in "*?[:" }
    }
    return resolveModelScope(active, availableModels)
}
