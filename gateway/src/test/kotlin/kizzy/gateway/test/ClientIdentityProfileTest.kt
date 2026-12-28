package kizzy.gateway.test

import kizzy.gateway.ClientIdentityProfile
import kizzy.gateway.IdentityProfileMatrix
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClientIdentityProfileTest {

    private val json = Json { encodeDefaults = true }

    @Test
    fun `androidDefault produces correct SoundCloud profile`() {
        val profile = ClientIdentityProfile.androidDefault(
            clientVersion = "16.3.8",
            clientBuildNumber = 16388,
            deviceModel = "Pixel 9",
            releaseVersion = "14"
        )

        assertEquals("Android", profile.os)
        assertEquals("android", profile.operatingSystem)
        assertEquals("14", profile.systemVersion)
        assertEquals("Discord Android", profile.browser)
        assertEquals("Pixel 9", profile.device)
        assertEquals("16.3.8", profile.clientVersion)
        assertEquals(16388, profile.clientBuildNumber)
    }

    @Test
    fun `desktopDefault produces correct Windows profile`() {
        val profile = ClientIdentityProfile.desktopDefault(
            clientVersion = "16.3.8",
            clientBuildNumber = 16388,
            systemVersion = "10.0.22631"
        )

        assertEquals("Windows", profile.os)
        assertEquals("windows", profile.operatingSystem)
        assertEquals("10.0.22631", profile.systemVersion)
        assertEquals("Discord Client", profile.browser)
        assertEquals("Desktop", profile.device)
        assertEquals("16.3.8", profile.clientVersion)
        assertEquals(16388, profile.clientBuildNumber)
    }

    @Test
    fun `webDefault produces correct web profile`() {
        val profile = ClientIdentityProfile.webDefault(
            clientVersion = "16.3.8",
            clientBuildNumber = 16388
        )

        assertEquals("Windows", profile.os)
        assertEquals("windows", profile.operatingSystem)
        assertEquals("10.0.22631", profile.systemVersion)
        assertEquals("Discord Web", profile.browser)
        assertEquals("Desktop", profile.device)
        assertEquals("16.3.8", profile.clientVersion)
        assertEquals(16388, profile.clientBuildNumber)
    }

    @Test
    fun `buildUserAgent produces correctly formatted user agent`() {
        val profile = ClientIdentityProfile.androidDefault(
            clientVersion = "16.3.8",
            clientBuildNumber = 16388,
            deviceModel = "Pixel 9",
            releaseVersion = "14"
        )

        val ua = profile.buildUserAgent()
        assertEquals("Mozilla/5.0 (Android; android 14) Discord Android/16.3.8", ua)
    }

    @Test
    fun `toIdentifyProperties produces correct Discord gateway payload`() {
        val profile = ClientIdentityProfile.androidDefault(
            clientVersion = "16.3.8",
            clientBuildNumber = 16388,
            deviceModel = "Pixel 9",
            releaseVersion = "14"
        )

        val props = profile.toIdentifyProperties()
        assertEquals("Android", props.os)
        assertEquals("android", profile.operatingSystem)
        assertEquals("14", profile.systemVersion)
        assertEquals("Discord Android", profile.browser)
        assertEquals("Pixel 9", profile.device)
        assertEquals("16.3.8", profile.clientVersion)
        assertEquals(16388, profile.clientBuildNumber)
    }

    @Test
    fun `encodeSuperPropertiesBase64 produces valid base64`() {
        val profile = ClientIdentityProfile.desktopDefault(
            clientVersion = "16.3.8",
            clientBuildNumber = 16388
        )

        val encoded = profile.encodeSuperPropertiesBase64(json)
        val decoded = String(java.util.Base64.getDecoder().decode(encoded))
        // Decoded JSON should contain all expected fields
        assertTrue(decoded.contains("\"os\":\"Windows\""))
        assertTrue(decoded.contains("\"browser\":\"Discord Client\""))
        assertTrue(decoded.contains("\"device\":\"Desktop\""))
        assertTrue(decoded.contains("\"system_version\":\"10.0.22631\""))
        assertTrue(decoded.contains("\"client_build_number\":16388"))
        assertTrue(decoded.contains("\"client_version\":\"16.3.8\""))
        assertTrue(decoded.contains("\"operating_system\":\"windows\""))
    }

    @Test
    fun `buildSuperPropertiesBase64 produces stable output for same profile`() {
        val profile = ClientIdentityProfile.androidDefault(
            clientVersion = "16.3.8",
            clientBuildNumber = 16388
        )

        val encoded1 = profile.encodeSuperPropertiesBase64(json)
        val encoded2 = profile.encodeSuperPropertiesBase64(json)
        assertEquals(encoded1, encoded2)
    }

    @Test
    fun `different profiles produce different base64 output`() {
        val androidProfile = ClientIdentityProfile.androidDefault(
            clientVersion = "16.3.8",
            clientBuildNumber = 16388,
            deviceModel = "Pixel 9",
            releaseVersion = "14"
        )
        val desktopProfile = ClientIdentityProfile.desktopDefault(
            clientVersion = "16.3.8",
            clientBuildNumber = 16388
        )

        val androidEncoded = androidProfile.encodeSuperPropertiesBase64(json)
        val desktopEncoded = desktopProfile.encodeSuperPropertiesBase64(json)

        assertNotEquals(androidEncoded, desktopEncoded)
    }

    @Test
    fun `consistencyCheck rejects Android with desktop version or low build`() {
        val hybrid = ClientIdentityProfile.androidDefault(
            clientVersion = "16.3.8",
            clientBuildNumber = 16388,
            deviceModel = "Pixel 9",
        )
        assertTrue(hybrid.consistencyCheck()!!.contains("mobile client version/build"))
    }

    @Test
    fun `consistencyCheck accepts coherent Android Web and Desktop profiles`() {
        val android = ClientIdentityProfile.androidDefault(
            clientVersion = "250.16 (4538)",
            clientBuildNumber = 253810,
            deviceModel = "Pixel 9",
        )
        val web = ClientIdentityProfile.webDefault(
            clientVersion = "",
            clientBuildNumber = 354120,
        ).copy(browser = "Discord Web", device = "Windows")
        val desktop = ClientIdentityProfile.desktopDefault(
            clientVersion = "1.0.9175",
            clientBuildNumber = 354120,
        )
        assertNull(android.consistencyCheck())
        assertNull(web.consistencyCheck())
        assertNull(desktop.consistencyCheck())
    }

    @Test
    fun `every built-in identity matrix preset passes the runtime IDENTIFY validator`() {
        IdentityProfileMatrix.ALL_PRESETS.forEach { preset ->
            assertNull(
                "Preset ${preset.browser}/${preset.os} failed validation",
                IdentityProfileMatrix.validate(preset),
            )
            assertNull(
                "Preset ${preset.browser}/${preset.os} failed consistencyCheck",
                preset.validateIdentifyProfile(),
            )
        }
        for (platform in listOf("", null, "desktop", "web", "android", "ios", "samsung", "xbox", "ps5")) {
            val profile = IdentityProfileMatrix.forPlatform(platform)
            assertNull(
                "Platform '$platform' produced invalid profile",
                IdentityProfileMatrix.validate(profile),
            )
        }
    }

    @Test
    fun `desktop profile does not use the fabricated 16 3 8 build`() {
        val desktop = IdentityProfileMatrix.DESKTOP
        assertTrue(desktop.clientVersion.startsWith("1.0."))
        assertTrue(desktop.clientBuildNumber >= 100_000)
        assertEquals("Discord Client", desktop.browser)
    }
}
