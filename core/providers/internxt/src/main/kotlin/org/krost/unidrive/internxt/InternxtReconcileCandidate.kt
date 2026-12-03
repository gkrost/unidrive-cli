package org.krost.unidrive.internxt

/**
 * The Drive entry a lost finish-upload answer most likely created: a live file of [plainName] and [ext] in [listing] with
 * [fileSize] bytes, created no earlier than [windowLowerBound]. Several such entries pick the youngest and name the others.
 */
internal fun pickReconcileCandidate(
    listing: org.krost.unidrive.internxt.model.FolderContentResponse,
    plainName: String,
    ext: String?,
    fileSize: Long,
    windowLowerBound: java.time.Instant,
): ReconcileResult {
    val nameMatches = listing.files.filter { it.plainName == plainName && it.status == "EXISTS" }
    val candidates =
        nameMatches.filter { f ->
            f.type == ext &&
                f.size?.toLongOrNull() == fileSize &&
                f.creationInstant != null &&
                !f.creationInstant.isBefore(windowLowerBound) &&
                f.fileId != null
        }
    return when (candidates.size) {
        0 -> if (nameMatches.isEmpty()) ReconcileResult.NotFoundNoNameMatch else ReconcileResult.NotFoundWithNameMatch
        1 -> {
            val match = candidates.single()
            ReconcileResult.Found(
                bucketEntry =
                    org.krost.unidrive.internxt.model.BucketEntry(
                        id = match.fileId!!,
                        index = "",
                        bucket = match.bucket ?: "",
                        name = match.name ?: "",
                    ),
            )
        }
        else -> {
            val youngest = candidates.maxBy { it.creationInstant!! }
            val siblings = candidates.filter { it !== youngest }.mapNotNull { it.fileId }
            ReconcileResult.FoundDisambiguated(
                bucketEntry =
                    org.krost.unidrive.internxt.model.BucketEntry(
                        id = youngest.fileId!!,
                        index = "",
                        bucket = youngest.bucket ?: "",
                        name = youngest.name ?: "",
                    ),
                siblingFileIds = siblings,
            )
        }
    }
}
