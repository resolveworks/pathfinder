package works.resolve.pathfinder.ai.api

import java.io.File
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assume.assumeTrue
import works.resolve.pathfinder.ai.AssistantMessage
import works.resolve.pathfinder.ai.AssistantMessageEvent
import works.resolve.pathfinder.ai.ConstrainedSamplingConfig
import works.resolve.pathfinder.ai.Context
import works.resolve.pathfinder.ai.GrammarFormat
import works.resolve.pathfinder.ai.Model
import works.resolve.pathfinder.ai.ModelCost
import works.resolve.pathfinder.ai.ModelThinkingLevel
import works.resolve.pathfinder.ai.OpenAiResponsesCompat
import works.resolve.pathfinder.ai.ProviderAuthException
import works.resolve.pathfinder.ai.SimpleStreamOptions
import works.resolve.pathfinder.ai.StopReason
import works.resolve.pathfinder.ai.SystemMessage
import works.resolve.pathfinder.ai.TextContent
import works.resolve.pathfinder.ai.ThinkingLevelMap
import works.resolve.pathfinder.ai.Tool
import works.resolve.pathfinder.ai.ToolCall
import works.resolve.pathfinder.ai.ToolResultMessage
import works.resolve.pathfinder.ai.Transport
import works.resolve.pathfinder.ai.UserMessage
import works.resolve.pathfinder.ai.providers.ProviderCatalog
import works.resolve.pathfinder.ai.testing.FakeClock
import works.resolve.pathfinder.ai.testing.FakeTransport
import works.resolve.pathfinder.ai.testing.NoWebSocketTransport
import works.resolve.pathfinder.ai.testing.sse
import works.resolve.pathfinder.ai.transport.HttpStreamingTransport
import works.resolve.pathfinder.ai.transport.NetworkException
import works.resolve.pathfinder.ai.transport.OkHttpTransport
import works.resolve.pathfinder.ai.transport.ProviderHttpException
import works.resolve.pathfinder.ai.utils.ClientAttributionSetting
import works.resolve.pathfinder.ai.utils.ClientIdentity
import works.resolve.pathfinder.ai.utils.PATHFINDER_ATTRIBUTION
import works.resolve.pathfinder.ai.utils.normalizeContext

class OpenAiCodexResponsesApiTest {

    private val model = Model(
        id = "gpt-5.1-codex",
        name = "GPT-5.1 Codex",
        api = "openai-codex-responses",
        provider = "openai-codex",
        baseUrl = "https://chatgpt.com/backend-api",
        reasoning = true,
        cost = ModelCost(input = 1.0, output = 2.0),
        contextWindow = 400_000,
        maxTokens = 128_000,
        responsesCompat = OpenAiResponsesCompat(supportsStrictMode = true)
    )

    private val context =
        normalizeContext(
            Context(systemPrompt = "You are Codex.", messages = listOf(UserMessage.ofText("hi")))
        )

    private val apiKey = jwt("acc-123")

    private fun api(
        transport: HttpStreamingTransport,
        calls: MutableList<Long> = mutableListOf(),
        compressRequestBody: (String) -> ByteArray? = ::compressRequestBodyZstd,
        ioDispatcher: CoroutineDispatcher = Dispatchers.Unconfined
    ) = OpenAICodexResponsesApi(
        transport,
        clock = FakeClock(0L),
        sleep = { calls.add(it) },
        compressRequestBody = compressRequestBody,
        ioDispatcher = ioDispatcher,
        webSocketTransport = NoWebSocketTransport,
        webSocketSessions = OpenAICodexWebSocketSessions(FakeClock(0L))
    )

    private fun requestBodyText(transport: FakeTransport, index: Int = 0): String {
        val request = transport.requests[index]
        if (request.headers["content-encoding"] != "zstd") return request.body.decodeToString()
        return com.github.luben.zstd.ZstdInputStream(
            request.body.inputStream()
        ).readBytes().decodeToString()
    }

    private fun bodyOf(transport: FakeTransport, index: Int = 0) =
        responsesJson.parseToJsonElement(requestBodyText(transport, index)).jsonObject

    @Test
    fun `zero disables the SSE deadline and hooks fire once per attempt`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(503).setBody("unavailable"))
            val completed = """{"type":"response.completed",""" +
                """"response":{"id":"r","status":"completed"}}"""
            server.enqueue(
                MockResponse().setHeadersDelay(100, TimeUnit.MILLISECONDS)
                    .setBody("data: $completed\n\n")
            )
            val order = mutableListOf<String>()
            val api = OpenAICodexResponsesApi(
                OkHttpTransport(),
                sleep = { order.add("retry") },
                compressRequestBody = { null },
                webSocketTransport = NoWebSocketTransport,
                webSocketSessions = OpenAICodexWebSocketSessions(FakeClock(0L))
            )
            val events = withTimeout(3_000) {
                api.stream(
                    model.copy(baseUrl = server.url("/").toString()),
                    context,
                    OpenAICodexResponsesOptions(
                        apiKey = apiKey,
                        transport = Transport.SSE,
                        timeoutMs = 0,
                        maxRetries = 1,
                        onResponse = { response, _ -> order.add("headers:${response.status}") }
                    )
                ).toList()
            }
            assertIs<AssistantMessageEvent.Done>(events.last())
            assertEquals(listOf("headers:503", "retry", "headers:200"), order)
        }
    }

    @Test
    fun `truncated HTTP errors use network backoff instead of Retry-After`() = runBlocking {
        MockWebServer().use { server ->
            repeat(2) {
                server.enqueue(
                    MockResponse().setResponseCode(429).setHeader("Retry-After", "60")
                        .setBody("too many requests")
                        .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
                )
            }
            val sleeps = mutableListOf<Long>()
            val statuses = mutableListOf<Int>()
            val events = withTimeout(3_000) {
                api(OkHttpTransport(), calls = sleeps, compressRequestBody = { null }).stream(
                    model.copy(baseUrl = server.url("/").toString()),
                    context,
                    OpenAICodexResponsesOptions(
                        apiKey = apiKey,
                        transport = Transport.SSE,
                        maxRetries = 1,
                        maxRetryDelayMs = 1000,
                        onResponse = { response, _ -> statuses.add(response.status) }
                    )
                ).toList()
            }
            val error = assertIs<AssistantMessageEvent.Error>(events.single())
            assertTrue(error.error.errorMessage.orEmpty().startsWith("terminated: "))
            assertEquals(listOf(1000L), sleeps)
            assertEquals(listOf(429, 429), statuses)
        }
    }

    @Test
    fun `SSE header timeout is reported without invoking the hook`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val events = withTimeout(3_000) {
                api(OkHttpTransport(), compressRequestBody = { null }).stream(
                    model.copy(baseUrl = server.url("/").toString()),
                    context,
                    OpenAICodexResponsesOptions(
                        apiKey = apiKey,
                        transport = Transport.SSE,
                        timeoutMs = 100,
                        maxRetries = 0,
                        onResponse = { _, _ -> error("no response headers") }
                    )
                ).toList()
            }
            val error = assertIs<AssistantMessageEvent.Error>(events.single())
            assertEquals(
                "Codex SSE response headers timed out after 100ms",
                error.error.errorMessage
            )
        }
    }

    @Test
    fun `codex urls resolve from base url variants`() {
        assertEquals(
            "https://chatgpt.com/backend-api/codex/responses",
            resolveCodexUrl(null)
        )
        assertEquals(
            "https://chatgpt.com/backend-api/codex/responses",
            resolveCodexUrl("https://chatgpt.com/backend-api/")
        )
        assertEquals(
            "https://chatgpt.com/backend-api/codex/responses",
            resolveCodexUrl("https://chatgpt.com/backend-api/codex")
        )
        assertEquals(
            "https://chatgpt.com/backend-api/codex/responses",
            resolveCodexUrl("https://chatgpt.com/backend-api/codex/responses/")
        )
        assertEquals(
            "https://proxy.example/codex/responses",
            resolveCodexUrl("https://proxy.example")
        )
    }

    @Test
    fun `lets model and caller headers override originator and User-Agent`() = runTest {
        val transport = FakeTransport()
        transport.enqueueResponse(sse(*doneEvents().toTypedArray()))
        api(transport).stream(
            model.copy(headers = mapOf("originator" to "my-app")),
            context,
            OpenAICodexResponsesOptions(
                apiKey = apiKey,
                headers = mapOf(
                    "user-agent" to "my-app/1.0",
                    "Authorization" to "Bearer ignored"
                )
            )
        ).toList()

        val headers = transport.requests.single().headers
        assertEquals("my-app", headers["originator"])
        assertEquals("my-app/1.0", headers["User-Agent"])
        assertEquals("Bearer $apiKey", headers["Authorization"])
    }

    @Test
    fun `account id extracts from the jwt claim`() {
        assertEquals("acc-123", extractAccountId(apiKey))
        assertTrue(
            kotlin.test.assertFailsWith<IllegalStateException> { extractAccountId("not-a-jwt") }
                .message!!.contains("Failed to extract accountId")
        )
    }

    private fun doneEvents(text: String = "ok") = listOf(
        """{"type":"response.output_item.added","output_index":0,
            "item":{"type":"message","id":"msg_1","role":"assistant","status":"in_progress"}}""",
        """{"type":"response.output_text.delta","output_index":0,"delta":"$text"}""",
        """{"type":"response.done","response":{"id":"resp_1","status":"completed","end_turn":true,
            "usage":{"input_tokens":10,"output_tokens":5,"total_tokens":15}}}""",
        "[DONE]"
    )

    @Test
    fun `requests carry codex headers and start with a developer item`() = runTest {
        val transport = FakeTransport()
        transport.enqueueResponse(sse(*doneEvents().toTypedArray()))
        val events = api(transport).stream(
            model,
            context,
            OpenAICodexResponsesOptions(apiKey = apiKey, sessionId = "session-1")
        ).toList()
        assertIs<AssistantMessageEvent.Done>(events.last())
        val request = transport.requests.single()
        assertEquals("https://chatgpt.com/backend-api/codex/responses", request.url)
        assertEquals("Bearer $apiKey", request.headers["Authorization"])
        assertEquals("acc-123", request.headers["chatgpt-account-id"])
        assertEquals("pathfinder", request.headers["originator"])
        assertEquals("responses=experimental", request.headers["OpenAI-Beta"])
        assertEquals("text/event-stream", request.headers["accept"])
        assertEquals("application/json", request.headers["content-type"])
        assertEquals("session-1", request.headers["session-id"])
        assertEquals("session-1", request.headers["x-client-request-id"])

        val body = bodyOf(transport)
        assertEquals("gpt-5.1-codex", body["model"]!!.jsonPrimitive.content)
        assertEquals(false, body["store"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(true, body["stream"]!!.jsonPrimitive.content.toBoolean())
        assertNull(body["instructions"])
        assertEquals(
            responsesJson.parseToJsonElement("""{"role":"developer","content":"You are Codex."}"""),
            body["input"]!!.jsonArray.first()
        )
        assertEquals("low", body["text"]!!.jsonObject["verbosity"]!!.jsonPrimitive.content)
        assertEquals("auto", body["tool_choice"]!!.jsonPrimitive.content)
        assertEquals(true, body["parallel_tool_calls"]!!.jsonPrimitive.content.toBoolean())
        assertEquals("session-1", body["prompt_cache_key"]!!.jsonPrimitive.content)
    }

    @Test
    fun `sse requests compress the body with content-encoding zstd`() = runTest {
        val transport = FakeTransport()
        transport.enqueueResponse(sse(*doneEvents().toTypedArray()))
        val events = api(transport).stream(
            model,
            context,
            OpenAICodexResponsesOptions(apiKey = apiKey, sessionId = "session-1")
        ).toList()
        assertIs<AssistantMessageEvent.Done>(events.last())
        val request = transport.requests.single()
        assertEquals("zstd", request.headers["content-encoding"])
        assertTrue(
            request.body.contentEquals(
                com.github.luben.zstd.Zstd.compress(
                    requestBodyText(transport).toByteArray(Charsets.UTF_8),
                    3
                )
            )
        )
        assertEquals("gpt-5.1-codex", bodyOf(transport)["model"]!!.jsonPrimitive.content)
    }

    @Test
    fun `compression failure falls back to the uncompressed utf-8 body`() = runTest {
        val transport = FakeTransport()
        transport.enqueueResponse(sse(*doneEvents().toTypedArray()))
        val events = api(transport, compressRequestBody = { null }).stream(
            model,
            context,
            OpenAICodexResponsesOptions(apiKey = apiKey)
        ).toList()
        assertIs<AssistantMessageEvent.Done>(events.last())
        val request = transport.requests.single()
        assertNull(request.headers["content-encoding"])
        assertEquals(
            responsesJson.parseToJsonElement(request.body.decodeToString()).jsonObject,
            bodyOf(transport)
        )
        assertEquals("gpt-5.1-codex", bodyOf(transport)["model"]!!.jsonPrimitive.content)
    }

    @Test
    fun `onPayload replacement is what gets compressed`() = runTest {
        val transport = FakeTransport()
        transport.enqueueResponse(sse(*doneEvents().toTypedArray()))
        val events = api(transport).stream(
            model,
            context,
            OpenAICodexResponsesOptions(
                apiKey = apiKey,
                onPayload = { payload, _ ->
                    buildJsonObject {
                        payload.forEach { (k, v) -> put(k, v) }
                        put("model", kotlinx.serialization.json.JsonPrimitive("replaced-model"))
                    }
                }
            )
        ).toList()
        assertIs<AssistantMessageEvent.Done>(events.last())
        assertEquals("zstd", transport.requests.single().headers["content-encoding"])
        assertEquals("replaced-model", bodyOf(transport)["model"]!!.jsonPrimitive.content)
    }

    @Test
    fun `grammar tools convert to custom tools when compat enables them`() = runTest {
        val grammarTool = Tool(
            name = "sample_tool",
            description = "Sample tool",
            parameters = buildJsonObject {
                put("type", "object")
                put(
                    "properties",
                    buildJsonObject { put("payload", buildJsonObject { put("type", "string") }) }
                )
                put(
                    "required",
                    buildJsonArray {
                        add(kotlinx.serialization.json.JsonPrimitive("payload"))
                    }
                )
                put("additionalProperties", false)
            },
            constrainedSampling = ConstrainedSamplingConfig.Grammar(
                mapOf(GrammarFormat.OPENAI_LARK to "start: /[a-z]+/")
            )
        )
        val grammarModel = model.copy(
            responsesCompat = OpenAiResponsesCompat(
                supportsStrictMode = true,
                supportsOpenAIGrammarTools = true
            )
        )
        val toolContext = normalizeContext(
            Context(
                systemPrompt = "You are Codex.",
                messages = listOf(UserMessage.ofText("hi")),
                tools = listOf(grammarTool)
            )
        )

        val enabled = FakeTransport()
        enabled.enqueueResponse(sse(*doneEvents().toTypedArray()))
        api(
            enabled
        ).stream(grammarModel, toolContext, OpenAICodexResponsesOptions(apiKey = apiKey)).toList()
        val custom = bodyOf(enabled)["tools"]!!.jsonArray.single().jsonObject
        assertEquals("custom", custom["type"]!!.jsonPrimitive.content)
        val format = custom["format"]!!.jsonObject
        assertEquals("grammar", format["type"]!!.jsonPrimitive.content)
        assertEquals("lark", format["syntax"]!!.jsonPrimitive.content)
        assertEquals("start: /[a-z]+/", format["definition"]!!.jsonPrimitive.content)

        val fallback = FakeTransport()
        fallback.enqueueResponse(sse(*doneEvents().toTypedArray()))
        api(
            fallback
        ).stream(model, toolContext, OpenAICodexResponsesOptions(apiKey = apiKey)).toList()
        val function = bodyOf(fallback)["tools"]!!.jsonArray.single().jsonObject
        assertEquals("function", function["type"]!!.jsonPrimitive.content)
        // Codex passes strict=null, and pi emits the assigned value verbatim.
        assertEquals(JsonNull, function["strict"])
    }

    @Test
    fun `omits instructions when there is no system prompt`() = runTest {
        val transport = FakeTransport()
        transport.enqueueResponse(sse(*doneEvents().toTypedArray()))
        api(transport).stream(
            model,
            normalizeContext(Context(messages = listOf(UserMessage.ofText("hi")))),
            OpenAICodexResponsesOptions(apiKey = apiKey)
        ).toList()
        val body = bodyOf(transport)
        assertNull(body["instructions"])
        assertEquals(
            "user",
            body["input"]!!.jsonArray.single().jsonObject["role"]!!.jsonPrimitive.content
        )
    }

    @Test
    fun `reasoning effort maps through the codex thinking level map`() = runTest {
        val transport = FakeTransport()
        transport.enqueueResponse(sse(*doneEvents().toTypedArray()))
        val events = api(transport).stream(
            model,
            context,
            OpenAICodexResponsesOptions(
                apiKey = apiKey,
                reasoningEffort = works.resolve.pathfinder.ai.ModelThinkingLevel.HIGH
            )
        ).toList()
        val body = bodyOf(transport)
        assertEquals("high", body["reasoning"]!!.jsonObject["effort"]!!.jsonPrimitive.content)
        assertEquals("auto", body["reasoning"]!!.jsonObject["summary"]!!.jsonPrimitive.content)
        assertNull(
            assertIs<AssistantMessageEvent.Done>(events.last()).message.providerThinkingLevel
        )
    }

    @Test
    fun `simple requests record the provider mapping for omitted reasoning`() = runTest {
        val transport = FakeTransport()
        transport.enqueueResponse(sse(*doneEvents().toTypedArray()))
        val offModel = model.copy(
            responsesCompat = OpenAiResponsesCompat(supportsMidConvoEffort = true),
            thinkingLevelMap = ThinkingLevelMap.of(ModelThinkingLevel.OFF to "minimal")
        )
        val events = api(transport).streamSimple(
            offModel,
            context,
            SimpleStreamOptions(apiKey = apiKey)
        ).toList()
        val message = assertIs<AssistantMessageEvent.Done>(events.last()).message
        val body = bodyOf(transport)
        assertEquals("minimal", message.providerThinkingLevel)
        assertEquals("minimal", body["reasoning"]!!.jsonObject["effort"]!!.jsonPrimitive.content)
        assertEquals(2, body["input"]!!.jsonArray.size)
    }

    @Test
    fun `sets output token limit with a floor unless the model opts out`() {
        val options = OpenAICodexResponsesOptions(maxTokens = 5000)
        fun outputLimit(target: Model, opts: OpenAICodexResponsesOptions) = buildCodexRequestBody(
            target,
            context,
            opts,
            null
        )["max_output_tokens"]?.jsonPrimitive?.content

        assertEquals("5000", outputLimit(model, options))
        assertEquals("16", outputLimit(model, options.copy(maxTokens = 5)))
        assertNull(outputLimit(model, options.copy(maxTokens = 0)))
        assertNull(outputLimit(model, options.copy(maxTokens = null)))
        assertNull(
            outputLimit(
                model.copy(
                    responsesCompat = OpenAiResponsesCompat(supportsMaxOutputTokens = false)
                ),
                options
            )
        )
    }

    @Test
    fun `explicit unsupported off level omits raw reasoning options`() = runTest {
        val transport = FakeTransport()
        transport.enqueueResponse(sse(*doneEvents().toTypedArray()))
        api(transport).stream(
            model.copy(thinkingLevelMap = ThinkingLevelMap.of(ModelThinkingLevel.OFF to null)),
            context,
            OpenAICodexResponsesOptions(apiKey = apiKey, reasoningEffort = ModelThinkingLevel.OFF)
        ).toList()
        assertNull(bodyOf(transport)["reasoning"])
    }

    @Test
    fun `response done normalizes to completed with end turn and usage`() = runTest {
        val transport = FakeTransport()
        transport.enqueueResponse(sse(*doneEvents("answer").toTypedArray()))
        val events = api(
            transport
        ).stream(model, context, OpenAICodexResponsesOptions(apiKey = apiKey)).toList()
        val done = assertIs<AssistantMessageEvent.Done>(events.last())
        assertEquals(StopReason.STOP, done.reason)
        assertEquals(true, done.message.endTurn)
        assertEquals("resp_1", done.message.responseId)
        assertEquals("answer", (done.message.content.single() as TextContent).text)
        assertEquals(10, done.message.usage.input)
        assertEquals(5, done.message.usage.output)
    }

    @Test
    fun `response done carries reasoning removal diagnostics`() = runTest {
        val transport = FakeTransport()
        transport.enqueueResponse(
            sse(
                """{"type":"response.done","response":{"id":"resp_1","status":"completed",
                    "input_transformations":[{"type":"reasoning","action":"removed",
                    "id":"rs_1","reason":"prefix_mismatch"}]}}"""
            )
        )
        val events = api(transport).stream(
            model,
            context,
            OpenAICodexResponsesOptions(apiKey = apiKey)
        ).toList()
        val message = assertIs<AssistantMessageEvent.Done>(events.last()).message
        val diagnostic = message.diagnostics.single()
        assertEquals("openai_input_transformations", diagnostic.type)
        val removal = diagnostic.details!!["transformations"]!!.jsonArray.single().jsonObject
        assertEquals("rs_1", removal["id"]!!.jsonPrimitive.content)
    }

    @Test
    fun `completes after response completed even when the sse body stays open`() = runTest {
        val transport = FakeTransport()
        transport.enqueueHangingResponse(
            """{"type":"response.output_item.added","output_index":0,
            "item":{"type":"message","id":"msg_1","role":"assistant","status":"in_progress"}}""",
            """{"type":"response.output_text.delta","output_index":0,"delta":"Hello"}""",
            """{"type":"response.completed","response":{"id":"resp_1","status":"completed","end_turn":false,
            "usage":{"input_tokens":5,"output_tokens":3,"total_tokens":8}}}"""
        )
        val events = api(
            transport
        ).stream(model, context, OpenAICodexResponsesOptions(apiKey = apiKey)).toList()
        val done = assertIs<AssistantMessageEvent.Done>(events.last())
        assertEquals(StopReason.STOP, done.reason)
        assertEquals(false, done.message.endTurn)
        assertEquals("Hello", (done.message.content.single() as TextContent).text)
    }

    @Test
    fun `response incomplete maps to length even when the sse body stays open`() = runTest {
        val transport = FakeTransport()
        transport.enqueueHangingResponse(
            """{"type":"response.output_item.added","output_index":0,
            "item":{"type":"message","id":"msg_1","role":"assistant","status":"in_progress"}}""",
            """{"type":"response.output_text.delta","output_index":0,"delta":"Hello"}""",
            """{"type":"response.incomplete","response":{"id":"resp_1","status":"incomplete",
            "incomplete_details":{"reason":"max_output_tokens"},
            "usage":{"input_tokens":5,"output_tokens":3,"total_tokens":8}}}"""
        )
        val events = api(
            transport
        ).stream(model, context, OpenAICodexResponsesOptions(apiKey = apiKey)).toList()
        val done = assertIs<AssistantMessageEvent.Done>(events.last())
        assertEquals(StopReason.LENGTH, done.reason)
        assertEquals("Hello", (done.message.content.single() as TextContent).text)
    }

    @Test
    fun `deltas are emitted incrementally before the terminal event`() = runTest {
        val transport = FakeTransport()
        transport.enqueueHangingResponse(
            """{"type":"response.output_item.added","output_index":0,
            "item":{"type":"message","id":"msg_1","role":"assistant","status":"in_progress"}}""",
            """{"type":"response.output_text.delta","output_index":0,"delta":"partial"}"""
        )
        val events = ArrayList<AssistantMessageEvent>()
        try {
            withTimeout(1_000) {
                api(
                    transport
                ).stream(model, context, OpenAICodexResponsesOptions(apiKey = apiKey)).collect {
                    events.add(it)
                }
            }
        } catch (_: TimeoutCancellationException) {
            // Expected: the body stays open with no terminal event.
        }
        val delta = events.filterIsInstance<AssistantMessageEvent.TextDelta>().single()
        assertEquals("partial", delta.delta)
        assertTrue(events.none { it is AssistantMessageEvent.Done })
    }

    @Test
    fun `unknown response done statuses are dropped`() = runTest {
        val transport = FakeTransport()
        transport.enqueueResponse(
            sse(
                """{"type":"response.done","response":{"id":"r","status":"bogus"}}""",
                """{"type":"response.completed","response":{"id":"r","status":"completed"}}"""
            )
        )
        val events = api(
            transport
        ).stream(model, context, OpenAICodexResponsesOptions(apiKey = apiKey)).toList()
        assertIs<AssistantMessageEvent.Done>(events.last())
    }

    @Test
    fun `codex error events surface code and message`() = runTest {
        val transport = FakeTransport()
        transport.enqueueResponse(
            sse("""{"type":"error","code":"usage_limit_reached","message":"limit"}""")
        )
        val events = api(
            transport
        ).stream(model, context, OpenAICodexResponsesOptions(apiKey = apiKey)).toList()
        val error = assertIs<AssistantMessageEvent.Error>(events.last())
        assertEquals("Codex error: limit", error.error.errorMessage)
    }

    @Test
    fun `response failed events throw the provider error`() = runTest {
        val transport = FakeTransport()
        transport.enqueueResponse(
            sse(
                """{"type":"response.failed","response":{"error":{"code":"x","message":"boom"}}}"""
            )
        )
        val events = api(
            transport
        ).stream(model, context, OpenAICodexResponsesOptions(apiKey = apiKey)).toList()
        val error = assertIs<AssistantMessageEvent.Error>(events.last())
        assertEquals("boom", error.error.errorMessage)
    }

    @Test
    fun `malformed sse json is a protocol error`() = runTest {
        val transport = FakeTransport()
        transport.enqueueResponse(sse("not json"))
        val events = api(
            transport
        ).stream(model, context, OpenAICodexResponsesOptions(apiKey = apiKey)).toList()
        val error = assertIs<AssistantMessageEvent.Error>(events.last())
        assertTrue(error.error.errorMessage!!.startsWith("Invalid Codex SSE JSON"))
    }

    @Test
    fun `missing api key is an error without a request`() = runTest {
        val transport = FakeTransport()
        val events = api(transport).stream(model, context, OpenAICodexResponsesOptions()).toList()
        val error = assertIs<AssistantMessageEvent.Error>(events.single())
        assertEquals("No API key for provider: openai-codex", error.error.errorMessage)
        assertTrue(transport.requests.isEmpty())
    }

    @Test
    fun `streamSimple without an api key throws without a request`() = runTest {
        val transport = FakeTransport()
        val error = assertFailsWith<ProviderAuthException> {
            api(transport).streamSimple(model, context, SimpleStreamOptions())
        }
        assertEquals("No API key for provider: openai-codex", error.message)
        assertTrue(transport.requests.isEmpty())
    }

    @Test
    fun `invalid jwt fails with the account id error`() = runTest {
        val transport = FakeTransport()
        val events = api(transport).stream(
            model,
            context,
            OpenAICodexResponsesOptions(apiKey = "not-a-jwt")
        ).toList()
        val error = assertIs<AssistantMessageEvent.Error>(events.single())
        assertEquals("Failed to extract accountId from token", error.error.errorMessage)
    }

    @Test
    fun `retryable 429 is retried before friendly usage limit parsing`() = runTest {
        // pi decides retryability first; the friendly message is parsed only
        // on the final attempt or a non-retryable error.
        val transport = FakeTransport()
        transport.enqueueError(
            429,
            """{"error":{"code":"rate_limit_exceeded","message":"slow down"}}"""
        )
        transport.enqueueResponse(sse(*doneEvents().toTypedArray()))
        val delays = mutableListOf<Long>()
        val events = api(transport, delays).stream(
            model,
            context,
            OpenAICodexResponsesOptions(apiKey = apiKey, maxRetries = 1)
        ).toList()
        assertIs<AssistantMessageEvent.Done>(events.last())
        assertEquals(2, transport.requests.size)
        assertEquals(listOf(1000L), delays)
    }

    @Test
    fun `terminal usage limits on 429 are not retried and get friendly text`() = runTest {
        val transport = FakeTransport()
        transport.enqueueError(
            429,
            """{"error":{"code":"usage_limit_reached","message":"insufficient_quota","plan_type":"Plus","resets_at":1893456000}}"""
        )
        val delays = mutableListOf<Long>()
        val events = api(transport, delays).stream(
            model,
            context,
            OpenAICodexResponsesOptions(apiKey = apiKey, maxRetries = 3)
        ).toList()
        val error = assertIs<AssistantMessageEvent.Error>(events.last())
        assertTrue(
            error.error.errorMessage!!.startsWith(
                "You have hit your ChatGPT usage limit (plus plan)."
            )
        )
        assertEquals(1, transport.requests.size)
        assertTrue(delays.isEmpty())
    }

    @Test
    fun `transient 500 retries with exponential backoff then succeeds`() = runTest {
        val transport = FakeTransport()
        transport.enqueueError(500, "upstream error")
        transport.enqueueResponse(sse(*doneEvents().toTypedArray()))
        val delays = mutableListOf<Long>()
        val events = api(transport, delays).stream(
            model,
            context,
            OpenAICodexResponsesOptions(apiKey = apiKey, maxRetries = 1)
        ).toList()
        assertIs<AssistantMessageEvent.Done>(events.last())
        assertEquals(listOf(1000L), delays)
        assertEquals(2, transport.requests.size)
    }

    @Test
    fun `server-requested retry delays are honored and validated`() = runTest {
        val transport = FakeTransport()
        transport.enqueueError(
            429,
            "rate limit",
            headers = mapOf("retry-after-ms" to listOf("1500"))
        )
        transport.enqueueResponse(sse(*doneEvents().toTypedArray()))
        val delays = mutableListOf<Long>()
        val events = api(transport, delays).stream(
            model,
            context,
            OpenAICodexResponsesOptions(apiKey = apiKey, maxRetries = 1)
        ).toList()
        assertIs<AssistantMessageEvent.Done>(events.last())
        assertEquals(listOf(1500L), delays)

        // Oversized server delays fail instead of sleeping.
        val transport2 = FakeTransport()
        transport2.enqueueError(
            429,
            "rate limit",
            headers = mapOf("retry-after" to listOf("120"))
        )
        val delays2 = mutableListOf<Long>()
        val events2 = api(transport2, delays2).stream(
            model,
            context,
            OpenAICodexResponsesOptions(apiKey = apiKey, maxRetries = 1, maxRetryDelayMs = 60_000)
        ).toList()
        val error = assertIs<AssistantMessageEvent.Error>(events2.last())
        assertTrue(error.error.errorMessage!!.contains("retry delay"))
        assertTrue(delays2.isEmpty())
    }

    @Test
    fun `network errors are retryable`() = runTest {
        val transport = FakeTransport()
        transport.outcomes.add {
            throw NetworkException(java.io.IOException("reset"), "fetch failed")
        }
        transport.enqueueResponse(sse(*doneEvents().toTypedArray()))
        val delays = mutableListOf<Long>()
        val events = api(transport, delays).stream(
            model,
            context,
            OpenAICodexResponsesOptions(apiKey = apiKey, maxRetries = 1)
        ).toList()
        assertIs<AssistantMessageEvent.Done>(events.last())
        assertEquals(listOf(1000L), delays)
    }

    @Test
    fun `non retryable errors surface the parsed provider message`() = runTest {
        val transport = FakeTransport()
        transport.enqueueError(400, """{"error":{"code":"bad","message":"nope"}}""")
        val events = api(
            transport
        ).stream(model, context, OpenAICodexResponsesOptions(apiKey = apiKey)).toList()
        val error = assertIs<AssistantMessageEvent.Error>(events.last())
        assertEquals("nope", error.error.errorMessage)
    }

    @Test
    fun `retry-after http dates parse to the server-requested delay`() {
        // "Wed, 21 Oct 2015 07:28:00 GMT" is 1445412480000 ms; HTTP dates (the
        // Retry-After format) must parse, not just ISO-8601.
        assertEquals(
            5000L,
            getRetryAfterDelayMs(null, "Wed, 21 Oct 2015 07:28:00 GMT") { 1_445_412_475_000L }
        )
        assertEquals(
            5000L,
            getRetryAfterDelayMs(null, "2015-10-21T07:28:00Z") { 1_445_412_475_000L }
        )
        assertEquals(
            0L,
            getRetryAfterDelayMs(null, "Wed, 21 Oct 2015 07:28:00 GMT") { 1_445_412_490_000L }
        )
        assertNull(getRetryAfterDelayMs(null, "not a date") { 0L })
    }

    @Test
    fun `retry-after http dates drive the retry sleep`() = runTest {
        val transport = FakeTransport()
        transport.enqueueError(
            429,
            "rate limit",
            headers = mapOf("retry-after" to listOf("Wed, 21 Oct 2015 07:28:00 GMT"))
        )
        transport.enqueueResponse(sse(*doneEvents().toTypedArray()))
        val delays = mutableListOf<Long>()
        val events = OpenAICodexResponsesApi(
            transport,
            clock = FakeClock(1_445_412_475_000L),
            sleep = { delays.add(it) },
            webSocketTransport = NoWebSocketTransport,
            webSocketSessions = OpenAICodexWebSocketSessions(FakeClock(0L))
        ).stream(
            model,
            context,
            OpenAICodexResponsesOptions(apiKey = apiKey, maxRetries = 1)
        ).toList()
        assertIs<AssistantMessageEvent.Done>(events.last())
        assertEquals(listOf(5000L), delays)
    }

    @Test
    fun `empty error bodies fall back to the status line text`() = runTest {
        val transport = FakeTransport()
        transport.enqueueError(503, "", statusText = "Service Unavailable")
        val events = api(
            transport
        ).stream(model, context, OpenAICodexResponsesOptions(apiKey = apiKey)).toList()
        val error = assertIs<AssistantMessageEvent.Error>(events.last())
        assertEquals("Service Unavailable", error.error.errorMessage)

        // No status line either: the generic fallback applies.
        val transport2 = FakeTransport()
        transport2.enqueueError(503, "")
        val events2 = api(
            transport2
        ).stream(model, context, OpenAICodexResponsesOptions(apiKey = apiKey)).toList()
        val error2 = assertIs<AssistantMessageEvent.Error>(events2.last())
        assertEquals("Request failed", error2.error.errorMessage)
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
                .stream(model, context, OpenAICodexResponsesOptions(apiKey = apiKey))
                .toList(collected)
        }
        // The undispatched coroutine ran until the hanging stream suspended.
        assertTrue(collected.any { it is AssistantMessageEvent.Start })
        job.cancelAndJoin()
        // Documented divergence: abort maps to cancellation, not an Error event.
        assertTrue(collected.none { it is AssistantMessageEvent.Error })
        assertTrue(transport.cancelled.value)
    }

    @Test
    fun `terminal event stops consuming the body`() = runTest {
        val transport = FakeTransport()
        // The body never ends server-side: if the adapter kept draining after
        // the terminal event this test would time out instead of completing.
        transport.enqueueHangingResponse(
            """{"type":"response.completed","response":{"id":"r","status":"completed"}}"""
        )
        val events = api(
            transport
        ).stream(model, context, OpenAICodexResponsesOptions(apiKey = apiKey)).toList()
        assertIs<AssistantMessageEvent.Done>(events.last())
        assertTrue(
            transport.cancelled.value,
            "event collection should be cancelled after the terminal event"
        )
    }

    @Test
    fun `default service tier resolves to the requested flex or priority tier`() {
        assertEquals("flex", resolveCodexServiceTier("default", "flex"))
        assertEquals("priority", resolveCodexServiceTier("default", "priority"))
        assertEquals("flex", resolveCodexServiceTier("flex", null))
        assertEquals("priority", resolveCodexServiceTier("priority", "flex"))
        assertNull(resolveCodexServiceTier(null, null))
    }

    @Test
    fun `resolved priority tier doubles cost`() = runTest {
        val transport = FakeTransport()
        transport.enqueueResponse(
            sse(
                """{"type":"response.done","response":{"id":"r","status":"completed",
                    "service_tier":"default",
                    "usage":{"input_tokens":1000,"output_tokens":1000,"total_tokens":2000}}}"""
            )
        )
        val events = api(transport).stream(
            model,
            context,
            OpenAICodexResponsesOptions(apiKey = apiKey, serviceTier = "priority")
        ).toList()
        val done = assertIs<AssistantMessageEvent.Done>(events.last())
        // 1000 input * 1 + 1000 output * 2 per million, doubled.
        assertEquals(0.002, done.message.usage.cost.input, 1e-9)
        assertEquals(0.004, done.message.usage.cost.output, 1e-9)
        assertEquals(0.006, done.message.usage.cost.total, 1e-9)
    }

    @Test
    fun `fast service tier does not change cost`() = runTest {
        val transport = FakeTransport()
        transport.enqueueResponse(
            sse(
                """{"type":"response.done","response":{"id":"r","status":"completed",
                    "service_tier":"fast",
                    "usage":{"input_tokens":1000,"output_tokens":1000,"total_tokens":2000}}}"""
            )
        )
        val events = api(transport).stream(
            model,
            context,
            OpenAICodexResponsesOptions(apiKey = apiKey, serviceTier = "fast")
        ).toList()
        val done = assertIs<AssistantMessageEvent.Done>(events.last())
        assertEquals(0.001, done.message.usage.cost.input, 1e-9)
        assertEquals(0.002, done.message.usage.cost.output, 1e-9)
        assertEquals(0.003, done.message.usage.cost.total, 1e-9)
    }

    // Ports deferred-tools.test.ts "selects additional tools, tool search, or
    // top-level tools for Codex models": catalog compat flags pick the mode.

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
    fun `selects additional tools or tool search for Codex models`() {
        val catalog = realAsset()
        val tools = listOf(
            Tool("base_tool", "The base_tool tool", buildJsonObject { put("type", "object") }),
            Tool("late_tool", "The late_tool tool", buildJsonObject { put("type", "object") })
        )
        val context = normalizeContext(
            Context(
                messages = listOf(
                    UserMessage.ofText("Hello", 1),
                    AssistantMessage(
                        content = listOf(ToolCall("call_1", "base_tool", JsonObject(emptyMap()))),
                        api = "anthropic-messages",
                        provider = "anthropic",
                        model = "claude-opus-4-6",
                        stopReason = StopReason.TOOL_USE,
                        timestamp = 2
                    ),
                    ToolResultMessage(
                        toolCallId = "call_1",
                        toolName = "base_tool",
                        content = listOf(TextContent("done")),
                        timestamp = 3
                    ),
                    SystemMessage(
                        content = emptyList(),
                        toolsAdded = listOf(tools[1]),
                        timestamp = 3
                    ),
                    UserMessage.ofText("again", 4)
                ),
                tools = listOf(tools[0])
            )
        )

        fun inputOf(model: Model): List<JsonObject> =
            buildCodexRequestBody(model, context, null, null)["input"]!!.jsonArray.map {
                it.jsonObject
            }

        fun toolNamesOf(model: Model): List<String> =
            buildCodexRequestBody(model, context, null, null)["tools"]!!.jsonArray
                .map { it.jsonObject["name"]!!.jsonPrimitive.content }

        val additionalModel = catalog.getModel("openai-codex", "gpt-5.6-sol")!!
        val additional = inputOf(additionalModel)
        val toolSearchModel = catalog.getModel("openai-codex", "gpt-6.1-sol")!!
            .copy(
                responsesCompat = catalog.getModel("openai-codex", "gpt-6.1-sol")!!
                    .responsesCompat!!.copy(
                    supportsAdditionalTools = false,
                    supportsToolSearch = true
                )
            )
        val toolSearch = inputOf(toolSearchModel)

        fun JsonObject.isType(name: String) = this["type"]?.jsonPrimitive?.content == name

        // gpt-5.6-sol declares every tool in additional_tools items, starting at the head.
        assertNull(
            buildCodexRequestBody(
                additionalModel,
                context,
                null,
                null
            )["tools"]
        )
        assertEquals(
            listOf(listOf("base_tool"), listOf("late_tool")),
            additional.filter { it.isType("additional_tools") }.map { item ->
                item["tools"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }
            }
        )
        assertTrue(additional.any { it.isType("additional_tools") })
        assertTrue(additional.none { it.isType("tool_search_output") })
        assertEquals(listOf("base_tool"), toolNamesOf(toolSearchModel))
        assertTrue(toolSearch.none { it.isType("additional_tools") })
        assertTrue(toolSearch.any { it.isType("tool_search_output") })
    }

    @Test
    fun `usage limit codes match case-insensitively and empty messages fall back`() {
        val (message, friendly) = parseCodexErrorResponse(
            400,
            """{"error":{"code":"USAGE_LIMIT_REACHED","message":""}}""",
            nowMs = { 0L }
        )
        assertEquals("You have hit your ChatGPT usage limit.", friendly)
        assertEquals(friendly, message)
    }

    @Test
    fun `zero resets_at is treated as absent`() {
        val (_, friendly) = parseCodexErrorResponse(
            400,
            """{"error":{"code":"usage_limit_reached","message":"limit","resets_at":0}}""",
            nowMs = { 0L }
        )
        assertEquals("You have hit your ChatGPT usage limit.", friendly)
    }

    @Test
    fun `events with an empty type are skipped`() {
        assertNull(mapCodexEvent(buildJsonObject { put("type", "") }) {})
        assertNull(
            mapCodexEvent(
                buildJsonObject { put("type", kotlinx.serialization.json.JsonNull) }
            ) {}
        )
    }

    @Test
    fun `retry-after parsing follows js number semantics`() {
        // JS Number(): hex integers parse, non-finite values are skipped.
        assertEquals(16L, getRetryAfterDelayMs("0x10", null) { 0L })
        assertEquals(1500L, getRetryAfterDelayMs("1.5e3", null) { 0L })
        assertEquals(2000L, getRetryAfterDelayMs(null, "2") { 0L })
        assertNull(getRetryAfterDelayMs("Infinity", null) { 0L })
        assertNull(getRetryAfterDelayMs(null, "NaN") { 0L })
    }

    @Test
    fun `negative timeout values fail the stream without a request`() = runTest {
        val transport = FakeTransport()
        val events = api(transport).stream(
            model,
            context,
            OpenAICodexResponsesOptions(apiKey = apiKey, timeoutMs = -1)
        ).toList()
        val error = assertIs<AssistantMessageEvent.Error>(events.single())
        assertEquals("Invalid timeoutMs: -1", error.error.errorMessage)
        assertTrue(transport.requests.isEmpty())

        val wsTransport = FakeTransport()
        val wsEvents = api(wsTransport).stream(
            model,
            context,
            OpenAICodexResponsesOptions(apiKey = apiKey, websocketConnectTimeoutMs = -5)
        ).toList()
        val wsError = assertIs<AssistantMessageEvent.Error>(wsEvents.single())
        assertEquals("Invalid timeoutMs: -5", wsError.error.errorMessage)
        assertTrue(wsTransport.requests.isEmpty())
    }

    @Test
    fun `empty text verbosity falls back to low`() = runTest {
        val transport = FakeTransport()
        transport.enqueueResponse(sse(*doneEvents().toTypedArray()))
        api(transport).stream(
            model,
            context,
            OpenAICodexResponsesOptions(apiKey = apiKey, textVerbosity = "")
        ).toList()
        assertEquals(
            "low",
            bodyOf(transport)["text"]!!.jsonObject["verbosity"]!!.jsonPrimitive.content
        )
    }

    @Test
    fun `attribution headers follow an openrouter base url`() {
        val headers = buildCodexSSEHeaders(
            target = model.copy(baseUrl = "https://openrouter.ai/api/v1"),
            modelHeaders = emptyMap(),
            optionsHeaders = emptyMap(),
            accountId = "acc",
            token = "tok",
            sessionId = null,
            identity = ClientIdentity(
                attribution = ClientAttributionSetting.On(PATHFINDER_ATTRIBUTION)
            )
        )
        assertEquals("pathfinder", headers["originator"])
        assertEquals(PATHFINDER_ATTRIBUTION.url, headers["HTTP-Referer"])
        assertEquals(PATHFINDER_ATTRIBUTION.name, headers["X-OpenRouter-Title"])
        assertEquals(
            works.resolve.pathfinder.ai.utils.formatUserAgent(),
            headers["User-Agent"]
        )
    }

    @Test
    fun `header overrides and deletions are case-insensitive`() {
        // Headers.set/delete match names case-insensitively.
        val base = buildBaseCodexHeaders(
            target = model,
            modelHeaders = mapOf("X-Model" to "a", "Accept" to "text/plain"),
            optionsHeaders = mapOf("x-model" to "b", "ACCEPT" to null),
            accountId = "acc",
            token = "tok"
        )
        assertEquals("b", base["X-Model"])
        assertNull(base.keys.firstOrNull { it.equals("accept", ignoreCase = true) })

        val ws = buildCodexWebSocketHeaders(
            target = model,
            modelHeaders = mapOf(
                "Accept" to "text/event-stream",
                "Content-Type" to "application/json"
            ),
            optionsHeaders = emptyMap(),
            accountId = "acc",
            token = "tok",
            requestId = "req-1"
        )
        assertNull(ws.keys.firstOrNull { it.equals("accept", ignoreCase = true) })
        assertNull(ws.keys.firstOrNull { it.equals("content-type", ignoreCase = true) })
        assertEquals("responses_websockets=2026-02-06", ws["OpenAI-Beta"])
    }

    @Test
    fun `catalog codex models are strict-capable and send strict null`() = runTest {
        // The asset omits supportsStrictMode for codex models; pi's codex
        // default is true, so tools carry the assigned strict (null) value.
        val model = realAsset().getProvider("openai-codex")!!.models.first()
            .copy(
                responsesCompat = OpenAiResponsesCompat(
                    supportsAdditionalTools = false,
                    supportsToolSearch = false
                )
            )
        assertNull(model.responsesCompat?.supportsStrictMode)
        val transport = FakeTransport()
        transport.enqueueResponse(sse(*doneEvents().toTypedArray()))
        api(transport).stream(
            model,
            normalizeContext(
                Context(
                    systemPrompt = "You are Codex.",
                    messages = listOf(UserMessage.ofText("hi")),
                    tools = listOf(Tool("t", "T", buildJsonObject { put("type", "object") }))
                )
            ),
            OpenAICodexResponsesOptions(apiKey = apiKey)
        ).toList()
        assertEquals(
            JsonNull,
            bodyOf(transport)["tools"]!!.jsonArray.single().jsonObject["strict"]
        )
    }
}

internal fun jwt(accountId: String): String {
    val encode: (String) -> String = { text ->
        Base64.getUrlEncoder().withoutPadding().encodeToString(text.toByteArray())
    }
    val payload =
        """{"https://api.openai.com/auth":{"chatgpt_account_id":"$accountId"}}"""
    return "${encode("""{"alg":"none"}""")}.${encode(payload)}.sig"
}
