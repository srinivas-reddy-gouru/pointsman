#!/usr/bin/env bash
# Check and unit-test the Prometheus alert rules with promtool, run from the pinned Prometheus image
# so no host install is needed. Exit status is the verdict. Usage: scripts/alert-rules-test.sh
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
IMAGE="${PROMTOOL_IMAGE:-prom/prometheus:latest}"
"$ROOT/scripts/render-alert-rules.sh" --check
docker run --rm -v "$ROOT/docker/grafana:/rules:ro" --entrypoint promtool "$IMAGE" check rules /rules/alert-rules.yml
docker run --rm -v "$ROOT/docker/grafana:/rules:ro" -w /rules --entrypoint promtool "$IMAGE" test rules /rules/alert-rules.test.yml
