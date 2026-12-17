package works.resolve.pathfinder.ai.auth

import works.resolve.pathfinder.ai.auth.oauth.AnthropicOAuthAuth
import works.resolve.pathfinder.ai.auth.oauth.ForegroundGatedOAuthHttpClient
import works.resolve.pathfinder.ai.auth.oauth.GitHubCopilotOAuthAuth
import works.resolve.pathfinder.ai.auth.oauth.KimiCodingOAuthAuth
import works.resolve.pathfinder.ai.auth.oauth.OAuthForegroundGate
import works.resolve.pathfinder.ai.auth.oauth.OAuthHttpClient
import works.resolve.pathfinder.ai.auth.oauth.OkHttpOAuthHttpClient
import works.resolve.pathfinder.ai.auth.oauth.OpenAiChatGPTOAuth
import works.resolve.pathfinder.ai.auth.oauth.OpenAiCodexOAuthAuth
import works.resolve.pathfinder.ai.auth.oauth.OpenRouterOAuthAuth
import works.resolve.pathfinder.ai.auth.oauth.XaiOAuthAuth

/** Only interactive sign-in waits for the Activity. Refresh has its own deadline under the credential lock. */
class ProductionCatalogAuthRegistry(
    private val gate: OAuthForegroundGate = OAuthForegroundGate.NONE,
    private val client: () -> OAuthHttpClient = ::OkHttpOAuthHttpClient
) : CatalogAuthRegistry {
    private fun flow(create: (OAuthHttpClient) -> OAuthAuth): OAuthAuth {
        val http = client()
        val auth = create(http)
        if (gate === OAuthForegroundGate.NONE) return auth
        return object : OAuthAuth by auth {
            private val interactive by lazy { create(ForegroundGatedOAuthHttpClient(http, gate)) }

            override suspend fun login(interaction: AuthInteraction, options: LoginOptions?) =
                interactive.login(interaction, options)
        }
    }

    private val delegate = MapCatalogAuthRegistry(
        mapOf(
            "anthropic" to flow { AnthropicOAuthAuth(it, gate = gate) },
            "openrouter" to flow { OpenRouterOAuthAuth(it, gate = gate) },
            "kimi-coding" to flow { KimiCodingOAuthAuth(it) },
            "xai" to flow { XaiOAuthAuth(it) },
            "openai-codex" to flow { OpenAiCodexOAuthAuth(it, gate = gate) },
            "openai" to flow { OpenAiChatGPTOAuth(it, gate = gate) }
        )
    )

    override fun oauthAuth(
        provider: works.resolve.pathfinder.ai.providers.CatalogProvider
    ): OAuthAuth? {
        // Constructed per provider because the flow's policy-enablement
        // check needs the entry's static model ids — the same generated
        // asset pi derives its GITHUB_COPILOT_MODELS list from.
        if (provider.id == "github-copilot") {
            val modelIds = provider.models.map { it.id }.toSet()
            return flow { GitHubCopilotOAuthAuth(http = it, knownModelIds = modelIds) }
        }
        return delegate.oauthAuth(provider)
    }
}
