package org.krost.unidrive.cli

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.runBlocking
import org.krost.unidrive.AuthenticationException
import org.krost.unidrive.CloudProvider
import org.krost.unidrive.NotSignedInException
import org.krost.unidrive.SignInConsole
import org.krost.unidrive.internxt.InternxtConfig
import org.krost.unidrive.internxt.InternxtProvider
import org.krost.unidrive.sync.FakeCloudProvider
import org.krost.unidrive.testing.RecordingSignInConsole
import org.krost.unidrive.testing.TestScratch
import org.slf4j.LoggerFactory
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

/**
 * gkrost/unidrive-cli#267: a CLI command signs in through the terminal when the provider's non-interactive authenticate()
 * finds no usable sign-in, as authenticate() itself did before; any other refusal is not answered with a sign-in.
 */
class SignInTest {
    private val logs = ListAppender<ILoggingEvent>()
    private val loggers = listOf("org.krost.unidrive.Auth", "org.krost.unidrive.cli.SignIn").map { LoggerFactory.getLogger(it) as Logger }
    private var levels: List<Level?> = emptyList()

    @BeforeTest
    fun setUp() {
        levels = loggers.map { it.level }
        logs.start()
        loggers.forEach {
            it.level = Level.DEBUG
            it.addAppender(logs)
        }
    }

    @AfterTest
    fun tearDown() {
        loggers.zip(levels).forEach { (logger, level) ->
            logger.detachAppender(logs)
            logger.level = level
        }
    }

    private fun logLines() = logs.list.map { "${it.level} ${it.formattedMessage}" }

    private class Provider(
        private val refusal: Exception?,
    ) : CloudProvider by FakeCloudProvider() {
        val signIns = mutableListOf<SignInConsole>()

        override suspend fun authenticate() {
            refusal?.let { throw it }
        }

        override suspend fun signIn(console: SignInConsole) {
            signIns += console
            console.show("signed in")
        }
    }

    @Test
    fun a_command_without_a_stored_sign_in_signs_in_through_the_console() {
        val provider = Provider(NotSignedInException("nothing stored"))
        val console = RecordingSignInConsole()

        runBlocking { provider.authenticateOrSignIn(console) }

        assertEquals(1, provider.signIns.size)
        assertSame(console, provider.signIns.single())
        assertEquals(listOf("show:signed in"), console.events)
    }

    @Test
    fun an_expired_internxt_session_logs_the_credential_state_and_prompts() {
        val dir = TestScratch.directory("cli-internxt-expired")
        try {
            Files.writeString(
                dir.resolve("credentials.json"),
                """{"jwt":"e30.eyJleHAiOjF9.sig","mnemonic":"m","rootFolderId":"r","email":"e"}""",
            )
            val provider = InternxtProvider(InternxtConfig(credentialProtector = null, tokenPath = dir))
            val console = RecordingSignInConsole()

            // Stop at the email prompt before any network calls.
            val error = assertFailsWith<AuthenticationException> { runBlocking { provider.authenticateOrSignIn(console) } }

            assertEquals("No input provided", error.message)
            assertEquals(listOf("line:Internxt email: "), console.events)
            assertEquals(
                listOf(
                    "DEBUG Auth: internxt has no usable stored sign-in " +
                        "(auth_required: Internxt credentials are expired for profile '${dir.fileName}'. " +
                        "Sign in again: unidrive -p ${dir.fileName} auth); signing in",
                ),
                logLines(),
            )
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun a_stored_sign_in_never_reaches_the_console() {
        val provider = Provider(refusal = null)

        runBlocking { provider.authenticateOrSignIn(RecordingSignInConsole()) }

        assertEquals(emptyList(), provider.signIns)
        assertEquals(listOf("DEBUG Auth: fake authenticated"), logLines())
    }

    @Test
    fun a_sign_in_logs_the_refusal_it_answers_and_the_post_auth_line() {
        // The review of #1070 (findings 5 and 9): the refusal was swallowed unlogged, and a sign-in wrote no post-auth line.
        val provider = Provider(NotSignedInException("nothing stored"))

        runBlocking { provider.authenticateOrSignIn(RecordingSignInConsole()) }

        assertEquals(
            listOf("DEBUG Auth: fake has no usable stored sign-in (nothing stored); signing in", "DEBUG Auth: fake authenticated"),
            logLines(),
        )
    }

    @Test
    fun a_refused_sign_in_is_not_answered_with_a_new_one() {
        val provider = Provider(AuthenticationException("revoked"))

        assertFailsWith<AuthenticationException> { runBlocking { provider.authenticateOrSignIn(RecordingSignInConsole()) } }

        assertEquals(emptyList(), provider.signIns)
    }
}
