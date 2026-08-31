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
and compose downward: a child scope's rules can only tighten what a parent allows, which is a
property of the resolver, not a validation to trust.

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

Everything a request will consume is reserved in **one atomic operation** before the provider
is called - all the counters or none of them, so a request never half-spends a budget it was
about to be refused for. A refusal costs the provider nothing and the counters nothing.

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
- **Budgets fail closed onto the ledger** - spend checks fall back to the durable record in
  Postgres and keep being enforced. Money does not get a fail-open.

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
- **Cooldowns** - a 429 puts the specific provider on a cooldown clock rather than tripping
  the breaker: rate pressure heals by waiting, and probing again on the clock is the fastest
  honest recovery. Billing exhaustion (an empty account) is treated the same way - cooldown,
  not breaker - plus an operator-facing ERROR log, because a rate limit resolves itself and
  an empty account does not.

None of this needs configuration to be safe: the fallback ladder re-derives its candidates
against live breaker and cooldown state on every hop. The strategy layer above it -
including what each strategy does badly - is [routing-strategies.md](routing-strategies.md).

## Reading what is in force

`GET /admin/control/effective` is the one honest answer to "what is actually governing
traffic right now": every control with its value, where the value came from, and whether it
can change without a restart. The dashboard's control pages render this same surface - they
cannot drift from it, because there is nothing else to render.
