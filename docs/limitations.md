# Pointsman v1.0.0: known issues and documented limitations

These are the current v1.0.0 limitations and operator actions. The settlement contract is in `docs/known-issues.md`.

## v1 limitations from the qualification

| ID | Issue | Effect | Operator action |
|---|---|---|---|
| KI-V1-1 | **No high availability.** The qualified shape runs on one host, with one proxy, one PostgreSQL, one counter Redis, one cache Redis and one learner. | Losing the host, its disk or the proxy stops service | Design separate failure domains yourself; they are not qualified |
| KI-V1-2 | **Two-replica fault recovery not qualified by endurance.** Bounded checks covered restart, failover and counter fail-closed behaviour; no fault stage ran on this release. | Requests already on a failed replica can fail; the proxy does not replay them. Admin browser sessions must log in again. | Test recovery in your environment; follow the multi-instance guide |
| KI-V1-3 | **Cancelled streams are charged an estimate.** In synthetic trials it was 2 chunks below provider-written output; real-provider billing is not established. Not exercised in the 24-hour stage. | Gateway spend can differ from the provider bill | See [CANCELLATION-AND-BILLING-GUIDANCE](cancellation-and-billing.md) |
| KI-V1-4 | **Semantic-cache timeouts.** About 94 lookup and 86 store timeouts per million L2 operations, 21 to 39 times the earlier single-gateway rate. Failures were correlated across replicas, consistent with a shared trigger; the cause is not established. No correctness failure observed. | A timeout can add a provider call or drop a cache store | Monitor cache errors and dropped stores; alert on growth |
| KI-V1-5 | **Simulated providers only for endurance.** Real-provider invoices are not reconciled. The paid smoke, 12 calls and $0.001688 accounted, was not reconciled against an invoice. | Real-provider latency and billing behaviour are your environment's | Reconcile invoices; measure with your providers |
| KI-V1-6 | **No capacity claim.** The result covers 50 requests a second on the qualification host. | Other rates, hosts and workloads are unmeasured | Measure, then validate twice |
| KI-V1-7 | **Monitoring and dashboard images were not in the 24-hour stage.** Prometheus, Grafana, OTel collector, Tempo and the development RedisInsight image (not published) were covered by packaged monitoring checks, 196 checks run twice; the dashboard by its own packaged deployment check, run twice. | Their long-run behaviour is not established | Watch them like any new component |
| KI-V1-8 | **Dashboard `libxml2` CVE-2026-86144: resolved in the release images.** A scan of the earlier dashboard image found it; the released dashboard image carries the fixed 2.13.9-r3. | None for the released image | Deploy the dashboard by its released digest |
| KI-V1-9 | **Retained security findings.** 106 occurrences in gateway, postgres, redisinsight and grafana, each with an exact-artifact assessment. See [SECURITY-REVIEW-v1.0.0](security-review.md). | Assessments hold only within their artifact, feature and configuration boundaries | Do not enable the features they rely on being absent, such as Grafana internal tracing or unsigned plugins |
| KI-V1-10 | **First use of a tenant budget can refuse briefly.** Concurrent first requests may get `503 budget_recovering` for about a second. The 24-hour stage had 4, all in warmup. | A few retryable refusals at start | Retry with backoff |
| KI-V1-11 | **The admin API can answer 503 for a few seconds after the replicas restart.** The proxy sends the admin API and client traffic to separate backends and re-admits each replica in each after two passing checks, so `/actuator/health/readiness` can answer 200 while the admin backend has no replica yet. Found by a bundle installation test on 25 November 2026. | `503 No server is available` from the admin API, briefly | Repeat the admin request until it returns 200 (rollback step 5) |

## Additional operating limitations

| ID | Status in v1.0.0 | Summary |
|---|---|---|
| KI-5 | Documented limitation | A streamed tool call is not delivered progressively |
| KI-7 | Documented limitation | Every counter Redis restart refuses budgeted traffic until an operator attests the held budgets |
| KI-9 | OPEN | The cache Redis store fills at about 21 KB per document; when it is full, the store checks close L2 writes |
| KI-10 | Repaired | Semantic reuse is approximate. Use exact caching or `X-Cache-Control: no-store` where approximate reuse is unacceptable. |
| KI-11 | Documented limitation | A sudden counter-store latency jump near its 1,000 ms deadline refuses a few seconds of capped traffic with `503 budget_unverifiable` |
| KI-4 | Documented behavior | A stored unruled guardrail parameter blocks its organisation's next tenant write |
| KI-1, KI-3 | Open, unreproduced | Rare test-suite failures under full-estate load; no production effect has been shown |

## Behaviour to know about

- **No in-place downgrade.** Recovery from a failed or unwanted upgrade is a restore of the verified stopped-write backup, then budget attestation.
- **No upgrade path from v0.x.** v1 is the initial supported installation.
- **First boot downloads** the DJL native libraries, about 438 MB, from `publish.djl.ai` into the model-cache volume. Offline installation is not tested.
- **Admin browser sessions** are local to a replica.
- **Database growth** is about 13 GiB a day at 50 requests a second. The billing ledger is kept 730 days by default.
- **Image input** (`image_url`) is refused in tokenizer mode with `400 unsupported_request_control`.
- **Some cost rules cannot be represented** by the reservation manifest: root-scope cost rules and platform cost ceilings get `503 accounting_unavailable`.
- **Stable, opt-in routing:** cost-only and balanced Thompson bandit routing; weighted-random remains the default.
- **Experimental features are opt-in:** LinTS, quality-guarded routing, judges, cascades and Jev.

## Deployment and recovery
A counter-store restart or trust-epoch change can refuse capped traffic with `budget_recovering` until the documented recovery and independent spend attestation are complete. A database backup alone cannot prove spend lost with counter state. An operator must not clear counters or restart with empty state to make refusals disappear. See [operations](operating-notes.md) and [journal epochs](operations/journal-epochs.md).

An abrupt increase in counter latency near its deadline can briefly produce `budget_unverifiable` refusals for capped traffic even when ordinary health checks still succeed. Cache Redis and counter Redis have separate clients and failure policies. Cache fail-open does not authorize budget fail-open.

## Streaming, tools and accounting
The API supports a documented Chat Completions subset. It is not a blanket implementation of every OpenAI API. Pointsman forwards supported tool-call structures; it does not execute tools.

Streamed tool-call delivery may be buffered rather than progressively emitted. Enforced whole-response output checks also require buffering and replay. This changes time to first byte and memory needs; do not promise token-by-token output for every policy/response combination.

HTTP 200 means the stream began, not that it completed or produced a good answer. Analytics uses recorded statuses while dispatch records terminal outcomes separately. A late failure cannot retract bytes already received. Cancellation before headers is not proof that the provider did no work. Estimated or provider-reported usage priced by the gateway is not an independently verified provider invoice.

## Cache correctness and capacity
Semantic similarity is approximate. Lexical checks reject some unsafe matches, including changed significant terms, but do not prove equivalent meaning or factual correctness. Applications needing strict equivalence should use exact reuse or disable reuse for those requests.

Cache capacity depends on response size, embeddings and index overhead as well as document count. A document limit larger than available memory does not protect write availability. Saturation can make store checks close L2 writes; the gateway can continue with misses while provider traffic and spend increase. Size TTL and memory for the working set and monitor write admission.

For the current cache-timeout observations, see KI-V1-4 above. The correlated failures are consistent with a shared trigger; their cause is not established.

## Adaptive routing and quality
Cost-only and balanced Thompson bandit routing are stable, opt-in features. LinTS, quality-guarded policies, judges/cascades and Jev remain experimental and opt-in. The default is weighted-random routing. Operational completion, latency and cost signals are not answer-quality labels. A separate coding/extraction comparison did not establish an adaptive advantage; there is no quality-preserving savings claim.

Quality evidence has a specific model version, task, rubric and validity window. A qualified candidate for one scope is not universally correct. Auxiliary experimental judge calls have a narrower identity-evidence contract than ordinary serving calls and are outside the supported default path.

The in-process cost sampler loses its learned state on gateway restart. Balanced learning uses a separate durable policy service. That service supports one worker and has no independent authentication boundary; it must remain on a private network. See [adaptive routing](design/adaptive-routing.md) and [policy service design](design/policy-service.md).

## Authorization and scope policies
Scoped administrative authorization is enabled by default. The stored scope-tree request path is separately opt-in; application requests default to the fixed organization/application/user/key policy path. Authored team controls do not become live merely because the team or its preview exists.

The current policy implementation has these boundaries:

| Area | Limit | Operational implication |
|---|---|---|
| Generic policy vocabulary | Only `allowed_models` with intersection | Use the separate limit/guardrail machinery for other controls |
| Stored `PRINCIPAL` rows | Authorable and previewable; live requests use the legacy user contribution | A principal preview is not proof of live enforcement |
| Credential rows on a tree path | Live composition takes the first matching row root-first; preview can compose several | Do not assume stacked credential rows are cumulative live restrictions |
| `enforced_on_request_path` | Reports the feature flag | Does not prove per-subject enforcement or absence of fallback |
| Compatibility fallbacks | Existing admin gates may use legacy authorization; tree policy may use the fixed calculator | Authored-only restrictions are not guaranteed during fallback |

Read [authorization design](design/authorization.md) and verify representative allowed and denied requests before relying on stored-tree policies.

## Security and configuration
Guardrails are configurable controls with false positives and false negatives, not proof against prompt injection or sensitive-data disclosure. External checks and hosted embedding/context services can receive content; evaluate their data handling separately.

Some guardrail parameters cannot safely change through a lower scope or hot-reload path. A legacy tenant override with an unrulable parameter can block a later tenant write until it is corrected. Use the supported administrative workflow and effective-policy reads.

Provider destination checks do not replace network egress isolation. Administrative access is powerful, public health/metrics endpoints disclose operational information, and a secret placed under an unrecognized extra-header name may still be stored in plaintext. See the [security posture](security.md) before exposing the gateway.
