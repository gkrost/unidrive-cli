# #664: how Internxt restores an item from its trash

Source reading, 2026-11-28. Server `internxt/drive-server-wip` at `5a3bbdb2`, SDK `internxt/sdk` at `056eed70`, plus the
official CLI (`internxt/cli`) and web client (`internxt/drive-web`). No account was used. Every status below comes from
the exception class the server code throws. None has been observed live yet; the live check on the `internxt_test`
account is the next step (see "To confirm live").

Used by #664 (closed 2026-12-01; OneDrive restore by id, PR #1192). The live results of "To confirm live" are not recorded here.

## Restore is a move out of the trash

The trash has no restore route. `trash.controller.ts` has only `GET /storage/trash/paginated`, `POST /storage/trash/add`,
`DELETE /storage/trash`, `DELETE /storage/trash/all` and `DELETE /storage/trash/file/:fileId`.

| Item   | Call                      | Body                                                    |
|--------|---------------------------|---------------------------------------------------------|
| file   | `PATCH /files/{uuid}`     | `{"destinationFolder": "<uuid>", "name"?, "type"?}`     |
| folder | `PATCH /folders/{uuid}`   | `{"destinationFolder": "<uuid>", "name"?}`              |

- `destinationFolder` is required (`@IsNotEmpty() @IsUUID()`), so the server never picks the place.
- When the move lands, a file gets `status: EXISTS`, and a folder gets `deleted: false, deletedAt: null`.
- The official CLI's `trash-restore-file` and `trash-restore-folder` do exactly this move. The web client restores to
  `item.parent.uuid` when `item.parent.status == EXISTS`, and otherwise asks the user for a destination.

## Folders come back with their content

Trashing a folder marks only that folder row (`moveFoldersToTrash` → `updateManyByFolderId(ids, {deleted: true, ...})`),
and restoring it un-marks only that row. Its children were never touched, so they come back with it. An item that was
trashed on its own before its parent was trashed keeps its own TRASHED status, and has to be restored separately.

## Original place

The trash listing gives each item a `parent: {uuid, plainName, status}` (`parent` is absent for a root-level folder). A
restore to the original place means: read `parent.uuid` and `parent.status` from the listing, and PATCH with
`destinationFolder = parent.uuid` only when `parent.status == EXISTS`.

## Refusals the server code throws

| Case | file (`moveFile`) | folder (`moveFolder`) |
|---|---|---|
| item unknown, or permanently deleted/removed | 422 | 404 unknown, 422 removed |
| destination permanently removed | 422 | 422 |
| destination unknown | (not traced) | 404 |
| not the caller's | (not traced) | 403 |
| same name EXISTS in destination | 409 | 409 |
| invalid name | 400 | 400 |

The server checks only whether the destination has been permanently removed (`isRemoved()`). It does not check whether
the destination is merely trashed, so a move into a trashed parent would probably be accepted and leave the item
unreachable. The engine must check `parent.status == EXISTS` itself and refuse with `parent_gone` otherwise, as the
issue requires.

## Trash listing

`GET /storage/trash/paginated?limit=1..50&offset=&type=files|folders` lists every trashed item, not only the top level.
The server ignores `root` and `folderId`. Items carry their own `uuid`, which is the one to PATCH, and a numeric `id`;
files also carry `fileId`, the network id. Permanently deleted items and items past retention (`expiresAt`) are not
listed.

## Mapping to #664's outcomes

- `Restored(path)`: 2xx on the PATCH to `parent.uuid`.
- `ParentGone`: `parent` missing or `parent.status != EXISTS` (checked before the call), or 404/422 on the destination.
- `NameTaken`: 409.
- `NotInTrash`: the item is not in the listing, or 422/404 on the item itself.

## To confirm live (`internxt_test`, throwaway sub-tree)

1. Trash a folder that has content, restore it by moving it to `parent.uuid`, and check that its content is listed again.
2. A restore whose parent is itself trashed: what does the server answer, and is the item reachable afterwards?
3. A restore into a folder where the name is taken: is it a 409, and what is the body?
4. A restore of an item that is not in the trash, or was permanently deleted: what is the status?
5. A file that was trashed on its own inside a folder that was trashed afterwards: is it still listed separately?

## Observed live (2026-11-29, `internxt_test`)

`InternxtTrashRestoreLiveTest` (gated, `UNIDRIVE_INTEGRATION_TESTS=true`, `UNIDRIVE_LIVE_HOME` names the real home because
the test JVM's HOME is redirected) ran the five cases in a `/ud-664-<stamp>` sub-tree and deleted everything it created
for good afterwards (nothing left in the trash). Two earlier runs aborted part-way on test bugs (a listing lag right after
a restore, then an upload into a folder the provider's cache knew as trashed); their sub-trees were removed the same way.
Bodies are quoted with ids masked.

1. **Folder with content: restored with its content.** The trash row of the trashed folder carries
   `parent = {uuid: <its parent>, status: EXISTS}`. Neither its file nor its subfolder is listed in the trash on its own.
   `PATCH /folders/{uuid}` with `destinationFolder = parent.uuid` answers 2xx with `status: EXISTS, deleted: false`; the
   folder leaves the trash listing and its file, its subfolder and the subfolder's file are listed again, all `EXISTS`.
   One listing of a just restored folder answered 404 once (a lag of about a second); the next call listed it.
2. **Parent trashed: refused, the item stays in the trash.** A folder trashed before its parent lists
   `parent.status: TRASHED`. The move into that trashed parent answers `404 {"message":"Not Found","statusCode":404}`,
   for a folder and for a file alike, and the item stays `TRASHED` in the trash listing. So the server does check this,
   contrary to the source reading above. The engine's own `parent.status == EXISTS` check stays: it is the refusal with a
   reason, the 404 says nothing. Restoring the parent afterwards does not bring back the child trashed on its own.
3. **Name taken: 409, a body that says so.** Folder: `409 {"message":"A folder with the same name already exists in
   destination folder","error":"Conflict","statusCode":409}`. File: the same with "A file with the same name ...". The
   item stays in the trash.
4. **Not in the trash, or gone.** A move of a live item to its own parent answers `409 {"message":"Folder <id> was already
   moved to that location","error":"Conflict"}` (file: "File <id> was ..."). That is the same status as a taken name, so
   `NotInTrash` must come from the trash listing, before any call. A folder or file deleted for good is no longer listed
   in the trash, and its move answers `422 {"message":"Folder <id> can not be moved","error":"Unprocessable Entity"}`
   (file: "File <id> can not be moved"). An unknown uuid: folder `404 {"message":"Folder does not exist"}`, file `422`
   as above.
5. **File trashed on its own, then its folder: listed separately, restored separately.** The file is listed with
   `parent.status: TRASHED`; a sibling trashed only with the folder is not listed. Restoring the folder brings back the
   sibling, not the file, whose row now says `parent.status: EXISTS`; its own move back answers 2xx and it is listed
   in the folder again.

### What the provider does with it

- Find the item in the trash listing by uuid; absent: `NotInTrash` (no call).
- `parent` absent or `parent.status != EXISTS`: `ParentGone` (no call).
- PATCH to `parent.uuid`: 2xx `Restored`; 409 `NameTaken` (the item was in the listing, so the 409 is the name); 404 or
  422 `ParentGone` when the parent went between the listing and the call, otherwise the item went: `NotInTrash`. Since
  the answers do not tell those two apart, the provider maps 404 to `ParentGone` (the observed case 2 answer) and 422 to
  `NotInTrash` (the observed answer for an item deleted for good).

## State (2026-11-29)

- Live discovery done (above). Built from it: `CloudProvider.restoreTrash` / `restoreTrashItem` (app/core
  `TrashRestoreOutcome.kt`), `Capability.RemoteTrashRestore`, the Internxt move (`InternxtTrashRestore.kt`), `trash restore
  --remote <id|original path>` and the IPC verb `trash.restore` with its `daemon.status` capability (contract level 22).
- Not covered live: a trashed item at the top of the drive (the listing is said to omit `parent` there). Such a row is
  refused `parent_gone` rather than restored to the drive root on a guess.
- OneDrive (Graph `POST /items/{id}/restore`) is the next provider on the same SPI.
