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
        #: R7: how much of each arm's alpha+beta came from an OFFLINE prior, so the belief can be
        #: decomposed into "N observations of a bake-off, M of your traffic" on any surface.
        self._seeded: dict[tuple[str, str], float] = {}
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
            for model, (alpha, beta, pulls, uniform_pulls, seeded_pulls) in arms.items():
                sampler._ensure_arm(model)
                sampler._alpha[model] = alpha
                sampler._beta[model] = beta
                sampler._pulls[model] = pulls
                self._uniform_pulls[(arm_key, model)] = uniform_pulls
                if seeded_pulls:
                    self._seeded[(arm_key, model)] = seeded_pulls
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
                self._seeded.get((key, arm), 0.0),
            )

    #: R7: how many live observations an offline prior is WORTH. See seed() for the ruling.
    DEFAULT_SEED_STRENGTH = float(os.environ.get("BANDIT_SEED_STRENGTH", "10"))

    def seed(
        self,
        keys: dict[str, dict[str, float]],
        strength: float | None = None,
        source: str = "unspecified",
        force: bool = False,
    ) -> dict[str, object]:
        """Warm-start posteriors from OFFLINE measurements. An EXPLICIT operator action.

        ``keys`` maps a fully-composed sampling key to {arm: prior mean reward in [0,1]}. Each
        seeded arm becomes ``Beta(1 + N*p, 1 + N*(1-p))`` - a Beta(1,1) prior updated by N
        pseudo-observations at rate p, which is what "a prior worth N observations" means exactly.

        HOW STRONG IS THE PRIOR? N defaults to 10, and the number is a judgement with four
        reasons behind it, not a round figure:

        1. It MOVES the cold start. Ten observations is enough to order five arms before the
           first live request, which is the whole purpose: early exploration becomes ordered
           rather than uniform.
        2. It WASHES OUT. Live evidence overwhelms it on the timescale traffic actually arrives:
           against a maximally wrong prior (seeded 0.95, true rate 0.10) the posterior mean is
           0.52 after 10 live observations, 0.32 after 30, 0.18 after 100 and 0.13 after 300.
           And the R4 discount (gamma 0.999, effective memory ~1000 observations) forgets the
           prior along with everything else, so it cannot persist indefinitely even unopposed.
        3. It CROSSES OVER FAST when it is wrong about the ORDER, which is the failure that
           matters. An arm seeded 0.95 but performing at 0.10, against one seeded 0.50 and
           performing at 0.90, loses the lead after EIGHT live observations each. A prior that
           took a hundred requests to overturn would be a prior that decides.
        4. It STAYS UNDER THE CONFIDENCE GATE. The gateway's learned-weights override engages
           only when every arm has alpha+beta-2 >= 30 live pulls, and that count cannot tell a
           prior from evidence. A prior of 30 would silently satisfy a gate whose whole meaning
           is "we have watched this arm work HERE". Ten leaves the gate meaning what it says.

        And the honest limit on all four: the bake-off this is built from is 150 samples per
        suite on one corpus at one point in time. Claiming it is worth more than ten observations
        of the traffic an operator actually has would be claiming more than it measured.

        SEEDING REFUSES AN ARM THAT ALREADY CARRIES EVIDENCE (alpha+beta > 2) unless ``force``,
        because overwriting learned belief with offline data is the one thing an operator running
        this would not expect it to do. Refusals are REPORTED per arm, never silent.

        It is deliberately not a boot-time behaviour. A gateway that silently pre-loads beliefs
        from a file on startup is a gateway whose routing cannot be explained: the operator did
        not choose it, cannot see when it happened, and cannot tell it from learning.
        """
        n = self.DEFAULT_SEED_STRENGTH if strength is None else float(strength)
        if n <= 0:
            raise ValueError("seed strength must be positive")

        seeded: list[dict[str, object]] = []
        refused: list[dict[str, object]] = []
        with self._lock:
            for key, arms in keys.items():
                sampler = self._samplers.get(key)
                if sampler is None:
                    sampler = self._samplers.setdefault(key, self._new_sampler(key))
                for arm, prior_mean in arms.items():
                    if not 0.0 <= prior_mean <= 1.0:
                        refused.append({"key": key, "arm": arm,
                                        "reason": f"prior_mean {prior_mean} is outside [0,1]"})
                        continue
                    sampler._ensure_arm(arm)
                    evidence = sampler._alpha[arm] + sampler._beta[arm] - 2.0
                    if evidence > 1e-9 and not force:
                        refused.append({
                            "key": key, "arm": arm,
                            "reason": f"already carries {evidence:.1f} observations - "
                                      "seeding would overwrite learned belief (pass force=true "
                                      "only if that is what you mean)"})
                        continue
                    sampler._alpha[arm] = 1.0 + n * prior_mean
                    sampler._beta[arm] = 1.0 + n * (1.0 - prior_mean)
                    self._seeded[(key, arm)] = n
                    self._store.save_arm(key, arm, sampler._alpha[arm], sampler._beta[arm],
                                         sampler._pulls[arm],
                                         self._uniform_pulls.get((key, arm), 0), n)
                    seeded.append({"key": key, "arm": arm, "prior_mean": prior_mean,
                                   "alpha": sampler._alpha[arm], "beta": sampler._beta[arm]})
            if seeded:
                self._version += 1
        logger.info(
            "SEEDED %d arm(s) across %d key(s) at strength %.1f from source=%r; %d refused. "
            "This is an offline prior, not evidence: it is recorded per arm as seeded_pulls and "
            "published as 'seeded' so any surface can say which part of a belief is measured "
            "traffic.",
            len(seeded), len({s["key"] for s in seeded}), n, source, len(refused),
        )
        return {"strength": n, "source": source, "seeded": seeded, "refused": refused,
                "version": self._version}

    def parameters_doc(self) -> dict[str, object]:
        """The published document the gateway snapshots: version + per-key per-arm Beta(α,β)."""
        with self._lock:
            keys = {
                key: {
                    "arms": {
                        arm: {"alpha": sampler._alpha[arm], "beta": sampler._beta[arm],
                              # R7: the offline share of this belief. Additive on the wire - an
                              # older gateway ignores it, exactly as it ignores change_points.
                              "seeded": self._seeded.get((key, arm), 0.0)}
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
