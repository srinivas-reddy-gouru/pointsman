"""Off-policy evaluation on the R2 decision log — the offline consumer the log exists for.

R2's deliverable is that the logged (context, action, propensity, reward) tuple is SUFFICIENT
for standard OPE estimators; this module is the skeleton that proves it with one estimator
(SNIPS) plus the Thompson propensity reconstruction. numpy-only, offline, never on any hot path.
It is not wired to any endpoint and nothing in the service imports it: a library reachable
from tests only (``tests/test_ope_snips.py``).

Usage sketch (rows = decision_log rows with a delivered reward):

    rows = [{"action": "a", "candidates": ["a", "b"], "propensity": 0.7, "reward": 1.0}, ...]
    target = {"a": 1.0, "b": 0.0}                 # π_new(action) per row, or a callable
    value = snips(rows, lambda row: target[row["action"]])

For Thompson rows the log carries the decision-time posteriors instead of a numeric propensity
(cheap and exact-reconstructable, per docs/project/research/bandit-routing-research.md §R2): reconstruct with
``thompson_propensity(posteriors, chosen, ...)`` to any precision before feeding the estimator.
"""
from __future__ import annotations

from collections.abc import Callable, Mapping, Sequence

from numpy.random import default_rng

Row = Mapping[str, object]


def _importance_weight(row: Row, target_prob: Callable[[Row], float]) -> tuple[float, float]:
    propensity = float(row["propensity"])  # type: ignore[arg-type]
    if not 0.0 < propensity <= 1.0:
        raise ValueError(f"logged propensity must be a probability in (0,1], got {propensity}")
    return target_prob(row) / propensity, float(row["reward"])  # type: ignore[arg-type]


def ips(rows: Sequence[Row], target_prob: Callable[[Row], float]) -> float:
    """Inverse propensity scoring: mean of (π_new(a|x)/propensity) × reward."""
    if not rows:
        raise ValueError("no logged rows")
    total = 0.0
    for row in rows:
        w, r = _importance_weight(row, target_prob)
        total += w * r
    return total / len(rows)


def snips(rows: Sequence[Row], target_prob: Callable[[Row], float]) -> float:
    """Self-normalized IPS: IPS divided by the mean importance weight — lower variance,
    the practical default estimator (docs/project/research/bandit-routing-research.md §R2)."""
    if not rows:
        raise ValueError("no logged rows")
    weighted_reward = 0.0
    weight_sum = 0.0
    for row in rows:
        w, r = _importance_weight(row, target_prob)
        weighted_reward += w * r
        weight_sum += w
    if weight_sum == 0.0:
        raise ValueError("target policy has zero overlap with the logged actions")
    return weighted_reward / weight_sum


def thompson_propensity(
    posteriors: Mapping[str, Mapping[str, float]],
    chosen: str,
    draws: int = 100_000,
    seed: int | None = 7,
) -> float:
    """Reconstruct P(chosen arm's Beta draw is the max) from a logged posterior snapshot.

    The R2 log stores the decision-time α/β per candidate rather than an online Monte-Carlo
    estimate (zero hot-path cost); this reconstructs the propensity offline to any precision.
    Deterministic policies (LinUCB) log propensity 1.0 directly and never need this.
    """
    arms = list(posteriors.keys())
    if chosen not in posteriors:
        raise ValueError(f"chosen arm {chosen!r} not in the logged posterior snapshot")
    rng = default_rng(seed)
    samples = {
        arm: rng.beta(float(p["alpha"]), float(p["beta"]), size=draws)
        for arm, p in posteriors.items()
    }
    wins = 0
    for i in range(draws):
        best = max(arms, key=lambda a: samples[a][i])
        if best == chosen:
            wins += 1
    return wins / draws
