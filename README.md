# Pointsman

**An open-source AI gateway with outcome-learning routing.**

Route Chat Completions through one API, keep provider credentials behind virtual keys,
and control spending, caching and guardrails in one place. Built with Java 21 and
Spring Boot. Apache 2.0 licensed. Preparing the v1.0 Chat Completions release;
see [release qualification status](docs/launch-status.md) for completed and remaining gates.
v1 qualification is in progress; the measurements below are historical and profile-specific.
Adaptive routing is opt-in per model group; the shipped default strategy is weighted-random.

[Quickstart](docs/tutorial/README.md) · [Documentation](docs/README.md) ·
[API compatibility](docs/reference/compatibility.md) · [Benchmarks](docs/benchmarks.md) ·
[Roadmap](docs/ROADMAP.md)

<a id="what-it-is"></a>
<a id="what-it-optimises-exactly"></a>

## Why Pointsman?

A cheaper model can be the right model for a particular task. Pointsman lets you
route using feedback from your own workload: whether an extraction parsed, an
answer passed a check, or a caller found a response useful.

The gateway makes routing decisions locally. A separate Python policy service learns
from outcomes and publishes parameters in the background; there is no learner HTTP
call on the request path. Without quality feedback, the reward primarily reflects
efficiency and operational outcomes. It cannot tell whether a plausible answer is
correct. A model-based quality judge is planned, not shipped.

Start with a fixed model or a routing strategy. Add outcome learning when you have a
signal worth learning from. [How the router learns →](docs/explanation/how-the-router-learns.md)

| Capability | What it gives you |
|---|---|
| Virtual keys and budgets | Application credentials you can revoke independently, with access rules and atomic limit reservations. |
| Routing and fallback | Model groups, configurable strategies and provider fallback behind a stable API. |
| Exact and semantic caching | Tenant-scoped reuse, with explicit cache status and conservative conversation-context defaults. |
| Guardrails | Input and output rules with monitor/enforce modes and documented failure behavior. |
| Usage and observability | A usage ledger, metrics and response headers explaining what served each request. |
| Dashboard | A React control plane for providers, keys, budgets, routing and request inspection. |

<a id="five-minutes"></a>
<a id="the-dashboard"></a>

## Try it locally

You need Docker with Compose v2, `curl`, `jq`, and an OpenAI API key for the first
real completion. The Compose file uses optional `env_file` support (Compose 2.24+).

```bash
git clone https://github.com/srinivas-reddy-gouru/pointsman.git
cd pointsman
cp docker/.env.example docker/.env
```

Follow the [quickstart](docs/tutorial/README.md) to set the required credentials,
start the stack, mint a virtual key and send your first request. It includes the
unused-provider placeholder required by the current bootstrap, readiness checks,
and troubleshooting. The first build/model download can take several minutes.

Once you have issued a virtual key as `KEY`:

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

<a id="what-happened-to-that-request"></a>

## How a request moves through Pointsman

![Eight stages inside Pointsman, with a cache-hit bypass and background learning](docs/architecture.svg)

The gateway authenticates the caller, resolves access and models, reserves limits,
checks input and consults the cache. A miss reaches local routing and a provider
adapter. Response handling and settlement depend on whether the response is JSON,
a guarded SSE replay or a live stream. A cache hit still passes gateway controls.

The policy service learns in the background; model selection uses a local snapshot.
See the [deployment view](docs/architecture-deployment.svg) for services and stores,
the [architecture guide](docs/explanation/c4-model.md) for source-linked details, or
open the [editable diagrams](docs/diagrams/pointsman.drawio) in draw.io.

## Measured behavior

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

Pointsman's initial release focuses on Chat Completions, with adaptive routing,
access controls, budgets, caching and observability. Start with the
[quickstart](docs/tutorial/README.md) and
[supported-provider matrix](docs/reference/compatibility.md). Production adoption
should begin with a staged rollout; the [launch report](docs/launch-status.md)
documents tested workloads and outstanding validation.

- Chat Completions, model listing and feedback are the launch API surface. There is
  no Responses API, embeddings API, audio API, batch API or MCP gateway.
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
