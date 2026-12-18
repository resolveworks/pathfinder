package works.resolve.pathfinder.codingagent.core

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import works.resolve.pathfinder.ai.Model
import works.resolve.pathfinder.ai.Models
import works.resolve.pathfinder.ai.auth.AuthInteraction
import works.resolve.pathfinder.ai.auth.AuthType
import works.resolve.pathfinder.ai.auth.LoginOptions
import works.resolve.pathfinder.ai.auth.ModelsError
import works.resolve.pathfinder.ai.auth.ProviderAuthService
import works.resolve.pathfinder.ai.auth.ProviderAvailability

/** Shared by all sessions. Only availability is retained; requests resolve live credentials. */
class ModelRuntime(val models: Models) {
    private val auth = ProviderAuthService(models)
    private val operations = models.getProviders().associate { it.id to Mutex() }

    // Keep an unreadable Android credential distinct from a missing one so the user can retry or forget it.
    private val latest = mutableMapOf<String, ProviderAvailability?>()

    private class Snapshot(val providers: Map<String, ProviderAvailability?>) {
        val available = providers.values.flatMap { it?.availableModels.orEmpty() }
    }

    @Volatile
    private var snapshot = Snapshot(emptyMap())

    fun getAvailableSnapshot(): List<Model> = snapshot.available

    fun getProviderAvailability(providerId: String): ProviderAvailability? =
        snapshot.providers[providerId]

    fun hasConfiguredAuth(providerId: String): Boolean =
        snapshot.providers[providerId]?.configured == true

    fun isUsingOAuth(providerId: String): Boolean =
        snapshot.providers[providerId]?.authType == AuthType.OAUTH

    fun authMethods(providerId: String) = auth.authMethods(providerId)

    suspend fun settleCredentialWrites() = auth.settleCredentialWrites()

    suspend fun refresh(onError: (ModelsError) -> Unit = { throw it }) {
        for ((id, lock) in operations) {
            lock.withLock { readAvailability(id, onError) }
        }
        publish()
    }

    suspend fun login(
        providerId: String,
        type: AuthType,
        interaction: AuthInteraction,
        options: suspend () -> LoginOptions? = { null },
        onError: (ModelsError) -> Unit = { throw it }
    ) {
        operations.getValue(providerId).withLock {
            auth.login(providerId, type, interaction, options())
            // Android can remove the sign-in destination after commit but before the status read.
            if (type == AuthType.OAUTH) {
                withContext(NonCancellable) { synchronizeCredentialState(providerId, onError) }
            } else {
                synchronizeCredentialState(providerId, onError)
            }
        }
    }

    suspend fun logout(providerId: String, onError: (ModelsError) -> Unit = { throw it }) {
        operations.getValue(providerId).withLock {
            auth.logout(providerId)
            synchronizeCredentialState(providerId, onError)
        }
    }

    private suspend fun synchronizeCredentialState(
        providerId: String,
        onError: (ModelsError) -> Unit
    ) {
        readAvailability(providerId, onError)
        publish()
    }

    private suspend fun readAvailability(providerId: String, onError: (ModelsError) -> Unit) {
        val status = try {
            auth.availability(providerId)
        } catch (error: ModelsError) {
            onError(error)
            null
        }
        synchronized(latest) { latest[providerId] = status }
    }

    // A provider can change during a full pass. Publish its latest result in catalog order,
    // not the result from when the pass first reached it.
    private fun publish() = synchronized(latest) {
        snapshot = Snapshot(operations.keys.associateWith { latest[it] })
    }
}
