"""Verdict contract v2 (review 36): every incomplete, inconsistent or unaccounted bundle is INCOMPLETE - never PASS - and
the paired non-inferiority test cannot qualify on a handful of identical outcomes. Synthetic bundles in the live runner's
record format, plus real runner artifacts from the fake gateway (test_live_runner's fixtures) and damaged copies."""
from __future__ import annotations

import copy
import functools
import hashlib
import json
import math
import threading
from collections.abc import Iterator
from decimal import Decimal
from http.server import ThreadingHTTPServer
from pathlib import Path
from typing import Any

import pytest

from policy_service.sparse_eval import live_verdict as lv
from tests import test_live_runner as tlr

IDENT = {"permit_sha256": "p" * 64, "spec_sha256": "s" * 64, "corpus_sha256": "k" * 64, "evaluator_sha256": "e" * 64,
         "candidate_commit": "c" * 40, "candidate_tree": "t" * 40, "stage": "held_out", "envelope_sha256": "v" * 64}


def spec_doc(n: int, strata: tuple[str, ...] = ("math",), **over: Any) -> dict[str, Any]:
    doc = {"schema": lv.SPEC_SCHEMA, "method": lv.METHOD, "identity": dict(IDENT), "baseline_arm": "best",
           "candidate_arms": ["adaptive"], "comparator_arms": [], "regime": "sparse_random_0.05",
           "population": {s: n for s in strata}, "family_size": len(strata), "alpha": 0.05, "quality_margin": 0.03,
           "cost_ratio_max": 0.70, "cost_ratio_upper_max": 0.85, "latency_p95_ratio_max": 1.25,
           "failure_rate_max": 0.01, "failure_excess_max": 0.005, "bootstrap_samples": 2000, "bootstrap_seed": 7,
           "quality_arms": [], "quality_policy_version": None}
    doc.update(over)
    if "calibration" not in over and 0 < doc["quality_margin"] < 1:
        level = doc["alpha"] / doc["family_size"]
        doc["calibration"] = [receipt(n_, doc["quality_margin"], level) for n_ in sorted(set(doc["population"].values()))]
    doc.setdefault("calibration", [])
    return doc


@functools.cache
def _cal(n: int, margin: float, level: float) -> float:
    return lv.calibrate(n, margin, level, 400)["z_critical"]


def receipt(n: int, margin: float, level: float) -> dict[str, Any]:
    return {"n": n, "margin": margin, "level": level, "intervals": 400, "z_critical": _cal(n, margin, level)}


class Bundle:
    """A contract-correct run: arms x cases, one attempt each, every reserve settled, results.json COMPLETE."""

    def __init__(self, n: int, strata: tuple[str, ...] = ("math",), arm_cost: int = 50, base_cost: int = 100,
                 arm_pass=lambda i: True, base_pass=lambda i: True):
        self.cases = [(f"{st}-{i}", st) for st in strata for i in range(n)]
        self.corpus = [{"id": c, "split": "held_out", "stratum": st, "messages": [{"role": "user", "content": c}],
                        "grader": {"kind": "exact", "value": "yes"}} for c, st in self.cases]
        self.corpus.append({"id": "dev-0", "split": "dev", "stratum": strata[0],
                            "messages": [{"role": "user", "content": "d"}], "grader": {"kind": "exact", "value": "yes"}})
        self.n, self.strata = n, strata
        self.journal: list[dict[str, Any]] = [{"type": "header", "started_at": 1.0, **IDENT},
                                               {"type": "isolation", "org": "org", "learning_arms": [],
                                                "initial_state": "fresh", "initial_state_digest": "0" * 64,
                                                "fresh": True, "params_version": 1, "semantics": ["ts2"]}]
        for arm, cost, ok in (("best", base_cost, base_pass), ("adaptive", arm_cost, arm_pass)):
            for i, (c, st) in enumerate(self.cases):
                att = f"{arm}:{c}:1"
                self.journal.append({"type": "reserve", "attempt": att, "arm": arm, "case": c, "input_tokens": 10,
                                     "output_tokens": 10, "micros": 1000})
                self.journal.append({"type": "attempt_evidence", "attempt": att, "request_id": f"rq-{att}",
                                     "rows": [[1, "model-a", "OBSERVED"]]})
                self.journal.append({"type": "settle", "attempt": att, "actual": cost, "unknown": 0, "class": "ok",
                                     "sent": True, "status": 200})
                self.journal.append({"type": "case_result", "arm": arm, "case": c, "split": "held_out", "stratum": st,
                                     "grader": "exact", "measures_quality": True, "class": "ok", "graded_pass": ok(i),
                                     "status": 200, "latency_ms": 100.0 + (i % 10), "attempts": 1,
                                     "served_model": "model-a"})
        self.report: dict[str, Any] = {"status": "COMPLETE", "stop_reasons": [], "identity": dict(IDENT),
                                       "planned": 2 * len(self.cases), "finished": 2 * len(self.cases),
                                       "budget": {"overruns": 0}}
        self.reconcile_budget = True
        self.policy: dict[str, Any] | None = None

    def write(self, d: Path, **spec_over: Any) -> tuple[Path, lv.VerdictSpec, Path]:
        d.mkdir(parents=True, exist_ok=True)
        corpus = d / "corpus.jsonl"
        corpus.write_text("".join(json.dumps(c) + "\n" for c in self.corpus))
        sha = hashlib.sha256(corpus.read_bytes()).hexdigest()
        for rec in (self.journal[0], self.report["identity"]):
            if rec.get("corpus_sha256") == IDENT["corpus_sha256"]:
                rec["corpus_sha256"] = sha
        (d / "journal.jsonl").write_text("".join(json.dumps(r) + "\n" for r in self.journal))
        if self.reconcile_budget:   # the terminal budget the runner would write for exactly these settlements
            settles = [r for r in self.journal if r.get("type") == "settle"]
            self.report["budget"] = {**self.report["budget"],
                                     "settled_usd": str(Decimal(sum((r.get("actual") or 0) for r in settles
                                                                    if isinstance(r.get("actual"), int))) / 1_000_000),
                                     "unknown_exposure_usd": str(Decimal(sum(r["unknown"] for r in settles
                                                                             if isinstance(r.get("unknown"), int))) / 1_000_000),
                                     "outstanding_usd": "0"}
        (d / "results.json").write_text(json.dumps(self.report))
        if self.policy is not None:
            raw = json.dumps(self.policy, sort_keys=True, separators=(",", ":")).encode()
            (d / "quality-policy.json").write_bytes(raw)
            lines = (d / "journal.jsonl").read_text()
            (d / "journal.jsonl").write_text(lines + json.dumps({"type": "quality_policy", "version": 4,
                                                                 "sha256": hashlib.sha256(raw).hexdigest()}) + "\n")
        doc = spec_doc(self.n, self.strata, **spec_over)
        doc["identity"]["corpus_sha256"] = sha
        return d, lv.parse_spec(doc), corpus

    def drop(self, pred) -> Bundle:
        self.journal = [r for r in self.journal if not pred(r)]
        return self

    def edit(self, pred, **fields: Any) -> Bundle:
        for r in self.journal:
            if pred(r):
                r.update(fields)
        return self


def verdict(tmp: Path, b: Bundle, **spec_over: Any) -> dict[str, Any]:
    run, spec, corpus = b.write(tmp, **spec_over)
    out = lv.qualify(run, spec, corpus)
    return dict(out["arms"]["adaptive"], problems=out["evidence_problems"])


def is_type(t: str, arm: str | None = None, case: str | None = None):
    return lambda r: r.get("type") == t and (arm is None or r.get("arm", r.get("attempt", "").split(":")[0]) == arm) \
        and (case is None or r.get("case", r.get("attempt", ":").split(":")[1]) == case)


N = 300   # enough identical pairs to qualify at M = 0.03 (zero discordance needs n > z^2 (1 - M) / M ~ 88 at z = 1.645)


# ── the controls: a complete, accounted run qualifies; its quality and cost rules can each fail ──────────

def test_a_complete_accounted_run_with_equal_quality_and_half_cost_passes(tmp_path: Path) -> None:
    v = verdict(tmp_path, Bundle(N))
    assert v["verdict"] == "PASS", v


def test_cheap_wins_without_quality_fails(tmp_path: Path) -> None:
    v = verdict(tmp_path, Bundle(N, arm_pass=lambda i: i % 5 != 0, arm_cost=10))
    assert v["verdict"] == "FAIL" and v["checks"]["cost"]["pass"] and any("observed_degradation" in f for f in v["failed"])


# ── review 36 false-PASS cases, each now refused ─────────────────────────────────────────────────────────

def test_review36_missing_all_candidate_settlements_is_incomplete_not_free(tmp_path: Path) -> None:
    v = verdict(tmp_path, Bundle(N).drop(is_type("settle", "adaptive")))
    assert v["verdict"] == "INCOMPLETE" and any("never settled" in p for p in v["problems"])


def test_review36_one_shared_case_is_incomplete_against_the_declared_population(tmp_path: Path) -> None:
    b = Bundle(8)
    keep = {"math-0"}
    b.drop(lambda r: r.get("type") in ("reserve", "settle", "case_result")
           and (r.get("case") or r.get("attempt", "::").split(":")[1]) not in keep)
    v = verdict(tmp_path, b)
    assert v["verdict"] == "INCOMPLETE" and any("missing a result" in p for p in v["problems"])


def test_review36_missing_latencies_are_incomplete(tmp_path: Path) -> None:
    b = Bundle(8)
    seen = 0
    for r in b.journal:
        if r.get("type") == "case_result" and r["arm"] == "adaptive" and seen < 7:
            r["latency_ms"] = None
            seen += 1
    v = verdict(tmp_path, b)
    assert v["verdict"] == "INCOMPLETE" and any("latency_ms missing" in p for p in v["problems"])


@pytest.mark.parametrize("n", [1, 8, 50])
def test_review36_a_few_identical_pairs_cannot_establish_non_inferiority(tmp_path: Path, n: int) -> None:
    v = verdict(tmp_path, Bundle(n))
    assert v["verdict"] == "FAIL" and any("insufficient_evidence" in f for f in v["failed"])
    assert v["checks"]["quality"]["math"]["tango_z"] == pytest.approx(math.sqrt(n * 0.03 / 0.97), abs=1e-5)


# ── accounting ───────────────────────────────────────────────────────────────────────────────────────────

def test_one_missing_settlement_is_unresolved_exposure(tmp_path: Path) -> None:
    v = verdict(tmp_path, Bundle(N).drop(is_type("settle", "adaptive", "math-3")))
    assert v["verdict"] == "INCOMPLETE" and any("never settled" in p for p in v["problems"])


def test_a_baseline_missing_settlement_is_also_incomplete(tmp_path: Path) -> None:
    v = verdict(tmp_path, Bundle(N).drop(is_type("settle", "best", "math-3")))
    assert v["verdict"] == "INCOMPLETE"


def test_baseline_unknown_exposure_is_treated_adversely(tmp_path: Path) -> None:
    # the baseline's true cost is uncertain: its unknown part is NOT counted in the denominator
    b = Bundle(N, arm_cost=60, base_cost=100).edit(is_type("settle", "best"), actual=80, unknown=20)
    v = verdict(tmp_path, b)
    assert v["checks"]["cost"]["conservative_ratio"] == pytest.approx(0.75) and v["verdict"] == "FAIL"


def test_a_duplicate_settlement_is_a_contract_breach(tmp_path: Path) -> None:
    b = Bundle(N)
    dup = next(r for r in b.journal if r.get("type") == "settle")
    b.journal.append(copy.deepcopy(dup))
    assert verdict(tmp_path, b)["verdict"] == "INCOMPLETE"


def test_a8a_a_run_without_its_isolation_record_or_with_a_shared_namespace_is_incomplete(tmp_path: Path) -> None:
    """A8a: evidence states its learning namespace - one record, before any dispatch, at most one learning arm."""
    missing = Bundle(N)
    missing.journal = [r for r in missing.journal if r.get("type") != "isolation"]
    v = verdict(tmp_path / "missing", missing)
    assert v["verdict"] == "INCOMPLETE" and any("no isolation record" in p for p in v["problems"])
    shared = Bundle(N)
    iso = next(r for r in shared.journal if r.get("type") == "isolation")
    iso["learning_arms"] = ["best", "adaptive"]
    v = verdict(tmp_path / "shared", shared)
    assert v["verdict"] == "INCOMPLETE" and any("isolation record malformed" in p for p in v["problems"])
    late = Bundle(N)
    late.journal = [r for r in late.journal if r.get("type") != "isolation"]
    late.journal.append({"type": "isolation", "org": "org", "learning_arms": [], "initial_state": "fresh",
                         "initial_state_digest": "0" * 64})
    v = verdict(tmp_path / "late", late)
    assert v["verdict"] == "INCOMPLETE" and any("must appear once, before any reservation" in p for p in v["problems"])


def test_a8a_isolation_checks_are_accepted_after_the_isolation_record_only(tmp_path: Path) -> None:
    """The runner re-reads the learner at every envelope recheck; the journal carries those reads."""
    ok = Bundle(N)
    ok.journal.append({"type": "isolation_check", "status": 200, "params_version": 9, "observed": 4, "fetched": True})
    v = verdict(tmp_path / "ok", ok)
    assert v["problems"] == [] and v["verdict"] == "PASS", v
    early = Bundle(N)
    early.journal.insert(1, {"type": "isolation_check", "status": 200, "params_version": 1, "observed": 0})
    v = verdict(tmp_path / "early", early)
    assert v["verdict"] == "INCOMPLETE" and any("isolation check before the isolation record" in p for p in v["problems"])


def test_a_conflicting_duplicate_case_result_is_a_contract_breach(tmp_path: Path) -> None:
    b = Bundle(N)
    r = copy.deepcopy(next(x for x in b.journal if x.get("type") == "case_result" and x["arm"] == "adaptive"))
    r["graded_pass"] = False
    b.journal.append(r)
    v = verdict(tmp_path, b)
    assert v["verdict"] == "INCOMPLETE" and any("duplicate case_result" in p for p in v["problems"])


def test_an_attempt_outside_the_population_is_a_contract_breach(tmp_path: Path) -> None:
    b = Bundle(N)
    b.journal.append({"type": "reserve", "attempt": "adaptive:dev-0:1", "arm": "adaptive", "case": "dev-0",
                      "input_tokens": 1, "output_tokens": 1, "micros": 10})
    assert verdict(tmp_path, b)["verdict"] == "INCOMPLETE"


@pytest.mark.parametrize("fields", [{"actual": -1}, {"actual": 1.5}, {"unknown": None}, {"actual": True},
                                    {"actual": 900, "unknown": 200}])
def test_invalid_or_overrunning_settlement_amounts_are_refused(tmp_path: Path, fields: dict[str, Any]) -> None:
    assert verdict(tmp_path, Bundle(N).edit(is_type("settle", "adaptive", "math-0"), **fields))["verdict"] == "INCOMPLETE"


def test_a_retry_counts_in_cost_and_must_match_the_result(tmp_path: Path) -> None:
    b = Bundle(N)
    i = next(k for k, r in enumerate(b.journal) if r.get("type") == "case_result" and r["arm"] == "adaptive")
    b.journal[i:i] = [{"type": "reserve", "attempt": "adaptive:math-0:2", "arm": "adaptive", "case": "math-0",
                       "input_tokens": 10, "output_tokens": 10, "micros": 1000},
                      {"type": "attempt_evidence", "attempt": "adaptive:math-0:2", "request_id": "rq-retry",
                       "rows": [[1, "model-a", "OBSERVED"]]},
                      {"type": "settle", "attempt": "adaptive:math-0:2", "actual": 50, "unknown": 0, "class": "ok",
                       "sent": True, "status": 200}]
    assert verdict(tmp_path / "a", b)["verdict"] == "INCOMPLETE"          # the result still says attempts 1
    b.edit(lambda r: r.get("type") == "case_result" and r["arm"] == "adaptive" and r["case"] == "math-0", attempts=2)
    v = verdict(tmp_path / "b", b)
    assert v["verdict"] == "PASS" and v["checks"]["cost"]["arm_all_in_mean_micros"] == pytest.approx(50 + 50 / N, abs=1e-3)


# ── closure and identity ─────────────────────────────────────────────────────────────────────────────────

@pytest.mark.parametrize("report_over", [{"status": "INCOMPLETE"}, {"stop_reasons": ["spend_limit"]}, {"finished": 1},
                                         {"budget": {"overruns": 1}}, {"budget": {}}])
def test_an_incomplete_terminal_receipt_is_incomplete(tmp_path: Path, report_over: dict[str, Any]) -> None:
    b = Bundle(N)
    b.report.update(report_over)
    assert verdict(tmp_path, b)["verdict"] == "INCOMPLETE"


def test_a_missing_terminal_receipt_is_incomplete(tmp_path: Path) -> None:
    run, spec, corpus = Bundle(N).write(tmp_path)
    (run / "results.json").unlink()
    assert lv.qualify(run, spec, corpus)["arms"]["adaptive"]["verdict"] == "INCOMPLETE"


@pytest.mark.parametrize("key", ["candidate_commit", "envelope_sha256", "evaluator_sha256"])
def test_a_changed_identity_is_incomplete(tmp_path: Path, key: str) -> None:
    b = Bundle(N)
    b.journal[0][key] = "x" * 40
    assert verdict(tmp_path / "j", b)["verdict"] == "INCOMPLETE"
    b = Bundle(N)
    b.report["identity"][key] = "x" * 40
    assert verdict(tmp_path / "r", b)["verdict"] == "INCOMPLETE"


def test_a_changed_corpus_is_incomplete(tmp_path: Path) -> None:
    run, spec, corpus = Bundle(N).write(tmp_path)
    corpus.write_text(corpus.read_text() + "\n")
    assert lv.qualify(run, spec, corpus)["arms"]["adaptive"]["verdict"] == "INCOMPLETE"


def test_a_corpus_smaller_than_the_declared_population_is_incomplete(tmp_path: Path) -> None:
    b = Bundle(N)
    run, _, corpus = b.write(tmp_path)
    doc = spec_doc(N + 1)
    doc["identity"]["corpus_sha256"] = hashlib.sha256(corpus.read_bytes()).hexdigest()
    out = lv.qualify(run, lv.parse_spec(doc), corpus)
    assert out["arms"]["adaptive"]["verdict"] == "INCOMPLETE" and any("population" in p for p in out["evidence_problems"])


@pytest.mark.parametrize("rec", [{"type": "stop", "reason": "spend_limit"}, {"type": "envelope_changed"},
                                 {"type": "feedback", "arm": "adaptive", "case": "math-0", "rating": 1},
                                 {"type": "mystery"}])
def test_stop_envelope_change_held_out_feedback_or_unknown_records_are_incomplete(tmp_path: Path, rec: dict[str, Any]) -> None:
    b = Bundle(N)
    b.journal.append(rec)
    assert verdict(tmp_path, b)["verdict"] == "INCOMPLETE"


# ── result consistency ───────────────────────────────────────────────────────────────────────────────────

@pytest.mark.parametrize("fields", [{"class": "ok", "graded_pass": None}, {"class": "timeout", "graded_pass": True},
                                    {"measures_quality": False}, {"stratum": "other"}, {"grader": "json_format"},
                                    {"latency_ms": float("nan")}, {"latency_ms": -1}, {"latency_ms": "100"}])
def test_contradictory_or_mismatched_case_results_are_incomplete(tmp_path: Path, fields: dict[str, Any]) -> None:
    b = Bundle(N).edit(lambda r: r.get("type") == "case_result" and r["arm"] == "adaptive" and r["case"] == "math-1",
                       **fields)
    assert verdict(tmp_path, b)["verdict"] == "INCOMPLETE"


def test_service_failures_count_against_quality_latency_and_failure_rate(tmp_path: Path) -> None:
    b = Bundle(N).edit(lambda r: r.get("type") == "case_result" and r["arm"] == "adaptive"
                       and int(r["case"].split("-")[1]) % 10 == 0, **{"class": "timeout", "graded_pass": None})
    v = verdict(tmp_path, b)
    assert v["verdict"] == "FAIL"
    assert v["checks"]["latency"]["arm_p95_ms"] == math.inf and not v["checks"]["failures"]["pass"]
    assert not v["checks"]["quality"]["math"]["pass"]


# ── the statistics ──────────────────────────────────────────────────────────────────────────────────────

def test_family_size_must_cover_the_declared_comparisons() -> None:
    with pytest.raises(lv.VerdictSpecError, match="family_size"):
        lv.parse_spec(spec_doc(10, ("math", "knowledge"), family_size=1))


@pytest.mark.parametrize("over", [{"quality_margin": 0}, {"method": "bootstrap"}, {"extra": 1},
                                  {"identity": {**IDENT, "stage": "pilot"}}, {"comparator_arms": ["best"]}])
def test_spec_is_strict(over: dict[str, Any]) -> None:
    with pytest.raises(lv.VerdictSpecError):
        lv.parse_spec(spec_doc(10, **over))


@pytest.mark.parametrize("n,level", [(50, 0.05), (100, 0.05), (200, 0.05 / 6), (400, 0.05 / 6)])
def test_the_exact_size_at_the_margin_stays_near_nominal(n: int, level: float) -> None:
    # independent of the normal approximation: the trinomial enumeration of the rejection region at H0's boundary
    worst = max(lv.exact_boundary_size(n, p21, 0.03, level) for p21 in (0.03, 0.06, 0.1, 0.2, 0.3))
    assert worst <= 1.10 * level, worst


def test_score_statistic_is_monotone_and_matches_its_closed_form_without_discordance() -> None:
    n, m = 400, 0.03
    assert lv.tango_z(0, 0, n, m) == pytest.approx(math.sqrt(n * m / (1 - m)))
    assert lv.tango_z(10, 5, n, m) > lv.tango_z(9, 5, n, m) > lv.tango_z(9, 6, n, m)
    # at the boundary the statistic is centred: b - c = -n M gives Z = 0
    assert lv.tango_z(20, 32, n, m) == pytest.approx(0.0, abs=1e-12)


# ── real runner artifacts (the fake gateway of test_live_runner) and damaged copies ────────────────────

@pytest.fixture
def gateway() -> Iterator[Any]:
    f = tlr.Fake()
    srv = ThreadingHTTPServer(("127.0.0.1", 0), tlr.handler_for(f))
    f.url = f"http://127.0.0.1:{srv.server_address[1]}"
    t = threading.Thread(target=srv.serve_forever, daemon=True)
    t.start()
    yield f
    srv.shutdown()
    srv.server_close()


def _real_bundle(tmp_path: Path, gateway: Any) -> tuple[Path, lv.VerdictSpec, Path]:
    corpus = [{"id": f"h{i}", "split": "held_out", "stratum": "plain", "messages": [{"role": "user", "content": f"q-h{i}"}],
               "grader": {"kind": "exact", "value": "yes"}} for i in range(6)]
    gateway.answers = {f"q-h{i}": "yes" for i in range(6)}
    arms = [{"name": "best", "model": "model-a", "candidates": ["model-a"]},
            {"name": "adaptive", "model": "model-a", "candidates": ["model-a"]}]
    s = tlr.setup(tmp_path, gateway, corpus=corpus,
                  spec=tlr.spec_doc(stage="held_out", splits=["held_out"], frozen=True, arms=arms))
    report = tlr.go(s)
    assert report["status"] == "COMPLETE", report
    doc = spec_doc(6, ("plain",))
    doc["identity"] = dict(report["identity"])
    return Path(s.out), lv.parse_spec(doc), Path(tmp_path / "corpus.jsonl")


def test_real_runner_artifacts_satisfy_the_evidence_contract(tmp_path: Path, gateway: Any) -> None:
    run, spec, corpus = _real_bundle(tmp_path, gateway)
    out = lv.qualify(run, spec, corpus)
    assert out["evidence_problems"] == [], out["evidence_problems"]
    # six identical pairs: the contract holds, but the evidence cannot establish non-inferiority
    assert out["arms"]["adaptive"]["verdict"] in ("FAIL", "INCOMPLETE")
    assert any("insufficient_evidence" in f for f in out["arms"]["adaptive"]["failed"]) or \
        out["arms"]["adaptive"]["incomplete"] == ["baseline settled cost is zero: no ratio"]


@pytest.mark.parametrize("damage", ["drop_one_settle", "drop_symmetric", "duplicate_settle", "null_latency",
                                    "running_status", "other_identity"])
def test_damaged_copies_of_real_runner_artifacts_are_incomplete(tmp_path: Path, gateway: Any, damage: str) -> None:
    run, spec, corpus = _real_bundle(tmp_path, gateway)
    lines = [json.loads(x) for x in (run / "journal.jsonl").read_text().splitlines() if x.strip()]
    report = json.loads((run / "results.json").read_text())
    settles = [r for r in lines if r.get("type") == "settle"]
    if damage == "drop_one_settle":
        lines.remove(settles[0])
    elif damage == "drop_symmetric":   # the same case removed from BOTH arms: the old checker accepted this
        lines = [r for r in lines if (r.get("case") or r.get("attempt", "::").split(":")[1]) != "h0"]
    elif damage == "duplicate_settle":
        lines.append(settles[0])
    elif damage == "null_latency":
        next(r for r in lines if r.get("type") == "case_result")["latency_ms"] = None
    elif damage == "running_status":
        report["status"] = "INCOMPLETE"
    elif damage == "other_identity":
        report["identity"]["candidate_tree"] = "0" * 40
    (run / "journal.jsonl").write_text("".join(json.dumps(r) + "\n" for r in lines))
    (run / "results.json").write_text(json.dumps(report))
    out = lv.qualify(run, spec, corpus)
    assert out["arms"]["adaptive"]["verdict"] == "INCOMPLETE" and out["evidence_problems"], damage


def test_cli_exit_codes(tmp_path: Path) -> None:
    run, spec, corpus = Bundle(N).write(tmp_path)
    doc = spec_doc(N)
    doc["identity"] = spec.identity
    (tmp_path / "spec.json").write_text(json.dumps(doc))
    assert lv.main([str(run), str(tmp_path / "spec.json"), str(corpus), "--out", str(tmp_path / "q.json")]) == 0
    (tmp_path / "bad.json").write_text("{}")
    assert lv.main([str(run), str(tmp_path / "bad.json"), str(corpus), "--out", str(tmp_path / "q2.json")]) == 2
    (run / "results.json").unlink()
    assert lv.main([str(run), str(tmp_path / "spec.json"), str(corpus), "--out", str(tmp_path / "q3.json")]) == 3


# ── quality-guarded arm receipts (review 36: the new design is a primary candidate) ─────────────────────

POLICY = {"profiles": [{"id": "p", "group": "g", "baseline": "model-b", "baseline_fallbacks": ["model-c"],
                       "qualified": [{"model": "model-a"}]}]}


def quality_bundle(route: Any) -> Bundle:
    b = Bundle(N)
    b.policy = copy.deepcopy(POLICY)
    for r in b.journal:
        if r.get("type") == "case_result" and r["arm"] == "adaptive":
            r["quality_route"] = route(r) if callable(route) else route
    return b


def test_a_quality_arm_served_under_the_frozen_policy_passes_and_reports_its_route_mix(tmp_path: Path) -> None:
    b = quality_bundle(lambda r: "baseline; profile=p; policy=4; reason=no_qualified_model" if r["case"] == "math-0"
                       else "qualified; profile=p; policy=4")
    b.edit(lambda r: r.get("type") == "case_result" and r["arm"] == "adaptive" and r["case"] == "math-0",
           served_model="model-c")                        # a declared baseline fallback
    v = verdict(tmp_path, b, quality_arms=["adaptive"], quality_policy_version=4)
    assert v["verdict"] == "PASS", v
    assert v["checks"]["quality_routes"] == {"qualified": N - 1, "baseline:no_qualified_model": 1}


@pytest.mark.parametrize("route", [None, "qualified; profile=p", "qualified; profile=p; policy=5"])
def test_a_missing_or_foreign_policy_receipt_is_incomplete(tmp_path: Path, route: Any) -> None:
    v = verdict(tmp_path, quality_bundle(route), quality_arms=["adaptive"], quality_policy_version=4)
    assert v["verdict"] == "INCOMPLETE"


def test_a_boundary_breach_fails(tmp_path: Path) -> None:
    b = quality_bundle(lambda r: "outside; profile=p; policy=4" if r["case"] == "math-7" else "qualified; profile=p; policy=4")
    v = verdict(tmp_path, b, quality_arms=["adaptive"], quality_policy_version=4)
    assert v["verdict"] == "FAIL" and any("boundary" in f for f in v["failed"])


@pytest.mark.parametrize("over", [{"quality_arms": ["adaptive"], "quality_policy_version": None},
                                  {"quality_arms": [], "quality_policy_version": 3},
                                  {"quality_arms": ["nobody"], "quality_policy_version": 3}])
def test_quality_arm_declarations_are_strict(over: dict[str, Any]) -> None:
    with pytest.raises(lv.VerdictSpecError):
        lv.parse_spec(spec_doc(10, **over))


def test_exact_rejection_is_the_boundary_size_at_the_margin_and_power_elsewhere() -> None:
    assert lv.exact_rejection(80, 0.07, 0.1, 0.03, 0.05) == pytest.approx(lv.exact_boundary_size(80, 0.1, 0.03, 0.05))
    assert lv.exact_rejection(80, 0.1, 0.1, 0.03, 0.05) > lv.exact_boundary_size(80, 0.1, 0.03, 0.05)


def test_required_pairs_is_the_smallest_n_with_the_exact_power() -> None:
    n = lv.required_pairs(0.1, 0.1, 0.1, 0.05, 0.8)
    assert n is not None
    assert lv.exact_rejection(n, 0.1, 0.1, 0.1, 0.05) >= 0.8 > lv.exact_rejection(n - 1, 0.1, 0.1, 0.1, 0.05)
    assert lv.required_pairs(0.05, 0.1, 0.03, 0.05, 0.8) is None     # true difference already beyond the margin


# ── review 38: a cost is accepted only where the attempt's own record proves it ─────────────────────────

@pytest.mark.parametrize("arm", ["adaptive", "best"])
def test_review38_a_served_answer_with_null_cost_and_no_exposure_is_incomplete(tmp_path: Path, arm: str) -> None:
    v = verdict(tmp_path, Bundle(100).edit(is_type("settle", arm), actual=None, unknown=0))
    assert v["verdict"] == "INCOMPLETE" and any("neither a known cost" in p or "do not show" in p for p in v["problems"])


def test_a_true_known_zero_cost_with_priced_evidence_is_accepted(tmp_path: Path) -> None:
    v = verdict(tmp_path, Bundle(N).edit(is_type("settle", "adaptive", "math-0"), actual=0))
    assert v["problems"] == [] and v["verdict"] == "PASS"


def _retry_after(b: Bundle, first: dict[str, Any], evidence_rows: Any = None) -> Bundle:
    """math-0 of the candidate: a first attempt described by ``first``, then the served retry."""
    i = next(k for k, r in enumerate(b.journal) if r.get("type") == "reserve" and r["attempt"] == "adaptive:math-0:1")
    att1 = [{"type": "reserve", "attempt": "adaptive:math-0:1", "arm": "adaptive", "case": "math-0", "input_tokens": 10,
             "output_tokens": 10, "micros": 1000}]
    if evidence_rows is not None:
        att1.append({"type": "attempt_evidence", "attempt": "adaptive:math-0:1", "request_id": "rq-x", "rows": evidence_rows})
    att1.append({"type": "settle", "attempt": "adaptive:math-0:1", "class": "http_error", **first})
    for r in b.journal[i:i + 3]:
        r["attempt"] = "adaptive:math-0:2"
    b.journal[i:i] = att1
    b.edit(lambda r: r.get("type") == "case_result" and r["arm"] == "adaptive" and r["case"] == "math-0", attempts=2)
    return b


@pytest.mark.parametrize("first, rows", [
    ({"actual": 0, "unknown": 0, "sent": False, "status": None}, None),                          # not sent
    ({"actual": 0, "unknown": 0, "sent": True, "status": 401}, None),                            # door refusal
    ({"actual": None, "unknown": 0, "sent": True, "status": 503}, [[1, "model-a", "NOT_SENT"]]),  # nothing dispatched
])
def test_proven_zero_cost_attempts_are_accepted(tmp_path: Path, first: dict[str, Any], rows: Any) -> None:
    v = verdict(tmp_path, _retry_after(Bundle(N), first, rows))
    assert v["problems"] == [], v["problems"]


@pytest.mark.parametrize("first, rows", [
    ({"actual": 0, "unknown": 0, "sent": False, "status": None, "actual_override": 5}, None),
    ({"actual": 0, "unknown": 0, "sent": True, "status": 503}, None),                            # not a door refusal
    ({"actual": None, "unknown": 0, "sent": True, "status": 503}, [[1, "model-a", "OBSERVED"]]),  # it WAS dispatched
    ({"actual": None, "unknown": 0, "sent": True, "status": 503}, None),                         # no evidence at all
    ({"actual": None, "unknown": 0, "status": 503}, [[1, "model-a", "NOT_SENT"]]),               # no send state
])
def test_unproven_zero_or_null_costs_are_incomplete(tmp_path: Path, first: dict[str, Any], rows: Any) -> None:
    first = dict(first)
    if first.pop("actual_override", None) is not None:
        first["actual"] = 5
    v = verdict(tmp_path, _retry_after(Bundle(N), first, rows))
    assert v["verdict"] == "INCOMPLETE" and v["problems"], v


def test_unknown_exposure_is_accounted_and_fails_the_exposure_rule(tmp_path: Path) -> None:
    v = verdict(tmp_path, Bundle(N).edit(is_type("settle", "adaptive", "math-0"), actual=None, unknown=900))
    assert v["problems"] == [] and v["verdict"] == "FAIL" and any("unknown exposure" in f for f in v["failed"])


@pytest.mark.parametrize("budget", [{"settled_usd": "0"}, {"unknown_exposure_usd": "0.000001"}, {"outstanding_usd": "0.001"},
                                    {"settled_usd": "not-a-number"}])
def test_terminal_budget_totals_must_reconcile_with_the_journal(tmp_path: Path, budget: dict[str, Any]) -> None:
    b = Bundle(N)
    run, spec, corpus = b.write(tmp_path)
    report = json.loads((run / "results.json").read_text())
    report["budget"].update(budget)
    (run / "results.json").write_text(json.dumps(report))
    out = lv.qualify(run, spec, corpus)
    assert out["arms"]["adaptive"]["verdict"] == "INCOMPLETE" and any("budget totals" in p for p in out["evidence_problems"])


# ── exact calibration of the critical value (review 38) ──────────────────────────────────────────────────

def _python_size(n: int, p21: float, margin: float, z_crit: float) -> float:
    """Independent of the vectorised code: scalar statistic, scalar trinomial, plain loops."""
    p12, total = p21 - margin, 0.0
    for b in range(n + 1):
        for c in range(n + 1 - b):
            k = n - b - c
            if lv.tango_z(b, c, n, margin) < z_crit:
                continue
            if (b and p12 <= 0) or (k and p12 + p21 >= 1):
                continue
            lp = math.lgamma(n + 1) - math.lgamma(b + 1) - math.lgamma(c + 1) - math.lgamma(k + 1) \
                + (b * math.log(p12) if b else 0.0) + (c * math.log(p21) if c else 0.0) \
                + (k * math.log(1 - p12 - p21) if k else 0.0)
            total += math.exp(lp)
    return total


@pytest.mark.parametrize("n,margin,level", [(40, 0.03, 0.05), (120, 0.05, 0.05 / 9), (200, 0.03, 0.05 / 21)])
def test_the_proven_bound_dominates_the_exact_size_everywhere_checked(n: int, margin: float, level: float) -> None:
    import random
    cal = lv.calibrate(n, margin, level, 400)
    zc, bound = cal["z_critical"], cal["size_bound"]
    lo, hi = cal["nuisance_range"]
    rng = random.Random(7)
    points = [lo, lo + 1e-6, (lo + hi) / 2, hi - 1e-6, hi] + [rng.uniform(lo, hi) for _ in range(12)]
    for p21 in points:                                   # boundary points: independent pure-python enumeration
        assert _python_size(n, p21, margin, zc) <= bound * (1 + 1e-9) <= level * (1 + 1e-9), p21
    for p21 in (0.1, 0.25, 0.4):                         # interior null points (p12 below the boundary) are lower still
        p12 = (p21 - margin) / 3
        size = sum(math.exp(math.lgamma(n + 1) - math.lgamma(b + 1) - math.lgamma(c + 1) - math.lgamma(n - b - c + 1)
                            + (b * math.log(p12) if b else 0) + c * math.log(p21) + (n - b - c) * math.log(1 - p12 - p21))
                   for b in range(n + 1) for c in range(1, n + 1 - b) if lv.tango_z(b, c, n, margin) >= zc)
        assert size <= bound * (1 + 1e-9)
    for p21 in (hi + 1e-6, (hi + 1) / 2, 0.99):          # the zero-tie edge beyond the corner: p12 = 1 - p21
        p12 = 1 - p21
        edge = sum(math.exp(math.lgamma(n + 1) - math.lgamma(b + 1) - math.lgamma(n - b + 1)
                            + (b * math.log(p12) if b else 0) + (n - b) * math.log(p21))
                   for b in range(n + 1) if lv.tango_z(b, n - b, n, margin) >= zc)
        assert edge <= bound * (1 + 1e-9), p21
    assert cal["b_monotone"] and bound <= level


@pytest.mark.parametrize("n,margin,z_crit,intervals", [(40, 0.03, 1.7, 60), (90, 0.05, 2.2, 80)])
def test_each_interval_bound_covers_the_exact_size_across_its_interval(n: int, margin: float, z_crit: float,
                                                                      intervals: int) -> None:
    # the bound PROPERTY itself, independent of which threshold a calibration then picks
    for lo, hi, bound in lv.interval_size_bounds(n, margin, z_crit, intervals)[::7]:
        for p21 in (lo, (2 * lo + hi) / 3, (lo + hi) / 2, hi):
            assert _python_size(n, p21, margin, z_crit) <= bound * (1 + 1e-9), (lo, hi, p21)


def test_more_intervals_never_loosen_and_the_bound_is_not_liberal() -> None:
    a, b = lv.calibrate(120, 0.03, 0.01, 200), lv.calibrate(120, 0.03, 0.01, 1600)
    assert b["z_critical"] <= a["z_critical"]
    # a finer bound may admit a lower threshold, but its own bound still holds at the level
    assert b["size_bound"] <= 0.01


def test_without_b_monotonicity_no_threshold_is_claimed(monkeypatch: pytest.MonkeyPatch) -> None:
    real = lv._z_of
    monkeypatch.setattr(lv, "_z_of", lambda b, c, n, m: real(b, c, n, m) - 2.0 * b)   # Z now FALLS as b rises
    cal = lv.calibrate(40, 0.03, 0.05, 50)
    assert cal["z_critical"] == math.inf             # nothing is claimed


def test_the_membership_check_rejects_a_non_monotone_region_and_accepts_the_real_one() -> None:
    import numpy as np
    b, c, z = lv._support(30, 0.03)
    zc = lv.calibrate(30, 0.03, 0.05, 200)["z_critical"]
    assert lv._region_monotone(b, c, z, zc, 30, 0.03, lv._z_of)
    # a statistic that drops one point's successor below the threshold: membership is no longer an upper set in b
    target = next(i for i in range(len(z)) if z[i] >= zc and b[i] + 1 + c[i] <= 30)
    tb, tc = b[target] + 1, c[target]

    def broken(bb: Any, cc: Any, n: int, m: float) -> Any:
        out = lv._z_of(bb, cc, n, m)
        return np.where((bb == tb) & (cc == tc), zc - 1e-15, out)
    assert not lv._region_monotone(b, c, z, zc, 30, 0.03, broken)


def test_vectorised_statistic_equals_the_scalar_one() -> None:
    b, c, z = lv._support(60, 0.03)
    for i in range(0, len(z), 97):
        assert z[i] == pytest.approx(lv.tango_z(int(b[i]), int(c[i]), 60, 0.03), rel=1e-12)


def test_a_tampered_calibration_receipt_is_incomplete(tmp_path: Path) -> None:
    b = Bundle(N)
    run, spec, corpus = b.write(tmp_path)
    doc = spec_doc(N)
    doc["identity"] = spec.identity
    doc["calibration"] = [dict(doc["calibration"][0], z_critical=1.0)]
    out = lv.qualify(run, lv.parse_spec(doc), corpus)
    assert out["arms"]["adaptive"]["verdict"] == "INCOMPLETE" and any("does not reproduce" in p for p in out["evidence_problems"])


@pytest.mark.parametrize("bad", ["missing", "margin", "level", "extra_key"])
def test_calibration_receipts_must_match_the_design(bad: str) -> None:
    doc = spec_doc(10, ("math", "knowledge"))
    r = doc["calibration"][0]
    if bad == "missing":
        doc["calibration"] = []
    elif bad == "margin":
        r["margin"] = 0.05
    elif bad == "level":
        r["level"] = 0.05
    else:
        r["note"] = "x"
    with pytest.raises(lv.VerdictSpecError):
        lv.parse_spec(doc)


def test_the_verdict_uses_the_exact_threshold_not_the_normal_one(tmp_path: Path) -> None:
    from statistics import NormalDist
    n, level = 300, 0.05 / 9
    zn, ze = NormalDist().inv_cdf(1 - level), _cal(n, 0.03, level)
    assert ze > zn
    hit = next(((b, c) for b in range(0, 40) for c in range(0, 40) if zn <= lv.tango_z(b, c, n, 0.03) < ze), None)
    assert hit is not None, "no outcome between the two thresholds at this n"
    b, c = hit
    bundle = Bundle(n, arm_pass=lambda i: not (b <= i < b + c), base_pass=lambda i: i >= b)
    v = verdict(tmp_path, bundle, family_size=9)
    q = v["checks"]["quality"]["math"]
    assert (q["arm_only_pass"], q["baseline_only_pass"]) == (b, c)
    assert zn <= q["tango_z"] < ze and not q["pass"], q


# ── E-1: served model against the promoted policy, not the disclosure text alone ─────────────────────────

@pytest.mark.parametrize("route, served", [("qualified; profile=p; policy=4", "model-b"),       # baseline model, says qualified
                                           ("baseline; profile=p; policy=4; reason=x", "model-a")])  # qualified model, says baseline
def test_a_disclosure_the_policy_does_not_allow_for_the_served_model_fails(tmp_path: Path, route: str, served: str) -> None:
    b = quality_bundle("qualified; profile=p; policy=4")
    b.edit(lambda r: r.get("type") == "case_result" and r["arm"] == "adaptive" and r["case"] == "math-5",
           quality_route=route, served_model=served)
    v = verdict(tmp_path, b, quality_arms=["adaptive"], quality_policy_version=4)
    assert v["verdict"] == "FAIL" and v["checks"]["quality_routes"].get("ineligible") == 1


@pytest.mark.parametrize("damage", ["unknown_profile", "no_file", "tampered", "other_version"])
def test_policy_evidence_that_cannot_support_the_check_is_incomplete(tmp_path: Path, damage: str) -> None:
    b = quality_bundle("qualified; profile=p; policy=4")
    if damage == "unknown_profile":
        b.edit(lambda r: r.get("type") == "case_result" and r["arm"] == "adaptive" and r["case"] == "math-2",
               quality_route="qualified; profile=zz; policy=4")
    run, spec, corpus = b.write(tmp_path, quality_arms=["adaptive"], quality_policy_version=4)
    if damage == "no_file":
        (run / "quality-policy.json").unlink()
    elif damage == "tampered":
        doc = json.loads((run / "quality-policy.json").read_text())
        doc["profiles"][0]["qualified"].append({"model": "model-b"})
        (run / "quality-policy.json").write_text(json.dumps(doc))
    elif damage == "other_version":
        text = (run / "journal.jsonl").read_text().replace('"version": 4', '"version": 3')
        (run / "journal.jsonl").write_text(text)
    out = lv.qualify(run, spec, corpus)
    assert out["arms"]["adaptive"]["verdict"] == "INCOMPLETE" and out["evidence_problems"], damage


def test_a_real_quality_arm_run_satisfies_the_contract_end_to_end(tmp_path: Path, gateway: Any) -> None:
    corpus = [{"id": f"h{i}", "split": "held_out", "stratum": "plain", "messages": [{"role": "user", "content": f"q-h{i}"}],
               "grader": {"kind": "exact", "value": "yes"}} for i in range(6)]
    gateway.answers = {f"q-h{i}": "yes" for i in range(6)}
    arms = [{"name": "best", "model": "model-a", "candidates": ["model-a"]},
            {"name": "adaptive", "model": "quality-group", "candidates": ["model-a", "model-b"], "quality_mode": True}]
    s = tlr.setup(tmp_path, gateway, corpus=corpus,
                  spec=tlr.spec_doc(stage="held_out", splits=["held_out"], frozen=True, arms=arms))
    report = tlr.go(s)
    assert report["status"] == "COMPLETE", report
    doc = spec_doc(6, ("plain",), quality_arms=["adaptive"], quality_policy_version=1)
    doc["identity"] = dict(report["identity"])
    out = lv.qualify(Path(s.out), lv.parse_spec(doc), tmp_path / "corpus.jsonl")
    assert out["evidence_problems"] == [], out["evidence_problems"]
    assert out["arms"]["adaptive"]["checks"]["quality_routes"] == {"qualified": 6}



def test_verdict_membership_uses_the_calibration_statistic_bit_for_bit() -> None:
    import numpy as np
    b, c, z = lv._support(80, 0.03)
    for i in range(0, len(z), 211):
        one = lv._z_of(np.array([b[i]]), np.array([c[i]]), 80, 0.03)[0]
        assert one == z[i]                                   # identical, not approximately equal


# ── campaign 61: the dispatch-order journal record is part of the evidence contract ──────────────────────────────

def test_a_duplicated_or_late_order_record_is_an_evidence_problem(tmp_path: Path, gateway: Any) -> None:
    run, spec, corpus = _real_bundle(tmp_path, gateway)
    lines = (run / "journal.jsonl").read_text().splitlines()
    order = next(x for x in lines if json.loads(x).get("type") == "order")
    (run / "journal.jsonl").write_text("\n".join(lines + [order]) + "\n")     # a second order record, after reservations
    out = lv.qualify(run, spec, corpus)
    assert any("order record" in p for p in out["evidence_problems"]), out["evidence_problems"]


def test_an_order_record_for_another_population_is_an_evidence_problem(tmp_path: Path, gateway: Any) -> None:
    run, spec, corpus = _real_bundle(tmp_path, gateway)
    recs = [json.loads(x) for x in (run / "journal.jsonl").read_text().splitlines() if x.strip()]
    for r in recs:
        if r.get("type") == "order":
            r["pairs"] += 1
    (run / "journal.jsonl").write_text("".join(json.dumps(r, sort_keys=True) + "\n" for r in recs))
    out = lv.qualify(run, spec, corpus)
    assert any("order record malformed or not this population" in p for p in out["evidence_problems"]), out["evidence_problems"]



# ── campaign 61: the absolute accuracy floor ────────────────────────────────────────────────────────────────────

def test_cp_lower_one_sided_matches_known_values() -> None:
    assert lv.cp_lower_one_sided(0, 50, 0.05) == 0.0
    assert abs(lv.cp_lower_one_sided(10, 10, 0.05) - 0.05 ** (1 / 10)) < 1e-9     # k = n: alpha^(1/n)
    # reference: scipy 1.17.1 stats.beta.ppf(0.05, 93, 8) = 0.8725419844170297 (computed on the host, campaign 61)
    assert abs(lv.cp_lower_one_sided(93, 100, 0.05) - 0.8725419844170297) < 1e-6
    with pytest.raises(ValueError):
        lv.cp_lower_one_sided(5, 4, 0.05)


def test_the_floor_is_a_separate_gate_that_a_good_paired_result_does_not_waive(tmp_path: Path) -> None:
    # arm and baseline identical (paired margin satisfied), both at 80%: the 90% floor fails the arm
    b = Bundle(400, arm_pass=lambda i: i % 5 != 0, base_pass=lambda i: i % 5 != 0)
    run, spec, corpus = b.write(tmp_path / "low", accuracy_floor=0.90)
    out = lv.qualify(run, spec, corpus)
    assert out["arms"]["adaptive"]["checks"]["accuracy_floor"]["pass"] is False
    assert any("accuracy floor" in f for f in out["arms"]["adaptive"]["failed"])


def test_the_floor_passes_when_the_lower_bound_clears_it(tmp_path: Path) -> None:
    b = Bundle(400)                                         # every case passes: the lower bound is 0.05^(1/400) ~ 0.9925
    run, spec, corpus = b.write(tmp_path / "high", accuracy_floor=0.90)
    out = lv.qualify(run, spec, corpus)
    assert out["arms"]["adaptive"]["checks"]["accuracy_floor"]["pass"] is True


@pytest.mark.parametrize("bad", [0, 1, 1.5, -0.1, "0.9", True])
def test_an_invalid_floor_is_refused(bad: Any) -> None:
    with pytest.raises(lv.VerdictSpecError):
        lv.parse_spec(spec_doc(10, accuracy_floor=bad))


def test_without_a_floor_the_verdict_is_unchanged(tmp_path: Path) -> None:
    b = Bundle(400, arm_pass=lambda i: i % 5 != 0, base_pass=lambda i: i % 5 != 0)
    run, spec, corpus = b.write(tmp_path / "nofloor")
    out = lv.qualify(run, spec, corpus)
    assert "accuracy_floor" not in out["arms"]["adaptive"]["checks"]
