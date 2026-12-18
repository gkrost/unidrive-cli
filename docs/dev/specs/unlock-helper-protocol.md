# Unlock helper protocol

Issue: the platform-neutral seam between the engine and an OS-backed unlock factor
(Windows Hello keyring, macOS Keychain with presence, a Linux TPM-backed credential).
The engine never talks to a platform API: it starts a helper executable and speaks this
protocol over the helper's stdin/stdout. One JSON object each way, one request per
process run.

## Configuration

`[general] unlock_helper = "…"` in config.toml holds the helper's fixed absolute
install path. The engine never looks the helper up on PATH, and never runs it from a
relative path: a configured value that is not absolute is a configuration error, and a
configured path that is missing or not a regular file is an error that names the path
(the helper is not silently skipped — a configured unlock factor that cannot run must
not degrade to a weaker one without the operator knowing).

The helper path is trusted like the engine's own binary: whoever can replace the helper receives the
vault passphrase. On POSIX the engine therefore refuses, as the hard code `helper_untrusted` (the refusal
names the file or folder at fault), a helper whose file or containing folder is writable by group or others,
or is owned by neither the current user nor root. The check is on the resolved path (symlinks followed) and
on the configured path's folder; read and execute bits are not judged, so an installed `rwxr-xr-x` helper
passes. Limits: only the immediate containing folder is checked, not its ancestors (a writable
grandparent can still rename the folder), and POSIX ACLs are not read, only the mode bits. On Windows nothing is checked yet: the install folder's ACL, the Authenticode signer and a hash
recorded in the vault are deferred (gkrost/unidrive-cli#1044).

When no `unlock_helper` is configured, the step does not exist and the resolution chain
is env → systemd credential → console, as before.

## Request

The engine writes exactly one line to the helper's standard input and then closes it:

```json
{"op":"unlock","secret":"vault","keyring":"<path>"}
```

- `op` is `"unlock"` for every op the engine implements today. A second op, `sign`, is proposed below.
- `secret` is `"vault"` (the vault passphrase, `vault.enc`) or `"xtra"` (the X-tra
  passphrase, `xtra.key`). One run asks for one secret.
- `keyring` is the absolute path of the keyring file the helper manages (per install:
  `<config base dir>/keyring.hello`). The engine does not read that file; it only names
  it, so the helper can find its wrapped key material.

Two optional context members (gkrost/universal-drive-core#1544) tell the helper who is asking, so its platform
prompt can say so:

```json
{"op":"unlock","secret":"vault","keyring":"<path>","profile":"<name>","origin":"daemon_start"}
```

- `profile` is the profile that is asking. The engine sends it only when it has a profile in hand
  and the name is a valid profile name (a TOML bare key of letters, digits, hyphens and
  underscores, not a reserved Windows device name — the rule `isValidProfileName` enforces). A
  request from a command that has no profile in hand, and a name that does not validate, leave the
  member out.
- `origin` is a fixed token for why the engine asks: `daemon_start` when a daemon resolves the
  vault passphrase at its start (several daemons starting together each raise their own prompt;
  the token lets the helper tell that ask apart). No other value exists today. The engine sends an
  origin only from its fixed token set; a value it does not know is dropped, so no display text
  crosses the wire in this member either. Unlike `profile`, the origin does not depend on the
  profile name and is sent on its own when the name does not validate.

A helper ignores request members it does not know: the engine may add members, and a helper that
rejects unknown members would fail every unlock. The engine never sends display text — the helper
words the prompt from these members.

The line is UTF-8 and ends with `\n`. The engine strips both passphrase environment
variables from the helper's environment (`childProcessBuilder`).

## Reply

The helper writes exactly one JSON object to its standard output (one line, UTF-8) and
exits 0 after a handled request. Either:

```json
{"secret":"<base64>"}
```

`secret` is the base64 (standard alphabet, padded) of the UTF-8 bytes of the secret.
The engine decodes it to a `CharArray`, scrubs the decoded bytes and the array after
use, and treats the reply as the next step's answer: for `vault` it decrypts
`vault.enc`, for `xtra` it loads `xtra.key`.

Or:

```json
{"error":"<code>"}
```

The codes:

| Code | Meaning | Effect in the engine |
| --- | --- | --- |
| `declined` | The user refused the prompt. | Soft: fall through to the next step of the passphrase chain (the console, when one exists). |
| `unavailable` | The unlock factor cannot run now (no window station, RDP session, hardware missing). | Soft: fall through, like `declined`. |
| `locked_out` | The factor is temporarily locked (too many failed attempts, BitLocker-style cooldown). | Soft: fall through, like `declined`. |
| `witness_mismatch` | The keyring's key does not match the witness the helper holds (re-enrollment, restored machine). | Hard: the chain stops; the refusal names the code. A silent re-enrollment must never release a secret. |
| any other | Helper-specific failure (malformed keyring, internal error). | Hard: the chain stops; the refusal names the code. |

A code is `[a-z0-9_]{1,64}`. Any other text in `error` is reported as the hard code `invalid_error_code`, so a
helper cannot put free text into the log or a refusal. The engine reads the reply up to the first newline and
discards the helper's standard error. The reply is therefore the first line of the output: a reply that starts
with a blank line, or is pretty-printed over several lines, is `invalid_reply`.

A soft error (`declined` / `unavailable` / `locked_out`) falls through to the console
when one exists. Without a console, the run follows the refusal path it already has:
a CLI command exits with the reason in the message; `daemon run` starts locked (the
locked state reports the reason; `vault.unlock` is then the way in).

A hard error stops the chain even when a console exists: the refusal names the helper's
code, because a witness mismatch or a broken helper is not something a passphrase
prompt should paper over — the operator decides (re-enroll, reinstall, or use the
passphrase path by removing the helper from the config).

A reply that is not valid JSON, or that is neither shape above, is the hard error
`invalid_reply`. A helper that does not answer within 60 seconds is destroyed and the
run reports the hard error `timeout`.

## Proposed: the `sign` op

**Status (2026-12-11): the CLI side is implemented** (#1013, closed 2026-12-07) (`UnlockHelper.sign`, `CliPresence`); the helper's side of the wire is the
Windows client's, and no engine test runs a real helper. The Windows client proposal (the `unidrive-unlock` helper answering `sign`) defines this wire
from its side; this section is the engine's side of it, to be agreed before either relies on it.

**Purpose.** The CLI's guarded destructive commands run without a daemon, so they cannot ask a daemon
for a nonce the way a client of a running daemon does. The remaining scope of cli#798 is `profile remove`,
`trash purge --remote`, `relocate --delete-source`, `xtra export-key` and `vault change-passphrase`: each will
get a presence proof from the helper. `sign` is the helper's half of that: it signs a message with the key
the user's platform credential holds (the same keyring as `unlock`), after the platform's own presence prompt.

Request (one line, same framing as `unlock`):

```json
{"op":"sign","keyring":"<path>","message":"<base64>"}
```

- `op` is `"sign"`.
- `keyring` is the absolute path of the keyring file, as for `unlock`.
- `message` is the base64 (standard alphabet, padded) of the bytes to sign. These are the presence-proof
  message bytes; their format and the algorithm the signature uses are defined in
  `docs/dev/specs/ipc-authentication.md` section 4a (Signed message), not here. The helper signs them as given
  and does not interpret them.

Reply, on success:

```json
{"signature":"<base64>"}
```

`signature` is the base64 (standard alphabet, padded) of the raw signature bytes. A client that puts a
signature on the wire as base64url re-encodes it (section 4a).

Example exchange:

```
-> {"op":"sign","keyring":"/home/u/.config/unidrive/keyring.hello","message":"dW5pZHJpdmUtcHJlc2VuY2UtdjF8..."}
<- {"signature":"MEUCIQD..."}
```

Errors use the shape and the codes of the reply table above, with the same effect classes and nothing new:
`declined` (the user refused the presence prompt), `unavailable`, `locked_out` and `witness_mismatch` mean
what they mean for `unlock`; a malformed request or keyring, or an internal failure, is a helper-specific
code (the "any other" row). The existing set expresses every case, so no code is added.

The effect in the engine differs from `unlock` in one way, and that is a proposal too: there is no
passphrase chain to fall through to. A guarded command that cannot get a proof is refused, whatever the
class of the code, with the code named in the message. A guarded command never runs without its proof
because the helper was soft-unavailable. Under the policy `off` the CLI does not call `sign` at all.

The same engine-side rules as `unlock` apply: a reply that is not valid JSON or is neither shape is
`invalid_reply`, and no answer within 60 seconds is `timeout`.

## The X-tra passphrase in the vault

The X-tra passphrase is a vault secret (Windows Hello design, section 2). `unidrive vault xtra-set`
stores it in `vault.enc` as the reserved entry `.xtra` (field `passphrase`; `.` is not valid in a
profile name, so no profile collides with it) and `vault xtra-clear` drops it. The X-tra passphrase
chain is: environment variable `UNIDRIVE_XTRA_PASS`, systemd credential `unidrive-xtra-pass`, the
**vault's `.xtra` entry**, the unlock helper (`secret` = `xtra`), the console. The vault step reads the
in-memory vault data and never prompts: a daemon that was started locked and received `vault.unlock` needs
no second unlock for an `xtra_encryption` profile, and `vault.lock` takes the passphrase out of reach
again. A one-shot CLI process (including `xtra import-key` and `import-age`) follows the same chain: it
reads the vault first when the vault's passphrase is available without a prompt (environment, systemd
credential, unlock helper), and otherwise skips the vault step.

**`--json` (gkrost/unidrive-cli#973).** every `vault` subcommand takes `--json` (owner decision 2026-11-26: `--json` for all vault
subcommands): `init`, `encrypt`, `decrypt`, `change-passphrase`, `forget`, `xtra-set`, `xtra-clear`, `seal-credentials`
and `internxt-password-set|clear` (the last two are described above). `decrypt` takes `--passphrase-stdin` for this
(it only prompted before). These are CLI results only: no IPC verb, no daemon contract level and no verb corpus changes.
No answer ever carries a passphrase, a key or a credential. Each
prints exactly one JSON object on stdout, so a client matches a token instead of the English stderr. Under `--json`
nothing is ever prompted: the secrets come only from standard input, one line each, so the command needs its stdin
flags (below) and a missing flag or an empty line is `invalid_request` (nothing further is read or written).
Success is `{"ok":true,...}` with the extra members listed below; a refusal is
`{"ok":false,"error":"<token>","message":"<English text, not for matching>"}`. Exit code: 0 on success, 1 on any
refusal (the human mode's exit code for the same condition). Any other failure is `internal_error` (the exception
type only), as in the other `--json` lifecycle commands.

Checks run in the human mode's order, so a script sees the error a person would: the vault's existence first
(`vault_exists` for `init`, `vault_absent` for the others), then the stdin lines, then the command's own checks, and
the vault passphrase where the human mode first uses it (`xtra-set` proves the X-tra passphrase against the key files
before the vault passphrase is tried at the write, so `xtra_passphrase_mismatch` wins over `vault_bad_passphrase`;
`encrypt` reads the vault only when `config.toml` exists, so without one it succeeds whatever the passphrase).

| Command | stdin flags (lines, in order) | Success members | Tokens, in check order |
| --- | --- | --- | --- |
| `vault init` | `--passphrase-stdin` (new passphrase) | none | `vault_exists`, `invalid_request`, `passphrase_too_short` |
| `vault encrypt` | `--passphrase-stdin` (vault passphrase) | `profiles`: number of profiles whose secrets moved (0: none, or no `config.toml`) | `vault_absent`, `invalid_request`, `vault_bad_passphrase` |
| `vault change-passphrase` | `--passphrase-stdin` (current), `--new-passphrase-stdin` (new) | none | `vault_absent`, `invalid_request`, `vault_bad_passphrase`, `passphrase_too_short` |
| `vault decrypt` | `--passphrase-stdin` (vault passphrase) | `restored_profiles`; `orphans`: profile names left in the vault with no config section; `vault_deleted` | `vault_absent`, `invalid_request`, `vault_bad_passphrase`, `restore_failed` |
| `vault forget <profile>` | `--passphrase-stdin` (vault passphrase) | `profile`; `removed`: whether the vault held an entry | `vault_absent`, `reserved_entry`, `invalid_request`, `profile_configured`, `vault_bad_passphrase` |
| `vault seal-credentials on\|off` | `--passphrase-stdin` (vault passphrase) | `sealing`: `"on"` or `"off"`; `profiles`: array of `{"name","files","reason"?}`; `config_secrets` (see below) | `invalid_request` (exit 2: the state is neither; human mode's usage exit), `vault_absent`, `invalid_request`, `vault_bad_passphrase` |
| `vault xtra-set` | `--passphrase-stdin` (vault), `--xtra-passphrase-stdin` (X-tra) | `key_files_not_under_passphrase`: key file names the passphrase does not open | `vault_absent`, `invalid_request`, `xtra_passphrase_mismatch`, `vault_bad_passphrase` |
| `vault xtra-clear` | `--passphrase-stdin` (vault) | `removed`: whether the vault held the entry | `vault_absent`, `invalid_request`, `vault_bad_passphrase` |

**`seal-credentials` migrates (gkrost/unidrive-cli#1016).** After the policy is written, the same command rewrites, under the
new policy and while it holds the vault open, every configured profile's credential files (Internxt `credentials.json`;
OneDrive `token.json` and `device-flow.json`; Dropbox `token.json` and `pending_dropbox_flow.json`) and config.toml's
provider secret fields, then reports what is true. Each rewrite is an atomic replace (owner-only temp file, fsync, atomic
move), so a file that cannot be rewritten keeps its old content. `profiles` has one object per profile of config.toml, in
file order: `name`; `files`: `"migrated"` (every file of the profile is under the policy now, or the profile keeps none),
`"pending"` (not touched or not finished) or `"failed"` (a rewrite failed; the old file is intact); and, unless `files` is
`"migrated"`, `reason`: `"profile_running"` (a live process holds the profile's lock, so its files are left to the daemon, which
migrates when it next reads them after its `vault.unlock` or restart; run the command again after it stops), `"files_locked"` (a file is sealed under
a key this process lacks), `"unknown_provider"` (the profile's `type` is not installed) or `"rewrite_failed"`. `config_secrets`
is `"migrated"` (config.toml is as the policy wants it, or has no secret field to move) or `"pending"` (the rewrite was skipped
after a failure). The exit code stays 0 whatever the states: the policy itself was written, so a client waits for every
`files` to read `"migrated"` (and `config_secrets` too) before it removes Hello. The human mode prints one line per profile
(`Profile <name>: files <state>`) and `config.toml secret fields: <state>`. Names and tokens only: no value, path or message
from a failed rewrite appears. No IPC verb, no contract-level change.

| `error` | Meaning |
| --- | --- |
| `invalid_request` | a needed stdin flag is missing, or standard input held no line for one of them |
| `vault_absent` | no `vault.enc` in the config directory |
| `vault_exists` | (`init`) `vault.enc` already exists; nothing was written |
| `vault_bad_passphrase` | the vault passphrase does not open `vault.enc`; nothing was written (same token as the IPC verbs and `internxt-password-*`) |
| `passphrase_too_short` | (`init`, `change-passphrase`) the new passphrase is under 8 characters; nothing was written |
| `reserved_entry` | (`forget`) the name is a reserved vault entry (`.xtra`, the seal key, an Internxt password), not a profile; nothing was dropped |
| `profile_configured` | (`forget`) the profile is still in config.toml, whose vault entry is the only copy of its credentials; use `profile remove` |
| `restore_failed` | (`decrypt`) a vault entry could not be put back into config.toml (no section for it, an unknown field, or the restored value did not verify); nothing was written and the vault was kept |
| `xtra_passphrase_mismatch` | (`xtra-set`) `xtra.key`, `xtra-age.key` or `xtra-tink.key` exists and the X-tra passphrase opens none of them; nothing was stored |

**Locked start and the marker.** Whether the vault holds `.xtra` is readable only after an unlock, but a
locked daemon must decide at its start whether an `xtra_encryption` profile (no environment or credential
source for the X-tra passphrase) waits for `vault.unlock`. It waits only when the vault is *known* to carry
`.xtra`: an empty, non-secret marker file `vault.enc.xtra` beside `vault.enc`. Every vault write
(`xtra-set`, `xtra-clear`, `encrypt`, `decrypt`, `change-passphrase`, `forget`, `profile remove`) and every
vault read (so each unlock) brings the marker in line with what the vault holds; deleting the vault deletes
the marker. Marker repair checks that the encrypted bytes are still the ones just read, while holding
the same file lock as vault replacement and deletion. A helper-only install (no marker) starts unlocked and asks the helper at the first content
operation, as before; a vault written before the marker existed gets it on its first unlock. Under
`require_vault = true` the exit-78 rule is unchanged and independent of the marker.

A daemon with `vault.enc` advertises the capability `vault-xtra:v1` (contract level 14) next to
`vault-unlock:v1`: this engine releases a vaulted X-tra passphrase on `vault.unlock`; whether the vault holds
one is known only after the unlock.

**Commands.** `vault xtra-set` proves the passphrase against the X-tra key files beside `config.toml` before
storing it and refuses when none opens. `xtra change-passphrase*` update the vault's `.xtra` entry in the same
run when `vault.enc` exists and its passphrase is available without a prompt; otherwise they print the
reminder to run `vault xtra-set` and exit non-zero. `vault decrypt` keeps the entry in the vault (it has no
config section to go back into).

## The Internxt password in the vault

Internxt's password is a crypto input (it decrypts the mnemonic), so no passkey replaces it, and an expired
Internxt session needs it again. Opt-in and off by default (Windows Hello design, decision D5; gkrost/unidrive-cli#861),
the vault keeps it so the engine signs the session in again by itself. No verb or command reads the password back
(owner decision 2026-11-21): the client never holds a second copy, and the password never crosses the IPC again after
it was stored.

**Entry.** The reserved section `.internxt-password:<profile>` with the fields `email` and `password` (`.` starts no
profile name). `vault decrypt` keeps it in the vault, `vault forget <profile>` and `profile remove` drop it with the
profile's other entry, and clearing it removes the section whole.

**Commands.** `vault internxt-password-set [--profile P] [--passphrase-stdin] [--email E | --email-stdin]
[--password-stdin] [--json]` stores it; the lines on standard input are, in this order, the vault passphrase, the
e-mail, the password. Without an e-mail option the one the last `auth login` stored is used (`missing_email` when there
is none). `vault internxt-password-clear [--profile P] [--passphrase-stdin] [--json]` removes it (`removed` says whether
there was one). Both refuse a profile that is no Internxt profile (`login_not_supported`), a missing vault
(`vault_absent`) and a wrong passphrase (`vault_bad_passphrase`). When a daemon holds the profile, the command hands the
change to it over IPC (below) instead of refusing, so the running daemon uses the new entry at once.

**Verbs** (admin class, full scope only). `vault.internxt_password.set {"passphrase","email","password"}` answers
`{"ok":true}`; `vault.internxt_password.clear {"passphrase"}` answers `{"ok":true,"removed":<bool>}`. The daemon opens
vault.enc with the passphrase, rewrites it under the config lock every vault writer takes, and keeps the result as its
in-memory vault data; the passphrase is not kept. When the rewrite committed but the stale sealing marker beside the vault
could not be removed (gkrost/unidrive-cli#1386, #1494), both success lines carry one more member, `"stale_marker":true`
(absent otherwise; a client that does not know it ignores it), and the command prints the same warning as without a
daemon: on stderr, or in `warnings[]` with `--json`. Refusals: `missing_passphrase`, `invalid_passphrase`, `missing_email`,
`missing_password`, `invalid_password` (empty or not a string), `vault_absent`, `login_not_supported` (the daemon's
profile is no Internxt profile), `vault_locked` (unlock first; nothing is written), `vault_bad_passphrase` (after the
growing wrong-passphrase delay, ipc-authentication.md section 4a), `vault_write_failed`. These are verbs because a running daemon cannot re-read vault.enc on its own
(it does not keep the passphrase) and answers a second `vault.unlock` with `already_unlocked`: without them a password
stored while the daemon runs would reach it only at its next start.

**Sign-in again.** The engine signs in with the stored entry only when the session *expired* (the `expired` reading of
`credential_health`), never when the profile has no credentials (a sign-out stays signed out), and only while the vault
is unlocked:
- at `daemon run`, instead of the `auth_required` start refusal, when the vault is unlocked at start;
- after a locked start's `vault.unlock`, when the provider's authentication finds the session expired;
- while the daemon runs, checked once per credential-check interval (60 s).

The sign-in is the `auth.login` step itself (the library sign-in, then the reload into the running provider), so a
success looks like a client's `auth.login`. An account with two-factor sign-in is not signed in: the login challenge says
so before the password is sent, and `daemon.status` reports `auth: {"state":"needs_sign_in","reason":"totp_required"}`
(the start refusal line carries `totp_required` too); the client asks for the code and runs `auth login` with it. A stored
password the account rejects (`bad_credentials`, `account_changed`, `account_unverified`) is not tried again until another
one is stored; a failure that says nothing about the password (no network) is tried again at the next check. The password
is never logged; the log line names the outcome only.

A daemon of an Internxt profile with `vault.enc` advertises `vault-internxt-password:v1` (contract level 17).

## The `vault.unlock` and `vault.lock` verbs

Admin class, full scope only (ipc-authentication.md section 4); under `require_presence = "admin"` both carry a
presence proof (section 4a there). The verbs are registered on every daemon; one without `vault.enc` answers both
`vault_absent`, and only a daemon with `vault.enc` advertises `vault-unlock:v1` (contract level 6).

```
{"verb":"vault.unlock","passphrase":"<vault passphrase>"}
{"ok":true}
{"ok":false,"error":"missing_passphrase"}     no passphrase member
{"ok":false,"error":"invalid_passphrase"}     the member is not a string
{"ok":false,"error":"vault_absent"}           this daemon has no vault.enc
{"ok":false,"error":"already_unlocked"}       the vault is open already; nothing changes
{"ok":false,"error":"vault_bad_passphrase"}   after the growing wrong-passphrase delay (ipc-authentication.md section 4a)
{"ok":false,"error":"vault_unlock_failed"}    vault.enc could not be read for a reason other than the passphrase
                                              (a damaged or truncated file); nothing changes

{"verb":"vault.lock"}
{"ok":true}
{"ok":false,"error":"vault_absent"}
```

**`vault.unlock`** opens `vault.enc` with the passphrase and keeps its data in memory; the passphrase is not kept or
logged. A daemon that started locked then runs the rest of its start (the profiles that wait for the vault start), and a
daemon that `vault.lock` locked while it ran resumes what the lock paused.

**`vault.lock`** drops the in-memory vault data and pauses the profiles that depend on it, with the pause `daemon.pause`
uses (reason `vault_locked`, `auto`). What the lock pauses, replaces and keeps, and what `daemon.status` reports then,
follow the daemon's pause rules — see `unidrive-daemon-design.md` §4.7, "The vault lock" — so this text does not
restate them. It is idempotent: locking a daemon that waits or is locked already answers ok and changes nothing.
A lock and an unlock never interleave: each verb's whole transition runs under one lock.

## Out of scope here

- What the helper does with the keyring (enrollment, wrapping, witness) is the client
  platform's business (Windows Hello design, phase P2). The engine only requires this
  wire.
- The IPC transport and the verb classes of `vault.unlock` / `vault.lock` (above): see
  `docs/dev/specs/ipc-authentication.md`.
