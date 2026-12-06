package org.krost.unidrive.cli

import org.krost.unidrive.sync.SyncConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

// The profile key `webhook` reaches the provider's properties, so a OneDrive sign-in can ask the scope its
// subscription needs on a work or school account (#1236).
class OneDriveWebhookKeyTest {
    private fun webhookProperty(line: String): String? {
        val raw = SyncConfig.parseRaw("[providers.od]\ntype = \"onedrive\"\n$line\n").providers.getValue("od")
        return Main().rawProviderToProperties(raw)["webhook"]
    }

    @Test
    fun `webhook = true reaches the provider properties`() {
        assertEquals("true", webhookProperty("webhook = true"))
    }

    @Test
    fun `an absent webhook key stays absent`() {
        assertNull(webhookProperty(""))
    }
}
