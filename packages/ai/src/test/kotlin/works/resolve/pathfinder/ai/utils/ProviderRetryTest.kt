package works.resolve.pathfinder.ai.utils

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import works.resolve.pathfinder.ai.StreamOptions
import works.resolve.pathfinder.ai.testing.FakeClock
import works.resolve.pathfinder.ai.transport.NetworkException
import works.resolve.pathfinder.ai.transport.ProviderHttpException

class ProviderRetryTest {

    private class Harness(
        val sleeps: MutableList<Long> = mutableListOf(),
        var randomValue: Double = 0.0
    ) {
        val retry = ProviderRetry(
            sleep = { sleeps.add(it) },
            clock = FakeClock(1_000_000L),
            random = { randomValue }
        )
    }

    private fun httpError(
        status: Int,
        headers: Map<String, List<String>> = emptyMap()
    ): ProviderHttpException = ProviderHttpException(
        status,
        headers.mapKeys {
            it.key.lowercase()
        },
        ""
    )

    @Test
    fun `reports each failed HTTP attempt before sleeping or surfacing it`() = runTest {
        val order = mutableListOf<String>()
        val retry = ProviderRetry(sleep = { order.add("sleep:$it") })
        var attempts = 0
        val error = assertFailsWith<ProviderHttpException> {
            retry.retryProviderRequest(
                maxRetries = 1,
                maxRetryDelayMs = 10,
                onErrorResponse = { order.add("${it.status}:${it.headers["retry-after-ms"]}") }
            ) {
                if (++attempts == 1) throw httpError(429, mapOf("Retry-After-Ms" to listOf("5")))
                throw httpError(400)
            }
        }
        assertEquals(400, error.status)
        assertEquals(listOf("429:5", "sleep:5", "400:null"), order)
    }

    @Test
    fun `retries 408 409 429 and 5xx`() = runTest {
        for (status in listOf(408, 409, 429, 500, 503)) {
            val h = Harness()
            var calls = 0
            h.retry.retryProviderRequest(
                maxRetries = 2,
                maxRetryDelayMs = StreamOptions.DEFAULT_MAX_RETRY_DELAY_MS
            ) {
                calls++
                if (calls < 3) throw httpError(status)
                "ok"
            }
            assertEquals(3, calls)
        }
    }

    @Test
    fun `does not retry other 4xx`() = runTest {
        val h = Harness()
        var calls = 0
        val error = assertFailsWith<ProviderHttpException> {
            h.retry.retryProviderRequest(
                maxRetries = 3,
                maxRetryDelayMs = StreamOptions.DEFAULT_MAX_RETRY_DELAY_MS
            ) {
                calls++
                throw httpError(400)
            }
        }
        assertEquals(400, error.status)
        assertEquals(1, calls)
    }

    @Test
    fun `honors x-should-retry header`() = runTest {
        run {
            val h = Harness()
            var calls = 0
            h.retry.retryProviderRequest(
                maxRetries = 1,
                maxRetryDelayMs = StreamOptions.DEFAULT_MAX_RETRY_DELAY_MS
            ) {
                calls++
                if (calls == 1) throw httpError(400, mapOf("X-Should-Retry" to listOf("true")))
                "ok"
            }
            assertEquals(2, calls)
        }
        run {
            val h = Harness()
            var calls = 0
            assertFailsWith<ProviderHttpException> {
                h.retry.retryProviderRequest(
                    maxRetries = 1,
                    maxRetryDelayMs = StreamOptions.DEFAULT_MAX_RETRY_DELAY_MS
                ) {
                    calls++
                    throw httpError(500, mapOf("x-should-retry" to listOf("false")))
                }
            }
            assertEquals(1, calls)
        }
    }

    @Test
    fun `retries network exceptions`() = runTest {
        val h = Harness()
        var calls = 0
        h.retry.retryProviderRequest(
            maxRetries = 1,
            maxRetryDelayMs = StreamOptions.DEFAULT_MAX_RETRY_DELAY_MS
        ) {
            calls++
            if (calls == 1) throw NetworkException(java.io.IOException("boom"), "fetch failed")
            "ok"
        }
        assertEquals(2, calls)
    }

    @Test
    fun `never retries arbitrary exceptions`() = runTest {
        val h = Harness()
        var calls = 0
        assertFailsWith<IllegalStateException> {
            h.retry.retryProviderRequest(
                maxRetries = 5,
                maxRetryDelayMs = StreamOptions.DEFAULT_MAX_RETRY_DELAY_MS
            ) {
                calls++
                throw IllegalStateException("nope")
            }
        }
        assertEquals(1, calls)
    }

    @Test
    fun `uses retry-after-ms and validates against cap`() = runTest {
        val h = Harness()
        var calls = 0
        h.retry.retryProviderRequest(
            maxRetries = 1,
            maxRetryDelayMs = StreamOptions.DEFAULT_MAX_RETRY_DELAY_MS
        ) {
            calls++
            if (calls == 1) throw httpError(429, mapOf("Retry-After-Ms" to listOf("2500")))
            "ok"
        }
        assertEquals(listOf(2500L), h.sleeps)
    }

    @Test
    fun `does not retry statuses listed in noRetryStatuses`() = runTest {
        val h = Harness()
        var calls = 0
        assertFailsWith<ProviderHttpException> {
            h.retry.retryProviderRequest(
                maxRetries = 2,
                maxRetryDelayMs = StreamOptions.DEFAULT_MAX_RETRY_DELAY_MS,
                noRetryStatuses = listOf(504)
            ) {
                calls++
                throw httpError(504, mapOf("retry-after-ms" to listOf("0")))
            }
        }
        assertEquals(1, calls)
    }

    @Test
    fun `server-requested delay above cap fails immediately`() = runTest {
        val h = Harness()
        var calls = 0
        val error = assertFailsWith<RetryDelayExceededError> {
            h.retry.retryProviderRequest(maxRetries = 3, maxRetryDelayMs = 5000) {
                calls++
                throw httpError(429, mapOf("retry-after-ms" to listOf("60000")))
            }
        }
        assertEquals(1, calls)
        assertTrue(h.sleeps.isEmpty())
        assertTrue("60s retry delay" in (error.message ?: ""))
    }

    @Test
    fun `capped delay keeps normalized quota detail out of the exception message`() = runTest {
        val h = Harness()
        val body = "quota exceeded " + "x".repeat(MAX_PROVIDER_ERROR_BODY_CHARS) + "unshown tail"
        val error = assertFailsWith<RetryDelayExceededError> {
            h.retry.retryProviderRequest(maxRetries = 1, maxRetryDelayMs = 5000) {
                throw ProviderHttpException(429, mapOf("retry-after" to listOf("60")), body)
            }
        }
        assertEquals("Server requested 60s retry delay (max: 5s)", error.message)
        val display = withCauseDetail(error)
        assertTrue(
            display.startsWith("Server requested 60s retry delay (max: 5s). 429: quota exceeded")
        )
        assertTrue("[truncated" in display)
        assertFalse("unshown tail" in display)
        assertTrue(h.sleeps.isEmpty())
    }

    @Test
    fun `fractional server delay above cap fails instead of truncating`() = runTest {
        for (headers in listOf(
            mapOf("retry-after-ms" to listOf("60000.9")),
            mapOf("retry-after" to listOf("60.0009"))
        )) {
            val h = Harness()
            var calls = 0
            val error = assertFailsWith<RetryDelayExceededError> {
                h.retry.retryProviderRequest(maxRetries = 3, maxRetryDelayMs = 60_000) {
                    calls++
                    throw httpError(429, headers)
                }
            }
            assertEquals(1, calls)
            assertTrue(h.sleeps.isEmpty())
            assertTrue("61s retry delay" in (error.message ?: ""))
        }
    }

    @Test
    fun `cap of zero disables the limit`() = runTest {
        val h = Harness()
        var calls = 0
        h.retry.retryProviderRequest(maxRetries = 1, maxRetryDelayMs = 0) {
            calls++
            if (calls == 1) throw httpError(429, mapOf("Retry-After-Ms" to listOf("120000")))
            "ok"
        }
        assertEquals(listOf(120_000L), h.sleeps)
    }

    @Test
    fun `retry-after-ms takes precedence over retry-after`() = runTest {
        val h = Harness()
        val error = httpError(
            429,
            mapOf(
                "Retry-After-Ms" to listOf("100"),
                "Retry-After" to listOf("30")
            )
        )
        assertEquals(100L, h.retry.retryDelayMs(error, 0, 60_000))
    }

    @Test
    fun `parses numeric prefixes like parseFloat`() = runTest {
        val h = Harness()
        assertEquals(
            1200L,
            h.retry.retryDelayMs(
                httpError(429, mapOf("retry-after-ms" to listOf("1200ms"))),
                0,
                60_000
            )
        )
        // JS longest-prefix semantics keep a trailing exponent:
        // parseFloat("1.e2") is 100, not the "1." prefix alone.
        assertEquals(
            100_000L,
            h.retry.retryDelayMs(
                httpError(429, mapOf("retry-after" to listOf("1.e2"))),
                0,
                1_000_000
            )
        )
        // parseFloat("0x10") is 0: the hex prefix is not a decimal literal.
        assertEquals(
            0L,
            h.retry.retryDelayMs(
                httpError(429, mapOf("retry-after" to listOf("0x10"))),
                0,
                60_000
            )
        )
        // parseFloat("Infinity") is infinite, so the header is unparseable
        // for a finite delay and the exponential backoff applies.
        assertEquals(
            500L,
            h.retry.retryDelayMs(
                httpError(429, mapOf("retry-after" to listOf("Infinity"))),
                0,
                60_000
            )
        )
        val error = httpError(
            429,
            mapOf(
                "Retry-After-Ms" to listOf("soon"),
                "Retry-After" to listOf("2")
            )
        )
        assertEquals(2000L, h.retry.retryDelayMs(error, 0, 60_000))
        val nan = httpError(
            429,
            mapOf(
                "Retry-After-Ms" to listOf("NaN"),
                "Retry-After" to listOf("2")
            )
        )
        assertEquals(2000L, h.retry.retryDelayMs(nan, 0, 60_000))
    }

    @Test
    fun `cancellation during backoff is terminal`() = runTest {
        val h = Harness()
        var calls = 0
        val retry = ProviderRetry(
            sleep = { throw kotlinx.coroutines.CancellationException("aborted") },
            clock = FakeClock(0L)
        )
        assertFailsWith<kotlinx.coroutines.CancellationException> {
            retry.retryProviderRequest(
                maxRetries = 2,
                maxRetryDelayMs = StreamOptions.DEFAULT_MAX_RETRY_DELAY_MS
            ) {
                calls++
                throw httpError(429)
            }
        }
        assertEquals(1, calls)
    }

    @Test
    fun `parses retry-after seconds`() = runTest {
        val h = Harness()
        h.retry.retryDelayMs(httpError(503, mapOf("Retry-After" to listOf("3"))), 0, 60_000).let {
            assertEquals(3000L, it)
        }
    }

    @Test
    fun `parses HTTP-date retry-after relative to injectable clock`() = runTest {
        val h = Harness()
        val future = java.time.Instant.ofEpochMilli(1_000_000L + 1000)
            .atZone(java.time.ZoneOffset.UTC)
            .format(java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME)
        val error = httpError(503, mapOf("Retry-After" to listOf(future)))
        assertEquals(1000L, h.retry.retryDelayMs(error, 0, 60_000))
    }

    @Test
    fun `parses ISO 8601 retry-after dates like Date parse`() {
        // Date.parse accepts RFC 1123 and ISO 8601; zoneless date-times are
        // read as local time and date-only forms as UTC, per ECMA-262. (In
        // retryDelayMs itself a leading-digit ISO date is intercepted by the
        // parseFloat-prefix branch first, exactly like pi's
        // Number.parseFloat.)
        assertEquals(
            1_002_000L,
            parseHttpDateMsOrNull("1970-01-01T00:16:42Z")
        )
        assertEquals(
            java.time.LocalDateTime.parse("1970-01-01T00:16:43")
                .atZone(java.time.ZoneId.systemDefault())
                .toInstant()
                .toEpochMilli(),
            parseHttpDateMsOrNull("1970-01-01T00:16:43")
        )
        assertEquals(86_400_000L, parseHttpDateMsOrNull("1970-01-02"))
        assertNull(parseHttpDateMsOrNull("soon"))
    }

    @Test
    fun `stale HTTP-date sleeps zero instead of negative`() = runTest {
        val h = Harness()
        val stale = java.time.Instant.ofEpochMilli(0)
            .atZone(java.time.ZoneOffset.UTC)
            .format(java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME)
        var calls = 0
        h.retry.retryProviderRequest(
            maxRetries = 1,
            maxRetryDelayMs = StreamOptions.DEFAULT_MAX_RETRY_DELAY_MS
        ) {
            calls++
            if (calls == 1) throw httpError(503, mapOf("Retry-After" to listOf(stale)))
            "ok"
        }
        // Raw delay is negative (pi returns it unclamped); the sleep clamps to zero.
        assertTrue(
            h.retry.retryDelayMs(httpError(503, mapOf("Retry-After" to listOf(stale))), 0, 60_000) <
                0
        )
        assertEquals(listOf(0L), h.sleeps)
    }

    @Test
    fun `exponential backoff capped at 8s with jitter`() = runTest {
        val h = Harness()
        h.randomValue = 0.5
        // 0.5 * 2^5 = 16 -> capped at 8s; jitter (1 - 0.5*0.25) = 0.875
        assertEquals(7000L, h.retry.retryDelayMs(httpError(500), 5, 60_000))
        h.randomValue = 0.0
        assertEquals(500L, h.retry.retryDelayMs(httpError(500), 0, 60_000))
    }

    @Test
    fun `exponential backoff is not capped by maxRetryDelayMs`() = runTest {
        val h = Harness()
        h.randomValue = 0.0
        assertEquals(8000L, h.retry.retryDelayMs(httpError(500), 10, maxRetryDelayMs = 1000))
    }

    @Test
    fun `maxRetries exhaust then throws`() = runTest {
        val h = Harness()
        var calls = 0
        assertFailsWith<ProviderHttpException> {
            h.retry.retryProviderRequest(
                maxRetries = 2,
                maxRetryDelayMs = StreamOptions.DEFAULT_MAX_RETRY_DELAY_MS
            ) {
                calls++
                throw httpError(500)
            }
        }
        assertEquals(3, calls)
        assertEquals(2, h.sleeps.size)
    }

    @Test
    fun `zero retries by default`() = runTest {
        val h = Harness()
        var calls = 0
        assertFailsWith<ProviderHttpException> {
            h.retry.retryProviderRequest(
                maxRetries = 0,
                maxRetryDelayMs = StreamOptions.DEFAULT_MAX_RETRY_DELAY_MS
            ) {
                calls++
                throw httpError(500)
            }
        }
        assertEquals(1, calls)
        assertTrue(h.sleeps.isEmpty())
    }
}
