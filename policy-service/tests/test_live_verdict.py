"""The predeclared held-out verdict (adaptive-evaluation plan section 4): every rule must be able to FAIL, missing evidence
is INCOMPLETE, and the cheap-wins guard holds. Synthetic journals in the live runner's own record format."""
import json

import pytest

from policy_service.sparse_eval import live_verdict as lv

SPEC = {"schema": lv.SPEC_SCHEMA, "baseline_arm": "best", "candidate_arms": ["adaptive"], "regime": "sparse_random_0.05",
        "alpha": 0.05, "quality_margin": 0.03, "cost_ratio_max": 0.70, "cost_ratio_upper_max": 0.85,
        "latency_p95_ratio_max": 1.25, "failure_rate_max": 0.01, "failure_excess_max": 0.005,
        "bootstrap_samples": 2000, "bootstrap_seed": 7}


def journal(tmp_path, arms):
    """arms: {arm: [(case, stratum, graded_pass, cls, latency_ms, cost_micros, unknown_micros), ...]}"""
    lines = []
    for arm, rows in arms.items():
        for case, st, ok, cls, lat, cost, unk in rows:
            att = f"{arm}:{case}:1"
            lines.append({"type": "reserve", "attempt": att, "arm": arm, "case": case})
            lines.append({"type": "settle", "attempt": att, "actual": cost, "unknown": unk})
            lines.append({"type": "case_result", "arm": arm, "case": case, "split": "held_out", "stratum": st,
                          "measures_quality": True, "graded_pass": ok, "class": cls, "latency_ms": lat})
    (tmp_path / "journal.jsonl").write_text("".join(json.dumps(r) + "\n" for r in lines))
    return tmp_path


def rows(n, strata=("math", "knowledge"), acc=0.9, cost=100, lat=1000.0, fail_every=0, unk=0, seed_offset=0):
    out = []
    for i in range(n):
        st = strata[i % len(strata)]
        ok = (i * 7919 + seed_offset) % 1000 < acc * 1000
        cls = "service_failure" if fail_every and i % fail_every == 0 else "ok"
        out.append((f"c{i}", st, ok, cls, lat + (i % 10), cost, unk))
    return out


def verdict(tmp_path, arms, **spec_over):
    spec = lv.parse_spec(dict(SPEC, **spec_over))
    return lv.qualify(journal(tmp_path, arms), spec)["arms"]["adaptive"]


def test_equal_quality_half_cost_passes(tmp_path):
    v = verdict(tmp_path, {"best": rows(800), "adaptive": rows(800, cost=50)})
    assert v["verdict"] == "PASS", v


def test_quality_drop_fails(tmp_path):
    v = verdict(tmp_path, {"best": rows(800, acc=0.9), "adaptive": rows(800, acc=0.8, cost=50)})
    assert v["verdict"] == "FAIL" and any(f.startswith("quality") for f in v["failed"])


def test_cheap_wins_without_quality_is_a_failure_not_savings(tmp_path):
    v = verdict(tmp_path, {"best": rows(800, acc=0.9), "adaptive": rows(800, acc=0.6, cost=10)})
    assert v["verdict"] == "FAIL" and v["checks"]["cost"]["pass"] is True and any(f.startswith("quality") for f in v["failed"])


def test_insufficient_savings_fails(tmp_path):
    v = verdict(tmp_path, {"best": rows(800), "adaptive": rows(800, cost=90)})
    assert v["verdict"] == "FAIL" and any(f.startswith("cost") for f in v["failed"])


def test_latency_regression_fails(tmp_path):
    v = verdict(tmp_path, {"best": rows(800), "adaptive": rows(800, cost=50, lat=1500.0)})
    assert v["verdict"] == "FAIL" and any(f.startswith("latency") for f in v["failed"])


def test_service_failures_fail(tmp_path):
    v = verdict(tmp_path, {"best": rows(800), "adaptive": rows(800, cost=50, fail_every=20)})
    assert v["verdict"] == "FAIL" and any(f.startswith("failure") for f in v["failed"])


def test_unknown_exposure_fails(tmp_path):
    v = verdict(tmp_path, {"best": rows(800), "adaptive": rows(800, cost=50, unk=1)})
    assert v["verdict"] == "FAIL" and any(f.startswith("unknown") for f in v["failed"])


def test_missing_result_is_incomplete(tmp_path):
    v = verdict(tmp_path, {"best": rows(800), "adaptive": rows(800, cost=50)[:-1]})
    assert v["verdict"] == "INCOMPLETE"


def test_no_baseline_is_incomplete(tmp_path):
    v = verdict(tmp_path, {"other": rows(10), "adaptive": rows(10, cost=50)})
    assert v["verdict"] == "INCOMPLETE"


def test_bonferroni_widens_the_interval(tmp_path):
    # paired: the arm loses on some cases and wins on others; more candidate arms -> larger m -> a wider interval
    base = rows(1600, acc=0.9)
    arm = [(c, st, (not ok) if i % 9 == 0 else ok, cls, lat, 50, unk) for i, (c, st, ok, cls, lat, cost, unk) in enumerate(base)]
    one = verdict(tmp_path, {"best": base, "adaptive": arm}, alpha=0.20)
    many = lv.qualify(journal(tmp_path, {"best": base, "adaptive": arm, "a2": arm, "a3": arm, "a4": arm}),
                      lv.parse_spec(dict(SPEC, alpha=0.20, candidate_arms=["adaptive", "a2", "a3", "a4"])))["arms"]["adaptive"]
    lo1 = min(q["lower"] for q in one["checks"]["quality"].values())
    lo4 = min(q["lower"] for q in many["checks"]["quality"].values())
    assert lo4 < lo1


def test_unpaired_noise_with_equal_accuracy_is_not_a_pass_for_free(tmp_path):
    # equal marginal accuracy but the arm disagrees with the baseline on many cases: the paired interval is wide and,
    # at this size, cannot confirm a 3-point margin -> FAIL (the sample-size table in the plan exists for this)
    base = rows(800, acc=0.9)
    arm = [(c, st, (not ok) if i % 4 == 0 else ok, cls, lat, 50, unk) for i, (c, st, ok, cls, lat, cost, unk) in enumerate(base)]
    v = verdict(tmp_path, {"best": base, "adaptive": arm})
    assert v["verdict"] == "FAIL" and any(f.startswith("quality") for f in v["failed"])


def test_newcombe_matches_a_known_value():
    d, lo, hi = lv.newcombe_difference(56, 70, 48, 80, 1.959964)   # Newcombe (1998) table II example: 0.2 (0.0524, 0.3339)
    assert round(d, 4) == 0.2 and round(lo, 4) == 0.0524 and round(hi, 4) == 0.3339


@pytest.mark.parametrize("bad", [{"extra": 1}, {"alpha": 1.5}, {"candidate_arms": ["best"]}, {"bootstrap_samples": 500}])
def test_spec_is_strict(bad):
    with pytest.raises(lv.VerdictSpecError):
        lv.parse_spec(dict(SPEC, **bad))


def test_cli_exit_codes(tmp_path):
    d = journal(tmp_path, {"best": rows(400), "adaptive": rows(400, cost=50)})
    (tmp_path / "spec.json").write_text(json.dumps(SPEC))
    assert lv.main([str(d), str(tmp_path / "spec.json"), "--out", str(tmp_path / "q.json")]) == 0
    assert json.loads((tmp_path / "q.json").read_text())["arms"]["adaptive"]["verdict"] == "PASS"
    (tmp_path / "spec.json").write_text(json.dumps(dict(SPEC, cost_ratio_max=0.4, cost_ratio_upper_max=0.45)))
    assert lv.main([str(d), str(tmp_path / "spec.json"), "--out", str(tmp_path / "q2.json")]) == 1
    (tmp_path / "bad.json").write_text("{}")
    assert lv.main([str(d), str(tmp_path / "bad.json"), "--out", str(tmp_path / "q3.json")]) == 2
