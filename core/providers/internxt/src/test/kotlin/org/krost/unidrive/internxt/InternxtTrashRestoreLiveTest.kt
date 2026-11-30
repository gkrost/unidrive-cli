package org.krost.unidrive.internxt

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.krost.unidrive.io.defaultTokenPath
import org.krost.unidrive.testing.TestScratch
import java.nio.file.Files
import java.nio.file.Paths
import kotlin.test.Test

/**
 * #664 LIVE discovery: how the Internxt drive API answers a restore from its trash, which is a move out of the trash
 * (`PATCH /files|folders/{uuid}` with `destinationFolder`). Runs the five cases of
 * docs/dev/research/664-internxt-trash-restore.md "To confirm live" once, and prints what the server answered with every
 * uuid replaced by a label, so the findings can be recorded without account data.
 *
 * Only ever against the `internxt_test` profile (owner decision 2026-11-26): the profile is a constant, not an override,
 * and is asserted before the first call. Works in a `/ud-664-<stamp>` sub-tree and deletes everything it created for
 * good in `finally`, the trashed items included.
 *
 * Gated: requires UNIDRIVE_INTEGRATION_TESTS=true and the internxt_test credentials.
 */
class InternxtTrashRestoreLiveTest {
    // The test JVM's HOME is redirected to build/test-home (archive#453), so defaultTokenPath(PROFILE) points there; the
    // owner's real home comes in through UNIDRIVE_LIVE_HOME, and the profile directory is rebased onto it.
    private val tokenPath =
        System.getenv("UNIDRIVE_LIVE_HOME")?.let { home ->
            Paths.get(home).resolve(Paths.get(System.getenv("HOME")).relativize(defaultTokenPath(PROFILE)))
        } ?: defaultTokenPath(PROFILE)
    private val labels = LinkedHashMap<String, String>()
    private val out = ArrayList<String>()

    private fun enabled(): Boolean {
        if (System.getenv("UNIDRIVE_INTEGRATION_TESTS")?.toBoolean() != true) return false
        return Files.exists(tokenPath.resolve("credentials.json"))
    }

    private fun label(
        uuid: String,
        name: String,
    ): String = uuid.also { labels[it] = name }

    private fun redact(text: String?): String {
        var s = text ?: "null"
        labels.forEach { (uuid, name) -> s = s.replace(uuid, "<$name>") }
        return UUID.replace(s, "<uuid>").replace(EMAIL, "<email>")
    }

    private fun note(line: String) {
        out += redact(line)
    }

    private suspend fun attempt(
        what: String,
        call: suspend () -> String,
    ) {
        val answer =
            try {
                "2xx " + call()
            } catch (e: InternxtApiException) {
                "status ${e.statusCode}: ${e.message}"
            }
        note("$what -> $answer")
    }

    @Test
    @Suppress("CyclomaticComplexMethod") // one script of five cases, run once by hand; split, it would only scatter the record
    fun `discover how a restore from the trash is answered`() {
        if (!enabled()) return
        check(PROFILE == "internxt_test" && tokenPath.fileName.toString() == "internxt_test") { "refusing: not the internxt_test profile" }
        val provider = InternxtProvider(InternxtConfig(tokenPath = tokenPath))
        val api = provider.api
        val files = ArrayList<String>()
        val folders = ArrayList<String>()
        val local = TestScratch.file("ud-664", ".txt").also { Files.write(it, "ud-664".toByteArray()) }
        runBlocking {
            provider.authenticate()
            val base = "/ud-664-${System.currentTimeMillis()}"
            suspend fun folder(
                path: String,
                name: String,
            ): String = label(provider.createFolder(path).id, name).also { folders += it }

            suspend fun file(
                path: String,
                name: String,
            ): String = label(provider.upload(local, path).id, name).also { files += it }

            suspend fun trashRow(uuid: String): org.krost.unidrive.internxt.model.InternxtTrashRow? {
                repeat(TRASH_POLLS) {
                    for (type in listOf("files", "folders")) {
                        var offset = 0L
                        while (true) {
                            val page = api.trashPage(type, 50, offset).result
                            page.firstOrNull { it.uuid == uuid }?.let { return it }
                            if (page.size < 50) break
                            offset += page.size
                        }
                    }
                    delay(1_000)
                }
                return null
            }

            suspend fun inTrashNow(uuid: String): Boolean {
                for (type in listOf("files", "folders")) {
                    var offset = 0L
                    while (true) {
                        val page = api.trashPage(type, 50, offset).result
                        if (page.any { it.uuid == uuid }) return true
                        if (page.size < 50) break
                        offset += page.size
                    }
                }
                return false
            }

            suspend fun describeRow(uuid: String) {
                val row = trashRow(uuid)
                note("  trash row of <${labels[uuid]}>: " + (row?.let { "listed, parent=${it.parent?.uuid} parent.status=${it.parent?.status}" } ?: "NOT listed"))
            }

            suspend fun contents(
                uuid: String,
                what: String,
            ) {
                var tries = 0
                val c =
                    run {
                        while (true) {
                            try {
                                return@run api.getFolderContents(uuid)
                            } catch (e: InternxtApiException) {
                                if (++tries >= TRASH_POLLS) {
                                    note("  contents of $what: status ${e.statusCode} on every one of $tries tries: ${e.message}")
                                    return
                                }
                                delay(1_000)
                            }
                        }
                        @Suppress("UNREACHABLE_CODE")
                        error("unreachable")
                    }
                if (tries > 0) note("  contents of $what answered only after $tries refused tries")
                note(
                    "  contents of $what: folders=" + c.children.map { "${it.uuid}(${it.status},deleted=${it.deleted},removed=${it.removed})" } +
                        " files=" + c.files.map { "${it.uuid}(${it.status})" },
                )
            }
            try {
                val root = label(provider.createFolder(base).id, "root").also { folders += it }

                note("CASE 1: a folder with content, trashed and moved back to parent.uuid")
                val c1 = folder("$base/c1", "c1")
                val c1sub = folder("$base/c1/sub", "c1sub")
                file("$base/c1/f.txt", "c1/f")
                file("$base/c1/sub/g.txt", "c1sub/g")
                api.trashItems(listOf(c1 to "folder"))
                describeRow(c1)
                note("  c1/f listed in the trash on its own: ${inTrashNow(files[0])}; c1sub listed: ${inTrashNow(c1sub)}")
                attempt("  moveFolder(c1 -> root)") { api.moveFolder(c1, root).let { "status=${it.status} deleted=${it.deleted} parent=${it.parentUuid}" } }
                note("  c1 still in the trash afterwards: ${inTrashNow(c1)}")
                contents(root, "root")
                contents(c1, "c1")
                contents(c1sub, "c1sub")

                note("CASE 2: a folder whose parent was trashed after it, moved to its trashed parent")
                val p2 = folder("$base/p2", "p2")
                val c2 = folder("$base/p2/c2", "c2")
                val p2b = folder("$base/p2b", "p2b")
                val f2 = file("$base/p2b/h.txt", "p2b/h")
                api.trashItems(listOf(c2 to "folder"))
                api.trashItems(listOf(p2 to "folder"))
                describeRow(c2)
                describeRow(p2)
                attempt("  moveFolder(c2 -> trashed p2)") { api.moveFolder(c2, p2).let { "status=${it.status} deleted=${it.deleted} parent=${it.parentUuid}" } }
                attempt("  getFolderMeta(c2)") { api.getFolderMeta(c2).let { "status=${it.status} deleted=${it.deleted} parent=${it.parentUuid}" } }
                note("  c2 still in the trash afterwards: ${inTrashNow(c2)}")
                attempt("  contents of trashed p2") { api.getFolderContents(p2).children.map { "${it.uuid}(${it.status},deleted=${it.deleted})" }.toString() }
                attempt("  moveFolder(p2 -> root)") { api.moveFolder(p2, root).let { "status=${it.status} deleted=${it.deleted}" } }
                contents(p2, "p2 after its own restore")
                api.trashItems(listOf(f2 to "file"))
                api.trashItems(listOf(p2b to "folder"))
                describeRow(f2)
                attempt("  moveFile(p2b/h -> trashed p2b)") { api.moveFile(f2, p2b).let { "status=${it.status} deleted=${it.deleted} folder=${it.folderUuid}" } }
                note("  p2b/h still in the trash afterwards: ${inTrashNow(f2)}")

                note("CASE 3: a restore into a folder where the name is taken")
                folder("$base/dup", "dup-live")
                file("$base/dup.txt", "dup.txt-live")
                val s3 = folder("$base/s3", "s3")
                val d3 = folder("$base/s3/dup", "dup-trashed")
                val t3 = file("$base/s3/dup.txt", "dup.txt-trashed")
                api.trashItems(listOf(d3 to "folder", t3 to "file"))
                describeRow(d3)
                describeRow(t3)
                attempt("  moveFolder(dup-trashed -> root, name taken)") { api.moveFolder(d3, root).let { "status=${it.status}" } }
                attempt("  moveFile(dup.txt-trashed -> root, name taken)") { api.moveFile(t3, root).let { "status=${it.status}" } }
                note("  dup-trashed still in the trash: ${inTrashNow(d3)}; dup.txt-trashed: ${inTrashNow(t3)}")
                note("  (s3 = <$s3>, the trashed items' own parent)")

                note("CASE 4: a restore of an item not in the trash, or deleted for good")
                val e4 = folder("$base/e4", "e4-live")
                val e4f = file("$base/e4.txt", "e4.txt-live")
                attempt("  moveFolder(e4-live -> its own parent root)") { api.moveFolder(e4, root).let { "status=${it.status} deleted=${it.deleted}" } }
                attempt("  moveFile(e4.txt-live -> its own parent root)") { api.moveFile(e4f, root).let { "status=${it.status}" } }
                val z4 = folder("$base/z4", "z4-gone")
                val z4f = file("$base/z4.txt", "z4.txt-gone")
                api.trashItems(listOf(z4 to "folder", z4f to "file"))
                api.deleteFolder(z4)
                api.deleteFile(z4f)
                note("  z4-gone in the trash after the delete for good: ${inTrashNow(z4)}; z4.txt-gone: ${inTrashNow(z4f)}")
                attempt("  moveFolder(z4-gone -> root)") { api.moveFolder(z4, root).let { "status=${it.status} deleted=${it.deleted} removed=${it.removed}" } }
                attempt("  moveFile(z4.txt-gone -> root)") { api.moveFile(z4f, root).let { "status=${it.status} removed=${it.removed}" } }
                val gone = "00000000-0000-4000-8000-000000000000".also { label(it, "unknown") }
                attempt("  moveFolder(unknown -> root)") { api.moveFolder(gone, root).let { "status=${it.status}" } }
                attempt("  moveFile(unknown -> root)") { api.moveFile(gone, root).let { "status=${it.status}" } }

                note("CASE 5: a file trashed on its own, then its folder trashed")
                val b5 = folder("$base/b5", "b5")
                val x5 = file("$base/b5/x.txt", "b5/x-alone")
                val y5 = file("$base/b5/y.txt", "b5/y-with")
                api.trashItems(listOf(x5 to "file"))
                api.trashItems(listOf(b5 to "folder"))
                describeRow(x5)
                note("  b5/y-with listed in the trash on its own: ${inTrashNow(y5)}")
                attempt("  moveFolder(b5 -> root)") { api.moveFolder(b5, root).let { "status=${it.status}" } }
                contents(b5, "b5 after its restore")
                note("  b5/x-alone still in the trash after b5's restore: ${inTrashNow(x5)}")
                describeRow(x5)
                attempt("  moveFile(b5/x-alone -> b5)") { api.moveFile(x5, b5).let { "status=${it.status} folder=${it.folderUuid}" } }
                contents(b5, "b5 after x's restore")
            } catch (e: Exception) {
                note("ABORTED: ${e::class.simpleName}: ${e.message}")
            } finally {
                note("CLEANUP")
                for (uuid in files) runCatching { api.deleteFile(uuid) }.onFailure { note("  deleteFile(<${labels[uuid]}>) failed: ${it.message}") }
                for (uuid in folders.reversed()) runCatching { api.deleteFolder(uuid) }.onFailure { note("  deleteFolder(<${labels[uuid]}>) failed: ${it.message}") }
                val left = (files + folders).filter { runCatching { inTrashNow(it) }.getOrDefault(true) }
                note("  left in the trash: ${left.map { "<${labels[it]}>" }}")
                Files.deleteIfExists(local)
                println("=== #664 live discovery ===")
                out.forEach(::println)
            }
        }
    }

    private companion object {
        const val PROFILE = "internxt_test"
        const val TRASH_POLLS = 10
        val UUID = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
        val EMAIL = Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}")
    }
}
