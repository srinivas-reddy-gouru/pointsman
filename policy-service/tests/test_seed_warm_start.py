"""R7 warm start: offline priors, and what happens when live evidence contradicts them.

Every arm starts at Beta(1,1) knowing nothing, while a bake-off has already measured these models
across four suites. Seeding replaces the flat prior with those measurements - but a prior that
live traffic cannot correct is worse than no prior at all, so the properties pinned here are
mostly about the prior LOSING.
"""
from __future__ import annotations

import pytest
from fastapi.testclient import TestClient

from policy_service import main
from policy_service.bandits.store import BanditStore
from policy_service.bandits.thompson_registry import ThompsonRegistry
from policy_service.settings import LearnerSettings


@pytest.fixture(autouse=True)
def _pin_r1_semantics(monkeypatch):
    # gamma=1 / no cap so the assertions below test the PRIOR's arithmetic, not R4 forgetting.
    # (R4 decay only helps the properties here: it forgets a wrong prior along with everything
    # else. Pinning it out means these numbers are the worst case, not the typical one.)
    monkeypatch.setenv("BANDIT_DECAY_GAMMA", "1.0")
    monkeypatch.setenv("BANDIT_POSTERIOR_CAP", "1000000")


def registry(tmp_path) -> ThompsonRegistry:
    return ThompsonRegistry(BanditStore(str(tmp_path / "t.db")))


def mean(r: ThompsonRegistry, key: str, arm: str) -> float:
    a = r.parameters_doc()["keys"][key]["arms"][arm]
    return a["alpha"] / (a["alpha"] + a["beta"])


def observe(r: ThompsonRegistry, tenant: str, task: str, arm: str, rate: float, n: int) -> None:
    """n live observations at exactly `rate`, without the binarization draw's noise: alternate
    deterministic 1.0/0.0 rewards in the right proportion so the assertions are about the prior's
    influence rather than about a random walk."""
    ones = round(rate * n)
    for i in range(n):
        r.update(tenant, task, arm, 1.0 if i < ones else 0.0)


# ── the strength ruling ───────────────────────────────────────────────────────

def test_the_prior_is_exactly_n_pseudo_observations_at_the_stated_mean(tmp_path) -> None:
    """"A prior worth N observations" is a claim with an exact meaning, and this is it:
    Beta(1 + N*p, 1 + N*(1-p)). The posterior mean is not p - it is the Beta(1,1) prior updated
    by N observations at p - and that difference is deliberate, because a seeded arm should not
    claim more certainty than N observations buys."""
    r = registry(tmp_path)
    r.seed({"t:mmlu": {"grok": 0.9}}, strength=10, source="test")

    arm = r.parameters_doc()["keys"]["t:mmlu"]["arms"]["grok"]
    assert arm["alpha"] == pytest.approx(1 + 10 * 0.9)
    assert arm["beta"] == pytest.approx(1 + 10 * 0.1)
    assert arm["original_seed_strength"] == 10.0
    assert mean(r, "t:mmlu", "grok") == pytest.approx(10 / 12)


def test_the_default_strength_stays_under_the_gateways_confidence_gate() -> None:
    """The gateway's learned-weights override engages at alpha+beta-2 >= 30 live pulls and cannot
    tell a prior from evidence. A default at or above 30 would silently satisfy a gate whose whole
    meaning is 'we have watched this arm work HERE'. This is the arithmetic of reason 4 in the
    ruling; the JVM half is LearnedWeightsSeedGateTest."""
    assert ThompsonRegistry.DEFAULT_SEED_STRENGTH == 10.0
    assert ThompsonRegistry.DEFAULT_SEED_STRENGTH < 30


# ── the property that matters: live evidence wins ─────────────────────────────

def test_live_evidence_overwhelms_a_maximally_wrong_prior(tmp_path) -> None:
    """THE property. An arm seeded at 0.95 that actually performs at 0.10: the posterior must
    converge on the traffic, not defend the prior. The numbers quoted in the ruling."""
    r = registry(tmp_path)
    r.seed({"t:chat": {"a": 0.95}}, strength=10, source="test")
    assert mean(r, "t:chat", "a") > 0.85          # the prior is believed at first, as intended

    observe(r, "t", "chat", "a", rate=0.10, n=30)
    assert mean(r, "t:chat", "a") < 0.40          # already mostly overturned

    observe(r, "t", "chat", "a", rate=0.10, n=70)
    assert mean(r, "t:chat", "a") < 0.25          # 100 observations in

    observe(r, "t", "chat", "a", rate=0.10, n=200)
    assert mean(r, "t:chat", "a") < 0.16          # 300 in, converging on the true 0.10


def test_a_wrong_prior_loses_the_LEAD_within_a_handful_of_observations(tmp_path) -> None:
    """The failure that actually costs money is not a wrong LEVEL, it is a wrong ORDER: the prior
    ranking arm A above arm B when live traffic says the reverse. A prior that took a hundred
    requests to overturn would be a prior that decides. At strength 10 the crossover is eight
    observations each."""
    r = registry(tmp_path)
    r.seed({"t:chat": {"a": 0.95, "b": 0.50}}, strength=10, source="test")
    assert mean(r, "t:chat", "a") > mean(r, "t:chat", "b")   # the prior's (wrong) order

    for _ in range(8):
        observe(r, "t", "chat", "a", rate=0.10, n=1)
        observe(r, "t", "chat", "b", rate=0.90, n=1)
    assert mean(r, "t:chat", "b") > mean(r, "t:chat", "a"), \
        "eight contradicting observations each must be enough to flip the order"


def test_a_stronger_prior_takes_proportionally_longer_to_correct(tmp_path) -> None:
    """The knob does what the ruling says it does, in the direction that makes the default a
    JUDGEMENT rather than a round number: at strength 100 the same 30 contradicting observations
    barely move the belief."""
    # Change-point detection is pinned OFF here: `observe` feeds its successes first and its failures after, a
    # genuine downward step that Page-Hinkley (on by default since 15 Oct 2026) correctly resets on - which would
    # shortcut the property under test, the seed STRENGTH's own pull. With detection on, a contradicted prior is
    # shed faster; that combined behaviour is the shipped one, and this test isolates the strength alone.
    off = LearnerSettings(bandit_changepoint_enabled=False)
    weak = ThompsonRegistry(BanditStore(str(tmp_path / "weak.db")), off)
    strong = ThompsonRegistry(BanditStore(str(tmp_path / "strong.db")), off)
    for r, n in ((weak, 10), (strong, 100)):
        r.seed({"t:chat": {"a": 0.95}}, strength=n, source="test")
        observe(r, "t", "chat", "a", rate=0.10, n=30)

    assert mean(weak, "t:chat", "a") < 0.40
    assert mean(strong, "t:chat", "a") > 0.70


# ── per key, never global ─────────────────────────────────────────────────────

def test_the_prior_is_per_sampling_key(tmp_path) -> None:
    """The bake-off measured per suite and the whole point of the task-hint work is that arms rank
    differently per task. A single blended prior would discard exactly the distinction the data
    contains, so seeding names a key per prior and they do not leak into each other."""
    r = registry(tmp_path)
    r.seed({"t:mmlu": {"grok": 0.93, "deepseek": 0.82},
            "t:code": {"grok": 0.29, "deepseek": 0.96}}, strength=10, source="bakeoff")

    assert mean(r, "t:mmlu", "grok") > mean(r, "t:mmlu", "deepseek")
    assert mean(r, "t:code", "deepseek") > mean(r, "t:code", "grok")   # the ORDER inverts


def test_seeding_a_composition_tagged_key_lands_in_that_partition(tmp_path) -> None:
    """A prior computed under one reward composition is not a prior for another, and the key is
    what keeps them apart (R6). Seeding the tagged key must not touch the untagged one."""
    r = registry(tmp_path)
    r.seed({"t:chat|rc=rate": {"a": 0.9}}, strength=10, source="test")

    doc = r.parameters_doc()["keys"]
    assert "t:chat|rc=rate" in doc
    assert "t:chat" not in doc


# ── refusals: never silent, never surprising ──────────────────────────────────

def test_seeding_refuses_an_arm_that_already_carries_live_evidence(tmp_path) -> None:
    """Overwriting learned belief with offline data is the one thing an operator running this
    would not expect it to do. Refused, listed, and the live belief left exactly as it stood."""
    r = registry(tmp_path)
    observe(r, "t", "chat", "a", rate=1.0, n=5)
    before = mean(r, "t:chat", "a")

    result = r.seed({"t:chat": {"a": 0.1}}, strength=10, source="test")
    assert result["seeded"] == []
    assert len(result["refused"]) == 1
    assert "already carries" in result["refused"][0]["reason"]
    assert mean(r, "t:chat", "a") == pytest.approx(before)

    # …and force means force, for the operator who does mean it.
    forced = r.seed({"t:chat": {"a": 0.1}}, strength=10, source="test", force=True)
    assert len(forced["seeded"]) == 1
    assert mean(r, "t:chat", "a") < before


def test_an_out_of_range_prior_mean_is_refused_not_clamped(tmp_path) -> None:
    """A prior mean outside [0,1] is a mistake in whatever produced the document, and clamping it
    would hide that mistake behind a plausible number."""
    r = registry(tmp_path)
    result = r.seed({"t:chat": {"a": 1.4, "b": 0.5}}, strength=10, source="test")
    assert [x["arm"] for x in result["refused"]] == ["a"]
    assert [x["arm"] for x in result["seeded"]] == ["b"]


def test_a_non_positive_strength_is_refused(tmp_path) -> None:
    r = registry(tmp_path)
    with pytest.raises(ValueError):
        r.seed({"t:chat": {"a": 0.5}}, strength=0, source="test")


# ── the original seed strength stays visible ─────────────────────────────────

def test_the_seeded_share_is_recorded_published_and_survives_a_restart(tmp_path) -> None:
    """A belief you cannot decompose is a belief an operator cannot argue with. The strength an
    arm was seeded with is stored per arm, published in the parameters document as
    original_seed_strength, and reloaded on restart. It is what the operator seeded, not a share
    of the current belief (R8, September 2026 review): under the R4 discount alpha+beta shrinks
    while this number stays; test_review_f11_seed_strength pins that case under gamma 0.5."""
    db = str(tmp_path / "t.db")
    r = ThompsonRegistry(BanditStore(db))
    r.seed({"t:chat": {"a": 0.9}}, strength=10, source="bakeoff-2026-08-24")
    observe(r, "t", "chat", "a", rate=1.0, n=4)

    arm = r.parameters_doc()["keys"]["t:chat"]["arms"]["a"]
    assert arm["original_seed_strength"] == 10.0
    assert arm["alpha"] + arm["beta"] - 2 == pytest.approx(14.0)   # 10 prior + 4 live

    reloaded = ThompsonRegistry(BanditStore(db))
    assert reloaded.parameters_doc()["keys"]["t:chat"]["arms"]["a"]["original_seed_strength"] == 10.0


def test_seeding_bumps_the_version_so_the_gateway_picks_it_up(tmp_path) -> None:
    """The gateway polls by version. A seed that did not bump it would sit in the store, invisible
    to routing until the next unrelated reward happened to publish it."""
    r = registry(tmp_path)
    before = r.parameters_doc()["version"]
    r.seed({"t:chat": {"a": 0.9}}, strength=10, source="test")
    assert r.parameters_doc()["version"] > before

    # A seed that changed nothing must NOT bump it - a version change is a claim about content.
    unchanged = r.parameters_doc()["version"]
    r.seed({"t:chat": {"a": 0.1}}, strength=10, source="test")   # refused: already seeded
    assert r.parameters_doc()["version"] == unchanged


# ── the endpoint ──────────────────────────────────────────────────────────────

def test_the_seed_endpoint_is_an_explicit_operation(tmp_path, monkeypatch) -> None:
    """It is an endpoint and not a boot step on purpose: a gateway that silently pre-loads beliefs
    from a file at startup is a gateway whose routing cannot be explained."""
    monkeypatch.setenv("BANDIT_DB_PATH", str(tmp_path / "t.db"))
    with TestClient(main.app) as client:
        resp = client.post("/policy/seed", json={
            "keys": {"t:mmlu": {"grok:grok-4.3": 0.927, "deepseek:deepseek-chat": 0.820}},
            "strength": 10,
            "source": "bakeoff-2026-08-24 mmlu 150 samples/model",
        })
        assert resp.status_code == 200
        body = resp.json()
        assert len(body["seeded"]) == 2
        assert body["refused"] == []
        assert body["strength"] == 10.0

        published = client.get("/policy/parameters").json()["keys"]["t:mmlu"]["arms"]
        assert published["grok:grok-4.3"]["original_seed_strength"] == 10.0
        grok = published["grok:grok-4.3"]
        deepseek = published["deepseek:deepseek-chat"]
        assert (grok["alpha"] / (grok["alpha"] + grok["beta"])
                > deepseek["alpha"] / (deepseek["alpha"] + deepseek["beta"]))


def test_the_endpoint_requires_a_source(tmp_path, monkeypatch) -> None:
    """`source` is free text and REQUIRED: it is written into the log line that will one day be
    the only record of why an arm started where it did."""
    monkeypatch.setenv("BANDIT_DB_PATH", str(tmp_path / "t.db"))
    with TestClient(main.app) as client:
        resp = client.post("/policy/seed", json={"keys": {"t:mmlu": {"a": 0.9}}})
        assert resp.status_code == 422
