<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="dashboard/public/brand/pointsman-mark-dark.svg">
    <img src="dashboard/public/brand/pointsman-mark.svg" alt="Pointsman branching-route logo" width="88" height="88">
  </picture>
</p>

# Pointsman

**An open-source AI gateway whose router learns from results: a Thompson-sampling bandit that shifts traffic away from a
degrading provider and back when it recovers, inside the set of models you allow. In one pre-registered run against
simulated providers it left a slowed provider within the first minute ([the bandit under drift](#the-bandit-under-drift)).**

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
from your own workload. Its **bandit router** samples every routing decision locally
from posteriors learned in the background from how earlier requests turned out -
success, latency, cost and any feedback you send - so it shifts traffic when a
provider slows down or starts failing, and comes back when it recovers. The sections
below explain what it learns, [what it has been measured to do](#the-bandit-under-drift)
and where you remain in control.

Built with **Java 21 and Spring Boot**, with a Python service for background
learning and a React dashboard. Licensed under **Apache 2.0**.

**Release status — 17 October 2026:** v1.0 is **not yet released**. Its scope is the tested Chat Completions subset,
deployed with the tested v1 Compose profile; the quickstart below is for evaluation. Routing defaults to
weighted-random; **bandit routing is opt-in per model group** (`strategy: bandit`). Three builds matter here, and
evidence belongs to the one it was gathered on:

- **The previously qualified build** - source `efbfc9ca`, gateway image `9b09bbcf`, learner image `c32582a3`. Its test
  suites, a fresh installation with migration-failure and backup-restore rehearsals, small live provider checks, a
  restore at representative data volume and a staged-rollout rehearsal passed. Its full endurance chain passed on
  12-14 October 2026: preflight, slow-disk fault, 12 hours and 24 hours, with 4,320,000 requests in the measured day
  and zero errors ([24-hour soak](#24-hour-soak)). The three long-run requirements that chain did not exercise (the
  cache guard at its cap, traffic resuming after idle, an allocator trim probe) passed the supplementary two-hour run
  `cqc-s120` on 15 October, on the same image. Its release register has 123 cases and none open.
- **The candidate on this branch** (`bandit/headline`) - newer than that build: the bandit's every-arm forgetting and
  change-point detection, the bandit `objective` (`balanced` or `cost`), the omitted-model setting, per-key and tenant
  default models, learning from direct requests, and the dashboard for them, plus the repairs of the 17 October
  review. It passes its source test suites. It has **not** run the endurance chain, and its installation, upgrade,
  restore and permission checks are being repeated on its own images. The bandit's drift run (`aqd3a`) was made on
  this branch, not on the qualified image.
- **The release artifact** - not yet frozen. It will be this candidate's images once those checks and the endurance
  chain pass on them; until then, nothing above is a claim about it.

No real-provider cost or quality benefit is claimed for bandit routing, and the LinTS contextual variant and
quality-guarded routing stay experimental. See [release status](docs/launch-status.md).

**Twelve-hour qualification — 30 September 2026:** the v1.0 Chat Completions candidate
passed its twelve-hour qualification at 50 requests per second: 2.16 million
measured attempts completed, accounting reconciled, and every resource and service
check passed. This includes intentional cancellation scenarios, not just successful
responses. The [qualification record](docs/project/record/qualification-12h-2026-09-30.md)
identifies the exact tested snapshot and configuration. Main also includes newer
dashboard and admin work; the combined revision still needs integration verification.
It is superseded by the [24-hour soak](#24-hour-soak) on the image `9b09bbcf` (14 October). See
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
when you have a result worth measuring. Bandit routing is **opt-in for each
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

<a id="24-hour-soak"></a>

## 24-hour soak: a production-shaped day

<p align="center">
  <img alt="24-hour soak: accepted" src="https://img.shields.io/badge/24--hour_soak-ACCEPTED-2ea44f">
  <img alt="Requests in the measured day: 4,320,000" src="https://img.shields.io/badge/requests_in_24_h-4%2C320%2C000-1f6feb">
  <img alt="Errors in the measured window: 0" src="https://img.shields.io/badge/errors_in_window-0-2ea44f">
  <img alt="Out-of-memory kills: 0" src="https://img.shields.io/badge/OOM_kills-0-2ea44f">
  <img alt="Journal write failures: 0" src="https://img.shields.io/badge/journal_failures-0-2ea44f">
  <img alt="Unreconciled requests: 0" src="https://img.shields.io/badge/unreconciled_requests-0-2ea44f">
  <img alt="Provider spend: 0 dollars, fake providers" src="https://img.shields.io/badge/provider_spend-%240_(fake_providers)-6e7781">
</p>

On 12-14 October 2026 the previously qualified build (gateway image `9b09bbcf`, source `efbfc9ca`) ran a four-stage
endurance chain on one machine. The candidate on this branch is newer and has not run it yet
([release status](#what-it-is)):
- a preflight;
- a slow-disk fault;
- 12 hours;
- 24 hours.

Every stage was **accepted** by rules frozen before the first request was sent. No stage was retried, and no threshold was changed
after launch. The workload has the shape of a production day: steady traffic, streaming, users who disconnect, slow readers,
very large prompts, repeat questions and a midnight crossing. The providers are **simulated** (WireMock), so this measures the
gateway, not any model vendor.

```mermaid
gantt
    title Endurance chain, 12-14 October 2026 (UTC)
    dateFormat YYYY-MM-DD HH:mm
    axisFormat %d %b %H:%M
    section Accepted
    Preflight 30 min           :done, pf, 2026-10-12 20:18, 2026-10-12 20:59
    Slow-disk fault 60 min     :done, ft, 2026-10-12 21:01, 2026-10-12 22:15
    12-hour soak               :done, h12, 2026-10-12 22:17, 2026-10-13 10:41
    24-hour soak               :done, h24, 2026-10-13 10:57, 2026-10-14 11:40
```

### What the day looked like

Requests were sent at a constant 50 per second, after a 2-minute warm-up. The 24-hour measured window ran from 2026-10-13 11:00:41
to 2026-10-14 11:00:41 UTC and contains exactly 4,320,000 requests, split by design:

```mermaid
pie showData
    title 24-hour traffic mix (4,320,000 requests)
    "Synchronous chat" : 1944000
    "Streaming (SSE)" : 864000
    "Repeat question, cache hit" : 648000
    "Very large prompt, 35,000 words" : 216000
    "Slow reader, streaming" : 216000
    "Stream cancelled by the client" : 216000
    "Sync request cancelled by the client" : 216000
```

| Real-world situation | How the soak reproduced it | Requests (24 h) | Outcome |
|---|---|---:|---|
| Ordinary chat calls | synchronous requests | 1,944,000 | all 200; p50 301 ms, p99 685 ms |
| Token streaming to a UI | SSE streams | 864,000 | all 200; p50 279 ms, p99 292 ms |
| Users asking the same thing again | answered from the gateway cache (L1) | 648,000 | all `HIT-L1`; p50 **21 ms**, p99 33 ms |
| Pasting a whole document | 35,000-word prompts through the bounded token counter | 216,000 | all 200; p50 359 ms, p99 742 ms |
| A phone on a weak connection | stream reader pausing 500 ms between chunks | 216,000 | all 200, every stream finished (p50 6.64 s by design) |
| Closing the tab mid-answer | stream cancelled after it started | 216,000 | every one settled; 0 stream-settlement failures |
| Client timeout or retry | sync request aborted at ~100 ms | 216,000 | 215,996 aborted cleanly (max 111 ms); 4 completed first |
| Crossing midnight | UTC midnight is inside the window | - | accounting reconciled across it |

Latencies are end-to-end as the client saw them, including the simulated provider's generation time, so they are not
gateway overhead. Gateway-added latency is measured separately under [Measured behavior](#measured-behavior).

### Every stage, every number

| | Preflight | Slow-disk fault | 12 hours | **24 hours** |
|---|---:|---:|---:|---:|
| Measured window | 30 min | 60 min | 12 h | **24 h** |
| Requests in window | 90,000 | 60-min fault protocol | 2,160,000 | **4,320,000** |
| Completed responses | 85,500 | - | 2,052,001 | **4,104,004** |
| Client-cancelled (by design) | 4,500 | - | 107,999 | **215,996** |
| Errors in window | 0 | refusals only, see below | 0 | **0** |
| Requests not reconciled with the gateway's own record | 0 | 0 | 0 | **0** |
| Usage-journal deliveries | 166,506 | - | 3,996,301 | **7,992,593** |
| Journal write failures | 0 | - | 0 | **0** |
| Peak journal backlog (records pending) | 74 | - | 81 | **97** |
| Journal backlog when traffic stopped | 0 | 0 | 0 | **0** |
| Cache hits / misses | 13,497 / 76,483 | - | 323,996 / 1,835,976 | **647,998 / 3,671,988** |
| Peak container memory (limit 2,684,354,560 B) | 2.28 GB | 2.29 GB | 2.26 GB | **2.24 GB** |
| Out-of-memory events | 0 | 0 | 0 | **0** |
| Acceptance gates passed | 13 / 13 | fault rules | 13 / 13 | **13 / 13** |
| Verdict | ACCEPTED | FAULT ACCEPTED | ACCEPTED | **ACCEPTED** |

Memory did not creep upward over the 24 hours: its peak was lower than in the 30-minute preflight. When traffic stopped:
- in-flight requests went from 8 at first traffic to 0 at idle;
- open files went from 193 to 155;
- live threads ended at 82, against 77 at first traffic.

Each stage also had a few `503 budget_recovering` responses during warm-up, before its measured window opened (11 in the
24-hour run). These came while the freshly started gateway confirmed its budget state; they are counted, not hidden.

### When the disk stalls

The fault stage put the usage journal on a device-mapper disk and slowed every write and flush on it by 50 ms for a full minute.
This was in the middle of a 60-minute run under the same 50-requests-per-second load. The gateway **failed closed and honestly**:
- **2,704 requests** were refused while the journal could not keep up, each with a gateway request id;
- **0** of the refused requests reached a provider, and **0** were billed;
- all **5,408** budget reservations they held were released, unsettled;
- the run's own reconciliation found 0 violations, 0 unknown attempts, and 0 journal records pending at the end;
- threads grew by 4, open files by 40 and carrier threads peaked at 22, against frozen bounds of 64 each.

The general integrity check reported the expected refusals as a capture failure. The fault rules, frozen before the run, accept
exactly that one difference when every refusal is proven clean, and it was.

### The setup

| | |
|---|---|
| Machine | one Hetzner cloud VM: 16 vCPU AMD EPYC (Genoa), 30 GiB RAM |
| On the same machine | gateway, learner, Postgres 16, Redis Stack, Redis counter store, WireMock providers, Prometheus, Grafana, dashboard, load generator |
| Gateway limits | 8 vCPUs (pinned), container memory 2.5 GiB, Java heap max 640 MiB |
| Profile | the v1 release profile: virtual-key auth, budgets, the usage journal (admission queue 32, IO concurrency 16) and the MiniLM semantic cache (L2 in Redis, 1-hour TTL) |
| Candidate | `843125d3` (runtime source `efbfc9ca`), gateway image `sha256:9b09bbcf...`, learner image `sha256:c32582a3...` |
| Rules | 13 acceptance gates and 14 resource and service rules, hashed into a freeze before launch and re-verified before every stage |

### What this does and does not show

It shows that one gateway instance, carrying a production-shaped mix at a steady 50 requests per second, ran for a full day:
- with zero errors;
- with every request accounted for;
- with memory flat;
- with the journal drained;
- refusing cleanly, rather than losing or double-charging, when its disk stalled.

It does **not** show:
- real-provider latency, errors or cost (the providers were simulated);
- throughput above 50 requests per second, or more than one gateway instance;
- any cost or quality benefit of adaptive routing (see [what the adaptive evaluations have shown](#what-the-adaptive-evaluations-have-shown-so-far)).

Three long-run release requirements were not exercised by this chain; a supplementary two-hour run (15 October,
`cqc-s120`) then passed all three:
- the cache write guard closing and reopening at its cap;
- traffic resuming after idle;
- an allocator trim probe.

The signed receipts and raw evidence are retained on the qualification host.

## Measured behavior

The latest sustained result is the [24-hour soak](#24-hour-soak) above, on the current
candidate. Before it came the
[accepted twelve-hour qualification](docs/project/record/qualification-12h-2026-09-30.md).
Both measure reliability under a controlled workload; neither is a maximum-throughput
result or a live-provider invoice audit. The latency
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
budgets, caching, observability and opt-in bandit routing. Start with the
[quickstart](docs/tutorial/README.md) and
[supported-provider matrix](docs/reference/compatibility.md). Production adoption
should begin with a staged rollout; the [launch report](docs/launch-status.md)
documents tested workloads and outstanding validation.

**Unknown model names fail closed.** In the shipped Compose profiles a `model` that resolves to nothing your key may
use returns `400 model_unresolvable`; a real model outside the key's allowed set is `403 model_not_allowed`. Falling
back to an allowed model instead is an explicit opt-in, disclosed on the response and billed as served
([how-to](docs/how-to/add-a-provider-and-a-model.md)).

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
