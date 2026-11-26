# Durable accounting: record the obligation before the call

Suppose a provider accepts a request, the connection closes and the gateway restarts before settlement. The client may have no answer, but the provider may have performed billable work. A design that writes its ledger only after returning a successful response cannot explain that case.

Pointsman makes the accounting obligation durable before provider dispatch, then settles the observed or estimated outcome. The journal, shared counters and database transaction have different jobs; none is a disposable response cache.

<div class="architecture-context">Engineering story · Durable intent before dispatch · Explicit recovery</div>

## Separate permission, obligation and evidence

Imagine a request reserves estimated spend, reaches a provider and loses its response. The reservation says capacity was held, but does not prove what the provider did. The attempt record identifies the physical call, but a missing reply may leave its outcome uncertain. The ledger records the eventual accounting treatment. Keeping these roles separate is how recovery avoids turning uncertainty into either free work or a duplicate charge.

<div class="architecture-figure" tabindex="0" role="region" aria-label="Scrollable architecture diagram">
<img src="accounting-storage-map.svg" alt="Accounting storage architecture: both replicas share counter Redis and PostgreSQL ledger/manifests, but each owns a private durable journal. Provider dispatch crosses an external boundary only after the required intent. Replay resolves accounting obligations without resending inference." loading="lazy" />
</div>

*Shared counters decide admission, journals retain obligations, and the database transaction records settlement. These stores are not interchangeable backups of one another.*

The journal sits beside the gateway because an in-memory callback can disappear with its process. But locality is also a limitation: a journal on the same failed disk is not an independent copy. Our supported recovery protocol and single-disk limits describe that boundary rather than treating any successful file write as proof of survival under every hardware failure.

## The old record cannot disappear before its replacement is durable

A recorded journal repair changed deletion ordering. Replacing an intent is not finished merely because a new filename is visible. The replacement must pass its durability boundary before the previous name is unlinked. Otherwise a crash can leave neither version recoverable under the filesystem's persistence ordering.

This is the engineering detail behind “durable accounting”: write, force, publication and directory persistence form a protocol. Optimizing its I/O count requires preserving that order. The development change deferred removal of the replaced intent until the replacement unit's directory force had completed; it did not substitute a background in-memory promise for a durable record.

<div class="architecture-figure" tabindex="0" role="region" aria-label="Scrollable architecture diagram">
<img src="accounting-crash-boundaries.svg" alt="Crash boundaries: before dispatch a request may be refused without provider work; after durable intent and dispatch a lost reply may leave UNKNOWN; after settlement commit a retry must deduplicate. A replacement record becomes durable before the old one is removed." loading="lazy" />
</div>

*A crash location changes what is known. Recovery reconciles from evidence; it does not infer non-delivery from a missing client response.*

### Replay accounting, not an uncertain provider call

The word replay can hide two very different actions. Reapplying an idempotent settlement from durable evidence completes an accounting obligation. Sending the inference request again can create a second provider obligation. Pointsman treats ambiguous upstream delivery explicitly and stops automatic resend for that outcome. Client SDK retry settings still matter because the application may initiate a new request after receiving the error.

<details><summary>Why restoring PostgreSQL is not a complete budget recovery</summary><p>A backup represents a particular point in the ledger's history. It does not automatically reconstruct lost counter state or establish every spend event after that point. The recovery boundary therefore fences affected budgeted traffic until the documented evidence and attestation requirements are met. Copying a database and clearing the journal to get a green health check would discard exactly the information recovery needs.</p></details>


### Watch the message order

The diagrams explain structure and decisions. Use this sequence to follow the exchanges between participants; its steps are a conceptual walkthrough rather than a trace of every execution mode.

<div data-pointsman-flow="durable-accounting"></div>

<span id="design-decisions"></span>

## Why a journal as well as a database

Shared counters make admission decisions quickly. PostgreSQL owns the durable ledger and reservation manifests. A replica-local journal preserves outstanding work across interruption so the gateway can reconcile obligations instead of depending on an in-memory callback finishing.

Durability includes the filesystem protocol, not just a successful write call: write and force the record, publish it with the required rename/directory durability, and only then cross the corresponding acknowledgement boundary. A replacement must be durable before the old record can be removed. Recovery must not infer completion from a partially written file.

This means disk latency is part of the request path. Removing a flush can make a benchmark faster while weakening the contract. We keep explicit I/O concurrency and waiting bounds so a slow store creates a visible admission problem instead of unlimited memory growth.

## Single writes, batching and group commit

There are several different optimizations in this system. They must not be described as one “batch push” switch.

| Mechanism | Current behavior | What it must not imply |
|---|---|---|
| Accounting intent | Durable before the relevant provider dispatch | Fire-and-forget billing |
| Related settlement changes | SQL charge inserts and reservation updates can be batched inside the request transaction | An unacknowledged in-memory cross-request buffer is durable |
| Journal file lifecycle | Ordered force, publish, replacement and removal boundaries | Rename alone proves persistence after power loss |
| Test provider recorder | A bounded writer can group record flushes before acknowledgements | The production accounting journal uses that recorder protocol |

During development, a simulator recorder held a shared lock while flushing individual arrival and completion records. Injected storage delay reproduced its queue buildup. Group commit improved that **test recorder** while retaining acknowledgement after flush. This was important for trustworthy tests, but it is not evidence that the gateway journal can skip its own protocol.

## Reservations, settlement and ambiguity

A reservation protects the available budget before work begins. Settlement reconciles it with the attempt's usage and terminal state. A failed synchronous request and a cancelled stream can have different charging rules; “no answer delivered” is not enough information to calculate cost.

An UNKNOWN dispatch is an explicit uncertainty, not proof of non-delivery. Automatic replay could pay for the same work twice. The gateway's ambiguous-send rule stops that replay, while the application still needs to consider its SDK's retry behavior. [Cancellation and billing guidance](../cancellation-and-billing.md) explains the supported outcomes.

Idempotent settlement matters as much as retry prevention. Replaying a durable obligation must not append the same charge twice. The database transaction binds related ledger and reservation changes so a completed settlement has a coherent durable result.

## Recovery across two replicas

Each replica owns its journal path. Epoch and lease rules distinguish current ownership from records left by a previous process. Slot reuse and retirement require their own evidence; deleting a directory because its process is gone is not a recovery algorithm.

Corrupt or unverifiable records need an explicit recovery path. Restoring only PostgreSQL also does not reconstruct every counter-store assumption. The documented restore boundary includes budget attestation before new capped traffic. These are operational requirements, not tasks a cache warm-up can repair. [Journal epochs](../operations/journal-epochs.md) · [Recovery operations](../operating-notes.md)

## What our tests establish

Development tests exercised counter and database stalls, clean pre-dispatch refusals, late commits and reservation release. The current two-replica healthy 24-hour run then reconciled 3,677,111 attempts with zero UNKNOWN outcomes, zero violations and zero unexplained outcomes.

That result does not prove arbitrary power-loss durability, multi-region recovery or a two-replica storage-fault matrix. The single-disk limitation remains important: a sufficiently long shared storage stall can prevent both new admission and progress on existing obligations. [Qualification scope](../performance.md) · [Known limitations](../limitations.md)

## Inspect recovery evidence before changing state

### Pointsman read-only starting point

For an existing budget-trust tag, an authorized administrator can read its evidence. The tag comes from the affected deployment's recovery workflow; do not guess or create one merely to make a failing request proceed.

```bash
curl --fail-with-body -sS \
  -u "$POINTSMAN_ADMIN_USERNAME:$POINTSMAN_ADMIN_PASSWORD" \
  "$POINTSMAN_URL/admin/budget/trust/$TAG/evidence"
```

Use the [recovery operations](../operating-notes.md) and [journal epoch guide](../operations/journal-epochs.md) to interpret it. This read does not attest a balance, resolve an ambiguous provider call or authorize deleting retained journal evidence. Pair it with the specific request and attempt records rather than equating “no pending queue” with a complete financial proof.

### Design exercise for your own accounting path

For every acknowledgement, write down what survives if the process dies immediately afterward. Keep the external side effect and its local durable record on the same timeline. The following table is a review worksheet, not an alternative Pointsman recovery procedure.

| Interruption | Question the design must answer |
|---|---|
| Reservation acquired; dispatch not begun | How is unused capacity released without inventing provider usage? |
| Intent durable; provider reply absent | What evidence distinguishes no-send from unknown delivery? |
| Settlement committed; acknowledgement lost | Which identity prevents a second charge? |
| New journal record written; old record still present | Which durable version wins, and when may the old one disappear? |
| Counter store restored from an older state | What prevents admission against an unjustifiably low balance? |

A successful normal request exercises only one route through this table. Process faults, database stalls and shared storage failure need separate observations. The healthy two-replica qualification is valuable evidence for its workload, but does not replace those distinct fault contracts.


## What we plan to improve

We want recovery tools to make pending obligations, ownership and restore prerequisites easier to inspect. Further fault coverage should distinguish a slow disk, a blocked database, process death and loss of the host itself. Any future group-commit optimization for production accounting would need a new acknowledgement protocol and failure tests; the test recorder's success is not a substitute.
