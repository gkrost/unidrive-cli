export const meta = {
  name: 'wave2-2026-12-01-review',
  description: 'Fix the review findings on draft PRs #1189-#1191 (three Sonnet agents, existing worktrees)',
  phases: [{ title: 'Fixes', detail: 'one Sonnet agent per PR, in the lane worktree' }],
}

const WT = '<repos>/unidrive-cli/.claude/worktrees/wf_f023a175-340-'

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
  { key: '1189', prompt: `PR #1189 (#1028 item 8, daemon G1 periodic GC). Worktree ${WT}4.
[P2] comment 4751424976 (dist/launcher/unidrive.sh.tmpl:89): both launcher templates enter the daemon-only block only when --watch immediately follows sync. SyncCommand also accepts \`sync -w\` and \`sync --force-delete --watch\` (check every spelling and option order SyncCommand accepts), so those long-running processes miss the flag. Conversely an option VALUE named autostart (e.g. \`-p autostart status\`) can select the block for a one-shot command.
Fix in both templates: skip global options and their values (read the CLI's global options to know which take a value) to find the actual subcommand, then check the sync arguments for either watch spelling in any position. Keep the existing daemon-only block shared with the other daemon flags (-Xlog:gc etc.) correct for all of them, and keep DaemonAutospawn consistent.
Tests: sh template with \`sync -w\`, \`sync --force-delete --watch\`, and a one-shot \`-p autostart status\` (no flag); the same assertions in the PowerShell launcher test (Windows-only, say it was not run here). Module tests: the cli launcher tests.` },
  { key: '1190', prompt: `PR #1190 (#1156, Internxt idle-poll folder echo). Worktree ${WT}1.
1. [P2] comment 4751425618 (InternxtProvider.kt:3734): reapLaggedDeletions keeps the stream's live row when the parent-content request fails or the parent is beyond the per-poll cap, yet the cursor can advance; on the next poll the echo filter drops that folder before verification, so a folder already trashed in its parent's listing can stay visible. Suppress repeated content checks only for a folder revision that was successfully verified against its parent; failed or skipped checks stay eligible. Test: first content request fails, second returns the folder absent; the second poll emits the tombstone. Add one for the per-poll cap skip as well.
2. [P2] comment 4751425631 (InternxtEchoFolders.kt:40): the echo predicate ignores the modification time. A late folder update inside the rewind window that keeps name and parent but changes the mtime is dropped when another item advanced the cursor. Include the modification time delivered to the engine (folderToCloudItem's modificationInstant vs the tracked row's modified, at the precision the engine compares) in the equality. Test: tracked folder with an older mtime, incoming same name and parent, changed mtime, updatedAt behind the global cursor: it is delivered.
Module tests: :providers:internxt:test.` },
  { key: '1191', prompt: `PR #1191 (#972, deleteMany). Worktree ${WT}6.
1. [P1] comment 4751426402 (S3BatchDelete.kt:31): S3Api.deleteMany puts escapeXml(key) into <Key>, which leaves CR literal; XML normalises CR and CRLF to LF, so a key with CR reaches S3 as a different key and a quiet success marks the requested item deleted while it remains. Emit CR (and any other char XML would normalise, e.g. tab/LF if relevant to attribute vs text) as a numeric character reference, and route keys XML 1.0 cannot represent at all (e.g. control chars below 0x20 other than tab/LF/CR, lone surrogates) through the existing single-key DELETE. Test: request-body round trip parsing the XML back and asserting exact key equality for CR, LF, CRLF; a key with an unrepresentable char goes single-key.
2. [P2] comment 4751426411 (S3BatchDelete.kt:42): DeleteObjects <Error> is reduced to its key, so a refused slot gets a generic ProviderException and loses the S3 code and message (object lock, policy). Carry code, message and the response request id out of deleteMany, and map each refused slot through the provider's existing error classification (the one a single DELETE uses). Extend the partial-failure test to assert the details.
3. [P2] comment 4751426415 (S3BatchDelete.kt:31): any exception from the batch call falls back to one DELETE per key, so an authentication failure on a 1,000-key chunk sends 1,000 failing requests. requireOk already distinguishes AuthenticationException from an unsupported operation. On auth failure return that error in every affected slot and send no further requests for later chunks; keep the per-key fallback only for an unsupported batch operation or failures that can be isolated by key. Test: multi-key batch with an auth failure: one request, the error in every slot.
Module tests: :providers:s3:test plus :app:core, and the cli tests if a signature changes.` },
]

phase('Fixes')
const results = await parallel(LANES.map(l => () =>
  agent(`${l.prompt}\n${RULES(l.key)}`, { label: `#${l.key} sonnet`, phase: 'Fixes', model: 'sonnet' })
    .then(r => ({ pr: l.key, report: r }))
))
return { prs: results.filter(Boolean) }
