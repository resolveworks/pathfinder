package works.resolve.pathfinder.ai.auth

import works.resolve.pathfinder.ai.Model
import works.resolve.pathfinder.ai.Models

/** One selectable auth method for a provider; never carries secret material. */
data class AuthMethodInfo(val type: AuthType, val label: String, val isSubscription: Boolean) {
    override fun toString(): String =
        "AuthMethodInfo(type=$type, label=$label, isSubscription=$isSubscription)"
}

/** A stored credential may be unusable; a configured account may expose no models. */
class ProviderAvailability(
    val storedType: CredentialType?,
    val authType: AuthType?,
    val availableModels: List<Model>
) {
    val configured: Boolean get() = authType != null
}

/** App-facing projection of the auth methods and credentials used by [Models]. */
class ProviderAuthService(private val models: Models) {
    fun authMethods(providerId: String): List<AuthMethodInfo> {
        val auth = models.requireProvider(providerId).auth
        val methods = mutableListOf<AuthMethodInfo>()
        auth.apiKey?.let { apiKey ->
            methods += AuthMethodInfo(AuthType.API_KEY, apiKey.name, isSubscription = false)
        }
        auth.oauth?.let { oauth ->
            methods += AuthMethodInfo(
                AuthType.OAUTH,
                oauth.loginLabel ?: oauth.name,
                oauth.isSubscription
            )
        }
        return methods
    }

    suspend fun availability(providerId: String): ProviderAvailability =
        models.getProviderAvailability(models.requireProvider(providerId))

    suspend fun login(
        providerId: String,
        type: AuthType,
        interaction: AuthInteraction,
        options: LoginOptions? = null
    ) {
        models.login(providerId, type, interaction, options)
    }

    suspend fun logout(providerId: String) {
        models.requireProvider(providerId)
        models.logout(providerId)
    }

    /** Await in-flight credential writes before the app process may die. */
    suspend fun settleCredentialWrites() {
        models.settleCredentialWrites()
    }
}
