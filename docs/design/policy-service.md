# Policy service design

Learning has a different failure contract from billing. Losing a learning observation can slow adaptation; losing the record of an incurred charge can make accounting incorrect. We keep those paths separate rather than using one queue with one vague promise of “reliability.”

The Python policy service receives reward events, persists learning state and publishes parameters. The gateway keeps choosing from local parameters while this loop catches up.

<div class="architecture-context">Engineering story · v1 implementation · Future work is labelled separately</div>

## Locate the learner outside the ordinary selection path

A gateway can return an answer before a learning event arrives, and can keep routing while the learner is temporarily unavailable. That is intentional. The decision uses a local snapshot; the reporter and polling loop move information between processes afterward. The architecture trades immediate agreement on the newest posterior for independence from a synchronous learning RPC on every choice.

<div class="architecture-figure" tabindex="0" role="region" aria-label="Scrollable architecture diagram">
<img src="learner-components.svg" alt="Learner architecture: gateway A and B each own a reporter and local snapshot. One private Python worker validates events and uses one SQLite transaction for identity, posterior and version before publishing memory. Parameter polling returns snapshots." loading="lazy" />
</div>

*Two reporters do not imply two independent learner writers. The optional context-processing endpoint is a separate request-path dependency for configurations that use it.*

### A lost reply must not become a second lesson

Imagine the learner commits an outcome and its HTTP reply disappears. The reporter cannot tell whether the event was applied. If it retries with a new identity, the same answer can train the model twice. If it reuses the identity but the learner forgot its event history, the same problem returns after restart or compaction.

The event identity therefore belongs in the same persistence boundary as the learning update. Pointsman records the identity, payload relationship, affected state and version together, then publishes the new in-memory state. A matching retry receives the recorded acknowledgement; a different payload under the same identity is a conflict rather than a second observation.

<div class="architecture-figure" tabindex="0" role="region" aria-label="Scrollable architecture diagram">
<img src="learner-event-states.svg" alt="Event decision graph: validate time and retained history; find matching identity; matching payload returns prior acknowledgement, conflicting payload refuses, and a new valid event commits identity plus state plus version before memory publication." loading="lazy" />
</div>

*The graph explains replay decisions, not HTTP retry timing. A newer supported revision has replacement semantics; it is not another independent vote.*

## The transaction repair behind this ordering

The store's recorded development history describes an earlier split: each writer opened its own connection. A reward touching two learning representations could commit one and fail before the other, with memory already ahead. The repair passes one transaction connection through related writes and publishes memory only after the shared commit.

This is why “we use SQLite” is not a sufficient architectural explanation. The useful boundary is what commits together and what remains unchanged on failure. One worker also owns the in-memory registries; adding HTTP workers without a corresponding coherence protocol would undermine that boundary even if every worker used the same database file.

<details><summary>Why history cannot simply evict the oldest event on every overflow</summary><p>Deduplication requires remembering which operations have already happened. If an identity is deleted while a valid retry can still arrive, an old observation can look new. The retained-history watermark is committed with compaction, and events outside the supported window are refused. Capacity is therefore tied to feedback validity and retry horizons, not just a preferred database size.</p></details>


### Watch the message order

The diagrams explain structure and decisions. Use this sequence to follow the exchanges between participants; its steps are a conceptual walkthrough rather than a trace of every execution mode.

<div data-pointsman-flow="policy-service"></div>

<span id="design-decisions"></span>

## Why individual asynchronous events and a single writer

The gateway uses a bounded reward queue and a worker that sends individual events with bounded retries. It does not synchronously wait for the learner on each selection, and it does not send an unbounded batch of every request at shutdown. Overflow or exhausted retries can lose an observation; metrics expose the gap.

At the learner, an event identity, its posterior update and its version commit together in SQLite. Memory is published after commit. This order matters if the response is lost: retrying the same event must return its existing acknowledgement rather than train twice. A conflicting payload under the same identity is refused. A supported late revision replaces its prior contribution.

SQLite plus one service worker makes the persistence boundary explicit and avoids pretending that independent in-memory registries stay coherent. Multiple gateway replicas can report to that worker. Simply starting more learner workers would not create a safe highly available learner.

### Batch transport would not remove the transaction question

Batching may reduce HTTP overhead, but every included event still needs identity, conflict handling, revision semantics and a result that survives a lost reply. A durable outbox would improve delivery but add storage, replay and lifecycle work. Neither is a shipped guarantee of the current bounded reporter.

## The learning loop

1. The gateway records the decision context and actual outcome. Eligible completion, failure or late quality signals become reward events.
2. A bounded reporter sends events asynchronously. Retries preserve event identity and payload; exhausted delivery is counted rather than hidden.
3. The learner validates the payload, learning semantics, composition and retained-history boundary.
4. It computes a proposed transition and commits the event record, affected learner state and version together in SQLite.
5. Only after commit does in-memory state move. A failed write must not leave a new posterior visible only in memory.
6. The gateway periodically polls `/policy/parameters` and uses its local snapshot for later decisions.

The separation protects request latency from synchronous learner work. It also means feedback is eventually reflected in routing: a gateway acknowledgement, an enqueued reward and an applied learner update are different events.

## Event identity and revisions

An event identity includes `decision_id`, `signal_kind` and `revision`. A matching retry returns the prior acknowledgement without applying the event twice. Reusing the identity with a different payload is a conflict. Supported newer revisions replace the contribution of the prior revision instead of counting both as independent evidence.

The learner retains the evidence needed to make these decisions. History compaction has a committed time boundary; an event outside retained history is refused rather than replayed as new. Storage-capacity exhaustion also produces a typed refusal instead of silently evicting deduplication identities that are still needed.

## Publicly described, privately reachable endpoints

| Endpoint | Purpose |
|---|---|
| `GET /health` | Process health |
| `GET /policy/parameters` | Published versioned learner state |
| `POST /policy/reward` | Attributed event ingestion and acknowledgement |
| `GET /policy/receipts` | Applied, duplicate, stale and conflicting event observations |
| `GET /policy/history` | Retained-history budget and maintenance state |
| `POST /policy/seed` | Explicit operator-controlled prior seeding |
| `POST /context/process` | Optional cache-context processing, separate from routing selection |

The retained `/policy/decide` API is not the gateway's normal selection path. The optional context endpoint can be on the request path for selected cache modes; saying “background learner” must not hide that separate dependency.

The service has no application authentication boundary of its own in this deployment. Keep it on the private service network; its port is not published by the base Compose file. Anyone able to reach mutation endpoints could affect learned state. Do not expose it at `pointsman.dev` or alongside the public documentation.

## Persistence and recovery

SQLite persists posteriors, applicable LinTS state, reward events and the version counter. One worker owns the in-memory registries; startup refuses an incompatible multiple-worker configuration. Scaling HTTP workers is not a supported way to scale the learner.

A missing/empty volume starts from priors with a warning. A store that fails its integrity/readability checks refuses startup and is preserved. A healthy restart loads persisted state. Restoring an older or empty store may publish a lower version; gateways adopt the authoritative snapshot and record the regression rather than indefinitely training one state while sampling another.

Keep the history window compatible with the gateway's feedback validity, retry horizon and clock allowance. A shorter window is not merely a disk-space optimization; it changes which events can still be applied safely.

## Failure behavior and tradeoffs

| Condition | Result |
|---|---|
| Learner unavailable | Gateway continues with a last snapshot or priors as applicable; learning delivery/poll failures are observable |
| Same event retried | Original acknowledgement, no extra training |
| Same event identity, changed payload | Conflict refusal |
| History expired or invalid time | Typed refusal; no reconstruction from missing history |
| SQLite unavailable/full | No committed state transition; bounded reporter retry/drop behavior applies |
| Valid quality revision | Recompose using the recorded decision semantics; do not mix incompatible reward definitions |

This design favors attributable, replay-safe learning over accepting every signal. It cannot correct biased labels, establish causality from observational traffic or guarantee a business outcome. Changes to objectives, rubrics and model identity require explicit policy/evidence handling.

Implementation anchors: `policy_service/main.py`, `schemas.py`, `bandits/thompson_registry.py`, `bandits/store.py`, `bandits/ts2.py`; gateway `RewardReporter`, `PolicyClient` and `BanditParametersRegistry`. See [learning-history operations](../operations/learning-history.md), [adaptive routing](adaptive-routing.md) and [deployment](../how-to/deploy.md).

## What we worked on

The store implementation brings learning updates into one transaction rather than letting related posterior updates commit separately while memory runs ahead. Gateway provenance distinguishes learned snapshots, priors and fallback. Restore handling permits a lower authoritative learner version and records the regression instead of silently keeping a newer-looking stale snapshot.

Our two-replica checks also separated each gateway's served traffic from fleet totals. This made learning verification match the architecture: two reporters, one learning service, and local snapshots that need not refresh at the same instant. [Learning history and recovery](../operations/learning-history.md)

## Inspect delivery and application separately

### Pointsman read-only checks

From an authorized private service-network context, use the learner's existing reachable URL. Do not publish the learner's port to make these checks convenient: it does not provide its own application authentication boundary in this profile.

```bash
curl --fail-with-body -sS "$POLICY_SERVICE_URL/health"
curl --fail-with-body -sS "$POLICY_SERVICE_URL/policy/parameters"
curl --fail-with-body -sS "$POLICY_SERVICE_URL/policy/history"
```

Health establishes that the process answers. Parameters show the published state; history explains the retention boundary. None alone proves that a particular reward was applied. Correlate the gateway's reporter observations with the learner's receipts and version changes, using the [learning-history runbook](../operations/learning-history.md) for supported fields and maintenance behavior.

### Reusable transactional pattern

This pseudocode describes the persistence principle, not an executable Pointsman API:

```text
validate_event_semantics_and_history(event)
begin_transaction()
existing = lookup_event_identity(event.identity)
if existing:
    require_matching_payload(existing, event)
    return_existing_ack_without_new_training()
else:
    proposed = compute_transition(current_state, event)
    write_event_state_and_version_together(event, proposed)
commit_transaction()
publish_committed_state_to_memory()
```

A complete implementation must close or roll back the transaction on every branch and distinguish a valid revision from a duplicate. Test a lost reply after commit, a database error before commit, restart, a changed payload under the same identity and a retry after the retention boundary. The observable contract is more useful than promising exactly-once delivery from a queue that can drop events.


## What we plan to improve

Proposed work includes clearer delivery-versus-application counters and an evaluated durable outbox for operators who need stronger feedback retention. Learner high availability needs a shared-state and versioning design before adding workers. These are future options; v1's learning reports remain bounded and best effort, unlike its durable accounting records.
