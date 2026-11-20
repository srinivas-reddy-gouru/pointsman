#!/usr/bin/env bash
# Render the policy-driven alert groups in docker/grafana/alert-rules.yml from docker/grafana/alert-policy.env.
#
# The policy file is the one place the durations, windows, volumes and ratios live; this script substitutes
# them into each template and replaces the block between that template's markers:
#   alert-rules.gateway.tmpl.yml -> gateway-availability-rules markers (GatewayTargetDown, GatewayTargetAbsent)
#   alert-rules.jev.tmpl.yml     -> jev-rules markers (the jev-classifier group)
#   alert-rules.memory.tmpl.yml  -> gateway-memory-rules markers (GatewayMemoryPressure, GatewayMemoryUnobservable)
# Run it after editing the policy, then redeploy Prometheus. JevAlertRulesRenderedTest fails a build whose
# committed blocks were not rendered from the committed policy; scripts/alert-rules-test.sh runs promtool's
# unit tests against the result. Usage: scripts/render-alert-rules.sh [--check]   (--check: exit 1 if stale)
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
python3 - "$ROOT" "${1:-}" <<'PY'
import re, sys
root, mode = sys.argv[1], sys.argv[2]
policy_path = f"{root}/docker/grafana/alert-policy.env"
rules_path = f"{root}/docker/grafana/alert-rules.yml"
MARK = " (rendered from alert-policy.env by scripts/render-alert-rules.sh; do not edit by hand)"
# (template, begin marker, end marker), in file order; a block whose markers are absent is appended.
BLOCKS = [
    (f"{root}/docker/grafana/alert-rules.gateway.tmpl.yml",
     "  # gateway-availability-rules:begin" + MARK, "  # gateway-availability-rules:end"),
    (f"{root}/docker/grafana/alert-rules.jev.tmpl.yml",
     "  # jev-rules:begin" + MARK, "  # jev-rules:end"),
    (f"{root}/docker/grafana/alert-rules.memory.tmpl.yml",
     "  # gateway-memory-rules:begin" + MARK, "  # gateway-memory-rules:end"),
]
DURATION = re.compile(r"^[0-9]+[smhd]$")
policy = {}
for line in open(policy_path):
    line = line.strip()
    if not line or line.startswith("#"):
        continue
    key, _, value = line.partition("=")
    policy[key.strip()] = value.strip()
def duration(k):
    if not DURATION.match(policy.get(k, "")): sys.exit(f"{k} must be a Prometheus duration like 10m, got {policy.get(k)!r}")
def ratio(k):
    try: v = float(policy[k])
    except (KeyError, ValueError): sys.exit(f"{k} must be a number in (0, 1]")
    if not (0 < v <= 1): sys.exit(f"{k} must be in (0, 1], got {v}")
def positive_int(k):
    if not re.match(r"^[1-9][0-9]*$", policy.get(k, "")): sys.exit(f"{k} must be a positive integer, got {policy.get(k)!r}")
for k in ("GATEWAY_TARGET_DOWN_FOR", "JEV_ALERT_WINDOW", "JEV_ALERT_FOR", "JEV_TARGET_DOWN_FOR", "JEV_INSTRUMENTATION_FOR"): duration(k)
for k in ("JEV_ALERT_FAILED_RATIO", "JEV_ALERT_REFUSED_RATIO", "GATEWAY_MEMORY_RATIO"): ratio(k)
for k in ("GATEWAY_MEMORY_FOR", "GATEWAY_MEMORY_UNOBSERVABLE_FOR"): duration(k)
positive_int("JEV_ALERT_MIN_EVENTS")
rules = open(rules_path).read()
new_rules, used = rules, set()
for template_path, BEGIN, END in BLOCKS:
    template = open(template_path).read()
    used |= set(re.findall(r"\$\{([A-Z_]+)\}", template))
    rendered = re.sub(r"\$\{([A-Z_]+)\}", lambda m: policy[m.group(1)] if m.group(1) in policy else sys.exit(f"template names {m.group(1)}, absent from the policy"), template)
    if "${" in rendered: sys.exit("unsubstituted placeholder remains")
    block = BEGIN + "\n" + rendered.rstrip("\n") + "\n" + END + "\n"
    if BEGIN in new_rules and END in new_rules:
        start, stop = new_rules.index(BEGIN), new_rules.index(END) + len(END) + 1
        new_rules = new_rules[:start] + block + new_rules[stop:]
    else:
        new_rules = new_rules.rstrip("\n") + "\n\n" + block
unused = sorted(set(policy) - used)
if unused: sys.exit(f"policy keys no template uses: {unused}")
if mode == "--check":
    sys.exit(0 if new_rules == rules else "alert-rules.yml is stale relative to alert-policy.env; run scripts/render-alert-rules.sh")
open(rules_path, "w").write(new_rules)
print(f"rendered {len(policy)} policy values into {rules_path}")
PY
