"""Accountable learning (audit of 17 October 2026, items A2, A4, A5 and the attempt-identity finding).

Each test states the contract the learner must keep. Written first against the candidate's existing API so the defects
are shown failing before any production change; the guards (idle-arm forgetting, genuine degradation detection) pass
on both sides and prove the repair keeps what already worked.
"""
from __future__ import annotations

import pytest

from policy_service.bandits.store import BanditStore
from policy_service.bandits.thompson_registry import ThompsonRegistry
from policy_service.settings import LearnerSettings


def _registry(tmp_path, name: str, **settings: object) -> ThompsonRegistry:
    return ThompsonRegistry(BanditStore(str(tmp_path / f"{name}.db")), LearnerSettings(**settings))


def _arm(r: ThompsonRegistry, key: str, arm: str) -> dict:
    return r.parameters_doc()["keys"][key]["arms"][arm]


def _state(r: ThompsonRegistry, key: str, arm: str) -> tuple[float, float, int]:
    return r._samplers[key].state(arm)


# ── A4: the reset hazard ──────────────────────────────────────────────────────────────────────────


def test_zero_influence_feedback_changes_nothing_and_cannot_reset(tmp_path) -> None:
    """The audit's candidate reproduction: 200 good completions, then twenty zero-weight feedback events. Zero influence
    must mean exactly that - no posterior change, no pulls, no aging, no detector movement, no reset."""
    r = _registry(tmp_path, "zero", bandit_changepoint_enabled=True)
    for i in range(200):
        r.update("t", "code", "a", 1.0, decision_id=f"good-{i}")
    before = _state(r, "t:code", "a")
    points_before = r.parameters_doc()["change_points"]
    for i in range(20):
        r.update("t", "code", "a", 0.0, weight=0.0, signal_kind="feedback", decision_id=f"good-{i}")
    assert r.parameters_doc()["change_points"] == points_before, "a zero-influence event reset the arm"
    assert _state(r, "t:code", "a") == before, "a zero-influence event moved alpha, beta or pulls"


def test_late_feedback_never_drives_the_operational_change_detector(tmp_path) -> None:
    """A rating is a late correction of an old decision, not a fresh observation of the provider now. A flood of negative
    ratings on healthy completions must not be read as a provider degradation."""
    r = _registry(tmp_path, "flood", bandit_changepoint_enabled=True)
    for i in range(200):
        r.update("t", "code", "a", 1.0, decision_id=f"ok-{i}")
    for i in range(60):
        r.update("t", "code", "a", 0.0, weight=1.0, signal_kind="feedback", decision_id=f"ok-{i}")
    assert r.parameters_doc()["change_points"] == 0


def test_a_genuine_run_of_terminal_failures_is_still_detected(tmp_path) -> None:
    """Guard: the repair must not blind the detector. Fresh terminal failures after a healthy period are a change."""
    r = _registry(tmp_path, "real", bandit_changepoint_enabled=True)
    for i in range(200):
        r.update("t", "code", "a", 1.0, decision_id=f"ok-{i}")
    for i in range(60):
        r.update("t", "code", "a", 0.0, signal_kind="failure", decision_id=f"down-{i}")
    assert r.parameters_doc()["change_points"] >= 1


# ── A2: a rating is not many observations ─────────────────────────────────────────────────────────


@pytest.mark.xfail(strict=True, reason="ts2 semantics (Phase 2): proven red on 60e438ad, fixed by the new rule")
def test_one_request_and_its_rating_are_one_unit_of_evidence(tmp_path) -> None:
    """The audit's reproduction: one completion plus one rating at the maximum preference weight produced posterior mass
    102. Preference changes what the decision is worth, not how many independent answers were seen."""
    r = _registry(tmp_path, "unit", bandit_decay_gamma=1.0, bandit_posterior_cap=1_000_000)
    r.update("t", "code", "a", 1.0, decision_id="one-request")
    r.update("t", "code", "a", 1.0, weight=99, signal_kind="feedback", decision_id="one-request")
    alpha, beta, _ = _state(r, "t:code", "a")
    assert alpha + beta - 2.0 <= 1.0 + 1e-9, f"one decision became {alpha + beta - 2.0:.1f} units of evidence"


def test_independent_requests_still_add_evidence(tmp_path) -> None:
    """Guard: bounding a decision's contribution must not stop genuine new decisions from counting."""
    r = _registry(tmp_path, "many", bandit_decay_gamma=1.0, bandit_posterior_cap=1_000_000)
    for i in range(10):
        r.update("t", "code", "a", 1.0, decision_id=f"req-{i}")
    alpha, beta, pulls = _state(r, "t:code", "a")
    assert abs(alpha + beta - 2.0 - 10.0) < 1e-9 and pulls == 10


# ── A2b: distinct failed attempts are distinct observations ───────────────────────────────────────


@pytest.mark.xfail(strict=True, reason="ts2 semantics (Phase 2): proven red on 60e438ad, fixed by the new rule")
def test_two_failed_attempts_of_one_decision_on_two_arms_are_two_observations(tmp_path) -> None:
    """The ladder tried arm x, then arm y, both failed, then arm z served. x and y each failed once; neither failure may be
    refused as a conflicting duplicate of the other."""
    r = _registry(tmp_path, "attempts", bandit_decay_gamma=1.0)
    r.update("t", "code", "x", 0.0, signal_kind="failure", decision_id="d-1")
    r.update("t", "code", "y", 0.0, signal_kind="failure", decision_id="d-1")
    r.update("t", "code", "z", 1.0, signal_kind="completion", decision_id="d-1")
    for arm in ("x", "y"):
        alpha, beta, pulls = _state(r, "t:code", arm)
        assert pulls == 1 and abs(beta - 2.0) < 1e-9, f"arm {arm} did not learn its failure"


# ── A5: one aging rule ───────────────────────────────────────────────────────────────────────────


def test_an_idle_arm_forgets_toward_the_prior(tmp_path) -> None:
    """Guard (already true on the candidate; the audit's claim is obsolete here): an arm nobody chooses decays toward
    Beta(1,1), not toward zero mass, and is not left unchanged."""
    r = _registry(tmp_path, "idle", bandit_decay_gamma=0.999)
    r.seed({"t:code": {"idle": 0.1}}, strength=100)
    for i in range(1000):
        r.update("t", "code", "active", 1.0, decision_id=f"active-{i}")
    alpha, beta, _ = _state(r, "t:code", "idle")
    assert (alpha, beta) != (11.0, 91.0)
    assert alpha > 1.0 and beta > 1.0
    assert abs((alpha - 1.0) / (beta - 1.0) - 10.0 / 90.0) < 1e-6, "aging changed the idle arm's mean"


@pytest.mark.xfail(strict=True, reason="ts2 semantics (Phase 2): proven red on 60e438ad, fixed by the new rule")
def test_the_observed_arm_and_its_siblings_age_by_the_same_prior_preserving_rule(tmp_path) -> None:
    """Both arms start with the same evidence. One observation of 'a' must age 'a' exactly as it ages its sibling 'b'
    (evidence relative to Beta(1,1) times gamma), and then add one unit to 'a'."""
    gamma = 0.9
    r = _registry(tmp_path, "rule", bandit_decay_gamma=gamma, bandit_posterior_cap=1_000_000,
                  bandit_changepoint_enabled=False)
    r.seed({"t:code": {"a": 0.5, "b": 0.5}}, strength=10)
    ea0 = sum(_state(r, "t:code", "a")[:2]) - 2.0
    eb0 = sum(_state(r, "t:code", "b")[:2]) - 2.0
    r.update("t", "code", "a", 1.0, decision_id="tick")
    ea1 = sum(_state(r, "t:code", "a")[:2]) - 2.0
    eb1 = sum(_state(r, "t:code", "b")[:2]) - 2.0
    assert abs(eb1 - gamma * eb0) < 1e-9
    assert abs(ea1 - (gamma * ea0 + 1.0)) < 1e-9, f"the observed arm aged differently: {ea1} vs {gamma * ea0 + 1.0}"
