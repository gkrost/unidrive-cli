# Credential sealing on Windows: who can read a credential

**Status:** design note for the Windows default of credential sealing. It describes what the code on the default
branch does and the one default this note adds. The summary for users is in [`SECURITY.md`](../../../SECURITY.md);
every store is listed in [`docs/user/local-data.md`](../../user/local-data.md).

**Credentials** here are the Internxt `credentials.json` (session token and mnemonic), the OneDrive and Dropbox
`token.json` and pending sign-ins, and the provider secret fields of `config.toml` (S3 keys, `password`,
`client_id`, `client_secret`). On Windows all of them are protected with DPAPI for the current user. **Sealing**
(`vault seal-credentials on`) adds AES-256-GCM under a random key kept in `vault.enc`, inside the DPAPI layer
(`KeyedCredentialProtector`, `CredentialSealVault.kt`).

## 1. The boundary is the Windows user

Nothing in this note moves the trust boundary. The IPC threat model says it first
([`ipc-authentication.md`](ipc-authentication.md), section 1a): processes of the same user are trusted, because they
can read the token files, the profile's credentials and the daemon's memory anyway. Sealing narrows **when** such a
process can read a credential, and protects copies at rest. It does not make same-user code untrusted.

What sealing changes, in one line: without it, any process of the user can read every credential at any time and
silently. With it, such a process needs either a process that has opened the vault, or a person who answers a
Windows Hello prompt (or types the vault passphrase, or gives the recovery code).

## 2. Who can read a credential, per setting

| Setting | Files on disk | Who can read a credential |
|---|---|---|
| **DPAPI only** (no vault, or sealing off) | DPAPI blobs in owner-only files | Any process that runs as the user, at any time, with no prompt. An administrator, who can run code as the user. Not a copy of the files on another computer or another account. |
| **Sealed, vault unlocked** | DPAPI over AES-GCM under the vault key | Each process that opened the vault: a daemon after `vault.unlock` or after a start whose passphrase source answered, and a CLI command for its own run. Any process of the user, through those processes: it can read their memory, and it can drive an unlocked daemon over IPC with the profile's token file. No IPC verb returns a credential, but the daemon acts with it on any client's request. |
| **Sealed, vault locked** | as above | No process, from the files alone: DPAPI yields the sealed value, not the credential. To read one, a process must first get the vault passphrase: from a person who answers a Windows Hello prompt (section 3), from a typed passphrase or the recovery code, or from a process that still holds the passphrase (the Windows tray keeps it for its session once an unlock went through). |
| **Headless, no vault** (a service, a scheduled task, no Hello) | DPAPI blobs | As **DPAPI only**. |
| **Headless, unlock helper** (`[general] unlock_helper`) | sealed | Whoever the helper answers. A helper that asks for a person (Hello) releases the passphrase only after a prompt; with no interactive session it answers `unavailable`, and the daemon of a profile with a sealed credential starts locked. A helper that answers any caller (for example one that reads a machine-bound secret) releases it to every process of the user that can start it: then sealing protects copies at rest, and no more than DPAPI against same-user code. |
| **Headless, environment variable** (`UNIDRIVE_VAULT_PASS`) | sealed | Any process of the user, and an administrator, that can read the launcher's or the daemon's environment. The weakest source; [`SECURITY.md`](../../../SECURITY.md) ranks the unattended sources. A systemd credential is the safest one on Linux and does not exist on Windows. |

**Not yet sealed.** A credential written by a process that has not opened the vault keeps DPAPI only until a process
that has opened it reads it again: the store then rewrites it sealed (`KeyedCredentialProtector.decode` reports it as
unprotected). Today that is every `auth login`, `auth begin` and `auth complete` (their sealed write at once is
gkrost/unidrive-cli#1178), and a daemon that started without the vault because its profile had no sealed file yet. Until
then such a credential is in the **DPAPI only** row.

## 3. What Windows Hello proves, and what it does not

- **It proves presence.** A Hello prompt shows that a person at this computer passed the PIN, face or finger check of
  Windows. The key behind it does not leave the platform, so a copy of the config folder or a backup cannot answer it.
- **It does not prove which program asked.** The prompt carries no text of ours. A same-user process can open the
  Hello credential by its name, or start the configured unlock helper, and ask; one answered prompt gives it the vault
  passphrase, not only a signature. On Windows the engine does not check the helper's folder, signer or hash yet
  (gkrost/unidrive-cli#1044, [`unlock-helper-protocol.md`](unlock-helper-protocol.md)).
- **It does not cover the unlocked state.** After one unlock the daemon holds the seal key until `vault.lock`, and any
  same-user process that reads the profile's token file can drive it. Hello is not asked again for that.

So Hello turns "silently, at any time" into "after a person answered a prompt". The boundary stays the user.

## 4. The default: sealed when Hello is enrolled

**Owner decisions.** Sealing turns on with Windows Hello enrollment and off with its turn-off; a new Windows install is
offered Hello enrollment at first run. An install without Hello keeps DPAPI.

**Where the default lives: in the enrollment path, not in a config default.** Evidence from the code:

1. **The engine has no Hello signal of its own.** It never reads `keyring.hello`; it only names its path to the helper
   ([`unlock-helper-protocol.md`](unlock-helper-protocol.md), Request). `[general] unlock_helper` is platform-neutral:
   any absolute path to any helper, on any system (`PassphraseChain.kt`). A default keyed on it would seal installs
   that never enrolled Hello.
2. **The switch and the key live in the vault** (`CredentialSealVault.kt`: only the passphrase holder can turn sealing
   off). Sealing cannot start without a key in `vault.enc`, and writing one needs the passphrase. A config default
   would have to write the vault from a read path (a daemon start, `vault.unlock`, each CLI command that opens the
   vault), with whatever source gave the passphrase, including an environment variable.
3. **The enrollment holds both facts at once.** The Windows client's enrollment knows that Hello is enrolled, and has
   the passphrase from the same Hello unlock. It runs, in order: `vault init` (or `vault change-passphrase`), the
   `[general] unlock_helper` entry, then `vault seal-credentials on --passphrase-stdin --json`. Its turn-off runs
   `vault seal-credentials off` first, while the vault still opens.
4. **An explicit off stays off.** The vault tells "never decided" (no seal section) from "turned off"
   (`enabled = false`). A config default would have to keep that apart as well.

**What the engine guarantees, pinned by `WindowsSealDefaultTest`:**

- On a fresh install the enrollment's commands, run before any profile exists, leave the vault with sealing on.
- A profile created afterwards is sealed from its first write by any process that opened the vault (a daemon, a CLI
  command that reads the vault through the unlock helper). The sign-in commands join that set with
  gkrost/unidrive-cli#1178.
- An unlock helper and a vault without a seal decision do not seal: the engine never infers Hello from the helper
  path.

## 5. Headless and unattended installs

An install with no Hello and no interactive user never blocks on a prompt:

- **No vault:** credentials are written with DPAPI only, and the passphrase chain is never asked.
- **Vault, sealing on, no source that answers** (no environment variable, the helper answers `unavailable`, no
  console): `daemon run` starts locked; a profile with a sealed credential waits for `vault.unlock`, never for a
  prompt. A `--json` command refuses with `vault_passphrase_required`.
- **Vault, sealing on, an unlock helper that answers without a person:** the documented unattended path; read
  section 2 for what it gives away.

`WindowsSealDefaultTest` pins the first two.
