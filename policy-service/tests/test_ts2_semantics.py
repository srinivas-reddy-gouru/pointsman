"""Learning semantics ts2 (accountable-learning contract, 17 October 2026).

The cases of the contract, each with the state delta it promises, and an INDEPENDENT reference: a plain list of
observations per arm, each with its surviving mass and its current binarised target, against which the registry's
incremental arithmetic (aging, caps, resets, corrections) must agree for every history tried.
"""
from __future__ import annotations

import math
import random
import time

import pytest

from policy_service.bandits import ts2
from policy_service.bandits.store import BanditStore
from policy_service.bandits.thompson_registry import EventConflict, ThompsonRegistry
from policy_service.settings import LearnerSettings

KEY = "t:code" + ts2.TAG


def now() -> int:
    """A decision made just now, by the learner's own clock - inside the supported history window (Phase 4)."""
    return int(time.time() * 1000)


def registry(tmp_path, name: str = "ts2", **settings: object) -> ThompsonRegistry:
    settings.setdefault("bandit_changepoint_enabled", False)
    return ThompsonRegistry(BanditStore(str(tmp_path / f"{name}.db")), LearnerSettings(**settings))


def context(composition: str = "additive", p: float = 0.5, latency: int = 100, cost: float | None = 0.6,
            length: float = 1.0, explicit_weight: float = 1.0) -> dict[str, object]:
    components = {"latency": ts2._clamp01(1.0 - (latency - 2000) / 2000), "length": length}
    if cost is not None:
        components["cost"] = cost
    return {"composition": composition, "quality_preference": p,
            "weights": {"latency": 1.0, "length": 1.0, "cost": 1.0, "explicit": explicit_weight, "judge": 1.0},
            "latency_target_ms": 2000, "latency_ms": latency, "components": components,
            "cost_absent_reason": None if cost is not None else "no_alternatives",
            "cost_usd": 0.001, "price_class": "declared", "served_provider": "v", "served_model": "m"}


def complete(r: ThompsonRegistry, arm: str, decision: str, ctx: dict[str, object] | None = None,
             at: int | None = None) -> dict[str, object]:
    ctx = ctx or context()
    base = ts2.compose(ctx, None)
    reward = 0.0 if base is None else base   # RATE with no quality component: the gateway sends its context anyway
    return r.update("t", "code", arm, reward, decision_id=decision, signal_kind="completion", revision=0,
                    event_hash=f"c|{decision}|{arm}|{reward}", semantics="ts2", context=ctx, decision_at_ms=now() if at is None else at)


def fail(r: ThompsonRegistry, arm: str, decision: str, at: int | None = None) -> dict[str, object]:
    return r.update("t", "code", arm, 0.0, decision_id=decision, signal_kind="failure", revision=0,
                    event_hash=f"f|{decision}|{arm}", semantics="ts2", decision_at_ms=now() if at is None else at)


def rate(r: ThompsonRegistry, arm: str, decision: str, quality: float | None, revision: int = 0,
         retract: bool = False, at: int | None = None) -> dict[str, object]:
    return r.update("t", "code", arm, quality if quality is not None else 0.0, decision_id=decision,
                    signal_kind="feedback", revision=revision, event_hash=f"r|{decision}|{revision}|{quality}|{retract}",
                    semantics="ts2", quality=quality, retract=retract, decision_at_ms=now() if at is None else at)


def state(r: ThompsonRegistry, arm: str) -> tuple[float, float, int]:
    return r._samplers[KEY].state(arm)


def evidence(r: ThompsonRegistry, arm: str) -> float:
    alpha, beta, _ = state(r, arm)
    return alpha + beta - 2.0


def observation(r: ThompsonRegistry, decision: str) -> dict[str, object]:
    with r._store.transaction() as conn:
        obs = r._store.ts2_completion(decision, conn)
    assert obs is not None
    return obs


# ── one unit per decision ────────────────────────────────────────────────────────────────────────


def test_a_rating_at_the_extreme_preference_never_adds_evidence(tmp_path) -> None:
    r = registry(tmp_path, bandit_decay_gamma=1.0, bandit_posterior_cap=1_000_000)
    complete(r, "a", "one-request", context(p=1.0, explicit_weight=99.0))
    rate(r, "a", "one-request", 1.0)
    assert abs(evidence(r, "a") - 1.0) < 1e-12, "one decision and its rating are one unit of evidence"
    rate(r, "a", "one-request", 0.0, revision=1)
    rate(r, "a", "one-request", 1.0, revision=2)
    assert abs(evidence(r, "a") - 1.0) < 1e-12, "revisions do not add evidence either"
    assert state(r, "a")[2] == 1, "one observed decision"


def test_independent_requests_add_one_unit_each(tmp_path) -> None:
    r = registry(tmp_path, bandit_decay_gamma=1.0, bandit_posterior_cap=1_000_000)
    for i in range(25):
        complete(r, "a", f"req-{i}")
    assert abs(evidence(r, "a") - 25.0) < 1e-12 and state(r, "a")[2] == 25


def test_a_rating_moves_the_target_and_the_published_quantities_stay_apart(tmp_path) -> None:
    r = registry(tmp_path, bandit_decay_gamma=1.0, bandit_posterior_cap=1_000_000)
    for i in range(40):
        complete(r, "a", f"d-{i}", context(p=0.9))
    for i in range(10):
        rate(r, "a", f"d-{i}", 0.0)
    obs = observation(r, "d-0")
    assert obs["target"] < obs["base_target"], "a zero rating lowered the decision's target"
    arm = r.parameters_doc()["keys"][KEY]["arms"]["a"]
    assert (arm["observed"], arm["rated"]) == (40, 10)
    assert abs(arm["effective_mass"] - 40.0) < 1e-12
    assert r.parameters_doc()["keys"][KEY]["learning_semantics"] == "ts2"


def test_under_rate_a_late_rating_keeps_the_consumption_of_the_request_it_rates(tmp_path) -> None:
    """The audit's A2c: equal ratings on a fast and a slow answer must not become equal rewards because they came late.
    Under RATE an unrated completion has no quality: it is recorded with its context and applied by its first rating."""
    r = registry(tmp_path, bandit_decay_gamma=1.0)
    ack = complete(r, "a", "fast", context("rate", latency=100))
    assert ack["applied"] is False and ack["reason"] == "awaiting_quality"
    complete(r, "a", "slow", context("rate", latency=10_000))
    assert KEY not in r._samplers, "no evidence before a quality exists"
    assert rate(r, "a", "fast", 1.0)["applied"] is True
    rate(r, "a", "slow", 1.0)
    fast, slow = observation(r, "fast")["target"], observation(r, "slow")["target"]
    assert fast > slow, f"equal ratings composed to {fast} (100 ms) and {slow} (10 s)"
    assert abs(fast - 1.0 / (1.0 + 100 / 2000 + 1.0 * (1.0 - 0.6))) < 1e-12
    assert abs(evidence(r, "a") - 2.0) < 1e-12 and state(r, "a")[2] == 2


def test_under_rate_a_rating_before_the_completion_applies_it_when_it_arrives(tmp_path) -> None:
    r = registry(tmp_path, bandit_decay_gamma=1.0)
    assert rate(r, "a", "d", 1.0)["reason"] == "pending_awaiting_completion"
    assert complete(r, "a", "d", context("rate", latency=4000))["applied"] is True
    assert abs(observation(r, "d")["target"] - 1.0 / (1.0 + 2.0 + 0.4)) < 1e-12


# ── attempts and aging ───────────────────────────────────────────────────────────────────────────


def test_each_failed_arm_of_one_decision_is_its_own_observation(tmp_path) -> None:
    r = registry(tmp_path, bandit_decay_gamma=1.0)
    assert fail(r, "x", "d-1")["applied"] is True
    assert fail(r, "y", "d-1")["applied"] is True
    complete(r, "z", "d-1")
    for arm in ("x", "y"):
        alpha, beta, pulls = state(r, arm)
        assert (alpha, beta, pulls) == (1.0, 2.0, 1), f"arm {arm} did not learn exactly one failure"


def test_the_observed_arm_and_its_siblings_age_by_one_prior_preserving_rule(tmp_path) -> None:
    gamma = 0.9
    r = registry(tmp_path, bandit_decay_gamma=gamma, bandit_posterior_cap=1_000_000)
    r.seed({KEY: {"a": 0.5, "b": 0.5}}, strength=10)
    ea0, eb0 = evidence(r, "a"), evidence(r, "b")
    complete(r, "a", "tick")
    assert abs(evidence(r, "b") - gamma * eb0) < 1e-12
    assert abs(evidence(r, "a") - (gamma * ea0 + 1.0)) < 1e-12


def test_an_idle_arm_forgets_toward_the_prior_and_keeps_its_mean(tmp_path) -> None:
    r = registry(tmp_path, bandit_decay_gamma=0.999)
    r.seed({KEY: {"idle": 0.1}}, strength=100)
    for i in range(1000):
        complete(r, "active", f"active-{i}")
    alpha, beta, _ = state(r, "idle")
    assert 1.0 < alpha < 11.0 and 1.0 < beta < 91.0
    assert abs((alpha - 1.0) / (beta - 1.0) - 1.0 / 9.0) < 1e-9


# ── late corrections ─────────────────────────────────────────────────────────────────────────────


def test_a_rating_before_its_completion_waits_and_is_then_composed_in(tmp_path) -> None:
    r = registry(tmp_path, bandit_decay_gamma=1.0)
    ack = rate(r, "a", "early", 0.0)
    assert ack["applied"] is False and ack["reason"] == "pending_awaiting_completion"
    assert KEY not in r._samplers, "nothing moved before the decision was observed"
    complete(r, "a", "early", context(p=0.9))
    obs = observation(r, "early")
    assert obs["target"] == ts2.compose(dict(obs["context"]), 0.0)
    assert obs["feedback_revision"] == 0 and abs(evidence(r, "a") - 1.0) < 1e-12


def test_an_older_revision_after_a_newer_one_is_stale_and_moves_nothing(tmp_path) -> None:
    r = registry(tmp_path, bandit_decay_gamma=1.0)
    complete(r, "a", "d", context(p=0.9))
    rate(r, "a", "d", 0.0, revision=2)
    before = (state(r, "a"), observation(r, "d")["target"])
    ack = rate(r, "a", "d", 1.0, revision=1)
    assert ack["applied"] is False and ack["reason"] == "stale_revision_not_applied"
    assert (state(r, "a"), observation(r, "d")["target"]) == before


def test_an_older_rating_never_replaces_a_newer_one_that_waited_for_its_completion(tmp_path) -> None:
    """Review (17 Oct): revision 2 arrived first and waited; the completion folded it in without an applied rating event
    of its own, and revision 1 - arriving last - replaced it."""
    r = registry(tmp_path, bandit_decay_gamma=1.0)
    assert rate(r, "a", "d", 0.0, revision=2)["reason"] == "pending_awaiting_completion"
    complete(r, "a", "d", context(p=0.9))
    folded = observation(r, "d")
    assert folded["feedback_revision"] == 2
    before = state(r, "a")
    ack = rate(r, "a", "d", 1.0, revision=1)
    assert ack["applied"] is False and ack["reason"] == "stale_revision_not_applied"
    after = observation(r, "d")
    assert (after["target"], after["feedback_revision"], state(r, "a")) == (folded["target"], 2, before)
    assert rate(r, "a", "d", 1.0, revision=3)["applied"] is True, "a newer revision still applies"


def test_a_rating_on_a_failed_attempt_waits_for_a_completion_and_never_applies_to_the_failure(tmp_path) -> None:
    """Contract section 4 (revised in Phase 7): the failure floor overrides quality, and the decision may still complete
    on a later rung - so the rating waits as pending; it applies to that completion, never to the failure."""
    r = registry(tmp_path, bandit_decay_gamma=1.0)
    fail(r, "a", "d")
    before = state(r, "a")
    ack = rate(r, "b", "d", 1.0)               # the receipt names the arm that served, issued with the answer
    assert ack["applied"] is False and ack["reason"] == "pending_awaiting_completion"
    assert state(r, "a") == before, "a rating never moves a failure's evidence"
    complete(r, "b", "d", context(p=0.9))      # the next rung's completion reaches the learner after the rating
    with r._store.transaction() as conn:
        obs = r._store.ts2_completion("d", conn)
    assert obs is not None and obs["arm"] == "b" and obs["feedback_revision"] == 0 and obs["rated"] == 1


def test_withdrawing_the_only_quality_of_a_rate_decision_is_recorded_and_moves_nothing(tmp_path) -> None:
    """Review (17 Oct): RATE with no quality component has no unrated reward to return to; the retraction crashed (500)
    on float(None). It is now refused as an unapplied receipt and the observation keeps its rating."""
    r = registry(tmp_path, bandit_decay_gamma=1.0)
    ctx = context("rate", p=0.5)
    assert ts2.compose(ctx, None) is None
    assert complete(r, "a", "d", ctx)["reason"] == "awaiting_quality"
    assert rate(r, "a", "d", 0.8)["reason"] == "applied_first_quality"
    before = (state(r, "a"), observation(r, "d")["target"], observation(r, "d")["rated"])
    ack = rate(r, "a", "d", None, revision=1, retract=True)
    assert ack == {"accepted": True, "applied": False, "version": ack["version"], "reason": "retraction_without_base"}
    assert (state(r, "a"), observation(r, "d")["target"], observation(r, "d")["rated"]) == before
    assert rate(r, "a", "d", 0.2, revision=2)["reason"] == "applied_correction", "a newer rating still revises it"


def test_a_ts1_event_never_writes_into_a_key_another_learning_semantics_owns(tmp_path) -> None:
    """Gateway review (17 Oct): a pre-ts2 gateway verifying a ts2 envelope parses ``t:code|ls=ts2`` as task type
    ``code|ls=ts2`` (or composition ``rate|ls=ts2``) and posts ts1 weighted evidence the learner would rebuild into the
    ts2 key."""
    r = registry(tmp_path, bandit_decay_gamma=1.0)
    complete(r, "a", "d")
    before = state(r, "a")
    with pytest.raises(ts2.SemanticsMismatch):
        r.update("t", "code" + ts2.TAG, "a", 1.0, decision_id="old-gw", weight=3.0)
    with pytest.raises(ts2.SemanticsMismatch):
        r.update("t", "code", "a", 1.0, composition="rate" + ts2.TAG, decision_id="old-gw-rate", weight=3.0)
    assert state(r, "a") == before
    assert r.update("t", "code", "a", 1.0, decision_id="legacy")["applied"] is True, "a plain ts1 key still learns"


def test_a_cap_at_or_below_the_prior_is_refused_at_boot() -> None:
    from pydantic import ValidationError
    for cap in (2.0, 1.0):
        with pytest.raises(ValidationError):
            LearnerSettings(bandit_posterior_cap=cap)
    LearnerSettings(bandit_posterior_cap=2.5)


def test_a_retry_repeats_the_acknowledgement_and_a_changed_payload_is_a_conflict(tmp_path) -> None:
    r = registry(tmp_path, bandit_decay_gamma=1.0)
    complete(r, "a", "d")
    first = rate(r, "a", "d", 0.4)
    before = state(r, "a")
    assert rate(r, "a", "d", 0.4) == first and state(r, "a") == before
    with pytest.raises(EventConflict):
        r.update("t", "code", "a", 0.9, decision_id="d", signal_kind="feedback", revision=0, event_hash="other",
                 semantics="ts2", quality=0.9, decision_at_ms=now())


def test_a_retraction_returns_the_decision_to_its_base_composition(tmp_path) -> None:
    r = registry(tmp_path, bandit_decay_gamma=1.0)
    complete(r, "a", "d", context(p=0.9))
    base = observation(r, "d")["base_target"]
    rate(r, "a", "d", 0.0)
    rate(r, "a", "d", None, revision=1, retract=True)
    obs = observation(r, "d")
    assert obs["target"] == base and obs["rated"] == 0
    assert r.parameters_doc()["keys"][KEY]["arms"]["a"]["rated"] == 0


def test_a_rating_after_a_reset_has_no_surviving_evidence_to_move(tmp_path) -> None:
    r = registry(tmp_path, bandit_decay_gamma=1.0, bandit_changepoint_enabled=True)
    complete(r, "a", "old", context(p=0.9))
    for i in range(200):
        complete(r, "a", f"ok-{i}", context(p=0.9))
    for i in range(80):
        fail(r, "a", f"down-{i}")
    assert r.parameters_doc()["change_points"] >= 1
    before = state(r, "a")
    assert rate(r, "a", "old", 0.0)["applied"] is True
    assert state(r, "a") == before, "the old decision's evidence was reset away; its rating has nothing left to move"


# ── change detection ─────────────────────────────────────────────────────────────────────────────


def test_a_rating_flood_never_fires_the_detector_and_failures_still_do(tmp_path) -> None:
    r = registry(tmp_path, bandit_decay_gamma=1.0, bandit_changepoint_enabled=True)
    for i in range(200):
        complete(r, "a", f"ok-{i}", context(p=0.5))
    for i in range(200):
        rate(r, "a", f"ok-{i}", 0.0)
    assert r.parameters_doc()["change_points"] == 0
    for i in range(80):
        fail(r, "a", f"down-{i}")
    assert r.parameters_doc()["change_points"] >= 1


def test_detection_continues_across_a_restart(tmp_path) -> None:
    def run(restart_at: int | None) -> int:
        name = f"pers-{restart_at}"
        r = registry(tmp_path, name, bandit_decay_gamma=1.0, bandit_changepoint_enabled=True)
        for i in range(200):
            complete(r, "a", f"ok-{i}", context(p=0.5))
        fired_at = -1
        for i in range(80):
            if restart_at is not None and i == restart_at:
                r = registry(tmp_path, name, bandit_decay_gamma=1.0, bandit_changepoint_enabled=True)
            before = state(r, "a")
            fail(r, "a", f"down-{i}")
            if state(r, "a")[0] < before[0] - 0.5:
                fired_at = i
                break
        return fired_at

    uninterrupted = run(None)
    assert uninterrupted >= 0
    assert run(uninterrupted // 2) == uninterrupted, "a restart reset the detector's evidence of the degradation"


# ── integrity ────────────────────────────────────────────────────────────────────────────────────


def test_a_failed_commit_leaves_memory_and_disk_unchanged(tmp_path, monkeypatch) -> None:
    r = registry(tmp_path, "atomic", bandit_decay_gamma=0.9)
    complete(r, "a", "d-1")
    complete(r, "b", "d-2")
    before = r.parameters_doc()

    def boom(*args: object, **kwargs: object) -> None:
        raise OSError("disk full")

    monkeypatch.setattr(r._store, "insert_event", boom)
    with pytest.raises(OSError):
        complete(r, "a", "d-3")
    assert r.parameters_doc() == before
    restarted = registry(tmp_path, "atomic", bandit_decay_gamma=0.9)
    assert restarted.parameters_doc()["keys"] == before["keys"]


def test_a_composition_the_learner_cannot_reproduce_is_refused(tmp_path) -> None:
    r = registry(tmp_path)
    with pytest.raises(ts2.CompositionMismatch):
        r.update("t", "code", "a", 0.123, decision_id="d", signal_kind="completion", revision=0, event_hash="h",
                 semantics="ts2", context=context(), decision_at_ms=now())
    assert KEY not in r._samplers


def test_legacy_ts1_keys_keep_their_recorded_meaning(tmp_path) -> None:
    """Old data stays attributable to its algorithm: a ts1 event on a ts1 key is still the weighted pseudocount."""
    r = registry(tmp_path, bandit_decay_gamma=1.0, bandit_posterior_cap=1_000_000)
    r.update("t", "code", "a", 1.0, decision_id="legacy")
    r.update("t", "code", "a", 1.0, weight=3, signal_kind="feedback", decision_id="legacy")
    alpha, beta, _ = r._samplers["t:code"].state("a")
    assert alpha + beta - 2.0 == 4.0 and KEY not in r._samplers


# ── the independent reference ────────────────────────────────────────────────────────────────────


class Reference:
    """Per arm, a list of observations [mass, b]. Aging multiplies every mass of the key; a cap scales one arm's masses;
    a reset empties an arm; a correction changes one observation's b and nothing else."""

    def __init__(self, gamma: float, cap: float | None) -> None:
        self.gamma, self.cap = gamma, cap
        self.arms: dict[str, list[list[float]]] = {}
        self.where: dict[str, tuple[str, int]] = {}

    def observe(self, arm: str, decision: str, b: float) -> None:
        for obs in self.arms.values():
            for o in obs:
                o[0] *= self.gamma
        mine = self.arms.setdefault(arm, [])
        mine.append([1.0, b])
        self.where[decision] = (arm, len(mine) - 1)
        if self.cap is not None:
            total = sum(o[0] for o in mine)
            limit = self.cap - 2.0
            if total > limit:
                for o in mine:
                    o[0] *= limit / total

    def correct(self, decision: str, b: float) -> None:
        arm, i = self.where[decision]
        self.arms[arm][i][1] = b

    def alpha_beta(self, arm: str) -> tuple[float, float]:
        obs = self.arms.get(arm, [])
        return 1.0 + sum(m * b for m, b in obs), 1.0 + sum(m * (1.0 - b) for m, b in obs)


@pytest.mark.parametrize("gamma,cap", [(1.0, None), (0.95, None), (1.0, 12.0), (0.97, 9.0)])
def test_the_registry_agrees_with_an_independent_reference(tmp_path, gamma: float, cap: float | None) -> None:
    r = registry(tmp_path, f"ref-{gamma}-{cap}", bandit_decay_gamma=gamma,
                 bandit_posterior_cap=cap if cap is not None else 1e12)
    ref = Reference(gamma, cap)
    rnd = random.Random(1017)
    decisions: list[tuple[str, str]] = []
    revisions: dict[str, int] = {}
    for step in range(300):
        roll = rnd.random()
        if roll < 0.55 or not decisions:
            arm = rnd.choice(["a", "b", "c"])
            decision = f"d{step}"
            ctx = context(p=rnd.choice([0.0, 0.3, 0.9]), latency=rnd.randint(50, 5000))
            complete(r, arm, decision, ctx)
            obs = observation(r, decision)
            ref.observe(arm, decision, float(obs["b"]))
            decisions.append((decision, arm))
        elif roll < 0.7:
            arm = rnd.choice(["a", "b", "c"])
            decision = f"f{step}"
            fail(r, arm, decision)
            ref.observe(arm, decision, 0.0)
        else:
            decision, arm = rnd.choice(decisions)
            revision = revisions.get(decision, -1) + 1
            revisions[decision] = revision
            rate(r, arm, decision, rnd.choice([0.0, 0.5, 1.0]), revision=revision)
            ref.correct(decision, float(observation(r, decision)["b"]))
        for arm in ("a", "b", "c"):
            if KEY in r._samplers and arm in r._samplers[KEY]._alpha:
                alpha, beta, _ = state(r, arm)
                e_alpha, e_beta = ref.alpha_beta(arm)
                assert math.isclose(alpha, e_alpha, rel_tol=1e-9, abs_tol=1e-9), (step, arm, alpha, e_alpha)
                assert math.isclose(beta, e_beta, rel_tol=1e-9, abs_tol=1e-9), (step, arm, beta, e_beta)
                assert alpha >= 1.0 and beta >= 1.0


# ── phase review (prompt section 2): revised ratings against the final composed reward ─────────────


@pytest.mark.parametrize("settings", [{}, {"bandit_decay_gamma": 0.9, "bandit_posterior_cap": 6.0}],
                         ids=["defaults", "fast-aging-small-cap"])
def test_revised_ratings_land_exactly_where_the_final_rating_alone_would(tmp_path, settings) -> None:
    """One request rated three times, with independent traffic aging (and, at the small cap, capping) both arms between
    the ratings, ends in EXACTLY the state of the same history with only its final rating: a revision replaces the
    decision's surviving contribution, so the path does not matter. The rated decision is still one unit throughout -
    the totals equal a history with no rating at all - and the change detector (on by default) sees no rating."""

    def run(name: str, ratings: list[tuple[int, float]] | None) -> ThompsonRegistry:
        r = ThompsonRegistry(BanditStore(str(tmp_path / f"{name}.db")), LearnerSettings(**settings))
        complete(r, "a", "rated")
        for block in range(3):
            for i in range(3):
                complete(r, "a", f"a-{block}-{i}")
            for i in range(2):
                complete(r, "b", f"b-{block}-{i}", ctx=context(latency=900))
            if ratings is not None and len(ratings) == 3:
                revision, quality = ratings[block]
                rate(r, "a", "rated", quality, revision=revision)
        if ratings is not None and len(ratings) == 1:
            rate(r, "a", "rated", ratings[0][1], revision=ratings[0][0])
        return r

    revised = run("revised", [(0, 1.0), (1, 0.0), (2, 0.6)])
    final_only = run("final", [(0, 0.6)])
    unrated = run("unrated", None)
    for arm in ("a", "b"):
        ra, rb, ru = state(revised, arm), state(final_only, arm), state(unrated, arm)
        assert ra[0] == pytest.approx(rb[0], abs=1e-9) and ra[1] == pytest.approx(rb[1], abs=1e-9), arm
        assert ra[2] == rb[2] == ru[2], "a rating is never a pull"
        assert evidence(revised, arm) == pytest.approx(evidence(unrated, arm), abs=1e-9), "a rating adds no evidence"
    expected = ts2.compose(context(), 0.6)
    assert expected is not None and float(observation(revised, "rated")["target"]) == pytest.approx(expected)
    assert revised.parameters_doc()["change_points"] == 0
