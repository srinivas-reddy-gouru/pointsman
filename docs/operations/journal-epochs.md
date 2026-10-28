# Journal epoch directories

The journal implementation and Q=32 v1 deployment profile are included in the
[accepted 28 October qualification](../project/record/qualification-final-2026-10-28.md)
on source `e71e5da8`. Both healthy endurance stages passed their frozen resource and
accounting rules. This is a single-instance profile qualification; the historical
failures remain failures, and no memory, pressure, latency or accounting threshold
was relaxed. Publication is pending.

## What changes

Each new request identity is assigned to one bounded directory under the existing durable journal volume.
The record protocol remains file write → file fsync → atomic rename → containing-directory fsync.
All records for an identity stay in that directory. Existing records may settle when admission is full.
Replay serializes with that identity's writer; it skips a busy identity without blocking unrelated work.
Snapshots carry directory-incarnation objects so a reused slot name cannot validate an old snapshot.

The directory ring uses `s00` through the configured last hexadecimal slot. New directories become usable
only after the journal root has been fsynced. One prepared directory and one creation operation may exist;
a timed-out waiter does not cancel that operation or create another worker. Directory retirement requires
no mapped identities, no in-flight pins, an empty listing, successful rmdir and a root fsync. Failures retain
the slot. Thus held records or cleanup failures eventually refuse NEW accounting identities, instead of
creating an unbounded sequence of directories. Retained epochs include creating/removing states.

The request-side index removes speculative filesystem probes/unlinks for nonexistent intent files.
Failed replacement before rename preserves the previous PRESENT record. After rename, a directory-fsync
failure leaves the new record indexed for replay. Quarantine-rename uncertainty retains the identity and
requires restart/reconciliation; it must not be reported as delivered.

## Configuration

All settings below have the `POINTSMAN_USAGE_JOURNAL_` environment prefix, are documented in
`docker/.env.example`, and are forwarded by the standard Docker Compose service.

| Suffix | Default | Meaning |
|---|---:|---|
| `EPOCH_IDENTITIES` | 1024 | Maximum cumulative new identities assigned to one epoch |
| `MAX_RETAINED_EPOCHS` | 32 | Ring directory limit, 2–256; every lifecycle state counts |
| `EPOCH_MAX_AGE_MS` | 60000 | Soft age rotation when another durable directory is ready |
| `EPOCH_CREATE_WAIT_MS` | 250 | Admission waiter deadline; not a filesystem I/O cancellation guarantee |
| `NAME_BUDGET_BYTES` | 268435456 | Startup ceiling for the configured namespace-memory estimate |

The startup estimate is `E × R × (3 + 2D) × 320`, with D equal to fallback attempts multiplied by the
largest retry count in the initialized retry registry (including its default). At D=10 this is 241,172,480
bytes (230 MiB). The coefficient is a Linux allocation estimate, **not a portable memory guarantee**.
Legacy files, quarantine, positive records, JVM, filesystem and other kernel memory still consume resources.
Changing provider retry configurations dynamically would require revalidating this estimate; the release
configuration uses the registry's startup instances. The configured limits are ignored when the journal is disabled.

The maintenance cadence is 200 ms; it affects cleanup latency, not the number of directories permitted.
Shutdown waits up to 10 s for the worker. If filesystem work or record leases remain active, shutdown refuses
to release ownership. The process must fully exit before a successor opens its volume.

## Bounded journal I/O

Every journal filesystem unit - a record's open, write, fsync, atomic rename and directory fsync; an unlink or
rename with its directory fsync; a quarantine; a replay read - holds one of `IO_CONCURRENCY` permits (default 16)
from its first filesystem call until the last one has returned or thrown. Nothing inside the unit changed: the
protocol, its ordering and its acknowledgement boundaries are the ones above. Units beyond the bound park in
arrival order (a fair queue, so replay is not starved) without holding a carrier thread or a descriptor. A wait
is never timed out and is not ended by an interrupt; a permit is never released while its unit can still mutate
the journal.

A NEW request identity - a request's first record, a cache hit's row, a pre-dispatch failure row - is refused
while `IO_ADMISSION_WAITING` units (default 64) are already waiting: 503 `accounting_unavailable`, counted as
`admission_refused{reason="io_saturated"}`, decided under the index lock before any file, index entry or epoch
admission exists, and before any provider send. This is the same boundary `journal-max-entries` refuses at.
Settlements, dispatch records, deletions and replay are never refused; they wait. A request that settles without a
provider send (a cache hit, a coalesced delivery) first secures its journal identity with a request intent, before the
hit is announced and before anything settles: a refusal there is a clean 503 whose reservation is released, never a
settled admission whose record could not land. This costs a cache hit one more record and one more unlink.

**A clean journal refusal has no usage-ledger row, by design** (28 September, follow-up 3). When a request is refused
at journal admission and holds no provider obligation of its own - nothing sent upstream, nothing settled; a direct
request refused at its first record, a refused cache hit, a coalesced follower whose delivery was refused, a stream
refused before its provider stream started - the gateway does NOT attempt its optional failure row. That row would be
another new identity: usually refused again, but when a place had just freed, admitted and then left waiting for a
stalled filesystem permit, holding the 503 (or the stream's settlement) until storage recovered. The client's response,
the reservation release, the concurrency release, `X-Pointsman-Request-ID` and the metrics are unchanged, and a
coalesced follower refused while settling an output-policy block keeps its 400. The refusal is still accountable per
request: the response id joins the RELEASED reservation rows, with no dispatch and no charge. Ordinary journal I/O
failures, partially written records, upstream bills and already-owed settlements keep their failure rows and their
existing error handling.

What the two numbers bound, and what they do not (corrected 28 September after review finding F3): they bound journal
filesystem UNITS - at most `IO_CONCURRENCY` in a filesystem call, and new identities refused while `IO_ADMISSION_WAITING`
units hold or wait for a queue place. They do not bound requests. A new identity that needs an epoch to be created waits
for that creation BEFORE the admission point, so those waiters are not counted as queued; their wait is bounded in time
by `EPOCH_CREATE_WAIT_MS` (refused `epoch_create_timeout`), not in number (pinned by
`JournalIoBoundTest.callersWaitingForEpochCreationAreOutsideTheIoAdmissionCount`). Units of identities already
admitted - settlements, dispatch records, deletions - join the queue unconditionally, so the queue itself can exceed
`IO_ADMISSION_WAITING`; their number is bounded by `journal-max-entries`, not by these settings. The request-level bound
is a separate control at ingress: `pointsman.intake.max-in-flight` (default 256) sheds `/v1` requests with 503
`overloaded`. It bounds concurrent HTTP request lifecycles; work that outlives one - a stream's settlement continuing
after the client timed out or disconnected - is not counted by it (corrected 28 September, follow-up 2). An earlier revision of this page said the bound on blocked requests was the admission bound plus the
concurrency plus requests already past admission; that was not a proven bound and is withdrawn.

| Suffix | Default | Meaning |
|---|---:|---|
| `IO_CONCURRENCY` | 16 | Journal filesystem units running at once, 1-256; about two descriptors per unit. It limits how many journal units block in the kernel at once; it does not bound the JDK carrier pool, which other blocking work also grows and which keeps compensating carriers after a burst |
| `IO_ADMISSION_WAITING` | 64 | Waiting units at which new identities are refused, 1-100000 |

**The v1 release profile sets `IO_ADMISSION_WAITING` to 32** (`docker/docker-compose.v1.yml`, 30 September 2026);
the gateway default stays 64 and `IO_CONCURRENCY` stays 16. A smaller depth refuses new identities sooner while
journal storage is slow: fewer requests wait behind a stall, holding sockets and descriptors, and more are turned
away quickly with 503 `accounting_unavailable`. One slow-storage diagnostic per depth on the same snapshot (50 ms of added write latency for 60 s at
50 RPS; 30 September, runs l7bjr-2 and l7bjr-3) observed, at 64 then 32: descriptor rise +71 then +39 against the
resource policy's 64; journal queue plateau 64 then 32; refusals 2,685 then 2,706; successful requests during the
stall 313 then 291, with their p99 latency 18.2 s then 11.5 s. Every refusal was clean in both runs: no ledger row,
no provider send, reservation released. These are single observations, not a performance guarantee: a stall still
degrades service. Pooled healthy-phase latency was similar in the two runs, which does not establish unchanged
tolerance of healthy bursts; that is not separately measured. The Q=32 v1 profile
subsequently passed the final 12-hour and 24-hour qualification on the release
branch ([launch status](../launch-status.md)). That result applies to the tested
profile and source; it does not change the gateway library default of 64 or imply
that the release branch has been merged or published.

Epoch creation and removal (one maintenance thread), replay's directory listing and per-record `stat` (one thread)
and the quarantine gauge are not gated. Each runs on one thread, so each adds at most one ungated unit, and gating epoch
creation would put it behind the saturated queue that admissions are waiting on. (An earlier revision said gating could
deadlock; it could not - an admission waits for creation before it reserves a place and holds no permit while it
waits, and a permit holder never waits for an epoch - so the reason is latency, not a lock cycle.) Under storage
that stays slow, the bound turns accumulation into explicit refusals; it does not make slow storage fast. Group
commit is not implemented.

## Upgrade, corruption and downgrade

Use one durable volume per replica. Stop the old owner before starting this candidate. Root-level legacy
records remain readable and replayable; new identities use epochs. Existing legacy identities settle in
place. No bulk flat-layout conversion occurs. Boot plans recovery before deleting any competing record.
A valid settled record supersedes its intent only after durability validation. Identical settlements are
deduplicated. Conflicting bytes, malformed competing settlements or an identity split between surviving
directories refuse startup with the originals unchanged. This deliberately replaces the earlier proposal
to quarantine conflicts and continue; silently releasing that accounting is unsafe.

Malformed standalone replay records move intact to `q/` with collision-resistant names. Quarantine is
never automatically erased. Keep the volume and reconcile it against the ledger and reservation manifest.
A zero pending gauge only means no replayable records; it does not resolve quarantine. Unknown files and
unreadable inventories must not be interpreted as an empty journal.

Held settlement records (EVIDENCE_HELD: a restored database lost their rows) stay in their epoch, retried every
minute, counted by `gateway_usage_journal_held` and alerted by BudgetEvidenceHeld, until an attestation includes them
and an operator archives them (`POST /admin/budget/held/{event_id}/archive`; `docs/operating-notes.md`). An archived
record moves intact to `a/` as `<event>.<sha256>.held.json`: never replayed, never deleted by the gateway, and its
epoch slot is released. The gateway and `journal-records.py` (selector `archived`) accept `a/`; a drain refuses it
like quarantine. The archive is still read (read-only) as recovery evidence after a restore to before the attestation
that included it (`docs/operating-notes.md`), so keep it on the volume while any restorable backup predates that
attestation; move it to the incident record before a downgrade only after that, since an older reader refuses the
unknown directory.

Downgrading to a root-only reader is safe only after stopping the gateway and verifying a drained volume:

```bash
bash load-test/journal-drain-check.sh /absolute/path/to/stopped-journal
```

This uses a nonblocking POSIX record lock compatible with Java FileChannel (not `flock`). It refuses a live
owner, missing lock, symlink, unknown entry, temporary record, carried reservation, quarantine or archived held
evidence.
Keep the gateway stopped between this check and the downgrade. Empty known epoch directories can remain.
If any obligation remains, use the newer reader to reconcile/drain it; do not flatten or delete the volume.

## Observe and investigate

- `gateway_usage_journal_epochs{state}` and `gateway_usage_journal_retained_limit`: capacity and lifecycle.
- `gateway_usage_journal_admission_refused_total{reason}`: capacity, exhausted ring, creation failure/timeout.
- `gateway_usage_journal_epoch_removals_total` / `epoch_removal_failures_total{reason}`: reclamation progress.
- `gateway_usage_journal_index_repairs_total{kind}`: adopted or vanished externally observed records.
- `gateway_usage_journal_quarantine_records`: unresolved evidence; negative means inventory unavailable.
- `gateway_usage_journal_io_active`, `_io_queued`, `_io_permits`: permits in use, units waiting, the bound.
- `gateway_usage_journal_admission_duration_seconds{outcome,reason}`: how long a NEW identity's admission decision took
  (the index lock and any wait for epoch creation), admitted or refused. Diagnostic, fixed buckets.
- `gateway_journal_refusal_stage_seconds{stage,path,outcome}`: where a request refused at journal admission spent its
  time - `to_refusal` (receipt to the refusal surfacing), `abandon` (releasing its admission), `failure_row` (its
  failure row; `outcome` is `skipped` for a clean journal refusal - the row is intentionally not attempted - and
  written/refused/failed where one was attempted) and `total`. Refusals slower than 1 s
  are also sampled to the log at most once a second, with the `X-Pointsman-Request-ID` value on the line, never as a
  label.
- `gateway_usage_journal_io_wait_seconds` and `gateway_usage_journal_io_duration_seconds{op}` (`record`, `delete`,
  `move`, `quarantine`, `replay_read`): time waiting for a permit and time holding one.
- `gateway_usage_journal_identities`: identities holding records or leases.
- `gateway_requests_accepted_outstanding` and `gateway_stream_settlements_in_flight`: accepted requests not yet
  settled, and settlements running. Both are observation gauges, not admission caps: nothing refuses a request
  because of them.
- Existing pending, delivery, replay failure and held-settlement metrics remain relevant.

Prometheus rules warn when half the ring stays retained for ten minutes, warn on `io_saturated` refusals
(`JournalIoSaturated`: journal storage slower than the arrival rate), and alert on other non-capacity admission
refusals or quarantine. Inspect held reservations, delivery failures, the volume's permissions and free space.
Do not relieve pressure by deleting accounting evidence. A failed tmp write may retain a nonempty epoch
until boot recovery removes its incomplete temporary file; that consumes a bounded slot and must be investigated.

`load-test/journal-records.py` supports strict root/epoch inventory, selectors, checksums and the drain check.
Live counts are observations, not atomic accounting snapshots. Freeze or stop writers for evidence capture.
The reconciler reads both layouts and refuses unknown directories or hidden quarantine obligations.

## Quarantine and journal storage: monitoring and the operator procedure

Quarantine is never erased automatically. That is deliberate: a record the gateway cannot read is evidence, and
deleting it silently would turn an accounting question into an accounting loss. Its storage is therefore **indefinite
until an operator acts**, not bounded. Two signals cover it:

- `gateway_usage_journal_quarantine_records` and the critical alert **JournalQuarantineEvidence** (`!= 0`). This
  fires on any quarantined record, and also on `-1`, which means the inventory is unreadable.
- `gateway_usage_journal_volume_usable_bytes` and the critical alert **JournalVolumeLowSpace**. This fires below
  1 GiB usable for 5 minutes, or on `-1`, which means the file store is unreadable. A full volume refuses new request
  identities with 503 `accounting_unavailable`; this alert says so first.

To resolve quarantine, with the gateway stopped (or the volume mounted read-only elsewhere):

1. **Inventory:** `python3 load-test/journal-records.py <journal-root> paths --selector quarantine`.
2. **Manifest:** `python3 load-test/journal-records.py <journal-root> manifest | grep '  q/' > quarantine.sha256`.
   The `manifest` mode hashes every record with paths relative to the root, and quarantine lives under `q/`.
3. **Copy off the volume and verify the copy:** copy `q/` with its relative layout, then run
   `sha256sum -c quarantine.sha256` from the copy's root.
4. **Reconcile** each record against the usage ledger and the reservation manifest. A record that still describes
   unsettled usage is an accounting question, not a storage one.
5. **Remove** the verified, reconciled files by hand. Record what was removed, and where the verified copy lives.

`drain` refuses while quarantine evidence exists, so a non-zero quarantine can only reach zero through this
procedure. Never relieve journal-volume pressure by deleting accounting evidence: grow the volume instead.
