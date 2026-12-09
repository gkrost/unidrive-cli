package org.krost.unidrive.hydration

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import org.krost.unidrive.auth.CredentialProtectionException
import org.krost.unidrive.auth.CredentialProtector
import org.krost.unidrive.auth.CredentialProtectors
import org.krost.unidrive.io.LogPath
import org.krost.unidrive.io.OwnerOnlyAtomicWrite
import org.krost.unidrive.ipc.ErrorReply
import org.krost.unidrive.ipc.OkReply
import org.krost.unidrive.ipc.SweepAddedReply
import org.krost.unidrive.ipc.SweepBeganReply
import org.krost.unidrive.ipc.SweepUnspendFailedReply
import org.slf4j.LoggerFactory
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID

/**
 * The held-delete sweep token (gkrost/unidrive-cli#798, design 4a of the presence-destructive verbs): the authorisation
 * a presence proof buys for a release of the client's delete hold. The client shows the user the exact list of deletes,
 * gets a proof (`presence.challenge`, the prompt) and sends
 *
 * - `deletes.sweep_begin {count, items_hash}` — GUARDED (`IpcAuth.PRESENCE_DESTRUCTIVE_VERBS`): the proof binds the
 *   count and the hash of the item list. Replies `{"ok":true,"sweep_id":"…"}`; a new begin drops the previous sweep.
 * - `deletes.sweep_add {sweep_id, items:[…]}` — the list follows in pages (the 64 KiB request cap). Each item is
 *   `{"op":"unlink"|"rmdir","path":"/a"[,"recursive":…[,"discard_local":…]][,"permanent":…]}`; unknown members are
 *   allowed (the hash binds them). When `count` items have arrived, the daemon hashes their canonical text (one
 *   [canonical] line per item, each terminated by `\n`) against `items_hash`: a match seals the sweep
 *   (`{"ok":true,"sealed":true}`), a mismatch answers `sweep_mismatch` and drops it. A page before that answers
 *   `{"ok":true,"sealed":false,"received":N}`.
 * - `deletes.sweep_cancel {sweep_id}` — drops the sweep (it can only reduce deleting).
 * - every `hydration.unlink` / `hydration.rmdir` may carry `sweep_id`: the engine runs it only when a sealed sweep
 *   holds an unspent item that matches op, path and every flag exactly (`sweep_item_unknown` otherwise), and a spent
 *   item answers `{"ok":true,"spent":true}` without running the delete again (a new file at that path must not go) —
 *   only when its delete landed ok; a spent item whose delete did not is refused `sweep_item_not_landed`
 *   (gkrost/unidrive-cli#1356: the client must not settle a delete that never ran, it asks for a new approval).
 *   Under `[general] require_presence = "destructive"` a delete marked `sweep_total` without a `sweep_id` is refused
 *   `sweep_required` (fail closed); an ordinary (unmarked) delete stays unguarded — the recorded limit of the design.
 *
 * The sweep is an authorisation that outlives the process (owner decision Q7): its stored form is [FILE], an
 * owner-only file in the profile folder beside the IPC tokens, written only through [sealer] — the same at-rest
 * sealing the credential files get ([CredentialProtectors.sealableAtRestDefault]: the vault-key seal over the
 * platform store, the owner-only file where a host has none). A daemon restart reloads it and resumes without a
 * second prompt; the quiet expiry ([DeleteSweepProgress.SWEEP_QUIET_MS] of no landed delete) still applies, and the
 * `last_activity_ms` it is measured from is part of the stored record. A resumed sealed sweep restarts its bar over
 * the items it can still run (gkrost/unidrive-cli#1347). One sweep at a time, in memory and on disk.
 * Honest limit, as the design records: an unmarked recursive `rmdir` has no ceiling under `destructive` — this
 * guards the approved release, not a stolen token.
 */
@Suppress("TooManyFunctions") // the sweep's whole life (begin, pages, seal, gate, give-back, bar) in one place, #1330
class DeleteSweepAuthorizations(
    private val file: Path,
    // The released-hold progress the status reports: a sealed sweep starts it with the begin's sweep_id and count.
    private val deleteSweep: DeleteSweepProgress? = null,
    // The at-rest seal of the stored record; the id is the file's own path, as for the credential files.
    private val sealer: CredentialProtector = CredentialProtectors.sealableAtRestDefault(),
    // A seam, so a test (and the contract corpus) can pin the ids the daemon issues.
    private val newSweepId: () -> String = { UUID.randomUUID().toString() },
    // The quiet-expiry clock (wall time: the window outlives the process).
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    /** One approved delete of the item list, flags materialised exactly as the engine will run them. */
    class SweepItem(
        val op: String,
        val path: String,
        val recursive: Boolean,
        val discardLocal: Boolean,
        val permanent: Boolean,
        var spent: Boolean,
        // gkrost/unidrive-cli#1356: the delete of a spent item answered ok. Only then is a retry answered spent:true.
        var landed: Boolean = false,
    ) {
        fun matches(
            op: String,
            path: String,
            recursive: Boolean,
            discardLocal: Boolean,
            permanent: Boolean,
        ): Boolean = this.op == op && this.path == path && this.recursive == recursive && this.discardLocal == discardLocal && this.permanent == permanent
    }

    /** The delete as the request will run it: the verb, the path and every flag, exactly what an approved item must match. */
    data class DeleteFacts(
        val op: String,
        val path: String,
        val recursive: Boolean,
        val discardLocal: Boolean,
        val permanent: Boolean,
    )

    /** What a guarded delete may do after the sweep check: run the delete ([Approved]), answer `spent:true` ([SpentAlready]), or the refusal. */
    sealed interface DeleteSweepAuth {
        /** Run the delete; [item] is the approved sweep item to confirm when the delete lands ok (null: no sweep is involved). */
        data class Approved(
            val item: SweepItem?,
        ) : DeleteSweepAuth

        /** The approved item was already spent and its delete landed: the delete must not run again. */
        data object SpentAlready : DeleteSweepAuth

        data class Refused(
            val token: String,
        ) : DeleteSweepAuth
    }

    /** The live sweep: the count and hash its proof bound, the items that arrived (as sent, and materialised), and the quiet-expiry stamp. */
    private class Sweep(
        val sweepId: String,
        val count: Int,
        val itemsHash: String,
        // The items as the client sent them (the hash's text), and the same items materialised for the match.
        val raw: MutableList<JsonElement>,
        val items: MutableList<SweepItem>,
        var sealed: Boolean,
        var lastActivityMs: Long,
    )

    private var sweep: Sweep? = load()?.also { resumed ->
        // gkrost/unidrive-cli#1347: a resumed sealed sweep restarts its released-hold bar over the items it can still
        // run — its spent items answer spent:true or sweep_item_not_landed and never run again. A sweep the deletes
        // had already stopped reaching (its stored quiet window is up) is not live: it starts no bar. The bar keeps the
        // stored quiet stamp, so it ends when the sweep does, not a fresh window after the restart.
        if (resumed.sealed && nowMs() - resumed.lastActivityMs <= DeleteSweepProgress.SWEEP_QUIET_MS) {
            deleteSweep?.beginSealed(resumed.sweepId, resumed.items.count { !it.spent }, lastActivityAtMs = resumed.lastActivityMs)
        }
    }

    // ---- the verbs ----

    /** `deletes.sweep_begin` (the presence proof was checked by the gate before this): opens a draft over the item list's count and hash. */
    @Synchronized
    fun beginVerb(jsonRequest: String): String {
        val body = parseObject(jsonRequest) ?: return errorReply(INVALID_COUNT)
        // The same cap the mark applies and load() enforces: a larger count would open a sweep whose record no restart takes.
        val count = body.countOf("count")?.takeIf { it in 1..DeleteSweepProgress.SWEEP_TOTAL_MAX } ?: return errorReply(INVALID_COUNT)
        val itemsHash = body.stringOf("items_hash")?.takeIf { decodeHash(it) != null } ?: return errorReply(INVALID_ITEMS_HASH)
        return try {
            beginLocked(count, itemsHash)
            SweepBeganReply(sweepId = sweep?.sweepId.orEmpty()).encode()
        } catch (_: SweepStoreUnavailable) {
            errorReply(SWEEP_STORE_FAILED)
        }
    }

    /** `deletes.sweep_add`: one page of the item list; the page that completes it checks the hash and seals the sweep. */
    @Synchronized
    fun addVerb(jsonRequest: String): String {
        val body = parseObject(jsonRequest) ?: return errorReply(INVALID_ITEMS)
        val sweepId = body.stringOf("sweep_id") ?: return errorReply(MISSING_SWEEP_ID)
        val current = live(sweepId) ?: return errorReply(SWEEP_UNKNOWN)
        if (current.sealed) {
            dropLocked()
            return errorReply(SWEEP_MISMATCH)
        }
        val parsed = body.items() ?: return errorReply(INVALID_ITEMS)
        if (current.raw.size + parsed.size > current.count) return dropAndReply(SWEEP_MISMATCH)
        current.raw += parsed.map { it.first }
        current.items += parsed.map { it.second }
        current.lastActivityMs = nowMs()
        if (current.items.size < current.count) {
            try {
                persistLocked()
            } catch (e: SweepStoreUnavailable) {
                log.warn("deletes.sweep: the page of {} cannot be written: {}", current.sweepId, e.cause?.javaClass?.simpleName)
                log.debug("deletes.sweep: the page of {} cannot be written: {}", current.sweepId, e.cause)
                return dropAndReply(SWEEP_STORE_FAILED)
            }
            return SweepAddedReply(sealed = false, received = current.items.size).encode()
        }
        // The list is complete: its hash over the items AS SENT must be the one the proof bound, or the sweep is dropped.
        if (itemsHashOf(current.raw) != current.itemsHash) return dropAndReply(SWEEP_MISMATCH)
        current.sealed = true
        try {
            persistLocked()
        } catch (e: SweepStoreUnavailable) {
            // The sealed sweep must not stay live in memory over a record that says sealed=false on disk.
            log.warn("deletes.sweep: the sealed record of {} cannot be written: {}", current.sweepId, e.cause?.javaClass?.simpleName)
            log.debug("deletes.sweep: the sealed record of {} cannot be written: {}", current.sweepId, e.cause)
            return dropAndReply(SWEEP_STORE_FAILED)
        }
        deleteSweep?.beginSealed(current.sweepId, current.count)
        return SweepAddedReply(sealed = true).encode()
    }

    /** `deletes.sweep_cancel`: drops the sweep; a sweep that is already gone (never was, expired, a restart) is `sweep_unknown`. */
    @Synchronized
    fun cancelVerb(jsonRequest: String): String {
        val body = parseObject(jsonRequest) ?: return errorReply(MISSING_SWEEP_ID)
        val sweepId = body.stringOf("sweep_id") ?: return errorReply(MISSING_SWEEP_ID)
        if (live(sweepId) == null) return errorReply(SWEEP_UNKNOWN)
        dropLocked()
        return OkReply().encode()
    }

    // ---- the delete gate ----

    /**
     * The sweep check of one `hydration.unlink` / `hydration.rmdir`, after its path and flags are read, before anything
     * is deleted. [sweepId] null and !marked: no sweep is involved ([DeleteSweepAuth.Approved] with a null item). The
     * flags are the ones the request will run with: an approval for trashing never covers `permanent` or `discard_local`.
     */
    @Synchronized
    fun authoriseDelete(
        delete: DeleteFacts,
        sweepId: String?,
        marked: Boolean,
        needsSweep: Boolean,
    ): DeleteSweepAuth {
        if (sweepId == null) {
            // A marked delete without a sweep_id fails closed under the destructive policy; unmarked deletes are unguarded.
            return if (needsSweep && marked) DeleteSweepAuth.Refused(SWEEP_REQUIRED) else DeleteSweepAuth.Approved(null)
        }
        val current = live(sweepId) ?: return DeleteSweepAuth.Refused(SWEEP_UNKNOWN)
        if (!current.sealed) return DeleteSweepAuth.Refused(SWEEP_NOT_SEALED)
        val item =
            current.items.firstOrNull { it.matches(delete.op, delete.path, delete.recursive, delete.discardLocal, delete.permanent) }
                ?: return DeleteSweepAuth.Refused(SWEEP_ITEM_UNKNOWN)
        // A spent item never runs again; spent:true says the delete is done, so it answers only for one that landed.
        if (item.spent) return if (item.landed) DeleteSweepAuth.SpentAlready else DeleteSweepAuth.Refused(SWEEP_ITEM_NOT_LANDED)
        // The spend goes to disk BEFORE the delete runs: a write that fails refuses the delete (nothing runs off an
        // unwritten spend, the client retries), and a delete that then fails at the provider leaves its item spent — the
        // safe direction; a refusal whose delete did not complete gives it back ([refused], gkrost/unidrive-cli#1330).
        item.spent = true
        if (!tryPersist(current)) {
            // The disk still says owed: so must memory, or the documented retry answers spent:true and deletes nothing.
            item.spent = false
            return DeleteSweepAuth.Refused(SWEEP_STORE_FAILED)
        }
        return DeleteSweepAuth.Approved(item)
    }

    /**
     * gkrost/unidrive-cli#1330: the approved delete was refused — the delete did not complete and a retry continues it
     * (`busy`, `not_empty`, `path_is_folder`, `path_is_file`, `name_clash`; [token]). One path of `busy` has already
     * deleted: a recursive rmdir whose folder row is gone unlinks its child rows one by one and answers busy at the
     * first busy one (HydrationImpl.rmdirRowless), so "deleted nothing" does not hold there — the un-spend is the
     * design's step-4 behaviour all the same, and the retry continues the tree. The item is owed again, and the
     * un-spend goes to disk before [refusal] is answered, so a retry with the same `sweep_id` runs the delete, after a
     * restart too. A provider failure never comes here: whether it deleted is unknown, so its item stays spent. An
     * un-spend that cannot be written keeps the item spent, in memory as on disk (fail safe), and answers
     * `sweep_unspend_failed` carrying [refusal] itself. A sweep dropped or replaced while the delete ran has nothing to
     * give back: the refusal stands.
     */
    @Synchronized
    fun refused(
        auth: DeleteSweepAuth,
        token: String,
        refusal: String,
    ): String {
        val item = (auth as? DeleteSweepAuth.Approved)?.item ?: return refusal
        val current = sweep?.takeIf { s -> s.items.any { it === item } } ?: return refusal
        item.spent = false
        if (tryPersist(current)) return refusal
        item.spent = true
        // Spent without landing: it can never run again, so the released-hold bar counts it off (by sweep_id, #1347).
        deleteSweep?.completed(current.sweepId, landed = false)
        return SweepUnspendFailedReply(refused = token, reply = Json.parseToJsonElement(refusal).jsonObject).encode()
    }

    /**
     * gkrost/unidrive-cli#1330: the approved delete failed (a provider failure: whether it deleted is unknown), so its
     * item stays spent and can never run again under this sweep: the released-hold bar counts it off. Nothing landed,
     * so neither quiet window restarts.
     */
    @Synchronized
    fun failed(auth: DeleteSweepAuth) {
        val item = (auth as? DeleteSweepAuth.Approved)?.item ?: return
        val current = sweep?.takeIf { s -> s.items.any { it === item } } ?: return
        deleteSweep?.completed(current.sweepId, landed = false)
    }

    /**
     * The approved delete of [item] landed ok: its spend was already persisted in [authoriseDelete] before the delete
     * ran, so the item is marked landed, the sweep's quiet window restarts, and the released-hold progress counts one
     * item off. A failed persist keeps the in-memory marks (a retry in this process answers spent:true) and only logs;
     * after a restart the disk does not say landed, so the retry is refused `sweep_item_not_landed` (fail safe). A
     * sweep dropped or replaced while the delete ran has nothing to count: the landing is not the current sweep's, so
     * it neither counts off that sweep's bar nor restarts its quiet window (gkrost/unidrive-cli#1347).
     */
    @Synchronized
    fun confirmDelete(item: SweepItem) {
        val current = sweep?.takeIf { s -> s.items.any { it === item } } ?: return
        item.landed = true
        current.lastActivityMs = nowMs()
        tryPersist(current)
        deleteSweep?.completed(current.sweepId)
    }

    // ---- state ----

    private fun beginLocked(
        count: Int,
        itemsHash: String,
    ) {
        sweep?.let(::dropBar)
        sweep = Sweep(newSweepId(), count, itemsHash, mutableListOf(), mutableListOf(), sealed = false, lastActivityMs = nowMs())
        try {
            persistLocked()
        } catch (e: SweepStoreUnavailable) {
            // The authorisation must not exist in memory alone: fail the begin, the client retries.
            sweep = null
            throw e
        }
    }

    /** The stored record of [current], best effort; a failure is logged (the in-memory state stands). */
    private fun tryPersist(current: Sweep): Boolean =
        try {
            persistLocked()
            true
        } catch (e: SweepStoreUnavailable) {
            log.warn("deletes.sweep: the record of {} cannot be written: {}", current.sweepId, e.cause?.javaClass?.simpleName)
            log.debug("deletes.sweep: the record of {} cannot be written: {}", current.sweepId, e.cause)
            false
        }

    /** [sweep] if it is the named one and not quiet-expired; an expired sweep is dropped on the spot. */
    private fun live(sweepId: String): Sweep? {
        val current = sweep ?: return null
        if (current.sweepId != sweepId) return null
        if (nowMs() - current.lastActivityMs > DeleteSweepProgress.SWEEP_QUIET_MS) {
            dropLocked()
            return null
        }
        return current
    }

    private fun dropLocked() {
        sweep?.let(::dropBar)
        sweep = null
        runCatching { Files.deleteIfExists(file) }.onFailure {
            log.warn("deletes.sweep: the stored sweep cannot be removed: {}", it.javaClass.simpleName)
            log.debug("deletes.sweep: the stored sweep cannot be removed: {}", it.message)
        }
    }

    // gkrost/unidrive-cli#1330: a dropped sealed sweep can run nothing: the released-hold bar its seal started goes with it.
    private fun dropBar(dropped: Sweep) {
        if (dropped.sealed) deleteSweep?.dropped(dropped.sweepId)
    }

    private fun dropAndReply(token: String): String {
        dropLocked()
        return errorReply(token)
    }

    /**
     * The stored record, sealed; never a plain write, whatever the host's protector answers. A seal the protector
     * refuses ([CredentialProtectionException], the vault locked or the backend down) and a write that fails are the
     * same failure to the callers: [SweepStoreUnavailable]; the reference [CredentialProtector.protect] added is
     * discarded when the write after it fails (the keyring must not keep a revision for a record that never landed).
     */
    @Throws(SweepStoreUnavailable::class)
    private fun persistLocked() {
        val current = sweep ?: return
        val record =
            JsonObject(
                linkedMapOf(
                    "count" to JsonPrimitive(current.count),
                    "items" to JsonArray(current.raw),
                    "items_hash" to JsonPrimitive(current.itemsHash),
                    "last_activity_ms" to JsonPrimitive(current.lastActivityMs),
                    "sealed" to JsonPrimitive(current.sealed),
                    "landed" to JsonArray(current.items.map { JsonPrimitive(it.landed) }),
                    "spent" to JsonArray(current.items.map { JsonPrimitive(it.spent) }),
                    "sweep_id" to JsonPrimitive(current.sweepId),
                    "version" to JsonPrimitive(1),
                ),
            )
        val stored =
            try {
                sealer.protect(file.toString(), record.toString())
            } catch (e: CredentialProtectionException) {
                throw SweepStoreUnavailable(e)
            }
        try {
            OwnerOnlyAtomicWrite.replace(file, (stored + "\n").toByteArray(StandardCharsets.UTF_8))
        } catch (e: java.io.IOException) {
            runCatching { sealer.discard(file.toString(), stored) }
                .onFailure { d ->
                    log.warn("deletes.sweep: the superseded reference of {} cannot be discarded: {}", current.sweepId, d.javaClass.simpleName)
                    log.debug("deletes.sweep: the superseded reference of {} cannot be discarded: {}", current.sweepId, d.message)
                }
            throw SweepStoreUnavailable(e)
        }
    }

    // The stored-sweep WARN lines of [load] and [dropLocked]: at WARN the sweep file is named only as its `LogPath`
    // hash (#1161), the clear path and the detail stay at DEBUG beside it. [detail] rides on both lines; a null one
    // fills no placeholder.
    private fun sweepStoreWarn(
        template: String,
        detail: Any? = null,
    ) {
        log.warn(template, LogPath.of(file), detail)
        log.debug(template, file, detail)
    }

    /** The sweep of the stored record, or null (no file, an unreadable one, a record this engine cannot trust). */
    private fun load(): Sweep? {
        if (!Files.exists(file)) return null
        val stored =
            try {
                Files.readString(file, StandardCharsets.UTF_8).trim()
            } catch (_: java.io.IOException) {
                sweepStoreWarn("deletes.sweep: {} cannot be read; no sweep is resumed")
                return null
            }
        val record =
            try {
                sealer.decode(file.toString(), stored).plaintext
            } catch (e: CredentialProtectionException) {
                // Sealed under the vault key with the vault locked (or a damaged file): no sweep is resumed, fail closed.
                sweepStoreWarn("deletes.sweep: {} does not open ({}); no sweep is resumed", e.javaClass.simpleName)
                return null
            }
        val body = (runCatching { Json.parseToJsonElement(record) }.getOrNull() as? JsonObject) ?: return null.also { sweepStoreWarn("deletes.sweep: {} holds no record") }
        if ((body["version"] as? JsonPrimitive)?.let { !it.isString && it.content == "1" } != true) return null.also { sweepStoreWarn("deletes.sweep: {} holds an unknown record version") }
        val sweepId = body.stringOf("sweep_id") ?: return null.also { sweepStoreWarn("deletes.sweep: {} holds no sweep id") }
        val count = body.countOf("count")?.takeIf { it in 1..DeleteSweepProgress.SWEEP_TOTAL_MAX } ?: return null.also { sweepStoreWarn("deletes.sweep: {} holds no usable count") }
        val itemsHash = body.stringOf("items_hash")?.takeIf { decodeHash(it) != null } ?: return null.also { sweepStoreWarn("deletes.sweep: {} holds no usable items hash") }
        val lastActivityMs = (body["last_activity_ms"] as? JsonPrimitive)?.content?.toLongOrNull() ?: 0L
        val spent = (body["spent"] as? JsonArray)?.map { (it as? JsonPrimitive)?.booleanOrNull == true }
        val parsed = body.items() ?: return null.also { sweepStoreWarn("deletes.sweep: {} holds no usable items") }
        if (parsed.size > count) return null.also { sweepStoreWarn("deletes.sweep: {} holds more items than its count") }
        if (spent != null && spent.size != parsed.size) return null.also { sweepStoreWarn("deletes.sweep: {} holds a spent array of another length") }
        val loaded = Sweep(sweepId, count, itemsHash, parsed.map { it.first }.toMutableList(), parsed.map { it.second }.toMutableList(), sealed = body.boolOf("sealed"), lastActivityMs = lastActivityMs)
        spent?.forEachIndexed { i, s -> loaded.items[i].spent = s }
        if (!loaded.takeLanded(body["landed"] as? JsonArray)) return null.also { sweepStoreWarn("deletes.sweep: {} holds a landed array of another length") }
        if (loaded.sealed && itemsHashOf(loaded.raw) != itemsHash) return null.also { sweepStoreWarn("deletes.sweep: {} fails its own items hash") }
        return loaded
    }

    // The stored landed marks onto the loaded items (after their spent marks); false when they are not one per item. Absent
    // in an older engine's record: its spent items read as not landed, so a retry asks for a new approval.
    private fun Sweep.takeLanded(landed: JsonArray?): Boolean {
        if (landed == null) return true
        if (landed.size != items.size) return false
        landed.forEachIndexed { i, mark -> items[i].landed = (mark as? JsonPrimitive)?.booleanOrNull == true && items[i].spent }
        return true
    }

    /** A begin whose record cannot be written: the sweep does not exist, and the verb answers `sweep_store_failed`. */
    private class SweepStoreUnavailable(
        cause: Throwable,
    ) : RuntimeException(cause)

    companion object {
        private val log = LoggerFactory.getLogger(DeleteSweepAuthorizations::class.java)

        const val BEGIN: String = "deletes.sweep_begin"
        const val ADD: String = "deletes.sweep_add"
        const val CANCEL: String = "deletes.sweep_cancel"
        const val OP_UNLINK: String = "unlink"
        const val OP_RMDIR: String = "rmdir"

        /** The stored sweep of the profile folder, beside the IPC tokens and the presence anchor. */
        const val FILE: String = "deletes.sweep"

        const val MISSING_SWEEP_ID: String = "missing_sweep_id"
        const val SWEEP_UNKNOWN: String = "sweep_unknown"
        const val SWEEP_NOT_SEALED: String = "sweep_not_sealed"
        const val SWEEP_ITEM_UNKNOWN: String = "sweep_item_unknown"
        const val SWEEP_ITEM_NOT_LANDED: String = "sweep_item_not_landed"
        const val SWEEP_REQUIRED: String = "sweep_required"
        const val SWEEP_MISMATCH: String = "sweep_mismatch"
        const val INVALID_ITEMS: String = "invalid_items"
        const val INVALID_COUNT: String = "invalid_count"
        const val INVALID_ITEMS_HASH: String = "invalid_items_hash"
        const val SWEEP_STORE_FAILED: String = "sweep_store_failed"

        private fun errorReply(token: String): String = ErrorReply(error = token).encode()

        private val BOOLEAN_FLAGS = listOf("recursive", "discard_local", "permanent")

        /**
         * The canonical text of [element]: no whitespace, object members sorted by name (UTF-16 code units, as RFC 8785),
         * numbers as their literal — the text [itemsHashOf] hashes, one line per item.
         */
        internal fun canonical(element: JsonElement): String =
            when (element) {
                is JsonObject -> element.entries.sortedBy { it.key }.joinToString(",", "{", "}") { (k, v) -> "${JsonPrimitive(k)}:${canonical(v)}" }
                is JsonArray -> element.joinToString(",", "[", "]") { canonical(it) }
                JsonNull -> "null"
                is JsonPrimitive -> element.toString()
            }

        /** The hash `sweep_begin` binds: SHA-256 over one canonical line per item AS THE CLIENT SENT IT, each terminated by `\n`, base64url (unpadded). */
        internal fun itemsHashOf(items: List<JsonElement>): String {
            val text = items.joinToString("") { canonical(it) + "\n" }
            return encode(MessageDigest.getInstance("SHA-256").digest(text.toByteArray(StandardCharsets.UTF_8)))
        }

        private fun encode(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

        // base64url's alphabet: ASCII letters and digits, plus '-' and '_'.
        private fun isHashChar(c: Char): Boolean = (c.isLetterOrDigit() && c.code < 128) || c == '-' || c == '_'


        /** The bytes of an unpadded base64url text, or null unless [text] is exactly the encoding of them. */
        private fun decodeHash(text: String): ByteArray? {
            if (text.isEmpty() || text.length > 512) return null
            if (text.any { !isHashChar(it) }) return null
            val bytes = runCatching { Base64.getUrlDecoder().decode(text) }.getOrNull() ?: return null
            return bytes.takeIf { encode(it) == text }
        }

        // The members a stored or arriving item may carry; unknown members stay (the hash binds them), unknown types refuse.
        private fun JsonObject.stringOf(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

        private fun JsonObject.boolOf(key: String): Boolean = (this[key] as? JsonPrimitive)?.booleanOrNull == true

        // A whole-number member (digits only, as the request parser counts); null when absent or not one.
        private fun JsonObject.countOf(key: String): Int? {
            val digits = (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.content ?: return null
            if (digits.isEmpty() || digits.length > 10 || !digits.all { it in '0'..'9' }) return null
            return digits.toIntOrNull()?.takeIf { it >= 0 }
        }

        /** The item objects of the `items` member, as sent and materialised; null when it is not an array of well-formed items. */
        private fun JsonObject.items(): List<Pair<JsonElement, SweepItem>>? {
            val array = (this["items"] as? JsonArray) ?: return null
            val items = mutableListOf<Pair<JsonElement, SweepItem>>()
            for (entry in array) {
                val obj = entry as? JsonObject ?: return null
                val op = obj.stringOf("op")?.takeIf { it == OP_UNLINK || it == OP_RMDIR } ?: return null
                val path = obj.stringOf("path")?.takeIf(::validPath) ?: return null
                // A flag that is present but not a boolean refuses the list: the hash binds what was sent, the match runs what was meant.
                for (flag in BOOLEAN_FLAGS) {
                    if (obj[flag] != null && (obj[flag] as? JsonPrimitive)?.booleanOrNull == null) return null
                }
                items += entry to SweepItem(op, path, obj.boolOf("recursive"), obj.boolOf("discard_local"), obj.boolOf("permanent"), spent = false)
            }
            return items
        }

    }
}

private fun parseObject(line: String): JsonObject? = runCatching { Json.parseToJsonElement(line) as? JsonObject }.getOrNull()

/** The same rule the hydration verbs apply to a path (HydrationIpcHandler.requireLogicalPath): an approved list holds only paths a delete could name. */
private fun validPath(path: String): Boolean {
    val segments = path.split('/')
    for ((i, segment) in segments.withIndex()) {
        val emptyInside = segment.isEmpty() && i != 0 && i != segments.lastIndex
        if (emptyInside || segment == "." || segment == "..") return false
        // The longest name NTFS and the common Linux file systems hold (HydrationIpcHandler.MAX_SEGMENT_UTF16_UNITS).
        if (segment.length > 255 || segment.any { it < ' ' }) return false
    }
    return true
}
