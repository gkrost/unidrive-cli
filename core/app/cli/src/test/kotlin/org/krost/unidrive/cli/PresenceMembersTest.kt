package org.krost.unidrive.cli

import org.krost.unidrive.ipc.PresenceStatus
import org.krost.unidrive.sync.IpcAuth
import org.krost.unidrive.sync.PresencePolicy
import org.krost.unidrive.sync.PresenceProofs
import org.krost.unidrive.testing.TestScratch
import java.nio.file.Files
import java.security.KeyPairGenerator
import kotlin.test.Test
import kotlin.test.assertEquals

/** The capability list and the `presence` member of a status reply agree in every enrolment state (gkrost/unidrive-cli#798). */
class PresenceMembersTest {
    private val base = listOf("scope.get", "scope.set")

    @Test
    fun `without an anchor the capability list carries no user-presence and the flag says so`() {
        val members = presenceMembers(base, presenceOf(anchorEnrolled = false))

        assertEquals(base, members.capabilities)
        assertEquals(PresenceStatus(policy = "destructive", enrolled = false), members.status)
    }

    @Test
    fun `with an anchor the capability list carries user-presence and the flag says so`() {
        val members = presenceMembers(base, presenceOf(anchorEnrolled = true))

        assertEquals(base + PresenceProofs.CAPABILITY, members.capabilities)
        assertEquals(PresenceStatus(policy = "destructive", enrolled = true), members.status)
    }

    /** A presence store of this profile folder, enrolled through its anchor file: what the daemon loads at its start. */
    private fun presenceOf(anchorEnrolled: Boolean): PresenceProofs {
        val dir = TestScratch.directory("presence-members")
        val anchorFile = dir.resolve(PresenceProofs.ANCHOR_FILE)
        if (anchorEnrolled) {
            val key = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair().public
            Files.writeString(anchorFile, IpcAuth.encode(key.encoded) + "\n", Charsets.US_ASCII)
        }
        return PresenceProofs(anchorFile = anchorFile, profileName = "p1", policy = PresencePolicy.DESTRUCTIVE, passphraseMatches = null, failureDelayMs = 0)
    }
}
