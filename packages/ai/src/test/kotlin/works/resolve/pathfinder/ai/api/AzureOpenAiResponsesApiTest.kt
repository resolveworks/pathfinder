package works.resolve.pathfinder.ai.api

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assume.assumeTrue
import works.resolve.pathfinder.ai.AssistantMessageEvent
import works.resolve.pathfinder.ai.Context
import works.resolve.pathfinder.ai.Model
import works.resolve.pathfinder.ai.ModelCost
import works.resolve.pathfinder.ai.ModelThinkingLevel
import works.resolve.pathfinder.ai.OpenAiResponsesCompat
import works.resolve.pathfinder.ai.PromptCacheKeyMode
import works.resolve.pathfinder.ai.ProviderAuthException
import works.resolve.pathfinder.ai.Tool
import works.resolve.pathfinder.ai.UserMessage
import works.resolve.pathfinder.ai.providers.ProviderCatalog
import works.resolve.pathfinder.ai.testing.FakeClock
import works.resolve.pathfinder.ai.testing.FakeTransport
import works.resolve.pathfinder.ai.testing.sse
import works.resolve.pathfinder.ai.utils.ProviderRetry
import works.resolve.pathfinder.ai.utils.normalizeContext

class AzureOpenAiResponsesApiTest {

    private val model = Model(
        id = "gpt-4o-mini",
        name = "GPT-4o mini",
        api = "azure-openai-responses",
        provider = "azure",
        baseUrl = "https://my-resource.openai.azure.com/openai/v1",
        cost = ModelCost(input = 0.15, output = 0.6, cacheRead = 0.075, cacheWrite = 0.0),
        contextWindow = 128_000,
        maxTokens = 16_384,
        responsesCompat = OpenAiResponsesCompat()
    )

    private val context = normalizeContext(Context(messages = listOf(UserMessage.ofText("hi"))))

    private fun api(transport: FakeTransport) = AzureOpenAiResponsesApi(
        transport,
        ProviderRetry(sleep = {}, clock = FakeClock(0L), random = { 0.0 }),
        clock = FakeClock(1_770_000_000_000L)
    )

    private fun completed() = listOf(
        """{"type":"response.completed","response":{"id":"r1","status":"completed",
            "usage":{"input_tokens":10,"output_tokens":5,"total_tokens":15}}}""",
        "[DONE]"
    )

    private fun bodyOf(transport: FakeTransport) = responsesJson.parseToJsonElement(
        transport.requests.single().body.decodeToString()
    ).jsonObject

    @Test
    fun `normalizes bare azure hosts to openai v1 and appends responses path`() = runTest {
        assertEquals(
            "https://my-resource.openai.azure.com/openai/v1",
            normalizeAzureBaseUrl("https://my-resource.openai.azure.com/")
        )
        assertEquals(
            "https://my-resource.openai.azure.com/openai/v1",
            normalizeAzureBaseUrl("https://my-resource.openai.azure.com/openai")
        )
        assertEquals(
            "https://my-resource.services.ai.azure.com/openai/v1",
            normalizeAzureBaseUrl("https://my-resource.services.ai.azure.com/openai/v1/responses")
        )
        assertEquals(
            "https://proxy.example.com/azure",
            normalizeAzureBaseUrl("https://proxy.example.com/azure/")
        )
    }

    @Test
    fun `invalid base url fails fast`() {
        val error = kotlin.test.assertFailsWith<IllegalArgumentException> {
            normalizeAzureBaseUrl("not-a-url")
        }
        assertTrue(error.message!!.contains("Invalid Azure OpenAI base URL: not-a-url"))
    }

    @Test
    fun `requests hit responses with api-version and the api-key header`() = runTest {
        val transport = FakeTransport()
        transport.enqueueResponse(sse(*completed().toTypedArray()))
        api(
            transport
        ).stream(model, context, AzureOpenAiResponsesOptions(apiKey = "az-key")).toList()
        val request = transport.requests.single()
        assertEquals(
            "https://my-resource.openai.azure.com/openai/v1/responses?api-version=v1",
            request.url
        )
        assertEquals("az-key", request.headers["api-key"])
        assertNull(request.bearerToken)
        assertTrue(request.headers.keys.none { it.equals("authorization", ignoreCase = true) })
    }

    @Test
    fun `resource name and env base url and api version resolve in priority order`() = runTest {
        assertEquals(
            AzureConfig("https://res.openai.azure.com/openai/v1", "v1"),
            resolveAzureConfig(model, AzureOpenAiResponsesOptions(azureResourceName = "res"))
        )
        assertEquals(
            AzureConfig("https://env.openai.azure.com/openai/v1", "2025-04-01"),
            resolveAzureConfig(
                model,
                AzureOpenAiResponsesOptions(
                    env = mapOf(
                        "AZURE_OPENAI_BASE_URL" to "https://env.openai.azure.com/openai/v1",
                        "AZURE_OPENAI_API_VERSION" to "2025-04-01"
                    )
                )
            )
        )
        assertEquals(
            AzureConfig("https://opt.openai.azure.com/openai/v1", "v2"),
            resolveAzureConfig(
                model,
                AzureOpenAiResponsesOptions(
                    azureBaseUrl = "https://opt.openai.azure.com/openai/v1",
                    azureApiVersion = "v2",
                    env = mapOf("AZURE_OPENAI_BASE_URL" to "https://env.openai.azure.com")
                )
            )
        )
    }

    @Test
    fun `missing base url is an error`() {
        val bare = model.copy(baseUrl = "")
        val error = kotlin.test.assertFailsWith<IllegalStateException> {
            resolveAzureConfig(bare, AzureOpenAiResponsesOptions())
        }
        assertTrue(error.message!!.contains("Azure OpenAI base URL is required"))
    }

    @Test
    fun `deployment names map from env and options`() {
        assertEquals(
            "dep-1",
            resolveDeploymentName(
                model,
                AzureOpenAiResponsesOptions(
                    env = mapOf("AZURE_OPENAI_DEPLOYMENT_NAME_MAP" to "gpt-4o-mini=dep-1")
                )
            )
        )
        assertEquals(
            "dep-2",
            resolveDeploymentName(
                model,
                AzureOpenAiResponsesOptions(azureDeploymentName = "dep-2")
            )
        )
        assertEquals("gpt-4o-mini", resolveDeploymentName(model, AzureOpenAiResponsesOptions()))
        assertEquals(
            mapOf("a" to "b", "c" to "d"),
            parseDeploymentNameMap("a=b, c=d ,")
        )
    }

    @Test
    fun `payload uses the deployment name as model`() = runTest {
        val transport = FakeTransport()
        transport.enqueueResponse(sse(*completed().toTypedArray()))
        api(transport).stream(
            model,
            context,
            AzureOpenAiResponsesOptions(
                apiKey = "k",
                azureDeploymentName = "my-deployment",
                sessionId = "session-1"
            )
        ).toList()
        val body = bodyOf(transport)
        assertEquals("my-deployment", body["model"]!!.jsonPrimitive.content)
        assertEquals("session-1", body["prompt_cache_key"]!!.jsonPrimitive.content)
        assertEquals(false, body["store"]!!.jsonPrimitive.content.toBoolean())
    }

    @Test
    fun `missing api key is an error event`() = runTest {
        val transport = FakeTransport()
        val events = api(transport).stream(model, context, AzureOpenAiResponsesOptions()).toList()
        val error = assertIs<AssistantMessageEvent.Error>(events.single())
        assertEquals("No API key for provider: azure", error.error.errorMessage)
    }

    @Test
    fun `streamSimple throws synchronously for missing auth`() = runTest {
        val transport = FakeTransport()
        val error = assertFailsWith<ProviderAuthException> {
            api(transport).streamSimple(
                model,
                context,
                works.resolve.pathfinder.ai.SimpleStreamOptions()
            )
        }
        assertEquals("No API key for provider: azure", error.message)
        assertTrue(transport.requests.isEmpty())
    }

    @Test
    fun `http errors carry the azure prefix`() = runTest {
        val transport = FakeTransport()
        transport.enqueueError(401, """{"error":{"message":"bad key"}}""")
        val events = api(
            transport
        ).stream(model, context, AzureOpenAiResponsesOptions(apiKey = "k")).toList()
        val error = assertIs<AssistantMessageEvent.Error>(events.last())
        assertEquals(
            """Azure OpenAI API error (401): {"error":{"message":"bad key"}}""",
            error.error.errorMessage
        )
    }

    @Test
    fun `blank error bodies surface the transport message`() = runTest {
        val transport = FakeTransport()
        transport.enqueueError(429, "  ")
        val events = api(
            transport
        ).stream(model, context, AzureOpenAiResponsesOptions(apiKey = "k")).toList()
        val error = assertIs<AssistantMessageEvent.Error>(events.last())
        assertEquals(
            "Azure OpenAI API error (429): 429 status code (no body)",
            error.error.errorMessage
        )
    }

    @Test
    fun `model headers override the default user agent`() = runTest {
        val transport = FakeTransport()
        transport.enqueueResponse(sse(*completed().toTypedArray()))
        api(transport).stream(
            model.copy(headers = mapOf("User-Agent" to "provider-agent")),
            context,
            AzureOpenAiResponsesOptions(apiKey = "k")
        ).toList()
        assertEquals("provider-agent", transport.requests.single().headers["User-Agent"])
    }

    @Test
    fun `custom gateway base urls keep their query string`() {
        // Only the Azure-host path-rewrite branch strips the query; other
        // hosts — and Azure hosts outside that branch — keep it, as in pi.
        assertEquals(
            "https://my-proxy.example.com/v1?custom=true",
            normalizeAzureBaseUrl("https://my-proxy.example.com/v1?custom=true")
        )
        assertEquals(
            "https://my-resource.openai.azure.com/openai/v1",
            normalizeAzureBaseUrl(
                "https://my-resource.openai.azure.com/openai?api-version=2024-12-01"
            )
        )
        assertEquals(
            "https://my-resource.openai.azure.com/custom?api-version=2024-12-01",
            normalizeAzureBaseUrl(
                "https://my-resource.openai.azure.com/custom?api-version=2024-12-01"
            )
        )
    }

    @Test
    fun `custom gateway requests keep the base url query string`() = runTest {
        val transport = FakeTransport()
        transport.enqueueResponse(sse(*completed().toTypedArray()))
        api(transport).stream(
            model,
            context,
            AzureOpenAiResponsesOptions(
                apiKey = "k",
                azureBaseUrl = "https://my-proxy.example.com/v1?custom=true"
            )
        ).toList()
        assertEquals(
            "https://my-proxy.example.com/v1/responses?custom=true&api-version=v1",
            transport.requests.single().url
        )
    }

    @Test
    fun `tools and tool choice land in the payload`() = runTest {
        val transport = FakeTransport()
        transport.enqueueResponse(sse(*completed().toTypedArray()))
        val tool = Tool("get_weather", "Get weather", buildJsonObject { put("type", "object") })
        api(transport).stream(
            model,
            normalizeContext(
                Context(messages = listOf(UserMessage.ofText("hi")), tools = listOf(tool))
            ),
            AzureOpenAiResponsesOptions(apiKey = "k", toolChoice = "required")
        ).toList()
        val body = bodyOf(transport)
        assertEquals(
            "get_weather",
            body["tools"]!!.jsonArray.single().jsonObject["name"]!!.jsonPrimitive.content
        )
        assertEquals("required", body["tool_choice"]!!.jsonPrimitive.content)
    }

    @Test
    fun `cancellation mid-stream rethrows and never emits an error event`() = runTest {
        val transport = FakeTransport()
        transport.enqueueHangingResponse(
            """{"type":"response.output_item.added","output_index":0,
                "item":{"type":"message","id":"msg_1","role":"assistant","status":"in_progress"}}""",
            """{"type":"response.output_text.delta","output_index":0,"delta":"partial"}"""
        )
        val collected = mutableListOf<AssistantMessageEvent>()
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            api(transport)
                .stream(model, context, AzureOpenAiResponsesOptions(apiKey = "k"))
                .toList(collected)
        }
        assertTrue(collected.any { it is AssistantMessageEvent.Start })
        job.cancelAndJoin()
        assertTrue(collected.none { it is AssistantMessageEvent.Error })
        assertTrue(transport.cancelled.value)
    }

    @Test
    fun `done marker stops collection even when the response body stays open`() = runTest {
        val transport = FakeTransport()
        transport.enqueueHangingResponse(*completed().toTypedArray())
        val events = withTimeoutOrNull(1_000) {
            api(
                transport
            ).stream(model, context, AzureOpenAiResponsesOptions(apiKey = "k")).toList()
        }
        val done = assertIs<AssistantMessageEvent.Done>(events?.last())
        assertEquals("r1", done.message.responseId)
        assertEquals(10, done.message.usage.input)
        assertTrue(transport.cancelled.value)
    }

    @Test
    fun `unnamed error envelope fails with the provider message`() = runTest {
        val transport = FakeTransport()
        transport.enqueueResponse(
            sse(
                """{"error":{"message":"upstream overloaded","code":"server_error"}}""",
                *completed().toTypedArray()
            )
        )
        val events = api(transport)
            .stream(model, context, AzureOpenAiResponsesOptions(apiKey = "k")).toList()
        assertIs<AssistantMessageEvent.Start>(events.first())
        val error = assertIs<AssistantMessageEvent.Error>(events.last())
        assertEquals("upstream overloaded", error.error.errorMessage)
    }

    @Test
    fun `normalizes the remaining azure host and path shapes`() {
        // pi b8b873b98 azure-openai-base-url: Cognitive Services roots,
        // Microsoft Foundry roots, and already-normalized /openai/v1 paths.
        assertEquals(
            "https://res.cognitiveservices.azure.com/openai/v1",
            normalizeAzureBaseUrl("https://res.cognitiveservices.azure.com")
        )
        assertEquals(
            "https://res.ai.azure.com/openai/v1",
            normalizeAzureBaseUrl("https://res.ai.azure.com")
        )
        assertEquals(
            "https://res.cognitiveservices.azure.com/openai/v1",
            normalizeAzureBaseUrl("https://res.cognitiveservices.azure.com/openai/v1")
        )
    }

    @Test
    fun `session id clamps the prompt cache key and keeps the default user agent`() = runTest {
        // pi b8b873b98 azure-openai-base-url: "clamps prompt_cache_key to
        // OpenAI's 64-character limit" + "uses pi's User-Agent by default".
        val transport = FakeTransport()
        transport.enqueueResponse(sse(*completed().toTypedArray()))
        api(transport).stream(
            model,
            context,
            AzureOpenAiResponsesOptions(apiKey = "k", sessionId = "x".repeat(67))
        ).toList()
        assertEquals("x".repeat(64), bodyOf(transport)["prompt_cache_key"]!!.jsonPrimitive.content)
        assertEquals(
            works.resolve.pathfinder.ai.utils.formatUserAgent(),
            transport.requests.single().headers["User-Agent"]
        )
    }

    @Test
    fun `prompt cache key mode disabled omits the key`() = runTest {
        val transport = FakeTransport()
        transport.enqueueResponse(sse(*completed().toTypedArray()))
        api(transport).stream(
            model.copy(
                responsesCompat = OpenAiResponsesCompat(
                    promptCacheKeyMode = PromptCacheKeyMode.DISABLED
                )
            ),
            context,
            AzureOpenAiResponsesOptions(apiKey = "k", sessionId = "session-1")
        ).toList()
        assertNull(bodyOf(transport)["prompt_cache_key"])
    }

    @Test
    fun `tools carry strict false by default and can disable strict`() = runTest {
        // pi b8b873b98 azure-openai-base-url: "honors supportsStrictMode:
        // false" — azure defaults strict mode on (compat absent), so ordinary
        // tools carry an explicit strict:false until disabled.
        val transport = FakeTransport()
        transport.enqueueResponse(sse(*completed().toTypedArray()))
        api(transport).stream(
            model.copy(responsesCompat = null),
            normalizeContext(
                Context(
                    messages = listOf(UserMessage.ofText("hi")),
                    tools = listOf(Tool("t", "T", buildJsonObject { put("type", "object") }))
                )
            ),
            AzureOpenAiResponsesOptions(apiKey = "k")
        ).toList()
        assertEquals(
            false,
            bodyOf(
                transport
            )["tools"]!!.jsonArray.single().jsonObject["strict"]!!.jsonPrimitive.content.toBoolean()
        )

        val strictOff = FakeTransport()
        strictOff.enqueueResponse(sse(*completed().toTypedArray()))
        api(strictOff).stream(
            model.copy(responsesCompat = OpenAiResponsesCompat(supportsStrictMode = false)),
            normalizeContext(
                Context(
                    messages = listOf(UserMessage.ofText("hi")),
                    tools = listOf(Tool("t", "T", buildJsonObject { put("type", "object") }))
                )
            ),
            AzureOpenAiResponsesOptions(apiKey = "k")
        ).toList()
        assertNull(bodyOf(strictOff)["tools"]!!.jsonArray.single().jsonObject["strict"])
    }

    @Test
    fun `streamSimple forwards provider-neutral tool choice`() = runTest {
        // pi b8b873b98 azure-openai-tool-choice: "forwards provider-neutral
        // tool choice from simple options".
        val transport = FakeTransport()
        transport.enqueueResponse(sse(*completed().toTypedArray()))
        api(transport).streamSimple(
            model,
            normalizeContext(
                Context(
                    messages = listOf(UserMessage.ofText("hi")),
                    tools = listOf(
                        Tool(
                            "read",
                            "Read a file",
                            buildJsonObject {
                                put("type", "object")
                            }
                        )
                    )
                )
            ),
            works.resolve.pathfinder.ai.SimpleStreamOptions(
                apiKey = "k",
                toolChoice = works.resolve.pathfinder.ai.SimpleToolChoice.None
            )
        ).toList()
        val body = bodyOf(transport)
        assertEquals("none", body["tool_choice"]!!.jsonPrimitive.content)
        assertEquals(1, body["tools"]!!.jsonArray.size)
    }

    private var realCatalog: ProviderCatalog? = null

    /** The generated asset, mirroring ProviderCatalogTest's realAsset(). */
    private fun realAsset(): ProviderCatalog {
        val file = File("src/main/assets/models-catalog.json")
        assumeTrue("real catalog asset not found at ${file.absolutePath}", file.isFile)
        var cached = realCatalog
        if (cached == null) {
            cached = ProviderCatalog.parse(file.readText())
            realCatalog = cached
        }
        return cached
    }

    @Test
    fun `catalog azure models are strict-capable and send strict false`() = runTest {
        // The asset omits supportsStrictMode for azure models; pi's azure
        // default is true, so ordinary tools carry an explicit strict:false.
        val model = realAsset().getProvider("azure")!!.models.first()
        assertNull(model.responsesCompat?.supportsStrictMode)
        val transport = FakeTransport()
        transport.enqueueResponse(sse(*completed().toTypedArray()))
        api(transport).stream(
            model,
            normalizeContext(
                Context(
                    messages = listOf(UserMessage.ofText("hi")),
                    tools = listOf(Tool("t", "T", buildJsonObject { put("type", "object") }))
                )
            ),
            AzureOpenAiResponsesOptions(apiKey = "k", azureResourceName = "res")
        ).toList()
        assertEquals(
            false,
            bodyOf(transport)["tools"]!!.jsonArray.single().jsonObject["strict"]!!
                .jsonPrimitive.content.toBoolean()
        )
    }

    @Test
    fun `thinking-level sampling params sit between model and request params`() = runTest {
        val transport = FakeTransport()
        transport.enqueueResponse(sse(*completed().toTypedArray()))
        val sampled = model.copy(
            reasoning = true,
            samplingParams = mapOf(
                "temperature" to JsonPrimitive(1.0),
                "top_p" to JsonPrimitive(0.95)
            ),
            samplingParamsByThinkingLevel = mapOf(
                ModelThinkingLevel.LOW to mapOf(
                    "temperature" to JsonPrimitive(0.6),
                    "top_k" to JsonPrimitive(64)
                )
            )
        )
        api(transport).stream(
            sampled,
            context,
            AzureOpenAiResponsesOptions(
                apiKey = "k",
                reasoningEffort = ModelThinkingLevel.LOW,
                samplingParams = mapOf("top_p" to JsonPrimitive(0.5))
            )
        ).toList()
        val body = bodyOf(transport)
        assertEquals(0.6, body["temperature"]!!.jsonPrimitive.content.toDouble())
        assertEquals(0.5, body["top_p"]!!.jsonPrimitive.content.toDouble())
        assertEquals(64, body["top_k"]!!.jsonPrimitive.content.toInt())
    }
}
