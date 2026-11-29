package org.krost.unidrive.onedrive

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeoutCapability
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import org.krost.unidrive.HttpDefaults
import org.krost.unidrive.testing.RecordingSignInConsole
import org.krost.unidrive.testing.TestScratch
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * UD-204 and the second review of gkrost/unidrive-cli#1092: a provider whose transport a test injects sends its OAuth calls
 * with the same connect, socket and request timeouts as the production client, the values of [HttpDefaults].
 */
class OneDriveOAuthTimeoutTest {
    private val dir = TestScratch.directory("od-oauth-timeout-")

    @AfterTest
    fun tearDown() {
        dir.toFile().deleteRecursively()
    }

    private val jsonHeaders = headersOf("Content-Type" to listOf("application/json"))

    @Test
    fun an_injected_engine_keeps_the_oauth_timeouts() {
        val timeouts = mutableMapOf<String, List<Long?>>()
        val engine =
            MockEngine { request ->
                val leaf = request.url.encodedPath.substringAfterLast('/')
                val timeout = request.getCapabilityOrNull(HttpTimeoutCapability)
                timeouts[leaf] = listOf(timeout?.connectTimeoutMillis, timeout?.socketTimeoutMillis, timeout?.requestTimeoutMillis)
                val body =
                    when (leaf) {
                        "devicecode" ->
                            """{"device_code":"DC-1","user_code":"USR-1","verification_uri":"https://microsoft.com/devicelogin",""" +
                                """"expires_in":900,"interval":1,"message":"To sign in, enter the code USR-1."}"""
                        "token" ->
                            """{"access_token":"${"n".repeat(200)}","token_type":"Bearer","expires_in":3600,""" +
                                """"refresh_token":"rt-new","scope":"Files.ReadWrite.All offline_access"}"""
                        "drive" -> """{"owner":{"user":{"id":"id-ada"}}}"""
                        else -> error("Unexpected request: ${request.url}")
                    }
                respond(body, headers = jsonHeaders)
            }
        val provider = OneDriveProvider(OneDriveConfig(tokenPath = dir), engine = engine)
        try {
            runBlocking { provider.authenticateWithDeviceCode(RecordingSignInConsole()) }
        } finally {
            provider.close()
            engine.close()
        }

        val expected = listOf(HttpDefaults.CONNECT_TIMEOUT_MS, HttpDefaults.SOCKET_TIMEOUT_MS, HttpDefaults.REQUEST_TIMEOUT_MS)
        assertEquals(expected, timeouts["devicecode"], "the device-code request")
        assertEquals(expected, timeouts["token"], "the token request")
    }
}
