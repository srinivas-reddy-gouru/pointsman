"""R2 acceptance (3): the logged tuple is SUFFICIENT for OPE — SNIPS on a synthetic logged
dataset recovers the KNOWN value of a target policy within tolerance. Plus the Thompson
propensity reconstruction (acceptance (2): posteriors reconstruct a valid distribution)."""
from __future__ import annotations

import json

import pytest
from numpy.random import default_rng

from policy_service.ope import ips, snips, thompson_propensity

ARMS = ["arm-a", "arm-b"]
TRUE_MEAN_REWARD = {"arm-a": 0.8, "arm-b": 0.2}
LOGGING_POLICY = {"arm-a": 0.7, "arm-b": 0.3}   # weighted-random: propensity exactly known


def synthetic_log(n: int, seed: int) -> list[dict]:
    """What the gateway's decision_log produces: action, candidates, propensity, reward."""
    rng = default_rng(seed)
    rows = []
    for _ in range(n):
        action = "arm-a" if rng.random() < LOGGING_POLICY["arm-a"] else "arm-b"
        reward = 1.0 if rng.random() < TRUE_MEAN_REWARD[action] else 0.0   # Bernoulli reward
        rows.append({
            "action": action,
            "candidates": ARMS,
            "propensity": LOGGING_POLICY[action],
            "reward": reward,
        })
    return rows


def test_snips_recovers_a_known_target_policy_value() -> None:
    rows = synthetic_log(20_000, seed=11)

    # Target policy 1: always play arm-a → true value 0.8.
    always_a = snips(rows, lambda row: 1.0 if row["action"] == "arm-a" else 0.0)
    assert always_a == pytest.approx(TRUE_MEAN_REWARD["arm-a"], abs=0.02)

    # Target policy 2: uniform over both arms → true value 0.5·0.8 + 0.5·0.2 = 0.5.
    uniform = snips(rows, lambda row: 0.5)
    assert uniform == pytest.approx(0.5, abs=0.02)

    # IPS agrees in expectation (higher variance — looser tolerance).
    assert ips(rows, lambda row: 0.5) == pytest.approx(0.5, abs=0.05)


def test_snips_rejects_invalid_propensities_loudly() -> None:
    bad = [{"action": "a", "candidates": ["a"], "propensity": 0.0, "reward": 1.0}]
    with pytest.raises(ValueError):
        snips(bad, lambda row: 1.0)


def test_thompson_propensity_reconstructs_from_logged_posteriors() -> None:
    # Near-certain winner: propensity of the dominant arm ≈ 1.
    dominant = thompson_propensity(
        {"w": {"alpha": 999.0, "beta": 1.0}, "l": {"alpha": 1.0, "beta": 999.0}}, "w")
    assert dominant > 0.999

    # Symmetric posteriors: each arm wins the draw half the time — a VALID distribution.
    p_a = thompson_propensity(
        {"a": {"alpha": 2.0, "beta": 2.0}, "b": {"alpha": 2.0, "beta": 2.0}}, "a", seed=3)
    p_b = thompson_propensity(
        {"a": {"alpha": 2.0, "beta": 2.0}, "b": {"alpha": 2.0, "beta": 2.0}}, "b", seed=3)
    assert p_a == pytest.approx(0.5, abs=0.01)
    assert p_a + p_b == pytest.approx(1.0, abs=1e-9)   # same seed → complementary by construction

    # And the reconstruction plugs straight into SNIPS: a Thompson-logged row becomes usable.
    rows = [{"action": "a", "candidates": ["a", "b"], "propensity": p_a, "reward": 1.0}]
    assert snips(rows, lambda row: 1.0) == 1.0


# ── accountable-learning contract, section 8 (17 Oct 2026): one reward definition per estimate ──────────


def _row(semantics: str | None, reward: float | None = 1.0) -> dict[str, object]:
    context = None if semantics is None else json.dumps({"v": 3, "learning_semantics": semantics})
    return {"action": "a", "candidates": ["a", "b"], "propensity": 0.5, "reward": reward, "context": context}


def test_a_cohort_mixing_learning_semantics_is_refused_not_averaged() -> None:
    from policy_service.ope import UnsupportedEstimate, ips, learning_semantics, snips
    assert learning_semantics(_row(None)) == "ts1", "every record before v3 was learned under ts1"
    assert learning_semantics(_row("ts2")) == "ts2"
    for estimator in (ips, snips):
        with pytest.raises(UnsupportedEstimate, match="mixes learning semantics"):
            estimator([_row("ts2"), _row(None)], lambda r: 1.0)
        assert estimator([_row("ts2"), _row("ts2", 0.0)], lambda r: 1.0) >= 0.0


def test_a_row_without_an_observed_reward_is_refused_never_read_as_zero() -> None:
    from policy_service.ope import UnsupportedEstimate, snips
    with pytest.raises(UnsupportedEstimate, match="no observed reward"):
        snips([_row("ts2"), _row("ts2", None)], lambda r: 1.0)
