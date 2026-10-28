# Release scope and qualification

The v1 candidate completed local release qualification on **28 October 2026**. Publication and a released version/tag are separate steps. This page describes the accepted scope and observations; it is not a claim that every deployment or optional integration has been qualified.

## Supported scope

The accepted deployment is the documented **single-instance v1 Compose profile** and its [Chat Completions subset](reference/compatibility.md). The qualified source is `e71e5da8ad7186aaa4962d331c6ddfd7a9c8320b`; later documentation changes do not expand runtime acceptance.

Weighted-random is the default routing strategy. Adaptive cost/balanced routing, LinTS, quality-guarded profiles, judges/cascades and Jev are experimental, opt-in paths. They remain subject to tenant, credential, budget and accounting constraints.

## Qualification summary

The final requirement review recorded **113 accepted cases, 10 approved exclusions, and zero pending release-blocking cases**. Some acceptance reuses applicable earlier evidence; this does not mean all 113 cases were freshly executed.

| Stage | Measured result |
|---|---|
| 12-hour healthy stage | 2,160,000 scheduled attempts; all 12 adaptive and 14 resource checks passed; exact accounting and cleanup |
| 24-hour healthy stage | 4,320,000 scheduled attempts; all 12 adaptive and 14 resource checks passed; no unexplained outcomes or reconciliation violations; journal drained |
| 24-hour resource/cleanup review | No observed OOM or container restarts; owned run resources stopped; log coverage and sealed evidence identities verified |

Attempts include deliberate client cancellation, not only successful responses. The 24-hour stage ran at a measured 50 scheduled attempts per second under its frozen workload/profile. These numbers are not a general maximum-throughput benchmark.

For gateway timing, read the separate [latency and benchmark breakdown](performance.md). Endurance response latencies include simulated provider time and are not gateway-overhead measurements.

## Observations that remain disclosed

The 24-hour stage recorded **29 lookup and 19 asynchronous cache-store Redis timeouts at the 50 ms cache operation bound**. The 12-hour stage recorded 14 and 9 respectively, plus one FT.INFO fallback. No unexpected client outcomes, accounting discrepancy or frozen service-bound failure was observed from them. The underlying latency/jitter cause is not established. There is no zero-cache-error claim.

A legacy fixed-512-MiB diagnostic remained failed, and a natural-reclaim/drain-pressure observation remained incomplete. Neither was a governing acceptance dependency. The governing resource policy was frozen at a 640 MiB heap and 2.5 GiB gateway container before the healthy stages; no threshold was relaxed and no fault exception applied to them. An earlier chain stopped on a tooling path-normalization defect; its failure was retained and independently reassessed before a separately authorized continuation.

A separate 1,776-request real-provider comparison did **not** establish an adaptive advantage: both compared routers selected the same model throughout evaluation. This release makes no quality-preserving savings or superiority claim.

## Limits of the claim

Qualification does not establish multi-instance high availability, zero-downtime upgrades, multi-region resilience, provider-invoice accuracy or performance above the measured profile. Shared-vCPU infrastructure is not a dedicated physical-core guarantee.

HTTP 200 does not establish that a stream completed. Semantic similarity is not exact equivalence. A database backup does not establish spend lost with counter state; recovery requires independent evidence and the documented procedure. Model capabilities, credentials and optional external services remain deployment-specific.

Read [deployment](how-to/deploy.md), [known issues](known-issues.md), [security](security.md) and [architecture](design/README.md) before evaluating or operating Pointsman.
