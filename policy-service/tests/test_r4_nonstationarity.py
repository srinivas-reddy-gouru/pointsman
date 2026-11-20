"""R4 acceptance 1, 2, 4, 7 (docs/project/research/bandit-routing-research.md §R4): decay bounds memory, the cap
bounds confidence while preserving the mean, Page-Hinkley detects-and-resets without false
triggers, and the knobs are per-tenant overridable with the research defaults."""
from __future__ import annotations

from policy_service.bandits.page_hinkley import PageHinkley
from policy_service.bandits.store import BanditStore
from policy_service.bandits.thompson import ThompsonSampler
from policy_service.bandits.thompson_registry import ThompsonRegistry

# ── acceptance 1: decay makes recent evidence dominate ────────────────────────

def test_decay_shifts_a_heavy_posterior_materially_faster() -> None:
    def drifted_mean(gamma: float) -> float:
        sampler = ThompsonSampler(arms=["arm"], seed=7, gamma=gamma)
        sampler._alpha["arm"] = 900.0
        sampler._beta["arm"] = 100.0            # long-accumulated mean 0.9…
        for _ in range(500):
            sampler.update("arm", 0.2)          # …then the arm drifts to a 0.2 world
        return sampler._alpha["arm"] / (sampler._alpha["arm"] + sampler._beta["arm"])

    undecayed = drifted_mean(1.0)
    decayed = drifted_mean(0.99)

    # γ=1: even 500 contradicting pulls leave the mean anchored by 1000 pulls of history (≈0.63).
    assert undecayed > 0.55
    # γ=0.99 (~100-observation memory): after ~5 memory-lengths the old mountain is ~γ^500 ≈ 0.7%
    # of the mass — the posterior tracks the NEW world (mean ≈ 0.24).
    assert decayed < 0.35
    # The authority's property: recent evidence dominates — materially faster, not marginally.
    assert (0.9 - decayed) > 2 * (0.9 - undecayed)


# ── acceptance 2: the cap bounds confidence and preserves the mean ────────────

def test_cap_rescales_proportionally_preserving_the_mean() -> None:
    sampler = ThompsonSampler(arms=["arm"], seed=7, gamma=1.0, cap=1000.0)
    sampler._alpha["arm"] = 1500.0
    sampler._beta["arm"] = 500.0                # mean 0.75, mass 2000 — over the cap

    sampler.update("arm", 1.0)                  # any update triggers the rescale

    total = sampler._alpha["arm"] + sampler._beta["arm"]
    mean = sampler._alpha["arm"] / total
    assert total <= 1000.0 + 1e-9
    assert abs(mean - (1501.0 / 2001.0)) < 1e-9   # the post-update mean, preserved exactly

    # And it HOLDS under continued updates — confidence never exceeds the cap again.
    for _ in range(50):
        sampler.update("arm", 1.0)
    assert sampler._alpha["arm"] + sampler._beta["arm"] <= 1000.0 + 1e-9


# ── acceptance 4: Page-Hinkley detects the break, ignores stationarity ────────

def test_page_hinkley_detects_an_abrupt_downward_shift() -> None:
    detector = PageHinkley(delta=0.02, lam=5.0)
    for _ in range(200):
        assert not detector.observe(0.9)        # healthy arm: no alarm
    fired_at = None
    for i in range(100):
        if detector.observe(0.1):               # the provider ships a worse model overnight
            fired_at = i
            break
    assert fired_at is not None and fired_at < 30   # detected fast, not eventually


def test_page_hinkley_does_not_false_trigger_on_a_stationary_stream() -> None:
    from numpy.random import default_rng
    rng = default_rng(11)
    detector = PageHinkley(delta=0.02, lam=5.0)
    # 2000 noisy-but-stationary rewards around 0.7 (the binarized world's raw scores).
    assert not any(detector.observe(0.7 + 0.1 * (rng.random() - 0.5)) for _ in range(2000))


def test_registry_resets_the_arm_on_detection_and_counts_it(tmp_path, monkeypatch) -> None:
    monkeypatch.setenv("BANDIT_DECAY_GAMMA", "1.0")
    monkeypatch.setenv("BANDIT_POSTERIOR_CAP", "1000000")
    monkeypatch.setenv("BANDIT_CHANGEPOINT_ENABLED", "true")
    r = ThompsonRegistry(BanditStore(str(tmp_path / "t.db")))

    for _ in range(200):
        r.update("t", "chat", "arm-x", 1.0)     # a long healthy history
    healthy_mass = r.parameters_doc()["keys"]["t:chat"]["arms"]["arm-x"]
    assert healthy_mass["alpha"] > 150

    for _ in range(40):
        r.update("t", "chat", "arm-x", 0.0)     # the abrupt break

    doc = r.parameters_doc()
    arm = doc["keys"]["t:chat"]["arms"]["arm-x"]
    # The posterior was RESET toward the prior and re-learned only the post-break evidence —
    # far below the 200-success mountain that slow decay would have preserved.
    assert arm["alpha"] + arm["beta"] < 60
    assert doc["change_points"] >= 1            # the monitoring counter fired


# ── acceptance 7: per-tenant config overrides ─────────────────────────────────

def test_per_tenant_gamma_override_changes_forgetting(tmp_path, monkeypatch) -> None:
    monkeypatch.setenv("BANDIT_DECAY_GAMMA", "1.0")   # default: no forgetting
    monkeypatch.setenv("BANDIT_POSTERIOR_CAP", "1000000")
    monkeypatch.setenv("BANDIT_TENANT_CONFIG", '{"fast-adapt": {"gamma": 0.5}}')
    r = ThompsonRegistry(BanditStore(str(tmp_path / "t.db")))

    for _ in range(50):
        r.update("fast-adapt", "chat", "a", 1.0)      # γ=0.5 → ~2-observation memory
        r.update("steady", "chat", "a", 1.0)          # γ=1.0 → full accumulation

    doc = r.parameters_doc()["keys"]
    fast = doc["fast-adapt:chat"]["arms"]["a"]
    steady = doc["steady:chat"]["arms"]["a"]
    assert fast["alpha"] + fast["beta"] < 5           # geometric series → ≈ 2/(1−γ)·…, tiny
    assert steady["alpha"] + steady["beta"] == 52.0   # 2 prior + 50 accumulated
