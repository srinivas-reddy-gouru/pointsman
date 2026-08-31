# Response headers

**Every header the gateway adds to a chat completion, and the condition under which it appears.**
The condition is the point. An earlier version of this list named the headers and not the
conditions, and was wrong in a way only running it revealed: several of these are absent on an
ordinary request, and a client that reads them unconditionally gets a null rather than a value.

Every entry below was checked twice: against the code that sets it, and against a real response
from a running gateway.

## The ones that are always there

- `X-Request-ID` - the correlation id for this request, also on every log line it produced. Quote
  it when reporting a problem.
- `X-Requested-Model` - the model string exactly as you sent it, after whitespace stripping. This
  is what you asked for, not what answered.
- `X-Cache` - `MISS`, `HIT-L1`, or `HIT-L2`. L1 is the in-process exact-match tier; L2 is the
  shared semantic one.
- `X-Cache-Threshold` - the similarity a semantic hit needs, `0.92` by default.
- `X-Cache-Semantic` - why the semantic tier did or did not run: `not-consulted` when the exact
  tier already answered, `skipped-short` when the prompt is too short for a meaningful embedding.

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

- `X-Model-Resolution` - the same event in one word, absent under the same conditions. A request
  that laddered through a fallback overwrites it with `fallback(<primary> -> <served>)`.
- `X-Routing-Mode` - only on a smart-routed request, naming the mode chosen.
- `X-Semantic-Group` - only when a prompt was routed to a group by meaning.
- `X-Attempted-Models` - only when the request laddered, listing every model tried in order. Its
  absence means the first choice answered.

**`X-RateLimit-Remaining-Requests` and `X-RateLimit-Remaining-Tokens` - only when a rule of that
metric applied to you.** These are per-metric and independent: a tenant with a requests-per-minute
rule and no token rule gets the first header and not the second. Absence means no rule of that kind
governs this request, which is not the same as unlimited - a rule may exist at a scope that did not
match. The number is the tightest remaining across every rule that did apply, so it answers "how
many more" rather than "how big is my limit".

**`X-Decision-Id` - only when the router actually had a choice.** A request naming one model
directly has nothing to decide, so there is no decision and no id. It appears when a group or a
learning strategy picked among candidates, and it is the handle you quote when reporting how the
answer turned out. Without it there is nothing to attach feedback to.

- `X-Degraded` - only when a limit rule substituted a cheaper model, formatted `<from>-><to>`.
- `X-Guardrail-Result` - only when a guardrail rule acted.
- `X-Served-Provider` and `X-Provider-Model` - who answered and under what name. Present whenever a
  provider answered, absent on a cache hit, because nobody did.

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
