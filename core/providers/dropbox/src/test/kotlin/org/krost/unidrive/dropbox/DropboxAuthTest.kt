package org.krost.unidrive.dropbox

import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.pluginOrNull
import io.ktor.http.Url
import kotlinx.coroutines.Job
import kotlinx.serialization.json.jsonPrimitive
import org.krost.unidrive.CompleteAuthResult
import org.krost.unidrive.ConfigurationException
import org.krost.unidrive.CredentialHealth
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.krost.unidrive.testing.TestScratch

/** The sign-in request (PKCE, offline access, the loopback redirect) and what the factory asks of a profile. */
class DropboxAuthTest {
    private val dir = TestScratch.directory("dropbox-auth")

    // The profile's non-secret config the CLI hands to begin and complete.
    private val profile = mapOf("client_id" to "app-key-from-profile")

    @Test
    fun `the authorization url asks for offline access with a PKCE challenge`() {
        val auth = DropboxAuth(DropboxConfig(appKey = "key", tokenPath = dir, oauthCallbackPort = 8123), FakeDropbox().let { io.ktor.client.HttpClient(it.engine) })

        val url = Url(auth.authorizationUrl(state = "st", challenge = "ch"))

        assertEquals("www.dropbox.com", url.host)
        assertEquals("key", url.parameters["client_id"])
        assertEquals("code", url.parameters["response_type"])
        assertEquals("offline", url.parameters["token_access_type"])
        assertEquals("S256", url.parameters["code_challenge_method"])
        assertEquals("ch", url.parameters["code_challenge"])
        assertEquals("st", url.parameters["state"])
        assertEquals("http://127.0.0.1:8123/callback", url.parameters["redirect_uri"])
    }

    @Test
    fun `the default redirect host is the loopback IP and the localhost fallback is selectable`() {
        assertEquals("http://127.0.0.1:8123/callback", DropboxConfig(appKey = "key", tokenPath = dir, oauthCallbackPort = 8123).redirectUri)
        assertEquals("localhost", DropboxConfig.resolveRedirectHost(" LocalHost "))
        for (raw in listOf(null, "", "127.0.0.1", "example.com")) assertEquals("127.0.0.1", DropboxConfig.resolveRedirectHost(raw), "raw=$raw")
        val config = DropboxConfig(appKey = "key", tokenPath = dir, oauthCallbackPort = 8123, oauthRedirectHost = "localhost")
        assertEquals("http://localhost:8123/callback", config.redirectUri)
    }

    @Test
    fun `a profile without an app key is refused with how to get one`() {
        if (System.getenv(DropboxConfig.CLIENT_ID_ENV) != null) return
        val e = assertFailsWith<ConfigurationException> { DropboxProviderFactory().create(emptyMap(), dir) }
        assertTrue(e.message.contains("client_id"))
        assertIs<CredentialHealth.Missing>(DropboxProviderFactory().checkCredentialHealth(emptyMap(), dir))
    }

    @Test
    fun `a stored refresh token makes the credential healthy`() {
        Files.writeString(
            dir.resolve(DropboxAuth.TOKEN_FILE),
            org.krost.unidrive.UnidriveJson.encodeToString(DropboxToken.serializer(), DropboxToken("a".repeat(40), 0, "r")),
        )
        val factory = DropboxProviderFactory()

        assertEquals(CredentialHealth.Ok, factory.checkCredentialHealth(mapOf("client_id" to "k"), dir))
        assertTrue(factory.isAuthenticated(mapOf("client_id" to "k"), dir))
    }

    // -- #142: the redirect URI Dropbox matches is named in what the user sees ---------------

    @Test
    fun `the browser sign-in names the exact redirect uri, also for a custom port`() {
        val redirectUri = DropboxConfig(appKey = "key", tokenPath = dir, oauthCallbackPort = 8123).redirectUri

        assertTrue("http://127.0.0.1:8123/callback" in redirectNotice(redirectUri), redirectNotice(redirectUri))
        assertEquals(
            "Redirect URI used for this attempt: http://127.0.0.1:8123/callback. " +
                "Set ${DropboxConfig.OAUTH_PORT_ENV} to a free port, rerun sign-in, and register the exact redirect URI " +
                "printed on retry with the Dropbox app.",
            bindFailureHint(redirectUri),
        )
    }

    // -- archive#866: the no-redirect code flow ------------------------------------------

    @Test
    fun `the no-redirect url carries no redirect uri`() =
        kotlinx.coroutines.runBlocking<Unit> {
            val auth = DropboxAuth(DropboxConfig(appKey = "key", tokenPath = dir), FakeDropbox().let { io.ktor.client.HttpClient(it.engine) })

            val url = Url(auth.authorizationUrl(state = "st", challenge = "ch", redirect = false))

            assertEquals("key", url.parameters["client_id"])
            assertEquals("code", url.parameters["response_type"])
            assertEquals("offline", url.parameters["token_access_type"])
            assertEquals("ch", url.parameters["code_challenge"])
            assertEquals(null, url.parameters["redirect_uri"], "no redirect: Dropbox shows a code to paste")
        }

    @Test
    fun `begin hands out the url, complete exchanges the pasted code, a repeat is refused`() =
        kotlinx.coroutines.runBlocking<Unit> {
            val fake = FakeDropbox()
            fake.json(
                "oauth2/token",
                """{"access_token":"${"a".repeat(40)}","expires_in":14400,"refresh_token":"r1","account_id":"dbid:a"}""",
            )
            val factory =
                object : DropboxProviderFactory() {
                    override fun newHttpClientForBegin() = io.ktor.client.HttpClient(fake.engine)
                }

            val begun = factory.beginInteractiveAuth(dir, profile)
            val authorizeUrl = Url(begun.fields.getValue("authorize_url").jsonPrimitive.content)
            assertEquals("www.dropbox.com", authorizeUrl.host)
            assertEquals("app-key-from-profile", authorizeUrl.parameters["client_id"], "the app key is the profile's")

            val outcome = factory.completeInteractiveAuth(dir, begun.continuationHandle, "the-pasted-code", profile)
            assertIs<CompleteAuthResult.Success>(outcome)
            assertTrue(Files.exists(dir.resolve(DropboxAuth.TOKEN_FILE)), "the grant is stored")
            val exchange = fake.callsTo("oauth2/token").single().body.toString(Charsets.UTF_8)
            assertTrue("code=the-pasted-code" in exchange, exchange)
            assertTrue("client_id=app-key-from-profile" in exchange, "the exchange names the profile's app key: $exchange")
            assertTrue("redirect_uri" !in exchange, "the no-redirect exchange names no redirect uri")

            assertIs<CompleteAuthResult.Failure>(factory.completeInteractiveAuth(dir, begun.continuationHandle, "again", profile), "the handle is spent")
        }

    @Test
    fun `a begin without an app key in the profile or the environment is refused and keeps no flow`() =
        kotlinx.coroutines.runBlocking<Unit> {
            if (System.getenv(DropboxConfig.CLIENT_ID_ENV) != null) return@runBlocking
            val factory =
                object : DropboxProviderFactory() {
                    override fun newHttpClientForBegin() = io.ktor.client.HttpClient(FakeDropbox().engine)
                }

            val e = assertFailsWith<ConfigurationException> { factory.beginInteractiveAuth(dir, mapOf("client_id" to " ")) }

            assertTrue(e.message.contains("client_id"))
            assertFalse(Files.exists(dir.resolve(DropboxProviderFactory.PENDING_FLOW_FILE)), "no handle without an app key")
        }

    @Test
    fun `a wrong code stores nothing and keeps the flow for another try`() =
        kotlinx.coroutines.runBlocking<Unit> {
            val fake = FakeDropbox()
            fake.json("oauth2/token", """{"error_summary":"invalid_grant/"}""", status = 400)
            val factory =
                object : DropboxProviderFactory() {
                    override fun newHttpClientForBegin() = io.ktor.client.HttpClient(fake.engine)
                }

            val begun = factory.beginInteractiveAuth(dir, profile)
            val outcome = factory.completeInteractiveAuth(dir, begun.continuationHandle, "wrong", profile)

            assertIs<CompleteAuthResult.Failure>(outcome)
            assertFalse(Files.exists(dir.resolve(DropboxAuth.TOKEN_FILE)), "a wrong code stores nothing")
            assertIs<CompleteAuthResult.Failure>(factory.completeInteractiveAuth(dir, begun.continuationHandle, "still-wrong", profile))
        }

    @Test
    fun `an expired flow refuses with expired`() =
        kotlinx.coroutines.runBlocking<Unit> {
            val fake = FakeDropbox()
            // No protector: this test edits the pending-flow file as plaintext to age it past its window.
            val factory =
                object : DropboxProviderFactory(null) {
                    override fun newHttpClientForBegin() = io.ktor.client.HttpClient(fake.engine)
                }
            val begun = factory.beginInteractiveAuth(dir, profile)
            // Age the pending flow past its window.
            val pending = dir.resolve(DropboxProviderFactory.PENDING_FLOW_FILE)
            Files.writeString(pending, Files.readString(pending).replace(Regex("\"expiresAt\":\"[^\"]+\""), "\"expiresAt\":\"2020-01-01T00:00:00Z\""))

            val outcome = factory.completeInteractiveAuth(dir, begun.continuationHandle, "code", profile)
            assertIs<CompleteAuthResult.Failure>(outcome)
            assertEquals(CompleteAuthResult.Reason.EXPIRED, outcome.reason)
        }

    // The factory creates an HttpClient per sign-in process; it must carry the API client's timeouts and be
    // closed once the flow (or the exchange) is done, so the daemon leaks no selector threads per sign-in.
    @Test
    fun `the client the factory hands an auth flow carries the api client's timeouts`() {
        val client = DropboxProviderFactory().newHttpClientForBegin()
        try {
            assertNotNull(client.pluginOrNull(HttpTimeout), "the auth client carries the HttpTimeout plugin the API client builds in")
        } finally {
            client.close()
        }
    }

    @Test
    fun `auth begin closes the client it creates`() =
        kotlinx.coroutines.runBlocking<Unit> {
            val client = io.ktor.client.HttpClient(FakeDropbox().engine)
            val factory =
                object : DropboxProviderFactory() {
                    override fun newHttpClientForBegin() = client
                }
            val profileDir = TestScratch.directory("dropbox-auth-close-begin")

            factory.beginInteractiveAuth(profileDir, profile)

            assertTrue(client.coroutineContext[Job]!!.isCompleted, "the client is closed once the url is handed out")
        }

    @Test
    fun `auth complete closes the client it creates, exchange refused or not`() =
        kotlinx.coroutines.runBlocking<Unit> {
            val fake = FakeDropbox()
            fake.json("oauth2/token", """{"error_summary":"invalid_grant/"}""", status = 400)
            // Begin and complete each create their own client, so both are recorded and both must be closed.
            val clients = mutableListOf<io.ktor.client.HttpClient>()
            val factory =
                object : DropboxProviderFactory() {
                    override fun newHttpClientForBegin(): io.ktor.client.HttpClient = io.ktor.client.HttpClient(fake.engine).also { clients += it }
                }
            val profileDir = TestScratch.directory("dropbox-auth-close-complete")
            val begun = factory.beginInteractiveAuth(profileDir, profile)

            val outcome = factory.completeInteractiveAuth(profileDir, begun.continuationHandle, "wrong", profile)

            assertIs<CompleteAuthResult.Failure>(outcome)
            assertTrue(
                clients.all { it.coroutineContext[Job]!!.isCompleted },
                "every client the flow created is closed, also when the exchange is refused",
            )
        }

    /**
     * The forced refresh coalesces the concurrent 401s it answers: the "seen" token was snapshotted when
     * the forced refresh was asked for, so a caller whose request went out with the old token and whose
     * replay arrives after another caller's refresh committed read the fresh token as "seen" and rotated
     * it again. The forced refresh names the token its rejected request carried instead
     * ([DropboxAuth.accessToken]), and a stored token that already differs from it is taken as is.
     */
    @Test
    fun `a forced refresh naming the rejected token does not refresh a token already rotated for it`() =
        kotlinx.coroutines.runBlocking<Unit> {
            val fake = FakeDropbox()
            fake.json(
                "oauth2/token",
                """{"access_token":"${"b".repeat(40)}","expires_in":14400,"refresh_token":"r1","account_id":"dbid:a"}""",
            )
            Files.writeString(
                dir.resolve(DropboxAuth.TOKEN_FILE),
                org.krost.unidrive.UnidriveJson.encodeToString(DropboxToken.serializer(), DropboxToken("a".repeat(40), System.currentTimeMillis() + 3_600_000, "r1")),
            )
            val auth = DropboxAuth(DropboxConfig(appKey = "key", tokenPath = dir), io.ktor.client.HttpClient(fake.engine))
            auth.load()

            // The first rotation replaces the rejected token before the second caller's replay arrives.
            auth.accessToken(forceRefresh = true)

            val again = auth.accessToken(forceRefresh = true, rejectedAccessToken = "a".repeat(40))

            assertEquals("b".repeat(40), again)
            assertEquals(1, fake.callsTo("oauth2/token").size, "the stored token already answers the rejected one; no second refresh")
        }

    @Test
    fun `the factory reads oauth_redirect_host from the profile properties`() {
        fun redirectFor(props: Map<String, String?>): String {
            val provider = DropboxProviderFactory().create(props + ("client_id" to "key"), dir) as DropboxProvider
            try {
                return provider.config.redirectUri
            } finally {
                provider.close()
            }
        }
        assertEquals("http://127.0.0.1:8080/callback", redirectFor(emptyMap()))
        assertEquals("http://localhost:8080/callback", redirectFor(mapOf("oauth_redirect_host" to "localhost")))
    }
}
