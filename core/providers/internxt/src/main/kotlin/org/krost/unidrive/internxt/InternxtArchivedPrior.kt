package org.krost.unidrive.internxt

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.krost.unidrive.internxt.model.InternxtFile
import java.nio.file.Path

// #747 finding 4: a keep_overwritten replace is a rename (the archive) followed by a create. The rename is recorded in the
// upload's tombstone so a failed create's retry knows the prior file is archived already.

/** True when the tombstone of [localPath] says the file [existingRemoteId] was archived by an earlier attempt. */
internal fun UploadTombstoneStore.archivedPriorBefore(
    localPath: Path,
    existingRemoteId: String?,
): Boolean = archivedPriorBefore(localPath.toAbsolutePath().toString(), existingRemoteId)

/** [archivedPriorBefore] by the tombstone's key: the absolute path string, or a stream source's one-off key (GHSA-2gr6). */
internal fun UploadTombstoneStore.archivedPriorBefore(
    localKey: String,
    existingRemoteId: String?,
): Boolean =
    existingRemoteId != null &&
        read(UploadTombstoneStore.pathHash(localKey))?.archivedPriorId == existingRemoteId

/** [tomb] marked as having archived [existingRemoteId], written to its sidecar. */
internal suspend fun UploadTombstoneStore.recordArchive(
    pathHash: String,
    tomb: UploadTombstone,
    existingRemoteId: String,
): UploadTombstone {
    val marked = tomb.copy(archivedPriorId = existingRemoteId)
    withContext(Dispatchers.IO) { write(pathHash, marked) }
    return marked
}

/**
 * The keep_overwritten archive of an empty file's replace (#747 finding 4): the write-token check and the rename are skipped
 * when an earlier attempt's marker says the rename landed; otherwise the token is checked, the rename tried and, when it
 * archived the file, a marker-only tombstone written (an empty file has no ciphertext to resume). True when the file is archived.
 */
@Suppress("LongParameterList")
internal suspend fun UploadTombstoneStore.archiveForEmptyReplace(
    localKey: String,
    bucket: String,
    folderUuid: String,
    plainName: String,
    ext: String?,
    localMtime: java.time.Instant,
    existingRemoteId: String,
    keepOverwritten: Boolean,
    checkToken: suspend () -> Unit,
    rename: suspend () -> Boolean,
): Boolean {
    if (archivedPriorBefore(localKey, existingRemoteId)) return true
    checkToken()
    if (!keepOverwritten || !rename()) return false
    val absolute = localKey
    val now = System.currentTimeMillis()
    val marker =
        UploadTombstone(
            localPath = absolute,
            localMtimeMillis = localMtime.toEpochMilli(),
            localSize = 0L,
            bucket = bucket,
            folderUuid = folderUuid,
            plainName = plainName,
            ext = ext,
            indexBytesHex = "",
            existingRemoteId = existingRemoteId,
            stage = UploadTombstone.Stage.ENCRYPTING,
            startedAtMillis = now,
            tombstoneWrittenAtMillis = now,
            archivedPriorId = existingRemoteId,
        )
    withContext(Dispatchers.IO) { write(UploadTombstoneStore.pathHash(absolute), marker) }
    return true
}

/**
 * The create of an empty file once its prior is archived. A create that landed on an earlier attempt (its answer lost) holds
 * the name, so the retry's create answers 409: an empty live file of the name ([find]) is that create, and is adopted;
 * anything else is a real clash and the 409 stands.
 */
internal suspend fun createOrAdoptLandedEmpty(
    create: suspend () -> InternxtFile,
    find: suspend () -> InternxtFile?,
): InternxtFile =
    try {
        create()
    } catch (e: InternxtApiException) {
        if (e.statusCode != 409) throw e
        find()?.takeIf { (it.size?.toLongOrNull() ?: -1L) == 0L } ?: throw e
    }

/** The upload source of the file [localPath]; a file that vanished between scan and upload takes its tombstone with it. */
internal suspend fun UploadTombstoneStore.sourceOrDiscard(localPath: Path): org.krost.unidrive.UploadSource =
    try {
        withContext(Dispatchers.IO) { org.krost.unidrive.PathUploadSource(localPath) }
    } catch (e: java.nio.file.NoSuchFileException) {
        withContext(Dispatchers.IO) { discard(UploadTombstoneStore.pathHash(localPath.toAbsolutePath().toString())) }
        throw e
    }
