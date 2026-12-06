package org.krost.unidrive.onedrive

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.runBlocking
import org.krost.unidrive.AuthenticationException
import org.krost.unidrive.CompleteAuthResult
import org.krost.unidrive.ConfigurationException
import org.krost.unidrive.testing.TestScratch
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail
import kotlin.test.assertTrue

/**
 * The profile's `application_id` reaches every OAuth request: provider construction, the device-code begin, the
 * pending flow a later process completes, and the token refresh. A value that is not a client-id GUID is refused at
 * the first read with the key named. A refresh under a changed registration presents the old refresh token to the
 * new client id, which Microsoft refuses — the user signs in again.
 */
class OneDriveApplicationIdTest {
    private val appId = "11111111-2222-3333-4444-555555555555"
    private lateinit var profileDir: Path

    @BeforeTest
    fun setUp() {
        profileDir = TestScratch.directory("od-app-id-")
    }

    @AfterTest
    fun tearDown() {
        profileDir.toFile().deleteRecursively()
    }

    private val deviceCodeBody =
        """{"device_code":"DC-1","user_code":"USR-1","verification_uri":"https://microsoft.com/devicelogin","expires_in":900,"interval":5,"message":"go"}"""
    private val tokenBody =
        """{"access_token":"${"x".repeat(200)}","token_type":"Bearer","expires_in":3600,"refresh_token":"rt-1","scope":"Files.ReadWrite offline_access openid"}"""

    private val pendingFile get() = profileDir.resolve(PENDING_DEVICE_FLOW_FILE)

    /** Records every OAuth request (URL and form body) and answers [status] with [body]. */
    private fun recording(
        seen: MutableList<Pair<String, String>>,
        status: HttpStatusCode,
        body: String,
    ): MockEngine =
        MockEngine { request ->
            seen += request.url.toString() to (request.body as TextContent).text
            respond(ByteReadChannel(body), status, headersOf("Content-Type" to listOf("application/json")))
        }

    private fun factory(engine: MockEngine) =
        object : OneDriveProviderFactory(credentialProtector = null) {
            override fun newOAuthServiceForBegin(profileDir: Path, config: OneDriveConfig): OAuthService =
                OAuthService(config, HttpClient(engine))

            // No sign-in test reaches the real Graph: /me answers 404, so no account name is kept.
            override fun newGraphApiForIdentity(
                profileDir: Path,
                token: org.krost.unidrive.onedrive.model.Token,
            ): GraphApiService =
                GraphApiService(
                    OneDriveConfig(tokenPath = profileDir),
                    engine = MockEngine { respond(ByteReadChannel(""), HttpStatusCode.NotFound) },
                ) { _, _ -> token.accessToken }
        }

    @Test
    fun `create carries the profile's application id into the provider`() {
        val provider = OneDriveProviderFactory(credentialProtector = null).create(mapOf("application_id" to appId), profileDir)
        assertEquals(appId, (provider as OneDriveProvider).config.applicationId)
        provider.close()
    }

    @Test
    fun `create without the setting keeps the default registration`() {
        val provider = OneDriveProviderFactory(credentialProtector = null).create(emptyMap(), profileDir)
        assertEquals(OneDriveConfig.DEFAULT_APP_ID, (provider as OneDriveProvider).config.applicationId)
        provider.close()
    }

    @Test
    fun `a blank application id reads as unset`() {
        val provider = OneDriveProviderFactory(credentialProtector = null).create(mapOf("application_id" to "   "), profileDir)
        assertEquals(OneDriveConfig.DEFAULT_APP_ID, (provider as OneDriveProvider).config.applicationId)
        provider.close()
    }

    @Test
    fun `an application id that is not a guid is refused with the key named`() {
        for (bad in listOf("not-a-guid", "12345", "zzzzzzzz-zzzz-zzzz-zzzz-zzzzzzzzzzzz")) {
            try {
                OneDriveProviderFactory(credentialProtector = null).create(mapOf("application_id" to bad), profileDir)
                fail("expected a refusal for '$bad'")
            } catch (e: ConfigurationException) {
                assertTrue("application_id" in e.message, "message was: ${e.message}")
                assertTrue(bad in e.message, "message was: ${e.message}")
            }
        }
    }

    @Test
    fun `begin requests a device code for the profile's registration`() {
        val seen = mutableListOf<Pair<String, String>>()
        val handle =
            runBlocking {
                factory(recording(seen, HttpStatusCode.OK, deviceCodeBody))
                    .beginInteractiveAuth(profileDir, mapOf("application_id" to appId))
                    .continuationHandle
            }
        OneDriveDeviceFlowRegistry.remove(handle)?.oauthService?.close()

        val (_, body) = seen.single()
        assertTrue("client_id=$appId" in body, body)
    }

    @Test
    fun `a later process completes the flow against the registration it began at`() {
        val seen = mutableListOf<Pair<String, String>>()
        val handle =
            runBlocking {
                factory(recording(seen, HttpStatusCode.OK, deviceCodeBody))
                    .beginInteractiveAuth(profileDir, mapOf("application_id" to appId))
                    .continuationHandle
            }
        OneDriveDeviceFlowRegistry.remove(handle)?.oauthService?.close()
        assertTrue(appId in Files.readString(pendingFile), "the pending flow keeps the registration it began at")

        // The profile's registration has moved on (here: back to unset) before the second process completes.
        val polled = mutableListOf<Pair<String, String>>()
        val result = runBlocking { factory(recording(polled, HttpStatusCode.OK, tokenBody)).completeInteractiveAuth(profileDir, handle, null, emptyMap()) }

        assertEquals(CompleteAuthResult.Success(), result)
        val (_, body) = polled.single()
        assertTrue("client_id=$appId" in body, body)
    }

    @Test
    fun `a pending flow from before the field polls the default registration`() {
        val handle = "H-before-the-field"
        Files.writeString(
            pendingFile,
            """{"handle":"$handle","deviceCode":"DC-1","expiresAtMillis":${System.currentTimeMillis() + 600_000}}""",
        )

        val polled = mutableListOf<Pair<String, String>>()
        val result = runBlocking { factory(recording(polled, HttpStatusCode.OK, tokenBody)).completeInteractiveAuth(profileDir, handle, null, emptyMap()) }

        assertEquals(CompleteAuthResult.Success(), result)
        val (_, body) = polled.single()
        assertTrue("client_id=${OneDriveConfig.DEFAULT_APP_ID}" in body, body)
    }

    @Test
    fun `a refresh under a changed registration presents the old refresh token to the new client id`() {
        val seen = mutableListOf<Pair<String, String>>()
        val refused = recording(seen, HttpStatusCode.BadRequest, """{"error":"invalid_grant","error_description":"The refresh token was issued to another client."}""")
        val oauth = OAuthService(OneDriveConfig(tokenPath = profileDir, applicationId = appId), HttpClient(refused))

        try {
            runBlocking {
                try {
                    oauth.refreshToken("rt-old-registration")
                    fail("expected the refresh to be refused")
                } catch (e: AuthenticationException) {
                    val message = e.message ?: ""
                    assertTrue("refresh" in message.lowercase(), "message was: $message")
                }
            }
        } finally {
            oauth.close()
        }

        val (_, body) = seen.single()
        assertTrue("client_id=$appId" in body, body)
        assertTrue("refresh_token=rt-old-registration" in body, body)
    }
}
