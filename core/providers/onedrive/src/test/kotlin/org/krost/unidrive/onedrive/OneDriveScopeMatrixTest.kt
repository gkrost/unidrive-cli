package org.krost.unidrive.onedrive

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The scope matrix (#1236): what the sign-in asks for, per profile. The default is the own-drive read/write scope,
 * which covers every default-profile operation and the socket.io change channel on both account types. The wider
 * form is asked only where Microsoft documents it: a webhook subscription on OneDrive for Business names
 * Files.Read.All. `include_shared` asks nothing wider: the sharedWithMe listing it served is retired (owner decision).
 * The documented sources are quoted in docs/dev/specs/onedrive-scopes.md.
 */
class OneDriveScopeMatrixTest {
    private val files = "https://graph.microsoft.com/Files.ReadWrite"
    private val filesReadAll = "https://graph.microsoft.com/Files.Read.All"

    @Test
    fun `the default profile asks the own-drive scope alone`() {
        assertEquals(listOf(files), OneDriveConfig().requestedGraphScopes())
    }

    @Test
    fun `a webhook on the personal authority needs no wider form`() {
        assertEquals(
            listOf(files),
            OneDriveConfig(webhookEnabled = true).requestedGraphScopes(),
            "the default authority is the personal one; a personal webhook subscription is covered by Files.ReadWrite",
        )
    }

    @Test
    fun `include_shared asks no wider form`() {
        assertEquals(listOf(files), OneDriveConfig(includeShared = true).requestedGraphScopes())
    }

    @Test
    fun `a webhook on a work or school authority adds the read-all form the subscription api names`() {
        val organizations =
            OneDriveConfig(webhookEnabled = true, authEndpoint = "https://login.microsoftonline.com/organizations/oauth2/v2.0")
        assertEquals(listOf(files, filesReadAll), organizations.requestedGraphScopes())

        val tenant =
            OneDriveConfig(
                webhookEnabled = true,
                authEndpoint = "https://login.microsoftonline.com/11111111-2222-3333-4444-555555555555/oauth2/v2.0",
            )
        assertEquals(listOf(files, filesReadAll), tenant.requestedGraphScopes())
    }

    @Test
    fun `an authority that is not readable as personal asks the wider form when a webhook is on`() {
        val common = OneDriveConfig(webhookEnabled = true, authEndpoint = "https://login.microsoftonline.com/common/oauth2/v2.0")
        assertEquals(listOf(files, filesReadAll), common.requestedGraphScopes())

        val otherHost = OneDriveConfig(webhookEnabled = true, authEndpoint = "https://example.com/tenant/oauth2/v2.0")
        assertEquals(listOf(files, filesReadAll), otherHost.requestedGraphScopes())

        val unparsable = OneDriveConfig(webhookEnabled = true, authEndpoint = "nonsense")
        assertEquals(listOf(files, filesReadAll), unparsable.requestedGraphScopes())
    }

    @Test
    fun `a consumers path on an authority the engine does not talk to is not read as personal`() {
        for (endpoint in listOf(
            "http://login.microsoftonline.com/consumers/oauth2/v2.0",
            "https://example.com/consumers/oauth2/v2.0",
            "https://login.microsoftonline.com:8443/consumers/oauth2/v2.0",
        )) {
            assertEquals(
                listOf(files, filesReadAll),
                OneDriveConfig(webhookEnabled = true, authEndpoint = endpoint).requestedGraphScopes(),
                endpoint,
            )
        }
    }

    @Test
    fun `an include_shared webhook profile on a work or school authority asks the webhook form only`() {
        val config =
            OneDriveConfig(
                includeShared = true,
                webhookEnabled = true,
                authEndpoint = "https://login.microsoftonline.com/organizations/oauth2/v2.0",
            )
        assertEquals(listOf(files, filesReadAll), config.requestedGraphScopes())
    }

    @Test
    fun `the sign-in scope string is the oidc scopes around the graph ones`() {
        val oauth = OAuthService(OneDriveConfig(includeShared = true))
        try {
            assertEquals("openid offline_access $files", oauth.scopes)
        } finally {
            oauth.close()
        }
    }
}
