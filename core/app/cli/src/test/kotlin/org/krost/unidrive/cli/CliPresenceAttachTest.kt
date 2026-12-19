package org.krost.unidrive.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.krost.unidrive.io.setPosixPermissionsIfSupported
import org.krost.unidrive.sync.IpcAuth
import org.krost.unidrive.sync.PresencePolicy
import org.krost.unidrive.sync.PresenceProofs
import java.nio.file.Files
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * gkrost/unidrive-cli#1013 item 1: the CLI's own guarded requests carry a presence proof. A [FakeIpcDaemon] serves
 * `presence.challenge` and gates the guarded verbs with the daemon's own [PresenceProofs]; [CliPresenceHooks.sign]
 * stands in for the unlock helper and signs with the key enrolled as the profile's anchor.
 */
class CliPresenceAttachTest {
    // The guarded requests that reached their handler, as the daemon read them.
    private val received = CopyOnWriteArrayList<String>()
    private val challenges = AtomicInteger()
    private val helperCalls = AtomicInteger()
    private val daemons = mutableListOf<FakeIpcDaemon>()

    @BeforeTest
    fun setUp() {
        CliPresenceHooks.sign = { _, _, message ->
            helperCalls.incrementAndGet()
            UnlockHelper.SignResult.Signed(sign(anchorPair, message))
        }
    }

    @AfterTest
    fun tearDown() {
        CliPresenceHooks.sign = { helper, keyring, message -> UnlockHelper.sign(helper, keyring, message) }
        daemons.forEach { it.close() }
    }

    /** A daemon that runs [daemonPolicy]; the CLI's config names [configPolicy] (null: no `require_presence` line). */
    private fun daemon(
        daemonPolicy: PresencePolicy,
        configPolicy: String? = daemonPolicy.wire,
        helper: Boolean = true,
    ): FakeIpcDaemon {
        val daemon = FakeIpcDaemon(PROFILE)
        daemons += daemon
        val tokenDir = daemon.endpoint.tokenDir
        val configDir = tokenDir.parent
        val helperFile = configDir.resolve("helper").also { Files.writeString(it, "x"); setPosixPermissionsIfSupported(it) }
        val lines =
            listOfNotNull(
                "[general]",
                configPolicy?.let { "require_presence = \"$it\"" },
                if (helper) "unlock_helper = \"${helperFile.toString().replace('\\', '/')}\"" else null,
            )
        Files.writeString(configDir.resolve("config.toml"), lines.joinToString("\n") + "\n")
        Files.writeString(tokenDir.resolve(PresenceProofs.ANCHOR_FILE), IpcAuth.encode(anchorPair.public.encoded) + "\n")
        val proofs =
            PresenceProofs(tokenDir.resolve(PresenceProofs.ANCHOR_FILE), PROFILE, daemonPolicy, passphraseMatches = null, grantProblem = { null })
        daemon.on(PresenceProofs.CHALLENGE) { _, request ->
            challenges.incrementAndGet()
            proofs.challenge(request)
        }
        daemon.on("sync.subscribe") { _, _ -> """{"ok":true}""" }
        daemon.on("hydration.list") { _, request ->
            received += request
            """{"ok":true,"entries":[]}"""
        }
        for (verb in CLI_ADMIN_VERBS) {
            daemon.on(verb) { connection, request ->
                received += request
                val refused = proofs.gate(verb, request)
                if (refused == null && verb == "refresh.run") {
                    daemon.server.scheduleAfterReply(connection) {
                        daemon.server.writeToConnection(connection, """{"event":"refresh.done","job_id":"j","ok":true}""")
                    }
                }
                refused ?: """{"ok":true,"job_id":"j"}"""
            }
        }
        return daemon.start()
    }

    private fun target(daemon: FakeIpcDaemon) = ProfileTarget(PROFILE, "onedrive", daemon.endpoint.tokenDir)

    private fun signInStep(verb: String): JsonObject = buildJsonObject { put("verb", verb) }

    private fun hasProof(request: String): Boolean = "presence" in Json.parseToJsonElement(request).jsonObject

    private fun refusal(block: () -> Unit): LifecycleError = assertFailsWith<LifecycleError> { block() }

    @Test
    fun `a guarded verb under destructive carries a valid proof and the daemon accepts it`() {
        val daemon = daemon(PresencePolicy.DESTRUCTIVE)

        val reply = assertNotNull(sendAuthLogout(daemon.endpoint, force = false))

        assertTrue(reply.isOkReply(), reply.toString())
        assertTrue(hasProof(received.single()), received.single())
        assertEquals(1, challenges.get())
        assertEquals(1, helperCalls.get())
    }

    @Test
    fun `under admin daemon_shutdown carries a proof and is accepted`() {
        val daemon = daemon(PresencePolicy.ADMIN)

        assertEquals(ShutdownReply.Accepted, requestDaemonShutdownReply(daemon.endpoint, timeoutMs = 5_000))
        assertTrue(hasProof(received.single()), received.single())
    }

    @Test
    fun `under admin refresh_run carries a proof and is accepted`() {
        val daemon = daemon(PresencePolicy.ADMIN)
        val err = mutableListOf<String>()

        // The request line exactly as RefreshCommand builds it.
        val request = CliPresence.attachIfGuarded(daemon.endpoint, refreshRunLine(reset = false))
        val exit =
            org.krost.unidrive.sync.IpcAuthClient.connect(daemon.endpoint, IpcAuth.Scope.FULL).use { channel ->
                runRefresh(channel, {}, { err += it }, request, PROFILE)
            }

        assertEquals(0, exit, err.toString())
        assertTrue(hasProof(received.single()), received.single())
    }

    @Test
    fun `under admin every sign-in and vault step the CLI sends carries a proof and is accepted`() {
        val daemon = daemon(PresencePolicy.ADMIN)
        val steps =
            listOf(
                AuthLoginRpcHandler.BEGIN,
                AuthLoginRpcHandler.COMPLETE,
                AuthLoginRpcHandler.LOGIN,
                AuthCheckRpcHandler.VERB,
                VaultRpcHandler.INTERNXT_PASSWORD_SET,
                VaultRpcHandler.INTERNXT_PASSWORD_CLEAR,
            )

        for (verb in steps) assertNotNull(askDaemonToSignIn(target(daemon), daemon.endpoint, signInStep(verb)), verb)

        assertEquals(steps.size, received.size)
        assertTrue(received.all(::hasProof), received.toString())
        assertEquals(steps.size, challenges.get())
    }

    @Test
    fun `a verb the policy does not guard carries no proof and calls no helper`() {
        val daemon = daemon(PresencePolicy.DESTRUCTIVE)

        // daemon.shutdown is guarded under admin only; hydration.list never.
        assertEquals(ShutdownReply.Accepted, requestDaemonShutdownReply(daemon.endpoint, timeoutMs = 5_000))
        val list = ipcRequest(daemon.endpoint, IpcAuth.Scope.READ, """{"verb":"hydration.list","prefix":"/"}""", 5_000)

        assertIs<IpcReply.Line>(list)
        assertEquals(2, received.size)
        assertTrue(received.none(::hasProof), received.toString())
        assertEquals(0, challenges.get())
        assertEquals(0, helperCalls.get())
    }

    @Test
    fun `policy off sends the request without a proof and never calls the helper`() {
        CliPresenceHooks.sign = { _, _, _ -> error("the helper must not be called under off") }
        for (configPolicy in listOf("off", null)) {
            val daemon = daemon(PresencePolicy.OFF, configPolicy)

            assertTrue(assertNotNull(sendAuthLogout(daemon.endpoint, force = false)).isOkReply())
            assertEquals(ShutdownReply.Accepted, requestDaemonShutdownReply(daemon.endpoint, timeoutMs = 5_000))
        }

        assertEquals(4, received.size)
        assertTrue(received.none(::hasProof), received.toString())
        assertEquals(0, challenges.get())
    }

    @Test
    fun `a declined prompt is presence_declined and the guarded request is not sent`() {
        val daemon = daemon(PresencePolicy.DESTRUCTIVE)
        CliPresenceHooks.sign = { _, _, _ -> UnlockHelper.SignResult.Refused("declined") }

        assertEquals("presence_declined", refusal { sendAuthLogout(daemon.endpoint, force = false) }.token)
        assertTrue(received.isEmpty(), received.toString())
    }

    @Test
    fun `a helper that fails is presence_unavailable and the guarded request is not sent`() {
        val daemon = daemon(PresencePolicy.ADMIN)
        CliPresenceHooks.sign = { _, _, _ -> UnlockHelper.SignResult.Refused("locked_out") }

        val refused = refusal { askDaemonToSignIn(target(daemon), daemon.endpoint, signInStep(AuthLoginRpcHandler.BEGIN)) }

        assertEquals("presence_unavailable", refused.token)
        assertTrue("locked_out" in refused.message!!, refused.message)
        assertTrue(received.isEmpty(), received.toString())
    }

    @Test
    fun `no helper configured is presence_unavailable and the guarded request is not sent`() {
        val daemon = daemon(PresencePolicy.DESTRUCTIVE, helper = false)

        val refused = refusal { sendAuthLogout(daemon.endpoint, force = false) }

        assertEquals("presence_unavailable", refused.token)
        assertTrue("unlock_helper" in refused.message!!, refused.message)
        assertTrue(received.isEmpty(), received.toString())
        assertEquals(0, helperCalls.get())
    }

    @Test
    fun `a profile without an anchor is presence_not_enrolled and the guarded request is not sent`() {
        val daemon = daemon(PresencePolicy.DESTRUCTIVE)
        Files.delete(daemon.endpoint.tokenDir.resolve(PresenceProofs.ANCHOR_FILE))

        val refused = refusal { sendAuthLogout(daemon.endpoint, force = false) }

        assertEquals("presence_not_enrolled", refused.token)
        assertTrue(received.isEmpty(), received.toString())
        assertEquals(0, challenges.get(), "the challenge is not asked when no anchor is enrolled")
    }

    @Test
    fun `a signature that does not verify against the anchor is presence_invalid and nothing is sent`() {
        val daemon = daemon(PresencePolicy.ADMIN)
        val other = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        CliPresenceHooks.sign = { _, _, message -> UnlockHelper.SignResult.Signed(sign(other, message)) }

        assertEquals("presence_invalid", refusal { CliPresence.attachIfGuarded(daemon.endpoint, refreshRunLine(reset = true)) }.token)
        assertTrue(received.isEmpty(), received.toString())
    }

    @Test
    fun `daemon stop without a proof is a presence refusal, never a reason to terminate`() {
        val daemon = daemon(PresencePolicy.ADMIN)
        CliPresenceHooks.sign = { _, _, _ -> UnlockHelper.SignResult.Refused("declined") }

        val reply = requestDaemonShutdownReply(daemon.endpoint, timeoutMs = 5_000)

        val noProof = assertIs<ShutdownReply.NoProof>(reply)
        assertEquals("presence_declined", noProof.error.token)
        assertTrue(reply.isPresenceRefusal())
        assertTrue(received.isEmpty(), received.toString())
    }

    @Test
    fun `a config that does not parse is config_invalid and the guarded request is not sent`() {
        val daemon = daemon(PresencePolicy.DESTRUCTIVE)
        Files.writeString(daemon.endpoint.tokenDir.parent.resolve("config.toml"), "[general\nrequire_presence = \"destructive\"\n")

        assertEquals("config_invalid", refusal { sendAuthLogout(daemon.endpoint, force = false) }.token)
        assertTrue(received.isEmpty(), received.toString())
        assertEquals(0, helperCalls.get())
    }

    private companion object {
        const val PROFILE = "work"

        /** The ADMIN-class verbs the CLI sends to a daemon. */
        val CLI_ADMIN_VERBS =
            listOf(
                "auth.logout", "daemon.shutdown", "refresh.run",
                AuthLoginRpcHandler.BEGIN, AuthLoginRpcHandler.COMPLETE, AuthLoginRpcHandler.LOGIN, AuthCheckRpcHandler.VERB,
                VaultRpcHandler.INTERNXT_PASSWORD_SET, VaultRpcHandler.INTERNXT_PASSWORD_CLEAR,
            )

        val anchorPair: KeyPair by lazy { KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair() }

        fun sign(
            pair: KeyPair,
            message: ByteArray,
        ): ByteArray =
            Signature.getInstance("SHA256withRSA").run {
                initSign(pair.private)
                update(message)
                sign()
            }
    }
}
