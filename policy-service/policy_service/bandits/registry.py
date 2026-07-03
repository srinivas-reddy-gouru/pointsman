from __future__ import annotations

import logging
import os
import time

import numpy as np
from numpy.typing import NDArray

from .linucb import FEATURE_SCHEMA_VERSION, LOG_PROMPT_NORM, D, LinUCBSampler
from .store import BanditStore

logger = logging.getLogger(__name__)


class BanditRegistry:
    """Manages one LinUCB sampler per (tenant, task_type) combination.

    State is persisted to SQLite after every reward update so posteriors survive
    policy-service restarts.  On startup we reload all persisted arms before
    accepting traffic, so the bandit picks up where it left off.

    The gateway sends a ``context`` dict keyed by FEATURE_NAMES.  The registry
    converts it to a numpy feature vector, stores it alongside the pending
    decision, and uses it in the reward-update step (A_k += x xᵀ, b_k += r x).
    """

    def __init__(
        self,
        db_path: str | None = None,
        pending_ttl_secs: float | None = None,
    ) -> None:
        path = db_path or os.environ.get("BANDIT_DB_PATH", "bandit_state.db")
        self._store = BanditStore(path)
        self._alpha = float(os.environ.get("LINUCB_ALPHA", "0.5"))
        self._d = D
        # How long to keep a pending decision before treating the reward as lost.
        # Rewards that never arrive (gateway crash) would otherwise accumulate forever.
        self._pending_ttl_secs = pending_ttl_secs or float(
            os.environ.get("BANDIT_PENDING_TTL_SECS", "30")
        )
        self._samplers: dict[str, LinUCBSampler] = {}
        # decision_id → (arm_key, chosen_model, feature_vector, created_at_monotonic)
        self._pending: dict[str, tuple[str, str, NDArray[np.float64], float]] = {}
        self._load_persisted()

    # ── Internal helpers ──────────────────────────────────────────────────────

    def _arm_key(self, tenant: str, task_type: str) -> str:
        return f"{tenant}:{task_type}"

    def _load_persisted(self) -> None:
        # R1.4: A/b accumulated under an older feature schema (raw log_prompt_length scale)
        # would be silently misweighted against normalised vectors — reset instead. Low-stakes:
        # LinUCB is off the 1b serving path (behind /decide only) and relearns from live rewards.
        stored_schema = self._store.get_meta("linucb_feature_schema")
        if stored_schema != str(FEATURE_SCHEMA_VERSION):
            existing = self._store.load_linucb_all()
            if existing:
                logger.warning(
                    "LinUCB state RESET: feature schema %s -> %s (log_prompt_length normalised "
                    "to [0,1], R1.4). %d arm_key(s) discarded; off the serving path, relearns "
                    "from live rewards. Thompson arm_state is untouched.",
                    stored_schema, FEATURE_SCHEMA_VERSION, len(existing),
                )
                self._store.clear_linucb()
            self._store.set_meta("linucb_feature_schema", str(FEATURE_SCHEMA_VERSION))
        state = self._store.load_linucb_all()
        for arm_key, arms in state.items():
            sampler = LinUCBSampler(arms=[], d=self._d, alpha=self._alpha)
            for model, (A, b) in arms.items():
                sampler.set_state(model, A, b)
            self._samplers[arm_key] = sampler
            logger.info(
                "Loaded LinUCB state: arm_key=%s models=%s", arm_key, list(arms.keys())
            )

    def _build_feature_vector(
        self,
        context: dict[str, float] | None,
        task_type: str,
    ) -> NDArray[np.float64]:
        """Convert context dict → D-dimensional numpy feature vector.

        Falls back to task_type inference and a default prompt length when the
        gateway sends no context (e.g. older gateway versions).
        """
        if context is None:
            context = {}

        x = np.zeros(self._d, dtype=np.float64)
        # log_prompt_length — callers send RAW ln(tokens) (default 5.5 ≈ ln(245)); normalised
        # here to ~[0,1] (R1.4 scale fix) so it cannot swamp the one-hot dimensions.
        raw_log_len = float(context.get("log_prompt_length", 5.5))
        x[0] = min(1.0, raw_log_len / LOG_PROMPT_NORM)
        # Task-type one-hot: prefer gateway-computed values, fall back to task_type arg
        x[1] = float(context.get("is_code",      1.0 if task_type == "code"      else 0.0))
        x[2] = float(context.get("is_summarize", 1.0 if task_type == "summarize" else 0.0))
        x[3] = float(context.get("is_extract",   1.0 if task_type == "extract"   else 0.0))
        x[4] = float(context.get("is_chat",      1.0 if task_type == "chat"      else 0.0))
        return x

    def _persist_sampler(
        self, arm_key: str, sampler: LinUCBSampler, model: str
    ) -> None:
        """Persist a single arm's A/b state after an update (fail-open)."""
        try:
            state = sampler.get_state(model)
            if state is None:
                return
            A, b = state
            self._store.save_linucb_arm(arm_key=arm_key, model=model, A=A, b=b)
        except Exception as exc:  # noqa: BLE001
            logger.warning("BanditStore write failed (non-fatal): %s", exc)

    # ── Public API ────────────────────────────────────────────────────────────

    def decide(
        self,
        tenant: str,
        task_type: str,
        candidates: list[str],
        context: dict[str, float] | None = None,
    ) -> tuple[str, dict[str, float], bool, NDArray[np.float64]]:
        """Select an arm and return (choice, probs, is_exploration, feature_vector).

        The feature vector is returned so the caller can store it for the reward
        update — it must be the same x used in the UCB computation.
        """
        key = self._arm_key(tenant, task_type)
        if key not in self._samplers:
            self._samplers[key] = LinUCBSampler(
                arms=candidates, d=self._d, alpha=self._alpha
            )
            logger.info(
                "Created new LinUCB sampler: key=%s arms=%s alpha=%.2f",
                key, candidates, self._alpha,
            )

        x = self._build_feature_vector(context, task_type)
        sampler = self._samplers[key]
        choice, probabilities, is_exploration = sampler.sample(candidates, x)
        return choice, probabilities, is_exploration, x

    def register_decision(
        self,
        decision_id: str,
        tenant: str,
        task_type: str,
        model: str,
        x: NDArray[np.float64],
    ) -> None:
        key = self._arm_key(tenant, task_type)
        self._pending[decision_id] = (key, model, x, time.monotonic())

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

        arm_key, model, x, _ = record  # discard creation timestamp
        sampler = self._samplers.get(arm_key)
        if sampler is None:
            return

        sampler.update(model, x, reward)
        self._persist_sampler(arm_key, sampler, model)

        if logger.isEnabledFor(logging.DEBUG):
            state = sampler.get_state(model)
            if state:
                A, b = state
                theta = np.linalg.solve(A, b)  # stable; no explicit inverse
                logger.debug(
                    "Updated LinUCB: key=%s model=%s reward=%.3f theta_norm=%.4f",
                    arm_key, model, reward, float(np.linalg.norm(theta)),
                )

    def evict_stale_pending(self) -> int:
        """Remove pending decisions older than ``_pending_ttl_secs``.

        Called periodically by the background eviction loop in main.py.
        Entries become orphaned when the gateway restarts between /decide and /reward
        — without eviction they accumulate indefinitely.

        Returns the number of entries evicted (logged as a warning so operators
        can tune BANDIT_PENDING_TTL_SECS or investigate gateway restart frequency).
        """
        cutoff = time.monotonic() - self._pending_ttl_secs
        stale = [k for k, v in self._pending.items() if v[3] < cutoff]
        for k in stale:
            del self._pending[k]
        if stale:
            logger.warning(
                "Evicted %d stale pending decisions (TTL=%.0fs) — "
                "gateway may have restarted before sending rewards",
                len(stale),
                self._pending_ttl_secs,
            )
        return len(stale)
