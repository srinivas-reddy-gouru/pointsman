"""A port of the gateway's request-time reward, at its shipped defaults, for the offline evaluator.

The gateway composes a completion's reward in Java (``RewardComputer``, additive composition) and sends a
late rating as a separate event weighted ``min(99, p/(1-p))``. The evaluator has to produce the same
numbers to drive the real learner the way the gateway would. A port is a restatement, so it is pinned:
``policy-service/tests/test_sparse_eval_reward_parity.py`` runs this module over the grid that
``SparseFeedbackRewardParityTest`` produced by running the real Java class. Neither side may change
alone.

What a completion's reward contains at defaults: the CONSUMPTION side only - latency (weight 1.0),
length sanity (0.5) and relative cost (the tenant cost weight, 1.0). No answer-quality component exists
at completion time, so the reward is the consumption mean. That is the additive missing-quality branch
the experiment characterises.
"""
from __future__ import annotations

LATENCY_TARGET_MS = 2000.0
WEIGHT_LATENCY = 1.0
WEIGHT_LENGTH = 0.5
WEIGHT_COST = 1.0


def _clamp01(v: float) -> float:
    return min(1.0, max(0.0, v))


def length_sanity(prompt_tokens: int | None, completion_tokens: int, finish_reason: str | None) -> float:
    if completion_tokens == 0:
        return 0.0
    if finish_reason == "length":
        return 0.3
    prompt = 1 if prompt_tokens is None else max(1, prompt_tokens)
    if completion_tokens > 40 * prompt:
        return 0.5
    return 1.0


def completion_reward(latency_ms: float, prompt_tokens: int | None, completion_tokens: int | None,
                      finish_reason: str | None, cost_usd: float, candidate_costs: list[float] | None,
                      wrote_cache: bool = False) -> float:
    """``RewardComputer.compute`` for a successful, unrated request under the additive default."""
    weighted = 0.0
    weight = 0.0
    latency = _clamp01(1.0 - (latency_ms - LATENCY_TARGET_MS) / LATENCY_TARGET_MS)
    weighted += WEIGHT_LATENCY * latency
    weight += WEIGHT_LATENCY
    if completion_tokens is not None:
        weighted += WEIGHT_LENGTH * length_sanity(prompt_tokens, completion_tokens, finish_reason)
        weight += WEIGHT_LENGTH
    if not wrote_cache and candidate_costs is not None and len(candidate_costs) >= 2:
        lo = min(candidate_costs)
        hi = max(candidate_costs)
        if hi - lo > 1e-12:
            weighted += WEIGHT_COST * _clamp01(1.0 - (cost_usd - lo) / (hi - lo))
            weight += WEIGHT_COST
    return _clamp01(weighted / weight) if weight > 0 else 0.5


def late_rating_weight(preference: float) -> float:
    """``RewardComputer.lateExplicitWeight``: p/(1-p), saturating at 99."""
    return min(99.0, preference / max(1e-9, 1.0 - preference))


FAILURE_REWARD = 0.0
