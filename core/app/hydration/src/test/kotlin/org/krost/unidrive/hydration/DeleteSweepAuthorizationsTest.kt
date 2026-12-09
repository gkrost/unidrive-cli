package org.krost.unidrive.hydration

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.krost.unidrive.auth.CredentialBackendUnavailableException
import org.krost.unidrive.auth.CredentialLockedException
import org.krost.unidrive.auth.CredentialProtectionException
import org.krost.unidrive.auth.CredentialProtector
import org.krost.unidrive.auth.CredentialProtectors
import org.krost.unidrive.auth.CredentialSeal
import org.krost.unidrive.auth.CredentialSealKey
import org.krost.unidrive.auth.KeyedCredentialProtector
import org.krost.unidrive.io.OwnerOnly
import org.krost.unidrive.sync.model.EntryStatus
import org.krost.unidrive.testing.TestScratch
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The held-delete sweep token (gkrost/unidrive-cli#798, design 4a): `deletes.sweep_begin` (presence-guarded by the
 * gate, whose proof binding PresenceProofsTest pins) opens the authorisation, the pages seal it, and a marked delete
 * with the `sweep_id` runs only against an unspent item whose op, path and every flag match exactly. One named test
 * per invariant; the quiet expiry, the restart survival and the at-rest sealing of the stored record are invariants
 * of the store itself.
 */
class DeleteSweepAuthorizationsTest {
    private val dirs = mutableListOf<Path>()

    @AfterTest
    fun tearDown() {
        dirs.forEach { it.toFile().deleteRecursively() }
        CredentialSeal.clear()
    }

    private fun scratch(): Path = TestScratch.directory("delete-sweep-auth-test").also(dirs::add)

    private fun store(nowMs: () -> Long = System::currentTimeMillis): DeleteSweepAuthorizations =
        DeleteSweepAuthorizations(scratch().resolve("deletes.sweep"), nowMs = nowMs)

    private fun itemJson(path: String, op: String = "unlink"): String = """{"op":"$op","path":"$path"}"""

    private fun hashOf(vararg itemJsons: String): String = DeleteSweepAuthorizations.itemsHashOf(itemJsons.map { Json.parseToJsonElement(it) })

    private fun error(reply: String): String = Json.parseToJsonElement(reply).jsonObject.getValue("error").jsonPrimitive.content

    /** The ok reply of `deletes.sweep_begin` over a one-item list of [path]; returns the sweep_id. */
    private suspend fun beginSealedOne(
        handler: HydrationIpcHandler,
        path: String = "/a.txt",
        op: String = "unlink",
    ): String {
        val beginReply = handler.handle("conn", """{"verb":"deletes.sweep_begin","count":1,"items_hash":"${hashOf(itemJson(path, op))}"}""")
        assertTrue(beginReply.contains("\"ok\":true"), "begin refused: $beginReply")
        val sweepId = Json.parseToJsonElement(beginReply).jsonObject.getValue("sweep_id").jsonPrimitive.content
        val addReply = handler.handle("conn", """{"verb":"deletes.sweep_add","sweep_id":"$sweepId","items":[${itemJson(path, op)}]}""")
        assertEquals("""{"ok":true,"sealed":true}""", addReply.trim(), "the one-item page seals the sweep")
        return sweepId
    }

    private fun handler(
        env: HydrationTestEnv,
        sweeps: DeleteSweepAuthorizations,
        markedDeleteNeedsSweep: Boolean = true,
        deleteSweep: DeleteSweepProgress? = null,
    ) = HydrationIpcHandler(env.hydration, deleteSweep = deleteSweep, sweeps = sweeps, markedDeleteNeedsSweep = markedDeleteNeedsSweep)

    /** The row at [path] is a tombstone: the delete ran. */
    private fun deleted(env: HydrationTestEnv, path: String) = assertEquals(EntryStatus.DELETED, env.stateDb.statusOf(path), "the delete ran")

    /** The row at [path] is untouched. */
    private fun untouched(env: HydrationTestEnv, path: String) = assertEquals(EntryStatus.EXISTS, env.stateDb.statusOf(path), "nothing was deleted")

    // ── the destructive mark rule ──────────────────────────────────────────────────────────────

    @Test
    fun `a_marked_delete_without_a_sweep_id_is_refused_sweep_required_under_destructive`() = runTest {
        val env = HydrationTestEnv()
        env.stateDb.insertUnhydratedEntry("/a.txt", remoteSize = 5)
        val h = handler(env, store())

        val reply = h.handle("conn", """{"verb":"hydration.unlink","path":"/a.txt","sweep_total":2}""")

        assertEquals("sweep_required", error(reply.trim()), "a client that forgot the guard fails closed")
        untouched(env, "/a.txt")
    }

    @Test
    fun `an_ordinary_delete_stays_unguarded_under_destructive`() = runTest {
        val env = HydrationTestEnv()
        env.stateDb.insertUnhydratedEntry("/a.txt", remoteSize = 5)
        env.stateDb.insertUnhydratedEntry("/b.txt", remoteSize = 5)
        val h = handler(env, store())

        assertEquals("""{"ok":true}""", h.handle("conn", """{"verb":"hydration.unlink","path":"/a.txt"}""").trim())
        assertEquals("""{"ok":true}""", h.handle("conn", """{"verb":"hydration.unlink","path":"/b.txt"}""").trim(), "an unmarked delete needs no sweep and no proof")

        deleted(env, "/a.txt")
    }

    @Test
    fun `a_marked_delete_under_the_off_policy_behaves_as_before`() = runTest {
        val env = HydrationTestEnv()
        env.stateDb.insertUnhydratedEntry("/a.txt", remoteSize = 5)
        val sweep = DeleteSweepProgress()
        val h = handler(env, store(), markedDeleteNeedsSweep = false, deleteSweep = sweep)

        val reply = h.handle("conn", """{"verb":"hydration.unlink","path":"/a.txt","sweep_total":3}""")

        assertEquals("""{"ok":true}""", reply.trim(), "with the policy off the mark works as before")
        assertEquals(2, assertNotNull(sweep.snapshot()).remaining)
    }

    // ── the approved release runs; nothing else does ───────────────────────────────────────────

    @Test
    fun `a_marked_delete_with_a_matching_sweep_id_runs_and_spends_the_item`() = runTest {
        val env = HydrationTestEnv()
        env.stateDb.insertUnhydratedEntry("/a.txt", remoteSize = 5)
        val h = handler(env, store())
        val sweepId = beginSealedOne(h, "/a.txt")

        val reply = h.handle("conn", """{"verb":"hydration.unlink","path":"/a.txt","sweep_id":"$sweepId"}""")

        assertEquals("""{"ok":true}""", reply.trim())
        deleted(env, "/a.txt")
    }

    @Test
    fun `a_spent_item_answers_ok_without_running_the_delete_again`() = runTest {
        val env = HydrationTestEnv()
        env.stateDb.insertUnhydratedEntry("/a.txt", remoteSize = 5)
        val h = handler(env, store())
        val sweepId = beginSealedOne(h, "/a.txt")
        assertEquals("""{"ok":true}""", h.handle("conn", """{"verb":"hydration.unlink","path":"/a.txt","sweep_id":"$sweepId"}""").trim())
        // The ok reply was lost and the client retried; a NEW file now sits at the path.
        env.stateDb.insertUnhydratedEntry("/a.txt", remoteSize = 7)

        val reply = h.handle("conn", """{"verb":"hydration.unlink","path":"/a.txt","sweep_id":"$sweepId"}""")

        assertEquals("""{"ok":true,"spent":true}""", reply.trim(), "the new file at the path must not go")
        untouched(env, "/a.txt")
    }

    @Test
    fun `a_delete_with_mismatched_flags_is_refused_sweep_item_unknown`() = runTest {
        val env = HydrationTestEnv()
        env.stateDb.insertUnhydratedEntry("/a.txt", remoteSize = 5)
        val h = handler(env, store())
        val sweepId = beginSealedOne(h, "/a.txt")

        // The approval covers a plain unlink of /a.txt: trashing never covers permanent, an rmdir never covers unlink.
        assertEquals(
            "sweep_item_unknown",
            error(h.handle("conn", """{"verb":"hydration.unlink","path":"/a.txt","sweep_id":"$sweepId","permanent":true}""").trim()),
            "an approval for trashing does not cover a permanent delete",
        )
        assertEquals(
            "sweep_item_unknown",
            error(h.handle("conn", """{"verb":"hydration.rmdir","path":"/a.txt","sweep_id":"$sweepId"}""").trim()),
            "an unlink item does not cover a delete-folder verb",
        )
        untouched(env, "/a.txt")
    }

    @Test
    fun `an_rmdir_approval_covers_its_recursive_and_discard_local_flags_exactly`() = runTest {
        val env = HydrationTestEnv()
        env.stateDb.insertUnhydratedEntry("/sub", remoteSize = 0, isFolder = true)
        val h = handler(env, store())
        val sweepId = beginSealedOne(h, "/sub", op = "rmdir")

        assertEquals(
            "sweep_item_unknown",
            error(h.handle("conn", """{"verb":"hydration.rmdir","path":"/sub","recursive":true,"sweep_id":"$sweepId"}""").trim()),
            "a plain rmdir approval does not cover the recursive tree",
        )
        assertEquals("""{"ok":true}""", h.handle("conn", """{"verb":"hydration.rmdir","path":"/sub","sweep_id":"$sweepId"}""").trim(), "the exact flags run")
        deleted(env, "/sub")
    }

    @Test
    fun `a_delete_of_an_unlisted_path_is_refused_sweep_item_unknown`() = runTest {
        val env = HydrationTestEnv()
        env.stateDb.insertUnhydratedEntry("/a.txt", remoteSize = 5)
        env.stateDb.insertUnhydratedEntry("/b.txt", remoteSize = 5)
        val h = handler(env, store())
        val sweepId = beginSealedOne(h, "/a.txt")

        val reply = h.handle("conn", """{"verb":"hydration.unlink","path":"/b.txt","sweep_id":"$sweepId"}""")

        assertEquals("sweep_item_unknown", error(reply.trim()), "the approved release and the deletes sent are the same")
        untouched(env, "/b.txt")
    }

    @Test
    fun `a_delete_before_the_seal_is_refused_sweep_not_sealed`() = runTest {
        val env = HydrationTestEnv()
        env.stateDb.insertUnhydratedEntry("/a.txt", remoteSize = 5)
        val h = handler(env, store())
        val beginReply = h.handle("conn", """{"verb":"deletes.sweep_begin","count":1,"items_hash":"${hashOf(itemJson("/a.txt"))}"}""")
        val sweepId = Json.parseToJsonElement(beginReply).jsonObject.getValue("sweep_id").jsonPrimitive.content

        val reply = h.handle("conn", """{"verb":"hydration.unlink","path":"/a.txt","sweep_id":"$sweepId"}""")

        assertEquals("sweep_not_sealed", error(reply.trim()), "a sweep is unusable until its list arrived and checked out")
        untouched(env, "/a.txt")
    }

    // ── the list binding ───────────────────────────────────────────────────────────────────────

    @Test
    fun `a_page_that_fails_the_items_hash_is_sweep_mismatch_and_drops_the_sweep`() = runTest {
        val env = HydrationTestEnv()
        env.stateDb.insertUnhydratedEntry("/a.txt", remoteSize = 5)
        val h = handler(env, store())
        val beginReply = h.handle("conn", """{"verb":"deletes.sweep_begin","count":1,"items_hash":"${hashOf(itemJson("/a.txt"))}"}""")
        val sweepId = Json.parseToJsonElement(beginReply).jsonObject.getValue("sweep_id").jsonPrimitive.content

        val addReply = h.handle("conn", """{"verb":"deletes.sweep_add","sweep_id":"$sweepId","items":[${itemJson("/other.txt")}]}""")

        assertEquals("sweep_mismatch", error(addReply.trim()), "a list the proof did not bind is dropped")
        assertEquals("sweep_unknown", error(h.handle("conn", """{"verb":"hydration.unlink","path":"/other.txt","sweep_id":"$sweepId"}""").trim()), "the sweep is gone")
    }

    @Test
    fun `sweep_cancel_drops_the_sweep_and_its_record`() = runTest {
        val env = HydrationTestEnv()
        env.stateDb.insertUnhydratedEntry("/a.txt", remoteSize = 5)
        val record = scratch().resolve("deletes.sweep")
        val h = handler(env, DeleteSweepAuthorizations(record))
        val sweepId = beginSealedOne(h, "/a.txt")
        assertTrue(Files.exists(record), "the sealed sweep is on file")

        assertEquals("""{"ok":true}""", h.handle("conn", """{"verb":"deletes.sweep_cancel","sweep_id":"$sweepId"}""").trim())
        assertEquals("sweep_unknown", error(h.handle("conn", """{"verb":"hydration.unlink","path":"/a.txt","sweep_id":"$sweepId"}""").trim()), "the cancelled sweep approves nothing")
        assertFalse(Files.exists(record), "the cancelled authorisation leaves no stored record behind")
    }

    // ── the authorisation outlives the process ─────────────────────────────────────────────────

    @Test
    fun `the_sealed_sweep_survives_a_daemon_restart_and_quiet_expiry_does_not_reset`() = runTest {
        val env = HydrationTestEnv()
        env.stateDb.insertUnhydratedEntry("/a.txt", remoteSize = 5)
        val record = scratch().resolve("deletes.sweep")
        var now = 1_700_000_000_000L
        val first = HydrationIpcHandler(env.hydration, deleteSweep = null, sweeps = DeleteSweepAuthorizations(record, nowMs = { now }), markedDeleteNeedsSweep = true)
        val beginReply = first.handle("conn", """{"verb":"deletes.sweep_begin","count":1,"items_hash":"${hashOf(itemJson("/a.txt"))}"}""")
        val sweepId = Json.parseToJsonElement(beginReply).jsonObject.getValue("sweep_id").jsonPrimitive.content
        assertEquals("""{"ok":true,"sealed":true}""", first.handle("conn", """{"verb":"deletes.sweep_add","sweep_id":"$sweepId","items":[${itemJson("/a.txt")}]}""").trim())

        // The restart: a new runtime, same stored file. It resumes the sweep without a second prompt.
        val second = HydrationIpcHandler(env.hydration, deleteSweep = null, sweeps = DeleteSweepAuthorizations(record, nowMs = { now }), markedDeleteNeedsSweep = true)
        assertEquals("""{"ok":true}""", second.handle("conn", """{"verb":"hydration.unlink","path":"/a.txt","sweep_id":"$sweepId"}""").trim(), "the resumed sweep runs the approved delete")
        deleted(env, "/a.txt")

        // The quiet expiry still applies across the restart: the stored window is not reset by loading it.
        now += DeleteSweepProgress.SWEEP_QUIET_MS + 1
        assertEquals("sweep_unknown", error(second.handle("conn", """{"verb":"hydration.unlink","path":"/a.txt","sweep_id":"$sweepId"}""").trim()), "the expired sweep approves nothing")
    }

    @Test
    fun `a_quiet_expired_sweep_is_refused_sweep_unknown`() = runTest {
        val env = HydrationTestEnv()
        env.stateDb.insertUnhydratedEntry("/a.txt", remoteSize = 5)
        var now = 1_700_000_000_000L
        val h = handler(env, DeleteSweepAuthorizations(scratch().resolve("deletes.sweep"), nowMs = { now }))
        val sweepId = beginSealedOne(h, "/a.txt")

        now += DeleteSweepProgress.SWEEP_QUIET_MS + 1

        assertEquals("sweep_unknown", error(h.handle("conn", """{"verb":"hydration.unlink","path":"/a.txt","sweep_id":"$sweepId"}""").trim()), "a sweep whose deletes stopped landing is forgotten")
        untouched(env, "/a.txt")
    }

    @Test
    fun `the_stored_sweep_record_is_owner_only_and_sealed_before_it_is_written`() = runTest {
        val env = HydrationTestEnv()
        env.stateDb.insertUnhydratedEntry("/a.txt", remoteSize = 5)
        val record = scratch().resolve("deletes.sweep")
        CredentialSeal.install(CredentialSealKey(CredentialSealKey.generateSecret(), enabled = true))
        try {
            val h = handler(env, DeleteSweepAuthorizations(record))
            val sweepId = beginSealedOne(h, "/a.txt")
            assertTrue(Files.exists(record), "the record is written")
            assertTrue(KeyedCredentialProtector.isSealed(record), "the record is sealed under the vault key before it is written")
            // OwnerOnly.restrictFile leaves an already owner-only file alone, so Unchanged here is the product having
            // made it owner-only: POSIX rw------- on Linux, a protected owner-only DACL on Windows (NTFS has no POSIX
            // view, so Files.getPosixFilePermissions would throw UnsupportedOperationException there).
            assertEquals(OwnerOnly.Outcome.Unchanged, OwnerOnly.restrictFile(record), "the record is owner-only")
            // And it does not open without the key in the process (a locked start): no sweep is resumed, fail closed.
            CredentialSeal.clear()
            val auth = DeleteSweepAuthorizations(record).authoriseDelete(DeleteSweepAuthorizations.DeleteFacts("unlink", "/a.txt", recursive = false, discardLocal = false, permanent = false), sweepId, marked = false, needsSweep = true)
            assertEquals("sweep_unknown", (auth as DeleteSweepAuthorizations.DeleteSweepAuth.Refused).token, "a record the process cannot open approves nothing")
        } finally {
            CredentialSeal.clear()
        }
    }

    @Test
    fun `a_spent_item_survives_a_restart_as_spent`() = runTest {
        val env = HydrationTestEnv()
        env.stateDb.insertUnhydratedEntry("/a.txt", remoteSize = 5)
        val record = scratch().resolve("deletes.sweep")
        val first = HydrationIpcHandler(env.hydration, deleteSweep = null, sweeps = DeleteSweepAuthorizations(record), markedDeleteNeedsSweep = true)
        val sweepId = beginSealedOne(first, "/a.txt")
        assertEquals("""{"ok":true}""", first.handle("conn", """{"verb":"hydration.unlink","path":"/a.txt","sweep_id":"$sweepId"}""").trim())
        deleted(env, "/a.txt")
        // A restart, then a retry of the spent delete (a lost ok reply across the restart): nothing runs again.
        env.stateDb.insertUnhydratedEntry("/a.txt", remoteSize = 7)
        val second = HydrationIpcHandler(env.hydration, deleteSweep = null, sweeps = DeleteSweepAuthorizations(record), markedDeleteNeedsSweep = true)

        val reply = second.handle("conn", """{"verb":"hydration.unlink","path":"/a.txt","sweep_id":"$sweepId"}""")

        assertEquals("""{"ok":true,"spent":true}""", reply.trim(), "the spent mark is part of the stored record")
        untouched(env, "/a.txt")
    }

    @Test
    fun `a_resumed_sweep_past_its_quiet_window_starts_no_released_hold_bar`() = runTest {
        val record = scratch().resolve("deletes.sweep")
        var now = 1_700_000_000_000L
        val first = DeleteSweepAuthorizations(record, nowMs = { now })
        val sweepId = beginOne(first)
        assertEquals("""{"ok":true,"sealed":true}""", first.addVerb("""{"sweep_id":"$sweepId","items":[${itemJson("/a.txt")}]}""").trim())
        // The deletes stopped reaching the sweep before the restart: its stored quiet window is up.
        now += DeleteSweepProgress.SWEEP_QUIET_MS + 1

        val progress = DeleteSweepProgress(nowMs = { now })
        DeleteSweepAuthorizations(record, deleteSweep = progress, nowMs = { now })

        assertNull(progress.snapshot(), "a sweep that is not live starts no bar, not even a resumed one")
    }

    @Test
    fun `a_resumed_sweep_s_bar_ends_with_the_stored_quiet_window_not_a_fresh_one`() = runTest {
        // gkrost/unidrive-cli#1347 review: the restart does not reset the quiet window (the stored stamp), so the bar it
        // restarts must not either — once the sweep can run nothing (sweep_unknown), its bar is gone too.
        val record = scratch().resolve("deletes.sweep")
        var now = 1_700_000_000_000L
        val first = DeleteSweepAuthorizations(record, nowMs = { now })
        val sweepId = beginOne(first)
        assertEquals("""{"ok":true,"sealed":true}""", first.addVerb("""{"sweep_id":"$sweepId","items":[${itemJson("/a.txt")}]}""").trim())
        now += DeleteSweepProgress.SWEEP_QUIET_MS / 2

        val progress = DeleteSweepProgress(nowMs = { now })
        val resumed = DeleteSweepAuthorizations(record, deleteSweep = progress, nowMs = { now })
        assertEquals(sweepId, progress.snapshot()?.sweepId, "the sweep is still live: its bar comes back")
        now += DeleteSweepProgress.SWEEP_QUIET_MS / 2 + 1

        assertNull(progress.snapshot(), "the stored quiet window is up: the resumed bar goes with it, not a window later")
        val auth = resumed.authoriseDelete(facts(), sweepId, marked = false, needsSweep = true)
        assertEquals("sweep_unknown", (auth as DeleteSweepAuthorizations.DeleteSweepAuth.Refused).token, "and the sweep can run nothing")
    }

    /** A sealed one-item sweep over [path] in [store], and its item approved: its delete is in flight. */
    private fun inFlight(store: DeleteSweepAuthorizations, path: String): DeleteSweepAuthorizations.SweepItem {
        val sweepId = beginOne(store, path)
        assertEquals("""{"ok":true,"sealed":true}""", store.addVerb("""{"sweep_id":"$sweepId","items":[${itemJson(path)}]}""").trim())
        return assertNotNull((store.authoriseDelete(facts(path), sweepId, marked = false, needsSweep = true) as DeleteSweepAuthorizations.DeleteSweepAuth.Approved).item)
    }

    @Test
    fun `a_replaced_sweep_s_late_landing_counts_nothing_off_the_new_sweep_s_bar`() = runTest {
        // gkrost/unidrive-cli#1347 review: the delete of the first sweep's item is still running when a new sweep is
        // begun and sealed; its late ok is not the new sweep's landing, so the new sweep's bar keeps its item owed.
        var now = 1_700_000_000_000L
        val progress = DeleteSweepProgress(nowMs = { now })
        val store = DeleteSweepAuthorizations(scratch().resolve("deletes.sweep"), deleteSweep = progress, nowMs = { now })
        val old = inFlight(store, "/a.txt")
        val newId = beginOne(store, "/b.txt")
        assertEquals("""{"ok":true,"sealed":true}""", store.addVerb("""{"sweep_id":"$newId","items":[${itemJson("/b.txt")}]}""").trim())

        store.confirmDelete(old)

        assertEquals(newId to 1, progress.snapshot()?.let { it.sweepId to it.remaining }, "the new sweep's item is still owed")
    }

    @Test
    fun `a_replaced_sweep_s_late_landing_does_not_restart_the_new_sweep_s_quiet_window`() = runTest {
        // gkrost/unidrive-cli#1347 review: nothing of the new sweep landed, so its quiet window runs from its seal.
        var now = 1_700_000_000_000L
        val store = DeleteSweepAuthorizations(scratch().resolve("deletes.sweep"), nowMs = { now })
        val old = inFlight(store, "/a.txt")
        val newId = beginOne(store, "/b.txt")
        assertEquals("""{"ok":true,"sealed":true}""", store.addVerb("""{"sweep_id":"$newId","items":[${itemJson("/b.txt")}]}""").trim())
        now += DeleteSweepProgress.SWEEP_QUIET_MS / 2

        store.confirmDelete(old)
        now += DeleteSweepProgress.SWEEP_QUIET_MS / 2 + 1

        val auth = store.authoriseDelete(facts("/b.txt"), newId, marked = false, needsSweep = true)
        assertEquals("sweep_unknown", (auth as DeleteSweepAuthorizations.DeleteSweepAuth.Refused).token, "the old sweep's landing kept the new one alive")
    }

    // ── the released-hold progress carries the begin's identity ────────────────────────────────

    @Test
    fun `the_delete_sweep_status_reports_the_begin_s_sweep_id_and_count`() = runTest {
        val env = HydrationTestEnv()
        env.stateDb.insertUnhydratedEntry("/a.txt", remoteSize = 5)
        env.stateDb.insertUnhydratedEntry("/b.txt", remoteSize = 5)
        val sweep = DeleteSweepProgress()
        // Production wires the SAME tracker into the store (the seal starts the sweep) and the handler (marks count it off).
        val h = handler(env, DeleteSweepAuthorizations(scratch().resolve("deletes.sweep"), deleteSweep = sweep), deleteSweep = sweep)
        val beginReply = h.handle("conn", """{"verb":"deletes.sweep_begin","count":2,"items_hash":"${hashOf(itemJson("/a.txt"), itemJson("/b.txt"))}"}""")
        val sweepId = Json.parseToJsonElement(beginReply).jsonObject.getValue("sweep_id").jsonPrimitive.content
        h.handle("conn", """{"verb":"deletes.sweep_add","sweep_id":"$sweepId","items":[${itemJson("/a.txt")},${itemJson("/b.txt")}]}""")

        val snap = assertNotNull(sweep.snapshot(), "the sealed sweep starts the released-hold progress")
        assertEquals(sweepId, snap.sweepId, "the status bar is the sweep the user approved (the begin's id)")
        assertEquals(2, snap.total)
        assertEquals("""{"ok":true}""", h.handle("conn", """{"verb":"hydration.unlink","path":"/a.txt","sweep_id":"$sweepId","sweep_total":2}""").trim())
        assertEquals(1, assertNotNull(sweep.snapshot()).remaining, "a landing delete counts off, the redundant mark is ignored")
    }

    // ── the store's failure paths (gkrost/unidrive-cli#1249) ───────────────────────────────────

    /** A protector over the store's real default whose n-th `protect` answers a refusing protector instead. */
    private class RefusingProtector(
        private val refuseOnCall: Int,
        private val delegate: CredentialProtector = CredentialProtectors.sealableAtRestDefault(),
        private val refuse: () -> CredentialProtectionException = { CredentialLockedException("the vault is locked (test stand-in)") },
    ) : CredentialProtector by delegate {
        private var calls = 0
        override fun protect(id: String, plaintext: String): String {
            if (++calls == refuseOnCall) throw refuse()
            return delegate.protect(id, plaintext)
        }
    }

    /** A protector over the store's real default that writes the record without its `landed` member, as an older engine did. */
    private class WithoutLandedProtector(
        private val delegate: CredentialProtector = CredentialProtectors.sealableAtRestDefault(),
    ) : CredentialProtector by delegate {
        override fun protect(id: String, plaintext: String): String {
            val record = Json.parseToJsonElement(plaintext).jsonObject
            return delegate.protect(id, kotlinx.serialization.json.JsonObject(record - "landed").toString())
        }
    }

    private fun storeOver(record: Path, sealer: CredentialProtector = CredentialProtectors.sealableAtRestDefault()) =
        DeleteSweepAuthorizations(record, sealer = sealer)

    private fun beginOne(store: DeleteSweepAuthorizations, path: String = "/a.txt"): String {
        val beginReply = store.beginVerb("""{"count":1,"items_hash":"${hashOf(itemJson(path))}"}""")
        assertTrue(beginReply.contains("\"ok\":true"), "begin refused: $beginReply")
        return Json.parseToJsonElement(beginReply).jsonObject.getValue("sweep_id").jsonPrimitive.content
    }

    private fun facts(path: String = "/a.txt", op: String = "unlink") =
        DeleteSweepAuthorizations.DeleteFacts(op, path, recursive = false, discardLocal = false, permanent = false)

    @Test
    fun `a_seal_that_refuses_is_sweep_store_failed_on_begin_and_on_the_sealing_page`() {
        // The begin's own seal refuses (the keyring down, the other refusing subclass): the verb answers the store's
        // failure token where it used to throw out of the verb.
        val refusedBegin =
            storeOver(scratch().resolve("deletes.sweep"), sealer = RefusingProtector(refuseOnCall = 1, refuse = { CredentialBackendUnavailableException("the keyring is down (test stand-in)") }))
        assertEquals(
            """{"ok":false,"error":"sweep_store_failed"}""",
            refusedBegin.beginVerb("""{"count":1,"items_hash":"${hashOf(itemJson("/a.txt"))}"}"""),
        )
        // The begin seals; the page that completes the list meets the vault that refuses: the same token.
        val refusedSeal = storeOver(scratch().resolve("deletes.sweep"), sealer = RefusingProtector(refuseOnCall = 2))
        val sweepId = beginOne(refusedSeal)
        assertEquals(
            "sweep_store_failed",
            error(refusedSeal.addVerb("""{"sweep_id":"$sweepId","items":[${itemJson("/a.txt")}]}""")),
        )
    }

    @Test
    fun `a_refused_sealing_page_leaves_no_sealed_sweep_in_memory`() {
        val store = storeOver(scratch().resolve("deletes.sweep"), sealer = RefusingProtector(refuseOnCall = 2))
        val sweepId = beginOne(store)

        assertEquals(
            "sweep_store_failed",
            error(store.addVerb("""{"sweep_id":"$sweepId","items":[${itemJson("/a.txt")}]}""")),
            "the sealing page refuses rather than leaving a live sweep over an unsealed record",
        )
        val auth = store.authoriseDelete(facts(), sweepId, marked = false, needsSweep = true)
        assertEquals(
            "sweep_unknown",
            (auth as DeleteSweepAuthorizations.DeleteSweepAuth.Refused).token,
            "the begin's id approves nothing: no sweep is live in memory while the disk says sealed=false",
        )
    }

    @Test
    fun `a_spend_is_on_disk_before_the_delete_runs`() {
        val record = scratch().resolve("deletes.sweep")
        val store = storeOver(record)
        val sweepId = beginOne(store)
        assertEquals("""{"ok":true,"sealed":true}""", store.addVerb("""{"sweep_id":"$sweepId","items":[${itemJson("/a.txt")}]}"""))
        assertTrue(
            store.authoriseDelete(facts(), sweepId, marked = false, needsSweep = true) is DeleteSweepAuthorizations.DeleteSweepAuth.Approved,
        )
        // No delete ran and confirmDelete is deliberately not called: the spend itself must already be on disk,
        // so a store over the same file (the restart) sees the item spent.
        val replay = storeOver(record).authoriseDelete(facts(), sweepId, marked = false, needsSweep = true)
        assertEquals(
            DeleteSweepAuthorizations.DeleteSweepAuth.Refused("sweep_item_not_landed"),
            replay,
            "the spend was on disk before the delete ran, not after (and no ok was recorded, so it did not land)",
        )
    }

    @Test
    fun `a_spend_that_cannot_be_written_refuses_the_delete_sweep_store_failed`() {
        // The third seal is the spend's persist (the begin and the sealing page were the first two): it refuses.
        val store = storeOver(scratch().resolve("deletes.sweep"), sealer = RefusingProtector(refuseOnCall = 3))
        val sweepId = beginOne(store)
        assertEquals("""{"ok":true,"sealed":true}""", store.addVerb("""{"sweep_id":"$sweepId","items":[${itemJson("/a.txt")}]}"""))

        val auth = store.authoriseDelete(facts(), sweepId, marked = false, needsSweep = true)
        assertEquals(
            "sweep_store_failed",
            (auth as DeleteSweepAuthorizations.DeleteSweepAuth.Refused).token,
            "a spend that cannot reach the disk refuses the delete: nothing runs off an unwritten spend",
        )
    }

    @Test
    fun `a_count_past_the_mark_cap_is_refused_invalid_count`() {
        val store = storeOver(scratch().resolve("deletes.sweep"))
        for (count in listOf(DeleteSweepProgress.SWEEP_TOTAL_MAX + 1, 2_000_000_000)) {
            assertEquals(
                """{"ok":false,"error":"invalid_count"}""",
                store.beginVerb("""{"count":$count,"items_hash":"${hashOf(itemJson("/a.txt"))}"}"""),
                "a count the stored record could never hold is refused before it is opened",
            )
        }
    }

    // ── a refusal whose delete did not complete gives its item back (gkrost/unidrive-cli#1330) ──────────

    private fun unlinkWith(sweepId: String, path: String = "/a.txt") = """{"verb":"hydration.unlink","path":"$path","sweep_id":"$sweepId"}"""

    private fun rmdirWith(sweepId: String, path: String, recursive: Boolean = false, discardLocal: Boolean = false) =
        """{"verb":"hydration.rmdir","path":"$path","sweep_id":"$sweepId","recursive":$recursive,"discard_local":$discardLocal}"""

    @Test
    fun `a_busy_refusal_unspends_the_item_and_the_retry_runs_the_delete`() = runTest {
        val env = HydrationTestEnv(recoveryUploadScope = this)
        val gate = CompletableDeferred<Unit>()
        env.syncEngine.setUploadGate(gate)
        env.stateDb.insertUnhydratedEntry("/a.txt", remoteSize = 5)
        env.syncEngine.seedCacheContent("/a.txt", "the bytes")
        assertTrue(env.hydration.openForWrite("conn1", "h1", "/a.txt", env.syncEngine.resolveCachePath("/a.txt")) is OpenResult.Ok)
        val h = handler(env, store())
        val sweepId = beginSealedOne(h, "/a.txt")

        assertEquals("busy", error(h.handle("conn", unlinkWith(sweepId)).trim()), "the upload in flight holds the delete off")
        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals("""{"ok":true}""", h.handle("conn", unlinkWith(sweepId)).trim(), "the retry with the same sweep_id runs, it is not spent:true")
        deleted(env, "/a.txt")
    }

    @Test
    fun `a_rowless_rmdir_that_deleted_a_child_then_hit_busy_unspends_and_the_retry_continues_the_tree`() = runTest {
        // HydrationImpl.rmdirRowless: a recursive rmdir of a folder whose own row is gone unlinks its child rows one
        // by one, so the busy that ends the walk can follow children already deleted. The wording "refused before it
        // deleted anything" does not hold here — the item did not complete, and the un-spend stands all the same.
        val env = HydrationTestEnv(recoveryUploadScope = this)
        env.stateDb.insertUnhydratedEntry("/sub/x1.txt", remoteSize = 5)
        env.stateDb.insertUnhydratedEntry("/sub/x2.txt", remoteSize = 5)
        val gate = CompletableDeferred<Unit>()
        env.syncEngine.setUploadGate(gate)
        env.syncEngine.seedCacheContent("/sub/x2.txt", "the bytes")
        assertTrue(env.hydration.openForWrite("conn1", "h1", "/sub/x2.txt", env.syncEngine.resolveCachePath("/sub/x2.txt")) is OpenResult.Ok)
        advanceUntilIdle()
        val h = handler(env, store())
        // The item declares the flags the delete will carry; a rowless walk needs recursive and discard_local (x2's
        // upload in flight holds unsynced bytes, which discard_local declares deliberate).
        val item = """{"op":"rmdir","path":"/sub","recursive":true,"discard_local":true}"""
        val beginReply = h.handle("conn", """{"verb":"deletes.sweep_begin","count":1,"items_hash":"${hashOf(item)}"}""")
        assertTrue(beginReply.contains("\"ok\":true"), "begin refused: $beginReply")
        val sweepId = Json.parseToJsonElement(beginReply).jsonObject.getValue("sweep_id").jsonPrimitive.content
        assertEquals("""{"ok":true,"sealed":true}""", h.handle("conn", """{"verb":"deletes.sweep_add","sweep_id":"$sweepId","items":[$item]}""").trim())

        assertEquals(
            "busy",
            error(h.handle("conn", rmdirWith(sweepId, "/sub", recursive = true, discardLocal = true)).trim()),
            "the upload in flight for x2 holds the walk off",
        )
        // The walk had already deleted this child when the busy came.
        deleted(env, "/sub/x1.txt")
        untouched(env, "/sub/x2.txt")

        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(
            """{"ok":true}""",
            h.handle("conn", rmdirWith(sweepId, "/sub", recursive = true, discardLocal = true)).trim(),
            "the retry with the same sweep_id continues the tree, it is not spent:true",
        )
        deleted(env, "/sub/x2.txt")
    }

    @Test
    fun `a_not_empty_refusal_unspends_the_item_and_the_retry_runs_the_delete`() = runTest {
        val env = HydrationTestEnv()
        env.stateDb.insertUnhydratedEntry("/sub", remoteSize = 0, isFolder = true)
        env.stateDb.insertUnhydratedEntry("/sub/x.txt", remoteSize = 5)
        val h = handler(env, store())
        val sweepId = beginSealedOne(h, "/sub", op = "rmdir")

        assertEquals("not_empty", error(h.handle("conn", rmdirWith(sweepId, "/sub")).trim()))
        untouched(env, "/sub")
        assertEquals("""{"ok":true}""", h.handle("conn", """{"verb":"hydration.unlink","path":"/sub/x.txt"}""").trim(), "the folder is emptied by an ordinary delete")

        assertEquals("""{"ok":true}""", h.handle("conn", rmdirWith(sweepId, "/sub")).trim(), "the retry with the same sweep_id runs, it is not spent:true")
        deleted(env, "/sub")
    }

    @Test
    fun `a_path_is_folder_refusal_unspends_the_item_and_the_retry_runs_the_delete`() = runTest {
        val env = HydrationTestEnv()
        env.stateDb.insertUnhydratedEntry("/a.txt", remoteSize = 0, isFolder = true)
        val h = handler(env, store())
        val sweepId = beginSealedOne(h, "/a.txt")

        assertEquals("path_is_folder", error(h.handle("conn", unlinkWith(sweepId)).trim()))
        untouched(env, "/a.txt")
        // The folder goes by an ordinary delete and a file takes the name: the approved unlink now has its file.
        assertEquals("""{"ok":true}""", h.handle("conn", """{"verb":"hydration.rmdir","path":"/a.txt"}""").trim())
        env.stateDb.insertUnhydratedEntry("/a.txt", remoteSize = 5)

        assertEquals("""{"ok":true}""", h.handle("conn", unlinkWith(sweepId)).trim(), "the retry with the same sweep_id runs, it is not spent:true")
        deleted(env, "/a.txt")
    }

    @Test
    fun `a_path_is_file_refusal_unspends_the_item_and_the_retry_runs_the_delete`() = runTest {
        val env = HydrationTestEnv()
        env.stateDb.insertUnhydratedEntry("/sub", remoteSize = 5)
        val h = handler(env, store())
        val sweepId = beginSealedOne(h, "/sub", op = "rmdir")

        assertEquals("path_is_file", error(h.handle("conn", rmdirWith(sweepId, "/sub")).trim()))
        untouched(env, "/sub")
        // The file goes by an ordinary delete and a folder takes the name: the approved rmdir now has its folder.
        assertEquals("""{"ok":true}""", h.handle("conn", """{"verb":"hydration.unlink","path":"/sub"}""").trim())
        env.stateDb.insertUnhydratedEntry("/sub", remoteSize = 0, isFolder = true)

        assertEquals("""{"ok":true}""", h.handle("conn", rmdirWith(sweepId, "/sub")).trim(), "the retry with the same sweep_id runs, it is not spent:true")
        deleted(env, "/sub")
    }

    @Test
    fun `a_name_clash_refusal_unspends_the_item_and_the_retry_runs_the_delete`() = runTest {
        // Built from code points so the source stays ASCII: the composed and the decomposed spelling of one name.
        val nfc = "/caf" + String(intArrayOf(0xE9), 0, 1) + ".txt"
        val nfd = "/cafe" + String(intArrayOf(0x301), 0, 1) + ".txt"
        val env = HydrationTestEnv()
        val h = handler(env, store())
        // A create records the composed spelling as the first one a client used for the name.
        assertTrue(h.handle("conn", """{"verb":"hydration.create","path":"$nfc"}""").contains("\"ok\":true"))
        val sweepId = beginSealedOne(h, nfc)

        assertEquals("name_clash", error(h.handle("conn", unlinkWith(sweepId, nfd)).trim()), "the twin spelling is refused before anything is deleted")
        assertEquals(EntryStatus.EXISTS, env.stateDb.statusOf(nfc), "nothing was deleted")

        assertEquals("""{"ok":true}""", h.handle("conn", unlinkWith(sweepId, nfc)).trim(), "the retry by the first spelling, same sweep_id, runs")
        assertEquals(null, env.stateDb.statusOf(nfc), "the never-uploaded file's row is gone")
    }

    @Test
    fun `a_provider_failure_leaves_the_item_spent`() = runTest {
        val env = HydrationTestEnv()
        env.stateDb.insertUnhydratedEntry("/a.txt", remoteSize = 5)
        env.providerForTest.deleteFailure = java.io.IOException("the provider answered 500 (test stand-in)")
        val h = handler(env, store())
        val sweepId = beginSealedOne(h, "/a.txt")

        assertEquals("provider_error", error(h.handle("conn", unlinkWith(sweepId)).trim()))
        env.providerForTest.deleteFailure = null

        assertEquals(
            "sweep_item_not_landed",
            error(h.handle("conn", unlinkWith(sweepId)).trim()),
            "whether the failed provider call deleted anything is unknown: the item stays spent, and its retry is no settled delete",
        )
        untouched(env, "/a.txt")
    }

    @Test
    fun `a_crash_between_the_spend_and_the_delete_leaves_the_item_spent`() = runTest {
        val env = HydrationTestEnv()
        env.stateDb.insertUnhydratedEntry("/a.txt", remoteSize = 5)
        val record = scratch().resolve("deletes.sweep")
        val first = DeleteSweepAuthorizations(record)
        val sweepId = beginSealedOne(handler(env, first), "/a.txt")
        // The spend lands on disk, then the process dies before the delete ran or its refusal could give the item back.
        assertTrue(first.authoriseDelete(facts(), sweepId, marked = false, needsSweep = true) is DeleteSweepAuthorizations.DeleteSweepAuth.Approved)
        val restarted = handler(env, DeleteSweepAuthorizations(record))

        assertEquals(
            "sweep_item_not_landed",
            error(restarted.handle("conn", unlinkWith(sweepId)).trim()),
            "no delete runs twice off one approval, and a delete that never ran is not answered as done",
        )
        untouched(env, "/a.txt")
    }

    @Test
    fun `an_unspent_item_is_owed_again_after_a_restart`() = runTest {
        val env = HydrationTestEnv()
        env.stateDb.insertUnhydratedEntry("/a.txt", remoteSize = 0, isFolder = true)
        val record = scratch().resolve("deletes.sweep")
        val h = handler(env, DeleteSweepAuthorizations(record))
        val sweepId = beginSealedOne(h, "/a.txt")

        assertEquals("path_is_folder", error(h.handle("conn", unlinkWith(sweepId)).trim()))

        val replay = DeleteSweepAuthorizations(record).authoriseDelete(facts(), sweepId, marked = false, needsSweep = true)
        assertTrue(replay is DeleteSweepAuthorizations.DeleteSweepAuth.Approved, "the un-spend is on disk, not only in memory: $replay")
    }

    @Test
    fun `an_unspend_that_cannot_be_written_keeps_the_item_spent_and_says_so`() = runTest {
        val env = HydrationTestEnv()
        env.stateDb.insertUnhydratedEntry("/a.txt", remoteSize = 0, isFolder = true)
        val record = scratch().resolve("deletes.sweep")
        // The fourth seal is the un-spend (the begin, the sealing page and the spend were the first three): it refuses.
        val h = handler(env, storeOver(record, sealer = RefusingProtector(refuseOnCall = 4)))
        val sweepId = beginSealedOne(h, "/a.txt")

        val unspend = Json.parseToJsonElement(h.handle("conn", unlinkWith(sweepId)).trim()).jsonObject
        assertEquals("sweep_unspend_failed", unspend.getValue("error").jsonPrimitive.content)
        assertEquals("path_is_folder", unspend.getValue("refused").jsonPrimitive.content)
        assertEquals(
            Json.parseToJsonElement("""{"ok":false,"error":"path_is_folder"}"""),
            unspend.getValue("reply"),
            "the refusal line this reply replaces rides along, its detail is not lost",
        )
        assertEquals("sweep_item_not_landed", error(h.handle("conn", unlinkWith(sweepId)).trim()), "in memory the item stays spent, as on disk, and did not land")
        assertEquals(
            DeleteSweepAuthorizations.DeleteSweepAuth.Refused("sweep_item_not_landed"),
            storeOver(record).authoriseDelete(facts(), sweepId, marked = false, needsSweep = true),
            "on disk the item stays spent (fail safe), not landed",
        )
    }

    // ── a spent item answers spent:true only when its delete landed (gkrost/unidrive-cli#1356) ──
    // Invariant: `{"ok":true,"spent":true}` tells a client its delete is done, so the engine answers it only for an item
    // whose delete answered ok. A spent item whose delete did not land (a provider failure, a throw, a crash between the
    // spend and the delete, an un-spend that could not be written) is refused `sweep_item_not_landed`, and nothing runs.
    // The provider-failure, crash and un-spend cases are pinned above; these pin the landed mark's own record.

    @Test
    fun `a_landed_mark_that_cannot_be_written_answers_spent_in_process_and_refuses_after_a_restart`() = runTest {
        val env = HydrationTestEnv()
        env.stateDb.insertUnhydratedEntry("/a.txt", remoteSize = 5)
        val record = scratch().resolve("deletes.sweep")
        // The fourth seal is the landed mark (the begin, the sealing page and the spend were the first three): it refuses.
        val h = handler(env, storeOver(record, sealer = RefusingProtector(refuseOnCall = 4)))
        val sweepId = beginSealedOne(h, "/a.txt")

        assertEquals("""{"ok":true}""", h.handle("conn", unlinkWith(sweepId)).trim(), "the delete itself landed; only its mark failed to reach the disk")
        deleted(env, "/a.txt")
        assertEquals("""{"ok":true,"spent":true}""", h.handle("conn", unlinkWith(sweepId)).trim(), "in memory the delete landed")

        assertEquals(
            DeleteSweepAuthorizations.DeleteSweepAuth.Refused("sweep_item_not_landed"),
            storeOver(record).authoriseDelete(facts(), sweepId, marked = false, needsSweep = true),
            "the disk cannot say it landed: after a restart the retry asks for a new approval rather than settle it (fail safe)",
        )
    }

    @Test
    fun `a_new_approval_for_an_item_whose_first_delete_landed_answers_unknown_path`() = runTest {
        val env = HydrationTestEnv()
        env.stateDb.insertUnhydratedEntry("/a.txt", remoteSize = 5)
        val record = scratch().resolve("deletes.sweep")
        val h = handler(env, storeOver(record, sealer = RefusingProtector(refuseOnCall = 4)))
        val first = beginSealedOne(h, "/a.txt")
        assertEquals("""{"ok":true}""", h.handle("conn", unlinkWith(first)).trim(), "the delete itself landed; only its mark failed to reach the disk")

        // A restart: a fresh handler over the record the disk kept. The retry under the first sweep is refused, so the
        // client asks for a new approval; the new sweep's delete of the same path finds no alive row.
        val restarted = handler(env, storeOver(record))
        assertEquals(
            """{"ok":false,"error":"sweep_item_not_landed"}""",
            restarted.handle("conn", unlinkWith(first)).trim(),
            "the old sweep's retry asks: did this delete land? the disk cannot prove it, so nothing runs " +
                "and the client must ask for a new approval",
        )
        val second = beginSealedOne(restarted, "/a.txt")
        assertEquals(
            """{"ok":false,"error":"unknown_path"}""",
            restarted.handle("conn", unlinkWith(second)).trim(),
            "the fresh approval asks a different question: what does its delete find at the path now? " +
                "While the row is still absent it answers unknown_path — the first delete landed after all, " +
                "the delete is done, and the client settles it",
        )
    }

    @Test
    fun `a_stored_record_without_landed_marks_reads_its_spent_items_as_not_landed`() = runTest {
        val env = HydrationTestEnv()
        env.stateDb.insertUnhydratedEntry("/a.txt", remoteSize = 5)
        val record = scratch().resolve("deletes.sweep")
        // A record as an engine before the landed mark wrote it: the same members, without `landed`.
        val h = handler(env, storeOver(record, sealer = WithoutLandedProtector()))
        val sweepId = beginSealedOne(h, "/a.txt")
        assertEquals("""{"ok":true}""", h.handle("conn", unlinkWith(sweepId)).trim())

        assertEquals(
            DeleteSweepAuthorizations.DeleteSweepAuth.Refused("sweep_item_not_landed"),
            storeOver(record).authoriseDelete(facts(), sweepId, marked = false, needsSweep = true),
            "a spent mark with no landed mark proves no delete: the retry asks for a new approval",
        )
    }

    @Test
    fun `a_refused_retry_of_a_spent_item_runs_nothing_and_keeps_the_item_spent`() = runTest {
        val env = HydrationTestEnv()
        env.stateDb.insertUnhydratedEntry("/a.txt", remoteSize = 5)
        env.providerForTest.deleteFailure = java.io.IOException("the provider answered 500 (test stand-in)")
        val h = handler(env, store())
        val sweepId = beginSealedOne(h, "/a.txt")
        assertEquals("provider_error", error(h.handle("conn", unlinkWith(sweepId)).trim()))
        env.providerForTest.deleteFailure = null

        assertEquals("sweep_item_not_landed", error(h.handle("conn", unlinkWith(sweepId)).trim()))
        assertEquals("sweep_item_not_landed", error(h.handle("conn", unlinkWith(sweepId)).trim()), "the refusal does not give the item back: one approval, one attempt")
        untouched(env, "/a.txt")
    }

    @Test
    fun `a_spend_that_cannot_be_written_leaves_the_item_owed_in_memory`() = runTest {
        val env = HydrationTestEnv()
        env.stateDb.insertUnhydratedEntry("/a.txt", remoteSize = 5)
        // The third seal is the spend's persist (the begin and the sealing page were the first two): it refuses once.
        val h = handler(env, storeOver(scratch().resolve("deletes.sweep"), sealer = RefusingProtector(refuseOnCall = 3)))
        val sweepId = beginSealedOne(h, "/a.txt")

        assertEquals("sweep_store_failed", error(h.handle("conn", unlinkWith(sweepId)).trim()), "nothing runs off an unwritten spend")
        untouched(env, "/a.txt")

        assertEquals("""{"ok":true}""", h.handle("conn", unlinkWith(sweepId)).trim(), "the retry in the same process runs, memory matches the disk")
        deleted(env, "/a.txt")
    }

    // ── the released-hold bar follows the sealed sweep (gkrost/unidrive-cli#1330) ──────────────
    // Invariant: while daemon.status shows a sealed sweep's bar, that sweep is live and `remaining` equals the items it
    // can still run (its unspent items); a dropped sweep (cancelled, replaced, mismatched, expired) leaves no bar, and a
    // drop never clears the bar of another sweep. All on one fake clock shared by the store and the bar.

    private class Clock(var now: Long = 1_000_000L)

    private class BarRig(
        val clock: Clock,
        val progress: DeleteSweepProgress,
        val h: HydrationIpcHandler,
    )

    private fun barRig(
        env: HydrationTestEnv,
        sealer: CredentialProtector = CredentialProtectors.sealableAtRestDefault(),
        markedDeleteNeedsSweep: Boolean = true,
    ): BarRig {
        val clock = Clock()
        val progress = DeleteSweepProgress(nowMs = { clock.now })
        val store = DeleteSweepAuthorizations(scratch().resolve("deletes.sweep"), deleteSweep = progress, sealer = sealer, nowMs = { clock.now })
        return BarRig(clock, progress, handler(env, store, markedDeleteNeedsSweep = markedDeleteNeedsSweep, deleteSweep = progress))
    }

    /** Begins and seals a sweep over [items] (item JSON texts) in one page; returns the sweep_id. */
    private suspend fun sealedSweep(h: HydrationIpcHandler, vararg items: String): String {
        val beginReply = h.handle("conn", """{"verb":"deletes.sweep_begin","count":${items.size},"items_hash":"${hashOf(*items)}"}""")
        val sweepId = Json.parseToJsonElement(beginReply).jsonObject.getValue("sweep_id").jsonPrimitive.content
        assertEquals("""{"ok":true,"sealed":true}""", h.handle("conn", """{"verb":"deletes.sweep_add","sweep_id":"$sweepId","items":[${items.joinToString(",")}]}""").trim())
        return sweepId
    }

    private fun assertBar(rig: BarRig, sweepId: String, remaining: Int, why: String) {
        val bar = assertNotNull(rig.progress.snapshot(), why)
        assertEquals(sweepId, bar.sweepId, why)
        assertEquals(remaining, bar.remaining, why)
    }

    @Test
    fun `a_provider_failure_counts_its_item_off_the_released_hold_bar`() = runTest {
        val env = HydrationTestEnv()
        env.stateDb.insertUnhydratedEntry("/a.txt", remoteSize = 5)
        env.stateDb.insertUnhydratedEntry("/b.txt", remoteSize = 5)
        val rig = barRig(env)
        val sweepId = sealedSweep(rig.h, itemJson("/a.txt"), itemJson("/b.txt"))
        env.providerForTest.deleteFailure = java.io.IOException("the provider answered 500 (test stand-in)")

        assertEquals("provider_error", error(rig.h.handle("conn", unlinkWith(sweepId, "/a.txt")).trim()))

        assertBar(rig, sweepId, remaining = 1, why = "the failed item stays spent and can never run again: only /b.txt is left")
    }

    @Test
    fun `a_provider_failure_of_an_rmdir_counts_its_item_off_the_released_hold_bar`() = runTest {
        val env = HydrationTestEnv()
        env.stateDb.insertUnhydratedEntry("/d", remoteSize = 0, isFolder = true)
        env.stateDb.insertUnhydratedEntry("/b.txt", remoteSize = 5)
        val rig = barRig(env)
        val sweepId = sealedSweep(rig.h, itemJson("/d", op = "rmdir"), itemJson("/b.txt"))
        env.providerForTest.deleteFailure = java.io.IOException("the provider answered 500 (test stand-in)")

        assertEquals("provider_error", error(rig.h.handle("conn", rmdirWith(sweepId, "/d")).trim()))

        assertBar(rig, sweepId, remaining = 1, why = "the failed folder delete stays spent and can never run again: only /b.txt is left")
    }

    @Test
    fun `an_unspend_that_cannot_be_written_counts_its_item_off_the_released_hold_bar`() = runTest {
        val env = HydrationTestEnv()
        env.stateDb.insertUnhydratedEntry("/a.txt", remoteSize = 0, isFolder = true)
        env.stateDb.insertUnhydratedEntry("/b.txt", remoteSize = 5)
        // The fourth seal is the un-spend (the begin, the sealing page and the spend were the first three): it refuses.
        val rig = barRig(env, sealer = RefusingProtector(refuseOnCall = 4))
        val sweepId = sealedSweep(rig.h, itemJson("/a.txt"), itemJson("/b.txt"))

        assertEquals("sweep_unspend_failed", error(rig.h.handle("conn", unlinkWith(sweepId, "/a.txt")).trim()))

        assertBar(rig, sweepId, remaining = 1, why = "the item stays spent and can never run again: only /b.txt is left")
    }

    @Test
    fun `a_refusal_that_gave_its_item_back_keeps_it_on_the_released_hold_bar`() = runTest {
        val env = HydrationTestEnv()
        env.stateDb.insertUnhydratedEntry("/a.txt", remoteSize = 0, isFolder = true)
        env.stateDb.insertUnhydratedEntry("/b.txt", remoteSize = 5)
        val rig = barRig(env)
        val sweepId = sealedSweep(rig.h, itemJson("/a.txt"), itemJson("/b.txt"))

        assertEquals("path_is_folder", error(rig.h.handle("conn", unlinkWith(sweepId, "/a.txt")).trim()))

        assertBar(rig, sweepId, remaining = 2, why = "the refused item is owed again: both can still run")
    }

    @Test
    fun `a_cancelled_sweep_takes_its_released_hold_bar_with_it`() = runTest {
        val rig = barRig(HydrationTestEnv())
        val sweepId = sealedSweep(rig.h, itemJson("/a.txt"), itemJson("/b.txt"))
        assertBar(rig, sweepId, remaining = 2, why = "the seal starts the bar")

        assertEquals("""{"ok":true}""", rig.h.handle("conn", """{"verb":"deletes.sweep_cancel","sweep_id":"$sweepId"}""").trim())

        assertEquals(null, rig.progress.snapshot(), "a cancelled sweep can run nothing: no bar")
    }

    @Test
    fun `a_replacing_begin_takes_the_old_sweep_s_released_hold_bar_with_it`() = runTest {
        val rig = barRig(HydrationTestEnv())
        sealedSweep(rig.h, itemJson("/a.txt"), itemJson("/b.txt"))

        val beginReply = rig.h.handle("conn", """{"verb":"deletes.sweep_begin","count":1,"items_hash":"${hashOf(itemJson("/c.txt"))}"}""")

        assertTrue(beginReply.contains("\"ok\":true"), beginReply)
        assertEquals(null, rig.progress.snapshot(), "the begin dropped the old sweep, and the new one has no bar before its seal")
    }

    @Test
    fun `a_page_after_the_seal_takes_the_released_hold_bar_with_it`() = runTest {
        val rig = barRig(HydrationTestEnv())
        val sweepId = sealedSweep(rig.h, itemJson("/a.txt"), itemJson("/b.txt"))

        val reply = rig.h.handle("conn", """{"verb":"deletes.sweep_add","sweep_id":"$sweepId","items":[${itemJson("/a.txt")}]}""")

        assertEquals("sweep_mismatch", error(reply.trim()))
        assertEquals(null, rig.progress.snapshot(), "the mismatch dropped the sealed sweep: no bar")
    }

    @Test
    fun `a_quiet_expired_sweep_takes_its_released_hold_bar_with_it`() = runTest {
        val rig = barRig(HydrationTestEnv())
        val sweepId = sealedSweep(rig.h, itemJson("/a.txt"), itemJson("/b.txt"))
        rig.clock.now += DeleteSweepProgress.SWEEP_QUIET_MS + 1

        assertEquals("sweep_unknown", error(rig.h.handle("conn", unlinkWith(sweepId, "/a.txt")).trim()))

        assertEquals(null, rig.progress.snapshot(), "the expired sweep was dropped: no bar")
    }

    @Test
    fun `a_dropped_sweep_never_clears_another_sweep_s_bar`() = runTest {
        val env = HydrationTestEnv()
        env.stateDb.insertUnhydratedEntry("/c.txt", remoteSize = 5)
        // Under the off policy a client may also drain a marked hold without a sweep: its mark starts a bar of its own.
        val rig = barRig(env, markedDeleteNeedsSweep = false)
        val sweepId = sealedSweep(rig.h, itemJson("/a.txt"), itemJson("/b.txt"))
        assertEquals("""{"ok":true}""", rig.h.handle("conn", """{"verb":"hydration.unlink","path":"/c.txt","sweep_total":5}""").trim())
        val marked = assertNotNull(rig.progress.snapshot())

        assertEquals("""{"ok":true}""", rig.h.handle("conn", """{"verb":"deletes.sweep_cancel","sweep_id":"$sweepId"}""").trim())

        assertEquals(marked, rig.progress.snapshot(), "the cancel drops only the bar its own sweep started")
    }

    @Test
    fun `an_ordinary_marked_delete_with_the_sealed_sweep_s_total_counts_its_own_bar_not_the_sealed_one`() = runTest {
        // gkrost/unidrive-cli#1347: under the off policy an ordinary delete marked with a total EQUAL to a sealed
        // sweep's count must not count off the approved sweep's bar — completions match by sweep_id, and the mark
        // keeps a bar of its own.
        val env = HydrationTestEnv()
        for (path in listOf("/a.txt", "/b.txt", "/c.txt", "/d.txt")) env.stateDb.insertUnhydratedEntry(path, remoteSize = 5)
        val rig = barRig(env, markedDeleteNeedsSweep = false)
        val sweepId = sealedSweep(rig.h, itemJson("/a.txt"), itemJson("/b.txt"))
        assertBar(rig, sweepId, remaining = 2, why = "the seal starts the approved sweep's bar")

        assertEquals(
            """{"ok":true}""",
            rig.h.handle("conn", """{"verb":"hydration.unlink","path":"/c.txt","sweep_total":2}""").trim(),
            "the ordinary delete runs unguarded under the off policy",
        )
        val own = assertNotNull(rig.progress.snapshot(), "the ordinary delete's mark starts a bar of its own")
        assertNotEquals(sweepId, own.sweepId, "an ordinary delete never counts off the approved sweep's bar")
        assertEquals(1, own.remaining, "it counted its own bar, whose total repeats the mark")

        // The sealed sweep's own landing counts by its sweep_id — it does not touch the ordinary hold's bar.
        assertEquals("""{"ok":true}""", rig.h.handle("conn", unlinkWith(sweepId, "/a.txt")).trim())
        val after = assertNotNull(rig.progress.snapshot())
        assertEquals(1, after.remaining, "the approved sweep's landing is not the ordinary hold's")
        assertEquals(own.sweepId, after.sweepId, "the ordinary hold's bar is still the one shown")

        // And the second ordinary marked delete drains that bar, not the sealed sweep's remaining item.
        assertEquals("""{"ok":true}""", rig.h.handle("conn", """{"verb":"hydration.unlink","path":"/d.txt","sweep_total":2}""").trim())
        assertNull(rig.progress.snapshot(), "the ordinary hold is drained: its bar is gone")
    }

    @Test
    fun `an_ordinary_marked_delete_beside_a_resumed_sweep_counts_its_own_bar_and_the_resumed_sweep_counts_by_its_id`() = runTest {
        // gkrost/unidrive-cli#1347 review: the equal-total mark beside a RESUMED bar, not only a freshly sealed one.
        // The restart brings the bar back over the runnable items; the ordinary mark's equal total displaces it (one
        // bar at a time, as the wire shows); the resumed sweep's own landing still counts by its sweep_id and never
        // off the ordinary hold's bar.
        val env = HydrationTestEnv()
        for (path in listOf("/a.txt", "/b.txt", "/c.txt", "/d.txt", "/e.txt")) env.stateDb.insertUnhydratedEntry(path, remoteSize = 5)
        val record = scratch().resolve("deletes.sweep")
        var now = 1_700_000_000_000L
        val first = DeleteSweepAuthorizations(record, nowMs = { now })
        val beginReply = first.beginVerb("""{"count":3,"items_hash":"${hashOf(itemJson("/a.txt"), itemJson("/b.txt"), itemJson("/e.txt"))}"}""")
        val sweepId = Json.parseToJsonElement(beginReply).jsonObject.getValue("sweep_id").jsonPrimitive.content
        assertEquals(
            """{"ok":true,"sealed":true}""",
            first.addVerb("""{"sweep_id":"$sweepId","items":[${itemJson("/a.txt")},${itemJson("/b.txt")},${itemJson("/e.txt")}]}""").trim(),
        )
        // /a.txt is spent and its delete landed: the restart's bar holds only what it can still run (two items).
        val spent = first.authoriseDelete(facts("/a.txt"), sweepId, marked = false, needsSweep = true)
        first.confirmDelete((spent as DeleteSweepAuthorizations.DeleteSweepAuth.Approved).item!!)

        val bar = DeleteSweepProgress(nowMs = { now })
        val resumed = DeleteSweepAuthorizations(record, deleteSweep = bar, nowMs = { now })
        val h = handler(env, resumed, markedDeleteNeedsSweep = false, deleteSweep = bar)
        val resumedBar = assertNotNull(bar.snapshot(), "the resumed sweep's bar comes back over the runnable items")
        assertEquals(sweepId, resumedBar.sweepId)
        assertEquals(2, resumedBar.remaining)

        assertEquals(
            """{"ok":true}""",
            h.handle("conn", """{"verb":"hydration.unlink","path":"/c.txt","sweep_total":2}""").trim(),
            "the ordinary delete with the resumed sweep's total runs unguarded under the off policy",
        )
        val own = assertNotNull(bar.snapshot(), "the ordinary mark's bar is its own")
        assertNotEquals(sweepId, own.sweepId, "an ordinary delete never counts off the resumed sweep's bar")
        assertEquals(1, own.remaining)

        // The resumed sweep's own landing counts by its sweep_id — it does not touch the ordinary hold's bar.
        assertEquals("""{"ok":true}""", h.handle("conn", unlinkWith(sweepId, "/b.txt")).trim())
        val after = assertNotNull(bar.snapshot())
        assertEquals(1, after.remaining, "the resumed sweep's landing is not the ordinary hold's")
        assertEquals(own.sweepId, after.sweepId, "the ordinary hold's bar is still the one shown")

        // And the second ordinary marked delete drains that bar; the resumed sweep's item is spent, its bar stays gone.
        assertEquals("""{"ok":true}""", h.handle("conn", """{"verb":"hydration.unlink","path":"/d.txt","sweep_total":2}""").trim())
        assertNull(bar.snapshot(), "the ordinary hold is drained: no bar returns for the displaced sweep")
    }
}
