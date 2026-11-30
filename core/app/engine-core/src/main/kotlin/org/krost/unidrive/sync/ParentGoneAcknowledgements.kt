package org.krost.unidrive.sync

import java.net.URLDecoder
import java.net.URLEncoder

private const val ACK_KEY = "parent_gone_acknowledged"
private val ackLock = Any()

/**
 * gkrost/unidrive-cli#1104: the cloud folders whose gone-ness the user has seen and chose to keep local (`uploads.parent_gone.resolve`
 * with `keep_local`). The set lives in `sync_state` (no schema change, survives a restart) as one line per folder, each percent-encoded
 * so a name can hold anything. The refusals themselves stay; the report leaves these folders out, and a folder seen alive again
 * drops out of the set ([forgetParentGoneAcknowledgement], from the back-offer).
 */
fun StateDatabase.acknowledgedParentGone(): Set<String> = decodeAcknowledgements(getSyncState(ACK_KEY))

/** True when [folder] was not in the set before. */
fun StateDatabase.acknowledgeParentGone(folder: String): Boolean =
    synchronized(ackLock) {
        val now = decodeAcknowledgements(getSyncState(ACK_KEY))
        (folder !in now).also { if (it) setSyncState(ACK_KEY, encodeAcknowledgements(now + folder)) }
    }

/** True when [folder] was in the set. */
fun StateDatabase.forgetParentGoneAcknowledgement(folder: String): Boolean =
    synchronized(ackLock) {
        val now = decodeAcknowledgements(getSyncState(ACK_KEY))
        (folder in now).also { if (it) setSyncState(ACK_KEY, encodeAcknowledgements(now - folder)) }
    }

private fun encodeAcknowledgements(folders: Set<String>): String = folders.sorted().joinToString("\n") { URLEncoder.encode(it, Charsets.UTF_8) }

private fun decodeAcknowledgements(stored: String?): Set<String> =
    stored?.lineSequence()?.filter { it.isNotEmpty() }?.map { URLDecoder.decode(it, Charsets.UTF_8) }?.toSet() ?: emptySet()
