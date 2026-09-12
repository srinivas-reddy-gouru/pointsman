# Pointsman

An open-source LLM gateway, Java-native, whose router learns which model actually serves your
traffic best - from outcomes, not from a config file. Apache 2.0.

## What it is

There are a lot of LLM gateways now, and the core problem is largely solved: one API, many
providers, failover when a provider falls over. LiteLLM has the widest provider list, Bifrost
optimises hard for proxy overhead, Envoy AI Gateway fits a Kubernetes estate. That work is
done, and it is done well. This one exists because of a different problem. Every gateway in
the category advertises "adaptive routing," and every one of them means the same thing by it:
routing that reads current state - provider health, response latency, error rates, remaining
rate-limit headroom. LiteLLM, Portkey, OpenRouter, Helicone and Kong all route on some
combination of speed, price and health; not one of them routes on whether the answer was any
good. That is a thermostat. It is genuinely useful and it will route around an outage, but no
amount of it will tell you that a small model answers your classification traffic as well as a
frontier one does at a fifteenth of the cost.

Pointsman routes with a learned policy instead: every response is scored, the scores update a
per-model belief, and the next request samples from those beliefs - in-process, with no
learner call on the request path, so killing the learner degrades nothing but the learning.
Around that router sits the rest of a production gateway: virtual keys with budgets that
reserve atomically or not at all, a two-tier semantic cache that is tenant-scoped by
invariant, 26 rule-based guardrails with honest failure modes, providers onboarded as
database rows, and a response that discloses in headers what was actually done to each
request.

![The Pointsman component diagram: the gateway's pipeline, Postgres and Redis with what each holds, the learner as a separate process, providers, and the dashboard](docs/architecture.svg)

One process on the request path; everything else is a store, a vendor, or optional. The
diagram is derived from code, and the SVG itself names the source files it came from.

## What it optimises, exactly

Worth stating precisely, because "learns which model actually works" is easy to read as more
than it is.

**Without a quality signal, the router optimises efficiency.** Latency, cost relative to the
alternatives that were actually on the table, whether the answer came back truncated or
malformed, whether the call failed at all. Those are real signals measured on every response
with no work from you, and a policy learned from them beats a weight you typed once. But a
fast, cheap, well-formed and confidently wrong answer scores well, and no gateway can get
quality for free.

**With a quality signal, it optimises what you told it quality means.** Two ways to supply
one: machine-checkable outcomes - the extraction parsed, the SQL ran, the tests passed -
reported through `POST /v1/feedback` with no judge and no guesswork, which is where outcome
learning is strongest; or a judge model scoring a sampled subset, whose bill is set by the
number of models you are separating, not by your traffic volume.

**The summary, without the marketing:** an efficiency-optimising router out of the box, and
an outcome-learning router where you can define the outcome. What separates it from the
gateways named above is that the second is possible at all - none of them has anywhere to put
the signal, because none of them learns a policy. The full mechanism, including decision
provenance and what a judge actually costs:
[how the router learns](docs/explanation/how-the-router-learns.md).

## Five minutes

You need Docker and one provider API key. The stack brings its own Postgres, Redis and
learner.

One idea before you start: your callers do not hold your OpenAI key. They hold a **virtual
key** the gateway issues, which belongs to an organisation, carries its own budget and
limits, and can be revoked on its own. That indirection is most of why a gateway is worth
running.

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

This publishes the gateway on `8080` and the dashboard on `3001`, and nothing else. Postgres,
Redis, RedisInsight, Prometheus and Grafana run on the compose network where the stack reaches
them by name, because they carry sample credentials or none at all and an unqualified port
mapping publishes on every host address rather than on loopback
([security.md](docs/security.md#what-the-stack-publishes)). When you want `psql` or a Grafana
tab, add the dev overlay, which republishes them on `127.0.0.1`:

```bash
docker compose -f docker/docker-compose.yml -f docker/docker-compose.dev.yml up -d
```

The two required values are refused rather than defaulted on purpose: keys are stored as
keyed hashes, so the pepper must exist before the first key does, and every key carries an
environment segment (`pointsman_test_...` / `pointsman_live_...`) so a production key pasted
into a test config is refused by name instead of quietly working.

**The first boot is slow, and slow is not stuck.** It downloads an 87MB embedding model, and
cold boots measured this week ranged from 40 seconds on an idle machine to 195 seconds while
a build was competing for the same cores. Wait for readiness rather than watching logs:

```bash
until curl -sf -o /dev/null localhost:8080/actuator/health/readiness; do sleep 2; done
```

Mint a key - a key declares whether it is a `service` key owned by the team or a `personal`
key bounded by your account, because a departed employee's key should not quietly keep
working:

```bash
ORG=$(curl -s -u admin:change-me-now -X POST localhost:8080/admin/organizations \
  -H "Content-Type: application/json" -d '{"name":"my-team"}' | jq -r .id)

KEY=$(curl -s -u admin:change-me-now -X POST localhost:8080/admin/organizations/$ORG/keys \
  -H "Content-Type: application/json" -d '{"label":"first-key","kind":"service"}' | jq -r .key)
```

The full key is returned once and stored only as a hash. Then:

```bash
curl -si http://localhost:8080/v1/chat/completions \
  -H "Authorization: Bearer $KEY" \
  -H "Content-Type: application/json" \
  -d '{"model":"gpt-4o-mini","messages":[{"role":"user","content":"Hello"}]}'
```

Or point any OpenAI SDK at `base_url="http://localhost:8080/v1"` with the key. The response
body is OpenAI-shaped; the headers are the gateway telling you what it did. This exact
request, run against a live gateway while this section was written, returned:

```
X-Request-ID:       req-6905ce8e
X-Requested-Model:  gpt-4o-mini
X-Cache:            MISS
X-Cache-Semantic:   skipped-short
X-Cache-Threshold:  0.92
X-Provider-Model:   gpt-4o-mini-2024-07-18
X-Served-Provider:  openai
```

Even the small print is a disclosure: `skipped-short` says the semantic cache declined a
five-character prompt on purpose, and `X-Provider-Model` reports the dated snapshot the
vendor actually ran rather than the alias you asked for. Headers that appear only when
something happened - a resolved alias, a limit that applied, a routing decision worth
learning from - are catalogued with their conditions in
[the header reference](docs/reference/response-headers.md).

### What happened to that request

The order is fixed and it is the order in the code, not a tidied version of it.

```mermaid
flowchart TD
    A[Request arrives] --> C[Authenticate<br/>virtual key to org and scope path]
    C --> D[Allow-set intersection<br/>which models this key may use at all]
    D --> E[Model resolution<br/>a name, alias, group, or nothing becomes a route]
    E --> F[Reserve limits and budget<br/>one atomic multi-counter write, the platform's own ceilings included;<br/>a degrade rule may substitute a cheaper model and re-resolve]
    F --> G[Input guardrails<br/>a block here costs no tokens]
    G --> H{Cache lookup<br/>L1 exact, then L2 semantic}
    H -->|hit| M[Output guardrails]
    H -->|miss| J[Pick a model<br/>a strategy or the bandit; each candidate passes an affordability gate]
    J --> K[Eligibility gate<br/>refuse rather than quietly re-route]
    K --> L[Call the provider<br/>fallback ladder re-derived per hop if it fails]
    L --> M
    M --> N[Usage ledger<br/>tokens and cost, prompt-cache-aware, per key]
    N --> O[Response, with the headers above]
```

Two things to take from it. **The reservation happens before the cache is consulted**, so a
cached answer still pays every counter write a normal request pays - what it skips is the
provider call, which is where nearly all the latency and all of the money live. And
**choosing a model is one step out of eleven**: the learning is the interesting part of this
project, but most of what the gateway does on any request is decide whether it is allowed
and what it costs.

### The dashboard

Everything above has a screen. The stack's `dashboard` service serves a React control plane
at [localhost:3001](http://localhost:3001); sign in with the `POINTSMAN_ADMIN_USERNAME` and
`POINTSMAN_ADMIN_PASSWORD` you exported. It is the same-origin front for the gateway's
`/admin` API (nginx proxies it, so the session cookie stays first-party) and it holds no
state of its own. Four areas:

- **Connect**: providers, the model catalogue, virtual keys, an import wizard for a whole
  configuration, and a playground that sends a first request through the gateway and shows
  the headers coming back. (Credential pools are API-only today; the provider form takes a
  single credential reference.)
- **Control**: routing rules with a what-if view of the fallback ladder, budgets and limit
  gates per organisation, team and key, guardrails (global, per tenant, per team), cache
  settings and retention.
- **Observe**: request-by-request truth from the usage ledger, analytics, budget usage,
  guardrail health, and the learning pages: the router's belief state per model, how it is
  converging, and which decisions came from a posterior, a cold prior or the exploration
  floor.
- **Admin**: organisations and the people in them.

For development, `npm run dev` in `dashboard/` serves it at `localhost:5173` against a
running gateway. There is no screenshot in this repository yet; the pages are real and one
is worth taking.

## Known limits, and where each one stands
Stated plainly, because you will find out anyway and it is better if you find out here.
Ordered by how likely each is to move, not by date.

**The gateway adds about 23 ms at p50 to a request that misses the cache, and about 3 ms
to one that hits.** Measured on 2026-09-10 on a dedicated 16-core Linux host, shipped
configuration (auth, budgets, rate limits, guardrails and the semantic cache all on), against
a zero-delay provider stub: miss +23.02 ms p50 / +43.67 ms p99, hit +3.21 ms p50 / +5.35 ms
p99. Two disclosures the number needs. The miss figure is gateway work PLUS one extra
gateway-to-stub HTTP hop, because a miss forwards and the direct leg does not; a real
deployment pays that hop to its provider anyway. And two thirds of the miss cost is the
semantic cache itself, a 384-dimension embedding of every unseen prompt; auth and guardrails
together are under 2 ms. Figures published here before 2026-09-10 measured a contaminated
path and were withdrawn. Two qualifications the current figures still need. The load
generator ran on the same machine as the gateway; every arm carries a direct leg as its own
control, which is what makes the delta usable, but a co-located generator is not the
standard a published number should meet. And the harness's sanity gates were repaired after
these numbers were taken: the run they came from proved its hit leg was hits, but did not
yet prove its miss leg was misses or count a transport failure against the run; both gates
exist now. A rerun under those gates with the generator on a separate host is what makes
these numbers publishable rather than indicative. The method, the feature-by-feature ladder, the
throughput ceiling and the reproduce-it commands: [benchmarks.md](docs/benchmarks.md).

**Chat completions only, and a stated subset of its controls.** `/v1/chat/completions`,
`/v1/models`, `/v1/feedback`. No embeddings endpoint, no Responses API, no audio, no rerank,
no batch. Of the chat request's controls, `max_tokens` / `max_completion_tokens`,
`temperature`, `stop`, `top_p`, `seed`, `presence_penalty`, `frequency_penalty`,
`logit_bias`, `logprobs`, `top_logprobs`, `tools` (with `strict`), `tool_choice`,
`parallel_tool_calls`, `service_tier` and `stream` are implemented; `response_format`, `n`
other than 1, `audio`, `modalities`, `prediction` and `web_search_options` are refused with a
400 naming the field rather than accepted and dropped; `user`, `metadata`, `store`,
`prompt_cache_key`, `safety_identifier` and `stream_options` are tolerated metadata. Which
adapter honours which control is a table in
[the providers page](docs/explanation/modules/providers.md#request-controls-by-adapter). Until
the September 2026 review a control the gateway did not know was accepted with a 200 and never
sent upstream. The clearest boundary in the project and the one most likely to matter to you
first. Embeddings is the one with a
plan, v0.2 under the operational surface; the rest are deliberately unplanned until someone
needs them ([roadmap](docs/ROADMAP.md#deliberately-not-planned)).

**No MCP gateway.** Tool-calling pass-through ships - definitions, `tool_choice`, and
`parallel_tool_calls` cross the wire and the gateway never executes a tool - with one
limitation a streaming client will notice: a streamed tool call arrives as one assembled
chunk when it is complete, not progressively as the provider generates it, because the
model layer buffers the fragments before the gateway sees them ([KI-5](docs/known-issues.md),
accepted by ruling rather than re-fragmented into a shape that never was on the wire). Tool
*traffic* is not governed: nothing polices which tools a key may offer or what a tool
returns. That is a different product surface rather than a missing feature of this one, and
it is on the roadmap's deliberately-not-planned list with that reason.

**No SSO.** Local admin accounts with bcrypt. OIDC and SAML are not built. Next, if anyone
asks - well-understood work rather than an open question: v0.2, tenancy and auth.

**The semantic cache tier does not run on Redis Cluster.** Everything else does, including
the rate-limit counters, budgets, cooldowns and the identity cache. The reason is precise:
it is not that the client lacks the commands - it has them - but that nobody has proven how
an unkeyed `FT.SEARCH` routes across shards, and the half-configured state refuses at boot
rather than dialing localhost. Buildable rather than blocked: v0.2, the cache.

**Multi-turn follow-ups only hit after an identical prior conversation.** The default context
mode folds every earlier turn into the cache key byte-exactly, which is what makes it impossible
to serve a follow-up an answer from a different thread - and it means turn three matches only when
turns one and two matched too. So a low hit rate on conversational traffic is the cache behaving
correctly, not the cache being broken; repeated single-turn work (support macros, classification,
retrieval prompts, eval runs) is where the rate climbs. The looser context modes trade that
guarantee for more hits and can collide across conversations -
[semantic-cache.md](docs/semantic-cache.md) has the table and the verification pairing to use
with them.

**Outcome learning judges on latency, cost and explicit feedback - not on answer quality by
itself.** A judge model scoring responses is designed and unbuilt, deliberately: it adds a
model call to the reward path, and paying that for a signal nobody reads would be a poor
trade. Machine-checkable feedback through `/v1/feedback` needs no judge at all. The judge
itself is v0.3, routing and the bandit, once there is a reader for the signal.

**Tenancy is two mechanisms right now.** The fixed org/app/user/key chain enforces on live
traffic; a scope tree of arbitrary depth authors alongside it - keys can be homed at
authored scopes, a key's own limits follow it in both states, and a deep-scope budget has
bound in a verified flag-on demo - but the flip that makes the tree the enforcing model is
gated behind counters that must first read zero. This one is not waiting on work: it is
waiting on evidence accumulating, and the gates are public with their current values on
[the tree page](docs/explanation/tenancy-and-the-scope-tree.md#what-is-true-today-the-seam-precisely).
The seam and both flags: [auth-and-tenancy.md](docs/auth-and-tenancy.md).

**Not yet deployed anywhere at scale.** Sustained-load overhead, memory stability over days,
usage-table growth, and multi-instance agreement under real concurrency are all unverified
outside local runs and load tests. A soak on a real host is in flight on the roadmap, and
circuit-breaker state is still per instance (v0.2, the operational surface). If you run it
somewhere real, I would like to hear how it went.

## Where to go next

Solo-maintained, pre-1.0; issues and PRs welcome, and breaking changes before 1.0 will be
noted in the [changelog](docs/CHANGELOG.md).

- [The tutorial](docs/tutorial/) - a guided quarter hour from nothing to a routed request,
  when the five minutes above went too fast.
- [How-to guides](docs/how-to/) - you know the task: add a provider, give it a second key,
  issue a key with a budget, split traffic, turn on the learning, write a guardrail, tune the
  cache, diagnose a request. Every command in them was run.
- [Reference](docs/reference/) - you know the setting: every configuration key with its
  default, every response header with the condition it appears under.
- [Explanation](docs/explanation/) - you want to trust it before using it: how the router
  learns, the bandit's math from zero, and the properties the rest of the machinery keeps.
- [Auth and tenancy](docs/auth-and-tenancy.md) - what a key is, which of the two tenancy
  models decides today and how they fit, with the design of each one link away.
- [Limits, budgets and the other controls](docs/gateway-controls.md) - what actually happens
  when a cap is reached, before you cap anything.
- [Guardrails](docs/guardrails.md) - what monitor and enforce do differently, and what
  happens when a rule itself fails.
- [Routing strategies](docs/routing-strategies.md) - the menu, and the does-badly column
  that actually decides.
- [The semantic cache](docs/semantic-cache.md) - how a paraphrase gets a cached answer, and
  everything that refuses to.
- [Running more than one gateway](docs/multi-instance.md) - read before the second instance,
  not after two of them disagree.
- [Security posture](docs/security.md) - what a credential concentrator can and cannot
  protect you from.
- [Known issues](docs/known-issues.md) - what is broken right now, each with what was proven.
- [Benchmarks](docs/benchmarks.md) - the methodology, the correction history, and the
  harnesses to run on your own hardware.
- [Operating notes](docs/operating-notes.md) - upgrades and one-time migrations, before a
  version bump.
- [Roadmap](docs/ROADMAP.md) - what is in flight, what each version means for each
  subsystem, and what is deliberately not planned, ordered rather than dated.

Deeper subsystem pages are being written one at a time; the scope tree and the bandit are
done, the provider registry's design is next, and the roadmap's documentation item tracks the
rest.
