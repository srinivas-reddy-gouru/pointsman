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

import json
import logging
import os
import threading

from .lints import LinTSSampler
from .linucb import build_feature_vector
from .page_hinkley import PageHinkley
from .store import BanditStore
from .thompson import ThompsonSampler

logger = logging.getLogger(__name__)


def _tenant_config() -> dict[str, dict[str, object]]:
    """R4 per-tenant overrides: a JSON env map (the learner has no yaml surface; a DB/API-backed
    surface rides the governance work). Example:
    ``BANDIT_TENANT_CONFIG='{"tenant-x": {"gamma": 0.99, "cap": 500, "changepoint": true}}'``"""
    raw = os.environ.get("BANDIT_TENANT_CONFIG", "")
    if not raw:
        return {}
    try:
        parsed = json.loads(raw)
        return parsed if isinstance(parsed, dict) else {}
    except json.JSONDecodeError:
        logger.warning("BANDIT_TENANT_CONFIG is not valid JSON — ignoring per-tenant overrides")
        return {}


class ThompsonRegistry:
    """Keyed Thompson posteriors + a monotonic version, thread-safe, store-backed."""

    def __init__(self, store: BanditStore) -> None:
        self._store = store
        self._lock = threading.Lock()
        self._samplers: dict[str, ThompsonSampler] = {}
        self._uniform_pulls: dict[tuple[str, str], int] = {}
        self._version = 0
        # ── R4 non-stationarity config (research defaults; per-tenant JSON overrides) ──
        self._gamma_default = float(os.environ.get("BANDIT_DECAY_GAMMA", "0.999"))
        self._cap_default = float(os.environ.get("BANDIT_POSTERIOR_CAP", "1000"))
        self._changepoint_default = os.environ.get("BANDIT_CHANGEPOINT_ENABLED", "false").lower() == "true"
        self._ph_delta = float(os.environ.get("BANDIT_CHANGEPOINT_DELTA", "0.02"))
        self._ph_lambda = float(os.environ.get("BANDIT_CHANGEPOINT_LAMBDA", "5.0"))
        self._tenants = _tenant_config()
        self._detectors: dict[tuple[str, str], PageHinkley] = {}
        self._change_points = 0
        # R5: LinTS state per key, learned from self-describing rewards that carry
        # log_prompt_length (x is buildable); published as lints_keys for gateway-side sampling.
        self._lints: dict[str, LinTSSampler] = {}
        self._lints_v = float(os.environ.get("BANDIT_LINTS_V", "0.5"))
        self._load_persisted()
        self._load_lints_persisted()

    def _load_lints_persisted(self) -> None:
        for arm_key, arms in self._store.load_lints_all().items():
            sampler = LinTSSampler()
            for model, (a_matrix, b_vector) in arms.items():
                sampler._ensure_arm(model)
                sampler._A[model] = a_matrix
                sampler._b[model] = b_vector
            self._lints[arm_key] = sampler
            logger.info("Loaded LinTS state: key=%s arms=%s", arm_key, list(arms.keys()))

    # ── R4 config resolution (key = "{tenant}:{task_type}") ──────────────────

    def _tenant_of(self, key: str) -> str:
        cut = key.rfind(":")
        return key[:cut] if cut > 0 else key

    def _gamma_for(self, key: str) -> float:
        override = self._tenants.get(self._tenant_of(key), {}).get("gamma")
        return float(override) if override is not None else self._gamma_default  # type: ignore[arg-type]

    def _cap_for(self, key: str) -> float:
        override = self._tenants.get(self._tenant_of(key), {}).get("cap")
        return float(override) if override is not None else self._cap_default  # type: ignore[arg-type]

    def _changepoint_for(self, key: str) -> bool:
        override = self._tenants.get(self._tenant_of(key), {}).get("changepoint")
        return bool(override) if override is not None else self._changepoint_default

    def _new_sampler(self, key: str) -> ThompsonSampler:
        return ThompsonSampler(arms=[], gamma=self._gamma_for(key), cap=self._cap_for(key))

    #: The composition-tag separator. Must match the gateway's SamplingKey.TAG_SEPARATOR
    #: exactly - the gateway samples from the key it composes and this service publishes the
    #: key it composes, and a one-character disagreement is a silent permanent cold start.
    TAG_SEPARATOR = "|rc="

    @staticmethod
    def _key(tenant: str, task_type: str, composition: str | None = None) -> str:
        """The posterior key: tenant, task type, and the reward composition it was trained under.

        The composition is part of the key because it is part of what the posterior MEANS. Under
        the default (additive) shape the tag is EMPTY and the key is byte-identical to every key
        this service has ever written, so flipping the composition partitions rather than
        corrupts: the old posteriors freeze intact under their untagged keys, the new ones
        accumulate under tagged ones, and flipping back resumes the originals. The gateway's
        SamplingKey.compose is the same function on the other side of the wire.

        Note ``_tenant_of`` still finds the tenant correctly under a tagged key: the tag is a
        SUFFIX, so the last ':' remains the tenant/task boundary.
        """
        key = f"{tenant}:{task_type}"
        if composition:
            key += f"{ThompsonRegistry.TAG_SEPARATOR}{composition}"
        return key

    def _load_persisted(self) -> None:
        for arm_key, arms in self._store.load_all().items():
            sampler = self._new_sampler(arm_key)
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
        log_prompt_length: float | None = None,
        weight: float = 1.0,
        composition: str | None = None,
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
        key = self._key(tenant, task_type, composition)
        with self._lock:
            sampler = self._samplers.get(key)
            if sampler is None:
                sampler = self._samplers.setdefault(key, self._new_sampler(key))
            # R4 change-point (config-gated OFF): Page-Hinkley on the RAW reward stream,
            # one-sided downward. Detection resets the ARM to the prior for a fast re-learn.
            if self._changepoint_for(key):
                detector = self._detectors.setdefault((key, arm),
                        PageHinkley(self._ph_delta, self._ph_lambda))
                if detector.observe(reward):
                    sampler._ensure_arm(arm)
                    sampler._alpha[arm] = 1.0
                    sampler._beta[arm] = 1.0
                    self._detectors[(key, arm)] = PageHinkley(self._ph_delta, self._ph_lambda)
                    self._change_points += 1
                    logger.warning(
                        "CHANGE-POINT detected: key=%s arm=%s — posterior RESET to the prior "
                        "(a provider may have changed; Page-Hinkley downward shift)", key, arm)
            sampler.update(arm, reward, weight)
            # R5: LinTS state learns from the same reward when the context is buildable.
            # (Delta documented in §R5: the learner trains on provider-reported prompt tokens,
            # the gateway samples with its decision-time estimate — both normalised+clamped.)
            if log_prompt_length is not None:
                x = build_feature_vector({"log_prompt_length": log_prompt_length}, task_type)
                lints = self._lints.setdefault(key, LinTSSampler())
                lints.update(arm, x, reward)
                self._store.save_lints_arm(key, arm, lints._A[arm], lints._b[arm])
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
            lints_keys = {
                key: {
                    "arms": {
                        arm: {"theta": theta, "chol": chol}
                        for arm in sampler.arms()
                        for theta, chol in [sampler.publish_state(arm)]
                    }
                }
                for key, sampler in self._lints.items()
            }
            return {"version": self._version, "sampler": "thompson", "keys": keys,
                    "change_points": self._change_points,
                    "lints_keys": lints_keys}
