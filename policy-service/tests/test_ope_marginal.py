"""AQ48: an exploration branch's probability is never exported as the whole policy's probability."""
from __future__ import annotations

import numpy as np
import pytest

from policy_service.ope import UnsupportedEstimate, ips, marginal_propensity

SKEWED = {"a": {"alpha": 40.0, "beta": 10.0}, "b": {"alpha": 10.0, "beta": 40.0}, "c": {"alpha": 20.0, "beta": 20.0}}


def simulate_policy(floor: float, n: int = 200_000, seed: int = 3) -> dict[str, float]:
    """The deployed policy, end to end: the floor branch picks uniformly, otherwise the Thompson argmax."""
    rng = np.random.default_rng(seed)
    arms = list(SKEWED)
    counts = dict.fromkeys(arms, 0)
    for _ in range(n):
        if rng.random() < floor:
            counts[arms[int(rng.integers(0, len(arms)))]] += 1
        else:
            draws = {a: rng.beta(p["alpha"], p["beta"]) for a, p in SKEWED.items()}
            counts[max(draws, key=draws.__getitem__)] += 1
    return {a: c / n for a, c in counts.items()}


def row(action: str, provenance: str, propensity: float | None, floor: float) -> dict[str, object]:
    return {"strategy": "bandit", "action": action, "provenance": provenance, "propensity": propensity,
            "posteriors": SKEWED, "reward": 1.0,
            "context": {"v": 2, "selection_weights": {"a": 1.0, "b": 1.0, "c": 1.0}, "exploration_floor": floor}}


def test_a_floor_rows_logged_one_over_n_is_not_the_marginal_and_is_reconstructed() -> None:
    truth = simulate_policy(0.05)
    value, kind = marginal_propensity(row("b", "exploration_floor", 1 / 3, 0.05), draws=100_000)
    assert kind == "reconstructed_mc"
    assert abs(value - truth["b"]) < 0.01          # the policy's real probability of b
    assert abs(value - 1 / 3) > 0.2                # and nowhere near the branch-conditional 1/3


def test_a_posterior_row_includes_the_floors_share() -> None:
    truth = simulate_policy(0.05)
    value, _ = marginal_propensity(row("b", "posterior", None, 0.05), draws=100_000)
    assert abs(value - truth["b"]) < 0.01
    no_floor, _ = marginal_propensity(row("b", "posterior", None, 0.0), draws=100_000)
    assert value > no_floor                        # the floor can pick b too


def test_unsupported_rows_are_refused() -> None:
    bare = {"strategy": "bandit", "action": "a", "provenance": "exploration_floor", "propensity": 1 / 3}
    with pytest.raises(UnsupportedEstimate, match="conditional"):
        marginal_propensity(bare)
    quality = {"strategy": "quality-guarded", "action": "x", "propensity": None,
               "context": {"v": "quality-v1", "propensity_kind": "unknown_marginal"}}
    with pytest.raises(UnsupportedEstimate, match="quality-guarded"):
        marginal_propensity(quality)
    assert marginal_propensity({"action": "x", "propensity": 1.0,
                                "context": {"v": "quality-v1", "propensity_kind": "deterministic"}}) == (1.0, "deterministic")


def test_ips_refuses_a_branch_conditional_weight_and_accepts_the_reconstructed_one() -> None:
    floor_row = row("b", "exploration_floor", 1 / 3, 0.05)
    with pytest.raises(UnsupportedEstimate):
        ips([floor_row], lambda r: 1.0)
    value, kind = marginal_propensity(floor_row, draws=50_000)
    resolved = dict(floor_row, propensity=value, propensity_kind=kind)
    assert ips([resolved], lambda r: 1.0) == pytest.approx(1.0 / value)
