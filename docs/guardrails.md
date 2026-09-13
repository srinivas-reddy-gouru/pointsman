# Guardrails

**Who this is written for:** someone deciding whether to turn a rule on, who needs to know
what it inspects, what happens when it fires, and - the question that actually decides
whether a rule is safe to enable - what happens when the rule itself breaks. The rule
catalog below was read from a running gateway's own control surface, not from a plan.
Configuring one end to end, with the mistakes made doing it:
[the how-to](how-to/write-and-enforce-a-guardrail.md). The original design document this page
replaced is preserved at
[project/design/guardrails-design-week3.md](project/design/guardrails-design-week3.md).

## The model: a chain with modes

Every request walks an ordered chain of rules on the way in (the **input** stage), and every
response walks one on the way out (the **output** stage). Each rule is in one of three states:

- **off** - present but inert.
- **monitor** - evaluates and records, never refuses. A monitor rule that would have blocked
  writes a `flag` event and the request proceeds untouched.
- **enforce** - acts: blocks, redacts, or transforms. An enforcing block halts its stage -
  rules after it never see the request.

The mode distinction carries into failure, and this is the part to read twice: **a rule in
`monitor` that errors fails open; a rule in `enforce` that errors fails closed** with a
distinct, retryable error code - because "the safety check could not run" is not the same
claim as "content blocked", and a caller must be able to tell them apart. Each rule can opt
into failing open under error individually (`fail_open_on_error`, default false), and every
degradation that reaches the chain as an error is counted per rule on
`GET /admin/ops/guardrails/health` (`failed_open` / `failed_closed`), so a rule that fails
that way is a number, not a mystery. Two regex paths never reach it: a pattern that trips
the ReDoS budget is skipped as no-match (allow) with a warning log and no metric, and an
invalid pattern is dropped at boot with a warning log - both are silent to the health page.

## The rules

Twenty-six ship: twenty-one rule-based, and five that call an external service - three of
them vendor ML moderation (OpenAI, Mistral, Azure), a generic webhook and a log shipper.
Grouped by what they are for:

**Content safety, input** - `secrets` (credential shapes in prompts), `pii` (redact or block:
email, SSN, credit card, phone - regex engine by default, Presidio pluggable),
`prompt-injection-heuristic`, `blocked-pattern` (operator regex list).

**Shape and hygiene, input** - `max-messages`, `char-count`, `word-count`, `sentence-count`,
`case-check`, `contains` (word blocklist, or require-list with `not`), `ends-with`,
`add-prefix` (inject a system/user prefix), `regex-replace`.

**Output checks** - `response-pii`, `response-blocked-pattern`, `max-response-tokens`,
`not-null`, `contains-code` (require or forbid a code block), `json-keys`, `json-schema`,
`valid-urls` (optionally resolves each URL against a budget - hallucinated links caught
before your user clicks them).

`max-response-tokens` compares generated `usage.completion_tokens` with its configured
limit, including reasoning tokens normalized into that count by an adapter. Prompt
tokens are governed by context admission. Before the live-corpus fix, this output
rule incorrectly compared total prompt-plus-completion usage, so a short response
to a large prompt could be blocked after the provider call. The default remains
32,768; a completion exactly at the limit is allowed.

**External services, both stages** - `openai-moderation`, `mistral-moderation`,
`azure-content-safety`, a generic `webhook` (your service gets the payload, votes, and can
time out into the fail posture above), and `log` (ship the payload to a collector, monitor
by nature).

The authoritative list with every parameter, its type, its bounds, and whether it is
live-editable is `GET /admin/control/effective` - the page you are reading enumerates and
explains, but the surface is generated from the running chain and cannot go stale.

## Configuring a rule

Cheap facets - enabled, mode, thresholds, word lists - change live through
`PUT /admin/control/guardrails/{rule}`, no restart:

```json
{"enabled": true, "mode": "monitor", "params": {"words": ["codename"], "operator": "any"}}
```

Two traps: **rule parameters nest under `params`** (a flat body gets a 204 and the parameters
are silently ignored - read the effective surface back after writing), and rules that
*validate* fire when their condition **holds** (`contains` is a blocklist by default; `not`
inverts it). Regex-carrying parameters are the exception to
live editing: patterns are compiled and ReDoS-screened at boot, so `blocked-pattern`,
`response-blocked-pattern` and `regex-replace` patterns change by config and restart - the
first two are named as refused by the settings service, the third by its own boot-declared
parameter shape, and the write path refuses a stored change to any of them.

Secrets set on external rules (API keys for moderation vendors, webhook auth) are
write-only: the surface reports `present: true/false`, never the value, and an update that
omits a secret keeps it while an explicit `null` clears it.

## Test before traffic

`POST /admin/guardrails/dry-run` walks a pasted prompt (and optionally a response) through
the real chain and returns a per-rule verdict - `would pass`, `would block`,
`would redact: N`, `not reached` - with three guarantees: no audit rows, no metric
movement, and external services are never called with your test text (their rows read
`external - not evaluated`). Disabled rules shadow-evaluate too, so you can see what a rule
*would* do before enabling it at all.

## Scopes: tightening only

The chain above is the global configuration. A tenant admin can tighten rules for their own
organisation - enable something globally off, push monitor to enforce - through
`PUT /admin/control/guardrails/{rule}/tenant?org=...`, and the operator sets a per-rule
`tenant_policy`: `locked` (the tenant row is ignored), `tighten_only` (the default), or
`tenant_may_relax` (the clamp lifts for that rule at the tenant level only, and the tenant
value wins). Under `tighten_only`, loosening below the global setting is refused by the
resolver itself: enabled composes by OR, enforce wins over monitor, caps take the minimum.
That direction is a property of the composition, not a validation that could be
forgotten. The workspace-wide view of what is effective where:
`GET /admin/control/guardrails/workspace-effective`.

## What a fire leaves behind

Every fire writes a row to the guardrail audit trail (`guardrail_events`: rule, stage,
action, mode), and an enforcing block appears in the request ledger as its own error type,
`guardrail_violation`. What that row carries depends on the stage. An input-stage block
happened before any provider was called, so the row has zero tokens and zero cost. An
output-stage block happened after the provider answered and billed for it, so the row
settles the provider's tokens and cost against the key that made the request; the caller
still receives the 400, and the request still counts against the key's request rate. The
money was spent either way, and the ledger says so rather than recording a free request
(ruling R2 of the September 2026 review; before it, an output-stage block was recorded with
zero tokens and cost).
Refusal messages name the rule but never echo the matched content, because a refusal
that quotes your blocklist teaches a probing caller its contents one word at a time.

## What this cannot do

Rule-based inspection catches shapes, not meaning. A determined exfiltration phrased
politely walks past a word list; the ML tier (Presidio-backed PII, jailbreak classifiers)
is the designed v0.2 answer, and [security.md](security.md) is honest about which threats a
gateway - any gateway - cannot see at all.
