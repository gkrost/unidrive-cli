package org.krost.unidrive.auth

import org.krost.unidrive.testing.TestScratch
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** gkrost/unidrive-cli#1182: an unreadable sidecar never loses the pending removals it holds. */
class SupersededReferencesTest {
    private lateinit var dir: Path

    @BeforeTest
    fun setUp() {
        dir = TestScratch.directory("unidrive-superseded-refs")
    }

    @AfterTest
    fun tearDown() {
        dir.toFile().deleteRecursively()
    }

    private fun sidecar() = dir.resolve("credentials.json.superseded")

    @Test
    fun `an unreadable sidecar keeps its pending entries when the new discard succeeds`() {
        Files.writeString(sidecar(), "old-one\nold-two\n")
        var readable = false
        val refs = SupersededReferences(dir, "credentials.json") { p -> if (readable) Files.readAllLines(p) else throw java.io.IOException("fault") }

        refs.settle("fresh", "live") { true }

        assertEquals("old-one\nold-two\n", Files.readString(sidecar()))
        readable = true
        assertEquals(listOf("old-one", "old-two"), refs.pending())
    }

    @Test
    fun `an unreadable sidecar is not overwritten with only the new reference when the new discard fails`() {
        Files.writeString(sidecar(), "old-one\nold-two\n")
        val refs = SupersededReferences(dir, "credentials.json") { throw java.io.IOException("fault") }

        refs.settle("fresh", "live") { false }

        assertEquals("old-one\nold-two\n", Files.readString(sidecar()))
    }

    @Test
    fun `entries pending before an unreadable read are retried once the sidecar reads again`() {
        Files.writeString(sidecar(), "old-one\n")
        var readable = false
        val refs = SupersededReferences(dir, "credentials.json") { p -> if (readable) Files.readAllLines(p) else throw java.io.IOException("fault") }
        refs.settle(null, "live") { true }
        assertTrue(Files.exists(sidecar()))

        readable = true
        val discarded = mutableListOf<String>()
        refs.settle(null, "live") { discarded += it; true }

        assertEquals(listOf("old-one"), discarded)
        assertTrue(!Files.exists(sidecar()))
    }
}
