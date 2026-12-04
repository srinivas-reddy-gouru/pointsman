# Pointsman roadmap

**Updated: 4 December 2026. Baseline: the v1.0.1 release.**

Pointsman's direction is adaptive model routing that teams can understand, evaluate
and govern. The next work builds on the existing bandit and enforcement mechanisms:
make learning easier to tune, make its results easier to measure, and extend the
deployment and integration options without weakening permissions or accounting.

This page brings the product direction and the current release follow-up together.
The [v1.1 priorities and validation plan](v1.1-plan.md) defines the next release's
reliability work. Broader items below are planned directions, not a promise that
every item will ship in v1.1. Priorities are ordered by dependencies and user need;
there are no committed delivery dates.

## What is available today

| Area | Current baseline |
| --- | --- |
| Adaptive routing | Cost-only and balanced Thompson sampling are stable, opt-in modes. Weighted-random remains the default. Cost-only learning runs inside the gateway; balanced learning uses a separate policy service and gateway-local selection. |
| Learning and feedback | Balanced routing supports outcome reporting, attributable application feedback, seeded priors and a configurable exploration backstop. The learner persists its state; cost-only state is currently process-local and resets on restart. |
| Governance | Virtual keys, model permissions, hierarchical request/token/spend rules and concurrency controls. Applicable permissions and budget checks also constrain fallback attempts. The fixed organization/application/user/key path is the default; stored-tree request-policy composition is opt-in. |
| Accounting | Reservations before provider dispatch, per-attempt usage records, durable settlement and per-replica journals. Counter-loss recovery uses trust fencing and attestation. |
| Serving and operations | The documented Chat Completions API, synchronous and streaming responses, exact and semantic caching, guardrails, an operator dashboard and monitoring. |
| Release and deployment | v1.0.1 adds administration/session, management-access and security improvements. The earlier v1.0.0 two-replica build passed a 24-hour, 50-RPS-total qualification on one host with simulated providers. v1.0.1 is not that byte-identical endurance-tested build. |

LinTS, quality-guarded routing, judges, cascades and Jev are **existing experimental,
opt-in paths**. Their next step is evaluation and qualification, rather than treating
them as features that have not been implemented. Operational success is not an
answer-quality label; savings and quality claims need workload-specific evidence.

See the [release scope](release-status.md), [API compatibility](reference/compatibility.md),
[routing design](design/adaptive-routing.md) and [learning-service design](design/policy-service.md)
for the current contracts.

## Next release: v1.1 reliability and operational confidence

These retain the identifiers and priorities in the existing v1.1 plan. Status is
**Planned** under that plan; this roadmap update does not mark implementation or
validation complete.

| ID | Priority | Planned outcome | Evidence needed to complete it |
| --- | --- | --- | --- |
| V11-01 | P0 | Update or remove dependencies with retained security findings. | Exact-artifact scans, regression checks and fresh-install validation; document any remaining assessment. |
| V11-02 | P0 | Improve cancellation propagation and explain interrupted-stream usage more clearly. | Correlated client/proxy/gateway/provider observations, correct settlement and explicit separation of observed usage from estimates. |
| V11-03 | P1 | Diagnose and reduce semantic-cache timeouts. | Separate embedding, connection, command and host-pressure measurements; controlled comparisons that preserve cache correctness. |
| V11-04 | P1 | Give operators measured capacity and configuration guidance. | Hardware- and workload-specific operating envelopes, queue/resource measurements and validated recommendations. |
| V11-05 | P2 | Qualify availability and recovery across separate hosts. | Declared failure domains, dependency recovery and accounting-preservation tests after the earlier work establishes an operating envelope. |

The [detailed v1.1 plan](v1.1-plan.md) owns acceptance criteria and dependencies.
Multi-host qualification is not the same as active-active multi-region budgets.

## Planned product work: make the bandit easier to use and evaluate

### A bandit tuning playground

Give operators group-level controls for objective, adaptation speed, exploration,
latency target and cost preference. Start with understandable presets, then expose
expert settings within validated ranges. Changes should explain the tradeoff they
make, rather than require users to interpret statistical parameters unaided.

This needs group-specific settings and a reviewed approach to isolating learned
beliefs. Balanced beliefs currently share a tenant/task-based learning context;
changing that partition requires migration and cold-start behavior to be explicit.

**Completion evidence:** configuration ownership is clear, incompatible settings are
rejected, and changing one group's settings does not silently retune another group.

### Workload evaluation and what-if replay

Let teams compare proposed settings against recorded decisions or controlled
evaluation fixtures before applying them to traffic. Compare cost per successful
task, latency, quality-label coverage and adaptation after a change against a static
baseline. Account for sparse feedback and selection bias; historical replay alone
cannot reveal the answer an unselected model would have produced.

**Completion evidence:** reproducible evaluation inputs, declared baselines and
uncertainty, followed by a bounded live validation where appropriate. A favorable
simulation alone will not become a general savings claim.

### More useful learning visibility and continuity

Make snapshot age, prior-versus-learned choices, exploration, feedback coverage and
report delivery/application easier to inspect together. Evaluate persistence for
cost-only learning and a durable feedback outbox for deployments that need stronger
delivery guarantees than the current bounded reporter.

The balanced learner already persists its state. The remaining work is stronger
delivery and operational visibility, plus a shared-state/versioning design before
any learner high-availability claim. Adding workers to the current single-worker
learner is not that design.

### Qualification of advanced routing

Evaluate the existing LinTS, quality-guarded, judge and cascade paths on representative
tasks before considering promotion from experimental status. Include the cost of
judging and verification, the meaning and age of quality evidence, and behavior when
no permitted candidate satisfies the policy.

These extensions must continue to respect model access and spending rules. The
goal is a measured improvement on an identified workload, not a new algorithm label.

## Planned product work: governance across teams

| Direction | Intended improvement | Dependency or acceptance boundary |
| --- | --- | --- |
| Complete the stored-tree transition | Make authored teams, projects and environments the normal request-policy path, then retire the legacy derivation when safe. | Demonstrate model-access and limit agreement, including deep scopes and compatibility/fallback behavior, before changing the default. |
| Scope re-parenting | Move a project or team without rebuilding its configuration. | Invalidate cached ancestry and re-evaluate inherited permissions and budgets without temporarily widening access. |
| Enterprise sign-in | Add OIDC first, then evaluate SAML demand. | Explicit identity mapping, tenant isolation, session/revocation behavior and tested administrative authorization. |
| Audit and export | Expand coverage of denied administrative actions and failed authentication; provide structured export for security tooling. | Define event coverage, redaction, retention and delivery semantics. Review current coverage before implementing each gap. |
| Explain effective policy | Help operators see which inherited rule limits a key or request and what a proposed change would affect. | The explanation must match the live deciding path, including fallback and model-dependent checks. |

The [authorization design](design/authorization.md) explains the current distinction
between administrative grants and request model permissions. The roadmap does not
change those defaults or grant semantics.

## Planned extensions: integrations, cache confidence and operations

| Direction | Why it matters | Current boundary |
| --- | --- | --- |
| Governed embeddings API | Support embedding workloads with the same identity, budget and usage-accounting discipline as chat. | `/v1/embeddings` is not part of the released API contract. Development work is not release support. |
| Native Bedrock and Vertex AI integrations | Cover their authentication and request contracts directly. | Each adapter needs capability, streaming, usage and error-contract validation; an OpenAI-compatible registry entry is a different integration. |
| Stronger semantic-cache verification | Evaluate a cross-encoder verifier and offline grading of sampled hits to measure false matches and threshold drift. | The current lexical verifier remains a heuristic. Grading calls need explicit budgets and accounting. |
| Redis Cluster for semantic L2 | Extend vector-cache deployment options. | Validate vector search and response/metadata operations across shards before removing the current cache-endpoint restriction. Counter-store support is separate. |
| Model-based injection detection | Add an evaluated classifier behind the guardrail interface. | Measure evasion, false positives, latency and failure behavior; no classifier is a universal prompt-injection defense. |
| Coordinated provider health | Evaluate sharing breaker state across replicas and distinguish it from already-shared cooldowns. | Specify propagation, outage and recovery behavior without turning stale health into permanent exclusion. |
| Scalable identity invalidation | Evaluate namespace/epoch invalidation when large-parent fan-out becomes a measured problem. | Preserve revocation and inheritance behavior across replicas. |

## Longer-term exploration

These retain the broader product ideas from the earlier roadmap without assigning
them to a release before their prerequisites are established.

- **Provider intelligence:** aggregate availability and rate-limit observations to
  explain recurring pressure and suggest configuration changes.
- **A tenant operations assistant:** explain a team's spend, routing and cache
  behavior, then propose changes through the existing administrative controls.
  Applying changes would require explicit operator confirmation; the assistant's
  own model calls would use a governed, budgeted identity.
- **Alerts and integrations:** webhook and digest delivery for actionable operational
  findings, building on the existing monitoring rather than duplicating it.
- **Multimodal cache embeddings:** evaluate image, audio and document embeddings,
  then joint representations where there is demand and a supported API/accounting
  contract for the modality.
- **Regional placement and budgets:** evaluate geographic routing, regional budget
  allocation and authority failover with explicit partition behavior. Independent
  regional counters plus a shared settlement ledger do not establish one global
  hard budget.
- **Additional learning models and tenant-specific model variants:** evaluate neural
  approaches or fine-tuned model mappings only where simpler strategies and registry
  configuration are demonstrably insufficient.

## Deliberately demand-driven

An MCP/tool-execution gateway, Responses/audio/batch/rerank endpoints, native Gemini
features beyond the compatible API, and storing encrypted provider credentials in
the database are not current release commitments. Each requires a concrete use
case and a reviewed contract. The released gateway passes supported tool definitions
through; it does not execute tools.

Replacing background HTTP with gRPC is also not a priority without a measured
bottleneck. The ordinary balanced routing decision already stays inside the Java
gateway, so a transport rewrite alone would not remove a synchronous learner call.

## How this roadmap stays current

Work moves through **Planned → In progress → Ready for validation → Validated → Released**.
An experiment or development branch can contain code before a capability is
supported in a release. An item becomes Released only when its artifact, documentation
and validation evidence identify the supported behavior.

This revision replaces the old September/October version schedule. It recognizes
core Thompson routing, durable accounting, recovery fencing and the two-replica
qualification as existing work, and keeps the advanced routing extensions in their
current experimental category. Historical version labels are not future delivery dates.

To influence priority, [open a GitHub issue](https://github.com/srinivas-reddy-gouru/pointsman/issues)
with your workload, the missing capability, the current workaround and a measurable
success condition. Reproducible examples help turn a broad idea into an implementable
and testable change.
