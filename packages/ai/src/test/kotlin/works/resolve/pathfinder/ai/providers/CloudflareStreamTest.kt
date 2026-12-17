package works.resolve.pathfinder.ai.providers

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import works.resolve.pathfinder.ai.AssistantMessageEvent
import works.resolve.pathfinder.ai.Context
import works.resolve.pathfinder.ai.Models
import works.resolve.pathfinder.ai.SimpleStreamOptions
import works.resolve.pathfinder.ai.ThinkingLevel
import works.resolve.pathfinder.ai.UserMessage
import works.resolve.pathfinder.ai.auth.ApiKeyCredential
import works.resolve.pathfinder.ai.auth.CatalogProviderAuth
import works.resolve.pathfinder.ai.auth.InMemoryCredentialStore
import works.resolve.pathfinder.ai.cleanupSessionResources
import works.resolve.pathfinder.ai.testing.FakeTransport
import works.resolve.pathfinder.ai.testing.TestCatalogs
import works.resolve.pathfinder.ai.testing.fixedApiKeyAuth
import works.resolve.pathfinder.ai.testing.sse
import works.resolve.pathfinder.ai.transport.TransportRequest

class CloudflareStreamTest {
    private companion object {
        val catalog = ProviderCatalog.parse(File("src/main/assets/models-catalog.json").readText())
        val gateway = catalog.getProvider("cloudflare-ai-gateway")!!
        val workers = catalog.getProvider("cloudflare-workers-ai")!!
        const val GATEWAY_URL = "https://gateway.ai.cloudflare.com/v1/account-id/gateway-id"
    }

    private val context = Context(
        systemPrompt = "You are helpful.",
        messages = listOf(UserMessage.ofText("hi"))
    )

    private fun FakeTransport.enqueueReply(api: String) {
        when (api) {
            "anthropic-messages" -> enqueueNamedResponse(
                "message_start" to
                    """{"type":"message_start","message":{"id":"msg_1","usage":{}}}""",
                "message_delta" to
                    """{"type":"message_delta","delta":{"stop_reason":"end_turn"}}""",
                "message_stop" to """{"type":"message_stop"}"""
            )

            "openai-responses" -> enqueueResponse(
                sse("""{"type":"response.completed","response":{"status":"completed"}}""")
            )

            "openai-completions" -> enqueueResponse(
                sse("""{"choices":[{"delta":{},"finish_reason":"stop"}]}""", "[DONE]")
            )
        }
    }

    private suspend fun request(
        api: String,
        provider: CatalogProvider = gateway,
        options: SimpleStreamOptions = SimpleStreamOptions()
    ): TransportRequest {
        val transport = FakeTransport()
        transport.enqueueReply(api)
        val credentials = InMemoryCredentialStore()
        credentials.modify(provider.id) {
            ApiKeyCredential(
                key = "cf-token",
                env = buildMap {
                    put("CLOUDFLARE_ACCOUNT_ID", "account-id")
                    if (provider == gateway) put("CLOUDFLARE_GATEWAY_ID", "gateway-id")
                }
            )
        }
        val models = Models(
            listOf(provider.toRuntimeProvider(transport, CatalogProviderAuth(provider))),
            credentials = credentials
        )
        val model = provider.models.first { it.api == api }
        assertIs<AssistantMessageEvent.Done>(models.stream(model, context, options).last())
        return transport.requests.single()
    }

    private fun assertGatewayRequest(request: TransportRequest, path: String) {
        assertEquals("$GATEWAY_URL/$path", request.url)
        assertEquals("Bearer cf-token", request.headers["cf-aig-authorization"])
        assertNull(request.bearerToken)
        assertTrue(
            request.headers.keys.none {
                it.equals("authorization", ignoreCase = true) ||
                    it.equals("x-api-key", ignoreCase = true)
            }
        )
    }

    @Test
    fun `gateway resolves the Anthropic endpoint and uses only gateway auth`() = runTest {
        assertGatewayRequest(request("anthropic-messages"), "anthropic/v1/messages?beta=true")
    }

    @Test
    fun `gateway resolves the Responses endpoint and uses only gateway auth`() = runTest {
        assertGatewayRequest(request("openai-responses"), "openai/responses")
    }

    @Test
    fun `gateway preserves explicit upstream authorization alongside gateway auth`() = runTest {
        val request = request(
            "openai-responses",
            options = SimpleStreamOptions(
                headers = mapOf("Authorization" to "Bearer upstream-token")
            )
        )
        assertEquals("Bearer upstream-token", request.headers["Authorization"])
        assertEquals("Bearer cf-token", request.headers["cf-aig-authorization"])
    }

    @Test
    fun `gateway compat uses conservative OpenAI fields and Workers AI session affinity`() =
        runTest {
            val request = request(
                "openai-completions",
                options = SimpleStreamOptions(
                    maxTokens = 1234,
                    reasoning = ThinkingLevel.HIGH,
                    sessionId = "session-1"
                )
            )
            assertGatewayRequest(request, "compat/chat/completions")
            assertEquals("session-1", request.headers["session_id"])
            assertEquals("session-1", request.headers["x-client-request-id"])
            assertEquals("session-1", request.headers["x-session-affinity"])
            val body = Json.parseToJsonElement(request.body.decodeToString()).jsonObject
            assertEquals(
                "system",
                body["messages"]!!.jsonArray[0].jsonObject["role"]!!.jsonPrimitive.content
            )
            assertEquals(1234L, body["max_tokens"]!!.jsonPrimitive.longOrNull)
            assertNull(body["max_completion_tokens"])
            assertNull(body["reasoning_effort"])
            assertNull(body["store"])
        }

    @Test
    fun `gateway resolves explicit credentials before payload hooks without forwarding the key`() =
        runTest {
            var endpoint: String? = null
            val request = request(
                "openai-completions",
                options = SimpleStreamOptions(
                    apiKey = "explicit-key",
                    env = mapOf(
                        "CLOUDFLARE_ACCOUNT_ID" to "account",
                        "CLOUDFLARE_GATEWAY_ID" to "gateway"
                    ),
                    onPayload = { _, model ->
                        endpoint = model.baseUrl
                        null
                    }
                )
            )
            assertEquals("https://gateway.ai.cloudflare.com/v1/account/gateway/compat", endpoint)
            assertEquals("Bearer explicit-key", request.headers["cf-aig-authorization"])
            assertNull(request.bearerToken)
        }

    @Test
    fun `gateway dispatches APIs absent from the catalog and leaves missing placeholders intact`() =
        runTest {
            val transport = FakeTransport()
            val model = gateway.models.first { it.api == "openai-responses" }
            transport.enqueueReply(model.api)
            val auth = fixedApiKeyAuth("key", mapOf("CLOUDFLARE_ACCOUNT_ID" to "account"))
            val runtime = TestCatalogs.CLOUDFLARE.toRuntimeProvider(transport, auth)
            val result = Models(listOf(runtime)).stream(model, context).last()
            assertIs<AssistantMessageEvent.Done>(result)
            assertEquals(
                "https://gateway.ai.cloudflare.com/v1/account/{CLOUDFLARE_GATEWAY_ID}/openai/responses",
                transport.requests.single().url
            )
        }

    @Test
    fun `session cleanup reaches the wrapped Anthropic API`() = runTest {
        val transport = FakeTransport()
        val model = gateway.models.first { it.api == "anthropic-messages" }.let {
            it.copy(anthropicCompat = it.anthropicCompat.copy(supportsMessageThreads = true))
        }
        val models = Models(listOf(gateway.toRuntimeProvider(transport, fixedApiKeyAuth("key"))))
        val options = SimpleStreamOptions(sessionId = "thread-session")
        transport.enqueueError(400, "unsupported thread")
        repeat(2) {
            transport.enqueueReply(model.api)
            assertIs<AssistantMessageEvent.Done>(models.stream(model, context, options).last())
            cleanupSessionResources("thread-session", models)
        }
        assertEquals(
            listOf("create", null, "create"),
            transport.requests.map {
                val body = Json.parseToJsonElement(it.body.decodeToString()).jsonObject
                body["thread"]?.jsonObject?.get("type")?.jsonPrimitive?.content
            }
        )
    }

    @Test
    fun `Workers AI uses the account endpoint and ordinary bearer auth`() = runTest {
        val request = request("openai-completions", workers)
        assertEquals(
            "https://api.cloudflare.com/client/v4/accounts/account-id/ai/v1/chat/completions",
            request.url
        )
        assertEquals("cf-token", request.bearerToken)
        assertNull(request.headers["cf-aig-authorization"])
    }
}
