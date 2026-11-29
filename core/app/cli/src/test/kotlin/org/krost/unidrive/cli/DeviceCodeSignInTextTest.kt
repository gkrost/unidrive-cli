package org.krost.unidrive.cli

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.headersOf
import kotlinx.serialization.SerializationException
import org.krost.unidrive.onedrive.OneDriveConfig
import org.krost.unidrive.onedrive.OneDriveProvider
import org.krost.unidrive.testing.TestScratch
import org.slf4j.LoggerFactory
import picocli.CommandLine
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * gkrost/unidrive-cli#267: what `unidrive auth --device-code` prints is byte for byte what it printed before the sign-in's
 * console moved out of the provider. The expected text is a literal on purpose. It moved here from the OneDrive provider's
 * tests with [TerminalSignInConsole] (the review of #1070, finding 6).
 */
class DeviceCodeSignInTextTest {
    private lateinit var profileDir: Path
    private val logger = LoggerFactory.getLogger("org.krost.unidrive.Auth") as Logger
    private val originalLevel = logger.level
    private val originalAdditivity = logger.isAdditive
    private val logs = ListAppender<ILoggingEvent>()

    @BeforeTest
    fun setUp() {
        profileDir = TestScratch.directory("cli-device-code-text-")
        Files.writeString(profileDir.resolve("config.toml"), "[providers.onedrive]\ntype = \"onedrive\"\n")
        logs.start()
        logger.level = Level.DEBUG
        logger.isAdditive = false
        logger.addAppender(logs)
    }

    @AfterTest
    fun tearDown() {
        logger.detachAppender(logs)
        logger.level = originalLevel
        logger.isAdditive = originalAdditivity
        logs.stop()
        profileDir.toFile().deleteRecursively()
    }

    private val jsonHeaders = headersOf("Content-Type" to listOf("application/json"))

    private fun authEngine(tokenResponse: String) =
        MockEngine { request ->
            val body =
                when (request.url.encodedPath.substringAfterLast('/')) {
                    "devicecode" ->
                        """{"device_code":"DC-1","user_code":"USR-1","verification_uri":"https://microsoft.com/devicelogin",""" +
                            """"expires_in":900,"interval":1,"message":"To sign in, enter the code USR-1."}"""
                    "token" -> tokenResponse
                    "drive" -> """{"owner":{"user":{"id":"id-ada"}}}"""
                    else -> error("Unexpected request: ${request.url}")
                }
            respond(body, headers = jsonHeaders)
        }

    private fun runDeviceCode(engine: MockEngine, onFailure: (Exception) -> Unit = { throw it }): Int {
        val config = OneDriveConfig(tokenPath = profileDir.resolve("onedrive"))
        val provider = OneDriveProvider(config, engine = engine)
        val main = object : Main() {
            override fun createProvider() = provider
        }
        val cli = CommandLine(main)
        cli.executionExceptionHandler = CommandLine.IExecutionExceptionHandler { error, _, _ ->
            onFailure(error)
            1
        }
        try {
            return cli.execute("-c", profileDir.toString(), "auth", "--device-code")
        } finally {
            provider.close()
            engine.close()
        }
    }

    @Test
    fun the_device_code_sign_in_prints_the_same_text_and_logs_one_success() {
        val tokenResponse =
            """{"access_token":"${"n".repeat(200)}","token_type":"Bearer","expires_in":3600,"refresh_token":"rt-new",""" +
                """"scope":"Files.ReadWrite.All offline_access"}"""
        val originalOut = System.out
        val out = ByteArrayOutputStream()
        System.setOut(PrintStream(out, true, Charsets.UTF_8))
        try {
            assertEquals(0, runDeviceCode(authEngine(tokenResponse)))
        } finally {
            System.setOut(originalOut)
        }
        val nl = System.lineSeparator()
        assertEquals(
            "To sign in, enter the code USR-1.$nl$nl" +
                "Waiting for authentication...$nl" +
                "Authentication successful!$nl" +
                "Authenticated to Microsoft OneDrive$nl",
            out.toString(Charsets.UTF_8),
        )
        assertEquals(
            listOf("DEBUG Auth: onedrive authenticated"),
            logs.list.map { "${it.level} ${it.formattedMessage}" },
        )
    }

    @Test
    fun the_device_code_sign_in_logs_no_outcome_when_the_token_exchange_throws() {
        // A token response without required fields fails during the exchange and reaches Picocli's exception handler.
        val exit = runDeviceCode(authEngine("{}")) { assertIs<SerializationException>(it) }

        assertEquals(1, exit)
        assertEquals(emptyList(), logs.list)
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
