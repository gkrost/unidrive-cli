package org.krost.unidrive

import java.time.Instant

/** Result metadata for a provider download that can hash the plaintext while streaming it. */
data class DownloadReceipt(
    val bytesWritten: Long,
    val plaintextSha256: String? = null,
    val stagedSize: Long? = null,
    val stagedMtimeMillis: Long? = null,
    val mtimeAppliedBeforePlacement: Boolean = false,
    // The name of the bytes this download wrote ([CloudItem.contentId]), from the metadata they were read by: a file
    // replaced since it was listed is named as the version that came down. Null where the provider names none.
    val contentId: String? = null,
    // The version this download read ([CloudItem.hash], [CloudItem.version], [CloudItem.modified]); null where the
    // provider names no version for a download. Name every field a listing fills: the row takes them verbatim, and a
    // half-named version (a hash without the version, or the reverse) would drop that identity off the row, and with
    // it the token an edit's If-Match is drawn from.
    val itemHash: String? = null,
    val itemVersion: String? = null,
    val itemModified: Instant? = null,
)
