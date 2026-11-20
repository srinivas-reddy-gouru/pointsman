"""ThompsonRegistry + the WP3 1b endpoints: self-describing rewards and published parameters."""
from __future__ import annotations

import pytest
from fastapi.testclient import TestClient

from policy_service import main
from policy_service.bandits.store import BanditStore
from policy_service.bandits.thompson_registry import ThompsonRegistry


@pytest.fixture(autouse=True)
def _pin_r1_semantics(monkeypatch):
    # These tests verify REGISTRY PLUMBING (self-describing routing, persistence, provenance) —
    # not R4 forgetting. Pin γ=1 / effectively-no-cap so exact-count assertions test pure R1
    # semantics; R4's decay/cap/change-point have their own dedicated proofs in test_r4_nonstationarity.
    monkeypatch.setenv("BANDIT_DECAY_GAMMA", "1.0")
    monkeypatch.setenv("BANDIT_POSTERIOR_CAP", "1000000")


def registry(tmp_path) -> ThompsonRegistry:
    return ThompsonRegistry(BanditStore(str(tmp_path / "t.db")))


def test_self_describing_update_moves_the_named_arms_posterior(tmp_path) -> None:
    r = registry(tmp_path)
    # r=1.0 / r=0.0 make the R1.1 binarized draw deterministic (b~Bernoulli(r)).
    r.update("tenant-1", "code", "openai:gpt-4o-mini", reward=1.0)
    r.update("tenant-1", "code", "openai:gpt-4o-mini", reward=0.0)

    doc = r.parameters_doc()
    arm = doc["keys"]["tenant-1:code"]["arms"]["openai:gpt-4o-mini"]
    # Beta(1,1) prior + one success + one failure → integer counts (exact conjugacy).
    assert arm == {"alpha": 2.0, "beta": 2.0, "original_seed_strength": 0.0}
    assert doc["sampler"] == "thompson"


def test_every_update_bumps_the_version_monotonically(tmp_path) -> None:
    r = registry(tmp_path)
    v0 = r.parameters_doc()["version"]
    r.update("t", "chat", "a", 0.5)
    v1 = r.parameters_doc()["version"]
    r.update("t", "chat", "b", 0.5)
    v2 = r.parameters_doc()["version"]
    assert v0 < v1 < v2


def test_posteriors_survive_a_restart_via_the_store(tmp_path) -> None:
    db = str(tmp_path / "t.db")
    r1 = ThompsonRegistry(BanditStore(db))
    r1.update("t", "code", "arm-x", 1.0)

    r2 = ThompsonRegistry(BanditStore(db))   # fresh instance, same SQLite file
    arm = r2.parameters_doc()["keys"]["t:code"]["arms"]["arm-x"]
    assert arm == {"alpha": 2.0, "beta": 1.0, "original_seed_strength": 0.0}


def test_reward_endpoint_routes_self_describing_to_thompson(tmp_path, monkeypatch) -> None:
    thompson = registry(tmp_path)
    monkeypatch.setattr(main, "thompson_registry", thompson)
    client = TestClient(main.app)

    resp = client.post("/policy/reward", json={
        "decision_id": "gw-minted-1", "reward": 1.0, "latency_ms": 120, "cost_usd": 0.0003,
        "tenant": "tenant-9", "task_type": "chat", "arm": "openai:gpt-4o-mini",
    })

    assert resp.status_code == 202
    arms = thompson.parameters_doc()["keys"]["tenant-9:chat"]["arms"]
    assert arms["openai:gpt-4o-mini"] == {"alpha": 2.0, "beta": 1.0, "original_seed_strength": 0.0}


def test_provenance_is_recorded_and_survives_restart_without_changing_the_math(tmp_path) -> None:
    db = str(tmp_path / "t.db")
    r1 = ThompsonRegistry(BanditStore(db))
    r1.update("t", "chat", "arm-x", 1.0, provenance="uniform_prior")
    r1.update("t", "chat", "arm-x", 1.0, provenance="uniform_prior")
    r1.update("t", "chat", "arm-x", 1.0, provenance="posterior")

    # The posterior update is IDENTICAL regardless of provenance (three reward=1.0 updates)…
    arm = r1.parameters_doc()["keys"]["t:chat"]["arms"]["arm-x"]
    assert arm == {"alpha": 4.0, "beta": 1.0, "original_seed_strength": 0.0}

    # …but the blind-period share is recorded per arm and survives a restart, so a future
    # policy can down-weight/exclude it without a schema change.
    store2 = BanditStore(db)
    assert store2.load_all()["t:chat"]["arm-x"] == (4.0, 1.0, 3, 2, 0.0)   # +R7 seeded share


def test_reward_endpoint_passes_provenance_through(tmp_path, monkeypatch) -> None:
    thompson = registry(tmp_path)
    monkeypatch.setattr(main, "thompson_registry", thompson)
    client = TestClient(main.app)

    client.post("/policy/reward", json={
        "decision_id": "gw-1", "reward": 1.0, "latency_ms": 10, "cost_usd": 0.0,
        "tenant": "t9", "task_type": "chat", "arm": "a1",
        "decision_provenance": "uniform_prior",
    })

    assert thompson._uniform_pulls[("t9:chat", "a1")] == 1


def test_parameters_endpoint_publishes_the_document(tmp_path, monkeypatch) -> None:
    thompson = registry(tmp_path)
    thompson.update("t1", "code", "arm-a", 1.0)   # deterministic binarized success
    monkeypatch.setattr(main, "thompson_registry", thompson)
    client = TestClient(main.app)

    doc = client.get("/policy/parameters").json()

    assert doc["sampler"] == "thompson"
    assert doc["version"] >= 1
    assert doc["keys"]["t1:code"]["arms"]["arm-a"] == {"alpha": 2.0, "beta": 1.0, "original_seed_strength": 0.0}
