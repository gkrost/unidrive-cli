# Plan for agents: the observations of the 2026-12-08 test drive

Checked against `origin/main` at c3fca561 on 2026-12-08. The four items are open and unchanged since they were filed; no
pull request touches their files. Every line number below is from that commit: fetch before the first edit.

**State (2026-12-11).** The plan is spent. Lanes 1, 2, 5 and 6 landed: #1376, #1377 and #1375 (engine side) closed on
2026-12-10, and lane 6's script merged as PR #1431 on 2026-12-09. Lanes 3 and 4 belong to #1161, which is still open with a
widened scope — the owner decision of 2026-12-10 on #1443 adds INFO lines that name a cloud path to what is hashed — so their
remaining work continues there, not from this document. The readiness wave took the lanes this plan queued behind; do not
start anything from this plan. The anchors below are historical (measured at c3fca561 on 2026-12-08).

**State (2026-12-09).** `origin/main` is at f591fa2c (#1384, test and documentation files only), so the anchors below stand. The
readiness wave of the same day took five of the six lanes before this plan ran: #1376 and #1377 are with agents since the
morning, the key wiring of lane 3 is queued behind them, and the `sync` group and lane 5 wait there behind E2 — which is being
cut now on `SyncEngine.kt`, so D3's premise that no E slice exists no longer holds. Only lane 6 is unclaimed; its workflow is
`testdrive-l6-space-counter-2026-12-09.workflow.ts` (removed 2026-12-11; in the git history) and runs lane 6 alone. Do not start lanes 1 to 5 from here
without the owner's word.

Grounding turned up one more thing, now on #1161 as a comment: **no production code calls `LogPath.use`**, so the per-install
key of the decision of 2026-12-05 is never made and the eight existing hash sites hash under a key that lives for one process.
It is lane 3, ahead of any further conversion.

How an agent works a lane: `docs/dev/specs/ipc-model-and-engine-split-dev-plan.md`, section 5 (worktree, first push with the first
green test, one named test per invariant, gate, review pinned to the head, PR body). This document adds only what differs.

## Lanes

| Lane | Issue | Branch | What | Starts | Watch for |
|---|---|---|---|---|---|
| L1 | #1376 | `fix/1376-sweep-landed-delete-unknown-path` | The spec says a re-approved delete whose first attempt landed answers `unknown_path` (done); the pin test holds the reply. | at once | `IpcErrorTokenDocTest` reads section 7 of the spec. No wire change. |
| L2 | #1377 | `fix/1377-relocate-declined-exit-pinned` | A declined confirmation of `relocate --delete-source` exits 0: pinned, and the option's help says so (decision D1). | at once | `runRelocate` has a 247-line cap; the help text is outside it. |
| L3 | #1161 | `fix/1161-logpath-key-wired-at-start` | `LogPath.use` at the two process starts; the per-install key is made and used. | at once | `Main.kt` 999 lines, `DaemonRuntime.kt` 1220 of 1233. |
| L4 | #1161 (S7, `sync` group) | `fix/1161-log-paths-sync-refusals` | The three `SyncEngine` WARN lines that name a path: hash at WARN, clear path and full message at DEBUG (D2, D3). | at once | `SyncEngine.kt` is at its cap, 5265; it only shrinks. The console lines are not this lane's. |
| L5 | #1375, engine side | `fix/1375-space-refusal-names-the-figures` | A storage-space refusal names the drive's usage figure and the file's size, without the path, and the WARN line prints it. | after L4 merges | `InternxtProvider.kt` 6327 of 6330: the helper goes to `InternxtUploadChecks.kt`. |
| L6 | #1375, upstream | — (the local evaluation repository of the self-host spike) | The bridge's space counter: trace, reproduce with numbers, patch, verify on the local stack, leave a proposed upstream text (D4). | at once | Docker acts on another host without `DOCKER_CONTEXT=rootless`; database reads by inclusion list. |

Five lanes at once at most (L1, L2, L3, L4, L6): their files are disjoint — L1 a hydration test and two specs, L2 the relocate
command and its test, L3 the two process starts, L4 `SyncEngine.kt`, the guard baseline and engine tests, L6 another repository.
The Gradle locks serialise the builds anyway.

### Size budget of the files involved (lines now, of the baseline)

| File | Now | Baseline | Consequence |
|---|---|---|---|
| `SyncEngine.kt` | 5265 | 5265 | no growth; L4 shrinks it, then `./gradlew sizeRatchetLower` |
| `InternxtProvider.kt` | 6327 | 6330 | three lines; L5 keeps its call site at the same size |
| `DaemonRuntime.kt` | 1220 | 1233 | thirteen lines; `lifecycle` has its own cap of 806 |
| `Main.kt` | 999 | not listed | read the ratchet's threshold rule before adding a line |
| `RelocateCommand.kt::runRelocate` | — | 247 | L2 edits nothing inside it (option A) |

## L1 — #1376: the re-approved delete answers `unknown_path`

**Anchors.** `docs/dev/specs/ipc-write-protocol.md`: the paragraph of 3.11 at lines 831–835 (it ends "… it asks the user for a
new approval (gkrost/unidrive-cli#1356)."), and the token row at line 1228, `| unknown_path | row-lookup verbs | no such row (ENOENT) |`.
`docs/dev/specs/presence-destructive-verbs-design.md:236`, the client paragraph. The test class is
`core/app/hydration/src/test/kotlin/org/krost/unidrive/hydration/DeleteSweepAuthorizationsTest.kt`; the pin goes next to
`a_landed_mark_that_cannot_be_written_answers_spent_in_process_and_refuses_after_a_restart` (line 769).

1. Worktree `.wt/1376-sweep-landed-unknown-path`, cut from a freshly fetched `origin/main`.
2. The pin test first, with the text of the issue: `a_new_approval_for_an_item_whose_first_delete_landed_answers_unknown_path`.
   It was green on 0b891030 (the class: 51 tests). **It must be green as it is** — a pin, not a red test. If it is red, stop and
   report: the reply moved since.
3. Prove the pin bites: in a commit that is never pushed, let `HydrationImpl.unlinkRow` answer a missing row with ok, run the
   class, see the pin fail, revert.
4. The sentences:
   - 3.11, after "it asks the user for a new approval": that new approval's delete of the same path answers `unknown_path` when
     the first delete landed after all — the delete is done, the client settles it.
   - The token row: the verbs column gains "a delete that carries a `sweep_id`"; the meaning gains the same sentence. **Leave the
     first column as `unknown_path` alone**: `IpcErrorTokenDocTest` takes the backticked words of the first column of every row
     that starts with "`| `" and requires each to be a registry token.
   - The design's client paragraph: the same sentence.
5. Gate: `:app:hydration:test --tests '*DeleteSweepAuthorizationsTest*'`, `:app:cli:test --tests '*IpcErrorTokenDocTest*'`,
   `./gradlew checkModuleEdges sizeRatchet -PsizeRatchetBase=origin/main`, `:app:hydration:detekt`.
6. PR: `Closes #1376`. State that the contract level does not move (no reply changes). Name the invariant in the body: if the
   pin is removed or loosened, a change to the reply or to the token row passes silently.

The issue's alternative — `{"ok":true,"spent":true}` for a path that is already gone — is not built; the issue recommends
`unknown_path` because the other lets an approval cover a delete it never ran.

## L2 — #1377: the declined confirmation of `relocate --delete-source`

**Anchors.** `core/app/cli/src/main/kotlin/org/krost/unidrive/cli/RelocateCommand.kt:429-434` (inside `runRelocate`, which starts
at line 110): `print("\nDelete source files? Type 'yes' to confirm: ")`, `val confirm = readlnOrNull()`, `if (confirm != "yes") {
println("Aborted"); return }`. The option's text at line 67. The test
`RelocateCommandTest.a declined confirmation aborts the delete pass and nothing is deleted from the source` (lines 731–745)
asserts the text and that the source survives, not the exit code. There is no user document for `relocate`: `docs/user/` holds
`ignore.md` and `local-data.md` only.

Option A (decision D1, the default — it is #759's choice and the migration itself is done):

1. Worktree `.wt/1377-relocate-declined-exit`.
2. A new test beside the existing one, same arrangement: `a declined confirmation exits 0 because the migration itself is done`,
   asserting `r.exit` is 0. Green on `main`.
3. Prove it bites: `throw LifecycleError("cancelled", "nothing was deleted")` in a commit that is never pushed; the test must
   fail; revert.
4. The option's help text (line 67, outside `runRelocate`): add "declining leaves the source as it is and is not an error".
   Check whether a test pins the current text (`grep -rn "requires confirmation" core/app/cli/src/test`).
5. Gate: `:app:cli:test --tests '*RelocateCommandTest*'` plus any test that pins the help text, `checkModuleEdges sizeRatchet`,
   `:app:cli:detekt`.
6. PR: `Closes #1377`, with the decision named in the body. Say that `pending drop` (0) and `rm`, `trash` (1) still differ, out
   of scope here.

Option B, if the owner chooses it instead: replace the two lines `println("Aborted"); return` by
`throw LifecycleError("cancelled", "nothing was deleted")` (same number of lines inside `runRelocate`), the existing test's
`Aborted` assertion moves to the error output, its exit is 1, and the two tests are renamed to say so. `rm` and `trash` are the
idiom: `RmCommand.kt:254`, `:279`, `TrashCommand.kt:233`, `:395`.

## L3 — #1161: the per-install key is made at the two process starts

**Anchors.** `core/app/core/src/main/kotlin/org/krost/unidrive/io/LogPath.kt:44-54`:
`public fun use(configDir: Path, roots: Collection<Path> = emptyList())`; without it `current()` (line 76) falls back to a key
that lives for the process. `Main.kt:104` (`internal val baseConfigDir: Path`). The eight call sites:
`PresenceProofs.kt:388`, `InternxtProvider.kt:1014`, `:1030`, `:1055`, `:1065`, `InternxtSmallUpload.kt:203`,
`DeleteSweepAuthorizations.kt:420`, `UploadStateReadFailure.kt:20`. `LogPathTest` proves the helper once a key is given.

1. Worktree `.wt/1161-logpath-key`.
2. Tests first, through the real start paths and a temporary config folder:
   `a_start_makes_the_install_key_owner_only_in_the_config_folder`,
   `the_hash_of_a_path_after_a_start_is_the_hash_under_that_key` (compute the HMAC in the test from the key file and compare),
   `a_second_install_gets_its_own_key`, and one for the daemon start —
   `a_daemon_start_makes_the_install_key` (the daemon the contract corpus drives is the cheapest harness). All red on `main`.
3. The call: once where the one-shot commands have the config folder, once where the daemon start has it. The roots are the
   profiles' sync roots and mount roots; they matter to `LogPath.message` only, so a start that cannot know them yet calls `use`
   with the folder alone. Keep `Main.kt` under the ratchet's threshold and `DaemonRuntime.kt` within its thirteen lines and
   `lifecycle` within its cap: if a line does not fit, the call goes through an existing initialisation helper in another file.
4. Gate: the touched test classes of `:app:cli`, `:app:core:test --tests '*LogPathTest*'`, `:app:cli:test --tests '*LogPathGuardTest*'`,
   `checkModuleEdges sizeRatchet -PsizeRatchetBase=origin/main`, `:app:cli:detekt`; then `./gradlew check -PnoCoverage` once,
   alone — both start paths change.
5. PR: `Refs #1161` (part 2, first): the key of the decision of 2026-12-05 is made at the start.

**Stop and report** if neither start can take the call within the size baseline, or if the config folder is not known before
the first log line that hashes a path.

## L4 — #1161 (S7, `sync` group): the three `SyncEngine` WARN lines

**Anchors.** `core/app/sync/src/main/kotlin/org/krost/unidrive/sync/SyncEngine.kt`:
`handlePermanentDownloadFailure`, lines 5056–5061 (`log.warn("Permanent download failure for {}: {}: {} — quarantining row",
action.path, e.javaClass.simpleName, e.message)`); `handlePermanentUploadFailure`, lines 5112–5118; `deferForSpace`, line 5139
(`log.warn("Deferred {} to the next pass: {} ({})", action.path, reason, e.message)`). The console line under each
(`reporter.onWarning(...)`, lines 5062, 5119, 5140). The guard baseline
`core/app/cli/src/test/resources/log-path-guard-baseline.txt`, lines 87, 88 and 96 (31 `SyncEngine.kt` sites are listed in all).
`LogPathGuardTest`: `every site that names a path is listed in the baseline or converted`, `the baseline lists no site that no
longer exists`. `RemoteContentRefusedDownloadException` carries `val reason: String` (`ProviderException.kt:97-102`).

Why `e.message` cannot stay at WARN: `LogPath.message(text)` hashes only a text that is one path under a known root and
redacts URLs otherwise, so a cloud-relative name inside a sentence passes it in clear — the case the comment on #1161 shows.

1. Worktree `.wt/1161-log-paths-sync-refusals`.
2. Shape (D2): each WARN carries `LogPath.of(action.path)` and a path-free reason: `reason` where the type has one
   (`RemoteContentRefusedDownloadException`, `NameRefusedException` — its `sibling` is a name and is not printed), otherwise
   the exception's simple name; `InsufficientLocalSpaceException` keeps its two numbers. A DEBUG line beside each WARN carries
   the clear path and the full message. The console lines are the `cli` group's slice and do not change:
   `XtraUploadDigestTest.kt:145`, `:169`, `:191` pin their text.
3. Tests, one per invariant (look in `SyncEngineWarnContextTest.kt` for the capture helper; the behaviour tests are
   `SyncEngineTest` line 137, `permanent upload refusal is skipped until local content changes`, and line 5661, `permanent
   download failure quarantines row and stops retry on next pass`):
   `a_permanent_download_failure_warns_with_the_path_hash_and_no_clear_name`,
   `a_permanent_upload_refusal_warns_with_the_path_hash_and_no_clear_name`,
   `a_deferred_transfer_warns_with_the_path_hash_and_no_clear_name`,
   `the_clear_path_and_the_full_message_are_logged_at_debug_beside_each_warn`,
   `a_refusal_that_carries_a_reason_names_the_reason_in_the_warn`.
4. The baseline loses lines 87, 88 and 96. That is the guard's red check: with the conversion in place the exactness test
   fails until they are gone; with one site put back `a new warn with a path argument fails the guard` fails.
5. The file only shrinks (three sites of 6, 7 and 1 lines become about 4, 4 and 2): run `./gradlew sizeRatchetLower` and commit
   the new number.
6. Gate: the touched classes of `:app:sync`, `:app:cli:test --tests '*LogPathGuardTest*'`, `:app:xtra:test --tests
   '*XtraUploadDigestTest*'`, `checkModuleEdges sizeRatchet -PsizeRatchetBase=origin/main`, `:app:sync:detekt`; `check` once, alone.
7. PR: `Refs #1161` (S7, `sync` group, three of its 31 sites). The body names D3.

**Ordering (D3).** The security plan puts the `sync` group behind E2 of the engine split because `SyncEngine.kt` is E1 and
E2's file. No E slice is cut: no branch exists and `core/app` has no engine module. These three sites are the ones a live log
showed in clear; the rest of the group waits for E2 as planned. A lane that later touches `SyncEngine.kt` merges `main` first
and keeps the merged tree's baseline values.

**Stop and report** if a site needs more lines than it frees, or if DEBUG cannot be captured under the engine's test log config.

## L5 — #1375, engine side: the space refusal names both figures

**Anchors.** `core/providers/internxt/src/main/kotlin/org/krost/unidrive/internxt/InternxtProvider.kt:1348-1353`: on
`isMaxSpaceUsed(e)` (`InternxtUploadChecks.kt:20`, 420 "Max space used") it throws
`InsufficientRemoteSpaceException("Internxt refused the upload of $remotePath: the account's storage is full (${e.statusCode}: …)")`.
`CloudProvider.quota(): QuotaInfo` (`CloudProvider.kt:432`); `QuotaInfo(total, used, remaining)` (`QuotaInfo.kt:3-7`);
`InternxtProvider.quota()` at line 4995.

1. Worktree `.wt/1375-space-refusal-figures`, cut after L4 merged.
2. On the 420, read the drive's usage once (`api.getQuota()`); a read that fails leaves the refusal as it is. Give the
   exception a path-free `detail`: the status and its sentence, the usage figure that remains, the size the file needs.
   `deferForSpace`'s WARN (converted in L4) prints `detail` where it is present. The message shown to the user keeps the path.
3. The text is built by a function in `InternxtUploadChecks.kt` — its header says why that file exists — and the call site in
   `InternxtProvider.kt` stays the same size (three lines of headroom).
4. Tests: `:providers:internxt` — `a_max_space_refusal_names_the_drive_s_usage_and_the_file_size`,
   `a_quota_read_that_fails_leaves_the_refusal_as_it_was`; `:app:sync` —
   `a_space_refusal_warns_with_the_provider_s_figures_and_no_clear_name`.
5. Gate: the touched classes of `:providers:internxt`, `:app:sync`, `:app:core`, `checkModuleEdges sizeRatchet`, detekt of the
   three modules.
6. PR: `Refs #1375`. The upstream half stays open on the issue.

## L6 — #1375, upstream: the bridge's space counter

Runs in the local evaluation repository of the self-host spike, `~/dev/git/unidrive-internxt-eval` (no remote), and on the
stack it runs on this machine. Nothing is pushed or posted: the patch and a proposed upstream text are left in that repository.

**Anchors (the pinned trees in `upstream.lock`).** `upstream/bridge` at 7d7c75a4: the check in `lib/core/buckets/usecase.ts:393-407`
(multipart) and `:536-563` (single part) — with `migrated`, refuse when `maxSpaceBytes < totalUsedSpaceBytes + bucketEntrySize`;
the counter grows in `createEntry` (`lib/core/bucketEntries/usecase.ts:207-226`) and shrinks only in `removeEntry`
(`:231-256`); the increment itself is `MongoDBUsersRepository.ts:109-117` (`addTotalUsedSpaceBytes`, `lib/core/users/Repository.ts:10`);
the gateway routes at `lib/server/http/gateway/controller.ts:257` and `:292`. Tooling: `yarn build` (tsc), `yarn test` (jest; the
mongo and e2e folders are ignored). `upstream/drive-server-wip` at 10d7521b: the bridge client is
`src/externals/bridge/bridge.service.ts`; files that name the bridge: `src/modules/file/file.repository.ts`,
`file.module.ts`, `src/modules/thumbnail/thumbnail.usecase.ts`, `src/modules/user/user.repository.ts`. The drive's usage
figure: `src/modules/user/user.controller.ts:1253` (`GET /users/usage`). Stack scripts: `scripts/build.sh`, `up.sh`,
`repro-observations.sh`, `unidrive-sandbox.sh`.

1. **Trace, read-only.** Which drive paths remove or trash a file, and which of them reach the bridge's `removeEntry`. A table:
   path → bridge call → counter moves or not.
2. **Reproduce with numbers, before any change.** A script beside `scripts/repro-observations.sh` that prints, after each step,
   the bridge's counter for the throwaway user, the drive's usage figure and the sum of the user's file rows by status; then
   uploads small files (at most 4 MiB each: the account is refused above about 5 MiB), trashes them through the drive, purges
   the trash. Expected today: the counter does not move on trash or purge.
3. **Patch.** Every path that removes a file subtracts from the counter, or calls the one that does; the check and the drive's
   figure agree. A unit test per fixed path. The patch lives as a file under `patches/` and on a branch of a scratch clone of the
   upstream tree — the pinned trees under `upstream/` stay as they are.
4. **Verify.** Rebuild the bridge image of the local stack from the patched tree and run the script again: the counter drops on
   trash and purge; a 16 MiB upload passes when the drive's figure says there is room.
5. **Record.** A dated results entry and a new row after W14 in `docs/spike-plan.md` (a `wip(docs)` commit, as the repository
   is kept), and the proposed upstream issue text under `docs/upstream/`.

**Rules of this lane.** `export DOCKER_CONTEXT=rootless` is the first line of every command that mentions `docker`: without it
the command acts on another machine. `docker info --format '{{.Name}}'` must show this machine before anything is changed. Only
the bridge's image is rebuilt; no other container is removed or recreated. Documents are read out of the stack's databases by an
**inclusion list** of fields — an exclusion list once printed a password hash. The throwaway account only.

**Stop and report** if the stack is not running, if the bridge image cannot be built from the pinned tree, or if the patch would
need a schema change.

## Decisions, with the default an agent takes

| | Question | Default, and why |
|---|---|---|
| D1 | #1377: a declined confirmation of `relocate --delete-source` — exit 0, or `cancelled` with exit 1 like `rm` and `trash`? | **Exit 0**, pinned (L2 as written). #759 chose it, and the migration itself has succeeded; the remaining difference is between `pending drop` and `rm`/`trash`. |
| D2 | #1161: what stands in the WARN instead of `e.message`? | **The exception's simple name, plus `reason` where the type has one; the full message at DEBUG.** The issue's own rule. The alternative — stripping names out of a sentence — has no trustworthy boundary (#1327's finding). |
| D3 | May the `sync` group of S7 start before E2? | **Yes, for these three sites**; the rest waits as planned. No E slice is cut, and the file only shrinks. |
| D4 | L6: may the agent rebuild the bridge container of the local stack, and set the throwaway account's counter to a known value for a clean baseline? | **Both, on the local throwaway stack only.** Nothing is posted upstream. |
| D5 | Is L3 (the key wiring) part of this run? It is not in the four items. | **Yes.** Without it every site S7 converts re-hashes the same path on each restart. |

## Gate on this machine

From `core/` (the wrapper is `core/gradlew`), under both locks, output kept out of the transcript:

```
flock -w 1800 ~/.cache/unidrive-gradle-gate.lock flock -w 1800 ~/.gradle/unidrive-build.lock \
  ./gradlew --console=plain -q -PnoCoverage --offline <tasks>
```

The init script prints one line per suite (`Tests: N, Failures: N, Skipped: N`); a failure's text is in the XML under the
module's `build/test-results`. Before "ready for review": `./gradlew check -PnoCoverage` once, alone on the machine.

## Housekeeping, on a word

- `.github/workflows/build.yml:164`: `docs_read_by_tests` does not list `docs/dev/specs/ipc-write-protocol.md`, which
  `IpcErrorTokenDocTest` reads. A change to that spec alone skips CI. L1 is not affected (it changes a test too).

## Not in this run

- #1385 and #1386, filed the same evening and not triaged. #1386 carries a red test and a fix verified for its JSON path.
- Windows checks (`check-windows` is nightly) and the live providers.
- The other 28 `SyncEngine.kt` sites of S7, and every other group of S7: behind E2, as the security plan says.

No workflow script is written for these lanes. Each brief above is complete enough to be dispatched as it stands.
