# Running more than one gateway

> **v1.0.0, 23 November 2026:** the two-replica deployment rendered by
> `scripts/render_multi_instance.py` is the qualified v1 shape. Its 24-hour stage, two
> replicas behind the release proxy on one host at 50 requests a second against
> simulated providers, was accepted with reconciled accounting and zero UNKNOWN
> provider attempts; see [release status](release-status.md). Failover and restart are
> covered by bounded checks, not by endurance. The inventory below describes the
> mechanisms; it is not itself a qualification result.
>
> High availability (HA) means serving through a component failure. Two gateways
> behind a health-aware load balancer can survive one gateway process failing;
> two containers on one host cannot survive that host or its disk failing. The
> PostgreSQL and counter Redis services, load balancer, secrets/configuration and
> journal recovery also need an explicit availability and durability design.
> Give each gateway its own persistent journal and never mount one live journal
> into two writers. A stream already assigned to a failed process cannot be
> transparently moved to another process or blindly retried. Preserve UNKNOWN
> outcomes and outstanding reservations until their evidence is reconciled.
>
> The qualification covers two processes on one host. It does not certify
> independent-host failure, multi-region budgets or maximum fleet throughput.

**Read this before you deploy the second instance.** It says, for every piece of state the gateway
keeps, whether it is correct across instances, approximate, per-instance by design, or
single-instance by invariant.

It lives beside `operating-notes.md` rather than inside it because the audiences differ. Operating
notes answer "how do I run and upgrade this one". This answers "can I run several, and what
changes when I do" - a question asked once, before a topology is chosen, and then referred back to
whenever something looks inconsistent between two instances.

**Supported deployment boundary:** gateway replicas share one PostgreSQL database,
one counter Redis authority and one cache/identity Redis service, with matching secrets
and configuration. Each replica owns a separate durable journal. The shared-state
mechanisms below describe the code; only the cases named in the release evidence are
qualified. A durable ledger alone does not make independent counter stores enforce
one atomic global budget.

At the first concurrent use of a new tenant budget, epoch activation may
return `503 budget_recovering` while another request establishes the trusted
counter generation. The shared-cap race fixture initializes that epoch before
its measured race and includes the initialization charge in its cap check.
Gateway readiness is not a promise that every tenant budget has finished recovery.
A counter outage also refuses budgeted work; it does not grant an independent
budget to each replica.

Ingress failover has a health-detection interval. Requests assigned to a failed
replica before it is removed can fail; the proxy does not replay them. The
bounded survivor tests send new requests after the backend is marked DOWN.
They establish routing to the survivor, not zero failed requests during a crash.
The single load balancer and shared stores also remain failure points unless
your production topology makes them redundant independently.

Browser administrator sessions are local to a gateway. Use control-plane session
affinity and require a fresh login after that replica fails. Bearer-authenticated API
requests do not need that affinity. Do not describe the current browser session as
replicated or transparently recoverable.

---

## Correct across instances

These use the shared services named below. Their guarantees depend on every replica
using the same authority, compatible configuration and supported recovery procedure.

| state | where | notes |
|---|---|---|
| Rate limit and budget counters | counter endpoint | One atomic reserve per slot. A reservation is fleet-wide too: tokens and cost reserved by any instance are charged against the tenant's shared window until that request reconciles them to the truth, and every path that leaves admission by throwing reconciles (review finding 8.3). The request burn deliberately stands - see the retry-storm ruling in `LimitRuleEngine`. See `docs/operating-notes.md` for the Cluster topology. |
| Live concurrency | counter endpoint | A Redis sorted set per scope, member = request id. A SIGKILLed instance's in-flight slots are reclaimed by an eviction backstop after `pointsman.ratelimit.concurrency.max-duration-ms` (default 10 minutes), so they are not leaked forever - but they are held for that long. A slot is fleet headroom, not this instance's: one leaked by any instance consumes that tenant's concurrency everywhere until the eviction backstop reclaims it. Review finding 8.3 closed the four admission paths that could leak one. |
| Session halt markers | counter endpoint | A halt written by one instance refuses on every instance. |
| Provider and credential tallies | counter endpoint | Outbound token and request counts per provider and per credential member. |
| Provider cooldowns | counter endpoint | A 429 seen by one instance cools that provider for all of them. |
| Identity and virtual keys (L2) | cache endpoint | With pub/sub invalidation, so a revoked key stops working everywhere without waiting for a TTL. Expiry is not an event and is not waited for either: every instance judges the cached bundle's `expires_at` against its clock on each authentication, and no cache entry outlives the deadline (G09). |
| Model registry snapshot | cache endpoint | Pub/sub on commit; every instance reloads and converges on the same version. |
| Control-plane snapshots (limit rules, policy values, guardrail settings, guardrail tenant settings) | cache endpoint | `control.changed` on commit with a `control_version` row; every instance reloads all four, and a reconciler compares its version with the row every minute as the missed-message backstop. Until 2026-09-05 these reloaded only on the instance that took the write, so a tightened limit or a guardrail flipped to enforce took effect on one instance of N (multi-instance finding M-1). |
| Semantic cache (L2 vector tier) | cache endpoint | Tenant-scoped. A hit stored by one instance serves from another. Bounded by an index document cap every instance reads, and by the cache Redis's own memory limit (`docs/semantic-cache.md`, size). |
| Semantic cache invalidation (L1 drop) | cache endpoint | `illg:cache:invalidate` after the door flushes L2; every instance drops its own L1, so an invalidation is not a fifteen-minute stale window on N-1 instances. |
| The usage ledger | Postgres | The durable record of spend. Authoritative; counters are a fast projection of it. |

**Two of these only became true recently.** Provider cooldowns and provider tallies were
per-instance while their own documentation claimed otherwise - each instance counted only the
traffic it personally sent, so a provider degrading under the whole fleet's load looked healthy to
every individual gateway. Both are shared now. If you are reading an older revision of any
document that says otherwise, this table is the one that was checked against the code.

---

## Per-instance by design

The routing/cache optimisations in this section are per-instance. This is not a
claim that every local state item is advisory: administrator sessions and durable
journals have separate recovery requirements.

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

**L1 exact-match cache** (`ExactMatchCache`). The in-process tier in front of the shared
L2. Each replica owns its own entries and eviction history.

- **What it costs across instances:** an L1 hit on one instance does not guarantee an L2 hit
  on another. L2 may be disabled, a write may be pending or refused by the capacity guard,
  an entry may have expired, or approximate lookup/verification may yield no candidate.
  The other replica then calls the provider. Request/tenant scoping and verification
  govern safe reuse; a shared store alone does not guarantee either correctness or a hit.
  Once an L2 replay with the same exact-cache fingerprint passes the caller's model/output
  checks and output guardrails, that replica warms its L1 with the guarded answer.
  A paraphrase or legacy entry without the fingerprint is not promoted. Subsequent exact
  requests can use L1 until eviction, expiry or invalidation; cold-replica recall remains
  best effort.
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
suggests: an explicit rating then carried `p/(1-p)` observations of weight (the ts1 semantics; under
ts2 a rating revises its one decision instead), so the survivors were an arbitrary sample weighted
as though they were the whole. Responses now also carry
`X-Decision-Receipt`, a signed copy of the facts, and a rating quoting it is attributable on any
instance. The memo is still consulted first and still wins on the instance that decided; the
receipt is the fallback for the other N-1. The counter stays, and now reads zero when correlation
succeeds.

**Circuit breakers** (Resilience4j, in-process). Each instance opens and closes its own breaker for
a provider, from what its own calls saw.

- **What it costs across instances:** detection is per instance, so the fleet as a whole notices a
  hard-down provider N times over rather than once. See the failure-detection note below, which is
  the consequence worth sizing for.
- **Why it is not shared:** a breaker is a circuit over THIS instance's calls, and the fallback
  ladder walks rungs against it. Sharing it would let one instance's bad minute close a rung
  everywhere, including on instances that were succeeding. Redis-backed breaker state is on the
  roadmap for v0.2, deliberately not in v0.1.

**Single-flight** (`SingleFlight`, in-process). Collapses concurrent identical cache misses so one
provider call serves them all.

- **What it costs across instances:** "one provider call per identical miss" is one call PER
  INSTANCE. N instances that all miss the same prompt at the same moment make N calls, not one.
  For a cache stampede after an invalidation or a cold start, size the worst case as N times the
  single-instance figure.
- **Why it is not shared:** a shared lease would put a Redis round trip and a lease timeout in
  front of every miss, and a lease holder that died mid-call would stall every waiter on every
  instance until it expired.

**Failure detection: a 429 costs one, a 5xx costs 5N** (finding M-5). This asymmetry is deliberate
and worth stating plainly. A provider that answers 429 writes a cooldown to the shared store, so
one instance's rate-limit discovery cools that provider for the whole fleet immediately. A provider
that answers 5xx feeds the per-instance breaker instead, on purpose, so the ladder's rungs stay
walkable and one instance's bad minute cannot close a rung everywhere.

The consequence at N instances is that the fleet burns roughly 5N failed requests discovering a
hard-down provider, where the 429 path costs one, and recovery probes are N-fold and
unsynchronised. It is self-correcting, it is not a bug, and at one instance the reasoning is simply
sound. But 5xx detection cost scales linearly with instance count while 429 detection does not, and
that is a number to know before sizing a fleet.

**Cooldowns during a Redis outage.** `CooldownCache` is shared normally and falls back to a local
map when the store is unreachable, so cooldowns degrade to per-instance for the duration of an
outage rather than disappearing.

---

## Scheduled jobs

Every `@Scheduled` method runs on every instance. That is right for three of the five and wrong for
two, and the difference is whether the job reads its own state or writes shared rows.

**Correctly duplicated, because each instance is refreshing its own copy.** The registry reconciler
and the control reconciler each compare their OWN in-memory snapshot version against the shared
version row - an instance that skipped its turn would keep serving stale config, which is the
opposite of the point. The bandit parameter poll refreshes that instance's own posterior snapshot
for the same reason.

**Worth knowing about the parameter poll's load.** Each instance polls the learner every
`pointsman.bandit.params-poll-ms` (10s by default). At twenty instances that is two requests a
second of pure overhead against a learner that runs a single uvicorn worker by invariant. The
design is right and the load is real; if you run a large fleet, raise the interval rather than
adding learner workers, which the learner refuses anyway.

**Held to one instance, because they write shared rows** (multi-instance slice C, finding M-4).
The nightly retention purge had all N instances starting the same five batched-delete loops at the
same instant, contending for row locks on `usage_events` and multiplying
`gateway.retention.purged_rows` by the fleet size until the metric meant nothing. The budget
rollup had all N doing a DELETE plus batch INSERT of the same rows every sixty seconds, whose
visible symptom was a recurring warning on N-1 instances. Both converge, so this was contention
rather than corruption. Both now take a Postgres advisory lock.

- **Why an advisory lock and not a Redis key:** the lock is held by the database SESSION, so an
  instance that dies mid-job releases it the moment its connection drops. A Redis lock is held by
  an expiry you have to guess in advance - too short and it lapses while the job still runs, too
  long and a crash blocks the job for that long, which for a nightly purge can mean skipping a
  night.
- **How to tell it is working:** `gateway.scheduled_job.skipped{job,reason="held-elsewhere"}`
  rises by roughly (N-1) per run. A flat counter with no runs at all is a broken scheduler, not a
  working lock. Losing instances log nothing at INFO, deliberately: a nightly line on N-1
  instances is noise that teaches operators to filter the message that matters.
- **On a single instance nothing changes.** With no other holder the lock is always granted, and
  on a non-Postgres engine the job runs unguarded.

**Cold-start writers** (finding M-6). Three things write on first boot against an empty database.
The bootstrap admin seeder always re-checked existence immediately before saving. The seed-file
importer did not, so N instances starting against a fresh registry all imported; it now runs under
the same lock and re-checks inside it. The pepper fingerprint guard wrote at primary key 1 with
last-write-wins, which left it fully effective on an established database and blind on an empty
one - the exact window in which a fleet is most likely to be started with mismatched peppers. The
first write now wins and every other instance verifies against it.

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

### One Redis or two

Point the counter endpoint (`REDIS_COUNTER_HOST`, `REDIS_COUNTER_PORT`) and the cache endpoint (`REDIS_CACHE_HOST`,
`REDIS_CACHE_PORT`) at **two separate Redis servers** for production. It is configuration only; every component already
names the endpoint it uses. The two want opposite settings, and one can starve the other:

- **Counter Redis:** `maxmemory-policy noeviction`, persistence, and a user denied `RESTORE`, `SWAPDB`, `FLUSHALL`,
  `FLUSHDB`, `DEBUG` and `CONFIG SET`, which the budget fence's store checks verify
  (`POINTSMAN_BUDGET_FENCE_STORE_CHECKS=enforce` refuses budgeted requests while they fail). The gateway logs in without a
  username, so those denials belong on the `default` user.
- **Cache Redis:** Redis Stack (the query engine), a `maxmemory` limit and an `allkeys-*` eviction policy, verified by
  `POINTSMAN_CACHE_L2_STORE_CHECKS`. Identity L2 and the pub/sub channels live here too.

The shipped `docker/docker-compose.yml` still runs one `redis-stack` for both, which is fine for evaluation and wrong for
load: on 15 September a four-hour soak on one shared Redis grew the semantic index until that Redis ran out of CPU,
counter calls timed out, the counter breaker opened and both gateways stalled.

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

Independent regional counter stores are **not qualified for one shared hard budget**.
A common PostgreSQL ledger records settled spend, but simultaneous reservations in
independent Redis authorities cannot be assumed atomic merely because their later
ledger writes converge. The v1 multi-instance profile uses one counter authority for
a budget scope. Do not multiply that scope into separate regional stores and claim
its cap is unchanged. Region partitioning, preallocated regional budgets and
cross-region authority failover need their own design and validation.

---

## What happens when the counter store is unreachable

RPM and concurrency rules may fail open when their counter operation is unavailable;
there is no exact local replacement for the shared counter. This does not grant a
budgeted request permission to spend.

The v1 durable profile uses `POINTSMAN_BUDGET_FAILURE_MODE=deny`. A request with an
enforcing cost cap refuses with `503 budget_unverifiable` when the counter cannot
reserve it atomically, without a second ledger read on that refusal path. A
recovering or unattested balance can instead refuse `503 budget_recovering`.
Manifest/journal preparation failures can refuse `503 accounting_unavailable`.
None of these pre-dispatch refusals permits a provider send.

`failure-mode=allow` is a different, weaker posture: the bounded ledger fallback
cannot answer every rule and is not an atomic substitute for cross-replica
reservations. It is outside the supported durable multi-instance profile.

After a counter restart or restore, keep the recovery fence enabled and follow
attestation/reconciliation. Do not clear outstanding reservations to make readiness
turn green. A stopped gateway's journal remains evidence and must be drained by its
original owner or an explicitly fenced recovery process, never two live writers.

## HA deployment and evidence limits

HA means high availability: another component continues serving when one fails.
Two processes on one machine cover a gateway-process failure only. Production
host-failure tolerance also needs separate failure domains, a redundant ingress,
a supported PostgreSQL failover design, persistent counter Redis with tested
recovery fencing, and recoverable private journal storage. An asynchronous store
replica or an automatic failover setting alone is not proof of zero data loss.

Health-aware ingress removes an unready replica for new requests after its detection
interval. It cannot move an already-started stream. Do not enable automatic POST
replay for an ambiguous upstream outcome. Client SDK retries must follow the
`upstream_outcome_unknown` guidance in [the client API reference](reference/client-api.md).

Scrape each gateway directly with a stable instance label; do not scrape a round-robin
address and interpret alternating processes as one counter series. Intake, journal
slots, memory, connection pools and worker queues are per process. Tenant budgets and
shared rate limits are not multiplied by replica count. Measure capacity for the
workload and failure headroom; the historical single-gateway 50 RPS qualification is
not a fleet throughput benchmark.

The November 20 work includes paired bounded shared-budget, key-revocation,
streaming, cancellation and graceful-restart checks. The release report binds the
actual image and enumerates what passed. Maximum throughput, independent-host loss,
regional partitioning and transparent administrator-session failover are not implied.

## Generate an explicit two-replica Compose deployment

`scripts/render_multi_instance.py` takes a **resolved JSON Compose configuration**
whose application and dependency images are pinned by digest. It refuses mutable
tags, build directives, fail-open budgets, host networking and a shared bind-mounted
journal. It writes a new private directory and never starts services or changes the
input. The output Compose contains the input secrets: keep it mode 0600, never
commit it or attach it to a support ticket.

```sh
docker compose -f reviewed-compose.yml config --format json > resolved-private.json
chmod 600 resolved-private.json
python3 scripts/render_multi_instance.py \
  --input resolved-private.json --output multi-instance-private \
  --proxy-image 'haproxy@sha256:<reviewed-platform-digest>'
```

Use the tested proxy digest in the release report; the placeholder above is
intentionally refused. For v1.0.0 that is the proxy image's OCI index digest,
`sha256:ae699b2a27e223044552a74f763f7327b0a530ae2e256123b5f5b199b0ac27ad`: pass it as
`--proxy-image sha256:ae69...` on a host with Docker's containerd image store, or as
`<registry>/pointsman-proxy@sha256:ae69...` on any store. Render on the deployment host so absolute bind paths are
valid. Inspect `compose.json`, `haproxy.cfg` and `prometheus.json` before deployment.
The ingress binds loopback port 8080 by default (`--port` changes it); terminate TLS at your reviewed edge.
It actively checks each replica's readiness and has request retries disabled.

**Project name.** The resolved file fixes its network and volume names to the Compose project
name used when it was resolved (`pointsman` unless you pass `-p`), and the rendered output
keeps them. On a host that already has `pointsman_*` volumes, a "fresh" deployment would
attach them. Choose a project name, resolve with `docker compose -p <name> ...`, check that
`docker volume ls --filter name=<name>_` is empty, and start with the same name:

```sh
docker compose -p <name> -f multi-instance-private/compose.json up -d --no-build --pull never
```

`--pull never` matters: the renderer's proxy service carries no `pull_policy` of its own.
Each replica's model-cache volume starts empty and is filled on first boot from
`publish.djl.ai` (438 MiB each); that path was exercised on 24 November 2026. Seeding the
volumes from a copy you have verified by hash is the alternative where egress is restricted.

Keep the input's explicit per-process memory, intake, database-pool and journal
limits. The tool does not double throughput claims or infer safe concurrency from
CPU count. Ensure the shared database connection budget can accommodate both
replicas plus recovery/admin work. Seed each new model-cache volume using the
reviewed model-cache initialization procedure; do not mount one writable native
cache into both replicas. Preserve each old journal before migration and drain it
with its original owner. A second replica is not permission to discard an old
journal.

The renderer preserves monitoring and changes the gateway scrape job to two direct
instance targets. If you use a custom authenticated Prometheus setup, merge the
reviewed targets into that configuration rather than replacing its credentials or
rules. Administrator paths use source affinity; deployments with a shared ingress
source IP may concentrate admin traffic on one replica. After replica loss, log in
again. API traffic is round-robin and independent of the browser session.
