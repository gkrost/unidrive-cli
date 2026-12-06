package org.krost.unidrive.onedrive

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The browser sign-in callback listens on a loopback port that the authorize request's redirect URI
 * must point at. 8080 stays the default; `UNIDRIVE_ONEDRIVE_OAUTH_PORT` moves it when another
 * service already holds 8080.
 */
class OneDriveOAuthPortTest {
    @Test
    fun `the default port stays 8080 and the default redirect URI is unchanged`() {
        assertEquals(8080, OneDriveConfig.DEFAULT_OAUTH_CALLBACK_PORT)
        assertEquals("http://127.0.0.1:8080/callback", OneDriveConfig.DEFAULT_REDIRECT_URI)
        assertEquals(OneDriveConfig.DEFAULT_REDIRECT_URI, OneDriveConfig(oauthCallbackPort = 8080).redirectUri)
    }

    @Test
    fun `a configured port is used and the redirect URI follows it`() {
        val config = OneDriveConfig(oauthCallbackPort = 9090)
        assertEquals(9090, config.oauthCallbackPort)
        assertEquals("http://127.0.0.1:9090/callback", config.redirectUri)
    }

    @Test
    fun `the localhost fallback host is selectable and the redirect URI follows it`() {
        assertEquals("localhost", OneDriveConfig.resolveRedirectHost("localhost"))
        assertEquals("localhost", OneDriveConfig.resolveRedirectHost(" LocalHost "))
        assertEquals("http://localhost:9090/callback", OneDriveConfig(oauthCallbackPort = 9090, oauthRedirectHost = "localhost").redirectUri)
    }

    @Test
    fun `an absent or unknown redirect host falls back to the loopback IP`() {
        for (raw in listOf(null, "", "127.0.0.1", "example.com", "::1")) {
            assertEquals("127.0.0.1", OneDriveConfig.resolveRedirectHost(raw), "raw=$raw")
        }
    }

    @Test
    fun `an explicit redirect URI still wins`() {
        val config = OneDriveConfig(oauthCallbackPort = 9090, redirectUri = "http://localhost:7000/custom")
        assertEquals("http://localhost:7000/custom", config.redirectUri)
    }

    @Test
    fun `the environment value is parsed as a port`() {
        assertEquals(9090, OneDriveConfig.resolveOAuthCallbackPort("9090"))
        assertEquals(9090, OneDriveConfig.resolveOAuthCallbackPort(" 9090 "))
        assertEquals(1, OneDriveConfig.resolveOAuthCallbackPort("1"))
        assertEquals(65535, OneDriveConfig.resolveOAuthCallbackPort("65535"))
    }

    @Test
    fun `an absent or invalid environment value falls back to the default port`() {
        for (raw in listOf(null, "", "  ", "abc", "80x", "0", "-1", "65536", "99999999999")) {
            assertEquals(
                OneDriveConfig.DEFAULT_OAUTH_CALLBACK_PORT,
                OneDriveConfig.resolveOAuthCallbackPort(raw),
                "raw=$raw",
            )
        }
    }

    @Test
    fun `the factory reads oauth_redirect_host from the profile properties`() {
        fun redirectFor(props: Map<String, String?>): String {
            val dir = org.krost.unidrive.testing.TestScratch.directory("od-redirect-host")
            val provider = OneDriveProviderFactory().create(props, dir) as OneDriveProvider
            try {
                return provider.config.redirectUri
            } finally {
                provider.close()
                dir.toFile().deleteRecursively()
            }
        }
        assertEquals("http://127.0.0.1:8080/callback", redirectFor(emptyMap()))
        assertEquals("http://localhost:8080/callback", redirectFor(mapOf("oauth_redirect_host" to "localhost")))
    }
}
