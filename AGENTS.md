# Agent instructions for unidrive-cli

## Comments

Code says what it does through its names, types and tests. A comment carries only what the code cannot:

- **An external fact:** how a server, an OS or a file system behaves (a quirk, a crash window, an undocumented answer).
- **A non-obvious invariant or a deliberate oddity:** the rule and its reason, in one or two lines. A high-stakes invariant names the test that enforces it.
- **The contract of a public API**, in a short KDoc, when the name and the types do not already say it.

Not in code comments:

- **Issue numbers, dates, owner decisions and history** ("was", "no longer", "since #123"). They belong in the commit message and the PR; `git blame` leads there. Name an issue only where it holds evidence the comment relies on (a probe, a measurement).
- **Restating the code** in words.
- **Specs, wire formats and design prose.** These go in `docs/dev/specs/`; the code gets a one-line pointer.
- **KDoc on private functions and properties.** detekt's `CommentOverPrivateFunction` and `CommentOverPrivateProperty` report new ones; the module baselines accept the old ones until they are cleaned up.

Cleaning up comments is a comment-only change: `scripts/dev/strip-kotlin-comments.py --ref <base> <file>` must pass for every touched file, and the size-ratchet baselines go down with it. Background and figures: `docs/dev/audits/comment-density-2026-12-05.md`.
