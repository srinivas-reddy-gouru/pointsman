# Routing strategies

**Who this is written for:** someone choosing a `strategy:` for a model group, who needs the
menu, what each choice does *badly* - the column that actually decides - and what applies no
matter which one you pick. Derived from the strategy classes and `routing.yml` at HEAD; the
original design document this page replaced is preserved at
[project/design/routing-strategies-design.md](project/design/routing-strategies-design.md).

## Where a strategy applies

A **group** is a model name your callers ask for that stands in front of several real
candidates; the group's `strategy` picks one per request. A request naming a real model is
not a group and none of this applies - groups are purely additive. Defining one:
[send some of your traffic to a different model](how-to/split-traffic-between-models.md).

Two things happen before any strategy runs, whichever you chose:

- **Health filtering.** A candidate whose provider breaker is open, whose deployment is on a
  429 cooldown, or which fails a capability or context-window check is dropped from the set
  the strategy sees. No strategy can pick a candidate the filter removed.
- **Vocabulary checking.** An unknown strategy name refuses at boot and names the legal set -
  it used to become `weighted-random` silently, which is how four wrong names shipped in this
  file's own predecessor. A custom strategy you register as a Spring bean is legal even
  though it is not in the shipped list; the vocabulary closes over registered beans, not over
  this page.

## The menu

**`priority`** - always the first candidate; the rest exist only for fallback. Predictable
failover order, the safe building block. *Does badly:* nothing spreads - a healthy primary
takes 100 percent of traffic, and you learn nothing about the others until the day you need
them.

**`random` / `weighted-random`** - honest dice, optionally loaded by `weight`. The default
strategy, and the right tool for canaries and A/B splits precisely *because* it never adapts:
the split you declared is the split you get. *Does badly:* it never learns - weights rot as
vendors reprice and models change, and nobody tells you.

**`round-robin`** - even rotation, one counter per group (a new group starts at the top of
its own rotation, not mid-phase of a neighbour's). *Does badly:* treats unequal candidates as
equal; a slow model gets exactly as much traffic as a fast one.

**`latency`** - Peak EWMA scoring (`ewma x (1 + in-flight)`), the Finagle algorithm: folding
in-flight count into the score drains overloaded providers even while their average is still
fast. Unmeasured candidates are probed first so everyone earns a sample, and selection is
random within a buffer zone of the best score rather than deterministic, so the fastest
provider is not hammered into slowness. *Does badly:* latency is not quality - a model that
answers instantly and wrongly wins forever. Nothing in this strategy can see a wrong answer.

**`cost`** - cheapest blended `$/1k` (input + output), priced by the same chokepoint budgets
use. A deliberately free model declares rate `0` and wins; an *undeclared* price is not a
cost answer and that candidate is **dropped from selection** - counted
(`pointsman.routing.unpriced_excluded`), never silent, because a null price ranking as free
once handed a candidate total capture of a group. With no priced candidate at all it says so
loudly and behaves like `priority`. *Does badly:* deterministic total capture by the cheapest
- and cost sees neither latency nor quality.

**`least-busy`** - fewest in-flight requests, read live; ties keep priority order, so at zero
load it *is* `priority`. Naturally drains away from a stalled deployment without needing
latency data. *Does badly:* busy is not bad - a good model that is popular sheds traffic to
an idle worse one.

**`usage`** - most outbound TPM headroom wins, for groups spanning providers with different
quota ceilings: traffic shifts off a saturating provider before the 429 arrives rather than
after. *Does badly:* headroom says nothing about fitness - it is a capacity answer, not a
quality or price answer.

**`bandit`** - Thompson sampling over observed outcomes: latency, relative cost, and any
quality signal you report. The wedge, and the only entry that improves with traffic. Requires
the learner process and `pointsman.bandit.enabled`; with the flag off the name is still legal
config and the group degrades to the default - a flag, not a typo. *Does badly:* cold start
is deliberately a fair coin flip, and without a quality signal it optimises efficiency, not
correctness - [what it optimises, exactly](explanation/how-the-router-learns.md) is written
down because "learns which model works" is easy to over-read. Turning it on:
[the how-to](how-to/turn-on-outcome-learning.md).

  *Objective.* A bandit group optimises one of two objectives, chosen per group:

  ```yaml
  pointsman:
    routing:
      groups:
        support:
          strategy: bandit
          objective: cost        # or balanced (the default; omit the line for it)
          candidates: [ ... ]
  ```

  - `balanced` (default): the behaviour described above. It is Thompson sampling on the learner's blended reward
    (success, latency, answer length, cost relative to the other candidates, and ratings when you send them).
  - `cost`: Thompson sampling on each member's **observed cost per completed call**. That is the registry's
    cache-aware price applied to the usage the provider reported, started from the declared prices. On day one it
    ranks as the prices do. When a model's real cost per request drifts from its price (it writes or reasons more, a
    prompt-cache discount), it moves within a few hundred requests and comes back when that stops. It runs in-process
    and sends nothing to the learner. The group still needs `pointsman.bandit.enabled`, because that flag creates the
    bandit strategy.

  Not the same as the static **`cost`** strategy below: that one always takes the lowest *declared* price and never
  looks at a bill.

  *Where each objective's state lives.* `balanced` learns in the policy service (the learner), which publishes
  posteriors the gateway polls; it survives a gateway restart. `cost` learns in the gateway's memory, per tenant and
  group: a restart starts again from declared prices, and the state is bounded (at most 10,000 tenant-group states, the
  least recently used dropped beyond that, which only returns that group to declared prices; at most 64 members per
  state; `pointsman.cost-sampler.*`). The cost-state read and the Observe > Belief page show it.

  *Members are deployments.* Both objectives learn per **provider and model** (`provider:model`): the same model behind
  two providers is two members with their own cost and reliability, and a failure at one never lowers the other.

  *Free and unpriced models* (`objective: cost`). A model whose declared rates are both zero is free: it scores zero
  and wins on cost; its successes and failures are still learned, and among free members the more reliable wins. A
  model with no declared price is never treated as free: it is chosen last. Neither has a cost multiplier to learn. A
  free model that fails is still subject to the health filter, the breaker, cooldown and the fallback ladder.

  *Members without their own evidence.* A member the sampler has not observed yet - a second deployment, or a member
  added later - is judged at its declared price times what the group's observed members actually cost against theirs,
  so it is tried and not starved by siblings whose bills came in under their estimates. With nothing observed in the
  group, the declared prices decide, as on day one.

  *Streams.* A row reports usage on streams only when it declares the `streamUsage: stream_options` quirk. Without it a
  completed stream still counts as completed, but it teaches no cost; use the quirk where the provider supports it.

  *What `objective: cost` does not do:* judge answers. It optimises cost per completed call, so it will happily buy
  cheap wrong answers if the group contains models that are not good enough for the work. Put only models you trust
  for that work in such a group, or use quality-guarded routing with `selection: cost`, which restricts the same
  sampler to models qualified on your own labelled data.

  Measured in two pre-registered live runs on 16 October 2026, as `selection: cost` inside quality-guarded routing
  (gateway-priced cost estimates, not invoices; see the adaptive-q1 cost reports), on development images `574b4085`
  and `025971d7`, before the 17 October repairs (per-deployment state, free prices); they are evidence for those images,
  not for this candidate, and not for a `strategy: bandit, objective: cost` group:
  - 0.33x and 0.48x a pinned Haiku 4.5;
  - 0.72x a static cheapest-qualified rule once a model's real cost rose about 1.9x without its price changing.

  An unknown objective, or `objective` on a group whose strategy is not `bandit`, refuses startup.

  *Parameters in v1.* The objective is the one choice a group makes. Every other bandit and policy-service parameter
  ships at its default and is not a supported tuning surface in v1. A dashboard playground for tuning, with a what-if
  replay before a change takes effect, is planned after v1.0 ([roadmap](ROADMAP.md)).

**`lints`** - Linear Thompson Sampling, the contextual variant: the bandit above, but the
posterior conditions on request features. Same flag, same learner. (Earlier documents
advertised this as `linucb`; that is a different algorithm and never existed here - the name
was corrected rather than the claim kept.)

**`jev`** - external task classification: the conversation goes to a separate classifier
(TypeSafe's Jev, pinned `jev-1.13.0`) that names the kind of work - code, summarize, extract,
reasoning, knowledge, chat - and the ranking *you* wrote for that kind is applied within the
candidates already on the shortlist. Off by default and per-tenant opt-in, because enabling it
exports accepted conversation text - system and developer messages included - to that
classifier; the calls are operator-paid overhead, never a tenant charge. A request that
declares tools, exceeds the input bounds, carries no user turn, or that the classifier cannot
place with confidence gets the first candidate - the `priority` answer - and the reason rides
the decision's provenance (`jev_task-v1_<reason>`). A valid `X-Task-Type` hint stands in for the
call. *Does badly:* a task label is a coarse signal, not evidence that the ranked model is
better; until you have measured it on your own labeled traffic, the ranking is your opinion
applied consistently, and this rule never learns. Setting it up, what it exports, its bounds
and the evaluation you owe yourself first: [the how-to](how-to/jev-routing.md).

**`quality-guarded`** - EXPERIMENTAL, off by default (`pointsman.quality.enabled`): serves only models
QUALIFIED for the request's task profile - each backed by an evaluation epoch you registered and
adjudicated (exact intervals, absolute and baseline-relative requirements, a severe-error ceiling),
with evidence that has not expired and a registry row that has not changed since - and among those
the cheapest declared price. With no qualified model it serves the baseline you declared, and with
no policy at all it refuses (`503 quality_policy_unavailable`) rather than guess. Unlike every other
rule, its boundary also binds what composes on top: session affinity and family preference may only
keep a permitted model, every fallback hop is checked, the group never escalates to a neighbour, and
the response cache is bypassed. Each response says what served it (`X-Quality-Route`) and carries a
signed `X-Quality-Receipt` that evidence must cite. A group that names it while the feature is off
refuses to start. *Does badly:* it is only as good as the evaluation behind it - qualification
covers the recorded task distribution and rubric, not every answer - and without evidence it
routes no cheaper than your baseline. Setting it up: [the how-to](how-to/quality-guarded-routing.md). An optional,
also experimental, bounded cascade can hold a listed group's answer until a deterministic FORMAT verifier accepts it (shape, not correctness)
([section 7](how-to/quality-guarded-routing.md#7-the-bounded-cascade-experimental-off)).

## What composes on top, regardless of strategy

**Session affinity** (`session-affinity: true` on a group) keeps a multi-turn conversation on
the provider it is already talking to, so the *provider's* prompt cache stays warm - every
major vendor bills a cached prefix at a fraction of input, and the discount only exists when
consecutive turns land on the same provider. It is a wrapper, not a strategy: it decides
whether your strategy runs at all, so it composes with every entry above. A pin yields only
when its provider leaves the filtered candidate set or after five minutes of inactivity (the
provider cache's own expiry) - and, stated plainly as the trade it is: a pinned conversation
does not move to an arm the bandit now prefers until the pin lapses.

**Deprecated deployments** are deprioritised at bandit selection (sampled score times a
configured penalty, default 0.5), never excluded - un-deprecating reverses it instantly
because it is a selection weight, not a reward term the learner would have to unlearn.

**The fallback ladder** catches the failure after any strategy's pick. The same-deployment
retry comes first, but it is not a rung of the ladder: it is the Resilience4j retry inside one
attempt (`pointsman.fallback.same-retries`). The ladder proper then walks six rungs, each
re-derived per hop against live breaker and cooldown state - same model elsewhere, your
explicit fallback chain, same family, same tier, one tier up, one tier down. A context-window
overflow leaves that order and follows the window-ascending chain instead: the next candidate
with a strictly larger declared window. Every rung passes the same eligibility gate, so a
fallback pointer changes candidate order and never permissions. Substitutions are disclosed on
the response (`X-Attempted-Models`, `X-Model-Resolution`).

## When the caller sends no model

A request that names no model still has to go somewhere, and the blank-model path is its own
small ladder, tried in order: the default model (the key's own, or when the key has none, its
tenant's), then **semantic routing**,
then the mode tiers, then the cheapest allowed model. Each rung only sees candidates the key is
allowed to use - nothing on this path can escape the allow-set. The `unknown-model` policy does
not govern this: even the fail-closed `resolve-only` refuses an *unknown* name, not an absent one.
When the rung lands on a group, that group's strategy - a bandit with its objective, for example -
chooses within it; when it lands on a single model, no strategy is involved.

**Fail safe or fail fast: `pointsman.resolution.omitted-model`** (`POINTSMAN_RESOLUTION_OMITTED_MODEL`).

| | `route` - fail safe (default) | `refuse` - fail fast |
|---|---|---|
| A request with no model | is answered, by the path above | gets `400 model_required`; nothing served, nothing billed |
| Which model | one **the gateway chose**, named in `X-Model-Resolution` and `X-Resolved-Model` | always exactly the one the client names |
| Cost | billed as the model that served, which may be cheaper or dearer than the client would have chosen | none for the refused request |
| Quality | whatever the path picks; "cheapest allowed" may be weaker than the work needs | not applicable |
| A client bug that drops the model field | silently served | surfaces immediately as an error |
| Suits | exploration, internal tools, "just answer" clients | production clients with a strict contract |

For fail safe to be *smart*, turn on `smart-routing-enabled` and name the tiers (see below). Without them the path is
the default model, then the semantic group match, then **the cheapest allowed model**. That is safe in that it never
leaves the key's allowed set, but it is not quality-aware. An unknown value refuses the boot.

**Per key and per tenant.** The setting above is the gateway-wide default. A key may override it with `omitted_model`
(`route` or `refuse`) on `PUT /admin/keys/{keyId}/policy`; null clears the override back to the global setting. The
default model is chosen the same way, nearest first: the key's `default_model`, else the tenant's (`PUT
/admin/organizations/{orgId}/default-model`), else the rest of the ladder. A tenant default is a name like any other:
it resolves through the key's allowed set, so a tenant default the key may not use is not served.

In the dashboard, a key's detail panel has a **Model resolution** section: each value, where it comes from (the key,
the tenant or the gateway), and an editor for an admin or a tenant admin of the key's organisation. The tenant default
is under **Control > Model defaults** for a tenant admin, and behind **Model defaults** on the organisation roster for
an admin, with how many keys use it.

## When the caller names a model

A request that names one concrete model is served by that model (with the fallback ladder behind it). No strategy
chooses, and by default no bandit hears of it.

**Learning from it: `pointsman.bandit.learn-from-direct`** (`POINTSMAN_BANDIT_LEARN_FROM_DIRECT`), `off` by default.
Under `observe`, every `strategy: bandit` group with that exact `provider:model` member is told what the call cost,
how long it took and whether it returned:

| Group objective | What a direct call teaches it |
|---|---|
| `cost` | the call's priced usage, or its failure, enters that member's cost estimate. The other members are not discounted, because no choice among them was made |
| `balanced` | one completion or failure reward goes to the policy service under the request's tenant and task type, for that member, marked `provenance: direct` |

The tradeoffs:

| | `off` (default) | `observe` |
|---|---|---|
| Bandit groups warm up | only from their own traffic | also from direct traffic to their members |
| What is learned | | cost, latency, length, success. **Never quality**: a direct response carries no `X-Decision-Id`, so no rating can attach to it, and quality-guarded profiles never see it |
| Bias | none added | callers choose models for their hard prompts, so a member's direct calls describe those prompts as much as the model. A model used directly for long work looks dear and slow to a group that sends it short work |
| Policy-service traffic | unchanged | one reward per direct call to a balanced group's member |

A model behind another provider is not the member, and teaches the group nothing. Group requests are unaffected
either way.

### Semantic routing

Think of a dispatcher who has read every team's one-paragraph job description and routes each
incoming request to the team whose description it most resembles. You write the descriptions;
the matching is automatic.

Give a group a `description:` - a sentence saying what traffic belongs there, in the words
that traffic actually uses - and the gateway embeds that sentence once at startup, exactly the
way the semantic cache embeds prompts. When a blank-model request arrives, the **latest user
turn** is embedded and compared against every group description by cosine similarity. The best
match wins if it clears `pointsman.routing.semantic-threshold` (0.75 by default); the response
then discloses the choice:

```
X-Resolved-Model: sql-helpers (semantic)
X-Semantic-Group: sql-helpers
```

Below the threshold, or when no group has a description, or while the embedder is still
warming after boot, the request simply falls through to the mode tiers - semantic routing
degrades to absence, never to an error. A matched group is also intersected with what the key
may use: a match whose members are all disallowed or incapable falls through the same way,
because a description is a suggestion and the allow-set is a rule.

*What it optimises:* getting unlabelled traffic to the group a human would have picked, using
only words already in the request. *What it needs configured:* a `description:` on each group
that should participate (a group without one is invisible to this rung; descriptions are
embedded at startup, so changing one is a restart), and the real embedding model - the
hashing embedder that dev and test profiles use scores near zero similarity, so semantic
routing effectively does not fire outside production configuration. *Feedback:* none used
and none needed - though the strategy *inside* the matched group can still be the bandit, and
the two compose. *Determinism:* deterministic - the same latest turn against the same
descriptions matches the same group every time. *Cost:* one extra embedding per request on
this path, through the same embedder the cache uses; the vector is not shared with the cache
lookup, because the cache embeds a different text (the redacted, context-scoped key), so a
request that goes on to consult the semantic cache pays for two embeddings.

*What it does badly:* **it is exactly as good as the descriptions someone wrote, and a bad
description fails invisibly** - traffic just lands somewhere surprising, and the only tell is
`X-Semantic-Group` on responses you did not expect. And **it matches each turn on that turn's
words alone**: "make it shorter" says nothing about SQL, so a follow-up in a conversation
that opened with a database question will usually miss the threshold and fall to the tiers -
or, worse, match a different group - meaning a multi-turn conversation can change groups
mid-flight. Point conversational traffic at a named group and reserve semantic routing for
single-shot callers, which is where its guess has the most to work with.

### The mode tiers

After semantic routing, **smart routing** (off by default) profiles the request, infers a
mode (cost / balanced / quality - overridable per request with `X-Routing-Mode`), and enters
the tier you configured for that mode, cascading to cheaper tiers when one is absent. Unknown
model *names* enter the cost tier the same way, disclosed via `X-Model-Resolution: fallback`.

## The extension point

A strategy is a Spring bean implementing `RoutingStrategy`
(`gateway/src/main/java/dev/pointsman/gateway/routing/strategy/`). Register a `@Component`
and its bean name is a legal `strategy:` value - the boot-time vocabulary check accepts any
registered bean, which is pinned by a test precisely because an earlier version of the check
would have refused boot for exactly the extension this section invites you to write.
