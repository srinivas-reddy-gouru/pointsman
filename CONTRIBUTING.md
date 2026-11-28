# Contributing to Pointsman

Bug reports, documentation improvements, reproducible workloads and code
contributions are welcome. Pointsman v1 is released and actively developed.

## Start here

- [Quickstart](docs/tutorial/README.md) for a running gateway and first request.
- Architecture and module flows to find the relevant code.
- [Release scope](docs/release-status.md), [known issues](docs/known-issues.md) and the [v1.1 plan](docs/v1.1-plan.md) before starting a larger change.
- [Security policy](SECURITY.md) for private vulnerability reports; do not include credentials in public issues.

For a bug, include the commit, sanitized configuration, request/response, expected
behavior, and whether it reproduces with a stub. Include a request ID and relevant
logs with tokens, prompts and credentials removed. For a feature, explain the
workload and the API/operational tradeoff.

## Development setup

Use Java 21, Docker, Python 3.12+ with `uv`, and Node 22 with npm (the dashboard image
uses Node 22). The gateway uses its Maven wrapper. The policy service and dashboard
have independent dependency manifests. See service READMEs
for native service startup and port assignments; the [quickstart](docs/tutorial/README.md)
is the canonical Compose setup.

Run commands from the indicated directory:

```bash
# gateway/
./mvnw --no-transfer-progress test -Dtest=YourChangedTest

# policy-service/
uv sync --all-extras
uv run ruff check .
uv run mypy policy_service/
uv run pytest tests/ -v

# dashboard/
npm ci
npm run type-check
npm run lint
npm test
npm run build
```

Use the repository's CI workflow to choose
validation for a change. `scripts/estate.sh` runs the full gateway estate from the
repository root on a quiet host with working Docker. Hardening and Redis Cluster
are separate profiles; the cluster suite requires Linux networking. A changed skip
count needs explanation, not a green-build assumption. The standalone
[load-test harness](load-test/README.md) is separate from the gateway suite.

## Pull requests

Keep each PR focused. Explain the user-visible problem, resulting behavior and
validation. Include regression coverage for behavior changes and update affected
documentation. Java follows the existing Spring conventions without Lombok; Python
uses Ruff/mypy; TypeScript is strict. Match the repository's descriptive commit
style and keep secrets, generated runtime logs and build outputs out of commits.

Keep customer documentation in `docs/` and synchronize generated references with their sources. Keep private investigation notes and operational evidence outside this repository. The
[documentation map](docs/README.md) should lead a new reader to each new user guide.
