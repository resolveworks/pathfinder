package works.resolve.pathfinder.ui.chat

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import works.resolve.pathfinder.ai.auth.AuthEvent
import works.resolve.pathfinder.ai.auth.AuthInteraction
import works.resolve.pathfinder.ai.auth.AuthPrompt

/** One interactive sign-in, scoped to its Navigation 3 entry. */
internal class ProviderLoginViewModel(
    key: ProviderLoginNavKey,
    credentials: ProviderCredentialsController
) : ViewModel(),
    AuthInteraction {
    private var pendingReply: CompletableDeferred<String>? = null
    private val _uiState = MutableStateFlow<ProviderAuthFlow?>(null)
    val uiState = _uiState.asStateFlow()

    init {
        if (key.method != null) {
            _uiState.value = ProviderAuthFlow()
            viewModelScope.launch {
                try {
                    credentials.login(key.providerId, key.method, this@ProviderLoginViewModel)
                } finally {
                    _uiState.value = null
                }
            }
        }
    }

    override suspend fun prompt(prompt: AuthPrompt): String {
        val reply = CompletableDeferred<String>()
        pendingReply = reply
        _uiState.value = _uiState.value!!.copy(pendingPrompt = prompt)
        try {
            return reply.await()
        } finally {
            pendingReply = null
            _uiState.value = _uiState.value!!.copy(pendingPrompt = null)
        }
    }

    override suspend fun notify(event: AuthEvent) {
        val current = _uiState.value!!
        _uiState.value = current.copy(events = current.events + event)
    }

    /** Answers go straight to the suspended provider, never into UI or saved state. */
    fun submitPrompt(answer: String) {
        pendingReply?.complete(answer)
    }
}
