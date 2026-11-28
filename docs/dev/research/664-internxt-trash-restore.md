# #664: how Internxt restores an item from its trash

Source reading, 2026-11-28. Server `internxt/drive-server-wip` at `5a3bbdb2`, SDK `internxt/sdk` at `056eed70`, plus the
official CLI (`internxt/cli`) and web client (`internxt/drive-web`). No account was used. Every status below comes from
the exception class the server code throws. None has been observed live yet; the live check on the `internxt_test`
account is the next step (see "To confirm live").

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

## State (2026-11-28)

- The `internxt_test` profile is signed in on sg5: mirror mode, sync root `~/unidrive-internxt-test`, credentials in `~/.config/unidrive/internxt_test`. Never use the real Internxt profile.
- Next step: write a gated live discovery test (`UNIDRIVE_INTEGRATION_TESTS=true`, profile `internxt_test`) in the internxt module's tests. Use `InternxtConfig(tokenPath = defaultTokenPath("internxt_test"))`, which has the default protector, and `provider.api`, which already has `moveFile` / `moveFolder` (`PATCH .../{uuid}` with `destinationFolder`), `trashItems` and `trashPage`. Run items 1-5 above in a `/ud-664-<stamp>` sub-tree and remove it afterwards.
