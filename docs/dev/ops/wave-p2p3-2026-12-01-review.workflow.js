export const meta = {
  name: 'wave-p2p3-2026-12-01-review',
  description: 'Fix the owner review findings on draft PRs #1184-#1188 (five Sonnet agents, existing worktrees)',
  phases: [{ title: 'Fixes', detail: 'one Sonnet agent per PR, in the lane worktree' }],
}

const WT = '<repos>/unidrive-cli/.claude/worktrees/wf_8a0b84e1-36f-'

const RULES = (pr) => `
Rules:
- Work ONLY in the worktree named above (cd there first; it is checked out on the PR branch). \`git fetch origin\` first; if origin/main moved, MERGE it (never rebase, never force-push).
- Read the PR and its review: \`gh pr view ${pr} -R gkrost/unidrive-cli\`, \`gh api repos/gkrost/unidrive-cli/pulls/${pr}/comments\`. Verify each finding against the code before fixing. If one is wrong, say why in the reply instead of changing code.
- Red, then green: a named test per finding that fails before the fix. No sleeps; use seams, virtual time or fakes.
- No real cloud accounts, credentials, keyring, live daemon or mount. Never touch ~/.unidrive, ~/.config/unidrive, ~/.cache/unidrive. Never read a real state.db. Public repo: no personal data.
- Gate under \`flock ~/.cache/unidrive-gradle-gate.lock\`, from core/, output to logs in the worktree (grep, never dump): \`./gradlew -q testClasses detekt :sizeRatchet\` and \`./gradlew -q sizeRatchet -PsizeRatchetBase=origin/main\`, plus the tests of every module touched. Never raise a size baseline. Known: app:cli detekt reports TrashRestoreRpcHandler(Test) findings from main; leave them.
- Commits concise, ending "Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>". \`git fetch\` before push; push to the PR branch. Keep the PR a draft; never merge, close or un-draft.
- Reply on EACH inline comment with what changed and the test name: \`gh api -X POST repos/gkrost/unidrive-cli/pulls/${pr}/comments/<id>/replies -f body=...\`, body ending "🤖 Generated with [Claude Code](https://claude.com/claude-code)".
- Final answer: head SHA, per finding the fix and test (red then green), gate results, anything not done or not verified.`

const LANES = [
  { key: '1184', wt: 1, prompt: `PR #1184 (#1171, localfs staging files). Worktree ${WT}1.
1. [P2] comment 4749883447 (LocalFsProvider.kt:254): an upload or a move to a user file named like \`report.01234567.unidrive-tmp\` succeeds and returns the item, but the next getMetadata throws and the next delta omits it, so reconciliation can read a successful upload as a remote delete. Stage in a provider-owned namespace that can be excluded without hiding user files, or reserve the pattern and refuse uploads and moves into it before touching the destination. Pick one, say why. Tests: upload then metadata and delta; a rename into the reserved shape.
2. [P3] comment 4749883452 (same line): getMetadata uses Files.isRegularFile(p), which follows links, while the walks read NOFOLLOW_LINKS attributes; a staging-shaped symlink can be listed but reported missing. One no-follow staging predicate in all paths, name checked before any extra attribute read. Symlink test comparing delta, listChildren and getMetadata (skipped where symlinks are unavailable).
Module tests: :providers:localfs:test.` },
  { key: '1185', wt: 6, prompt: `PR #1185 (docs #1177/#1179/#1180). Worktree ${WT}6. Docs only.
1. [P2] comment 4749883753 (docs/user/local-data.md:49): the OneDrive upload-session file is described as holding no token, but GraphApiService persists a pre-authenticated upload URL for resumption, used without an Authorization header. Call it a temporary credential for that upload session, distinct from the account OAuth token; advise leaving live session files out of diagnostic material.
2. [P3] comment 4749883763 (README.md:100): the vault cannot supply its own unlock passphrase (PassphraseSources.vaultSecret defaults to null; XtraProviderWiring supplies it only for the X-tra passphrase from an unlocked vault). Remove the vault-copy step from the vault unlock order in README and SECURITY.md; describe it only for the X-tra passphrase.
3. [P3] comment 4749883772 (docs/user/local-data.md:64): the shell and PowerShell launchers pass -Xlog:gc* with rotating output for a daemon, so GC logs exist on ordinary runs. Document GC logs separately from fatal-error logs and OOM heap dumps, each with when it is created (check the launchers for paths and rotation).
No Gradle gate needed; run the site check (scripts/site). Ignore the red-test rule (docs).` },
  { key: '1186', wt: 3, prompt: `PR #1186 (#1182, superseded Secret Service entries). Worktree ${WT}3.
1. [P2] comment 4749884077 (CredentialStore.kt:191): when canonicalId and literalId differ, the Keychain implementation treats item-not-found as success. If removal under the id that owns the revision fails, the absent alias still returns normally, \`any\` drops the pending revision, and it is never retried. Treat confirmed absence as settled per id; keep the revision while any candidate id has an unresolved failure. Test: distinct canonical and literal ids, absent under one, transient failure under the other.
2. [P2] comment 4749884081 (SupersededReferences.kt:21): pending() turns an unreadable sidecar into an empty list; settle() can then delete it or overwrite it with only the new reference, losing earlier pending removals. Distinguish absent / read / unreadable; on a read failure keep the file untouched and retry later. Test: fault-injected read with existing pending entries; none disappear.
Fake keychain only; nothing secret in output. Module tests: :app:core:test plus the internxt, dropbox and onedrive provider tests.` },
  { key: '1187', wt: 2, prompt: `PR #1187 (#1167, ignore probe cache). Worktree ${WT}2.
1. [P2] comment 4749884289 (RuleFileRow.kt:21): both GLOB patterns start with \`*/\`, so no path index can seek; the reviewer got \`SCAN sync_entries USING INDEX idx_path\` even with no rule files, so every 5 s scan is a whole-table scan on a large mount (the counting fake hides it). Batch exact candidate paths with indexed IN lookups, or a sparse partial index over rule-file rows with a predicate SQLite can match. Prove it with EXPLAIN QUERY PLAN on a real StateDatabase in a test (SEARCH, not SCAN). Measure the zero-rule large-table case (about 100k rows) and the many-folders case; put the numbers in the PR body (gh api -X PATCH .../pulls/1187 -F body=@file). StateDatabase.kt is at its size baseline.
2. [P2] comment 4749884293 (RuleFileRows.kt:72): a loader can pass the generation check, pause, newScan increments the generation and clears the snapshot, then the loader publishes the old map and the next reader accepts it. Publish a generation-tagged snapshot readers validate, or serialize invalidation and publication under one lock. Test with a synchronization seam: invalidation between the final check and the publish.
Module tests: the FULL :app:sync, :app:engine-core and :app:hydration suites after the last change.` },
  { key: '1188', wt: 5, prompt: `PR #1188 (#575, S3 implicit folders). Worktree ${WT}5.
1. [P2] comment 4749884510 (ImplicitFolders.kt:97): moving the last child out of an implicit folder (/a/only.txt to /b/only.txt as a MoveRemote) leaves no key under a/, but keepEmptied only considers DeleteRemote, so a later full listing can read the still-present local /a as remotely deleted. Collect the source ancestors of successful remote moves as well as deletes; keep any tracked folder still present locally. Test: cross-folder move, a fresh S3 listing, another reconciliation.
2. [P2] comment 4749884515 (same line): \`dir\` comes from the action's local path; an aliased folder's row has a distinct remotePath (as applyMoveRemote and applyCreateRemoteFolder use). Use \`row.remotePath ?: dir\` for provider calls, \`dir\` for local checks. Test: final-child delete with distinct local and remote folder names.
3. [P2] comment 4749884521 (ImplicitFolders.kt:111): finalization calls holdsItem per folder over the whole upload plan, about N²/2 checks for N sibling folders with one upload each. Collect successful descendants' ancestor prefixes in a set once, check membership during deepest-first finalization, add newly created marker ancestors to the set. Counting test with one file per sibling: work proportional to total path depth.
Try the MinIO suite if it runs with a local container and no cloud account; otherwise say so. Module tests: :app:core :app:sync :app:sync-tracking :providers:s3.` },
]

phase('Fixes')
const results = await parallel(LANES.map(l => () =>
  agent(`${l.prompt}\n${RULES(l.key)}`, { label: `#${l.key} sonnet`, phase: 'Fixes', model: 'sonnet' })
    .then(r => ({ pr: l.key, report: r }))
))
return { prs: results.filter(Boolean) }
