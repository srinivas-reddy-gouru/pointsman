# Response headers

**Every header the gateway adds to a chat completion, and the condition under which it appears.**
The condition is the point. An earlier version of this list named the headers and not the
conditions, and was wrong in a way only running it revealed: several of these are absent on an
ordinary request, and a client that reads them unconditionally gets a null rather than a value.

Every entry below was checked twice: against the code that sets it, and against a real response
from a running gateway.

## The ones that are always there

- `X-Request-ID` - the correlation id for this request, also on every log line it produced. Quote
  it when reporting a problem. A caller may supply one and it is used verbatim when it is 1 to 128
  characters of letters, digits, `.`, `_` or `-`; anything else is replaced by a generated id, which
  is the one echoed here (review finding 8.15: an unbounded value reached every log line).
- `X-Pointsman-Request-ID` - the gateway's own identity for this request, a UUID minted on receipt and
  set before anything else can refuse it, so it is on refusals (401, 503 `overloaded`, 503
  `accounting_unavailable`) and on streams as well as on answers. It is the value the usage ledger, the provider
  dispatch records and the budget reservation rows are keyed by, so it joins your record of an attempt to the
  gateway's even when the request left no ledger row. Never taken from the request: a value you send in this
  header is ignored, and reusing an `X-Request-ID` does not reuse it. A client that disconnects before the response
  headers arrive never sees it; that attempt cannot be joined.
- `X-Requested-Model` - the model string exactly as you sent it, after whitespace stripping. This
  is what you asked for, not what answered.
- `X-Cache` - `MISS`, `HIT-L1`, or `HIT-L2`. L1 is the in-process exact-match tier; L2 is the
  shared semantic one.
- `X-Cache-Threshold` - the similarity a semantic hit needs, `0.92` by default. Present when a
  semantic tier is configured for the request's modality; absent when none is.
- `X-Cache-Semantic` - why the semantic tier did or did not run: `consulted`, `not-consulted`
  when the exact tier already answered, `skipped-short` when the prompt is too short for a
  meaningful embedding, `skipped-temperature` when the request is sampled (an explicit
  temperature above zero, or no temperature at all, under the default `exact-only` mode),
  `skipped-tools`, `skipped-window`, `skipped-mutable-image` (an image by remote URL is never
  cached), `skipped-circuit-open` when the L2 circuit breaker refused the operation (no embedding
  or index lookup happened), `replay-refused` (an entry existed but its served model is outside your key's allow
  set: served as a miss and routed), `bypassed`, `disabled`, `unready`, `error`.

## The ones that appear only when something happened

**`X-Resolved-Model` - only when resolution CHANGED the model, and the value is annotated rather
than bare.** If you asked for a name that exists exactly as written, this header is absent, because
nothing was resolved. When it does appear it carries the reason in parentheses:

```
X-Resolved-Model: gpt-4o-mini (normalized from "GPT-4O-MINI")
```

The parenthetical is one of `alias`, `prefix`, `normalized`, `redirect`, `default`, `fallback`,
`substituted`, `smart:<mode>`, or `semantic`. **Do not parse the value as a model name** - split on
the first space, or read `X-Provider-Model` instead, which is always the bare identifier the
provider itself reported.

- `X-Model-Resolution` - the same event in one word, absent under the same conditions. The value
  `fallback (unresolvable "<name>")` appears only where unresolvable names are opted in to
  `fallback-to-allowed` (globally or per key): the shipped Compose profiles refuse such a name
  with `400 model_unresolvable` instead. A request
  that laddered through a fallback overwrites it with
  `fallback(<primary> -> <served>, rung <n>, <error>)`. A request whose model was excluded
  before any attempt, because its provider's breaker was open or every key was cooling, and
  was served by a provider fallback instead carries
  `fallback(<requested> -> <served>, pre-attempt, unavailable)` and no `X-Attempted-Models`,
  since nothing was attempted. The reason is always the one word `unavailable`: the caller
  learns that a substitution happened and what served, which is their own request's outcome,
  and not whether a breaker or a cooldown caused it, which is other callers' traffic.
- `X-Routing-Mode` - only on a smart-routed request, naming the mode chosen.
- `X-Semantic-Group` - only when a prompt was routed to a group by meaning: the caller sent
  no model, no key default applied, and the best description match cleared the semantic
  threshold.
- `X-Semantic-Score` - beside `X-Semantic-Group`, the cosine similarity that won (four decimal
  places). This is the number to read before touching
  `pointsman.routing.semantic-threshold`: a fleet of scores hugging the threshold is a
  threshold doing work, and scores far above it mean the dial has slack.
- `X-Attempted-Models` - only when the request laddered, listing every model tried in order. Its
  absence means the first choice answered.

**`X-RateLimit-Remaining-Requests` and `X-RateLimit-Remaining-Tokens` - only when a rule of that
metric applied to you.** These are per-metric and independent: a tenant with a requests-per-minute
rule and no token rule gets the first header and not the second. Absence means no rule of that kind
governs this request, which is not the same as unlimited - a rule may exist at a scope that did not
match. The number is the tightest remaining across every rule that did apply, so it answers "how
many more" rather than "how big is my limit".

**`X-Decision-Id` - only when the OUTCOME-LEARNING router made the choice.** This is narrower than
it sounds and the narrowness is the point: it is the handle you quote when telling the gateway how
an answer turned out, and feedback is only meaningful about a decision something can learn from.

A request naming one model directly has nothing to decide, so there is no header. **But a group
using a non-learning strategy has no header either, even though it plainly chose.** A
`weighted-random` group picks between candidates, writes a decision id to the log, and still sends
no `X-Decision-Id`, because a random draw has nothing to update. Only a bandit decision carries the
header, which is the same condition the reward endpoint itself applies.

So the rule for a client is: **if the header is absent, there is nothing to rate**, and that is a
statement about the routing strategy rather than about whether routing happened.

**`X-Decision-Receipt` - the same decision, signed, alongside every `X-Decision-Id`.** Send either
one back as `decision_id` when you rate an answer. They differ only in where the rating can land.
The bare id correlates through an in-process memo held by the instance that made the decision, so
behind a load balancer it only works if your rating happens to return to that instance - at ten
instances, one time in ten. The receipt carries the facts with it, so any instance can attribute
the rating without shared state, which is what makes ratings usable on more than one gateway.
Prefer the receipt; the bare id keeps working.

The receipt is **signed, not encrypted**. Anyone holding it can decode it and read the sampling
key, the served arm, the routing provenance and the trace ids - all of which the response's own
headers already disclose. What the signature buys is that it cannot be altered or used by another
key: the API key that made the decision is bound into the signature rather than written into the
receipt, so a receipt only ever rewards the decision it was issued for, and only for the caller who
made it. A receipt is refused once it is older than the decision memory's window
(`pointsman.bandit.decision-memory-ttl-min`, fifteen minutes by default), the same age the bare id
would have expired at.

Since 17 October 2026 a receipt starts `v3.` and also carries the decision's own time (the call's
start) beside the time it was sealed, so a rating sent as the receipt and the same rating sent as
the bare id are one rating to the learner, wherever each lands. Treat the receipt as opaque: a `v2.`
receipt issued before the upgrade keeps working until it expires.

- `X-Degraded` - only when a limit rule substituted a cheaper model, formatted `<from>-><to>`.
- `X-Guardrail-Result` - only when a guardrail rule acted.
- `X-Served-Provider` - who answered. Present whenever a provider answered, including at the first
  chunk of a live stream; absent on a cache hit, because nobody did.
- `X-Served-Generation` - only when the serving model's registry row fixes a generation setting
  (`reasoning_effort=<value>` or `thinking_mode=<value>`): the setting that attempt was serialized with, from the snapshot the
  request was admitted under. Set on synchronous and buffered responses and at the first chunk of a
  live stream, from the same serve decoration as `X-Served-Provider` (observed on a live stream
  against a real provider, campaign 76). The code also sets it on a synchronous cache hit, naming
  the setting of the cached answer's model in the admitted snapshot - the setting the cache
  identity was keyed on; that case is not covered by a test.
- `X-Provider-Model` - the name the provider itself reported, sanitized (characters outside
  `[A-Za-z0-9._:/@+-]` replaced, at most 96 kept). Present on a synchronous provider-served
  response; never set on a live stream (the concrete model arrives in the first chunk, after the
  headers), and absent on a cache hit. It is evidence, not the billed identity: a name the
  deployment does not accept leaves the usage unverified (see
  [compatibility](compatibility.md)).
- `X-Quality-Route` - only on a `quality-guarded` group (experimental, off by default): whether the
  SERVED model was `qualified` or the declared `baseline` (with its closed `reason`), the profile and
  the policy version. `outside` would mean a routing bug and is counted as an invariant breach.
- `X-Quality-Receipt` - with `X-Quality-Route`, when the caller's key belongs to an organization: a
  signed, unencrypted receipt binding the organization, decision, served model, profile, policy and
  serving conditions. Cite it in `POST /v1/quality/assessments`. See
  [quality-guarded routing](../how-to/quality-guarded-routing.md).
- `X-Quality-Audit: selected; lane=audit; p=<rate>` - only when the audit lane selected this response
  (decided at serve time, before any outcome). The application's validator should label it; an
  unlabelled selection makes a sealed audit cohort incomplete.
- `X-Quality-Cascade: primary_accepted; stages=1; check=format` or `escalated_accepted; stages=2; check=format` -
  only on a cascade group (experimental, off by default). `check=format` means the answer passed a FORMAT check
  (shape, not correctness); semantic verification is not implemented. Present on every released answer there; a
  refusal is a 502 `quality_cascade_unverified` with the reason instead. See
  [the bounded cascade](../how-to/quality-guarded-routing.md#7-the-bounded-cascade-experimental-off).

## Request headers you can send

- `X-Cache-Control: no-cache` - skip the cache for this request, both tiers.
- `X-Cache-Context-Mode` and `X-Cache-Temperature-Mode` - override how the cache scopes this
  request. See [the semantic cache](../semantic-cache.md).
- `X-Guardrails` - override which guardrail set applies.
- `X-Include-Reasoning` - ask for reasoning content where the provider supports it.

## Why some of these are absent rather than empty

A header that is always present with an empty or sentinel value teaches a client to check for the
sentinel, and clients forget. A header that is absent unless it means something forces the check to
happen at the only place it can be got right. That is why `X-Decision-Id` is missing rather than
blank on a direct request, and why the rate limit headers do not report a fabricated ceiling when
no rule applies.
