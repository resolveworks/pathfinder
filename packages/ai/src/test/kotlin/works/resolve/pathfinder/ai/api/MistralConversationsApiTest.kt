package works.resolve.pathfinder.ai.api

import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import works.resolve.pathfinder.ai.AssistantMessage
import works.resolve.pathfinder.ai.AssistantMessageEvent
import works.resolve.pathfinder.ai.Context
import works.resolve.pathfinder.ai.ImageContent
import works.resolve.pathfinder.ai.InputModality
import works.resolve.pathfinder.ai.Model
import works.resolve.pathfinder.ai.ModelCost
import works.resolve.pathfinder.ai.ModelThinkingLevel
import works.resolve.pathfinder.ai.ProviderAuthException
import works.resolve.pathfinder.ai.SimpleStreamOptions
import works.resolve.pathfinder.ai.SimpleToolChoice
import works.resolve.pathfinder.ai.StopReason
import works.resolve.pathfinder.ai.TextContent
import works.resolve.pathfinder.ai.ThinkingContent
import works.resolve.pathfinder.ai.ThinkingLevel
import works.resolve.pathfinder.ai.ThinkingLevelMap
import works.resolve.pathfinder.ai.Tool
import works.resolve.pathfinder.ai.ToolCall
import works.resolve.pathfinder.ai.ToolChoice
import works.resolve.pathfinder.ai.ToolResultMessage
import works.resolve.pathfinder.ai.UserMessage
import works.resolve.pathfinder.ai.testing.FakeClock
import works.resolve.pathfinder.ai.testing.FakeTransport
import works.resolve.pathfinder.ai.testing.sse
import works.resolve.pathfinder.ai.transport.NetworkException
import works.resolve.pathfinder.ai.transport.OkHttpTransport
import works.resolve.pathfinder.ai.transport.SseEvent
import works.resolve.pathfinder.ai.transport.TransportResponse
import works.resolve.pathfinder.ai.utils.ProviderRetry
import works.resolve.pathfinder.ai.utils.normalizeContext

class MistralConversationsApiTest {

    private val model = mistralModel()
    private val context = normalizeContext(Context(messages = listOf(UserMessage.ofText("hello"))))

    private fun api(transport: FakeTransport) = MistralConversationsApi(
        transport,
        clock = FakeClock(1_770_000_000_000L)
    )

    private fun terminalEvent(finishReason: String = "stop") = """
        {"id":"mistral-response-id","model":"${model.id}",
         "choices":[{"index":0,"finish_reason":"$finishReason","delta":{}}],
         "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}
    """.trimIndent()

    @Test
    fun `serializes payloads to the Mistral wire format`() = runTest {
        val transport = FakeTransport()
        transport.enqueueResponse(sse(terminalEvent(), "[DONE]"))
        val imageModel = mistralModel(input = listOf(InputModality.TEXT, InputModality.IMAGE))

        val done = api(transport).stream(
            imageModel,
            normalizeContext(
                Context(
                    systemPrompt = "Be precise",
                    messages = listOf(
                        UserMessage(
                            listOf(
                                TextContent("describe"),
                                ImageContent("aGVsbG8=", "image/png")
                            )
                        )
                    ),
                    tools = listOf(
                        Tool(
                            name = "lookup",
                            description = "Look something up",
                            parameters = Json.parseToJsonElement(
                                """{"type":"object","properties":{"query":{"type":"string"}}}"""
                            )
                        )
                    )
                )
            ),
            MistralOptions(
                apiKey = "secret",
                sessionId = "session-1",
                headers = mapOf("x-custom" to "value"),
                maxTokens = 123,
                promptMode = MistralPromptMode.REASONING,
                reasoningEffort = "high",
                toolChoice = ToolChoice.Function("lookup")
            )
        ).toList().last()
        assertIs<AssistantMessageEvent.Done>(done)

        val request = transport.requests.single()
        assertEquals("https://api.mistral.ai/v1/chat/completions", request.url)
        assertEquals("secret", request.bearerToken)
        assertEquals("text/event-stream", request.headers["accept"])
        assertEquals("session-1", request.headers["x-affinity"])
        assertEquals("value", request.headers["x-custom"])

        val wire = Json.parseToJsonElement(request.body.decodeToString()).jsonObject
        assertEquals(model.id, wire["model"]!!.jsonPrimitive.content)
        assertEquals(123, wire["max_tokens"]!!.jsonPrimitive.content.toInt())
        assertEquals("reasoning", wire["prompt_mode"]!!.jsonPrimitive.content)
        assertEquals("high", wire["reasoning_effort"]!!.jsonPrimitive.content)
        assertEquals("session-1", wire["prompt_cache_key"]!!.jsonPrimitive.content)
        assertEquals(
            """{"type":"function","function":{"name":"lookup"}}""",
            wire["tool_choice"].toString()
        )
        assertFalse(wire.containsKey("maxTokens"))
        assertFalse(wire.containsKey("promptMode"))
        assertFalse(wire.containsKey("reasoningEffort"))
        assertFalse(wire.containsKey("promptCacheKey"))

        val tools = wire["tools"]!!.jsonArray
        assertEquals(1, tools.size)
        assertEquals(
            """{"type":"function","function":{"name":"lookup",""" +
                """"description":"Look something up",""" +
                """"parameters":{"type":"object","properties":{"query":{"type":"string"}}},"strict":false}}""",
            tools[0].toString()
        )

        assertEquals(
            """[{"role":"system","content":"Be precise"},{"role":"user","content":[""" +
                """{"type":"text","text":"describe"},""" +
                """{"type":"image_url","image_url":"data:image/png;base64,aGVsbG8="}]}]""",
            wire["messages"].toString()
        )
    }

    @Test
    fun `serializes assistant thinking, tool calls, and tool results for replay`() = runTest {
        val transport = FakeTransport()
        transport.enqueueResponse(sse(terminalEvent(), "[DONE]"))
        val imageModel = mistralModel(input = listOf(InputModality.TEXT, InputModality.IMAGE))

        api(transport).stream(
            imageModel,
            normalizeContext(
                Context(
                    messages = listOf(
                        AssistantMessage(
                            content = listOf(
                                ThinkingContent("reason"),
                                TextContent("answer"),
                                ToolCall(
                                    "abc123456",
                                    "lookup",
                                    buildJsonObject {
                                        put("query", "pi")
                                    }
                                )
                            ),
                            api = model.api,
                            provider = model.provider,
                            model = model.id,
                            stopReason = StopReason.TOOL_USE
                        ),
                        ToolResultMessage(
                            toolCallId = "abc123456",
                            toolName = "lookup",
                            content = listOf(
                                TextContent("found"),
                                ImageContent("aGVsbG8=", "image/png")
                            )
                        )
                    )
                )
            ),
            MistralOptions(apiKey = "test")
        ).toList()

        val wire = Json.parseToJsonElement(
            transport.requests.single().body.decodeToString()
        ).jsonObject
        assertEquals(
            """[{"role":"assistant","prefix":false,"content":[""" +
                """{"type":"thinking","thinking":[{"type":"text","text":"reason"}]},""" +
                """{"type":"text","text":"answer"}],""" +
                """"tool_calls":[{"id":"abc123456","type":"function",""" +
                """"function":{"name":"lookup","arguments":"{\"query\":\"pi\"}"},"index":0}]},""" +
                """{"role":"tool","tool_call_id":"abc123456","name":"lookup","content":[""" +
                """{"type":"text","text":"found"},""" +
                """{"type":"image_url","image_url":"data:image/png;base64,aGVsbG8="}]}]""",
            wire["messages"].toString()
        )
    }

    @Test
    fun `normalizes foreign tool call ids on replay`() = runTest {
        val transport = FakeTransport()
        transport.enqueueResponse(sse(terminalEvent(), "[DONE]"))

        api(transport).stream(
            model,
            normalizeContext(
                Context(
                    messages = listOf(
                        AssistantMessage(
                            content = listOf(
                                ToolCall(
                                    "resp_abc|with-pipes-and-more",
                                    "lookup",
                                    buildJsonObject {
                                        put("q", 1)
                                    }
                                )
                            ),
                            api = "openai-responses",
                            provider = "openai",
                            model = "gpt-x",
                            stopReason = StopReason.TOOL_USE
                        ),
                        ToolResultMessage(
                            toolCallId = "resp_abc|with-pipes-and-more",
                            toolName = "lookup",
                            content = listOf(TextContent("ok"))
                        )
                    )
                )
            ),
            MistralOptions(apiKey = "test")
        ).toList()

        val messages = Json.parseToJsonElement(transport.requests.single().body.decodeToString())
            .jsonObject["messages"]!!.jsonArray
        val callId = messages[0].jsonObject["tool_calls"]!!.jsonArray[0]
            .jsonObject["id"]!!.jsonPrimitive.content
        assertEquals(9, callId.length)
        assertTrue(callId.all { it.isLetterOrDigit() })
        assertEquals(callId, messages[1].jsonObject["tool_call_id"]!!.jsonPrimitive.content)
    }

    @Test
    fun `parses native thinking, text, tool calls, and cached-token usage`() = runTest {
        val transport = FakeTransport()
        transport.enqueueResponse(
            sse(
                """{"id":"response-1","choices":[{"index":0,"finish_reason":null,
                   "delta":{"content":[{"type":"thinking","thinking":[{"type":"text","text":"reason"}]}]}}]}""",
                """{"id":"response-1","choices":[{"index":0,"finish_reason":null,
                   "delta":{"content":[{"type":"text","text":"answer"}]}}]}""",
                """{"id":"response-1","choices":[{"index":0,"finish_reason":null,
                   "delta":{"tool_calls":[{"id":"abc123456","index":0,
                   "function":{"name":"lookup","arguments":"{\"query\":"}}]}}]}""",
                """{"id":"response-1","choices":[{"index":0,"finish_reason":"tool_calls",
                   "delta":{"tool_calls":[{"id":"abc123456","index":0,
                   "function":{"name":"lookup","arguments":"\"pi\"}"}}]}}],
                   "usage":{"prompt_tokens":10,"completion_tokens":4,"total_tokens":14,
                   "prompt_tokens_details":{"cached_tokens":3}}}""",
                "[DONE]"
            )
        )

        val events = api(transport)
            .stream(model, context, MistralOptions(apiKey = "test"))
            .toList()

        val done = assertIs<AssistantMessageEvent.Done>(events.last())
        val message = done.message
        assertEquals(StopReason.TOOL_USE, message.stopReason)
        assertEquals("tool_calls", message.rawStopReason)
        assertEquals("response-1", message.responseId)
        assertEquals(
            listOf(
                ThinkingContent("reason"),
                TextContent("answer"),
                ToolCall("abc123456", "lookup", buildJsonObject { put("query", "pi") })
            ),
            message.content
        )
        assertEquals(7, message.usage.input)
        assertEquals(4, message.usage.output)
        assertEquals(3, message.usage.cacheRead)
        assertEquals(0, message.usage.cacheWrite)
        assertEquals(14, message.usage.totalTokens)
        assertEquals(
            7 * 2.0 / 1_000_000 + 4 * 6.0 / 1_000_000 + 3 * 0.5 / 1_000_000,
            message.usage.cost.total
        )

        // The open text block closes when the tool call starts; toolcall_end comes last.
        val kinds = events.drop(1).dropLast(1).map { it::class.simpleName }
        assertEquals(
            listOf(
                "ThinkingStart", "ThinkingDelta", "ThinkingEnd",
                "TextStart", "TextDelta", "TextEnd",
                "ToolCallStart", "ToolCallDelta", "ToolCallDelta", "ToolCallEnd"
            ),
            kinds
        )
    }

    @Test
    fun `indexed tool call chunks merge even when later fragments carry no id (pi 6c87d9a02, #8387)`() =
        runTest {
            // #8387 gateway shape: only the first indexed chunk carries the id;
            // continuation chunks carry index alone.
            val transport = FakeTransport()
            transport.enqueueResponse(
                sse(
                    """{"id":"response-1","choices":[{"index":0,"finish_reason":null,
                   "delta":{"tool_calls":[{"id":"abc123456","index":0,
                   "function":{"name":"lookup","arguments":"{\"query\":"}}]}}]}""",
                    """{"id":"response-1","choices":[{"index":0,"finish_reason":null,
                   "delta":{"tool_calls":[{"index":0,
                   "function":{"name":"","arguments":"\"pi\"}"}}]}}]}""",
                    terminalEvent(finishReason = "tool_calls")
                )
            )

            val events = api(transport)
                .stream(model, context, MistralOptions(apiKey = "test"))
                .toList()

            val done = assertIs<AssistantMessageEvent.Done>(events.last())
            assertEquals(
                listOf(ToolCall("abc123456", "lookup", buildJsonObject { put("query", "pi") })),
                done.message.content
            )
            // One tool block: exactly one start and one end event.
            assertEquals(1, events.count { it is AssistantMessageEvent.ToolCallStart })
            assertEquals(1, events.count { it is AssistantMessageEvent.ToolCallEnd })
        }

    @Test
    fun `tool argument boundary snapshots expose partial arguments across deltas`() = runTest {
        val transport = FakeTransport()
        transport.enqueueResponse(
            sse(
                """{"id":"response-1","choices":[{"index":0,"finish_reason":null,
                   "delta":{"tool_calls":[{"id":"abc123456","index":0,
                   "function":{"name":"lookup","arguments":"{\"query\":\"p"}}]}}]}""",
                """{"id":"response-1","choices":[{"index":0,"finish_reason":null,
                   "delta":{"tool_calls":[{"id":"def123456","index":1,
                   "function":{"name":"other","arguments":"{}"}}]}}]}""",
                """{"id":"response-1","choices":[{"index":0,"finish_reason":null,
                   "delta":{"tool_calls":[{"id":"abc123456","index":0,
                   "function":{"name":"lookup","arguments":"i\"}"}}]}}]}""",
                terminalEvent(finishReason = "tool_calls")
            )
        )

        val events = api(transport)
            .stream(model, context, MistralOptions(apiKey = "test"))
            .toList()

        // The second call's start is a boundary snapshot of the first
        // call's arguments streamed so far.
        val starts = events.filterIsInstance<AssistantMessageEvent.ToolCallStart>()
        assertEquals(
            buildJsonObject { put("query", "p") },
            assertIs<ToolCall>(starts[1].partial.content[0]).arguments
        )
        assertEquals(
            JsonObject(emptyMap()),
            assertIs<ToolCall>(starts[1].partial.content[1]).arguments
        )
        val end = events.filterIsInstance<AssistantMessageEvent.ToolCallEnd>()
            .single { it.contentIndex == 0 }
        assertEquals(
            buildJsonObject { put("query", "pi") },
            assertIs<ToolCall>(end.partial.content[0]).arguments
        )
        val done = assertIs<AssistantMessageEvent.Done>(events.last())
        assertEquals(
            listOf(
                ToolCall("abc123456", "lookup", buildJsonObject { put("query", "pi") }),
                ToolCall("def123456", "other", JsonObject(emptyMap()))
            ),
            done.message.content
        )
    }

    @Test
    fun `indexed chunks sharing an id stay distinct tool calls`() = runTest {
        // pi keys by `toolCall.index ?? callId`, so the index dominates: a
        // shared id across two indexes is two tool calls.
        val transport = FakeTransport()
        transport.enqueueResponse(
            sse(
                """{"id":"response-1","choices":[{"index":0,"finish_reason":null,
                   "delta":{"tool_calls":[{"id":"shared1","index":0,
                   "function":{"name":"lookup","arguments":"{\"q\":"}}]}}]}""",
                """{"id":"response-1","choices":[{"index":0,"finish_reason":"tool_calls",
                   "delta":{"tool_calls":[{"id":"shared1","index":1,
                   "function":{"name":"lookup","arguments":"\"x\""}}]}}]}""",
                terminalEvent(finishReason = "tool_calls")
            )
        )

        val events = api(transport)
            .stream(model, context, MistralOptions(apiKey = "test"))
            .toList()

        val done = assertIs<AssistantMessageEvent.Done>(events.last())
        val toolCalls = done.message.content.filterIsInstance<ToolCall>()
        assertEquals(listOf("shared1", "shared1"), toolCalls.map { it.id })
        // Both final argument texts are malformed, so neither keeps a parsed prefix.
        assertTrue(toolCalls.all { it.arguments == JsonObject(emptyMap()) })
        assertTrue(toolCalls.all { it.argumentsError != null })
    }

    @Test
    fun `parses plain string content deltas`() = runTest {
        val transport = FakeTransport()
        transport.enqueueResponse(
            sse(
                """{"id":"response-bytewise","choices":[{"index":0,"finish_reason":"stop",
                   "delta":{"content":"héllo 🌍"}}],
                   "usage":{"prompt_tokens":1,"completion_tokens":2,"total_tokens":3}}""",
                "[DONE]"
            )
        )
        val done = api(transport)
            .stream(model, context, MistralOptions(apiKey = "test"))
            .toList()
            .last()
        assertIs<AssistantMessageEvent.Done>(done)
        assertEquals(listOf(TextContent("héllo 🌍")), done.message.content)
    }

    @Test
    fun `honors case-insensitive header overrides and explicit affinity suppression`() = runTest {
        val transport = FakeTransport()
        transport.enqueueResponse(sse(terminalEvent(), "[DONE]"))
        val headerModel = model.copy(
            headers = mapOf(
                "Authorization" to "Bearer model-key",
                "X-Affinity" to "model-affinity"
            )
        )

        api(transport).stream(
            headerModel,
            context,
            MistralOptions(
                apiKey = "request-key",
                sessionId = "automatic-affinity",
                headers = mapOf(
                    "authorization" to null,
                    "x-affinity" to null,
                    "User-Agent" to "custom-agent"
                )
            )
        ).toList()

        val headers = transport.requests.single().headers
        assertNull(transport.requests.single().bearerToken)
        assertFalse(headers.keys.any { it.lowercase() == "authorization" })
        assertFalse(headers.keys.any { it.lowercase() == "x-affinity" })
        assertEquals("custom-agent", headers["User-Agent"])
    }

    @Test
    fun `applies the request timeout while waiting for response headers`() = runTest {
        for (timeoutMs in listOf(0L, 5L)) {
            val transport = FakeTransport()
            transport.outcomes.add { awaitCancellation() }
            val error = api(transport)
                .stream(model, context, MistralOptions(apiKey = "test", timeoutMs = timeoutMs))
                .toList()
                .single()
            val errorEvent = assertIs<AssistantMessageEvent.Error>(error)
            assertEquals(StopReason.ERROR, errorEvent.error.stopReason)
            assertEquals(
                "Mistral response headers timed out after ${timeoutMs}ms",
                errorEvent.error.errorMessage
            )
        }
    }

    @Test
    fun `uses the header deadline for both success and error responses with slow bodies`() =
        runBlocking {
            MockWebServer().use { server ->
                val sse = terminalEvent().lineSequence().joinToString("\n") { "data: $it" }
                server.enqueue(
                    MockResponse().setBody("$sse\n\ndata: [DONE]\n\n")
                        .setBodyDelay(750, TimeUnit.MILLISECONDS)
                )
                server.enqueue(
                    MockResponse().setResponseCode(401).setBody("denied")
                        .setBodyDelay(750, TimeUnit.MILLISECONDS)
                )
                val api = MistralConversationsApi(OkHttpTransport())
                val local = model.copy(baseUrl = server.url("/").toString())
                val statuses = mutableListOf<Int>()
                val options = MistralOptions(
                    apiKey = "test",
                    timeoutMs = 500,
                    onResponse = { response, _ -> statuses.add(response.status) }
                )
                val success = withTimeout(3_000) { api.stream(local, context, options).toList() }
                assertIs<AssistantMessageEvent.Done>(success.last())
                val failure = withTimeout(3_000) { api.stream(local, context, options).toList() }
                val error = assertIs<AssistantMessageEvent.Error>(failure.single())
                assertEquals("Mistral API error (401): denied", error.error.errorMessage)
                assertEquals(listOf(200, 401), statuses)
            }
        }

    @Test
    fun `error body read timeout surfaces terminated without an HTTP error or retry`() =
        runBlocking {
            MockWebServer().use { server ->
                server.enqueue(
                    MockResponse().setResponseCode(503).setBody("unavailable")
                        .setBodyDelay(750, TimeUnit.MILLISECONDS)
                )
                val client = OkHttpClient.Builder().readTimeout(200, TimeUnit.MILLISECONDS).build()
                val api = MistralConversationsApi(OkHttpTransport(client))
                val statuses = mutableListOf<Int>()
                val events = withTimeout(3_000) {
                    api.stream(
                        model.copy(baseUrl = server.url("/").toString()),
                        context,
                        MistralOptions(
                            apiKey = "test",
                            maxRetries = 1,
                            onResponse = { response, _ -> statuses.add(response.status) }
                        )
                    ).toList()
                }
                val error = assertIs<AssistantMessageEvent.Error>(events.single())
                assertEquals("terminated", error.error.errorMessage)
                assertEquals(listOf(503), statuses)
                assertEquals(1, server.requestCount)
            }
        }

    @Test
    fun `does not abort an active stream that lasts longer than the request timeout`() = runTest {
        val transport = FakeTransport()
        transport.outcomes.add {
            val events = flow {
                repeat(5) {
                    emit(
                        SseEvent(
                            """{"choices":[{"index":0,"delta":{"content":[{"type":"thinking","thinking":[{"type":"text","text":"x"}]}]}}]}"""
                        )
                    )
                    delay(10)
                }
                emit(SseEvent(terminalEvent()))
                emit(SseEvent("[DONE]"))
            }
            TransportResponse(
                status = 200,
                headers = mapOf("content-type" to listOf("text/event-stream")),
                events = events
            )
        }

        val done = api(transport)
            .stream(model, context, MistralOptions(apiKey = "test", timeoutMs = 20))
            .toList()
            .last()
        val doneEvent = assertIs<AssistantMessageEvent.Done>(done)
        assertEquals(StopReason.STOP, doneEvent.reason)
        assertEquals(listOf(ThinkingContent("xxxxx")), doneEvent.message.content)
    }

    @Test
    fun `retryable failures are not retried even with maxRetries greater than zero`() = runTest {
        val transport = FakeTransport()
        transport.outcomes.add {
            throw NetworkException(java.io.IOException("connection reset"), "fetch failed")
        }
        val error = api(transport)
            .stream(model, context, MistralOptions(apiKey = "test", maxRetries = 3))
            .toList()
            .last()
        // pi streams via a raw fetch with no retry wrapper.
        assertIs<AssistantMessageEvent.Error>(error)
        assertEquals(1, transport.requests.size)
    }

    @Test
    fun `ignores empty content deltas`() = runTest {
        val transport = FakeTransport()
        val thinking = { text: String ->
            """{"type":"thinking","thinking":[{"type":"text","text":"$text"}]}"""
        }
        val toolCall = { args: String, first: Boolean ->
            val id = if (first) """"id":"abc123456",""" else ""
            val name = if (first) "read" else ""
            val arguments = JsonPrimitive(args).toString()
            """{"index":0,$id"function":{"name":"$name","arguments":$arguments}}"""
        }
        val deltas = listOf(
            """{"content":""}""",
            """{"content":[${thinking("first part,")}]}""",
            """{"content":""}""",
            """{"content":[{"type":"text","text":""}]}""",
            """{"content":[${thinking(" second part.")},{"type":"text","text":"Reading."}]}""",
            """{"content":"","tool_calls":[${toolCall("", true)}]}""",
            """{"content":"","tool_calls":[${toolCall("{\"path\":", false)}]}""",
            """{"content":"","tool_calls":[${toolCall("\"a.txt\"}", false)}]}""",
            """{"content":""}"""
        )
        val events = deltas.mapIndexed { i, delta ->
            val finish = if (i == deltas.size - 1) "\"tool_calls\"" else "null"
            """{"id":"response-1","model":"${model.id}","choices":[{"index":0,"finish_reason":$finish,"delta":$delta}]}"""
        }
        transport.enqueueResponse(events + "[DONE]")

        val done = api(transport)
            .stream(model, context, MistralOptions(apiKey = "test"))
            .toList()
            .last()
        val message = assertIs<AssistantMessageEvent.Done>(done).message

        assertEquals(
            listOf(
                ThinkingContent("first part, second part."),
                TextContent("Reading."),
                ToolCall("abc123456", "read", buildJsonObject { put("path", "a.txt") })
            ),
            message.content
        )
    }

    @Test
    fun `preserves HTTP status and response bodies in errors`() = runTest {
        val transport = FakeTransport()
        transport.enqueueError(403, """{"message":"blocked by gateway"}""")
        val error = api(transport)
            .stream(model, context, MistralOptions(apiKey = "test"))
            .toList()
            .last()
        val errorEvent = assertIs<AssistantMessageEvent.Error>(error)
        assertEquals(StopReason.ERROR, errorEvent.error.stopReason)
        assertEquals(
            """Mistral API error (403): {"message":"blocked by gateway"}""",
            errorEvent.error.errorMessage
        )
    }

    @Test
    fun `missing api key fails without emitting a start event`() = runTest {
        val transport = FakeTransport()
        val events = api(transport)
            .stream(model, context, MistralOptions())
            .toList()
        val error = assertIs<AssistantMessageEvent.Error>(events.single())
        assertEquals("No API key for provider: mistral", error.error.errorMessage)
    }

    @Test
    fun `missing finish reason is an error`() = runTest {
        val transport = FakeTransport()
        transport.enqueueResponse(
            sse(
                """{"id":"r","choices":[{"index":0,"finish_reason":null,"delta":{"content":"hi"}}]}""",
                "[DONE]"
            )
        )
        val error = api(transport)
            .stream(model, context, MistralOptions(apiKey = "test"))
            .toList()
            .last()
        assertIs<AssistantMessageEvent.Error>(error)
        assertEquals("Mistral stream ended without a finish reason", error.error.errorMessage)
    }

    @Test
    fun `empty finish reason is absent like pi truthiness`() = runTest {
        // pi guards with `if (choice.finish_reason)`: "" is falsy, so the
        // raw-stop-reason mapping never sees it and the stream ends pending.
        val transport = FakeTransport()
        transport.enqueueResponse(
            sse(
                """{"id":"r","choices":[{"index":0,"finish_reason":"","delta":{"content":"hi"}}]}""",
                "[DONE]"
            )
        )
        val error = api(transport)
            .stream(model, context, MistralOptions(apiKey = "test"))
            .toList()
            .last()
        assertIs<AssistantMessageEvent.Error>(error)
        assertEquals("Mistral stream ended without a finish reason", error.error.errorMessage)
        assertNull(error.error.rawStopReason)
    }

    @Test
    fun `streamed text and thinking deltas are surrogate sanitized`() = runTest {
        // pi applies sanitizeSurrogates to every streamed delta before
        // appending: lone surrogates vanish, valid pairs survive, and a
        // thinking delta reduced to nothing opens no block at all.
        val transport = FakeTransport()
        transport.enqueueResponse(
            sse(
                """{"id":"r","choices":[{"index":0,"finish_reason":null,
                   "delta":{"content":"a\uD800b"}}]}""",
                """{"id":"r","choices":[{"index":0,"finish_reason":null,
                   "delta":{"content":[{"type":"thinking","thinking":[{"type":"text","text":"\uD83D"}]}]}}]}""",
                """{"id":"r","choices":[{"index":0,"finish_reason":null,
                   "delta":{"content":[{"type":"text","text":"ok\uD83D\uDE00"}]}}]}""",
                terminalEvent(),
                "[DONE]"
            )
        )
        val events = api(transport)
            .stream(model, context, MistralOptions(apiKey = "test"))
            .toList()
        val done = assertIs<AssistantMessageEvent.Done>(events.last())
        // The thinking delta sanitized to nothing, so it neither opens a
        // block nor breaks the open text one.
        assertEquals(listOf(TextContent("abok\uD83D\uDE00")), done.message.content)
        assertTrue(events.none { it is AssistantMessageEvent.ThinkingStart })
    }

    @Test
    fun `bodyless http errors use the status line reason`() = runTest {
        val transport = FakeTransport()
        transport.enqueueError(401, "", statusText = "Unauthorized")
        val error = api(transport)
            .stream(model, context, MistralOptions(apiKey = "test"))
            .toList()
            .last()
        val errorEvent = assertIs<AssistantMessageEvent.Error>(error)
        assertEquals(StopReason.ERROR, errorEvent.error.stopReason)
        assertEquals("Mistral API error (401): Unauthorized", errorEvent.error.errorMessage)
    }

    @Test
    fun `timeout expiry does not cut off an active body`() = runTest {
        // The request deadline covers only response headers; body stalls are
        // left to the HTTP client idle timeout.
        val transport = FakeTransport()
        transport.enqueueHangingResponse(
            """{"id":"r","choices":[{"index":0,"finish_reason":null,
               "delta":{"content":"partial"}}]}""",
            terminalEvent(),
            "[DONE]"
        )
        val events = api(transport)
            .stream(model, context, MistralOptions(apiKey = "test", timeoutMs = 5))
            .toList()
        val done = assertIs<AssistantMessageEvent.Done>(events.last())
        assertEquals(listOf(TextContent("partial")), done.message.content)
    }

    @Test
    fun `done marker stops consuming the body`() = runTest {
        val transport = FakeTransport()
        // The body never ends server-side: if the adapter kept draining after
        // [DONE] the exchange timeout would surface as an error event instead.
        transport.enqueueHangingResponse(terminalEvent(), "[DONE]")
        val events = api(transport)
            .stream(model, context, MistralOptions(apiKey = "test"))
            .toList()
        val done = assertIs<AssistantMessageEvent.Done>(events.last())
        assertEquals(StopReason.STOP, done.reason)
        assertTrue(
            transport.cancelled.value,
            "event collection should be cancelled after [DONE]"
        )
    }

    @Test
    fun `preserves raw finish reasons for successful stops`() = runTest {
        val transport = FakeTransport()
        transport.enqueueResponse(sse(terminalEvent("stop"), "[DONE]"))
        val done = api(transport)
            .stream(model, context, MistralOptions(apiKey = "test"))
            .toList()
            .last()
        assertIs<AssistantMessageEvent.Done>(done)
        assertEquals(StopReason.STOP, done.reason)
        assertEquals("stop", done.message.rawStopReason)
        assertNull(done.message.errorMessage)
    }

    @Test
    fun `preserves raw finish reasons for provider error stops`() = runTest {
        for ((reason, message) in listOf(
            "error" to "Provider stopped with: error",
            "unmapped_error" to "Provider stopped with: unmapped_error"
        )) {
            val transport = FakeTransport()
            transport.enqueueResponse(sse(terminalEvent(reason), "[DONE]"))
            val error = api(transport)
                .stream(model, context, MistralOptions(apiKey = "test"))
                .toList()
                .last()
            val errorEvent = assertIs<AssistantMessageEvent.Error>(error)
            assertEquals(StopReason.ERROR, errorEvent.error.stopReason)
            assertEquals(reason, errorEvent.error.rawStopReason)
            assertEquals(message, errorEvent.error.errorMessage)
        }
    }

    @Test
    fun `ignores empty SSE payloads`() = runTest {
        val transport = FakeTransport()
        transport.enqueueResponse(sse("", " ", terminalEvent("stop"), "[DONE]"))
        val events = api(transport)
            .stream(model, context, MistralOptions(apiKey = "test"))
            .toList()
        assertIs<AssistantMessageEvent.Done>(events.last())
    }

    @Test
    fun `maps length and model_length to LENGTH`() = runTest {
        for (reason in listOf("length", "model_length")) {
            val transport = FakeTransport()
            transport.enqueueResponse(sse(terminalEvent(reason), "[DONE]"))
            val done = api(transport)
                .stream(model, context, MistralOptions(apiKey = "test"))
                .toList()
                .last()
            assertIs<AssistantMessageEvent.Done>(done)
            assertEquals(StopReason.LENGTH, done.reason)
        }
    }

    @Test
    fun `streamSimple uses reasoning_effort from the model thinking level map`() = runTest {
        val noneHighLevels = ThinkingLevelMap.of(
            ModelThinkingLevel.OFF to "none",
            ModelThinkingLevel.MINIMAL to null,
            ModelThinkingLevel.LOW to null,
            ModelThinkingLevel.MEDIUM to null,
            ModelThinkingLevel.HIGH to "high",
            ModelThinkingLevel.XHIGH to null,
            ModelThinkingLevel.MAX to null
        )
        val glm52Levels = ThinkingLevelMap.of(
            ModelThinkingLevel.OFF to "none",
            ModelThinkingLevel.MINIMAL to null,
            ModelThinkingLevel.LOW to null,
            ModelThinkingLevel.MEDIUM to null,
            ModelThinkingLevel.HIGH to "high",
            ModelThinkingLevel.XHIGH to null,
            ModelThinkingLevel.MAX to "max"
        )
        val glm53Levels = ThinkingLevelMap.of(
            ModelThinkingLevel.OFF to null,
            ModelThinkingLevel.MINIMAL to null,
            ModelThinkingLevel.LOW to "low",
            ModelThinkingLevel.MEDIUM to null,
            ModelThinkingLevel.HIGH to "high",
            ModelThinkingLevel.XHIGH to null,
            ModelThinkingLevel.MAX to "max"
        )

        val magistral = captureStreamSimplePayload(
            mistralModel(id = "magistral-medium-latest", reasoning = true),
            SimpleStreamOptions(apiKey = "test", reasoning = ThinkingLevel.MEDIUM)
        )
        assertEquals("reasoning", magistral["prompt_mode"]!!.jsonPrimitive.content)
        assertNull(magistral["reasoning_effort"])

        val magistralOff = captureStreamSimplePayload(
            mistralModel(id = "magistral-medium-latest", reasoning = true),
            SimpleStreamOptions(apiKey = "test")
        )
        assertNull(magistralOff["prompt_mode"])
        assertNull(magistralOff["reasoning_effort"])

        for ((id, map) in listOf(
            "mistral-small-2603" to noneHighLevels,
            "mistral-medium-latest" to noneHighLevels,
            "zai-glm-5-2" to glm52Levels
        )) {
            val high = captureStreamSimplePayload(
                mistralModel(id = id, reasoning = true, thinkingLevelMap = map),
                SimpleStreamOptions(apiKey = "test", reasoning = ThinkingLevel.HIGH)
            )
            assertEquals("high", high["reasoning_effort"]!!.jsonPrimitive.content)
            assertNull(high["prompt_mode"])

            val low = captureStreamSimplePayload(
                mistralModel(id = id, reasoning = true, thinkingLevelMap = map),
                SimpleStreamOptions(apiKey = "test", reasoning = ThinkingLevel.LOW)
            )
            assertEquals("high", low["reasoning_effort"]!!.jsonPrimitive.content)

            val off = captureStreamSimplePayload(
                mistralModel(id = id, reasoning = true, thinkingLevelMap = map),
                SimpleStreamOptions(apiKey = "test")
            )
            assertEquals("none", off["reasoning_effort"]!!.jsonPrimitive.content)
            assertNull(off["prompt_mode"])
        }

        val glm52Max = captureStreamSimplePayload(
            mistralModel(id = "zai-glm-5-2", reasoning = true, thinkingLevelMap = glm52Levels),
            SimpleStreamOptions(apiKey = "test", reasoning = ThinkingLevel.MAX)
        )
        assertEquals("max", glm52Max["reasoning_effort"]!!.jsonPrimitive.content)

        for (level in listOf(ThinkingLevel.LOW, ThinkingLevel.HIGH, ThinkingLevel.MAX)) {
            val payload = captureStreamSimplePayload(
                mistralModel(id = "zai-glm-5-3", reasoning = true, thinkingLevelMap = glm53Levels),
                SimpleStreamOptions(apiKey = "test", reasoning = level)
            )
            assertEquals(
                level.name.lowercase(),
                payload["reasoning_effort"]!!.jsonPrimitive.content
            )
            assertNull(payload["prompt_mode"])
        }
        val glm53Medium = captureStreamSimplePayload(
            mistralModel(id = "zai-glm-5-3", reasoning = true, thinkingLevelMap = glm53Levels),
            SimpleStreamOptions(apiKey = "test", reasoning = ThinkingLevel.MEDIUM)
        )
        assertEquals("high", glm53Medium["reasoning_effort"]!!.jsonPrimitive.content)

        val nonReasoning = captureStreamSimplePayload(
            mistralModel(id = "mistral-medium-2505", reasoning = false),
            SimpleStreamOptions(apiKey = "test", reasoning = ThinkingLevel.MEDIUM)
        )
        assertNull(nonReasoning["reasoning_effort"])
        assertNull(nonReasoning["prompt_mode"])
    }

    @Test
    fun `streamSimple uses the session id as prompt cache key`() = runTest {
        val payload = captureStreamSimplePayload(
            model,
            SimpleStreamOptions(apiKey = "test", sessionId = "session-123")
        )
        assertEquals("session-123", payload["prompt_cache_key"]!!.jsonPrimitive.content)
    }

    @Test
    fun `streamSimple omits prompt cache key when cache retention is disabled`() = runTest {
        val payload = captureStreamSimplePayload(
            model,
            SimpleStreamOptions(
                apiKey = "test",
                sessionId = "session-123",
                cacheRetention = works.resolve.pathfinder.ai.CacheRetention.NONE
            )
        )
        assertNull(payload["prompt_cache_key"])
    }

    @Test
    fun `streamSimple maps tool choice and requires an api key`() = runTest {
        val transport = FakeTransport()
        transport.enqueueResponse(sse(terminalEvent(), "[DONE]"))
        api(transport).streamSimple(
            model,
            context,
            SimpleStreamOptions(apiKey = "k", toolChoice = SimpleToolChoice.Auto)
        ).toList()
        val wire = Json.parseToJsonElement(
            transport.requests.single().body.decodeToString()
        ).jsonObject
        assertEquals("auto", wire["tool_choice"]!!.jsonPrimitive.content)

        val transport2 = FakeTransport()
        // pi throws synchronously before opening the stream.
        val thrown = kotlin.test.assertFailsWith<ProviderAuthException> {
            api(transport2).streamSimple(model, context, SimpleStreamOptions())
        }
        assertEquals("No API key for provider: mistral", thrown.message)
        assertTrue(transport2.requests.isEmpty())
    }

    @Test
    fun `non-image models replace images with in-place deduplicated placeholders`() = runTest {
        val transport = FakeTransport()
        transport.enqueueResponse(sse(terminalEvent(), "[DONE]"))
        api(transport).stream(
            mistralModel(input = listOf(InputModality.TEXT)),
            normalizeContext(
                Context(
                    messages = listOf(
                        UserMessage(
                            listOf(
                                TextContent("look"),
                                ImageContent("aGVsbG8=", "image/png"),
                                ImageContent("aGVsbG8=", "image/png"),
                                TextContent("again"),
                                ImageContent("aGVsbG8=", "image/jpeg")
                            )
                        )
                    )
                )
            ),
            MistralOptions(apiKey = "test")
        ).toList()
        val messages = Json.parseToJsonElement(transport.requests.single().body.decodeToString())
            .jsonObject["messages"]!!.jsonArray
        // pi's transformMessages inserts the omission notice in place of each
        // image run, deduplicated.
        assertEquals(
            """[{"type":"text","text":"look"},""" +
                """{"type":"text","text":"(image omitted: model does not support images)"},""" +
                """{"type":"text","text":"again"},""" +
                """{"type":"text","text":"(image omitted: model does not support images)"}]""",
            messages[0].jsonObject["content"].toString()
        )
    }

    @Test
    fun `non-image models downgrade tool result images to a placeholder line`() = runTest {
        val transport = FakeTransport()
        transport.enqueueResponse(sse(terminalEvent(), "[DONE]"))
        api(transport).stream(
            mistralModel(input = listOf(InputModality.TEXT)),
            normalizeContext(
                Context(
                    messages = listOf(
                        AssistantMessage(
                            content = listOf(
                                ToolCall("abc123456", "lookup", JsonObject(emptyMap()))
                            ),
                            api = model.api,
                            provider = model.provider,
                            model = model.id,
                            stopReason = StopReason.TOOL_USE
                        ),
                        ToolResultMessage(
                            toolCallId = "abc123456",
                            toolName = "lookup",
                            content = listOf(
                                TextContent("found"),
                                ImageContent("aGVsbG8=", "image/png")
                            )
                        ),
                        UserMessage.ofText("thanks")
                    )
                )
            ),
            MistralOptions(apiKey = "test")
        ).toList()
        val messages = Json.parseToJsonElement(transport.requests.single().body.decodeToString())
            .jsonObject["messages"]!!.jsonArray
        // pi's transformMessages replaces the image with the non-vision tool
        // placeholder, which buildToolResultText joins into the tool text.
        assertEquals(
            "found\n(tool image omitted: model does not support images)",
            messages[1].jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!
                .jsonPrimitive.content
        )
    }

    @Test
    fun `orphaned tool calls get synthetic error results and errored turns are skipped`() =
        runTest {
            val transport = FakeTransport()
            transport.enqueueResponse(sse(terminalEvent(), "[DONE]"))
            api(transport).stream(
                model,
                normalizeContext(
                    Context(
                        messages = listOf(
                            AssistantMessage(
                                content = listOf(
                                    TextContent("partial"),
                                    ToolCall("abc123456", "lookup", JsonObject(emptyMap()))
                                ),
                                api = "openai-responses",
                                provider = "openai",
                                model = "gpt-x",
                                stopReason = StopReason.ERROR,
                                errorMessage = "boom"
                            ),
                            AssistantMessage(
                                content = listOf(
                                    TextContent("will call"),
                                    ToolCall(
                                        "resp_orphan|with-pipes",
                                        "lookup",
                                        JsonObject(emptyMap())
                                    )
                                ),
                                api = "openai-responses",
                                provider = "openai",
                                model = "gpt-x",
                                stopReason = StopReason.TOOL_USE
                            ),
                            UserMessage.ofText("interrupted")
                        )
                    )
                ),
                MistralOptions(apiKey = "test")
            ).toList()
            val messages = Json.parseToJsonElement(
                transport.requests.single().body.decodeToString()
            )
                .jsonObject["messages"]!!.jsonArray
            assertEquals(3, messages.size)
            assertEquals("assistant", messages[0].jsonObject["role"]!!.jsonPrimitive.content)
            val callId = messages[0].jsonObject["tool_calls"]!!.jsonArray[0]
                .jsonObject["id"]!!.jsonPrimitive.content
            assertEquals(9, callId.length)
            assertTrue(callId.all { it.isLetterOrDigit() })
            assertEquals("tool", messages[1].jsonObject["role"]!!.jsonPrimitive.content)
            assertEquals(callId, messages[1].jsonObject["tool_call_id"]!!.jsonPrimitive.content)
            assertEquals(
                "[tool error] No result provided",
                messages[1].jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!
                    .jsonPrimitive.content
            )
            assertEquals("user", messages[2].jsonObject["role"]!!.jsonPrimitive.content)
        }

    @Test
    fun `cross-model thinking is dropped on replay`() = runTest {
        val transport = FakeTransport()
        transport.enqueueResponse(sse(terminalEvent(), "[DONE]"))
        api(transport).stream(
            model,
            normalizeContext(
                Context(
                    messages = listOf(
                        AssistantMessage(
                            content = listOf(
                                ThinkingContent("deep thought", thinkingSignature = "sig"),
                                ThinkingContent("redacted", redacted = true),
                                TextContent("answer")
                            ),
                            api = "anthropic-messages",
                            provider = "anthropic",
                            model = "claude-x",
                            stopReason = StopReason.STOP
                        ),
                        UserMessage.ofText("continue")
                    )
                )
            ),
            MistralOptions(apiKey = "test")
        ).toList()
        val messages = Json.parseToJsonElement(transport.requests.single().body.decodeToString())
            .jsonObject["messages"]!!.jsonArray
        // pi's transformMessages drops thinking from other models.
        assertEquals(
            """[{"role":"assistant","prefix":false,""" +
                """"content":[{"type":"text","text":"answer"}]},""" +
                """{"role":"user","content":"continue"}]""",
            messages.toString()
        )
    }

    private fun captureStreamSimplePayload(
        streamModel: Model,
        options: SimpleStreamOptions
    ): kotlinx.serialization.json.JsonObject {
        val transport = FakeTransport()
        // The request is allowed to fail after the payload is captured.
        transport.outcomes.add {
            throw NetworkException(java.io.IOException("no route"), "fetch failed")
        }
        val result = kotlinx.coroutines.runBlocking {
            api(transport).streamSimple(streamModel, context, options).toList()
        }
        assertTrue(result.last() is AssistantMessageEvent.Error)
        assertEquals(1, transport.requests.size)
        return Json.parseToJsonElement(transport.requests.single().body.decodeToString()).jsonObject
    }
}

internal fun mistralModel(
    id: String = "mistral-large-latest",
    reasoning: Boolean = false,
    input: List<InputModality> = listOf(InputModality.TEXT),
    thinkingLevelMap: ThinkingLevelMap? = null
): Model = Model(
    id = id,
    name = id,
    api = "mistral-conversations",
    provider = "mistral",
    baseUrl = "https://api.mistral.ai",
    reasoning = reasoning,
    thinkingLevelMap = thinkingLevelMap,
    input = input,
    cost = ModelCost(input = 2.0, output = 6.0, cacheRead = 0.5),
    contextWindow = 131_000,
    maxTokens = 131_000
)
