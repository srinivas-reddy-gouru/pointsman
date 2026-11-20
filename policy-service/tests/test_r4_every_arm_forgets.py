"""R4 forgetting reaches EVERY arm of a key, not only the observed one (15 Oct 2026).

The defect: only the observed arm was discounted, so an arm the policy stopped choosing kept a confident, stale
posterior forever. In the live drift run (adaptive-q1 aqd1) the bandit never returned to a recovered provider and paid
2.5x for it: the recovered arm's posterior sat at mean 0.79 with mass ~975, unchanged through 20 minutes of recovery.
Now an unobserved arm decays toward the Beta(1,1) prior, its evidence-mass scale advances with the same gamma, and a
later revision of one of its events still removes exactly the surviving contribution."""
from __future__ import annotations

from policy_service.bandits.store import BanditStore
from policy_service.bandits.thompson_registry import ThompsonRegistry

GAMMA = 0.999


def _registry(tmp_path, monkeypatch, gamma: float = GAMMA) -> ThompsonRegistry:
    monkeypatch.setenv("BANDIT_DECAY_GAMMA", str(gamma))
    monkeypatch.setenv("BANDIT_POSTERIOR_CAP", "1000")
    monkeypatch.setenv("BANDIT_CHANGEPOINT_ENABLED", "false")
    return ThompsonRegistry(BanditStore(str(tmp_path / "t.db")))


def _arm(r: ThompsonRegistry, arm: str) -> dict:
    return r.parameters_doc()["keys"]["t:chat"]["arms"][arm]


def test_observing_one_arm_discounts_every_other_arm_toward_the_prior(tmp_path, monkeypatch) -> None:
    r = _registry(tmp_path, monkeypatch)
    for _ in range(300):
        r.update("t", "chat", "b", 0.3)
    before = _arm(r, "b")
    r.update("t", "chat", "a", 1.0)
    after = _arm(r, "b")
    assert abs((after["alpha"] - 1.0) - GAMMA * (before["alpha"] - 1.0)) < 1e-9
    assert abs((after["beta"] - 1.0) - GAMMA * (before["beta"] - 1.0)) < 1e-9


def test_an_abandoned_arm_becomes_uncertain_enough_to_be_re_probed(tmp_path, monkeypatch) -> None:
    """The aqd1 shape: B accumulated a confident mediocre posterior, then the policy served only A. Without
    forgetting B keeps ~777 of mass forever; with it, after ~5 memory-lengths B is back near the prior's width."""
    r = _registry(tmp_path, monkeypatch)
    for _ in range(1500):
        r.update("t", "chat", "b", 0.7)
    stale = _arm(r, "b")
    assert stale["alpha"] + stale["beta"] > 700   # (1 - gamma^1500)/(1 - gamma) ~ 777: confident and mediocre
    for _ in range(5000):
        r.update("t", "chat", "a", 0.85)
    b = _arm(r, "b")
    assert b["alpha"] + b["beta"] < 12          # 2 + ~gamma^5000 * ~998 ~= 8.7
    assert b["alpha"] > 1.0 and b["beta"] > 1.0  # toward the prior, never below it, never degenerate


def test_a_revision_after_sibling_decay_removes_exactly_the_surviving_contribution(tmp_path, monkeypatch) -> None:
    """A rating on B, then n observations of A (each decays B), then the rating's revision.

    Exact algebra (weight 1, b and b' the two Bernoulli draws, no cap): after the rating alpha1 = gamma + b,
    beta1 = gamma + 1 - b; n sibling decays give 1 + gamma^n * (alpha1 - 1); the revision removes the SURVIVING delta
    gamma^n * b (and gamma^n * (1 - b)), leaving both at 1 + gamma^n * (gamma - 1) WHATEVER b was; re-applying gives
    {gamma*that, gamma*that + 1}. So alpha + beta == 2*gamma*(1 + gamma^n*(gamma - 1)) + 1 independently of the draws.
    Removing the ORIGINAL delta (bookkeeping not advanced) misses that by about (1 - gamma^n), ~0.33 here."""
    n = 400
    r = _registry(tmp_path, monkeypatch)
    r.update("t", "chat", "b", 0.6, decision_id="d1", signal_kind="feedback", revision=0)
    for i in range(n):
        r.update("t", "chat", "a", 0.9, decision_id=f"a{i}")
    r.update("t", "chat", "b", 0.2, decision_id="d1", signal_kind="feedback", revision=1)
    b = _arm(r, "b")
    base = GAMMA * (1.0 + GAMMA ** n * (GAMMA - 1.0))
    assert abs(b["alpha"] + b["beta"] - (2 * base + 1.0)) < 1e-9
    assert sorted([round(b["alpha"], 9), round(b["beta"], 9)]) == [round(base, 9), round(base + 1.0, 9)]


def test_gamma_one_leaves_unobserved_arms_untouched(tmp_path, monkeypatch) -> None:
    r = _registry(tmp_path, monkeypatch, gamma=1.0)
    for _ in range(50):
        r.update("t", "chat", "b", 0.3)
    before = _arm(r, "b")
    for _ in range(50):
        r.update("t", "chat", "a", 1.0)
    assert _arm(r, "b") == before


def test_forgetting_survives_a_restart(tmp_path, monkeypatch) -> None:
    """The discounted sibling state is what was COMMITTED: a new registry on the same store reads it back."""
    r = _registry(tmp_path, monkeypatch)
    for _ in range(200):
        r.update("t", "chat", "b", 0.3)
    for _ in range(300):
        r.update("t", "chat", "a", 1.0)
    live = _arm(r, "b")
    reloaded = ThompsonRegistry(BanditStore(str(tmp_path / "t.db")))
    again = reloaded.parameters_doc()["keys"]["t:chat"]["arms"]["b"]
    assert abs(again["alpha"] - live["alpha"]) < 1e-9 and abs(again["beta"] - live["beta"]) < 1e-9
