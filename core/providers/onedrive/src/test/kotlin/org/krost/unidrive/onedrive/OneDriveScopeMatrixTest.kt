package org.krost.unidrive.onedrive

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The scope matrix (#1236): what the sign-in asks for, per profile. The default is the own-drive read/write scope,
 * which covers every default-profile operation and the socket.io change channel on both account types. The wider
 * forms are asked only where Microsoft documents them: a webhook subscription on OneDrive for Business names
 * Files.Read.All, and the retired sharedWithMe listing refuses a token without one of the `*.All` permissions.
 * The documented sources are quoted in docs/dev/specs/onedrive-scopes.md.
 */
class OneDriveScopeMatrixTest {
    private val files = "https://graph.microsoft.com/Files.ReadWrite"
    private val filesReadAll = "https://graph.microsoft.com/Files.Read.All"
    private val filesReadWriteAll = "https://graph.microsoft.com/Files.ReadWrite.All"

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
    fun `include_shared keeps the transitional all-files form`() {
        assertEquals(listOf(files, filesReadWriteAll), OneDriveConfig(includeShared = true).requestedGraphScopes())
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

        val unparsable = OneDriveConfig(webhookEnabled = true, authEndpoint = "https://example.com/tenant/oauth2/v2.0")
        assertEquals(listOf(files, filesReadAll), unparsable.requestedGraphScopes())
    }

    @Test
    fun `an include_shared webhook profile on a work or school authority asks all three`() {
        val config =
            OneDriveConfig(
                includeShared = true,
                webhookEnabled = true,
                authEndpoint = "https://login.microsoftonline.com/organizations/oauth2/v2.0",
            )
        assertEquals(listOf(files, filesReadAll, filesReadWriteAll), config.requestedGraphScopes())
    }

    @Test
    fun `the sign-in scope string is the oidc scopes around the graph ones`() {
        val oauth = OAuthService(OneDriveConfig(includeShared = true))
        try {
            assertEquals("openid offline_access $files $filesReadWriteAll", oauth.scopes)
        } finally {
            oauth.close()
        }
    }
}
