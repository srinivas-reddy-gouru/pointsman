# Architecture and request lifecycle

An AI gateway can look like a thin HTTP proxy until a request is cancelled, a provider stops replying, or two replicas try to spend the same remaining budget. Those cases explain much of Pointsman's architecture. The fast path matters, but the record of what happened must remain explainable when the fast path breaks.

This series tells the engineering story behind v1: the constraints, the mechanisms we chose, what we learned while building and qualifying them, and the improvements we want to pursue. Implementation describes current behavior; qualification describes a measured workload; future work is explicitly labelled.

<div class="architecture-context">Engineering story · v1 implementation · Two replicas, one qualified host</div>

## A system map before the first request

Think of an application asking for a streamed summary on behalf of a support team. The application knows the task, but it should not have to hold the provider's master credential, implement every provider protocol, or reconstruct spend after a failed connection. Those responsibilities sit behind the gateway boundary. The gateway still cannot make a provider instantaneous or infer that an unanswered call did no work.

<div class="architecture-figure" tabindex="0" role="region" aria-label="Scrollable architecture diagram">
<img src="gateway-system-map.svg" alt="System map: applications cross the release proxy into two gateway replicas. Gateways use shared identity and accounting stores, separate cache Redis and one learner; each retains a private journal. Providers are outside the gateway boundary." loading="lazy" />
</div>

*The solid request path ends at external providers. Shared authority, optional reuse and asynchronous learning are separate dependencies, not interchangeable boxes labelled storage.*

The control plane is where an operator edits identities, models and policies. The data plane is where an application request uses the resulting configuration. Both run through the Java gateway, but they answer different questions and use different authentication. The Python policy service is the learner; despite its name, it is not the authority for administrative grants or budgets.

### Four states that must not be confused

A request can be accepted into a process without being authorized to spend. It can be authorized without having reached a provider. A provider can do work without the client receiving a complete answer. Finally, an answer can be delivered while some background learning or cache insertion has not finished. If a dashboard compresses all of these into one green “success,” it becomes difficult to explain an outage or a bill.

The architecture keeps these boundaries explicit. Admission owns capacity and reservations; the attempt owns the provider interaction; settlement owns accounting evidence; optional cache and learning tasks have their own observations. A cache hit skips provider work, but still enters the request's delivery and settlement lifecycle.

<div class="architecture-figure" tabindex="0" role="region" aria-label="Scrollable architecture diagram">
<img src="gateway-failure-decisions.svg" alt="Failure classification: ask whether the failed dependency is required to establish authority or preserve accounting. Unverifiable enforcing spend refuses; optional cache and learning can degrade observably; uncertain provider delivery remains UNKNOWN and is not automatically resent." loading="lazy" />
</div>

*Read each lane as a different contract. This is not a universal catch-and-retry policy; the specific control configuration determines its behavior.*

<details><summary>Why one generic retry wrapper is insufficient</summary><p>Retrying a cache read is different from retrying a provider call or a money adjustment. A read may be expendable, a provider call may already have incurred cost, and a counter adjustment may have applied before its reply was lost. Recovery needs the operation's identity and semantics. The same HTTP timeout cannot safely determine all three decisions.</p></details>


### Watch the message order

The diagrams explain structure and decisions. Use this sequence to follow the exchanges between participants; its steps are a conceptual walkthrough rather than a trace of every execution mode.

<div data-pointsman-flow="overview"></div>

<span id="design-decisions"></span>

## Start with the system boundary

Applications send inference requests through the release proxy to a gateway replica. The gateway resolves identity, permissions, limits and routing; it owns the attempt and its settlement. Shared PostgreSQL stores durable business state. Redis counter state governs shared admission. Redis response caching is a separate optimization. The learner receives observations and supplies parameters without owning billing decisions.

This separation lets us assign different failure policies. An unavailable response cache can produce a miss. An unavailable authoritative budget cannot produce permission to spend. A missing learning update can delay adaptation; it cannot erase an incurred charge.

## Follow a request

Consider a team asking for a streamed answer from a model group. The virtual key resolves the team and its restrictions. Input policy can change the working request. An eligible cache result must still satisfy the current caller and replay contract. On a miss, routing selects inside the permitted set, with admission and model-dependent budget checks at the appropriate boundaries.

Before provider work, the gateway binds a physical attempt and makes the required accounting intent durable. A stream then has its own lifecycle: delivery, cancellation, provider usage and settlement do not necessarily happen at the same instant. The final ledger describes the attempt outcome rather than assuming the client saw every byte.

The sequence above is an architectural view of those boundaries, not a claim that every mode executes one identical list of calls. Cache replay, fallback, guardrails and recovery have separate branches explained in their articles.

## Design principles and tradeoffs

| Decision | Why it exists | Cost we accept |
|---|---|---|
| Shared admission authority | Adding a gateway must not multiply a team's allowance | Store availability and latency affect admission |
| Local bounded queues | Protect the process during dependency slowdowns | Refusals when capacity is exhausted |
| Durable attempt records | Recover accounting after interruption | Disk flushes are part of request latency |
| Exact plus semantic caching | Avoid eligible provider work | Scope, policy and similarity checks add complexity |
| Local routing decisions | Keep learner availability off ordinary selection | Learning is eventually reflected in snapshots |
| Explicit unknown outcomes | Avoid silently duplicating ambiguous provider work | A caller may need to resolve uncertainty |

Batching is not one global switch. Cache inserts are asynchronous individual tasks. Reward reporting sends individual events with retries. Accounting can batch related SQL changes inside a request transaction while still requiring durable pre-dispatch records. The group-commit recorder used in our tests is an observation tool, not the gateway's billing journal.

## What our development work changed

The qualification effort made failure boundaries concrete. We repaired group-budget edge cases, removed ambiguous automatic resend, and tested durable settlement through cancellation and storage stalls. When a provider simulator stalled during an earlier run, we traced serialized recorder flushes and repaired the test recorder before trusting later measurements. That fixed a bottleneck in the test instrument; it did not prove that arbitrary hardware stalls are harmless.

Moving from one gateway to two also exposed observation errors: a learner collector that watched one replica could not be compared with the fleet ledger. We changed the harness to preserve per-replica verdicts and reconciled them with shared records. These are reasons to publish both the architecture and the scope of its evidence.

## Supported deployment scope

The current release qualification ran two replicas behind the release proxy on one Linux host, at 50 requests per second in total for 24 measured hours, with simulated providers. It recorded 4,326,001 requests, 3,677,111 provider attempts, zero UNKNOWN dispatches and clean reconciliation.

That is not maximum capacity, multi-region operation or host-level high availability. Shared services and the host remain common failure domains. Short streamed cancellations behind the proxy often completed upstream; cancellation does not promise zero provider cost. See [qualification](../performance.md), [deployment topology](deployment.md) and [cancellation and billing](../cancellation-and-billing.md).

## Read each design

| Engineering story | The question it answers |
|---|---|
| [Deployment and failure domains](deployment.md) | Why two gateways do not yet mean a highly available platform |
| [Exact and semantic caching](cache.md) | What can safely be reused, shared and written asynchronously |
| [Rate limits and budgets](rate-limiting.md) | Why traffic uses a bucket while money uses reservations |
| [Authentication](authentication.md) | How virtual keys, identity caches and provider secrets stay separate |
| [Authorization](authorization.md) | How delegated roles and narrowing model permissions compose |
| [Adaptive routing](adaptive-routing.md) | What the bandit learns, and what it cannot infer |
| [The learning service](policy-service.md) | Where asynchronous feedback becomes durable learning state |
| [Guardrails](guardrails.md) | When inspection changes streaming, latency and billing |
| [Durable accounting](durable-accounting.md) | What must reach disk before provider work begins |

## Use the architecture as a troubleshooting guide

Start with one request identifier and the boundary where progress stopped. If identity cannot be established, inspect the identity source before changing provider timeouts. If admission refuses, distinguish local saturation from a team limit or unverifiable spend. If dispatch happened, preserve the attempt outcome before considering a retry. If the answer succeeded but learning did not advance, inspect reward delivery rather than changing inference routing blindly.

| Symptom | First subsystem to inspect | An unsafe shortcut |
|---|---|---|
| Valid key receives an identity-store error | Authentication authority and cache fallbacks | Treat every lookup failure as an invalid key |
| Replica sheds work | Intake, active calls and dependency latency | Multiply the queue without measuring its drain time |
| Unanswered provider attempt | Attempt evidence and terminal classification | Resend because the client saw no answer |
| Cache hit rate falls | Eligibility, cache health and write admission | Relax tenant scope or answer verification |
| Learning appears stale | Reporter drops, receipts and snapshot version | Count a queued reward as an applied update |

### Pointsman: start with a read-only identity check

With a test virtual key, this request reads the model list rather than generating an answer. Replace the URL and key for your environment. A successful result checks this endpoint's identity and model-list path; it does not validate streaming, budgets under contention or accounting recovery.

```bash
curl --fail-with-body -sS "$POINTSMAN_URL/v1/models" \
  -H "Authorization: Bearer $POINTSMAN_KEY"
```

### Reusable design exercise

For your own gateway, draw three separate arrows for each dependency: the foreground request, its durable acknowledgement, and any optional background work. For every arrow, write what happens if the request arrives but the reply is lost. If that answer is merely “retry,” add the operation identity and the condition that makes the retry safe. This exercise is often more revealing than adding another box to a system diagram.


## What we plan to improve

The next architecture work should make hardware limits and dependency pressure understandable before operators raise queues or timeouts. We want tuning guidance that follows a request through admission, cache, provider, streaming and settlement, with measurements from the user's workload.

Other proposed work includes cache-timeout diagnosis, clearer revocation propagation, stronger feedback-delivery options and explicit designs for failure domains beyond one host. These are directions for improvement, not commitments that v1 already implements. Each article explains its own boundaries rather than turning a future diagram into a shipped feature.
