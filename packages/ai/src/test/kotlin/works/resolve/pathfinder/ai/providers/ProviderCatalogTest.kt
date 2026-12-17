package works.resolve.pathfinder.ai.providers

import java.io.File
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assume.assumeTrue
import works.resolve.pathfinder.ai.CacheControlFormat
import works.resolve.pathfinder.ai.ChatTemplateKwargValue
import works.resolve.pathfinder.ai.Context
import works.resolve.pathfinder.ai.InputModality
import works.resolve.pathfinder.ai.MaxTokensField
import works.resolve.pathfinder.ai.Model
import works.resolve.pathfinder.ai.ModelImageResizeOptions
import works.resolve.pathfinder.ai.ModelThinkingLevel
import works.resolve.pathfinder.ai.Models
import works.resolve.pathfinder.ai.ThinkingFormat
import works.resolve.pathfinder.ai.ThinkingLevelMap
import works.resolve.pathfinder.ai.api.ChatApiRegistry
import works.resolve.pathfinder.ai.auth.ApiKeyCredential
import works.resolve.pathfinder.ai.auth.CatalogProviderAuth
import works.resolve.pathfinder.ai.auth.InMemoryCredentialStore
import works.resolve.pathfinder.ai.auth.ModelAuth
import works.resolve.pathfinder.ai.getSupportedThinkingLevels
import works.resolve.pathfinder.ai.testing.FakeTransport
import works.resolve.pathfinder.ai.testing.TestCatalogs

class ProviderCatalogTest {

    @Test
    fun `parses provider identity, auth prompts, and bearer header override`() {
        val catalog = ProviderCatalog.parse(
            """
            {
              "generatedAt": "now",
              "providers": [
                {
                  "id": "cf",
                  "name": "Cloudflare AI Gateway",
                  "baseUrl": "https://gateway.test/v1",
                  "bearerHeaderName": "cf-aig-authorization",
                  "auth": {
                    "label": "Cloudflare API key",
                    "prompts": [
                      {"envKey": "CLOUDFLARE_API_KEY", "message": "Enter Cloudflare API key", "secret": true},
                      {"envKey": "CLOUDFLARE_ACCOUNT_ID", "message": "Enter account ID", "secret": false}
                    ]
                  },
                  "models": []
                }
              ]
            }
            """
        )
        val provider = catalog.getProvider("cf")!!
        assertEquals("Cloudflare AI Gateway", provider.name)
        assertEquals("cf-aig-authorization", provider.bearerHeaderName)
        assertEquals("Cloudflare API key", provider.auth.label)
        assertEquals(
            listOf(
                AuthPrompt("CLOUDFLARE_API_KEY", "Enter Cloudflare API key", secret = true),
                AuthPrompt("CLOUDFLARE_ACCOUNT_ID", "Enter account ID", secret = false)
            ),
            provider.auth.prompts
        )
        assertNull(catalog.getProvider("missing"))
    }

    @Test
    fun `catalog credentials resolve to normal api keys or gateway headers`() = runTest {
        val gateway = TestCatalogs.CLOUDFLARE
        val plain = TestCatalogs.ZAI
        val env = mapOf("CLOUDFLARE_ACCOUNT_ID" to "acct", "CLOUDFLARE_GATEWAY_ID" to "gw")
        val credentials = InMemoryCredentialStore()
        credentials.modify(gateway.id) { ApiKeyCredential(key = "cf-key", env = env) }
        credentials.modify(plain.id) { ApiKeyCredential(key = "sk-key") }
        val providers = listOf(gateway, plain).map { entry ->
            entry.toRuntimeProvider(FakeTransport(), CatalogProviderAuth(entry))
        }
        val models = Models(providers, credentials = credentials)

        val gatewayAuth = assertNotNull(models.getAuth(gateway.id))
        assertEquals(
            ModelAuth(
                headers = mapOf(
                    "cf-aig-authorization" to "Bearer cf-key",
                    "Authorization" to null,
                    "x-api-key" to null
                )
            ),
            gatewayAuth.auth
        )
        assertEquals(env, gatewayAuth.env)
        assertEquals(ModelAuth(apiKey = "sk-key"), models.getAuth(plain.id)?.auth)
    }

    @Test
    fun `parses every compat flag, chatTemplateArgs ref and scalar, and model headers`() {
        val catalog = ProviderCatalog.parse(
            """
            {
              "providers": [
                {
                  "id": "p1", "name": "P1", "baseUrl": "https://p1.test/v1",
                  "models": [
                    {
                      "id": "m1", "name": "M1", "api": "openai-completions",
                      "baseUrl": "https://override.test/v1",
                      "reasoning": true,
                      "thinkingLevelMap": {"off": "none", "high": "high"},
                      "input": ["text", "image"],
                      "cost": {"input": 1.5, "output": 3.0, "cacheRead": 0.2, "cacheWrite": 0.4},
                      "contextWindow": 123456, "maxTokens": 4096,
                      "headers": {"X-Custom": "v1", "Accept": "application/json"},
                      "compat": {
                        "supportsStore": false,
                        "supportsDeveloperRole": false,
                        "supportsReasoningEffort": false,
                        "supportsUsageInStreaming": false,
                        "supportsFinishReason": false,
                        "maxTokensField": "max_tokens",
                        "requiresToolResultName": true,
                        "requiresThinkingAsText": true,
                        "thinkingFormat": "qwen",
                        "zaiToolStream": true,
                        "chatTemplateArgs": {
                          "enable_thinking": {"${'$'}var": "thinking.enabled", "omitWhenOff": true},
                          "temperature": 0.7
                        },
                        "supportsStrictMode": true,
                        "cacheControlFormat": "anthropic"
                      }
                    }
                  ]
                }
              ]
            }
            """
        )
        val model = catalog.getModel("p1", "m1")!!
        assertEquals("openai-completions", model.api)
        assertEquals("p1", model.provider, "model provider falls back to the owner provider id")
        assertEquals("https://override.test/v1", model.baseUrl)
        assertTrue(model.reasoning)
        assertEquals(listOf(InputModality.TEXT, InputModality.IMAGE), model.input)
        assertEquals(1.5, model.cost.input)
        assertEquals(3.0, model.cost.output)
        assertEquals(0.2, model.cost.cacheRead)
        assertEquals(0.4, model.cost.cacheWrite)
        assertEquals(123456, model.contextWindow)
        assertEquals(4096, model.maxTokens)
        assertEquals(mapOf("X-Custom" to "v1", "Accept" to "application/json"), model.headers)

        val compat = model.compat
        assertFalse(compat.supportsStore)
        assertEquals(false, compat.supportsDeveloperRole)
        assertFalse(compat.supportsReasoningEffort)
        assertFalse(compat.supportsUsageInStreaming)
        assertFalse(compat.supportsFinishReason)
        assertEquals(MaxTokensField.MAX_TOKENS, compat.maxTokensField)
        assertTrue(compat.requiresToolResultName)
        assertTrue(compat.requiresThinkingAsText)
        assertEquals(ThinkingFormat.QWEN, compat.thinkingFormat)
        assertTrue(compat.zaiToolStream)
        assertTrue(compat.supportsStrictMode)
        assertEquals(CacheControlFormat.ANTHROPIC, compat.cacheControlFormat)
        assertEquals(
            ChatTemplateKwargValue.Ref(varName = "thinking.enabled", omitWhenOff = true),
            compat.chatTemplateArgs["enable_thinking"]
        )
        assertEquals(
            ChatTemplateKwargValue.Scalar(JsonPrimitive(0.7)),
            compat.chatTemplateArgs["temperature"]
        )
    }

    @Test
    fun `completions cacheControlFormat parses and openrouter anthropic detection applies`() {
        val catalog = ProviderCatalog.parse(
            """
            {
              "providers": [
                {
                  "id": "openrouter", "name": "OR", "baseUrl": "https://openrouter.ai/api/v1",
                  "models": [
                    {"id": "anthropic/claude-sonnet-4", "name": "A", "api": "openai-completions", "contextWindow": 4096, "maxTokens": 4096},
                    {"id": "openai/gpt-4o", "name": "B", "api": "openai-completions", "contextWindow": 4096, "maxTokens": 4096},
                    {
                      "id": "qwen/qwen3", "name": "C", "api": "openai-completions", "contextWindow": 4096, "maxTokens": 4096,
                      "compat": {"cacheControlFormat": "anthropic"}
                    }
                  ]
                },
                {
                  "id": "other", "name": "O", "baseUrl": "https://other.test/v1",
                  "models": [{"id": "anthropic/claude-sonnet-4", "name": "D", "api": "openai-completions", "contextWindow": 4096, "maxTokens": 4096}]
                }
              ]
            }
            """
        )
        assertEquals(
            CacheControlFormat.ANTHROPIC,
            catalog.getModel("openrouter", "anthropic/claude-sonnet-4")!!.compat.cacheControlFormat,
            "openrouter anthropic/* detected"
        )
        assertNull(catalog.getModel("openrouter", "openai/gpt-4o")!!.compat.cacheControlFormat)
        assertEquals(
            CacheControlFormat.ANTHROPIC,
            catalog.getModel("openrouter", "qwen/qwen3")!!.compat.cacheControlFormat,
            "explicit compat overrides detection"
        )
        assertNull(
            catalog.getModel("other", "anthropic/claude-sonnet-4")!!.compat.cacheControlFormat,
            "non-openrouter anthropic model unaffected"
        )
    }

    @Test
    fun `openrouter anthropic models keep anthropic cache control format from the real asset`() {
        // The ~anthropic/*-latest aliases now use the Messages API, where cache
        // control is not a completions compat concern; completions models go
        // through explicit catalog compat and openrouter detection.
        val catalog = realAsset()
        for (id in listOf(
            "~anthropic/claude-fable-latest",
            "~anthropic/claude-haiku-latest",
            "~anthropic/claude-opus-latest",
            "~anthropic/claude-sonnet-latest"
        )) {
            assertEquals("anthropic-messages", catalog.getModel("openrouter", id)!!.api)
        }
        for (id in listOf(
            "anthropic/claude-sonnet-4.5",
            "anthropic/claude-sonnet-4.6:batch"
        )) {
            assertEquals(
                CacheControlFormat.ANTHROPIC,
                catalog.getModel("openrouter", id)!!.compat.cacheControlFormat
            )
        }
        assertNull(catalog.getModel("openrouter", "aion-labs/aion-2.0")!!.compat.cacheControlFormat)
    }

    @Test
    fun `supportsMaxOutputTokens defaults true and parses false for responses models (pi b8b873b98, #8941)`() {
        val catalog = ProviderCatalog.parse(
            """
            {
              "providers": [{
                "id": "p", "name": "P", "baseUrl": "https://p.test/v1",
                "models": [
                  {"id": "a", "name": "A", "api": "openai-responses", "contextWindow": 4096, "maxTokens": 4096,
                   "compat": {"supportsMaxOutputTokens": false}},
                  {"id": "b", "name": "B", "api": "openai-responses", "contextWindow": 4096, "maxTokens": 4096},
                  {"id": "c", "name": "C", "api": "openai-completions", "contextWindow": 4096, "maxTokens": 4096,
                   "compat": {"requiresReasoningContentOnAssistantMessages": true}}
                ]
              }]
            }
            """
        )
        assertEquals(false, catalog.getModel("p", "a")!!.responsesCompat?.supportsMaxOutputTokens)
        assertEquals(true, catalog.getModel("p", "b")!!.responsesCompat?.supportsMaxOutputTokens)
        assertTrue(catalog.getModel("p", "c")!!.compat.requiresReasoningContentOnAssistantMessages)
    }

    @Test
    fun `unknown compat keys fail at parse instead of being dropped silently`() {
        // The generator emits pi's compat flags verbatim, so an unknown key
        // means upstream drift that must fail loudly rather than silently
        // disable the behavior (a silent drop is what hid the responses
        // max_output_tokens gate).
        val error = assertFailsWith<IllegalArgumentException> {
            ProviderCatalog.parse(
                """
                {
                  "providers": [{
                    "id": "p", "name": "P", "baseUrl": "https://p.test/v1",
                    "models": [
                      {"id": "a", "name": "A", "api": "openai-completions", "contextWindow": 4096, "maxTokens": 4096},
                      {"id": "b", "name": "B", "api": "openai-completions", "contextWindow": 4096, "maxTokens": 4096, "compat": {"supportsInfiniteContext": true}}
                    ]
                  }]
                }
                """
            )
        }
        assertTrue("supportsInfiniteContext" in (error.message ?: ""))
        assertTrue("p/b" in (error.message ?: ""))
    }

    @Test
    fun `real asset compat keys are all modeled by CompatDto`() {
        val catalog = realAsset()
        var requiresReasoningContent = 0
        var supportsMaxOutputTokensFalse = 0
        for (provider in catalog.providers) {
            for (model in provider.models) {
                if (model.compat.requiresReasoningContentOnAssistantMessages) {
                    requiresReasoningContent++
                }
                if (model.responsesCompat?.supportsMaxOutputTokens ==
                    false
                ) {
                    supportsMaxOutputTokensFalse++
                }
            }
        }
        assertTrue(
            requiresReasoningContent > 0,
            "expected requiresReasoningContentOnAssistantMessages models"
        )
        assertEquals(0, supportsMaxOutputTokensFalse)
    }

    @Test
    fun `completions strict mode is opt-in in the catalog`() {
        val catalog = ProviderCatalog.parse(
            """
            {
              "providers": [{
                "id": "p", "name": "P", "baseUrl": "https://p.test/v1",
                "models": [
                  {"id": "a", "name": "A", "api": "openai-completions", "contextWindow": 4096, "maxTokens": 4096},
                  {"id": "b", "name": "B", "api": "openai-completions", "contextWindow": 4096, "maxTokens": 4096, "compat": {"supportsStrictMode": true}}
                ]
              }]
            }
            """
        )
        assertFalse(catalog.getModel("p", "a")!!.compat.supportsStrictMode)
        assertTrue(catalog.getModel("p", "b")!!.compat.supportsStrictMode)
    }

    @Test
    fun `supportsOpenAIGrammarTools defaults false and parses true for responses and completions`() {
        val catalog = ProviderCatalog.parse(
            """
            {
              "providers": [{
                "id": "p", "name": "P", "baseUrl": "https://p.test/v1",
                "models": [
                  {"id": "a", "name": "A", "api": "openai-responses", "contextWindow": 4096, "maxTokens": 4096,
                   "compat": {"supportsOpenAIGrammarTools": true}},
                  {"id": "b", "name": "B", "api": "openai-responses", "contextWindow": 4096, "maxTokens": 4096},
                  {"id": "c", "name": "C", "api": "openai-completions", "contextWindow": 4096, "maxTokens": 4096,
                   "compat": {"supportsOpenAIGrammarTools": true}},
                  {"id": "d", "name": "D", "api": "openai-completions", "contextWindow": 4096, "maxTokens": 4096}
                ]
              }]
            }
            """
        )
        assertEquals(true, catalog.getModel("p", "a")!!.responsesCompat?.supportsOpenAIGrammarTools)
        assertEquals(
            false,
            catalog.getModel("p", "b")!!.responsesCompat?.supportsOpenAIGrammarTools
        )
        assertEquals(true, catalog.getModel("p", "c")!!.compat.supportsOpenAIGrammarTools)
        assertEquals(false, catalog.getModel("p", "d")!!.compat.supportsOpenAIGrammarTools)
    }

    @Test
    fun `anthropic supportsStrictTools defaults false and parses true from the catalog`() {
        val catalog = ProviderCatalog.parse(
            """
            {"providers":[{"id":"p","name":"P","baseUrl":"u","models":[
              {"id":"a","name":"A","api":"anthropic-messages","contextWindow":4096,"maxTokens":4096,
               "compat":{"supportsStrictTools": true}},
              {"id":"b","name":"B","api":"anthropic-messages","contextWindow":4096,"maxTokens":4096}
            ]}]}
            """
        )
        assertEquals(true, catalog.getModel("p", "a")!!.anthropicCompat.supportsStrictTools)
        assertEquals(false, catalog.getModel("p", "b")!!.anthropicCompat.supportsStrictTools)
    }

    @Test
    fun `anthropic allowedFallbackModels decode with costs and default to empty`() {
        val catalog = ProviderCatalog.parse(
            """
            {"providers":[{"id":"p","name":"P","baseUrl":"u","models":[
              {"id":"a","name":"A","api":"anthropic-messages","contextWindow":4096,"maxTokens":4096,
               "compat":{"allowedFallbackModels":[{"provider":"p","model":"b","cost":{"input":5,"output":25,"cacheRead":0.5,"cacheWrite":6.25}}]}},
              {"id":"b","name":"B","api":"anthropic-messages","contextWindow":4096,"maxTokens":4096}
            ]}]}
            """
        )
        val fallbacks = catalog.getModel("p", "a")!!.anthropicCompat.allowedFallbackModels
        assertEquals(1, fallbacks.size)
        assertEquals("p", fallbacks[0].provider)
        assertEquals("b", fallbacks[0].model)
        assertEquals(5.0, fallbacks[0].cost.input)
        assertEquals(6.25, fallbacks[0].cost.cacheWrite)
        assertEquals(0, catalog.getModel("p", "b")!!.anthropicCompat.allowedFallbackModels.size)
        val fable = realAsset().getModel("anthropic", "claude-fable-5")!!
        assertTrue(fable.anthropicCompat.allowedFallbackModels.size > 0)
        assertEquals(
            listOf("claude-opus-4-8", "claude-opus-5"),
            fable.anthropicCompat.allowedFallbackModels.map { it.model }
        )
        // claude-opus-5 is a mid-conversation-effort model at HEAD, so pi's
        // generator filters its fallback list to mid-convo-capable targets only;
        // its declared fallback (claude-opus-4-8) is not one, and the empty list
        // drops the field entirely.
        assertTrue(
            realAsset().getModel(
                "anthropic",
                "claude-opus-5"
            )!!.anthropicCompat.allowedFallbackModels.isEmpty()
        )
        assertTrue(
            realAsset().getModel(
                "anthropic",
                "claude-sonnet-5"
            )!!.anthropicCompat.allowedFallbackModels.isEmpty()
        )
    }

    @Test
    fun `chatTemplateArgs ref defaults omitWhenOff to false`() {
        val model = ProviderCatalog.parse(
            """
            {"providers":[{"id":"p","name":"P","baseUrl":"u","models":[
              {"id":"m","name":"M","api":"openai-completions","contextWindow":4096,"maxTokens":4096,"compat":{"chatTemplateArgs":{"e":{"${'$'}var":"thinking.enabled"}}}}
            ]}]}
            """
        ).getModel("p", "m")!!
        val ref = assertIs<ChatTemplateKwargValue.Ref>(model.compat.chatTemplateArgs["e"])
        assertEquals("thinking.enabled", ref.varName)
        assertFalse(ref.omitWhenOff)
    }

    @Test
    fun `distinguishes absent thinking level keys from explicit nulls`() {
        val model = ProviderCatalog.parse(
            """
            {"providers":[{"id":"p","name":"P","baseUrl":"u","models":[
              {"id":"m","name":"M","api":"openai-completions","contextWindow":4096,"maxTokens":4096,"reasoning":true,
               "thinkingLevelMap":{"off":"none","low":null,"high":"high"}}
            ]}]}
            """
        ).getModel("p", "m")!!
        assertTrue(model.thinkingLevelMap!!.isSpecified(ModelThinkingLevel.LOW))
        assertNull(model.thinkingLevelMap.forLevel(ModelThinkingLevel.LOW))
        assertFalse(model.thinkingLevelMap.isSpecified(ModelThinkingLevel.MEDIUM))
        assertEquals("high", model.thinkingLevelMap.forLevel(ModelThinkingLevel.HIGH))
    }

    @Test
    fun `absent fields fall back to the core Kotlin defaults`() {
        val model = ProviderCatalog.parse(
            """{"providers":[{"id":"p","name":"P","baseUrl":"https://p.test","models":[{"id":"m","name":"M","api":"openai-completions","contextWindow":4096,"maxTokens":4096}]}]}"""
        ).getModel("p", "m")!!
        assertEquals(listOf(InputModality.TEXT), model.input)
        assertEquals(ThinkingFormat.OPENAI, model.compat.thinkingFormat)
        assertEquals(MaxTokensField.MAX_COMPLETION_TOKENS, model.compat.maxTokensField)
        assertTrue(model.compat.supportsStore)
        assertEquals("https://p.test", model.baseUrl, "model baseUrl falls back to the provider's")
    }

    @Test
    fun `completions catalog decodes instruction role and tool history overrides`() {
        val catalog = ProviderCatalog.parse(
            """
            {"providers":[{"id":"p","name":"P","baseUrl":"https://p.test","models":[
              {"id":"a","name":"A","api":"openai-completions","contextWindow":4096,"maxTokens":4096,
               "compat":{"supportsDeveloperRole":true,"requiresToolsWithToolHistory":true}},
              {"id":"b","name":"B","api":"openai-completions","contextWindow":4096,"maxTokens":4096}
            ]}]}
            """
        )
        val explicit = catalog.getModel("p", "a")!!.compat
        assertEquals(true, explicit.supportsDeveloperRole)
        assertTrue(explicit.requiresToolsWithToolHistory)
        val default = catalog.getModel("p", "b")!!.compat
        assertNull(default.supportsDeveloperRole)
        assertFalse(default.requiresToolsWithToolHistory)
    }

    @Test
    fun `parses every thinking format`() {
        val formats = listOf(
            "openai" to ThinkingFormat.OPENAI,
            "zai" to ThinkingFormat.ZAI,
            "qwen" to ThinkingFormat.QWEN,
            "deepseek" to ThinkingFormat.DEEPSEEK,
            "openrouter" to ThinkingFormat.OPENROUTER,
            "together" to ThinkingFormat.TOGETHER,
            "ant-ling" to ThinkingFormat.ANT_LING,
            "baseten" to ThinkingFormat.BASETEN
        )
        for ((raw, expected) in formats) {
            val model = ProviderCatalog.parse(
                """
                {"providers":[{"id":"p","name":"P","baseUrl":"u","models":[
                  {"id":"m","name":"M","api":"openai-completions","contextWindow":4096,"maxTokens":4096,"compat":{"thinkingFormat":"$raw"}}
                ]}]}
                """.trimIndent()
            ).getModel("p", "m")!!
            assertEquals(expected, model.compat.thinkingFormat, "thinkingFormat '$raw'")
        }
    }

    @Test
    fun `cloudflare credential is incomplete without every auth prompt value`() {
        val provider = TestCatalogs.CLOUDFLARE
        assertFalse(provider.isCredentialComplete("cf-key", emptyMap()))
        assertEquals(
            listOf("CLOUDFLARE_ACCOUNT_ID", "CLOUDFLARE_GATEWAY_ID"),
            provider.missingAuthPrompts("cf-key", emptyMap()).map { it.envKey }
        )
        assertFalse(
            provider.isCredentialComplete("cf-key", mapOf("CLOUDFLARE_ACCOUNT_ID" to "acc"))
        )
        assertFalse(
            provider.isCredentialComplete(
                "cf-key",
                mapOf("CLOUDFLARE_ACCOUNT_ID" to "acc", "CLOUDFLARE_GATEWAY_ID" to "")
            )
        )
        assertFalse(
            provider.isCredentialComplete(
                null,
                mapOf("CLOUDFLARE_ACCOUNT_ID" to "acc", "CLOUDFLARE_GATEWAY_ID" to "gw")
            )
        )
    }

    @Test
    fun `credential is complete when every auth prompt has a value`() {
        val provider = TestCatalogs.CLOUDFLARE
        assertTrue(
            provider.isCredentialComplete(
                "cf-key",
                mapOf("CLOUDFLARE_ACCOUNT_ID" to "acc", "CLOUDFLARE_GATEWAY_ID" to "gw")
            )
        )
        assertTrue(
            provider.missingAuthPrompts(
                "cf-key",
                mapOf(
                    "CLOUDFLARE_ACCOUNT_ID" to "acc",
                    "CLOUDFLARE_GATEWAY_ID" to "gw"
                )
            ).isEmpty()
        )
        assertTrue(TestCatalogs.ZAI.isCredentialComplete("zai-key", emptyMap()))
        assertFalse(TestCatalogs.ZAI.isCredentialComplete(null, emptyMap()))
    }

    @Test
    fun `whitespace-only credential values count as present`() {
        // pi treats whitespace strings as truthy (envApiKeyAuth's
        // `credential?.key`, cloudflare's per-field `!== undefined`), so
        // resolution sends them and prompting must not flag them missing;
        // only null and empty are missing.
        val provider = TestCatalogs.CLOUDFLARE
        assertTrue(
            provider.isCredentialComplete(
                " ",
                mapOf("CLOUDFLARE_ACCOUNT_ID" to " ", "CLOUDFLARE_GATEWAY_ID" to " ")
            )
        )
        assertFalse(
            provider.isCredentialComplete(
                "",
                mapOf("CLOUDFLARE_ACCOUNT_ID" to "acc", "CLOUDFLARE_GATEWAY_ID" to "gw")
            )
        )
        assertEquals(
            listOf("CLOUDFLARE_ACCOUNT_ID"),
            provider.missingAuthPrompts(
                "k",
                mapOf("CLOUDFLARE_ACCOUNT_ID" to "", "CLOUDFLARE_GATEWAY_ID" to " ")
            ).map { it.envKey }
        )
    }

    @Test
    fun `provider with no auth prompts still requires a key`() {
        val provider = ProviderCatalog.parse(
            """{"providers":[{"id":"p","name":"P","baseUrl":"u","models":[]}]}"""
        ).getProvider("p")!!
        assertFalse(provider.isCredentialComplete(null, emptyMap()))
        assertFalse(provider.isCredentialComplete("", emptyMap()))
        // Same presence rule as prompted values: whitespace is truthy in pi.
        assertTrue(provider.isCredentialComplete(" ", emptyMap()))
        assertTrue(provider.isCredentialComplete("k", emptyMap()))
    }

    @Test
    fun `unknown thinkingFormat throws with context`() {
        val error = assertFailsWith<IllegalArgumentException> {
            ProviderCatalog.parse(
                """{"providers":[{"id":"p","name":"P","baseUrl":"u","models":[
                   {"id":"m","name":"M","api":"openai-completions","contextWindow":4096,"maxTokens":4096,"compat":{"thinkingFormat":"nope"}}]}]}"""
            )
        }
        assertContains(error.message!!, "nope")
        assertContains(error.message!!, "p/m")
    }

    @Test
    fun `unknown input modality throws`() {
        assertFailsWith<IllegalArgumentException> {
            ProviderCatalog.parse(
                """{"providers":[{"id":"p","name":"P","baseUrl":"u","models":[
                   {"id":"m","name":"M","api":"openai-completions","contextWindow":4096,"maxTokens":4096,"input":["audio"]}]}]}"""
            )
        }
    }

    @Test
    fun `unknown maxTokensField throws`() {
        assertFailsWith<IllegalArgumentException> {
            ProviderCatalog.parse(
                """{"providers":[{"id":"p","name":"P","baseUrl":"u","models":[
                   {"id":"m","name":"M","api":"openai-completions","contextWindow":4096,"maxTokens":4096,"compat":{"maxTokensField":"tokens_please"}}]}]}"""
            )
        }
    }

    @Test
    fun `real asset zai routes GLM with ZAI compat`() {
        val model = realAsset().getModel("zai", "glm-5.3")!!
        assertEquals("openai-completions", model.api)
        assertEquals(ThinkingFormat.ZAI, model.compat.thinkingFormat)
        assertTrue(model.compat.zaiToolStream)
        assertTrue(model.compat.supportsStrictMode)
    }

    @Test
    fun `compat anthropic flags map with pi defaults when absent`() {
        val model = ProviderCatalog.parse(
            """{"providers":[{"id":"p","name":"P","baseUrl":"u","models":[
               {"id":"m","name":"M","api":"anthropic-messages","contextWindow":4096,"maxTokens":4096}]}]}"""
        ).getModel("p", "m")!!
        assertEquals(works.resolve.pathfinder.ai.AnthropicMessagesCompat(), model.anthropicCompat)
    }

    @Test
    fun `compat anthropic flags map explicit non-default values`() {
        val model = ProviderCatalog.parse(
            """
            {"providers":[{"id":"p","name":"P","baseUrl":"u","models":[
              {"id":"m","name":"M","api":"anthropic-messages","contextWindow":4096,"maxTokens":4096,"compat":{
                "supportsEagerToolInputStreaming": false,
                "supportsLongCacheRetention": false,
                "sendSessionAffinityHeaders": true,
                "supportsCacheControlOnTools": false,
                "supportsTemperature": false,
                "allowEmptySignature": true,
                "supportsStrictTools": true,
                "forceAdaptiveThinking": true,
                "supportsMessageThreads": false
              }}]}]}
            """
        ).getModel("p", "m")!!
        assertEquals(
            works.resolve.pathfinder.ai.AnthropicMessagesCompat(
                supportsEagerToolInputStreaming = false,
                supportsLongCacheRetention = false,
                sendSessionAffinityHeaders = true,
                supportsCacheControlOnTools = false,
                supportsTemperature = false,
                allowEmptySignature = true,
                supportsStrictTools = true,
                forceAdaptiveThinking = true,
                supportsMessageThreads = false
            ),
            model.anthropicCompat
        )
    }

    @Test
    fun `real asset loads non-default anthropic compat flags`() {
        val catalog = realAsset()
        assertEquals(
            works.resolve.pathfinder.ai.AnthropicMessagesCompat(
                supportsTemperature = false,
                supportsStrictTools = true,
                forceAdaptiveThinking = true
            ),
            catalog.getModel("anthropic", "claude-opus-4-7")!!.anthropicCompat
        )
        // deepseek-v4p1-flash carries the same non-default anthropic-messages flags.
        assertEquals(
            works.resolve.pathfinder.ai.AnthropicMessagesCompat(
                supportsEagerToolInputStreaming = false,
                supportsLongCacheRetention = false,
                sendSessionAffinityHeaders = true,
                supportsCacheControlOnTools = false,
                allowEmptySignature = true,
                forceAdaptiveThinking = true
            ),
            catalog.getModel(
                "fireworks",
                "accounts/fireworks/models/deepseek-v4p1-flash"
            )!!.anthropicCompat
        )
    }

    @Test
    fun `google and mistral strict tool flags preserve their adapter defaults`() {
        val catalog = ProviderCatalog.parse(
            """{"providers":[{"id":"p","name":"P","baseUrl":"u","models":[
                {"id":"g","name":"G","api":"google-generative-ai","contextWindow":4096,"maxTokens":4096},
                {"id":"g-on","name":"G","api":"google-generative-ai","contextWindow":4096,"maxTokens":4096,"compat":{"supportsStrictMode":true}},
                {"id":"g-off","name":"G","api":"google-generative-ai","contextWindow":4096,"maxTokens":4096,"compat":{"supportsStrictMode":false}},
                {"id":"m","name":"M","api":"mistral-conversations","contextWindow":4096,"maxTokens":4096},
                {"id":"m-on","name":"M","api":"mistral-conversations","contextWindow":4096,"maxTokens":4096,"compat":{"supportsStrictMode":true}}
            ]}]}"""
        )
        assertNull(catalog.getModel("p", "g")!!.googleCompat.supportsStrictMode)
        assertEquals(true, catalog.getModel("p", "g-on")!!.googleCompat.supportsStrictMode)
        assertEquals(false, catalog.getModel("p", "g-off")!!.googleCompat.supportsStrictMode)
        assertFalse(catalog.getModel("p", "m")!!.mistralCompat.supportsStrictMode)
        assertTrue(catalog.getModel("p", "m-on")!!.mistralCompat.supportsStrictMode)
    }

    @Test
    fun `Astra requires reasoning on OpenAI and Codex`() {
        val catalog = realAsset()
        for (provider in listOf("openai", "openai-codex")) {
            val model = checkNotNull(catalog.getModel(provider, "gpt-6.3-astra"))
            val levels = getSupportedThinkingLevels(model)
            assertFalse(ModelThinkingLevel.OFF in levels)
            assertEquals(provider == "openai-codex", ModelThinkingLevel.MINIMAL in levels)
            assertContains(levels, ModelThinkingLevel.XHIGH)
            assertEquals(true, model.responsesCompat?.supportsMidConvoEffort)
        }
    }

    @Test
    fun `responses compat parses from the catalog asset`() {
        val catalog = realAsset()
        val openai = catalog.getModel("openai", "gpt-4.1")!!
        assertEquals(true, openai.responsesCompat?.supportsStrictMode)
        val opencode = catalog.getModel("opencode", "gpt-5")!!
        assertEquals(
            works.resolve.pathfinder.ai.SessionAffinityFormat.OPENAI_NOSESSION,
            opencode.responsesCompat?.sessionAffinityFormat
        )
        val xai = catalog.getModel("xai", "grok-4.3")!!
        assertEquals(false, xai.responsesCompat?.supportsLongCacheRetention)
        // Only the Responses family carries responsesCompat.
        val claude = catalog.getModel(
            "anthropic",
            catalog.getProvider("anthropic")!!.models.first {
                it.api ==
                    "anthropic-messages"
            }.id
        )!!
        assertNull(claude.responsesCompat)
    }

    @Test
    fun `responses supportsStrictMode stays unset when the asset omits it`() {
        // The asset carries no supportsStrictMode for codex or azure models;
        // the parse seam keeps that unset so each adapter applies its own
        // default (both true), unlike openai-responses (false).
        val catalog = realAsset()
        assertNull(
            catalog.getProvider("openai-codex")!!.models.first().responsesCompat?.supportsStrictMode
        )
        assertNull(
            catalog.getProvider("azure")!!.models.first()
                .responsesCompat?.supportsStrictMode
        )
        assertNull(
            catalog.getProvider("opencode")!!.models.first {
                it.api == "openai-responses"
            }.responsesCompat?.supportsStrictMode
        )
    }

    @Test
    fun `completions compat parses affinity and cache retention flags`() {
        val catalog = realAsset()
        val cf = catalog.getModel(
            "cloudflare-ai-gateway",
            "workers-ai/@cf/google/gemma-4-26b-a4b-it"
        )!!
        assertEquals(true, cf.compat.sendSessionAffinityHeaders)
        assertEquals(false, cf.compat.supportsLongCacheRetention)
        assertNull(cf.compat.sessionAffinityFormat, "format auto-detects at request time")
        val or = catalog.getModel("openrouter", "aion-labs/aion-2.0")!!
        assertEquals(true, or.compat.sendSessionAffinityHeaders)
        assertEquals(true, or.compat.supportsLongCacheRetention)
        assertNull(or.compat.sessionAffinityFormat)
    }

    private var realCatalog: ProviderCatalog? = null

    private fun realAsset(): ProviderCatalog {
        // Gradle unit tests run with the app module as working directory; skip
        // with a reason if the tree layout ever changes.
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
    fun `real asset contains the full generated provider set`() {
        val catalog = realAsset()
        assertEquals(38, catalog.providers.size)
        // Model counts drift with every upstream pi refresh; assert structure
        // and known entries instead of pinning totals.
        assertTrue(catalog.providers.all { it.models.isNotEmpty() })
        assertTrue(catalog.providers.sumOf { it.models.size } > 1100)
        assertNull(catalog.getProvider("not-a-provider"))
        assertNull(catalog.getProvider("amazon-bedrock"))
        assertNull(catalog.getProvider("google-vertex"))
        assertNull(catalog.getProvider("google-ai-ultra"))
        assertNull(catalog.getModel("zai", "not-a-model"))
        assertEquals(
            "cf-aig-authorization",
            catalog.getProvider("cloudflare-ai-gateway")!!.bearerHeaderName
        )
        val glm = catalog.getModel("baseten", "zai-org/GLM-5.2")!!
        assertTrue(glm.reasoning)
        assertIs<ChatTemplateKwargValue.Ref>(glm.compat.chatTemplateArgs["enable_thinking"])
        val copilot = catalog.getModel("github-copilot", "claude-haiku-4.5")!!
        assertTrue("User-Agent" in copilot.headers)
    }

    @Test
    fun `reads the tool image resize profile from the shipped model catalog`() {
        val catalog = realAsset()
        val model = catalog.getModel("anthropic", "claude-sonnet-4-6")!!
        assertEquals(
            ModelImageResizeOptions(
                maxWidth = 2000,
                maxHeight = 2000,
                maxBytes = 4_718_592,
                jpegQuality = 80
            ),
            model.inputLimits?.images?.resize
        )
    }

    @Test
    fun `real asset spans exactly the registered chat APIs`() {
        val catalog = realAsset()
        assertEquals(
            ChatApiRegistry.SUPPORTED_API_IDS,
            catalog.providers.flatMapTo(mutableSetOf()) { it.apis }
        )
        // Mixed-API providers keep every model.
        assertEquals(
            setOf("anthropic-messages", "openai-completions", "openai-responses"),
            catalog.getProvider("cloudflare-ai-gateway")!!.apis
        )
        assertEquals(setOf("openai-responses"), catalog.getProvider("openai")!!.apis)
        assertEquals(setOf("openai-completions"), catalog.getProvider("zai")!!.apis)
    }

    @Test
    fun `real asset auth metadata covers new providers`() {
        val catalog = realAsset()
        // OAuth-only provider: no API-key prompts, OAuth metadata instead.
        val codex = catalog.getProvider("openai-codex")!!
        assertTrue(codex.models.isNotEmpty())
        assertEquals(emptyList<AuthPrompt>(), codex.auth.prompts)
        assertEquals(
            ProviderOAuth(name = "OpenAI (ChatGPT Plus/Pro)", isSubscription = true),
            codex.auth.oauth
        )
        assertEquals(
            "ANTHROPIC_API_KEY",
            catalog.getProvider("anthropic")!!.auth.prompts.single().envKey
        )
        assertEquals("GEMINI_API_KEY", catalog.getProvider("google")!!.auth.prompts.single().envKey)
        val gateway = catalog.getProvider("cloudflare-ai-gateway")!!.auth.prompts
        assertEquals(
            listOf("CLOUDFLARE_API_KEY", "CLOUDFLARE_ACCOUNT_ID", "CLOUDFLARE_GATEWAY_ID"),
            gateway.map { it.envKey }
        )
        assertFalse(gateway[1].secret)
    }

    @Test
    fun `real asset keeps OAuth capability metadata for the six OAuth providers`() {
        val catalog = realAsset()
        val expected = mapOf(
            "anthropic" to ProviderOAuth("Anthropic (Claude Pro/Max)", isSubscription = true),
            "github-copilot" to ProviderOAuth("GitHub Copilot", isSubscription = true),
            "kimi-coding" to ProviderOAuth(
                "Kimi Code (subscription)",
                loginLabel = "Sign in with Kimi Code",
                isSubscription = true
            ),
            "openai-codex" to ProviderOAuth("OpenAI (ChatGPT Plus/Pro)", isSubscription = true),
            "openrouter" to
                ProviderOAuth("OpenRouter OAuth", loginLabel = "Sign in with OpenRouter"),
            "xai" to ProviderOAuth(
                "xAI (Grok/X subscription)",
                loginLabel = "Sign in with SuperGrok or X Premium",
                isSubscription = true
            )
        )
        for (provider in catalog.providers) {
            assertEquals(expected[provider.id], provider.auth.oauth)
        }
        // OAuth-capable providers other than openai-codex keep their API-key
        // prompt shape alongside the OAuth metadata.
        for (id in expected.keys - "openai-codex") {
            assertTrue(catalog.getProvider(id)!!.auth.prompts.isNotEmpty())
        }
    }

    @Test
    fun `mixed api provider runtime dispatch registers only implemented apis`() {
        val catalog = realAsset()
        val entry = catalog.getProvider("cloudflare-ai-gateway")!!
        val runtime = entry.toRuntimeProvider(FakeTransport(), CatalogProviderAuth(entry))
        assertEquals(
            setOf("openai-completions", "anthropic-messages", "openai-responses"),
            runtime.apis.keys
        )
        val completionsModel = entry.models.first { it.api == "openai-completions" }
        val models = Models(listOf(runtime))
        assertEquals(
            completionsModel.id,
            models.getModel("cloudflare-ai-gateway", completionsModel.id)!!.id
        )
    }
}
