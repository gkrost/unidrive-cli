# Issue triage 2026-12-11

**Superseded (2026-12-12):** the #1461 answers to Q6 to Q9 below (`UD_*`, renamed jar and units) are replaced by the "Decided state (2026-12-12)" in #1461: the command, the jar, all `UNIDRIVE_*` and the directories stay; the units are renamed with the old names as aliases (#1484).

The delta to the audit of 2026-12-10 (#1443) and what that audit missed. Read-only on GitHub: every close, merge, label change and comment below is a proposal for the maintainer, who applies it after checking.

- Base: `origin/main` at `b96d7f5f` (2026-12-11). Every "done" claim was checked in the code or in `git log`, not in issue text.
- Input: the 73 open issues with all comments, the 120 most recently closed issues, the 150 most recently merged pull requests, the open pull requests #1429 and #1465 to #1470, and the nightly runs of 2026-12-09 and 2026-12-10.
- The owner's answers to #1443 (questionnaire of 2026-12-10, posted on each issue) are taken as settled and are not asked again.

## Summary counts

| | Issues |
|---|---|
| Open on 2026-12-11 | 73 |
| Close now, done (evidence below) | 4: #963, #1300, #1410, #1411 |
| Close now, stale | 2: #20, #1443 |
| Close as merged into a survivor | 3: #1133 into #1160, #26 into #1461, #1451 into #1450 (after #1468 merges) |
| Close when the open pull request merges (they all say "Part of", so nothing closes by itself) | 5: #1323 (#1429), #1452 (#1469), #1453 (#1465), #1454 (#1470), #1456 (#1467) |
| Close if the owner agrees (questions Q1 to Q3) | 3: #1028, #1365, #1449 |
| Scope rewrites of partly done issues (new body or comment draft) | 10: #36, #265, #1028, #1159, #1161, #1207, #1247, #1407, #1455, #1457 |
| Label changes | 12 changes on 11 issues, besides the closes |
| Owner questions | 12 (Q1 to Q12) |
| Open after the certain closes and merges | 59 (56 if Q1 to Q3 go as recommended) |

New since #1443: issues #1444, #1445, #1449 to #1458 and #1461; merged pull requests #1430 (#1323 row 4a), #1442 (X-tra name opt-in), #1460, #1463 (#1410) and the site work; open pull requests #1465 to #1470.

## In progress: open pull requests

| PR | Issues | What it leaves open |
|---|---|---|
| #1465 | #1453 | Nothing. The follow-up named in #1453 (keep the Graph error `code` as a field of `GraphApiException`) is optional; mention it in the closing comment. |
| #1467 | #1456 | Nothing. |
| #1468 | #1450, #1451 | Only the interim mode gate. The daemon route for `get`/`free` and the real `pin` stay open: see merge M1. |
| #1469 | #1452 | Item 4 of #1452 (an edit of a cloud-backed row is counted in sync while its upload runs), which the issue itself left out. |
| #1470 (draft) | #1449, #1454, #1455 | #1454: nothing. #1449: only the unit's start limit (item 2, owner question Q3). #1455: items 2 to 4 (shutdown phase lines, more than one spawn-log generation, the behaviour fix). |
| #1429 | #1323 | Row 3, the last built row. #1323 closes with it (owner decision 2026-12-10). |
| #1466 | none | Release preflight. |

## Close (done)

| Issue | Evidence |
|---|---|
| #1410 | PR #1463 (merged 2026-12-11, `b76f0c8a`) is the issue's proposal 1 and 3: `RemoteGather.ownDeletesRemoved` leaves a delivery with `deleted = true` alone, spends no warn-once latch, and two tests in `RemoteEnumerationTest` pin it (`a delta that reports a mount delete as deleted raises no restore warning`, `... spends no warn-once latch`). The PR said "implements", not "closes". Proposal 2 (the age in the WARN) was optional and is not needed once the false positive is gone. |
| #1411 | PR #1400 (merged 2026-12-09) did items 1 and 2: the identity call runs in the background (`AccountOwner.recordInBackground`, called from `SyncCommand.kt:660` and `DaemonRuntime.kt:387`), and an answer without an id is recorded as `account_id_none` and asked again only after a week (`AccountOwner.NO_ID_RETRY_MS`). The 2.6 to 4.0 s wait of the title is gone. Item 3 shrinks to one INFO line a week for S3 and localfs. Item 4 (why the personal account answers without `owner.user.id`) is already listed in #1415 under "Filed issues whose cause is still a hypothesis", so closing loses nothing. |
| #1300 | The re-check was the issue's whole scope. On 2026-12-11 at 17:18 UTC `notifications.internxt.com` resolved and refused TCP connections on ports 443 and 80, so the endpoint is still not usable (one vantage point). Its consequences are handled on `main`: the socket is off by default since #1439 (`INTERNXT_NOTIFICATIONS=on` opts in), and `status` and `doctor` say when the change channel is off since #1399. The leftovers of the #1439 review (operator-guide wording, the once-per-provider INFO made atomic) are review nits of a merged PR, not this issue. |
| #963 | The owner decided "intended; document it, no code". The history spec already says it: `docs/dev/specs/unidrive-daemon-design.md`, `history.report` section: `first_paths` holds 1 to 10 strings of at most 4096 characters each, stored as sent, not passed through the sanitiser, and echoed unchanged by `history.list` and `history.subscribe`. The second note (the comment above `IPC_CONTRACT_LEVEL`) was done before 2026-12-04. If the owner wants the literal word "intended" in the spec, that is a one-line docs PR, not a reason to keep the issue open. |

## Close (stale)

| Issue | Reason |
|---|---|
| #20 | Research of mid-2026 that supported the MVP decision, which has been taken (#21). Its one open claim, Internxt plan gating of third-party clients, was answered by the owner on #188 (closed 2026-12-10: the plan refuses both the official CLI and rclone). The rename to Universal Drive (#1461) changes the positioning anyway. The issue text stays readable as the record; committing it as a doc would add a stale document. |
| #1443 | A snapshot audit. Its questions were answered on 2026-12-10, and its tables are superseded by this file. Close it with a comment that links this file. |

## Merges

### M1: #1451 into #1450, after #1468 merges

Both issues share one cause (mount profiles run the mirror's one-shot verbs on a sync root they do not have), one interim fix (#1468 gates all four verbs) and one real fix (send the verbs to the daemon, the way `rm` does). One person would build the daemon route for all four verbs in one plan. Survivor #1450 (P2); #1451 closes as a duplicate.

**New title:** `Mount profiles: get, free, pin and unpin through the daemon (the interim gate is #1468)`

**New body:**

```markdown
## State (2026-12-11)

Merged from #1451. Found in the 500 MiB smoke drive of 2026-12-11 (build `0.0.5+56119d1c`, six mount profiles on OneDrive and Internxt), re-read on `main` at `b96d7f5f`.

#1468 gates `get`, `free`, `pin` and `unpin` on a mount profile: exit 78, nothing touched. That stops the wrong answers. It leaves a mount profile without any verb that frees, fetches or keeps a file. This issue is the real fix.

## What happened before the gate

1. `free <file>` on a mount profile, daemon stopped: `Error: <config-dir>/<p>/sync-root/d/f.bin`, exit 1, eight runs out of eight (`FreeCommand.kt:20-74` works on `PlaceholderManager(config.syncRoot)`; `PlaceholderManager.kt:268` throws `NoSuchFileException` for the absent file).
2. `get <file>`: `Already hydrated`, exit 0, no file anywhere (`GetCommand.kt:180-186`; `isSparse` is false for an absent file). After a daemon start dropped the copy, `get` downloaded 500 MiB into the unused sync root.
3. `pin 'x/*'`: exit 0, `Pinned: x/* (will download on next sync)`, one row in `pin_rules`. The only readers of `pin_rules` are the mirror reconciler's passes (`Reconciler.kt:306`, `:579`), which a mount daemon never runs (`RefreshRpcHandler.kt:101-107`). After a daemon restart the pinned file's copy was gone (`HydrationImpl.sweepCache`, `:2036`).
4. With the daemon running, all four are refused by the profile lock, which is right for a one-shot write.
5. The daemon already has the pieces: `hydration.dehydrate` and `hydration.hydrate` are synchronous write verbs the owner token may send (`HydrationIpcHandler.kt:571-586`, `IpcAuth.kt:271-275`); `dehydrate` answers `busy` while a handle is open, a transfer runs, or the copy is the only one (`HydrationImpl.kt:2634-2660`); a row with `isPinned` keeps its copy when the last handle closes (`HydrationImpl.kt:1971`) and in the budget pass (`:2232`, #404). No code sets `isPinned` on a mount profile.

## Proposal

1. **`get` and `free` take the daemon route**, as `RmCommand.removeRemote` does (`RmCommand.kt:176-196`): check the mode, find the holder (`ProfileRemover.holderOf`), send `hydration.hydrate` or `hydration.dehydrate` through `IpcEndpoint` with the owner token; with no daemon, take the locked one-shot route over the same engine calls. `busy` is reported as such, exit 75.
2. **`pin` and `unpin` mean "keep the local copy"** on a mount profile: they set or clear `isPinned` on the matching rows through the daemon (owner token), or under the profile lock when no daemon runs. Whether a new pin downloads at once and whether the glob is a stored rule or a one-time row match are owner question Q5 of the triage of 2026-12-11.
3. **The rules earlier `pin` runs left on mount profiles** (inert; `unpin` is gated by #1468): owner question Q5.
4. **Wording** of the remaining refusals: say why and what to do, not "use a mirror profile". Example for a busy file: `free: '/d/f.bin' is open or transferring; nothing was freed. Close it and try again.`

## Tests

One per invariant, in `:app:cli` (subprocess harness like `SweepCommandTest`) and `:app:hydration`:

- `free on a mount profile asks the daemon to dehydrate and reports busy while the file is open`
- `free on a mount profile with no daemon frees the cache copy under the profile lock`
- `get on a mount profile hydrates through the daemon and the mount serves the file`
- `pin through the daemon sets is_pinned on every matching row`; `unpin clears it`
- `a pinned row keeps its cache copy when the last handle closes`; `a pinned row keeps its cache copy in the budget pass`; `a pinned row survives the start sweep`
- Error paths: an unknown path, a folder, the daemon refusing the token.

## Size

M (two verbs over existing IPC verbs) plus M (pin semantics), one plan, two PRs.

## Related

- #1468: the interim gate. #1413 item 1: the `sync_root` a mount profile does not use.
- #391, #404 (closed): eviction and the pinned exception. #417 (closed): the mirror `pin` speed on OneDrive.
- #265: the engine split; a mount daemon still builds a `SyncEngine`.
```

### M2: #1133 into #1160

#1133's first question is done: PR #1315 (`bcb34af0`) refuses turning X-tra on over a non-empty or unlistable remote without sync state, and #1442 kept that probe for name encryption. Its only open half is the listing size of a plain file under X-tra, which the issue itself says depends on #1160. Header-driven sizing fixes both cases in one change. Survivor #1160 (parked, post-MVP; the owner decided on 2026-12-10 that mixed-algorithm stores are not a supported case yet); #1133 closes as a duplicate.

**New title:** `X-tra: size each stored file from its own header (mixed algorithms, plain files under X-tra); parked spike, was draft PR #1132`

**New body:**

```markdown
## State (2026-12-11)

Parked by the owner on 2026-12-10: mixed-algorithm X-tra stores are not a supported case yet; the allowed-read registry of #1018 step 3 handles them when it comes. Merged from #1133 on 2026-12-11.

## The gap

1. **Listing sizes come from the active strategy, not from the object.** `XtraPlaintextListings` subtracts the active algorithm's fixed overhead from every item's stored size. An object written under another algorithm, or with no X-tra header at all, is listed with a wrong size.
2. **Plain files under X-tra (from #1133).** Turning X-tra on over a non-empty remote is refused since #1315, also for name encryption (#1442). A plain file still reaches an X-tra profile through `--force` on an existing profile, or by another client writing into the folder. Its download is a permanent content refusal (90e3281a, 57f2d6d0); its listing size is too small by the header overhead.
3. The spike on `spike/xtra-tink-strategy-wip` (draft PR #1132, closed) sizes each item from a prefix read of its own header. Its review fixed four defects: cancellation, algorithm 4 under another active strategy, zero-byte objects (S3 answers 416), and the S3 prefix read buffering a full 200.

## Proposal (when unparked)

- Size from the object's own header, read lazily (on stat or hydration) through the per-object index of #1018 step 3, not with a prefix GET per listed item. An object without an X-tra header is sized at its stored size.
- Measure the cost on a large X-tra tree before wiring it into listings.

## Tests

- `a plain object under an X-tra profile lists at its stored size`
- `an object of another algorithm lists at its own logical size`
- `a zero-byte object needs no header read`
- `a listing makes no prefix request for an item whose size is indexed`

## Size

M to L, after #1018 step 3.

## Related

- #1018: the X-tra epic (step 3: registry, allowed-read set, algorithm and size index). #1133 (closed into this). #1315, #1442.
```

### M3: #26 into #1461

The site cutover of #26 is done and verified from outside; its two leftovers are owner chores (a clean-machine apt/dnf smoke test from the site's instructions, and removing the old site container in the private infra repository). #1461 moves the site to a new domain and turns the current one into a redirect, so the smoke test has to run again against the new site anyway, and the old container goes in the same clean-up. One owner pass. Survivor #1461; #26 closes as merged. #1461 also needs a type label (`enhancement`).

**New body of #1461** (the existing text is kept; the "Site" checklist gains the two #26 items, and the "decide per item" list points at the owner questions):

```markdown
Owner decision 2026-12-11: the product family is renamed **Universal Drive** (Universal Drive for Windows, Android, Linux …), and this engine becomes **`universal-drive-core`**. The reasons are naming and trademark ones, tracked in the client's private tracker (windows#1844).

The rule for this issue: **everything a user or a packager sees as a product name changes; internal identifiers may stay.** The name "unidrive" must not remain as a product name anywhere.

## What uses the name today (origin/main 8d5eb9489)

- "unidrive" appears in 2496 of 2760 tracked files, almost all of them through the Java package `org.krost.unidrive` (2188 files).
- `rootProject.name = "unidrive"` (settings.gradle.kts).
- 77 distinct `UNIDRIVE_*` environment variables.
- 18 places in Kotlin code that name the config directory (`~/.unidrive` and similar).
- `dist/`: `launcher/unidrive.{sh,ps1}.tmpl`, systemd units `unidrive.service`, `unidrive@.service`, `unidrive-mount@.service`, `install.sh` / `uninstall.sh`.
- `site/` (GitHub Pages, the current site domain): branding "unidrive engine", `android.html`, `install/`, `releases/`; `release.yml` links to it.
- README, NOTICE, SECURITY.md, release titles and asset names.

## Scope

**Must change (product-facing):**
- [ ] Repository name `gkrost/unidrive-cli` → `gkrost/universal-drive-core` (GitHub redirects old URLs, clones and links).
- [ ] README, NOTICE, SECURITY.md, CLI help and version texts, release titles and asset names.
- [ ] `release.yml` links and the install instructions.

**Site (merged from #26 on 2026-12-11):**
- [ ] Site branding and wording, including the Android page.
- [ ] The new domain for the site; the current domain keeps only a redirect to it, with no product content of its own.
- [ ] Smoke test from a clean machine against the new site (owner): the apt bootstrap and the dnf repository enable using only the site's instructions; the `.gpg` checksum against the repository copy; the fingerprint on the install page matches the release key.
- [ ] Remove the old site container and its proxy rules in the private infra repository (owner).

**Decide per item (user-visible, but renaming breaks installs and scripts):** owner questions Q6 to Q8 of the triage of 2026-12-11.
- [ ] CLI command `unidrive`.
- [ ] Config and data directory (`~/.unidrive`, Windows equivalents).
- [ ] `UNIDRIVE_*` environment variables.
- [ ] systemd unit names, launcher names, jar name, `rootProject.name`.

**May stay (internal, not shown as a product name):**
- The Java package `org.krost.unidrive`, class names, IPC verb and field names, log logger names.

## Constraints

- The Windows client starts and talks to the engine by these names (launcher, jar, environment variables, data paths). Any rename in the "decide" list needs a matching client change and the engine-compatibility rules; the client side gets its own issue.
- Keep the Apache-2.0 `LICENSE` and `NOTICE` intact; only the project name in them changes.
- Sequencing: renames that touch many files wait for the open pull requests and land between waves (owner question Q9).
- Done means: no user-visible "unidrive" product name left in the repo, the site or the release assets; old URLs redirect; existing installs keep working, or a documented migration covers them.
```

### Clusters kept apart

| Cluster | Decision | Why |
|---|---|---|
| #1449, #1454, #1455 (mount front-end) | Apart; all three in PR #1470 | One PR already covers the shared part. What is left differs: the unit's start limit (#1449, Q3), nothing (#1454), daemon shutdown diagnostics (#1455). |
| #1323, #1444, #1445 (front-end settings) | Apart | The owner split them on 2026-12-10. #1444 (upload verification) and #1445 (two limiters, a `daemon.status` field) touch different code and are both post-MVP. #1323 closes with #1429. |
| #1406, #1407, #1409 (S3 and hydration speed) | Apart; #1406 is the prerequisite of #1407 | #1407 item 2 is #1406 item 3 word for word, so it is dropped from #1407 (scope rewrite below). #1406 is M in the S3 provider and `MountEngine`; #1407 is L and changes the co-daemon protocol; #1409 is a measurement that needs a warm S3 mount daemon on the bench host. Make #1406 a sub-issue of #1407. |
| #1411, #1392 (cold start) | Apart; #1411 closes | Different causes (an identity call vs JVM start, picocli and PBKDF2). #1411 is done (above). |
| #1453, #1457 (`ls --live`) | Apart | #1465 fixes #1453. #1457 items 1 and 2 are a stderr note and a docs section, a separate small PR. #1457 item 3 is what #1465 does; drop it from #1457. |
| #1007, #1008, #1005, #1018, #1160 (X-tra) | Epic and sub-issues | #1018 is the ordered epic; #1005, #1007, #1008 and #1160 are its steps (set them as GitHub sub-issues). #1008 is a spike whose verdict decides #1007's format, so they are sequential, not one PR (Q10). #1133 merges into #1160 (M2). |
| #43, #44, #49, #189 (providers) | Apart | Three providers, three PRs. #189 waits only on the owner's repository secrets: the nightly of 2026-12-10 still passed `live-onedrive` and `live-internxt` by skipping (the secret check skipped every step). The Dropbox live test is #49. |
| #874, #875 (S3, split from #50) | Apart | A gated CI job with the owner's keys vs a listing change. Note on #875: #968 (S3 `set_times` as a copy onto itself, decided) writes `x-amz-meta-mtime` after upload, which makes #875's listing read more useful. |
| #1413, #1441 (Linux ops) | Apart | #1413 is three small usability items (a `sync_root` mount profiles do not use, an undocumented `UNIDRIVE_IPC_DIR`, a diag verb); #1441 is daemon JVM flags. #1413 item 3's `trim` and #1441 meet only in `System.trim_native_heap`; #1441 lands first and is enough for the memory case. |
| #1161, #1387, #1324, #1455 (logging) | Apart | Path hashing, a WARN-level change for cancelled siblings, a runtime log-level RPC, and shutdown diagnostics: four mechanisms, four PRs. |
| #886, #887 (Backups S5, S6) | Apart, #887 after #886 | Sequential slices of #51 with their own sizes (L, M); both post-MVP. |
| #1012, #1021 (scope) | Apart | Scoped enumeration per provider vs an exclude list in the scope model. |

## Scope rewrites for partly done issues

### #1159 (comment draft)

```markdown
State 2026-12-11. The seven classes of this issue are fixed on `main` (#1252, #1254, #1388 and earlier). The nightly `check-windows` of 2026-12-10 (run 48613223028, `3c98379fe`) is red on two new classes, both in `:app:cli:test` (2685 tests, 2 failed, 64 skipped):

8. `IpcContractCorpusTest > history_verbs_on_a_mirror_daemon_match_corpus_over_live_socket`: `java.net.SocketException: Unix domain path too long` in `ServerSocketChannel.bind`. The socket path under the runner's temp folder exceeds the Windows limit for an AF_UNIX path. Test-side: bind under a short root, as the other live-socket tests do.
9. `StoragePermissionsLogPathTest > a_failed_restriction_logs_the_clear_path_and_the_full_outcome_at_debug` (class added 2026-12-09 for #1161): `AssertionError: Could not restrict <temp>\regular-file\cache-root to the current user: Failed(reason=…)`. The test arranges a failure by a regular file in the path; on Windows the outcome's text differs from what the test asserts. Test-side first; check that the product line still hashes the path.

`check` stops at the first failing task, so the tasks after `:app:cli:test` were not measured in that run. Done when one nightly `check-windows` is green end to end.
```

### #1161 (new body)

```markdown
## State (2026-12-11)

Scope decided by the owner on 2026-12-10: hash every cloud path in **WARN, ERROR and INFO** lines (INFO lands in the same log files). The console line (`CliProgressReporter.onWarning`, the `warning` event, the desktop notification), `skipped-ops.jsonl` and profile names stay in clear.

## Done

- `LogPath` with a key per install (#1265), made at both process starts (#1417, #1419, #1422).
- Groups converted: cli (#1420), hydration (#1428, #1433), engine-core (#1435), internxt (#1437), s3, dropbox, localfs, onedrive and sync-tracking (#1434), and the three `SyncEngine` refusal lines (#1414).

## Left

1. **Widen the guard.** `LogPathGuardTest` decides by argument names and sees about a third of the lines. The widening PR (#1424, camelCase components `path`, `dir`, `file`, `folder`, `root`, `target`, `trigger`) was closed unmerged on 2026-12-09. Redo it on today's `main`, with the baseline rebuilt from the call sites that still exist.
2. **Convert `app/sync`**: 43 of the 48 entries of `core/app/cli/src/test/resources/log-path-guard-baseline.txt`. Then the 5 of `app/core`. The baseline only shrinks.
3. **INFO lines that name a path**, now in scope: the five in `engine-core` named in the reviews of #1434 and #1435 (`UploadIgnore.kt:118` among them) and any the widened guard finds; the guard covers `info` too.
4. **`e.message` in a WARN line** when the provider's message carries a name (the `<name>.mirror.unidrive-tmp` case of 2026-12-08): pass the exception class at WARN and the message at DEBUG, as the converted sites do.
5. **The six sites the name pattern misses** (arguments named `from`, `to`, `parked`): convert by hand; owner question Q11 decides whether a type-aware rule follows.

## Tests

- The guard fixture pins the widened pattern, including a standalone capitalized identifier and an `info` call.
- Each converted site: the hash at WARN/INFO, the clear path at DEBUG.
- `the baseline only shrinks` (exists).

## Size

M: one guard PR, one PR per remaining group.
```

### #1407 (comment draft) and #1406

```markdown
Scope 2026-12-11, after the owner decision of 2026-12-10 (build streaming now) and the E1 to E5 measurements:
- Item 1, serve reads from the staged file while the download runs, is this issue.
- Item 2 (hash the download stream) is #1406 item 3 word for word; it is done there, first.
- Item 3 (the `fdatasync` every 4 MiB) is answered by E5: 8.3 ms median per sync, not material. Dropped.
- Priority: P2 (the owner's raise); the P1 label is removed.
#1406 is a sub-issue of this one.
```

No body change for #1406; it already carries the download-stream hash as its item 3.

### #1247 (new body; the owner retired `include_shared` on 2026-12-10)

```markdown
## Decision (owner, 2026-12-10)

Retire `include_shared`. Shared items are reached by "Add shortcut to My files", whose shortcuts flow through the plain delta with no switch. A profile that still sets the key gets a WARN naming the change, not a refusal. This replaces direction B of 2026-12-06.

## Today (main b96d7f5f)

- `include_shared` is read in `OneDriveProviderFactory.kt:454` and switches `deltaWithShared` (`OneDriveProvider.kt:875`), which appends `/Shared/<name>` rows with ids `shared:{driveId}:{itemId}` from the retired `sharedWithMe` listing. That listing answers an empty 200 (probe of 2026-12-02).
- Stored `shared:` rows are held by id prefix and never deleted (#1253, #1255, #1259).
- A shortcut whose facets sit only on `remoteItem` is a named skip, not a Personal Vault entry (#1286).

## Work

1. Remove the `include_shared` code path and the `sharedWithMe` call; keep reading the key only to log one WARN per process: `include_shared is retired: add a shortcut to My files to sync a shared item` (wording to settle in review).
2. The stored `shared:` rows: owner question Q4 (recommended: keep them held, never deleted or uploaded, and say so in the migration note).
3. Migration note in the docs and the release notes; remove the key from `config.example.toml` and the schema, or mark it retired.
4. `profile set include_shared` answers `key_retired`.

## Tests

- `a profile with include_shared = true logs one WARN and lists only its own drive`
- `stored shared rows are neither deleted nor uploaded after the retirement`
- `no request goes to sharedWithMe`
- `profile set include_shared is refused as retired`

## Size

S to M.
```

### #36 (new body; drop the `epic` label)

```markdown
## State (2026-12-11)

Everything of this epic is on `main` except IG-6, and the user documentation landed with #1381. What is left is one small CLI command and one owner decision, so this is no longer an epic.

## Left

1. **IG-6: `unidrive ignore check <path> [--json]`**: prints whether the path is ignored, which rule file and line decided it, and the layer (built-in, `exclude_patterns`, `.gitignore`, `.unidrive.ignore`). It reuses the logic behind the `ignore.explain` verb (`IgnoreRpcHandler.kt`) and works with or without a daemon.
2. **IG-5: IPC verbs beyond `ignore.explain`**: owner question Q12 (recommended: none until a client asks).

## Tests

- `ignore check names the rule file and line that ignores a path`
- `ignore check says not ignored for a path no rule matches`
- `ignore check honours a negation in a closer rule file`
- `ignore check on a path outside the profile fails with a usage error`

## Size

S.
```

### #1028 (only if the owner keeps it; Q1 recommends closing)

Done since the body of 2026-12-01: item 9 (#1382, measured: no level beats `zip-9` outside the same-binary control band, the level stays), item 10 (#1396, a virtual-thread executor built, measured and not taken: the only gain is four idle platform threads; the bench tests stay), item 17 (#1379, JDK 27 notes). Item 16 is answered by the measurement on #1392 ("pre-extracting the SQLite native library gains nothing measurable"). Left: the `jvm-tune` search with owner-signed fitness weights, and the read-only investigation of `IpcReadSelector.run`'s repeated OSR recompiles (comment of 2026-12-10), which #1415 R9 already lists.

### After the open pull requests merge (closing comments)

- **#1454:** done by #1470. The loop ends only where the shipped unit template (`SuccessExitStatus=78 143`) is deployed; an installed unit that lists only 143 needs a redeploy.
- **#1449:** #1470 does item 1 (the front-end waits out the keyring). Item 2, the unit's start limit, is Q3; recommended: close with #1470.
- **#1455:** #1470 does item 1 (the timeout carries the log tail and names a live holder) and corrects the spawn-log KDoc. Rewrite the body to items 2 to 4: one INFO line per shutdown phase with its duration; two or three generations of `daemon-spawn.log` (today `DetachedSpawn.kt` keeps one); then the behaviour fix once the lines have named the slow step. Items 2 and 3 are agent-ready.
- **#1452:** done by #1469. Item 4 (an edit of a cloud-backed row is counted as in sync while its upload runs) was left out on purpose; file it only if a front-end needs it.
- **#1453:** done by #1465. The clean follow-up (keep Graph's error `code` as a field of `GraphApiException`, so `RemoteErrors.isNotAFolder` stops matching body text) is optional.
- **#1456:** done by #1467.
- **#1323:** closes when #1429 (row 3) merges; #1430 (row 4a) merged on 2026-12-11.

### Small updates

- **#1457:** drop fix item 3 (a file path answered from metadata): #1465 does it for OneDrive. Items 1 and 2 stay.
- **#1207:** tick §6 "`StagedDownload.kt:71` still calls `Files.createDirectories`": done by #1378.
- **#265:** status: slice E1 (#1223) and E2 (#1397, `EngineCoreHost` in `:app:engine-core`, `SyncEngine` runs on it) are merged, and #266 is closed without a bump, so nothing blocks E3. Left: E3, `DaemonRuntime` builds only the core host for a mount profile (it still builds `SyncEngine` and `MountEngine.over(engine)`, `DaemonRuntime.kt:400`, `:436`); E5, `IpcServer`/`IpcAuth`/`ProcessLock`/`ProfileMode` out of `:app:sync`; E7, `checkModuleEdges` refuses `:app:hydration → :app:sync` in the test scope. Sequence it against #1461 (Q9).
- **#1440:** no change. Both halves are agent-ready: dropping `name` (the PR stays draft until the owner's live create check) and the single-read fingerprint (independent).

## Label changes

| Issue | Change | Reason |
|---|---|---|
| #1407 | remove `P1` | It carries both `P1` and `P2`; the owner raised it to P2 on 2026-12-10. |
| #265 | add `ready for development` | Unblocked: #266 closed on 2026-12-10, E1 and E2 merged; option A decided 2026-11-21. |
| #1457 | add `ready for development` | Items 1 and 2 (stderr note, docs) need no decision; the wording is in the issue. |
| #1458 | add `ready for development` | The design is decided in the issue (warn, never refuse, never log the account name) and testable offline with `account_name` fixtures. |
| #1455 | add `ready for development` (after #1470 merges) | Items 2 and 3 are specified diagnostics; only item 4 waits for their evidence. |
| #36 | remove `epic`, add `ready for development` | One S command is left (IG-6); IG-5 goes to the owner. |
| #1461 | add `enhancement` | No type label. Not `ready for development`: Q6 to Q9 first. |
| #1250 | remove `post-0.0.4` | A release label that no longer means anything (v0.0.6 is out); the issue is decided and agent-ready. |
| #1365 | remove `ready for development` (unless Q2 closes it) | The open part is an owner-run measurement on Windows against a real provider; the code lever (#1367) is merged. |
| #1028 | remove `ready for development` (if kept, Q1) | What is left is an owner sign-off and an item #1415 already tracks. |
| #963, #20, #1300, #1410 | none (closing) | They carry `ready for development`; it goes with the close. |

Checked and kept as they are: `ready for development` on #390, #850, #968, #1159, #1172, #1250, #1269, #1319, #1324, #1385, #1386, #1387, #1392, #1406, #1407, #1412, #1413, #1426, #1440, #1441 (agent-startable now) and on #1449 to #1454 and #1456 (in progress in open PRs). Not ready, kept: #22, #189, #1409 (owner steps or a bench host), #1444, #1445, #876, #1199, #1160 and the other `post-MVP` issues (deferred by the owner).

## Owner questions

Recommended option first.

**Q1. #1028: close the runtime-image remainder?** Items 9, 10 and 17 are done; item 16 is answered by #1392's measurement; the OSR item is in #1415 R9.
- (a) Close #1028; move the `jvm-tune` search to #1415 as a hypothesis.
- (b) Keep #1028 for the `jvm-tune` search; the owner signs off the fitness weights first.
- (c) Keep it and also pre-extract the SQLite library at install.

**Q2. #1365: kernel time and small socket writes on Windows.** #1367 made uploads leave in whole TLS records (16,405 bytes each, seen 2026-12-10); the remaining stalls point at the uplink, which only an owner-run Windows measurement can settle.
- (a) Close #1365 as answered by #1367; add the stall measurement to #1415 as a hypothesis.
- (b) Keep it open for the owner-run measurement (script prepared by an agent).
- (c) Close without follow-up.

**Q3. #1449: does the mount unit need a start-limit change once #1470 waits out the keyring?** With #1470, a keyring locked under 10 min costs no failed start; one locked for an hour still uses five attempts.
- (a) Close #1449 with #1470; no unit change.
- (b) Widen `StartLimitIntervalSec` so five 10-minute waits fit (for example 2 h).
- (c) After the wait, exit 75 and restart with a long `RestartSec`.

**Q4. #1247: what happens to stored `shared:` rows when `include_shared` is retired?**
- (a) Keep them held: never deleted, never uploaded; the migration note says the local `Shared` folder can be removed by hand.
- (b) Drop the rows and the local copies at the first start, with one notice.
- (c) Drop the rows and keep the local copies (in mirror mode they would then upload as new files unless excluded).

**Q5. #1450 (merged with #1451): what does `pin` mean on a mount profile?**
- (a) A stored rule: the daemon reads `pin_rules`, sets `isPinned` on matching rows now and on new rows later, and hydrates them eagerly (OneDrive's "always keep on this device"); old inert rules become live.
- (b) A one-time row match: set `isPinned` on the rows that match now, hydrate them, store no rule; clear the old `pin_rules` of mount profiles once.
- (c) Lazy: set `isPinned`, keep the copy once it is read, download nothing up front.

**Q6. #1461: the CLI command name.**
- (a) A new command name plus `unidrive` as an alias for a stated deprecation period.
- (b) Keep `unidrive` as the command (an internal identifier, not a product name).
- (c) A hard rename with no alias.

**Q7. #1461: the config and data directory (`~/.unidrive` and the Windows equivalents).**
- (a) Keep it as an internal path; document it.
- (b) Migrate on first start, leaving a pointer behind.
- (c) A new path for new installs only; existing installs keep the old one.

**Q8. #1461: environment variables, unit, launcher and jar names.**
- (a) Keep `UNIDRIVE_*` and the unit, launcher and jar names (internal), rename only what is shown as a product name.
- (b) New prefix and names, with the old variables still read and the old units shipped as aliases for a deprecation period.
- (c) Rename everything at once with a migration script.

**Q9. #1461: when does the rename land, given the open PRs and the planned many-file changes (#265 E3/E5, #1269)?**
- (a) Now: repository, README, site and release texts only (few files, no code paths); identifier renames, if any, after the current wave merges.
- (b) One freeze window for everything after the open PRs merge.
- (c) After the MVP release.

**Q10. #1007 and #1008: own name format or Cryptomator-compatible?** #1442 tied name encryption to `aes-gcm-sym` (UniDrive's own content format); #1008 was the spike that should decide compatibility before a format is frozen.
- (a) Run #1008's localfs spike before #1007 freezes its format.
- (b) Build #1007 on UniDrive's own format and close #1008 as not pursued.
- (c) Both: own format now, a Cryptomator-compatible algorithm later as a separate id.

**Q11. #1161: the six log sites the name-based guard cannot see.**
- (a) Convert them by hand with a review note; no new tooling.
- (b) Build a type-aware detekt rule that finds a path-typed argument whatever its name.

**Q12. #36 IG-5: IPC verbs beyond `ignore.explain`.**
- (a) None until a client asks; drop IG-5.
- (b) `ignore.rules` with a generation number.
- (c) `ignore.rules` and `ignore.check`.

## Owner steps (an action, no decision)

- #189: set the repository secrets for the nightly live jobs (they still pass by skipping).
- #22: run the prepared live check on the test account; then the walk concurrency goes to 8.
- #1440: the live check that a create without `name` succeeds and lists, before the PR leaves draft.
- #1441: restart the bench daemon with the new flags and run six cells (needs the vault passphrase).
- #1409: a warm S3 mount daemon on the bench host for the JFR and fsync count.
- #1461 (from #26): the clean-machine smoke test against the new site and the infra teardown.

## Every open issue

| # | Verdict | Ready | Note |
|---|---|---|---|
| #5 | live, epic | no | Post-MVP successor engine; nothing to build now. |
| #20 | close, stale | — | See above. |
| #21 | live, epic | no | Engine side complete; waits on the Windows client gate. |
| #22 | live | no | Owner live check, then a one-line default change. |
| #26 | merge into #1461 | — | M3. |
| #32 | live | no | Post-MVP; the launcher change meets #1461's launcher names. |
| #36 | rewrite | yes | IG-6 only; Q12. |
| #43 | live | no | Post-MVP provider. |
| #44 | live | no | Post-MVP provider. |
| #49 | live | no | Post-MVP; owner's Dropbox key. |
| #189 | live | no | Owner secrets. |
| #265 | live | add | E3, E5, E7 left; Q9 for sequencing. |
| #359 | live | no | After the MVP. |
| #390 | live | yes | Count green `flakyTest` runs, then lift the quarantine (decided). |
| #850 | live | yes | Not started (no `RemoteVersions` in code). |
| #874 | live | no | Owner keys, post-MVP. |
| #875 | live | no | Post-MVP. |
| #876 | live | no | Post-MVP (owner 2026-12-10). |
| #886 | live | no | Post-MVP. |
| #887 | live | no | After #886. |
| #963 | close, done | — | Spec already documents it. |
| #968 | live | yes | Decided (S3: copy onto itself); not started. |
| #1005 | live | no | #1018 step 7. |
| #1007 | live | no | #1442 landed the opt-in switch; the format waits (Q10). |
| #1008 | live | no | Q10. |
| #1012 | live | no | Post-MVP. |
| #1018 | live, epic | no | Order unchanged; #1317, #1368 and #1442 merged since 2026-12-04. |
| #1021 | live | no | Post-MVP. |
| #1028 | Q1 | remove | Mostly done. |
| #1133 | merge into #1160 | — | M2. |
| #1159 | rewrite | yes | Two new Windows classes. |
| #1160 | survivor of M2 | no | Parked. |
| #1161 | rewrite | yes | Guard, `app/sync`, INFO. |
| #1172 | live | yes | Measurement on a large local tree (Windows for the attribution). |
| #1199 | live | no | Post-MVP. |
| #1207 | live, epic | no | Tick §6 StagedDownload. |
| #1247 | rewrite | yes | Retirement; Q4 for the stored rows. |
| #1250 | live | yes | Remove `post-0.0.4`. |
| #1269 | live | yes | Not started (no comment ratchet in `check`). |
| #1300 | close, done | — | Endpoint refuses connections; handled by #1399, #1439. |
| #1319 | live | yes | Only the post-purge refresh is done (#1321). |
| #1323 | in progress | — | Closes with #1429. |
| #1324 | live | yes | Not started. |
| #1365 | Q2 | remove | Code lever merged (#1367). |
| #1385 | live | yes | Not started. |
| #1386 | live | yes | Not started (`VaultJson.kt:323` still uses `vault.write`). |
| #1387 | live | yes | Not started. |
| #1392 | live | yes | #1401 did `--version` and the trained cache; the vault skip in the one-shot provider path (`Main.kt:360`, `:374`, `:395`) and lazy picocli are left. |
| #1406 | live | yes | Prerequisite of #1407. |
| #1407 | rewrite | yes | Remove P1; item 1 only. |
| #1409 | live | no | Bench host measurement. |
| #1410 | close, done | — | #1463. |
| #1411 | close, done | — | #1400; item 4 in #1415. |
| #1412 | live | yes | `CredentialStore.load` still rethrows on a failed migration. |
| #1413 | live | yes | All three items open. |
| #1415 | live, epic | no | PoC list. |
| #1426 | live | yes | The full-scan loop (`Reconciler.kt:704-728`) still lacks the guard. |
| #1440 | live | yes | Draft PR until the owner's live check. |
| #1441 | live | yes | No `TrimNativeHeapInterval` anywhere yet. |
| #1443 | close, stale | — | Superseded by this file. |
| #1444 | live | no | Post-MVP. |
| #1445 | live | no | Post-MVP. |
| #1449 | in progress | — | #1470; Q3. |
| #1450 | survivor of M1 | yes | After #1468. |
| #1451 | merge into #1450 | — | M1, after #1468. |
| #1452 | in progress | — | #1469. |
| #1453 | in progress | — | #1465. |
| #1454 | in progress | — | #1470. |
| #1455 | in progress | add after #1470 | Items 2 to 4 left. |
| #1456 | in progress | — | #1467. |
| #1457 | live | add | Drop item 3. |
| #1458 | live | add | |
| #1461 | survivor of M3 | no | Add `enhancement`; Q6 to Q9. |

## Applied on 2026-12-11

- Closed as done, with the evidence above: #1410, #1411, #1300, #963.
- Merge M2: #1133 closed into #1160 (new title and state section; the earlier body is kept below it).
- New scope sections, with the earlier body kept below them: #1161, #1247, #36 (`epic` removed; `enhancement` and `ready for development` added).
- Comments: #1159 (the two new Windows failures), #1407 (scope; #1406 is its prerequisite), #265 (E3 unblocked), #1457 (item 3 dropped), #1207 (§6 done by #1378).
- Label changes from the table above, plus area labels: `daemon` on #1441, #1445, #1319, #1324, #265; `logging` on #1324, #1161; `engine` on #265, #1365, #1172, #1247; `security` on #1008. Descriptions added to `engine`, `daemon`, `logging` and `baseline-raise`.
- Stale text fixed in issue bodies: #21 (latest release), #1461 (private tracker number removed), #22 (#1218 merged), #1018 (#47 closed, ranged-download SPI landed in #1128), #5 (every child closed).
- Not applied, waiting for the owner or for a PR: #20 and #1443 (close), M1 (after #1468), M3, Q1 to Q12, deleting the `post-0.0.4` label, the closing comments after the open PRs merge.

## Owner answers (2026-12-11), applied

- #20 and #1443 closed. M3 applied: #26 closed into #1461. Label `post-0.0.4` deleted. M1 waits for #1468.
- Q1 #1028: kept; the `jvm-tune` search after the weights sign-off, plus SQLite pre-extraction at install (measure before and after).
- Q2 #1365: closed; the stall measurement went to #1415.
- Q3 #1449: no unit change; closes with #1470.
- Q4 #1247: stored `shared:` rows stay held.
- Q5 #1450: `pin` on a mount profile is a stored rule, eager.
- Q6 to Q9 #1461: the CLI command `unidrive` stays; `~/.unidrive` stays (documented); env vars become `UD_*` with `UNIDRIVE_*` still read, units and jar renamed with aliases, the launcher keeps its name `unidrive`; one freeze window after the open PRs merge.
  - Superseded on 2026-12-12 by the "Decided state (2026-12-12)" in #1461; see the note at the top.
- Q10: #1008's spike before #1007 freezes its format. Q11: the six #1161 sites by hand. Q12: IG-5 dropped.
- Docs: the ops workflow scripts removed (PR #1473); `docs/releases/` removed, a provider table in the README and `mode` in the example config (PR #1472). S3 environment keys: the env path is dropped, filed as #1475.
