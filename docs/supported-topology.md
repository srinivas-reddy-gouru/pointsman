# Pointsman v1.0.0: supported topology and settings

The supported topology is the one the accepted v1.0.0 24-hour qualification stage ran on 22 and 23 November 2026. Anything outside this page is not established by it. Full image digests are in `ARTIFACT-PINS.json` and `PUBLICATION-DIGESTS.json`.

## Topology

| Component | Supported v1 shape | Image ID |
|---|---|---|
| Ingress | One HAProxy, rendered by `scripts/render_multi_instance.py`: round-robin, readiness checks, request retries 0, no replay of ambiguous sends. Limits 1 CPU and 256 MiB, read-only root, user 65532, all capabilities dropped, no-new-privileges. Binds loopback; terminate TLS at your own edge. | `ae699b2a` |
| Gateway | Two replicas, each with its own durable usage journal volume and model-cache volume | `1394c048`: the endurance-tested `a4c11a1e` plus the UBI EULA file only |
| PostgreSQL | One instance, shared by both replicas | `1ede00fe` |
| Counter Redis | One persistent instance with ACL, the shared budget and limit authority | `767df94c` |
| Cache Redis | One instance for the semantic and identity cache, 4 GiB limit | `7544e6b5` |
| Learner (policy-service) | One process, single worker by invariant | `cf5b8574` |
| Dashboard | One nginx container serving the console and proxying `/admin/` and `/v1/` to the ingress | `c3bfa2c9`; covered by packaged checks, not by the 24-hour stage |
| Monitoring | Prometheus, Grafana, OTel collector, Tempo | Covered by packaged checks, not by the 24-hour stage. RedisInsight is a development tool, built locally and not published. |

All on one Linux amd64 host. Tempo needs x86-64-v2.

## Settings the qualification ran

**Per gateway replica:**

| Setting | Value |
|---|---|
| Memory limit | 2560 MiB (the v1 overlay) |
| CPUs | 4 dedicated cores per replica on the qualification host |
| Heap | The image's own settings under the v1 profile |
| `POINTSMAN_BUDGET_FAILURE_MODE` | `deny` |
| `POINTSMAN_BUDGET_FENCE_STORE_CHECKS` | `enforce` |
| `POINTSMAN_CACHE_L2_STORE_CHECKS` | `enforce` |
| `POINTSMAN_BUDGET_MANIFEST_ENABLED` | `true` |
| `POINTSMAN_BUDGET_RECONCILE_APPLY_ENABLED` | `true` |
| `POINTSMAN_BUDGET_RECONCILE_TRANSACTION_FIRST` | `true` |
| `POINTSMAN_USAGE_JOURNAL_DIRECTORY` | `/data/usage`, a separate volume per replica |
| `POINTSMAN_USAGE_JOURNAL_REQUIRE_VOLUME` | `true` |
| `POINTSMAN_TOKENS_MODE` | `tokenizer` |
| `POINTSMAN_CACHE_EMBEDDER` | `minilm`, with `POINTSMAN_CACHE_REQUIRE_SEMANTIC=true` |
| `POINTSMAN_CACHE_L2_TTLHOURS` | `1` |
| `POINTSMAN_OBSERVABILITY_OTEL_ENABLED` | `false` |
| `POINTSMAN_JEV_ENABLED` | `false` |
| `POINTSMAN_DATAPATH_TREE_ENABLED` | `false` |

**The eight qualified-overlay settings** (`docker-compose.qualified.yml`, enforced by `pin_deployment.py`):

| Setting | Value |
|---|---|
| `POINTSMAN_INTAKE_MAX_IN_FLIGHT` | 384 |
| `POINTSMAN_USAGE_JOURNAL_ADMISSION_MAX_WAITERS` | 256 |
| `POINTSMAN_USAGE_JOURNAL_ADMISSION_WAIT_MS` | 6000 |
| `POINTSMAN_USAGE_JOURNAL_IO_CONCURRENCY` | 48 |
| `POINTSMAN_USAGE_REFUSAL_EVIDENCE_ENABLED` | true |
| `POINTSMAN_DATABASE_CONNECTION_TIMEOUT_MS` | 2000 |
| `POINTSMAN_BUDGET_MANIFEST_PREPARE_DEADLINE_MS` | 2000 |
| `REDIS_COUNTER_COMMAND_TIMEOUT_MS` | 1000 |

**The cache command timeout** stayed at the 50 ms default. See KI-V1-4 in [KNOWN-ISSUES-v1.0.0](limitations.md).

### Qualification-only settings: do not copy

| Setting | Why it was set |
|---|---|
| `POINTSMAN_EGRESS_ALLOWED_PRIVATE=wiremock` | Lets the gateway reach the simulated provider |
| `CacheService` DEBUG logging | Counts individual cache failures for evidence. Use INFO in production. |
| `-XX:NativeMemoryTracking=summary` | Diagnostic memory sampling |
| Two routing groups, `load-bal` and `load-cost`, using the `bandit` strategy over two copies of one simulated model | These exercised the routing path for correctness, accounting and latency. They are not evidence of adaptive cost or quality benefit. Cost-only and balanced Thompson bandit routing are stable and opt-in. |
| Host CPU pinning | Measurement isolation on the qualification host |

## Workload the qualification covers

| Item | Value |
|---|---|
| Rate | 50 requests a second in total, about 25 per replica, for 24.05 hours |
| Requests | 4,326,001 |
| Mix | synchronous, cached, short streams, long streams of about 6.8 s, large streams, synchronous cancels, short-stream cancels, and group routing |
| Providers | Simulated only |
| Result | 0 UNKNOWN dispatches; RECONCILED accounting; every latency cohort within bound; each replica within its frozen resource policy, peaks 1,540.5 and 1,571.8 MiB |

## Not established by the qualification

- **High availability:** one host, one proxy, one PostgreSQL, one counter Redis, one cache Redis and one learner. The proxy is a single point of failure.
- **Two-replica fault recovery:** no fault stage was run on this release. Bounded multi-instance checks, 123 checks run twice, covered restart, failover and counter fail-closed behaviour; they are not an endurance result.
- **Cancelled long streams:** the 24-hour stage did not exercise them. See [CANCELLATION-AND-BILLING-GUIDANCE](cancellation-and-billing.md).
- **Throughput:** maximum throughput, and any rate other than 50 requests a second.
- **Other conditions:** other hosts, disks, prompt sizes, stream lengths and real-provider latency.
- **One gateway:** a single-gateway deployment is not the v1 qualified shape. The earlier v22q 24-hour stage qualified a single gateway on a different candidate, and that result does not transfer.
- **Other optional features:** LinTS, quality-guarded routing, judges, cascades and Jev remain experimental and outside this qualification.
- **Tracing:** it was off during the 24-hour stage. The packaged monitoring checks tested it separately.

Size your own deployment from measurements, and validate it twice with your own workload before relying on it.
