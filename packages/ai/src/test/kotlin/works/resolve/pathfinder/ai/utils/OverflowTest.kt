package works.resolve.pathfinder.ai.utils

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import works.resolve.pathfinder.ai.AssistantMessage
import works.resolve.pathfinder.ai.StopReason
import works.resolve.pathfinder.ai.Usage

class OverflowTest {
    private fun createErrorMessage(
        errorMessage: String,
        provider: String = "ollama"
    ): AssistantMessage = AssistantMessage(
        content = emptyList(),
        api = "openai-completions",
        provider = provider,
        model = "qwen3.5:35b",
        usage = Usage(),
        stopReason = StopReason.ERROR,
        errorMessage = errorMessage
    )

    private fun createLengthStopMessage(
        input: Int,
        cacheRead: Int,
        output: Int,
        cacheWrite: Int = 0,
        api: String = "openai-completions",
        provider: String = "test-provider",
        model: String = "test-model"
    ): AssistantMessage = AssistantMessage(
        content = emptyList(),
        api = api,
        provider = provider,
        model = model,
        usage = Usage(
            input = input,
            output = output,
            cacheRead = cacheRead,
            cacheWrite = cacheWrite,
            totalTokens = input + cacheRead + cacheWrite + output
        ),
        stopReason = StopReason.LENGTH
    )

    @Test
    fun `detects request byte limits without matching longer error codes`() {
        assertTrue(
            isContextOverflow(
                createErrorMessage("400 decoded body exceeds 50331648 bytes"),
                128_000
            )
        )
        assertTrue(isContextOverflow(createErrorMessage("type: request_too_large"), 128_000))
        assertFalse(
            isContextOverflow(createErrorMessage("metadata_request_too_large_for_field"), 128_000)
        )
    }

    @Test
    fun `detects provider-independent request-size overflow`() {
        // The 413 pattern is provider-agnostic, so a Copilot-prefixed string and
        // a non-Copilot string cover both prefix branches; the bare forms cover
        // the raw SDK output.
        for (errorMessage in listOf(
            """github-copilot API error (413): {"message":"failed to parse request","code":""}""",
            "custom-provider API error (413): Payload Too Large",
            """413 {"error":{"message":"failed to parse request","code":""}}""",
            "413"
        )) {
            // The request can exceed the byte limit even with zero usage and a large token window.
            assertTrue(isContextOverflow(createErrorMessage(errorMessage), 1_000_000))
            assertTrue(isContextOverflow(createErrorMessage(errorMessage)))
        }
    }

    @Test
    fun `does not mistake unrelated errors for request-size overflow`() {
        for (errorMessage in listOf(
            """github-copilot API error (400): {"message":"failed to parse request","code":""}""",
            "custom-provider API error (429): Too many requests",
            """github-copilot API error (400): {"message":"failed to parse request: invalid value 413"}""",
            "custom-provider API error (400): upstream mentioned OpenAI API error (413): invalid input",
            "custom-provider API error (4130): invalid input",
            "4130 failed to parse request"
        )) {
            assertFalse(isContextOverflow(createErrorMessage(errorMessage)))
        }
    }

    @Test
    fun `limits HTTP-status matching to failed responses`() {
        val message =
            createErrorMessage("""OpenAI API error (413): {"message":"failed to parse request"}""")
        assertFalse(isContextOverflow(message.copy(stopReason = StopReason.ABORTED)))
        assertFalse(isContextOverflow(message.copy(stopReason = StopReason.STOP)))
    }

    @Test
    fun `detects z ai CN endpoint prompt-exceeds-max-length errors`() {
        // Regression for #10208.
        val message = createErrorMessage(
            """400 {"code":"1261","message":"Prompt exceeds max length"}""",
            provider = "zai"
        )
        assertTrue(isContextOverflow(message, 1048576))
    }

    @Test
    fun `detects explicit Ollama prompt-too-long errors`() {
        val message =
            createErrorMessage(
                "400 `prompt too long; exceeded max context length by 100918 tokens`"
            )
        assertTrue(isContextOverflow(message, 32768))
    }

    @Test
    fun `only treats bodyless 400 errors as overflow for Cerebras`() {
        // Regression for #9482. HTTP 413 is a request-size error for every provider,
        // but a bodyless HTTP 400 is only known to indicate overflow for Cerebras.
        val errorMessage = "400 status code (no body)"
        assertTrue(isContextOverflow(createErrorMessage(errorMessage, "cerebras"), 131072))
        assertFalse(isContextOverflow(createErrorMessage(errorMessage, "opencode-go"), 1000000))
    }

    @Test
    fun `detects Together AI context length errors`() {
        val message = createErrorMessage(
            "400 The input (516368 tokens) is longer than the model's context length (262144 tokens)."
        )
        assertTrue(isContextOverflow(message, 262144))
    }

    @Test
    fun `detects LiteLLM-wrapped OpenAI maximum context length errors`() {
        val message = createErrorMessage(
            "Error: 503 litellm.ServiceUnavailableError: litellm.MidStreamFallbackError: " +
                "litellm.APIConnectionError: APIConnectionError: OpenAIException - " +
                "Requested token count " +
                "exceeds the model's maximum context length of 131072 tokens."
        )
        assertTrue(isContextOverflow(message, 131072))
    }

    @Test
    fun `detects LiteLLM pre-call ContextWindowExceededError`() {
        // Regression for #11492.
        val message = createErrorMessage(
            "400: {\"message\":\"litellm.ContextWindowExceededError: litellm.BadRequestError: " +
                "litellm._pre_call_checks: Context Window exceeded for given call. " +
                "No models have context window large enough for this call.\\n" +
                "Model=Qwen3.8-Flash-Next, Max Input Tokens=262144, Got=265262\\n" +
                "model=Qwen3.8-Flash-Next. context_window_fallbacks=None. fallbacks=[]\"}"
        )
        assertTrue(isContextOverflow(message, 262144))
    }

    @Test
    fun `detects OpenAI-compatible parenthesized maximum context length errors`() {
        val message = createErrorMessage(
            "Error: 400 Input length (265330) exceeds model's maximum context length (262144)."
        )
        assertTrue(isContextOverflow(message, 262144))
    }

    @Test
    fun `detects OpenRouter Poolside maximum allowed input length errors`() {
        val message = createErrorMessage(
            "Provider returned error: Input length 131393 exceeds the maximum allowed input length of 131040 tokens."
        )
        assertTrue(isContextOverflow(message, 131072))
    }

    @Test
    fun `detects DS4 configured context size errors`() {
        val message = createErrorMessage(
            "400 Prompt has 256468 tokens, but the configured context size is 256000 tokens"
        )
        assertTrue(isContextOverflow(message, 256000))

        val commaMessage = createErrorMessage(
            "Prompt has 5,958,968 tokens, but the configured context size is 256,000 tokens"
        )
        assertTrue(isContextOverflow(commaMessage, 256000))
    }

    @Test
    fun `does not treat generic non-overflow Ollama errors as overflow`() {
        val message = createErrorMessage("500 `model runner crashed unexpectedly`")
        assertFalse(isContextOverflow(message, 32768))
    }

    @Test
    fun `does not treat Bedrock throttling Too many tokens as overflow`() {
        // Bedrock returns this for HTTP 429 rate limiting, NOT context overflow.
        // formatBedrockError uses a human-readable prefix for ThrottlingException.
        val message =
            createErrorMessage(
                "Throttling error: Too many tokens, please wait before trying again."
            )
        assertFalse(isContextOverflow(message, 200000))
    }

    @Test
    fun `does not treat Bedrock service unavailable as overflow`() {
        val message =
            createErrorMessage("Service unavailable: The service is temporarily unavailable.")
        assertFalse(isContextOverflow(message, 200000))
    }

    @Test
    fun `does not treat generic rate limit errors as overflow`() {
        val message = createErrorMessage("Rate limit exceeded, please retry after 30 seconds.")
        assertFalse(isContextOverflow(message, 200000))
    }

    @Test
    fun `does not treat HTTP 429 style errors as overflow`() {
        val message = createErrorMessage("Too many requests. Please slow down.")
        assertFalse(isContextOverflow(message, 200000))
    }

    @Test
    fun `detects Xiaomi-style overflow - length stop with zero output and filled context`() {
        val message = createLengthStopMessage(
            input = 58,
            cacheRead = 1048512,
            output = 0,
            provider = "xiaomi",
            model = "mimo-v2.6-pro"
        )
        assertTrue(isContextOverflow(message, 1048576))
    }

    @Test
    fun `treats a length stop below the desired output limit as recoverable`() {
        val message = createLengthStopMessage(
            input = 3,
            cacheRead = 253584,
            cacheWrite = 25554,
            output = 16,
            api = "openai-responses",
            provider = "openai",
            model = "gpt-5.6-sol"
        )
        assertTrue(isRecoverableLength(message, 128000))
    }

    @Test
    fun `does not recover a length stop that reached the desired output limit`() {
        val message = createLengthStopMessage(input = 4062, cacheRead = 0, output = 1024)
        assertFalse(isRecoverableLength(message, 1024))
    }

    @Test
    fun `treats zero-output length stops as recoverable without context metadata`() {
        val message = createLengthStopMessage(input = 100, cacheRead = 0, output = 0)
        assertTrue(isRecoverableLength(message, 128000))
    }

    @Test
    fun `does not treat normal length stops with output as context overflow`() {
        val message = createLengthStopMessage(input = 1000, cacheRead = 0, output = 4096)
        assertFalse(isContextOverflow(message, 200000))
    }

    @Test
    fun `does not treat zero-output length stops far below context as context overflow`() {
        val message = createLengthStopMessage(input = 100, cacheRead = 0, output = 0)
        assertFalse(isContextOverflow(message, 200000))
    }

    @Test
    fun `getOverflowPatterns returns a copy of the pattern list`() {
        val patterns = getOverflowPatterns()
        assertEquals(patterns, getOverflowPatterns())
    }
}
