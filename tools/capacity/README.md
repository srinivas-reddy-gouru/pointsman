# Capacity Advisor for v1

The CLI and dashboard explain configuration and workload pressure without
starting traffic or applying settings. A separate, explicitly invoked Linux
recipe can generate bounded synthetic traffic. Neither path certifies maximum
throughput or relaxes durable accounting.
The dashboard Control > Capacity & tuning page uses the same analysis engine.
Access is administrator-only and it reads the existing operational-readiness API.

## Command line

Requires Node 22.18 or newer. No JVM, package install, provider key or paid call is
needed for these commands. Obtain an authenticated administrator export of
`GET /admin/control/operational-readiness`; do not put credentials in command-line
arguments or share raw administrative exports. The advisor keeps only its
allowlisted tuning fields and discards other API sections.

```sh
node tools/capacity/cli.mjs inspect --readiness readiness.json --out inspection.json
node tools/capacity/cli.mjs assess --input inspection.json --workload workload.json --out assessment.json
node tools/capacity/cli.mjs report --input inspection.json --workload workload.json --out assessment.html
```

The collector measures its own allocation. Only use `--gateway-container` when
running inside that gateway container; a laptop inventory is not the rig's
allocation. Container CPU and memory account for visible cgroup-v2 ancestors;
cgroup v1, hidden host ancestors and shared-device performance need independent
inspection. No disk throughput benchmark is performed. Outputs never overwrite
existing files. Save historical reports separately; live observations become
stale after five minutes.

Example `workload.json` (assumptions, not measurements):

```json
{
  "targetRps": 50,
  "classes": [
    {"name":"sync","share":0.8,"meanGatewayHoldSeconds":0.5},
    {"name":"stream","share":0.2,"meanGatewayHoldSeconds":10}
  ],
  "desiredFirstTokenMs": 2000,
  "desiredSyncCompletionMs": 3000
}
```

This assumes 120 mean in-flight requests: 40 synchronous requests/s times 0.5 s,
plus 10 streams/s times 10 s. It does not set a safe limit of 120 or prove that
384 slots suffice. Bursts, tail durations, request/response sizes, tokenization,
provider quotas, storage, database capacity and other processes also matter.

The catalog distinguishes compiled defaults from observed values. Only fields
exposed by the operational endpoint are observed; missing values stay unknown.
The initial catalog is intentionally a documented subset of tuning controls,
not a complete inventory of all Pointsman properties. Draft configuration proposals can be exported for review. There is no automatic apply operation.

## Calibration workflow

1. Inventory actual allocation, shared resources, provider rate/token limits and
   database connection budget (including rolling-update surge).
2. Measure representative sync/stream proportions, tokens, server-side holding
   time, cancellation rate and latency goals. Avoid coordinated omission: record
   scheduled arrivals as well as completed work.
3. In an isolated deployment with simulated providers, run bounded normal,
   overload and recovery phases. Preserve offered/admitted/completed/refused
   counts and verify accounting joins, streams, cancellations and zero UNKNOWN.
4. Repeat independently with identical artifacts. A failed accounting or
   streaming check invalidates a performance recommendation.
5. Change one control group at a time and repeat both runs. Include storage and
   provider-delay conditions in the stated operating envelope.

`plan` produces a NONEXECUTABLE draft. The separately invoked Linux reference
recipe (`loopback.py` and `run-pair.py`) runs a reviewed, bounded simulated-provider
pair. `measure` validates its manifests and raw files before assessing paired
operating points. `propose` exports reviewed before/after settings and rollback;
none of these commands applies configuration. See the complete
[tuning guide](../../docs/how-to/capacity-tuning.md) for preparation, execution,
limits and examples. The rig's accepted 50 RPS result is not maximum capacity.

Durability, DENY budget posture, streaming correctness, unknown-delivery handling
and tenant accounting are invariants, not speed settings. A shared stalled disk
cannot be repaired by adding in-flight slots or disabling persistence.

## Validation

```sh
node --test tools/capacity/test-advisor.mjs
cd dashboard
npm run type-check
npm test -- --maxWorkers=1
npm run build
```
