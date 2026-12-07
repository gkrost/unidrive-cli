package org.krost.unidrive.onedrive

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import org.krost.unidrive.onedrive.model.Token
import org.krost.unidrive.testing.TestScratch
import org.slf4j.LoggerFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A failed webhook subscription says why when the grant lacks Files.Read.All, and only then; polling stays the fallback. */
class OneDriveWebhookScopeWarnTest {
    private val work = "https://login.microsoftonline.com/organizations/oauth2/v2.0"
    private val personal = "https://login.microsoftonline.com/consumers/oauth2/v2.0"
    private val json = headersOf("Content-Type" to listOf("application/json"))

    private fun create(
        authEndpoint: String,
        grantedScope: String?,
        succeed: Boolean,
        profile: String? = "work",
    ): Pair<Any?, List<String>> {
        val engine =
            MockEngine {
                if (succeed) {
                    respond("""{"id":"sub-1","expirationDateTime":"2030-01-01T00:00:00Z"}""", HttpStatusCode.Created, json)
                } else {
                    respond("""{"error":{"code":"accessDenied","message":"no"}}""", HttpStatusCode.Forbidden, json)
                }
            }
        val config = OneDriveConfig(tokenPath = TestScratch.directory("od-hook-").resolve("token"), authEndpoint = authEndpoint, webhookEnabled = true)
        val api = GraphApiService(config = config, httpClient = HttpClient(engine), tokenProvider = { _, _ -> "t" })
        val provider = OneDriveProvider(config, graphApi = api)
        provider.tokenManager.token = Token("a", "Bearer", Long.MAX_VALUE, "r", grantedScope)
        val root = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
        val previous = root.level
        val appender = ListAppender<ILoggingEvent>().also { it.start() }
        root.level = Level.DEBUG
        root.addAppender(appender)
        val sub =
            try {
                runBlocking { provider.createSubscription("https://hook.example/n", "2030-01-01T00:00:00Z", profile) }
            } finally {
                root.detachAppender(appender)
                root.level = previous
                appender.stop()
                provider.close()
            }
        return sub to appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
    }

    private fun scopeWarns(w: List<String>) = w.filter { "Files.Read.All" in it }

    @Test
    fun `narrow work token and a failed subscription warns with the scope and the sign-in command and still returns null`() {
        val (sub, warns) = create(work, "Files.ReadWrite openid offline_access", succeed = false)
        assertNull(sub)
        val w = scopeWarns(warns).single()
        assertTrue("`unidrive -p work logout`, then `unidrive -p work auth`" in w, w)
        assertTrue("polling" in w, w)
    }

    @Test
    fun `narrow work token without a profile name falls back to the profile placeholder in both commands`() {
        val (_, warns) = create(work, "Files.ReadWrite", succeed = false, profile = null)
        val w = scopeWarns(warns).single()
        assertTrue("`unidrive -p <profile> logout`, then `unidrive -p <profile> auth`" in w, w)
    }

    @Test
    fun `work token with Files Read All and a failed subscription gets no scope warning`() {
        val (sub, warns) = create(work, "https://graph.microsoft.com/Files.ReadWrite https://graph.microsoft.com/Files.Read.All", succeed = false)
        assertNull(sub)
        assertEquals(emptyList(), scopeWarns(warns))
        assertTrue(warns.any { "Failed to create subscription" in it }, "the existing message stays: $warns")
    }

    @Test
    fun `a successful subscription on a narrow work token warns nothing about scope`() {
        val (sub, warns) = create(work, "Files.ReadWrite", succeed = true)
        assertNotNull(sub)
        assertEquals(emptyList(), scopeWarns(warns))
    }

    @Test
    fun `personal account never gets the scope warning`() {
        val (sub, warns) = create(personal, "Files.ReadWrite", succeed = false)
        assertNull(sub)
        assertEquals(emptyList(), scopeWarns(warns))
    }

    @Test
    fun `a token with no recorded scope gets no scope warning`() {
        val (_, warns) = create(work, null, succeed = false)
        assertEquals(emptyList(), scopeWarns(warns))
    }

    @Test
    fun `wider Files ReadWrite All grant covers the webhook`() {
        assertTrue(grantCoversWebhook("Files.ReadWrite.All openid"))
    }
}
