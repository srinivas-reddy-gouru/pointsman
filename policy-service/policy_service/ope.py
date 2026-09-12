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
(cheap and exact-reconstructable, per docs/project/research/bandit-routing-research.md §R2)
TOGETHER WITH the selection multipliers in the row's decision record (September 2026 review,
F08): reconstruct with ``logged_propensity(row)`` (or ``thompson_propensity(posteriors, chosen,
selection_weights=...)``) to any precision before feeding the estimator. A LinTS row is
refused, not estimated.
"""
from __future__ import annotations

import json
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
    selection_weights: Mapping[str, float] | None = None,
) -> float:
    """Reconstruct P(chosen arm's WEIGHTED Beta draw is the max) from a logged posterior snapshot.

    The R2 log stores the decision-time α/β per candidate rather than an online Monte-Carlo
    estimate (zero hot-path cost); this reconstructs the propensity offline to any precision.
    Deterministic policies (LinUCB) log propensity 1.0 directly and never need this.

    ``selection_weights`` are the per-arm multipliers the gateway applied AROUND the draw
    (``DeprecationPenalty.selectionWeight``: a deprecated arm's draw is multiplied by a weight
    below 1). They are part of the deployed policy and the decision record logs them since the
    September 2026 review (F08); without them this function reconstructed the unweighted argmax
    and was wrong on every row with a deprecated candidate (0.50 where the truth was 0.25). An
    absent mapping means every weight is 1, which is exact for rows with no deprecated arm and
    the only honest reading of a pre-F08 row.
    """
    arms = list(posteriors.keys())
    if chosen not in posteriors:
        raise ValueError(f"chosen arm {chosen!r} not in the logged posterior snapshot")
    weights = {arm: 1.0 for arm in arms}
    if selection_weights:
        for arm, w in selection_weights.items():
            if arm in weights:
                if not 0.0 < float(w) <= 1.0:
                    raise ValueError(f"selection weight for {arm!r} must be in (0,1], got {w}")
                weights[arm] = float(w)
    rng = default_rng(seed)
    samples = {
        arm: rng.beta(float(p["alpha"]), float(p["beta"]), size=draws) * weights[arm]
        for arm, p in posteriors.items()
    }
    wins = 0
    for i in range(draws):
        best = max(arms, key=lambda a: samples[a][i])
        if best == chosen:
            wins += 1
    return wins / draws


def logged_propensity(
    row: Row,
    draws: int = 100_000,
    seed: int | None = 7,
) -> float:
    """The propensity of one ``decision_log`` row, from what the row logged.

    A numeric ``propensity`` column is authoritative (weighted-random, random, the exploration
    floor, deterministic strategies). A Thompson row with a NULL propensity is reconstructed from
    its ``posteriors`` snapshot and the ``selection_weights`` in its decision record (the
    ``context`` column, JSON text, ``v >= 2``). A v1 record carries no weights and cannot say
    whether a candidate was deprecated, so it is REFUSED rather than read as unit weights
    (which would recreate the defect this function exists to fix). A LinTS row is REFUSED: its
    reconstruction needs the θ̂/chol snapshot, the logged feature vector, the exploration width
    and the additive ln(w) penalty together, and this module does not implement it yet; a
    refusal is better than the Thompson-shaped number the old code would have returned.
    """
    propensity = row.get("propensity")
    if propensity is not None:
        return float(propensity)  # type: ignore[arg-type]
    posteriors = row.get("posteriors")
    if not isinstance(posteriors, Mapping):
        raise ValueError("row has neither a propensity nor a posterior snapshot")
    if posteriors.get("sampler") == "lints" or row.get("strategy") == "lints":
        raise NotImplementedError(
            "LinTS rows are not reconstructed by this module: the draw depends on the logged "
            "feature vector, the exploration width v and the additive ln(w) penalty as well as "
            "the θ̂/chol snapshot; refusing rather than returning a Thompson-shaped number"
        )
    context = row.get("context")
    if isinstance(context, str):   # the column is TEXT; a raw DB row arrives unparsed
        context = json.loads(context)
    if not isinstance(context, Mapping) or int(context.get("v", 1)) < 2:
        raise ValueError(
            "row's decision record is missing or pre-v2 (no selection multipliers logged): "
            "the candidate set may have carried a deprecated arm and the row cannot say, so "
            "its propensity cannot be reconstructed honestly; use a numeric propensity or "
            "restrict the cohort to rows logged with the v2 record"
        )
    weights = context.get("selection_weights")
    betas = {
        arm: p for arm, p in posteriors.items()
        if isinstance(p, Mapping) and "alpha" in p and "beta" in p
    }
    return thompson_propensity(
        betas, str(row["action"]), draws=draws, seed=seed, selection_weights=weights
    )
