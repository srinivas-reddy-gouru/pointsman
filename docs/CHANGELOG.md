# v1.0.0 - 23 November 2026

The first supported release. Since the October candidate: native-adapter synchronous
timeout coverage; the explicit qualified profile and two-replica deployment renderer;
Capacity Advisor with paired measurement ingestion, bounded opt-in calibration and
draft rollback exports; dependency and runtime security remediation, including the
dashboard image's `libxml2` update; and v1 qualification, release and client-retry
documentation. See the [v1.0.0 release notes](release-notes-v1.0.md).

# Changelog

Client-visible behavior changes to the OpenAI-compatible surface (`/v1/*`). Internal refactors,
tests, and infra are tracked in git history / the release tags, not here — this file is for changes
a **caller** would notice. Newest first.

## Unreleased — An ambiguous send is never sent twice

### A send whose outcome is unknown ends the request with 502 upstream_outcome_unknown (13 November)

When a send to a provider leaves the gateway and no provider error answer comes back - the connection is reset or
closed before an answer or partway through a successful one, the answer or a stream's first chunk times out, or the body
cannot be read and carries no provider error status - the provider may have received the request. The gateway used to try the next rung of the fallback ladder, and
on a live check that duplicated provider work every time. It now stops: no same-provider retry and no failover for that
request. A synchronous request, and a stream before its first event, receive HTTP 502 with error code
`upstream_outcome_unknown` and a message saying the provider may have received the request. The send stays recorded
UNKNOWN as operator exposure; the tenant is not charged for it and the request's reservations are released. A send
proven never to have left (a typed connect failure, NOT_SENT) is still retried and still fails over. After a stream's
first event nothing changes.

### A provider's error answer is the caller's answer (13 November)

Once a provider has received a request and answered with an error (429, 500, 502, 503, 504, 401, 404 model not found,
400 context length or unsupported capability, and the rest), the gateway no longer sends the request to another rung or
provider. The caller receives that error as mapped, with `details.upstream_status`, distinguishable from
`upstream_outcome_unknown`; the send is recorded ERROR_RESPONSE with the provider's status (a synchronous 500 used to be
recorded UNKNOWN). A repeat is permitted only where the adapter has evidence that the provider rejected the request before
executing it, or a qualified same-provider idempotency guarantee applies; no adapter declares either today, so none is
made. A send proven never to have left still fails over, and a hop that sends nothing (a cooling deployment, a budget
refusal, an open breaker) is unchanged.

### The built-in OpenAI provider honours its read timeout on synchronous requests (13 November)

The code-backed `openai` provider's synchronous client had no read timeout: a provider that accepted a request and never
answered held it indefinitely. It now uses `pointsman.providers.default-timeout-ms` (60 s by default), or the `openai`
registry row's `timeout_ms` when set, as registry-row providers already did; the request ends with 502
`upstream_outcome_unknown`. Streaming keeps its own deadlines (first chunk, idle, total).

### A typed refusal of a streaming request keeps its status (13 November)

A request sent with `Accept: text/event-stream` and refused before its stream existed (for example 503 `tokenizer_busy`
or a typed 400) received HTTP 500, because the JSON error envelope could not be negotiated against that Accept header.
Error responses now declare `application/json`, so such a client receives the typed status and the usual envelope.

## Unreleased — The bandit returns to a recovered provider, and can choose inside a qualified set

### Per-key omitted-model override, tenant default model, learning from direct requests (16 October)

- A key may override `pointsman.resolution.omitted-model` with `omitted_model` (`route` or `refuse`) on its policy;
  null returns it to the global setting.
- A tenant may have a default model (`PUT /admin/organizations/{orgId}/default-model`). A request with no model
  uses the key's default first, then the tenant's, then the rest of the blank-model path.
- New `pointsman.bandit.learn-from-direct` (`off` by default). Under `observe`, a request routed to one concrete model
  teaches the bandit groups containing that exact member what it cost and whether it returned, marked
  `provenance: direct`. Never quality: a direct response carries no `X-Decision-Id`. Nothing changes for a caller
  either way.

### Fail fast or fail safe on an omitted model (16 October)

- New `pointsman.resolution.omitted-model`: `route` (default, unchanged behaviour) serves a request that names no model
  through the blank-model path. `refuse` answers it with `400 model_required` and serves and bills nothing. The tradeoffs
  are in `docs/routing-strategies.md`.

### Bandit objective, and an omitted model (16 October)

- A `strategy: bandit` group may declare `objective: cost`. Its bandit then picks the member with the lowest sampled
  observed cost per completed call (cache-aware list price on reported usage, started from declared prices) instead
  of the blended reward. The default objective, `balanced`, is the bandit as before. An unknown objective, or one on a
  non-bandit group, refuses startup. Cost-objective responses carry no `X-Decision-Id` (nothing is learned through
  the policy service).
- Quality-guarded `selection: cost` may now also choose the declared baseline, so a qualified model that costs more
  than the baseline is never forced.
- Documentation corrected: a request with no `model` is served by the blank-model path under every resolution
  policy; `resolve-only` refuses unknown names only.

### Bandit routing (15 October)

- A group with `strategy: bandit` now forgets every provider it stops choosing, not only the one it observed, and
  change-point detection is on by default (`BANDIT_CHANGEPOINT_ENABLED`). A provider that slowed down and recovered is
  chosen again within minutes; before, a stale confident posterior kept it abandoned.
- Quality-guarded routing (experimental, off by default): a profile may declare `"selection": "bandit"` to let the
  bandit choose among its qualified models. Responses then carry `X-Decision-Id` for feedback. Without the field the
  cheapest qualified model is chosen, as before.
- Evaluation specs may declare a tail-latency gate, `latency.max_ms` and/or `latency.ratio_max`.

## Unreleased — Unknown model names fail closed in the shipped profiles

### A model name that resolves to nothing the key may use is refused (15 October)

- In the shipped Compose profiles, a request whose `model` is unknown, or names a group whose members are all outside
  the key's allowed models, now returns `400 model_unresolvable` instead of a disclosed 200 from the cheapest allowed
  model. Aliases, retirement successors, case/whitespace normalisation and version-suffix prefixes still resolve.
- Opt back in with `POINTSMAN_RESOLUTION_UNKNOWN_MODEL=fallback-to-allowed`, or per key with
  `PUT /admin/keys/{keyId}/policy` `{"unknown_model": "fallback-to-allowed"}`. The bare application default is
  unchanged in this release.
- Unchanged: a real model outside the key's allowed set is still `403 model_not_allowed` with no upstream call, and the
  provider-failure fallback ladder still moves a known model to another provider, disclosed.

## Unreleased — Settlement failures are attributable, and a shutdown waits for accepted accounting work

### A cancelled stream settles even when its upstream cancel throws (7 October)

- Qualification drill cqb2-g4drv found one cancelled stream in about 1,800 that left its request unsettled and both
  budget reservations held: the provider chain's overlapping buffer threw a `ConcurrentModificationException` while
  the client's cancel raced its producer thread, and Reactor's `doFinally` - which cancels upstream before running
  its callback - never settled. The settlement now sits above a containment that catches a throwing upstream cancel,
  counts it in `gateway_stream_cancel_contained_total` (exported at zero) and logs it with the trace id, so the
  request settles and its reservations and concurrency slot are released.

### Ingress from an independent machine, and the semantic cache's real bound (19 September)

- `load-test/run-ingress.sh` publishes the soak's own stack behind nginx TLS termination, firewalled to one
  address and torn down with its rules removed; `load-test/ingress-generator.py` drives it from another machine,
  mirroring the soak's cohort semantics so the shipped reconciler can judge the result, and separating gateway
  refusals from network failures and from the generator's own saturation.
- First run: 81,004 requests from a laptop in the United States to the Helsinki host, every one accounted for
  exactly once in the ledger, the request-id chain intact through the proxy, and a six-fold burst absorbed without
  a single refusal. The deployment port itself is unreachable from outside the host's cloud firewall, so the run
  went through forwarded ports and establishes the ingress path and its accounting, not capacity.
- The reconciler no longer treats a free cache row for a CANCELLED client as a violation: the client never read a
  header, so it cannot report a hit, and what must hold is that the row is free.
- Known issue KI-9 gains its cause: the shipped configuration sets no L2 time-to-live, so the 24-hour default means
  nothing expires inside a six-hour run and the document cap is the only bound. The store is bounded by time first.

### The qualification night (19 September, `44a17e7a`)

- One hour then six hours of the mixed profile with tokenizer mode, near-context prompts, 500 ms slow readers and
  cancellations: both stages pass and reconcile with exact store agreement; RSS plateaus at 1.78 GB per replica.
  Finding: a 4 GB cache store reaches its memory limit and the store checks then oscillate L2 writes closed and
  open, leaving them open about half the window, so the L2-writes-open gap stays open and is now sized by
  measurement (KI-9: about 165 documents per second at about 5.8 KB each, so the steady state under a time-to-live
  is rate times that window). Restore, outage and crash/replay drills pass on the
  candidate. The four fault profiles needed three reruns for harness reasons, each fixed in the sequencer: it held
  the host lock the fault driver's self-test needs free; it leaked the endurance knobs (tokenizer mode, a
  1,000,000-document cache) into the fault runs; and it ran the fault driver's default fixture version 3, whose
  bounded provider journal saturates the fixture after the fault - the collapse the 16 September finding described
  and the reason the counter faults were qualified on fixture version 4, which the sequencer now passes. Stale
  gateway JVMs left by an aborted run are killed by port, not by process name.

### Reservation manifest - slices S4b, S5 (manual-recovery scope) and S6 (19 September, overnight)

- `pointsman.budget.reconcile.transaction-first` (default off; requires the manifest and the applier, refused at
  boot otherwise): the settlement transaction writes each counter's adjustment as an OWED operation with its
  identity fixed there, and the applier runs it after the commit; the engine runs no cost adjustment in that mode;
  releases stay immediate. The applier drains in bounded bursts and records each batch in one ownership-guarded
  update, so it keeps up with the settlement rate. The soak's drain waits for owed work when the manifest tables
  exist. The platform slot and per-attempt model cost rules stay outside the manifest's scope and are refused while
  it is on: a narrower, enforced scope, not a representation.
- `recovery_inclusions` exists; the applier decides retirement from the trust row before the script: a future
  generation refused, the live one applied, an older one VOID when an inclusion holds the reservation as SETTLED and
  PRESERVED otherwise; an attestation writes no inclusions and its audit row says so. The derived recovery of the
  design's 4.7 is not implemented: every fence is lifted by an operator's attestation and older-generation owed
  work stays preserved - the release's documented recovery behaviour, not automatic recovery.
- The journal replay drill runs with the manifest, the applier and transaction-first on (`DRILL_MANIFEST=true`):
  the crash boundary, the boot replay, the applier draining the replayed settlements' owed operations, and every
  cost counter equal to the ledger afterwards. `qualification-night.sh` sequences the drills and the endurance run.
- The soak can declare the model's token encoding (`SOAK_TOKEN_ENCODING`) so tokenizer mode is exercised.

### Reservation manifest - slice S4a, the owed-adjustment applier, and the S3 repairs (19 September)

- The apply script is in main (`lua/reconcile_delta.lua`) with the live fence's protections: the epoch's run id,
  the generation, the counter's membership in the tag's counters set, the epoch sequence advanced once per applied
  adjustment and never for a duplicate; a negative result is refused before any mutation, never clamped; the
  counter's absolute expiry horizon is re-asserted. Its caller (`ReconcileApplier`) runs only behind
  `pointsman.budget.reconcile.apply-enabled` (default off), requires the manifest and refuses a Redis Cluster
  endpoint; it claims OWED rows under a lease, applies with each operation's own recorded identity, records the
  status and state, retries transient failures to a bound and PRESERVES the rest with the tag fenced. LEGACY rows
  are never claimed; their classification never turns them into OWED. The gateway writes no OWED row yet.
- Rows absent at delivery are RETIRED only when the record's own period ends prove retention could have removed
  them; otherwise the record is held as the evidence, retried under a backoff, never acknowledged. Carried
  obligations are the whole settled record, replayed in their own batch, and restore a lost ledger row before
  acknowledgement; they never starve ordinary delivery.
- With the manifest on, an enforcing platform cost ceiling or an enforcing per-attempt model cost rule is refused
  before any reservation (`503 accounting_unavailable`) rather than served unmanifested.
- The load-test reconciler judges the manifest tables when present: charges against ledger costs and identities,
  undrained rows, remaining OWED or PRESERVED operations, unknown apply states, unresolved legacy work, and the
  per-counter sums.
- OOM on the pinned counter-store image: the script's first write probe receives the error and nothing is written.

### Reservation manifest (behind `pointsman.budget.manifest.enabled`, default off) - slice S3, the durable settlement protocol (18 September, night)

- The journal's settled record now carries the reservation it settles and is written BEFORE the one delivery
  transaction: the ledger row (JPA), the charges and the SETTLED state (JDBC) commit or roll back together under the
  application's transaction manager, idempotent on the request id, a live delivery and a replay of the same record
  serialized by row locks, disagreements refused rather than overwritten. A failed delivery leaves the record and is
  counted; the journal's replay re-runs it.
- The rows' apply state is `LEGACY_<outcome>` - what the Redis adjustment, which still runs first, actually did - and
  never an OWED operation a replay may re-apply; S4 must reject and migrate those rows.
- A reservation whose ADMITTED record cannot be written is refused before any dispatch (`503 accounting_unavailable`),
  under both failure modes, returned to the counter, its rows kept for recovery.
- Turning the flag off with records pending carries each reservation obligation over as its own durable record;
  turning it on completes them. The manifest refuses to boot without the usage journal.
- A stream that reached no provider releases its reservation (RELEASED) instead of settling it at zero.
- Retention for the manifest tables: 35 days past `period_end`, terminal and unreferenced rows only, bounded
  lock-skipping batches, unresolved work counted and never aged out (`pointsman.budget.manifest.row-retention-days`,
  `retention-batch-size`, `retention-cron`).
- The in-line coverage checker validates amounts, counters, generations, ownership, orphans, conflicts and the stable
  event identity, with nine more negative fixtures; the S2 rerun's claim is narrowed accordingly (its charges carry
  minted event ids).

### Reservation manifest (behind `pointsman.budget.manifest.enabled`, default off) - lifecycle, settlement, gate (18 September)

- The manifest records what admission actually did on every path: REFUSED, UNKNOWN (never settled), RELEASED for
  a genuine pre-dispatch release, ADMITTED before any dispatch after a throttle hold, each with the generation the
  reserve was made in. A refusal's cleanup manufactures no settlement, no charge and no OWED refund. A SETTLE failure
  is counted on its own stage and never skips the counter adjustment.
- SETTLE is idempotent on a caller-supplied event id (charges `on conflict do nothing`, the SETTLED update guarded),
  so a replay after a rolled-back transaction or a lost commit acknowledgement lands the same rows once; a rolled-back
  SETTLE leaves no charge and no OWED (design section 6b, the S3/U2 protocol).
- The reconcile-delta prototype (revision 5) reads PTTL before its first mutation and guards every command after
  the marker with removal on failure, including the expiry write; a duplicate is detected before the prospective
  arithmetic, so an applied adjustment at the domain edge replays as `duplicate`, not as out of domain.
- The in-line benchmark's coverage gate is replaced by `manifest-coverage-check.py`, an identity-level check over
  the post-drain capture; six negative fixtures in `gate-selftest.sh` must each fail it. The first run's "425,454
  SETTLED rows" is relabelled a pre-end sample; its latency figures are preliminary until the rerun.

Operator-visible. Two failures that could only be seen as a counter now log one attributable line a minute, with the
count of what was suppressed: a usage-journal replay that keeps failing names the record file and the exception (a
permanently failing replay previously needed a diagnostic build to explain), and a budget reconcile that fails names
the cost rules, the reservation kept and the actual charge. The three counters
(`gateway_usage_journal_replay_failures_total`, `gateway_stream_settlement_failures_total`,
`pointsman_limits_engine_errors_total{stage="reconcile"}`) are exported at zero from start-up rather than from their
first increment, so an absent series is no longer indistinguishable from a clean run. Nothing about charging or replay
changed: a failed budget reconcile is deliberately not retried, because an adjustment whose acknowledgement was lost
may already be applied. What the counter is left holding is NOT one thing (corrected 18 September): the delta may be
unapplied, applied without acknowledgement, or applied to the token dimension and not the cost dimension, and a
process death leaves no durable record of it; the log line now says the state is unknown and that the balance is
re-derived from the ledger, not from the counter. Recovery is a design (`docs/project/design/budget-reconcile-recovery.md`).

The server now shuts down gracefully (`server.shutdown=graceful`, `spring.lifecycle.timeout-per-shutdown-phase=30s`):
in-flight requests finish, and the stream-settlement executor stops AFTER the web server's drain and stop phases
(corrected 18 September: its first version returned the highest phase and so stopped first, before the drain, and a
settlement of a request that finished during the drain would have been rejected; proven against Boot's live
lifecycle beans and by a SIGTERM drill with open streams). It waits - bounded by
`pointsman.streaming.settlement-shutdown-wait-ms` (30 s) - for settlements still running; one submitted while it
closes still runs, on its own thread. A settlement cut off past the bound is reported with what recovery can do: boot recovery turns the request's
intent on disk into one 503 `accounting_interrupted` row with UNKNOWN usage and zero cost; the final charge is not
recovered, and the budget reservation stays on the counter until its window ends (corrected 18 September: the earlier
text claimed an "INTERRUPTED row at the estimate", which recovery does not write).

A settlement that itself throws `RejectedExecutionException` is no longer rerun: the fallback thread is taken only
when the executor refused the submission, so a settlement runs exactly once whatever it throws.

The container's error dispatch of an aborted request is no longer denied by the data-plane security chain (KI-8): a
client that disconnected produced two `ERROR` log lines per request with no security value. Only the two shapes the
container produces are permitted - an ERROR dispatch to the error path, and the INCLUDE of the error path that Tomcat
uses once a response is committed, recognisable by its error attributes; a client's own request to `/error`, every
other dispatcher type, and a dispatch aimed at a protected route are denied as before.

## Unreleased — Every completed stream settles; none keeps its budget reservation

Caller-visible on budgeted streaming requests. About one stream in two hundred that the caller read to `[DONE]` was
never settled: no usage row, and the budget kept the request's full reservation (the prompt estimate plus the default
output estimate) instead of the call's real cost. A caller's budget therefore ran down faster than its recorded spend
- by about $0.35 across 30,000 streams in a ten-minute mixed-workload run. The settlement read the response status
after the stream had already handed the response back to the servlet container, lost that race to the container
recycling it, and stopped before settling; the error was dropped without a log line. The status is now recorded when
it is set, and a settlement that fails for any other reason is logged with the request's ids and counted
(`gateway.stream.settlement.failures`). Introduced by the unreleased streaming-dispatch settlement change on this
branch; no released version carried it.

Also caller-visible in usage views: a streaming request refused before any provider stream started - a budget refusal or
a budget fence raised while routing - wrote no usage row at all, while the same refusal of a non-streaming request
wrote one. Refused streams were missing from per-key request counts and error rates. They now write the same single,
uncharged row, with the status the caller received.

And one rarer path to the same held reservation, found by a two-hour mixed-workload soak (one stream in about 75,000
that the caller left mid-stream): the caller's disconnect interrupted the thread already settling the stream, the
usage journal's file write was closed by that interrupt, and the settlement was refused as "journal unavailable".
Journal writes now complete regardless of the calling thread's interrupt, and the interrupt is kept for the caller.
The same interrupt also reached the budget: a second two-hour run found five streams whose budget reconcile - a Redis
command on the interrupted thread - failed and was absorbed by the limit engine, leaving each stream's whole reservation
charged ($0.012 across 1.44 million requests). A stream's settlement now runs on its own thread, which a disconnect
cannot interrupt, and the stream still waits for it to finish.

## Unreleased — Budgeted traffic recovers in seconds after a counter-store outage, not at the next store check

Caller-visible on budgeted requests once the counter Redis starts answering again. The budget fence's store
checks - the ACL denials and `noeviction` that make an in-process flush or an eviction detectable - ran only on a
fixed schedule (`pointsman.budget.fence.store-check-ms`, default 60s). A store that had recovered therefore kept
refusing **503** `budget_recovering` until the next scheduled sweep: 65.6s in a five-million-row fault run,
against a 30s recovery expectation, and in a second run budgeted traffic never recovered within the window at
all. The counter breaker CLOSING now asks for a fresh check rather than declaring budgets safe. The check runs
asynchronously, one at a time per gateway (the scheduled sweep included), coalesces a flapping breaker into a
single follow-up, and publishes a pass only on what the check itself found. The periodic check stays as the
fallback, and epoch validation and operator attestation for genuine counter loss are unchanged. Measured across
four five-million-row runs with removal timed at both ends of the check cycle: 3.2-4.2s, on both replicas.

## Unreleased — During a counter-store outage, deny refuses capped spend without reading the ledger

Caller-visible on budgeted requests while the counter Redis is unreachable, under the default
`pointsman.budget.failure-mode=deny`. A request governed by an enforcing spend cap is refused with **503**,
`error.code = "budget_unverifiable"`, as before - but a caller already over a cap the ledger could read now receives that
503 too, where it received the budget's **402** `budget_exhausted`. The gateway no longer reads historical spend sums to
tell the two apart: under deny those sums could never admit a capped request, and reading them during an outage held
every pooled database connection. Traffic with no enforcing spend cap is unaffected. Under `allow`, ledger reads are now
bounded (`pointsman.budget.ledger-fallback-max-concurrent`, default 4); a request that finds no read free gets the same
503.

**Amended 16 September 2026, after five-million-row fault runs.** The first version of this change closed the path where
the counter store was UNREACHABLE and left open the one where it ANSWERED - and answered that its balance cannot be
believed. Those fenced requests (**503** `budget_recovering`) still read month-long spend sums to decorate a body the
caller never receives, for the whole window between a counter recovering and its store checks passing. A request that is
already refusing now reads nothing. Separately, EVERY advisory balance read now takes one of those bounded permits and
never waits for one, breaker state or not: the supposedly healthy path was unbounded, and it exhausted the connection
pool during ordinary warmup at 200 rps against a five-million-row ledger with no fault injected at all. The
caller-visible consequence of that exhaustion was never confined to budgeted traffic - with no pooled connection the
gateway cannot resolve an identity, so **every** request, budgeted or not, was refused 503 at the door. Spend-sum
execution time is bounded too (one second), on the request path only; the admin spend view reads the same sum unbounded,
because one deliberate operator query is not the thing that floods a pool.

## Unreleased — A budget whose counter cannot be trusted refuses with 503 budget_recovering

Caller-visible on budgeted requests. A lost Redis cost counter used to read as unspent, so a Redis restart from
an older snapshot, a flush, or a lost key quietly granted spend again. Each budget counter now belongs to a
trusted epoch recorded in Redis and PostgreSQL. When that epoch is missing or belongs to another Redis process
lifetime or generation, or a counter inside it is gone, a request governed by an enforcing cost rule (block,
degrade, throttle) is refused with **503**, `error.type = "service_unavailable"`, `error.code =
"budget_recovering"`. That is not the budget's 402: the caller is not known to be over budget. It applies
whatever `pointsman.budget.failure-mode` is set to, because admitting would re-grant recorded spend. It lasts
until the balance is recovered or an operator attests it. A WARN cost rule stays advisory, and request and
token rate limits are unaffected.

A tag's epoch is activated through a durable protocol, so when several replicas meet a new tenant at once a budgeted
request may be refused `503 budget_recovering` briefly while another replica finishes activating it; retry succeeds.
On upgrade, the first boot adopts the budget counters already in Redis, once, so existing budgets carry on without
interruption. **Every Redis restart, including a clean one, now refuses budgeted traffic until trust is
re-established.**

## Unreleased — A provider send refused at connect is not billable

Caller-visible in budgets; operator-visible in `provider_dispatches`. A send that provably never left the
gateway (the connection was refused, or the host was unknown or unreachable, proven by a typed transport
exception) is now recorded with the new outcome `NOT_SENT`, where it was recorded `UNKNOWN` ("may have been
billed"). A streamed request whose every send was `NOT_SENT` is no longer charged the prompt estimate: its
reservation is refunded, and it still writes one request row with the error status the client received. A
stream is charged the prompt estimate only once a send left or may have left. An exception message that merely
reads like a connection failure is not treated as proof that nothing was sent.

## Unreleased — Sync provider retry applies to connection failures only

Caller-visible in latency and routing. The configured same-provider retry (`max-attempts: 2`) never actually ran:
providers map failures to gateway exceptions before the retry sees them, and the configured exception classes
never matched. The sync path now retries a provider once more, after the configured wait, only when the
connection could not be made: refused, unreachable, or unknown host. Nothing was sent in those cases, so nothing
can be billed twice. A timeout, a reset after sending, or a provider error is not repeated on the same provider;
the fallback ladder moves on, as it effectively always did. Such a request now takes up to one extra wait
interval before the ladder moves on. Streaming requests are unchanged; they have no same-provider retry.

## Unreleased — Provider requests carry X-Pointsman-Dispatch-Id

Operator- and provider-visible. Every request the gateway sends to a provider now carries
`X-Pointsman-Dispatch-Id`, one value per physical send, retries included. Its value is the send's
`provider_dispatches.dispatch_id`: a random UUID with no tenant or caller information. Providers that log
request headers can therefore be joined to the gateway's dispatch records. The provider learns an internal
correlation id and nothing else. A provider row's `extra_headers` cannot set or override it: the admin API and the registry import refuse the name,
and a row stored earlier has the value dropped at load, with a WARN and
`gateway_registry_reserved_header_stripped_total`.
`POINTSMAN_USAGE_DISPATCH_HEADER_ENABLED=false` sends no header.

## Unreleased — One usage row per client request; provider sends recorded separately

Operator-visible in the usage ledger and analytics; no API change for callers except the stream
status noted below. With the durable usage journal on, a request that crossed fallback rungs or
retries used to leave one `UNKNOWN` / `accounting_interrupted` row per failed rung in `usage_events`.
Those rows are gone: `usage_events` is now strictly one row per client request (new `request_id`
column), and every physical provider send, retries included, is a row in the new
`provider_dispatches` table with its outcome (`OBSERVED`, `ESTIMATED`, `ERROR_RESPONSE` or
`UNKNOWN`). **Analytics failure counts and `accounting_interrupted` breakdowns drop accordingly**;
per-send failures are read from `provider_dispatches`.

A stream that produces nothing after its send has left keeps the prompt-estimate charge, recorded as
`settlement_unavailable`. That covers a provider error response, a break or timeout, a cancellation,
and a clean completion with zero chunks. No provider documents such requests as unbilled in general.
The row now carries the status the client received rather than 200. **Behaviour change:** a stream
that completed cleanly with nothing used to be refunded with a zero-cost row; it is now charged its
prompt estimate. Synchronous request failures are unchanged: they are still refunded.

## Unreleased — The audit line names the model that served, on a degraded request

Operator-visible, in the audit log rather than the API. `event=llm_request` names the model a
degrade rule substituted TO, where it previously named the model resolution had chosen before the
substitution. Admission now decides the degrade before the line is written, and the honest version
is the one kept: a line naming a model that did not serve is a record of something that did not
happen. Every request that crosses no degrade rule is unchanged.

## Unreleased — Observability O-5 (golden signals + exemplars — note for dashboard/scrape authors)

No API change, no behavior change. New golden metrics (all bounded labels — no per-tenant/key/request
labels; per-tenant cost stays on spans): `gateway.request.cost.usd{model,provider}` ($ spend),
`gateway.cache.cost_saved.usd{model}` (avoided spend), `gateway.stream.ttft` (streaming first-token
histogram), `gateway.fallback.rung_depth` (fallback depth distribution). RED latency is now a histogram
(`http.server.requests` + `gateway.stream.ttft` via `percentiles-histogram`) — the exemplar attachment
points. **Scrape note:** exemplars (the metric→trace `trace_id` link) render ONLY in the OpenMetrics
format — scrape with `Accept: application/openmetrics-text`. Reused, NOT duplicated: HTTP rate/errors
(`http.server.requests`), token usage (`gen_ai.client.token.usage`), provider duration
(`gen_ai.client.operation`).

## Unreleased — Observability O-4 (evaluation plane — note for dashboard/query authors)

No API change, no behavior change (representation only). One TRACE attribute rename (update saved trace
queries): the bandit reward on the `bandit.reward` span, `pointsman.reward` → `gen_ai.evaluation.score.value`
(+ `gen_ai.evaluation.name = "bandit_reward"`) — the [0,1] outcome-quality score, now a SemConv GenAI
evaluation signal. Added (additive): a `gen_ai.evaluation.result` event on the `guardrail.input`/
`guardrail.output` span for every non-trivial guardrail outcome (`score.label` ∈
blocked/redacted/flagged/skipped, `gen_ai.evaluation.name` = the rule) — a blocked request is now
legible in the trace with its reason. The `gen_ai.evaluation.*` conventions are OTel **Development**
status. Clean passes emit no event (rates live on the existing `gateway.guardrail.evaluations` counter).

## Unreleased — Observability O-2 (SemConv naming — note for dashboard/query authors)

No API change. Three TRACE attribute names changed (observability-internal; update any saved trace
queries): `gen_ai.response.time_to_first_chunk` → `gen_ai.server.time_to_first_token` (the SemConv
v1.37 name); `gen_ai.request.stream` → `pointsman.request.stream` (SemConv has no such attribute — no
invented gen_ai.\* names); `pointsman.resolved_model` → `pointsman.model.resolved` (duplicate collapsed onto the
established name). Added: `gen_ai.provider.name` on the per-attempt span.

## Unreleased — Observability O-1 (trace legibility + the correlation contract)

### Added — `X-Trace-Id` response header (§10a correlation contract)

- Every served `/v1/*` response now carries **`X-Trace-Id`** (the 32-hex W3C trace id) alongside the
  existing `X-Request-ID` echo — a support ticket can quote either id and the operator can find the
  request by both (the root span carries `pointsman.request.id`; the usage ledger already stores
  `trace_id`). With tracing disabled the header is **absent** — never a fabricated correlation.

## Unreleased — Hardening 2b (TIME axis)

### Changed — mid-stream idle timeout on streaming responses (NG-1)

- A streaming response that goes **silent for longer than `pointsman.streaming.stream-idle-timeout-ms`
  (default 45s) after its first chunk** is now terminated with an in-band SSE error event
  (`provider_timeout`), instead of being held open until the coarse 5-minute total SSE timeout.
  The idle window **resets on every chunk**, so normal inter-chunk pacing is unaffected — only a
  genuine mid-stream stall trips it. Set to `0` to disable.
- Pre-first-byte behavior is **unchanged**: a stream that never produces a first chunk is still the
  fallback ladder's concern (`pointsman.fallback.stream-first-chunk-timeout-ms`), and a committed stream
  is never re-routed to another model after its first chunk.

## Unreleased — Pipeline slice ② (S9 fallback ladder + S10 transparency contract)

### Added — caller routing directives and `service_tier` passthrough

- **`X-Route-Mode: availability | consistency`** — availability (default) lets a FAILED model
  fall back cross-model within the key's allowed set; `consistency` restricts fallback to other
  deployments of the exact named model (exhaustion → 503 `model_unavailable`). NOTE: distinct
  from the pre-existing `X-Routing-Mode` header (smart-routing tier override) — one character
  apart; they are parsed independently.
- **`X-Route-Preference: fastest | cheapest | balanced`** — a soft ORDERING over candidates
  within the allowed set (never excludes, never widens). Unknown values are **400**
  (`invalid_route_preference` / `invalid_route_mode`) — closed enums fail loudly.
- **`service_tier`** (OpenAI body param) — accepted and forwarded ONLY to models whose registry
  record claims the `service_tiers` feature; never a routing input. The response's
  `service_tier` field reports the provider-served tier (currently always `null`/omitted:
  Spring AI's response metadata does not expose it — honest "unsupported" until the wire-capture
  quirk lands).
- Per-key defaults for both directives: `fallback_mode` / `route_preference` on the key
  (`PUT /admin/keys/{id}/policy`).

### Added — new response headers (closed set, REQ-S10-01)

- `X-Attempted-Models` — on any multi-attempt response AND the exhaustion 503.
- `X-Served-Provider` — the provider that actually served.
- `X-Model-Resolution` gains the fallback vocabulary:
  `fallback(<from> -> <served>, rung <n>, <error-type>)`.
- **RFC deprecation signaling**: any response served BY a DEPRECATED model carries
  `Deprecation: @<unix-ts>` (RFC 9745), `Sunset: <http-date>` (RFC 8594), and
  `Link: </v1/models/{successor}>; rel="successor-version"` when a successor edge exists.

### Changed — exhaustion is now a structured 503 (BREAKING for clients matching the old shape)

When every eligible model fails, the response is **503** with `error.type =
"service_unavailable"`, `error.code = "all_allowed_models_unavailable"` (or
`"model_unavailable"` in consistency mode), a `Retry-After` header, `X-Attempted-Models`, and
`error.details.attempted_models`. Previously this surfaced as the LAST candidate's error
(e.g. a bare 429/502) or a generic 502 "All routing candidates exhausted".

### Changed — mid-stream failure contract (documented)

Fallback is **pre-first-byte only**. A stream that fails before any chunk (including a
first-chunk stall beyond `pointsman.fallback.stream-first-chunk-timeout-ms`, default 10s) falls back
transparently. After the first chunk, the model never changes: a failure terminates the stream
with an in-band OpenAI-shaped error event (`data: {"error": {...}}`) followed by stream end —
clients must handle the error event, not expect an HTTP error status.

### Added — `error.details` object (additive)

Pipeline 4xx/5xx bodies may now carry `error.details` with coarse fields
(`attempted_models`, `missing_capability`, `allowed_models`). The existing
`message/type/param/code` fields are unchanged.

## Unreleased — Pipeline Spine ① (request pipeline: A\*/E(r), lifecycle, resolution, two gates)

### Changed — blank / unresolvable model now serves instead of 400 (BREAKING for clients relying on the 400)

A request with a **blank** `model` (or an unresolvable garbage name, under the default
`pointsman.resolution.unknown-model: fallback-to-allowed`) previously returned **400**. It now
**resolves within the key's effective allowed set** and serves: key default → semantic → tier →
cheapest-eligible, and only returns 4xx when the allowed-and-capable set is genuinely empty. A
client that treated blank-model 400 as a validation signal will now get a 200 completion instead.
The served model is disclosed via the `X-Model-Resolution` / `X-Resolved-Model` response headers.

- Rationale: availability by removing a special case (the LiteLLM #9663 gap). See
  [`request-pipeline-design.md`](project/design/request-pipeline-design.md) §BLANK/UNRESOLVABLE and REQ-S3-06/07.
- Opt back into strict behavior per-key or globally: `pointsman.resolution.unknown-model: resolve-only`
  (ladder runs, unresolvable ⇒ 400) or `reject` (only exact ids accepted).
- Unchanged: a request naming a model **outside** the key's allow-set is still **403**
  `model_not_allowed` (never laundered into a serve); an image request with no vision-capable
  allowed model is still **400** `no_capable_model_allowed`.
