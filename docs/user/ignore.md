# Ignore rules: what the engine keeps local

This page documents the engine's ignore rules: the `.unidrive.ignore` files, the profile keys `honor_gitignore` and `ignore_rules`, what ignoring does and does not do, and how to see which rule decides for a path. It describes the code on the default branch; the root [`README.md`](../../README.md) is the command reference and [`config.example.toml`](../config-schema/config.example.toml) the annotated configuration file. The pattern rules are git's (`gitignore(5)`), checked against `git check-ignore` as an oracle; [DEVIATIONS.md](../../core/app/engine-core/src/main/kotlin/org/krost/unidrive/sync/ignore/DEVIATIONS.md) records the deliberate differences from git.

**Ignoring affects uploads only.** An ignored path gets no upload, and nothing is deleted in the cloud because a path became ignored: the cloud copy stays where it is and stays visible. Deleting an ignored local file never deletes the remote one. The profile kinds differ in the rest: in a mount, cloud items below an ignored folder stay listed and download as before; in a sync profile the ignored path takes no part in the run at all — no upload, no download, no delete on either side, so a cloud edit of it is not downloaded over the local copy. An ignored file inside a mount root stays in place across restarts and redeploys — it is a local-only item, not a leftover. Ignoring is not a backup guarantee either: a git working tree on a cloud drive is not a consistent snapshot, and a `git bundle` captures no uncommitted or untracked work.

## The `.unidrive.ignore` file

You write `.unidrive.ignore` files like `.gitignore` files, next to the code whose output they keep local. You can put one in **any directory** below the sync root; the engine reads each directory's file when it asks about paths in it. A file applies to the paths **below its own directory**, and a file in a deeper directory wins over any file above it. Within one file the **last** matching rule decides.

A rule line follows `gitignore(5)`:

- Lines are UTF-8; a byte-order mark at the very start is skipped, lines end at LF, and a CR before it is dropped.
- Blank lines and lines starting with `#` are skipped. `\#` and `\!` are the literal characters.
- Trailing spaces are removed unless escaped with a backslash. A tab is an ordinary character.
- A leading `!` negates: a match re-includes the path.
- A trailing `/` restricts the pattern to directories.
- A `/` at the start or in the middle anchors the pattern to the rule file's directory; without one, the pattern matches the last path component at any depth.
- `*`, `?` and `[...]` never match a `/`. `**` as a whole component spans directories: `**/foo` at any depth, `abc/**` everything below `abc`, `a/**/b` directories between `a` and `b`.
- A pattern git cannot use (an unterminated bracket, a trailing backslash) matches nothing — here as in git.
- Matching works on UTF-8 bytes, not characters: `caf??` matches `café`, `caf?` does not.

The rule sets a developer writes first:

```gitignore
node_modules/
dist/
.env.*
!.env.example

/target
**/*.rs.bk

.gradle/
build/
```

A path below an excluded directory is excluded, whatever a later `!` says about the path itself — git's re-include limit:

```gitignore
# the whole build/ directory is excluded, so nothing below it comes back
build/
!build/keep

# cache/ itself is not excluded, so this works
cache/*
!cache/.gitkeep
```

Two consequences to know: a rule file inside an excluded directory is **never read** (nothing it says could apply), and a rule file that a rule ignores is still read, as in git.

Case: on Windows and macOS, ASCII letters in rules and paths match case-insensitively (non-ASCII letters never fold); on Linux the comparison is case-sensitive. Names are NFC-canonical, and rule text is matched against NFC-normalised paths.

## What is ignored without any rule file

With no rule file at all, the built-in content defaults keep out what no one wants in a cloud drive, at any depth. They are rules in git syntax, the lowest layer, so any rule of yours re-includes a name they name:

```gitignore
# version-control metadata
.git
.svn
.hg
.bzr

# desktop, OS and editor junk
.directory.lock
.DS_Store
._*
Thumbs.db
ehthumbs.db
ehthumbs_vista.db
IconCache.db
Thumbs.db:encryptable
desktop.ini
~$*
.~lock.*#
$RECYCLE.BIN
System Volume Information
.Spotlight-V100
.Trashes
.fseventsd
.TemporaryItems
.AppleDouble

# transfer and backup debris
*.part
*.crdownload
*.swp
*.swx
*.tmp
*.unidrive-tmp
*.unidrive-download-*
*~
```

The defaults also name the macOS custom-icon folder, whose name is `Icon` followed by a carriage return. The engine's own folders at the sync root, `/.unidrive-trash` and `/.unidrive-versions`, sit above every rule, and no rule can re-include them.

The `.git` exclusion is a default, not a law. To sync repositories into the cloud:

| Rule | Where | Effect |
|---|---|---|
| (none) | | `.git` (the directory, or the `.git` file of a worktree or submodule) stays local at any depth |
| `!.git` | the root `.unidrive.ignore` | every repository below the root is synchronised |
| `!.git` | `work/proj/.unidrive.ignore` | repositories below `work/proj` only |
| `!.git/config` | anywhere | no effect: `.git` stays excluded, so nothing below it can come back |
| `!.unidrive-trash` | anywhere | no effect: operational |

`!.git` works where git's own `**/.git/**` default would not: the engine's default sits in a layer that any rule file overrides, unlike an excluded directory in git's model.

## `honor_gitignore` and `ignore_rules`

Two profile keys in `config.toml`, set with `unidrive profile set`:

- **`honor_gitignore`** — also read `.gitignore` files as ignore rules, beside `.unidrive.ignore`. Off by default; with it off, `.gitignore` files are not read at all. With it on they follow the same pattern rules as `.unidrive.ignore`, and the deeper file wins whatever its name: in one directory `.unidrive.ignore` beats `.gitignore`, a `.gitignore` in a subdirectory beats a `.unidrive.ignore` above it.
- **`ignore_rules`** — the account's own rules, one per line in git syntax, applied at the sync root: below every rule file, above the built-in defaults. `unidrive profile set <profile> ignore_rules` reads them from standard input; empty input clears them.

A running daemon applies both at its start: after a `profile set`, restart it. These keys are not `exclude_patterns` (a separate, older mechanism): those keep their glob syntax and are asked beside the ignore rules, and no rule file overrides them.

What `.gitignore` support does **not** add: there is no git index here, so every path is answered, tracked or not; and `.git/info/exclude` and the global excludes file are not read.

## Where the engine reads the files

A **sync** profile reads rule files from its sync root on disk. A **mount** profile reads them from its hydration-cache copies: reading a rule file never hydrates it. A `.unidrive.ignore` (or honoured `.gitignore`) the cloud holds but this computer has never opened is downloaded on purpose when its folder is first asked about — a normal transfer; one larger than 1 MiB is not downloaded, and a local-only rule file whose only cache copy was wiped is read from a kept copy outside the cache. Until one of those can be read, its folder's uploads are held back.

Rule files fail closed. A file that exists but cannot be read — permissions, an I/O error, over the 1 MiB cap — holds back everything below its directory: no upload from that folder until the file can be read again. Holding back only delays: an edit made while a path is ignored uploads once the path is no longer ignored. A symbolic link is never followed, and a rule file whose real path lies outside the root is not read; either counts as absent, as git treats a symlinked `.gitignore`.

When a change applies without a restart: a mount daemon probes the rule files again at most every five seconds, so an edited, added or removed file applies then, and one written or deleted through the mount applies at once; a sync pass probes at its start, so a change applies to the next pass.

## Seeing which rule decides

The daemon answers `ignore.explain`, a read verb, from the same rule files it reads at the same moment — what it says is what the upload path decides. A front-end asks it while the daemon runs:

```json
{"verb": "ignore.explain", "path": "/work/proj/build/out.obj", "is_dir": false}
```

The reply names the deciding rule: `excluded` (the upload path keeps the path local — an ignore rule or a matching `exclude_patterns` entry), `ignored`, `layer` (`operational`, `unreadable`, `unidrive_ignore`, `gitignore`, `account`, `default`), `file` (the rule file's path; null for the built-in and account layers), `line`, `pattern`, and `decided_at` — the path the rule matched, the queried path itself or an ignored folder above it. `reason` says why a held-back folder's rule file cannot be read; `exclude_pattern` names the first matching `exclude_patterns` entry. A matching `!` rule decides too, with `ignored` false. A whole folder at once: `{"verb": "ignore.explain", "paths": ["/a", {"path": "/b", "is_dir": true}]}`, at most 1,000 paths per request (`daemon.status` lists the `ignore.explain_batch` capability).

The same answer on the command line: `unidrive ignore check <path> [--json]`. The path is a path inside the profile's root — absolute, or relative to the working directory; a path outside the root is refused (`outside_profile`, exit 2), as is one the file system cannot parse (`invalid_path`, exit 2). With the daemon running the answer is its own (`ignore.explain`, a read verb); without one the rules are read where the profile keeps them — a mirror from its sync root and its state.db rows, a mount from its hydration-cache and kept copies — so a rule file only the cloud holds holds its folder back: the mount cannot download it without the daemon, and the mirror reads the row that says its bytes are not on this computer. `--json` prints the verdict as the reply's one JSON object; without it the verdict is one line, like `ignored by "*.log" (/proj/.gitignore:1)`.

A held-back folder is never silent: `daemon.status` reports it under `ignore.held_back` (each item with the folder, the rule file and the reason), and the log carries it as a WARN, at most once per rule file every 15 minutes. In a mount, the listing marks ignored rows `excluded`, a write to an ignored path is accepted and kept local but never uploaded (its completion event carries the `excluded` token), and renaming a synced file onto an ignored name is refused — the move would take the file out of every sync action for good.
