package org.krost.unidrive.cli

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.runBlocking
import org.krost.unidrive.onedrive.OAuthService
import org.krost.unidrive.onedrive.OneDriveConfig
import org.krost.unidrive.onedrive.TokenManager
import org.krost.unidrive.testing.TestScratch
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * gkrost/unidrive-cli#267: what `unidrive auth --device-code` prints is byte for byte what it printed before the sign-in's
 * console moved out of the provider. The expected text is a literal on purpose. It moved here from the OneDrive provider's
 * tests with [TerminalSignInConsole] (the review of #1070, finding 6).
 */
class DeviceCodeSignInTextTest {
    private lateinit var profileDir: Path

    @BeforeTest
    fun setUp() {
        profileDir = TestScratch.directory("cli-device-code-text-")
    }

    @AfterTest
    fun tearDown() {
        profileDir.toFile().deleteRecursively()
    }

    private val jsonHeaders = headersOf("Content-Type" to listOf("application/json"))

    private val authEngine =
        MockEngine { request ->
            if (request.url.encodedPath.endsWith("/devicecode")) {
                respond(
                    ByteReadChannel(
                        """{"device_code":"DC-1","user_code":"USR-1","verification_uri":"https://microsoft.com/devicelogin",""" +
                            """"expires_in":900,"interval":1,"message":"To sign in, enter the code USR-1."}""",
                    ),
                    HttpStatusCode.OK,
                    jsonHeaders,
                )
            } else {
                respond(
                    ByteReadChannel(
                        """{"access_token":"${"n".repeat(200)}","token_type":"Bearer","expires_in":3600,"refresh_token":"rt-new",""" +
                            """"scope":"Files.ReadWrite.All offline_access"}""",
                    ),
                    HttpStatusCode.OK,
                    jsonHeaders,
                )
            }
        }

    @Test
    fun the_device_code_sign_in_prints_the_same_text() {
        val config = OneDriveConfig(tokenPath = profileDir)
        val manager = TokenManager(config, OAuthService(config, HttpClient(authEngine)), identityOf = { "id-ada" })
        val originalOut = System.out
        val out = ByteArrayOutputStream()
        System.setOut(PrintStream(out, true, Charsets.UTF_8))
        try {
            runBlocking { manager.authenticateWithDeviceCode(TerminalSignInConsole) }
        } finally {
            System.setOut(originalOut)
        }
        val nl = System.lineSeparator()
        assertEquals(
            "To sign in, enter the code USR-1.$nl$nl" +
                "Waiting for authentication...$nl" +
                "Authentication successful!$nl",
            out.toString(Charsets.UTF_8),
        )
    }

    @Test
    fun a_warning_goes_to_stderr_and_not_to_stdout() {
        val originalOut = System.out
        val originalErr = System.err
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        System.setOut(PrintStream(out, true, Charsets.UTF_8))
        System.setErr(PrintStream(err, true, Charsets.UTF_8))
        try {
            TerminalSignInConsole.warn("Invalid 2FA code, try again")
        } finally {
            System.setOut(originalOut)
            System.setErr(originalErr)
        }
        assertEquals("", out.toString(Charsets.UTF_8))
        assertEquals("Invalid 2FA code, try again${System.lineSeparator()}", err.toString(Charsets.UTF_8))
    }
}
