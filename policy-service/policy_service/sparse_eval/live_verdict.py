"""Predeclared qualification verdict for a live held-out run (adaptive-evaluation plan, section 4).

The live runner reports; it never qualifies (``"qualification": "none"``). This module is the separate, frozen decision:
it reads a held-out run's crash-safe journal and a FROZEN verdict spec, compares every candidate arm with the declared
baseline arm on the SAME cases, and returns PASS / FAIL / INCOMPLETE per arm with every measured value. Nothing here
calls a provider. The thresholds come only from the spec (written and hashed before the held-out run); this module has
no defaults that could be tuned after the results are seen.

Rules (each arm vs the baseline, held-out split only):
  quality   per stratum, PAIRED (every arm answers the same held-out cases): the lower bound of the paired-bootstrap
            percentile interval for mean(pass_arm - pass_base) at confidence 1 - alpha/m, m = strata x candidate arms
            (Bonferroni), must be >= -quality_margin. The independent-sample Newcombe interval is reported for information
            only: it ignores the pairing and would demand several times the cases for the same margin.
  cost      mean all-in cost per case (settled micros + unknown exposure at its FULL reservation) relative to the baseline:
            point <= cost_ratio_max and the paired-bootstrap upper quantile <= cost_ratio_upper_max
  latency   p95(arm) <= latency_p95_ratio_max x p95(base)
  failures  service-failure rate <= failure_rate_max and <= base rate + failure_excess_max
  exposure  total unknown exposure of the arm == 0
The cheap-wins guard is structural: an arm that meets cost but not quality FAILS. Missing results, unequal case sets,
a stratum without quality-measuring cases, or a malformed journal make the arm INCOMPLETE - never PASS.
"""
from __future__ import annotations

import json
import math
import random
from collections import defaultdict
from dataclasses import dataclass
from pathlib import Path
from statistics import NormalDist
from typing import Any

SPEC_SCHEMA = "pointsman.live-verdict/v1"
SPEC_KEYS = {"schema", "baseline_arm", "candidate_arms", "regime", "alpha", "quality_margin", "cost_ratio_max",
             "cost_ratio_upper_max", "latency_p95_ratio_max", "failure_rate_max", "failure_excess_max",
             "bootstrap_samples", "bootstrap_seed"}


class VerdictSpecError(ValueError):
    pass


@dataclass(frozen=True)
class VerdictSpec:
    baseline_arm: str
    candidate_arms: tuple[str, ...]
    regime: str
    alpha: float
    quality_margin: float
    cost_ratio_max: float
    cost_ratio_upper_max: float
    latency_p95_ratio_max: float
    failure_rate_max: float
    failure_excess_max: float
    bootstrap_samples: int
    bootstrap_seed: int


def parse_spec(doc: dict[str, Any]) -> VerdictSpec:
    if not isinstance(doc, dict) or set(doc) != SPEC_KEYS or doc.get("schema") != SPEC_SCHEMA:
        raise VerdictSpecError(f"verdict spec must be exactly {sorted(SPEC_KEYS)} with schema {SPEC_SCHEMA}")
    arms = doc["candidate_arms"]
    if not isinstance(arms, list) or not arms or len(set(arms)) != len(arms) or doc["baseline_arm"] in arms:
        raise VerdictSpecError("candidate_arms must be a non-empty list of distinct arms not including the baseline")
    for k in ("alpha", "quality_margin", "failure_rate_max", "failure_excess_max"):
        if not (isinstance(doc[k], (int, float)) and 0 <= doc[k] < 1):
            raise VerdictSpecError(f"{k} must be in [0, 1)")
    for k in ("cost_ratio_max", "cost_ratio_upper_max", "latency_p95_ratio_max"):
        if not (isinstance(doc[k], (int, float)) and doc[k] > 0):
            raise VerdictSpecError(f"{k} must be > 0")
    if not (isinstance(doc["bootstrap_samples"], int) and 2000 <= doc["bootstrap_samples"] <= 100_000):
        raise VerdictSpecError("bootstrap_samples must be an integer in [2000, 100000] (enough draws for a Bonferroni tail)")
    return VerdictSpec(doc["baseline_arm"], tuple(arms), str(doc["regime"]), float(doc["alpha"]), float(doc["quality_margin"]),
                       float(doc["cost_ratio_max"]), float(doc["cost_ratio_upper_max"]), float(doc["latency_p95_ratio_max"]),
                       float(doc["failure_rate_max"]), float(doc["failure_excess_max"]), doc["bootstrap_samples"],
                       int(doc["bootstrap_seed"]))


def wilson(k: int, n: int, z: float) -> tuple[float, float]:
    if n == 0:
        return 0.0, 1.0
    p = k / n
    den = 1 + z * z / n
    centre = (p + z * z / (2 * n)) / den
    half = z * math.sqrt(p * (1 - p) / n + z * z / (4 * n * n)) / den
    return max(0.0, centre - half), min(1.0, centre + half)


def newcombe_difference(k1: int, n1: int, k2: int, n2: int, z: float) -> tuple[float, float, float]:
    """Newcombe's hybrid score interval (method 10) for p1 - p2. Returns (point, lower, upper)."""
    p1, p2 = k1 / n1, k2 / n2
    l1, u1 = wilson(k1, n1, z)
    l2, u2 = wilson(k2, n2, z)
    d = p1 - p2
    lower = d - math.sqrt((p1 - l1) ** 2 + (u2 - p2) ** 2)
    upper = d + math.sqrt((u1 - p1) ** 2 + (p2 - l2) ** 2)
    return d, lower, upper


def p95(values: list[float]) -> float:
    s = sorted(values)
    return s[max(0, math.ceil(0.95 * len(s)) - 1)]


def load(run_dir: str | Path) -> dict[str, Any]:
    """Per arm: {case: result} for held-out cases, and per (arm, case) all-in micros (settled + unknown)."""
    results: dict[str, dict[str, dict[str, Any]]] = defaultdict(dict)
    cost: dict[tuple[str, str], int] = defaultdict(int)
    unknown: dict[str, int] = defaultdict(int)
    attempt_owner: dict[str, tuple[str, str]] = {}
    problems: list[str] = []
    path = Path(run_dir) / "journal.jsonl"
    for i, line in enumerate(path.read_text().splitlines()):
        if not line.strip():
            continue
        try:
            rec = json.loads(line)
        except ValueError:
            problems.append(f"journal line {i + 1} unreadable")
            continue
        t = rec.get("type")
        if t == "reserve":
            attempt_owner[rec["attempt"]] = (rec["arm"], rec["case"])
        elif t == "settle":
            owner = attempt_owner.get(rec["attempt"])
            if owner is None:
                problems.append(f"settle without reserve: {rec.get('attempt')}")
                continue
            cost[owner] += int(rec.get("actual") or 0) + int(rec.get("unknown") or 0)
            unknown[owner[0]] += int(rec.get("unknown") or 0)
        elif t == "case_result" and rec.get("split") == "held_out":
            results[rec["arm"]][rec["case"]] = rec
    return {"results": results, "cost": cost, "unknown": unknown, "problems": problems}


def qualify(run_dir: str | Path, spec: VerdictSpec) -> dict[str, Any]:
    data = load(run_dir)
    res, cost = data["results"], data["cost"]
    out: dict[str, Any] = {"schema": "pointsman.live-qualification/v1", "regime": spec.regime, "baseline_arm": spec.baseline_arm,
           "journal_problems": data["problems"], "arms": {}}
    base = res.get(spec.baseline_arm, {})
    strata = sorted({r.get("stratum") for r in base.values()})
    m = max(1, len(strata) * len(spec.candidate_arms))
    z = NormalDist().inv_cdf(1 - spec.alpha / (2 * m))
    out["bonferroni"] = {"m": m, "alpha": spec.alpha, "z": round(z, 6)}

    def cost_mean(arm: str, cases: list[str]) -> float:
        return float(sum(cost.get((arm, c), 0) for c in cases)) / len(cases)

    for arm in spec.candidate_arms:
        a = res.get(arm, {})
        incomplete: list[str] = []
        fails: list[str] = []
        checks: dict[str, Any] = {}
        if data["problems"]:
            incomplete.append("journal problems")
        if not base or not a:
            incomplete.append("baseline or arm has no held-out results")
        elif set(a) != set(base):
            incomplete.append(f"case sets differ ({len(set(a) ^ set(base))} cases)")
        if incomplete:
            out["arms"][arm] = {"verdict": "INCOMPLETE", "incomplete": incomplete, "failed": [], "checks": checks}
            continue
        cases = sorted(base)
        # quality, per stratum
        q: dict[str, Any] = {}
        for st in strata:
            sc = [c for c in cases if base[c].get("stratum") == st]
            measured = [c for c in sc if base[c].get("measures_quality") and a[c].get("measures_quality")]
            if not measured:
                incomplete.append(f"stratum {st} has no quality-measuring case")
                continue
            kb = sum(1 for c in measured if base[c].get("graded_pass") is True and base[c].get("class") == "ok")
            ka = sum(1 for c in measured if a[c].get("graded_pass") is True and a[c].get("class") == "ok")
            pairs = [(1 if (a[c].get("graded_pass") is True and a[c].get("class") == "ok") else 0)
                     - (1 if (base[c].get("graded_pass") is True and base[c].get("class") == "ok") else 0) for c in measured]
            d = sum(pairs) / len(pairs)
            prng = random.Random(f"{spec.bootstrap_seed}:{arm}:{st}")
            bd = sorted(sum(pairs[prng.randrange(len(pairs))] for _ in pairs) / len(pairs) for _ in range(spec.bootstrap_samples))
            tail = spec.alpha / (2 * m)
            lo = bd[max(0, math.floor(tail * len(bd)))]
            hi = bd[min(len(bd) - 1, math.ceil((1 - tail) * len(bd)) - 1)]
            nd, nlo, nhi = newcombe_difference(ka, len(measured), kb, len(measured), z)
            ok = lo >= -spec.quality_margin
            q[st] = {"n": len(measured), "arm": ka / len(measured), "baseline": kb / len(measured), "diff": round(d, 6),
                     "lower": round(lo, 6), "upper": round(hi, 6), "discordant": sum(1 for x in pairs if x != 0),
                     "newcombe_unpaired_info": [round(nlo, 6), round(nhi, 6)], "pass": ok}
            if not ok:
                fails.append(f"quality {st}: lower {lo:.4f} < -{spec.quality_margin}")
        checks["quality"] = q
        # cost (all-in, unknown exposure at full reservation), paired bootstrap over cases
        cb, ca = cost_mean(spec.baseline_arm, cases), cost_mean(arm, cases)
        if cb <= 0:
            incomplete.append("baseline cost is zero: no ratio")
        else:
            ratio = ca / cb
            rng = random.Random(spec.bootstrap_seed)
            boots = []
            for _ in range(spec.bootstrap_samples):
                s = [cases[rng.randrange(len(cases))] for _ in cases]
                sb = sum(cost.get((spec.baseline_arm, c), 0) for c in s)
                boots.append((sum(cost.get((arm, c), 0) for c in s) / sb) if sb > 0 else float("inf"))
            boots.sort()
            upper = boots[min(len(boots) - 1, math.ceil(0.95 * len(boots)) - 1)]
            ok = ratio <= spec.cost_ratio_max and upper <= spec.cost_ratio_upper_max
            checks["cost"] = {"arm_mean_micros": round(ca, 3), "baseline_mean_micros": round(cb, 3), "ratio": round(ratio, 6),
                              "bootstrap_upper": round(upper, 6), "pass": ok}
            if not ok:
                fails.append(f"cost ratio {ratio:.3f} (upper {upper:.3f})")
        # latency
        la = [float(a[c]["latency_ms"]) for c in cases if a[c].get("latency_ms") is not None]
        lb = [float(base[c]["latency_ms"]) for c in cases if base[c].get("latency_ms") is not None]
        if not la or not lb:
            incomplete.append("latency missing")
        else:
            r = p95(la) / p95(lb) if p95(lb) > 0 else float("inf")
            ok = r <= spec.latency_p95_ratio_max
            checks["latency"] = {"arm_p95_ms": p95(la), "baseline_p95_ms": p95(lb), "ratio": round(r, 6), "pass": ok}
            if not ok:
                fails.append(f"latency p95 ratio {r:.3f}")
        # service failures (any class other than ok)
        fa = sum(1 for c in cases if a[c].get("class") != "ok") / len(cases)
        fb = sum(1 for c in cases if base[c].get("class") != "ok") / len(cases)
        ok = fa <= spec.failure_rate_max and fa <= fb + spec.failure_excess_max
        checks["failures"] = {"arm_rate": round(fa, 6), "baseline_rate": round(fb, 6), "pass": ok}
        if not ok:
            fails.append(f"failure rate {fa:.4f} (baseline {fb:.4f})")
        # exposure
        ue = data["unknown"].get(arm, 0)
        checks["unknown_exposure_micros"] = ue
        if ue != 0:
            fails.append(f"unknown exposure {ue} micros")
        verdict = "FAIL" if fails else ("INCOMPLETE" if incomplete else "PASS")
        out["arms"][arm] = {"verdict": verdict, "failed": fails, "incomplete": incomplete, "checks": checks}
    return out


def main(argv: list[str] | None = None) -> int:
    import argparse
    ap = argparse.ArgumentParser(description="qualify a live held-out run against a frozen verdict spec")
    ap.add_argument("run_dir")
    ap.add_argument("verdict_spec")
    ap.add_argument("--out", required=True)
    a = ap.parse_args(argv)
    try:
        spec = parse_spec(json.loads(Path(a.verdict_spec).read_text()))
    except (OSError, ValueError) as e:
        print(f"REFUSED: {e}")
        return 2
    report = qualify(a.run_dir, spec)
    Path(a.out).write_text(json.dumps(report, indent=1, sort_keys=True))
    verdicts = {k: v["verdict"] for k, v in report["arms"].items()}
    print(json.dumps(verdicts))
    return 0 if verdicts and all(v == "PASS" for v in verdicts.values()) else (3 if any(v == "INCOMPLETE" for v in verdicts.values()) else 1)


if __name__ == "__main__":
    raise SystemExit(main())
