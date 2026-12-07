# IPC specs against the code (engine main at 842c6805)

The first pass was a source reading on the Windows side; every item was then re-checked here against 842c6805. Nothing
was built or run against a daemon. Verdicts: **C** confirmed, **P** partly holds, **R** refuted. Paths are shortened to
the file name; the line numbers are for 842c6805.

## Disagreements (D)

| # | V | What is true | Disposition |
|---|---|---|---|
| D1 | C | A locked start binds with 8 verbs (`PreProviderIpc.kt:153-206`); the other 49, `sync.subscribe` included, answer `unknown_verb` (`IpcServer.kt:746-749`). Clients misread it: `AuthSteps.kt:232-237` says `daemon_too_old`, `LogoutCommand.kt:376-381` `daemon_running`; autospawn counts the locked daemon as serving (`DaemonAutospawn.kt:137-151`) and `refresh` then fails (`RefreshCommand.kt:199-201`). No client reads `locked`. The specs promise lock, auth, then bind (`ipc-write-protocol.md:24-27`, `unidrive-daemon-design.md:31`, `:942-943`). | Owner: every documented verb outside the 8 answers `vault_locked`; clients say "run vault unlock" |
| D2 | C | 32 slots plus 4 pending handshakes; read scope is capped at 28 (`IpcClientSlots.kt:20-39`). Over that, a valid read proof is answered `too_many_clients` (`IpcServer.kt:731-733`), which the client shows as an unexpected handshake reply (`IpcAuthClient.kt:130-136`). Tested. | Spec edit: `ipc-write-protocol.md` §1, `env-vars.md` |
| D3 | C | Idle exemption: full scope after a hydration verb for good; read scope only while it holds a subscription, handle or async read (`IpcServer.kt:805-811`). Tested. | Spec edit: `ipc-write-protocol.md:69-71` |
| D4 | P | EOF before a reply byte does not prove "not processed": a failed reply write (`IpcServer.kt:773-784`) and a stop mid-handler (`:765`) both close after the handler ran. `RmCommand.kt:376-401` already reads EOF as "may still act". | Spec edit: `ipc-write-protocol.md:71-72`, limit the guarantee to the idle close |
| D5 | C | The sweep item is spent and persisted before the delete (`DeleteSweepAuthorizations.kt:210-215`, deliberate since #1249). A refused delete (`busy`, `not_empty`, `path_is_*`, name clash) or a failed one stays spent; a retry with the same `sweep_id` answers `{"ok":true,"spent":true}` and deletes nothing. The specs still say it is retriable and "only spent on the ok path" (`ipc-write-protocol.md:724-726`, `presence-destructive-verbs-design.md:233-234`, `:338`). No test covers a retry after a refusal. | Owner: un-spend refusals that provably deleted nothing; a provider failure stays spent |
| D6 | C | Quoted `"true"`/`"false"` are accepted only by the hydration family (`HydrationRequest.kt:37-45`). `daemon.pause`, `auth.logout`, `scope` refuse them; `refresh.run` reads `"reset":"true"` as false without saying so (`RefreshRpcHandler.kt:210-222`, pinned by `RefreshResetKeepsPendingTest`). | Spec edit `:580-581`; `refresh.run`: refuse with `invalid_reset` |
| D7 | C | `daemon stop` sends `daemon.shutdown`, then `destroy()` after 22 s, or at once when the verb was not accepted, never after a presence refusal (`DaemonCommand.kt:534-547`, `:603-616`). The spec says SIGTERM. | Spec edit: `unidrive-daemon-design.md:145` |
| D8 | P | Only the §3.2 diagram is stale (exit 1 for a corrupt state.db, no locked start). Table F4a already has exit 65 and the move-aside; exit 78 is in `ipc-authentication.md:59-60`. | Spec edit: the diagram |
| D9 | C | One queue (256) and one writer per subscriber (`IpcSyncFanOut.kt:39-51`). A repeat subscribe drops the old queue without `lost`; the dump rebuilds only state lines. Events emitted between the dump and `add()` (`IpcServer.kt:395-399`) reach no one, on the first subscribe too. The design doc describes code that no longer exists. | Spec edit; the dump/add window is a code fix |
| D10 | P | Besides the progress reporter, the stream carries `refresh.done`, `enumerate.done`, `paused`/`resumed`/`vault_locked`, `scope.changed`, `view.invalidated` and the fan-out's `lost`. No transfer events come from elsewhere. No corpus line for `refresh.done`, `enumerate.done` or the sync `lost`. | Spec edit plus three corpus fixtures |
| D11 | C | `IpcServer.kt:572-585` calls `shutdownNow()` after 5 s; the design doc is marked historical, but `:121` says the opposite. | One-line note at `:121` |
| D12 | C | Before the handshake any verbless or unknown line is answered `auth_required` (`IpcAuth.kt:138-142`); `ipc-authentication.md:68-73` says so, `ipc-write-protocol.md:24-30` does not. | Spec edit |

## Undocumented behaviour (U)

The first pass searched only `ipc-write-protocol.md`; most verbs it called undocumented are specified in
`unidrive-daemon-design.md` §4, `ipc-authentication.md` or `unlock-helper-protocol.md`.

| # | V | What is true | Disposition |
|---|---|---|---|
| U1 | P | `daemon.status` has four shapes. Pre-handshake and full are specified; the locked shape (`LockedDaemonStatus.kt:24-45`) and the sync host's `unknown_verb` are not. | Spec edit, daemon-design §4.3 |
| U2 | R | `refresh.run` is specified in daemon-design §4.2, `paused` included. Only the KDoc (`RefreshRpcHandler.kt:27-29`) lacks `paused`. | KDoc |
| U3 | R | The `open_write` reply waiting for a queue slot is specified (`ipc-write-protocol.md:1041-1044`). The comments at `HydrationImpl.kt:846-863` ("return Ok immediately") are wrong. | Comment fix |
| U4 | P | `vault.internxt_password.*` is specified (`unlock-helper-protocol.md:263-271`). `vault.unlock`/`vault.lock` have no request/reply block, and `vault_unlock_failed` is documented nowhere. | Spec edit |
| U5 | P | `auth.*` and `uploads.parent_gone.resolve` are in daemon-design §4.11-4.15. `close_read`, `dehydrate`, `last_synced` are named without a request/reply block; `hydration.locate` only in the class tables. All nine have corpus lines. | Spec edit |
| U6 | C | A full shared channel drops an event for every subscriber with only a counter and a WARN, no `lost` line (`IpcServer.kt:261-269`). | Code fix: one `lost` per subscriber at the next offer |
| U7 | C | `enumerate.done` is built with `buildJsonObject` in five variants (`EnumerateRpcHandler.kt:76-124`); no typed model, no corpus line. The hand-built-JSON guard scans single lines only. | Code fix: `EnumerateDoneEvent` like `RefreshDoneEvent` |

## Silent specs (Q)

| # | V | What is true | Disposition |
|---|---|---|---|
| Q1 | C | `daemon.resume` lifts the `vault_locked` pause while `locked` stays true; the provider keeps the credentials it merged before the lock and syncs, without the vault-held secrets. A locked start cannot be resumed (the verbs are not registered yet). | Owner: `daemon.resume` refuses `vault_locked` while locked |
| Q2 | C | `vault.unlock` ends whatever pause is current, a person's or a timed one included; `vault.lock` overwrites a person's pause and cancels its timer (`PauseRpcHandler.kt:96-112`). The quota hold, by contrast, never displaces a person's pause. | Owner: mirror the quota rules; unlock resumes only `vault_locked`, lock keeps a person's pause |
| Q3 | C | A locked daemon answers `daemon.shutdown` and passes the autospawn probe. | Follows D1 |

## Registry and corpus (R)

| # | V | What is true | Disposition |
|---|---|---|---|
| R1 | C | 27 wire error tokens are not in `IpcErrorTokens` (the 18 listed, `unsupported_layout`, and 8 sign-in pass-throughs: `flow_expired`, `unknown_handle`, `access_denied`, `tfa_required`, `account_unverified`, `begin_failed`, `complete_failed`, `login_failed`). The guard regex (`IpcErrorTokenRegistryTest.kt:56`) sees only `error = "…"`. `ipc-write-protocol.md:1106` calls the list complete. | Code fix: register them, check encoded `ErrorReply.error` at runtime in tests |
| R2 | C | `auth_failed` is both the refused handshake and a refused sign-in step; the connection state tells them apart, the token tables give one meaning. | Spec edit: document both meanings |
| R3 | C | Exactly 40 registry tokens have no corpus line, `provider_error`, `unknown_verb`, `wrong_mode` and the sweep tokens among them. | Corpus lines for the tokens clients match on |

## Stale text (S)

| # | V | What is true | Disposition |
|---|---|---|---|
| S1 | P | Public files cite issues in trackers that are not public. | Owner: replace with neutral wording |
| S2 | C | `HydrationIpcHandler.kt:30` says six verbs; `VERBS` has 26. | Comment fix |
| S3 | C | `DaemonRuntime.kt:65-81` (bind last, Phase 3) is false for a locked start. | KDoc |
| S4 | P | I3 (`unidrive-daemon-design.md:941`) is wrong for a killed daemon; a locked start breaks I5 (`:943`). The `reclaimStaleSocket` citation is now `IpcServer.kt:611`. | Spec edit |
| S5 | C | `IpcContractLevelTest.kt` skips level 11 (`:158` → `:162`) and still calls 33 provisional (`:232-236`). | Comment fix |

## Filed

| Issue | Items |
|---|---|
| #1329 | D1, Q3, S3, S4 (locked start), U1 (locked shape) |
| #1330 | D5 |
| #1331 | Q1, Q2 |
| #1332 | R1, R2, R3 |
| #1333 | U6, U7, D9, D10 |
| #1334 | D2, D3, D4, D6, D7, D8, D11, D12, U2, U3, U4, U5, S2, S5 |
| #1335 | S1 |
