package works.resolve.pathfinder.ai.api

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import works.resolve.pathfinder.ai.AssistantMessageEvent
import works.resolve.pathfinder.ai.Context
import works.resolve.pathfinder.ai.MaxTokensField
import works.resolve.pathfinder.ai.Model
import works.resolve.pathfinder.ai.ModelThinkingLevel
import works.resolve.pathfinder.ai.SimpleStreamOptions
import works.resolve.pathfinder.ai.ThinkingLevel
import works.resolve.pathfinder.ai.ThinkingLevelMap
import works.resolve.pathfinder.ai.UserMessage
import works.resolve.pathfinder.ai.clampThinkingLevel
import works.resolve.pathfinder.ai.providers.ProviderCatalog
import works.resolve.pathfinder.ai.testing.FakeTransport
import works.resolve.pathfinder.ai.testing.sse
import works.resolve.pathfinder.ai.utils.normalizeContext

class OpenAiCompletionsThinkingBudgetTest {
    private val catalog = ProviderCatalog.parse(
        """
        {"providers":[{
          "id":"qwen-test", "name":"Qwen Test", "baseUrl":"https://qwen.test/v1",
          "models":[
            {
              "id":"toggle", "name":"Toggle", "api":"openai-completions", "reasoning":true,
              "contextWindow":131072, "maxTokens":16384,
              "compat":{"thinkingFormat":"qwen", "supportsReasoningEffort":false,
                        "thinkingTokenBudgetField":"thinking_budget"}
            },
            {
              "id":"effort", "name":"Effort", "api":"openai-completions", "reasoning":true,
              "contextWindow":131072, "maxTokens":16384,
              "thinkingLevelMap":{"minimal":null, "low":"low", "medium":"medium", "high":null, "xhigh":"xhigh"},
              "compat":{"thinkingFormat":"qwen", "supportsReasoningEffort":true}
            }
          ]
        }]}
        """.trimIndent()
    )
    private val budgetModel = checkNotNull(catalog.getModel("qwen-test", "toggle"))
    private val effortModel = checkNotNull(catalog.getModel("qwen-test", "effort"))
    private val context = normalizeContext(Context(messages = listOf(UserMessage.ofText("hi"))))

    private suspend fun streamSimple(model: Model, options: SimpleStreamOptions): JsonObject {
        val transport = FakeTransport()
        transport.enqueueResponse(
            sse("""{"choices":[{"delta":{},"finish_reason":"stop"}]}""", "[DONE]")
        )
        val events = OpenAiCompletionsApi(transport)
            .streamSimple(model, context, options.copy(apiKey = "test"))
            .toList()
        assertIs<AssistantMessageEvent.Done>(events.last())
        return Json.parseToJsonElement(transport.requests.single().body.decodeToString()).jsonObject
    }

    private fun body(options: OpenAiCompletionsOptions, model: Model = budgetModel): JsonObject =
        OpenAiCompletionsPayload.buildRequestBody(model, context, options)

    @Test
    fun `toggle only model sends the catalog budget field with the default medium budget`() =
        runTest {
            val payload =
                streamSimple(budgetModel, SimpleStreamOptions(reasoning = ThinkingLevel.MEDIUM))
            assertEquals(JsonPrimitive(true), payload["enable_thinking"])
            assertEquals(JsonPrimitive(8192), payload["thinking_budget"])
            assertNull(payload["reasoning_effort"])
        }

    @Test
    fun `streamSimple forwards the custom budget without growing the output limit`() = runTest {
        val options = SimpleStreamOptions(
            reasoning = ThinkingLevel.MEDIUM,
            maxTokens = 4096,
            thinkingBudgets = mapOf(ThinkingLevel.MEDIUM to 3000)
        )
        val payload = streamSimple(budgetModel, options)
        assertEquals(JsonPrimitive(3000), payload["thinking_budget"])
        assertEquals(JsonPrimitive(4096), payload["max_completion_tokens"])
    }

    @Test
    fun `streamSimple leaves answer room under the context clamped limit`() = runTest {
        val model = budgetModel.copy(contextWindow = 8192)
        val payload = streamSimple(model, SimpleStreamOptions(reasoning = ThinkingLevel.HIGH))
        val limit = payload.getValue("max_completion_tokens").jsonPrimitive.int
        assertTrue(limit < model.maxTokens)
        assertEquals(JsonPrimitive(limit - 1024), payload["thinking_budget"])
    }

    @Test
    fun `caller limits leave 1024 answer tokens with either max tokens field`() {
        val options =
            OpenAiCompletionsOptions(reasoningEffort = ModelThinkingLevel.MEDIUM, maxTokens = 8500)
        for (field in MaxTokensField.entries) {
            val model = budgetModel.copy(compat = budgetModel.compat.copy(maxTokensField = field))
            val payload = body(options, model)
            assertEquals(JsonPrimitive(8500), payload[field.name.lowercase()])
            assertEquals(JsonPrimitive(7476), payload["thinking_budget"])
        }
    }

    @Test
    fun `without a caller limit the model max tokens caps the budget`() {
        val payload = body(OpenAiCompletionsOptions(reasoningEffort = ModelThinkingLevel.HIGH))
        assertEquals(JsonPrimitive(15360), payload["thinking_budget"])
        assertNull(payload["max_completion_tokens"])
    }

    @Test
    fun `xhigh and max use the high budget`() = runTest {
        val model = budgetModel.copy(
            thinkingLevelMap = ThinkingLevelMap.of(
                ModelThinkingLevel.XHIGH to "xhigh",
                ModelThinkingLevel.MAX to "max"
            )
        )
        for (level in listOf(ThinkingLevel.XHIGH, ThinkingLevel.MAX)) {
            val options =
                SimpleStreamOptions(
                    reasoning = level,
                    thinkingBudgets = mapOf(ThinkingLevel.HIGH to 6000)
                )
            assertEquals(JsonPrimitive(6000), streamSimple(model, options)["thinking_budget"])
        }
    }

    @Test
    fun `omits a nonpositive budget without disabling the toggle`() {
        val options = OpenAiCompletionsOptions(reasoningEffort = ModelThinkingLevel.HIGH)
        for (request in listOf(
            options.copy(maxTokens = 1024),
            options.copy(thinkingBudgets = mapOf(ThinkingLevel.HIGH to 0))
        )) {
            val payload = body(request)
            assertEquals(JsonPrimitive(true), payload["enable_thinking"])
            assertNull(payload["thinking_budget"])
        }
    }

    @Test
    fun `off and non reasoning requests have no budget even when the field is configured`() {
        val off = body(OpenAiCompletionsOptions(reasoningEffort = ModelThinkingLevel.OFF))
        assertEquals(JsonPrimitive(false), off["enable_thinking"])
        assertNull(off["thinking_budget"])
        val nonReasoning = body(
            OpenAiCompletionsOptions(reasoningEffort = ModelThinkingLevel.HIGH),
            budgetModel.copy(reasoning = false)
        )
        assertNull(nonReasoning["enable_thinking"])
        assertNull(nonReasoning["thinking_budget"])
    }

    @Test
    fun `effort model uses its supported effort or the off toggle without a budget`() = runTest {
        val on = streamSimple(effortModel, SimpleStreamOptions(reasoning = ThinkingLevel.HIGH))
        assertEquals(JsonPrimitive(true), on["enable_thinking"])
        assertEquals(JsonPrimitive("xhigh"), on["reasoning_effort"])
        assertNull(on["thinking_budget"])

        assertEquals(
            ModelThinkingLevel.OFF,
            clampThinkingLevel(effortModel, ModelThinkingLevel.OFF)
        )
        val off = streamSimple(effortModel, SimpleStreamOptions())
        assertEquals(JsonPrimitive(false), off["enable_thinking"])
        assertNull(off["reasoning_effort"])
        assertNull(off["thinking_budget"])
    }
}
