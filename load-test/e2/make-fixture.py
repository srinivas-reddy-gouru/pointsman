#!/usr/bin/env python3
"""E-2 synthetic fixture (review 40/43; E2-INTEGRATION-DRYRUN-PLAN rev 2). Deterministic: no randomness, no real data.

Writes fixture.json beside this file:
  * three strata (s1 s2 s3); calibration Q 60 tasks/group, calibration M and N 20 tasks/group, held-out 60 tasks/group,
    all task ids disjoint;
  * the answer table: per model and task, whether its reply is the correct one (fake-strong always; fake-cheap wrong on
    3 of every 60; fake-base wrong on 6 of every 60);
  * epoch specs Q (should qualify fake-cheap), M (missing-row control, its own profile) and N (q_min 0.99: no candidate
    qualifies), in the gateway's pointsman.quality-eval-spec/v2 format;
  * epoch R (4 tasks/group, its own profile): the resume and in-flight registry-change controls run against it. It is
    registered but NEVER adjudicated, so those controls cannot touch the evidence of Q, M or N;
  * the per-case request budget (<= 1,500 in total).
The EXPECTED adjudication of each spec is NOT written here by hand: E2FixtureAdjudicationTest (gateway) computes it
with the real Adjudicator and pins it; the packet records that test's result before any execution."""
import hashlib, json, pathlib

STRATA = ("s1", "s2", "s3")
MODELS = {"fake-strong": "fs-1", "fake-cheap": "fc-1", "fake-base": "fb-1"}
PRICES = {"fake-strong": (0.0030, 0.0150), "fake-cheap": (0.0002, 0.0006), "fake-base": (0.0010, 0.0040)}  # per 1k in/out


def tasks(prefix, per_group):
    return [{"task_id": f"{prefix}-{g}-{i:03d}", "group": g} for g in STRATA for i in range(per_group)]


def correct(model, task_id):
    i = int(task_id.rsplit("-", 1)[1])
    if model == "fake-strong":
        return True
    if model == "fake-cheap":
        return i % 20 != 7            # 3 of every 60 wrong
    return i % 10 != 3                # fake-base: 6 of every 60 wrong


def spec(profile, manifest, q_min):
    return {"schema": "pointsman.quality-eval-spec/v2", "profile_id": profile,
            "rubric": {"id": "e2-exact", "version": "1"},
            "baseline": {"model": "fake-base", "model_version": MODELS["fake-base"]},
            "candidates": [{"model": m, "model_version": MODELS[m]} for m in ("fake-cheap", "fake-strong")],
            "groups": list(STRATA), "q_min": q_min, "delta": 0.20, "severe_max": 0.5, "confidence": 0.95,
            "method": "clopper-pearson-bonferroni-v1", "design": "independent", "evidence_ttl_days": 1,
            "scope": {"orgs": []},
            "pipeline": {"task_source": "group_default", "classifier": None, "task_types": [], "baseline_fallbacks": [],
                         "cascade": "none"},
            "illustrative": False, "manifest": {"tasks": manifest}}


q, m, n, held, r = tasks("q", 60), tasks("m", 20), tasks("n", 20), tasks("h", 60), tasks("r", 4)
ids = [t["task_id"] for t in q + m + n + held + r]
assert len(ids) == len(set(ids))
answers = {mod: {t: correct(mod, t) for t in ids} for mod in MODELS}
budget = {"calibration_Q": 3 * len(q), "calibration_M": 3 * len(m), "calibration_N": 3 * len(n),
          "held_out_QG_and_baseline": 2 * len(held),
          # R controls (crash after 1 + in-flight stop <= 3 x 12), qg-base 2 x 10, rollback stop <= 2 x 30
          "negative_and_resume_steps_max": 200}
budget["total_max"] = sum(budget.values())
assert budget["total_max"] <= 1500, budget
doc = {"schema": "pointsman.e2-fixture/v1", "strata": STRATA, "models": MODELS, "prices_per_1k": PRICES,
       "usage": {"prompt_tokens": 25, "completion_tokens": 5},
       "tasks": {"calibration_Q": q, "calibration_M": m, "calibration_N": n, "calibration_R": r, "held_out": held},
       "answers": answers,
       "specs": {"Q": spec("e2-q", q, 0.80), "M": spec("e2-m", m, 0.80), "N": spec("e2-n", n, 0.99),
                 "R": spec("e2-r", r, 0.80)},
       "request_budget": budget}
out = pathlib.Path(__file__).with_name("fixture.json")
raw = json.dumps(doc, indent=1, sort_keys=True).encode()
out.write_bytes(raw)
print(out, hashlib.sha256(raw).hexdigest(), budget)
