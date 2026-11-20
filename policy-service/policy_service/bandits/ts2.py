"""Learning semantics ``ts2`` (accountable-learning contract, 17 October 2026): pure functions, no state.

One OBSERVATION per (decision, attempted arm) contributes exactly one unit of evidence; a rating revises the target of
the decision's completion observation and never adds evidence; every arm of a key ages by one prior-preserving rule on
each new terminal observation. The registry (``ThompsonRegistry``) owns the transaction and the ledger; this module owns
the arithmetic, so the tests can check it against an independent reference.

The composition formulas are the gateway's ``RewardComputer`` (ADDITIVE and RATE over PRESENT components), applied to the
immutable context the gateway captured when the outcome was known. The learner recomposes only to fold in a late
rating; on every completion it also recomposes the base and refuses a mismatch, so the two implementations cannot drift
apart silently.
"""
from __future__ import annotations

import hashlib
import math
from collections.abc import Mapping
from typing import Any

SEMANTICS = "ts2"
#: The sampling-key suffix for this semantics. Must equal the gateway's SamplingKey.SEMANTICS_SEPARATOR + "ts2".
TAG = "|ls=ts2"
#: Any learning-semantics tag. A ts1 event naming a key that carries one is refused: ts1 arithmetic never writes into a
#: key another semantics owns (a rolled-back gateway or a hand-made post cannot pool the two).
SEPARATOR = "|ls="
#: The consumption side of the ADDITIVE partition, excluded from RATE's quality numerator - exactly the gateway's
#: RewardProperties.CONSUMPTION_COMPONENTS (latency, cost AND length). RATE's denominator reads latency and cost only.
CONSUMPTION = frozenset({"latency", "cost", "length"})
EXPLICIT = "explicit"
COMPOSITION_TOLERANCE = 1e-9


class CompositionMismatch(ValueError):
    """The gateway's composed reward and the learner's recomposition of the same context disagree."""


class SemanticsMismatch(ValueError):
    """An event's learning semantics is not the one its sampling key belongs to."""


def compose(context: Mapping[str, Any], explicit: float | None) -> float | None:
    """The reward of one decision from its captured context, with ``explicit`` as the rating (None = no rating).

    Returns None when the composition has nothing to say (RATE with no quality component at all) - absent, never zero.
    """
    components: dict[str, float] = {k: float(v) for k, v in (context.get("components") or {}).items()}
    if explicit is not None:
        components[EXPLICIT] = _clamp01(float(explicit))
    weights: Mapping[str, Any] = context.get("weights") or {}
    if context.get("composition") == "rate":
        q_weighted = 0.0
        q_weight = 0.0
        for name, value in components.items():
            if name in CONSUMPTION:
                continue
            w = float(weights.get(name, 0.0))
            q_weighted += w * value
            q_weight += w
        if q_weight <= 0:
            return None
        quality = q_weighted / q_weight
        cycle = 1.0 + float(context["latency_ms"]) / float(context["latency_target_ms"])
        if "cost" in components:
            cycle += float(weights.get("cost", 0.0)) * (1.0 - components["cost"])
        return _clamp01(quality / cycle)
    answer_weighted = answer_weight = 0.0
    cons_weighted = cons_weight = 0.0
    for name, value in components.items():
        w = float(weights.get(name, 0.0))
        if name in CONSUMPTION:
            cons_weighted += w * value
            cons_weight += w
        else:
            answer_weighted += w * value
            answer_weight += w
    if answer_weight > 0 and cons_weight > 0:
        p = float(context["quality_preference"])
        reward = p * (answer_weighted / answer_weight) + (1.0 - p) * (cons_weighted / cons_weight)
    elif answer_weight > 0:
        reward = answer_weighted / answer_weight
    elif cons_weight > 0:
        reward = cons_weighted / cons_weight
    else:
        reward = 0.5
    return _clamp01(reward)


def coupled_uniform(key: str, decision_id: str, arm: str) -> float:
    """The observation's fixed uniform draw: a revision of the same answer reuses it, so b = 1[u < r] can never be
    redrawn as independent evidence. Derived from the observation's identity, not from arrival time."""
    digest = hashlib.sha256(f"{SEMANTICS}|{key}|{decision_id}|{arm}".encode()).digest()
    return int.from_bytes(digest[:8], "big") / 2.0**64


def binarise(u: float, target: float) -> float:
    return 1.0 if u < target else 0.0


def age(alpha: float, beta: float, gamma: float) -> tuple[float, float]:
    """The one prior-preserving rule: evidence relative to Beta(1,1) shrinks by gamma."""
    return 1.0 + gamma * (alpha - 1.0), 1.0 + gamma * (beta - 1.0)


def observe(alpha: float, beta: float, b: float, gamma: float, cap: float | None) -> tuple[float, float, float]:
    """One NEW observation on this arm: age it, add the unit (b, 1-b), then bound its evidence by ``cap - 2`` (the cap is
    on alpha+beta, as it always was, so the prior is preserved and never scaled). Returns (alpha, beta, cap factor)."""
    alpha, beta = age(alpha, beta, gamma)
    ea = alpha - 1.0 + b
    eb = beta - 1.0 + (1.0 - b)
    factor = 1.0
    if cap is not None:
        limit = max(cap - 2.0, 0.0)
        total = ea + eb
        if total > limit > 0:
            factor = limit / total
            ea *= factor
            eb *= factor
    return 1.0 + ea, 1.0 + eb, factor


def correct(alpha: float, beta: float, mass: float, b_old: float, b_new: float) -> tuple[float, float]:
    """Replace an observation's surviving contribution ``mass * (b_old, 1-b_old)`` with ``mass * (b_new, 1-b_new)``.
    The arm's evidence total is unchanged: a correction moves the target, never the amount of evidence."""
    delta = mass * (b_new - b_old)
    return max(1.0, alpha + delta), max(1.0, beta - delta)


def surviving(mass_at_apply: float, scale_at_apply: float, epoch_at_apply: int,
              scale_now: float, epoch_now: int) -> float:
    """How much of an observation's unit is still in the arm: aged and capped since, and nothing after a reset."""
    if epoch_at_apply != epoch_now:
        return 0.0
    return mass_at_apply * math.exp(min(0.0, scale_now - scale_at_apply))


def _clamp01(v: float) -> float:
    return min(1.0, max(0.0, v))
