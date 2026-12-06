package org.krost.unidrive.cli

import org.krost.unidrive.sync.SyncConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The profile key `oauth_redirect_host` travels from config.toml into the properties map the OneDrive and Dropbox factories read. */
class OauthRedirectHostKeyTest {
    private fun propertiesOf(type: String, extra: String): Map<String, String?> =
        Main().rawProviderToProperties(SyncConfig.parseRaw("[providers.p]\ntype = \"$type\"\n$extra\n").providers.getValue("p"))

    @Test
    fun `oauth_redirect_host in a onedrive profile reaches the properties`() {
        assertEquals("localhost", propertiesOf("onedrive", "oauth_redirect_host = \"localhost\"")["oauth_redirect_host"])
    }

    @Test
    fun `oauth_redirect_host in a dropbox profile reaches the properties`() {
        assertEquals("localhost", propertiesOf("dropbox", "oauth_redirect_host = \"localhost\"")["oauth_redirect_host"])
    }

    @Test
    fun `an absent oauth_redirect_host stays absent so the loopback default applies`() {
        assertNull(propertiesOf("onedrive", "")["oauth_redirect_host"])
    }
}
