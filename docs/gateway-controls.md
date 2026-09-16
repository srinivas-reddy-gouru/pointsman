# Limits, budgets, and the other controls

**Who this is written for:** someone about to put a cap - money, tokens, or requests - on real
traffic, who needs to know what the gateway will actually do when the cap is reached. Derived
from the code at HEAD, with the wire shapes taken from the live admin API; where this page and
the code disagree, the code wins and the disagreement is a bug report.

This page owns rate limiting, budgets, the context-window pre-check, and provider health. Its
two neighbours own the rest of the control plane: [guardrails](guardrails.md) inspect *content*,
and [auth and tenancy](auth-and-tenancy.md) decides *who is asking*. Task-shaped versions with
every command run: [issue a key and set budgets](how-to/issue-keys-and-set-budgets.md).

## One rule shape, not four features

Rate limits, token limits, and spend budgets are the same object here: a **limit rule**. There
is no separate budget system to learn - a monthly dollar cap and a per-minute request cap are
the same JSON with different words in three fields:

```json
{
  "applies_when": {"model": "gpt-4o"},
  "count_by":     ["credential"],
  "amount":       "cost",
  "budget":       25,
  "window":       {"kind": "calendar", "count": 1, "unit": "month",
                   "anchor_zone": "UTC", "anchor_reset_time": "00:00", "anchor_day": 1},
  "action":       "block"
}
```

Read it as a sentence: *when* a request matches (`applies_when`), count its `amount` into a
counter keyed by `count_by`, over `window`; when the counter would pass `budget`, take
`action`. Every part has a closed vocabulary, and an unknown word is refused at the door
rather than stored and ignored:

- **`amount`** - what is counted: `requests`, `tokens`, `input_tokens`, `output_tokens`, or
  `cost` (dollars, priced through the same chokepoint the ledger uses).
- **`applies_when` / `count_by`** - eleven attributes: `scope`, `principal`, `credential`,
  `session`, `agent`, `task`, `model`, `provider`, `endpoint`, `environment`,
  `request_fingerprint`. `applies_when` decides which requests the rule governs; `count_by`
  decides how many counters it fans into. "50 requests a minute per credential per model" is
  `count_by: ["credential", "model"]` - one rule, a counter per pair.
- **`window`** - `rolling` (the last N units, sliding) or `calendar` (resets at an anchor:
  zone, time, day). A monthly budget that resets at midnight UTC on the 1st is a calendar
  window; "no more than X in any 10 minutes" is a rolling one.

Rules attach to the tenancy tree - `POST /admin/organizations/{org}/rules` is the common door -
and compose downward: a parent's rule counts a child's traffic too, so a child cannot escape
what a parent caps - but the resolver does not enforce "only tighten": rules with identical
identities compose tightest-wins, and everything else stacks as independent counters, each
able to refuse on its own.

## The five actions, and what each is for

The ladder is complete: every action you can store is honoured.

- **`warn`** - counts and emits, never refuses. The honest first move: run a `warn` rule for a
  billing cycle to learn what a team actually spends before you cap them. Warn is an event,
  not a state - a duration on it is refused at creation rather than stored meaninglessly.
- **`block`** - refuses, with the deciding counter's own numbers in the refusal so the caller
  sees which limit and how much room it had.
- **`throttle`** - holds the request and retries instead of refusing. The wait is *derived
  from the counter's own refill rate*, not configured - a configured delay would be a second
  number free to drift from the first.
- **`degrade`** - substitutes the cheaper model the rule names (`degrade_to`) instead of
  refusing: service stays up at lower quality. The substitution is disclosed on the response
  (`X-Degraded`) - a silent substitution is a lie about what served, so there are none.
- **`halt_session`** - refuses *and* persists a halt against the session for exactly the
  rule's `action_duration_seconds`. This is the runaway-agent brake: one loop burning money
  gets its session stopped without touching the credential's other traffic.

## What enforcement actually is

Everything a request will consume is reserved **atomically** before the provider is called -
all the counters in a slot group or none of them, so a request never half-spends a budget it
was about to be refused for. When a platform-wide ceiling and a tenant's own rules both apply,
that is two atomic calls, ceiling first: a tenant refusal releases the ceiling's reservation
best-effort, and a lost release counts high only until the window rolls. A refusal costs the
provider nothing and the counters nothing.

You can see enforcement working from the outside: when a rule applied to your request, the
response carries its headroom (`X-RateLimit-Remaining-Requests`, `-Tokens`). **An absent
header means no rule of that kind matched** - which is not "unlimited", it is "nothing you
configured governs this", and if you just set a budget and see no headroom header, the rule is
attached somewhere your request does not pass through. That distinction is deliberate: a
reassuring number that means nothing is the worst thing a header can carry.

## When Redis is down

The fast counters live in Redis, and the failure posture is split on purpose:

- **Rate limits fail open** - requests are admitted uncounted. A rate limit protects a
  provider from bursts; refusing all traffic because the limiter's store died is a worse
  outage than the burst it prevents.
- **Budgets fail closed, and the posture is yours to choose** (`pointsman.budget.failure-mode`,
  default `deny`). Under `deny` the ledger is not read during the outage: a request governed by
  any enforcing spend cap is refused with a 503 (`budget_unverifiable`), including a caller already
  over a cap, and traffic with no enforcing spend cap passes. No capped spend is admitted, so there
  is no overshoot, and a counter-store outage cannot turn into a database outage through spend sums
  (it did before the 15 September review: a stalled gateway held every pooled connection in them - and the
  16 September fault runs showed that review had closed only PART of it, see below).
  Under `allow` spend checks read the durable record in Postgres (`usage_events`) instead of the
  counters: cost caps keyed by credential, by user, by the app scope or by the org scope are answered
  by a sum over committed ledger rows, and a cap on an authored deep scope, the platform ceiling, a
  model or a session cannot be read, so it is skipped and counted in
  `pointsman.budget.oracle.unanswerable`. At most `pointsman.budget.ledger-fallback-max-concurrent`
  such reads run at once; a request that finds none free gets the same 503. The ledger read does not
  reserve: concurrent requests at the boundary of an answerable cap each read the same committed sum,
  so under `allow` several can be admitted against the last dollar at once. That overshoot is bounded
  by the length of the outage and the traffic that arrives during it.

  **The two modes, and what each guarantees.** `deny` is the default: when the counter store
  is down and an applicable cap cannot be read from the ledger, the request is refused with a
  **503** and the error code `budget_unverifiable`. That is deliberately not the budget's 402 -
  a 402 says you are over your cap, and this says the gateway cannot currently tell. It is a
  distinct code so a caller can tell it from provider unavailability. `allow` restores the
  behaviour described above, in which an unreadable cap is skipped and the request admitted.

  **What `deny` does and does not buy.** It refuses what cannot be READ. It does not make the
  answerable caps into reservations, so the concurrency overshoot in the paragraph above
  survives in both modes: several requests at the boundary of a readable cap still see the same
  committed sum. Closing that needs a lock taken during exactly the outage that removed the
  counter store, and it is not in this release
  ([known-issues.md](known-issues.md), KI-6).

  **A request that is already refusing reads no ledger at all (16 September 2026).** The bound above applies to reads
  that can still decide something. Two paths were reaching the ledger when they could not: a FENCED request - the store
  answered, and answered that its balance cannot be believed - which is refused `budget_recovering` whatever the sum
  says; and the ordinary healthy path, which was not bounded at all, because the bound had been written as an
  outage-only measure. Both now return no advisory balance rather than querying, and every advisory read takes one of
  the permits regardless of breaker state. This is not a tuning detail: at 200 rps against a five-million-row ledger
  those sums occupied all twenty pooled connections during plain warmup, before any fault was injected, and a gateway
  that cannot obtain a connection cannot resolve an identity - so **both** gateways refused **every** request, budgeted
  and unbudgeted alike, with 503 at the auth filter. Spend-sum execution time on the request path is capped at one
  second; the admin spend view reads the same sum unbounded, since one deliberate operator query is not what floods a
  pool.

  **When the store is reachable but cannot be believed: `budget_recovering`.** The modes above cover a store that
  does not answer. A store that answers after losing data is a different failure: a counter restored from an older
  snapshot, flushed, or lost on its own used to read as unspent and grant the spend again. Every cost counter now
  lives in a trusted epoch per tenant slot, checked inside the same atomic script that reserves. The check fails
  when the epoch is missing, the Redis process is not the one that wrote it (any restart, failover or reload), it
  belongs to another generation, or a counter inside it is gone. A request under an enforcing cost rule (block,
  degrade, throttle) is then refused with **503** and `budget_recovering`, in both modes, because admitting would
  re-grant recorded spend. A WARN cost rule stays advisory, and request and token limits are unaffected. The
  refusal lasts until the balance is recovered or an operator attests it. A clean Redis restart refuses budgeted
  traffic too: the gateway cannot tell a clean restart from a stale one without evidence. The first boot after the
  upgrade adopts the counters already in Redis, once. The store checks that close in-process rollback (an ACL
  denying `RESTORE`, `FLUSHALL` and similar to the gateway's Redis user, and `maxmemory-policy noeviction`) report
  rather than refuse by default, because the shipped Compose runs one shared Redis without an ACL user.
  Design: [budget-recovery.md](project/design/budget-recovery.md).

  **How long a store-check fence lasts, and what shortens it.** Under `store-checks=enforce` a counter-store outage
  also fails these checks, so budgeted traffic stays refused `budget_recovering` until a check PASSES - which used to
  mean the next scheduled one, up to a full `pointsman.budget.fence.store-check-ms` (default 60s) after the store had
  recovered. The counter breaker closing now asks for a fresh check instead of waiting for the schedule: it runs
  asynchronously, one at a time per gateway (the scheduled sweep included), coalesces a flapping breaker into a single
  follow-up, and publishes a pass only on what the check itself found. Expect seconds rather than an interval;
  measured at 3.2-4.2s on both replicas across four five-million-row fault runs, against 65.6s before. **This changes
  only the transient case.** For genuine counter loss the fence still requires a recovered or attested balance, so the
  operator-time wait described above is unchanged - see [known-issues.md](known-issues.md), KI-7.

  **An ACL check that cannot be read is a failure, not a pass.** `ACL DRYRUN` answers a denied command with an ordinary
  reply, so an exception from it means the check did not run - a lost connection, a server error, an unsupported form.
  That case previously read the error as the answer and, since the error is not `OK`, certified the very ACL it had
  failed to inspect. Health now reports `<COMMAND> denial unverified: <cause>` and the check fails, so under `enforce`
  the fence stays closed until the denials are genuinely read. If you see that string, the gateway is telling you it
  could not inspect the counter store - not that the store is misconfigured.

  **Why `deny` is the default, given that rate limits above fail open.** The asymmetry is the
  point. Over-admitting on a rate limit is bounded - one window, per instance - and repairs
  itself when the store returns. Over-admitting on a spend cap is unbounded and cannot be
  repaid. The same split is shipped by Envoy as opposite defaults in one codebase, and by
  Helicone inside one worker. `deny` bites only when a cap actually applies and cannot be
  proved, so a deployment with no cost caps configured is never refused by it.

## The context window

A model's context window is ONE budget that input and output are drawn from together. Until the
September 2026 review the gateway did not treat it that way: it compared the input estimate
against the window, checked the requested output against the model's output ceiling separately,
and never added them. So 120,000 input tokens with a 16,384 output cap passed both halves of a
128,000-token window, and the provider refused what the gateway had admitted.

Three things changed.

**One count, not two.** The context filter now counts what the budget reservation charges for.
They used to disagree: the filter counted message text, the reservation counted text plus tool
definitions, and on a request carrying a large tool schema the two differed by a factor of
three, so whether the request was admitted depended on which check happened to look. Both now
go through the same estimator, and the result carries what it covers and how far it can be
trusted, because a bare integer cannot tell a caller an exact count from a guess. Precisely:
they agree because they call the same code, not because one value is threaded between them.

**Input plus reserved output must fit, and on every gate.** With one exception, below. A separate
input ceiling is checked on its own where a provider publishes one (GPT-5.6 Sol allows 922,000
of input inside a 1,050,000 window); where none is published, none is invented, and the window
is the ceiling. The rule lives in one place and both gates call it: the filter that narrows the
initial candidate set, and the predicate every FALLBACK HOP passes through. A rule written only
in the filter would leave the ladder admitting what the filter refuses, which is how the
original request reached a provider at all.

  Read the scope honestly. When the caller sent `max_tokens`, that number is required in full
  and the sum can fail. When the caller sent none, the assumed reservation is clamped to the room
  left, so the sum cannot fail and the only refusal is a prompt that fills the window outright.
  A capless request is therefore checked for input fit, not for answer size, and the budget still
  reserves its flat default rather than the clamped figure. Making the reservation reserve the
  same number it admitted on is the next change.

**A cap the caller chose is never quietly shrunk.** If a request that asked for 16,384 output
tokens does not fit, it is refused rather than served with a smaller cap than it asked for. A cap
the GATEWAY assumed, because the caller sent none, is bounded by what the model could actually
produce: reserving a flat 4,096 against a model whose entire window is 1,000 was arithmetic
nobody meant.

**The exception, and the knob** (`pointsman.context.admission-policy`). Providers disagree about
an over-ask. The OpenAI-compatible APIs refuse it. Claude 4.5 and later accept it and stop
generating when the window is reached, reporting a distinct stop reason. So:

| Value | What it requires |
|---|---|
| `provider-compatible` (default) | What the selected model's provider would accept. On a model whose row declares `context_overflow: TRUNCATE`, an over-ask is admitted, because refusing it would be the gateway inventing a limit its provider does not have. |
| `reserve-output` | Room for the whole requested output, on every model. Stricter on purpose: for callers who would rather be refused up front than receive a reply that stops mid-sentence. |

Truncation is a property of the model ROW and is never inferred from the adapter, because the
same adapter serves models of both kinds. A row that has not declared it has not promised it, and
both policies refuse the over-ask there.

**When a truncation actually happens, the caller is told.** Admitting an over-ask is only
defensible if the reply says it was cut short, so Anthropic's `model_context_window_exceeded`
now reaches an OpenAI-shaped caller as `finish_reason: "length"`, on the streamed and the
non-streamed path alike. It used to arrive verbatim, which is not a legal value in that field, so
a client switching on `length` read a truncated answer as a complete one. The two truncations,
yours and the window's, are indistinguishable to the caller by design; what that costs an
operator is recorded in `known-issues.md`.

**What this does NOT yet fix.** The count is still a `chars/4` estimate, and the change above is
about consistency and arithmetic rather than accuracy. The estimate over-counts ordinary English
and under-counts code, JSON and every non-Latin script, by a wide margin in the last case, and it
does not count the provider's per-message framing or an image's own cost at all. So the admission
arithmetic is now honest about a number that is not yet reliable. Treat context enforcement as a
guard against obvious overflow, not as a guarantee, until the counter itself is replaced.

Running more than one gateway instance changes none of this but adds sharing questions -
which counters are shared, which are per-instance, and what a Redis Cluster deployment can and
cannot do - all catalogued in [multi-instance.md](multi-instance.md).

## The context-window pre-check

A model whose registry row declares `context_window` refuses an over-long prompt **before the
network call** - a zero-cost 400 naming the limit, instead of a provider round-trip that was
always going to fail. A model with no declared window cannot be pre-checked; the failure then
comes back from the provider and enters the fallback ladder like any upstream error. Declaring
windows on your model rows is the cheap fix.

## Provider health, and what routing does with it

Health is tracked per provider and consumed by routing automatically:

- **Probes** - a one-token call you trigger from the registry
  (`POST /admin/registry/providers/{id}/probe`), advisory, recorded on the row.
- **Circuit breakers** - repeated *retryable* failures open a breaker and take the provider
  out of candidacy until it half-opens. Caller mistakes (4xx-class errors) never open one:
  one malformed request must not take a provider away from everybody.
- **Cooldowns** - a 429 puts the specific key on a cooldown clock rather than tripping the
  breaker: rate pressure heals by waiting, and probing again on the clock is the fastest
  honest recovery. Billing exhaustion (an empty account) is treated the same way - cooldown,
  not breaker - plus an operator-facing ERROR log, because a rate limit resolves itself and
  an empty account does not.

None of this needs configuration to be safe: the fallback ladder re-derives its candidates
against live breaker and cooldown state on every hop. The strategy layer above it -
including what each strategy does badly - is [routing-strategies.md](routing-strategies.md).

### "My requests stopped reaching a provider" - three conditions, three answers

Traffic stops reaching a provider for one of three reasons, and they need different fixes, so
the gateway responds to each differently and discloses each differently. This is the section
to read with a log and a metrics scrape open.

**A rate limit is the provider's condition, about one key.** They will serve again shortly
and, most of the time, they say when. The gateway cools the key that saw the 429 (and only
that key: a sibling in the same pool keeps serving), waits the amount the provider asked for,
and probes again. It reads the ask from the response headers in this order: `Retry-After` as
seconds or as an HTTP date, `retry-after-ms`, then the earliest of any reset headers present
(OpenAI's `x-ratelimit-reset-*` as durations like `6m0s`, Anthropic's
`anthropic-ratelimit-*-reset` as RFC 3339 instants). Earliest, not latest, because a probe
that comes too early costs one 429 and re-learns the wait, while a probe that comes too late
idles a key for nothing. A provider that says nothing, which xAI and DeepSeek document and
Kimi promises only for overload, gets the configured default
(`POINTSMAN_ROUTING_COOLDOWN_SECONDS`, five seconds). **There is a ceiling**: an ask above
`POINTSMAN_ROUTING_COOLDOWN_MAX_SECONDS` (five minutes) is clamped to it, and the cooldown
log line says both numbers, so a persistent 429 loop is never a mystery about why the gateway
probed sooner than the provider wanted. A rate limit never opens the circuit breaker, per
key or per provider: it is capacity, and it resolves on its own.

What you observe: the request that met the 429 carries `X-Model-Resolution:
fallback(... rate_limited)` when the ladder found another deployment, and a terminal error
when it did not; the gateway log has `[cooldown] <deployment>@<key id> -> cooling for 20s (provider asked
20s, Redis)`, or `(default, ...)` when nothing was signalled, or `(provider asked 21600s,
clamped to the 300s ceiling (pointsman.routing.cooldown-max-seconds), ...)` - all three run
while writing this; `pointsman_provider_credential_cooled_total` increments
for that key and `pointsman_provider_credential_live` drops by one for the deployment; the
breaker state stays closed. Nothing about the model's quality is learned from it.

**A budget is your own condition.** You set a cap and hit it. Waiting for the window to roll
could be days, so the gateway does not wait: a request refused on budget serves elsewhere
immediately, and nothing is cooled and nothing penalised, because there is nothing to wait
for. A tenant budget refuses outright (`402 budget_exhausted`, once no affordable model is
left, carrying the cheapest estimate and the remaining balance); a provider-side budget - the vendor saying your account is empty or
capped, which OpenAI, Kimi and Anthropic all send as a 429 with a body that names it - is
treated as billing exhaustion: the key cools like a rate limit, and the only signal today is the
cooldown's own INFO line naming the deployment and the basis; there is no operator-facing
ERROR log that says which account to top up. It is not a breaker failure either, for the same
reason.

**A provider outage is a health condition, and that is what the breaker is for.** Upstream
5xx, timeouts and connection faults are recorded against the provider's breaker; at five
recorded calls with half or more failed it opens for ten seconds, then admits three probes.
While it is open the provider is excluded before any attempt, and a concrete-model request is
served by the provider fallback with
`X-Model-Resolution: fallback(<model> -> <served>, pre-attempt, unavailable)` on the response
(run while writing this); what you observe beside it is
`resilience4j_circuitbreaker_state{name="<provider>",state="open"} 1.0` on the scrape, the
health filter's log line counting healthy candidates, and `X-Served-Provider` naming someone
else. The reason word is deliberately `unavailable` and nothing more specific: which mechanism
excluded the provider is a fact about other callers' traffic, and the wire describes only yours.
The breaker is per provider, not per key: an outage takes every key down together, which is
correct, and a rate limit on one key never reaches it, which is what keeps a sibling serving.

## Reading what is in force

`GET /admin/control/effective` is the one honest answer to "what is actually governing
traffic right now": every control with its value, where the value came from, and whether it
can change without a restart. The dashboard's control pages render this same surface - they
cannot drift from it, because there is nothing else to render.
