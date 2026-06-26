from __future__ import annotations

import logging
import os

from .store import BanditStore
from .thompson import ThompsonSampler

logger = logging.getLogger(__name__)


class BanditRegistry:
    """Manages one Thompson sampler per (tenant, task_type) combination.

    State is persisted to SQLite after every reward update so posteriors survive
    policy-service restarts.  On startup we reload all persisted arms before
    accepting traffic, so the bandit picks up where it left off.
    """

    def __init__(self, db_path: str | None = None) -> None:
        path = db_path or os.environ.get("BANDIT_DB_PATH", "bandit_state.db")
        self._store = BanditStore(path)
        self._samplers: dict[str, ThompsonSampler] = {}
        # decision_id → (arm_key, chosen_model)
        self._pending: dict[str, tuple[str, str]] = {}
        self._load_persisted()

    # ── Internal helpers ──────────────────────────────────────────────────────

    def _arm_key(self, tenant: str, task_type: str) -> str:
        return f"{tenant}:{task_type}"

    def _load_persisted(self) -> None:
        state = self._store.load_all()
        for arm_key, arms in state.items():
            # Reconstruct the sampler from persisted posteriors.
            # ThompsonSampler.__init__ sets all arms to Beta(1,1); we then
            # overwrite with the stored values.
            sampler = ThompsonSampler(arms=list(arms.keys()))
            for model, (alpha, beta, pulls) in arms.items():
                sampler._ensure_arm(model)
                sampler._alpha[model] = alpha
                sampler._beta[model] = beta
                sampler._pulls[model] = pulls
            self._samplers[arm_key] = sampler
            logger.info(
                "Loaded bandit state: arm_key=%s models=%s", arm_key, list(arms.keys())
            )

    def _persist_sampler(self, arm_key: str, sampler: ThompsonSampler, model: str) -> None:
        """Persist a single arm's state after an update (fail-open)."""
        try:
            self._store.save_arm(
                arm_key=arm_key,
                model=model,
                alpha=sampler._alpha[model],
                beta=sampler._beta[model],
                pulls=sampler._pulls[model],
            )
        except Exception as exc:  # noqa: BLE001
            logger.warning("BanditStore write failed (non-fatal): %s", exc)

    # ── Public API ────────────────────────────────────────────────────────────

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

    def register_decision(
        self, decision_id: str, tenant: str, task_type: str, model: str
    ) -> None:
        key = self._arm_key(tenant, task_type)
        self._pending[decision_id] = (key, model)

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
        self._persist_sampler(arm_key, sampler, model)
        logger.debug(
            "Updated arm key=%s model=%s reward=%.3f → alpha=%.2f beta=%.2f pulls=%d",
            arm_key, model, reward,
            sampler._alpha.get(model, 1.0),
            sampler._beta.get(model, 1.0),
            sampler._pulls.get(model, 0),
        )
