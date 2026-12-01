package org.krost.unidrive.internxt

import org.krost.unidrive.CloudItem
import org.krost.unidrive.internxt.InternxtProvider.Companion.folderToCloudItem
import org.krost.unidrive.internxt.InternxtProvider.Companion.isLive
import org.krost.unidrive.internxt.model.InternxtFolder
import org.krost.unidrive.internxt.model.tryParseInternxtInstant
import java.text.Normalizer

// gkrost/unidrive-cli#1156: a poll rewinds its cursor, and the cursor rests on the newest `updatedAt` it has seen, so the
// newest folder (one made through the mount, say) is inside the window of every later poll and was delivered again each
// time, with a folder-content request for the trash check. A delivered folder is such an echo when it is live, was last
// changed no later than the cursor the engine stored (the pass that moved the cursor there already delivered it), and
// state.db tracks it as this very folder: same name, same parent, same modification time, not in the trash. A row that differs in any of these is
// a change (a rename or move whose `updatedAt` lies in the rewound seam) and stays. A row past the cursor is new to the
// engine whatever it holds, so the trash check of the lagging index (#14) still sees every row once, when it first arrives.
internal fun echoedFolders(
    folders: Collection<InternxtFolder>,
    cursor: String,
    rootUuid: String,
    mnemonic: String?,
    tracked: ((String) -> CloudItem?)?,
): Set<String> {
    if (tracked == null) return emptySet()
    val seen = tryParseInternxtInstant(cursor) ?: return emptySet()
    return folders
        .filter { folder ->
            val updatedAt = tryParseInternxtInstant(folder.updatedAt)
            updatedAt != null && !updatedAt.isAfter(seen) && folder.isLive() &&
                tracked(folder.uuid)?.let { holds(it, folder, rootUuid, mnemonic) } == true
        }.mapTo(HashSet()) { it.uuid }
}

private fun holds(
    row: CloudItem,
    folder: InternxtFolder,
    rootUuid: String,
    mnemonic: String?,
): Boolean =
    folderToCloudItem(folder, "/", mnemonic).let { incoming ->
        row.isFolder && !row.trashed && !row.deleted &&
            row.parentId.takeIf { it != rootUuid } == folder.parentUuid.takeIf { it != rootUuid } &&
            Normalizer.normalize(row.name, Normalizer.Form.NFC) == Normalizer.normalize(incoming.name, Normalizer.Form.NFC) &&
            // The engine compares and stores the modification time in milliseconds; a late touch inside the rewind window
            // changes only this, and the row the engine holds would stay behind it.
            row.modified?.toEpochMilli() == incoming.modified?.toEpochMilli()
    }
