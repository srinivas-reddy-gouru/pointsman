# Running more than one gateway

**Read this before you deploy the second instance.** It says, for every piece of state the gateway
keeps, whether it is correct across instances, approximate, per-instance by design, or
single-instance by invariant.

It lives beside `operating-notes.md` rather than inside it because the audiences differ. Operating
notes answer "how do I run and upgrade this one". This answers "can I run several, and what
changes when I do" - a question asked once, before a topology is chosen, and then referred back to
whenever something looks inconsistent between two instances.

**Short version: the gateway is horizontally scalable. Everything that gates admission or spends
money is shared and correct. What is per-instance is advisory, fails open, and costs efficiency
rather than correctness. One component is single-instance by invariant and it is not on the
request path.**

---

## Correct across instances

These live in the shared Redis (the `counter` or `cache` endpoint) and are exact regardless of how
many gateways you run.

| state | where | notes |
|---|---|---|
| Rate limit and budget counters | counter endpoint | One atomic reserve per slot. See `docs/operating-notes.md` for the Cluster topology. |
| Live concurrency | counter endpoint | A Redis sorted set per scope, member = request id. A SIGKILLed instance's in-flight slots are reclaimed by an eviction backstop after `pointsman.ratelimit.concurrency.max-duration-ms` (default 10 minutes), so they are not leaked forever - but they are held for that long. |
| Session halt markers | counter endpoint | A halt written by one instance refuses on every instance. |
| Provider and credential tallies | counter endpoint | Outbound token and request counts per provider and per credential member. |
| Provider cooldowns | counter endpoint | A 429 seen by one instance cools that provider for all of them. |
| Identity and virtual keys (L2) | cache endpoint | With pub/sub invalidation, so a revoked key stops working everywhere without waiting for a TTL. |
| Model registry snapshot | cache endpoint | Pub/sub on commit; every instance reloads and converges on the same version. |
| Control-plane snapshots (limit rules, policy values, guardrail settings, guardrail tenant settings) | cache endpoint | `control.changed` on commit with a `control_version` row; every instance reloads all four, and a reconciler compares its version with the row every minute as the missed-message backstop. Until 2026-09-05 these reloaded only on the instance that took the write, so a tightened limit or a guardrail flipped to enforce took effect on one instance of N (multi-instance finding M-1). |
| Semantic cache (L2 vector tier) | cache endpoint | Tenant-scoped. A hit stored by one instance serves from another. |
| Semantic cache invalidation (L1 drop) | cache endpoint | `illg:cache:invalidate` after the door flushes L2; every instance drops its own L1, so an invalidation is not a fifteen-minute stale window on N-1 instances. |
| The usage ledger | Postgres | The durable record of spend. Authoritative; counters are a fast projection of it. |

**Two of these only became true recently.** Provider cooldowns and provider tallies were
per-instance while their own documentation claimed otherwise - each instance counted only the
traffic it personally sent, so a provider degrading under the whole fleet's load looked healthy to
every individual gateway. Both are shared now. If you are reading an older revision of any
document that says otherwise, this table is the one that was checked against the code.

---

## Per-instance by design

Each of these was ruled individually rather than by a blanket policy. All are advisory, all fail
open, and each costs efficiency rather than correctness.

**Session affinity pins** (`SessionAffinity`, a `ConcurrentHashMap`). A conversation sticks to the
provider that served its first turn, so the provider's prefix cache stays warm.

- **What it costs across instances:** with N gateways behind a round-robin load balancer, a
  conversation can be pinned independently on each instance it happens to reach. The degradation
  is from one cold prefix per conversation to at worst one cold prefix per conversation *per
  instance* - so N cold starts instead of one, spread over the conversation's life.
- **Why it is not shared:** the pin is a latency optimisation with a short TTL. Putting it in
  Redis would add a network round trip to every turn to save a prefix cache miss that costs less
  than the round trip.

**Model-rule refusal memory** (`ModelRuleRefusalMemory`, a `ConcurrentHashMap`). Remembers that a
model was refused by a rule, so the router stops re-probing it for a short window.

- **What it costs across instances:** each instance learns the refusal for itself. A stale entry
  costs one skipped probe until it expires.
- **Why it is not shared:** it is a hint that saves work, and it is derived from rules every
  instance already has.

**Round-robin cursors** (`RoundRobinStrategy`, `ConcurrentHashMap<String, AtomicInteger>`). Each
instance keeps its own position in each group's rotation.

- **What it costs across instances:** the fleet still distributes across providers, but not in a
  globally interleaved order. With N instances the distribution is N independent rotations, which
  converges to the same proportions and is not the same sequence.
- **Why it is not shared:** a shared cursor is a write per request to buy an ordering nobody
  observes.

**L1 exact-match cache** (`CaffeineResponseStore`, and the `CacheContextClient` memo). The
in-process tier in front of the shared L2.

- **What it costs across instances:** for ordinary reads, an L1 hit on one instance is an L2 hit on
  another - slower, not wrong. The shared tier below it is what makes the cache correct.
- **After an invalidation it is not that simple.** `DELETE /internal/cache` reaches one instance.
  Until multi-instance slice B (finding M-3) that instance cleared its own L1 and the shared L2 and
  the other N-1 kept serving their L1 entries for up to fifteen minutes - and an L1 hit after an
  invalidation is a stale hit, reached for exactly the reasons stale is unacceptable (a poisoned
  entry, a corrected answer, an offboarded tenant). Now the door publishes on
  `illg:cache:invalidate` after flushing L2 - `all`, or `tenant:<id>` - and every instance's
  listener drops its L1. The wire carries the door's refusal: a tenant spelled with a glob
  metacharacter is refused by the listener as it is by the door (review finding 8.19), applied
  nowhere and counted on `gateway.cache.invalidation.refused`. Without Redis there is one instance
  and the door stays local. The L1 TTL remains the backstop for a missed message. Own channel, not
  `control.changed`: an invalidation drops entries rather than converging on a version, so M-1's
  reconciler could not catch a missed one and its reload would be the wrong response to it.

**Late feedback correlation.** A rating posted to `/v1/feedback` has to find the decision it is
about. Until multi-instance slice B (finding M-2) that lookup was a per-instance memo, so a rating
correlated only if the balancer returned it to the instance that decided - one time in N, with the
rest dropped and counted on `gateway.bandit.feedback.uncorrelated`. That is worse than the ratio
suggests: an explicit rating carries `p/(1-p)` observations of weight, so the survivors were an
arbitrary sample weighted as though they were the whole. Responses now also carry
`X-Decision-Receipt`, a signed copy of the facts, and a rating quoting it is attributable on any
instance. The memo is still consulted first and still wins on the instance that decided; the
receipt is the fallback for the other N-1. The counter stays, and now reads zero when correlation
succeeds.

**Cooldowns during a Redis outage.** `CooldownCache` is shared normally and falls back to a local
map when the store is unreachable, so cooldowns degrade to per-instance for the duration of an
outage rather than disappearing.

---

## Single-instance by invariant

**The policy service (the bandit learner).** Run **one** worker. The posteriors and the
`/policy/parameters` version counter are per-process, so two workers would hold divergent
beliefs and serve the gateways inconsistent parameter versions. The shipped image pins
`--workers 1`, and the service refuses to start if `WEB_CONCURRENCY` is set above one, on every
launch path, rather than warning and running split. (Until 2026-09-02 it warned, and in the
container it warned about a concurrency it was not even running.)

**The supported topology is many gateways per learner, not many learners.** Gateways are
stateless with respect to learning: they ask for a decision and report a reward.

**What happens when the learner dies mid-traffic: serving continues, learning stops.** The gateway
calls the policy service with a short timeout and a circuit breaker, and on timeout or error falls
back to a static strategy. Requests keep being routed on the last published parameters. Decisions
made during the outage produce rewards that have nowhere to go, so that window is lost to
learning - but no request fails and no traffic is refused because the learner is down.

**This is a property to plan around, not a defect to work around.** A learner that must be highly
available in order for the gateway to serve would be a far worse design than one whose absence
costs only the rate at which routing improves.

---

## Topology

### Redis Cluster

**Supported on the counter endpoint.** Rate limits, budgets, cooldowns, tallies and concurrency
all shard. See `docs/operating-notes.md` for the configuration and what a deploy looks like.

**Refused on the cache endpoint when `vector-backend=redis`.** The container refuses at startup
and names both ways out.

**Which of these might change:** the counter endpoint's support is settled - it is a design
decision that has been made and built. The cache endpoint's refusal is **not a library
limitation**, which is what it was believed to be and what an earlier revision of the design said.
Lettuce exposes search on the cluster command interface and has since before this project pinned
it; the refusal stands because the L2 tier is written against a standalone client and because
nobody has yet proven how a cluster connection routes an unkeyed `FT.SEARCH`. **So it is a
buildable slice rather than a permanent constraint** - plan for it to become supported, not for it
to stay refused forever.

### Multi-region

**The supported shape is one Redis per region, kept in-region, with one shared Postgres.**

A cross-region Redis on the request path would put a continent's latency inside the admission
decision, which is the one place this gateway spends its overhead budget carefully.

**The consequence, stated plainly: a tenant with traffic in three regions gets three times their
configured rate limit.** Each region counts independently. If that is not acceptable, run one
region, or configure per-region limits at a third of the global number and accept that a region
outage costs the tenant capacity rather than shifting it.

**Budgets are the exception, and stay globally correct.** Spend is enforced against the usage
ledger in the shared Postgres, which every region writes to. So a tenant cannot spend their budget
three times over. Rate limits are a fast local approximation; money is not.

---

## What happens when the counter store is unreachable

**Rate limits fail open.** Nothing is counted anywhere - there are no instance-local rate counters
to fall back to - and traffic is admitted. The reasoning is that a rate limit exists to protect
providers from bursts, and refusing all traffic because the limiter is down is a worse outage than
the burst.

**Budgets fail closed against the ledger.** The gate consults `LedgerBudgetOracle`, which sums
`usage_events` in Postgres for the rule's own calendar period. Spend cannot run unbounded.
`pointsman_budget_failclosed_active` counts the requests taking this path and `alert-rules.yml`
alerts on it.

**On recovery, the shared cost counter is behind by the outage's spend** and stays behind until
its calendar period rolls. The ledger is correct throughout; the counter is the surface that gates
admission, so this is a real gap and is tracked as reconciliation-on-recovery in
`docs/project/design/multi-instance-and-redis.md`. See also the AOF note in
`docs/operating-notes.md`: a Redis restart without AOF empties the counters entirely, which is the
same divergence arriving all at once.
