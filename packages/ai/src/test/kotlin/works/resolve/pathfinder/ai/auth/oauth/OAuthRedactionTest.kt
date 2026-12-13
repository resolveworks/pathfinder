package works.resolve.pathfinder.ai.auth.oauth

import kotlin.test.assertContains
import kotlin.test.assertFalse
import org.junit.Test
import works.resolve.pathfinder.ai.auth.AuthEvent
import works.resolve.pathfinder.ai.auth.AuthPrompt
import works.resolve.pathfinder.ai.auth.AuthResult
import works.resolve.pathfinder.ai.auth.ModelAuth

class OAuthRedactionTest {
    @Test
    fun `browser interaction strings omit the verifier and callback path`() {
        val verifier = "synthetic-pkce-verifier"
        val pathToken = "synthetic-callback-path-token"
        val redirect = "http://localhost/oauth/callback/$pathToken"
        assertRedacted(Pkce(verifier, "public-challenge"), verifier)
        assertRedacted(
            AuthEvent.AuthUrl("https://example.invalid/authorize?state=$verifier"),
            verifier
        )
        assertRedacted(AuthPrompt.ManualCode("Paste the redirect URL", redirect), pathToken)
        assertRedacted(AuthEvent.Progress("Listening on $redirect"), pathToken)
    }

    @Test
    fun `device code strings omit codes and verification URLs`() {
        val deviceCode = "synthetic-device-code"
        val userCode = "synthetic-user-code"
        val uriMarker = "synthetic-verification-uri-marker"
        val uri = "https://example.invalid/activate/$uriMarker"
        val complete = "$uri?user_code=$userCode"
        assertRedacted(AuthEvent.DeviceCode(userCode, complete), userCode, uriMarker)
        assertRedacted(
            GitHubCopilotOAuthAuth.DeviceCodeResponse(deviceCode, userCode, uri, 5.0, 900.0),
            deviceCode,
            userCode,
            uriMarker
        )
        assertRedacted(
            KimiCodingOAuthAuth.DeviceAuthorization(
                deviceCode,
                userCode,
                uri,
                complete,
                5.0,
                900.0
            ),
            deviceCode,
            userCode,
            uriMarker
        )
        assertRedacted(
            XaiOAuthAuth.XaiDeviceCode(deviceCode, userCode, uri, complete, 5.0, 900.0),
            deviceCode,
            userCode,
            uriMarker
        )
    }

    @Test
    fun `callback and manual input strings omit codes and state`() {
        val code = "synthetic-authorization-code"
        val state = "synthetic-oauth-state"
        val pathToken = "synthetic-callback-path-token"
        assertRedacted(
            LoopbackCallbackRequest(
                "GET",
                "/callback/$pathToken",
                mapOf(
                    "code" to code,
                    "state" to state
                )
            ),
            code,
            state,
            pathToken
        )
        assertRedacted(LoopbackCallbackResponse(400, "Invalid code: $code"), code)
        assertRedacted(CallbackOrManualInput.Callback(code), code)
        assertRedacted(
            CallbackOrManualInput.Manual("http://localhost/?code=$code&state=$state"),
            code,
            state
        )
        assertRedacted(AnthropicOAuthAuth.ParsedAuthorizationInput(code, state), code, state)
        assertRedacted(OpenAiCodexOAuthAuth.AuthorizationInput(code, state), code, state)
    }

    @Test
    fun `token and auth wrapper strings omit credential values`() {
        val access = "synthetic-access-token"
        val refresh = "synthetic-refresh-token"
        val envValue = "synthetic-env-value"
        assertRedacted(KimiCodingOAuthAuth.TokenResponse(access, refresh, 123), access, refresh)
        assertRedacted(OAuthDeviceCodePollResult.Complete(access), access)
        assertRedacted(OAuthDeviceCodePollResult.Failed("Invalid token: $access"), access)
        assertRedacted(
            ModelAuth(apiKey = access, baseUrl = "https://example.invalid/?token=$refresh"),
            access,
            refresh
        )
        val bearerAuth = ModelAuth(headers = mapOf("Authorization" to "Bearer $access"))
        assertRedacted(bearerAuth, access)
        assertContains(bearerAuth.toString(), "Authorization")
        assertRedacted(
            AuthResult(bearerAuth, env = mapOf("CREDENTIAL" to envValue)),
            access,
            envValue
        )
    }

    private fun assertRedacted(value: Any, vararg markers: String) {
        val rendered = value.toString()
        markers.forEach {
            assertFalse(it in rendered, "${value.javaClass.simpleName} exposed a marker")
        }
    }
}
