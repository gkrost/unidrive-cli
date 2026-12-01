package org.krost.unidrive.internxt

import kotlinx.coroutines.CancellationException
import org.krost.unidrive.TrashItem
import org.krost.unidrive.TrashRestoreOutcome
import org.krost.unidrive.internxt.InternxtProvider.Companion.sanitizeName
import org.krost.unidrive.internxt.model.InternxtFolder
import org.krost.unidrive.internxt.model.InternxtTrashRow
import org.krost.unidrive.internxt.model.tryParseInternxtInstant

// The name is the listing's own reconstruction (see fileToCloudItem): plainName plus the type as the
// extension, so `report` + `pdf` lists as `report.pdf` and `--path` matches what the user sees. Folder
// rows carry no extension. #664: the row's `parent` is the folder it was trashed from; a row without one is not
// restorable in place (the listing omits it for an item at the top of the drive, and nothing tells that apart from a
// parent that is gone), so it counts as not live.
internal fun InternxtTrashRow.toTrashItem(isFolder: Boolean): TrashItem {
    val baseName = sanitizeName(plainName ?: name ?: uuid)
    val name =
        if (isFolder) {
            baseName
        } else {
            val cleanType = type?.let { sanitizeName(it) }
            if (!cleanType.isNullOrEmpty() && !baseName.endsWith(".$cleanType")) "$baseName.$cleanType" else baseName
        }
    return TrashItem(
        id = uuid,
        isFolder = isFolder,
        name = name,
        sizeBytes = size,
        deletedAtMs = (tryParseInternxtInstant(deletedAt) ?: tryParseInternxtInstant(updatedAt))?.toEpochMilli(),
        originalParentId = parent?.uuid,
        originalParentLive = parent?.uuid != null && parent.status == "EXISTS",
    )
}

/**
 * #664: Internxt has no restore route; a restore is a move out of the trash, `PATCH /files|folders/{uuid}` with
 * `destinationFolder` = the folder the item was trashed from. A folder comes back with its content (trashing marked only
 * the folder's own row); an item trashed on its own before its folder stays in the trash. What the server answers, measured
 * on the test account (docs/dev/research/664-internxt-trash-restore.md, "Observed live"):
 *
 * - 409 for a name taken in the destination. A live item's move to its own folder is a 409 too, which is why the caller
 *   ([org.krost.unidrive.restoreTrashItem]) checks the item is in the trash listing first.
 * - 404 for a destination that is trashed: the parent is gone. The listing's `parent.status` says so first, and an item
 *   whose parent is not live is refused here without a call.
 * - 422 for an item deleted for good (or an unknown file): not in the trash.
 */
internal suspend fun restoreInternxtTrashItem(
    api: InternxtApiService,
    item: TrashItem,
    rootUuid: suspend () -> String,
): TrashRestoreOutcome {
    val parent = item.originalParentId
    if (parent == null || item.originalParentLive != true) return TrashRestoreOutcome.ParentGone
    try {
        if (item.isFolder) api.moveFolder(item.id, parent) else api.moveFile(item.id, parent)
    } catch (e: InternxtApiException) {
        return when (e.statusCode) {
            HTTP_CONFLICT -> TrashRestoreOutcome.NameTaken
            HTTP_NOT_FOUND -> TrashRestoreOutcome.ParentGone
            HTTP_UNPROCESSABLE -> TrashRestoreOutcome.NotInTrash
            else -> throw e
        }
    }
    // The folder is live again: a path walk or a create's 409 recovery must not wait it out as one this provider trashed.
    if (item.isFolder) api.trashedFolders.forget(item.id)
    val parentPath = restoredParentPath(api, parent, rootUuid)
    return TrashRestoreOutcome.Restored(parentPath?.let { "$it/${item.name}" })
}

// The folder's meta for the path of the restored item; a folder that cannot be read leaves the path unnamed.
@Suppress("TooGenericExceptionCaught", "SwallowedException") // any failure only costs the path; the restore has landed
private suspend fun restoredParentPath(
    api: InternxtApiService,
    parent: String,
    rootUuid: suspend () -> String,
): String? =
    try {
        buildFolderPathFetching(parent, HashMap(), rootUuid(), HashSet(), api::getFolderMeta)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

/**
 * #664: [items] with the path each was trashed from: the path of the folder in its `parent` plus its name, one lookup per
 * distinct folder (the walk up shares what it has read). An item whose folder cannot be read, or that names none, keeps no
 * path. A folder that is trashed itself still has its path (the item was in it), and the item's own `originalParentLive` says
 * whether a restore can land there.
 */
internal suspend fun resolveInternxtTrashPaths(
    api: InternxtApiService,
    items: List<TrashItem>,
    rootUuid: suspend () -> String,
): List<TrashItem> {
    val root = rootUuid()
    val folders = HashMap<String, InternxtFolder>()
    val unfetchable = HashSet<String>()
    val parentPaths = HashMap<String, String?>()
    // A lookup that throws is a failed lookup: recorded in [unfetchable] by the walk, so no folder is asked for twice.
    val fetch: suspend (String) -> InternxtFolder? = { uuid ->
        try {
            api.getFolderMeta(uuid)
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught", "SwallowedException") e: Exception) {
            null
        }
    }
    return items.map { item ->
        val parent = item.originalParentId ?: return@map item
        // containsKey, not getOrPut: a stored null (a failed lookup) is an answer and must not be asked again.
        if (!parentPaths.containsKey(parent)) {
            parentPaths[parent] = buildFolderPathFetching(parent, folders, root, unfetchable, fetch)
        }
        val parentPath = parentPaths[parent]
        if (parentPath == null) item else item.copy(originalPath = "$parentPath/${item.name}")
    }
}

private const val HTTP_CONFLICT = 409
private const val HTTP_NOT_FOUND = 404
private const val HTTP_UNPROCESSABLE = 422
