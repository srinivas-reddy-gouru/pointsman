"""The published-parameter side of WP3 slice 1b: Thompson posteriors as data.

One :class:`ThompsonSampler` per ``(tenant, task_type)`` key, updated by SELF-DESCRIBING
rewards (the gateway samples in-process and tells us which arm served — there is no
``_pending`` correlation map on this path, so it has none of the multi-worker fragility
of the LinUCB ``/decide`` flow).

The registry is the single source of truth the gateway polls via ``GET /policy/parameters``:
every update bumps a monotonic ``version`` and persists through :class:`BanditStore`'s
``arm_state`` table, so posteriors survive restarts and the version regressing after a
restart is benign (state reloads from SQLite).

R1.2 persisted-state decision: rows accumulated under the pre-R1 FRACTIONAL update rule
(alpha += r) are reinterpreted IN PLACE — they carry a valid posterior mean, their excess
tightness washes out as binarized integer counts accrue on top, and a reset would discard
real learning. Old rows may hold non-integer alpha/beta forever; that is expected and
harmless (pseudo-counts either way). The 1c ``uniform_pulls`` receipts are untouched.
"""
from __future__ import annotations

import logging
import threading

from .store import BanditStore
from .thompson import ThompsonSampler

logger = logging.getLogger(__name__)


class ThompsonRegistry:
    """Keyed Thompson posteriors + a monotonic version, thread-safe, store-backed."""

    def __init__(self, store: BanditStore) -> None:
        self._store = store
        self._lock = threading.Lock()
        self._samplers: dict[str, ThompsonSampler] = {}
        self._uniform_pulls: dict[tuple[str, str], int] = {}
        self._version = 0
        self._load_persisted()

    @staticmethod
    def _key(tenant: str, task_type: str) -> str:
        return f"{tenant}:{task_type}"

    def _load_persisted(self) -> None:
        for arm_key, arms in self._store.load_all().items():
            sampler = ThompsonSampler(arms=[])
            for model, (alpha, beta, pulls, uniform_pulls) in arms.items():
                sampler._ensure_arm(model)
                sampler._alpha[model] = alpha
                sampler._beta[model] = beta
                sampler._pulls[model] = pulls
                self._uniform_pulls[(arm_key, model)] = uniform_pulls
            self._samplers[arm_key] = sampler
            self._version += 1
            logger.info("Loaded Thompson state: key=%s arms=%s", arm_key, list(arms.keys()))

    def update(
        self, tenant: str, task_type: str, arm: str, reward: float,
        provenance: str | None = None,
    ) -> None:
        """Self-describing reward: attribute ``reward`` to ``arm`` under the key's posterior.

        WP3 1c provenance decision: the POSTERIOR UPDATE IS IDENTICAL for "posterior" and
        "uniform_prior" rewards — a Beta update conditions on (arm pulled, reward observed), and
        its validity does not depend on WHY the arm was pulled; uniform pulls are the least
        selection-biased evidence there is, and cold-start needs them to learn at all. What we
        must NOT lose is the ability to tell blind-period data apart later: ``uniform_pulls`` is
        persisted per arm, so a future policy (down-weighting, exclusion, decay) can be applied
        retroactively-informed without a schema change.
        """
        key = self._key(tenant, task_type)
        with self._lock:
            sampler = self._samplers.setdefault(key, ThompsonSampler(arms=[]))
            sampler.update(arm, reward)
            if provenance == "uniform_prior":
                self._uniform_pulls[(key, arm)] = self._uniform_pulls.get((key, arm), 0) + 1
            self._version += 1
            self._store.save_arm(
                key, arm, sampler._alpha[arm], sampler._beta[arm], sampler._pulls[arm],
                self._uniform_pulls.get((key, arm), 0),
            )

    def parameters_doc(self) -> dict[str, object]:
        """The published document the gateway snapshots: version + per-key per-arm Beta(α,β)."""
        with self._lock:
            keys = {
                key: {
                    "arms": {
                        arm: {"alpha": sampler._alpha[arm], "beta": sampler._beta[arm]}
                        for arm in sampler._alpha
                    }
                }
                for key, sampler in self._samplers.items()
            }
            return {"version": self._version, "sampler": "thompson", "keys": keys}
