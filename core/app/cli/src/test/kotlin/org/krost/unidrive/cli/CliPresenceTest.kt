package org.krost.unidrive.cli

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.krost.unidrive.io.setPosixPermissionsIfSupported
import org.krost.unidrive.sync.IpcAuth
import org.krost.unidrive.sync.IpcEndpoint
import org.krost.unidrive.sync.PresencePolicy
import org.krost.unidrive.sync.PresenceProofs
import org.krost.unidrive.testing.TestScratch
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The CLI's presence proof (option B of the design note) against a fake helper seam: the Windows helper's `sign` op
 * cannot run here, so [CliPresenceHooks.sign] stands in for the process and signs with a key the test enrolled as the anchor.
 */
class CliPresenceTest {
    private lateinit var dir: Path
    private val params = buildJsonObject { put("profile", "work"); put("keep_data", false) }
    private val signed = mutableListOf<ByteArray>()

    @BeforeTest
    fun setUp() {
        dir = TestScratch.directory("cli-presence")
        Files.createDirectories(dir.resolve("work"))
        CliPresenceHooks.sign = { _, _, message -> signed += message; UnlockHelper.SignResult.Signed(sign(anchorPair, message)) }
        writeConfig(policy = "destructive")
        enroll("work", anchorPair)
    }

    @AfterTest
    fun tearDown() {
        CliPresenceHooks.sign = { helper, keyring, message -> UnlockHelper.sign(helper, keyring, message) }
        dir.toFile().deleteRecursively()
    }

    private fun writeConfig(
        policy: String?,
        helper: Boolean = true,
    ) {
        val helperFile = dir.resolve("helper").also { Files.writeString(it, "x"); setPosixPermissionsIfSupported(it) }
        val lines =
            listOfNotNull(
                "[general]",
                policy?.let { "require_presence = \"$it\"" },
                if (helper) "unlock_helper = \"${helperFile.toString().replace('\\', '/')}\"" else null,
            )
        Files.writeString(dir.resolve("config.toml"), lines.joinToString("\n") + "\n")
    }

    private fun enroll(
        profile: String,
        pair: KeyPair,
    ) {
        Files.writeString(dir.resolve(profile).resolve(PresenceProofs.ANCHOR_FILE), IpcAuth.encode(pair.public.encoded) + "\n")
    }

    private fun refusal(block: () -> Unit): LifecycleError = assertFailsWith<LifecycleError> { block() }

    @Test
    fun a_valid_signature_is_returned_as_a_proof() {
        val proof = assertNotNull(CliPresence.proofFor(dir, { "work" }, "profile.remove", params))
        val message = PresenceProofs.message("work", "profile.remove", PresenceProofs.paramsHash(params), proof.nonce)
        assertTrue(PresenceProofs.verifySignature(anchorPair.public, message, IpcAuth.decode(proof.signature)!!))
    }

    @Test
    fun a_declined_helper_refuses_with_its_code() {
        CliPresenceHooks.sign = { _, _, _ -> UnlockHelper.SignResult.Refused("declined") }
        assertEquals("presence_declined", refusal { CliPresence.proofFor(dir, { "work" }, "profile.remove", params) }.token)
        CliPresenceHooks.sign = { _, _, _ -> UnlockHelper.SignResult.Refused("locked_out") }
        val locked = refusal { CliPresence.proofFor(dir, { "work" }, "profile.remove", params) }
        assertEquals("presence_unavailable", locked.token)
        assertTrue("locked_out" in locked.message!!)
    }

    @Test
    fun an_invalid_signature_is_refused() {
        val other = keyPair()
        CliPresenceHooks.sign = { _, _, message -> UnlockHelper.SignResult.Signed(sign(other, message)) }
        assertEquals("presence_invalid", refusal { CliPresence.proofFor(dir, { "work" }, "profile.remove", params) }.token)
    }

    @Test
    fun policy_off_never_calls_the_helper() {
        writeConfig(policy = "off")
        CliPresenceHooks.sign = { _, _, _ -> error("the helper must not be called under off") }
        assertNull(CliPresence.proofFor(dir, { "work" }, "profile.remove", params))
        writeConfig(policy = null)
        assertNull(CliPresence.proofFor(dir, { "work" }, "profile.remove", params))
    }

    @Test
    fun no_helper_configured_is_the_documented_refusal() {
        writeConfig(policy = "destructive", helper = false)
        val refused = refusal { CliPresence.proofFor(dir, { "work" }, "profile.remove", params) }
        assertEquals("presence_unavailable", refused.token)
        assertTrue("unlock_helper" in refused.message!!)
        assertTrue(signed.isEmpty())
    }

    @Test
    fun a_profile_without_an_anchor_is_refused_with_its_own_token() {
        Files.delete(dir.resolve("work").resolve(PresenceProofs.ANCHOR_FILE))
        val refused = refusal { CliPresence.proofFor(dir, { "work" }, "profile.remove", params) }
        assertEquals("presence_not_enrolled", refused.token)
        assertTrue("work" in refused.message!!, refused.message)
    }

    @Test
    fun an_anchor_file_without_an_rsa_key_is_presence_not_enrolled_as_the_daemon_reads_it() {
        Files.writeString(dir.resolve("work").resolve(PresenceProofs.ANCHOR_FILE), "not-a-key\n")
        val refused = refusal { CliPresence.proofFor(dir, { "work" }, "profile.remove", params) }
        assertEquals("presence_not_enrolled", refused.token)
        assertTrue(signed.isEmpty(), "the helper is not asked to sign without a usable anchor")
    }

    @Test
    fun a_policy_value_outside_the_three_is_refused_never_read_as_off() {
        writeConfig(policy = "sometimes")
        assertEquals("config_invalid", refusal { CliPresence.proofFor(dir, { "work" }, "profile.remove", params) }.token)
    }

    @Test
    fun a_config_that_does_not_parse_is_config_invalid() {
        Files.writeString(dir.resolve("config.toml"), "[general\nrequire_presence = \"destructive\"\n")
        assertEquals("config_invalid", refusal { CliPresence.proofFor(dir, { "work" }, "profile.remove", params) }.token)
        assertTrue(signed.isEmpty())
    }

    @Test
    fun a_helper_timeout_is_presence_unavailable() {
        CliPresenceHooks.sign = { _, _, _ -> UnlockHelper.SignResult.Refused("timeout") }
        val refused = refusal { CliPresence.proofFor(dir, { "work" }, "profile.remove", params) }
        assertEquals("presence_unavailable", refused.token)
        assertTrue("timeout" in refused.message!!)
    }

    @Test
    fun the_message_is_the_daemon_s_format_for_the_verb_and_params() {
        val proof = assertNotNull(CliPresence.proofFor(dir, { "work" }, "trash.empty", buildJsonObject { put("expected_count", 3) }))
        val hash = PresenceProofs.paramsHash(buildJsonObject { put("expected_count", 3) })
        assertEquals(
            String(PresenceProofs.message("work", "trash.empty", hash, proof.nonce)),
            String(signed.single()),
        )
        assertTrue(String(signed.single()).startsWith("unidrive-presence-v1|4:work|trash.empty|"))
    }

    @Test
    fun a_fixed_nonce_is_never_reused_between_proofs() {
        val first = assertNotNull(CliPresence.proofFor(dir, { "work" }, "profile.remove", params))
        val second = assertNotNull(CliPresence.proofFor(dir, { "work" }, "profile.remove", params))
        assertTrue(first.nonce != second.nonce)
    }

    @Test
    fun a_recorded_signature_does_not_count_for_a_new_nonce() {
        val first = assertNotNull(CliPresence.proofFor(dir, { "work" }, "profile.remove", params))
        val recorded = IpcAuth.decode(first.signature)!!
        CliPresenceHooks.sign = { _, _, _ -> UnlockHelper.SignResult.Signed(recorded) }
        assertEquals("presence_invalid", refusal { CliPresence.proofFor(dir, { "work" }, "profile.remove", params) }.token)
    }

    @Test
    fun a_proof_for_another_profile_does_not_count() {
        // One key per install: the same key is the anchor of both profiles, so only the signed profile name separates them.
        Files.createDirectories(dir.resolve("home"))
        enroll("home", anchorPair)
        val forWork = signed.also { CliPresence.proofFor(dir, { "work" }, "profile.remove", params) }.single()
        CliPresenceHooks.sign = { _, _, _ -> UnlockHelper.SignResult.Signed(sign(anchorPair, forWork)) }
        assertEquals("presence_invalid", refusal { CliPresence.proofFor(dir, { "home" }, "profile.remove", params) }.token)
    }

    @Test
    fun the_same_proof_is_refused_a_second_time_by_the_daemon() {
        val tokenDir = dir.resolve("work")
        val proofs =
            PresenceProofs(
                tokenDir.resolve(PresenceProofs.ANCHOR_FILE), "work", PresencePolicy.DESTRUCTIVE, passphraseMatches = null,
                grantProblem = { null },
            )
        val request = buildJsonObject { put("verb", "auth.logout"); put("profile", "work") }
        val ask: (String) -> JsonObject? = { proofs.challenge(it).let { reply -> kotlinx.serialization.json.Json.parseToJsonElement(reply).jsonObject } }
        val endpoint = IpcEndpoint(tokenDir.resolve("s.sock"), tokenDir, "work")
        val withProof = CliPresence.attachPresence(dir, endpoint, request, ask)
        assertNull(proofs.gate("auth.logout", withProof.toString()), "the first use is served")
        val replay = proofs.gate("auth.logout", withProof.toString())
        assertNotNull(replay)
        assertTrue("presence_invalid" in replay)
    }

    private companion object {
        val anchorPair: KeyPair by lazy { keyPair() }

        fun keyPair(): KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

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
