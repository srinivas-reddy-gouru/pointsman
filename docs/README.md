# Pointsman documentation

Start with the task you want to complete. These pages describe the current gateway;
[design history and research](project/README.md) are kept separately.

## Evaluate

| Question | Read |
|---|---|
| What is Pointsman? | [Product overview](../README.md) |
| What is ready for the launch? | [Launch status and open work](launch-status.md) |
| What is completed and what should we test next? | [Production-readiness checklist](production-readiness.md) |
| Who runs the remaining tests? | [Current execution plan](project/plans/production-launch-execution-2026-09-20.md) and [operator commands](project/plans/qualification-operator-handoff-2026-09-20.md) |
| Will my client and provider work? | [API compatibility](reference/compatibility.md) |
| What do the performance claims measure? | [Benchmarks and evidence](benchmarks.md) |
| How is it built? | [C4 architecture](explanation/c4-model.md) and [module flows](explanation/modules/README.md) |

## Run and operate

1. [Quickstart](tutorial/README.md): boot the stack, create a key and send a completion.
2. [Add a provider](how-to/add-a-provider-and-a-model.md) and [set budgets](how-to/issue-keys-and-set-budgets.md).
3. [Deploy deliberately](how-to/deploy.md): credentials, persistence, resource sizing and rollout checks.
4. [Diagnose a request](how-to/diagnose-a-request.md) and [operate multiple instances](multi-instance.md).
5. [Upgrade safely](operating-notes.md), checking the [changelog](CHANGELOG.md) and [known issues](known-issues.md).

[All task guides →](how-to/README.md)

## Look up a detail

- [Configuration and defaults](reference/configuration.md)
- [Operational limits, units and saturation behavior](reference/operational-limits.md)
- [Chat Completions compatibility](reference/compatibility.md)
- [Response headers](reference/response-headers.md)
- [Admin API](reference/admin-api.md)

[Reference index →](reference/README.md)

## Understand the system

| Topic | Explanation |
|---|---|
| Routing | [Strategies](routing-strategies.md), [learning loop](explanation/how-the-router-learns.md), [bandit math](explanation/the-bandit.md), [task classification with Jev (opt-in)](how-to/jev-routing.md) |
| Caching | [Semantic cache, context isolation and tradeoffs](semantic-cache.md) |
| Identity | [Auth and tenancy](auth-and-tenancy.md) |
| Governance | [Limits and budgets](gateway-controls.md), [guardrails](guardrails.md) |
| Operations | [Multi-instance behavior](multi-instance.md), [security](security.md) |

[Explanation index →](explanation/README.md)

## Contribute

Read [CONTRIBUTING.md](../CONTRIBUTING.md) for setup and checks. The
[roadmap](ROADMAP.md) describes future work; it is not a capability list.
The [project record](project/README.md) holds proposals, historical benchmarks,
research and maintainer process. Existing subject-page URLs are retained so links
from issues and earlier discussions continue to work.
