# Pointsman documentation

Pointsman sits between your application and the AI models it calls. It gives you
one place to manage provider connections, application access, spending and routing.
These guides take you from your first request to configuring and operating the
gateway for your own workload.

[Get started](tutorial/README.md) · [Providers](#providers-and-models) ·
[Routing](#routing) · [Keys and budgets](#keys-and-budgets) ·
[Deployment](#deployment-and-operations) · [API reference](#api-and-configuration-reference)

## Architecture and design

Read the [system architecture and request lifecycle](design/README.md), then the
[authentication](design/authentication.md), [policy-based authorization](design/authorization.md),
[rate limiting and budgets](design/rate-limiting.md),
[guardrails](design/guardrails.md), [cache](design/cache.md),
[adaptive routing](design/adaptive-routing.md) and [policy service](design/policy-service.md)
designs. Each explains state ownership, failure behavior and tradeoffs with diagrams.

## Getting started

If this is your first time using an AI gateway, begin with the
[product overview](../README.md#what-is-pointsman). You do not need to configure
adaptive routing to make your first request.

| Step | What you will do |
|---|---|
| **1. Run Pointsman** | Follow the [quickstart](tutorial/README.md) to configure credentials, start the local stack and check that it is ready. |
| **2. Make your first request** | The same walkthrough creates a virtual key and sends a Chat Completions request through the gateway. |
| **3. Check your application's needs** | Read [API compatibility](reference/compatibility.md) for supported request fields, streaming behavior and provider differences. |
| **4. Add your own controls** | Choose the guides below for providers, routing, budgets and guardrails. |

The local walkthrough is for evaluation. Use the deployment guide before exposing
the gateway to other users. Pointsman's v1.0 qualification is complete for the
documented single-instance Chat Completions profile; publication is pending.
[Release status](launch-status.md) records the accepted evidence and limits. For a
first evaluation without provider credentials or charges, use the
[mock-provider walkthrough](tutorial/mock-provider.md).

## Providers and models

A **provider** is the service Pointsman calls to run a model. A **model** is an
entry you make available to applications, with its provider connection and
capabilities. Start with one working provider, then add more as your use case grows.

- [Add a provider and model](how-to/add-a-provider-and-a-model.md): register the connection, test it and make it available.
- [Add or rotate a provider credential](how-to/add-a-second-provider-key.md): manage multiple upstream keys and verify which credential served a request.
- [Check adapter capabilities](explanation/modules/providers.md#request-controls-by-adapter): understand which controls each adapter forwards.
- [Review API compatibility](reference/compatibility.md): check the gateway contract as well as the upstream model's support.

## Routing

Routing chooses which eligible model serves a request. You can call a specific
model, distribute traffic across a group, or opt into a strategy that uses learned
outcomes or task classification. The default group strategy is weighted-random;
learning is not enabled automatically.

| You want to… | Guide |
|---|---|
| Split traffic or gradually introduce a model | [Configure traffic weights](how-to/split-traffic-between-models.md) |
| Choose a strategy and understand fallback | [Routing strategies](routing-strategies.md) |
| Use feedback to improve future model choices | [Enable outcome learning](how-to/turn-on-outcome-learning.md) |
| Understand what feedback can teach the router | [How the router learns](explanation/how-the-router-learns.md) |
| Classify a task before choosing from ranked models | [Opt-in Jev routing](how-to/jev-routing.md), including data-export consent, bounds and evaluation |

## Keys and budgets

An application's **virtual key** is issued by Pointsman. It is separate from the
provider API key and can carry access restrictions and spending limits. Configure
these controls around the applications and teams that use the gateway.

- [Issue keys and set budgets](how-to/issue-keys-and-set-budgets.md).
- [Build a team hierarchy](how-to/build-a-team-hierarchy.md).
- [Understand authentication and tenancy](auth-and-tenancy.md).
- [Understand limits, reservations and refusal behavior](gateway-controls.md).

## Caching and guardrails

Caching can reuse eligible responses to avoid another provider call. Guardrails
apply configured checks to request or response content. Both need settings that
match your application's tolerance for reuse and refusals.

- [Tune the semantic cache](how-to/tune-the-semantic-cache.md) and understand [context isolation and trade-offs](semantic-cache.md).
- [Write and enforce a guardrail](how-to/write-and-enforce-a-guardrail.md), starting in monitor mode.
- [Look up guardrail behavior](guardrails.md), including supported rules and failure handling.

## Dashboard and request troubleshooting

Start with the [illustrated dashboard tour](tutorial/dashboard.md): connect a provider,
create a routing group, understand Studio and Canvas, and investigate a request.
The screenshots show sample data from the real interface in demo mode.

The dashboard brings provider, key, budget and routing workflows together with
request inspection. It can also help prepare file-based configuration changes;
exporting a configuration does not deploy it.

- [Open the dashboard through the quickstart](tutorial/README.md).
- [Investigate a request](how-to/diagnose-a-request.md) using recorded usage and request identifiers.
- [Read response headers](reference/response-headers.md) to understand routing and cache behavior.
- [Inspect the admin API](reference/admin-api.md) when automating an operator workflow.

<a id="run-and-operate"></a>

## Deployment and operations

Moving from a local trial to a shared gateway involves persistent state, secret
management, resource limits and recovery procedures. Work through these guides
before a rollout.

| Task | Guide |
|---|---|
| Prepare a deployment | [Deployment guide](how-to/deploy.md) |
| Understand multiple gateway instances | [Multi-instance operation](multi-instance.md) |
| Plan upgrades and recovery | [Operating notes](operating-notes.md) and [changelog](CHANGELOG.md) |
| Review trust boundaries | [Security posture](security.md) |
| Investigate a known limitation | [Known issues](known-issues.md) |

<a id="look-up-a-detail"></a>

## API and configuration reference

Use reference pages when you already know the setting or endpoint you need.
For a walkthrough, choose a task guide above.

- [Application API](reference/client-api.md): authentication, complete request examples, streaming, model discovery, feedback and errors.
- [Chat Completions compatibility](reference/compatibility.md).
- [Configuration guide](how-to/configure-pointsman.md): where settings live, when changes activate and how to verify them.
- [Configuration keys and defaults](reference/configuration.md).
- [Operational limits, units and saturation behavior](reference/operational-limits.md).
- [Response headers](reference/response-headers.md).
- [Admin API](reference/admin-api.md).

[All reference pages →](reference/README.md) · [All task guides →](how-to/README.md)

<a id="understand-the-system"></a>

## Architecture and deeper explanations

Start with the [request-flow diagram](architecture.svg) to see how a request moves
through the gateway. The [deployment diagram](architecture-deployment.svg) shows
the services and stores around it.

- [Architecture guide](explanation/c4-model.md) and [module flows](explanation/modules/README.md).
- [Learning loop](explanation/how-the-router-learns.md) and [routing mathematics](explanation/the-bandit.md).
- [Authentication and tenancy](auth-and-tenancy.md), [semantic caching](semantic-cache.md) and [gateway controls](gateway-controls.md).

[All explanations →](explanation/README.md)

## Evaluate

These pages explain the evidence behind the release and performance claims.
Each result applies to the revision, workload and configuration named in its report.

| Question | Read |
|---|---|
| What is qualified, and what is excluded? | [Launch status](launch-status.md), [final qualification record](project/record/qualification-final-2026-10-28.md) and [historical readiness checklist](production-readiness.md) |
| What do the performance numbers measure? | [Latency and stage breakdown](performance.md), plus [historical benchmark records](benchmarks.md) |
| What is planned for future versions? | [Roadmap](ROADMAP.md) |
| Where are the maintainer checks and historical plans? | [Estate gate](project/process/estate-gate.md), [final qualification record](project/record/qualification-final-2026-10-28.md) and the dated [September execution plan](project/plans/production-launch-execution-2026-09-20.md). |

## Contribute

Read [CONTRIBUTING.md](../CONTRIBUTING.md) for development setup and checks.
[SECURITY.md](../SECURITY.md) explains how to report a vulnerability privately.
Design proposals, historical research and maintainer process live in the
[project record](project/README.md).

Existing guide paths are preserved so links from issues and earlier discussions
continue to work.

[Documentation authoring and website publishing](authoring.md)

New to the console? Follow the [three dashboard setup recipes](tutorial/dashboard.md#choose-a-setup-recipe) for an explicit first request, shared-budget constraints and a considered routing draft.

## Hardware and workload tuning

Use the [capacity and tuning workflow](how-to/capacity-tuning.md) to inspect actual
allocation, compare paired measurements and prepare reversible configuration
changes. Short calibration results are not endurance or maximum-capacity claims.
