package org.krost.unidrive.telemetry

/** What a logical transfer did to the cloud item; the wire value is what `telemetry.db` stores. */
enum class TransferDirection(
    val wire: String,
) {
    UPLOAD("upload"),
    DOWNLOAD("download"),
    DELETE("delete"),
    RENAME("rename"),
    MKDIR("mkdir"),
    OTHER("other"),
    ;

    companion object {
        /** The direction of an [org.krost.unidrive.engine.AuditSink] action verb (`Upload`, `Move`, ...). */
        fun ofAction(action: String): TransferDirection =
            when (action.lowercase()) {
                "upload" -> UPLOAD
                "download", "hydrate" -> DOWNLOAD
                "delete", "unlink" -> DELETE
                "move", "rename" -> RENAME
                "createremotefolder", "mkdir" -> MKDIR
                else -> OTHER
            }

        fun ofWire(wire: String): TransferDirection = entries.firstOrNull { it.wire == wire } ?: OTHER
    }
}

/**
 * How a logical transfer ended. [RUNNING] is a row that was started and not finished yet; the next
 * open of the store turns every such row into [INTERRUPTED], so a crash is never read as a success.
 * [INTERRUPTED] also ends a transfer that was cancelled, or aborted by a pause: it neither failed nor finished.
 * [CONFLICT] is an upload the cloud refused because its copy changed since the version the write started from.
 */
enum class TransferResult(
    val wire: String,
) {
    RUNNING("running"),
    SUCCESS("success"),
    FAILED("failed"),
    SKIPPED("skipped"),
    CONFLICT("conflict"),
    INTERRUPTED("interrupted"),
    ;

    companion object {
        fun ofWire(wire: String): TransferResult = entries.firstOrNull { it.wire == wire } ?: INTERRUPTED
    }
}

/**
 * One logical transfer as the user sees it (not one request attempt). The three instants are wall
 * clock milliseconds: [queuedAt] the operation was handed to the transfer machinery, [startedAt] a
 * transfer permit was acquired, [finishedAt] it ended. [queueWaitMs] and [transferMs] are measured on
 * a monotonic clock and are never one duration. A value that was not measured is null, never 0.
 *
 * [attempts] counts the attempts made. [maxAttempts] is how many the daemon makes at most (an upload; null for every other
 * direction). [nextTryAtMs] (wall clock) is set only while the row waits in a retry backoff: [result] is [TransferResult.RUNNING],
 * [attempts] failed attempts are on record, and the next one starts at that instant. Every other row has it null.
 */
data class TransferRow(
    val operationId: String,
    val profile: String,
    val direction: TransferDirection,
    val path: String,
    val queuedAt: Long,
    val startedAt: Long? = null,
    val finishedAt: Long? = null,
    val queueWaitMs: Long? = null,
    val transferMs: Long? = null,
    val bytesTotal: Long? = null,
    val bytesDone: Long? = null,
    val result: TransferResult = TransferResult.RUNNING,
    val errorClass: String? = null,
    val errorMessage: String? = null,
    val attempts: Int? = null,
    val oldHash: String? = null,
    val newHash: String? = null,
    val maxAttempts: Int? = null,
    val nextTryAtMs: Long? = null,
    /** Who reported the row (gkrost/unidrive-cli#848, `history.report`): null for a row the engine wrote itself. */
    val source: String? = null,
    /** What the reporting host did (a short token); null with [source]. */
    val operation: String? = null,
    /** How many items a reported row stands for (gkrost/unidrive-cli#954, `history.report` `count`); null when not reported. */
    val reportCount: Int? = null,
    /** A sample of up to [MAX_REPORT_FIRST_PATHS] of those items' paths, stored as reported (not sanitised); null when not reported. */
    val reportFirstPaths: List<String>? = null,
    /** The token of the space refusal that ended the row (gkrost/unidrive-cli#1091: `remote_space` or `local_space`); null for any other row. */
    val spaceReason: String? = null,
)

/** The most paths a `history.report` row carries in `first_paths` (gkrost/unidrive-cli#954). */
const val MAX_REPORT_FIRST_PATHS = 10
