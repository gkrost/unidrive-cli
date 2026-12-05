export const meta = {
  name: 'wave3-2026-12-01-review',
  description: 'Fix the owner review findings on draft PRs #1192-#1194, #1196, #1197 (five Sonnet agents, one worktree each)',
  phases: [{ title: 'Fixes', detail: 'one Sonnet agent per PR, in its own worktree' }],
}

const WT = '<repos>/unidrive-cli-wt-r3-'

const RULES = (pr) => `
Rules:
- Work ONLY in the worktree named above (cd there first; it is checked out on the PR branch). \`git fetch origin\` first; if origin/main moved, MERGE it (never rebase, never force-push).
- Git stash is SHARED by every worktree and other agents run in parallel: NEVER use git stash in any form. Set work aside with a WIP commit if needed.
- Read the PR and its review: \`gh pr view ${pr} -R gkrost/unidrive-cli\`, \`gh api repos/gkrost/unidrive-cli/pulls/${pr}/comments\`. Verify each finding against the code before fixing. If one is wrong, say why in the reply instead of changing code.
- Red, then green: a named test per finding that fails before the fix. No sleeps; use seams, latches, virtual time or fakes.
- No real cloud accounts, credentials, keyring, live daemon or mount. Never touch ~/.unidrive, ~/.config/unidrive, ~/.cache/unidrive. Never read a real state.db. Public repo: no personal data.
- Gate under \`flock ~/.cache/unidrive-gradle-gate.lock\`, from core/, output to logs in the worktree (grep, never dump): \`./gradlew -q testClasses detekt :sizeRatchet\` and \`./gradlew -q sizeRatchet -PsizeRatchetBase=origin/main\`, plus the tests of every module touched. Never raise a size baseline; move code into a new file instead. Known detekt findings from main: TrashRestoreRpcHandler(Test) and DaemonCommand TooManyFunctions; leave them unless your PR touches them.
- Commits concise, ending "Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>". \`git fetch\` before push; push to the PR branch. Keep the PR a draft; never merge, close or un-draft.
- Reply on EACH inline comment with what changed and the test name: \`gh api -X POST repos/gkrost/unidrive-cli/pulls/${pr}/comments/<id>/replies -f body=...\`, body ending "🤖 Generated with [Claude Code](https://claude.com/claude-code)".
- Final answer: head SHA, per finding the fix and test (red then green), gate results, anything not done or not verified.`

const LANES = [
  { key: '1192', prompt: `PR #1192 (#664, OneDrive restore by id, trash.list by original path). Worktree ${WT}1192.
1. [P2] comment 4752494136 (OneDriveTrashRestore.kt:48): a message that mentions the parent does not establish the parent is gone; e.g. a 403 "access to the parent folder was denied" maps to ParentGone before the status fallback, which sends the client down the wrong recovery path and hides the provider error. Map ParentGone only from specific Graph error codes or documented status+code combinations; keep unrelated failures (403 and others) as the provider error. Tests: 403 with a parent-mentioning message stays a provider error; the documented missing-parent response still maps to ParentGone.
2. [P2] comment 4752494150 (InternxtTrashRestore.kt:104): getOrPut re-runs its initializer for a stored null, and a throwing getFolderMeta returns null before the folder enters \`unfetchable\`, so N trashed files under one failing parent make N sequential failing requests. Cache failed lookups for the duration of the list request (distinguish not-yet-looked-up from looked-up-and-failed). Counting test: many trashed files under one failing parent cause exactly one lookup.
Module tests: :providers:onedrive:test :providers:internxt:test and any core/app module touched.` },
  { key: '1193', prompt: `PR #1193 (Part of #445, queued carries handle_id, uploading at 0 bytes marks the start). Worktree ${WT}1193.
1. [P2] comment 4752493477 (UploadSlotStart.kt:20): HydrationEventStream excludes every Uploading event from replay, including this zero-byte slot-acquired event. A subscriber that disconnects after queued and reconnects after slot acquisition can get a replay reporting complete without the event that starts the client's settle clock. Make the slot-start transition replayable (e.g. replay the latest slot-start per handle, or a distinct replayable event kind) without replaying byte-progress Uploading events, and keep "replay complete" truthful. Read the whole replay path and the IPC contract docs first; if the fix changes an event kind or field that IpcContractLevelTest LEVEL_ADDS pins, bump IPC_CONTRACT_LEVEL as earlier additions did, and update the contract doc. Tests: disconnect after queued, slot acquired while away, reconnect: replay contains the start; byte-progress Uploading events are still not replayed.
Module tests: :app:hydration:test and the IPC/cli modules touched.` },
  { key: '1194', prompt: `PR #1194 (#1176, Windows sealing default with Hello). Worktree ${WT}1194.
1. [P2] comment 4752495765 (WindowsSealDefaultTest.kt:151): the test passes the production sealableAtRestDefault() into OAuthService. Draft PR #1196 (branch feat/1175-secrets-at-rest, not merged; read it with \`git show origin/feat/1175-secrets-at-rest:<path>\`, do NOT merge it) makes that factory pick the real Secret Service on Linux, so after #1196 lands a desktop test run with an unlocked keyring writes a synthetic token entry that teardown of the temp dir does not remove. Inject a test protector on Linux (and on any non-Windows OS) through an existing seam or a small new one, while the Windows run keeps exercising real DPAPI. The fix must hold both on the current branch and after #1196 merges: check the #1196 factory signature so your seam survives that merge. Test: on Linux the test's protector is the injected one and no platform store is reached (a fake that would fail if the platform store were constructed, or an assertion on the chosen protector).
Module tests: :app:cli:test (at least the touched test classes) and :app:core:test if touched. Windows-only paths cannot be run here: say so.` },
  { key: '1196', prompt: `PR #1196 (#1175, Linux at-rest protection for tokens and config secrets). Worktree ${WT}1196.
1. [P2] comment 4752496920 (SealAtWrite.kt:46): resolvePassphrase runs before the try/catch of the best-effort vault open. Its systemd-credential branch calls Files.readString after isRegularFile; an unreadable file or one that vanishes between the calls throws out, and \`profile add\` or the local sign-in stops before writing, contrary to the helper's fallback contract. Move passphrase resolution inside the best-effort boundary (catch I/O failures there, fall back as designed, keep the warning). Tests: unreadable credential file and file deleted between check and read (use a seam, no sleeps): the write proceeds via the fallback with the warning.
2. [P2] comment 4752496929 (SealAtWrite.kt:146): \`auth begin\` is wrapped in signInSealed, but a flow that needs user action returns before the authenticated branch, while OneDrive and Dropbox may already have persisted pending flow state. On headless Linux the caller gets no warning about that write. Report the protection (or its absence) whenever pending flow state is written, i.e. on the pending result too. Test: a pending auth begin that persisted flow state returns the protection warning; one that persisted nothing does not invent one.
Module tests: :app:cli:test (touched classes) and :app:core:test if touched. No real keyring: fakes only.` },
  { key: '1197', prompt: `PR #1197 (#445 item 7, async hydration.open_read, readiness as the completed event). Worktree ${WT}1197.
1. [P2] comment 4752497889 (AsyncOpenReads.kt:132): cancel checks p.final under the lock but sets p.cancelled after releasing it; the worker checks p.cancelled for cleanup and success before taking the lock to publish final. A cancel can return true while the worker still publishes success, or report success while leaving a read handle open. Serialize cancellation with completion and cleanup (one lock, one state transition: either cancel wins and the handle is closed, or completion wins and cancel returns false). Deterministic interleaving tests with latches/seams for each window: cancel between the cleanup check and the success check; cancel after publish. Assert no handle leaks and the reported outcome matches.
2. [P2] comment 4752497893 (AsyncOpenReads.kt:100): byHandle reserves IDs only for async requests; a synchronous open goes straight to hydration.openForRead. A completed event of an earlier synchronous read can still be buffered when an async request reuses the ID, and this branch consumes the first matching ID regardless of path or operation, hiding the earlier completion. Correlate on more than the handle ID (path + operation, or a per-request token / generation) so a stale sync completion is passed through, not consumed. Test: sync read completes and stays buffered, async read reuses the ID; the sync completion is still delivered and the async one resolves its own request.
Module tests: :app:hydration:test and any IPC module touched.` },
]

phase('Fixes')
const results = await parallel(LANES.map(l => () =>
  agent(`${l.prompt}\n${RULES(l.key)}`, { label: `#${l.key} sonnet`, phase: 'Fixes', model: 'sonnet' })
    .then(r => ({ pr: l.key, report: r }))
))
return { prs: results.filter(Boolean) }
