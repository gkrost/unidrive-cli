package org.krost.unidrive

import java.time.Instant

/**
 * Where an item's bytes live in the provider's storage, as the provider answered: what a download reads without
 * an extra metadata call. The engine keeps it with the item's row in state.db, so a download after a daemon
 * restart seeds the provider's in-memory hint ([CloudProvider.seedStoredObject]) from the row. Null for an item
 * whose answer named no stored object (an empty file) and for every provider that names none.
 *
 * [updatedAt] is the provider's stamp on every change of the item's row; it orders answers, so an older one never
 * replaces a newer hint. [modifiedRaw] is the modification time as the answer wrote it: the row's write token is
 * built from this string (Internxt: `uuid|<modificationTime>|<size>`, checked against a fresh answer before a
 * replace), so it rides on verbatim. A parsed Instant's toString() drops a zero fraction and would hand the write
 * a token no fresh answer gives, so the first edit would conflict with no remote change.
 *
 * It describes the item whose answer carried it: an item re-pointed at another id (a [CloudItem] copy with a new
 * `id`) drops it rather than seed one id's object under the other.
 */
data class StoredObject(
    /** The stored object's id (Internxt: the bridge `fileId`, what a new upload replaces). */
    val id: String,
    /** The store that holds the bytes (Internxt: the bridge bucket). */
    val bucket: String,
    /** How the stored bytes are encoded; null when the answer named none (Internxt: `encryptVersion`). */
    val encoding: String? = null,
    /** The size the answer named, in bytes. */
    val size: Long,
    /** The modification time the answer named, as the answer wrote it; null when it named none. */
    val modifiedRaw: String? = null,
    /** The provider's stamp for this version of the item's row; null when the answer named none. */
    val updatedAt: Instant? = null,
)
