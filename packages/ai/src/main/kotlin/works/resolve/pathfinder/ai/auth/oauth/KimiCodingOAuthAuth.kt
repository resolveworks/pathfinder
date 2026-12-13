package works.resolve.pathfinder.ai.auth.oauth

import java.io.IOException
import kotlin.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonObject
import works.resolve.pathfinder.ai.auth.AuthEvent
import works.resolve.pathfinder.ai.auth.AuthInteraction
import works.resolve.pathfinder.ai.auth.ModelAuth
import works.resolve.pathfinder.ai.auth.OAuthAuth
import works.resolve.pathfinder.ai.auth.OAuthCredential
import works.resolve.pathfinder.ai.utils.formUrlEncode
import works.resolve.pathfinder.ai.utils.lenientJson
import works.resolve.pathfinder.ai.utils.normalizedHttpUrlOrNull
import works.resolve.pathfinder.ai.utils.strictDouble
import works.resolve.pathfinder.ai.utils.string
/**
 * Divergence from pi: pi resolves the OAuth host from
 * `KIMI_CODE_OAUTH_HOST`/`KIMI_OAUTH_HOST` provider env overrides; the
 * Android process has no ambient provider env at this layer, so this port
 * always uses pi's default host [OAUTH_HOST].
 *
 * Secret safety: nothing secret is logged. Error text keeps only the
 * operation, status, and a JSON error object's structured `error` /
 * `error_description`; response bodies are never interpolated, since a
 * malformed token or device response can carry credentials. pi includes
 * those bodies.
 */
class KimiCodingOAuthAuth(
    private val http: OAuthHttpClient,
    private val clock: Clock = Clock.System
) : OAuthAuth {

    override val name: String = "Kimi Code (subscription)"
    override val isSubscription: Boolean = true
    override val loginLabel: String = "Sign in with Kimi Code"

    override suspend fun login(
        interaction: AuthInteraction,
        options: works.resolve.pathfinder.ai.auth.LoginOptions?
    ): OAuthCredential {
        val device = startDeviceAuthorization()
        interaction.notify(
            AuthEvent.DeviceCode(
                userCode = device.userCode,
                verificationUri = device.verificationUriComplete,
                intervalSeconds = device.intervalSeconds.toInt(),
                expiresInSeconds = device.expiresInSeconds.toInt()
            )
        )
        val token = pollForToken(device)
        return token.toCredential()
    }

    override suspend fun refresh(credential: OAuthCredential): OAuthCredential =
        refreshToken(credential.refresh).toCredential()

    override suspend fun toAuth(credential: OAuthCredential): ModelAuth =
        ModelAuth(headers = mapOf("Authorization" to "Bearer ${credential.access}"))

    internal data class DeviceAuthorization(
        val deviceCode: String,
        val userCode: String,
        val verificationUri: String,
        val verificationUriComplete: String,
        val intervalSeconds: Double,
        val expiresInSeconds: Double
    ) {
        override fun toString(): String =
            "DeviceAuthorization(deviceCode=<redacted>, userCode=<redacted>, " +
                "verificationUri=<redacted>, verificationUriComplete=<redacted>, " +
                "intervalSeconds=$intervalSeconds, expiresInSeconds=$expiresInSeconds)"
    }

    internal data class TokenResponse(val access: String, val refresh: String, val expires: Long) {
        override fun toString(): String =
            "TokenResponse(access=<redacted>, refresh=<redacted>, expires=$expires)"
    }

    private suspend fun startDeviceAuthorization(): DeviceAuthorization {
        val response = http.execute(
            OAuthHttpRequest(
                method = "POST",
                url = "$OAUTH_HOST/api/oauth/device_authorization",
                headers = FORM_HEADERS,
                body = formUrlEncode(mapOf("client_id" to CLIENT_ID)).toByteArray(Charsets.UTF_8),
                timeoutMs = REQUEST_TIMEOUT_MS
            )
        )

        if (response.status !in 200..299) {
            throw IllegalStateException(
                "Kimi Code device authorization failed with status ${response.status}${response.errorTextSuffix()}"
            )
        }

        val record = readJson(response)
        val deviceCode = record.string("device_code")
        val userCode = record.string("user_code")
        val verificationUri = trustedHttpUrl(record.string("verification_uri"))
        val verificationUriComplete = trustedHttpUrl(
            record.string("verification_uri_complete")
        )
        if (deviceCode == null || userCode == null || verificationUri == null ||
            verificationUriComplete == null
        ) {
            throw IllegalStateException(
                "Invalid Kimi Code device authorization response: ${REDACTED_BODY}"
            )
        }

        val interval = record.strictDouble("interval")
        val expiresIn = record.strictDouble("expires_in")
        return DeviceAuthorization(
            deviceCode = deviceCode,
            userCode = userCode,
            verificationUri = verificationUri,
            verificationUriComplete = verificationUriComplete,
            intervalSeconds = if (interval != null && interval.isFinite() &&
                interval > 0
            ) {
                interval
            } else {
                DEFAULT_POLL_INTERVAL_SECONDS.toDouble()
            },
            expiresInSeconds = if (expiresIn != null && expiresIn.isFinite() &&
                expiresIn > 0
            ) {
                expiresIn
            } else {
                DEVICE_CODE_TIMEOUT_SECONDS.toDouble()
            }
        )
    }

    internal fun parseTokenResponse(record: JsonObject?, operation: String): TokenResponse {
        val accessToken = record.string("access_token")
        val refreshToken = record.string("refresh_token")
        val expiresIn = record.strictDouble("expires_in")
        if (accessToken.isNullOrEmpty() || refreshToken.isNullOrEmpty() ||
            expiresIn == null || !expiresIn.isFinite() || expiresIn <= 0
        ) {
            throw IllegalStateException(
                "Kimi Code token $operation response missing fields: ${REDACTED_BODY}"
            )
        }
        return TokenResponse(
            access = accessToken,
            refresh = refreshToken,
            expires = clock.now().toEpochMilliseconds() + (expiresIn * 1000).toLong()
        )
    }

    private suspend fun pollForToken(device: DeviceAuthorization): TokenResponse =
        pollOAuthDeviceCodeFlow(
            OAuthDeviceCodePollOptions(
                intervalSeconds = device.intervalSeconds,
                expiresInSeconds = device.expiresInSeconds,
                waitBeforeFirstPoll = true,
                poll = { pollTokenRequest(device) }
            ),
            clock = clock
        )

    private suspend fun pollTokenRequest(
        device: DeviceAuthorization
    ): OAuthDeviceCodePollResult<TokenResponse> {
        val response = http.execute(
            OAuthHttpRequest(
                method = "POST",
                url = "$OAUTH_HOST/api/oauth/token",
                headers = FORM_HEADERS,
                body = formUrlEncode(
                    mapOf(
                        "client_id" to CLIENT_ID,
                        "device_code" to device.deviceCode,
                        "grant_type" to DEVICE_CODE_GRANT_TYPE
                    )
                ).toByteArray(Charsets.UTF_8),
                timeoutMs = REQUEST_TIMEOUT_MS
            )
        )

        if (response.status >= 500) {
            return OAuthDeviceCodePollResult.Failed(
                "Kimi Code device token request failed with status ${response.status}${response.errorTextSuffix()}"
            )
        }

        val record = readJson(response)
        if (response.status in 200..299 && record.string("access_token") != null) {
            return try {
                OAuthDeviceCodePollResult.Complete(parseTokenResponse(record, "poll"))
            } catch (error: IllegalStateException) {
                OAuthDeviceCodePollResult.Failed(error.message ?: error.toString())
            }
        }

        val error = record.string("error")
        val description = record.string("error_description")?.let { ": $it" } ?: ""
        return when (error) {
            "authorization_pending" -> OAuthDeviceCodePollResult.Pending

            "slow_down" -> {
                val interval = record.strictDouble("interval")
                OAuthDeviceCodePollResult.SlowDown(
                    if (interval != null && interval > 0) interval else null
                )
            }

            "expired_token" -> OAuthDeviceCodePollResult.Failed(
                "Kimi Code device authorization expired. Please restart login."
            )

            "access_denied" -> OAuthDeviceCodePollResult.Failed("Kimi Code login was denied.")

            else -> OAuthDeviceCodePollResult.Failed(
                "Kimi Code device token request failed (status ${response.status})" +
                    (error?.let { ": $it$description" } ?: "")
            )
        }
    }

    internal suspend fun refreshToken(refreshTokenValue: String): TokenResponse {
        var lastError: IllegalStateException? = null
        for (attempt in 0..REFRESH_MAX_RETRIES) {
            if (attempt > 0) {
                delay(1000L shl (attempt - 1))
            }
            currentCoroutineContext().ensureActive()

            val response: OAuthHttpResponse
            try {
                response = http.execute(
                    OAuthHttpRequest(
                        method = "POST",
                        url = "$OAUTH_HOST/api/oauth/token",
                        headers = FORM_HEADERS,
                        body = formUrlEncode(
                            mapOf(
                                "client_id" to CLIENT_ID,
                                "grant_type" to "refresh_token",
                                "refresh_token" to refreshTokenValue
                            )
                        ).toByteArray(Charsets.UTF_8),
                        timeoutMs = REQUEST_TIMEOUT_MS
                    )
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: IOException) {
                // pi catches any fetch error (including its abort timeout) and retries.
                lastError = IllegalStateException(error.message ?: error.toString(), error)
                continue
            }

            val record = readJson(response)
            if (response.status in 200..299) {
                return parseTokenResponse(record, "refresh")
            }

            // Unauthorized: the stored credential is dead; Models clears it and prompts re-login.
            if (response.status == 401 || response.status == 403 ||
                record.string("error") == "invalid_grant"
            ) {
                val description = record.string("error_description")?.let { ": $it" } ?: ""
                throw IllegalStateException(
                    "Kimi Code token refresh unauthorized (status ${response.status})$description"
                )
            }

            if (isRetryableRefreshFailure(response.status) && attempt < REFRESH_MAX_RETRIES) {
                lastError =
                    IllegalStateException(
                        "Kimi Code token refresh failed with status ${response.status}"
                    )
                continue
            }

            val detail = safeErrorDetail(record)
            throw IllegalStateException(
                "Kimi Code token refresh failed with status ${response.status}: $detail"
            )
        }

        throw lastError ?: IllegalStateException("Kimi Code token refresh failed")
    }

    private fun TokenResponse.toCredential(): OAuthCredential =
        OAuthCredential(access = access, refresh = refresh, expires = expires)

    companion object {
        const val CLIENT_ID: String = "17e5f671-d194-4dfb-9706-5516cb48c098"

        const val OAUTH_HOST: String = "https://auth.kimi.com"

        const val DEVICE_CODE_TIMEOUT_SECONDS: Long = 15 * 60

        const val DEFAULT_POLL_INTERVAL_SECONDS: Int = 5

        const val REQUEST_TIMEOUT_MS: Int = 30_000

        const val REFRESH_MAX_RETRIES: Int = 3

        private const val DEVICE_CODE_GRANT_TYPE = "urn:ietf:params:oauth:grant-type:device_code"

        internal const val REDACTED_BODY: String = GitHubCopilotOAuthAuth.REDACTED_BODY

        private val FORM_HEADERS = mapOf(
            "Content-Type" to "application/x-www-form-urlencoded",
            "Accept" to "application/json"
        )

        internal fun isRetryableRefreshFailure(status: Int): Boolean =
            status == 429 || status >= 500

        private fun readJson(response: OAuthHttpResponse): JsonObject? = try {
            lenientJson.parseToJsonElement(response.body.toString(Charsets.UTF_8)) as? JsonObject
        } catch (_: Exception) {
            null
        }

        /**
         * The verification URI is opened in the user's browser; only http(s)
         * URLs are trusted. Returns the WHATWG-normalized href
         * (`new URL(value).href` equivalent) like pi: lowercase scheme and
         * host, scheme-default ports dropped, empty path `/`, special-form
         * (`https:foo`) handling included. Non-http(s) schemes and
         * unparseable values are rejected — pi rejects them through the
         * protocol gate and URL constructor respectively.
         */
        internal fun trustedHttpUrl(value: String?): String? =
            if (value.isNullOrEmpty()) null else normalizedHttpUrlOrNull(value)

        /**
         * Redacts a response body down to its structured `error` /
         * `error_description` strings: provider-authored text can echo request
         * material, and a raw body can carry credentials. Anything else — an
         * unparseable body, a non-object, or no error fields — is replaced by
         * [REDACTED_BODY], never interpolated.
         */
        private fun safeErrorDetail(record: JsonObject?): String {
            val detail = listOfNotNull(
                record.string("error"),
                record.string("error_description")
            ).joinToString(": ")
            return detail.ifEmpty { REDACTED_BODY }
        }

        /** pi's `: ${await response.text()}` suffix, redacted down to structured error fields. */
        private fun OAuthHttpResponse.errorTextSuffix(): String {
            if (body.isEmpty()) return ""
            return ": ${safeErrorDetail(readJson(this))}"
        }
    }
}
