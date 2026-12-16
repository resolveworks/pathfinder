package works.resolve.pathfinder.ai.api

import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import works.resolve.pathfinder.ai.AssistantMessage
import works.resolve.pathfinder.ai.AssistantMessageEvent
import works.resolve.pathfinder.ai.CacheRetention
import works.resolve.pathfinder.ai.ChatApi
import works.resolve.pathfinder.ai.Context
import works.resolve.pathfinder.ai.Model
import works.resolve.pathfinder.ai.ModelCost
import works.resolve.pathfinder.ai.ModelThinkingLevel
import works.resolve.pathfinder.ai.Models
import works.resolve.pathfinder.ai.OpenAiResponsesCompat
import works.resolve.pathfinder.ai.Provider
import works.resolve.pathfinder.ai.SimpleStreamOptions
import works.resolve.pathfinder.ai.StopReason
import works.resolve.pathfinder.ai.TextContent
import works.resolve.pathfinder.ai.Transport
import works.resolve.pathfinder.ai.UserMessage
import works.resolve.pathfinder.ai.cleanupSessionResources
import works.resolve.pathfinder.ai.providers.CatalogProvider
import works.resolve.pathfinder.ai.testing.FakeClock
import works.resolve.pathfinder.ai.testing.FakeTransport
import works.resolve.pathfinder.ai.testing.fixedApiKeyAuth
import works.resolve.pathfinder.ai.testing.sse
import works.resolve.pathfinder.ai.transport.WebSocketCloseException
import works.resolve.pathfinder.ai.transport.WebSocketConnection
import works.resolve.pathfinder.ai.transport.WebSocketEvent
import works.resolve.pathfinder.ai.transport.WebSocketStreamingTransport
import works.resolve.pathfinder.ai.utils.ProviderRetry
import works.resolve.pathfinder.ai.utils.normalizeContext

class OpenAICodexWebSocketStreamTest {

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

    /** Fresh session pool per test; pi resets module state between cases instead. */
    private fun cleanSlate() = OpenAICodexWebSocketSessions(FakeClock())

    private fun jwt(accountId: String): String {
        val encode: (String) -> String = { text ->
            java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(text.toByteArray())
        }
        val payload = """{"https://api.openai.com/auth":{"chatgpt_account_id":"$accountId"}}"""
        return "${encode("""{"alg":"none"}""")}.${encode(payload)}.sig"
    }

    private class FakeWebSocketConnection : WebSocketConnection {
        override val events = Channel<WebSocketEvent>(Channel.UNLIMITED)
        val sent = mutableListOf<String>()

        @Volatile
        private var open = true

        var onSend: ((String) -> Unit)? = null

        override fun send(text: String) {
            sent.add(text)
            onSend?.invoke(text)
        }

        override fun close(code: Int, reason: String) {
            open = false
        }

        override val isOpen: Boolean get() = open

        fun server(obj: JsonObject) {
            events.trySend(WebSocketEvent.Message(obj.toString()))
        }

        fun serverAll(objs: List<JsonObject>) = objs.forEach(::server)

        fun fail(message: String) {
            events.trySend(WebSocketEvent.Failure(message))
            events.close()
        }

        fun closedByServer(code: Int? = 1000, reason: String? = "done") {
            val codeText = code?.let { " $it" } ?: ""
            events.trySend(
                WebSocketEvent.Closed(
                    code,
                    reason,
                    true,
                    "WebSocket closed$codeText ${reason ?: ""}".trim()
                )
            )
            events.close()
        }
    }

    private class FakeWebSocketTransport : WebSocketStreamingTransport {
        val requests = mutableListOf<Pair<String, Map<String, String>>>()
        val connections = mutableListOf<FakeWebSocketConnection>()

        var connectError: Exception? = null

        var onConnect: ((FakeWebSocketConnection) -> Unit)? = null

        var connectStub: FakeWebSocketConnection? = null

        override suspend fun connect(
            url: String,
            headers: Map<String, String>,
            connectTimeoutMs: Long
        ): WebSocketConnection {
            requests.add(url to headers)
            connectError?.let { throw it }
            val connection = connectStub ?: FakeWebSocketConnection()
            if (connectStub == null) connections.add(connection)
            onConnect?.invoke(connection)
            return connection
        }
    }

    private fun api(
        http: FakeTransport,
        ws: WebSocketStreamingTransport,
        sessions: OpenAICodexWebSocketSessions = cleanSlate()
    ) = OpenAICodexResponsesApi(http, webSocketTransport = ws, webSocketSessions = sessions)

    private fun registeredModels(api: OpenAICodexResponsesApi) = Models(
        listOf(
            Provider(
                id = model.provider,
                name = "OpenAI Codex",
                baseUrl = model.baseUrl,
                auth = fixedApiKeyAuth(jwt("acc_test")),
                models = listOf(model),
                apiId = model.api,
                api = api
            )
        )
    )

    private fun textEvents(responseId: String, text: String = "Hello", endTurn: Boolean? = false) =
        listOf(
            buildJsonObject {
                put("type", "response.created")
                putJsonObject("response") { put("id", responseId) }
            },
            buildJsonObject {
                put("type", "response.output_item.added")
                put("output_index", 0)
                putJsonObject("item") {
                    put("type", "message")
                    put("id", "msg_1")
                    put("role", "assistant")
                    put("status", "in_progress")
                }
            },
            buildJsonObject {
                put("type", "response.output_text.delta")
                put("output_index", 0)
                put("delta", text)
            },
            buildJsonObject {
                put("type", "response.output_item.done")
                put("output_index", 0)
                putJsonObject("item") {
                    put("type", "message")
                    put("id", "msg_1")
                    put("role", "assistant")
                    put("status", "completed")
                    put(
                        "content",
                        buildJsonArray {
                            add(
                                buildJsonObject {
                                    put("type", "output_text")
                                    put("text", text)
                                }
                            )
                        }
                    )
                }
            },
            buildJsonObject {
                put("type", "response.completed")
                putJsonObject("response") {
                    put("id", responseId)
                    put("status", "completed")
                    endTurn?.let { put("end_turn", it) }
                    putJsonObject("usage") {
                        put("input_tokens", 5)
                        put("output_tokens", 3)
                        put("total_tokens", 8)
                    }
                }
            }
        )

    private fun completedOnly(responseId: String) = listOf(
        buildJsonObject {
            put("type", "response.completed")
            putJsonObject("response") {
                put("id", responseId)
                put("status", "completed")
                putJsonObject("usage") {
                    put("input_tokens", 5)
                    put("output_tokens", 3)
                    put("total_tokens", 8)
                }
            }
        }
    )

    private fun errorEvent(code: String, message: String) = buildJsonObject {
        put("type", "error")
        putJsonObject("error") {
            put("code", code)
            put("message", message)
        }
    }

    private fun frameOf(connection: FakeWebSocketConnection, index: Int = 0): JsonObject =
        responsesJson.parseToJsonElement(connection.sent[index]).jsonObject

    private fun messageOf(events: List<AssistantMessageEvent>): AssistantMessage =
        when (val last = events.last()) {
            is AssistantMessageEvent.Done -> last.message
            is AssistantMessageEvent.Error -> last.error
            else -> error("expected a terminal event, got $last")
        }

    private fun sseChunks(text: String = "Hello") = listOf(
        """{"type":"response.output_item.added","output_index":0,"item":{"type":"message","id":"msg_1","role":"assistant","status":"in_progress"}}""",
        """{"type":"response.output_text.delta","output_index":0,"delta":"$text"}""",
        """{"type":"response.done","response":{"id":"resp_sse","status":"completed","usage":{"input_tokens":10,"output_tokens":5,"total_tokens":15}}}""",
        "[DONE]"
    )

    @Test
    fun `auto transport uses websocket with cached context`() = runTest {
        val sessions = cleanSlate()
        val ws = FakeWebSocketTransport()
        val http = FakeTransport()
        ws.onConnect = { it.onSend = { _ -> it.serverAll(textEvents("resp_1")) } }
        val api = api(http, ws, sessions)

        val events = api.stream(
            model,
            normalizeContext(
                Context(
                    systemPrompt = "You are a helpful assistant.",
                    messages = listOf(UserMessage.ofText("Say hello"))
                )
            ),
            OpenAICodexResponsesOptions(
                apiKey = jwt("acc_test"),
                sessionId = "session-auto",
                transport = Transport.AUTO
            )
        ).toList()

        val done = assertIs<AssistantMessageEvent.Done>(events.last())
        assertEquals(false, done.message.endTurn)
        val connection = ws.connections.single()
        val frame = frameOf(connection)
        assertEquals("response.create", frame["type"]!!.toString().trim('"'))
        assertNull(frame["previous_response_id"])
        assertEquals("gpt-5.1-codex", frame["model"]!!.toString().trim('"'))
        val (url, headers) = ws.requests.single()
        assertEquals("wss://chatgpt.com/backend-api/codex/responses", url)
        assertEquals("session-auto", headers["session-id"])
        assertEquals("session-auto", headers["x-client-request-id"])
        assertEquals("responses_websockets=2026-02-06", headers["OpenAI-Beta"])
        assertEquals("acc_test", headers["chatgpt-account-id"])
        assertTrue(http.requests.isEmpty())
        val stats = sessions.getOpenAICodexWebSocketDebugStats("session-auto")!!
        assertEquals(1, stats.cachedContextRequests)
        assertEquals(1, stats.fullContextRequests)
    }

    private fun runtimeStack(
        http: FakeTransport,
        ws: WebSocketStreamingTransport,
        sessions: OpenAICodexWebSocketSessions
    ): ChatApi {
        val provider = CatalogProvider(
            id = model.provider,
            name = "OpenAI Codex",
            baseUrl = model.baseUrl,
            models = listOf(model)
        )
        return provider.toRuntimeProvider(
            transport = http,
            auth = fixedApiKeyAuth(jwt("acc_test")),
            retry = ProviderRetry(),
            webSocketTransport = ws,
            webSocketSessions = sessions
        ).apis.getValue(ChatApiRegistry.OPENAI_CODEX_RESPONSES)
    }

    @Test
    fun `runtime stacks with the same injected pool reuse connections and stats`() = runTest {
        val sessions = cleanSlate()
        val ws = FakeWebSocketTransport()
        val http = FakeTransport()
        var responseCount = 0
        ws.onConnect = { connection ->
            connection.onSend = { _ ->
                responseCount++
                connection.serverAll(textEvents("resp_$responseCount"))
            }
        }
        val firstContext = normalizeContext(
            Context(
                systemPrompt = "You are a helpful assistant.",
                messages = listOf(UserMessage.ofText("Say hello"))
            )
        )

        val first = messageOf(
            runtimeStack(http, ws, sessions).streamSimple(
                model,
                firstContext,
                SimpleStreamOptions(
                    apiKey = jwt("acc_test"),
                    sessionId = "shared-pool",
                    transport = Transport.WEBSOCKET_CACHED
                )
            ).toList()
        )
        val second = messageOf(
            runtimeStack(http, ws, sessions).streamSimple(
                model,
                normalizeContext(
                    Context(
                        messages =
                            firstContext.messages + first + UserMessage.ofText("Now finish")
                    )
                ),
                SimpleStreamOptions(
                    apiKey = jwt("acc_test"),
                    sessionId = "shared-pool",
                    transport = Transport.WEBSOCKET_CACHED
                )
            ).toList()
        )

        assertEquals(StopReason.STOP, second.stopReason)
        assertEquals(1, ws.connections.size)
        val stats = sessions.getOpenAICodexWebSocketDebugStats("shared-pool")!!
        assertEquals(2, stats.requests)
        assertEquals(1, stats.connectionsCreated)
        assertEquals(1, stats.connectionsReused)
    }

    @Test
    fun `runtime stacks with separately injected pools stay isolated`() = runTest {
        val firstPool = cleanSlate()
        val secondPool = cleanSlate()
        val ws = FakeWebSocketTransport()
        val http = FakeTransport()
        var responseCount = 0
        ws.onConnect = { connection ->
            connection.onSend = { _ ->
                responseCount++
                connection.serverAll(textEvents("resp_$responseCount"))
            }
        }
        val context = normalizeContext(
            Context(messages = listOf(UserMessage.ofText("Say hello")))
        )
        val options = SimpleStreamOptions(
            apiKey = jwt("acc_test"),
            sessionId = "isolated-pool",
            transport = Transport.WEBSOCKET_CACHED
        )

        runtimeStack(http, ws, firstPool).streamSimple(model, context, options).toList()
        runtimeStack(http, ws, secondPool).streamSimple(model, context, options).toList()

        assertEquals(2, ws.connections.size)
        val firstStats = firstPool.getOpenAICodexWebSocketDebugStats("isolated-pool")!!
        assertEquals(1, firstStats.connectionsCreated)
        assertEquals(0, firstStats.connectionsReused)
        val secondStats = secondPool.getOpenAICodexWebSocketDebugStats("isolated-pool")!!
        assertEquals(1, secondStats.connectionsCreated)
        assertEquals(0, secondStats.connectionsReused)
    }

    @Test
    fun `second request sends previous_response_id and the input delta only`() = runTest {
        val sessions = cleanSlate()
        val ws = FakeWebSocketTransport()
        val http = FakeTransport()
        val api = api(http, ws, sessions)

        val firstContext = normalizeContext(
            Context(
                systemPrompt = "You are a helpful assistant.",
                messages = listOf(UserMessage.ofText("Say hello"))
            )
        )
        var responseCount = 0
        ws.onConnect = { connection ->
            connection.onSend = { _ ->
                responseCount++
                connection.serverAll(textEvents("resp_$responseCount"))
            }
        }

        val firstEvents = api.stream(
            model,
            firstContext,
            OpenAICodexResponsesOptions(
                apiKey = jwt("a"),
                sessionId = "session-1",
                transport = Transport.WEBSOCKET_CACHED
            )
        ).toList()
        val first = messageOf(firstEvents)
        assertEquals(StopReason.STOP, first.stopReason)

        val secondContext = normalizeContext(
            Context(messages = firstContext.messages + first + UserMessage.ofText("Now finish"))
        )
        val secondEvents = api.stream(
            model,
            secondContext,
            OpenAICodexResponsesOptions(
                apiKey = jwt("a"),
                sessionId = "session-1",
                transport = Transport.WEBSOCKET_CACHED
            )
        ).toList()
        val second = messageOf(secondEvents)
        assertEquals(StopReason.STOP, second.stopReason)

        assertEquals(1, ws.connections.size)
        val connection = ws.connections[0]
        assertEquals(2, connection.sent.size)
        val firstFrame = frameOf(connection, 0)
        assertNull(firstFrame["previous_response_id"])
        val secondFrame = frameOf(connection, 1)
        assertEquals("resp_1", secondFrame["previous_response_id"]!!.toString().trim('"'))
        assertEquals(
            buildJsonArray {
                add(
                    buildJsonObject {
                        put("role", "user")
                        put(
                            "content",
                            buildJsonArray {
                                add(
                                    buildJsonObject {
                                        put("type", "input_text")
                                        put("text", "Now finish")
                                    }
                                )
                            }
                        )
                    }
                )
            },
            secondFrame["input"]
        )
        val stats = sessions.getOpenAICodexWebSocketDebugStats("session-1")!!
        assertEquals(2, stats.requests)
        assertEquals(1, stats.connectionsCreated)
        assertEquals(1, stats.connectionsReused)
        assertEquals(2, stats.cachedContextRequests)
        assertEquals(0, stats.storeTrueRequests)
        assertEquals(1, stats.fullContextRequests)
        assertEquals(1, stats.deltaRequests)
        assertEquals(1, stats.lastDeltaInputItems)
        assertEquals("resp_1", stats.lastPreviousResponseId)
    }

    @Test
    fun `keeps websocket continuation across effort and token limit changes`() = runTest {
        val sessions = cleanSlate()
        val ws = FakeWebSocketTransport()
        val http = FakeTransport()
        val api = api(http, ws, sessions)
        val effortModel = model.copy(
            responsesCompat = OpenAiResponsesCompat(supportsMidConvoEffort = true)
        )
        var responseCount = 0
        ws.onConnect = { connection ->
            connection.onSend = { _ -> connection.serverAll(textEvents("resp_${++responseCount}")) }
        }
        var messages = normalizeContext(
            Context(systemPrompt = "Be terse.", messages = emptyList())
        ).messages
        val efforts =
            listOf(
                ModelThinkingLevel.HIGH,
                ModelThinkingLevel.LOW,
                ModelThinkingLevel.LOW,
                ModelThinkingLevel.OFF
            )
        val limits = listOf(400, 300, 200, 100)
        for ((i, effort) in efforts.withIndex()) {
            messages = messages + UserMessage.ofText("Question ${i + 1}")
            val events = api.stream(
                effortModel,
                normalizeContext(Context(messages = messages)),
                OpenAICodexResponsesOptions(
                    apiKey = jwt("a"),
                    sessionId = "effort-changes",
                    transport = Transport.WEBSOCKET_CACHED,
                    reasoningEffort = effort,
                    maxTokens = limits[i]
                )
            ).toList()
            val reply = assertIs<AssistantMessageEvent.Done>(events.last()).message
            assertEquals(
                if (effort ==
                    ModelThinkingLevel.OFF
                ) {
                    "none"
                } else {
                    effort.name.lowercase()
                },
                reply.providerThinkingLevel
            )
            messages = messages + reply
        }

        val connection = ws.connections.single()
        val frames = efforts.indices.map { frameOf(connection, it) }
        val input = frames.map { it["input"]!!.jsonArray }
        assertEquals(listOf(2, 2, 1, 2), input.map { it.size })
        assertEquals(
            listOf(null, "resp_1", "resp_2", "resp_3"),
            frames.map {
                it["previous_response_id"]?.jsonPrimitive?.content
            }
        )
        assertEquals(
            limits.map(Int::toString),
            frames.map {
                it["max_output_tokens"]!!.jsonPrimitive.content
            }
        )
        assertEquals(
            List(4) {
                "high"
            },
            frames.map { it["reasoning"]!!.jsonObject["effort"]!!.jsonPrimitive.content }
        )
        val lowUpdate = responsesJson.parseToJsonElement(
            """{"type":"configuration_update","reasoning":{"effort":"low"}}"""
        )
        val offUpdate = responsesJson.parseToJsonElement(
            """{"type":"configuration_update","reasoning":{"effort":"none"}}"""
        )
        assertEquals(lowUpdate, input[1].last())
        assertEquals(offUpdate, input[3].last())
        sessions.closeOpenAICodexWebSocketSessions()
    }

    @Test
    fun `cached websockets are scoped to the authenticated account`() = runTest {
        val sessions = cleanSlate()
        val ws = FakeWebSocketTransport()
        val http = FakeTransport()
        val api = api(http, ws, sessions)
        var responseId = 0
        ws.onConnect = { connection ->
            connection.onSend = { _ ->
                responseId++
                connection.serverAll(completedOnly("resp_$responseId"))
            }
        }
        val context = normalizeContext(Context(systemPrompt = "", messages = emptyList()))

        suspend fun runOnce(key: String) {
            api.stream(
                model,
                context,
                OpenAICodexResponsesOptions(
                    apiKey = key,
                    sessionId = "shared-session",
                    transport = Transport.WEBSOCKET_CACHED
                )
            ).toList()
        }
        runOnce(jwt("account-a"))
        runOnce(jwt("account-b"))
        runOnce(jwt("account-a"))

        assertEquals(2, ws.connections.size)
        assertEquals(
            listOf("account-a", "account-b"),
            ws.requests.map { it.second["chatgpt-account-id"]!! }
        )
        assertEquals(
            listOf("Bearer ${jwt("account-a")}", "Bearer ${jwt("account-b")}"),
            ws.requests.map { it.second["Authorization"]!! }
        )
        assertTrue(http.requests.isEmpty())
        val stats = sessions.getOpenAICodexWebSocketDebugStats("shared-session")!!
        assertEquals(2, stats.connectionsCreated)
        assertEquals(1, stats.connectionsReused)
    }

    @Test
    fun `closes one-shot websockets when cacheRetention is none`() = runTest {
        val sessions = cleanSlate()
        val ws = FakeWebSocketTransport()
        val http = FakeTransport()
        val api = api(http, ws, sessions)
        ws.onConnect =
            { it.onSend = { _ -> it.serverAll(completedOnly("resp_${ws.connections.size}")) } }

        val options = OpenAICodexResponsesOptions(
            apiKey = jwt("acc_test"),
            cacheRetention = CacheRetention.NONE,
            sessionId = "one-off-summary",
            transport = Transport.AUTO
        )
        val context =
            normalizeContext(
                Context(
                    systemPrompt = "You are a helpful assistant.",
                    messages = listOf(UserMessage.ofText("Say hello"))
                )
            )
        api.stream(model, context, options).toList()
        api.stream(model, context, options).toList()

        assertEquals(2, ws.connections.size)
        ws.connections.forEach { assertFalse(it.isOpen) }
        assertEquals(2, ws.connections.sumOf { it.sent.size })
        ws.connections.forEach { assertNull(frameOf(it)["prompt_cache_key"]) }
        assertNull(sessions.getOpenAICodexWebSocketDebugStats("one-off-summary"))
        assertTrue(http.requests.isEmpty())
    }

    @Test
    fun `falls back to sse when websocket connect times out and the session stays sticky`() =
        runTest {
            val sessions = cleanSlate()
            val ws = FakeWebSocketTransport()
            ws.connectError = IOException("WebSocket connect timeout after 50ms")
            val http = FakeTransport()
            http.enqueueResponse(sse(*sseChunks().toTypedArray()))
            http.enqueueResponse(sse(*sseChunks().toTypedArray()))
            val api = api(http, ws, sessions)
            val context =
                normalizeContext(
                    Context(
                        systemPrompt = "You are a helpful assistant.",
                        messages = listOf(UserMessage.ofText("Say hello"))
                    )
                )

            val events = api.stream(
                model,
                context,
                OpenAICodexResponsesOptions(
                    apiKey = jwt("acc_test"),
                    sessionId = "ws-connect-timeout",
                    transport = Transport.AUTO,
                    timeoutMs = 300_000,
                    websocketConnectTimeoutMs = 50
                )
            ).toList()
            val result = messageOf(events)
            assertTrue(result.content.any { it is TextContent && it.text == "Hello" })
            assertEquals(1, http.requests.size)
            val stats = sessions.getOpenAICodexWebSocketDebugStats("ws-connect-timeout")!!
            assertEquals(1, stats.websocketFailures)
            assertEquals(1, stats.sseFallbacks)
            assertEquals(true, stats.websocketFallbackActive)
            assertEquals("WebSocket connect timeout after 50ms", stats.lastWebSocketError)

            cleanupSessionResources("ws-connect-timeout", registeredModels(api))
            assertEquals(stats, sessions.getOpenAICodexWebSocketDebugStats("ws-connect-timeout"))

            api.stream(
                model,
                context,
                OpenAICodexResponsesOptions(
                    apiKey = jwt("acc_test"),
                    sessionId = "ws-connect-timeout",
                    transport = Transport.AUTO
                )
            ).toList()
            assertEquals(2, http.requests.size)
            assertEquals(1, ws.requests.size)
            assertEquals(
                2,
                sessions.getOpenAICodexWebSocketDebugStats("ws-connect-timeout")!!.sseFallbacks
            )
        }

    @Test
    fun `reconnects once when the connection limit is reached before output starts`() = runTest {
        val sessions = cleanSlate()
        val ws = FakeWebSocketTransport()
        val http = FakeTransport()
        val api = api(http, ws, sessions)
        ws.onConnect = { connection ->
            connection.onSend = { _ ->
                if (ws.connections.indexOf(connection) == 0) {
                    connection.server(
                        errorEvent("websocket_connection_limit_reached", "Connection limit reached")
                    )
                } else {
                    connection.serverAll(completedOnly("resp_1"))
                }
            }
        }

        val events = api.stream(
            model,
            normalizeContext(Context(systemPrompt = "", messages = emptyList())),
            OpenAICodexResponsesOptions(apiKey = jwt("acc_test"))
        ).toList()
        assertEquals(StopReason.STOP, messageOf(events).stopReason)
        assertEquals(2, ws.connections.size)
        assertTrue(http.requests.isEmpty())
    }

    @Test
    fun `falls back to sse when idle before the first event`() = runTest {
        val sessions = cleanSlate()
        val ws = FakeWebSocketTransport()
        val http = FakeTransport()
        http.enqueueResponse(sse(*sseChunks().toTypedArray()))
        val api = api(http, ws, sessions)
        val context =
            normalizeContext(
                Context(
                    systemPrompt = "You are a helpful assistant.",
                    messages = listOf(UserMessage.ofText("Say hello"))
                )
            )

        val events = api.stream(
            model,
            context,
            OpenAICodexResponsesOptions(
                apiKey = jwt("acc_test"),
                sessionId = "ws-idle-before-start",
                transport = Transport.AUTO,
                timeoutMs = 50
            )
        ).toList()
        val result = messageOf(events)
        assertTrue(result.content.any { it is TextContent && it.text == "Hello" })
        assertEquals(1, http.requests.size)
        val stats = sessions.getOpenAICodexWebSocketDebugStats("ws-idle-before-start")!!
        assertEquals(1, stats.websocketFailures)
        assertEquals(1, stats.sseFallbacks)
        assertEquals(true, stats.websocketFallbackActive)
    }

    @Test
    fun `errors when idle after the stream started`() = runTest {
        val sessions = cleanSlate()
        val ws = FakeWebSocketTransport()
        val http = FakeTransport()
        val api = api(http, ws, sessions)
        ws.onConnect = { connection ->
            connection.onSend = { _ ->
                connection.server(
                    buildJsonObject {
                        put("type", "response.output_item.added")
                        put("output_index", 0)
                        putJsonObject("item") {
                            put("type", "message")
                            put("id", "msg_1")
                            put("role", "assistant")
                            put("status", "in_progress")
                        }
                    }
                )
            }
        }

        val events = api.stream(
            model,
            normalizeContext(
                Context(
                    systemPrompt = "You are a helpful assistant.",
                    messages = listOf(UserMessage.ofText("Say hello"))
                )
            ),
            OpenAICodexResponsesOptions(
                apiKey = jwt("acc_test"),
                transport = Transport.AUTO,
                timeoutMs = 50
            )
        ).toList()
        val result = messageOf(events)
        assertEquals(StopReason.ERROR, result.stopReason)
        assertEquals("WebSocket idle timeout after 50ms", result.errorMessage)
        assertTrue(http.requests.isEmpty())
    }

    @Test
    fun `opens a fresh connection past the backend connection age limit`() = runTest {
        val clock = FakeClock(1_000_000L)
        val sessions = OpenAICodexWebSocketSessions(clock)
        val ws = FakeWebSocketTransport()
        val http = FakeTransport()
        val api = api(http, ws, sessions)
        var responseCount = 0
        ws.onConnect = { connection ->
            connection.onSend = { _ ->
                responseCount++
                connection.serverAll(completedOnly("resp_$responseCount"))
            }
        }
        val firstContext = normalizeContext(
            Context(
                systemPrompt = "You are a helpful assistant.",
                messages = listOf(UserMessage.ofText("Say hello"))
            )
        )
        api.stream(
            model,
            firstContext,
            OpenAICodexResponsesOptions(
                apiKey = jwt("acc_test"),
                sessionId = "aged-ws-session",
                transport = Transport.WEBSOCKET_CACHED
            )
        ).toList()
        clock.advanceMillis(46 * 60 * 1000)
        val secondContext = normalizeContext(
            Context(messages = firstContext.messages + UserMessage.ofText("Now finish"))
        )
        api.stream(
            model,
            secondContext,
            OpenAICodexResponsesOptions(
                apiKey = jwt("acc_test"),
                sessionId = "aged-ws-session",
                transport = Transport.WEBSOCKET_CACHED
            )
        ).toList()

        assertEquals(2, ws.connections.size)
        assertFalse(ws.connections[0].isOpen)
        val stats = sessions.getOpenAICodexWebSocketDebugStats("aged-ws-session")!!
        assertEquals(2, stats.connectionsCreated)
        assertEquals(0, stats.connectionsReused)
    }

    @Test
    fun `concurrent fallback recording and reset leave consistent state`() = runTest {
        val sessions = cleanSlate()
        val start = CompletableDeferred<Unit>()
        val jobs = (0 until 64).map { worker ->
            launch(Dispatchers.Default) {
                start.await()
                repeat(50) {
                    if (worker % 2 == 0) {
                        sessions.recordWebSocketFailure("race", IOException("boom"))
                    } else {
                        sessions.resetOpenAICodexWebSocketDebugStats("race")
                    }
                }
            }
        }
        start.complete(Unit)
        jobs.forEach { it.join() }

        val stats = sessions.getOpenAICodexWebSocketDebugStats("race")
        val active = sessions.isSseFallbackActive("race")
        if (stats == null) {
            assertFalse(active)
        } else {
            assertTrue(active)
            assertEquals(true, stats.websocketFallbackActive)
        }
    }

    @Test
    fun `previous_response_not_found is retried once with the full body`() = runTest {
        val sessions = cleanSlate()
        val ws = FakeWebSocketTransport()
        val http = FakeTransport()
        val api = api(http, ws, sessions)
        val context = normalizeContext(
            Context(
                systemPrompt = "You are a helpful assistant.",
                messages = listOf(UserMessage.ofText("Say hello"))
            )
        )
        var responseCount = 0
        ws.onConnect = { connection ->
            connection.onSend = { _ ->
                responseCount++
                when (responseCount) {
                    1 -> connection.serverAll(textEvents("resp_1"))

                    // Delta request on the pooled socket: the server-side
                    // continuation was dropped.
                    2 -> connection.server(
                        errorEvent(
                            "previous_response_not_found",
                            "Previous response with id 'resp_1' not found."
                        )
                    )

                    else -> connection.serverAll(textEvents("resp_2", "Recovered"))
                }
            }
        }

        val first = api.stream(
            model,
            context,
            OpenAICodexResponsesOptions(
                apiKey = jwt("acc_test"),
                sessionId = "missing",
                transport = Transport.WEBSOCKET_CACHED
            )
        ).toList()
        assertEquals(StopReason.STOP, messageOf(first).stopReason)

        val secondContext = normalizeContext(
            Context(
                messages =
                    context.messages + messageOf(first) + UserMessage.ofText("Now finish")
            )
        )
        val second = api.stream(
            model,
            secondContext,
            OpenAICodexResponsesOptions(
                apiKey = jwt("acc_test"),
                sessionId = "missing",
                transport = Transport.WEBSOCKET_CACHED
            )
        ).toList()
        assertEquals(StopReason.STOP, messageOf(second).stopReason)
        assertEquals(1, second.count { it is AssistantMessageEvent.Start })

        assertEquals(2, ws.connections.size)
        assertEquals(2, ws.connections[0].sent.size)
        assertEquals(1, ws.connections[1].sent.size)
        assertEquals(
            "resp_1",
            frameOf(ws.connections[0], 1)["previous_response_id"]!!.toString().trim('"')
        )
        assertNull(frameOf(ws.connections[1], 0)["previous_response_id"])
        val retryInput = frameOf(ws.connections[1], 0)["input"] as JsonArray
        assertEquals(4, retryInput.size)
        assertTrue(http.requests.isEmpty())
        val stats = sessions.getOpenAICodexWebSocketDebugStats("missing")!!
        assertEquals(3, stats.requests)
        assertEquals(2, stats.connectionsCreated)
        assertEquals(1, stats.connectionsReused)
        assertEquals(2, stats.fullContextRequests)
        assertEquals(1, stats.deltaRequests)
        assertEquals(0, stats.websocketFailures)
        assertEquals(0, stats.sseFallbacks)
    }

    @Test
    fun `session cleanup closes only its pooled socket and drops its continuation`() = runTest {
        val sessions = cleanSlate()
        val ws = FakeWebSocketTransport()
        val http = FakeTransport()
        val models = registeredModels(api(http, ws, sessions))
        var responseCount = 0
        ws.onConnect = { connection ->
            connection.onSend = { _ -> connection.serverAll(textEvents("resp_${++responseCount}")) }
        }
        val initial = Context(messages = listOf(UserMessage.ofText("Say hello")))
        fun followUp(reply: AssistantMessage) =
            initial.copy(messages = initial.messages + reply + UserMessage.ofText("Now finish"))

        suspend fun request(sessionId: String, context: Context): AssistantMessage {
            val events = models.stream(
                model,
                context,
                SimpleStreamOptions(sessionId = sessionId, transport = Transport.WEBSOCKET_CACHED)
            ).toList()
            return assertIs<AssistantMessageEvent.Done>(events.last()).message
        }

        try {
            val firstA = request("session-a", initial)
            val firstB = request("session-b", initial)
            assertEquals(2, ws.connections.size)
            val (socketA, socketB) = ws.connections
            assertTrue(socketA.isOpen)

            cleanupSessionResources("session-a", models)

            assertFalse(socketA.isOpen)
            assertTrue(socketB.isOpen)
            assertEquals(1, sessions.getOpenAICodexWebSocketDebugStats("session-a")?.requests)
            request("session-b", followUp(firstB))
            assertEquals(2, ws.connections.size)
            assertEquals(
                "resp_2",
                frameOf(socketB, 1)["previous_response_id"]?.jsonPrimitive?.content
            )

            request("session-a", followUp(firstA))
            assertEquals(3, ws.connections.size)
            val reopened = frameOf(ws.connections.last())
            assertNull(reopened["previous_response_id"])
            assertEquals(3, reopened.getValue("input").jsonArray.size)
            assertTrue(http.requests.isEmpty())
        } finally {
            sessions.closeOpenAICodexWebSocketSessions()
        }
    }

    @Test
    fun `abort closes the pooled socket`() = runTest {
        val ws = FakeWebSocketTransport()
        val http = FakeTransport()
        val connection = FakeWebSocketConnection()
        connection.onSend = { _ ->
            connection.server(
                buildJsonObject {
                    put("type", "response.output_item.added")
                    put("output_index", 0)
                    putJsonObject("item") {
                        put("type", "message")
                        put("id", "msg_1")
                        put("role", "assistant")
                        put("status", "in_progress")
                    }
                }
            )
        }
        ws.connectStub = connection
        val api =
            OpenAICodexResponsesApi(http, webSocketTransport = ws, webSocketSessions = cleanSlate())

        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            api.stream(
                model,
                normalizeContext(
                    Context(
                        systemPrompt = "You are a helpful assistant.",
                        messages = listOf(UserMessage.ofText("Say hello"))
                    )
                ),
                OpenAICodexResponsesOptions(
                    apiKey = jwt("acc_test"),
                    sessionId = "abort-session",
                    transport = Transport.AUTO
                )
            ).toList()
        }
        while (connection.sent.isEmpty()) yield()
        job.cancelAndJoin()
        assertFalse(connection.isOpen)
    }

    @Test
    fun `close before completion is a transport error`() = runTest {
        val sessions = cleanSlate()
        val ws = FakeWebSocketTransport()
        val http = FakeTransport()
        http.enqueueResponse(sse(*sseChunks().toTypedArray()))
        val api = api(http, ws, sessions)
        ws.onConnect = { connection ->
            connection.onSend = { _ ->
                connection.closedByServer(code = 1011, reason = "boom")
            }
        }
        val events = api.stream(
            model,
            normalizeContext(
                Context(
                    systemPrompt = "You are a helpful assistant.",
                    messages = listOf(UserMessage.ofText("Say hello"))
                )
            ),
            OpenAICodexResponsesOptions(apiKey = jwt("acc_test"), transport = Transport.AUTO)
        ).toList()
        // Closed before anything started: transport failure -> SSE fallback.
        assertEquals(1, http.requests.size)
        assertTrue(events.last() is AssistantMessageEvent.Done)
    }

    @Test
    fun `resolveCodexWebSocketUrl maps schemes`() {
        assertEquals(
            "wss://chatgpt.com/backend-api/codex/responses",
            resolveCodexWebSocketUrl("https://chatgpt.com/backend-api")
        )
        assertEquals(
            "ws://localhost:8080/codex/responses",
            resolveCodexWebSocketUrl("http://localhost:8080")
        )
    }

    @Test
    fun `websocket headers carry the beta flag and drop sse-only headers`() {
        val headers = buildCodexWebSocketHeaders(
            target = model,
            modelHeaders = emptyMap(),
            optionsHeaders = mapOf(
                "accept" to "text/event-stream",
                "content-type" to "application/json"
            ),
            accountId = "acc",
            token = "tok",
            requestId = "req-1"
        )
        assertEquals("responses_websockets=2026-02-06", headers["OpenAI-Beta"])
        assertNull(headers["accept"])
        assertNull(headers["content-type"])
        assertEquals("req-1", headers["x-client-request-id"])
        assertEquals("req-1", headers["session-id"])
        assertEquals("Bearer tok", headers["Authorization"])
        assertEquals("acc", headers["chatgpt-account-id"])
    }

    @Test
    fun `busy-entry fallback connects without holding the session mutex`() = runTest {
        // pi connects on the event loop without blocking other sessions; a
        // busy entry's fresh connect must not head-of-line block another
        // session's acquire.
        val sessions = cleanSlate()
        val http = FakeTransport()
        val gate = CompletableDeferred<Unit>()
        var connects = 0
        val ws = object : WebSocketStreamingTransport {
            override suspend fun connect(
                url: String,
                headers: Map<String, String>,
                connectTimeoutMs: Long
            ): WebSocketConnection {
                connects++
                val connection = FakeWebSocketConnection()
                when (connects) {
                    // Session s1: the server never replies, so the entry stays busy.
                    1 -> {}

                    // Same session/account: the busy-entry one-shot connect, gated.
                    2 -> gate.await()

                    // A different session: must finish while connect 2 is pending.
                    else -> connection.onSend = { _ ->
                        connection.serverAll(completedOnly("resp_other_session"))
                    }
                }
                return connection
            }
        }
        val api =
            OpenAICodexResponsesApi(http, webSocketTransport = ws, webSocketSessions = sessions)
        val context = normalizeContext(Context(systemPrompt = "", messages = emptyList()))

        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            api.stream(
                model,
                context,
                OpenAICodexResponsesOptions(
                    apiKey = jwt("a"),
                    sessionId = "s1",
                    transport = Transport.WEBSOCKET_CACHED
                )
            ).toList()
        }
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            api.stream(
                model,
                context,
                OpenAICodexResponsesOptions(
                    apiKey = jwt("a"),
                    sessionId = "s1",
                    transport = Transport.WEBSOCKET_CACHED
                )
            ).toList()
        }

        val otherSession = withTimeout(10_000) {
            api.stream(
                model,
                context,
                OpenAICodexResponsesOptions(
                    apiKey = jwt("b"),
                    sessionId = "s2",
                    transport = Transport.WEBSOCKET_CACHED
                )
            ).toList()
        }
        assertEquals(StopReason.STOP, messageOf(otherSession).stopReason)
        assertEquals(3, connects)

        gate.complete(Unit)
    }

    @Test
    fun `empty-type frames are skipped and never start output`() = runTest {
        val sessions = cleanSlate()
        val ws = FakeWebSocketTransport()
        val http = FakeTransport()
        http.enqueueResponse(sse(*sseChunks().toTypedArray()))
        val api = api(http, ws, sessions)
        ws.onConnect = { connection ->
            connection.onSend = { _ ->
                connection.server(buildJsonObject { put("type", "") })
                connection.server(errorEvent("codex_error", "boom"))
            }
        }

        val events = api.stream(
            model,
            normalizeContext(
                Context(
                    systemPrompt = "You are a helpful assistant.",
                    messages = listOf(UserMessage.ofText("Say hello"))
                )
            ),
            OpenAICodexResponsesOptions(apiKey = jwt("acc_test"), transport = Transport.AUTO)
        ).toList()
        // The empty-type frame is skipped, so output never started on the
        // socket and the codex error surfaces directly (non-transport errors
        // thrown before start are not SSE fallbacks).
        val error = assertIs<AssistantMessageEvent.Error>(events.last())
        assertEquals("Codex error: boom", error.error.errorMessage)
        assertTrue(events.none { it is AssistantMessageEvent.Start })
        assertTrue(http.requests.isEmpty())
    }
}
