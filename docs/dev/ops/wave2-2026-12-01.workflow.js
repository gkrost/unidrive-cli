export const meta = {
  name: 'wave2-2026-12-01',
  description: 'Six Sonnet lanes: #1156, #1087 exceptions, #1123 patches, #1028 item 8, #1046 item 1, #972 batch delete',
  phases: [
    { title: 'Lanes', detail: 'one Sonnet agent per lane, each to a draft PR' },
  ],
}

const RULES = `
Rules for this lane (unidrive-cli, Kotlin/JVM, Gradle composite under core/):
- First \`git fetch origin\`. Read the issue in full, comments included: \`gh issue view N -R gkrost/unidrive-cli --comments\`. Owner decisions in the comments are binding; quote them in the PR body as "Owner decision (date): ...". The GitHub API budget is shared: no gh polling loops.
- Verify the issue's claims on origin/main, with file:line, BEFORE changing anything. If it is already done, say so and stop.
- Red, then green: one named test per invariant, written to fail on the current main first. For async or timing code, use virtual time or deterministic fakes, with no sleeps (runTest with real NIO hangs).
- No real cloud accounts, no credentials, no live daemon or mount, no real keyring. Never touch ~/.unidrive, ~/.config/unidrive, ~/.cache/unidrive or %APPDATA%. Never read a real state.db. No CLI loops that open the vault. Keep personal data out of commits, PRs and logs (public repo).
- Gate under \`flock ~/.cache/unidrive-gradle-gate.lock\`, from core/, with output to logs inside your worktree (grep them; never dump them):
    ./gradlew -q testClasses detekt :sizeRatchet > LOG 2>&1
    ./gradlew -q sizeRatchet -PsizeRatchetBase=origin/main > LOG2 2>&1
  plus the tests of every module you touch. Never raise a size baseline; move code into its own file instead. Known: detekt in app:cli reports TrashRestoreRpcHandler(Test) findings that come from main; say so, do not fix them.
- Commits: concise, ending with "Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>". \`git fetch\` before every push. If main moved, MERGE origin/main: never rebase, never force-push.
- A DRAFT PR to main: \`gh pr create --draft\`, body ending with "🤖 Generated with [Claude Code](https://claude.com/claude-code)". For body edits use \`gh api -X PATCH repos/gkrost/unidrive-cli/pulls/N -F body=@file\`. Never merge, close or un-draft anything, and never close issues.
- IPC contract: if your change adds a verb, capability or daemon.status field that IpcContractLevelTest's LEVEL_ADDS pins, bump IPC_CONTRACT_LEVEL as earlier additions did. Lane S6 may need to; no other lane is expected to.
- Report as your final answer: the issue's state on main, PR number, branch, head SHA, test names (red then green), the gate results, and anything you could not do or verify.`

const LANES = [
  {
    key: 'S1',
    prompt: `Lane S1: gkrost/unidrive-cli#1156 (bug). On an idle Internxt mount, after one folder is created through the mount, every poll reports "Delta: 1 items" (the same folder) and triggers a view refresh (five more GETs). Before the create, idle polls reported 0.
Find why: likely the folder's cursor/updatedAt, a delta that keeps returning an item whose stored row differs in a field the comparison uses (modification time, etag, parent, name encoding), or a cursor that is not advanced past the item. Reproduce with MockEngine or the provider's fakes: create a folder through the mount path, then two idle polls; the second must report 0 items and must not refresh the views.
Tests, one per invariant: (a) an idle poll after a mount-created folder reports no change; (b) a real remote change to that folder is still reported; (c) no view refresh on an idle poll.
Branch: fix/1156-idle-poll-folder-echo. PR title: "Internxt: a folder created through the mount no longer shows up as a change on every idle poll". Body: "Fixes #1156".`,
  },
  {
    key: 'S2',
    prompt: `Lane S2: gkrost/unidrive-cli#1087, ONLY its first finding: control-flow exceptions on the idle path. Leave the IPC, thread-churn, probe and cursor-log items alone (they need a new recording, see the issue's last comment); say so in the body.
Sites named in the issue (verify the line numbers on main first): Files.createDirectories on directories that already exist in GraphApiService (every poll), HydrationImpl (every created file), ResumeSessionStore (every session put and delete); the config dir resolved again on every credential check (Main.kt -> SyncConfig). Also check any other FileAlreadyExists/NoSuchFile thrown and caught on a hot path that the issue lists.
Fix: create a directory once (or check existence first where a race is harmless and createDirectories stays as the fallback), and resolve the config dir once. Behaviour must not change: a directory deleted while running is recreated on next use.
Tests: per site, a test that the second call on an existing directory throws and catches nothing (e.g. a counting FileSystem wrapper or checking that the code path does not reach createDirectories), and that a deleted directory is recreated.
Branch: perf/1087-idle-control-flow-exceptions. PR title: "Idle path: no exceptions thrown and caught for directories that already exist". Body: "Part of #1087".`,
  },
  {
    key: 'S3',
    prompt: `Lane S3: gkrost/unidrive-cli#1123, the dependency patch updates only: ktor 3.6.1 -> 3.6.2 (all artifacts), slf4j-api 2.0.19 -> 2.0.20, the CycloneDX Gradle plugin 3.6.0 -> 3.6.1, github/codeql-action v4.39.3 -> v4.39.5 (pinned by SHA if the workflows pin by SHA; get the SHA from the release tag with gh api), and the Gradle wrapper 9.9.2 -> 9.9.3 (./gradlew wrapper --gradle-version 9.9.3, then verify distributionSha256Sum against the published checksum).
Check each "latest" on main first; if main already has it, skip it. Do not touch the stale/successor notes.
If the repo has dependency verification metadata or a lock file, update it the way earlier dependency PRs did (git log -- gradle/verification-metadata.xml or similar).
Gate: the full rules below, plus a full \`./gradlew -q test\` from core/ under the flock (output to a log; grep failures).
Branch: deps/1123-patch-updates. PR title: "deps: ktor 3.6.2, slf4j 2.0.20, CycloneDX 3.6.1, codeql-action 4.39.5, Gradle 9.9.3". Body: "Part of #1123".`,
  },
  {
    key: 'S4',
    prompt: `Lane S4: gkrost/unidrive-cli#1028 item 8, return idle heap on the daemon. Read the issue's last comment: a real daemon kept RSS at 649 MB with 28.7 MB heap in use 39 minutes after an upload burst.
Add -XX:G1PeriodicGCInterval (the comment suggests 300000 ms) for daemon launches only, wherever the daemon's JVM options are set: the shell and PowerShell launcher templates under dist/launcher, DaemonAutospawn, the systemd units if they pass JVM options, and any packaging (jlink/jpackage) config. One-shot commands must not get it. Check that G1 is the collector in use (the flag does nothing otherwise) and whether G1PeriodicGCSystemLoadThreshold is worth setting; explain the choice.
Tests: whatever the launcher tests already pin (grep for -Xlog:gc in tests): the daemon command line carries the flag, a one-shot command line does not. Update docs that list the daemon's JVM options.
No live daemon run; say in the body that the RSS effect is from the issue's measurement, not re-measured.
Branch: perf/1028-g1-periodic-gc. PR title: "Daemon: G1 periodic GC returns idle heap after a burst". Body: "Part of #1028".`,
  },
  {
    key: 'S5',
    prompt: `Lane S5: gkrost/unidrive-cli#1046, ONLY item 1 (guess limiting). Today VaultRpcHandler waits a fixed FAILURE_DELAY_MS = 250 after a wrong passphrase and PresenceProofs does the same: no failure counter, no growing delay, no log line per wrong guess (about three guesses a second, unlimited).
Wanted: a failure counter per daemon (and per verb), a delay that grows with consecutive failures up to a cap (pick and justify, e.g. doubling from 250 ms to 30 s), reset on success; one WARN line per wrong guess with the count, never the passphrase or any part of it. The reply token stays the same (clients must not break); if a retry-after hint fits the existing error shape, add it only if the IPC spec allows extra members without a contract-level bump, otherwise leave it out.
Do not change the presence.enroll guard (the rest of item 1) or items 2 to 13; say so.
Tests with virtual time (no sleeps): delays grow and cap; a success resets; the log line carries the count and no secret; two verbs keep separate counters if you choose per-verb.
Branch: fix/1046-guess-limiting. PR title: "Vault and presence: a growing delay and a log line per wrong guess". Body: "Part of #1046".`,
  },
  {
    key: 'S6',
    prompt: `Lane S6: gkrost/unidrive-cli#972, a batch-delete method in the provider SPI with per-item outcomes. Owner decision 2026-11-26 (split from #441 item 9): read the issue's proposal and acceptance; they are binding.
Today: Internxt batches provider-side (BatchDelete.kt, BatchDeleteProvider.deleteMany, #885), the mount coalesces (#889), S3 has its own batch. Add to CloudProvider (core/app/core) a deleteMany(items): List<DeleteOutcome> (or the issue's shape) behind a capability per docs/adr/capability-contract.md, whose default loops over delete and keeps today's behaviour. Make Internxt's and S3's batches its implementations, and have the mount's coalescing window and the CLI's bulk delete paths call it.
Per-item outcomes must keep the existing refusal tokens; a partial failure reports each item, never fails the whole batch silently.
Tests: the default implementation equals one delete per item; Internxt and S3 report per-item outcomes including a partial failure; the mount coalescer calls deleteMany once per window; a conformance-suite case (CloudProviderConformanceTest) for the contract.
If daemon.status capabilities are pinned by IpcContractLevelTest and you add one, bump IPC_CONTRACT_LEVEL as the rules say.
Branch: feat/972-batch-delete-spi. PR title: "Provider SPI: deleteMany with per-item outcomes (Internxt, S3, mount, CLI)". Body: "Fixes #972".`,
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
return { lanes: results.filter(Boolean) }
