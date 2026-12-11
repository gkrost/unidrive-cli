# #607 item 1: pruning tombstones (design)

Status: implemented (PR #1170, 2026-12-01). P1 to P4a are on `main`: the daemon purges once a day, the index `idx_sync_entries_deleted_at` serves the selection, `doctor` splits the dead rows, and the default retention is 30 days (P4a). P5 (the producer of the dead rows) is #1183, closed 2026-12-07. The text below is the design as written on 2026-11-30 and is kept for its rationale; its `file:line` references are those of `780854cc` and have moved.

## The reading

From the comment of 2026-11-30 on #607 (`main` at `780854cc`, the real Internxt profile, Linux mount): 3,424 live rows and
369,207 dead rows, about 108 dead rows per live row.

## What exists already (#869, part of #863)

- `purgeTombstones` (`TombstonePurge.kt:63`) deletes `DELETED` rows whose `last_synced` is older than a cutoff. It works in
  chunks of 5,000, one transaction per chunk. It keeps every row that a pending operation still names
  (`PURGEABLE_TOMBSTONES`, `TombstonePurge.kt:37`):
  - a rename intent or a replace intent;
  - an upload handle;
  - a pending upload;
  - an unsynced edit (`edit_base`), or a remote change still to apply locally (`pending_local`);
  - a delete made through the mount within the 2 h lagging-listing window.
- The cutoff is `tombstone_retention_days`, default **90** (`DEFAULT_TOMBSTONE_RETENTION_DAYS`, `TombstonePurge.kt:24`).
  It was raised from 30 because of #853: see "Who reads a tombstone" below.
- It runs **only at the daemon's start** (`maintainAtStart`, called at `DaemonRuntime.kt:307`). That start is also the
  only point where the freed pages are given back (`compactOnce`).
- On demand, `refresh --reset`, `sync --reset` and `profile reset-state` drop tombstones too.

## Why 369,207 tombstones survive

The daemon that reported the gauge runs `780854cc`, the commit that added the gauge (#1148). So it started today, and its
`maintainAtStart` ran the 90-day purge before it served anything. Every row left after that purge is one of these:

1. a row with `last_synced` within the last 90 days;
2. a row a pending operation holds;
3. a row whose `last_synced` is not an ISO instant. Every tombstone writer stamps `Instant.now().toString()`
   (`StateDatabase.kt:1864`, `:1951` and `:2008`), so there should be none.

The split between these three is **not verified**: nobody has looked inside the real state.db. The daemon's log has one
line from that start, `Purged N tombstone row(s) last synced before … (M left, kept for a pending operation or a newer
date)`, if it purged anything at all. Design part P3 below makes `doctor` show the split, so nobody has to open the
database by hand.

If case 1 explains most rows, the profile tombstones about **4,100 rows a day** (369,207 / 90) while only 3,424 files are
live. Retention cannot fix that rate; it only caps the steady state at horizon × rate:

| Retention | Steady state at 4,100 rows a day |
|---|---|
| 90 days | about 369,000 |
| 30 days | about 123,000 |
| 14 days | about 57,000 |

The producer of that rate is a question of its own (P5).

## Who reads a tombstone (verified)

The sync loop never reads one: it reads through the `alive_entries` view (`StateDatabase.kt:31`). Only the `recovery`
namespace reaches a tombstone, and these are its callers:

| Reader | What the tombstone is for | How long it is needed |
|---|---|---|
| `recentlyDeletedRemoteIds`: `RemoteGather.kt:2039`, `MountDelete.kt:179` | hides the mount's own delete from a listing that lags | 2 h, through `mount_deleted_at`; the purge already keeps these rows |
| `listedChildPassesOver`: `RmdirRefusal.kt:123`, #853 | a listed child with no alive row but a `DELETED` row is **probed** (`listedGhostIsGone`); without that row the folder delete refuses with `remote_unobserved` at once | as long as a provider may still list the ghost: 5 to 9 days observed, no known upper bound |
| `idBelongsElsewhere`: `MountEngine.kt:566` | keeps a stale row from adopting an id that was deleted elsewhere | the same ghost lifetime |

`trashedEntries` reads `TRASHED` rows, which the purge never touches. The reports (`LegacyInventory`, `migrate`, the
resets) only count tombstones.

So the horizon that matters is the provider's ghost lifetime. No journal or cursor needs a tombstone on its own: every
journal that names a row (the intents, the upload handles, the pending columns) already holds that row back in
`PURGEABLE_TOMBSTONES`. The rule the issue proposes, "older than the oldest journal or cursor needs", therefore reduces to
"older than the ghost lifetime, and not held".

## Design

### P1: purge while the daemon runs, not only at its start

A daemon that runs for weeks never purges today. Add a loop on `serveScope` with the same pattern as the cache sweep
(`DaemonRuntime.kt:543`): wait 24 h, call `purgeExpiredTombstones(retentionDays)`, and repeat.

- Run it on `startupIoDispatcher`, and catch the same exceptions as the cache sweep does.
- It never rewrites the file while the mount is served (#531). The purge already drops the `compacted_at` record, so
  the next start's `compactOnce` gives the pages back.
- `DaemonRuntime.kt` is at its size baseline (1,234 lines, `lifecycle` at 811). The loop goes into its own file
  (`TombstoneMaintenance.kt`), and the one launch line it needs must be paid for by moving code out of `lifecycle`.

### P2: an index for the purge's selection

No index on main covers `status = 'DELETED'`: the partial indexes are on alive rows, `mount_deleted_at`, `pending_local`
and similar. So every 5,000-row chunk of the purge scans the whole table while it holds the writer's monitor. At start
that only delays the start. On a serving daemon (P1) it holds back the writes of the mount.

The fix is `CREATE INDEX IF NOT EXISTS idx_sync_entries_deleted_at ON sync_entries(last_synced) WHERE status = 'DELETED'`,
created the same way as `idx_sync_entries_mount_deleted_at` (`StateDatabase.kt:876`). It costs one index write per
tombstoning.

### P3: `doctor` explains the dead count

Split the `state-rows` line by why each dead row is still there:

- purgeable now;
- younger than the retention;
- held by a pending operation;
- a `last_synced` that is not a date.

`doctor` reports WARN when the dead rows outnumber the live ones 10 to 1 **and** number at least 50,000. Both thresholds
are constants, not config keys. `daemon.status.state_rows` stays as it is, so the IPC contract level does not change.

Each split is one `COUNT(*)` with the `PURGEABLE_TOMBSTONES` predicates. They are read-only, run at doctor time only,
and use the P2 index.

### P4: a shorter horizon (owner decision)

90 days is the price of coupling the purge to #853. There are two ways out of it:

- **P4a: keep the coupling and lower the default to 30 days.** That is three times the longest ghost observed. A ghost
  that outlives its tombstone makes the folder delete refuse with `remote_unobserved`, which is the behaviour before
  #853: the guard refuses and deletes nothing. There is no data-loss path.
- **P4b: decouple, then lower to 14 days.** `listedChildPassesOver` also probes a listed child that has no row at all,
  not only one with a `DELETED` row. The probe (`listedGhostIsGone`) becomes the proof, and the tombstone only saves a
  probe. A live, unobserved item still refuses, because the probe answers that it is live. The cost is one
  `getMetadata` per unobserved listed child per folder delete. This changes a delete guard, so it needs the owner's
  decision under #853's terms.

**Recommendation: P4a now.** The failure mode is a refusal, never a delete. P4b only if refusals for old ghosts show up in
practice.

### P5: the producer (a follow-up issue, not this design)

If P3 shows that most dead rows are younger than the retention, the profile tombstones about 4,100 rows a day. Finding
out which path writes them (the enumeration reap, `markDeletedPaths`, the mount's prefix delete, or upload churn that
leaves the old ids) is the real fix. Retention only caps the result.

## Tests: one per invariant, each red on main first

| Test | Invariant |
|---|---|
| `a running daemon purges expired tombstones once per interval` | P1, with virtual time |
| `a purge on a serving daemon never rewrites the file` | P1, no VACUUM while serving (#531) |
| `a purge on a serving daemon keeps every row a pending operation names` | P1, run against the existing `StateDatabaseTombstoneRetentionTest` fixtures |
| `the purge selection uses the deleted-rows index` | P2, checked with EXPLAIN QUERY PLAN |
| `doctor splits the dead rows by why they stay` | P3 |
| `doctor warns past the dead-share threshold, not below it` | P3 |
| `a tombstone older than the retention no longer passes a listed ghost over` | P4a. This documents the trade: the folder delete refuses, it does not delete |

## Risk register

- **The #853 ghost guard:** `RmdirRefusal`'s tests plus the P4a test above. If they are loosened, a shorter retention
  could pass a live, unobserved item over silently. Today it cannot: without a tombstone the guard refuses.
- **The held-row exclusions:** `StateDatabaseTombstoneRetentionTest`, 15 tests. If they are loosened, a purge on a
  serving daemon (P1) can drop a row that an intent or an upload replay still needs.
