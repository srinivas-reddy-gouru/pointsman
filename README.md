# Pointsman

**Pointsman is a self-hosted AI gateway with built-in adaptive bandit routing.** Its Thompson sampling router learns from request outcomes to adapt model selection within the providers and models you allow, rather than relying only on fixed traffic weights.

Choose **cost-only routing** that learns in the gateway process, or **balanced routing** that uses a separate learner to combine operational signals and eligible feedback. Both core Thompson sampling modes are stable and opt-in. Applications use a unified Chat Completions endpoint, while permissions, budgets, guardrails and durable usage accounting remain in force around every routing decision.

[Website](https://pointsman.dev/) · [Documentation](docs/README.md) · [Architecture](docs/design/README.md) · [Release scope](docs/release-status.md) · [Roadmap](docs/ROADMAP.md)

## Why bandit routing?

A model's advertised token price does not tell you the cost of a completed answer: token usage, prompt-cache discounts and failures can change the result. Fixed weights also need manual adjustment as observed behavior changes. Pointsman's bandit router uses observations from earlier requests to inform later choices, balancing exploration with what it has learned.

| Mode | What it learns from | Where learning runs |
| --- | --- | --- |
| Cost-only Thompson sampling | Priced token usage and operational completion, to estimate cost per completed call | Inside the gateway; no separate learner is required for this mode |
| Balanced Thompson sampling | Cost, latency, completion and eligible feedback for the configured objective | A separate policy service, with asynchronous reporting and gateway-local selection |

The router chooses only among eligible models; it does not bypass access controls or budgets. **Weighted-random remains the default.** Learning does not guarantee better answers or savings on every workload, and operational success is not an answer-quality label. Cost-only learned state resets on gateway restart. Experimental extensions such as LinTS and quality-guarded routing are separate from these stable core modes.

[Enable outcome learning](docs/how-to/turn-on-outcome-learning.md) · [Understand the routing design](docs/design/adaptive-routing.md) · [v1.1 improvement plan](docs/v1.1-plan.md)

## Install and operate

### One-command installation

[Pointsman website](https://pointsman.dev/) · [Installation and recovery guide](https://pointsman.dev/docs/tutorial/) · [Installer reference](scripts/installer/README.md)

Download the guided installer and trusted checksum from the [v1.0.1 release](https://github.com/srinivas-reddy-gouru/pointsman/releases/tag/v1.0.1), or follow the installation guide at [pointsman.dev](https://pointsman.dev/docs/tutorial/). The runtime packages are public and do not require a registry login. A source checkout is not required. The one command below runs after verified extraction; it is not a `curl | sh` endpoint.

On a Linux amd64 host with x86-64-v2 support, install Docker Engine, Compose 2.24+, buildx and Python 3.9+. The installer checks for 16 GiB available RAM and 30 GiB free on the Docker and installation filesystems, including after image downloads. Allow extra space for downloads and retained data; these guards are not measured minimum hardware requirements.

From the extracted, verified installer package:

```bash
sha256sum -c SHA256SUMS
./pointsman doctor
./pointsman install
```

The wizard generates internal secrets once, starts the pinned two-replica stack and waits for `GATEWAY_READY`. It does not make provider calls. API port 8080 and dashboard port 3001 bind to loopback. For a remote host, use the SSH tunnel in the [installer guide](scripts/installer/README.md); keep databases and Redis private.

Open `http://localhost:3001`, use `./pointsman credentials` in an interactive terminal to view your admin login, then follow **Connect → Get started → First application request**. Register a provider, verified model/tokenizer/pricing metadata and a restricted virtual key. Readiness is not model setup. Selecting the `test` key environment does not make real-provider calls free. If you skip provider credentials, adding them later requires a reviewed configuration update; the installer does not yet manage credential rotation.

### Restart without losing the installation

Keep the package, private `pointsman-data/` directory, generated secrets and persistent Docker volumes. Each replica has its own durable journal. Pause new requests and drain active streams before maintenance. Run from the same package directory (or pass the same absolute `--directory`):

```bash
./pointsman status
./pointsman logs
./pointsman stop
./pointsman start
./pointsman status
```

`stop` preserves data. `start` reuses the same secrets, image pins and volumes. Use `./pointsman resume` after correcting an interrupted startup; repeating `install` only reports the existing installation. Logs redact known installation secrets, but still require review before sharing.

**Check budget trust before reopening traffic.** A counter-store restart can produce `503 budget_recovering` even when services are ready. Preserve the stores and journals, inspect the root-admin trust inventory and evidence, and follow the [manual budget recovery procedure](docs/operating-notes.md#recovering-budget-trust-after-counter-store-loss). Verify `TRUSTED` / `ACTIVE` on both replicas. The installer never attests balances automatically. Do not set balances to zero, regenerate the pepper, delete volumes, or disable durable accounting to clear a refusal. Database restoration requires its own declared recovery boundary and review.

The [complete installer reference](scripts/installer/README.md) covers prerequisites, provider setup, interrupted installs and recovery. Two replicas on one host do not provide host-level high availability.

## What is included

- Built-in cost-only and balanced Thompson bandit routing, provider abstraction and explicit routing policies.
- Virtual keys, organization permissions, rate limits and budget controls.
- Durable accounting, per-replica usage journals and explicit recovery procedures.
- Streaming responses, cancellation accounting, exact and semantic caching.
- An administration dashboard, deployment proxy and observability integrations.

The tested v1 topology has two gateway replicas behind the release proxy on one host. Read the [supported topology](docs/supported-topology.md), [limitations](docs/limitations.md), and [cancellation and billing behavior](docs/cancellation-and-billing.md). Qualification against simulated providers does not establish maximum throughput or multi-host availability.

## Develop and contribute

Product code lives in `gateway/` (Java), `policy-service/` (Python) and `dashboard/` (TypeScript). Tests and build manifests remain beside the code. See [CONTRIBUTING.md](CONTRIBUTING.md) for setup, validation and pull requests, and [SECURITY.md](SECURITY.md) for vulnerability reports.

## History and release provenance

This repository preserves the product's development chronology. Private website implementation and internal working records have been removed from historical revisions. The cleaned history has new commit identities; it is not a claim that the published images were built from these rewritten hashes. See [source provenance](SOURCE-PROVENANCE.md) for the release mapping and unchanged runtime verification.

## License

Pointsman is licensed under [Apache License 2.0](LICENSE). Distributed third-party components retain their own licences and [notices](docs/third-party-notices.md).
