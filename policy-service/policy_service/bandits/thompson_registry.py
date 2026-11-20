"""The published-parameter side of WP3 slice 1b: Thompson posteriors as data.

One :class:`ThompsonSampler` per ``(tenant, task_type, composition)`` key - the composition
tag is appended as a ``|rc=`` suffix only when present, see ``_key`` - updated by SELF-DESCRIBING
rewards (the gateway samples in-process and tells us which arm served — there is no
``_pending`` correlation map on this path, so it has none of the multi-worker fragility
of the LinUCB ``/decide`` flow).

The registry is the single source of truth the gateway polls via ``GET /policy/parameters``:
every update bumps a monotonic ``version`` and persists through :class:`BanditStore`, so
posteriors survive restarts. Since the September 2026 review the version itself is persisted
too (``schema_meta``), so it no longer regresses after a restart.

THE EVIDENCE CHAIN (September 2026 review, F02 + F04, ruling R6). Every reward is an EVENT
with an identity, ``decision_id + signal_kind + revision``, recorded in ``reward_events`` with
the delta it contributed. ``update`` builds the proposed transition first, commits the event
row, both algorithms' state and the version counter in ONE transaction on ONE connection, and
only then mutates memory - so memory is never ahead of what is durable, and a failure in the
middle leaves both exactly where they were. A duplicate identity with the same payload returns
the original acknowledgement and moves nothing; the same identity with a different payload is
a conflict; a later revision of the same (decision, signal) subtracts the recorded delta of the
revision it replaces and applies its own. The binarisation draw is seeded from the event
identity, so a replay of a failed attempt is the same draw rather than a new coin flip.

R1.2 persisted-state decision: rows accumulated under the pre-R1 FRACTIONAL update rule
(alpha += r) are reinterpreted IN PLACE — they carry a valid posterior mean, their excess
tightness washes out as binarized integer counts accrue on top, and a reset would discard
real learning. Old rows may hold non-integer alpha/beta forever; that is expected and
harmless (pseudo-counts either way). The 1c ``uniform_pulls`` receipts are untouched.
"""
from __future__ import annotations

import copy
import dataclasses
import hashlib
import json
import logging
import math
import sqlite3
import threading
import time
import uuid
from collections.abc import Callable
from dataclasses import dataclass
from typing import Any

import numpy as np
from numpy.random import default_rng
from numpy.typing import NDArray

from ..settings import LearnerSettings
from . import ts2
from .lints import LinTSSampler
from .linucb import D, build_feature_vector
from .page_hinkley import PageHinkley
from .store import VERSION_META_KEY, BanditStore, RewardEventRow
from .thompson import ThompsonSampler

logger = logging.getLogger(__name__)


@dataclass
class _Ts2Change:
    """What one ts2 event changes beside the arm states, collected inside the transaction, installed after it."""

    uniform: int = 0
    rated: int = 0
    lints: tuple[NDArray[np.float64], NDArray[np.float64]] | None = None


class EventConflict(Exception):
    """The same event identity was posted with a different payload (R6): rejected, not applied."""


class HistoryRefusal(Exception):
    """A ts2 event outside the supported history (contract, section 9): ``outside_history_window`` when its decision is
    older than the window or the committed watermark - its identities may be gone, so it is never applied (it could be
    a second application) - or ``decision_time_in_future`` beyond the skew allowance. Refused, not recorded."""

    def __init__(self, reason: str, message: str) -> None:
        super().__init__(message)
        self.reason = reason


def payload_hash(material: dict[str, object]) -> str:
    """A canonical hash of everything an update reads, so two posts can be told apart."""
    canonical = json.dumps(material, sort_keys=True, separators=(",", ":"), default=str)
    return hashlib.sha256(canonical.encode()).hexdigest()


class ThompsonRegistry:
    """Keyed Thompson posteriors + a monotonic version, thread-safe, store-backed."""

    def __init__(self, store: BanditStore, settings: LearnerSettings | None = None,
                 clock: Callable[[], float] | None = None) -> None:
        s = settings if settings is not None else LearnerSettings()
        store.reward_event_limit = s.bandit_reward_event_limit
        store.ts2_history_limit = s.bandit_history_max_events
        #: Phase 4: the learner's own wall clock in seconds (injectable so the lifecycle tests cross windows quickly)
        self._clock = clock if clock is not None else time.time
        self._history_window_ms = s.bandit_history_window_s * 1000
        self._history_skew_ms = s.bandit_history_skew_s * 1000
        self._history_envelope_ttl_ms = s.bandit_history_envelope_ttl_s * 1000
        self._history_batch = s.bandit_history_batch
        self._maintenance: dict[str, object] = {"runs": 0, "passes": 0, "compacted_events": 0, "last_at_ms": None,
                                                "last_compacted": 0, "last_error": None,
                                                "inline_compacted_events": 0}
        self._capacity_warned = False
        self._store = store
        self._lock = threading.Lock()
        self._samplers: dict[str, ThompsonSampler] = {}
        self._uniform_pulls: dict[tuple[str, str], int] = {}
        #: R7 / R8: the strength each arm was seeded with ORIGINALLY (pseudo-observations). It is
        #: provenance, not a share of current belief: the R4 discount and cap shrink alpha+beta
        #: while this stays what it was on the day of the seed. Published as
        #: ``original_seed_strength``; renamed from ``seeded`` by the September 2026 review (F11).
        self._original_seed_strength: dict[tuple[str, str], float] = {}
        self._version = 0
        # ── R4 non-stationarity config (research defaults; per-tenant typed overrides) ──
        self._gamma_default = s.bandit_decay_gamma
        self._cap_default = s.bandit_posterior_cap
        self._changepoint_default = s.bandit_changepoint_enabled
        self._ph_delta = s.bandit_changepoint_delta
        self._ph_lambda = s.bandit_changepoint_lambda
        self._tenants = s.tenant_settings()
        # R7: the seed strength used when /policy/seed names none. Read here, per process, like
        # every other knob; until 2026-09-02 it was captured at import, which was harmless on
        # every launch path and inconsistent with its siblings.
        self._seed_strength = s.bandit_seed_strength
        self._detectors: dict[tuple[str, str], PageHinkley] = {}
        self._change_points = 0
        # R5: LinTS state per key, learned from self-describing rewards that carry
        # log_prompt_length (x is buildable); published as lints_keys for gateway-side sampling.
        # The width the live path samples with is the GATEWAY's pointsman.bandit.lints.v: the
        # learner publishes LinTS state and never samples it. (BANDIT_LINTS_V was read here into
        # a field nothing used until 2026-09-02.)
        self._lints: dict[str, LinTSSampler] = {}
        #: Quality-guarded routing S1: what happened to each POSTED event, counted in this process. A post
        #: is not an application: a duplicate repeats the original ack (`applied` included) and moves
        #: nothing, a stale revision is recorded and not applied, a conflict is refused. Observational
        #: only - nothing reads these to decide anything. Durable truth is the reward_events ledger.
        self._receipt_counts: dict[str, dict[str, int]] = {}
        #: ts2: decisions whose completion carries an applied rating, per arm - published beside observed decisions and
        #: effective mass, which are different quantities (contract, section 10).
        self._rated: dict[tuple[str, str], int] = dict(store.rated_counts())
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
        override = self._tenants.get(self._tenant_of(key))
        return override.gamma if override is not None and override.gamma is not None else self._gamma_default

    def _cap_for(self, key: str) -> float:
        override = self._tenants.get(self._tenant_of(key))
        return override.cap if override is not None and override.cap is not None else self._cap_default

    def _changepoint_for(self, key: str) -> bool:
        override = self._tenants.get(self._tenant_of(key))
        if override is not None and override.changepoint is not None:
            return override.changepoint
        return self._changepoint_default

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
        loaded_keys = 0
        for arm_key, arms in self._store.load_all().items():
            sampler = self._new_sampler(arm_key)
            for model, (alpha, beta, pulls, uniform_pulls, seed_strength) in arms.items():
                sampler._ensure_arm(model)
                sampler._alpha[model] = alpha
                sampler._beta[model] = beta
                sampler._pulls[model] = pulls
                self._uniform_pulls[(arm_key, model)] = uniform_pulls
                if seed_strength:
                    self._original_seed_strength[(arm_key, model)] = seed_strength
            self._samplers[arm_key] = sampler
            loaded_keys += 1
            logger.info("Loaded Thompson state: key=%s arms=%s", arm_key, list(arms.keys()))
        # The persisted counter wins when present; a file from before it was persisted starts
        # at its key count, exactly as the version used to reload.
        stored = self._store.get_meta(VERSION_META_KEY)
        self._version = max(int(stored) if stored else 0, loaded_keys)

    def loaded_state(self) -> dict[str, int]:
        """What this process holds, for the startup announcement (Q04.20): an empty store must be said out loud."""
        with self._lock:
            return {"keys": len(self._samplers), "lints_keys": len(self._lints), "version": self._version}

    # ── The one transaction ──────────────────────────────────────────────────

    def update(
        self, tenant: str, task_type: str, arm: str, reward: float,
        provenance: str | None = None,
        log_prompt_length: float | None = None,
        weight: float = 1.0,
        composition: str | None = None,
        *,
        decision_id: str | None = None,
        signal_kind: str = "completion",
        revision: int = 0,
        event_hash: str | None = None,
        semantics: str | None = None,
        context: dict[str, object] | None = None,
        quality: float | None = None,
        retract: bool = False,
        decision_at_ms: int | None = None,
    ) -> dict[str, object]:
        """Self-describing reward: attribute ``reward`` to ``arm`` under the key's posterior, as
        ONE EVENT with an identity, committed before memory moves. Returns the acknowledgement
        (``accepted``, ``applied``, ``version``); a duplicate returns the original one.

        WP3 1c provenance decision: the POSTERIOR UPDATE IS IDENTICAL for "posterior" and
        "uniform_prior" rewards — a Beta update conditions on (arm pulled, reward observed), and
        its validity does not depend on WHY the arm was pulled; uniform pulls are the least
        selection-biased evidence there is, and cold-start needs them to learn at all. What we
        must NOT lose is the ability to tell blind-period data apart later: ``uniform_pulls`` is
        persisted per arm, so a future policy (down-weighting, exclusion, decay) can be applied
        retroactively-informed without a schema change.

        A call without a ``decision_id`` (the registry's own tests, an operator script) mints one
        that can never collide, so every update goes through the same ledger and the same
        transaction; nothing has a second path.
        """
        if semantics == ts2.SEMANTICS:
            if decision_id is None or event_hash is None or decision_at_ms is None:
                raise ValueError("a ts2 event needs its decision id, payload hash and decision time")
            return self._update_ts2(
                tenant, task_type, arm, reward, provenance=provenance, log_prompt_length=log_prompt_length,
                composition=composition, decision_id=decision_id, signal_kind=signal_kind, revision=revision,
                event_hash=event_hash, context=context, quality=quality, retract=retract, decision_at_ms=decision_at_ms)
        key = self._key(tenant, task_type, composition)
        if ts2.SEPARATOR in key:
            # ts1 arithmetic (weighted, scaled cap) must never write into a key another learning semantics owns
            raise ts2.SemanticsMismatch(f"a ts1 event names {key!r}, a key tagged with another learning semantics")
        if decision_id is None:
            decision_id = f"unkeyed:{uuid.uuid4()}"
        if event_hash is None:
            event_hash = payload_hash({
                "reward": reward, "weight": weight, "arm": arm, "tenant": tenant,
                "task_type": task_type, "reward_composition": composition or "",
                "decision_provenance": provenance,
                "log_prompt_length": None if log_prompt_length is None else round(log_prompt_length, 9),
                # the request path's material carries the decision context (F03); without a
                # request there is none, and the key must still be present so a context-less
                # event hashes identically on both paths
                "decision_context": None,
            })
        identity = f"{decision_id}|{signal_kind}|{revision}"
        # The draw is a function of the event, not of when it arrives (F04): a replay after a
        # failed commit binarises identically.
        rng = default_rng(int.from_bytes(hashlib.sha256(f"{identity}|{event_hash}".encode()).digest()[:8], "big"))

        with self._lock:
            with self._store.transaction() as conn:
                existing = self._store.find_event(decision_id, signal_kind, revision, conn)
                if existing is not None:
                    if existing.payload_hash != event_hash:
                        self._count_receipt(signal_kind, "conflict")
                        raise EventConflict(
                            f"event {identity} was already applied with a different payload")
                    # The ORIGINAL acknowledgement, verbatim: `applied` says whether the event
                    # ever moved the state, not whether this particular post did.
                    self._count_receipt(signal_kind, "duplicate")
                    return {"accepted": True, "applied": existing.ack_applied, "version": existing.ack_version,
                            "reason": existing.ack_reason}

                prior = self._store.latest_applied_event(decision_id, signal_kind, conn)
                if prior is not None and prior.revision > revision:
                    # An older revision arriving after a newer one was applied: recorded so its
                    # duplicates are recognised, never applied over the newer contribution.
                    self._store.insert_event(RewardEventRow(
                        decision_id, signal_kind, revision, event_hash, key, arm,
                        0.0, 0.0, 0, 0, None, None, self._version, applied=False,
                        ack_reason="stale_revision_not_applied"), conn)
                    self._count_receipt(signal_kind, "stale_revision_not_applied")
                    return {"accepted": True, "applied": False, "version": self._version,
                            "reason": "stale_revision_not_applied"}

                if weight <= 0.0:
                    # ZERO INFLUENCE (accountable-learning contract, section 5; audit A4): an event that can carry no
                    # weight moves nothing - not the posterior, not pulls, not the aging clock, not the change detector,
                    # not contextual precision. Until 17 Oct 2026 it still aged the arm, counted a pull and fed the
                    # detector: twenty zero-weight ratings after two hundred good completions RESET the arm. It is
                    # recorded as an ignored receipt so a retry is recognised and the ledger says what happened.
                    self._store.insert_event(RewardEventRow(
                        decision_id, signal_kind, revision, event_hash, key, arm,
                        0.0, 0.0, 0, 0, None, None, self._version, applied=False,
                        ack_reason="ignored_zero_influence"), conn)
                    self._count_receipt(signal_kind, "ignored_zero_influence")
                    return {"accepted": True, "applied": False, "version": self._version,
                            "reason": "ignored_zero_influence"}

                old_lints_events = self._store.active_decision_events(decision_id, conn)
                after_commit: list[Callable[[], None]] = []
                # A key's first event configures its sampler; the sampler is installed after the
                # commit, with the committed values, by the install loop below.
                sampler = self._samplers.get(key) or self._new_sampler(key)

                # Proposed per-(key, arm) Thompson state, chained so a reversal and the new
                # application on the same arm compose; committed values, then installed.
                proposed: dict[tuple[str, str], tuple[float, float, int]] = {}
                uniform: dict[tuple[str, str], int] = {}

                def current(k: str, a: str) -> tuple[float, float, int]:
                    if (k, a) in proposed:
                        return proposed[(k, a)]
                    s = self._samplers.get(k)
                    return s.state(a) if s is not None else (1.0, 1.0, 0)

                lints_proposed: dict[tuple[str, str], tuple[NDArray[np.float64], NDArray[np.float64]]] = {}

                def lints_current(k: str, a: str) -> tuple[NDArray[np.float64], NDArray[np.float64]]:
                    if (k, a) in lints_proposed:
                        return lints_proposed[(k, a)]
                    s = self._lints.get(k)
                    if s is not None and a in s._A:
                        return s._A[a].copy(), s._b[a].copy()
                    return np.eye(D, dtype=np.float64), np.zeros(D, dtype=np.float64)

                if prior is not None:
                    # R6: a revision REPLACES its predecessor's contribution.
                    p_alpha, p_beta, p_pulls = current(prior.arm_key, prior.model)
                    recorded_mass = self._store.event_mass(prior, conn)
                    if recorded_mass is None:
                        # Old releases did not record the intervening decay/cap/reset factors.
                        # Subtracting a full historical delta would corrupt current evidence.
                        raise EventConflict("Cannot revise legacy evidence without its decay history")
                    previous_scale, multiplier, previous_epoch = recorded_mass
                    current_scale, current_epoch = self._store.evidence_mass(prior.arm_key, prior.model, conn)
                    surviving = (multiplier * math.exp(min(0.0, current_scale - previous_scale))
                                 if previous_epoch == current_epoch else 0.0)
                    proposed[(prior.arm_key, prior.model)] = ThompsonSampler.reverse(
                        p_alpha, p_beta, p_pulls, prior.delta_alpha * surviving,
                        (prior.delta_alpha + prior.delta_beta) * surviving)
                    uniform[(prior.arm_key, prior.model)] = max(
                        uniform.get((prior.arm_key, prior.model),
                                    self._uniform_pulls.get((prior.arm_key, prior.model), 0))
                        - prior.delta_uniform, 0)
                    self._store.mark_superseded(prior.decision_id, prior.signal_kind, prior.revision, conn)

                # R4 change-point (ON by default since 15 Oct 2026): Page-Hinkley, one-sided downward. Detection resets
                # the ARM to the prior for a fast re-learn. The detector is advanced on a COPY and installed after the
                # commit. Its input is the stream of FRESH TERMINAL OPERATIONAL observations only (contract, section 7;
                # audit A4): a completion or a failure, first revision, not replacing an earlier contribution. A rating
                # is a late correction of an old decision, not a new observation of the provider now; a revision, a
                # retraction and a zero-influence event are not observations at all.
                alpha0, beta0, pulls0 = current(key, arm)
                mass_scale, mass_epoch = self._store.evidence_mass(key, arm, conn)
                fresh_operational = signal_kind in ("completion", "failure") and prior is None and revision == 0
                if self._changepoint_for(key) and fresh_operational:
                    detector = copy.deepcopy(self._detectors.get((key, arm))
                                             or PageHinkley(self._ph_delta, self._ph_lambda))
                    fired = detector.observe(reward)
                    if fired:
                        alpha0, beta0 = 1.0, 1.0
                        mass_scale, mass_epoch = 0.0, mass_epoch + 1
                        installed = PageHinkley(self._ph_delta, self._ph_lambda)
                        after_commit.append(lambda: self._detectors.__setitem__((key, arm), installed))
                        after_commit.append(lambda: setattr(self, "_change_points", self._change_points + 1))
                        logger.warning(
                            "CHANGE-POINT detected: key=%s arm=%s — posterior RESET to the prior "
                            "(a provider may have changed; Page-Hinkley downward shift)", key, arm)
                    else:
                        advanced = detector
                        after_commit.append(lambda: self._detectors.__setitem__((key, arm), advanced))

                b, w = ThompsonSampler.propose(reward, weight, rng)
                proposed[(key, arm)] = ThompsonSampler.project(
                    alpha0, beta0, pulls0, b, w, sampler._gamma, sampler._cap)
                before_cap = sampler._gamma * (alpha0 + beta0) + w
                multiplier = min(1.0, sampler._cap / before_cap) if sampler._cap is not None else 1.0
                mass_scale += math.log(sampler._gamma) + math.log(multiplier)
                self._store.save_evidence_mass(key, arm, mass_scale, multiplier, mass_epoch,
                                              decision_id, signal_kind, revision, conn)
                # R4 forgetting applies to EVERY arm of the key on each observation, as the setting has always said
                # ("the per-observation discount on every arm's posterior"). Until 15 Oct 2026 only the observed arm
                # was discounted, so an arm the policy stopped choosing kept a confident, stale posterior forever: in
                # the live drift run aqd1 the bandit never returned to a recovered provider and paid 2.5x for it.
                # An unobserved arm decays TOWARD THE PRIOR, alpha <- 1 + gamma*(alpha - 1) (and beta), never toward
                # zero mass: a long-abandoned arm ends genuinely uncertain, so Thompson sampling re-probes it on its
                # own. Every contribution in (alpha - 1, beta - 1) shrinks by exactly gamma, so the arm's evidence-mass
                # scale advances by log(gamma) and a later revision still removes exactly its surviving delta.
                if sampler._gamma < 1.0:
                    for sib in list(sampler._alpha):
                        if sib == arm or (key, sib) in proposed:
                            continue
                        s_alpha, s_beta, s_pulls = current(key, sib)
                        proposed[(key, sib)] = (1.0 + sampler._gamma * (s_alpha - 1.0),
                                                1.0 + sampler._gamma * (s_beta - 1.0), s_pulls)
                        s_scale, s_epoch = self._store.evidence_mass(key, sib, conn)
                        self._store.save_arm_mass(key, sib, s_scale + math.log(sampler._gamma), s_epoch, conn)
                        uniform.setdefault((key, sib), self._uniform_pulls.get((key, sib), 0))
                delta_uniform = 1 if provenance == "uniform_prior" else 0
                uniform[(key, arm)] = uniform.get(
                    (key, arm), self._uniform_pulls.get((key, arm), 0)) + delta_uniform

                # R7: one contextual observation per decision. Feedback changes its target,
                # not its precision. The late weight p/(1-p) composes quality with the earlier
                # efficiency score; it is not a request to manufacture w independent samples.
                lints_x: list[float] | None = None
                if log_prompt_length is not None:
                    lints_x = [float(v) for v in build_feature_vector(
                        {"log_prompt_length": log_prompt_length}, task_type)]
                previous = self._store.lints_decision_state(decision_id, conn)
                previous_pairs = {(k, a) for k, a, _, _ in previous}
                # Upgrade old event-backed state lazily: before this table existed each stored
                # contextual event contributed independently. Remove those exact contributions.
                for event in old_lints_events:
                    if ((event.arm_key, event.model) not in previous_pairs
                            and event.lints_x is not None and event.lints_reward is not None):
                        previous.append((event.arm_key, event.model, event.lints_x, event.lints_reward))
                for k, a, old_x, old_reward in previous:
                    a_m, b_v = lints_current(k, a)
                    x_p = np.asarray(old_x, dtype=np.float64)
                    lints_proposed[(k, a)] = (a_m - np.outer(x_p, x_p), b_v - old_reward * x_p)

                # (kind, x, raw reward, late signal weight), grouped by the attributed arm.
                signals: dict[tuple[str, str], dict[str, tuple[list[float], float, float]]] = {}
                for event in old_lints_events:
                    if event.signal_kind == signal_kind:
                        continue  # the incoming revision replaces this signal
                    if event.lints_x is not None and event.lints_reward is not None:
                        signals.setdefault((event.arm_key, event.model), {})[event.signal_kind] = (
                            event.lints_x, event.lints_reward, event.delta_alpha + event.delta_beta)
                if lints_x is not None:
                    signals.setdefault((key, arm), {})[signal_kind] = (lints_x, reward, weight)
                corrected: list[tuple[str, str, list[float], float]] = []
                for (k, a), kinds in signals.items():
                    base = kinds.get("completion") or kinds.get("failure")
                    feedback = kinds.get("feedback")
                    selected = base or (feedback if feedback is not None and feedback[2] > 0 else None)
                    if selected is None:
                        continue
                    features, corrected_reward, _ = selected
                    if base is not None and feedback is not None:
                        _, quality, strength = feedback
                        corrected_reward = (corrected_reward + strength * quality) / (1 + strength)
                    x = np.asarray(features, dtype=np.float64)
                    a_m, b_v = lints_current(k, a)
                    lints_proposed[(k, a)] = (a_m + np.outer(x, x), b_v + corrected_reward * x)
                    corrected.append((k, a, features, corrected_reward))
                self._store.save_lints_decision_state(decision_id, corrected, conn)

                new_version = self._version + 1
                for (k, a), (alpha, beta, pulls) in proposed.items():
                    self._store.save_arm(k, a, alpha, beta, pulls, uniform.get((k, a), 0),
                                         self._original_seed_strength.get((k, a), 0.0), conn=conn)
                for (k, a), (a_m, b_v) in lints_proposed.items():
                    self._store.save_lints_arm(k, a, a_m, b_v, conn=conn)
                self._store.insert_event(RewardEventRow(
                    decision_id, signal_kind, revision, event_hash, key, arm,
                    b, w - b, 1, delta_uniform, lints_x, reward if lints_x is not None else None,
                    new_version, applied=True), conn)
                self._store.set_meta(VERSION_META_KEY, str(new_version), conn=conn)

            # COMMITTED. Only now does memory move, and it moves to exactly what is durable.
            for install in after_commit:
                install()
            for (k, a), (alpha, beta, pulls) in proposed.items():
                target = self._samplers.get(k)
                if target is None:
                    target = self._samplers.setdefault(k, self._new_sampler(k))
                target.set_state(a, alpha, beta, pulls)
            for (k, a), n in uniform.items():
                self._uniform_pulls[(k, a)] = n
            for (k, a), (a_m, b_v) in lints_proposed.items():
                lints = self._lints.setdefault(k, LinTSSampler())
                lints._ensure_arm(a)
                lints._A[a] = a_m
                lints._b[a] = b_v
            self._version = new_version
            self._count_receipt(signal_kind, "applied")
            return {"accepted": True, "applied": True, "version": new_version}

    # ── ts2: one observation per (decision, attempted arm); a rating revises, never adds ─────────────

    def _update_ts2(
        self, tenant: str, task_type: str, arm: str, reward: float, *,
        provenance: str | None, log_prompt_length: float | None, composition: str | None,
        decision_id: str, signal_kind: str, revision: int, event_hash: str,
        context: dict[str, object] | None, quality: float | None, retract: bool, decision_at_ms: int,
    ) -> dict[str, object]:
        """The accountable-learning contract (17 Oct 2026), sections 1-7. See ``ts2`` for the arithmetic.

        Identity: a completion is ``(decision, completion, 0)``; a failure is ``(decision, failure@arm, 0)`` - each failed
        arm of one decision is its own observation (A2b); a rating is ``(decision, feedback, revision)``.
        """
        key = self._key(tenant, task_type, composition) + ts2.TAG
        ident = f"failure@{arm}" if signal_kind == "failure" else signal_kind
        #: the decision time every row of this event is filed under - the observation's own once a rating finds it, so a
        #: decision's rows are compacted together
        row_time = decision_at_ms
        with self._lock:
            with self._store.transaction() as conn:
                existing = self._store.find_event(decision_id, ident, revision, conn)
                if existing is not None:
                    if existing.payload_hash != event_hash:
                        self._count_receipt(signal_kind, "conflict")
                        raise EventConflict(
                            f"event {decision_id}|{ident}|{revision} was already recorded with a different payload")
                    self._count_receipt(signal_kind, "duplicate")
                    return {"accepted": True, "applied": existing.ack_applied, "version": existing.ack_version,
                            "reason": existing.ack_reason}
                inline = self._check_history_window(decision_at_ms, conn)
                sampler = self._samplers.get(key) or self._new_sampler(key)
                proposed: dict[str, tuple[float, float, int]] = {}
                installs: list[Callable[[], None]] = []
                if inline:
                    # counted only once the event's transaction commits the compaction with it
                    installs.append(lambda: self._count_inline_compaction(inline))
                change = _Ts2Change()

                def current(a: str) -> tuple[float, float, int]:
                    return proposed[a] if a in proposed else sampler.state(a)

                def unapplied(reason: str) -> dict[str, object]:
                    self._store.insert_event(RewardEventRow(
                        decision_id, ident, revision, event_hash, key, arm, 0.0, 0.0, 0, 0, None, None,
                        self._version, applied=False, ack_flag=False, ack_reason=reason, decision_at_ms=row_time), conn)
                    self._count_receipt(signal_kind, reason)
                    return {"accepted": True, "applied": False, "version": self._version, "reason": reason}

                def feature_vector() -> list[float] | None:
                    if log_prompt_length is None:
                        return None
                    return [float(v) for v in build_feature_vector({"log_prompt_length": log_prompt_length}, task_type)]

                def apply_observation(obs: dict[str, Any], target: float, detector_input: float | None) -> float:
                    """A NEW terminal observation: optional detector input, one aging tick for every arm of the key, the
                    unit (b, 1-b) on this arm, the cap. Records the observation's mass so a later rating can replace
                    exactly what survives of it. Returns the cap factor (the unit's mass right after application)."""
                    b = ts2.binarise(float(obs["u"]), target)
                    alpha0, beta0, pulls0 = current(arm)
                    scale, epoch = self._store.evidence_mass(key, arm, conn)
                    if self._changepoint_for(key) and detector_input is not None:
                        stored = self._store.detector(key, arm, conn)
                        detector = (PageHinkley.from_state(stored) if stored is not None
                                    else PageHinkley(self._ph_delta, self._ph_lambda))
                        if detector.observe(detector_input):
                            alpha0, beta0 = 1.0, 1.0
                            scale, epoch = 0.0, epoch + 1
                            detector = PageHinkley(self._ph_delta, self._ph_lambda)
                            installs.append(lambda: setattr(self, "_change_points", self._change_points + 1))
                            logger.warning("CHANGE-POINT detected: key=%s arm=%s - posterior RESET to the prior "
                                           "(fresh terminal observations shifted down; Page-Hinkley)", key, arm)
                        self._store.save_detector(key, arm, detector.to_state(), conn)
                    gamma = sampler._gamma
                    log_gamma = math.log(gamma)
                    for sib in list(sampler._alpha):
                        if sib == arm:
                            continue
                        s_alpha, s_beta, s_pulls = current(sib)
                        s_alpha, s_beta = ts2.age(s_alpha, s_beta, gamma)
                        proposed[sib] = (s_alpha, s_beta, s_pulls)
                        s_scale, s_epoch = self._store.evidence_mass(key, sib, conn)
                        self._store.save_arm_mass(key, sib, s_scale + log_gamma, s_epoch, conn)
                    alpha1, beta1, factor = ts2.observe(alpha0, beta0, b, gamma, sampler._cap)
                    proposed[arm] = (alpha1, beta1, pulls0 + 1)
                    scale_after = scale + log_gamma + math.log(factor)
                    self._store.save_arm_mass(key, arm, scale_after, epoch, conn)
                    change.uniform = 1 if provenance == "uniform_prior" else 0
                    x = obs.get("lints_x")
                    if x is not None:
                        xv = np.asarray(x, dtype=np.float64)
                        change.lints = (np.outer(xv, xv), target * xv)
                    obs.update(target=target, b=b, scale_at_apply=scale_after, mass_at_apply=factor,
                               epoch_at_apply=epoch, applied=1)
                    self._store.save_ts2_observation(obs, conn)
                    return factor

                if signal_kind in ("completion", "failure"):
                    obs: dict[str, Any] = {
                        "decision_id": decision_id, "arm": arm, "arm_key": key, "kind": signal_kind,
                        "u": ts2.coupled_uniform(key, decision_id, arm), "context": context,
                        "decision_at_ms": decision_at_ms, "feedback_revision": -1, "rated": 0, "applied": 0,
                        "lints_x": feature_vector(), "base_target": 0.0, "target": None, "b": None,
                        "scale_at_apply": None, "mass_at_apply": None, "epoch_at_apply": None}
                    if signal_kind == "completion":
                        if context is None:
                            raise ts2.CompositionMismatch("a ts2 completion carries its context")
                        base = ts2.compose(context, None)
                        if base is not None and abs(base - reward) > ts2.COMPOSITION_TOLERANCE:
                            raise ts2.CompositionMismatch(
                                f"gateway composed {reward!r}, the learner recomposes {base!r} from the same context")
                        obs["base_target"] = base
                        target = base
                        pending = self._store.ts2_pending(decision_id, conn)
                        if pending is not None:
                            p_revision, p_quality, p_retract = pending
                            recomposed = base if p_retract else ts2.compose(context, p_quality)
                            if recomposed is not None:
                                target = recomposed
                                obs.update(feedback_revision=p_revision, rated=0 if p_retract else 1)
                                self._store.delete_ts2_pending(decision_id, conn)
                        if target is None:
                            # RATE with no quality component yet: recorded with its context and NOT applied - no
                            # evidence, no aging tick, no detector input. Its first rating applies it.
                            self._store.save_ts2_observation(obs, conn)
                            return unapplied("awaiting_quality")
                        detector_input = base
                    else:
                        target, detector_input = 0.0, 0.0
                    change.rated = int(obs["rated"])
                    factor = apply_observation(obs, target, detector_input)
                    b = float(obs["b"])
                    event = RewardEventRow(decision_id, ident, revision, event_hash, key, arm,
                                           b * factor, (1.0 - b) * factor, 1, change.uniform, obs["lints_x"],
                                           target if obs["lints_x"] is not None else None, self._version + 1,
                                           applied=True, ack_flag=True)
                    receipt = "applied"
                else:
                    prior = self._store.latest_applied_event(decision_id, "feedback", conn)
                    if prior is not None and prior.revision > revision:
                        return unapplied("stale_revision_not_applied")
                    found = self._store.ts2_completion(decision_id, conn)
                    if found is None:
                        pending = self._store.ts2_pending(decision_id, conn)
                        if pending is not None and pending[0] > revision:
                            return unapplied("stale_revision_not_applied")
                        self._store.save_ts2_pending(decision_id, revision, quality, retract, decision_at_ms, conn)
                        return unapplied("pending_awaiting_completion")
                    obs = dict(found)
                    if obs["decision_at_ms"] is not None:
                        row_time = int(obs["decision_at_ms"])
                    if obs["arm_key"] != key or obs["arm"] != arm:
                        raise EventConflict(f"rating {decision_id} names {key}/{arm}, its decision is "
                                            f"{obs['arm_key']}/{obs['arm']}")
                    if revision <= int(obs["feedback_revision"]):
                        # a newer rating already reached this observation without an applied event of its own (it
                        # waited as pending and was folded in by the completion): an older one never replaces it
                        return unapplied("stale_revision_not_applied")
                    ctx = dict(obs["context"] or {})
                    base = obs["base_target"]
                    if retract and base is None and obs["applied"]:
                        # a RATE decision has no unrated reward to return to: withdrawing its only quality is recorded,
                        # and the observation keeps the rating it has until a newer one replaces it
                        return unapplied("retraction_without_base")
                    if prior is not None:
                        self._store.mark_superseded(prior.decision_id, prior.signal_kind, prior.revision, conn)
                    recomposed = base if retract else ts2.compose(ctx, quality)
                    now_rated = 0 if retract else 1
                    if not obs["applied"]:
                        if recomposed is None:
                            return unapplied("awaiting_quality")
                        # the first quality for a RATE decision: it becomes an observation now - an operational target
                        # it never had, so no detector input
                        obs.update(feedback_revision=revision, rated=now_rated)
                        change.rated = now_rated
                        factor = apply_observation(obs, float(recomposed), None)
                        b = float(obs["b"])
                        event = RewardEventRow(decision_id, ident, revision, event_hash, key, arm,
                                               b * factor, (1.0 - b) * factor, 1, change.uniform, None,
                                               float(recomposed), self._version + 1, applied=True, ack_flag=True)
                        receipt = "applied_first_quality"
                    else:
                        new_target = float(base if recomposed is None else recomposed)
                        b_old = float(obs["b"])
                        b_new = ts2.binarise(float(obs["u"]), new_target)
                        scale_now, epoch_now = self._store.evidence_mass(key, arm, conn)
                        mass = ts2.surviving(float(obs["mass_at_apply"]), float(obs["scale_at_apply"]),
                                             int(obs["epoch_at_apply"]), scale_now, epoch_now)
                        alpha0, beta0, pulls0 = current(arm)
                        if mass > 0.0 and b_new != b_old:
                            proposed[arm] = (*ts2.correct(alpha0, beta0, mass, b_old, b_new), pulls0)
                        change.rated = now_rated - int(obs["rated"])
                        if obs["lints_x"] is not None:
                            xv = np.asarray(obs["lints_x"], dtype=np.float64)
                            change.lints = (np.zeros((D, D), dtype=np.float64),
                                            (new_target - float(obs["target"])) * xv)
                        obs.update(target=new_target, b=b_new, feedback_revision=revision, rated=now_rated)
                        self._store.save_ts2_observation(obs, conn)
                        event = RewardEventRow(decision_id, ident, revision, event_hash, key, arm,
                                               mass * (b_new - b_old), mass * (b_old - b_new), 0, 0, None, new_target,
                                               self._version + 1, applied=True, ack_flag=True)
                        receipt = "applied_correction"

                rated_delta = change.rated
                if rated_delta:
                    self._store.add_rated(key, arm, rated_delta, conn)
                new_version = self._version + 1
                uniform_after = self._uniform_pulls.get((key, arm), 0) + change.uniform
                for a, (alpha, beta, pulls) in proposed.items():
                    self._store.save_arm(key, a, alpha, beta, pulls,
                                         uniform_after if a == arm else self._uniform_pulls.get((key, a), 0),
                                         self._original_seed_strength.get((key, a), 0.0), conn=conn)
                lints_after: tuple[NDArray[np.float64], NDArray[np.float64]] | None = None
                lints_delta = change.lints
                if lints_delta is not None:
                    current_lints = self._lints.get(key)
                    if current_lints is not None and arm in current_lints._A:
                        a_m, b_v = current_lints._A[arm].copy(), current_lints._b[arm].copy()
                    else:
                        a_m, b_v = np.eye(D, dtype=np.float64), np.zeros(D, dtype=np.float64)
                    lints_after = (a_m + lints_delta[0], b_v + lints_delta[1])
                    self._store.save_lints_arm(key, arm, lints_after[0], lints_after[1], conn=conn)
                self._store.insert_event(dataclasses.replace(event, ack_reason=receipt, decision_at_ms=row_time), conn)
                self._store.set_meta(VERSION_META_KEY, str(new_version), conn=conn)

            # COMMITTED. Only now does memory move, and it moves to exactly what is durable.
            for install in installs:
                install()
            target_sampler = self._samplers.setdefault(key, sampler)
            for a, (alpha, beta, pulls) in proposed.items():
                target_sampler.set_state(a, alpha, beta, pulls)
            self._uniform_pulls[(key, arm)] = uniform_after
            if rated_delta:
                self._rated[(key, arm)] = max(self._rated.get((key, arm), 0) + rated_delta, 0)
            if lints_after is not None:
                lints = self._lints.setdefault(key, LinTSSampler())
                lints._ensure_arm(arm)
                lints._A[arm], lints._b[arm] = lints_after
            self._version = new_version
            self._count_receipt(signal_kind, receipt)
            return {"accepted": True, "applied": True, "version": new_version, "reason": receipt}

    def _count_inline_compaction(self, rows: int) -> None:
        m = self._maintenance
        m["inline_compacted_events"] = int(m["inline_compacted_events"]) + rows  # type: ignore[call-overload]

    def _now_ms(self) -> int:
        return int(self._clock() * 1000)

    def _check_history_window(self, decision_at_ms: int, conn: sqlite3.Connection) -> int:
        """The history fence (contract, section 9), inside the event's own transaction. A decision older than the
        supported window, or than the committed watermark, may have lost its identities to compaction: applying an event
        for it could apply it a second time, so it is refused - by the WINDOW first, so whether maintenance has run yet
        never changes the answer. The decision time is the gateway's (minted at decision, signed in a rating's envelope),
        never a caller's; the watermark is the learner's own committed fence. Returns the ts2 rows compacted inline."""
        now = self._now_ms()
        if decision_at_ms < now - self._history_window_ms - self._history_skew_ms:
            raise HistoryRefusal("outside_history_window",
                                 f"decision at {decision_at_ms} is older than the supported history window")
        if decision_at_ms < self._store.history_watermark(conn):
            raise HistoryRefusal("outside_history_window",
                                 f"decision at {decision_at_ms} is below the compacted history watermark")
        if decision_at_ms > now + self._history_skew_ms:
            raise HistoryRefusal("decision_time_in_future",
                                 f"decision at {decision_at_ms} is beyond the clock-skew allowance")
        _, ts2_rows = self._store.history_counts(conn)
        if ts2_rows >= self._store.ts2_history_limit:
            # The budget is reached, but rows OUTSIDE the window may simply be waiting for the next maintenance run:
            # compact them here, in this event's transaction, before calling the history full. Only a budget still
            # full of decisions inside the window is history_full_within_window.
            target = now - self._history_window_ms - self._history_skew_ms
            compacted = 0
            while True:
                watermark, deleted = self._store.compact_ts2(target, self._history_batch, conn)
                compacted += deleted
                if watermark >= target or deleted == 0:
                    break
            return compacted
        return 0

    def maintain(self) -> dict[str, object]:
        """Compact the ts2 history below ``now - W - skew`` (contract, section 9): bounded passes, each one transaction
        under the registry lock that commits the advanced watermark together with the deletion. The arm states are the
        checkpoint and are not touched, so publication is unchanged by maintenance. Safe to interrupt anywhere: a pass
        either committed (fence and deletion) or did not happen."""
        target = self._now_ms() - self._history_window_ms - self._history_skew_ms
        compacted = 0
        passes = 0
        try:
            while True:
                with self._lock, self._store.transaction() as conn:
                    watermark, deleted = self._store.compact_ts2(target, self._history_batch, conn)
                compacted += deleted
                passes += 1
                if watermark >= target or deleted == 0:
                    break
        except Exception as e:  # counted and published, then raised for the caller's log
            with self._lock:
                self._maintenance["last_error"] = type(e).__name__
            raise
        with self._lock:
            m = self._maintenance
            m["runs"] = int(m["runs"]) + 1  # type: ignore[call-overload]
            m["passes"] = int(m["passes"]) + passes  # type: ignore[call-overload]
            m["compacted_events"] = int(m["compacted_events"]) + compacted  # type: ignore[call-overload]
            m["last_at_ms"] = self._now_ms()
            m["last_compacted"] = compacted
            m["last_error"] = None
        if compacted:
            logger.info("history maintenance: compacted %d ts2 events in %d passes, watermark %d", compacted, passes,
                        target)
        return self.history_doc()

    def history_doc(self) -> dict[str, object]:
        """The history lifecycle as published: budget, retained rows, the window, the fence and maintenance - bounded,
        so a dashboard and an alert can show approaching capacity before learning is refused."""
        total, ts2_rows, watermark = self._store.read_history()
        limit = self._store.ts2_history_limit
        utilization = ts2_rows / limit if limit else 0.0
        with self._lock:
            maintenance = dict(self._maintenance)
            refused = {kind: {r: n for r, n in counts.items()
                              if r in ("outside_history_window", "decision_time_in_future", "history_full_within_window",
                                       "history_full_ts1")}
                       for kind, counts in self._receipt_counts.items()}
            if utilization >= 0.8 and not self._capacity_warned:
                self._capacity_warned = True
                logger.warning("LEARNING HISTORY at %.0f%% of its ts2 budget (%d/%d) inside the supported window: "
                               "learning will be refused when full - raise BANDIT_HISTORY_MAX_EVENTS or reduce the "
                               "arrival rate (history runbook)", utilization * 100, ts2_rows, limit)
            elif utilization < 0.7:
                self._capacity_warned = False
        return {"window_ms": self._history_window_ms, "skew_ms": self._history_skew_ms,
                "envelope_ttl_ms": self._history_envelope_ttl_ms, "watermark_ms": watermark,
                "ts2_events": ts2_rows, "ts2_limit": limit, "utilization": round(utilization, 6),
                "ts1_events": total - ts2_rows, "ts1_limit": self._store.reward_event_limit,
                "maintenance": maintenance, "refused": {k: v for k, v in refused.items() if v},
                "storage_bytes": self._store.storage_bytes()}
        return None

    #: R7: the RULED shipped default for how many live observations an offline prior is WORTH.
    #: See seed() for the four reasons. The per-process value is BANDIT_SEED_STRENGTH.
    DEFAULT_SEED_STRENGTH = 10.0

    @property
    def seed_strength(self) -> float:
        return self._seed_strength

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

        Like ``update``, the whole seed commits in one transaction before memory moves.
        """
        n = self._seed_strength if strength is None else float(strength)
        if n <= 0:
            raise ValueError("seed strength must be positive")

        seeded: list[dict[str, object]] = []
        refused: list[dict[str, object]] = []
        proposed: dict[tuple[str, str], tuple[float, float, int]] = {}
        with self._lock:
            for key, arms in keys.items():
                sampler = self._samplers.get(key)
                for arm, prior_mean in arms.items():
                    if not 0.0 <= prior_mean <= 1.0:
                        refused.append({"key": key, "arm": arm,
                                        "reason": f"prior_mean {prior_mean} is outside [0,1]"})
                        continue
                    alpha0, beta0, pulls0 = sampler.state(arm) if sampler is not None else (1.0, 1.0, 0)
                    evidence = alpha0 + beta0 - 2.0
                    if evidence > 1e-9 and not force:
                        refused.append({
                            "key": key, "arm": arm,
                            "reason": f"already carries {evidence:.1f} observations - "
                                      "seeding would overwrite learned belief (pass force=true "
                                      "only if that is what you mean)"})
                        continue
                    proposed[(key, arm)] = (1.0 + n * prior_mean, 1.0 + n * (1.0 - prior_mean), pulls0)
                    seeded.append({"key": key, "arm": arm, "prior_mean": prior_mean,
                                   "alpha": proposed[(key, arm)][0], "beta": proposed[(key, arm)][1]})
            new_version = self._version + 1 if seeded else self._version
            if seeded:
                with self._store.transaction() as conn:
                    for (key, arm), (alpha, beta, pulls) in proposed.items():
                        self._store.save_arm(key, arm, alpha, beta, pulls,
                                             self._uniform_pulls.get((key, arm), 0), n, conn=conn)
                        _, epoch = self._store.evidence_mass(key, arm, conn)
                        conn.execute("INSERT OR REPLACE INTO arm_evidence_mass VALUES (?, ?, ?, ?)",
                                     (key, arm, 0.0, epoch + 1))
                    self._store.set_meta(VERSION_META_KEY, str(new_version), conn=conn)
                for (key, arm), (alpha, beta, pulls) in proposed.items():
                    target = self._samplers.get(key)
                    if target is None:
                        target = self._samplers.setdefault(key, self._new_sampler(key))
                    target.set_state(arm, alpha, beta, pulls)
                    self._original_seed_strength[(key, arm)] = n
                self._version = new_version
        logger.info(
            "SEEDED %d arm(s) across %d key(s) at strength %.1f from source=%r; %d refused. "
            "This is an offline prior, not evidence: it is recorded per arm and published as "
            "'original_seed_strength' so any surface can say what an arm was seeded with.",
            len(seeded), len({s["key"] for s in seeded}), n, source, len(refused),
        )
        return {"strength": n, "source": source, "seeded": seeded, "refused": refused,
                "version": self._version}

    def record_refusal(self, signal_kind: str, reason: str) -> None:
        """A typed refusal raised out of an event's transaction (history window, capacity), counted with the receipts so
        the published history block and /policy/receipts show what was refused and why."""
        with self._lock:
            self._count_receipt(signal_kind, reason)

    def _count_receipt(self, signal_kind: str, outcome: str) -> None:
        kinds = self._receipt_counts.setdefault(signal_kind, {})
        kinds[outcome] = kinds.get(outcome, 0) + 1

    def receipts(self) -> dict[str, object]:
        """Posted-event outcomes since this process started, plus the durable ledger's row counts."""
        with self._lock:
            process = {k: dict(v) for k, v in self._receipt_counts.items()}
        return {"process_since_start": process, "durable_ledger": self._store.event_counts(),
                "note": "a duplicate post repeats the original acknowledgement and applies nothing; count "
                        "applied ratings from 'applied', never from HTTP 202s"}

    def parameters_doc(self) -> dict[str, object]:
        """The published document the gateway snapshots: version + per-key per-arm Beta(α,β)."""
        with self._lock:
            keys = {
                key: {
                    "arms": {
                        arm: {"alpha": sampler._alpha[arm], "beta": sampler._beta[arm],
                              # R8: what the arm was seeded with originally, not a share of the
                              # current belief. Additive on the wire.
                              "original_seed_strength": self._original_seed_strength.get((key, arm), 0.0),
                              # ts2: three DIFFERENT quantities, published apart (contract, section 10)
                              **({"observed": sampler._pulls[arm],
                                  "rated": self._rated.get((key, arm), 0),
                                  "effective_mass": sampler._alpha[arm] + sampler._beta[arm] - 2.0}
                                 if key.endswith(ts2.TAG) else {})}
                        for arm in sampler._alpha
                    },
                    **({"learning_semantics": ts2.SEMANTICS} if key.endswith(ts2.TAG) else {}),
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
            doc: dict[str, object] = {"version": self._version, "sampler": "thompson", "keys": keys,
                                      "change_points": self._change_points, "lints_keys": lints_keys}
        h = self.history_doc()
        doc["history"] = {k: h[k] for k in ("window_ms", "skew_ms", "envelope_ttl_ms", "watermark_ms", "ts2_events",
                                            "ts2_limit", "utilization")}
        return doc
