export const meta = {
  name: 'wave-p2p3-2026-12-01',
  description: 'Six Sonnet lanes over ready P2/P3 issues: #1171, #1167, #1182, #1095, #575, docs #1177/#1179/#1180',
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
- IPC contract: if your change adds a verb, capability or daemon.status field that IpcContractLevelTest's LEVEL_ADDS pins, bump IPC_CONTRACT_LEVEL as earlier additions did. No lane in this wave is expected to.
- Report as your final answer: the issue's state on main, PR number, branch, head SHA, test names (red then green), the gate results, and anything you could not do or verify.`

const LANES = [
  {
    key: 'S1',
    prompt: `Lane S1: gkrost/unidrive-cli#1171. localfs: its in-progress upload files (<name>.<8 hex>.unidrive-tmp, written by LocalFsProvider.copyDurably) are listed by delta and become state rows, then are recorded as deleted on the next walk.
Fix it in the provider: the delta walk (and any other listing: listChildren, getMetadata by path) never reports the provider's own staging files. Match the exact staging name shape, not any name ending in .unidrive-tmp that a user might own; say in the PR which rule you chose and why.
Also check: a staging file left behind by a crash. Is it swept somewhere? If not, say so in the PR; do not build a sweep unless it is a few lines.
Tests: a walk while a staging file exists does not list it; a user file with a similar but different name is still listed; the conformance suite still passes for localfs.
Branch: fix/1171-localfs-staging-in-delta. PR title: "localfs: delta and listings skip the provider's own upload staging files". Body: "Fixes #1171".`,
  },
  {
    key: 'S2',
    prompt: `Lane S2: gkrost/unidrive-cli#1167. Upload ignore probe: about 34 state-database reads (getEntry) per finished upload, from CacheIgnoreSource.probe asking for each possible rule file above the path, on every upload.
Measure first: count the getEntry calls per upload in a unit test with a counting fake or a wrapped StateDatabase, at a depth like the issue's.
Fix: answer repeated probes without going back to the database, for example a per-folder "rule file present / absent" cache. The invariant that must not regress: a rule file that is created, changed or deleted (through the mount, a sync pass or a remote change) takes effect for the next upload under it. Find every write path of a rule file and invalidate there, or key the cache on something that changes with it; explain the choice in the PR.
Tests, one per invariant: (a) the reads per upload drop to a small constant for repeated uploads in the same folders; (b) a new rule file excludes the next upload; (c) a deleted rule file stops excluding; (d) a changed rule file applies its new rules.
StateDatabase.kt is at its size baseline: put new code in its own file.
Branch: perf/1167-ignore-probe-cache. PR title: "Upload ignore probe: rule-file lookups cached per folder, not one state read per ancestor per upload". Body: "Fixes #1167".`,
  },
  {
    key: 'S3',
    prompt: `Lane S3: gkrost/unidrive-cli#1182. Linux Secret Service: when a credential is replaced, the old entry is removed best-effort (a failed discard only logs a warning, CredentialStore.kt, around :171-174 at the audit's commit), so superseded entries can pile up in the keyring.
Wanted: a replaced entry is removed reliably. A failed removal is retried on the next write or the next start until no superseded entry is left. If doctor already has a credentials check, have it report superseded entries it finds; if that needs more than a small addition, leave doctor out and say so.
Work against the existing fake or in-memory secret store abstraction; never a real keyring, never a real credential. Nothing secret in logs or test output.
Tests: a fake store whose first removal fails keeps the stale entry, and the next write (and, separately, the next start) removes it; a store whose removals always fail does not block the write of the new credential; the live entry is never removed.
Branch: fix/1182-secret-service-superseded. PR title: "Linux Secret Service: superseded credential entries are retried until removed". Body: "Fixes #1182".`,
  },
  {
    key: 'S4',
    prompt: `Lane S4: gkrost/unidrive-cli#1095, ONLY its agent-sized piece (see the issue's last comment): in the Internxt streaming gather path, a tombstone without a path must end an earlier live occurrence of the same id.
Leave #747-3 (needs a live account with legacy-encrypted names) and #747-8 (a listing-cache design call) untouched; say so in the body.
Find where the streaming path folds items by id and what a pathless deleted item does today. Write the failing test first with a recorded or hand-built page sequence (MockEngine or the provider's existing fakes): live item X at /a, then a pathless tombstone for X; the gather must not report X as live.
Also cover: a pathless tombstone for an id never seen as live changes nothing; a later live occurrence after the tombstone still wins.
Branch: fix/1095-pathless-tombstone. PR title: "Internxt streaming gather: a pathless tombstone ends the earlier live occurrence of its id". Body: "Part of #1095" (list what is left).`,
  },
  {
    key: 'S5',
    prompt: `Lane S5: gkrost/unidrive-cli#575. S3 createFolder: no marker-object PUT per folder unless needed (rclone writes none by default).
Read the issue for what "needed" means (an empty folder the user created and expects to see). Check every caller of createFolder on S3 (sync, mount mkdir, parents created for an upload) and every listing that infers folders from key prefixes.
Implement the issue's rule. Keep an empty folder created by the user visible after a restart and a fresh listing; that invariant must not regress.
Tests (MinIO-free unit tests where possible, plus the existing MinIO suite if it runs locally without credentials): uploading a/b/c.txt writes no marker for a/ or a/b/; an explicitly created empty folder still lists after a fresh listing; deleting the last file in a folder that was only implied behaves as the issue says.
If the S3 README describes markers, update that paragraph only (another lane edits the at-rest part of the same README; keep your edit small).
Branch: perf/575-s3-no-folder-marker. PR title: "S3: no marker object per folder unless the folder would otherwise be invisible". Body: "Fixes #575".`,
  },
  {
    key: 'S6',
    prompt: `Lane S6, documentation only: gkrost/unidrive-cli#1177, #1179 and #1180 (follow-ups of the private #859 audit; that audit is not available to you and must not be looked for).
- #1179: providers/s3/README.md and providers/dropbox/README.md get an at-rest paragraph per platform (Linux, Windows), matching SECURITY.md and the root README, pointing to sealing.
- #1177: README and SECURITY.md rank the unattended vault unlock options, safest first (systemd credential), and say for each which other processes can read the passphrase. Example unit files use the first option.
- #1180: a new page docs/user/local-data.md (or the docs folder the repo uses for user docs) listing every local data store the engine writes: config, credentials per provider, vault and key files, state databases, the transfer history, caches, logs, IPC tokens. For each: what it holds, how it is protected at rest on Linux and on Windows (default and with sealing on), and that nothing is sent anywhere except to the user's own cloud provider.
Every statement is checked against the source with file:line in your notes (not in the docs); where the code and an existing doc disagree, the code wins and you say so in the PR body. Describe protections, do not describe how to defeat them.
No code changes. Run the docs/site checks the repo has (e.g. the Pages build script) if any touch these files.
Branch: docs/1177-1179-1180-at-rest. PR title: "docs: at-rest protection per store, the unattended unlock options ranked, the S3 and Dropbox READMEs". Body: "Fixes #1177, Fixes #1179, Fixes #1180".`,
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
