package org.krost.unidrive.internxt

internal data class InternxtDownloadedContent(
    val bytesWritten: Long,
    val plaintextSha256: String,
    val stagedSize: Long,
    val stagedMtimeMillis: Long,
    val mtimeAppliedBeforePlacement: Boolean,
)
