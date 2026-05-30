from __future__ import annotations

import logging

from .thompson import ThompsonSampler

logger = logging.getLogger(__name__)


class BanditRegistry:
    """Manages one Thompson sampler per (tenant, task_type) combination."""

    def __init__(self) -> None:
        self._samplers: dict[str, ThompsonSampler] = {}
        # Map decision_id → (arm_key, chosen_model) for reward correlation
        self._pending: dict[str, tuple[str, str]] = {}

    def _arm_key(self, tenant: str, task_type: str) -> str:
        return f"{tenant}:{task_type}"

    def decide(
        self, tenant: str, task_type: str, candidates: list[str]
    ) -> tuple[str, dict[str, float], bool]:
        key = self._arm_key(tenant, task_type)
        if key not in self._samplers:
            self._samplers[key] = ThompsonSampler(arms=candidates)
            logger.info("Created new sampler for key=%s arms=%s", key, candidates)

        sampler = self._samplers[key]
        choice, probabilities, is_exploration = sampler.sample(candidates)
        return choice, probabilities, is_exploration

    def update(
        self,
        decision_id: str,
        reward: float,
        latency_ms: int,
        cost_usd: float,
        quality_score: float | None,
    ) -> None:
        record = self._pending.pop(decision_id, None)
        if record is None:
            logger.warning("Unknown decision_id=%s — reward dropped", decision_id)
            return

        arm_key, model = record
        sampler = self._samplers.get(arm_key)
        if sampler is None:
            return

        sampler.update(model, reward)

    def register_decision(self, decision_id: str, tenant: str, task_type: str, model: str) -> None:
        key = self._arm_key(tenant, task_type)
        self._pending[decision_id] = (key, model)
