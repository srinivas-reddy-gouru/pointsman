# Known Issues

> Live issues that are understood but not closed. Each entry records what was **proven**, what was
> **eliminated**, and what remains **unknown** — so the next person resumes from the evidence instead of
> re-diagnosing from scratch. Status legend: **OPEN** (reproducible or recurring, unfixed) ·
> **OPEN-UNREPRODUCED** (observed, cause not yet named) · **MITIGATED** (symptom handled, cause open) ·
> **CLOSED** (cause named and fixed). Severity: 🔴 correctness/money/security · 🟠 availability/behavior ·
> 🟡 developer-experience.

---

## KI-1 🟡 OPEN-UNREPRODUCED — `StreamingErrorEventTest` fails rarely under full-estate load

**Symptom.** In a full `./mvnw test` run, two of the three methods in
`io.illg.gateway.api.StreamingErrorEventTest` fail together, each getting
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
| `CooldownCache` contamination | **eliminated** | `illg.redis.enabled: false` in the test profile ⇒ `redis == null` ⇒ local-map only ⇒ per-context. Also gated on 429 (`ProviderCallOutcome.cooldownsProvider()` is `instanceof RateLimited`); this class stubs a broken stream, a 401, and a clean stream — no 429. |
| `ProviderHealthRegistry` / quota buckets | **eliminated** | Per-context `@Component`; same isolation argument as the registry. |
| Static mutable state in the call path | **eliminated** | No static mutable fields in `proxy/` or `routing/` — the apparent hits are static *methods*. |

**Conclusion: the failure is not cross-test state leakage.** Every logical channel is closed.

### Best-fit remaining hypothesis (UNCONFIRMED — do not fix on it)

An environmental **first-chunk stream timeout**: `illg.fallback.stream-first-chunk-timeout-ms: 10000`.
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
breaker-caused. See `docs/hardening/five-axis-plan.md` — a load-dependent, non-deterministic failure is
exactly the RESOURCE/TIME blind spot recorded there.

---

## KI-2 🟡 OPEN-UNREPRODUCED — `OpsGuardrailHealthSampledApiTest` premature-close under full-estate load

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

**Gate policy: KI-1 remains the ONLY tolerated variance.** A KI-2 occurrence still fails the
gate and demands a fresh ×2, exactly as retention-c's gate did.
