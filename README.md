<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="dashboard/public/brand/pointsman-mark-dark.svg">
    <img src="dashboard/public/brand/pointsman-mark.svg" alt="Pointsman branching-route logo" width="88" height="88">
  </picture>
</p>

# Pointsman

**An open-source Chat Completions gateway with virtual keys, hierarchical budgets,
routing, caching and an integrated operator dashboard. Optional adaptive routing
learns from workload outcomes and remains experimental.**

[Quickstart](docs/tutorial/README.md) · [Try with mock providers](docs/tutorial/mock-provider.md) · [Documentation](docs/README.md) ·
[API compatibility](docs/reference/compatibility.md) · [Benchmarks](docs/benchmarks.md) ·
[Release status](docs/launch-status.md) · [Roadmap](docs/ROADMAP.md)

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

Pointsman brings model access, hierarchical spending controls, routing and request
inspection into one operator interface. Its optional **adaptive routers** explore a
second question: which eligible model works best for your workload? The balanced
bandit samples locally from parameters learned by a background Python service;
the cost objective learns inside the gateway from cost and operational outcomes.
Neither can infer answer correctness from a successful HTTP response. Adaptive
routing remains experimental and opt-in, with no general cost or quality advantage
claimed. The sections below explain the controls, the measurements and their limits.

Built with **Java 21 and Spring Boot**, with a Python service for background
learning and a React dashboard. Licensed under **Apache 2.0**.

**Release status — 20 November 2026:** the historical v22q candidate `55eade4c`
completed accepted 12-hour and 24-hour simulated-provider qualification. Its
closeout was verified twice. The successor now has two green 4,153-test suites,
two bounded two-replica validations, and two real-provider smoke passes. The v1
capacity workflow is implemented. Residual security findings and release
adoption remain open; publication and new endurance remain on hold. See
[current status](docs/launch-status.md), the
[two-replica result](docs/project/record/qualification-two-replica-2026-11-20.md)
and the [historical v22q evidence](docs/project/record/qualification-v22q-2026-11-19.md).

The supported scope is the documented [Chat Completions subset](docs/reference/compatibility.md)
with durable accounting. The v1 release successor targets the
[two-replica deployment](docs/multi-instance.md); its current validation must be
read separately from the historical single-gateway
[qualified configuration profile](docs/reference/qualified-profile.md).
Routing defaults to weighted-random. Adaptive cost/balanced routing, LinTS,
quality-guarded policies, judges/cascades and Jev remain experimental and opt-in.
The historical verdict does not automatically qualify a modified artifact.

Earlier October candidate results remain in their [dated qualification record](docs/project/record/qualification-final-2026-10-28.md).
They are not the current release register. The v22q24-hour observation included
15 cache lookup and7 store timeouts, with zero dropped writes and no accounting
violation. The raw diagnostic failures and original failed campaigns are retained.

The exploratory O2 comparison completed 1,776 real-provider requests. Both Pointsman
and the configured LiteLLM cost rule selected Haiku during evaluation; it established
neither an adaptive advantage nor quality-preserving savings. See
[release status](docs/launch-status.md) and [release notes](docs/release-notes-v1.0.md)
for the qualified scope, retained evidence and limitations.

<a id="try-it-locally"></a>
<a id="five-minutes"></a>
<a id="the-dashboard"></a>

## Quickstart

[Why Pointsman?](#why-pointsman) · [Features](#features) ·
[Request flow](#how-a-request-moves-through-pointsman) ·
[Performance](#measured-behavior) · [Release scope](#launch-scope)

Choose the setup that matches what you want to try:

| Goal | Start here | What you need |
|---|---|---|
| Explore the dashboard | [Sample-data preview](dashboard/README.md#preview-without-infrastructure) | Node 22 and npm; no gateway or provider credentials. Fixtures illustrate the interface, not live traffic. |
| Try a complete local gateway with simulated providers | [Mock-provider walkthrough](docs/tutorial/mock-provider.md) | Docker with Compose 2.24+, `curl`, `jq`, `openssl` and Bash; no model-provider charges. Initial images and dependencies need network access. |
| Send a real model request | [Real-provider quickstart](docs/tutorial/README.md) | Docker with Compose 2.24+, `curl`, `jq`, `openssl` and an OpenAI API key; requests incur provider charges. |

The steps below outline the real-provider path. The linked walkthrough contains
the complete setup and troubleshooting commands. Use the
[deployment guide](docs/how-to/deploy.md) and [multi-instance guide](docs/multi-instance.md)
for the release profile; these quickstarts are local evaluation setups.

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
virtual key with the gateway base URL `http://localhost:8080/v1`. The dashboard
uses the admin login you configured; a provider key, virtual key and admin password
serve different roles. Compatibility is a
[documented Chat Completions subset](docs/reference/compatibility.md), including
provider-specific limits.

**Choose your next step:** [add a provider](docs/how-to/add-a-provider-and-a-model.md),
[set a budget](docs/how-to/issue-keys-and-set-budgets.md), or
[configure routing](docs/how-to/split-traffic-between-models.md).

## See the dashboard

The console brings provider connections, models, application keys and gateway controls
into one workspace. Start with a working provider and a first request, then explore
routing, budgets and caching as your application needs them.

![Pointsman provider console showing sample provider connections](docs/assets/dashboard/providers.jpg)

*Sample-data preview captured from the qualified dashboard source on 28 October 2026.
No live gateway is connected. [Image provenance](docs/assets/dashboard/README.md).*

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
when you have a result worth measuring. Bandit routing is **opt-in for each
model group**. The default is **weighted-random routing**, which distributes
requests according to weights you configure; it does not learn automatically.

### How learning works—and what it needs from you

For a bandit group with the default `balanced` objective, the learning loop
connects a routing decision to what happened afterward:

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

The alternative bandit objective, `cost`, learns from priced provider usage and
completion outcomes in gateway memory. It does not use the Python learner or
quality ratings, and its learned state resets on gateway restart. This also
differs from the static `cost` routing strategy, which selects by declared prices.
See the [routing strategy reference](docs/routing-strategies.md#the-menu) before
choosing an objective.

The feedback you provide determines what the router can learn about quality.
A response that arrives quickly and costs little can still be wrong. Even valid
JSON only proves that the format is valid, not that the extracted values are
correct. **Without quality feedback, learning primarily reflects efficiency and
operational signals.** Pointsman does not independently verify the truth of an
answer. The optional experimental judge produces proxy evidence; it is not a
calibrated truth oracle or a supported quality guarantee. See the
[judge limits](docs/how-to/quality-guarded-routing.md#the-optional-judge-proxy-only).

[Read how the router learns, including its signals and limitations →](docs/explanation/how-the-router-learns.md)

<a id="the-bandit-under-drift"></a>

### The bandit under drift: what it was measured to do

A pre-registered run (15 October 2026, `aqd3a`) sent 67,200 requests through the gateway to four simulated providers
for 70 minutes: healthy, then the cheap preferred provider slowed to 3.5 s, then failed 30% of requests, then
recovered. Three of the providers were qualified for the task; the fourth was the cheapest and fastest but **not
qualified** (it failed the quality evaluation). Every pass criterion was fixed and hashed before the run; all eight
passed.

| Phase | Bandit, inside the qualified set | Always the cheapest qualified model | Static priority, no quality boundary |
|---|---|---|---|
| Healthy | 96% on the cheap provider, p95 1.40 s | 100% on it, p95 1.32 s | the unqualified model, 100% |
| Cheap provider slowed to 3.5 s | **left it within the first minute; 95% on the next provider, p95 2.12 s** | stayed, **p95 4.52 s** | unchanged |
| Cheap provider failing 30% | 98% elsewhere, 35 fallback walks in 4,800 | **747 fallback walks** | unchanged |
| Recovered | **back: 93% (97% in the last 10 minutes)** | 100% | unchanged |
| Requests to the unqualified model | **0** (the providers' own log agrees) | 0 | 16,800 |

The plain bandit over the three qualified providers alone did the same: out within the first minute, 96% back on the recovered
provider by the end. Client errors were zero in every group.

What this does **not** show: the providers were simulated and the quality labels were fixtures, so it says nothing
about any real model's quality or cost; it is one gateway instance; and choosing the bandit inside a quality-qualified
set (`selection: bandit`, below) is part of the experimental, off-by-default quality-guarded routing. The record, with
the pre-registration and its one amendment, is in the adaptive-q1 handoff (`REPORT-BANDIT-HEADLINE.md`).

**Quality first, then learning.** The bandit optimises what it observes - success, latency and cost - and a fast wrong
answer looks good to it. So the quality decision is made separately: you qualify models for a task from a frozen,
labelled evaluation with exact confidence bounds (optionally with a tail-latency gate, `latency.max_ms` or
`latency.ratio_max`), and a profile with `selection: bandit` lets the bandit choose only among the qualified models.
Rewards never qualify a model, and quality evidence never becomes a reward.
See [quality-guarded routing](docs/how-to/quality-guarded-routing.md).

### What the adaptive evaluations have shown so far

Three development experiments, run through Pointsman against real providers in October 2026, compared fixed model
configurations with Claude Haiku 4.5 as the reference. All three used one benchmark, GSM8K math word problems. Each
stopped at a planning gate before calibration, so **none of those three studies reached held-out testing or
established a cost-saving or quality claim.** The later O2 comparison is summarized in the current release status
above; it also established no adaptive advantage.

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
- **Where the saving came from.** A later mixed-task run (math, extraction, code, classification and long documents
  up to 96k tokens, five models) found one cheap model qualifying on every class at about 0.27x the reference's cost:
  on that workload the saving comes from qualification, not from routing. The bandit's measured contribution is the
  drift behaviour above. A real-provider cost-at-equal-quality claim needs its own pre-registered held-out run.

<a id="what-else-does-the-gateway-handle"></a>

## Features

Routing is one part of operating an AI application. Pointsman brings the surrounding
controls together so you can manage access, spending and request behavior in the
same system.

| Capability | What it gives you |
|---|---|
| Provider and model registry | Configure OpenAI, Anthropic, Ollama and OpenAI-compatible provider connections. Register models, prices and capabilities; forwarding support varies by adapter and model. |
| Virtual keys and hierarchical budgets | Give applications their own credentials, restrict model access, and enforce shared limits through organization and team scopes. Revoke a virtual key without replacing a provider key everywhere. |
| Routing and fallback | Choose a model directly or use a named model group. Configure how requests are distributed and which alternatives can be tried when a provider fails. |
| Exact and semantic caching | Reuse eligible repeated requests or sufficiently similar requests. Exact and approximate reuse have different correctness trade-offs; responses stay scoped to their tenant and expose whether the cache served them. |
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

For balanced outcome-learning routing, the policy service updates the routing parameters
in the background, and the gateway uses its local copy to make decisions.
See the [deployment view](docs/architecture-deployment.svg) for services and stores,
the [architecture and design guides](docs/design/README.md) for each stage, or
open the [editable diagrams](docs/diagrams/pointsman.drawio) in draw.io.

<a id="24-hour-soak"></a>

## 24-hour qualification: final candidate

The final measured window ran from **27 October 07:23:14.430 UTC to
28 October 07:23:14.430 UTC**. At an offered load of 50 requests per second,
the single-instance workload completed all **4,320,000 scheduled attempts**,
including intentional cancellations. Completed attempts include those cancellations
and are not a count of successful client responses.
The workload included ordinary and adaptive sync/SSE calls, repeat questions,
35,000-word prompts, slow readers, and both sync and stream cancellation.

| Result | Final 24-hour candidate |
|---|---|
| Frozen acceptance | All 12 adaptive and 14 resource rules passed |
| Accounting | 4,326,001 total rows including setup; zero violations or unexplained outcomes; both counters matched exactly |
| Journal | Maximum recursive occupancy 84, maximum pending 81; fully drained at closeout |
| Gateway resource profile | 2.5 GiB container limit, 640 MiB heap, journal I/O waiting capacity Q=32 |
| Resource result | Peak policy footprint 1,746.5 MiB against 2,048 MiB; zero OOM events or restarts |
| Service latency | Ordinary sync p99 690 ms, cache-hit p99 35 ms, ordinary SSE p99 294 ms; slow-reader p99 6,653 ms against its 10,000 ms bound |
| Cache observation | 29 lookup and 19 async-store 50 ms Redis timeouts; zero dropped-store counter; no accounting or service-bound failure |
| Evidence | All 387 sealed files independently rehashed; all six service log captures covered the run; owned containers stopped |

Latencies include simulated-provider generation time and are not gateway overhead.
The generator shared the VM; CPU affinity does not make shared vCPUs dedicated cores.
This is a fixed-load reliability qualification, not a capacity, real-model quality,
provider-invoice or multi-instance availability result.

The 12-hour prerequisite also passed. The original chain stopped at a fault-checker
path-normalization defect; its failed result remains intact. Preserved fault evidence
was reassessed offline, followed by one separately owner-authorized 12h → 24h
continuation. No stage was retried and no healthy-stage exception was applied.
The older 512 MiB diagnostic remains FAIL; the governing resource policy was frozen
at 640 MiB heap / 2.5 GiB container before launch. No threshold was relaxed.

[Qualification scope, observations and limitations](docs/release-status.md)

## Measured behavior

The **28 October 2026 performance candidate** (`2981c99a`) changes ONNX worker
scheduling and batches durable settlement SQL. Four matched runs retained the same
durable accounting, tokenization, local guardrails, MiniLM weights and CPU limits:
candidate → baseline → baseline → candidate, at 50 requests/sec. Each path had
60 seconds of discarded warmup and 6,000 measured requests per repetition.

These are **total client-observed response latencies** against a zero-delay local
provider. Each cell shows two independent repetitions.

| Path | Baseline p50 (ms) | Candidate p50 (ms) | Baseline p99 (ms) | Candidate p99 (ms) |
|---|---:|---:|---:|---:|
| Direct zero-delay fixture | 1.27 / 1.24 | 1.21 / 1.24 | 2.06 / 2.12 | 2.07 / 1.99 |
| Semantic-cache miss | 50.88 / 51.68 | 46.69 / 46.78 | 63.36 / 64.45 | 57.79 / 59.62 |
| Cache read bypass | 33.31 / 33.89 | 31.63 / 31.90 | 43.97 / 46.11 | 41.38 / 51.58 |
| Exact L1 cache hit | 20.59 / 21.05 | 20.43 / 19.63 | 28.34 / 29.57 | 28.54 / 28.61 |

Semantic-miss medians and p99s improved in both repetitions. Read-bypass medians
improved, but its second candidate p99 increased to **51.58 ms**; tail-latency
improvement is not uniform across paths.

All 96,000 measured requests returned HTTP 200 with no measured timeout, transport
failure, dropped launch or outstanding request. Accounting and journal-drain checks
passed. File/directory fsyncs and database durability settings were retained.

A **29 October storage comparison**, keeping the same optimized runtime in every
run, found no consistent read-bypass p99 improvement from smaller PostgreSQL WAL
segments. No storage-profile change was adopted. The **latest 29 October comparison**
measured candidate `c8de5d86`, which fsyncs the journal directory four times per
request instead of seven and makes each replacement durable before unlinking its
old intent. Read-bypass p99 was lower in both repetitions (37.055 / 37.695 ms
against 41.311 / 40.223 ms), with lower medians on every gateway path. The candidate
also passed the whole-stack SIGKILL crash-resolution drill (45 checks, zero failures);
that process-crash result does not establish power-loss recovery or endurance. The
[latest matched results](docs/performance.md#usage-journal-unit-fusion-comparison)
report all repetitions, rarer tails, CPU and accounting checks.

Read the [stage breakdown, validation and limitations](docs/performance.md#performance-candidate).
**This optimized runtime has not repeated the 12-hour/24-hour qualification.** The
accepted [reliability result](#24-hour-soak) covers the earlier `e71e5da8` runtime.

<a id="known-limits-and-where-each-one-stands"></a>

## Launch scope

Pointsman's initial release focuses on Chat Completions, with access controls,
budgets, caching, observability and opt-in bandit routing. Start with the
[quickstart](docs/tutorial/README.md) and
[supported-provider matrix](docs/reference/compatibility.md). Production adoption
should begin with a staged rollout; the [launch report](docs/launch-status.md)
documents the accepted scope and remaining publication decision.

**Unknown model names fail closed.** In the shipped Compose profiles a `model` that resolves to nothing your key may
use returns `400 model_unresolvable`; a real model outside the key's allowed set is `403 model_not_allowed`. Falling
back to an allowed model instead is an explicit opt-in, disclosed on the response and billed as served
([how-to](docs/how-to/add-a-provider-and-a-model.md)).

The historical September twelve-hour snapshot is preserved in commit
[`cd084707`](https://github.com/srinivas-reddy-gouru/pointsman/commit/cd08470792def595e6d5d9347d6c341aa045fdc2).
Its pass is a release milestone, not an unqualified production-readiness claim.

- The release successor requires the durable v1 settings plus the reviewed
  two-replica renderer and pinned images; the older single-gateway Compose result
  is historical evidence. The quickstart is for evaluation. v1 is the initial supported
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
- The v1 exact-tokenizer profile accepts text, not image inputs. A stream can fail
  after HTTP 200; clients must check its events and successful completion, not just
  the initial status. See [streaming and accounting](docs/reference/compatibility.md#streaming-and-accounting).
- The semantic Redis cache does not support Redis Cluster. Other Redis-backed
  controls have separate cluster support and tests.
- [Live-provider validation](docs/benchmarks-data/2026-09-13-live/README.md) covers
  JSON/SSE, multilingual conversations, tools and selected long contexts. For an operator
  rollout, recovery drills and workload-specific validation remain necessary in that environment.

[Launch status](docs/launch-status.md) · [Known issues](docs/known-issues.md) ·
[Deployment guide](docs/how-to/deploy.md) · [Security posture](docs/security.md)

<a id="where-to-go-next"></a>

## Documentation and contributing

Read the published guides at [pointsman.dev/docs](https://pointsman.dev/docs/).
The website is maintained separately in an owner-controlled private repository.
Product documentation stays here in `docs/`; the website imports a reviewed,
versioned snapshot. See [documentation maintenance](docs/authoring.md).

| You want to… | Start here |
|---|---|
| Make a first request | [Quickstart](docs/tutorial/README.md) |
| Add a provider or configure a budget | [Task guides](docs/how-to/README.md) |
| Look up a setting, header or API behavior | [Reference](docs/reference/README.md) |
| Understand authentication, limits, guardrails, caching and routing | [Architecture and design](docs/design/README.md) |
| Understand scopes, grants, inheritance and authorization defaults | [Policy-based authorization](docs/design/authorization.md) |
| Review qualification and its limits | [Release scope](docs/release-status.md) and [known limitations](docs/limitations.md) |
| Report a bug or contribute | [Contributing](CONTRIBUTING.md) |

Bug reports, reproducible workloads and contributions are welcome. See
[SECURITY.md](SECURITY.md) for private vulnerability reporting and
[the changelog](docs/CHANGELOG.md) for behavior changes. The public documentation
website includes reviewed user guides and architecture; internal execution records
and historical design proposals are excluded from its pages, search and downloads.

Licensed under [Apache 2.0](LICENSE).

## Deployment sizing and current qualification

Use the [qualified configuration profile](docs/reference/qualified-profile.md)
with its documented scope, and the [Capacity Advisor](tools/capacity/README.md)
to inspect configuration and workload assumptions before tuning. The dashboard's
administrator-only **Control > Capacity & tuning** page runs the same read-only
analysis, measured-evidence import and draft rollback export. It does not apply
configuration or run traffic. A separate explicitly invoked Linux recipe supports
bounded simulated-provider checks; see the [tuning workflow](docs/how-to/capacity-tuning.md).

The [19 November qualification record](docs/project/record/qualification-v22q-2026-11-19.md)
records the accepted candidate's 24 hours at 50 RPS against simulated providers.
See [launch status](docs/launch-status.md) for the release successor's pending
checks and [operational limits](docs/reference/operational-limits.md) for the
single-disk failure boundary. Hardware and configuration alone cannot certify a
safe request rate.
