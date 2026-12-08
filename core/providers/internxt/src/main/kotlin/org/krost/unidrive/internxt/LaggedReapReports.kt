package org.krost.unidrive.internxt

import org.krost.unidrive.internxt.model.FolderContentResponse
import org.slf4j.LoggerFactory

/**
 * The report lines of the check against a lagging trash (#1353): a row the sync stream reports live that its folder
 * no longer holds live is delivered as deleted, and that decision used to be silent. One line per reaped row names
 * the stream's answer and the folder view's, and the way the row comes back. Once per row and run, the way the shard
 * hash reports are (archive#940): a poll's rewind window re-delivers a row until the index catches up, so later
 * reports of the same row go to DEBUG. The set of rows reported is bounded, and reaching the bound is said once, so
 * the rows after it are not silently missing from the reports. Size check and add run under one lock.
 */
internal class LaggedReapReports {
    // The lines are the poll's own reporting; they carry the provider's logger.
    private val log = LoggerFactory.getLogger(InternxtProvider::class.java)

    private val reported = HashSet<String>()
    private var capReported = false

    @Volatile
    internal var cap: Int = MAX_REPORTS

    /**
     * Marks [uuid] as reaped in [gone] and reports the decision: the folder view's answer — not held at all, or held
     * only as the tombstone its fields name — beside the stream's live answer, with the row's [name] for the grep.
     */
    fun reaped(
        gone: MutableSet<String>,
        uuid: String,
        name: String?,
        content: FolderContentResponse,
    ) {
        gone += uuid
        val file = content.files.firstOrNull { it.uuid == uuid }
        val child = content.children.firstOrNull { it.uuid == uuid }
        val folderAnswer =
            when {
                file != null -> "its folder holds it as status=${file.status} deleted=${file.deleted} removed=${file.removed}"
                child != null -> "its folder holds it as status=${child.status} deleted=${child.deleted} removed=${child.removed}"
                else -> "its folder does not hold it"
            }
        val message =
            "row {} ({}): the sync stream reports it live; {}; delivered as deleted; " +
                "it returns only when the item changes again or a full gather lists it"
        if (first(uuid)) {
            log.info(message, uuid, name ?: "no name", folderAnswer)
        } else {
            log.debug(message, uuid, name ?: "no name", folderAnswer)
        }
    }

    private fun first(uuid: String): Boolean {
        var capReachedNow = false
        val first =
            synchronized(reported) {
                when {
                    uuid in reported -> false
                    reported.size < cap -> reported.add(uuid)
                    else -> {
                        capReachedNow = !capReported
                        capReported = true
                        false
                    }
                }
            }
        if (capReachedNow) {
            log.info(
                "The lagging-trash check reported {} rows in this run; reports of further reaped rows are logged at DEBUG only",
                cap,
            )
        }
        return first
    }

    companion object {
        // Upper bound of rows remembered here, the bound the shard hash reports keep (archive#940).
        private const val MAX_REPORTS = 4096
    }
}
