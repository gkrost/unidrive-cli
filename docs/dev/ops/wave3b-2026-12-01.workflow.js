export const meta = {
  name: 'wave3b-2026-12-01',
  description: 'One Sonnet lane: #798 presence guard for the four destructive verbs (after #1192 merged)',
  phases: [{ title: 'Lane', detail: 'one Sonnet agent to a draft PR' }],
}

const RULES = `
Rules (unidrive-cli, Kotlin/JVM, Gradle composite under core/):
- First \`git fetch origin\`. Read the issue in full, comments included: \`gh issue view 798 -R gkrost/unidrive-cli --comments\`. Owner decisions in the comments are binding; quote them in the PR body as "Owner decision (date): ...". No gh polling loops.
- Verify the issue's claims on origin/main, with file:line, BEFORE changing anything.
- Open PR #1197 belongs to another session: never touch or push to it. It also changes ipc-contract/sessions/presence-destructive.ndjson and takes IPC level 30. When it merges, merge origin/main and resolve.
- Git stash is SHARED by every worktree: NEVER use git stash in any form. Use a WIP commit to set work aside.
- Red, then green: one named test per invariant, failing on main first. No sleeps; deterministic fakes.
- No real cloud accounts, credentials, keyring, live daemon or mount. Never touch ~/.unidrive, ~/.config/unidrive, ~/.cache/unidrive. Never read a real state.db. Public repo: no personal data.
- Gate under \`flock ~/.cache/unidrive-gradle-gate.lock\`, from core/, output to logs in the worktree (grep, never dump): \`./gradlew -q testClasses detekt :sizeRatchet\` and \`./gradlew -q sizeRatchet -PsizeRatchetBase=origin/main\`, plus the tests of every module touched. Never raise a size baseline; new code in new files. Known detekt findings from main: TrashRestoreRpcHandler(Test) and DaemonCommand TooManyFunctions; leave them.
- Commits concise, ending "Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>". \`git fetch\` before every push; MERGE origin/main if it moved (never rebase, never force-push).
- A DRAFT PR: \`gh pr create --draft\`, body ending "🤖 Generated with [Claude Code](https://claude.com/claude-code)". Never merge, close or un-draft; never close issues.
- IPC contract: if the change alters what IpcContractLevelTest's LEVEL_ADDS pins (a new refusal token, capability or verb behaviour clients must know), say so in the PR and do NOT bump IPC_CONTRACT_LEVEL yourself; the merger assigns the level after #1197 (30).
- Final answer: issue state on main, PR number, branch, head SHA, tests (red then green), gate results, anything not done or not verified.`

const PROMPT = `gkrost/unidrive-cli#798, the four-verb batch the owner decided on 2026-11-27: put the destructive verbs under the presence guard, next to \`auth.logout\` (today \`IpcAuth.PRESENCE_DESTRUCTIVE_VERBS = setOf("auth.logout")\`, IpcAuth.kt:278 at 084575c9). The verbs, per the owner's comment (use the exact IPC verb names from the code): profile remove, trash empty / purge, send held deletes, and the X-tra key export. Find each handler and its verb name; if a verb in the decision does not exist over IPC, say so and skip it rather than inventing it.
The mechanism (enroll, challenge, proofs, refusal tokens) already exists: PresenceProofs.kt, the \`presence-destructive.ndjson\` corpus session. Reuse it; no new mechanism.
Tests, one per invariant: each added verb is refused without a valid proof (the existing refusal token); each is served with a valid proof; a proof for one verb or nonce does not authorize another; a profile with no presence enrollment behaves as the owner decided for auth.logout (check what that is and mirror it); non-destructive verbs are unaffected. Corpus sessions for the refusal and success of each added verb.
Update the daemon / IPC spec section that lists guarded verbs.
Branch: feat/798-presence-destructive-verbs. PR title: "Presence guard: profile remove, trash purge, held deletes and X-tra key export need a presence proof". Body: "Part of #798" (what is left).`

phase('Lane')
const r = await agent(`${PROMPT}\n${RULES}`, { label: '#798 sonnet', phase: 'Lane', model: 'sonnet', isolation: 'worktree' })
return { report: r }
