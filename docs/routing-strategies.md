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

**`lints`** - Linear Thompson Sampling, the contextual variant: the bandit above, but the
posterior conditions on request features. Same flag, same learner. (Earlier documents
advertised this as `linucb`; that is a different algorithm and never existed here - the name
was corrected rather than the claim kept.)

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

**The fallback ladder** catches the failure after any strategy's pick: seven rungs re-derived
per hop against live breaker and cooldown state - same deployment, same model elsewhere, your
explicit fallback chain, same family, same tier, one tier up, one tier down. Every rung
passes the same eligibility gate, so a fallback pointer changes candidate order and never
permissions. Substitutions are disclosed on the response (`X-Attempted-Models`,
`X-Model-Resolution`).

**Smart routing** (off by default) handles the caller who sends *no* model: the request is
profiled, a mode is inferred (cost / balanced / quality - overridable per request with
`X-Routing-Mode`), and it enters the tier you configured for that mode, cascading to cheaper
tiers when one is absent. Unknown model names enter the cost tier the same way, disclosed via
`X-Model-Resolution: fallback`.

## The extension point

A strategy is a Spring bean implementing `RoutingStrategy`
(`gateway/src/main/java/dev/pointsman/gateway/routing/strategy/`). Register a `@Component`
and its bean name is a legal `strategy:` value - the boot-time vocabulary check accepts any
registered bean, which is pinned by a test precisely because an earlier version of the check
would have refused boot for exactly the extension this section invites you to write.
