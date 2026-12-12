package works.resolve.pathfinder.ai.api

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import works.resolve.pathfinder.ai.ChatTemplateKwargValue
import works.resolve.pathfinder.ai.Context
import works.resolve.pathfinder.ai.Model
import works.resolve.pathfinder.ai.ModelThinkingLevel
import works.resolve.pathfinder.ai.OpenAiCompletionsCompat
import works.resolve.pathfinder.ai.ThinkingFormat
import works.resolve.pathfinder.ai.ThinkingLevelMap
import works.resolve.pathfinder.ai.UserMessage
import works.resolve.pathfinder.ai.utils.normalizeContext

class OpenAiCompletionsThinkingFormatsTest {

    private fun model(
        format: ThinkingFormat,
        map: ThinkingLevelMap? = null,
        supportsReasoningEffort: Boolean = true,
        chatTemplateArgs: Map<String, ChatTemplateKwargValue> = emptyMap()
    ): Model = Model(
        id = "test-model",
        name = "Test",
        api = "openai-completions",
        provider = "test",
        baseUrl = "https://example.invalid",
        reasoning = true,
        thinkingLevelMap = map,
        compat = OpenAiCompletionsCompat(
            supportsStore = false,
            supportsReasoningEffort = supportsReasoningEffort,
            thinkingFormat = format,
            chatTemplateArgs = chatTemplateArgs
        )
    )

    private fun body(model: Model, effort: ModelThinkingLevel? = null): JsonObject =
        OpenAiCompletionsPayload.buildRequestBody(
            model,
            normalizeContext(Context(messages = listOf(UserMessage.ofText("hi")))),
            OpenAiCompletionsOptions(apiKey = "k", reasoningEffort = effort)
        )

    @Test
    fun `qwen enables thinking and maps effort`() {
        val b = body(model(ThinkingFormat.QWEN), ModelThinkingLevel.HIGH)
        assertEquals(true, b["enable_thinking"]!!.jsonPrimitive.booleanOrNull)
        assertEquals("high", b["reasoning_effort"]!!.jsonPrimitive.content)
    }

    @Test
    fun `qwen disables thinking without effort`() {
        val b = body(model(ThinkingFormat.QWEN))
        assertEquals(false, b["enable_thinking"]!!.jsonPrimitive.booleanOrNull)
        assertFalse(b.containsKey("reasoning_effort"))
    }

    @Test
    fun `qwen without effort support sends only the toggle`() {
        val b =
            body(
                model(ThinkingFormat.QWEN, supportsReasoningEffort = false),
                ModelThinkingLevel.HIGH
            )
        assertEquals(true, b["enable_thinking"]!!.jsonPrimitive.booleanOrNull)
        assertFalse(b.containsKey("reasoning_effort"))
    }

    @Test
    fun `deepseek enabled thinking`() {
        val b = body(
            model(
                ThinkingFormat.DEEPSEEK,
                map = ThinkingLevelMap.of(ModelThinkingLevel.HIGH to "high")
            ),
            ModelThinkingLevel.HIGH
        )
        assertEquals("enabled", b["thinking"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("high", b["reasoning_effort"]!!.jsonPrimitive.content)
    }

    @Test
    fun `deepseek disabled when map absent`() {
        val b = body(model(ThinkingFormat.DEEPSEEK))
        assertEquals("disabled", b["thinking"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertFalse(b.containsKey("reasoning_effort"))
    }

    @Test
    fun `deepseek disabled when off entry is a string`() {
        val b = body(
            model(
                ThinkingFormat.DEEPSEEK,
                map = ThinkingLevelMap.of(ModelThinkingLevel.OFF to "none")
            )
        )
        assertEquals("disabled", b["thinking"]!!.jsonObject["type"]!!.jsonPrimitive.content)
    }

    @Test
    fun `deepseek skips disabled object when off entry is explicit null`() {
        val b = body(
            model(
                ThinkingFormat.DEEPSEEK,
                map = ThinkingLevelMap.of(ModelThinkingLevel.OFF to null)
            )
        )
        assertFalse(b.containsKey("thinking"))
        assertFalse(b.containsKey("reasoning_effort"))
    }

    @Test
    fun `deepseek without effort support omits reasoning_effort`() {
        val b =
            body(
                model(ThinkingFormat.DEEPSEEK, supportsReasoningEffort = false),
                ModelThinkingLevel.HIGH
            )
        assertEquals("enabled", b["thinking"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertFalse(b.containsKey("reasoning_effort"))
    }

    @Test
    fun `openrouter sends mapped effort`() {
        val b = body(
            model(
                ThinkingFormat.OPENROUTER,
                map = ThinkingLevelMap.of(ModelThinkingLevel.HIGH to "high")
            ),
            ModelThinkingLevel.HIGH
        )
        assertEquals("high", b["reasoning"]!!.jsonObject["effort"]!!.jsonPrimitive.content)
    }

    @Test
    fun `openrouter defaults off effort to none when map absent`() {
        val b = body(model(ThinkingFormat.OPENROUTER))
        assertEquals("none", b["reasoning"]!!.jsonObject["effort"]!!.jsonPrimitive.content)
    }

    @Test
    fun `openrouter uses mapped off value`() {
        val b = body(
            model(
                ThinkingFormat.OPENROUTER,
                map = ThinkingLevelMap.of(ModelThinkingLevel.OFF to "off")
            )
        )
        assertEquals("off", b["reasoning"]!!.jsonObject["effort"]!!.jsonPrimitive.content)
    }

    @Test
    fun `openrouter omits reasoning when off entry is explicit null`() {
        val b = body(
            model(
                ThinkingFormat.OPENROUTER,
                map = ThinkingLevelMap.of(ModelThinkingLevel.OFF to null)
            )
        )
        assertFalse(b.containsKey("reasoning"))
        assertFalse(b.containsKey("reasoning_effort"))
    }

    @Test
    fun `together enables reasoning with effort`() {
        val b = body(
            model(
                ThinkingFormat.TOGETHER,
                map = ThinkingLevelMap.of(ModelThinkingLevel.HIGH to "high")
            ),
            ModelThinkingLevel.HIGH
        )
        assertEquals(true, b["reasoning"]!!.jsonObject["enabled"]!!.jsonPrimitive.booleanOrNull)
        assertEquals("high", b["reasoning_effort"]!!.jsonPrimitive.content)
    }

    @Test
    fun `together disables reasoning without effort`() {
        val b = body(model(ThinkingFormat.TOGETHER))
        assertEquals(false, b["reasoning"]!!.jsonObject["enabled"]!!.jsonPrimitive.booleanOrNull)
        assertFalse(b.containsKey("reasoning_effort"))
    }

    @Test
    fun `together without effort support omits reasoning_effort`() {
        val b =
            body(
                model(ThinkingFormat.TOGETHER, supportsReasoningEffort = false),
                ModelThinkingLevel.HIGH
            )
        assertEquals(true, b["reasoning"]!!.jsonObject["enabled"]!!.jsonPrimitive.booleanOrNull)
        assertFalse(b.containsKey("reasoning_effort"))
    }

    @Test
    fun `ant-ling compatibility alias emits the same toggle as deepseek`() {
        for (format in listOf(ThinkingFormat.ANT_LING, ThinkingFormat.DEEPSEEK)) {
            val m = model(format, supportsReasoningEffort = false)
            for ((effort, expected) in listOf(
                ModelThinkingLevel.HIGH to "enabled",
                null to "disabled"
            )) {
                val b = body(m, effort)
                assertEquals(expected, b["thinking"]!!.jsonObject["type"]!!.jsonPrimitive.content)
                assertFalse(b.containsKey("reasoning"))
                assertFalse(b.containsKey("reasoning_effort"))
            }
        }
    }

    private fun basetenModel() = model(
        ThinkingFormat.BASETEN,
        map = ThinkingLevelMap.of(
            ModelThinkingLevel.OFF to "none",
            ModelThinkingLevel.HIGH to "high"
        ),
        chatTemplateArgs = mapOf(
            "enable_thinking" to ChatTemplateKwargValue.Ref("thinking.enabled")
        )
    )

    @Test
    fun `sends Baseten chat_template_args with reasoning effort`() {
        val b = body(basetenModel(), ModelThinkingLevel.HIGH)
        val args = b["chat_template_args"]!!.jsonObject
        assertEquals(true, args["enable_thinking"]!!.jsonPrimitive.booleanOrNull)
        assertEquals("high", b["reasoning_effort"]!!.jsonPrimitive.content)
    }

    @Test
    fun `disables Baseten opt-in reasoning when thinking is off`() {
        val b = body(basetenModel())
        val args = b["chat_template_args"]!!.jsonObject
        assertEquals(false, args["enable_thinking"]!!.jsonPrimitive.booleanOrNull)
        assertEquals("none", b["reasoning_effort"]!!.jsonPrimitive.content)
    }

    @Test
    fun `baseten reasoning_effort falls back to level name when map absent`() {
        val m = model(
            ThinkingFormat.BASETEN,
            chatTemplateArgs = mapOf(
                "enable_thinking" to ChatTemplateKwargValue.Ref("thinking.enabled")
            )
        )
        val b = body(m, ModelThinkingLevel.HIGH)
        assertEquals("high", b["reasoning_effort"]!!.jsonPrimitive.content)
        // Off with no map: pi leaves reasoning_effort unset (requestedEffort is undefined).
        val bOff = body(m)
        assertFalse(bOff.containsKey("reasoning_effort"))
        assertEquals(
            false,
            bOff["chat_template_args"]!!.jsonObject["enable_thinking"]!!.jsonPrimitive.booleanOrNull
        )
    }

    @Test
    fun `baseten omitWhenOff drops the kwarg when thinking is off`() {
        val m = model(
            ThinkingFormat.BASETEN,
            chatTemplateArgs = mapOf(
                "effort" to ChatTemplateKwargValue.Ref("thinking.effort", omitWhenOff = true),
                "enable_thinking" to ChatTemplateKwargValue.Ref("thinking.enabled")
            )
        )
        val bOn = body(m, ModelThinkingLevel.HIGH)
        assertEquals(
            "high",
            bOn["chat_template_args"]!!.jsonObject["effort"]!!.jsonPrimitive.content
        )
        val bOff = body(m)
        assertFalse(bOff["chat_template_args"]!!.jsonObject.containsKey("effort"))
    }

    @Test
    fun `baseten scalar kwargs pass through and empty args are omitted`() {
        val m = model(
            ThinkingFormat.BASETEN,
            chatTemplateArgs = mapOf(
                "temperature" to ChatTemplateKwargValue.of(0.5),
                "label" to ChatTemplateKwargValue.of("x")
            )
        )
        val b = body(m, ModelThinkingLevel.HIGH)
        assertEquals(
            0.5,
            b["chat_template_args"]!!.jsonObject["temperature"]!!.jsonPrimitive.content.toDouble()
        )
        assertEquals("x", b["chat_template_args"]!!.jsonObject["label"]!!.jsonPrimitive.content)

        val empty = body(model(ThinkingFormat.BASETEN), ModelThinkingLevel.HIGH)
        assertFalse(empty.containsKey("chat_template_args"))
    }

    @Test
    fun `non-reasoning model sends no thinking params`() {
        val m = model(ThinkingFormat.QWEN).copy(reasoning = false)
        val b = body(m, ModelThinkingLevel.HIGH)
        assertFalse(b.containsKey("enable_thinking"))
        assertFalse(b.containsKey("reasoning_effort"))
    }

    @Test
    fun `openrouter never emits reasoning_effort`() {
        for (effort in listOf(null, ModelThinkingLevel.HIGH)) {
            assertFalse(
                body(model(ThinkingFormat.OPENROUTER), effort).containsKey("reasoning_effort")
            )
        }
    }

    // pi test/openai-completions-tool-choice.test.ts "omits reasoning effort for
    // OpenCode Grok Build": the OPENAI format without effort support sends no
    // thinking params at all (also covered against the real catalog asset in
    // OpenAiCompletionsPayloadTest).
    @Test
    fun `openai format without effort support sends no thinking params`() {
        val b =
            body(
                model(ThinkingFormat.OPENAI, supportsReasoningEffort = false),
                ModelThinkingLevel.HIGH
            )
        assertFalse(b.containsKey("reasoning_effort"))
        assertFalse(b.containsKey("thinking"))
    }
}
