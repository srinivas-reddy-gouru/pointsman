<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="dashboard/public/brand/pointsman-mark-dark.svg">
    <img src="dashboard/public/brand/pointsman-mark.svg" alt="Pointsman branching-route logo" width="88" height="88">
  </picture>
</p>

# Pointsman

**An open-source AI gateway that helps you choose models, manage access and learn from results.**

[Quickstart](docs/tutorial/README.md) · [Documentation](docs/README.md) ·
[API compatibility](docs/reference/compatibility.md) · [Benchmarks](docs/benchmarks.md) ·
[Roadmap](docs/ROADMAP.md)

<a id="what-it-is"></a>

## What is Pointsman?

An application that uses AI has more to manage than sending a prompt and receiving
an answer. You need to decide which model to use, protect your provider API keys,
keep spending under control and understand what happened when a request was slow
or failed. Those decisions become harder as you add models, applications and users.

Pointsman gives you one place to manage them. It sits between your application and
the AI providers it uses: your application sends a request to Pointsman, and
Pointsman applies your configured controls, selects an eligible model and returns
the response. This role is called an **AI gateway**.

Your application connects through a Chat Completions API and uses a **virtual
key**—a credential issued by Pointsman with its own access rules and limits.
The actual provider credentials stay in the gateway. You can manage model choices,
budgets and access centrally as the applications using them grow.

Pointsman's particular focus is helping those model choices improve with evidence
from your own workload. When you enable outcome learning and provide useful
feedback, the router can adapt its choices based on how previous requests turned
out. The sections below explain what that means, what it can learn and where you
remain in control.

Built with **Java 21 and Spring Boot**, with a Python service for background
learning and a React dashboard. Licensed under **Apache 2.0**.

**Release status — 12 October 2026:** v1.0 is **not yet released**. Its scope is the tested Chat Completions subset,
deployed with the tested v1 Compose profile; the quickstart below is for evaluation. Routing defaults to
weighted-random. Adaptive (outcome-learning) routing is **experimental and opt-in** per model group, with no cost or
quality claim: its development evaluation stopped before calibration, and no held-out test has run. The current
candidate passes its test suites, a fresh installation with migration-failure and backup-restore rehearsals, small live
provider checks, a restore at representative data volume, and a staged-rollout rehearsal. Before the release decision:
the endurance runs, which are not yet executable on the current host's disk. See [release status](docs/launch-status.md).

**Twelve-hour qualification — 30 September 2026:** the v1.0 Chat Completions candidate
passed its twelve-hour qualification at 50 requests per second: 2.16 million
measured attempts completed, accounting reconciled, and every resource and service
check passed. This includes intentional cancellation scenarios, not just successful
responses. The [qualification record](docs/project/record/qualification-12h-2026-09-30.md)
identifies the exact tested snapshot and configuration. Main also includes newer
dashboard and admin work; the combined revision still needs integration verification.
The 24-hour run and remaining release gates are pending. See
[release status](docs/launch-status.md) for the full scope and limitations.

<a id="try-it-locally"></a>
<a id="five-minutes"></a>
<a id="the-dashboard"></a>

## Quickstart

[Why Pointsman?](#why-pointsman) · [Features](#features) ·
[Request flow](#how-a-request-moves-through-pointsman) ·
[Performance](#measured-behavior) · [Release scope](#launch-scope)

You need Docker with Compose **2.24 or newer**, `curl`, `jq`, `openssl`, and an
OpenAI API key for the first real completion. The [full quickstart](docs/tutorial/README.md)
walks through these three steps:

### 1. Get the project

```bash
git clone https://github.com/srinivas-reddy-gouru/pointsman.git
cd pointsman
cp docker/.env.example docker/.env
```

### 2. Start Pointsman and create your key

Follow the [quickstart](docs/tutorial/README.md) to set the required credentials,
start the stack, mint a virtual key and send your first request. It includes the
unused-provider placeholder required by the current bootstrap, readiness checks,
and troubleshooting. The first build/model download can take several minutes.

### 3. Send a Chat Completions request

After completing those setup steps and issuing a virtual key as `KEY`:

```bash
curl --fail-with-body -i http://localhost:8080/v1/chat/completions \
  -H "Authorization: Bearer $KEY" \
  -H 'Content-Type: application/json' \
  -d '{"model":"gpt-4o-mini","max_tokens":64,"temperature":0,"messages":[{"role":"user","content":"Explain what an AI gateway does in one sentence."}]}'
```

The dashboard is at [localhost:3001](http://localhost:3001). Applications use their
virtual key with the gateway's `/v1` base URL. Compatibility is a
[documented Chat Completions subset](docs/reference/compatibility.md), including
provider-specific limits.

**Choose your next step:** [add a provider](docs/how-to/add-a-provider-and-a-model.md),
[set a budget](docs/how-to/issue-keys-and-set-budgets.md), or
[configure routing](docs/how-to/split-traffic-between-models.md).

## See the dashboard

The console brings provider connections, models, application keys and gateway controls
into one workspace. Start with a working provider and a first request, then explore
routing, budgets and caching as your application needs them.

![Pointsman provider console showing sample provider connections](docs/assets/dashboard/providers.png)

*Demo screenshot with sample data; no live gateway is connected.*

The [dashboard tour](docs/tutorial/dashboard.md) walks through the screens and explains
Configuration Studio, Canvas and Delivery. The [configuration guide](docs/how-to/configure-pointsman.md)
shows which changes take effect through an editor and which require deployment.
Developers can go straight to the [application API](docs/reference/client-api.md) for
authentication, request examples, streaming, model discovery and feedback.

<a id="what-it-optimises-exactly"></a>

## Why Pointsman?

Choosing a model is a trade-off between the quality you need, how long a user can
wait and what each request costs. That trade-off can differ from one task to the
next. A small model may handle a straightforward extraction well, while a more
demanding task may benefit from a different model. Your users' needs can also
change over time.

Consider an application that extracts information from invoices. You could make
several models available for that work and check whether each response contains
the required fields, matches known values or needs a human correction. Those
checks tell you something useful about the models on **your invoices**, beyond
their price or performance on someone else's benchmark.

Pointsman lets you organize those candidates into a **model group**: a named set
of models that your application can request. You choose which models belong in
the group and how requests are distributed among them. With outcome learning
enabled, feedback about the results becomes part of the evidence used to guide
future choices within that group.

You can start with a specific model or a configured distribution and add learning
when you have a result worth measuring. Adaptive routing is **opt-in for each
model group**. The default is **weighted-random routing**, which distributes
requests according to weights you configure; it does not learn automatically.

### How learning works—and what it needs from you

The learning loop connects a routing decision to what happened afterward:

1. **You define the choices.** Configure the models available for a group and
   enable an outcome-learning strategy.
2. **Pointsman serves the request.** It records operational signals such as
   response time, cost when available and whether the request succeeded.
3. **Your application can report the outcome.** Through the feedback API, it can
   report the result of a validation check or a user's rating. For example, an
   invoice extraction might pass a comparison against known field values.
4. **The learner updates future routing.** A separate Python policy service
   learns from these observations and publishes updated parameters. The gateway
   uses its local copy of those parameters when making outcome-learning decisions.

The gateway does not wait for an HTTP call to the learner to choose a model.
Learning happens in the background, while requests use the parameters already
available to the gateway.

The feedback you provide determines what the router can learn about quality.
A response that arrives quickly and costs little can still be wrong. Even valid
JSON only proves that the format is valid, not that the extracted values are
correct. **Without quality feedback, learning primarily reflects efficiency and
operational signals.** Pointsman does not independently verify the truth of an
answer, and an automatic model-based quality judge is planned rather than shipped.

[Read how the router learns, including its signals and limitations →](docs/explanation/how-the-router-learns.md)

### What the adaptive evaluations have shown so far

Three development experiments, run through Pointsman against real providers in October 2026, compared fixed model
configurations with Claude Haiku 4.5 as the reference. All three used one benchmark, GSM8K math word problems. Each
stopped at a planning gate before calibration, so **no held-out test has run and no cost-saving or quality claim is
made.**

| Experiment | Configuration | Correct | Cost vs Haiku | p95 latency vs Haiku | Outcome |
|---|---|---:|---:|---:|---|
| 1 (200 cases) | Haiku 4.5 | 195/200 | 1.00 | 1.00 | reference |
| | gpt-5-mini | 194/200 | 0.78 | 1.60 | missed the 30% saving and latency targets |
| | gpt-5-nano | 175/200 | 0.32 | 2.31 | missed the accuracy floor |
| 2 (200 cases, reused) | Haiku 4.5 | 194/200 | 1.00 | 1.00 | reference |
| | gpt-5-mini, reasoning effort `low` | 197/200 | 0.44 | 0.99 | became the reference under the frozen rule, leaving no cheaper candidate to test |
| 3 (120 cases) | Haiku 4.5 | 114/120 | 1.00 | 1.00 | reference |
| | gpt-5-mini, `low` | 114/120 | 0.46 | 1.31 | p95 about 196 ms over the 1.25× limit |
| | DeepSeek, `low` | 113/120 | 0.35 | 2.70 | over the latency limit |
| | Grok, `none` | 112/120 | 0.67 | 2.99 | over the latency limit; 5 rate-limit failures |
| | Kimi, default | 108/120 | 2.15 | 13.1 | over on cost, accuracy loss and latency |

How to read these results:
- **Development data only.** These are development measurements, not confirmatory tests, and some cases were seen more
  than once.
- **Small differences.** The accuracy gaps are a few cases out of 120 or 200.
- **Cost basis.** Costs are model-reported usage priced at list rates, not provider invoices.
- **Fixed configurations, not routing.** Each experiment compared fixed configurations. None can show that per-request
  adaptive routing beats the best single model, and learning from sparse feedback was not evaluated.
- **Next step.** A further experiment needs an application-specific latency and quality contract, decided in advance.
  Until then, adaptive routing stays experimental and opt-in.

<a id="what-else-does-the-gateway-handle"></a>

## Features

Routing is one part of operating an AI application. Pointsman brings the surrounding
controls together so you can manage access, spending and request behavior in the
same system.

| Capability | What it gives you |
|---|---|
| Virtual keys and budgets | Give applications their own credentials, restrict which models they can use, set spending limits and revoke access without replacing a provider key everywhere. |
| Routing and fallback | Choose a model directly or use a named model group. Configure how requests are distributed and which alternatives can be tried when a provider fails. |
| Exact and semantic caching | Reuse eligible responses to repeated or sufficiently similar requests. Cached responses stay scoped to their tenant, and requests expose whether the cache served them. |
| Guardrails | Configure rules for request and response content, with modes to observe violations or enforce the rules. |
| Usage and observability | Inspect recorded usage, costs and request outcomes, with metrics and response headers to help investigate failures and routing behavior. |
| Dashboard | Manage providers, keys, budgets and routing, inspect requests, and prepare configuration changes with guided review and export. File-based changes still need to be deployed. |

<a id="what-happened-to-that-request"></a>

## How a request moves through Pointsman

![Eight stages inside Pointsman, with a cache-hit bypass and background learning](docs/architecture.svg)

When your application sends a request, Pointsman checks its virtual key and which
models that key is allowed to use. It applies the configured limits and input
rules, then checks whether an eligible cached response can serve the request.
Using the cache does not bypass the gateway's access and budget controls.

If a provider call is needed, the router selects an eligible model and the
gateway translates the request for that provider. Pointsman handles the response
and records usage for accounting. The details differ between a complete JSON
response and a streaming response, where the answer arrives in chunks; some
response checks require buffering before those chunks are sent to the caller.

For outcome-learning routing, the policy service updates the routing parameters
in the background, and the gateway uses its local copy to make decisions.
See the [deployment view](docs/architecture-deployment.svg) for services and stores,
the [architecture guide](docs/explanation/c4-model.md) for source-linked details, or
open the [editable diagrams](docs/diagrams/pointsman.drawio) in draw.io.

## Measured behavior

The latest sustained result is the
[accepted twelve-hour qualification](docs/project/record/qualification-12h-2026-09-30.md)
on the named candidate. It measures reliability under a controlled workload; it is
not a maximum-throughput result or a live-provider invoice audit. The latency
measurements below are historical results from a different revision and profile.

Measured on 13 September 2026 at source `c2654045`, on a Hetzner CPX62 KVM VM
(16 vCPUs). Generator, stores, provider stub and gateway shared the machine.
Auth, limits, guardrails and MiniLM caching were enabled; logging was INFO and
tracing was disabled. These are synthetic **nonstreaming** workloads in estimate
token-count mode.

| Cache path at 50 requests/sec | Added p50 | Added p99 |
|---|---:|---:|
| Semantic-cache miss | 23.4 ms | 44.3 ms |
| Explicit cache bypass | 10.5 ms | 18.8 ms |
| L1 cache hit | 3.2 ms | 5.0 ms |

Each measured leg completed 6,000/6,000 requests successfully. Added latency is a
difference between gateway and direct-stub percentiles, not a paired transit timing.
A separate two-instance, 13-minute measured run at 100 requests/sec completed
78,001/78,001 requests with exact fixture accounting; its whole-arm counters recorded
some cache errors. **Overload did not pass:** refusal p99 was 1.04 seconds against a
100-ms gate, and the post-GC heap delta was +92 MiB. Native embedding CPU usage also
needs work. A 512-MiB heap was not a 512-MiB process: peak RSS in the 50-RPS arm was
2,227 MiB.

[Method, raw results, failed runs and reproduction →](docs/benchmarks.md)

<a id="known-limits-and-where-each-one-stands"></a>

## Launch scope

Pointsman's initial release focuses on Chat Completions, with access controls,
budgets, caching, observability and experimental, opt-in adaptive routing. Start with the
[quickstart](docs/tutorial/README.md) and
[supported-provider matrix](docs/reference/compatibility.md). Production adoption
should begin with a staged rollout; the [launch report](docs/launch-status.md)
documents tested workloads and outstanding validation.

The accepted twelve-hour snapshot is preserved in commit
[`cd084707`](https://github.com/srinivas-reddy-gouru/pointsman/commit/cd08470792def595e6d5d9347d6c341aa045fdc2).
Its pass is a release milestone, not an unqualified production-readiness claim.

- Production means the tested v1 Compose profile (`docker/docker-compose.v1.yml` over
  the base file); the quickstart is for evaluation. v1 is the initial supported
  installation: no supported published predecessor was identified, so no upgrade into
  v1 is supported, and there is no in-place
  downgrade. Recovery is restoring a verified backup ([deployment](docs/how-to/deploy.md)).
- Chat Completions, model listing and feedback are the launch API surface. There is
  no Responses API, embeddings API, audio API, batch API or MCP gateway.
- Anthropic `cache_control` markers sent by a client are not forwarded (accepted and
  dropped). A request without `temperature` is sent without one, so the provider's
  default applies ([KI-12](docs/known-issues.md), fixed 11 October).
- Tool calls are passed to providers; Pointsman does not execute tools. Streamed
  tool arguments currently arrive assembled rather than progressively.
- Supported controls vary by adapter. `response_format` and `n != 1` are rejected;
  see the [compatibility table](docs/reference/compatibility.md).
- The semantic Redis cache does not support Redis Cluster. Other Redis-backed
  controls have separate cluster support and tests.
- [Live-provider validation](docs/benchmarks-data/2026-09-13-live/README.md) covers
  JSON/SSE, multilingual conversations, tools and selected long contexts. Recovery
  drills, longer soaks and broader client workloads remain rollout requirements.

[Launch status](docs/launch-status.md) · [Known issues](docs/known-issues.md) ·
[Deployment guide](docs/how-to/deploy.md) · [Security posture](docs/security.md)

<a id="where-to-go-next"></a>

## Documentation and contributing

| You want to… | Start here |
|---|---|
| Make a first request | [Quickstart](docs/tutorial/README.md) |
| Add a provider or configure a budget | [Task guides](docs/how-to/README.md) |
| Look up a setting, header or API behavior | [Reference](docs/reference/README.md) |
| Understand routing, caching or tenancy | [Explanations](docs/explanation/README.md) |
| Review launch evidence | [Launch status](docs/launch-status.md) and [benchmarks](docs/benchmarks.md) |
| Report a bug or contribute | [Contributing](CONTRIBUTING.md) |

Bug reports, reproducible workloads and contributions are welcome. See
[SECURITY.md](SECURITY.md) for private vulnerability reporting and
[the changelog](docs/CHANGELOG.md) for behavior changes. Design proposals and dated
research live in the [project record](docs/project/README.md); shipped behavior is
covered by the user documentation above.

Licensed under [Apache 2.0](LICENSE).
