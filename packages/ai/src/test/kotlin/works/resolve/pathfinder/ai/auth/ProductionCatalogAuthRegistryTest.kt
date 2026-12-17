package works.resolve.pathfinder.ai.auth

import java.io.File
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import works.resolve.pathfinder.ai.Models
import works.resolve.pathfinder.ai.auth.CatalogProviderAuth
import works.resolve.pathfinder.ai.auth.oauth.AnthropicOAuthAuth
import works.resolve.pathfinder.ai.auth.oauth.AppForegroundGate
import works.resolve.pathfinder.ai.auth.oauth.GitHubCopilotOAuthAuth
import works.resolve.pathfinder.ai.auth.oauth.KimiCodingOAuthAuth
import works.resolve.pathfinder.ai.auth.oauth.OAuthHttpClient
import works.resolve.pathfinder.ai.auth.oauth.OAuthHttpRequest
import works.resolve.pathfinder.ai.auth.oauth.OAuthHttpResponse
import works.resolve.pathfinder.ai.auth.oauth.OpenAiChatGPTOAuth
import works.resolve.pathfinder.ai.auth.oauth.OpenAiCodexOAuthAuth
import works.resolve.pathfinder.ai.auth.oauth.OpenRouterOAuthAuth
import works.resolve.pathfinder.ai.auth.oauth.XaiOAuthAuth
import works.resolve.pathfinder.ai.providers.CatalogProvider
import works.resolve.pathfinder.ai.providers.ProviderCatalog

class ProductionCatalogAuthRegistryTest {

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
                registry.oauthAuth(provider("kimi-coding"))!!.login(interaction)
            }
            assertTrue(login.isActive)
            login.cancelAndJoin()
        }

    @Test
    fun `production registry exposes only the implemented OAuth flows`() {
        assertIs<AnthropicOAuthAuth>(
            ProductionCatalogAuthRegistry().oauthAuth(provider("anthropic"))
        )
        assertIs<OpenRouterOAuthAuth>(
            ProductionCatalogAuthRegistry().oauthAuth(provider("openrouter"))
        )
        assertIs<KimiCodingOAuthAuth>(
            ProductionCatalogAuthRegistry().oauthAuth(provider("kimi-coding"))
        )
        assertIs<XaiOAuthAuth>(ProductionCatalogAuthRegistry().oauthAuth(provider("xai")))
        assertIs<OpenAiCodexOAuthAuth>(
            ProductionCatalogAuthRegistry().oauthAuth(provider("openai-codex"))
        )
        assertIs<OpenAiChatGPTOAuth>(
            ProductionCatalogAuthRegistry().oauthAuth(provider("openai"))
        )

        val copilot = assertIs<GitHubCopilotOAuthAuth>(
            ProductionCatalogAuthRegistry().oauthAuth(
                provider("github-copilot", listOf(model("gpt-4.1"), model("claude-sonnet-5")))
            )
        )
        assertEquals(setOf("gpt-4.1", "claude-sonnet-5"), copilot.knownModelIdsForTest())
    }

    @Test
    fun `generated catalog copilot entry projects API key and OAuth login methods`() {
        val catalog = ProviderCatalog.parse(File("src/main/assets/models-catalog.json").readText())
        val copilot =
            assertIs<GitHubCopilotOAuthAuth>(
                ProductionCatalogAuthRegistry().oauthAuth(catalog.getProvider("github-copilot")!!)
            )
        assertEquals(
            catalog.getProvider("github-copilot")!!.models.map { it.id }.toSet(),
            copilot.knownModelIdsForTest()
        )

        val copilotEntry = catalog.getProvider("github-copilot")!!
        val service =
            ProviderAuthService(
                catalog,
                Models(
                    listOf(
                        works.resolve.pathfinder.ai.Provider(
                            id = copilotEntry.id,
                            name = copilotEntry.name,
                            baseUrl = copilotEntry.baseUrl,
                            auth = CatalogProviderAuth(
                                copilotEntry,
                                ProductionCatalogAuthRegistry()
                            ),
                            models = copilotEntry.models,
                            apis = emptyMap()
                        )
                    )
                )
            )
        val methods = service.authMethods("github-copilot")
        assertEquals(2, methods.size)
        assertContains(methods.map { it.type }, AuthType.API_KEY)
        val oauthMethod = methods.single { it.type == AuthType.OAUTH }
        assertEquals("GitHub Copilot", oauthMethod.label)
        assertEquals(true, oauthMethod.isSubscription)
    }

    private fun model(id: String) = works.resolve.pathfinder.ai.Model(
        id = id,
        name = id,
        api = "openai-completions",
        provider = "github-copilot",
        baseUrl = "https://example.invalid"
    )

    private fun provider(
        id: String,
        models: List<works.resolve.pathfinder.ai.Model> = emptyList()
    ) = CatalogProvider(
        id = id,
        name = id,
        baseUrl = "https://example.invalid",
        models = models
    )
}
