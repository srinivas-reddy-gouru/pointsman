# Known Issues

For the current accepted scope, start with [release status](release-status.md) and the
v1.0.0 limitations directly below. The
[October qualification record](project/record/qualification-final-2026-10-28.md) and the
[September benchmarks](benchmarks.md) retain their original profiles. The dated
investigations further down retain their own evidence and status.

## v1.0.0 limitations

These are the limitations of v1.0.0 as qualified on 23 November 2026. Where an older
entry below disagrees, this section is current.

| ID | Limitation | Effect | Operator action |
|---|---|---|---|
| KI-V1-1 | **No high availability.** The qualified shape runs on one host with one proxy, one PostgreSQL, one counter Redis, one cache Redis and one learner. | Losing the host, its disk or the proxy stops service. | Design separate failure domains yourself; they are not qualified. |
| KI-V1-2 | **Two-replica fault recovery is not qualified by endurance.** Bounded checks covered restart, failover and counter fail-closed behaviour; no fault stage ran on this release. | Requests already on a failed replica can fail; the proxy does not replay them. Admin browser sessions must log in again. | Test recovery in your environment; follow the [multi-instance guide](multi-instance.md). |
| KI-V1-3 | **Cancelled streams are charged an estimate.** In synthetic trials it was 2 chunks below provider-written output; real-provider billing is not established. The 24-hour stage did not exercise cancellation. | Gateway spend can differ from the provider bill. | Reconcile against provider invoices. |
| KI-V1-4 | **Semantic-cache command timeouts.** About 94 lookup and 86 store timeouts per million L2 operations, 21 to 39 times the earlier single-gateway rate. Failures were correlated across replicas, consistent with a shared trigger; the cause is not established. No correctness failure was observed. | A timeout can add a provider call or drop a cache store. | Alert on cache errors and dropped stores. |
| KI-V1-5 | **Simulated providers only for endurance.** A 12-call real-provider smoke was accounted but not reconciled against an invoice. | Real-provider latency and billing are your environment's. | Reconcile invoices; measure with your providers. |
| KI-V1-6 | **No capacity claim** beyond 50 requests a second on the qualification host. | Other rates, hosts and workloads are unmeasured. | Measure, then validate twice. |
| KI-V1-7 | **Monitoring and dashboard images were not in the 24-hour stage.** They are covered by packaged checks. | Their long-run behaviour is not established. | Watch them like any new component. |
| KI-V1-8 | **Dashboard `libxml2` CVE-2026-86144: resolved in the release images.** The scan of the earlier dashboard image found it; the released dashboard image carries the fixed 2.13.9-r3. | None for the released image. | Deploy the dashboard by its released digest. |
| KI-V1-9 | **Retained scanner findings.** 106 occurrences in gateway, postgres, redisinsight and grafana, each assessed for its exact artifact; see [security posture](security.md). | Assessments hold only within their artifact, feature and configuration boundaries. | Do not enable features they rely on being absent. |
| KI-V1-10 | **First use of a tenant budget can refuse briefly.** Concurrent first requests may get `503 budget_recovering` for about a second; the stage had 4, all in warmup. | A few retryable refusals at start. | Retry with backoff. |

Entries below that still apply to v1.0.0: KI-4, KI-5, KI-7, KI-9, KI-10 and KI-11.
KI-1 and KI-3 are rare test-suite failures with no production effect shown.

> Live issues that are understood but not closed. Each entry records what was **proven**, what was
> **eliminated**, and what remains **unknown** — so the next person resumes from the evidence instead of
> re-diagnosing from scratch. Status legend: **OPEN** (reproducible or recurring, unfixed) ·
> **OPEN-UNREPRODUCED** (observed, cause not yet named) · **MITIGATED** (symptom handled, cause open) ·
> **CLOSED** (cause named and fixed). Severity: 🔴 correctness/money/security · 🟠 availability/behavior ·
> 🟡 developer-experience.

## Release interpretation — 28 October 2026

The dated investigations below remain intact. Use [launch status](launch-status.md)
for the current candidate and accepted v1 scope; an old OPEN or CLOSED label is not
by itself a verdict on a newer image.

The October local qualification was complete (113 accepted, 10 owner-approved
exclusions, zero pending release-blocking cases). Limitations carried into that
qualified scope:

- Adaptive routing and quality/Jev features are experimental and opt-in. The O2
  coding/extraction experiment did not demonstrate adaptive cost/quality benefits.
- Analytics uses recorded HTTP statuses. A successful status does not establish
  stream completion or answer quality; missing statuses are not confirmed successes.
  The serving dispatch records a terminal outcome separately.
- Final internal settlement/cache/learning decisions use the final usage-trust
  verdict. A late stream failure cannot rewrite bytes already received by a caller.
- Cancellation before response headers is not proof of zero upstream work or charge.
  Model-reported usage priced by the gateway is not an independently verified invoice.
- Auxiliary experimental judge calls have a narrower identity-evidence contract than
  ordinary serving calls. They are not part of the supported default release path.
- The supported release topology is one gateway instance. Recovery after a counter
  loss remains the documented manual attestation procedure.
- Cache Redis command timeouts occurred during both healthy endurance stages:
  14 lookup / 9 async-store in 12 hours and 29 / 19 in 24 hours, at 50 ms. One
  FT.INFO fallback occurred in 12 hours, with none additional in 24 hours. No
  unexpected client outcome, accounting discrepancy or frozen service-bound
  failure was observed. The underlying Redis latency/jitter cause remains unknown;
  lookup failure can add a provider call and a store failure loses that insertion.
- The legacy endurance diagnostic remains FAIL and natural-reclaim/drain-pressure
  observations remain INCOMPLETE. They were not frozen acceptance dependencies.
  Original failed-chain receipts and their bounded offline tooling reassessment
  remain preserved; the healthy stages used no fault exception.


---

## KI-1 🟡 OPEN-UNREPRODUCED — `StreamingErrorEventTest` fails rarely under full-estate load

**Symptom.** In a full `./mvnw test` run, two of the three methods in
`dev.pointsman.gateway.api.StreamingErrorEventTest` fail together, each getting
`all_allowed_models_unavailable` instead of the stream their own WireMock stub set up:

- `midStreamFailureDeliversAnInBandErrorEventAndNoDone` — expected the body to contain `"Hel"`
- `aSuccessfulStreamEndsWithDoneAndCarriesNoErrorEvent` — expected `[DONE]`

The third method, `upstream401OnAStreamRequestEmitsTheSanitizedProviderAuthEvent`, **passes** —
note that it *already asserts* `all_allowed_models_unavailable`, so it would pass for the wrong
reason under any cause that exhausts the ladder.

**Observed frequency: 1 failure in 10 estate runs (~10%).** The single occurrence was during the P6b
review (run 2 of 3). It has not recurred in the 7 runs since, including 4 deliberately instrumented
reproduction attempts. It is NOT the ~1-in-3 rate an early 3-run window suggested.

### Eliminated (proven, do not re-investigate)

| Candidate | Verdict | Evidence |
|---|---|---|
| Circuit-breaker state leaking **between classes** | **eliminated** | Identity experiment: 8 test classes logged 8 DISTINCT `System.identityHashCode(CircuitBreakerRegistry)` values in one estate run. Each class gets its own context, so its own registry. No predecessor can reach it. |
| Circuit-breaker state leaking **within the class** | **eliminated** | The class runs 5/5 green standalone. Standalone is the REDDER condition — methods run closer together, landing more firmly inside the 10s `wait-duration-in-open-state`. Green there refutes it. Independently: opening a breaker needs ≥5 calls at >50% failure (`minimum-number-of-calls: 5`), and the whole class makes ~5 mixed calls total. |
| `CooldownCache` contamination | **eliminated** | `pointsman.redis.enabled: false` in the test profile ⇒ `redis == null` ⇒ local-map only ⇒ per-context. Also gated on 429 (`ProviderCallOutcome.cooldownsProvider()` is `instanceof RateLimited`); this class stubs a broken stream, a 401, and a clean stream — no 429. |
| `ProviderHealthRegistry` / quota buckets | **eliminated** | Per-context `@Component`; same isolation argument as the registry. |
| Static mutable state in the call path | **eliminated** | No static mutable fields in `proxy/` or `routing/` — the apparent hits are static *methods*. |

**Conclusion: the failure is not cross-test state leakage.** Every logical channel is closed.

### Best-fit remaining hypothesis (UNCONFIRMED — do not fix on it)

An environmental **first-chunk stream timeout**: `pointsman.fallback.stream-first-chunk-timeout-ms: 10000`.
Under full-estate load (dozens of cached Spring contexts, Tomcat instances, GC pressure) a first chunk
could arrive >10s late; the rung fails, the ladder advances, and since all three providers in this class
point at the same mock, every rung fails → `all_allowed_models_unavailable`.

It uniquely explains the 2-of-3 signature: the only passing method is the one that already expects
exhaustion. **No other hypothesis has explained why that specific method survives.**

Unconfirmed. 4 instrumented estate runs did not reproduce it, so no cause chain was ever captured —
a null result, not counter-evidence (the failure simply never occurred to be measured).

### How the next occurrence names its own cause

**Grep these two lines from the full run log — together they name the cause.**

1. **Per-rung (the decisive one, and it already existed).** `ModelRouter` logs every failed attempt,
   and the streaming path logs pre-first-byte failures specifically:

   ```
   [ladder/stream] attempt N (deployment) failed pre-first-byte [type]: message     # ModelRouter:624
   [ladder]        attempt N (deployment) failed [type]: message                    # ModelRouter:363
   ```

   A first-chunk timeout on rung 1 shows up **here**, with its reason.

2. **Aggregate at exhaustion (added by this slice).** One WARN at the single point every exhaustion
   funnels through:

   ```
   [ladder-exhausted] every candidate failed — attempted=[…] deployments=[…] terminalCause=…
   ```

   `terminalCause` is the bounded, secret-safe chain from `describeFailureChain`. Note it is the
   **terminal** (last rung's) failure — for KI-1 the *first* rung is the interesting one, which is why
   the per-rung lines above are the primary evidence and this line is the summary.

Read together: `ReadTimeout` / a pre-first-byte timeout confirms the hypothesis above,
`ConnectException` points at a port/WireMock-lifecycle bug, a 404/no-stub-match points at a stubbing
race. That recurrence is the reproduction that earns a targeted fix.

> **Capture the FULL log next time.** The original failing run's output was piped through `grep` and
> only the summary line was kept, so the per-rung reasons — which were almost certainly present — were
> lost. Run the estate with output redirected to a file (`./mvnw test > run.log 2>&1`) so a failure is
> diagnosable after the fact instead of needing to be re-caught at ~10%.

**Do not fix before the cause is named.** Four confident diagnoses have already been wrong here
(`ProviderHealthRegistry`, `CooldownCache`, breaker leakage, and the still-unconfirmed timeout).

### Not a fix for this (related, deliberately separate)

`StreamingErrorEventTest` gained a reset-on-entry (`CircuitBreaker::reset` + `cooldownCache.clearAll()`),
and `ResilienceStateIsolationTest` pins that invariant. Those are **convention-consistency + a real
guarded invariant** — the class was a genuine omission from the idiom its peers follow, and intra-class
breaker leakage IS reproducible (mutation → HTTP 503). Neither is the fix for KI-1: KI-1 is not
breaker-caused. See `docs/project/plans/five-axis-plan.md` — a load-dependent, non-deterministic failure is
exactly the RESOURCE/TIME blind spot recorded there.

---

## KI-2 🟡 OPEN — reuse hypothesis FALSIFIED (2026-07-29); the live entry is now [KI-3](#ki-3)

**Symptom.** In a full `./mvnw test` run (retention-c gate, run #2 of 4, 2026-07-24),
`sampledRateFlipsTheExactnessFlag` errored with
`ResourceAccessException: Connection prematurely closed BEFORE response` (reactor-netty
`PrematureCloseException`) on a GET to its **own** `@LocalServerPort`, ~0.1s into the request.

**Observed frequency: 1 failure in ~10 estate runs (~10%)** since the test landed with UX-1
(estates: UX-1 ×2, UX-2 ×4, UX-3 ×2, retention-c ×4 — one failure). Same order of magnitude as KI-1.

### Eliminated (proven, do not re-investigate)

1. **The failing slice's diff** — retention-c touched `retention/` + one unrelated test class; the
   flaked test and its endpoint were untouched, and the same tree passed runs #1, #3, #4.
2. **Deterministic breakage** — isolated `-Dtest=OpsGuardrailHealthSampledApiTest`: **5/5 clean**.

### Unknown

Whether the closed connection was a stale keep-alive reuse (JVM-wide keep-alive cache spanning
~90 cached contexts and recycled ephemeral ports) or server-side socket churn. The
`TestClientNoReuse` seam (landed with this entry) removes the *client reuse* mechanism — as a
structural simplification, NOT a claimed fix: per-request tests get zero value from pooled
keep-alive connections (the RNG-supplier/TestClock family — ambient shared state removed on its
own merits). **If KI-2 recurs after the seam, the reuse hypothesis is falsified** — record it
here; that is worth more than a tolerated exception.

**THE CLAUSE FIRED (2026-07-29).** The family recurred with the seam in place: the CORE-2c
gate's first estate pair hit the same reactor-netty client signature, `TestClientNoReuse`
visibly in both failing stacks. Client connection reuse is therefore ELIMINATED as the
mechanism - the hypothesis was wrong, which is the more valuable outcome this entry was
written to be able to record. What was learned, what remains unknown, the incident roster,
and the go-forward gate policy now live in KI-3 below; this entry stays as the record of the
falsified hypothesis and of the seam (which stays: it was justified as simplification on its
own merits, not as a fix).

---

<a id="ki-3"></a>

## KI-3 🟡 OPEN-UNREPRODUCED — reactor-netty test-client transport failures under full-estate load

**The family entry.** KI-2's single incident belongs here; this entry names the shared
signature, keeps the roster of incidents, and records what KI-2's falsification taught.

**Signature.** In a FULL `./mvnw test` run only - never standalone - a test's HTTP call to
its OWN `@LocalServerPort` fails with a reactor-netty client-side transport error, within the
first fraction of a second of the request, with `TestClientNoReuse` in the stack. The
exception CLASS varies; the shape (own port, client transport layer, estate load, instant
failure) is the signature.

**Incident roster:**

| Date | Gate | Test(s) | Exception |
|---|---|---|---|
| 2026-07-24 | retention-c, run 2/4 | `OpsGuardrailHealthSampledApiTest` | `PrematureCloseException`: connection prematurely closed BEFORE response |
| 2026-07-29 | CORE-2c, pair 1 | `CacheHitBudgetRefundTest` + `MistralModerationMonitorApiTest` (same run) | `IOException`: empty headers are not allowed |

**Deliberately excluded:** the CORE-1b gate's `GuardrailDryRunApiTest` failures
(`invalid version format: SSH-2.0-OPENSSH_9.6P1`). That is a random-port collision with a
live SSH daemon - something ELSE was listening on the port the test claimed - an
environmental collision, not a client race. Folding it in would blur an otherwise clean
signature.

**Frequency.** Two affected runs across roughly 35 full-estate runs since UX-1 (order of
1-in-15 to 1-in-20, same magnitude as KI-1). One affected run in the roughly 20 runs since
the `TestClientNoReuse` seam landed.

### Eliminated (proven, do not re-investigate)

1. **Client connection reuse** - the KI-2 hypothesis, now FALSIFIED by design: the seam
   removed pooled keep-alive reuse, and the family recurred with the seam in place and in
   the failing stacks. Whatever closes or corrupts these connections, it is not stale
   client-side keep-alive reuse.
2. **The slice under test** - in both incidents the failing tests were untouched by the
   diff, and the identical tree passed the sibling runs of the same gate.
3. **Deterministic breakage** - both victims run clean in isolation (KI-2's 5/5; CORE-2c's
   pair 2 clean on the same tree).

### Unknown

The actual mechanism. Remaining candidates, none evidenced yet: server-side socket churn or
accept-queue pressure under ~100 cached Spring contexts; ephemeral-port recycling colliding
with sockets in TIME_WAIT; resource exhaustion (fds, native buffers) in the shared JVM under
estate load. The varying exception class suggests the failure is upstream of the HTTP layer.

### Next occurrence

Capture the FULL run log (`./mvnw test > run.log 2>&1`, the KI-1 lesson). Record: exception
class, victim test, whether the server side logged ANYTHING for the request (a server-silent
failure points at connect/accept; a server-visible one at mid-request teardown), and the
run's context count. Each incident adds a roster row here even when the pair is killed.

**Gate policy (unchanged): KI-1 remains the ONLY tolerated variance.** A KI-3 occurrence
fails the gate, kills the pair, and demands a fresh x2 - exactly as the CORE-2c gate did.

---

## KI-4 🟢 ACCEPTED — a stored UNRULED guardrail param blocks its org's next tenant write

Introduced deliberately by `d06444d` (lying controls, finding 1). Recorded so nobody meets it
cold and mistakes an intended refusal for a regression.

**What happens.** `GuardrailTenantSettingsService.update` now refuses a tenant write carrying a
param whose descriptor declares `Clamp.UNRULED` - six params across five rules (both PII rules'
`types`, Azure's `categories` and `severity-threshold`, Mistral and OpenAI `categories`). If an
organisation already has one of those params STORED from before the refusal existed, an admin
who reads the row and writes it back unchanged now gets a 400 until the param leaves the body.

**Why it is accepted rather than fixed.** The stored value never did anything: UNRULED means the
resolver has no ruled way to compose it, so the data plane reads the global value regardless.
The refusal makes that visible at the moment someone tries to rely on it, which is the whole
point of the fix. Failing loudly beats the previous behaviour of accepting the write and
silently ignoring it.

**Reach.** Nothing in the repository hits this - no test does a GET-then-PUT of these params, and
the tenant surface's read block carries the GLOBAL value, so the params do not round-trip through
the UI. It is reachable only in a deployment that wrote one of them before `d06444d`.

**If it needs closing later** (only if such rows are found in a real deployment): a one-time
migration dropping UNRULED keys from `guardrail_tenant_settings.params` is the honest fix,
because it deletes data that was never read. Do not soften the refusal to accommodate the rows.

---

## KI-5 🟠 OPEN (accepted, by ruling) — a streamed tool call has no progressive delivery

**Symptom.** Against OpenAI directly, a client streaming a tool call sees `function.name`
immediately and the arguments accumulate progressively, so a UI can render
"calling `get_weather` with…" while it arrives. Through this gateway the client receives **one
assembled tool call** and sees nothing at all until it is complete.

**Cause, proven.** Spring AI buffers tool-call chunks before the gateway ever sees them.
`OpenAiStreamFunctionCallingHelper.merge()` concatenates `arguments` across chunks, because the
library needs a complete call before it could execute one, and `OpenAiChatModel` shares that path
for streaming via `chunkToChatCompletion`. A stub sending OpenAI's genuine four-event
fragmentation produces exactly **one** chunk out of the gateway. The gateway is not discarding
fragments; it never receives them.

**Measured** (`ToolCallStreamLatencyTest`, provider sending 4 chunks 60 ms apart, after warm-up):

| stream | TTFT | provider finished at |
|---|---|---|
| text | 80 ms | 209 ms |
| tool call | **215 ms** | 211 ms |

The number that matters is not the 135 ms delta — it is that **tool-call TTFT tracks the
provider's completion time**. The cost is therefore not a constant: it is the *entire generation
time of the tool call*, so a call with a large arguments payload can cost seconds of
time-to-first-token rather than milliseconds.

**Why it is not being fixed.** Re-fragmenting the assembled call would emit synthetic chunks in a
single burst, at the timing of the assembled call — a wire shape implying a progressive delivery
that did not happen. Manufacturing boundaries that were never on the wire, at moments
corresponding to nothing, is a worse defect than one honest chunk. **Ruled: emit the assembled
call.**

**What would fix it** is bypassing Spring AI's merge and reading the raw stream
(`ReasoningWireCapture` is the precedent for going around the model layer), which is a
substantially larger change than the surrounding work and is not scheduled.

**Eliminated.** Not the mapper (it emits whatever it is handed), not the accumulator, and not the
synthesized delta index — the index is correct precisely *because* the library collapses the
fragments, and `ToolCallRoundTripTest` pins that assumption with instructions not to update the
count if it reddens.

**Obligation.** When tool calling ships (the extractor flip), the README's tool section must name
this limitation rather than leaving it here alone.

---

## KI-6 🔴 CLOSED (2026-08-31) - a budget set through the rules API was NOT enforced during a Redis outage

**Severity is red because it is money, it is the documented door, and it fails in the permissive
direction.** The stated posture is that rate limits fail open and budgets fail CLOSED against the
ledger. For budgets created through the rules API, budgets fail OPEN.

**Symptom.** While `pointsman.redis` is unreachable, a tenant whose cost rule was created via
`POST /admin/organizations/{orgId}/rules` (or the app and scope equivalents) is admitted without
limit, no matter how far over the cap their recorded spend already is.

**Proven, against a real Postgres rather than by reading.** A COST rule of 100.00 at an org scope,
saved in the admin door's own shape, with 500.00 already recorded in `usage_events` for the period:
`LedgerBudgetOracle.withinBudget` returned `true`.

### The cause is a lookup mismatch, not a missing ledger query

`LedgerBudgetOracle.capOf` resolves a cap by a DERIVED rule id:

```java
limitRules.findById(Derivation.limitRuleId(level, "budget", rowId))
```

Only `CoreProjector` writes ids of that shape, from the legacy `budget_usd` columns.
`IdentityAdminService.createLimitRule` saves with `UUID.randomUUID()`. So there are two live ways
to set the same budget and the oracle can only see one:

| how the budget was set | enforced normally | enforced during a Redis outage |
|---|---|---|
| legacy limits surface (projected to a derived id) | yes | yes |
| `POST /admin/.../rules` - the documented rules API | yes | **no, admits** |

Note the middle column: **both shapes enforce correctly in normal operation**, because the rule
engine resolves rules BY SCOPE (`snapshot.rulesAt`) rather than by derived id. Only the outage path
disagrees, which is why nothing about day-to-day behaviour hints at it.

### Why no test caught it

**Every case in `LedgerBudgetOracleTest` seeds through a helper that builds the derived id.** The
fixture only ever constructed the shape that works, so the suite could be complete over the
oracle's logic and still never reach the failing input. This is the third instance of that exact
shape in this codebase, after a replayer test whose fixture always carried usage and a routing test
whose fixture declared no limits.

### Scope of exposure

- **Requires a Redis outage.** With the counter store healthy, both rule shapes enforce correctly.
- **Affects org, app, key and user cost rules created through the rules API.** These are precisely
  the levels the ledger CAN answer for - the queries exist and work.
- **Separately, cost rules counting by a dimension `usage_events` does not carry** (an authored
  tree scope below the tenant, the platform ceiling, model, session) cannot be answered by the
  ledger at all. That is a real second gap, narrower, and is not this issue.

### Mitigation until it is fixed

`pointsman_budget_failclosed_active` counts requests taking the oracle path, and `alert-rules.yml`
alerts on it - so the window is visible even though the enforcement inside it is not. Keeping the
counter store highly available, and running Redis with AOF, keeps the gateway off this path.

### FIXED, same day

`LedgerBudgetOracle` no longer resolves caps by a derived id. It walks the request's scope path and
runs the same `LimitResolver` the engine uses, so **a rule the engine would enforce is a rule the
oracle finds, by construction rather than by two functions being kept in step.** No schema change,
nothing added to the hot write path.

`M-KI6-RULES-DOOR-BUDGET-ENFORCED` pins it, seeded through the admin door's own shape. Proven red
against the old lookup re-expressed in the new structure: both it and the tightest-remaining pin
fail, and the under-cap case stays green.

**The fixture was corrected too, and that was half the bug.** The helper had put EVERY level at the
root scope with an `applies_when` naming CREDENTIAL - a shape `CoreProjector` produces for no level
at all. It passed anyway, because the old oracle read neither the scope nor the applies_when. So
the fixture was wrong in the same direction as the code, and the suite stayed green over a
complete-looking set of cases. It now builds what the projector actually writes: org and app at
their own scope with no applies_when, a key's pinning the credential.

**The residual gap is unchanged and now has an instrument.** Cost rules counting by a dimension
`usage_events` does not carry are still skipped, but each skip increments
`pointsman.budget.oracle.unanswerable` - so a deployment that has them can see that it does,
instead of the caps being silently absent. Closing that one needs a schema change and is a separate
decision.

**Amended 2026-09-12 (September review, G10, ruling R9).** Skipping such a cap is no longer the
only posture. `pointsman.budget.failure-mode` defaults to `deny`, under which a request whose
applicable cap cannot be read from the ledger is refused with a 503 (`budget_unverifiable`)
rather than admitted; `allow` is the behaviour described above. The schema change is still what
would let those caps be ENFORCED during an outage rather than merely refused, so KI-6 stays open.

**Closed in the 13 September launch follow-up.** DENY now refuses every applicable spend cap
when atomic reservation is unavailable, including historically readable caps. The per-model recheck
uses that same rule when the store fails between admission and dispatch. Explicitly uncapped traffic
can still proceed. ALLOW remains a deliberate availability tradeoff, without a hard-spend guarantee.
See [the follow-up record](project/process/launch-readiness-followup.md) for release evidence.

**Amended 2026-09-15 (review of the stores smoke).** DENY still consulted the ledger before refusing: it read the
historical spend sums only to choose between a 402 and a 503, and a stalled soak gateway held every pooled database
connection in them. DENY now decides on the enforcing cost caps resolved from the in-memory rule snapshot and never reads
the ledger during a counter-store outage; unknown applicability refuses. A caller already over a readable cap therefore
receives the 503 `budget_unverifiable`, no longer the 402. ALLOW's ledger reads are bounded by
`pointsman.budget.ledger-fallback-max-concurrent`.

## KI-7 🟠 OPEN (accepted, phase 1 of budget recovery) - every Redis restart refuses budgeted traffic until an operator attests

*19 September, slice S5 in the manual-recovery scope: an attestation records that it covers NO reservation, and an
owed adjustment of a generation older than the attested one is PRESERVED by the applier with its tag fenced - never
re-applied, never voided on the strength of an attested number. That closes one regrant path only: the manifest's
own operations. The ATTESTED NUMBER still regrants whatever it omits - an attestation below the true spend reopens
that difference (corrected 8 October 2026, Step 3 M3). Since Step 3 B3 the gateway refuses an attestation below what
its own durable evidence proves (`GET /admin/budget/trust/{tag}/evidence`, the attestation floor), but spend after the
restored backup is invisible to it: the floor is never a completeness proof. The derived recovery of the design's
section 4.7, which would retire such operations through inclusions, is not implemented.*

**Symptom.** After any counter-store restart, failover, reload or data loss, requests governed by an enforcing cost
rule (block, degrade, throttle) are refused with **503** `budget_recovering`, including after a clean restart that
lost nothing. They stay refused until an operator attests the tag's balances
(`POST /admin/budget/trust/{tag}/attest`). Request and token rate limits, WARN cost rules and identities without a
cost rule are unaffected.

**Why this is the accepted posture.** A lost counter used to read as unspent, so a restart from an older snapshot
re-granted spend silently (the backup-restore drill's failing check). The fence closes that: a missing or stale
counter is never read as zero. What phase 1 does not yet have is the automatic recovery that rebuilds a balance
from durable evidence (budget recovery design 4.7, phase 4), so the only way out of a fence today is an attested
balance. Recovery time for budgeted traffic is therefore operator time.

**The store checks report rather than refuse by default.** The fence detects a new Redis process by `run_id`. It
detects an in-process restore (`RESTORE`, `FLUSHALL`, `SWAPDB`, `DEBUG RELOAD`) or eviction only when the gateway's
Redis user is denied those commands and the server runs `maxmemory-policy noeviction`. The shipped Compose runs one
shared Redis with no ACL user, so those checks fail there. `pointsman.budget.fence.store-checks=report` (the
default) shows the failure on health and on `pointsman.budget.store_checks_failing`; `enforce` refuses budgeted
traffic while a check fails. Closing this needs a dedicated counter Redis with an ACL user, which Compose does not
ship yet.

**An ACL check that cannot be READ is a failure (corrected 16 September 2026).** `ACL DRYRUN` answers a denied
command with an ordinary reply, so an exception from that call means the check did not run - a lost connection, a
server error, an unsupported form - and never that the command is denied. The catch block read the exception's
message as the answer, and since that message is not `OK`, **every inspection failure certified the very ACL it had
failed to inspect**. Unverified is now recorded as a failure (`<COMMAND> denial unverified: <cause>`), so the fence
stays closed until the denials are actually read. Pinned by `BudgetStoreChecksTest.anUnverifiableAclCheckIsAFailure`,
which was itself written twice: the first version stubbed a varargs call that never matched, so it exercised nothing
and still looked plausible.

**A recovering store is re-checked on demand (16 September 2026), which is NOT a change to attestation.** The checks
ran only on `pointsman.budget.fence.store-check-ms` (default 60s), so a counter store that had started answering again
kept budgeted traffic refused until the next sweep - 65.6s in a five-million-row fault run, and in a second run
budgeted traffic did not recover inside the window at all. The counter breaker closing now ASKS for a fresh check:
asynchronous, one at a time per gateway including the scheduled sweep, coalesced across a flapping breaker, and
publishing a pass only on what the check itself found. Measured recovery afterwards, over four five-million-row runs
with removal timed at both ends of the check cycle: 3.2-4.2s on both replicas. This shortens only the case where the
checks had simply not re-run yet. For genuine counter loss the fence still requires an attested balance, so
"recovery time is operator time" above stands unchanged for that case, and KI-7 stays open.

**A limit of attestation.** After an attestation, a cost counter whose period began before it starts only from an
attested balance. A new period starts at zero. A rule created after the attestation, whose current period began
before it, is refused until that counter is attested too: the gateway has no creation time for a rule, so it cannot
prove the counter held no earlier spend.

**Activation across replicas.** A tag's epoch now admits traffic only after PostgreSQL records its activation ACTIVE (budget
recovery design, "Phase 1 correction: epoch activation protocol"). While another replica is activating a tag, a budgeted
request on it may be refused `503 budget_recovering` for a moment and succeed on retry; an activator that stops
mid-activation blocks the tag for up to the 30-second lease. The engine's single rerun after a missing epoch on a replica
that cached ACTIVE is defence in depth: no interleaving the protocol allows reaches it except a real loss, and no test
distinguishes it.

**Also not covered.** Sentinel- and cluster-managed failover are not validated against the fence. That includes a
failover back to a node whose `run_id` was recorded earlier. The shipped topology is a single Redis.

## KI-8 🟢 FIXED 18 September 2026 - an aborted request's error dispatch was denied by security and logged at ERROR

**Found** 17 September 2026 in the two-hour mixed-workload soaks: about 27,500 pairs of `ERROR` lines per replica in two
hours - `Servlet.service() for servlet [dispatcherServlet] threw exception` and `Exception Processing
[ErrorPage[errorCode=..., location=/error]]`, both `jakarta.servlet.ServletException` around
`AuthorizationDeniedException: Access Denied` - none carrying a request id (the container's error dispatch runs without
the request's MDC).

**Cause, by stack.** When a client disconnects from a stream or aborts a request mid-response, Tomcat dispatches the
request to `/error` with `DispatcherType.ERROR`. The data-plane security chain (`SecurityConfig`, chain 2) ends in
`.anyRequest().authenticated()`, and the error dispatch of a `/v1/**` request reaches it without the API-key
authentication the filter established for the original dispatch, so Spring Security denies `/error` and Tomcat logs the
denial at ERROR. It is a consequence of a client that has gone; the request's accounting runs elsewhere and the soaks'
accounting-failure counters stayed at zero, so this is log noise about disconnects, not an accounting or lifecycle
failure. The counts do not match the deliberate-disconnect cohorts one to one (a disconnect is detected on several
paths), which is why the attribution is by stack and not by count.

**Fix (18 September).** Narrower than Spring Security's usual `dispatcherTypeMatchers(ERROR).permitAll()`, and in
the two shapes Tomcat actually produces (`SecurityConfig.errorPageDispatch`): a response not yet committed is
re-dispatched with `DispatcherType.ERROR` and the error path as its URI; a response already committed - the stream a
client left mid-body, this issue's case - is served by an INCLUDE that keeps the original URI, carries the target in
`jakarta.servlet.include.request_uri` and the container's `jakarta.servlet.error.*` attributes. The first version of
the fix covered only the first shape, and the first cancellation smoke still logged 2,252 and 2,012 pairs per replica;
`ErrorDispatchInTomcatTest` (an embedded Tomcat, a servlet that commits then fails) recorded what the chain is really
handed and pins the rule against it. `ErrorDispatchSecurityTest` pins the chain's edges: both container shapes are
not 401/403; a client's own `GET /error` (REQUEST) is still 401; an ERROR dispatch or an error include aimed at
`/internal/**`, an include without the error attributes, and REQUEST/FORWARD/INCLUDE/ASYNC dispatches of `/internal/**`
and the admin-only actuator stay 401. Verified live by the cancellation smoke recorded in the readiness document.
Before the fix the six-hour soak logged 54,143 and 78,132 of these pairs per replica. The companion noise on the same path - `completeWithError` after the
container had already errored the async context, thrown into a Reactor consumer and dropped - WAS fixed in `21456da6`
(a debug line in exactly that state).

## KI-9 🟠 OPEN (finding of the 19 September qualification night) - the semantic-cache L2 store fills at about 21 KB per document and the store checks then close L2 writes

**What happened.** The six-hour mixed soak of 19 September (`44a17e7a`, evidence
`/srv/pointsman-testing/evidence/night-20260919T090953Z/endurance/soak-6h`) was run with the L2 store sized to
1,000,000 documents (`POINTSMAN_CACHE_L2_MAX_DOCUMENTS`) on a 4 GB cache Redis (`allkeys-lru`), to keep L2 writes
open for the whole run. The store reached its memory limit at 10:58, twenty-three minutes into the measured window,
holding about 196,000 documents - about 21 KB per document with its 384-dimension vector and index entries. Eviction
and CPU saturation of the store's single pinned core followed, its configuration read timed out, the cache store
checks failed (`enforce`), and `L2WriteAdmission` CLOSED L2 writes (`store_checks`, then `size_unknown` with the
document count unreadable). The logs reported 445 closures and 445 reopenings on one
replica, and 423 and 424 on the other. **Neither the earlier 6.4-percent calculation
nor its 50-percent replacement establishes whole-window write availability.** Both
are withdrawn pending integration over explicit start/end boundaries with the initial
state and missing-data coverage. The store oscillated at its boundary; the hit cohort's
p99 was 23 ms and that historical run's declared gates passed. Those observations do
not establish that cache writes remained available throughout the run.

**What it means.** `max-documents` bounds nothing when it exceeds what the store's memory holds; the store's memory
is the real ceiling, at about 21 KB per document for this embedder. At the soak's miss rate a six-hour run needs
roughly 16 GB of cache store, or a TTL short enough that the working set fits. The store checks cannot read the
index size while the store is saturated, so the closure persists rather than oscillating - which is the safer
behaviour, and also why the run could not reopen.

**The cause, found 19 September.** The shipped configuration sets no `pointsman.cache.l2.ttl-hours`, so
`CacheProperties.L2` applies its default of **24 hours**. Inside a six-hour run nothing an entry ever expires, so the
store grows monotonically at the miss rate and `max-documents` is the only bound - and a document cap above what the
store's memory holds is not a bound at all. That is why the count kept climbing until memory, not eviction, ended it.

**The two numbers, measured rather than estimated (20 September, `l2-ttl-20260919T235018Z`).** A run with a
one-hour TTL was instrumented against the gateway's own `l2WriteAdmission` health detail rather than against a
document count inferred from key counts:

| | value | how |
|---|---|---|
| write rate into L2 | about **165 documents per second** | 552,783 documents after 58 minutes of traffic at the qualified 200 rps mixed profile |
| cost per document in the store | about **5.8 KB** | 3.25 GB of `used_memory` at 556,440 indexed documents, vector and response entries together |
| steady state at a one-hour TTL | about **600,000 documents, 3.5 GB** | `rate x TTL`, reached at the one-hour mark and flat thereafter |

The earlier figure of 21 KB per document was derived from the saturated run's 4 GB at 196,000 documents and was
wrong: at that point the store was at its memory limit and fragmenting, so the ratio measured pressure, not cost.

**What to do. Bound the store by TIME first, and make the COUNT cap clear the resulting steady state.** With a TTL
the steady-state document count is `miss rate x TTL` and does not grow with the run's length, so:

1. set `POINTSMAN_CACHE_L2_TTL_HOURS` to the window the workload needs (one hour is the floor: the setting is an
   integer number of hours);
2. size the store's memory above `rate x TTL x 5.8 KB` with headroom;
3. set `POINTSMAN_CACHE_L2_MAX_DOCUMENTS` clear ABOVE `rate x TTL`, and below what the memory holds.

**The residual, once the store is sized correctly (20 September, `l2-ttl-20260920T010659Z`, COMPLETE: TERMINAL
PASS, RECONCILED, 0 violations and 0 unexplained).** The time-to-live did what it was meant to: the store stayed off
both bounds all night, finishing at 1.15 GB of 14 GB and under a sixth of its 1,500,000-document cap, and not one
write closure was `full`. Write availability was still poor, and it DECAYED:

| Elapsed | Writes open | Mean closure |
|---|---|---|
| 2 h | 78.4 % | 16.5 s |
| 3 h | 69.6 % | 18.6 s |
| 6 h (final) | 51.5 % on one replica, 49.9 % on the other | 25.4 s, 27.2 s |

**Measurement correction (20 September):** the percentages above were derived from
transition intervals, without complete measurement boundaries. Retain them as historical
reported calculations, not whole-run availability figures. Recompute with initial state,
window start/end and missing-sample coverage before using them in a launch claim. The
reported one-hour confirmation of the index-count fix observed zero write closures; it
does not establish six- or 24-hour availability on the corrected source.

419 closure episodes on one replica and 404 on the other, measured by integrating the closed intervals between the
admission gate's own OPEN and CLOSED transitions (`load-test/l2-window.py`). These transitions establish repeated write refusal despite a store below its configured
capacity. They do not, without complete measurement boundaries, establish a fraction of
the whole run spent refusing writes.

**One cause, two expressions - and it is not a busy store.** Every closure was a cache Redis command timing out:
111 on the document count and 69 on the configuration read behind the store checks, and not one of the 69 reported an
actual misconfiguration. The gate was closing writes on the ABSENCE of a reading, which is not the same as a reading
that came back bad. A store whose memory bound could not be read is not a store without a memory bound.

**Why the readings timed out, measured rather than assumed.** The first explanation written here - a store too busy
to answer - was wrong, and the numbers say so: at three hours the cache Redis was at 13 percent CPU, its memory was
FALLING as entries expired, and `CONFIG GET` averaged 6 microseconds. The count was the expensive one, and not
because of load. It was read with `FT.SEARCH <index> * LIMIT 0 0`, which asks RediSearch to RUN a query matching
every document, and that cost tracks the index's doc-id space rather than its live documents. Under a time-to-live
the two diverge fast: 226,197 live documents against a `max_doc_id` of 1,237,735, five deleted ids for every live
one. The query cost about 21 ms against a 50 ms op timeout and grew as the run went on, which is exactly the shape
of the decay - 78 percent of writes open at two hours, 76 at two and a half, 70 at three, while the store got
emptier. The time-to-live fixes the sizing problem and manufactures the tombstones that make the count expensive.

**What changed.** Two things, and the first is the real repair. `documentCount()` now reads `num_docs` from
`FT.INFO`, which the index already holds: 26 microseconds server-side, constant time, and pinned by a test against a
real Redis asserting it agrees with the query it replaced, including after deletions. Second, both readings now
tolerate a bounded run of failures, because any Redis call can time out and the gate should not answer a question it
could not ask. Both bounds keep the gate closing when it should: the count is tolerated only while the last count
READ sits below ninety percent of the cap, the configuration only while the last configuration READ passed, and
`pointsman.cache.l2.size-unknown-tolerance` set to zero restores the previous behaviour.

**What it does not fix.** Nothing now makes the gate's own readings expensive, but a genuinely overloaded or distant
cache store will still time out, and the sizing guidance above remains the first thing to get right.

Step 3 is not theoretical: a first attempt set the cap at 600,000 against a steady state of about 600,000, and
writes began closing with `reason=full` while the store held 3.25 GB of its 14 GB - the CAP bound, not the memory,
and a run sized by memory alone would have read that closure as a cache problem. Treat a `size_unknown` closure as
a saturated store, and a `full` closure as a cap below the steady state. The readiness item is closed by a run
configured this way (evidence table).


## KI-10 — Semantic cache verification could accept changed numeric details

**20 September: repaired in `3d8bda39`; the subsequent `ceffd08e` ingress observed no
false semantic hits on its unique synchronous prompts. The overall ingress gate remains failed.** The direct TLS diagnostic found nominally
unique prompts served from L2. A live pair probe reproduced two distinct prompts with
cosine approximately 1 and an accepting lexical verifier. The old verifier compared
word sets only, so changed amounts/identifiers could survive its overlap threshold.
It also accepted entries without stored query text and treated different non-Latin or
emoji-only prompts as identical when both token sets were empty.

The repair preserves digit-bearing tokens literally, in order and with repetition;
uses Unicode letter/number tokens; refuses missing source text; and requires literal
identity when lexical evidence is empty. Nine regressions accompany it; both corrected
full estates passed 2,949 tests with zero failures/errors and six declared skips. This improves
precision and can reduce cache reuse, including legitimate paraphrases with different
numeric punctuation. It does not prove semantic equivalence. Use exact caching or
`X-Cache-Control: no-store` when approximate answer reuse is inappropriate.

Repeated-prompt misses recurred around 708 seconds: 16 measured misses at `ceffd08e`,
then nine at `8e4721b4`. The latter's aligned Redis packet capture locates distant
approximate-search candidates where earlier queries returned an exact match; rejection
was correct. Redis search-command errors no longer masquerade as healthy empty results
(`22f9cfd2`, two passing 2,950-test estates), but that defect did not cause this captured
miss cluster. Exact replay warming is under qualification; cold approximate recall
remains best effort.

All 63,004 requests at `ceffd08e` reconciled without network failures. The later run
recorded 21 pre-HTTP connection timeouts, all matching its 21 missing client-to-ledger
identities. Neither run explains the earlier diagnostic's 22 connection failures.
Connection-stage diagnostics distinguish TCP and TLS without retry or weaker gates.
See the [review record](project/record/qualification-review-2026-09-20.md) for failed
evidence and subsequent validation. A clean run cannot explain missing historical evidence.

---

## KI-11 🟠 OPEN (accepted, by ruling) - a sudden jump in counter-store latency close to its deadline refuses a few seconds of capped traffic

**What happens.** The counter store's command deadline is 1,000 ms and its breaker opens after five consecutive
timeouts for 1 s (since 26 September 2026). If the counter store's round trip jumps in one step to about 80 % of
that deadline, some requests in the first few seconds exceed it. A capped request makes about six counter round trips
in sequence. The breaker opens a few times, and capped requests in that window are refused
`503 budget_unverifiable`. Once traffic settles, every request is served, slowly.

**Measured** (v1 qualification, 26 September 2026, 50 RPS, two gateways, `netem` delay on the counter Redis):
- At 800 ms added latency, 63 of 3,005 capped requests were refused, all within 4.6 s of the onset, and the remaining
  115 s were fully served.
- Accounting reconciled exactly; a refusal is made before dispatch and charges nothing.
- At the previous settings (250 ms deadline, 200 ms added latency) no request was refused.
- The qualified below-deadline case is 500 ms (owner ruling, 26 September 2026). The 800-ms run is kept as the
  evidence for this entry.

**Operator guidance.** Counter latency of hundreds of milliseconds is already an incident. Alert on counter-store
latency and on `503 budget_unverifiable` rather than waiting for refusals. `pointsman.redis.breaker.failure-threshold`
trades a later breaker open against longer waits during a real outage.

## KI-12 🟢 FIXED 11 October 2026 - a request without `temperature` was sent with a temperature nobody chose

**What happened (found 11 October 2026, campaign 66).** When a caller omitted `temperature`, the gateway still sent
one. The value was Spring AI's built-in default:
- `0.7` for the OpenAI adapter, registry rows and code-backed alike (`OpenAiChatModel.builder()` default options and
  `OpenAiChatProperties`);
- `0.8` for the code-backed Anthropic adapter (`AnthropicChatModel.DEFAULT_TEMPERATURE`, the default in
  `AnthropicChatProperties`).

The observed consequence was specific to one model. `gpt-5-nano-2025-08-07`, which accepts only its default
temperature, refused all three requests without a temperature (HTTP 400). The same requests with an explicit
`"temperature": 1` passed. No claim is made here about other models' temperature support.

**Fix (`64e12bcd`).** An omitted temperature now stays omitted on the wire, and the provider applies its own default.
Precedence, on every adapter:
1. the caller's value, including an explicit 0, is sent as given; a row's `temperatureClamp` quirk may clamp it into
   the row's declared range;
2. otherwise a deliberate operator default applies when one is configured: a row's single-valued `temperatureClamp`,
   or, for the code-backed adapters, an explicitly set `spring.ai.openai.chat.options.temperature` /
   `spring.ai.anthropic.chat.options.temperature` (property or environment variable);
3. otherwise no temperature is sent.

The semantic cache already treated an absent temperature as the provider default (1.0, ruling R4), so its key and
eligibility are unchanged. The wire now agrees with that assumption.

**Evidence.**
- `TemperatureOmissionWireTest` records the outbound bodies for registry rows and for the code-backed OpenAI and
  Anthropic adapters (built by Spring AI's own auto-configuration), sync and stream. It covers omission, explicit 0,
  explicit 0.9 and configured defaults.
- With the fix neutralised, the omission cases fail with `"temperature":0.7` on the wire.
- Live (campaign 68, 11 October 2026): the three campaign 66 `gpt-5-nano` requests, again with no temperature from
  the caller, all returned 200. Reasoning was counted once, the output cap held, and the stream usage was OBSERVED.

**Behaviour change to note.** Callers who omit `temperature` on the OpenAI or Anthropic paths are now sampled at the
provider's default (1.0 for both today) instead of 0.7 / 0.8. Callers who need a specific value should send it, or an
operator can configure one as above.

## Settlement of refused and interrupted requests (the current, tested contract)

This is not a defect entry. It records the contract, because an earlier version of KI-12 described it inaccurately.
- **A provider-refused synchronous request** (for example HTTP 400) records **zero** gateway usage cost. The attempt's
  provider usage is `UNKNOWN`: an error response establishes the HTTP outcome, not that the provider charged
  nothing.
- **A provider-refused or interrupted stream** keeps the **admitted prompt estimate** charged (`ESTIMATED`,
  `error_type` `settlement_unavailable`) whenever a send left or may have left. The attempt's provider usage is again
  `UNKNOWN`. This is deliberate and conservative (decision D-A5, 14 September 2026). It is not a measured provider
  charge.
- **Neither amount is an observed invoice amount.** Operator exports keep the distinction: `usage_events` carries
  `usage_provenance` (`OBSERVED`, `ESTIMATED` or `UNKNOWN`), and `provider_dispatches` keeps the attempt's own outcome
  with null cost and token values where usage is unknown.
- A request proven never sent (`NOT_SENT`) is refunded.

## Current qualification scope and storage limitation (19 November 2026)

The [v22q record](project/record/qualification-v22q-2026-11-19.md) supersedes the
October candidate figures for the recorded 50 RPS workload only. It recorded
15 cache lookup timeouts, seven store timeouts and zero dropped writes; the cause
of the cache timeouts remains unresolved. See [operational limits](reference/operational-limits.md)
for the adopted five-second single-disk limitation and [client API](reference/client-api.md)
for ambiguous outcomes, caller retries and cancellation charging. The final
release artifact, overload recovery and adapter timeout changes remain under
validation; this documentation does not waive their gates.
