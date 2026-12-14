package org.krost.unidrive.cli

import org.krost.unidrive.sync.StateDatabase
import org.krost.unidrive.sync.model.SyncEntry
import org.krost.unidrive.testing.TestScratch
import picocli.CommandLine
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * gkrost/universal-drive-core#1450 root causes 2-4 on a mirror profile: the row of `/d/f.bin` says hydrated, and its
 * local copy in the sync root is gone (deleted since the last sync). `free` must say so instead of failing on the
 * absent file with a bare path, and write nothing; `get` must download the file instead of answering
 * "Already hydrated" with no file anywhere.
 */
class MirrorFreeGetLocalCopyTest {
    private class Run(val exit: Int, val out: String, val err: String)

    private class Profile(val configDir: Path, val profileDir: Path, val syncRoot: Path, val remote: Path) {
        val local: Path get() = syncRoot.resolve(FILE)

        fun run(vararg args: String): Run {
            val out = ByteArrayOutputStream()
            val err = ByteArrayOutputStream()
            val originalOut = System.out
            val originalErr = System.err
            try {
                System.setOut(PrintStream(out, true, Charsets.UTF_8))
                System.setErr(PrintStream(err, true, Charsets.UTF_8))
                // The real CLI's handler, so an escaping exception prints what a user sees.
                val cmd = CommandLine(Main()).also { it.executionExceptionHandler = cliExecutionExceptionHandler }
                val exit = cmd.execute("-c", configDir.toString(), "-p", NAME, *args)
                return Run(exit, out.toString(Charsets.UTF_8), err.toString(Charsets.UTF_8))
            } finally {
                System.setOut(originalOut)
                System.setErr(originalErr)
            }
        }

        fun <T> withDb(block: (StateDatabase) -> T): T {
            val db = StateDatabase(profileDir.resolve("state.db"))
            db.initialize()
            return try {
                block(db)
            } finally {
                db.close()
            }
        }
    }

    /** A mirror localfs profile whose remote holds [FILE], with a hydrated row for it and no local copy. */
    private fun withDeletedLocalCopy(body: (Profile) -> Unit) {
        val configDir = TestScratch.directory("mirror-free-get")
        try {
            val profileDir = Files.createDirectories(configDir.resolve(NAME))
            val remote = Files.createDirectories(configDir.resolve("remote"))
            val syncRoot = Files.createDirectories(configDir.resolve("local"))
            Files.writeString(
                configDir.resolve("config.toml"),
                """
                [providers.$NAME]
                type = "localfs"
                mode = "mirror"
                sync_root = '${syncRoot.toString().replace('\\', '/')}'
                root_path = '${remote.toString().replace('\\', '/')}'
                """.trimIndent() + "\n",
            )
            val p = Profile(configDir, profileDir, syncRoot, remote)
            Files.createDirectories(remote.resolve(FILE).parent)
            Files.write(remote.resolve(FILE), BYTES)
            p.withDb {
                it.upsertEntry(folderRow())
                it.upsertEntry(hydratedRow())
            }
            body(p)
        } finally {
            configDir.toFile().deleteRecursively()
        }
    }

    private fun folderRow() =
        hydratedRow().copy(path = "/d", remoteId = "/d", remoteSize = 0, localSize = null, localMtime = null, isFolder = true)

    // What the last sync recorded: the file downloaded in full. The local copy was deleted afterwards.
    private fun hydratedRow() =
        SyncEntry(
            path = "/$FILE",
            remoteId = "/$FILE",
            remoteHash = null,
            remoteSize = BYTES.size.toLong(),
            remoteModified = Instant.parse("2026-04-18T12:00:00Z"),
            localMtime = Instant.parse("2026-04-18T12:00:00Z").toEpochMilli(),
            localSize = BYTES.size.toLong(),
            isFolder = false,
            isPinned = false,
            isHydrated = true,
            lastSynced = Instant.parse("2026-04-18T12:00:00Z"),
        )

    @Test
    fun `free with the local copy gone says there is no local copy instead of failing with a bare path`() =
        withDeletedLocalCopy { p ->
            val run = p.run("free", "/$FILE")
            assertEquals(1, run.exit, run.err)
            assertTrue("No local copy: /$FILE" in run.err, run.err)
            assertFalse("Error: ${p.local}" in run.err, run.err)
        }

    @Test
    fun `free with the local copy gone writes neither a placeholder nor the row`() =
        withDeletedLocalCopy { p ->
            val before = p.withDb { it.getEntry("/$FILE") }
            p.run("free", "/$FILE")
            assertFalse(Files.exists(p.local), "free must not create a placeholder where the user deleted the file")
            // The row stays hydrated, so the next sync still sees the local deletion.
            assertEquals(before, p.withDb { it.getEntry("/$FILE") })
        }

    @Test
    fun `get with the local copy gone downloads the file instead of answering Already hydrated`() =
        withDeletedLocalCopy { p ->
            val run = p.run("get", "/$FILE")
            assertEquals(0, run.exit, run.out + run.err)
            assertFalse("Already hydrated" in run.out, run.out)
            assertContentEquals(BYTES, Files.readAllBytes(p.local))
            assertEquals(Files.getLastModifiedTime(p.local).toMillis(), p.withDb { it.getEntry("/$FILE") }?.localMtime)
        }

    @Test
    fun `get on a folder downloads a hydrated child whose local copy is gone`() =
        withDeletedLocalCopy { p ->
            val run = p.run("get", "/d")
            assertEquals(0, run.exit, run.out + run.err)
            assertFalse("Already hydrated" in run.out, run.out)
            assertContentEquals(BYTES, Files.readAllBytes(p.local))
        }

    @Test
    fun `get on a full local copy still answers Already hydrated and downloads nothing`() =
        withDeletedLocalCopy { p ->
            Files.createDirectories(p.local.parent)
            Files.write(p.local, LOCAL_BYTES)
            val run = p.run("get", "/$FILE")
            assertEquals(0, run.exit, run.out + run.err)
            assertTrue("Already hydrated: /$FILE" in run.out, run.out)
            assertContentEquals(LOCAL_BYTES, Files.readAllBytes(p.local), "get must not overwrite a full local copy")
        }

    private companion object {
        const val NAME = "mirrored"
        const val FILE = "d/f.bin"
        val BYTES = ByteArray(1000) { (it % 251).toByte() }
        val LOCAL_BYTES = ByteArray(1000) { 7 }
    }
}
