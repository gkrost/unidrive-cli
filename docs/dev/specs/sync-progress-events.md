# Sync progress events (`sync.subscribe` stream) - Spec

**Status:** Implemented. The tables below are the lines of `core/app/sync/src/main/kotlin/org/krost/unidrive/sync/IpcProgressReporter.kt`
(every line of it goes through its private `emit`). Pinned by `IpcProgressReporterSpecTest`, which drives every
emission and fails when an event, a field, or a warning variant is missing from the tables below, or is listed here and no
longer emitted. gkrost/unidrive-cli#1067. The reporter is one producer of the stream among several; see [Producers](#producers).

This is the stream a `sync --watch` run (and a daemon sync loop) sends to a connection that issued `sync.subscribe`. The
hydration events of the same socket (`queued`, `hydrated`, ...) are a different stream, listed in
[ipc-write-protocol.md](ipc-write-protocol.md) section 4.

## Producers

Every line of the stream goes through `IpcServer.emit` (gkrost/unidrive-cli#1333 lists them all):

- The events of the tables below: `IpcProgressReporter`, wired by `unidrive sync` (`SyncCommand`); the daemon does not use it.
- `refresh.done`: `RefreshRpcHandler`, the end of a `refresh.run` job (corpus `events/refresh.done.ndjson`).
- `enumerate.done`: `EnumerateRpcHandler`, the end of a `sync.enumerate` job (corpus `events/enumerate.done.ndjson`).
- `paused` and `resumed`: `PauseRpcHandler`, for `daemon.pause`, `daemon.resume`, a timed pause that runs out, and
  `vault.lock`/`vault.unlock` (`paused` with `reason` `vault_locked`) (corpus `events/paused*.ndjson`,
  `events/resumed*.ndjson`, `events/vault-locked.ndjson`).
- `scope.changed`: `scope.set` when it applied a change (corpus `events/scope-changed.ndjson`).
- `view.invalidated`: `trash.restore`, once the restored rows are in the state.
- `lost`: the stream itself, see Delivery below (corpus `events/sync-lost.ndjson`).

No other code emits on this stream. The `paused`, `resumed`, `scope.changed` and `view.invalidated` lines also go to the
hydration stream.

**Delivery.** A new subscriber reads `{"ok":true}`, then the state dump (at most one each of `sync_started`, `scan_progress`,
`action_count`, `action_progress`, made from the state the server holds), then every line emitted after the dump's state,
in the order emitted. A line emitted while the dump is written waits behind it; a line the dump already shows is not sent
again. When a line is dropped, either because the server's shared stage (256 lines) is full or because the subscriber's own
queue (256 lines) is, the subscriber gets `{"event":"lost","since_last":N}` ahead of the next line it is sent. N is the
number of lines dropped there. A repeat `sync.subscribe` on the same connection keeps that connection's queue and order and
sends no second dump.

## Wire shape

One JSON object per line (NDJSON). Every event carries the three envelope members below; the rest is per event.
A client ignores members it does not know (additive changes keep their name and meaning).

## Message text: redaction and length cap

Every free-text `message` of this stream (`sync_error`, and every `warning` variant) is built the same way:

1. `UrlRedaction.redact(text)`: each URL is cut to scheme, host and path (no user info, query or fragment), and a bare
   credential pair (`token=`, `sig=`, `access_token=`, ...) is masked as `<redacted>`.
2. Every `\n` is replaced by a space (a `\r` is not touched; the JSON encoder escapes it).
3. The result is cut to the first 500 UTF-16 code units (Kotlin `String.take(500)`), so a `message` is never longer than 500.

The other string members (`phase`, `path`, `action`, `state`, `filter_reason`, the roots of the guards, `subtree`) are sent
as they are: not redacted and not capped. A client does not parse `message`; it keys on `event`, `token` and the numbers.

## Tables

Each row is one member. `Path` names the object the member sits in: an event name, `event[token]` for a `warning` variant
(see below), and `path.member` for a nested object. `Req` is `yes` when every emission of that object carries it, `no` when
it is present only under the condition in Notes. Types are JSON types; "int" is a JSON number without a fraction.

### Envelope (every event)

| Path | Member | Type | Req | Notes |
|---|---|---|---|---|
| `*` | `event` | string | yes | the event name (first column of the tables below) |
| `*` | `profile` | string | yes | the profile name the daemon or watch run serves |
| `*` | `timestamp` | string | yes | ISO-8601 instant (`Instant.toString()`), UTC, taken when the line was built |

### Events

| Path | Member | Type | Req | Notes |
|---|---|---|---|---|
| `sync_started` | - | - | - | envelope only; sent when a sync pass starts |
| `sync_error` | `message` | string | yes | redacted and capped as above; the pass failed (authentication or any other error) |
| `poll_state` | `state` | string | yes | the watch loop's poll state name, sent when it changes |
| `poll_state` | `interval_s` | int | yes | the poll interval in seconds that applies from now |
| `poll_state` | `idle_cycles` | int | yes | consecutive passes without changes |
| `scan_progress` | `phase` | string | yes | scan phase name |
| `scan_progress` | `count` | int | yes | items seen so far in that phase |
| `reconcile_progress` | `processed` | int | yes | items reconciled so far |
| `reconcile_progress` | `total` | int | yes | items to reconcile |
| `action_count` | `total` | int | yes | actions that will run (after filtering) |
| `action_count` | `pre_filter_total` | int | no | only when it differs from `total`: the actions reconciled before a filter dropped some |
| `action_count` | `filter_reason` | string | no | only together with `pre_filter_total`, and only when the engine named the filter |
| `action_progress` | `index` | int | yes | position of the action now running |
| `action_progress` | `total` | int | yes | actions in this pass |
| `action_progress` | `action` | string | yes | action kind |
| `action_progress` | `path` | string | yes | path the action works on |
| `transfer_progress` | `path` | string | yes | file being transferred |
| `transfer_progress` | `bytes_transferred` | int | yes | bytes moved so far |
| `transfer_progress` | `total_bytes` | int | yes | file size, 0 when unknown |
| `sync_complete` | `downloaded` | int | yes | files downloaded in the pass |
| `sync_complete` | `uploaded` | int | yes | files uploaded in the pass |
| `sync_complete` | `conflicts` | int | yes | conflicts found |
| `sync_complete` | `duration_ms` | int | yes | pass duration in milliseconds |
| `warning` | `message` | string | yes | plain warning (no `token`); redacted and capped as above |

### `warning` variants

`warning` is one event name with five variants that add members. A client tells them apart by `token`, never by the English
of `message`. The message and the shape of a plain `warning` (above) are unchanged for a client that shows text only.
`warning[token]` below names the variant by its `token` value.

| Path | Member | Type | Req | Notes |
|---|---|---|---|---|
| `warning[safeguard_tripped]` | `message` | string | yes | redacted and capped as above |
| `warning[safeguard_tripped]` | `token` | string | yes | always `safeguard_tripped` |
| `warning[safeguard_tripped]` | `safeguard` | object | yes | the deletion safeguard that tripped, below |
| `warning[safeguard_tripped].safeguard` | `kind` | string | yes | the config key of the cap: `max_delete_percentage`, `max_delete_absolute`, `max_delete_per_subtree_percent` or `max_delete_majority` |
| `warning[safeguard_tripped].safeguard` | `planned` | int | yes | deletes planned (all, or those under `subtree`) |
| `warning[safeguard_tripped].safeguard` | `total` | int | no | what `planned` is measured against; absent for `max_delete_absolute` |
| `warning[safeguard_tripped].safeguard` | `threshold` | int | yes | the configured cap: a percentage, or a count for `max_delete_absolute` |
| `warning[safeguard_tripped].safeguard` | `subtree` | string | no | top-level folder (`/` for root-level files); only for `max_delete_per_subtree_percent` |
| `warning[safeguard_tripped].safeguard` | `deferred` | boolean | yes | `true`: a daemon pass deferred the deletes to a later cycle; `false`: a dry run or a pass that refused |
| `warning[remote_shrink_tripped]` | `message` | string | yes | redacted and capped as above |
| `warning[remote_shrink_tripped]` | `token` | string | yes | always `remote_shrink_tripped` |
| `warning[remote_shrink_tripped]` | `guard` | object | yes | the remote-shrink guard, below |
| `warning[remote_shrink_tripped].guard` | `observed_alive` | int | yes | live remote items a full scan observed |
| `warning[remote_shrink_tripped].guard` | `baseline` | int | yes | previously tracked remote items |
| `warning[remote_shrink_tripped].guard` | `min_percent` | int | yes | the minimum percentage of the baseline that must be observed |
| `warning[sync_root_changed_tripped]` | `message` | string | yes | redacted and capped as above |
| `warning[sync_root_changed_tripped]` | `token` | string | yes | always `sync_root_changed_tripped` |
| `warning[sync_root_changed_tripped]` | `guard` | object | yes | the sync_root-changed guard, below |
| `warning[sync_root_changed_tripped].guard` | `stored_root` | string | yes | the root the state DB indexes |
| `warning[sync_root_changed_tripped].guard` | `current_root` | string | yes | the root the profile points at now |
| `warning[scope_guard_tripped]` | `message` | string | yes | redacted and capped as above |
| `warning[scope_guard_tripped]` | `token` | string | yes | always `scope_guard_tripped` |
| `warning[scope_guard_tripped]` | `guard` | object | yes | the scope-persistence guard, below |
| `warning[scope_guard_tripped].guard` | `persisted_scope` | array of string | yes | the persisted effective scope (absolute remote paths) |
| `warning[empty_sync_root_tripped]` | `message` | string | yes | redacted and capped as above |
| `warning[empty_sync_root_tripped]` | `token` | string | yes | always `empty_sync_root_tripped` |
| `warning[empty_sync_root_tripped]` | `guard` | object | yes | the empty-sync_root guard, below |
| `warning[empty_sync_root_tripped].guard` | `hydrated` | int | yes | previously hydrated entries the state DB knows |
| `warning[empty_sync_root_tripped].guard` | `total` | int | yes | tracked entries in all |

Corpus lines: `ipc-contract/events/warning-safeguard-majority.ndjson`, `warning-sync-root-changed.ndjson` and
`warning-scope-guard.ndjson` (the CLI module's `IpcContractCorpusTest`).

## State dump on subscribe

A `sync.subscribe` reply is followed, once a pass has started in this daemon (the state is kept after `sync_complete`), by up
to four lines synthesised from the current state, not by the reporter: `sync_started`, `scan_progress` (`phase`, `count`), `action_count` (`total` only, never `pre_filter_total`
or `filter_reason`) and `action_progress` (`index`, `total`, `action`, `path`). Same names and envelope as above; the
members are a subset of the tables. `IpcProgressReporterSpecTest` does not cover this dump.

## Contract test

`IpcProgressReporterSpecTest` (`core/app/sync`) emits every event and every `warning` variant (both ways for each optional
member), flattens each line to `Path`/`Member` pairs, and compares them with the tables of this file: a member the reporter
sends that no row lists, a `Req: yes` row an emission lacks, a row no emission ever carries, a member whose JSON value is not
of the row's `Type`, and an `emit(...)` name in the reporter's source that the test never drove each fail it. The test task
declares this file as an input, so a change to it re-runs the test. If the test is removed or loosened, the tables silently drift
from the wire again.
