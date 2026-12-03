package works.resolve.pathfinder.ai.api

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import works.resolve.pathfinder.ai.AssistantMessage
import works.resolve.pathfinder.ai.CacheControlFormat
import works.resolve.pathfinder.ai.CacheRetention
import works.resolve.pathfinder.ai.ConstrainedSamplingConfig
import works.resolve.pathfinder.ai.Context
import works.resolve.pathfinder.ai.GrammarFormat
import works.resolve.pathfinder.ai.ImageContent
import works.resolve.pathfinder.ai.ModelThinkingLevel
import works.resolve.pathfinder.ai.PromptCacheKeyMode
import works.resolve.pathfinder.ai.StopReason
import works.resolve.pathfinder.ai.StrictJsonSchemaMode
import works.resolve.pathfinder.ai.SystemMessage
import works.resolve.pathfinder.ai.TextContent
import works.resolve.pathfinder.ai.ThinkingContent
import works.resolve.pathfinder.ai.Tool
import works.resolve.pathfinder.ai.ToolCall
import works.resolve.pathfinder.ai.ToolChoice
import works.resolve.pathfinder.ai.ToolResultMessage
import works.resolve.pathfinder.ai.TranscriptContext
import works.resolve.pathfinder.ai.UserMessage
import works.resolve.pathfinder.ai.testing.TestCatalogs
import works.resolve.pathfinder.ai.utils.normalizeContext
import works.resolve.pathfinder.ai.utils.sanitizeSurrogates
import works.resolve.pathfinder.ai.utils.shortHash

class OpenAiCompletionsPayloadTest {

    private val model = TestCatalogs.GLM_5_2
    private val strictModel = model.copy(compat = model.compat.copy(supportsStrictMode = true))
    private val openaiModel = TestCatalogs.GPT_4O
    private val schema = Json.parseToJsonElement(
        """{"type":"object","properties":{"path":{"type":"string"}},"required":["path"]}"""
    )

    private fun grammarTool() = Tool(
        name = "run_query",
        description = "Runs a query",
        parameters = Json.parseToJsonElement(
            """{"type":"object","properties":{"input":{"type":"string"}},"required":["input"]}"""
        ),
        constrainedSampling = ConstrainedSamplingConfig.Grammar(
            mapOf(GrammarFormat.OPENAI_LARK to "start: /[a-z]+/")
        )
    )

    private fun grammarModel() = model.copy(
        compat = model.compat.copy(supportsOpenAIGrammarTools = true)
    )

    private fun body(
        context: TranscriptContext,
        options: OpenAiCompletionsOptions = OpenAiCompletionsOptions(apiKey = "test-key"),
        model: works.resolve.pathfinder.ai.Model = this.model
    ): JsonObject = OpenAiCompletionsPayload.buildRequestBody(model, context, options)

    @Test
    fun `zai compat sets endpoint params`() {
        val b = body(normalizeContext(Context(messages = listOf(UserMessage.ofText("hi")))))
        assertEquals("glm-5.2", b["model"]!!.jsonPrimitive.content)
        assertEquals(true, b["stream"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(
            true,
            b["stream_options"]!!.jsonObject["include_usage"]!!.jsonPrimitive.content.toBoolean()
        )
        assertFalse(b.containsKey("store"), "ZAI must not receive store")
        assertTrue(b.containsKey("tools") == false, "no tools -> no tools key")
    }

    @Test
    fun `uses max_tokens not max_completion_tokens`() {
        val b = body(
            normalizeContext(Context(messages = listOf(UserMessage.ofText("hi")))),
            OpenAiCompletionsOptions(apiKey = "k", maxTokens = 512)
        )
        assertEquals(512, b["max_tokens"]!!.jsonPrimitive.longOrNull)
        assertFalse(b.containsKey("max_completion_tokens"))
    }

    @Test
    fun `temperature included when set`() {
        val b = body(
            normalizeContext(Context(messages = listOf(UserMessage.ofText("hi")))),
            OpenAiCompletionsOptions(apiKey = "k", temperature = 0.2)
        )
        assertEquals(0.2, b["temperature"]!!.jsonPrimitive.content.toDouble())
    }

    @Test
    fun `merges request sampling params into the request body`() {
        val b = body(
            normalizeContext(Context(messages = listOf(UserMessage.ofText("hi")))),
            OpenAiCompletionsOptions(
                apiKey = "k",
                samplingParams = mapOf(
                    "top_p" to JsonPrimitive(0.95),
                    "top_k" to JsonPrimitive(0),
                    "min_p" to JsonPrimitive(0)
                )
            )
        )
        assertEquals(0.95, b["top_p"]!!.jsonPrimitive.content.toDouble())
        assertEquals(0, b["top_k"]!!.jsonPrimitive.longOrNull)
        assertEquals(0, b["min_p"]!!.jsonPrimitive.longOrNull)
    }

    @Test
    fun `applies model sampling params with request keys taking precedence`() {
        val sampled = model.copy(
            samplingParams = mapOf(
                "top_p" to JsonPrimitive(0.95),
                "min_p" to JsonPrimitive(0.05)
            )
        )
        val b = body(
            normalizeContext(Context(messages = listOf(UserMessage.ofText("hi")))),
            OpenAiCompletionsOptions(
                apiKey = "k",
                samplingParams = mapOf("top_p" to JsonPrimitive(0.5))
            ),
            sampled
        )
        assertEquals(0.5, b["top_p"]!!.jsonPrimitive.content.toDouble())
        assertEquals(0.05, b["min_p"]!!.jsonPrimitive.content.toDouble())
    }

    @Test
    fun `applies sampling params for the effective thinking level over model defaults`() {
        val sampled = model.copy(
            reasoning = true,
            thinkingLevelMap = works.resolve.pathfinder.ai.ThinkingLevelMap.of(
                ModelThinkingLevel.LOW to null,
                ModelThinkingLevel.MEDIUM to null
            ),
            samplingParams = mapOf(
                "temperature" to JsonPrimitive(1),
                "top_p" to JsonPrimitive(0.95)
            ),
            samplingParamsByThinkingLevel = mapOf(
                ModelThinkingLevel.HIGH to mapOf(
                    "temperature" to JsonPrimitive(0.8),
                    "top_k" to JsonPrimitive(64)
                )
            )
        )
        val b = body(
            normalizeContext(Context(messages = listOf(UserMessage.ofText("hi")))),
            OpenAiCompletionsOptions(apiKey = "k", reasoningEffort = ModelThinkingLevel.LOW),
            sampled
        )
        assertEquals(0.8, b["temperature"]!!.jsonPrimitive.content.toDouble())
        assertEquals(0.95, b["top_p"]!!.jsonPrimitive.content.toDouble())
        assertEquals(64, b["top_k"]!!.jsonPrimitive.longOrNull)
    }

    @Test
    fun `applies off sampling params when reasoning is disabled`() {
        val sampled = model.copy(
            samplingParamsByThinkingLevel = mapOf(
                ModelThinkingLevel.OFF to mapOf("temperature" to JsonPrimitive(0.7))
            )
        )
        val b = body(
            normalizeContext(Context(messages = listOf(UserMessage.ofText("hi")))),
            model = sampled
        )
        assertEquals(0.7, b["temperature"]!!.jsonPrimitive.content.toDouble())
    }

    @Test
    fun `merges request keys over thinking-level keys`() {
        val sampled = model.copy(
            reasoning = true,
            samplingParamsByThinkingLevel = mapOf(
                ModelThinkingLevel.HIGH to mapOf(
                    "temperature" to JsonPrimitive(0.6),
                    "top_p" to JsonPrimitive(0.95)
                )
            )
        )
        val b = body(
            normalizeContext(Context(messages = listOf(UserMessage.ofText("hi")))),
            OpenAiCompletionsOptions(
                apiKey = "k",
                reasoningEffort = ModelThinkingLevel.HIGH,
                samplingParams = mapOf("top_p" to JsonPrimitive(0.5))
            ),
            sampled
        )
        assertEquals(0.6, b["temperature"]!!.jsonPrimitive.content.toDouble())
        assertEquals(0.5, b["top_p"]!!.jsonPrimitive.content.toDouble())
    }

    @Test
    fun `sampling params override named request fields`() {
        val b = body(
            normalizeContext(Context(messages = listOf(UserMessage.ofText("hi")))),
            OpenAiCompletionsOptions(
                apiKey = "k",
                temperature = 0.0,
                samplingParams = mapOf("temperature" to JsonPrimitive(1))
            )
        )
        assertEquals(1.0, b["temperature"]!!.jsonPrimitive.content.toDouble())
    }

    @Test
    fun `tool choice serialized to chat completions wire form`() {
        val cases = mapOf(
            ToolChoice.Auto to JsonPrimitive("auto"),
            ToolChoice.None to JsonPrimitive("none"),
            ToolChoice.Any to JsonPrimitive("required"),
            ToolChoice.Required to JsonPrimitive("required"),
            ToolChoice.Function("ping") to Json.parseToJsonElement(
                """{"type":"function","function":{"name":"ping"}}"""
            )
        )
        for ((choice, expected) in cases) {
            val b = body(
                normalizeContext(Context(messages = listOf(UserMessage.ofText("hi")))),
                OpenAiCompletionsOptions(apiKey = "k", toolChoice = choice)
            )
            assertEquals(expected, b["tool_choice"])
        }
    }

    @Test
    fun `tool choice included without tools and omitted when absent`() {
        val withChoice = body(
            normalizeContext(Context(messages = listOf(UserMessage.ofText("hi")))),
            OpenAiCompletionsOptions(apiKey = "k", toolChoice = ToolChoice.None)
        )
        assertEquals("none", withChoice["tool_choice"]!!.jsonPrimitive.content)
        assertFalse(withChoice.containsKey("tools"))

        val without = body(normalizeContext(Context(messages = listOf(UserMessage.ofText("hi")))))
        assertFalse(without.containsKey("tool_choice"))
    }

    @Test
    fun `thinking disabled without reasoning effort`() {
        val b = body(normalizeContext(Context(messages = listOf(UserMessage.ofText("hi")))))
        val thinking = b["thinking"]!!.jsonObject
        assertEquals("disabled", thinking["type"]!!.jsonPrimitive.content)
        assertFalse(thinking.containsKey("clear_thinking"))
        assertFalse(b.containsKey("reasoning_effort"))
    }

    @Test
    fun `thinking enabled with clear_thinking false and mapped effort`() {
        val b = body(
            normalizeContext(Context(messages = listOf(UserMessage.ofText("hi")))),
            OpenAiCompletionsOptions(apiKey = "k", reasoningEffort = ModelThinkingLevel.HIGH)
        )
        val thinking = b["thinking"]!!.jsonObject
        assertEquals("enabled", thinking["type"]!!.jsonPrimitive.content)
        assertEquals(false, thinking["clear_thinking"]!!.jsonPrimitive.content.toBoolean())
        assertEquals("high", b["reasoning_effort"]!!.jsonPrimitive.content)
    }

    @Test
    fun `toggle-only model sends thinking without reasoning_effort`() {
        val b = body(
            normalizeContext(Context(messages = listOf(UserMessage.ofText("hi")))),
            OpenAiCompletionsOptions(apiKey = "k", reasoningEffort = ModelThinkingLevel.HIGH),
            model = TestCatalogs.GLM_4_7
        )
        assertEquals("enabled", b["thinking"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertFalse(b.containsKey("reasoning_effort"), "glm-4.7 has no effort support")
    }

    @Test
    fun `off maps to provider off value for glm-5_2`() {
        // clampThinkingLevel keeps OFF only when the map has an off value.
        val b = body(
            normalizeContext(Context(messages = listOf(UserMessage.ofText("hi")))),
            OpenAiCompletionsOptions(apiKey = "k", reasoningEffort = ModelThinkingLevel.OFF)
        )
        assertEquals("disabled", b["thinking"]!!.jsonObject["type"]!!.jsonPrimitive.content)
    }

    @Test
    fun `tools converted with json schema and tool_stream flag`() {
        val tool = Tool(name = "read_file", description = "Reads a file", parameters = schema)
        val b = body(
            normalizeContext(
                Context(messages = listOf(UserMessage.ofText("hi")), tools = listOf(tool))
            )
        )
        val converted = b["tools"]!!.jsonArray.single().jsonObject
        assertEquals("function", converted["type"]!!.jsonPrimitive.content)
        val function = converted["function"]!!.jsonObject
        assertEquals("read_file", function["name"]!!.jsonPrimitive.content)
        assertEquals("Reads a file", function["description"]!!.jsonPrimitive.content)
        assertEquals(schema, function["parameters"])
        assertEquals(true, b["tool_stream"]!!.jsonPrimitive.content.toBoolean())
    }

    @Test
    fun `grammar tool serialized as custom grammar tool when compat enables it`() {
        val b = body(
            normalizeContext(
                Context(messages = listOf(UserMessage.ofText("hi")), tools = listOf(grammarTool()))
            ),
            model = grammarModel()
        )
        assertEquals(
            Json.parseToJsonElement(
                """{"type":"custom","custom":{"name":"run_query","description":"Runs a query",""" +
                    """"format":{"type":"grammar","grammar":{"syntax":"lark","definition":"start: /[a-z]+/"}}}}"""
            ),
            b["tools"]!!.jsonArray.single()
        )
    }

    @Test
    fun `grammar tool falls back to plain function tool without grammar support`() {
        val b = body(
            normalizeContext(
                Context(messages = listOf(UserMessage.ofText("hi")), tools = listOf(grammarTool()))
            )
        )
        val converted = b["tools"]!!.jsonArray.single().jsonObject
        assertEquals("function", converted["type"]!!.jsonPrimitive.content)
        assertEquals(
            "run_query",
            converted["function"]!!.jsonObject["name"]!!.jsonPrimitive.content
        )
    }

    @Test
    fun `tool history without active tools sends empty tools array only when required`() {
        val context = normalizeContext(
            Context(
                messages = listOf(
                    UserMessage.ofText("hi"),
                    AssistantMessage(
                        content = listOf(ToolCall("call_1", "read_file", JsonObject(emptyMap()))),
                        api = "openai-completions",
                        provider = "zai",
                        model = "glm-5.2"
                    ),
                    ToolResultMessage(
                        toolCallId = "call_1",
                        toolName = "read_file",
                        content = listOf(TextContent("contents"))
                    )
                )
            )
        )
        assertFalse(body(context).containsKey("tools"))
        val proxy = model.copy(compat = model.compat.copy(requiresToolsWithToolHistory = true))
        val b = body(context, model = proxy)
        assertEquals(JsonArray(emptyList()), b["tools"])
        val messages = b["messages"]!!.jsonArray
        assertEquals(3, messages.size)
        assertEquals(
            "assistant",
            messages[1].jsonObject["role"]!!.jsonPrimitive.content
        )
        assertEquals(JsonNull, messages[1].jsonObject["content"])
        val toolCalls = messages[1].jsonObject["tool_calls"]!!.jsonArray
        assertEquals("call_1", toolCalls[0].jsonObject["id"]!!.jsonPrimitive.content)
        assertEquals(
            "read_file",
            toolCalls[0].jsonObject["function"]!!.jsonObject["name"]!!.jsonPrimitive.content
        )
        assertEquals(
            "tool",
            messages[2].jsonObject["role"]!!.jsonPrimitive.content
        )
        assertEquals(
            "call_1",
            messages[2].jsonObject["tool_call_id"]!!.jsonPrimitive.content
        )
        assertEquals("contents", messages[2].jsonObject["content"]!!.jsonPrimitive.content)
    }

    @Test
    fun `requires non null assistant content sends empty string for tool call only messages`() {
        val m = model.copy(
            compat = model.compat.copy(requiresNonNullAssistantContent = true)
        )
        val context = normalizeContext(
            Context(
                messages = listOf(
                    UserMessage.ofText("hi"),
                    AssistantMessage(
                        content = listOf(ToolCall("call_1", "read_file", JsonObject(emptyMap()))),
                        api = "openai-completions",
                        provider = "zai",
                        model = "glm-5.2"
                    )
                )
            )
        )
        val messages = body(context, model = m)["messages"]!!.jsonArray
        assertEquals(JsonPrimitive(""), messages[1].jsonObject["content"])
    }

    @Test
    fun `requires assistant after tool result inserts synthetic message before user`() {
        val m = model.copy(
            compat = model.compat.copy(requiresAssistantAfterToolResult = true)
        )
        val context = normalizeContext(
            Context(
                messages = listOf(
                    UserMessage.ofText("hi"),
                    AssistantMessage(
                        content = listOf(ToolCall("call_1", "read_file", JsonObject(emptyMap()))),
                        api = "openai-completions",
                        provider = "zai",
                        model = "glm-5.2"
                    ),
                    ToolResultMessage(
                        toolCallId = "call_1",
                        toolName = "read_file",
                        content = listOf(TextContent("contents"))
                    ),
                    UserMessage.ofText("follow-up")
                )
            )
        )
        val messages = body(context, model = m)["messages"]!!.jsonArray
        assertEquals(5, messages.size)
        assertEquals("assistant", messages[3].jsonObject["role"]!!.jsonPrimitive.content)
        assertEquals(
            "I have processed the tool results.",
            messages[3].jsonObject["content"]!!.jsonPrimitive.content
        )
        assertEquals("user", messages[4].jsonObject["role"]!!.jsonPrimitive.content)
        assertEquals(
            "follow-up",
            messages[4].jsonObject["content"]!!.jsonArray[0]
                .jsonObject["text"]!!.jsonPrimitive.content
        )
    }

    @Test
    fun `tool call arguments replay as stringified json with exact escaping`() {
        val arguments = buildJsonObject {
            put("path", "/tmp/a\"b")
            put("n", 1)
        }
        val raw = """{"path":"/tmp/a\"b","n":1}"""
        val b = body(
            normalizeContext(
                Context(
                    messages = listOf(
                        AssistantMessage(
                            content = listOf(ToolCall("call_1", "read_file", arguments)),
                            api = "openai-completions",
                            provider = "zai",
                            model = "glm-5.2"
                        ),
                        ToolResultMessage("call_1", "read_file", listOf(TextContent("ok")))
                    )
                )
            )
        )
        val function = b["messages"]!!.jsonArray[0].jsonObject["tool_calls"]!!.jsonArray[0]
            .jsonObject["function"]!!.jsonObject
        assertEquals(raw, function["arguments"]!!.jsonPrimitive.content)
        assertEquals(
            raw,
            Json.parseToJsonElement(
                function.toString()
            ).jsonObject["arguments"]!!.jsonPrimitive.content
        )
    }

    @Test
    fun `grammar tool call replays as custom tool call with raw input`() {
        val b = body(
            normalizeContext(
                Context(
                    messages = listOf(
                        AssistantMessage(
                            content = listOf(
                                ToolCall(
                                    "call_1",
                                    "run_query",
                                    buildJsonObject { put("input", "select 1;") }
                                )
                            ),
                            api = "openai-completions",
                            provider = "zai",
                            model = "glm-5.2"
                        ),
                        ToolResultMessage("call_1", "run_query", listOf(TextContent("ok")))
                    ),
                    tools = listOf(grammarTool())
                )
            ),
            model = grammarModel()
        )
        assertEquals(
            Json.parseToJsonElement(
                """{"id":"call_1","type":"custom",""" +
                    """"custom":{"name":"run_query","input":"select 1;"}}"""
            ),
            b["messages"]!!.jsonArray[0].jsonObject["tool_calls"]!!.jsonArray[0]
        )
    }

    @Test
    fun `function tools carry explicit strict false`() {
        val tool = Tool(name = "read_file", description = "Reads a file", parameters = schema)
        val b = body(
            normalizeContext(
                Context(messages = listOf(UserMessage.ofText("hi")), tools = listOf(tool))
            ),
            model = strictModel
        )
        val function = b["tools"]!!.jsonArray.single().jsonObject["function"]!!.jsonObject
        assertEquals(false, function["strict"]!!.jsonPrimitive.content.toBoolean())
    }

    @Test
    fun `strict is omitted when compat disables strict mode`() {
        // Some providers reject unknown fields.
        val tool = Tool(name = "read_file", description = "Reads a file", parameters = schema)
        val strictless = model.copy(compat = model.compat.copy(supportsStrictMode = false))
        val b =
            body(
                normalizeContext(
                    Context(messages = listOf(UserMessage.ofText("hi")), tools = listOf(tool))
                ),
                model = strictless
            )
        val function = b["tools"]!!.jsonArray.single().jsonObject["function"]!!.jsonObject
        assertFalse(function.containsKey("strict"))
    }

    @Test
    fun `strict tool schema is rewritten with strict true`() {
        val parameters = Json.parseToJsonElement(
            """{"type":"object","properties":{"path":{"type":"string"},"offset":{"type":"number"}},"required":["path"]}"""
        )
        val tool = Tool(
            name = "read_file",
            description = "Reads a file",
            parameters = parameters,
            constrainedSampling = ConstrainedSamplingConfig.JsonSchema(
                StrictJsonSchemaMode.REQUIRE
            )
        )
        val b = body(
            normalizeContext(
                Context(messages = listOf(UserMessage.ofText("hi")), tools = listOf(tool))
            ),
            model = strictModel
        )
        val function = b["tools"]!!.jsonArray.single().jsonObject["function"]!!.jsonObject
        assertEquals(true, function["strict"]!!.jsonPrimitive.content.toBoolean())
        val sent = function["parameters"]!!.jsonObject
        assertEquals(false, sent["additionalProperties"]!!.jsonPrimitive.boolean)
        assertEquals(
            listOf("path", "offset"),
            sent["required"]!!.jsonArray.map { it.jsonPrimitive.content }
        )
        assertEquals(
            """{"anyOf":[{"type":"number"},{"type":"null"}]}""",
            sent["properties"]!!.jsonObject["offset"].toString()
        )
        assertTrue(!parameters.jsonObject.containsKey("additionalProperties"))
    }

    @Test
    fun `prefer mode downgrades unsupported schema to non-strict original parameters`() {
        val parameters = Json.parseToJsonElement(
            """{"type":"object","allOf":[{"type":"object","properties":{"a":{"type":"string"}}}]}"""
        )
        val tool = Tool(
            name = "read_file",
            description = "Reads a file",
            parameters = parameters,
            constrainedSampling = ConstrainedSamplingConfig.JsonSchema(StrictJsonSchemaMode.PREFER)
        )
        val b = body(
            normalizeContext(
                Context(messages = listOf(UserMessage.ofText("hi")), tools = listOf(tool))
            ),
            model = strictModel
        )
        val function = b["tools"]!!.jsonArray.single().jsonObject["function"]!!.jsonObject
        assertEquals(false, function["strict"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(parameters, function["parameters"])
    }

    @Test
    fun `require mode rejection surfaces from buildRequestBody`() {
        val tool = Tool(
            name = "read_file",
            description = "Reads a file",
            parameters = Json.parseToJsonElement(
                """{"type":"object","allOf":[{"type":"object","properties":{"a":{"type":"string"}}}]}"""
            ),
            constrainedSampling = ConstrainedSamplingConfig.JsonSchema(
                StrictJsonSchemaMode.REQUIRE
            )
        )
        val error = assertFailsWith<ConstrainedSamplingError> {
            body(
                normalizeContext(
                    Context(messages = listOf(UserMessage.ofText("hi")), tools = listOf(tool))
                ),
                model = strictModel
            )
        }
        assertEquals(
            "Tool \"read_file\" requires JSON-schema constrained sampling, but allOf schemas are unsupported.",
            error.message
        )
    }

    @Test
    fun `require mode rejects when compat disables strict mode`() {
        val tool = Tool(
            name = "read_file",
            description = "Reads a file",
            parameters = schema,
            constrainedSampling = ConstrainedSamplingConfig.JsonSchema(
                StrictJsonSchemaMode.REQUIRE
            )
        )
        val strictless = model.copy(compat = model.compat.copy(supportsStrictMode = false))
        val error = assertFailsWith<ConstrainedSamplingError> {
            body(
                normalizeContext(
                    Context(messages = listOf(UserMessage.ofText("hi")), tools = listOf(tool))
                ),
                model = strictless
            )
        }
        assertEquals(
            "Tool \"read_file\" requires JSON-schema constrained sampling, but strict tools are unsupported.",
            error.message
        )
    }

    @Test
    fun `opencode-go replay remaps a reasoning signature to reasoning_content`() {
        val goModel = model.copy(provider = "opencode-go")
        val b = body(
            normalizeContext(
                Context(
                    messages = listOf(
                        AssistantMessage(
                            content = listOf(
                                ThinkingContent("let me think", thinkingSignature = "reasoning"),
                                TextContent("answer")
                            ),
                            api = "openai-completions",
                            provider = "opencode-go",
                            model = "glm-5.2"
                        )
                    )
                )
            ),
            model = goModel
        )
        val assistant = b["messages"]!!.jsonArray.single().jsonObject
        assertEquals("let me think", assistant["reasoning_content"]!!.jsonPrimitive.content)
        assertFalse(assistant.containsKey("reasoning"))
    }

    @Test
    fun `non opencode-go replay keeps the literal reasoning field`() {
        val b = body(
            normalizeContext(
                Context(
                    messages = listOf(
                        AssistantMessage(
                            content = listOf(
                                ThinkingContent("let me think", thinkingSignature = "reasoning"),
                                TextContent("answer")
                            ),
                            api = "openai-completions",
                            provider = "chutes",
                            model = "glm-5.2"
                        )
                    )
                )
            ),
            model = model.copy(provider = "chutes")
        )
        val assistant = b["messages"]!!.jsonArray.single().jsonObject
        assertEquals("let me think", assistant["reasoning"]!!.jsonPrimitive.content)
        assertFalse(assistant.containsKey("reasoning_content"))
    }

    @Test
    fun `whitespace-only assistant text blocks are dropped`() {
        val b = body(
            normalizeContext(
                Context(
                    messages = listOf(
                        AssistantMessage(
                            content = listOf(
                                ThinkingContent("hmm", thinkingSignature = "reasoning_content"),
                                TextContent("  "),
                                TextContent("answer")
                            ),
                            api = "openai-completions",
                            provider = "zai",
                            model = "glm-5.2"
                        )
                    )
                )
            )
        )
        assertEquals(
            "answer",
            b["messages"]!!.jsonArray[0].jsonObject["content"]!!.jsonPrimitive.content
        )
    }

    @Test
    fun `assistant message with only blank text and no tool calls is skipped`() {
        val b = body(
            normalizeContext(
                Context(
                    messages = listOf(
                        UserMessage.ofText("hi"),
                        AssistantMessage(
                            content = listOf(TextContent(" \t ")),
                            api = "openai-completions",
                            provider = "zai",
                            model = "glm-5.2"
                        ),
                        UserMessage.ofText("again")
                    )
                )
            )
        )
        val messages = b["messages"]!!.jsonArray
        assertEquals(2, messages.size)
        assertEquals(
            "user",
            messages.map {
                it.jsonObject["role"]!!.jsonPrimitive.content
            }.distinct().single()
        )
    }

    @Test
    fun `empty user content array is skipped`() {
        val b =
            body(
                normalizeContext(
                    Context(
                        messages = listOf(
                            UserMessage(content = emptyList()),
                            UserMessage.ofText("hi")
                        )
                    )
                )
            )
        val messages = b["messages"]!!.jsonArray
        assertEquals(1, messages.size)
        assertEquals(
            Json.parseToJsonElement("""[{"type":"text","text":"hi"}]"""),
            messages[0].jsonObject["content"]
        )
    }

    @Test
    fun `empty system prompt is skipped`() {
        val b = body(
            normalizeContext(
                Context(systemPrompt = "", messages = listOf(UserMessage.ofText("hi")))
            )
        )
        val messages = b["messages"]!!.jsonArray
        assertEquals(1, messages.size)
        assertEquals("user", messages[0].jsonObject["role"]!!.jsonPrimitive.content)
    }

    @Test
    fun `unpaired surrogates are stripped but valid pairs kept`() {
        val lone =
            buildString {
                append("a")
                append(0xD83D.toChar())
                append(0xDC00.toChar())
                append(0xD800.toChar())
            }
        val sanitized = sanitizeSurrogates(lone)
        assertEquals("a\uD83D\uDC00", sanitized)

        val b = body(
            normalizeContext(
                Context(systemPrompt = lone, messages = listOf(UserMessage.ofText(lone)))
            )
        )
        val messages = b["messages"]!!.jsonArray
        assertEquals("system", messages[0].jsonObject["role"]!!.jsonPrimitive.content)
        assertEquals("a\uD83D\uDC00", messages[0].jsonObject["content"]!!.jsonPrimitive.content)
        assertEquals("user", messages[1].jsonObject["role"]!!.jsonPrimitive.content)
        assertEquals(
            "a\uD83D\uDC00",
            messages[1].jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!
                .jsonPrimitive.content
        )
    }

    @Test
    fun `raw reasoning field replayed verbatim without surrogate sanitization`() {
        // pi parity: openai-completions.ts replays `assistantMsg[signature] =
        // thinking.join("\n")` with no sanitizeSurrogates (it sanitizes only
        // content, text blocks, tool results, and thinking-as-text).
        val lone = buildString {
            append("think ")
            append(0xD800.toChar())
        }
        val b = body(
            normalizeContext(
                Context(
                    messages = listOf(
                        AssistantMessage(
                            content = listOf(
                                ThinkingContent(lone, thinkingSignature = "reasoning_content"),
                                TextContent("answer")
                            ),
                            api = "openai-completions",
                            provider = "zai",
                            model = "glm-5.2"
                        )
                    )
                )
            )
        )
        val assistant = b["messages"]!!.jsonArray[0].jsonObject
        assertTrue(assistant.containsKey("reasoning_content"))
        assertEquals(lone, assistant["reasoning_content"]!!.jsonPrimitive.content)
    }

    @Test
    fun `system prompt sent with system role not developer`() {
        val b =
            body(
                normalizeContext(
                    Context(
                        systemPrompt = "You are helpful.",
                        messages = listOf(UserMessage.ofText("hi"))
                    )
                )
            )
        val first = b["messages"]!!.jsonArray[0].jsonObject
        assertEquals("system", first["role"]!!.jsonPrimitive.content)
        assertEquals("You are helpful.", first["content"]!!.jsonPrimitive.content)
    }

    @Test
    fun `user image content becomes data url part`() {
        val b = body(
            normalizeContext(
                Context(
                    messages = listOf(
                        UserMessage(
                            listOf(
                                TextContent("what is this?"),
                                ImageContent(data = "aGVsbG8=", mimeType = "image/png")
                            )
                        )
                    )
                )
            ),
            model = TestCatalogs.GPT_4O
        )
        val content = b["messages"]!!.jsonArray[0].jsonObject["content"]!!.jsonArray
        assertEquals("text", content[0].jsonObject["type"]!!.jsonPrimitive.content)
        val imageUrl =
            content[1].jsonObject["image_url"]!!.jsonObject["url"]!!
                .jsonPrimitive.content
        assertEquals("data:image/png;base64,aGVsbG8=", imageUrl)
    }

    @Test
    fun `user content preserves interleaved text image text order`() {
        val b = body(
            normalizeContext(
                Context(
                    messages = listOf(
                        UserMessage(
                            listOf(
                                TextContent("before"),
                                ImageContent(data = "aGVsbG8=", mimeType = "image/png"),
                                TextContent("after")
                            )
                        )
                    )
                )
            ),
            model = TestCatalogs.GPT_4O
        )
        val content = b["messages"]!!.jsonArray[0].jsonObject["content"]!!.jsonArray
        assertEquals(
            listOf("text", "image_url", "text"),
            content.map { it.jsonObject["type"]!!.jsonPrimitive.content }
        )
        assertEquals("before", content[0].jsonObject["text"]!!.jsonPrimitive.content)
        assertEquals("after", content[2].jsonObject["text"]!!.jsonPrimitive.content)
    }

    @Test
    fun `text-only user content array stays an array of parts`() {
        val b = body(
            normalizeContext(
                Context(
                    messages = listOf(
                        UserMessage(listOf(TextContent("hi"), TextContent("there")))
                    )
                )
            )
        )
        assertEquals(
            Json.parseToJsonElement(
                """[{"type":"text","text":"hi"},{"type":"text","text":"there"}]"""
            ),
            b["messages"]!!.jsonArray[0].jsonObject["content"]
        )
    }

    @Test
    fun `reasoning_content is sent empty on compat assistant replay without reasoning (pi 1344-1349)`() {
        // DeepSeek-style endpoints reject assistant replays without reasoning_content.
        val deepseekModel = TestCatalogs.GLM_5_2.copy(
            compat = TestCatalogs.GLM_5_2.compat.copy(
                requiresReasoningContentOnAssistantMessages = true
            )
        )
        val context = normalizeContext(
            Context(
                messages = listOf(
                    AssistantMessage(
                        content = listOf(ToolCall("call_1", "read_file", JsonObject(emptyMap()))),
                        api = "openai-completions",
                        provider = deepseekModel.provider,
                        model = deepseekModel.id
                    )
                )
            )
        )
        val assistant = body(context, model = deepseekModel)["messages"]!!.jsonArray[0].jsonObject
        assertEquals("", assistant["reasoning_content"]!!.jsonPrimitive.content)

        val plain = body(
            context,
            model = TestCatalogs.GLM_5_2
        )["messages"]!!.jsonArray[0].jsonObject
        assertNull(plain["reasoning_content"])

        val nonReasoning = deepseekModel.copy(reasoning = false)
        val gated = body(context, model = nonReasoning)["messages"]!!.jsonArray[0].jsonObject
        assertNull(gated["reasoning_content"])
    }

    @Test
    fun `reasoning_content injection never overwrites a replayed reasoning field`() {
        val deepseekModel = TestCatalogs.GLM_5_2.copy(
            compat = TestCatalogs.GLM_5_2.compat.copy(
                requiresReasoningContentOnAssistantMessages = true
            )
        )
        val b = body(
            normalizeContext(
                Context(
                    messages = listOf(
                        AssistantMessage(
                            content = listOf(
                                ThinkingContent(
                                    "let me think",
                                    thinkingSignature = "reasoning_content"
                                ),
                                TextContent("answer")
                            ),
                            api = "openai-completions",
                            provider = deepseekModel.provider,
                            model = deepseekModel.id
                        )
                    )
                )
            ),
            model = deepseekModel
        )
        assertEquals(
            "let me think",
            b["messages"]!!.jsonArray[0].jsonObject["reasoning_content"]!!.jsonPrimitive.content
        )
    }

    @Test
    fun `assistant thinking replayed in signature wire field`() {
        val b = body(
            normalizeContext(
                Context(
                    messages = listOf(
                        AssistantMessage(
                            content = listOf(
                                ThinkingContent(
                                    "let me think",
                                    thinkingSignature = "reasoning_content"
                                ),
                                TextContent("answer")
                            ),
                            api = "openai-completions",
                            provider = "zai",
                            model = "glm-5.2"
                        )
                    )
                )
            )
        )
        val assistant = b["messages"]!!.jsonArray[0].jsonObject
        assertEquals("answer", assistant["content"]!!.jsonPrimitive.content)
        assertEquals("let me think", assistant["reasoning_content"]!!.jsonPrimitive.content)
    }

    @Test
    fun `serialized reasoning_details replay as assistant reasoning_details and suppress the raw field`() {
        val details =
            """[{"type":"reasoning.encrypted","id":"call_1","data":"encrypted-signature"}]"""
        val b = body(
            normalizeContext(
                Context(
                    messages = listOf(
                        AssistantMessage(
                            content = listOf(
                                ThinkingContent("let me think", thinkingSignature = details),
                                TextContent("answer")
                            ),
                            api = "openai-completions",
                            provider = "zai",
                            model = "glm-5.2"
                        )
                    )
                )
            )
        )
        val assistant = b["messages"]!!.jsonArray[0].jsonObject
        assertEquals(Json.parseToJsonElement(details), assistant["reasoning_details"])
        assertFalse(assistant.containsKey("reasoning"))
        assertFalse(assistant.containsKey("reasoning_content"))
        assertFalse(assistant.containsKey("reasoning_text"))
    }

    @Test
    fun `reasoning_details replay verbatim without surrogate sanitization`() {
        // pi parity: openai-completions.ts assigns `assistantMsg.reasoning_details
        // = preservedReasoningDetails` with no sanitizeSurrogates — the details
        // are opaque provider replay data, not text.
        val lone = buildString {
            append("[{\"type\":\"reasoning.encrypted\",\"id\":\"call_1\",\"data\":\"a")
            append(0xD800.toChar())
            append("\"}]")
        }
        val b = body(
            normalizeContext(
                Context(
                    messages = listOf(
                        AssistantMessage(
                            content = listOf(
                                ThinkingContent("let me think", thinkingSignature = lone),
                                TextContent("answer")
                            ),
                            api = "openai-completions",
                            provider = "zai",
                            model = "glm-5.2"
                        )
                    )
                )
            )
        )
        val assistant = b["messages"]!!.jsonArray[0].jsonObject
        assertEquals(Json.parseToJsonElement(lone), assistant["reasoning_details"])
    }

    @Test
    fun `legacy encrypted tool-call thoughtSignature replays as reasoning_details`() {
        val detail =
            """{"type":"reasoning.encrypted","id":"call_1","data":"encrypted-signature"}"""
        val b = body(
            normalizeContext(
                Context(
                    messages = listOf(
                        AssistantMessage(
                            content = listOf(
                                ToolCall(
                                    id = "call_1",
                                    name = "read",
                                    arguments = JsonObject(emptyMap()),
                                    thoughtSignature = detail
                                )
                            ),
                            api = "openai-completions",
                            provider = "zai",
                            model = "glm-5.2"
                        )
                    )
                )
            )
        )
        val assistant = b["messages"]!!.jsonArray[0].jsonObject
        assertEquals(Json.parseToJsonElement("[$detail]"), assistant["reasoning_details"])
    }

    @Test
    fun `signed reasoning_details take precedence over legacy tool-call signatures`() {
        val signed =
            """[{"type":"reasoning.encrypted","id":"thinking","data":"signed"}]"""
        val legacy =
            """{"type":"reasoning.encrypted","id":"call_1","data":"legacy"}"""
        val b = body(
            normalizeContext(
                Context(
                    messages = listOf(
                        AssistantMessage(
                            content = listOf(
                                ThinkingContent("thinking", thinkingSignature = signed),
                                ToolCall(
                                    id = "call_1",
                                    name = "read",
                                    arguments = JsonObject(emptyMap()),
                                    thoughtSignature = legacy
                                )
                            ),
                            api = "openai-completions",
                            provider = "zai",
                            model = "glm-5.2"
                        )
                    )
                )
            )
        )
        val assistant = b["messages"]!!.jsonArray[0].jsonObject
        assertEquals(Json.parseToJsonElement(signed), assistant["reasoning_details"])
    }

    @Test
    fun `invalid reasoning_details signature falls back to plain replay`() {
        val b = body(
            normalizeContext(
                Context(
                    messages = listOf(
                        AssistantMessage(
                            content = listOf(
                                ThinkingContent(
                                    "let me think",
                                    thinkingSignature = "not json at all"
                                ),
                                TextContent("answer")
                            ),
                            api = "openai-completions",
                            provider = "zai",
                            model = "glm-5.2"
                        )
                    )
                )
            )
        )
        val assistant = b["messages"]!!.jsonArray[0].jsonObject
        assertFalse(assistant.containsKey("reasoning_details"))
        // The invalid signature names no reasoning field, so nothing is sent.
        assertFalse(assistant.containsKey("reasoning_content"))
    }

    @Test
    fun `empty assistant messages are skipped`() {
        val b = body(
            normalizeContext(
                Context(
                    messages = listOf(
                        UserMessage.ofText("hi"),
                        AssistantMessage(
                            content = emptyList(),
                            api = "openai-completions",
                            provider = "zai",
                            model = "glm-5.2"
                        ),
                        UserMessage.ofText("again")
                    )
                )
            )
        )
        val messages = b["messages"]!!.jsonArray
        assertEquals(2, messages.size)
        assertEquals("user", messages[0].jsonObject["role"]!!.jsonPrimitive.content)
        assertEquals("user", messages[1].jsonObject["role"]!!.jsonPrimitive.content)
    }

    @Test
    fun `tool result without content gets placeholder`() {
        val b = body(
            normalizeContext(
                Context(
                    messages = listOf(
                        ToolResultMessage(
                            toolCallId = "c1",
                            toolName = "t",
                            content = emptyList()
                        )
                    )
                )
            )
        )
        assertEquals(
            "(no tool output)",
            b["messages"]!!.jsonArray[0].jsonObject["content"]!!.jsonPrimitive.content
        )
    }

    @Test
    fun `whitespace-only tool result text gets the empty placeholder`() {
        for (text in listOf("", "\r\n", " \n\t")) {
            val b = body(
                normalizeContext(
                    Context(
                        messages = listOf(
                            ToolResultMessage(
                                toolCallId = "c1",
                                toolName = "t",
                                content = listOf(TextContent(text))
                            )
                        )
                    )
                )
            )
            assertEquals(
                "(no tool output)",
                b["messages"]!!.jsonArray[0].jsonObject["content"]!!.jsonPrimitive.content
            )
        }
    }

    @Test
    fun `tool result image not attached for text-only model`() {
        val b = body(
            normalizeContext(
                Context(
                    messages = listOf(
                        ToolResultMessage(
                            toolCallId = "c1",
                            toolName = "t",
                            content = listOf(ImageContent("aGVsbG8=", "image/png"))
                        )
                    )
                )
            )
        )
        val messages = b["messages"]!!.jsonArray
        assertEquals(1, messages.size, "no follow-up user image message for text-only model")
        // transformMessages already replaced the image with its non-vision placeholder.
        assertEquals(
            "(tool image omitted: model does not support images)",
            messages[0].jsonObject["content"]!!.jsonPrimitive.content
        )
    }

    @Test
    fun `user image downgraded to placeholder for non-vision model and deduped`() {
        val b = body(
            normalizeContext(
                Context(
                    messages = listOf(
                        UserMessage(
                            listOf(
                                TextContent("what is this?"),
                                ImageContent("aGVsbG8=", "image/png"),
                                ImageContent("aGVsbG8=", "image/png")
                            )
                        )
                    )
                )
            )
        )
        val messages = b["messages"]!!.jsonArray
        assertEquals(1, messages.size)
        assertEquals(
            Json.parseToJsonElement(
                """[{"type":"text","text":"what is this?"},""" +
                    """{"type":"text","text":"(image omitted: model does not support images)"}]"""
            ),
            messages[0].jsonObject["content"]
        )
    }

    @Test
    fun `aborted assistant turn with partial content is skipped`() {
        val b = body(
            normalizeContext(
                Context(
                    messages = listOf(
                        UserMessage.ofText("hi"),
                        AssistantMessage(
                            content = listOf(TextContent("partial answ")),
                            api = "openai-completions",
                            provider = "zai",
                            model = "glm-5.2",
                            stopReason = StopReason.ABORTED
                        ),
                        UserMessage.ofText("again")
                    )
                )
            )
        )
        val messages = b["messages"]!!.jsonArray
        assertEquals(2, messages.size)
        assertEquals(
            "user",
            messages.map { it.jsonObject["role"]!!.jsonPrimitive.content }.distinct().single()
        )
    }

    @Test
    fun `orphaned tool call gets synthetic tool result`() {
        val b = body(
            normalizeContext(
                Context(
                    messages = listOf(
                        UserMessage.ofText("read the file"),
                        AssistantMessage(
                            content = listOf(ToolCall("call_1", "read", JsonObject(emptyMap()))),
                            api = "openai-completions",
                            provider = "zai",
                            model = "glm-5.2",
                            stopReason = StopReason.TOOL_USE
                        ),
                        UserMessage.ofText("any luck?")
                    )
                )
            )
        )
        val messages = b["messages"]!!.jsonArray
        assertEquals(4, messages.size)
        assertEquals("user", messages[0].jsonObject["role"]!!.jsonPrimitive.content)
        assertEquals("assistant", messages[1].jsonObject["role"]!!.jsonPrimitive.content)
        val tool = messages[2].jsonObject
        assertEquals("tool", tool["role"]!!.jsonPrimitive.content)
        assertEquals("call_1", tool["tool_call_id"]!!.jsonPrimitive.content)
        assertEquals("No result provided", tool["content"]!!.jsonPrimitive.content)
        assertEquals("user", messages[3].jsonObject["role"]!!.jsonPrimitive.content)
    }

    @Test
    fun `foreign pipe tool call ids are split and applied to tool calls and results`() {
        val b = body(
            normalizeContext(
                Context(
                    messages = listOf(
                        AssistantMessage(
                            content = listOf(
                                ToolCall("call_123|fc_123", "read", JsonObject(emptyMap()))
                            ),
                            api = "openai-responses",
                            provider = "github-copilot",
                            model = "gpt-5",
                            stopReason = StopReason.TOOL_USE
                        ),
                        ToolResultMessage("call_123|fc_123", "read", listOf(TextContent("done")))
                    )
                )
            )
        )
        val messages = b["messages"]!!.jsonArray
        assertEquals(
            "call_123_fc_123",
            messages[0].jsonObject["tool_calls"]!!.jsonArray[0].jsonObject["id"]!!
                .jsonPrimitive.content
        )
        assertEquals(
            "call_123_fc_123",
            messages[1].jsonObject["tool_call_id"]!!.jsonPrimitive.content
        )
    }

    @Test
    fun `overlong combined pipe id is truncated with hash suffix`() {
        val itemId = "fc_" + "x".repeat(60)
        val id = "call_123|$itemId"
        val b = body(
            normalizeContext(
                Context(
                    messages = listOf(
                        AssistantMessage(
                            content = listOf(ToolCall(id, "read", JsonObject(emptyMap()))),
                            api = "openai-responses",
                            provider = "github-copilot",
                            model = "gpt-5",
                            stopReason = StopReason.TOOL_USE
                        )
                    )
                )
            )
        )
        val hash = shortHash(id).take(8)
        val expected = "call_123_$hash"
        assertTrue(expected.length <= 40, "combined id must respect the OpenAI 40-char limit")
        val assistant = b["messages"]!!.jsonArray[0].jsonObject
        assertEquals(
            expected,
            assistant["tool_calls"]!!.jsonArray[0].jsonObject["id"]!!.jsonPrimitive.content
        )
        val tool = b["messages"]!!.jsonArray[1].jsonObject
        assertEquals(expected, tool["tool_call_id"]!!.jsonPrimitive.content)
    }

    @Test
    fun `plain foreign id truncated to 40 chars only for openai provider`() {
        val longId = "call_" + "a".repeat(40)
        fun idFor(model: works.resolve.pathfinder.ai.Model): String = body(
            normalizeContext(
                Context(
                    messages = listOf(
                        AssistantMessage(
                            content = listOf(ToolCall(longId, "read", JsonObject(emptyMap()))),
                            api = "openai-completions",
                            provider = "other",
                            model = "other-model",
                            stopReason = StopReason.TOOL_USE
                        ),
                        ToolResultMessage(longId, "read", listOf(TextContent("done")))
                    )
                )
            ),
            model = model
        )["messages"]!!.jsonArray[0].jsonObject["tool_calls"]!!.jsonArray[0]
            .jsonObject["id"]!!.jsonPrimitive.content

        assertEquals(longId.take(40), idFor(TestCatalogs.GPT_4O))
        assertEquals(longId, idFor(model))
    }

    @Test
    fun `same-model tool call ids are not normalized`() {
        val id = "call_123|fc_123"
        val b = body(
            normalizeContext(
                Context(
                    messages = listOf(
                        AssistantMessage(
                            content = listOf(ToolCall(id, "read", JsonObject(emptyMap()))),
                            api = "openai-completions",
                            provider = "zai",
                            model = "glm-5.2",
                            stopReason = StopReason.TOOL_USE
                        ),
                        ToolResultMessage(id, "read", listOf(TextContent("done")))
                    )
                )
            )
        )
        val messages = b["messages"]!!.jsonArray
        assertEquals(
            id,
            messages[0].jsonObject["tool_calls"]!!.jsonArray[0].jsonObject["id"]!!
                .jsonPrimitive.content
        )
        assertEquals(id, messages[1].jsonObject["tool_call_id"]!!.jsonPrimitive.content)
    }

    @Test
    fun `cross-model thinking is dropped on replay`() {
        val b = body(
            normalizeContext(
                Context(
                    messages = listOf(
                        AssistantMessage(
                            content = listOf(
                                ThinkingContent(
                                    "let me think",
                                    thinkingSignature = "reasoning_content"
                                ),
                                TextContent("answer")
                            ),
                            api = "openai-completions",
                            provider = "github-copilot",
                            model = "gpt-4o",
                            stopReason = StopReason.STOP
                        )
                    )
                )
            )
        )
        val assistant = b["messages"]!!.jsonArray[0].jsonObject
        assertEquals("answer", assistant["content"]!!.jsonPrimitive.content)
        assertFalse(assistant.containsKey("reasoning_content"))
    }

    @Test
    fun `prompt cache key sent for direct openai requests when caching enabled`() {
        val b = body(
            normalizeContext(Context(messages = listOf(UserMessage.ofText("hi")))),
            OpenAiCompletionsOptions(apiKey = "k", sessionId = "session-123"),
            openaiModel
        )
        assertEquals("session-123", b["prompt_cache_key"]!!.jsonPrimitive.content)
        assertFalse(b.containsKey("prompt_cache_retention"))
    }

    @Test
    fun `prompt cache retention 24h for long cache retention on direct openai`() {
        val b = body(
            normalizeContext(Context(messages = listOf(UserMessage.ofText("hi")))),
            OpenAiCompletionsOptions(
                apiKey = "k",
                sessionId = "session-456",
                cacheRetention = CacheRetention.LONG
            ),
            openaiModel
        )
        assertEquals("session-456", b["prompt_cache_key"]!!.jsonPrimitive.content)
        assertEquals("24h", b["prompt_cache_retention"]!!.jsonPrimitive.content)
    }

    @Test
    fun `prompt cache key clamped to 64 code points`() {
        val b = body(
            normalizeContext(Context(messages = listOf(UserMessage.ofText("hi")))),
            OpenAiCompletionsOptions(apiKey = "k", sessionId = "x".repeat(67)),
            openaiModel
        )
        assertEquals("x".repeat(64), b["prompt_cache_key"]!!.jsonPrimitive.content)
    }

    @Test
    fun `prompt cache fields omitted when cache retention none`() {
        val b = body(
            normalizeContext(Context(messages = listOf(UserMessage.ofText("hi")))),
            OpenAiCompletionsOptions(
                apiKey = "k",
                sessionId = "session-789",
                cacheRetention = CacheRetention.NONE
            ),
            openaiModel
        )
        assertFalse(b.containsKey("prompt_cache_key"))
        assertFalse(b.containsKey("prompt_cache_retention"))
    }

    @Test
    fun `prompt cache fields omitted for proxy without long retention support`() {
        val proxy = openaiModel.copy(
            baseUrl = "https://proxy.example.com/v1",
            compat = openaiModel.compat.copy(supportsLongCacheRetention = false)
        )
        val b = body(
            normalizeContext(Context(messages = listOf(UserMessage.ofText("hi")))),
            OpenAiCompletionsOptions(
                apiKey = "k",
                sessionId = "session-proxy",
                cacheRetention = CacheRetention.LONG
            ),
            proxy
        )
        assertFalse(b.containsKey("prompt_cache_key"))
        assertFalse(b.containsKey("prompt_cache_retention"))
    }

    @Test
    fun `pi cache retention env resolves long for direct openai`() {
        val b = body(
            normalizeContext(Context(messages = listOf(UserMessage.ofText("hi")))),
            OpenAiCompletionsOptions(
                apiKey = "k",
                sessionId = "session-env",
                env = mapOf("PI_CACHE_RETENTION" to "long")
            ),
            openaiModel
        )
        assertEquals("session-env", b["prompt_cache_key"]!!.jsonPrimitive.content)
        assertEquals("24h", b["prompt_cache_retention"]!!.jsonPrimitive.content)
    }

    @Test
    fun `prompt cache retention sent for proxy that supports long retention`() {
        val proxy = openaiModel.copy(baseUrl = "https://proxy.example.com/v1")
        val b = body(
            normalizeContext(Context(messages = listOf(UserMessage.ofText("hi")))),
            OpenAiCompletionsOptions(
                apiKey = "k",
                sessionId = "session-proxy",
                cacheRetention = CacheRetention.LONG
            ),
            proxy
        )
        assertEquals("session-proxy", b["prompt_cache_key"]!!.jsonPrimitive.content)
        assertEquals("24h", b["prompt_cache_retention"]!!.jsonPrimitive.content)
    }

    @Test
    fun `prompt cache key mode disabled omits the key with retention on`() {
        val openai = openaiModel.copy(
            compat = openaiModel.compat.copy(
                promptCacheKeyMode = PromptCacheKeyMode.DISABLED
            )
        )
        val b = body(
            normalizeContext(Context(messages = listOf(UserMessage.ofText("hi")))),
            OpenAiCompletionsOptions(
                apiKey = "k",
                sessionId = "session-disabled",
                cacheRetention = CacheRetention.LONG
            ),
            openai
        )
        assertFalse(b.containsKey("prompt_cache_key"))
    }

    @Test
    fun `prompt cache key mode enabled sends the key for a proxy`() {
        val proxy = openaiModel.copy(
            baseUrl = "https://proxy.example.com/v1",
            compat = openaiModel.compat.copy(
                promptCacheKeyMode = PromptCacheKeyMode.ENABLED,
                supportsLongCacheRetention = false
            )
        )
        val b = body(
            normalizeContext(Context(messages = listOf(UserMessage.ofText("hi")))),
            OpenAiCompletionsOptions(apiKey = "k", sessionId = "session-enabled"),
            proxy
        )
        assertEquals("session-enabled", b["prompt_cache_key"]!!.jsonPrimitive.content)
    }

    @Test
    fun `prompt cache key auto omits the key for a short-lived proxy cache`() {
        val proxy = openaiModel.copy(
            baseUrl = "https://proxy.example.com/v1",
            compat = openaiModel.compat.copy(
                promptCacheKeyMode = PromptCacheKeyMode.AUTO,
                supportsLongCacheRetention = false
            )
        )
        val b = body(
            normalizeContext(Context(messages = listOf(UserMessage.ofText("hi")))),
            OpenAiCompletionsOptions(apiKey = "k", sessionId = "session-auto"),
            proxy
        )
        assertFalse(b.containsKey("prompt_cache_key"))
    }

    private val openrouterAnthropic = works.resolve.pathfinder.ai.Model(
        id = "anthropic/claude-sonnet-4",
        name = "Claude Sonnet 4",
        api = "openai-completions",
        provider = "openrouter",
        baseUrl = "https://example.com/v1",
        reasoning = true,
        compat = works.resolve.pathfinder.ai.OpenAiCompletionsCompat(
            cacheControlFormat = CacheControlFormat.ANTHROPIC
        )
    )

    private val cacheTool = Tool(name = "read", description = "Read a file", parameters = schema)

    private fun cacheControlOf(element: JsonElement): JsonObject? =
        (element as? JsonObject)?.get("cache_control") as? JsonObject

    private fun assertAnthropicCacheMarkers(b: JsonObject, expectedTtl: String?) {
        val expected = buildJsonObject {
            put("type", "ephemeral")
            expectedTtl?.let { put("ttl", it) }
        }

        val messages = b["messages"]!!.jsonArray
        val instruction = messages.first {
            (it as? JsonObject)?.get("role")?.jsonPrimitive?.content in
                listOf("system", "developer")
        }.jsonObject
        val instructionContent = instruction["content"]!!.jsonArray
        assertEquals("text", instructionContent[0].jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals(
            "System prompt",
            instructionContent[0].jsonObject["text"]!!.jsonPrimitive.content
        )
        assertEquals(expected, cacheControlOf(instructionContent[0]))

        val tools = b["tools"]!!.jsonArray
        assertEquals(1, tools.size)
        assertEquals(expected, cacheControlOf(tools[0]))

        val last = messages.last().jsonObject
        assertEquals("user", last["role"]!!.jsonPrimitive.content)
        assertEquals(expected, cacheControlOf(last["content"]!!.jsonArray[0]))
    }

    @Test
    fun `anthropic cache markers applied when compat enables them`() {
        val b = body(
            normalizeContext(
                Context(
                    systemPrompt = "System prompt",
                    messages = listOf(UserMessage.ofText("Hello")),
                    tools = listOf(cacheTool)
                )
            ),
            model = openrouterAnthropic
        )
        // Default retention is short: ephemeral marker without a ttl.
        assertAnthropicCacheMarkers(b, expectedTtl = null)
    }

    @Test
    fun `anthropic cache markers carry ttl 1h for long retention when supported`() {
        val b = body(
            normalizeContext(
                Context(
                    systemPrompt = "System prompt",
                    messages = listOf(UserMessage.ofText("Hello")),
                    tools = listOf(cacheTool)
                )
            ),
            OpenAiCompletionsOptions(apiKey = "k", cacheRetention = CacheRetention.LONG),
            openrouterAnthropic
        )
        assertAnthropicCacheMarkers(b, expectedTtl = "1h")
    }

    @Test
    fun `anthropic cache markers omit ttl for long retention without long retention support`() {
        val model = openrouterAnthropic.copy(
            compat = openrouterAnthropic.compat.copy(supportsLongCacheRetention = false)
        )
        val b = body(
            normalizeContext(
                Context(
                    systemPrompt = "System prompt",
                    messages = listOf(UserMessage.ofText("Hello")),
                    tools = listOf(cacheTool)
                )
            ),
            OpenAiCompletionsOptions(apiKey = "k", cacheRetention = CacheRetention.LONG),
            model
        )
        assertAnthropicCacheMarkers(b, expectedTtl = null)
    }

    @Test
    fun `conversation cache marker moves to a tool result`() {
        val b = body(
            normalizeContext(
                Context(
                    systemPrompt = "System prompt",
                    messages = listOf(
                        UserMessage.ofText("Read the file"),
                        AssistantMessage(
                            content = listOf(
                                ToolCall(
                                    "call_1",
                                    "read",
                                    buildJsonObject {
                                        put("path", "README.md")
                                    }
                                )
                            ),
                            api = "openai-completions",
                            provider = "openrouter",
                            model = openrouterAnthropic.id
                        ),
                        ToolResultMessage(
                            toolCallId = "call_1",
                            toolName = "read",
                            content = listOf(TextContent("file contents"))
                        )
                    ),
                    tools = listOf(cacheTool)
                )
            ),
            model = openrouterAnthropic
        )
        val messages = b["messages"]!!.jsonArray
        assertEquals(
            Json.parseToJsonElement("""[{"type":"text","text":"Read the file"}]"""),
            messages[1].jsonObject["content"]
        )
        val toolMessage = messages.last().jsonObject
        assertEquals("tool", toolMessage["role"]!!.jsonPrimitive.content)
        assertEquals(
            buildJsonObject { put("type", "ephemeral") },
            cacheControlOf(toolMessage["content"]!!.jsonArray[0])
        )
    }

    @Test
    fun `anthropic cache markers omitted when cache retention is none`() {
        val b = body(
            normalizeContext(
                Context(
                    systemPrompt = "System prompt",
                    messages = listOf(UserMessage.ofText("Hello")),
                    tools = listOf(cacheTool)
                )
            ),
            OpenAiCompletionsOptions(apiKey = "k", cacheRetention = CacheRetention.NONE),
            openrouterAnthropic
        )
        val messages = b["messages"]!!.jsonArray
        assertEquals("System prompt", messages[0].jsonObject["content"]!!.jsonPrimitive.content)
        assertEquals(
            "Hello",
            messages.last().jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!
                .jsonPrimitive.content
        )
        assertNull(cacheControlOf(b["tools"]!!.jsonArray[0]))
    }

    @Test
    fun `anthropic cache markers omitted for models without anthropic format`() {
        val b = body(
            normalizeContext(
                Context(
                    systemPrompt = "System prompt",
                    messages = listOf(UserMessage.ofText("Hello")),
                    tools = listOf(cacheTool)
                )
            ),
            OpenAiCompletionsOptions(apiKey = "k", cacheRetention = CacheRetention.LONG),
            openaiModel
        )
        val messages = b["messages"]!!.jsonArray
        assertEquals("System prompt", messages[0].jsonObject["content"]!!.jsonPrimitive.content)
        assertEquals(
            "Hello",
            messages.last().jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!
                .jsonPrimitive.content
        )
        assertNull(cacheControlOf(b["tools"]!!.jsonArray[0]))
    }

    // ---------------------------------------------------------------------
    // Cases from pi test/openai-completions-empty-tools.test.ts
    // ---------------------------------------------------------------------

    @Test
    fun `omits tools field when context tools is empty or absent`() {
        val proxy = model.copy(compat = model.compat.copy(requiresToolsWithToolHistory = true))
        val empty = body(
            normalizeContext(
                Context(messages = listOf(UserMessage.ofText("hi")), tools = emptyList())
            ),
            model = proxy
        )
        assertFalse(empty.containsKey("tools"))
        val absent = body(normalizeContext(Context(messages = listOf(UserMessage.ofText("hi")))))
        assertFalse(absent.containsKey("tools"))
    }

    // ---------------------------------------------------------------------
    // Cases from pi test/openai-completions-tool-choice.test.ts (payload side)
    // ---------------------------------------------------------------------

    @Test
    fun `developer role for reasoning models with developer role support`() {
        val reasoning = openaiModel.copy(reasoning = true)
        val b = body(
            normalizeContext(
                Context(
                    systemPrompt = "Follow instructions.",
                    messages = listOf(UserMessage.ofText("hi"))
                )
            ),
            model = reasoning
        )
        assertEquals(
            "developer",
            b["messages"]!!.jsonArray[0].jsonObject["role"]!!.jsonPrimitive.content
        )
    }

    @Test
    fun `uses system for OpenRouter reasoning models unless developer role is opted in`() {
        val routed = openaiModel.copy(
            id = "openai/gpt-5.5",
            provider = "openrouter",
            baseUrl = "https://openrouter.ai/api/v1",
            reasoning = true,
            compat = openaiModel.compat.copy(
                supportsDeveloperRole = null,
                supportsMidConvoSystemMessages = true
            )
        )
        val ctx = normalizeContext(
            Context(
                systemPrompt = "Follow instructions.",
                messages = listOf(
                    UserMessage.ofText("hi"),
                    SystemMessage(listOf(TextContent("New instructions.")))
                )
            )
        )
        fun roles(model: works.resolve.pathfinder.ai.Model) = body(ctx, model = model)
            .getValue("messages").jsonArray.map {
                it.jsonObject.getValue("role").jsonPrimitive.content
            }

        assertEquals(listOf("system", "user", "system"), roles(routed))
        assertEquals(
            listOf("developer", "user", "developer"),
            roles(routed.copy(compat = routed.compat.copy(supportsDeveloperRole = true)))
        )
    }

    @Test
    fun `zai replay keeps reasoning_content and thinking enabled with mapped effort`() {
        val b = body(
            normalizeContext(
                Context(
                    messages = listOf(
                        UserMessage.ofText("Read README.md"),
                        AssistantMessage(
                            content = listOf(
                                ThinkingContent(
                                    "prior reasoning",
                                    thinkingSignature = "reasoning_content"
                                ),
                                ToolCall(
                                    "call_1",
                                    "read",
                                    buildJsonObject {
                                        put("path", "README.md")
                                    }
                                )
                            ),
                            api = "openai-completions",
                            provider = "zai",
                            model = "glm-5.2",
                            stopReason = StopReason.TOOL_USE
                        ),
                        ToolResultMessage("call_1", "read", listOf(TextContent("contents"))),
                        UserMessage.ofText("Continue")
                    )
                )
            ),
            OpenAiCompletionsOptions(apiKey = "k", reasoningEffort = ModelThinkingLevel.HIGH)
        )
        val assistant = b["messages"]!!.jsonArray.first {
            it.jsonObject["role"]!!.jsonPrimitive.content == "assistant"
        }.jsonObject
        assertEquals("prior reasoning", assistant["reasoning_content"]!!.jsonPrimitive.content)
        val thinking = b["thinking"]!!.jsonObject
        assertEquals("enabled", thinking["type"]!!.jsonPrimitive.content)
        assertEquals(false, thinking["clear_thinking"]!!.jsonPrimitive.boolean)
        assertEquals("high", b["reasoning_effort"]!!.jsonPrimitive.content)
    }

    // ---------------------------------------------------------------------
    // Cases from pi test/openai-completions-thinking-as-text.test.ts
    // ---------------------------------------------------------------------

    private fun asTextModel() =
        openaiModel.copy(compat = openaiModel.compat.copy(requiresThinkingAsText = true))

    private fun replayContext(content: List<works.resolve.pathfinder.ai.Content>) =
        normalizeContext(
            Context(
                messages = listOf(
                    UserMessage.ofText("hello"),
                    AssistantMessage(
                        content = content,
                        api = "openai-completions",
                        provider = "openai",
                        model = "gpt-4o",
                        stopReason = StopReason.STOP
                    ),
                    UserMessage.ofText("continue")
                )
            )
        )

    @Test
    fun `requiresThinkingAsText serializes thinking plus text replay as assistant text parts`() {
        val b = body(
            replayContext(
                listOf(ThinkingContent("internal reasoning"), TextContent("visible answer"))
            ),
            model = asTextModel()
        )
        assertEquals(
            Json.parseToJsonElement(
                """[{"type":"text","text":"internal reasoning"},{"type":"text","text":"visible answer"}]"""
            ),
            b["messages"]!!.jsonArray[1].jsonObject["content"]
        )
    }

    @Test
    fun `requiresThinkingAsText serializes thinking-only replay as assistant text parts`() {
        val b = body(
            replayContext(listOf(ThinkingContent("internal reasoning"))),
            model = asTextModel()
        )
        assertEquals(
            Json.parseToJsonElement("""[{"type":"text","text":"internal reasoning"}]"""),
            b["messages"]!!.jsonArray[1].jsonObject["content"]
        )
    }

    @Test
    fun `requiresThinkingAsText replay omits the raw reasoning field`() {
        val b = body(
            replayContext(
                listOf(
                    ThinkingContent("internal reasoning", thinkingSignature = "reasoning_content")
                )
            ),
            model = asTextModel()
        )
        val assistant = b["messages"]!!.jsonArray[1].jsonObject
        assertFalse(assistant.containsKey("reasoning_content"))
        assertFalse(assistant.containsKey("reasoning"))
    }

    // ---------------------------------------------------------------------
    // Catalog-driven cases from pi test/openai-completions-tool-choice.test.ts
    // (DeepSeek max_tokens, Grok Build effort, Xiaomi MiMo replay), using the
    // generated asset like ProviderCatalogTest's realAsset().
    // ---------------------------------------------------------------------

    // ---------------------------------------------------------------------
    // Case from pi test/openai-completions-tool-result-images.test.ts (wire
    // shape only; the images stack itself is unported)
    // ---------------------------------------------------------------------

    @Test
    fun `batches tool-result images after consecutive tool results`() {
        val vision = openaiModel // gpt-4o accepts image input
        val b = body(
            normalizeContext(
                Context(
                    messages = listOf(
                        UserMessage.ofText("Read the images"),
                        AssistantMessage(
                            content = listOf(
                                ToolCall(
                                    "tool-1",
                                    "read",
                                    buildJsonObject {
                                        put("path", "img-1.png")
                                    }
                                ),
                                ToolCall(
                                    "tool-2",
                                    "read",
                                    buildJsonObject {
                                        put("path", "img-2.png")
                                    }
                                )
                            ),
                            api = "openai-completions",
                            provider = vision.provider,
                            model = vision.id,
                            stopReason = StopReason.TOOL_USE
                        ),
                        ToolResultMessage(
                            toolCallId = "tool-1",
                            toolName = "read",
                            content = listOf(
                                TextContent("Read image file [image/png]"),
                                ImageContent("ZmFrZQ==", "image/png")
                            )
                        ),
                        ToolResultMessage(
                            toolCallId = "tool-2",
                            toolName = "read",
                            content = listOf(
                                TextContent("Read image file [image/png]"),
                                ImageContent("ZmFrZQ==", "image/png")
                            )
                        )
                    )
                )
            ),
            model = vision
        )
        val messages = b["messages"]!!.jsonArray
        assertEquals(
            listOf("user", "assistant", "tool", "tool", "user"),
            messages.map { it.jsonObject["role"]!!.jsonPrimitive.content }
        )
        val imageMessage = messages.last().jsonObject
        val imageParts = imageMessage["content"]!!.jsonArray
            .filter { it.jsonObject["type"]!!.jsonPrimitive.content == "image_url" }
        assertEquals(2, imageParts.size)
        assertEquals(
            "data:image/png;base64,ZmFrZQ==",
            imageParts[0].jsonObject["image_url"]!!.jsonObject["url"]!!.jsonPrimitive.content
        )
    }

    private var realCatalog: works.resolve.pathfinder.ai.providers.ProviderCatalog? = null

    private fun realAsset(): works.resolve.pathfinder.ai.providers.ProviderCatalog {
        val file = java.io.File("src/main/assets/models-catalog.json")
        org.junit.Assume.assumeTrue(
            "real catalog asset not found at ${file.absolutePath}",
            file.isFile
        )
        var cached = realCatalog
        if (cached == null) {
            cached = works.resolve.pathfinder.ai.providers.ProviderCatalog.parse(file.readText())
            realCatalog = cached
        }
        return cached
    }

    @Test
    fun `deepseek catalog model sends max_tokens`() {
        val deepseek = realAsset().getProvider("deepseek")!!.model("deepseek-flash")!!
        val b = body(
            normalizeContext(Context(messages = listOf(UserMessage.ofText("hi")))),
            OpenAiCompletionsOptions(apiKey = "k", maxTokens = 123),
            deepseek
        )
        assertEquals(123L, b["max_tokens"]!!.jsonPrimitive.longOrNull)
        assertNull(b["max_completion_tokens"])
    }

    @Test
    fun `opencode grok build omits reasoning effort`() {
        val grok = realAsset().getProvider("opencode")!!.model("grok-build-0.1")!!
        val b = body(
            normalizeContext(Context(messages = listOf(UserMessage.ofText("hi")))),
            OpenAiCompletionsOptions(apiKey = "k", reasoningEffort = ModelThinkingLevel.HIGH),
            grok
        )
        assertFalse(b.containsKey("reasoning_effort"))
    }

    @Test
    fun `xiaomi mimo replay sends empty reasoning_content with deepseek thinking params`() {
        val mimo = realAsset().getProvider("xiaomi")!!.model("mimo-v2.6-pro")!!
        val b = body(
            normalizeContext(
                Context(
                    messages = listOf(
                        UserMessage.ofText("Read README.md"),
                        AssistantMessage(
                            content = listOf(
                                ToolCall(
                                    "call_1",
                                    "read",
                                    buildJsonObject {
                                        put("path", "README.md")
                                    }
                                )
                            ),
                            api = "openai-completions",
                            provider = "xiaomi",
                            model = "mimo-v2.6-pro",
                            stopReason = StopReason.TOOL_USE
                        ),
                        ToolResultMessage("call_1", "read", listOf(TextContent("contents")))
                    )
                )
            ),
            OpenAiCompletionsOptions(apiKey = "k", reasoningEffort = ModelThinkingLevel.HIGH),
            mimo
        )
        val assistant = b["messages"]!!.jsonArray.first {
            it.jsonObject["role"]!!.jsonPrimitive.content == "assistant"
        }.jsonObject
        assertEquals("", assistant["reasoning_content"]!!.jsonPrimitive.content)
        assertEquals("enabled", b["thinking"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertNull(b["reasoning_effort"], "Mimo sends no reasoning effort")
    }

    private fun kimiAdditionContext(): Context {
        val base =
            Tool("base_tool", "The base_tool tool", buildJsonObject { put("type", "object") })
        val late =
            Tool("late_tool", "The late_tool tool", buildJsonObject { put("type", "object") })
        return Context(
            messages = listOf(
                SystemMessage(
                    content = listOf(TextContent("base prompt")),
                    toolsAdded = listOf(base)
                ),
                UserMessage.ofText("before"),
                SystemMessage(
                    content = listOf(TextContent("updated guidance")),
                    toolsAdded = listOf(late)
                )
            )
        )
    }

    private fun toolNames(b: JsonObject): List<String> = b["tools"]!!.jsonArray.map {
        it.jsonObject["function"]!!.jsonObject["name"]!!.jsonPrimitive.content
    }

    @Test
    fun `kimi coding k3 style models keep added tools in later system messages`() {
        for (modelId in listOf("k3", "k3-256k", "kimi-for-coding")) {
            val model = realAsset().getModel("kimi-coding", modelId)!!
            val b = body(normalizeContext(kimiAdditionContext()), model = model)
            assertEquals(listOf("base_tool"), toolNames(b), modelId)
            val messageTools = b["messages"]!!.jsonArray
                .map { it.jsonObject }
                .first { it.containsKey("tools") }
            assertEquals(
                listOf("late_tool"),
                messageTools["tools"]!!.jsonArray.map {
                    it.jsonObject["function"]!!.jsonObject["name"]!!.jsonPrimitive.content
                }
            )
        }
    }

    @Test
    fun `kimi coding highspeed keeps added tools top level`() {
        val model = realAsset().getModel("kimi-coding", "kimi-for-coding-highspeed")!!
        val b = body(normalizeContext(kimiAdditionContext()), model = model)
        assertEquals(listOf("base_tool", "late_tool"), toolNames(b))
        assertTrue(b["messages"]!!.jsonArray.none { it.jsonObject.containsKey("tools") })
    }

    /** Ports openai-completions-vllm-priority: top-level `priority` request field. */
    @Test
    fun `vllm priority sent as the top-level priority field when set`() {
        val prioritized = model.copy(
            compat = model.compat.copy(vllmPriority = 10)
        )
        val b = body(
            normalizeContext(Context(messages = listOf(UserMessage.ofText("hi")))),
            model = prioritized
        )
        assertEquals(10, b["priority"]!!.jsonPrimitive.longOrNull)
    }

    @Test
    fun `priority omitted when vllmPriority is not set`() {
        val b = body(normalizeContext(Context(messages = listOf(UserMessage.ofText("hi")))))
        assertNull(b["priority"])
    }
}
