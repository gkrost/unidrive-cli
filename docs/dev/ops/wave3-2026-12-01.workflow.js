export const meta = {
  name: 'wave3-2026-12-01',
  description: 'Five Sonnet lanes: #37 stop reason, #1087 createDirectories guards, #34 warnings as errors, #1043 slice 2, #1181 rename',
  phases: [
    { title: 'Lanes', detail: 'one Sonnet agent per lane, each to a draft PR' },
  ],
}

const RULES = `
Rules for this lane (unidrive-cli, Kotlin/JVM, Gradle composite under core/):
- First \`git fetch origin\`. Read the issue in full, comments included: \`gh issue view N -R gkrost/unidrive-cli --comments\`. Owner decisions in the comments are binding; quote them in the PR body as "Owner decision (date): ...". The latest status note (2026-12-01) lists what is already done. No gh polling loops.
- Verify the issue's claims on origin/main, with file:line, BEFORE changing anything. If it is already done, say so and stop.
- Open PRs owned by another session, which you must NOT touch or push to: #1192, #1196, #1197. Avoid their files where you can; if you must touch one, keep the change small and say so in the PR.
- Git stash is SHARED by every worktree and other agents run in parallel: NEVER use git stash in any form. Use a WIP commit to set work aside.
- Red, then green: one named test per invariant, written to fail on the current main first. For async or timing code, use virtual time or deterministic fakes, with no sleeps (runTest with real NIO hangs).
- No real cloud accounts, no credentials, no live daemon or mount, no real keyring. Never touch ~/.unidrive, ~/.config/unidrive, ~/.cache/unidrive or %APPDATA%. Never read a real state.db. No CLI loops that open the vault. Keep personal data out of commits, PRs and logs (public repo).
- Gate under \`flock ~/.cache/unidrive-gradle-gate.lock\`, from core/, with output to logs inside your worktree (grep them; never dump them):
    ./gradlew -q testClasses detekt :sizeRatchet > LOG 2>&1
    ./gradlew -q sizeRatchet -PsizeRatchetBase=origin/main > LOG2 2>&1
  plus the tests of every module you touch. Never raise a size baseline; move code into its own file instead. Known detekt findings from main: TrashRestoreRpcHandler(Test) and DaemonCommand TooManyFunctions; say so, do not fix them, and do not add functions to DaemonCommand.kt.
- Commits: concise, ending with "Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>". \`git fetch\` before every push. If main moved, MERGE origin/main: never rebase, never force-push.
- A DRAFT PR to main: \`gh pr create --draft\`, body ending with "🤖 Generated with [Claude Code](https://claude.com/claude-code)". For body edits use \`gh api -X PATCH repos/gkrost/unidrive-cli/pulls/N -F body=@file\`. Never merge, close or un-draft anything, and never close issues.
- IPC contract: if your change adds a verb, capability or daemon.status field that IpcContractLevelTest's LEVEL_ADDS pins, say so in the PR and do NOT bump IPC_CONTRACT_LEVEL yourself (#1192 and #1197 are taking levels 29 and 30); the merger assigns the level. No lane here is expected to need one.
- Report as your final answer: the issue's state on main, PR number, branch, head SHA, test names (red then green), the gate results, and anything you could not do or verify.`

const LANES = [
  {
    key: 'S1',
    prompt: `Lane S1: gkrost/unidrive-cli#37, the second PR of the owner's decision (solution A, the logging half, already landed: 387d0000, cc2dbba0, #897).
Build: (a) the reason the daemon stopped, logged at INFO once: shutdown hook / signal, the \`daemon.shutdown\` verb, a fatal error (with its type), or the end of the run; (b) a \`daemon.run\` run record in the profile's config folder, written at start and marked clean at an orderly stop; (c) on the next start, if the previous record was not marked clean, one INFO/WARN line "the previous daemon did not stop in order" with what the record knows (start time, pid). Read the issue for the exact names the owner approved; they win over these.
DaemonCommand.kt is already over detekt TooManyFunctions: put the logic in new files (e.g. DaemonRunRecord.kt) and call it with as few lines as possible. Avoid DaemonRuntime.kt (open PRs #1192 and #1197 change it); if a hook there is unavoidable, keep it to one or two lines and say so.
Tests, one per invariant: each stop reason logs exactly once; a clean stop marks the record; a killed run (record left unmarked) produces the line on the next start; a missing or corrupt record does not stop the daemon from starting; the record is owner-only like other files in that folder.
Branch: feat/37-daemon-stop-reason. PR title: "Daemon: the stop reason at INFO, and a run record that notices an unclean previous stop". Body: "Part of #37" (say what is left, if anything).`,
  },
  {
    key: 'S2',
    prompt: `Lane S2: gkrost/unidrive-cli#1087, the remaining unguarded \`createDirectories\` calls on the idle path: MountEngine.kt:838 and :1849, HydrationImpl.kt:3324 (lines at main 084575c9; re-find them). Earlier commits fixed the same pattern elsewhere: read 75a306b0 (#1116) and cbdb7e34 (#1153) and follow their approach (check before create, or the existing helper they introduced) so an already-existing directory costs no exception.
Do not touch anything else in #1087 (CachePaths.probe, fsync, IPC items need owner decisions or a recording).
HydrationImpl.kt has about 2 lines of size headroom, and open PR #1197 also edits it: keep that change to the call site, reusing a helper.
Tests: one per site, showing no exception is thrown (or the helper is used) when the directory exists, and that a missing directory is still created; follow the test style of cbdb7e34.
Branch: perf/1087-createdirectories-guards. PR title: "Idle path: the last three createDirectories calls no longer throw for an existing folder". Body: "Part of #1087" (what is left: CachePaths.probe, fsync batching, IPC items needing a recording).`,
  },
  {
    key: 'S3',
    prompt: `Lane S3: gkrost/unidrive-cli#34, only the Kotlin warnings gate: set \`allWarningsAsErrors\` (compilerOptions) for every Kotlin module's main AND test compilation, in core/build.gradle.kts (or the convention the build uses). The issue says commit 9dfc0171 cleared all warnings once; more may have come since.
Do not touch the JVM tuning run or idempotencyKey items.
Steps: enable the flag, compile every module (\`./gradlew -q testClasses\` from core/ under the lock), fix each warning in the smallest way (no @Suppress unless a warning cannot be fixed, then with a one-line reason). If more than about 40 warnings appear or fixes touch files of open PRs #1192/#1196/#1197 heavily, stop, list them by module, and report instead of fixing.
core/build.gradle.kts is also changed by open PR #1196: keep your edit to a separate, small block.
Test: the gate itself (testClasses clean with the flag). Add a short note in the PR on how to see the warning list.
Branch: build/34-warnings-as-errors. PR title: "Build: Kotlin warnings are errors in every module". Body: "Part of #34" (what is left: the tuning run, idempotencyKey).`,
  },
  {
    key: 'S4',
    prompt: `Lane S4: gkrost/unidrive-cli#1043, slice 2: give the three X-tra key files (\`xtra.key\`, \`xtra-age.key\`, \`xtra-tink.key\`; XtraKeyManager.kt:37, XtraAgeKeyStore.kt:138, XtraTinkKeyStore.kt:177 at 084575c9) the same versioned envelope slice 1 gave \`vault.enc\` (#1146, 5b3db37e, VaultEnvelope.kt): magic, version, KDF id and iteration count bound as AAD, legacy files still read, the next write upgrades them. KDF stays PBKDF2 at its current count (a memory-hard KDF is a later owner decision; do not add one).
Reuse VaultEnvelope (generalise it with a magic per file kind if needed) rather than copying it. Each key file gets its own magic so one cannot be swapped for another.
Tests, one per invariant, per file kind: legacy file reads; a written file has the envelope; a tampered header (version, KDF id, iteration count) fails authentication; an unknown version is refused with a clear error, not a crash; a file of one kind presented as another is refused; the iteration bounds from slice 1 apply.
Branch: feat/1043-xtra-key-envelope. PR title: "X-tra key files: the versioned envelope vault.enc already has (KDF unchanged)". Body: "Part of #1043" (left: memory-hard KDF, short-passphrase warning).`,
  },
  {
    key: 'S5',
    prompt: `Lane S5: gkrost/unidrive-cli#1181, rename the local transfer-history file \`telemetry.db\` so it does not read as telemetry. Take the new name from the issue or its comments; if none is decided, use \`history.db\` and say so in the PR. The Windows client never opens the file by name (checked by the Windows session on 2026-12-01 at client 35b71165; only its doc docs/activity-history-api.md names it, and that session updates the doc when this lands).
Migration: on start, if the old file exists and the new one does not, rename it (with its -wal/-shm companions if present) atomically, keeping owner-only permissions; if both exist, keep the new one and leave the old one untouched with one log line; never lose history. Find every reference: TelemetryStore.kt:19, readers (HistoryReader, history.report), doctor, docs (docs/user/local-data.md, env-vars, any spec), scripts and tests.
Do not rename Kotlin packages or classes (a separate decision); only the file name and user-facing text that names the file.
Tests, one per invariant: fresh install creates only the new name; an old install migrates with rows intact; companions move too; both present keeps the new; a failed rename (seam) leaves the old file readable and the daemon still starts.
Branch: chore/1181-history-db-name. PR title: "Transfer history: the local file is history.db, not telemetry.db (migrated in place)" (adjust the name). Body: "Fixes #1181".`,
  },
]

phase('Lanes')
const results = await parallel(LANES.map(l => () =>
  agent(`${l.prompt}\n${RULES}`, {
    label: `${l.key} sonnet`,
    phase: 'Lanes',
    model: 'sonnet',
    isolation: 'worktree',
  }).then(r => ({ lane: l.key, report: r }))
))

const done = results.filter(Boolean)
log(`${done.length} of ${LANES.length} lanes returned`)
return { lanes: done }
