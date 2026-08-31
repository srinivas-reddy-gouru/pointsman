# Pointsman

An open-source LLM gateway that learns which model actually works for your traffic, in the same process that enforces your budgets and guardrails.

Point your OpenAI-compatible client at it and every request goes through one path: identity, model allow-list, capability check, budget reservation, guardrails, cache, provider call. What makes it different is what happens after the response comes back. The gateway scores what actually happened (latency, cost relative to the alternatives that were on the table, whether the answer got truncated, any feedback you send it) and updates a posterior over its own routing arms. The next request is routed by what it learned.

Java 21, Spring Boot 3.5, Apache 2.0. Runs on your infrastructure. The only egress is to the providers you configure: nothing is reported anywhere else, and there is no phone-home. (Two exceptions worth naming: the embedding model is downloaded once on first boot unless you bake it into the image, and OTLP export goes wherever you point it.)

## Why another gateway

There are a lot of these now, and the core problem is largely solved: one API, many providers, failover when a provider falls over. LiteLLM has the widest provider list, Bifrost optimises hard for proxy overhead, Envoy AI Gateway fits a Kubernetes estate. That work is done, and it is done well.

This one exists because of a different problem.

Every gateway in the category advertises "adaptive routing," and every one of them means the same thing by it: routing that reads current state. Provider health, response latency, error rates, remaining rate-limit headroom. LiteLLM, Portkey, OpenRouter, Helicone and Kong all route on some combination of speed, price and health; not one of them routes on whether the answer was any good. That is a thermostat. It is genuinely useful and it will route around an outage, but no amount of it will tell you that Haiku answers your classification traffic as well as Sonnet does at a fifteenth of the cost.

Pointsman is built to close that gap, and it is worth being exact about how far it closes on its own. Out of the box it learns from what it can measure without your help: latency, cost relative to the alternatives that were actually on the table, whether the answer came back truncated or malformed, and whether the call failed at all. That is **efficiency optimisation**, and it is adaptive rather than thermostatic, because it learns a policy from outcomes instead of reading a dial. But it is not yet quality. **Quality is an input you supply**, and [What the router optimises, exactly](#what-the-router-optimises-exactly) says what supplying it looks like.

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

The design choice that matters: the gateway samples, the learner learns, and they are different processes.

```
   Gateway (Java)                              Learner (Python)
   -------------                               ----------------
   holds published posteriors locally
   samples in-process, no network call
                          <---- polls GET /policy/parameters every 10s

   scores the response, reports the arm
                          ----> POST /policy/reward  (self-describing)
                                               updates the posterior
                                               republishes
```

Nothing on the request path calls the learner. Kill the learner and routing keeps working exactly as it did, on the last parameters it saw; only learning stalls. There is no synchronous decision call to be a single point of failure.

Because the JVM samples independently, its sampler has to agree with the Python one statistically or the gateway would explore differently from what the learner believes. That agreement is a test: 10,000 draws against fixed posteriors, compared to committed output from the actual Python sampler by two-sample chi-squared. A bandit that samples wrong explores wrong, and it does it invisibly, so this is gated rather than assumed.

The reward composes only over signals that are actually present. Latency is always there. Length sanity is there when the provider reports token counts. Cost is scored relative to what the other candidates would have cost at this request's actual token counts, so "expensive" means expensive compared to what was on the table, not expensive in absolute dollars. A missing signal is absent from the numerator and the denominator both, never imputed as zero, because zero would punish every request that merely lacks a signal.

Explicit feedback via `POST /v1/feedback` is the exception, and it is worth being precise about because the obvious design is wrong. A rating arrives seconds or minutes after the response, long after that request's reward was composed and sent, so it cannot join the composition. It travels as its own observation, carrying the weight it would have had inside it. Rate a provider's answer as bad and the learner records that as several observations, not one, which is what makes the rating outweigh the fact that the answer arrived quickly and looked well-formed. Without that, a provider which is fast, well-shaped and confidently wrong scores perfectly on everything measurable at request time and one contradicting rating merely cancels it out: the most dangerous failure mode in routing, and an invisible one.

A failed request scores zero outright as an override, not as a weighted term, so a fast error can never score well on latency.

Every decision is attributed. `posterior` when it sampled from real learned parameters, `uniform_prior` when the key is cold, `exploration_floor` when the exploration backstop fired. That attribution rides all the way through to the metrics, so degraded routing never masquerades as learned routing on any dashboard.

Decisions are logged with their propensity, which means you can run off-policy evaluation offline and ask what a different policy would have earned on traffic you already served, without shipping it. The reward design, the algorithms, and the open questions: [bandit-routing-research.md](docs/project/research/bandit-routing-research.md).

### What the router optimises, exactly

Worth stating precisely, because "learns which model actually works" is easy to read as more than it is.

**Without a quality signal, the router optimises efficiency.** Both reward compositions degrade to the same thing when nothing tells them whether an answer was good: latency, relative cost, length sanity. Those are real signals, and a policy learned from them beats a weight you typed once. But a fast, cheap, well-formed and confidently wrong answer scores well, and no gateway can get quality for free: the strongest implicit-feedback result in the literature reaches about 64 percent accuracy using webcam eye tracking, which is not a signal a gateway has.

**With a quality signal, it optimises what you told it quality means.** Two ways to supply one, suiting different traffic:

- **Machine-checkable outcomes.** Where your traffic has a ground truth the caller can compute - the extraction parsed, the SQL ran, the classification matched its label, the generated tests passed - `POST /v1/feedback` closes the loop with no judge and no guesswork. This is where outcome learning is strongest.
- **A judge on a sampled subset.** For open-ended traffic, pay a model to score responses. **The bill is set by the number of arms and the gap you want to resolve, not by your traffic volume.** Separating two arms at two sigma takes roughly 75 judged observations per arm, and 75 observations costs 75 judgements whatever fraction of traffic you sample: about $5 to settle five arms at $0.014 a judgement. What the sample rate buys you is not a smaller bill but a longer wall clock, and the exploration floor sets the exchange rate - a losing arm held at 1 percent of traffic needs about 7,500 requests to accumulate its 75 observations, even judging every one of them.

**The summary, without the marketing:** an efficiency-optimising router out of the box, and an outcome-learning router where you can define the outcome. What separates it from every gateway named above is that the second is possible at all - none of them has anywhere to put the signal, because none of them learns a policy.

## What else is in it

**Model access as a contract.** Exactly one function computes a key's effective model set, and the request path, `GET /v1/models`, and the admin preview all call it, so what serves, what is listed, and what the admin screen shows cannot drift apart. The check is re-asserted immediately before the upstream call, where a violation produces a refusal and an alert, never a silent re-route. How access composes from one key to a full hierarchy: [Auth and tenancy](docs/auth-and-tenancy.md).

**Tenancy is a tree, not a fixed set of levels.** Adding one is a row: the scope, the budget, the grants, and the effective-limits preview all work at arbitrary depth with no migration and no code change, and delegation is enforced where it is the only mechanism - an admin can grant at or below their own strength, never above it. The claim is checkable rather than asserted: `scripts/demo-tree.sh` builds a five-level tree against a running gateway and ends by running the `git diff` that shows zero code changed. Enforcement on the request path currently walks the fixed organization / app / user / key chain; moving it onto the tree is in progress, so a budget on a fifth-level scope binds in the preview but not yet on live traffic.

**A limits engine, not a pile of counters.** One rule shape covering rate, tokens, and spend, over rolling or calendar windows, with five actions: warn, block, throttle, degrade to a cheaper model, or halt a session. Everything a request touches reserves in a single atomic operation, all or nothing, so a request never half-spends a budget it was about to be refused for. Refusals come back with the deciding counter's own numbers, and a throttle's wait is derived from the counter's refill rate rather than configured, because a configured delay is a second number that can drift from the first. The rule shape, the windows, and the five actions in full: [gateway-controls.md](docs/gateway-controls.md).

**Guardrails with a mode that means something.** 26 rules across input and output: secrets, PII, prompt-injection heuristics, blocked patterns, JSON schema, plus OpenAI, Mistral, and Azure moderation and a generic webhook. A rule in `monitor` mode that errors fails open. A rule in `enforce` mode that errors fails closed with a distinct retryable code, because "the safety check could not run" is not the same as "content blocked." Per-scope overrides can only tighten, never loosen, and that is a property of the composition rather than a validation you have to trust. The chain, the modes, and the failure semantics: [guardrails.md](docs/guardrails.md).

**A two-tier cache** that is exact-match then semantic, with swappable index, embedder, and store. It fails open on every path: a sick Redis degrades to a miss, never an error. Cache keys are derived after redaction, so two teams with different redaction rules cannot collide by construction. The full design, including the multimodal seams: [semantic-cache.md](docs/semantic-cache.md).

> **Expect low hit rates on multi-turn chat, and that is correct rather than broken.** Under the default context mode a follow-up turn only hits after an *identical* prior conversation, because the prior turns are folded byte-exactly into the cache scope. That is what stops a follow-up being served a different conversation's answer. Single-turn traffic is where the cache pays. The other four context modes trade that pin for fuzzier matching, with the trade stated per mode: [semantic-cache.md section 3.5](docs/semantic-cache.md#35-context-mode-multi-turn-conversations).

**Fallback that is one mechanism.** Seven rungs, re-derived per hop against live circuit-breaker and cooldown state: same deployment, same model elsewhere, your explicit fallback chain, same family, same tier, one tier up, one tier down. Every rung passes the same eligibility gate, so an operator's fallback pointer changes candidate order and never permissions. The rungs and the strategies above them: [routing-strategies.md](docs/routing-strategies.md).

**Providers are configuration, not code.** Any OpenAI-compatible endpoint works as a database row: base URL, a credential reference, and a closed set of quirk flags for the small ways a vendor deviates from the OpenAI contract, such as which field carries max tokens, how it reports usage on a stream, whether the system role is called `system` or `developer`, and how it shapes errors. Adding a provider is normally a row and a restart, not a release, and not a pull request. That is structural, not aspirational: a test mechanically forbids any vendor name from appearing in the adapter's source, so there is no `if provider == "deepseek"` to grow, and a vendor that needs one gets a new quirk flag or a code adapter instead. The suite onboards DeepSeek, Grok, Groq and Gemini's OpenAI-compatible endpoint this way, with each vendor's real quirk profile, and serves traffic through the full pipeline; those runs are against stubs replaying each dialect, not against the live endpoints.

OpenAI, Anthropic and Ollama have native adapters, for the cases where the differences run deeper than a flag can express. The quirk vocabulary is deliberately closed: an unknown flag refuses to load rather than silently doing nothing, because an operator who believes a quirk is active while the provider receives spec-violating requests is worse off than one whose config was rejected. The registry design: [dynamic-model-registry-design.md](docs/project/design/dynamic-model-registry-design.md).

**Images are forwarded, not fetched.** An `image_url` part reaches the provider exactly as you sent it - an `https://` link stays a link and a `data:` URI stays inline. The gateway never dereferences the URL server-side, which would make it an SSRF instrument on your network. Image requests route to a vision-capable model, and a model that does not declare vision is refused rather than being asked about a picture it cannot see. OpenAI's `detail` hint is currently dropped.

**Tool calling, forwarded and never executed.** Tool definitions, `tool_choice`, and `parallel_tool_calls` cross to the provider; the model's `tool_calls` come back; your `tool`-role results go upstream on the next turn. The gateway never runs a tool itself. That is set explicitly rather than left to a default, because the library default is internal execution, and a gateway that runs its callers' function specifications would be doing so with the gateway's network position and every provider credential it holds.

Tool requests are routed by capability: a model whose record does not declare tool support is excluded rather than being handed a request it would answer without the tools. **Nothing declares it by default** - a fresh registry has empty capabilities, so a tools request is refused with `no_capable_model_allowed` until you say which models support it. Declare it either in the yaml catalog (`params: [tools]`) or on the model row through the admin API (`capabilities: {"features": ["tools"]}`). The refusal names the missing capability, so it tells you what to add. The tool set is part of the cache key, tool definitions are counted as the prompt tokens they are, and guardrails scan inside `function.arguments`, which is where a secret rides in an agent loop.

**One limitation worth knowing before you build on it:** a *streamed* tool call has no progressive delivery. Spring AI assembles the fragments before the gateway sees them, so time-to-first-token tracks the provider's *completion* time rather than its first byte. A short call costs little; a call with a large arguments payload can cost seconds before your client sees anything, and no UI can render "calling get_weather with..." as it arrives. Non-streaming tool calls are unaffected. Cause, measurement, and why it is not being worked around: `docs/known-issues.md` KI-5.

**There is a dashboard.** A React control plane at `http://localhost:3001`, up with the rest of the stack on `docker compose up`: providers, models, keys, limits, guardrails and the observe pages, including a per-arm posterior view, which is where the learning stops being an abstraction and becomes two curves separating.

Plus: OpenTelemetry tracing with content off by default ([observability-model.md](docs/project/design/observability-model.md)), a durable usage ledger, retention policy per table, and load shedding at the front door.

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

## What it does not do yet

Stated plainly, because you will find out anyway and it is better if you find out here.

**No MCP gateway.** Tool-calling pass-through ships (see above), but tool *traffic* is not governed: the gateway forwards definitions and results, and does not police which tools a key may offer or what a tool returns. An MCP gateway is not built.

**Chat completions only.** No embeddings, no Responses API, no audio, no rerank, no batch.

**No SSO.** Local admin accounts with bcrypt. OIDC and SAML are not built.

**The counter store is single-instance by design.** The atomic multi-counter reservation uses a multi-key Lua script, and under Redis Cluster all keys in one script must land in one hash slot. The counters a request touches belong to different rules, so different slots. The fix is an org-scoped hash tag on every counter key, and it is not written yet.

**Not yet deployed anywhere at scale.** Four things are consequently unverified: sustained-load overhead, memory stability over days, how the usage table's growth affects query latency, and multi-instance agreement under real concurrency. Local runs and load tests exist; production evidence does not. If you run it somewhere real, I would like to hear how it went.

## Status

Solo-maintained, pre-1.0. What is actually pinned is easier to judge from two examples than from a line count: the Thompson sampler has a **cross-language chi-squared parity gate**, meaning the Java and Python implementations must draw from statistically indistinguishable distributions or the build fails, and Gate 2 **refuses a request rather than silently re-routing it** if a candidate reaches dispatch in violation of the allow-set. (For texture: ~322 test classes, ~52,000 lines against ~46,000 of main code.) Issues and PRs welcome. Breaking changes are possible before 1.0 and will be noted.

## Documentation

Start with whichever question you actually have.

**Using it**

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
