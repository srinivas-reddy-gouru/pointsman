# Rate limiting, budgets and settlement design

Imagine two gateway replicas accepting requests for the same team. If each keeps an independent “100 requests remaining” counter, adding a replica can double the allowance. If both check a balance and subtract later, concurrent requests can spend the same money. We need shared decisions before provider work begins.

Pointsman separates three constraints: the work one process can hold, the traffic a caller may send over time, and the money that caller may spend. They require different mechanisms.

<div class="architecture-context">Engineering story · v1 implementation · Future work is labelled separately</div>

## Place the controls before choosing a bigger number

Suppose traffic rises and callers start seeing refusals. “Increase the rate limit” sounds reasonable until we ask which boundary refused them. The request may have exhausted a team's allowance, filled a replica's intake, or reached a budget that cannot be verified. Each calls for a different response. Raising a business quota does not make a slow disk faster, and raising the intake ceiling does not create more team budget.

<div class="architecture-figure" tabindex="0" role="region" aria-label="Scrollable architecture diagram">
<img src="admission-boundaries.svg" alt="Admission architecture: each replica has its own capacity gate; both resolve applicable scopes and use shared rate and budget counters. Attempt-dependent checks precede provider dispatch, while durable settlement reconciles reservations." loading="lazy" />
</div>

*The top limits protect processes. The shared controls enforce caller policy. They are related by a request lifecycle, not by one global concurrency number.*

### Walk a token bucket through a burst

Take a hypothetical request rule with capacity 60 and a one-minute refill window. Begin with a full bucket. A burst of 60 consumes it; if there is no other traffic, five seconds restore five units. The capacity clips the refill, so waiting an hour does not accumulate 3,600 burst credits. Redis evaluates refill and consumption atomically for the bucket key, so two replicas cannot both consume the same last unit from that operation.

<div class="architecture-figure" tabindex="0" role="region" aria-label="Scrollable architecture diagram">
<img src="token-bucket-timeline.svg" alt="Token bucket example: 60 units initially, a burst consumes 60, five seconds refill five, a request consumes one, and the bucket never exceeds capacity 60. A separate budget reserve holds money until outcome settlement rather than refilling continuously." loading="lazy" />
</div>

*The numbers illustrate the algorithm, not a recommended production limit. One bucket unit can represent a request; model tokens are a different accounting quantity.*

A fixed window answers a different question: how many requests landed within a named interval? Requests on either side of the boundary can produce a burst. A weighted sliding-window strategy smooths that boundary using recent counts. Pointsman exposes these alternatives because a caller's contract may favor a calendar window over a refill model; switching strategies changes the meaning of the allowance.

### A reservation is a promise to account for work

For money, imagine a balance of ten illustrative units and two simultaneous requests each estimated to cost seven. If each reads ten and subtracts after completion, both can start. Reserving first makes the outstanding obligation visible before the second decision. After a request costs four, only its unused three units are released; the actual charge remains.

That example explains why the gateway separates admission from settlement, but it does not make every store operation one fleet-wide transaction. Counter groups have atomicity boundaries; partial progress across groups needs explicit release and recovery. Budget uncertainty is therefore an enforcement condition, not permission to assume an empty ledger means zero spend.

<details><summary>Why queue length is not throughput</summary><p>For a stable workload, average in-flight work is approximately arrival rate multiplied by average residence time. Fifty requests per second taking two seconds occupy about one hundred places on average; taking six seconds occupies about three hundred. This arithmetic is illustrative, ignores bursts and tails, and does not qualify a hardware limit. It explains why a dependency slowdown can saturate an unchanged gateway without a rise in arrivals.</p></details>


### Watch the message order

The diagrams explain structure and decisions. Use this sequence to follow the exchanges between participants; its steps are a conceptual walkthrough rather than a trace of every execution mode.

<div data-pointsman-flow="rate-limiting"></div>

<span id="design-decisions"></span>

## Why token bucket for traffic, reservations for money

A token bucket refills gradually and permits a bounded burst. That is a useful default for request and token rates: an otherwise quiet caller can send a short burst without waiting for a calendar boundary. A fixed window is simpler but admits a boundary burst; the sliding-window option approximates recent traffic using weighted windows. These are explicit strategy choices, not cache eviction policies.

The default rate strategy performs refill and consumption in a Redis Lua operation. Replicas consult the shared counter instead of multiplying a local allowance. Atomicity belongs to the operation's key/slot boundary; it is not an unlimited transaction across unrelated tenants or regions.

Money behaves differently. A monthly budget must not refill merely because a few seconds passed. Budget rules use cumulative window reservations. Reserve an estimate, bind the provider attempt, then reconcile to its outcome. Refunds restore the unused reservation; they are not permission to forget that a request consumed rate capacity.

### Local capacity is a separate admission decision

The qualified intake ceiling of 384 is **per gateway replica**, not a fleet-wide rate limit and not a universal hardware recommendation. Waiters and journal I/O slots are also bounded. Increasing them can turn a quick refusal into a longer queue; it does not create disk or provider capacity.

### Why we do not use independent regional counters

Shared Redis gives the supported deployment one admission authority. Independent regional buckets could each work correctly while exceeding a global budget together. A multi-region design needs explicit budget allocation or a common consistency protocol, including a policy for partitions. v1 makes no active-active global-budget claim.

## What is being limited

| Resource | Purpose | Terminal treatment |
|---|---|---|
| Requests | Bound arrival rate | A request count is not an unused token reservation to refund |
| Tokens | Bound estimated prompt and completion demand | Reconcile the applicable estimate with terminal usage |
| Spend | Bound configured cost caps | Preserve incurred spend and release only unused reservation |
| Concurrency | Bound simultaneous work | Release acquired permits on success, refusal, failure and cancellation |
| Session controls | Apply a caller session's scoped rule or halt | Resolve with the request identity; a session label is not authentication |

Rules compose along the resolved scope path, with applicable platform ceilings and qualifiers. Independent rules remain independent counters; a loose child does not erase a parent's cap. Admission uses configured estimation/tokenizer behavior and registry prices. A cost estimate is a control input, not a provider invoice.

## Two moments of admission

**Request admission** resolves identity, allowed model or group, capabilities, context and output limits, then reserves everything knowable before the exact attempt. The engine can warn, throttle, degrade, block or halt a session. Throttling has a bounded hold and recheck. Degradation re-enters model resolution and admission, so a cheaper substitute cannot bypass the allow set or its own limits.

**Attempt admission** checks model-dependent rules for group members and fallback hops that the first moment could not cover. The originally admitted concrete model is not reserved twice. An unaffordable fallback is refused rather than treated as already paid for.

## Atomicity and its boundary

Redis Lua operations reserve a counter group atomically. Platform and tenant counters can occupy different hash-tag groups; this is not a distributed transaction over all groups. Platform reservation happens first, and a later refusal must release what was already acquired. Lost releases or counter state require the documented recovery procedures, not an assumption of global atomicity.

The usage ledger, durable reservation records and optional local usage journal serve different purposes. In the qualified profile, journal admission and durable handoff protect terminal accounting under the configured finite bounds. A full or unavailable journal may refuse new obligations. The durable delivery path records what must be replayed; it is not an unbounded queue or a guarantee across arbitrary disk loss.

## Settlement and cancellation

A request may have several physical provider attempts. Each attempt's usage and serving identity must remain attributable, including when fallback succeeds after an earlier failure. Terminal lifecycle guards avoid applying the same settlement twice. Complete, interrupted, cancelled and rejected outcomes remain distinct.

Unused reservations and concurrency permits are released. Provider work already incurred is not erased because an output guardrail blocked delivery or a client disconnected. Missing provider usage may require estimation and uncertainty disclosure; an absent success response does not prove zero provider charge.

## Reducing settlement round trips

The gateway batches charge inserts and reservation-state updates,
and verifies all charged amounts with one query. Admission transitions update the
selected reservation IDs together. An unused read during prepare is removed.
These changes reduce database exchanges; they do not defer acknowledgement to an
in-memory queue or remove persistence work.

Settlement still locks the reservation rows and budget-trust row, validates every
sibling, and commits the ledger row, charges and settled states in one database
transaction. A conflicting charge or missing sibling aborts the transaction.
Replay retains the original evidence sequence and deferred-operation identity;
it cannot apply a charge twice. Journal file fsync, atomic rename, directory fsync
and durable deletion ordering remain unchanged. The benchmark also verifies
PostgreSQL `fsync`, `synchronous_commit` and `full_page_writes` remain enabled.

See the [current qualification scope](../performance.md) for the measured workload and limits.

## Failure policy

| Failure | Intended behavior |
|---|---|
| Rate/token counter operation fails | Some non-spend controls fail open and are observable; inspect the configured control |
| Enforcing spend cap cannot be verified | Default `deny` refuses with `budget_unverifiable`; unknown applicability also refuses |
| Explicit ledger-fallback mode | Bounded fallback reads only where the oracle can answer; it is not universal Redis replacement |
| Applicable budget exhausted | Budget denial; distinguish it from a transient rate/concurrency 429 |
| Counter state lost | Follow counter-loss recovery and independent spend attestation; a database backup alone cannot prove lost spend |
| Terminal store/journal pressure | Apply the configured bounded admission/delivery behavior; do not silently widen limits |

## Why these tradeoffs

Reservations can conservatively reduce available capacity while work is in flight, but protect against concurrent overspend. Redis gives a low-latency atomic primitive, while durable accounting provides recovery evidence. Failing closed on unverifiable spend prioritizes an owner's financial boundary; allowing selected non-spend controls to degrade favors availability. These choices must be visible to operators.

Implementation anchors: `pipeline/RequestAdmission`, `ratelimit/LimitRuleEngine`, `RequestBudgetGate`, `core/limit/LimitResolver`, counter Lua scripts, and the usage journal/recording components. See [gateway controls](../gateway-controls.md), [journal recovery](../operations/journal-epochs.md), [operating notes](../operating-notes.md) and [operational limits](../reference/operational-limits.md).

## What changed during development

Group-budget testing exposed two important cases: a session halt could be lost during a rate-limited choice, and a redirect into a mixed-price group could reject a request that could afford a cheaper member. We added regression cases around those transitions rather than treating a group's most expensive member as its only possible choice.

The release qualification then checked actual attempts, charges and shared reservations through two replicas. At 50 requests per second in total, all 3,677,111 provider attempts had receipts and reconciliation had zero violations or unexplained outcomes. That proves the exercised workload, not arbitrary overload or cross-region races. [Measured scope](../performance.md)

## Measure the binding limit in a disposable environment

### Pointsman exercise

Begin with the qualified profile and mock providers. Keep the effective intake, waiter and journal settings recorded. Run a fixed workload first; then lengthen the mock provider response while leaving the arrival rate unchanged. Compare active work, refusal reasons, queue age and durable-accounting latency. Do not relax durability to make the graph look better.

For business rules, use the [key and budget walkthrough](../how-to/issue-keys-and-set-budgets.md) to create a small test budget. A rule payload has a specific meaning: this example is a monthly cost cap, not a request token bucket. It is a request body for that guide's administrative API, not a complete configuration file.

```json
{
  "amount": "cost",
  "budget": 25,
  "window": {
    "kind": "calendar", "count": 1, "unit": "month",
    "anchor_zone": "UTC", "anchor_reset_time": "00:00", "anchor_day": 1
  },
  "action": "block"
}
```

Keep expected refusals in the result. A capped request should have the correct reason and no unauthorized provider work; a client timeout alone cannot establish that. When testing two replicas, inspect the shared allowance and each replica's local pressure separately.

### Reusable token-bucket sketch

This pseudocode omits storage and recovery details. In a real shared limiter, the read, refill and consumption must execute atomically within the chosen counter boundary.

```text
elapsed = max(0, now - last_refill)
available = min(capacity, available + elapsed * refill_rate)
if available < requested_units:
    refuse_or_apply_configured_action()
else:
    available -= requested_units
persist(available, now)
```

Test the last unit with concurrent callers, a full bucket after idle time, clock behavior, and the chosen store-failure policy. Then test reservations separately: a bucket test does not prove a financial cap under lost acknowledgements or restore.


## What we plan to improve

Capacity guidance should connect arrival rate, provider duration, active requests, queue age and journal pressure. We plan to make the binding limiter easier to explain in the dashboard, so an operator can distinguish a team quota from a saturated replica. Regional budget allocation and broader fault testing remain future work; durability and refusal rules must survive any throughput optimization.
