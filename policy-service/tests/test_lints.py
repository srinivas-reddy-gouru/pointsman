"""R5 acceptance 1 (learner side): LinTS explores stochastically — repeated identical contexts
select different arms (vs LinUCB's deterministic same-arm) — and v controls the spread; the
registry learns LinTS state from rewards carrying log_prompt_length and publishes theta/chol."""
from __future__ import annotations

import numpy as np

from policy_service.bandits.lints import LinTSSampler
from policy_service.bandits.linucb import LinUCBSampler, build_feature_vector
from policy_service.bandits.store import BanditStore
from policy_service.bandits.thompson_registry import ThompsonRegistry

X = build_feature_vector({"log_prompt_length": 8.0}, "code")


def trained(v: float, seed: int, pulls: int = 8, good_r: float = 0.9, meh_r: float = 0.7) -> LinTSSampler:
    s = LinTSSampler(v=v, seed=seed)
    for _ in range(pulls):
        s.update("good", X, good_r)
        s.update("meh", X, meh_r)
    return s


def test_lints_explores_stochastically_where_linucb_is_deterministic() -> None:
    # Comparable arms with modest evidence — the regime stochastic exploration exists for.
    lints = trained(v=1.0, seed=3)
    picks = {arm: 0 for arm in ("good", "meh")}
    for _ in range(400):
        picks[lints.sample(["good", "meh"], X)] += 1
    # Stochastic: the better arm dominates but the close-second still gets real samples.
    assert picks["good"] > 220
    assert picks["meh"] > 40

    # The incumbent LinUCB on the SAME state: deterministic — one arm, every time.
    linucb = LinUCBSampler(arms=["good", "meh"], seed=3)
    for _ in range(8):
        linucb.update("good", X, 0.9)
        linucb.update("meh", X, 0.7)
    ucb_picks = {linucb.sample(["good", "meh"], X)[0] for _ in range(50)}
    assert len(ucb_picks) == 1


def test_v_controls_exploration_spread() -> None:
    def meh_share(v: float) -> float:
        s = trained(v=v, seed=9, pulls=20, good_r=1.0, meh_r=0.6)
        picks = sum(1 for _ in range(600) if s.sample(["good", "meh"], X) == "meh")
        return picks / 600

    assert meh_share(2.0) > meh_share(0.1) + 0.05   # wider posterior sampling → more exploration


def test_registry_learns_and_publishes_lints_state(tmp_path, monkeypatch) -> None:
    monkeypatch.setenv("BANDIT_DECAY_GAMMA", "1.0")
    monkeypatch.setenv("BANDIT_POSTERIOR_CAP", "1000000")
    r = ThompsonRegistry(BanditStore(str(tmp_path / "t.db")))

    # A reward WITH log_prompt_length feeds LinTS; one without does not.
    r.update("t1", "code", "arm-a", 1.0, log_prompt_length=8.0)
    r.update("t1", "code", "arm-b", 0.0)   # no context → Thompson only

    doc = r.parameters_doc()
    lints = doc["lints_keys"]["t1:code"]["arms"]
    assert "arm-a" in lints and "arm-b" not in lints
    theta, chol = lints["arm-a"]["theta"], lints["arm-a"]["chol"]
    assert len(theta) == 5 and len(chol) == 5 and len(chol[0]) == 5
    # chol is lower-triangular (the JVM relies on this shape for the triangular matvec).
    assert abs(chol[0][4]) < 1e-12

    # And it SURVIVES a restart via lints_state.
    r2 = ThompsonRegistry(BanditStore(str(tmp_path / "t.db")))
    assert "arm-a" in r2.parameters_doc()["lints_keys"]["t1:code"]["arms"]


def test_lints_theta_tracks_the_reward_signal() -> None:
    s = LinTSSampler(v=0.001, seed=1)   # near-zero exploration → picks ≈ argmax theta·x
    for _ in range(200):
        s.update("hot", X, 1.0)
        s.update("cold", X, 0.0)
    picks = {arm: 0 for arm in ("hot", "cold")}
    for _ in range(100):
        picks[s.sample(["hot", "cold"], X)] += 1
    assert picks["hot"] == 100   # with exploration off, learned means decide

    theta_hot = np.array(s.publish_state("hot")[0])
    theta_cold = np.array(s.publish_state("cold")[0])
    assert float(theta_hot @ X) > float(theta_cold @ X) + 0.5
