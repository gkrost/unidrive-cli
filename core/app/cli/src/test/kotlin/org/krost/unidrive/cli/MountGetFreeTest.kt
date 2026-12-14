package org.krost.unidrive.cli

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail
import org.krost.unidrive.sync.IpcAuth
import org.krost.unidrive.sync.ProcessLock
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/**
 * gkrost/universal-drive-core#1450 B1: `get` and `free` on a mount profile go through the profile's daemon
 * (`hydration.hydrate` / `hydration.dehydrate` with the owner token); with no daemon running they start it first, as
 * `mount` and `refresh` do. The CLI runs as a subprocess (its refusals end in `System.exit`), pointed by
 * `UNIDRIVE_IPC_DIR` at a socket folder inside the scratch folder. Most tests answer from a stand-in daemon in this JVM
 * (a real [IpcServer] with the profile's tokens, holding the profile lock as a daemon); two run a real `daemon run`.
 */
class MountGetFreeTest {
    // ── the daemon route, against a stand-in ───────────────────────────────────────

    @Test
    fun `free on a mount profile asks the daemon to dehydrate under the full scope and exits 0`() =
        withMountFixture { f ->
            f.withStandIn(mapOf("hydration.stat" to statReplies(mapOf("/d/f.bin" to fileEntry("/d/f.bin"))), "hydration.dehydrate" to okReply)) { asked ->
                val run = f.run("free", "d/f.bin")
                assertEquals(0, run.exit, run.output)
                val dehydrate = asked.single { it.verb == "hydration.dehydrate" }
                assertEquals("full", dehydrate.scope, "a write verb needs the owner token")
                assertEquals("/d/f.bin", dehydrate.path)
                assertTrue("Freed /d/f.bin" in run.output, run.output)
            }
        }

    @Test
    fun `free on a mount profile reports busy while the file is open and exits 75`() =
        withMountFixture { f ->
            f.withStandIn(
                mapOf(
                    "hydration.stat" to statReplies(mapOf("/d/f.bin" to fileEntry("/d/f.bin"))),
                    "hydration.dehydrate" to { _ -> """{"ok":false,"error":"busy"}""" },
                ),
            ) { _ ->
                val run = f.run("free", "/d/f.bin")
                assertEquals(75, run.exit, run.output)
                assertTrue("free: '/d/f.bin' is open or transferring; nothing was freed. Close it and try again." in run.output, run.output)
            }
        }

    @Test
    fun `get on a mount profile asks the daemon to hydrate and writes nothing into the sync root`() =
        withMountFixture { f ->
            f.withStandIn(mapOf("hydration.stat" to statReplies(mapOf("/d/f.bin" to fileEntry("/d/f.bin"))), "hydration.hydrate" to okReply)) { asked ->
                val run = f.run("get", "/d/f.bin")
                assertEquals(0, run.exit, run.output)
                val hydrate = asked.single { it.verb == "hydration.hydrate" }
                assertEquals("full", hydrate.scope)
                assertEquals("/d/f.bin", hydrate.path)
                assertFalse("Already hydrated" in run.output, run.output)
                assertTrue(Files.list(f.syncRoot).use { it.findFirst().isEmpty }, "a mount profile's sync root stays unused")
            }
        }

    @Test
    fun `get on a mount folder hydrates each file below it once and skips folders and excluded files`() =
        withMountFixture { f ->
            val listings =
                mapOf(
                    "/d" to listOf(fileEntry("/d/a.bin"), folderEntry("/d/s"), fileEntry("/d/x.tmp", excluded = true)),
                    "/d/s" to listOf(fileEntry("/d/s/b.bin")),
                )
            f.withStandIn(
                mapOf(
                    "hydration.stat" to statReplies(mapOf("/d" to folderEntry("/d"))),
                    "hydration.list" to { prefix -> """{"ok":true,"entries":[${listings[prefix].orEmpty().joinToString(",")}]}""" },
                    "hydration.hydrate" to okReply,
                ),
            ) { asked ->
                val run = f.run("get", "/d")
                assertEquals(0, run.exit, run.output)
                assertEquals(listOf("/d/a.bin", "/d/s/b.bin"), asked.filter { it.verb == "hydration.hydrate" }.map { it.path }.sortedBy { it })
            }
        }

    // ── error paths ────────────────────────────────────────────────────────────────

    @Test
    fun `free and get of a path the daemon does not know say Not tracked and ask nothing else`() =
        withMountFixture { f ->
            f.withStandIn(mapOf("hydration.stat" to statReplies(emptyMap()), "hydration.hydrate" to okReply, "hydration.dehydrate" to okReply)) { asked ->
                for (verb in listOf("free", "get")) {
                    val run = f.run(verb, "/nope.bin")
                    assertEquals(1, run.exit, run.output)
                    assertTrue("Not tracked: /nope.bin" in run.output, run.output)
                }
                assertTrue(asked.none { it.verb == "hydration.hydrate" || it.verb == "hydration.dehydrate" }, "nothing is hydrated or freed")
            }
        }

    @Test
    fun `free of a mount folder is refused and nothing is freed`() =
        withMountFixture { f ->
            f.withStandIn(mapOf("hydration.stat" to statReplies(mapOf("/d" to folderEntry("/d"))), "hydration.dehydrate" to okReply)) { asked ->
                val run = f.run("free", "/d")
                assertEquals(1, run.exit, run.output)
                assertTrue("free: '/d' is a folder" in run.output, run.output)
                assertTrue(asked.none { it.verb == "hydration.dehydrate" })
            }
        }

    @Test
    fun `a daemon that refuses the owner token is reported and nothing is freed`() =
        withMountFixture { f ->
            f.withStandIn(
                mapOf("hydration.stat" to statReplies(mapOf("/d/f.bin" to fileEntry("/d/f.bin"))), "hydration.dehydrate" to okReply),
                // The read token stays good (the start probe passes); the owner token on disk is no longer the daemon's.
                afterIssue = { Files.writeString(IpcAuth.tokenFile(f.profileDir, IpcAuth.Scope.FULL), "0".repeat(64)) },
            ) { asked ->
                val run = f.run("free", "/d/f.bin")
                assertEquals(1, run.exit, run.output)
                assertTrue("refused the connection" in run.output, run.output)
                assertTrue("nothing was freed" in run.output, run.output)
                assertTrue(asked.none { it.verb == "hydration.dehydrate" })
            }
        }

    @Test
    fun `get of a folder reports the files the daemon could not hydrate and exits 1`() =
        withMountFixture { f ->
            f.withStandIn(
                mapOf(
                    "hydration.stat" to statReplies(mapOf("/d" to folderEntry("/d"))),
                    "hydration.list" to { _ -> """{"ok":true,"entries":[${fileEntry("/d/a.bin")},${fileEntry("/d/b.bin")}]}""" },
                    "hydration.hydrate" to { path -> if (path == "/d/a.bin") """{"ok":false,"error":"provider_error"}""" else """{"ok":true}""" },
                ),
            ) { asked ->
                val run = f.run("get", "/d")
                assertEquals(1, run.exit, run.output)
                assertTrue("/d/a.bin" in run.output && "provider_error" in run.output, run.output)
                assertEquals(2, asked.count { it.verb == "hydration.hydrate" }, "a failed file does not stop the others")
            }
        }

    @Test
    fun `with another unidrive process holding the profile no daemon is started and nothing is asked`() =
        withMountFixture { f ->
            val lock = ProcessLock(f.profileDir.resolve(".lock"))
            assertTrue(lock.tryLock(ProcessLock.Mode.SYNC))
            try {
                for (verb in listOf("free", "get")) {
                    val run = f.run(verb, "/d/f.bin")
                    assertEquals(1, run.exit, run.output)
                    assertTrue("cannot be started" in run.output, run.output)
                }
                assertFalse(Files.exists(f.socket), "no daemon was spawned")
            } finally {
                lock.unlock()
            }
        }

    // ── a real daemon ────────────────────────────────────────────────────────────────
    @Test
    fun `get and free on a mount profile go through the running daemon`() =
        withMountFixture { f ->
            Files.write(f.remote.resolve("a.bin"), BYTES)
            val daemon = f.cli("daemon", "run", "--poll-interval", "0").redirectErrorStream(true).start()
            try {
                // Its own stdout says when it is ready: the line before that is read, not slept on.
                val out = daemon.inputStream.bufferedReader()
                while (true) {
                    val line = out.readLine() ?: fail("daemon run ended before it was ready")
                    if (line.startsWith("daemon ready, pid ")) break
                }
                val get = f.run("get", "/a.bin")
                assertEquals(0, get.exit, get.output)
                assertTrue("\"hydrated\":true" in f.statOf("/a.bin"), f.statOf("/a.bin"))
                val free = f.run("free", "/a.bin")
                assertEquals(0, free.exit, free.output)
                assertTrue("\"hydrated\":false" in f.statOf("/a.bin"), f.statOf("/a.bin"))
            } finally {
                f.stopDaemon()
                daemon.destroyForcibly()
                daemon.waitFor(10, TimeUnit.SECONDS)
            }
        }

    @Test
    fun `get on a mount profile with no daemon starts it and hydrates through it`() =
        withMountFixture { f ->
            Files.write(f.remote.resolve("a.bin"), BYTES)
            try {
                val get = f.run("get", "/a.bin")
                assertEquals(0, get.exit, get.output)
                assertTrue("starting it" in get.output, get.output)
                assertTrue("\"hydrated\":true" in f.statOf("/a.bin"), f.statOf("/a.bin"))
            } finally {
                f.stopDaemon()
            }
        }

    private companion object {
        val BYTES = ByteArray(4096) { (it % 251).toByte() }
    }
}
