package works.resolve.pathfinder.ai.auth

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import works.resolve.pathfinder.ai.Models
import works.resolve.pathfinder.ai.Provider
import works.resolve.pathfinder.ai.auth.oauth.AppForegroundGate
import works.resolve.pathfinder.ai.auth.oauth.GitHubCopilotOAuthAuth
import works.resolve.pathfinder.ai.auth.oauth.OAuthHttpClient
import works.resolve.pathfinder.ai.auth.oauth.OAuthHttpRequest
import works.resolve.pathfinder.ai.auth.oauth.OAuthHttpResponse
import works.resolve.pathfinder.ai.providers.ProviderCatalog

class ProductionCatalogAuthRegistryTest {

    private val catalog = ProviderCatalog.parse(
        File("src/main/assets/models-catalog.json").readText()
    )

    @Test
    fun `interactive login still waits for foreground before contacting the provider`() =
        runBlocking {
            val gate = AppForegroundGate().apply { onAppBackgrounded() }
            val registry = ProductionCatalogAuthRegistry(gate) {
                object : OAuthHttpClient {
                    override suspend fun execute(request: OAuthHttpRequest): OAuthHttpResponse =
                        error("login reached network while backgrounded")
                }
            }
            val interaction = object : AuthInteraction {
                override suspend fun prompt(prompt: AuthPrompt): String = error("unexpected prompt")
                override suspend fun notify(event: AuthEvent) = error("unexpected event")
            }
            val login = launch(start = CoroutineStart.UNDISPATCHED) {
                registry.oauthAuth(catalog.getProvider("kimi-coding")!!)!!.login(interaction)
            }
            assertTrue(login.isActive)
            login.cancelAndJoin()
        }

    @Test
    fun `shipped providers offer the registered login methods`() {
        val registry = ProductionCatalogAuthRegistry()
        val service = ProviderAuthService(
            Models(
                catalog.providers.map { entry ->
                    Provider(
                        id = entry.id,
                        name = entry.name,
                        baseUrl = entry.baseUrl,
                        auth = CatalogProviderAuth(entry, registry),
                        models = entry.models,
                        apis = emptyMap()
                    )
                }
            )
        )
        val expectedOAuth = mapOf(
            "anthropic" to AuthMethodInfo(AuthType.OAUTH, "Anthropic (Claude Pro/Max)", true),
            "github-copilot" to AuthMethodInfo(AuthType.OAUTH, "GitHub Copilot", true),
            "kimi-coding" to AuthMethodInfo(AuthType.OAUTH, "Sign in with Kimi Code", true),
            "openai" to AuthMethodInfo(AuthType.OAUTH, "Sign in with ChatGPT", true),
            "openai-codex" to AuthMethodInfo(AuthType.OAUTH, "OpenAI (ChatGPT Plus/Pro)", true),
            "openrouter" to AuthMethodInfo(AuthType.OAUTH, "Sign in with OpenRouter", false),
            "xai" to AuthMethodInfo(AuthType.OAUTH, "Sign in with SuperGrok or X Premium", true)
        )
        val methodsByProvider = catalog.providers.associate { it.id to service.authMethods(it.id) }
        assertEquals(
            expectedOAuth.keys,
            methodsByProvider.filterValues { methods ->
                methods.any { it.type == AuthType.OAUTH }
            }.keys
        )
        for (entry in catalog.providers) {
            val apiKey = if (entry.id == "openai-codex") {
                null
            } else {
                AuthMethodInfo(AuthType.API_KEY, checkNotNull(entry.auth.label), false)
            }
            assertEquals(
                listOfNotNull(apiKey, expectedOAuth[entry.id]),
                methodsByProvider.getValue(entry.id),
                entry.id
            )
        }
    }

    @Test
    fun `Copilot OAuth receives all shipped model ids for policy enablement`() {
        val entry = catalog.getProvider("github-copilot")!!
        val copilot = assertIs<GitHubCopilotOAuthAuth>(
            ProductionCatalogAuthRegistry().oauthAuth(entry)
        )
        assertEquals(entry.models.map { it.id }.toSet(), copilot.knownModelIdsForTest())
    }
}
