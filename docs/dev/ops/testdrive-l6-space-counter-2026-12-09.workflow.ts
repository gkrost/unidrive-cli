// Lane L6 of the plan for the observations of the 2026-12-08 test drive: the upstream half of #1375,
// the bridge's space counter, on the local evaluation stack. The plan is
// testdrive-observations-plan-2026-12-08.md, next to this file. Its other five lanes are not in this
// run: on 2026-12-09 another session had started or queued them (#1376, #1377, the per-install key of
// #1161, its sync group, and the engine side of #1375).
//
// What the script decides itself, never on a subagent's word: that docker answers from this machine,
// that the pinned trees stand at their commits, that the stack is within its safety envelope before
// and after, what the numbers script prints, and that no local or personal detail is in the texts
// meant for upstream.
//
// The stages after the numbers are not written here. Whether there is a patch to make, in which
// repository, and how it is proved on the stack follow from what the trace and the numbers find, so
// the run stops at a hole there and the findings write the rest.

interface TraceRow {
  /** The operation as a user or a job triggers it, for example "DELETE /api/storage/trash" or "a folder that holds files is deleted". */
  operation: string;
  /** Repository-relative file and line of the entry point, for example "drive-server-wip/src/modules/storage/usecase.ts:120". */
  entry: string;
  /** What reaches the bridge: the client call and the bridge handler it reaches, or "nothing" when the drive does not call the bridge for this operation. */
  bridgeCall: string;
  /** How the bridge's counter (totalUsedSpaceBytes) moves on this operation. */
  counter: "up" | "down" | "not at all";
  /** How the Drive's usage figure (GET /api/users/usage) moves on this operation. */
  driveUsage: "up" | "down" | "not at all";
  /** The lines read that show it: path:line with a few words each, from the entry point to the counter. */
  evidence: string;
}

interface FixSite {
  /** The repository the change is in. */
  repo: "bridge" | "drive-server-wip";
  /** Repository-relative file and line. */
  where: string;
  /** One sentence: what the smallest change that makes this path subtract from the counter does. */
  change: string;
}

interface Trace {
  /** One row per operation that removes, trashes or purges a file or a folder, in the drive or in a job. */
  rows: TraceRow[];
  /** The rule that decides the check: where the migrated flag is set on a user, and what each branch compares. Two or three sentences with path:line. */
  checkRule: string;
  /** Where a change makes every removal subtract from the counter, or call the one that does. Empty when the code already does. */
  fixSites: FixSite[];
  /** True only when no such change exists without a database migration. */
  needsSchemaChange: boolean;
  /** What the code alone cannot tell. Empty when nothing is open. */
  open: string[];
}

interface RowCheck {
  /** The operation of the row, as the trace names it. */
  operation: string;
  /** True only when you read every link of the chain yourself and the code shows what the row says. */
  holds: boolean;
  /** What you read, with path:line. When the row is wrong: what the code does instead. */
  evidence: string;
}

interface TraceCheck {
  /** One entry per row of the trace. */
  rows: RowCheck[];
  /** Operations that remove or trash bytes and have no row in the trace, each with path:line. Empty when none is missing. */
  missing: string[];
  /** Fix sites of the trace that are wrong, unnecessary or larger than the smallest change, each with the reason. */
  disputed: string[];
  /** Whether the trace's reading of the migrated flag and of the check is right. */
  checkRuleHolds: boolean;
}

interface Repro {
  /** True only when the script exists, ran to the end, and printed the MEASURE and UPLOAD lines in the agreed shape. */
  written: boolean;
  /** Two or three sentences with the numbers of your run: the counter at each step and the Drive's figure at each step. When written is false: why, in one or two sentences. */
  seen: string;
}

interface PatchOutcome {
  /** "patched and verified on the stack" when the numbers script ran against the patched services and the counter gave back what the uploads added; "patched, not verified on the stack" when the patch and its tests stand but the stack did not get it; "not patched" when there is no patch. */
  state: "patched and verified on the stack" | "patched, not verified on the stack" | "not patched";
  /** One or two sentences: what the patch changes, or why there is none. */
  summary: string;
  /** The patch files under patches/, as paths from the repository root. Empty when there is none. */
  patches: string[];
  /** The unit tests the patch adds, each with its repository and its file: "bridge tests/lib/...: name". Empty when there is none. */
  tests: string[];
  /** The image the bridge of the stack runs now, as docker names it. */
  bridgeImage: string;
  /** What the numbers printed against the patched services: the counter at each step, and the answer to the 16 MiB upload when it was tried. */
  numbers: string;
}

interface RecordResult {
  /** True when your commits are on main of the evaluation repository. */
  committed: boolean;
  /** The files under docs/upstream/, as paths from the repository root. Empty when there is none. */
  upstreamTexts: string[];
  /** One or two sentences: what you recorded or changed, and what you declined. */
  note: string;
}

interface ReadPoint {
  /** The file and the line or the passage. */
  where: string;
  /** One sentence: what is unclear, what the text states without supporting it, or what a maintainer will ask. */
  problem: string;
  /** What the text says instead. */
  suggestion: string;
}

interface Read {
  /** The points to fix, most important first. Empty when the text needs none. */
  points: ReadPoint[];
  /** True when the text names a person, a machine, an e-mail address or a local path, or says where the runs were made. */
  namesLocalDetails: boolean;
  /** Where, when namesLocalDetails is true. Empty otherwise. */
  localDetails: string;
}

interface Measure {
  step: string;
  bridge: number;
  drive: number;
  files: number;
  migrated: number;
}

interface Upload {
  name: string;
  status: number;
  bytes: number;
}

interface Numbers {
  /** True when the steps baseline, uploaded and purged were all printed. */
  found: boolean;
  /** bridge(uploaded) minus bridge(baseline): what the uploads added to the counter. */
  added: number;
  /** bridge(uploaded) minus bridge(purged): what the trash and the purge gave back. */
  givenBack: number;
  /** drive(uploaded) minus drive(baseline). */
  driveAdded: number;
  /** drive(uploaded) minus drive(purged). */
  driveGivenBack: number;
  /** The account's migrated flag at the purge. */
  migrated: number;
  /** One line for a report. When found is false: what was printed instead. */
  line: string;
}

interface Finding {
  /** The issue, the file or the operation. */
  where: string;
  /** One sentence: what was found. */
  what: string;
  /** What showed it: the lines read, or the command with the output that proved it. */
  evidence: string;
  /** "verified" when an independent subagent or a deterministic check confirmed it; otherwise "unconfirmed". */
  status: "verified" | "unconfirmed";
  /** "high" only for data loss, a crash, a wrong result or a stack outside its rules. */
  severity: "low" | "medium" | "high";
}

interface WorkflowReport {
  conclusion: string;
  findings: Finding[];
  /** What the run checked and how. */
  verified: string[];
  /** What the run did not look at or could not check, and why. */
  notCovered: string[];
}

interface StackState {
  /** How many containers of the stack docker lists as running. */
  containers: number;
  /** How many of them report healthy. */
  healthy: number;
  /** The image the bridge runs, as docker names it. Empty when it is not running. */
  bridgeImage: string;
}

interface Trees {
  /** True when every tree under upstream/ stands at the commit of upstream.lock and has no change. */
  pinned: boolean;
  /** The first tree that does not, when one does. */
  problem: string;
}

interface Details {
  /** True when no local or personal detail was found. */
  clean: boolean;
  /** The lines that hold one, as grep printed them. Empty when clean. */
  lines: string[];
}

const REPO = "gkrost/unidrive-cli";
const ISSUE = 1375;
const STACK_PROJECT = "internxt-eval";
const REPRO_SCRIPT = "scripts/repro-space-counter.sh";
const MIB = 1_048_576;
/** An upload round that added less than this to the counter proves nothing. */
const MIN_ADDED_BYTES = 2 * MIB;
/** A gap of this size between the counter and the Drive's figure is a finding even when the trash and the purge behave. */
const NOTICEABLE_GAP_BYTES = 8 * MIB;
const ENVELOPE_TIMEOUT_MS = 180_000;
const REPRO_TIMEOUT_MS = 1_800_000;

const TRACER =
  "You trace data through two TypeScript code bases you have not seen before, the Internxt bridge and the Internxt drive server, and you report only what you read. You follow every call chain to its end and cite path:line for each claim; what the code cannot tell you, you name as open instead of guessing. You edit no file and you do not run docker.";
const CHECKER =
  "You check a trace that someone else made against the code. You have not seen it being made. You read the code yourself, you look first for what the trace misses or gets backwards, and you report only what you read, with path:line. Approving takes evidence. You edit no file and you do not run docker.";
const REPRODUCER =
  "You write small, careful bash scripts that measure a running system and print numbers, and you run them on this machine. A number you did not print is a number you do not report. You never expose a secret, and you change nothing beyond what your task names.";
const RECORDER =
  "You write precise technical English for two readers: the record of a local evaluation, and the maintainers of an open-source project who have never seen this machine. Nothing local or personal goes into a text meant for them. You commit as you go, and you push nothing.";
const READER =
  "You read a technical text as the person it is written for: a maintainer of an open-source project who has never seen this machine. You say what is unclear, what the text does not support and what you would ask next. You judge from the text alone. You edit no file and you do not run docker.";

/** Every finding is reported the moment it lands, so a run that dies later keeps it. */
const findings: Finding[] = [];
function note(finding: Finding): void {
  findings.push(finding);
  report(finding);
}

/** The end of what a command printed, for the subagent that has to act on it. */
function tailOf(text: string, length: number): string {
  return text.slice(-length).trim();
}

async function pinnedTrees(evalDir: string): Promise<Trees> {
  const lock = await world.run("git", ["-C", evalDir, "show", "HEAD:upstream.lock"], { output: "full" });
  if (lock.exitCode !== 0) return { pinned: false, problem: `upstream.lock could not be read: ${tailOf(lock.stderr, 300)}` };
  for (const line of lock.stdout.split("\n")) {
    const text = line.trim();
    if (text.length === 0 || text.startsWith("#")) continue;
    const fields = text.split(/\s+/);
    const repo = fields[0];
    const commit = fields[1];
    const dir = `${evalDir}/upstream/${repo}`;
    const head = await world.run("git", ["-C", dir, "rev-parse", "HEAD"], { output: "full" });
    if (head.exitCode !== 0 || head.stdout.trim() !== commit) {
      return { pinned: false, problem: `${repo} is at ${head.stdout.trim().slice(0, 12) || "(no head)"}, the lock says ${commit.slice(0, 12)}` };
    }
    const state = await world.run("git", ["-C", dir, "status", "--porcelain"], { output: "full" });
    if (state.exitCode !== 0 || state.stdout.trim().length > 0) return { pinned: false, problem: `${repo} has a change: ${tailOf(state.stdout, 200)}` };
  }
  return { pinned: true, problem: "" };
}

/** The stack's running containers, as docker lists them with the context rootless. */
async function stackState(): Promise<StackState> {
  const ps = await world.run(
    "docker",
    ["--context", "rootless", "ps", "--filter", `label=com.docker.compose.project=${STACK_PROJECT}`, "--format", "{{.Names}}\t{{.Status}}\t{{.Image}}"],
    { output: "full" },
  );
  const rows = ps.stdout.split("\n").filter((line) => line.length > 0);
  let bridgeImage = "";
  for (const row of rows) {
    if (row.startsWith(`${STACK_PROJECT}-bridge-`)) bridgeImage = row.split("\t")[2];
  }
  return {
    containers: rows.length,
    healthy: rows.filter((row) => row.includes("(healthy)")).length,
    bridgeImage,
  };
}

/** The repository's own check of the stack against its safety rules. Exit code 0 when every rule holds. */
async function envelope(evalDir: string): Promise<WorldRunResult> {
  return world.run("bash", [`${evalDir}/scripts/verify-envelope.sh`], { timeoutMs: ENVELOPE_TIMEOUT_MS, output: { tail: 4_000 } });
}

/**
 * Whether the texts meant for upstream, and the patches, hold a home path, this machine's name, the
 * login name or an e-mail address that is not an example address.
 */
async function localDetails(evalDir: string, home: string, host: string, login: string): Promise<Details> {
  const dirs: string[] = [];
  for (const dir of [`${evalDir}/docs/upstream`, `${evalDir}/patches`]) {
    const exists = await world.run("test", ["-d", dir], { output: "discard" });
    if (exists.exitCode === 0) dirs.push(dir);
  }
  if (dirs.length === 0) return { clean: true, lines: [] };
  const found: string[] = [];
  const names = ["-r", "-n", "-i", "-F", "-e", home, "-e", host];
  if (login.length >= 4) names.push("-e", login);
  const byName = await world.run("grep", names.concat(dirs), { output: { tail: 32_768 } });
  if (byName.exitCode === 0) found.push(...byName.stdout.split("\n").filter((line) => line.length > 0));
  const address = "[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}";
  const byMail = await world.run("grep", ["-r", "-n", "-i", "-E", "-e", address].concat(dirs), { output: { tail: 32_768 } });
  if (byMail.exitCode === 0) {
    for (const line of byMail.stdout.split("\n")) {
      const real = (line.match(new RegExp(address, "g")) ?? []).filter((one) => !/@(example\.(com|org|net)|localhost|test)$/i.test(one));
      if (line.length > 0 && real.length > 0) found.push(line);
    }
  }
  if (byName.exitCode > 1 || byMail.exitCode > 1) found.push(`grep could not read everything: ${tailOf(`${byName.stderr}\n${byMail.stderr}`, 400)}`);
  return { clean: found.length === 0, lines: found.slice(0, 40) };
}

function parseMeasures(text: string): Measure[] {
  const found: Measure[] = [];
  for (const line of text.split("\n")) {
    const match = /^MEASURE (\S+) bridge=(\d+) drive=(\d+) files=(\d+) migrated=([01])\s*$/.exec(line.trim());
    if (match !== null) found.push({ step: match[1], bridge: Number(match[2]), drive: Number(match[3]), files: Number(match[4]), migrated: Number(match[5]) });
  }
  return found;
}

function parseUploads(text: string): Upload[] {
  const found: Upload[] = [];
  for (const line of text.split("\n")) {
    const match = /^UPLOAD (\S+) status=(\d+) bytes=(\d+)\s*$/.exec(line.trim());
    if (match !== null) found.push({ name: match[1], status: Number(match[2]), bytes: Number(match[3]) });
  }
  return found;
}

function measureAt(measures: Measure[], step: string): Measure | undefined {
  for (const measure of measures) {
    if (measure.step === step) return measure;
  }
  return undefined;
}

/** What the numbers of one run say, from the steps baseline, uploaded and purged. */
function numbersOf(measures: Measure[]): Numbers {
  const baseline = measureAt(measures, "baseline");
  const uploaded = measureAt(measures, "uploaded");
  const purged = measureAt(measures, "purged");
  if (baseline === undefined || uploaded === undefined || purged === undefined) {
    return {
      found: false,
      added: 0,
      givenBack: 0,
      driveAdded: 0,
      driveGivenBack: 0,
      migrated: 0,
      line: `the steps baseline, uploaded and purged were not all printed; the steps seen: ${measures.map((measure) => measure.step).join(", ") || "none"}`,
    };
  }
  const added = uploaded.bridge - baseline.bridge;
  const givenBack = uploaded.bridge - purged.bridge;
  const driveAdded = uploaded.drive - baseline.drive;
  const driveGivenBack = uploaded.drive - purged.drive;
  return {
    found: true,
    added,
    givenBack,
    driveAdded,
    driveGivenBack,
    migrated: purged.migrated,
    line: `the counter went from ${baseline.bridge} to ${uploaded.bridge} to ${purged.bridge} bytes (the uploads added ${added}, the trash and the purge gave back ${givenBack}); the Drive's figure went from ${baseline.drive} to ${uploaded.drive} to ${purged.drive} (added ${driveAdded}, given back ${driveGivenBack}); the account's migrated flag is ${purged.migrated}`,
  };
}

function ground(evalDir: string): string {
  return [
    `The evaluation repository is ${evalDir}: local, no remote. It runs Internxt's own services as one Docker Compose project, ${STACK_PROJECT}, at the commits pinned in upstream.lock; this lane reads two of the trees, upstream/bridge and upstream/drive-server-wip. docs/spike-plan.md holds the plan, the findings W1 to W14 and the results log; W14 is this lane's subject.`,
    `The defect is filed as ${REPO}#${ISSUE} (gh issue view ${ISSUE} --repo ${REPO}): the bridge refuses an upload with 420 Max space used by its own counter, totalUsedSpaceBytes on the user's document, while the Drive's usage figure (GET /api/users/usage) says there is room. After a day of uploads, trashes and purges the counter stood above what the account held.`,
  ].join("\n\n");
}

function stackRules(): string {
  return [
    "Rules of this machine and this stack:",
    "- Every command you run that mentions docker starts with DOCKER_CONTEXT=rootless on its first line, or goes through a script that sources scripts/local-daemon.sh. Before you change anything, docker info --format '{{.Name}}' must print what hostname prints; when it does not, stop and say so. Never fall back to a docker command without the context.",
    "- .env and state/test-account.json hold generated secrets and the throwaway account's credentials. Never print, echo or copy a value out of them into an answer, a committed file or a log. Read a document out of a database by naming the fields you want, never by excluding fields: the account's documents hold password hashes.",
    "- The throwaway account only. The trees under upstream/ stay as they are: no edit in them, ever.",
    "- Nothing is pushed and nothing is posted: the repository has no remote, and the text for the maintainers of Internxt is left in the repository.",
    "- If a check cannot be passed honestly, or these instructions contradict each other, escalate and say so plainly rather than working around it.",
  ].join("\n");
}

function traceAsk(evalDir: string): string {
  return [
    ground(evalDir),
    "Trace where the bridge's space counter moves, from the code only.",
    "Starting points, read at the pinned commits:",
    "- Bridge, lib/core/buckets/usecase.ts:393-407 and :536-563: the check. A user with the migrated flag is refused when maxSpaceBytes is below totalUsedSpaceBytes plus the size; without the flag the size of the locked frames is added to the comparison as well.",
    "- Bridge, lib/core/bucketEntries/usecase.ts:207-229 (createEntry adds to the counter) and :231-256 (removeEntry subtracts); lib/core/users/MongoDBUsersRepository.ts:107-118 (the increment); lib/server/http/gateway/controller.ts:257 and :292 (the gateway handlers that reach them).",
    "- Drive: src/externals/bridge/bridge.service.ts and whatever else calls the bridge (search the whole of src for the bridge client, its base URL and each of its methods). Entry points that remove: src/modules/file/file.controller.ts (@Delete('/:uuid') at line 567, @Delete('/:bucketId/:fileId') at 590, the versions at 213, and the folders), the storage module (moving to the trash, emptying it, DELETE /storage/trash), and every queue job, cron or worker that deletes a file, a folder or a shard.",
    "What to produce:",
    "1. One row per operation a user or a job can trigger that removes, trashes or purges a file or a folder: the entry point, whether it reaches the bridge and through which handler, and whether the counter moves. Read each call chain to its end; do not infer from a name.",
    "2. checkRule: where the migrated flag is set on a user, and what each branch compares.",
    "3. fixSites: for every path that removes bytes without subtracting them from the counter, the smallest change that makes it subtract, or call the one that does, so that the counter and the Drive's figure agree after a trash and after a purge. Name the repository, the file and the line. needsSchemaChange is true only when no such change exists without a database migration.",
    "4. open: what the code alone cannot tell you.",
    "Read-only: edit no file, in either tree or anywhere else, and do not run docker. Cite path:line in the evidence of every row.",
  ].join("\n\n");
}

function checkAsk(evalDir: string, trace: Trace): string {
  return [
    ground(evalDir),
    "Check this trace of the bridge's space counter against the code. You have not seen it being made. Here it is as its author reported it:",
    JSON.stringify(trace),
    `Read both trees yourself, under ${evalDir}/upstream/. For every row: does the code show what the row says, from the entry point to the counter? Then look for what is not there: an operation that removes or trashes bytes and has no row; a row that says the counter moves where the code does not move it, or the reverse; a fix site that would not make the counter and the Drive's figure agree, or that is larger than the smallest change. Say whether the trace's reading of the migrated flag and of the check is right.`,
    "Read-only: edit no file and do not run docker. Cite path:line. holds is true only when you read every link of the chain yourself.",
  ].join("\n\n");
}

function reproAsk(evalDir: string): string {
  return [
    ground(evalDir),
    `Write the numbers script of this lane: ${evalDir}/${REPRO_SCRIPT}, beside scripts/repro-observations.sh, whose conventions it follows. Read that script first: it sources scripts/local-daemon.sh, which pins the docker context to this machine's rootless daemon and refuses any other; it reads the bridge's database with mongosh and the Drive's with psql through docker compose exec; it calls the Drive's API with curl and the session token in state/spike-token.txt.`,
    "The script does this, and prints a MEASURE line after each step:",
    "1. skewed: the counter and the Drive's figure as they are now. Only with --reset-counter; the script then sets the counter to the Drive's figure and prints baseline. Without the flag it prints baseline only.",
    "2. Three files of 4 MiB are uploaded through the Drive's API into a new folder at the root; then uploaded.",
    "3. They are trashed through the Drive's API; then trashed.",
    "4. They are purged from the trash (the whole trash when the API only offers that); then purged.",
    "Three kinds of line go to stdout and nothing else does; what a human reads goes to stderr. The steps come in this order: skewed (optional), baseline, uploaded, trashed, purged.",
    "  MEASURE <step> bridge=<bytes> drive=<bytes> files=<count> migrated=<0 or 1>",
    "  UPLOAD <name> status=<http status> bytes=<size>",
    "bridge is totalUsedSpaceBytes of the throwaway account's document in the bridge's database. drive is the used space of GET /api/users/usage in bytes (read the controller for which field that is). files is the number of the account's file rows that are not deleted. The script exits 0 when it ran to the end, and non-zero with the reason on stderr otherwise.",
    "With a second flag, --probe-big, it uploads one file of 16 MiB after the purge and prints: PROBE big status=<http status> bytes=<size>. A refusal there is the result, not a failure.",
    "Then: make the script executable, run it once (DOCKER_CONTEXT=rootless bash scripts/repro-space-counter.sh --reset-counter, from the repository), keep the output under state/logs/, and commit the script on main when it ran to the end: wip(scripts): ... .",
    stackRules(),
    "- You change nothing on the stack but the throwaway account's own files, its trash and, with --reset-counter, its counter. No image is built; no container is removed, stopped or recreated.",
    "- The session token in state/spike-token.txt may have expired. When a call answers 401, sign in again through the API and store the new token there, without printing it.",
    "Answer: written is true only when the script exists, ran to the end, and printed the MEASURE and UPLOAD lines in the shape above. seen says in two or three sentences what the run showed, with the numbers.",
  ].join("\n\n");
}

function reproAgainAsk(evalDir: string, seen: string, output: string): string {
  return [
    `The script ${REPRO_SCRIPT} did not run to the end when the script of this run executed it: bash ${evalDir}/${REPRO_SCRIPT} --reset-counter. This is the end of what it printed:`,
    output,
    `Your last answer was: ${seen}`,
    "Find the cause and fix the script or its premise, under the same rules as before. Run it yourself until it runs to the end, keep its output under state/logs/, and commit it on main. Answer as before.",
  ].join("\n\n");
}

function recordAsk(evalDir: string, trace: Trace | null, check: TraceCheck | null, asFound: string, numbers: Numbers, patched: PatchOutcome): string {
  return [
    `Write the record of this lane in the evaluation repository ${evalDir}, on its branch main, and commit it.`,
    '1. docs/spike-plan.md: one entry at the end of "Results log", dated 2026-12-09; and one new row after W14 in the findings table, W15, that replaces the open questions of W14 by what this lane found: which paths subtract from the counter and which do not, the account\'s migrated flag, the fix, and whether it was proved on the stack.',
    "2. The proposed text for the maintainers of the two Internxt repositories, under docs/upstream/ (the folder may still be new): Markdown, English, for people who have never seen this machine. What is wrong, with the code path (file and line at the pinned commits); how to reproduce it; the numbers; the proposed fix with its unit tests; what the fix does not cover. It is a proposal and is posted nowhere.",
    "3. When a patch exists, its file is under patches/ and stays there; the text names it.",
    "What the run found:",
    `- The trace: ${JSON.stringify(trace === null ? "the tracer did not answer" : trace.rows)}`,
    `- The checker: missing rows ${JSON.stringify(check === null ? "the checker did not answer" : check.missing)}; disputed fix sites ${JSON.stringify(check === null ? "" : check.disputed)}`,
    `- The numbers on the stack before any change: ${asFound} ${numbers.line}`,
    `- The patch: ${JSON.stringify(patched)}`,
    `The numbers script, for reading: ${evalDir}/${REPRO_SCRIPT}. Do not run it: it uploads, trashes and purges in the throwaway account, and the numbers above are taken.`,
    stackRules(),
    "Nothing local or personal goes into anything under docs/upstream/ or patches/: no home path, no host name, no person's name or e-mail address, no internal host name, no path of this machine, and no word on where the runs were made.",
    "Commit on main as wip(docs): ... . Answer: committed is true when your commits are on main; upstreamTexts lists the files under docs/upstream/ as paths from the repository root; note says in one or two sentences what you recorded and what you declined.",
  ].join("\n\n");
}

function detailsAsk(evalDir: string, texts: string[], lines: string[]): string {
  return [
    `A fixed search found a local or personal detail in what is meant for upstream, in these files: ${texts.map((text) => `${evalDir}/${text}`).join(", ")} and under patches/.`,
    lines.join("\n"),
    "Remove each one: say the same thing without the home path, the host name, the person, the e-mail address or the local path. When a line is a false match (a word of the upstream code that only contains the name), say so. Commit on main. Answer as before, with the files as they stand now.",
  ].join("\n\n");
}

function readAsk(evalDir: string, texts: string[]): string {
  return [
    `Read these files as a maintainer of the Internxt bridge and the drive server who has never seen this machine: ${texts.map((text) => `${evalDir}/${text}`).join(", ")}. Read as well the entry of 2026-12-09 at the end of "Results log" in ${evalDir}/docs/spike-plan.md.`,
    "From the text alone, say: what is unclear; what the text states without supporting it; what you would ask the author next (the versions, the reproduction, the risk of the fix, its tests); and whether the text names a person, a machine, an e-mail address or a local path, or says where the runs were made.",
    "Do not check the claims against the code: that is not your task. Edit no file and do not run docker. points is empty only when you, as that maintainer, could act on the text as it stands.",
  ].join("\n\n");
}

function reviseAsk(evalDir: string, texts: string[], points: ReadPoint[], localDetail: string): string {
  return [
    `A reader who has not seen the work read the text for upstream as a maintainer of Internxt would: ${texts.map((text) => `${evalDir}/${text}`).join(", ")}. These are the reader's points:`,
    JSON.stringify(points),
    localDetail.length > 0 ? `The reader also names a local or personal detail: ${localDetail}` : "",
    "For each point: fix it in the text when it is right, or decline it with the reason. Read the code, the patch and the numbers again for what you add. Keep nothing local or personal in the text. Commit on main. Answer as before, with the files as they stand now; note also says which points you declined and why.",
  ]
    .filter((line) => line.length > 0)
    .join("\n\n");
}

function rereadAsk(evalDir: string, texts: string[], points: ReadPoint[]): string {
  return [
    `The text was revised after your reading. Read it again where it stands: ${texts.map((text) => `${evalDir}/${text}`).join(", ")}.`,
    `These were your points: ${JSON.stringify(points)}`,
    "Say which of them stand on this text, and whether the revision added a problem or a local or personal detail. Edit no file and do not run docker.",
  ].join("\n\n");
}

/** The deliverable. A text the run composes itself has nothing to repair, so a refusal is logged. */
async function finish(result: WorkflowReport, lines: string[]): Promise<WorkflowReport> {
  try {
    await artifact.markdown("report", lines.join("\n"), {
      title: "#1375, upstream: the bridge's space counter",
      description: "What the lane found on the local stack, what proves it, and what is left.",
      primary: true,
    });
  } catch (error) {
    log(`the report could not be published: ${String(error).slice(0, 300)}`);
  }
  return result;
}

phase("Check that the stack is this machine's and its sources are untouched");
const home = (await world.run("printenv", ["HOME"], { output: "full" })).stdout.trim();
const evalDir = `${home}/dev/git/unidrive-internxt-eval`;
const host = (await world.run("hostname", [], { output: "full" })).stdout.trim();
const login = (await world.run("id", ["-un"], { output: "full" })).stdout.trim();
const daemon = await world.run("docker", ["--context", "rootless", "info", "--format", "{{.Name}}"], { output: "full" });

// Nothing else that mentions docker runs before this holds: with another context the same command acts on another machine.
if (daemon.exitCode !== 0 || host.length === 0 || daemon.stdout.trim() !== host) {
  log("docker did not answer from this machine: the lane does not start");
  note({
    where: "docker",
    what: "docker did not answer from this machine with the context rootless, so no subagent was started",
    evidence: `docker --context rootless info named the daemon "${daemon.stdout.trim()}" and exited ${daemon.exitCode}; this machine is "${host}"`,
    status: "verified",
    severity: "high",
  });
  return await finish(
    {
      conclusion: "The lane did not start: docker with the context rootless did not answer from this machine.",
      findings,
      verified: ["docker --context rootless info --format '{{.Name}}' against hostname"],
      notCovered: ["everything else: no subagent ran"],
    },
    ["# #1375, upstream: the bridge's space counter", "", "The lane did not start.", "", findings[0].evidence, "", `Run ${run.id}`],
  );
}

const before = await stackState();
const envelopeBefore = await envelope(evalDir);
const treesBefore = await pinnedTrees(evalDir);
const branch = await world.run("git", ["-C", evalDir, "rev-parse", "--abbrev-ref", "HEAD"], { output: "full" });
const state = await world.run("git", ["-C", evalDir, "status", "--porcelain"], { output: "full" });
const onMain = branch.exitCode === 0 && branch.stdout.trim() === "main" && state.exitCode === 0 && state.stdout.trim().length === 0;
if (!onMain) {
  note({
    where: "the evaluation repository",
    what: "it is not clean on its branch main, so another hand may be in it",
    evidence: `branch "${branch.stdout.trim()}", exit ${branch.exitCode}; changes: ${tailOf(state.stdout, 300) || "none"}`,
    status: "verified",
    severity: "high",
  });
}
if (!treesBefore.pinned) {
  note({ where: "the trees under upstream/", what: "a pinned tree moved or has a change", evidence: treesBefore.problem, status: "verified", severity: "high" });
}
if (envelopeBefore.exitCode !== 0 || before.healthy === 0) {
  note({
    where: "the stack",
    what: "it is not up and within its safety rules, so nothing can be measured on it",
    evidence: `${before.healthy} of ${before.containers} running containers healthy; the envelope verifier exited ${envelopeBefore.exitCode}:\n${tailOf(`${envelopeBefore.stdout}\n${envelopeBefore.stderr}`, 1_200)}`,
    status: "verified",
    severity: "high",
  });
}
if (findings.length > 0) {
  log("the stack or the repository is not as the lane needs it: nothing is started");
  return await finish(
    {
      conclusion: "The lane did not start: the evaluation repository or the stack is not in the state the lane needs.",
      findings,
      verified: [
        "git status of the evaluation repository",
        "git rev-parse HEAD and git status --porcelain of every tree under upstream/",
        "docker --context rootless ps",
        "scripts/verify-envelope.sh",
      ],
      notCovered: ["everything else: no subagent ran"],
    },
    [
      "# #1375, upstream: the bridge's space counter",
      "",
      "The lane did not start.",
      "",
      ...findings.map((finding) => `- **${finding.where}**: ${finding.what}. ${finding.evidence}`),
      "",
      `Run ${run.id}`,
    ],
  );
}
log(`the stack is up: ${before.healthy} of ${before.containers} running containers healthy, the bridge on ${before.bridgeImage}`);

// Two stages run at once and know nothing of each other: the trace reads code, the numbers read the stack as it is.
const traceStage = future(async () => {
  let trace: Trace | null = null;
  let check: TraceCheck | null = null;
  let error = "";
  phase("Trace where the bridge's space counter moves");
  try {
    trace = await agent("Tracer of the space counter", TRACER).ask<Trace>(traceAsk(evalDir));
  } catch (caught) {
    error = `the tracer stopped on an error: ${String(caught).slice(0, 600)}`;
  }
  if (trace !== null && error.length === 0) {
    phase("Have the trace checked by someone who did not make it");
    try {
      check = await agent("Independent checker of the trace", CHECKER).ask<TraceCheck>(checkAsk(evalDir, trace));
    } catch (caught) {
      error = `the checker stopped on an error: ${String(caught).slice(0, 600)}`;
    }
    // Each row is reported the moment its check lands, with what the checker made of it.
    for (const row of trace.rows) {
      const verdict = check === null ? undefined : check.rows.find((item) => item.operation === row.operation);
      note({
        where: row.entry,
        what: `${row.operation}: the counter moves ${row.counter}, the Drive's figure ${row.driveUsage}`,
        evidence: `${row.bridgeCall}. ${row.evidence}${
          verdict === undefined ? " The checker did not rule on this row." : verdict.holds ? ` The checker read the chain and agrees: ${verdict.evidence}` : ` The checker disagrees: ${verdict.evidence}`
        }`,
        status: verdict !== undefined && verdict.holds ? "verified" : "unconfirmed",
        severity: "medium",
      });
    }
    if (check !== null && check.missing.length > 0) {
      note({ where: "the trace", what: `${check.missing.length} operation(s) that remove bytes have no row`, evidence: check.missing.join("; "), status: "unconfirmed", severity: "medium" });
    }
    if (trace.open.length > 0) {
      note({ where: "the trace", what: "not determinable from the code", evidence: trace.open.join("; "), status: "unconfirmed", severity: "low" });
    }
  }
  return { trace, check, error };
});

const reproStage = future(async () => {
  let script: Repro | null = null;
  let error = "";
  let done = false;
  let run: WorldRunResult = { exitCode: 1, stdout: "", stderr: "" };
  phase("Reproduce the stuck counter with numbers");
  const reproducer = agent("Reproducer of the stuck counter", REPRODUCER);
  for (let attempt = 1; attempt <= 2 && !done && error.length === 0; attempt++) {
    try {
      script = await reproducer.ask<Repro>(attempt === 1 ? reproAsk(evalDir) : reproAgainAsk(evalDir, script === null ? "" : script.seen, tailOf(`${run.stdout}\n${run.stderr}`, 3_000)));
      if (!script.written) {
        error = `the numbers script could not be written and run: ${script.seen}`;
      } else {
        // The script runs the numbers itself: the verdict is what this printed, not what the reproducer said.
        run = await world.run("bash", [`${evalDir}/${REPRO_SCRIPT}`, "--reset-counter"], { timeoutMs: REPRO_TIMEOUT_MS, output: { tail: 65_536 } });
        done = run.exitCode === 0;
        if (!done && attempt === 2) error = `the numbers script exited ${run.exitCode} on both attempts:\n${tailOf(`${run.stdout}\n${run.stderr}`, 1_500)}`;
      }
    } catch (caught) {
      error = `the reproducer stopped on an error: ${String(caught).slice(0, 600)}`;
    }
  }
  const measures = parseMeasures(run.stdout);
  const numbers = numbersOf(measures);
  const uploads = parseUploads(run.stdout);
  const uploaded = uploads.filter((upload) => upload.status >= 200 && upload.status < 300).length;
  const reproduced = error.length === 0 && numbers.found && numbers.added >= MIN_ADDED_BYTES && numbers.givenBack < numbers.added / 2;
  note({
    where: `${REPRO_SCRIPT} on the stack before any change`,
    what:
      error.length > 0
        ? `the numbers could not be taken: ${error}`
        : reproduced
          ? "reproduced: the uploads raise the counter, and the trash and the purge do not give it back"
          : numbers.found && numbers.added < MIN_ADDED_BYTES
            ? "the uploads did not raise the counter by the two MiB the proof needs (refused, or too small), so nothing is shown"
            : "not reproduced by this round: the trash and the purge gave the counter back",
    evidence: `${numbers.line}; ${uploaded} of ${uploads.length} upload(s) answered 2xx`,
    status: error.length > 0 ? "unconfirmed" : "verified",
    severity: "medium",
  });
  return { script, measures, numbers, uploads, reproduced, error };
});

const [traced, repro] = await Promise.all([traceStage, reproStage]);

const skewed = measureAt(repro.measures, "skewed");
const gap = skewed === undefined ? 0 : skewed.bridge - skewed.drive;
const asFound = skewed === undefined ? "" : `as the run found the account, the counter stood at ${skewed.bridge} and the Drive's figure at ${skewed.drive} bytes (${Math.abs(gap)} bytes apart);`;

// Everything from here on is known. What is not: whether there is a patch to make, in which repository,
// and how it is proved on the stack. That is decided with the trace and the numbers in hand, and the
// body is written then.
let patched: PatchOutcome = {
  state: "not patched",
  summary: repro.error.length > 0 ? `the numbers were not taken (${repro.error}), so nothing was patched` : "not shown to be stuck on this stack, so nothing was patched",
  patches: [],
  tests: [],
  bridgeImage: before.bridgeImage,
  numbers: repro.numbers.line,
};
const decide = repro.error.length === 0 && (repro.reproduced || Math.abs(gap) >= NOTICEABLE_GAP_BYTES);
if (decide) {
  log(repro.reproduced ? "the stuck counter is reproduced with numbers: the patch stage is decided now" : "the round did not show a stuck counter, but the counter and the Drive's figure are far apart: what to do is decided now");
  patched = await hole<PatchOutcome>(
    "Decide how the patch is built and proved",
    [
      `The numbers of ${REPO}#${ISSUE} are taken on the unpatched stack and the trace is in; the stages that follow are not written yet. Decide whether there is a patch, where, how it is reviewed and how it is proved on the stack, and write those stages.`,
      `Reproduced by a round of uploads, trash and purge: ${repro.reproduced}.`,
      `Trace: ${JSON.stringify(traced.trace)}`,
      `The checker, who did not trace: ${JSON.stringify(traced.check)}`,
      `Errors: trace "${traced.error}"; numbers "${repro.error}".`,
      `${asFound} ${repro.numbers.line}. Uploads: ${JSON.stringify(repro.uploads)}. The reproducer read the run as: ${repro.script === null ? "" : repro.script.seen}`,
      `The numbers script: bash ${evalDir}/${REPRO_SCRIPT} --reset-counter, and with --probe-big for the 16 MiB upload. The stack before the run: ${before.healthy} of ${before.containers} running containers healthy, the bridge on ${before.bridgeImage}.`,
      "The plan's rules for this lane: only the bridge's image is rebuilt and no other container is removed or recreated (decision D4 covers the bridge's container and the throwaway account's counter); the trees under upstream/ stay as they are, the patch lives under patches/ and on a branch of a scratch clone; stop and report when the bridge image cannot be built from the pinned tree or the patch needs a schema change.",
    ].join("\n\n"), async () => {
    // What the trace and the numbers decided: the bridge moves its counter exactly when its own removal
    // routes are called, and the Drive's delete paths never call them. So the patch is a patch of the
    // drive server, and the bridge stays as it is. The rule of this lane lets only the bridge's image be
    // rebuilt, so the stack is not touched here: the proof is a unit gate that the script runs itself,
    // on the pinned tree and on the patched one.

    interface PatchTest {
      /** Repository-relative path of the spec file the test is in, as from the clone's root: src/modules/file/....spec.ts. */
      file: string;
      /** The exact title given to it(...): the script finds the test in jest's output by it. */
      title: string;
      /** The invariant the test pins, in one sentence. */
      pins: string;
      /** The method the test belongs to, e.g. FileUseCases.deleteByUser. Every method of fixedPaths needs at least one red test. */
      fixedPath: string;
      /** "red" when the test fails on the pinned tree and passes with the patch; "guard" when it holds on both trees and pins what the fix must never do. */
      kind: "red" | "guard";
    }

    interface PatchWork {
      /** What the patch changes, in two to four sentences. */
      summary: string;
      /** Every production method the patch changes, e.g. FileUseCases.deleteByUser. */
      fixedPaths: string[];
      /** Every test of the patch. */
      tests: PatchTest[];
      /** What was not patched, one line per place: the path and why it stays as it is. */
      left: string[];
      /** Review findings that were not acted on, each with the reason. Empty until a review was answered. */
      declined: string[];
    }

    interface ReviewFinding {
      /** path:line in the clone. */
      where: string;
      /** One sentence: what would break, or what is missing. */
      what: string;
      /** The lines read, or the command and its output. */
      evidence: string;
      /** "high" when the patch can release the network file of a row that is not deleted, or fails a request that succeeds today; "medium" when a test pins less than it says or a path is handled wrongly; "low" for the rest. */
      severity: "low" | "medium" | "high";
    }

    interface PatchReview {
      findings: ReviewFinding[];
      /** True only when no finding of severity high or medium stands. */
      sound: boolean;
      /** One or two sentences for the user. */
      note: string;
    }

    interface JestAssertion {
      title: string;
      status: string;
    }

    interface JestSuite {
      name: string;
      status: string;
      message: string;
      assertionResults: JestAssertion[];
    }

    interface JestJson {
      numPassedTests: number;
      numFailedTests: number;
      testResults: JestSuite[];
    }

    interface Gates {
      ok: boolean;
      feedback: string;
      newTests: number;
      changedTests: number;
      redTests: number;
      moduleTests: number;
    }

    const DRIVE_REPO = "drive-server-wip";
    const BRANCH_NAME = "fix/release-network-files-of-deleted-files";
    const MODULES = ["src/modules/file", "src/modules/thumbnail", "src/modules/trash"];
    const GATE_TIMEOUT_MS = 1_200_000;
    const scratch = `${evalDir}/state/l6`;
    const clones = `${scratch}/clones`;
    const clone = `${clones}/drive-server-wip`;
    const pinnedTree = `${clones}/pinned`;
    const verifyTree = `${clones}/verify`;
    const outDir = `${scratch}/out`;
    const patchDir = `${evalDir}/patches/${DRIVE_REPO}`;
    const upstreamTree = `${evalDir}/upstream/${DRIVE_REPO}`;

    const PATCHER =
      "You are a senior TypeScript engineer who knows NestJS and Jest. You change exactly what your task names, in the clone your task names, and nothing else: no edit under upstream/, no docker compose, no container of the stack started, stopped, removed or recreated. You report only what you ran: a test you did not run is not green. If a check cannot be passed honestly, or your instructions contradict each other, escalate and say so plainly rather than working around it.";
    const REVIEWER =
      "You review a patch against the code it changes. You have not written it. You look first for the way it can lose a user's file, break a request that works today, or claim a test that pins nothing; you read every changed line and the code around it, and you cite path:line. Approving takes evidence. You edit no file.";
    const LENSES = [
      "Say what would break. Read for:",
      "1. Data loss: is there a path on which a network file is released although the row that references it is not deleted by the same call: a file of another user, a row the statement skips, a call made before the statement has resolved? That is severity high.",
      "2. A request that succeeds today and fails with the patch: a rejection that escapes, a changed return value, the favorites cleanup, the order of the checks in deleteFilePermanently, what the loop does on a rejection.",
      "3. The tests: does each red test fail when the line it names is removed, or when the order of two calls is swapped? Does each test pin what its title says? Is an invariant missing that the change can break and no test would show?",
      "4. The diff: anything outside the two concerns; any change to an SQL statement, to a module's providers or to a signature another module calls; anything a public repository should not carry (a local path, a host name, a person, an e-mail address).",
      "5. The code: does it read like the code around it: naming, the Logger, the way errors are handled elsewhere in the class?",
    ].join("\n");

    function notPatched(summary: string): PatchOutcome {
      return { state: "not patched", summary, patches: [], tests: [], bridgeImage: before.bridgeImage, numbers: repro.numbers.line };
    }

    /** The arguments of one throwaway container of the drive server's builder image, with a tree's sources mounted over the image's own. */
    function dockerArgs(tree: string, command: string[]): string[] {
      return [
        "--context",
        "rootless",
        "run",
        "--rm",
        "--network",
        "none",
        "-e",
        "CRYPTO_SECRET=unit-test-dummy-crypto-secret",
        "-e",
        "CRYPTO_SECRET2=unit-test-dummy-crypto-secret",
        "-v",
        `${tree}/src:/usr/app/src:ro`,
        "-v",
        `${tree}/test:/usr/app/test:ro`,
        "-v",
        `${tree}/jest.setup.js:/usr/app/jest.setup.js:ro`,
        "-v",
        `${tree}/.prettierrc:/usr/app/.prettierrc:ro`,
        "-v",
        `${tree}/eslint.config.mjs:/usr/app/eslint.config.mjs:ro`,
        "-v",
        `${tree}/package.json:/usr/app/package.json:ro`,
        "-v",
        `${outDir}:/out`,
        "-w",
        "/usr/app",
        `internxt-eval/${DRIVE_REPO}:builder-${pinned.slice(0, 12)}`,
        ...command,
      ];
    }

    function jestCommand(name: string, targets: string[]): string[] {
      return ["npm", "test", "--", "--silent", "--json", `--outputFile=/out/${name}.json`, ...targets];
    }

    async function jestJson(name: string): Promise<JestJson | null> {
      const file = await world.run("cat", [`${outDir}/${name}.json`], { output: "full" });
      if (file.exitCode !== 0) return null;
      try {
        return JSON.parse(file.stdout) as JestJson;
      } catch {
        return null;
      }
    }

    function statusOf(json: JestJson, file: string, title: string): string {
      for (const suite of json.testResults) {
        if (!suite.name.endsWith(`/${file}`)) continue;
        for (const assertion of suite.assertionResults) {
          if (assertion.title === title) return assertion.status;
        }
      }
      return "absent";
    }

    /** Every test of a run, as "<suite path>|<title>": what the patched tree is compared to the pinned tree by. */
    function titlesOf(json: JestJson): string[] {
      const names: string[] = [];
      for (const suite of json.testResults) {
        for (const assertion of suite.assertionResults) names.push(`${suite.name}|${assertion.title}`);
      }
      return names;
    }

    /** How many times each test of a run occurs: a title repeats under it.each. */
    function countsOf(titles: string[]): Map<string, number> {
      const counts = new Map<string, number>();
      for (const title of titles) counts.set(title, (counts.get(title) ?? 0) + 1);
      return counts;
    }

    function failedOf(json: JestJson): string[] {
      const names: string[] = [];
      for (const suite of json.testResults) {
        if (suite.status !== "passed" && suite.assertionResults.length === 0) names.push(`${suite.name.replace("/usr/app/", "")} did not run: ${tailOf(suite.message, 300)}`);
        for (const assertion of suite.assertionResults) {
          if (assertion.status === "failed") names.push(`${assertion.title} (${suite.name.replace("/usr/app/", "")})`);
        }
      }
      return names;
    }

    function errorLines(text: string): string[] {
      return text.split("\n").map((line) => line.trim()).filter((line) => line.includes("error TS"));
    }

    function slug(text: string): string {
      return text.toLowerCase().replace(/[^a-z0-9]+/g, "-").replace(/^-+|-+$/g, "").slice(0, 60);
    }

    /** The gates the script runs itself after each change of the branch. A non-zero exit is a value. */
    async function runGates(draft: PatchWork, baselineErrors: string[], baselineTitles: string[]): Promise<Gates> {
      const problems: string[] = [];
      const status = await world.run("git", ["-C", clone, "status", "--porcelain"], { output: "full" });
      if (status.exitCode !== 0 || status.stdout.trim().length > 0) problems.push(`the clone holds changes that are not committed: ${tailOf(status.stdout, 600)}`);

      const changed = await world.run("git", ["-C", clone, "diff", "--name-only", pinned, "HEAD"], { output: "full" });
      const files = changed.stdout.split("\n").map((line) => line.trim()).filter((line) => line.length > 0);
      const production = files.filter((file) => !file.endsWith(".spec.ts"));
      const specs = files.filter((file) => file.endsWith(".spec.ts"));
      if (files.length === 0) problems.push("the branch has no commit above the pinned commit");
      for (const file of files) {
        const allowed = file !== "package.json" && file !== "package-lock.json" && (file.startsWith("src/") || file.startsWith("test/"));
        if (!allowed) problems.push(`${file} is changed; the patch changes files under src/ and test/ only, never package.json or package-lock.json`);
      }
      const listed = specs.length === 0 ? ["no-spec-file-of-this-patch"] : specs;

      // The changed spec files are laid over the pinned tree, so the same tests run once without the fix.
      if (specs.length > 0) {
        const pack = await world.run("tar", ["-C", clone, "-cf", `${scratch}/spec-files.tar`, ...specs], { output: "full" });
        const unpack = await world.run("tar", ["-C", pinnedTree, "-xf", `${scratch}/spec-files.tar`], { output: "full" });
        if (pack.exitCode !== 0 || unpack.exitCode !== 0) problems.push(`the spec files could not be laid over the pinned tree: ${tailOf(`${pack.stderr}\n${unpack.stderr}`, 400)}`);
      }

      // A repair round needs every verdict at once, so the six runs are joined.
      const [types, lint, format, greenRun, redRun, modulesRun] = await Promise.all([
        world.run("docker", dockerArgs(clone, ["npx", "tsc", "--noEmit", "-p", "tsconfig.json"]), { timeoutMs: GATE_TIMEOUT_MS, output: { tail: 65_536 } }),
        world.run("docker", dockerArgs(clone, ["npx", "eslint", "--quiet", ...(production.length === 0 ? ["src/modules/file/file.usecase.ts"] : production)]), { timeoutMs: GATE_TIMEOUT_MS, output: { tail: 16_384 } }),
        world.run("docker", dockerArgs(clone, ["npx", "prettier", "--check", ...(files.length === 0 ? ["jest.setup.js"] : files)]), { timeoutMs: GATE_TIMEOUT_MS, output: { tail: 16_384 } }),
        world.run("docker", dockerArgs(clone, jestCommand("green", listed)), { timeoutMs: GATE_TIMEOUT_MS, output: { tail: 32_768 } }),
        world.run("docker", dockerArgs(pinnedTree, jestCommand("red", listed)), { timeoutMs: GATE_TIMEOUT_MS, output: { tail: 32_768 } }),
        world.run("docker", dockerArgs(clone, jestCommand("modules", MODULES)), { timeoutMs: GATE_TIMEOUT_MS, output: { tail: 32_768 } }),
      ]);

      const newErrors = errorLines(`${types.stdout}\n${types.stderr}`).filter((line) => !baselineErrors.includes(line));
      if (newErrors.length > 0) problems.push(`the type check has errors the pinned tree has not: ${newErrors.slice(0, 10).join(" | ")}`);
      if (lint.exitCode !== 0) problems.push(`eslint is not clean on the changed production files: ${tailOf(`${lint.stdout}\n${lint.stderr}`, 1_500)}`);
      if (format.exitCode !== 0) problems.push(`prettier is not clean on the changed files (npx prettier --write <files> formats them): ${tailOf(format.stdout, 800)}`);

      const green = await jestJson("green");
      const red = await jestJson("red");
      const modules = await jestJson("modules");
      if (green === null) problems.push(`the spec files did not run on the patched tree: exit ${greenRun.exitCode}; ${tailOf(`${greenRun.stdout}\n${greenRun.stderr}`, 1_500)}`);
      if (red === null) problems.push(`the spec files did not run on the pinned tree: exit ${redRun.exitCode}; ${tailOf(`${redRun.stdout}\n${redRun.stderr}`, 1_500)}`);
      if (modules === null) problems.push(`the existing suites did not run on the patched tree: exit ${modulesRun.exitCode}; ${tailOf(`${modulesRun.stdout}\n${modulesRun.stderr}`, 1_500)}`);

      let newTests = 0;
      let changedTests = 0;
      let redTests = 0;
      let moduleTests = 0;
      if (green !== null && green.numFailedTests > 0) {
        problems.push(`on the patched tree ${green.numFailedTests} test(s) of the changed spec files fail: ${failedOf(green).slice(0, 12).join("; ")}`);
      }
      if (green !== null && red !== null) {
        for (const test of draft.tests) {
          const patched = statusOf(green, test.file, test.title);
          const pinnedStatus = statusOf(red, test.file, test.title);
          if (patched !== "passed") problems.push(`"${test.title}" (${test.file}) is ${patched} on the patched tree`);
          if (test.kind === "red" && pinnedStatus === "failed") redTests += 1;
          if (test.kind === "red" && pinnedStatus !== "failed") problems.push(`"${test.title}" is called red but is ${pinnedStatus} on the pinned tree`);
          if (test.kind === "guard" && pinnedStatus !== "passed") problems.push(`"${test.title}" is called a guard but is ${pinnedStatus} on the pinned tree`);
          if (baselineTitles.includes(`/usr/app/${test.file}|${test.title}`)) changedTests += 1;
          else newTests += 1;
        }
        for (const path of draft.fixedPaths) {
          const hasRed = draft.tests.some((test) => test.fixedPath === path && test.kind === "red");
          if (!hasRed) problems.push(`no red test pins ${path}`);
        }
      }
      if (green !== null && red !== null && modules !== null) {
        moduleTests = modules.numPassedTests;
        if (modules.numFailedTests > 0) problems.push(`on the patched tree ${modules.numFailedTests} test(s) of the existing suites fail: ${failedOf(modules).slice(0, 12).join("; ")}`);
        const modulesCounts = countsOf(titlesOf(modules));
        const baselineCounts = countsOf(baselineTitles);
        const gone: string[] = [];
        let addedTests = 0;
        for (const [title, count] of baselineCounts) {
          const now = modulesCounts.get(title) ?? 0;
          if (now < count) gone.push(title);
        }
        for (const [title, count] of modulesCounts) addedTests += Math.max(0, count - (baselineCounts.get(title) ?? 0));
        if (gone.length > 0) problems.push(`existing test(s) are gone or renamed on the patched tree; an updated test keeps its title: ${gone.slice(0, 8).join("; ")}`);
        if (addedTests !== newTests) problems.push(`the three modules hold ${addedTests} test(s) the pinned tree has not, and the answer lists ${newTests} as new: list every new test with its exact title and file`);
      }
      return { ok: problems.length === 0, feedback: problems.join("\n"), newTests, changedTests, redTests, moduleTests };
    }

    function patchAsk(): string {
      return [
        `Write a patch for Internxt's drive server: the tree upstream/${DRIVE_REPO}, the subject of ${REPO}#${ISSUE}. Work in the scratch clone ${clone}, on its branch ${BRANCH_NAME}, cut from the pinned commit ${pinned}. The branch may already hold commits from an earlier attempt at this very task, whose agent was stopped: read git -C ${clone} log --oneline ${pinned}..HEAD and git -C ${clone} status --porcelain before you change anything, and keep what is right.`,
        "What the trace and the numbers showed (read, and not to be traced again): the bridge's space counter, totalUsedSpaceBytes on the user's document, moves only on the bridge's own removal routes. The Drive's trash and purge paths never call the bridge; they only set status DELETED on the file rows (src/modules/file/file.repository.ts:1473-1490, deleteFilesByUser, called from src/modules/file/file.usecase.ts:239 in deleteFilePermanently and :1102 in deleteByUser). So the counter keeps what a purge removed: three uploads of 4 MiB raised it by 12582912 bytes, and the purge gave back 0. The bridge needs no change: DELETE /buckets/:bucketId/files/:fileId removes the entry and subtracts its size (lib/core/bucketEntries/usecase.ts:59-100).",
        "The patch, and nothing more:",
        "1. FileUseCases, src/modules/file/file.usecase.ts: once the rows are marked deleted, the network files of exactly those rows are released through the bridge client the class already holds (this.network; BridgeService.deleteFile(user, bucket, fileId), src/externals/bridge/bridge.service.ts:161-190). Two methods: deleteByUser (:1100-1109) and deleteFilePermanently (:206-242). One private helper serves both.",
        "   - Order: the repository statement first, a bridge call only after it resolved. When the statement rejects, nothing is released and the rejection propagates as today.",
        "   - Which files: only those the statement can have marked deleted: file.userId === user.id, which is the statement's own predicate (file.repository.ts:1482-1487), and both file.bucket and file.fileId non-empty. DELETE /storage/trash/ hands over files of other users as well (they are loaded by uuid without an owner filter); the statement leaves them untouched, so nothing is released for them.",
        "   - Failure: BridgeService.deleteFile rejects on a 500 and, with err.response undefined, on a network error. A rejection is caught, logged at error level with the file's uuid, and the loop goes on: the request still resolves. The favorites cleanup of deleteByUser stays as it is.",
        "2. ThumbnailUseCases.deleteThumbnailByFileUuid, src/modules/thumbnail/thumbnail.usecase.ts:67-78: it passes thumbnail.bucket_id and thumbnail.bucket_file, but the repository's toDomain returns an object that holds bucketId and bucketFile (src/modules/thumbnail/thumbnail.repository.ts:70-82). Today the bridge is asked for /buckets/undefined/files/undefined and the thumbnail's entry is never released. Pass the two keys the object holds; when either is empty, skip the bridge call and still delete the row.",
        "Not in this patch, on purpose; their code stays as it is: SQL statements (the empty-trash batch deleteUserTrashedFilesBatch, file.repository.ts:1492, and the trash-cleanup job), file versions, folders (a database trigger marks their files deleted), the cleanup jobs, backups, and the bridge. When you find the fix cannot be made without one of them, or needs a schema change, escalate and say so instead of widening the patch.",
        "Unit tests, one named test per invariant, in new spec files under src/modules/file and src/modules/thumbnail, their names ending in .spec.ts. One existing spec file changes as well: two tests of src/modules/thumbnail/thumbnail.usecase.spec.ts, in its describe block deleteThumbnailByFileUuid (around lines 207 and 226), pin today's call on a fixture that has no bucket; the first asserts that the bridge is asked with undefined keys, the second expects the rejection of that call. Change exactly those two and no other existing test: give the fixture what it needs and make the first assert the call with the thumbnail's own bucket and file; keep both titles. List both among the tests, each with the kind you measured.",
        "- red tests fail on the pinned tree and pass with the patch: the network file of each deleted file is released after the rows are deleted (deleteByUser); the same for deleteFilePermanently; the bridge is called only after the repository call (assert the order); one rejection does not stop the rest and the method resolves; the thumbnail's own bucket and file are what goes to the bridge; a thumbnail without a bucket sends nothing to the bridge (the pinned tree always calls).",
        "- guard tests hold on both trees and pin what the fix must never do: nothing is released for a file of another user; nothing before the rows are deleted; nothing for a file without a network file (fileId null or empty); when the statement rejects there is no bridge call and the rejection propagates.",
        "Build FileUseCases the way src/modules/file/file.usecase.spec.ts does (Test.createTestingModule with CryptoModule, useMocker(createMock)) or by construction with mocks, whichever makes the order and the arguments readable. A test must run on the pinned tree as it is, so it imports nothing the patch adds.",
        "Rules:",
        `- You edit only inside ${clone}. Never a file under ${evalDir}/upstream/. You change no existing spec file but the two tests named above (other spec files have type errors on the pinned tree; they are not yours), nor package.json or package-lock.json, and you install no package.`,
        `- You run what you need only in throwaway containers, in this form: docker --context rootless run --rm --network none -e CRYPTO_SECRET=unit-test-dummy-crypto-secret -e CRYPTO_SECRET2=unit-test-dummy-crypto-secret -v ${clone}/src:/usr/app/src:ro -v ${clone}/test:/usr/app/test:ro -v ${clone}/jest.setup.js:/usr/app/jest.setup.js:ro -v ${clone}/.prettierrc:/usr/app/.prettierrc:ro -v ${clone}/eslint.config.mjs:/usr/app/eslint.config.mjs:ro -w /usr/app internxt-eval/${DRIVE_REPO}:builder-${pinned.slice(0, 12)} npm test -- <spec file>. The last words are the command: npx prettier --write <files> formats, npx eslint --quiet <files> lints. Without the two variables 227 tests of these modules fail for a missing crypto key. No docker compose, and no container of the stack is started, stopped, removed or recreated.`,
        `- After you the script runs: your spec files on the patched tree and laid over the pinned tree; the existing suites of src/modules/file, src/modules/thumbnail and src/modules/trash on the patched tree (552 tests pass there on the pinned tree; all must still pass, and every test keeps its title: an updated test counts as the old one); npx tsc --noEmit -p tsconfig.json (the pinned tree has 7 errors in two spec files, and you add none); npx eslint --quiet and npx prettier --check on the files you changed. Run them yourself before you commit.`,
        `- Commit on ${BRANCH_NAME}, one commit per concern (the file deletion funnel; the thumbnail keys with its two existing tests), messages in English that start with fix(file): or fix(thumbnail):. At the end git status --porcelain prints nothing. The branch is pushed nowhere.`,
        "- Nothing local or personal in code, comments, tests or commit messages: no home path, host name, login, person's name or e-mail address. Where a test needs an address, one at example.com.",
        stackRules(),
        "Answer with the patch's summary, its fixed paths, every test (file, exact title, the invariant it pins, its method, and whether it is red or guard), and what you left as it is. Say plainly what you could not do.",
      ].join("\n\n");
    }

    function repairAsk(feedback: string): string {
      return [
        `The script ran its gates on ${BRANCH_NAME} and not all of them held. This is what did not:`,
        feedback,
        `Fix it on the branch in ${clone}, by new commits or by rewriting yours, as the case needs. Same rules as before; at the end everything is committed. Answer as before, with the patch as it stands now.`,
      ].join("\n\n");
    }

    function reviewBrief(draft: PatchWork): string {
      return [
        "What the patch is for: Internxt's bridge counts a user's space on a counter of its own, and its route DELETE /buckets/:bucketId/files/:fileId removes an entry and subtracts its size (lib/server/routes/buckets.js:1040, lib/core/bucketEntries/usecase.ts:59-100). The drive server never calls that route when it purges files; it only sets status DELETED (src/modules/file/file.repository.ts:1473-1490), so the counter keeps what a purge removed. The patch makes two methods of FileUseCases release the network files through BridgeService.deleteFile once the rows are marked deleted (src/modules/file/file.usecase.ts: deleteByUser, deleteFilePermanently), and makes ThumbnailUseCases.deleteThumbnailByFileUuid pass the thumbnail's real bucket and file (src/modules/thumbnail/thumbnail.usecase.ts). Two existing tests of src/modules/thumbnail/thumbnail.usecase.spec.ts pinned the old call on a thumbnail that has no bucket; the patch updates those two and no other existing test. Nothing else is meant to change. The bridge is not patched.",
        `The author's account: ${JSON.stringify({ summary: draft.summary, fixedPaths: draft.fixedPaths, tests: draft.tests, left: draft.left, declined: draft.declined })}`,
        "The script already ran, by itself: on the patched tree and on the pinned tree every test the author lists (a red one fails on the pinned tree, a guard passes on both), the existing 552 tests of src/modules/file, src/modules/thumbnail and src/modules/trash, the type check, eslint and prettier. Do not repeat that for its own sake.",
      ].join("\n\n");
    }

    function reviewAsk(draft: PatchWork): string {
      return [
        `Review a patch you have not written. It is the branch ${BRANCH_NAME} in ${clone}, against the pinned commit ${pinned}: read it with git -C ${clone} log -p ${pinned}..HEAD, and read the code around each change in that clone. ${pinnedTree} is the pinned tree for comparison; spec files were laid over it for a test run, so trust no spec file there.`,
        reviewBrief(draft),
        LENSES,
        `You edit no file. You may run the unit tests in a throwaway container, in this form and in no other way that touches docker: docker --context rootless run --rm --network none -e CRYPTO_SECRET=unit-test-dummy-crypto-secret -e CRYPTO_SECRET2=unit-test-dummy-crypto-secret -v ${clone}/src:/usr/app/src:ro -v ${clone}/test:/usr/app/test:ro -v ${clone}/jest.setup.js:/usr/app/jest.setup.js:ro -w /usr/app internxt-eval/${DRIVE_REPO}:builder-${pinned.slice(0, 12)} npm test -- <spec file>. No docker compose, and no container of the stack is started, stopped, removed or recreated.`,
        "Cite path:line for every finding. sound is true only when no finding of severity high or medium stands; approving takes evidence.",
      ].join("\n\n");
    }

    function answerAsk(openText: string): string {
      return [
        "A reviewer who did not write the patch found this:",
        openText,
        `For each finding: fix it on the branch when it is right (a new commit on ${BRANCH_NAME} in ${clone}), or decline it with the reason. Same rules as before: only that clone, no edit under upstream/, tests only in throwaway containers, everything committed at the end, nothing pushed. Answer as before; declined lists the findings you did not act on, each with its reason.`,
      ].join("\n\n");
    }

    function finalAsk(openText: string, draft: PatchWork): string {
      return [
        `This patch was reviewed and changed since. Read the whole of it again as someone who has seen none of it: the branch ${BRANCH_NAME} in ${clone}, against the pinned commit ${pinned} (git -C ${clone} log -p ${pinned}..HEAD, and the code around each change in that clone).`,
        reviewBrief(draft),
        `The findings of the first review: ${openText}`,
        "Is each finding answered: fixed, or declined for a reason that holds? Did the change add a problem?",
        LENSES,
        `You edit no file. You may run the unit tests in a throwaway container, in this form and in no other way that touches docker: docker --context rootless run --rm --network none -e CRYPTO_SECRET=unit-test-dummy-crypto-secret -e CRYPTO_SECRET2=unit-test-dummy-crypto-secret -v ${clone}/src:/usr/app/src:ro -v ${clone}/test:/usr/app/test:ro -v ${clone}/jest.setup.js:/usr/app/jest.setup.js:ro -w /usr/app internxt-eval/${DRIVE_REPO}:builder-${pinned.slice(0, 12)} npm test -- <spec file>. No docker compose, and no container of the stack is started, stopped, removed or recreated.`,
        "Cite path:line for every finding. sound is true only when no finding of severity high or medium stands; approving takes evidence.",
      ].join("\n\n");
    }

    phase("Make the scratch clones the patch is written in");
    log("the patch goes into the drive server: the bridge keeps its image, and the stack is not touched");
    const lock = await world.run("git", ["-C", evalDir, "show", "HEAD:upstream.lock"], { output: "full" });
    let pinned = "";
    if (lock.exitCode === 0) {
      for (const line of lock.stdout.split("\n")) {
        const fields = line.trim().split(/\s+/);
        if (fields[0] === DRIVE_REPO) pinned = fields[1] === undefined ? "" : fields[1];
      }
    }
    if (pinned.length !== 40) {
      note({ where: "the pinned commit of the drive server", what: "upstream.lock does not name it, so no clone was made and nothing was patched", evidence: tailOf(lock.stderr, 300), status: "verified", severity: "high" });
      return notPatched("the pinned commit of the drive server could not be read from upstream.lock, so nothing was patched");
    }
    const hasImage = await world.run("docker", ["--context", "rootless", "image", "inspect", `internxt-eval/${DRIVE_REPO}:builder-${pinned.slice(0, 12)}`, "--format", "{{.Id}}"], { output: "discard" });
    const daemonHere = await world.run("docker", ["--context", "rootless", "info", "--format", "{{.Name}}"], { output: "full" });
    if (hasImage.exitCode !== 0 || daemonHere.exitCode !== 0 || daemonHere.stdout.trim() !== host) {
      note({ where: "the builder image of the drive server", what: "it is missing, or docker does not answer from this machine, so the patch has no gate to run", evidence: `image inspect exited ${hasImage.exitCode}; docker info printed "${daemonHere.stdout.trim()}", hostname ${host}`, status: "verified", severity: "high" });
      return notPatched("the builder image of the drive server is missing or docker is not this machine's, so nothing was patched");
    }
    // A revision of this run finds the clones of the run it replaces, with the patcher's work on the branch: they are checked, not made again.
    const free = await world.run("test", ["-e", clones], { output: "discard" });
    if (free.exitCode === 0) {
      const onBranch = await world.run("git", ["-C", clone, "rev-parse", "--abbrev-ref", "HEAD"], { output: "full" });
      const descends = await world.run("git", ["-C", clone, "merge-base", "--is-ancestor", pinned, "HEAD"], { output: "discard" });
      if (onBranch.stdout.trim() !== BRANCH_NAME || descends.exitCode !== 0) {
        return notPatched(`${clones} exists from an earlier run and is not what this stage works with (its branch or its base); it was not touched, so nothing was patched`);
      }
      // The pinned tree is a throwaway clone: a run that got further laid spec files over it, so it is put back before the baselines.
      await world.run("git", ["-C", pinnedTree, "reset", "--quiet", "--hard", pinned], { output: "discard" });
      await world.run("git", ["-C", pinnedTree, "clean", "-fdq"], { output: "discard" });
    } else {
      const made = await world.run("git", ["clone", "--quiet", "--no-hardlinks", upstreamTree, clone], { output: "full" });
      const branched = await world.run("git", ["-C", clone, "checkout", "--quiet", "-b", BRANCH_NAME, pinned], { output: "full" });
      const named = await world.run("git", ["-C", clone, "config", "user.name", "Gernot"], { output: "discard" });
      const mailed = await world.run("git", ["-C", clone, "config", "user.email", "685749+gkrost@users.noreply.github.com"], { output: "discard" });
      const madePinned = await world.run("git", ["clone", "--quiet", "--no-hardlinks", upstreamTree, pinnedTree], { output: "full" });
      const detached = await world.run("git", ["-C", pinnedTree, "checkout", "--quiet", "--detach", pinned], { output: "full" });
      if ([made, branched, named, mailed, madePinned, detached].some((run) => run.exitCode !== 0)) {
        return notPatched(`the scratch clones could not be made: ${tailOf(`${made.stderr}\n${branched.stderr}\n${madePinned.stderr}\n${detached.stderr}`, 600)}`);
      }
    }
    const room = await world.run("mkdir", ["-p", outDir], { output: "discard" });

    // The two baselines belong to the pristine pinned tree, so they are taken before any spec file is laid over it.
    const [tscPinned, modulesPinned] = await Promise.all([
      world.run("docker", dockerArgs(pinnedTree, ["npx", "tsc", "--noEmit", "-p", "tsconfig.json"]), { timeoutMs: GATE_TIMEOUT_MS, output: { tail: 65_536 } }),
      world.run("docker", dockerArgs(pinnedTree, jestCommand("baseline", MODULES)), { timeoutMs: GATE_TIMEOUT_MS, output: { tail: 16_384 } }),
    ]);
    const baseline = await jestJson("baseline");
    const baselineErrors = errorLines(`${tscPinned.stdout}\n${tscPinned.stderr}`);
    if (baseline === null || baseline.numFailedTests > 0) {
      note({ where: "the existing suites of the drive server", what: "they do not pass on the pinned tree in the builder image, so there is no baseline to hold the patch against", evidence: `exit ${modulesPinned.exitCode}; ${tailOf(`${modulesPinned.stdout}\n${modulesPinned.stderr}`, 800)}`, status: "verified", severity: "high" });
      return notPatched("the existing suites of the drive server do not pass on the pinned tree, so nothing was patched");
    }
    const baselineTitles = titlesOf(baseline);

    phase("Patch the Drive where it deletes without telling the bridge");
    const patcher = agent("Patcher of the Drive's delete paths", PATCHER);
    let draft = await patcher.ask<PatchWork>(patchAsk());

    phase("Prove the patch red on the pinned tree and green on the patched one");
    let gates = await runGates(draft, baselineErrors, baselineTitles);
    for (let round = 1; round <= 3 && !gates.ok; round++) {
      log(`the patch did not pass its gates; round ${round} goes back to the patcher`);
      phase("Patch the Drive where it deletes without telling the bridge");
      draft = await patcher.ask<PatchWork>(repairAsk(gates.feedback));
      phase("Prove the patch red on the pinned tree and green on the patched one");
      gates = await runGates(draft, baselineErrors, baselineTitles);
    }
    if (!gates.ok) {
      note({ where: "the patch of the drive server", what: "it is written on its branch but did not pass the unit gates in three rounds, so it is not exported", evidence: tailOf(gates.feedback, 2_000), status: "verified", severity: "medium" });
      return notPatched(`written on ${BRANCH_NAME} in ${clone} but not proved by its unit gates: ${tailOf(gates.feedback, 1_200)}`);
    }

    phase("Have the patch reviewed by someone who did not write it");
    let review = await agent("Independent reviewer of the patch", REVIEWER).ask<PatchReview>(reviewAsk(draft));
    let open = review.findings.filter((finding) => finding.severity !== "low");
    if (open.length > 0) {
      log(`${open.length} finding(s) of the review to answer; the patcher gets one round, then someone else reads the patch again`);
      phase("Patch the Drive where it deletes without telling the bridge");
      draft = await patcher.ask<PatchWork>(answerAsk(JSON.stringify(open)));
      phase("Prove the patch red on the pinned tree and green on the patched one");
      gates = await runGates(draft, baselineErrors, baselineTitles);
      phase("Have the patch reviewed by someone who did not write it");
      review = await agent("Final reviewer of the patch", REVIEWER).ask<PatchReview>(finalAsk(JSON.stringify(open), draft));
      open = review.findings.filter((finding) => finding.severity !== "low");
    }
    for (const finding of open) {
      note({ where: `the patch of the drive server: ${finding.where}`, what: `stands after review: ${finding.what}`, evidence: finding.evidence, status: "unconfirmed", severity: finding.severity });
    }
    if (open.length === 0 && review.findings.length > 0) {
      note({ where: "the patch of the drive server", what: `the review found ${review.findings.length} point(s) of severity low and none higher: notes, not changes`, evidence: review.findings.map((finding) => `${finding.where}: ${finding.what}`).join("; ").slice(0, 2_000), status: "unconfirmed", severity: "low" });
    }
    const fatal = open.some((finding) => finding.severity === "high");
    if (fatal || !gates.ok) {
      return notPatched(`written on ${BRANCH_NAME} in ${clone}, but ${fatal ? "the review stands on a finding of severity high" : "the unit gates did not pass after the last change"}, so it is not exported: ${review.note}`);
    }

    phase("Put the patch under patches/ as files");
    const roomForPatches = await world.run("mkdir", ["-p", patchDir], { output: "discard" });
    const commits = await world.run("git", ["-C", clone, "log", "--reverse", "--format=%H%x09%s", `${pinned}..HEAD`], { output: "full" });
    const patches: string[] = [];
    let written = 0;
    let index = 0;
    for (const line of commits.stdout.split("\n")) {
      const text = line.trim();
      if (text.length === 0) continue;
      const sha = text.split("\t")[0];
      const subject = text.split("\t")[1] === undefined ? "change" : text.split("\t")[1];
      index += 1;
      const name = `${String(index).padStart(4, "0")}-${slug(subject)}.patch`;
      const diff = await world.run("git", ["-C", clone, "diff", "--no-color", `--output=${patchDir}/${name}`, `${sha}^`, sha], { output: "full" });
      if (diff.exitCode === 0) written += 1;
      patches.push(`patches/${DRIVE_REPO}/${name}`);
    }

    // The files must reproduce the branch exactly when they are applied to a pristine clone of the pinned tree.
    const fresh = await world.run("git", ["clone", "--quiet", "--no-hardlinks", upstreamTree, verifyTree], { output: "full" });
    if (fresh.exitCode !== 0) {
      // A revision of this run finds the clone of the run it replaced: a throwaway clone, put back to the pinned commit.
      await world.run("git", ["-C", verifyTree, "reset", "--quiet", "--hard", pinned], { output: "discard" });
      await world.run("git", ["-C", verifyTree, "clean", "-fdq"], { output: "discard" });
    }
    const atPinned = await world.run("git", ["-C", verifyTree, "checkout", "--quiet", "--detach", pinned], { output: "full" });
    const applied = await world.run("git", ["-C", verifyTree, "apply", "--index", ...patches.map((patch) => `${evalDir}/${patch}`)], { output: "full" });
    const treeVerified = await world.run("git", ["-C", verifyTree, "write-tree"], { output: "full" });
    const treeBranch = await world.run("git", ["-C", clone, "rev-parse", "HEAD^{tree}"], { output: "full" });
    const sameTree = roomForPatches.exitCode === 0 && written === patches.length && atPinned.exitCode === 0 && applied.exitCode === 0 && treeVerified.exitCode === 0 && treeBranch.exitCode === 0 && treeVerified.stdout.trim().length === 40 && treeVerified.stdout.trim() === treeBranch.stdout.trim();
    if (!sameTree) {
      note({ where: "the patch files", what: "they do not reproduce the branch when applied to a pristine clone, so they are not committed", evidence: `git apply exited ${applied.exitCode}: ${tailOf(applied.stderr, 600)}`, status: "verified", severity: "high" });
      return notPatched(`the patch files under ${patchDir} do not reproduce the branch: ${tailOf(applied.stderr, 600)}`);
    }
    const added = await world.run("git", ["-C", evalDir, "add", `patches/${DRIVE_REPO}`], { output: "full" });
    const committed = await world.run("git", ["-C", evalDir, "commit", "--quiet", "-m", `wip(patches): ${DRIVE_REPO}: the network files of deleted files are released once the rows are deleted (a proposal for Internxt, not proved on the stack)`], { output: "full" });
    const tracked = await world.run("git", ["-C", evalDir, "status", "--porcelain", "--", `patches/${DRIVE_REPO}`], { output: "full" });
    const kept = added.exitCode === 0 && tracked.exitCode === 0 && tracked.stdout.trim().length === 0;
    if (!kept) {
      note({ where: "the patch files", what: `they lie under ${patchDir} but are not committed in the evaluation repository`, evidence: `git add exited ${added.exitCode}, git commit ${committed.exitCode}: ${tailOf(committed.stderr, 500)}`, status: "verified", severity: "medium" });
    }
    note({ where: "the patch files", what: kept ? `${patches.length} file(s) under patches/${DRIVE_REPO}, committed on main; applied to a pristine clone of the pinned tree they reproduce the branch's tree` : `${patches.length} file(s) under patches/${DRIVE_REPO}, on disk`, evidence: patches.join(", "), status: "verified", severity: kept ? "low" : "medium" });
    note({
      where: "the Drive's other delete paths",
      what: "not in this patch: emptying the trash in batches (its statement would have to return the rows it deletes), file versions, folders (a database trigger marks their files deleted), the cleanup jobs (that module holds no bridge client), backups; the bridge is not patched at all",
      evidence: `the trace lists ${traced.trace === null ? 0 : traced.trace.rows.length} operations; the checker added the folder trigger mark_deleted_files_on_delete_v3 and the retention policy of a versionable file as paths without a row; ${draft.left.join(" ")}`,
      status: "verified",
      severity: "medium",
    });
    note({
      where: "the patched drive server on the stack",
      what: "the numbers script was not run against a patched drive server: the fix is in the drive server, and the rule of this lane lets only the bridge's image be rebuilt",
      evidence: "one run needs the drive server's container replaced by an image built from the patched tree, scripts/repro-space-counter.sh --reset-counter, and the pinned image put back: the owner's word",
      status: "verified",
      severity: "medium",
    });
    const stackNow = await stackState();
    const tests = draft.tests.map((test) => `${test.file}: ${test.title} (${test.kind})`);
    const numbers = `No number was taken against the stack: the fix is in the drive server and the rule of this lane lets only the bridge's image be rebuilt. The unit gates, run by the script: ${gates.newTests} new test(s) and ${gates.changedTests} updated existing test(s) pass on the patched tree; ${gates.redTests} of the patch's tests fail on the pinned tree; the existing suites of src/modules/file, src/modules/thumbnail and src/modules/trash: ${gates.moduleTests} test(s) pass (the ${baseline.numPassedTests} of the pinned tree plus the new ones); the type check adds no error to the ${baselineErrors.length} of the pinned tree; eslint and prettier are clean on the changed files.`;
    const summary = `${draft.summary} Review: ${review.note}${open.length > 0 ? ` Open after review: ${open.map((finding) => finding.what).join(" ")}` : ""}${draft.left.length > 0 ? ` Left as it is: ${draft.left.join(" ")}` : ""}`.slice(0, 2_500);
    log(`the patch is proved by its unit gates and lies under patches/${DRIVE_REPO}; the stack keeps its pinned images`);
    return { state: "patched, not verified on the stack", summary, patches, tests, bridgeImage: stackNow.bridgeImage, numbers };
  },
  );
  note({
    where: `the patch for #${ISSUE}`,
    what: `${patched.state}: ${patched.summary}`,
    evidence: `patches: ${patched.patches.join(", ") || "none"}; tests: ${patched.tests.join(", ") || "none"}; ${patched.numbers}; the bridge of the stack runs ${patched.bridgeImage}`,
    status: patched.state === "patched and verified on the stack" ? "verified" : "unconfirmed",
    severity: "medium",
  });
}

phase("Record the result and draft the text for upstream");
const recorder = agent("Recorder of the result", RECORDER);
let record = await recorder.ask<RecordResult>(recordAsk(evalDir, traced.trace, traced.check, asFound, repro.numbers, patched));
note({
  where: "the record of the lane",
  what: `${record.committed ? "committed on main" : "not committed"}: ${record.note}`,
  evidence: `under docs/upstream/: ${record.upstreamTexts.join(", ") || "no file"}`,
  status: record.committed ? "verified" : "unconfirmed",
  severity: "low",
});

phase("Check the record for local and personal details");
let details = await localDetails(evalDir, home, host, login);
for (let round = 1; round <= 2 && !details.clean && record.upstreamTexts.length > 0; round++) {
  log(`a local or personal detail was found in the texts for upstream; round ${round} goes back to the recorder`);
  record = await recorder.ask<RecordResult>(detailsAsk(evalDir, record.upstreamTexts, details.lines));
  details = await localDetails(evalDir, home, host, login);
}
if (record.upstreamTexts.length === 0) {
  note({ where: "the text for upstream", what: "none was written", evidence: record.note, status: "verified", severity: "medium" });
}
if (!details.clean) {
  note({
    where: "the texts meant for upstream",
    what: "a home path, this machine's name, the login name or an e-mail address is still in them",
    evidence: details.lines.join("\n").slice(0, 2_000),
    status: "verified",
    severity: "high",
  });
}

phase("Have the upstream text read by someone who has not seen the work");
if (record.upstreamTexts.length > 0) {
  const reader = agent("Independent reader of the upstream text", READER);
  const read = await reader.ask<Read>(readAsk(evalDir, record.upstreamTexts));
  if (read.points.length > 0 || read.namesLocalDetails) {
    record = await recorder.ask<RecordResult>(reviseAsk(evalDir, record.upstreamTexts, read.points, read.localDetails));
    // The revision is new text: the fixed search runs again, and the reader says what still stands.
    details = await localDetails(evalDir, home, host, login);
    const again = await reader.ask<Read>(rereadAsk(evalDir, record.upstreamTexts, read.points));
    note({
      where: "the text for upstream",
      what:
        again.points.length === 0
          ? `read by a maintainer's proxy and revised: ${read.points.length} point(s) were raised, none stands`
          : `read by a maintainer's proxy and revised: ${again.points.length} point(s) stand on the revised text`,
      evidence: [...read.points.map((point) => `${point.where}: ${point.problem}`), ...again.points.map((point) => `still: ${point.where}: ${point.problem}`)].join("; ").slice(0, 3_000),
      status: again.points.length === 0 && details.clean ? "verified" : "unconfirmed",
      severity: "low",
    });
  } else {
    note({ where: "the text for upstream", what: "read by a maintainer's proxy: no point to fix", evidence: record.upstreamTexts.join(", "), status: "verified", severity: "low" });
  }
}

phase("Check that the stack is as the rules require");
const after = await stackState();
const envelopeAfter = await envelope(evalDir);
const treesAfter = await pinnedTrees(evalDir);
const stackIntact = envelopeAfter.exitCode === 0 && after.healthy >= before.healthy && treesAfter.pinned;
note({
  where: "the stack after the run",
  what: stackIntact ? `within its rules: ${after.healthy} of ${after.containers} running containers healthy, the pinned trees as they were` : "not as the run found it",
  evidence: `the envelope verifier exited ${envelopeAfter.exitCode}${treesAfter.pinned ? "" : `; ${treesAfter.problem}`}`,
  status: "verified",
  severity: stackIntact ? "low" : "high",
});
if (after.bridgeImage !== before.bridgeImage) {
  note({
    where: "the bridge of the stack",
    what: `it no longer runs the pinned image: ${after.bridgeImage} instead of ${before.bridgeImage}`,
    evidence: "docker --context rootless ps, the image of the bridge's container, before and after the run",
    status: "verified",
    severity: "medium",
  });
}

function verdictOf(trace: Trace | null, check: TraceCheck | null, operation: string): RowCheck | undefined {
  if (check === null) return undefined;
  for (const row of check.rows) {
    if (row.operation === operation) return row;
  }
  return undefined;
}

const rows = traced.trace === null ? [] : traced.trace.rows;
const checkedRows = rows.filter((row) => {
  const verdict = verdictOf(traced.trace, traced.check, row.operation);
  return verdict !== undefined && verdict.holds;
}).length;
const conclusion = repro.error.length > 0
  ? `The numbers could not be taken on the local stack, so nothing is patched. What the trace found is recorded in the evaluation repository.`
  : !decide
    ? `On the local stack the counter gave back what a round of uploads, trash and purge added, and stood within ${Math.abs(gap)} bytes of the Drive's figure: the defect was not shown, so nothing was patched. The trace and the record are in the evaluation repository.`
    : patched.state === "patched and verified on the stack"
      ? `The stuck counter is reproduced with numbers on the local stack, traced through ${checkedRows} of ${rows.length} checked operation(s), and patched: on the patched services the counter gives back what the uploads added. The patch, its tests, the record and the proposed text for Internxt are in the evaluation repository; nothing is posted.`
      : `The counter of the bridge is traced and its gap to the Drive's figure measured on the local stack, but no patch is proved there: ${patched.state}. What exists is in the evaluation repository; nothing is posted.`;
const result: WorkflowReport = {
  conclusion,
  findings,
  verified: [
    "docker --context rootless info against the hostname, before any subagent ran",
    "git rev-parse HEAD and git status --porcelain of every tree under upstream/, before and after",
    "scripts/verify-envelope.sh, the stack's own check of its safety rules, before and after",
    repro.error.length > 0 ? "" : `${REPRO_SCRIPT} --reset-counter, run by the script on the stack before any change`,
    `${checkedRows} of ${rows.length} traced operation(s) read again by an independent subagent, from the entry point to the counter`,
    record.upstreamTexts.length === 0 ? "" : `a fixed search of docs/upstream/ and patches/ for the home path, this machine's name, the login name and e-mail addresses: ${details.clean ? "nothing found" : "something found and reported"}`,
  ].filter((line) => line.length > 0),
  notCovered: [
    "Internxt was not told: the proposed text is left in the evaluation repository, on the plan's decision D4",
    "UniDrive's engine side of #1375 (lane L5 of the plan) and the plan's other five lanes: with another session",
    "the production installation and the real profiles were not touched",
  ],
};
return await finish(result, [
  "# #1375, upstream: the bridge's space counter",
  "",
  result.conclusion,
  "",
  "## The numbers, on the stack before any change",
  "",
  `${asFound} ${repro.numbers.line}.`,
  "",
  "## What removes bytes, and whether the counter moves",
  "",
  "| Operation | Reaches the bridge | Counter | Drive's figure | Checked |",
  "|---|---|---|---|---|",
  ...rows.map((row) => {
    const verdict = verdictOf(traced.trace, traced.check, row.operation);
    return `| ${row.operation} (${row.entry}) | ${row.bridgeCall} | ${row.counter} | ${row.driveUsage} | ${verdict === undefined ? "not ruled" : verdict.holds ? "agrees" : "disagrees"} |`;
  }),
  "",
  "## The patch",
  "",
  `${patched.state}: ${patched.summary}`,
  "",
  `Patches: ${patched.patches.join(", ") || "none"}. Tests: ${patched.tests.join(", ") || "none"}.`,
  "",
  patched.numbers,
  "",
  `The bridge of the stack runs ${after.bridgeImage} (before the run: ${before.bridgeImage}).`,
  "",
  "## The record",
  "",
  `${record.note} Files under docs/upstream/: ${record.upstreamTexts.join(", ") || "none"}.`,
  "",
  `Run ${run.id}`,
]);
