"""Accountable learning (audit of 17 October 2026, items A2, A4, A5 and the attempt-identity finding).

Each test states the contract the learner must keep. Written first against the candidate's existing API so the defects
are shown failing before any production change; the guards (idle-arm forgetting, genuine degradation detection) pass
on both sides and prove the repair keeps what already worked.

The zero-influence and detector-input rules below apply to BOTH semantics (they remove a hazard rather than change a
meaning). The one-unit-per-decision, per-attempt identity and one-aging-rule regressions, recorded red on 60e438ad with
the legacy API, live in test_ts2_semantics.py: a ts1 key keeps its recorded weighted meaning by design.
"""
from __future__ import annotations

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


def test_independent_requests_still_add_evidence(tmp_path) -> None:
    """Guard: bounding a decision's contribution must not stop genuine new decisions from counting."""
    r = _registry(tmp_path, "many", bandit_decay_gamma=1.0, bandit_posterior_cap=1_000_000)
    for i in range(10):
        r.update("t", "code", "a", 1.0, decision_id=f"req-{i}")
    alpha, beta, pulls = _state(r, "t:code", "a")
    assert abs(alpha + beta - 2.0 - 10.0) < 1e-9 and pulls == 10


# ── A2b: distinct failed attempts are distinct observations ───────────────────────────────────────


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


