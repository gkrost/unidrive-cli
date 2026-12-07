package org.krost.unidrive.internxt

import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import java.nio.file.Files
import java.nio.file.Path
import org.krost.unidrive.testing.TestScratch

/**
 * archive#311: unit coverage for the tombstone content fingerprint — the binding that stops an upload resume from
 * reusing the pinned CTR (key, IV) or the staged ciphertext over different plaintext when a writer preserves
 * mtime+size. Since #1046 item 13 it covers the whole file, so a rewrite confined to the middle trips it too.
 */
class UploadTombstoneContentFingerprintTest {
    private fun tempFile(name: String, size: Int, fill: (Int) -> Byte): Path {
        val dir = TestScratch.directory("ud-fp-")
        return TestScratch.file(dir, name, ".bin").also { p ->
            Files.write(p, ByteArray(size) { fill(it) })
        }
    }

    @Test
    fun `same content yields the same fingerprint`() {
        val a = tempFile("same-a-", 1024) { (it % 251).toByte() }
        val b = tempFile("same-b-", 1024) { (it % 251).toByte() }
        try {
            assertEquals(
                UploadTombstoneStore.contentFingerprint(a),
                UploadTombstoneStore.contentFingerprint(b),
            )
        } finally {
            a.parent.toFile().deleteRecursively()
            b.parent.toFile().deleteRecursively()
        }
    }

    @Test
    fun `any byte change in a window-sized file trips the fingerprint`() {
        val dir = TestScratch.directory("ud-fp-small-")
        val p = TestScratch.file(dir, "small-", ".bin").also { f ->
            Files.write(f, ByteArray(1024) { (it % 251).toByte() })
        }
        val original = UploadTombstoneStore.contentFingerprint(p)
        try {
            // First byte.
            Files.write(p, ByteArray(1024) { if (it == 0) 0x7F else (it % 251).toByte() })
            assertNotEquals(original, UploadTombstoneStore.contentFingerprint(p))
            // Last byte (file ≤ one window → hashed in full).
            Files.write(p, ByteArray(1024) { if (it == 1023) 0x7F else (it % 251).toByte() })
            assertNotEquals(original, UploadTombstoneStore.contentFingerprint(p))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `head and tail windows of a large file are covered`() {
        val dir = TestScratch.directory("ud-fp-large-")
        val size = 3 * 64 * 1024 // 192 KiB — comfortably two windows plus a middle
        val p = TestScratch.file(dir, "large-", ".bin").also { f ->
            Files.write(f, ByteArray(size) { (it % 241).toByte() })
        }
        val original = UploadTombstoneStore.contentFingerprint(p)
        try {
            // First byte.
            Files.write(p, ByteArray(size) { if (it == 0) 0x7F else (it % 241).toByte() })
            assertNotEquals(original, UploadTombstoneStore.contentFingerprint(p), "head window not covered")
            // Last byte.
            Files.write(p, ByteArray(size) { if (it == size - 1) 0x7F else (it % 241).toByte() })
            assertNotEquals(original, UploadTombstoneStore.contentFingerprint(p), "tail window not covered")
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `a same-size change in the middle of a large file trips the fingerprint (#1046 item 13)`() {
        val dir = TestScratch.directory("ud-fp-mid-")
        val size = 3 * 64 * 1024
        val p = TestScratch.file(dir, "mid-", ".bin").also { f ->
            Files.write(f, ByteArray(size) { (it % 239).toByte() })
        }
        val original = UploadTombstoneStore.contentFingerprint(p)
        try {
            val middle = size / 2
            Files.write(p, ByteArray(size) { if (it == middle) 0x7F else (it % 239).toByte() })
            assertNotEquals(original, UploadTombstoneStore.contentFingerprint(p), "a mid-file rewrite must not resume")
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `a legacy head-and-tail fingerprint of a large file does not match (#1046 item 13)`() {
        val dir = TestScratch.directory("ud-fp-legacy-")
        val size = 3 * 64 * 1024
        val bytes = ByteArray(size) { (it % 233).toByte() }
        val p = TestScratch.file(dir, "legacy-", ".bin").also { f -> Files.write(f, bytes) }
        try {
            assertNotEquals(
                legacyHeadTailFingerprint(bytes),
                UploadTombstoneStore.contentFingerprint(p),
                "a record pinned by the head-and-tail form must be treated as drift, not resumed",
            )
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `a read error while fingerprinting throws instead of returning a partial fingerprint (#1046 item 13)`() {
        val size = 1024L * 1024L
        val source = failingSource(size, failing = size / 2 until size / 2 + 1)
        assertFailsWith<java.io.IOException> { UploadTombstoneStore.contentFingerprint(source) }
    }

    @Test
    fun `a source that never resumes is not read for its fingerprint`() {
        val source =
            object : org.krost.unidrive.UploadSource {
                override val length = 1024L
                override val modifiedMillis = 0L
                override val createdMillis: Long? = null
                override val resumeKey: String? = null
                override val localPath: Path? = null

                override fun open(offset: Long): java.io.InputStream = error("a source without a resume key was read")

                override fun ensureUnchanged() {}
            }
        UploadTombstoneStore.contentFingerprint(source)
    }

    @Test
    fun `empty file fingerprint is stable`() {
        val a = tempFile("empty-a-", 0) { 0 }
        val b = tempFile("empty-b-", 0) { 0 }
        try {
            assertEquals(
                UploadTombstoneStore.contentFingerprint(a),
                UploadTombstoneStore.contentFingerprint(b),
            )
        } finally {
            a.parent.toFile().deleteRecursively()
            b.parent.toFile().deleteRecursively()
        }
    }

    @Test
    fun `schema-1 (pre-fingerprint) tombstones are rejected at parse time`() {
        val dir = TestScratch.directory("ud-fp-schema-")
        try {
            val store = UploadTombstoneStore(dir)
            val pathHash = UploadTombstoneStore.pathHash("/some/file.bin")
            // A schema-1 sidecar written by a pre-archive#311 build: no
            // contentFingerprintHex, discriminator still 1.
            val legacy = """{"schema":1,"localPath":"/some/file.bin","localMtimeMillis":1700000000000,""" +
                """"localSize":1024,"bucket":"b","folderUuid":"f","plainName":"file","ext":"bin",""" +
                """"indexBytesHex":"${"00".repeat(32)}","stage":"PUT_PENDING",""" +
                """"startedAtMillis":1700000000000,"tombstoneWrittenAtMillis":1700000000000}"""
            val jsonPath = dir.resolve("$pathHash.json")
            Files.writeString(jsonPath, legacy)
            assertNull(
                store.read(pathHash),
                "schema-1 tombstones carry no content binding — they must route to discard (cold restart), " +
                    "never to a resume",
            )
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    companion object {
        /** The archive#311 head-and-tail form: SHA-256 over the first and the last 64 KiB (the whole file at or under 64 KiB). */
        fun legacyHeadTailFingerprint(bytes: ByteArray): String {
            val window = 64 * 1024
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            digest.update(bytes, 0, minOf(bytes.size, window))
            if (bytes.size > window) digest.update(bytes, bytes.size - window, window)
            return java.util.HexFormat.of().formatHex(digest.digest())
        }

        /** A resumable source of [size] bytes that is no file; its stream throws an IOException on reading a byte in [failing]. */
        fun failingSource(
            size: Long,
            failing: LongRange,
            resumeKey: String = "test-source:failing",
        ): org.krost.unidrive.UploadSource =
            object : org.krost.unidrive.UploadSource {
                override val length = size
                override val modifiedMillis = 1_700_000_000_000L
                override val createdMillis: Long? = null
                override val resumeKey: String? = resumeKey
                override val localPath: Path? = null

                override fun open(offset: Long): java.io.InputStream =
                    object : java.io.InputStream() {
                        private var position = offset

                        override fun read(): Int {
                            if (position >= size) return -1
                            if (position in failing) throw java.io.IOException("injected read error at $position")
                            return (position++ % 251).toInt()
                        }
                    }

                override fun ensureUnchanged() {}
            }
    }
}
