package kizzy.gateway.test

import com.himyjan.kizzy.domain.interfaces.NoOpLogger
import kizzy.gateway.ClientIdentityProfile
import kizzy.gateway.DiscordWebSocketImpl
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * Regression tests for gateway IDENTIFY client fingerprint normalization.
 *
 * Raw user/self-bot account tokens must emit upstream Kizzy's minimal
 * `{os, browser, device}` block — no fabricated Android + desktop/iOS version/build
 * hybrid, no library-name device leak — because Discord's gateway anti-abuse closes
 * such sessions with 4004 Authentication failed. OAuth2 Bearer tokens keep their
 * caller-supplied extended profile unchanged.
 */
class GatewayIdentityProfileTest {

    private val json = Json { encodeDefaults = true }
    private val spoofedAndroidProfile = ClientIdentityProfile(
        os = "Android",
        operatingSystem = "android",
        systemVersion = "14",
        browser = "Discord Android",
        device = "1571063796418744412-manual_rpc",
        clientVersion = "16.3.8",
        clientBuildNumber = 16388,
    )
    private val oauth2Profile = ClientIdentityProfile.desktopDefault(
        clientVersion = "1.0.9175",
        clientBuildNumber = 354120,
    )

    private fun gatewayWith(token: String, profile: ClientIdentityProfile = spoofedAndroidProfile) =
        DiscordWebSocketImpl(token, NoOpLogger, identifyProfile = profile)

    private fun identifyPropertiesJson(token: String, profile: ClientIdentityProfile = spoofedAndroidProfile): JsonObject {
        val frame = json.encodeToString(gatewayWith(token, profile).buildIdentifyPayloadForTest(token, profile))
        return Json.parseToJsonElement(frame).jsonObject["properties"]!!.jsonObject
    }

    @Test
    fun `account token IDENTIFY never emits mismatched Android build fingerprint`() {
        val props = identifyPropertiesJson("unit.test.account.token")

        val browser = props["browser"]?.jsonPrimitive?.content
        val buildNumber = props["client_build_number"]?.jsonPrimitive?.intOrNull
        val clientVersion = props["client_version"]?.jsonPrimitive?.content
        assertFalse(
            "Account token IDENTIFY must not mix Discord Android with build 16388 / 16.3.8",
            browser == "Discord Android" && (buildNumber == 16388 || clientVersion == "16.3.8"),
        )
        assertEquals(setOf("os", "browser", "device"), props.keys)
        assertEquals("Discord Web", browser)
        assertEquals("Windows", props["os"]?.jsonPrimitive?.content)
        assertEquals("Windows", props["device"]?.jsonPrimitive?.content)
        assertFalse("Library name must not leak as device", props["device"]?.jsonPrimitive?.content == "ktor")
    }

    @Test
    fun `account token uses coherent web profile with minimal properties`() {
        val accountToken = "integration.test.account.token"
        val profile = gatewayWith(accountToken).effectiveIdentifyProfile()

        assertEquals(DiscordWebSocketImpl.ACCOUNT_TOKEN_IDENTITY_PROFILE, profile)
        assertNull("Effective profile must be internally consistent", profile.consistencyCheck())
        assertEquals("Discord Web", profile.browser)
        assertEquals("Windows", profile.os)
        assertEquals("", profile.clientVersion)
        assertEquals(354120, profile.clientBuildNumber)
    }

    @Test
    fun `OAuth2 Bearer IDENTIFY keeps caller supplied extended properties`() {
        val props = identifyPropertiesJson("Bearer fake.oauth.token", oauth2Profile)

        assertEquals(oauth2Profile.browser, props["browser"]?.jsonPrimitive?.content)
        assertEquals(oauth2Profile.clientVersion, props["client_version"]?.jsonPrimitive?.content)
        assertEquals(oauth2Profile.clientBuildNumber, props["client_build_number"]?.jsonPrimitive?.intOrNull)
        assertTrue(props.containsKey("system_version"))
        assertEquals(oauth2Profile, gatewayWith("Bearer fake.oauth.token", oauth2Profile).effectiveIdentifyProfile())
    }

    @Test
    fun `canonical account profile is internally consistent`() {
        assertNull(DiscordWebSocketImpl.ACCOUNT_TOKEN_IDENTITY_PROFILE.consistencyCheck())
        assertEquals(
            "{\"os\":\"Windows\",\"browser\":\"Discord Web\",\"device\":\"Windows\"}",
            String(
                Base64.getDecoder().decode(
                    DiscordWebSocketImpl.ACCOUNT_TOKEN_IDENTITY_PROFILE.encodeMinimalSuperPropertiesBase64(json),
                ),
                Charsets.UTF_8,
            ),
        )
    }
}
