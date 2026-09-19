#!/usr/bin/env bash
# THE RELEASE REHEARSAL'S COMPONENT CHECKS, on the qualification host, from the tree as committed: the gateway's
# hardening profile, the policy service's tests, and the dashboard's typecheck, lint, build and tests. The host has
# Java, Python 3.12 and Docker but neither uv nor Node, so the policy tests run in a venv with pip and the dashboard
# checks run inside a pinned Node container. One status file; exactly one terminal line, last.
#
#   $ROOT/status      progress lines, then  TERMINAL PASS|FAIL <summary>
#   $ROOT/<check>.log each check's output
set -uo pipefail
ROOT="${1:?evidence root}"; TREE="${2:-/srv/pointsman-testing/batch2}"
mkdir -p "$ROOT"; STATUS="$ROOT/status"
stamp() { date -u +%FT%TZ; }
say() { echo "$(stamp) $*" >> "$STATUS"; }
say "REHEARSAL start candidate=$(cat "$TREE/source-commit.txt" 2>/dev/null || echo unrecorded)"
failed=""
check() {   # check <name> <command...>
  say "$1 START"; local t0=$(date +%s); shift 0
  local name="$1"; shift
  if "$@" > "$ROOT/$name.log" 2>&1; then say "$name PASS in $(( $(date +%s) - t0 ))s"; else say "$name FAIL rc=$? in $(( $(date +%s) - t0 ))s (see $name.log)"; failed="$failed $name"; fi
}
check hardening bash -c "set -o pipefail; cd '$TREE/gateway' && ./mvnw -o -Phardening test < /dev/null 2>&1 | tail -40"
# The policy tests run in a python:3.12 container with the WHOLE tree mounted (the parity tests read their fixtures
# from gateway/src/test/resources through the repository root) and the LOCKED dependency set with its dev extras
# (pytest-asyncio; the pinned numpy and mabwiser the parity fixtures were generated against). The first version
# used a host venv (no venv module on the host), then a bare pip install (async tests unsupported, fixtures drift),
# then mounted only the service directory (fixtures missing): every one of those was an environment result.
check policy bash -c "docker run --rm -v '$TREE:/repo' -w /repo/policy-service -e UV_PROJECT_ENVIRONMENT=/tmp/venv python:3.12 bash -c 'set -o pipefail; pip install -q uv > /dev/null 2>&1 && uv sync --frozen --all-groups --all-extras > /dev/null 2>&1 && uv run pytest -q tests 2>&1 | tail -15'"
check dashboard bash -c "set -o pipefail; cd '$TREE/dashboard' && docker run --rm -v \"\$PWD:/app\" -w /app node:22 bash -c 'npm ci --no-audit --no-fund > /dev/null 2>&1 && npx tsc -b && npm run lint && npm run build && npm test -- --run' 2>&1 | tail -30"
if [ -z "$failed" ]; then echo "TERMINAL PASS hardening, policy and dashboard checks passed $(stamp)" >> "$STATUS"; exit 0; fi
echo "TERMINAL FAIL$failed $(stamp)" >> "$STATUS"; exit 1
