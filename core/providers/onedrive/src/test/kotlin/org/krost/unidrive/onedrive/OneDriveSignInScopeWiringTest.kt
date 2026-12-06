package org.krost.unidrive.onedrive

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.runBlocking
import org.krost.unidrive.testing.TestScratch
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

// The scope matrix (#1236) only holds if the profile's keys reach the config each sign-in path runs with: the provider's
// (console sign-in through TokenManager) and the one beginInteractiveAuth builds (device code, admin-consent URL).
class OneDriveSignInScopeWiringTest {
    private val profileDir: Path = TestScratch.directory("scope-wiring-")
    private val organizations = "https://login.microsoftonline.com/organizations/oauth2/v2.0"
    private val narrow = listOf(OneDriveConfig.GRAPH_FILES_SCOPE)
    private val webhookWide = listOf(OneDriveConfig.GRAPH_FILES_SCOPE, OneDriveConfig.GRAPH_FILES_READ_ALL_SCOPE)

    @AfterTest
    fun tearDown() {
        profileDir.toFile().deleteRecursively()
    }

    // Records the config beginInteractiveAuth hands to its OAuthService, against a device-code endpoint that answers.
    private fun recordingFactory(seen: MutableList<OneDriveConfig>): OneDriveProviderFactory =
        object : OneDriveProviderFactory() {
            override fun newOAuthServiceForBegin(
                profileDir: Path,
                config: OneDriveConfig,
            ): OAuthService {
                seen += config
                return OAuthService(config, HttpClient(deviceCodeEngine()))
            }
        }

    private fun deviceCodeEngine(): MockEngine =
        MockEngine {
            respond(
                ByteReadChannel(
                    """{"device_code":"DC","user_code":"U","verification_uri":"https://microsoft.com/devicelogin","expires_in":900,"interval":5}""",
                ),
                HttpStatusCode.OK,
                headersOf("Content-Type" to listOf("application/json")),
            )
        }

    private fun beginScopes(properties: Map<String, String?>): List<String> {
        val seen = mutableListOf<OneDriveConfig>()
        val factory = recordingFactory(seen)
        runBlocking {
            val begun = factory.beginInteractiveAuth(profileDir, properties)
            // The flow stays pending in the process-wide registry; cancel it so other tests start with an empty one.
            factory.cancelInteractiveAuth(begun.continuationHandle)
        }
        return seen.single().requestedGraphScopes()
    }

    @Test
    fun `a work or school webhook profile's device-code sign-in asks the read-all form`() {
        assertEquals(webhookWide, beginScopes(mapOf("authority_url" to organizations, "webhook" to "true")))
    }

    @Test
    fun `a work or school profile without a webhook signs in with the own-drive form`() {
        assertEquals(narrow, beginScopes(mapOf("authority_url" to organizations)))
    }

    @Test
    fun `a work or school webhook profile's provider asks the read-all form`() {
        val provider =
            OneDriveProviderFactory().create(mapOf("authority_url" to organizations, "webhook" to "true"), profileDir) as OneDriveProvider
        try {
            assertEquals(webhookWide, provider.config.requestedGraphScopes())
        } finally {
            provider.close()
        }
    }

    @Test
    fun `the device-code and the provider sign-in ask the same scopes for one profile`() {
        val properties = mapOf("authority_url" to organizations, "webhook" to "true", "include_shared" to "true")
        val provider = OneDriveProviderFactory().create(properties, profileDir) as OneDriveProvider
        try {
            assertEquals(provider.config.requestedGraphScopes(), beginScopes(properties))
        } finally {
            provider.close()
        }
    }
}
