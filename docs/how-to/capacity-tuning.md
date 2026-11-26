# Tune Pointsman for your deployment

Use **Control → Capacity & tuning** or the offline CLI to inspect the effective
configuration, collect bounded measurements, and prepare a reversible change.
Nothing in this workflow automatically changes the gateway or starts traffic from
the dashboard. Accounting durability, budget enforcement and stream correctness
are acceptance conditions, not tuning switches.

## Start with the request path

A request occupies intake capacity while it waits for tokenization, policy,
budget reservation, durable preparation, its provider and settlement. A stream
also holds resources while the client consumes it. Disk and database waits before
a provider send contribute to first-token and total request latency. A provider's
slow response contributes too: gateway-only processing time is a separate metric.

For example, 40 synchronous requests/second holding a slot for 0.5 seconds use
20 slots on average. Another 10 streams/second holding a slot for 10 seconds use
100. The average is 120 slots. That is a sizing estimate, **not a safe intake
limit**: bursts, tail latency, cancellations, payload size and resource contention
still need measurement. Sustainable rate is approximately concurrency divided by
mean holding time, not concurrency multiplied by latency.

The host's RAM and core count alone cannot determine maximum RPS. Record the
container's CPU quota and memory limit, JVM/native headroom, database aggregate
connection budget, Redis placement, disk sharing and provider request/token
quotas. The same machine can support very different rates for cache hits, long
prompts and slow streams.

## Inspect without generating traffic

Export the administrator-only operational-readiness response from the intended
gateway. Keep credentials and raw administrative exports private. Requires Node
22.18 or newer; these commands do not start a JVM or contact a provider.

```sh
node tools/capacity/cli.mjs inspect --readiness readiness.json --out inspection.json
node tools/capacity/cli.mjs assess --input inspection.json --workload workload.json --out assessment.json
node tools/capacity/cli.mjs report --input inspection.json --workload workload.json --out assessment.html
```

The host collector measures the machine on which it runs. A laptop inventory is
not a remote gateway inventory. Use `--gateway-container` only inside the gateway
container. Cgroup-v2 observations account for visible ancestors; hidden ancestors
and cgroup-v1 allocations need independent inspection. Missing values remain
unknown. Live snapshots become stale after five minutes.

The parameter reference has 42 critical controls, with units, compiled defaults,
source-file hashes and tradeoffs. It is a curated critical-path reference, not an
exhaustive list of every property. Effective values take priority over defaults.

## Which controls to examine

| Stage | Controls and evidence | Avoid |
|---|---|---|
| Intake | In-flight limit, offered/admitted/completed/refused rates, request holding time, TCP backlog | Raising backlog or slots to hide an overloaded dependency |
| Tokenization/policy | Worker concurrency, ONNX worker allocation, queueing, CPU throttling, prompt size | Oversubscribing CPU or removing guardrails |
| Database/budget | Pool size, acquisition/PREPARE deadlines, transaction latency, total connection budget across replicas and rollout surge | Treating a bigger pool as more database capacity |
| Durable journal | I/O permits, admission waiters/wait, flush latency, pending records, replay/drain and retained bytes | Disabling fsync, manifests, evidence or DENY posture for speed |
| Provider | Per-provider connect/read timeout, rate/token quotas, first content and complete response timing | Automatic retries after an ambiguous send |
| Streaming | First-chunk, idle and total deadlines; incremental content, cancellation and slow readers | Measuring only HTTP headers or buffering a whole response |
| Cache | L1 bytes/count/TTL, L2 document/TTL/queue bounds, single-flight waits, Redis latency | Sharing evictable cache storage with durable budget counters |
| Runtime | Container CPU/memory, JVM heap, direct/native memory, GC, disk free/latency | Allocating all container memory to heap or calling free RAM spare capacity |

Timeouts must fit the intended request deadline. A long journal wait plus database
wait plus provider timeout can exceed it. Changing one stage's timeout does not
create an end-to-end deadline. Fail closed on unavailable durable accounting;
return a typed refusal before dispatch where possible. See
[client API](../reference/client-api.md) for unknown-delivery and retry semantics.

## Measure a bounded operating envelope

Choose representative sync/stream/cancel proportions, prompt and output sizes,
provider delays and latency objectives **before** traffic. Record offered arrivals
and scheduler lag to avoid hiding overload by slowing the generator. Run normal,
overload and recovery phases; count receipts and reconcile accounting, rather
than treating a successful HTTP response as enough evidence.

The reference Linux recipe uses the existing loopback ingress harness and its
accounting judge with a dedicated Docker network and simulated providers. It is
single-gateway and same-host. The fixture network is not an outbound firewall;
the pinned provider configuration and dummy credentials enforce the test scope.
It has no public-provider URL input and zero paid
calls. It requires locally present images, a prepared reconciler and a retained
model cache. It refuses occupied projects, ports and overlapping subnets. Run it
only on an idle qualification host, under the site's exclusive test lock.

1. Prepare an exact binding using `tools/capacity/loopback.py`: image IDs, JAR and
   Java hashes, effective settings, source/oracle inputs, synthetic workload,
   allocation, private subnets, disk floor and preregistered criteria.
2. Review the derived recipe and its file hashes. Recipe code is trusted code;
   hashes do not sandbox arbitrary Python. Do not run recipes from untrusted
   reports. The reference recipe supports the documented qualified overlay;
   other profiles require a reviewed derivation and effective-value checks.
3. Copy `tools/capacity/binding.example.json` and replace every placeholder with
   verified local values. Its numbers describe the reference fixture, not universal
   defaults. The latency limits include its five-second simulated provider; choose
   goals appropriate to a different fixture before deriving that fixture. The
   workload and overload multiplier must fit the host's preregistered bounds.
   Subnets are examples and will be refused if they overlap existing routes.

```sh
python3 tools/capacity/loopback.py --binding binding.json --out recipe
```

   The source tree must already have the standard reconciler's classes and
   classpath in `load-test/target`; build it with the repository's documented
   reconciler preparation on an idle Linux host, before any traffic. Do not
   compile on a live benchmark host during its measured window.

4. Validate the plan, then explicitly execute the bounded pair:

```sh
python3 tools/capacity/run-pair.py --plan recipe/PLAN.json --out results
python3 tools/capacity/run-pair.py --plan recipe/PLAN.json --out results --execute-reviewed-recipe
```

The first command checks inputs only. Execution requires a new output directory,
locks the host, runs twice on identical inputs, and independently reads each
result twice. Wall, disk and log guards stop the owned fixture. A failure preserves
its evidence, stops the sequence and never automatically retries. Review its
cause before preparing a separately named changed-input experiment.

5. Assemble and verify the measurement against its raw files:

```sh
python3 tools/capacity/loopback.py --assemble results --recipe recipe --out measurement.json
node tools/capacity/cli.mjs measure --input measurement.json --evidence results --out measured-assessment.json
```

An imported dashboard JSON is **operator-supplied**, not an attestation. Use the
CLI to verify the associated file sizes/hashes and manifest bindings. Those hashes
prove integrity of the supplied bytes; they do not prove an untrusted collector
was honest.

A usable point needs two independent runs with identical image, settings,
workload, hardware, runner and criteria bindings; no overlapping execution; no
normal-load refusals or generator loss; exact receipt/accounting checks; zero
UNKNOWN; settled reservations and drained journal; incremental streams and
matched cancellation cohorts; and bounded overload with recovery. Cancellation
counts describe intentional cancellation cohorts, including responses completed
before their planned abort. They do not assert every client actually disconnected.

The tool reports the highest **paired tested point**, never maximum safe RPS.
A recommended point must itself have passed twice and leave the declared
headroom below the higher paired point. If that lower point was never tested,
the tool proposes it for validation instead. A short test cannot establish
long-run memory, sustained storage behavior, hardware reliability or fleet limits.
An 8 RPS test with five-second providers is not comparable to a 50 RPS test with
fast simulated responses without the workload bindings.

## Propose one change and keep rollback ready

The dashboard accepts a reviewed change file and shows before/after values; the
CLI creates the same draft:

```sh
node tools/capacity/cli.mjs propose --input changes.json --out proposal.json
```

A change file contains `baseSettingsHash` and `changes`, each with `key`, integer
`before` and integer `after`. For example:

```json
{"baseSettingsHash":"<64-character SHA-256 of the effective settings>",
 "changes":[{"key":"pointsman.intake.max-in-flight","before":256,"after":384}]}
```

The example's hash must be replaced with the real hash; it is not runnable as
shown. Only eight concurrency/timeout properties are exportable. Their bounds
are conservative export-tool caps, not certified product limits. Other catalog
controls remain review guidance. Exports include a properties fragment and the
inverse rollback fragment; they do not install either file or update a live
configuration. Confirm the deployment's binding/override mechanism, review
interacting deadlines and resource budgets, restart if required, then read back
the effective values and repeat the paired workload. Restore the previous
artifact and settings if the defined checks fail.

A stopped shared disk cannot meet a deadline shorter than its unavailability
while retaining synchronous durability. Separate services help only to the
extent that their failure domains are independent. See
[operational limits](../reference/operational-limits.md) and
qualified profile.

## More than one gateway

Use the [multi-instance deployment](../multi-instance.md) with the same durable
budget authority and separate journals. The advisor's process limits are per
replica: two replicas with intake384 can occupy up to768 gateway places before
shared limits, provider quotas or ingress limits constrain them. That is an
occupancy ceiling, not a768-RPS capacity claim. A six-second stream holds its
place much longer than a short synchronous call.

Budget database connections, memory, native workers and journal I/O across all
replicas and rolling-upgrade surge. Observe each replica directly as well as the
whole service. Test the complete topology twice, including loss of one replica;
measure the surviving capacity instead of assuming the normal total remains
available. Keep maximum-throughput exploration separate from correctness tests
and never disable durable accounting or shared-budget protection to improve a
benchmark.
