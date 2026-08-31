# Pointsman

An open-source LLM gateway that learns which model actually works for your traffic, in the same process that enforces your budgets and guardrails.

Point your OpenAI-compatible client at it and every request goes through one path: identity, model allow-list, capability check, budget reservation, guardrails, cache, provider call. What makes it different is what happens after the response comes back. The gateway scores what actually happened (latency, cost relative to the alternatives that were on the table, whether the answer got truncated, any feedback you send it) and updates a posterior over its own routing arms. The next request is routed by what it learned.

Java 21, Spring Boot 3.5, Apache 2.0. Runs on your infrastructure. The only egress is to the providers you configure: nothing is reported anywhere else, and there is no phone-home. (Two exceptions worth naming: the embedding model is downloaded once on first boot unless you bake it into the image, and OTLP export goes wherever you point it.)

## Why another gateway

There are a lot of these now, and the core problem is largely solved: one API, many providers, failover when a provider falls over. LiteLLM has the widest provider list, Bifrost optimises hard for proxy overhead, Envoy AI Gateway fits a Kubernetes estate. That work is done, and it is done well.

This one exists because of a different problem.

Every gateway in the category advertises "adaptive routing," and every one of them means the same thing by it: routing that reads current state. Provider health, response latency, error rates, remaining rate-limit headroom. LiteLLM, Portkey, OpenRouter, Helicone and Kong all route on some combination of speed, price and health; not one of them routes on whether the answer was any good. That is a thermostat. It is genuinely useful and it will route around an outage, but no amount of it will tell you that Haiku answers your classification traffic as well as Sonnet does at a fifteenth of the cost.

Pointsman is built to close that gap, and it is worth being exact about how far it closes on its own. Out of the box it learns from what it can measure without your help: latency, cost relative to the alternatives that were actually on the table, whether the answer came back truncated or malformed, and whether the call failed at all. That is **efficiency optimisation**, and it is adaptive rather than thermostatic, because it learns a policy from outcomes instead of reading a dial. But it is not yet quality. **Quality is an input you supply**, and [What the router optimises, exactly](docs/explanation/how-the-router-learns.md#what-the-router-optimises-exactly) says what supplying it looks like.

Routing that learns from outcomes does exist. It exists as a separate paid API that sits in front of your gateway and tells it which model to pick. That architecture has three costs. Your prompts leave your network to be scored. You pay per token routed. And the router is blind to everything your gateway knows: which guardrail fired, how much budget is left, which fallback rung actually served the request.

Pointsman puts the routing **decision** inside the gateway. The learner runs alongside it and publishes what it has learned; the gateway samples those posteriors in-process, so **nothing on the request path makes a network call to decide**. That is what lets the decision see the guardrail verdict, the budget state, and the arm that actually served, context a router sitting in front of your gateway structurally cannot have, whatever its latency. That is the whole thesis. (How the two processes divide the work is in [How the learning works](#how-the-learning-works).)

## Quickstart

Five minutes, and at the end you will have made a request through the gateway and seen it
tell you what it did with it. You need Docker and nothing else; the stack brings its own
Postgres, Redis and learner.

One idea to have before you start, because everything below uses it. Your callers do not
hold your OpenAI key. They hold a **virtual key** that the gateway issues, which belongs to
an organisation, carries its own budget and limits, and can be revoked on its own without
touching anything else. That indirection is most of why a gateway is worth running: it is
what lets you answer "which team spent this money" and "cut off that one integration"
without rotating a provider credential everyone shares.

The gateway refuses to start without two values, on purpose. Keys are stored as keyed
hashes, so the hash pepper has to exist before the first key does: a gateway that
silently defaulted it would corrupt every key issued before you noticed. And every key
carries an environment segment (`pointsman_live_...` / `pointsman_test_...`), so a production key
pasted into a test config is refused by name instead of quietly working. Neither value
has a default: a deployment declares what it is.

```bash
git clone https://github.com/srinivas-reddy-gouru/pointsman.git
cd pointsman

export POINTSMAN_AUTH_PEPPER=$(openssl rand -hex 32)   # set once, back up, never change casually
export POINTSMAN_KEY_ENVIRONMENT=test                  # 'live' when this is production
export POINTSMAN_ADMIN_USERNAME=admin
export POINTSMAN_ADMIN_PASSWORD=change-me-now
export OPENAI_API_KEY=sk-...

docker compose -f docker/docker-compose.yml up -d
```

**Give it a couple of minutes on the first run, and do not read a slow boot as a hang.**
Measured on one laptop across four boots: 40 seconds on an idle machine, and 152, 162 and
195 seconds while a build or a test run was competing for the same cores. The first boot
also downloads an 87MB embedding model. The healthcheck allows for this, so
`docker compose ps` showing `starting` for three minutes is expected rather than wrong.

Exporting the two required values works, and for anything else there is a file.
`docker/.env.example` lists every setting the gateway has, its shipped default, and one
line saying what it does - copy it to `docker/.env` and edit. Compose passes the whole
file into the container, so a setting is changed by editing text and restarting, never by
rebuilding the image. The list is complete because a test fails the build when a setting
is added without a line there: a setting nobody can find is not configurable, whatever
the framework would technically permit.

That brings up the gateway, Postgres, Redis, and the learner. Requests need a virtual
key (that is the point of a gateway with budgets), so mint one - a key declares whether
it is a `service` key owned by the team or a `personal` key bounded by your account,
because a departed employee's key should not quietly keep working:

```bash
ORG=$(curl -s -u admin:change-me-now -X POST localhost:8080/admin/organizations \
  -H "Content-Type: application/json" -d '{"name":"my-team"}' | jq -r .id)

KEY=$(curl -s -u admin:change-me-now -X POST localhost:8080/admin/organizations/$ORG/keys \
  -H "Content-Type: application/json" -d '{"label":"first-key","kind":"service"}' | jq -r .key)
```

Then:

```bash
curl http://localhost:8080/v1/chat/completions \
  -H "Authorization: Bearer $KEY" \
  -H "Content-Type: application/json" \
  -d '{"model":"gpt-4o-mini","messages":[{"role":"user","content":"Hello"}]}'
```

Or point an existing client at it:

```python
from openai import OpenAI
client = OpenAI(base_url="http://localhost:8080/v1", api_key=KEY)
```

The response tells you what actually happened, in headers. A plain request that names a
model which exists gets these:

```
X-Request-ID:       req-52aa5f5a
X-Requested-Model:  gpt-4o-mini
X-Provider-Model:   gpt-4o-mini
X-Served-Provider:  openai
X-Cache:            MISS
X-Cache-Semantic:   consulted
X-Cache-Threshold:  0.92
```

Three more appear only when there is something to say, which is the point of them:

`X-Resolved-Model` appears when the model you asked for is not the model you got, and it
says why rather than just what: `gpt-4o (alias from "fast")`, or
`gpt-4o-mini (normalized from "GPT-4O-MINI")`. Ask for a model by its exact name and the
header is absent, because nothing was resolved.

`X-RateLimit-Remaining-Requests` and `-Tokens` appear when a limit rule actually applied to
the request. A key with no rules against it gets no headers, rather than a reassuring
number that means nothing.

`X-Decision-Id` appears when the router made a choice worth learning from - a group with
more than one candidate. A request that named one model had no decision to make.

`X-Decision-Id` is the one to keep, when you get one. The learner only improves if it hears
whether an answer was any good, and that arrives one way: you tell it.

```bash
curl -s localhost:8080/v1/feedback \
  -H "Authorization: Bearer $KEY" \
  -H 'Content-Type: application/json' \
  -d '{"decision_id": "d3f1c9a2-...", "rating": 1}'   # 1 good, -1 bad
```

Fire-and-forget: it returns `202` whether or not the rating was applied. Two properties hold
through the gateway, and they are the questions this snippet raises immediately. **Only the key
that made a decision may rate it**, not any valid key, and not a sibling key in the same
organisation. And **posteriors are scoped per tenant and task type**, so one tenant's feedback
cannot move another tenant's routing. There is a deployment precondition behind both:
[`docs/security.md`](docs/security.md).

If routing rewrote the model, fell back, or a rule substituted a cheaper one, the headers
say so: `X-Attempted-Models` lists every arm the fallback ladder tried, and a limit rule
that degraded the request to a cheaper model must send `X-Degraded` naming it. A silent
substitution is a lie about what served, so there aren't any.

## The shape of the system

![The Pointsman component diagram: the gateway's pipeline, Postgres and Redis with what each holds, the learner as a separate process, providers, and the dashboard](docs/architecture.svg)

One process on the request path; everything else is a store, a vendor, or optional. The diagram
is derived from code, and the SVG itself names the source files it came from.

## What happens to a request

Everything else in this README is a detail of one of these steps, so it is worth thirty
seconds. The order is fixed and it is the order in the code, not a tidied version of it.

```mermaid
flowchart TD
    A[Request arrives] --> B[Load shedding<br/>a bounded number in flight]
    B --> C[Authenticate<br/>virtual key to org and scope]
    C --> D[Allow-set intersection<br/>which models this key may use at all]
    D --> E[Model resolution<br/>a name, alias, or nothing becomes one model]
    E --> F[Reserve limits and budget<br/>one atomic multi-counter write]
    F --> G[Budget gate<br/>drop candidates this key cannot afford]
    G --> H[Input guardrails]
    H --> I{Cache lookup}
    I -->|hit| M[Output guardrails]
    I -->|miss| J[Pick a model<br/>a strategy, or the bandit]
    J --> K[Eligibility gate<br/>refuse rather than quietly re-route]
    K --> L[Call the provider<br/>fallback ladder if it fails]
    L --> M
    M --> N[Usage ledger<br/>tokens and cost, per key]
    N --> O[Response]
```

Two things to take from it. **The reservation happens before the cache is consulted**, so a
cached answer still pays every counter write a normal request pays - it only skips the
provider. That is why the cached path measures +2.43 ms against +7.10 ms for the full one:
the saving is the network hop, not the bookkeeping. And **choosing a model is one step out
of eleven**. The learning is the interesting part of this project, but most of what the
gateway does on any given request is decide whether the request is allowed and what it
costs.

## Watch it learn

Prose about a bandit is not convincing. Run this instead:

```bash
./scripts/demo-learning.sh
```

It starts three stub providers with deliberately different latency and answer quality, drives a few hundred requests through the gateway, and prints the posterior means separating over time along with the decision provenance shifting from `uniform_prior` to `posterior`.

```
These are stub providers with deliberately designed profiles. This demonstrates that the mechanism works, not that any real provider is better than another.

  tuned: POINTSMAN_BANDIT_REWARD_LATENCY_TARGET_MS=200  (default 2000) - at the 2000ms default both arms clamp to a perfect latency score and fast/good never separates from slow/good
  tuned: POINTSMAN_BANDIT_PARAMS_POLL_MS=2000  (default 10000) - at 10s the posterior table moves in nine visible steps over a 90s demo; at 2s it moves smoothly. The polling architecture is a feature to understand, not hide
  tuned: POINTSMAN_BANDIT_FEEDBACK_RPM_LIMIT=1000  (default 5) - the demo rates every answer; the default is the anti-poisoning floor
  tuned: POINTSMAN_BANDIT_EXPLORATION_FLOOR=0.15  (default 0.05) - the demo wants every arm visibly alive in ninety seconds, which is worth 15% of traffic going to known-worse arms here and is NOT worth it in production - a paying operator would notice. The product default is 0.05, raised from 0.01. That raise helped but did not fix the shape: the floor is a GLOBAL rate divided among candidates, so each non-leading arm sees roughly eps/(N-1) - about 2.5% at three arms, and about 0.55% at ten. It degrades exactly as the candidate set grows, which is the direction providers-as-database-rows pushes everyone. A per-arm minimum share is the right shape; 0.05 is interim

requests   arm-a (fast/good)   arm-b (slow/good)   arm-c (fast/poor)   provenance (this bucket)
1-5        0.80                0.33                0.50                posterior 40%, uniform_prior 60%
6-10       0.89                0.70                0.43                exploration_floor 20%, posterior 80%
11-20      0.96                0.77                0.30                exploration_floor 20%, posterior 80%
21-35      0.98                0.77                0.30                exploration_floor 20%, posterior 80%
36-50      0.99                0.77                0.29                exploration_floor 20%, posterior 80%
51-100     0.99                0.76                0.27                exploration_floor 24%, posterior 76%
101-200    1.00                0.78                0.26                exploration_floor 9%, posterior 91%
201-300    1.00                0.80                0.26                exploration_floor 17%, posterior 83%
verdict: SEPARATED - demo-arm-a over demo-arm-c by 13.76 sigma (the belief surface's own >=2-sigma rule)
```

(That table is pasted from a real run, not typed.)

The default 2000ms latency target is calibrated for provider generation latency, which lives
in the seconds. The demo's stubs answer in 120 and 500ms, far faster than anything you will
actually call, so at the shipped default both score a perfect latency component and fast/good
never separates from slow/good. That is why the demo retunes it, and it is the stubs that are
unrealistic, not the target.

The shape is still improvable and worth saying so: a **percentile-relative** target (score against
the arm distribution you are actually seeing) is better than an absolute millisecond figure, and
the absolute one is what ships today.

Two things in that output are worth reading closely, because both are real behaviour
rather than presentation.

**Read the first two rows before anything else.** At five requests the fast-and-wrong arm
(0.50) is ahead of the slow-and-correct one (0.33), and then they cross. That is the whole
argument of this README happening on screen: speed is measurable the instant a response
returns, and correctness is not. A router that reads only live signals, latency, error rate,
health, sees an arm that is fast, never errors, and returns well-formed output, and it stops
there. This one keeps asking, the feedback lands, and it changes its mind.

The rows are uneven on purpose: the arms separate inside the first fifty requests, so the
report is dense where the learning happens and sparse afterwards. Even buckets printed six
near-identical rows under a heading that said "watch it learn".

**Provenance never reaches 100% posterior, and should not.** The exploration floor keeps
sampling alternatives forever - that is what stops a winner from being pinned so hard
that a provider which silently degrades is never re-examined. A permanently visible
slice of `exploration_floor` is the non-stationarity backstop doing its job, not the
learner failing to converge.

**The sigma is not all separation.** An explicit rating is delivered as several
observations so its configured weight survives arriving late, and a pseudocount narrows
the posterior as well as moving it. So a figure like the one above is partly genuine
distance between the arms and partly tighter belief from rated traffic. The ranking is
what the demo claims; the tightness is flattered by the weight.

That is the whole feature, visible in about ninety seconds.

## How the learning works

The design choice that matters: the gateway samples, the learner learns, and they are different processes. Nothing on the request path calls the learner - the gateway holds published posteriors locally, samples in-process, and reports rewards asynchronously. Kill the learner and routing keeps working on the last parameters it saw; only learning stalls. The JVM and Python samplers must agree statistically, and that agreement is a chi-squared gate in the build rather than an assumption.

Every decision carries provenance - `posterior`, `uniform_prior`, or `exploration_floor` - so degraded routing never masquerades as learned routing on a dashboard. And what is optimised is stated plainly: without a quality signal, efficiency (latency, relative cost, length sanity); with one - machine-checkable outcomes through `POST /v1/feedback`, or a judge on a sampled subset - whatever you told it quality means. What separates this from the gateways above is that the second is possible at all: none of them has anywhere to put the signal, because none of them learns a policy.

The full explanation - the reward composition, why explicit feedback travels as its own weighted observation, what a judge actually costs, and off-policy evaluation: [how the router learns](docs/explanation/how-the-router-learns.md). Turning it on: [the how-to](docs/how-to/turn-on-outcome-learning.md).

## What else is in it

Stated as the property each piece keeps, with the one-line version here and the full tour in [the machinery](docs/explanation/the-machinery.md):

* **Model access as a contract** - one function computes a key's effective model set; serving, listing, and the admin preview cannot drift apart.
* **Tenancy as a tree** - a new level is a row, not a migration; delegation can grant at or below its own strength, never above.
* **A limits engine, not a pile of counters** - one rule shape, rolling or calendar windows, five actions; reservation is atomic, all or nothing.
* **Guardrails with a mode that means something** - 26 rules; monitor fails open, enforce fails closed with a distinct code; per-scope overrides only tighten.
* **A two-tier cache** - exact then semantic, tenant-scoped, fails open on every path; keys derived after redaction so redaction rules cannot collide.
* **Fallback that is one mechanism** - seven rungs re-derived per hop against live breaker and cooldown state; a fallback pointer changes order, never permissions.
* **Providers as configuration** - any OpenAI-compatible vendor is a database row with quirk flags; a test forbids vendor names in adapter source.
* **Vision and tools, forwarded and never executed** - images are never fetched server-side; tool calls cross the wire but the gateway never runs one.
* **A dashboard** - providers, keys, limits, guardrails, observe pages, and the per-arm posterior view where the learning becomes two curves separating.

## Cost and performance

**Token accounting is prompt-cache aware.** Usage reports the breakdown - `uncached_prompt_tokens`, `cache_read_tokens`, `cache_write_tokens`, which sum to `prompt_tokens` - and cost prices those three bands separately rather than at one flat rate, through the single pricing chokepoint the ledger, the budget counters and the bandit's cost term all read.

**You have to declare the cache rates to get the benefit.** With none configured, cached tokens price at the ordinary input rate: that reproduces the old arithmetic exactly and errs by overstating, so a budget refuses early rather than late. It also means a model serving 90% from cache prices identically to one serving none, so the router cannot tell them apart - declaring `cache_read_per_1k` and `cache_write_per_1k` buys accurate billing *and* a cost signal the router otherwise lacks. The gateway says so the first time a model serves cached tokens without them, and counts it on `pointsman.pricing.cache_rates_undeclared`.

One deliberate divergence, because it looks like a bug: a request that **writes** a cache entry is ledgered at its real, higher cost, but contributes **no cost signal** to the learner. A cache write is an investment that pays off on later turns, and a reward scoped to one decision can only see the cost - so penalising it would teach the router to avoid the cheapest long-run behaviour available. Cache *reads* score normally.

> **Behaviour change for Anthropic callers.** `prompt_tokens` now includes cache reads and creations, matching OpenAI's semantics. It previously reported `input_tokens` alone, which **excluded both** - so cache-heavy Anthropic traffic was billed as though those tokens had never been sent. The old number is still available as `uncached_prompt_tokens`. If you reconcile against Anthropic invoices or alert on token counts, this number goes **up** for cached traffic, and it now matches what you were actually charged for.

**Overhead is about 7ms median, and it splits in a way worth knowing.** Measured on a constrained dev laptop against a zero-delay stub, so treat these as ceilings:

| path | p50 overhead vs no gateway |
|---|---|
| control plane only (cache hit, no provider hop) | **+2.43 ms** |
| full path (cache miss, provider hop included) | **+7.10 ms** |

The first number is everything the gateway does before it knows what to do: auth, a four-level allow-list intersection, model resolution, capability filtering, an atomic multi-counter reservation, the guardrail chain, and two cache tiers. The remaining ~4.7ms is the dispatch path - routing to a provider, output guardrails, the usage ledger - **and one local HTTP hop to the stub that the direct leg never makes**. An unmeasured part of that number is therefore a TCP round trip rather than gateway work; a real deployment pays that hop to its provider anyway. Splitting it further needs per-stage timers that do not exist yet, so it is stated as a bound rather than a breakdown.

Other gateways in this category advertise microseconds, and that is a fair thing to measure, because they are measuring a proxy. This is not a proxy. Every millisecond in the first row buys something: an allow-list that cannot be widened downstream, a budget that reserves atomically or not at all, a guardrail chain whose failure mode is a ruling rather than an accident. Against provider latency in the hundreds of milliseconds to seconds, that is one to three percent.

Two caveats on those two numbers, both in [`docs/benchmarks.md`](docs/benchmarks.md). They were measured with the lexical hashing embedder, and the default is now MiniLM, so the miss figure understates today's path by the cost of one embedding. And a second harness, the k6 one intended to become the published launch figure, turned out to be measuring the cache rather than the full path - its probe prompts differed only in digits and matched each other at cosine 0.994 against a 0.92 threshold. It never fed a number into either document, and the numbers above are not affected, but the correction is written up rather than quietly patched because it is the kind of mistake a reader should be able to check for in their own harness.

The harness is in `load-test/` with the reproduce-it command, and the full runs, including the cache-miss arm which is the expensive one, are in [`docs/benchmarks.md`](docs/benchmarks.md). It carries no competitor comparison tables on purpose: these are our numbers on our hardware, and the comparison is yours to run on yours.

## Known limits, and where each one stands

Stated plainly, because you will find out anyway and it is better if you find out here. Ordered by
how likely they are to move, not by date: a solo project that publishes quarters and misses them is
worse off than one that never published them, and several of these turn on things outside this
project entirely.

**Chat completions only.** No embeddings, no Responses API, no audio, no rerank, no batch. This is
the clearest boundary in the project and the one most likely to matter to you before any other.

**No MCP gateway.** Tool-calling pass-through ships, but tool *traffic* is not governed: the
gateway forwards definitions and results without policing which tools a key may offer or what a
tool returns. That is a different product surface rather than a missing feature of this one.

**No SSO.** Local admin accounts with bcrypt. OIDC and SAML are not built. Next, if anyone asks -
it is well-understood work rather than an open question.

**The semantic cache tier does not run on Redis Cluster.** Everything else does, including rate
limits, budgets, cooldowns and the identity cache. The reason is worth stating precisely because it
was recorded wrongly for a while: it is *not* that the Redis client lacks the search commands on
its cluster interface. It has them, and has since before the version this project pins. What has
not been done is proving how an unkeyed `FT.SEARCH` routes across shards, and writing the tier
against a cluster connection. **So this one is buildable rather than blocked**, and it needs a real
three-shard test before the refusal comes out, which is the same treatment the counter endpoint
got.

**Outcome-learning routing judges on latency, cost and explicit feedback - not on answer quality.**
A judge model scoring responses is designed and not built, and it stays unbuilt until someone
actually wants it: it adds a model call to the reward path, and paying that for a signal nobody is
reading would be a poor trade.

**Not yet deployed anywhere at scale.** Four things are consequently unverified: sustained-load
overhead, memory stability over days, how the usage table's growth affects query latency, and
multi-instance agreement under real concurrency. Local runs and load tests exist and are published
in [benchmarks.md](docs/benchmarks.md) with their conditions; production evidence does not exist.
If you run it somewhere real, I would like to hear how it went.

**And one that closed this week, noted because a limit that quietly disappears is not reassuring.**
A budget set through the rules API was not enforced during a Redis outage - the fallback validator
looked rules up by an id only one of the two creation paths produces. It is fixed, pinned, and
written up as KI-6 in [known-issues.md](docs/known-issues.md), including why no test caught it.

## Status

Solo-maintained, pre-1.0. What is actually pinned is easier to judge from two examples than from a line count: the Thompson sampler has a **cross-language chi-squared parity gate**, meaning the Java and Python implementations must draw from statistically indistinguishable distributions or the build fails, and Gate 2 **refuses a request rather than silently re-routing it** if a candidate reaches dispatch in violation of the allow-set. (For texture: 393 test classes and 2,182 tests, against ~46,000 lines of main code.) Issues and PRs welcome. Breaking changes are possible before 1.0 and will be noted.

## Documentation

Start with whichever question you actually have.

**Using it**

* [The tutorial](docs/tutorial/) - a guided quarter hour from nothing to a routed request,
  with what you should see at every step. Start here if the quickstart above went too fast.
* [Auth and tenancy](docs/auth-and-tenancy.md) - go from one key to two teams with separate
  budgets. Written as a ramp: stop reading when your problem is solved.
* [Limits, budgets, and the other controls](docs/gateway-controls.md) - read this before you
  put a spending cap on anything, because one rule shape covers rate, tokens and spend, and
  the five actions a rule can take are not obvious from the outside.
* [Guardrails](docs/guardrails.md) - what monitor and enforce actually do differently, and
  what happens when a rule itself fails. The answer to the second one decides whether you
  can safely turn a rule on.
* [Routing strategies](docs/routing-strategies.md) - the menu, what each strategy does badly,
  and how to add your own. The "does badly" column is the useful one.
* [The semantic cache](docs/semantic-cache.md) - how a paraphrase gets a cached answer, and
  the guard that stops it doing that when it shouldn't.
* [Operating notes](docs/operating-notes.md) - upgrades and one-time migrations. Check it
  before a version bump rather than after.
* [How-to guides](docs/how-to/) - task-shaped: add a provider, issue a key with a budget, split
  traffic, turn on outcome learning, write a guardrail, tune the cache, work out what happened
  to a request. Every command in them was run.
* [Reference](docs/reference/) - every setting with its default (generated from the file you
  actually edit), and every response header with the condition it appears under.
* [Explanation](docs/explanation/) - how the router learns, how the cache decides, and the
  properties the rest of the machinery keeps; the pages to read before trusting any of it.
* [The component diagram](docs/architecture.svg) - the whole system in one look: the gateway's
  pipeline, both stores, the learner as its own process, and what each connection carries. The
  file itself names the source files it was derived from.
* [Running more than one gateway](docs/multi-instance.md) - for every piece of state, whether
  it is shared and correct across instances, per-instance by design, or single-instance by
  invariant. Read before the second instance, not after two of them disagree.

**Deciding whether to run it**

* [Security posture](docs/security.md) - what a credential concentrator can and cannot
  protect you from. Written to be read before you deploy, not after an incident.
* [Known issues](docs/known-issues.md) - what is broken right now, each with what was proven
  and what is still unknown. A project that hides these reads worse than one that lists them.
* [Benchmarks](docs/benchmarks.md) - the overhead numbers, the methodology, and an honest
  account of which of them are not trustworthy yet and why.
* [Changelog](docs/CHANGELOG.md) - behaviour changes a caller would notice.
* [Roadmap](docs/ROADMAP.md) - what is planned after v0.1.

**Why it is like this**

[`docs/project/`](docs/project/README.md) is the working record: the designs, the competitor
audits, the build plans, the findings backlog. It is not documentation for using the gateway
and it describes targets as often as it describes behaviour, so where it disagrees with the
code, the code is right. It is kept anyway, because the reasoning behind a decision is worth
more than the decision alone. The three most likely to be worth your time:
[the request pipeline](docs/project/design/request-pipeline-design.md) stage by stage,
[the routing bandit in depth](docs/project/research/bandit-routing-research.md) including
the known limits of single-decision reward, and
[the provider registry](docs/project/design/dynamic-model-registry-design.md).
