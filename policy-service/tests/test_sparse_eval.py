"""Integrity of the sparse-feedback evaluator (quality-guarded routing S1; acceptance AQ01-AQ09).

These pin the evaluator's REFUSALS and ACCOUNTING, which is what makes its numbers mean anything: the
learner cannot see hidden outcomes, a synthetic run cannot claim live evidence, a replay cannot invent
counterfactuals, and "posted" is never reported as "applied".
"""
from __future__ import annotations

import dataclasses
import json
from pathlib import Path

import pytest

from policy_service.sparse_eval import feedback as fb
from policy_service.sparse_eval.learners import DecisionView
from policy_service.sparse_eval.live import LiveRefused, from_gateway_response, require_permit
from policy_service.sparse_eval.matrix import expand, load_spec
from policy_service.sparse_eval.replay import (
    TraceRow,
    UnsupportedCounterfactual,
    estimate_counterfactual,
    summarize_observed,
)
from policy_service.sparse_eval.runner import LeakageRefused, LiveModeRefused, RunConfig, run
from policy_service.sparse_eval.world import WORLDS, Oracle

SHORT = 400


def cfg(**kw: object) -> RunConfig:
    base: dict[str, object] = dict(world="cheap_fails_hard", learner="thompson",
                                   feedback=fb.FeedbackConfig(rate=0.1), seed=7, decisions=SHORT)
    base.update(kw)
    return RunConfig(**base)  # type: ignore[arg-type]


# ── AQ06: leakage ─────────────────────────────────────────────────────────────

def test_a_learner_offered_the_full_hidden_table_is_refused() -> None:
    with pytest.raises(LeakageRefused, match="not an online sparse-feedback experiment"):
        run(cfg(learner_view="full_table"))


def test_the_decision_view_carries_only_what_the_gateway_knows_before_deciding() -> None:
    """Adding a field to DecisionView is adding a leakage channel; this list is deliberate."""
    assert [f.name for f in dataclasses.fields(DecisionView)] == ["task_type", "log_prompt_length"]


def test_correctness_never_enters_the_completion_reward() -> None:
    """The completion reward is a function of operational fields only: two served rows that differ ONLY in
    hidden success must yield the same learner observation. Checked through the real runner by flipping
    the hidden table and comparing the learner's published posteriors with ratings off."""
    a = run(cfg(feedback=fb.FeedbackConfig(rate=0.0), decisions=200))
    original = Oracle.__init__

    def flipped(self: Oracle, world, n, seed):  # type: ignore[no-untyped-def]
        original(self, world, n, seed)
        self._table = [{arm: dataclasses.replace(o, success=not o.success) for arm, o in row.items()}
                       for row in self._table]

    Oracle.__init__ = flipped  # type: ignore[method-assign]
    try:
        b = run(cfg(feedback=fb.FeedbackConfig(rate=0.0), decisions=200))
    finally:
        Oracle.__init__ = original  # type: ignore[method-assign]
    assert a.posterior_summary == b.posterior_summary
    assert a.selection == b.selection
    assert a.true_success != b.true_success  # the evaluator DID see the flip


# ── AQ09: synthetic is never live ────────────────────────────────────────────

def test_live_mode_is_refused_by_the_synthetic_runner() -> None:
    with pytest.raises(LiveModeRefused):
        run(cfg(mode="live"))


def test_every_result_is_labelled_synthetic_and_not_qualifying() -> None:
    r = run(cfg())
    assert r.mode == "synthetic"
    assert r.qualification == "not_applicable_synthetic"


def test_live_needs_a_real_enabled_permit(tmp_path: Path) -> None:
    with pytest.raises(LiveRefused):
        require_permit(None)
    example = Path("/path/to/private-fixture"
                   "05-RUN-PERMIT.example.json")
    permit = json.loads(example.read_text()) if example.exists() else {"example_only": True}
    p = tmp_path / "permit.json"
    p.write_text(json.dumps(permit))
    with pytest.raises(LiveRefused, match="example"):
        require_permit(str(p))
    permit["example_only"] = False
    p.write_text(json.dumps(permit))
    with pytest.raises(LiveRefused, match="not enabled"):
        require_permit(str(p))


def test_a_live_observation_must_come_from_a_gateway_response() -> None:
    with pytest.raises(LiveRefused, match="x-provider-model"):
        from_gateway_response("c1", 200, {"X-Pointsman-Request-ID": "r"}, quality_mode=False, label=True)
    with pytest.raises(LiveRefused, match="x-quality-route"):
        from_gateway_response("c1", 200, {"X-Provider-Model": "m", "X-Pointsman-Request-ID": "r"},
                              quality_mode=True, label=True)
    ok = from_gateway_response("c1", 200, {"X-Provider-Model": "m", "X-Pointsman-Request-ID": "r",
                                           "X-Quality-Route": "qualified"}, quality_mode=True, label=None)
    assert ok.served_model == "m" and ok.mode == "live"


def test_the_live_seam_computes_no_route() -> None:
    """Structural: the live module imports nothing that selects an arm."""
    source = Path(__file__).resolve().parents[1].joinpath("policy_service", "sparse_eval", "live.py").read_text()
    for forbidden in ("learners", "ThompsonPolicy", "LinTSPolicy", "select(", "runner"):
        assert forbidden not in source, forbidden


# ── AQ07: receipts ───────────────────────────────────────────────────────────

def test_receipt_stages_reconcile_under_every_delivery_fault() -> None:
    r = run(cfg(feedback=fb.FeedbackConfig(rate=1.0, loss=0.2, duplicate=0.3, max_delay=40, revise=0.2,
                                           reorder=True)))
    rc = r.receipts
    assert r.reconcile_problems == []
    assert rc["feedback_attempted"] == SHORT
    assert rc["feedback_lost"] > 0 and rc["feedback_duplicate_posts"] > 0 and rc["feedback_not_applied"] > 0
    # posted is not applied: every stage differs from its neighbour under faults
    assert rc["feedback_posts"] > rc["feedback_applied"]
    assert rc["decisions_with_applied_feedback"] == rc["feedback_attempted"] - rc["feedback_lost"]


def test_a_duplicate_posts_ack_says_applied_but_applies_nothing() -> None:
    r = run(cfg(feedback=fb.FeedbackConfig(rate=1.0, duplicate=1.0)))
    rc = r.receipts
    assert rc["feedback_duplicate_posts"] == SHORT
    assert rc["feedback_duplicate_acks_saying_applied"] == SHORT   # the learner repeats the original ack
    assert rc["feedback_applied"] == SHORT                           # ...and applied each rating once
    assert rc["decisions_with_applied_feedback"] == SHORT


def test_zero_feedback_applies_zero_ratings_and_zero_quality_mass() -> None:
    r = run(cfg(feedback=fb.FeedbackConfig(rate=0.0)))
    assert r.receipts["feedback_applied"] == 0
    assert r.quality_mass_share == 0.0
    assert r.applied_feedback_fraction == 0.0


# ── AQ05: self-selected ratings ──────────────────────────────────────────────

def test_rated_shares_are_labelled_non_representative_with_per_cell_coverage() -> None:
    r = run(cfg(feedback=fb.FeedbackConfig(rate=0.3, mechanism="positive_only")))
    cells = [c for arms in r.rating_coverage.values() for c in arms.values()]
    assert cells
    for c in cells:
        assert c["representative"] == 0.0
        assert 0.0 <= c["coverage"] <= 1.0
        assert c["rated_positive_share"] == 1.0   # positive-only: rated mean says 100%...
    assert r.true_success["all"] < 1.0            # ...the truth does not


def test_mechanisms_shape_attempt_probability() -> None:
    assert fb.FeedbackConfig(rate=0.1, mechanism="dissatisfied").attempt_probability(False, "arm-a") == pytest.approx(0.4)
    assert fb.FeedbackConfig(rate=0.1, mechanism="dissatisfied").attempt_probability(True, "arm-a") == pytest.approx(0.05)
    assert fb.FeedbackConfig(rate=0.1, mechanism="positive_only").attempt_probability(False, "arm-a") == 0.0
    assert fb.FeedbackConfig(rate=0.1, mechanism="arm_dependent").attempt_probability(True, "arm-b") == pytest.approx(0.05)
    with pytest.raises(ValueError):
        fb.FeedbackConfig(rate=float("nan"))
    with pytest.raises(ValueError):
        fb.FeedbackConfig(rate=0.1, mechanism="silent_means_happy")


# ── AQ08: frozen replay ──────────────────────────────────────────────────────

def test_replay_refuses_counterfactuals_without_marginal_propensities() -> None:
    trace = [TraceRow("d1", "code", "arm-a", True, 0.001, 1 / 3, "branch_conditional"),
             TraceRow("d2", "code", "arm-a", None, 0.001, 0.5, "marginal")]
    with pytest.raises(UnsupportedCounterfactual, match="not a marginal"):
        estimate_counterfactual(trace, lambda r: "arm-b")
    with pytest.raises(UnsupportedCounterfactual, match="unlabelled"):
        estimate_counterfactual(trace[1:], lambda r: "arm-a")
    summary = summarize_observed(trace)
    assert summary.labelled == 1 and summary.labelled_share == 0.5
    assert "no statement about any other policy" in summary.claim


def test_ips_is_computed_only_on_its_supported_case() -> None:
    trace = [TraceRow("d1", "code", "arm-a", True, None, 0.5, "marginal"),
             TraceRow("d2", "code", "arm-b", False, None, 0.5, "marginal")]
    assert estimate_counterfactual(trace, lambda r: "arm-a") == pytest.approx(1.0)


# ── AQ01-AQ04 shape: the matrix ──────────────────────────────────────────────

def test_the_preregistered_matrix_covers_every_declared_cell_and_seed() -> None:
    spec, sha = load_spec()
    runs = expand(spec)
    assert len(sha) == 64
    rates = {c.feedback.rate for b, c in runs if b == "rate_sweep"}
    assert rates == {0.0, 0.001, 0.01, 0.05, 0.1, 1.0}
    assert {c.learner for _, c in runs} == {"thompson", "lints"}
    assert {c.world for _, c in runs} == set(WORLDS)
    assert {c.feedback.mechanism for _, c in runs} == set(fb.MECHANISMS)
    assert len({c.seed for _, c in runs}) == 5
    assert len(runs) == 510


def test_a_run_is_deterministic_for_its_seed() -> None:
    assert run(cfg(decisions=150)).selection == run(cfg(decisions=150)).selection
    assert run(cfg(decisions=150)).selection != run(cfg(decisions=150, seed=8)).selection


def test_full_feedback_in_the_cheap_is_best_world_does_not_drive_traffic_to_expensive_arms() -> None:
    """The opposite world: a harness that only 'works' by preferring expensive arms fails here."""
    r = run(cfg(world="cheap_is_best", feedback=fb.FeedbackConfig(rate=1.0), decisions=1500))
    code = r.late_window_selection.get("code", {})
    assert code.get("arm-a", 0) > code.get("arm-b", 0)
