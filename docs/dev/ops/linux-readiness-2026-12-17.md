# Linux issues: development readiness (2026-12-17)

**Owner answers 2026-12-17, later the same day:** all twenty questions were answered with the recommendation, and every action was allowed. What was applied is in the last section.

Written first as a proposal for the maintainer: every close, comment, label and new issue below.

- Base: `universal-drive-core` at `origin/main` `0f635156e` (IPC contract level 38) and `unidrive-mount-linux` at `origin/main` `097d632`. Every "done" claim was read in the code or in `git log`, not in issue text. The local `main` checkouts are behind (`94c6ef564`, `0abd8b5`); nothing was read from them.
- Input: the 63 open issues of the engine with all comments, the 14 open issues of the mount with all comments, the merged pull requests that name them, and one read-only look at the live install on sg5.
- "Linux-specific" has no label in either repository. Taken: issues whose code or host is Linux (Secret Service, glibc, systemd, the FUSE co-daemon), and issues whose open part is the Linux mount stack. Not taken: issues only measured on Linux whose code is shared and whose open part is not Linux (#1028, #1172, #1544, #1560).

## Summary counts

| | Engine | Mount |
|---|---|---|
| Open issues | 63 | 14 |
| Linux-specific, taken here | 14 (#1412, #1413, #1392, #1441, #1484, #1455, #1407, #1409, #1549, #1548, #1521, #1324, #1415, #1480) | 14 |
| Fixed on `main` and closable without a decision | 0 (each has a leftover that needs a word) | 6: #91, #112, #123, #124, #65, #77 |
| Agent-ready now | 2 slices: the decided vault skip of #1392, #1548 once its form is chosen | 1: #135 items 2 to 4 |
| Agent-ready after one owner decision | 5: #1412, #1413, #1455, #1549, #1324 | 4: #101, #135 item 3, #121, #70 |
| Gated on an owner measurement | 2: #1441, #1409 | 2: #128, #139 |
| Gaps with no issue | 2 on the mount side: streaming reads, the frozen-names pin test | |

## Engine (`gkrost/universal-drive-core`)

| Issue | P | Labels | Verified state at `0f635156e` | Readiness |
|---|---|---|---|---|
| #1412 locked gnome-keyring | P2 | bug, security, ready | PR #1534 merged 2026-12-14, ships in v0.0.7: a plain token loads with one WARN, the probe answers `OK` / `NOT_INSTALLED` / `NO_SESSION_BUS` / `HEADLESS` / `LOCKED` (`LinuxSecretServiceCredentialProtector.probe()`), the owner decisions D-A and D-B are in the PR body. Not built: proposal 3, the `[general] secret_service` / `UNIDRIVE_SECRET_SERVICE` switch and the `doctor` line (`DoctorCommand.kt` names no Secret Service). Proposal 4 is covered by the per-file WARN. | Q1 |
| #1441 glibc malloc arenas | P2 | bug, ready | PR #1528 merged 2026-12-14: `-XX:TrimNativeHeapInterval=60000` on every Linux daemon launch (`DaemonAutospawn.kt:65`, `unidrive.sh.tmpl:116`; the units pass no JVM options). Not in the tree: `MALLOC_ARENA_MAX` ("waits for an owner decision", PR body) and the optional `jdk.nio.maxCachedBufferSize`. Not run: the measurement on the bench host (brief item 4). | Q2 |
| #1392 CLI cold start | P2 | enhancement, ready | PR #1401 merged 2026-12-09: the install trains the startup cache, a bare `--version` answers before picocli and the vault. The owner decision of 2026-12-10 is **not built**: `Main.mergeVaultCreds` (`Main.kt:332-337`) still calls `loadVaultData()` for every command that creates a provider; only the daemon's health gate uses `profileNeedsVaultedFields` (`Main.kt:606`). Measured, not built: the lazily built picocli model (2.5 to 4.5 s of the bench host's start), the KDF on a background thread. | Q4 |
| #1413 Linux ops | P3 | documentation, ready | Item 2 done (PR #1472). Item 3 is in #1324. Item 1 open: `ProfileCreate.kt:104-110` computes `<config>/<profile>/sync-root` for a mount profile and writes it as `sync_root` to the TOML and to the `profile add` reply beside `mount_root` (`:162`); `ProfileAddJsonTest.kt:149-150` pins that the two are equal. The code comment has promised the removal "after one contract version" since level 8 (`813c6629c`, 2026-11-21); the level is 38. The TOML key is not vestigial: `mount_root` in `profile list` is read from it (`ProfileCommand.kt:526-531`). | Q5 |
| #1484 systemd units | P2 | enhancement | PR #1516 merged 2026-12-13, in v0.0.7: the units are `universal-drive*.service`; the old names are alias symlinks in `~/.local/share/systemd/user/`, to be removed "in the second engine release after the rename" (v0.0.9). Checked offline against systemd 261 only. **sg5 on 2026-12-17 (read-only):** the unit files in `~/.config/systemd/user/` are dated 2026-12-12 and carry the old names only, beside the user's own `unidrive-mount.service` and four old-name drop-in folders; no `universal-drive*` file exists, while the engine is `0.0.8+94c6ef564` built 2026-12-15. Left in the issue: the alias removal and the later Linux package rename. | Q6 |
| #1455 mount restart | P3 | bug, ready | PR #1470 (item 1), #1533 and #1538 (items 2 and 3: one INFO line per shutdown phase with its duration, two earlier spawn logs, the co-daemon exit message) are merged. Left: item 4, the behaviour, which waits for a recurrence that the new lines explain. Not seen again in three restarts and five back-to-back cycles. | Q7 |
| #1407 streamed cold reads | P2 | enhancement | Engine side merged (#1509, #1514): `"stream":true` on an async `open_read`, the `stream_ready` event, capability `hydration.open_read_stream` (`StatusHealthJson.kt:140`). Owner decisions of 2026-12-13: unverified bytes may be served, the client dehydrates on failure; a restart after served bytes ends the read. **The Rust mount sends no `stream` and reads no `stream_ready`** (no hit in `unidrive-mount-linux` at `097d632`), so a cold read through the Linux mount still waits for the whole download. No issue exists for that. | Q8 |
| #1409 S3 mount CPU per small file | P3 | enhancement | The experiment is written (JFR plus an fsync count of a warm S3 mount during one small-set upload) and was not run; no commit names the issue. | Q3 |
| #1549 mount replays `get` copies | P3 | bug | Verified: `cache_scanner.rs:15-94` replays a cache file whose mtime is at or after the row's `last_synced`; the engine documents that path (`HydrationImpl.kt:861-866`) and that an enumeration refreshes `last_synced` (`MountEngine.kt:1081`). The direction is open and the issue's three questions are unchecked. | Q9 |
| #1548 list the pin rules | P3 | enhancement | No commit. The form is open: `pin` without a pattern, or a line in `status`. | Q10 |
| #1521 mount delete queue | P3 | enhancement | The per-entry route (S0) is not measured. Owner decision: no queue before a live re-measure. | Q11 |
| #1324 daemon diagnostics | P3 | enhancement, ready | No commit. Two owner-only RPCs: the log level per group, and `daemon diag jfr\|nmt\|trim` (the Linux-ops half, #1413 item 3). Both add a capability, corpus sessions and an IPC scope: contract level 39. | Q12 |
| #1415 PoC or not | P3 | epic | Settled by code: "#1408: arenas or something else" (#1441 measured 913 of 991 MB free in 64 arenas) and "#1412: does a no-match search unlock" (PR #1534 replaced the lookup by a store, read-back and clear). Open and Linux: R5 passthrough, R6 what caps serving, U4 FUSE mount options. | Q3, Q20 |
| #1480 frozen names | P2 | enhancement, ready | Open checkbox: "the same pin test in the other IPC implementations (client, Linux mount, MCP bridge), tracked in their own repos". The mount has no such issue (`ipc_auth.rs` `unidrive-ipc-v2`, the fsname in `run.rs`). | Q8 |

Not asked: #1319 (`quota.refresh`) is on `main` at level 38 and still open and labelled ready; it is not Linux-specific.

## Mount (`gkrost/unidrive-mount-linux`)

| Issue | Verified state at `097d632` | Readiness |
|---|---|---|
| #91 protocol 2 handshake | Done: `hello` and `hello.proof` with the server proof checked (`ipc.rs:237-285`); nothing is sent without a readable token (`:225-233`); the spec's two vectors are pinned by `handshake_proofs_match_spec_test_vectors` (`ipc_auth.rs:120`). | Q13 |
| #123 drop protocol-1 fallback | Done: no protocol-1 path is left. | Q13 |
| #124 `protocol_version` check | Superseded: with the fallback gone there is no `daemon.status` before the handshake, so there is no `protocol_version` to read; a protocol-1 daemon answers `unknown_verb` to `hello` and the mount says so (`ipc.rs:249`). | Q13 |
| #112 three findings | Done: the errno tokens and the lost dirty release in #116; the mutex held across a hydrate in #138 (`read_lanes.rs`, eight lanes by default, `UNIDRIVE_MOUNT_READ_LANES`, `run.rs:27-51`). | Q13 |
| #101 no read deadline | Half: request/reply verbs time out after 60 s (`ipc.rs:88`, `:464`); the byte-transfer verbs have no deadline by design. The quota refresh still takes the main connection (`fuse_fs.rs:312-325`). | Q14 |
| #135 IPC client robustness | Item 1 done in #140. Items 2 to 4 open and verified: `retry_io_loop` (`reconnect.rs:170`) loops on `Io` with no cap and no backoff; `MAX_INBOUND_LINE_BYTES` is 4 MiB (`ipc.rs:38`); a malformed reply is copied whole into the error (`ipc.rs:506`). | Q15 |
| #121 three missing verbs | Not built: `ipc.rs` and `reconnect.rs` have none of `hydration.matches_local`, `hydration.cancel`, `view.page`; the FUSE layer has no caller. | Q16 |
| #70 contract corpus | Not done: nothing in the repository names a corpus. The engine has 43 golden NDJSON sessions under `core/app/cli/src/test/resources/ipc-contract/sessions/`, 33 of them with a `hydration.*` verb. | Q17 |
| #41 truncate-to-N>0 | Open. Needs a prefix download the engine does not offer; `fuse_fs.rs:1589` is the truncate-to-zero path. | Q18 |
| #65 `BuildInfo.DIRTY` test | Done, in the engine: `core/app/cli/src/test/.../BuildInfoDirtyGitContractTest.kt`. | Q13 |
| #77 MVP gate | Stale umbrella over #70 and #41; its other references (#108 to #111) are closed. | Q13 |
| #128 cold-read bench spike | Overtaken: the bench-host series of 2026-12-09/10 and the local arena of 2026-12-12 (#1407), the mount's CPU in `mount-results.csv` (#1409). | Q13 |
| #139 jfuse spike | Not started (owner request of 2026-11-27). | Q19 |
| #69 passthrough tracker | Open. No passthrough code; `fuse3` 0.10; the kernel floor is 6.9 (`kernel_floor.rs:23`). The bench host and sg5 run 7.x. | Q20 |

Local state worth knowing: the mount checkout holds an untracked `DEVELOPMENT_ORDER.md` that orders #91, #124, #123 and #70 as "blocks everything"; all four are done or superseded. Four Dependabot pull requests (#146 to #149) are open in the mount; they are not Linux issues.

## Decision table

Recommendation first, and the owner's answer: all twenty were chosen as recommended, with no note. "Ready after" is what an agent can start once the owner answers.

| Q | Issue | Question | Recommendation | Ready after |
|---|---|---|---|---|
| Q1 | #1412 | Close, or keep for the `secret_service` switch and the `doctor` line? | Close; file `secret_service = required` as a post-MVP enhancement. | nothing |
| Q2 | #1441 | `MALLOC_ARENA_MAX`: 2, 4, none; before or after the measurement? | Measure first: one bench-host run with the trim flag alone, one with `MALLOC_ARENA_MAX=4` in the unit's environment (a drop-in, no code); bake it in only if the first run misses 600 MB. | the measurement (owner: restart needs the passphrase) |
| Q3 | #1409, #1415 R6/U4 | One measurement session for #1441, #1409 and the FUSE items? | One session on the bench host, in that order; the two riders are optional. | the session |
| Q4 | #1392 | Scope of the next slice? | Lane 1: the decided vault skip with its invariant test. Lane 2, after a bench-host re-run: the lazy picocli model. | now |
| Q5 | #1413 | What goes for mount profiles? | At level 39: stop printing `sync_root` for a mount profile in `profile add` and `profile list`, keep the TOML key, name the mount-root option in the refusal; then close. | the level bump |
| Q6 | #1484 | Holder for the alias removal and the package rename; where does the real-session check run? | Keep #1484 for both dated items (aliases go in v0.0.9, the link migration stays); run the upgrade check in a throwaway user account, not on sg5's live mounts. | nothing now |
| Q7 | #1455 | Close, or wait for a recurrence? | Close with a comment; file anew when a phase line names the slow step. | nothing |
| Q8 | #1407, #1480 | File the two mount-side issues? | File both in the mount repository now: consume streaming reads (first among the mount's feature lanes), and the frozen-names pin test. | the filing |
| Q9 | #1549 | Which side changes? | The engine: a `get` copy on a mount profile moves the row's `last_synced` past the copy, as an enumeration does. First one scratch run for the three unchecked questions. | the run, then now |
| Q10 | #1548 | Which form? | `unidrive pin` without a pattern lists the rules; `status` is unchanged. | now |
| Q11 | #1521 | Run the per-entry S0 now? | Yes: one run on a scratch profile on sg5, then answer questions 2 to 7 of the design. | the run |
| Q12 | #1324 | One contract level for the pending verbs? | Level 39 carries #1324 and #968; #1319 is already on `main`. | the level bump |
| Q13 | mount #91 #112 #123 #124 #65 #77 #128 | Close which? | All seven, each with the evidence above. | nothing |
| Q14 | mount #101 | The quota refresh's connection; a bound on transfer verbs? | Its own short-lived connection per refresh; the transfer verbs stay unbounded; then close. | now |
| Q15 | mount #135 | Item 3: raise the cap or page? | Raise to the engine's 64 MiB now; page only if a directory really exceeds it. Items 2 and 4 as written. | now |
| Q16 | mount #121 | Parity without a caller? | Close; `hydration.cancel` returns inside the streaming lane of Q8. | nothing |
| Q17 | mount #70 | Consume the engine's corpus? | Vendor the sessions by engine SHA at each level and drive the fake-daemon tests from them. | now |
| Q18 | mount #41 | Build a prefix download? | Close; a stream stopped at N bytes gives the prefix once Q8's lane exists. | nothing |
| Q19 | mount #139 | Run the jfuse spike? | Schedule it in a Linux session after the ready lanes, on a scratch `localfs` profile. | the scheduling |
| Q20 | mount #69 | Keep the passthrough tracker? | Keep; re-check upstream at each `fuse3` Dependabot bump. | nothing |

#128 is the seventh issue of Q13.

## Gaps with no issue (to file in `unidrive-mount-linux`)

1. **Streaming reads.** Send `"stream":true` with an async `open_read` when `daemon.status` reports `hydration.open_read_stream`; read the prefix from `staging_path` after `stream_ready`, never past its length; switch to `cache_path` on `completed`; drop the delivered bytes when the read ends with `ok:false`. Spec: the design note of 2026-12-12 on #1407 and the contract at level 36 and later.
2. **Frozen-names pin test** (#1480): a test that pins the bytes of `unidrive-ipc-v2`, the client name, the fsname and the socket name, so a rename fails `cargo test`.

## What this check did not do

- No test was run and no mount was started; the mount-side statements come from reading `origin/main`.
- Whether the two review cases of 2026-12-13 on streaming (liveness against flushed bytes, a partial that regrows) are pinned by the merged PRs was not read.
- #1319 was seen on `main` only through its commits; its issue text was not compared with the code.

## Applied (2026-12-17)

### On GitHub

| Action | Where |
|---|---|
| Filed | #1572 (`secret_service` setting, post-MVP, from Q1); mount #150 (streamed cold reads, from Q8); mount #151 (the frozen-names pin test, from Q8) |
| `Owner decision 2026-12-17` comments | Engine: #1441, #1409, #1392, #1413, #1484, #1407, #1480, #1549, #1548, #1521, #1324, #968, #1415. Mount: #101, #135, #70, #139, #69 |
| Closed as completed | #1412 (Q1), #1455 (Q7); mount #91, #112, #123, #65 (Q13) |
| Closed as not planned | mount #124 (superseded), #77 (stale), #128 (overtaken), #121 (Q16), #41 (Q18) |
| Open afterwards | Engine 62, mount 7: #101, #135, #70, #139, #69, #150, #151 |

Two wordings of the comments differ from the decision table, after a check of the code: the refusal of #1413 points at the mount point of `unidrive mount --mount`, because no option sets a "mount root"; and the `required` value of #1572 is written as a proposal to be settled there.

### Lanes

Local branches in worktrees; nothing is pushed until the owner asks. One row per lane, filled as it reports. The first version of this document was merged as #1573 at 15:43; what follows the merge is in the follow-up pull request. The three engine lanes were rebased onto `main` at `1fa6fccad` at 16:00; `main` had gained that document only, and their trees are unchanged. Their commit identifiers below are the rebased ones.

| Lane | Issue | Worktree, branch | State |
|---|---|---|---|
| L1 | #1392, the vault skip of a one-shot command | `.wt/linux-1392`, `perf/1392-one-shot-vault-skip` | green: `14282822c`. One seam, in `Main.mergeVaultCreds`: the vault is read when `profileNeedsVaultedFields` says so. Six named tests in `OneShotVaultSkipTest.kt`, each proven red by one mutation. `JsonNeverPromptsTest` had pinned the old refusal for a profile that needs nothing from the vault; its fixture is now a profile that does need it, assertions unchanged. Re-run by the main session: 20 family tests, then `:app:cli:test :app:cli:detekt :sizeRatchet`, exit 0, 2968 tests. Review note: the verdict covers required secret prompts only, which is complete today (S3's two keys and Dropbox's `client_id` are the only secrets a provider reads; `client_secret` has no reader; `password` comes from the console sign-in). A provider with an optional secret prompt must extend the verdict. |
| L2 | #1548, `pin` lists the rules | `.wt/linux-1548`, `feat/1548-pin-lists-rules` | green: `d616b922f`, `f6100dc47`. `pin` without a pattern lists the stored rules in stored order, a negated rule as `!pattern`; no `--json`, the family has none. A mirror profile is listed too, because `pin <pattern>` serves it: the first commit refused it, a review found that, the second corrected it. Five named tests. The lane's gate: 2967 CLI tests, detekt and the size ratchet, exit 0. Re-run by the main session after the correction: the three pin suites (41 tests) and `:app:cli:detekt :sizeRatchet`, exit 0. |
| L7 | mount #150, streamed cold reads | mount `.wt/linux-150`, `feat/150-streamed-open-read` | reported green: `5765a0b`, `89abc71`, `b3b589e`, `9051968`. New `mount/src/stream_reads.rs`; the open asks `daemon.status` once for `hydration.open_read_stream` and sends `stream` only with the capability; the events reach every subscriber, `stream_ready` can come twice, a warm file completes without it. Eight integration tests and six unit tests, each proven red by a mutation. Two of its tests could hang for ever (a fake daemon that never closed a subscriber socket; a read awaited before its bytes could exist); the fourth commit bounds every wait a test issues on its mount. Both stale FUSE mounts it left were cleaned by the main session. Final gate with a forced rebuild: 246 tests, exit 0 (the table below). Independent review: not clean. One P2, proven with a fake-daemon test in a throwaway worktree: when the request connection drops while a streamed open is pending, the engine broadcasts a `cancelled` completion for the handle; the mount's retry then succeeds, but the mount ignores its events, so `open` fails with `EIO` and the retried download runs on with no handle that will close it. Three P3s: a released handle's own engine-side read is not cancelled while another reader waits, so the download runs to its end after the last reader is gone; no test fails when the shrink guard on the read path is disabled (proven by mutation, all 8 integration tests stay green); the capability is cached for the life of the process, so an engine without it under a live mount turns every cold open into `EIO`. One P3 accepted as designed: a `lost` event fails every open that has not completed. Fix round on the lane, five commits `7d8c413` to `5f7049f`: each streamed open attempt carries its own handle id (`<handle id>-<n>`), so an earlier attempt's ending cannot be inherited; the streamed request is no longer retried inside the client, the open retries up to three times, each on a fresh connection; the handle keeps the id of the attempt that answered, which `close_handle` and `hydration.cancel` use. A released streamed handle always cancels its own read. A reply that is not `queued` makes the mount re-probe the capability once and take the whole-file path when it is gone. Two further integration tests (a staging file that shrinks under a reader; a second `stream_ready`), each proven red by a mutation, and the cost of the strict rule on a `lost` event is now stated in the module doc. Re-run by the main session with a forced rebuild: 39 suites, 250 tests, exit 0. A whitespace slip in the new enum was corrected by the main session (`bdd2072`, built, not re-tested). The fix round was reviewed by the main session reading the diff, not by a second agent. Two stale test mounts the lane's killed probes left were cleaned by the main session. |
| L4 | mount #135, items 2 to 4 | mount `.wt/linux-135`, `fix/135-ipc-client-robustness` | green: six commits, tip `e40a82f`. Retry loop stops after five attempts with backoff; `MAX_INBOUND_LINE_BYTES` is the engine's 64 MiB (`IpcLineClient.DEFAULT_MAX_LINE_BYTES`), settable for tests; a malformed reply is cut to 256 characters; the handshake checks `step` and `scope` (R5). Eleven named tests. Re-run by the main session: `cargo test --all-targets` exit 0, 40 suites, 241 tests. Not an independent review. Known: a reply of exactly the limit is refused where the engine's reader takes it (one byte, pinned as it was). |
| L5 | mount #101, the quota refresh's connection | mount `.wt/linux-101`, `fix/101-quota-refresh-connection` | green: `85eb647`, `5e13ea3`. The refresh opens, handshakes and drops its own connection when `run.rs` sets the endpoint; five named tests in `statfs_quota.rs`. Re-run by the main session: `cargo test --all-targets` exit 0. Not an independent review. |
| M1 | #1549's three questions and the S0 run of #1521 | `.wt/linux-readiness-2026-12-17/scratch-run/` (`REPORT.md`, measurement only) | done on a scratch `localfs` stack; the live mount and its services were untouched before and after. #1549: the copies are replayed at every start; a copy hydrated by a cold read takes the same path; 16 to 22 ms per copy on the mount's critical path. #1521: 622 entries in 5.97 s through the mount (104 a second), `unlink` median 7.7 ms, exactly one verb per entry. Both results are posted on their issues. The machine was loaded (load 4.8 to 6.9), so the numbers are upper bounds, and `localfs` carries no provider latency. |
| L3 | #1549, the engine changes | `.wt/linux-1549`, `fix/1549-engine-copies-past-the-watermark` | green: `66d68b033`, `400e22559`, `89b07c7f9`. One seam, the landing in `MountEngine.ensureHydratedLocked`, covers every copy the engine writes (`get`, a cold `open_read`, a `pin` download). The landing stamps the row with the later of now and copy mtime + 1 ms. The verb `hydration.last_synced` answers for a hydrated row the copy's mtime plus one millisecond when the row carries a later settle stamp, and the stored mtime otherwise. So the scanner skips a cache file that still has the copy's own mtime and replays every other mtime from copy mtime + 1 on, also one older than the settle stamp (a `cp -p` or `rsync -t` rewrite of a copy whose cloud time is years back). The first commit answered the settle stamp instead, which would have dropped such a rewrite after a crash; a review of the lane found that and the second commit narrows the answer. A row created through the mount still answers the tie `create` wrote, so a created-then-crashed file replays. Given up against `main`: a rewrite that keeps the copy's mtime to the millisecond reads clean. Nine named tests in `HydrationImplTest.kt`; the two of the second commit are red on the first. Re-run by the main session with the test task forced to execute (an unforced run is up to date and proves nothing): `:app:hydration:test` exit 0, 1485 tests; `:app:hydration:detekt :sizeRatchet` exit 0; both ratcheted files at their baseline. Mutation proof by the main session: with the verb answering the stored mtime again, 4 of the 9 tests go red; with the answer of the first commit, 3. Independent review: no P1, no P2. The reviewer traced every writer of the two row columns and every reader of the verb and of the column. Its two P3s concern the enumeration's reap guard, which compares a cache copy's mtime with the settle stamp and not with the watermark the scanner replays; the third commit corrects the two comments that said the two were the same, and the guard itself is listed under "Still with the owner". |
| L6 | mount #70, the contract corpus | mount `.wt/linux-70`, `test/70-ipc-contract-corpus` | green: `cb704dc`, `b41ec8e`. The engine's corpus at `0f635156e` is vendored under `mount/tests/fixtures/ipc-contract/` (145 files) with the commit beside it and `scripts/vendor-ipc-corpus.sh` to refresh it. Four tests: the manifest; every verb the mount sends is covered, with a list of gaps that can only shrink; 101 corpus replies are parsed by the mount's client (24 pairs skipped under named rules); the contract level is 38. `mount/src` is untouched. Re-run by the main session: exit 0, 39 suites, 236 tests. Gap in the engine's corpus: `hydration.close_handle` and `hydration.last_synced` have no session. |
| L8 | mount #151, the pin test | mount `.wt/linux-151`, `test/151-frozen-names-pin` | green: `abd875b`. Three tests pin `unidrive-ipc-v2`, the client name, the scope and the fsname, which became `FUSE_FSNAME` in `run.rs`; each value matches the engine's `FrozenNames.kt`. Re-run by the main session: exit 0, 38 suites, 235 tests. |

Final gate of the five mount lanes (`final-mount-gate.sh`): one lane after another, each with its sources touched first, because the lanes share one cargo target dir and its freshness check can link a sibling lane's library.

| Lane | Tip | `cargo test --all-targets` |
|---|---|---|
| mount #101 | `5e13ea3` | exit 0, 38 suites, 237 tests |
| mount #135 | `e40a82f` | exit 0, 40 suites, 241 tests |
| mount #150 | `9051968` | exit 0, 39 suites, 246 tests; after the review's fix round, at `5f7049f`: exit 0, 39 suites, 250 tests |
| mount #151 | `abd875b` | exit 101: one test of the base failed, `startup_connect::connect_waits_for_a_listener_that_appears_late_socket_file_refusing` (`ConnectionReset`); the other 209 passed |
| mount #70 | `b41ec8e` | exit 0, 39 suites, 236 tests |

The #151 failure is not the lane's: that test is unchanged on the lane and fails on the base commit `097d632` too, in 2 of 30 runs of its suite on an idle machine and in 3 of 13 with tracing on its stderr; alone it never failed in 503 runs. No stale test mount was left (`/proc/self/mountinfo` has no `unidrive-test` entry) and the live mount was untouched.

The mechanism, traced in a scratch worktree at the base commit and then with a separate probe: the test binds and drops a listener to leave a socket file nobody accepts on, and connects at once. A closed listening socket is released only once no other thread of the process holds a copy of its descriptor; while another thread spawns a child, the child's copied descriptor table keeps the file open until it execs. The two binary tests of this suite spawn the co-daemon exactly when this test drops its listener, so the first connect sometimes lands on the dying listener: it succeeds, and is reset when the listener is finally released. The client had sent `hello` and got `ConnectionReset` (or `BrokenPipe`) back, which `connect_auth_at_startup` returns at once; it retries `NotFound` and `ConnectionRefused` only. That is why the test fails beside the suite's other tests and never alone. Probe, apart from the suite: bind, close, connect, 3000 times alone, 0 connects; the same while another thread spawns children, 392 connects of about 795,000. A first repair of mine, binding the stale socket with the std listener, changed nothing (still 2 failures in 80 runs) and rested on a wrong reading of the first trace. The repair that holds: the test connects itself, in a bounded loop, until the path refuses, before the client under test starts. It is on a separate local branch, `test/100-startup-connect-stale-socket` in mount `.wt/fix-startup-connect`, commit `6f1eeb7`, not pushed and not among the decided lanes: full gate exit 0, 38 suites, 232 tests; the suite then 60 times without a failure, where the unrepaired test failed in 2 of 30 runs on an idle machine. Until it is on `main`, roughly one run of the mount's gate in ten can go red for this reason, whatever the pull request contains.

### Commit identity of this run's commits

Every commit on `main` carries `Gernot <685749+gkrost@users.noreply.github.com>`. At 14:25 on 2026-12-17 the repository-local `user.email` of the engine clone changed to `gernot@sg5`, a local address that names the machine; which process wrote it was not found. Three commits of the first pull request were merged with that address (`5573dc4f8`, `f028fc9ed`, `393c2dd92`, in `main` through `1fa6fccad`) and cannot be changed there. Repaired at 16:00: the clone's identity is the address above again; the unpushed lane commits of #1392, #1548 and #1549 were rewritten with it (author only, dates kept, trees unchanged), and so was the rest of the docs branch. The mount clone was set to that address during the run; its lane commits carry nothing else.

### Still with the owner

- The bench-host session of Q2 and Q3: #1441's six cells with and without `MALLOC_ARENA_MAX=4`, then #1409 and R6 and U4 of #1415 as riders. The restart needs the vault passphrase.
- Contract level 39 (Q5, Q12): #1324 with #968, and #1413. They share one level bump, so they are one lane or a sequence, after the lanes above.
- The real-session upgrade check of #1484, in a throwaway user account.
- mount #139 (the jfuse spike), after the ready lanes.
- Two follow-ups the lanes found, not filed: the engine's contract corpus has no session for `hydration.close_handle` and `hydration.last_synced` (mount #70 pins the gap), and the per-entry delete route has no number with a cloud provider (#1521: the `localfs` run is the stack's own cost).
- mount: the flaky test of the final gate. The repair sits on the local branch named above (seven lines, the test only); take it as it is or leave it, it was not decided. Apart from it, whether `connect_auth_at_startup` should retry a `ConnectionReset` within its budget, because the listener died under the first connect, is a behaviour decision: today it returns the reset at once. The engine's own listener can meet the same window when the daemon shuts down while a Java thread spawns a process, so the case is not only a test's.
- The enumeration's reap guard (`RemoteEnumeration.holdsUnsyncedEdit` in `engine-core`) compares a cache copy's mtime with the row's settle stamp; the recovery scanner replays at the mtime baseline plus one millisecond. A copy whose mtime lies between the two is replayed by the scanner and not held by the guard, so an enumeration that reaps the row can delete the only copy of an edit whose upload died. The gap is older than the lanes (before them the scanner replayed at the bare baseline); the #1549 lane moves it by one millisecond in one corner and corrects the two comments that said the two were the same. Not filed. Fix sketch: the guard asks the same rule as the verb; `watermarkPastTheCopy` is `internal` to `app/hydration`, one module above `engine-core`, so the rule moves down to where the row type lives.
