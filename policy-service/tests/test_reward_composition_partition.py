"""The reward-composition partition, learner side.

A Beta posterior is a belief about ONE reward definition. When the gateway's reward composition
changes, blending posteriors trained under the two definitions into one distribution is worse than
either, so the composition is part of the KEY - the same move the gateway's semantic cache makes
with its embedder fingerprint. Under the default (additive) shape the tag is empty and every key
this service writes is byte-identical to the keys already in the store.
"""
from __future__ import annotations

import pytest

from policy_service.bandits.store import BanditStore
from policy_service.bandits.thompson_registry import ThompsonRegistry


@pytest.fixture(autouse=True)
def _pin_r1_semantics(monkeypatch):
    monkeypatch.setenv("BANDIT_DECAY_GAMMA", "1.0")
    monkeypatch.setenv("BANDIT_POSTERIOR_CAP", "1000000")


def registry(tmp_path) -> ThompsonRegistry:
    return ThompsonRegistry(BanditStore(str(tmp_path / "t.db")))


def test_default_composition_writes_exactly_the_key_it_always_did() -> None:
    """M-KEY-DEFAULT-UNCHANGED. No composition, empty composition and the absent argument all
    produce the untagged key, so nothing already persisted or published moves."""
    assert ThompsonRegistry._key("t", "chat") == "t:chat"
    assert ThompsonRegistry._key("t", "chat", None) == "t:chat"
    assert ThompsonRegistry._key("t", "chat", "") == "t:chat"


def test_a_different_composition_is_a_different_posterior(tmp_path) -> None:
    """M-KEY-PARTITIONS. Same tenant, same task, two compositions: two beliefs that never mix.
    The rate-composition arm is rewarded only badly and the additive one only well, so a merge
    would be visible as a single middling posterior instead of the two extremes below."""
    r = registry(tmp_path)
    for _ in range(20):
        r.update("t", "chat", "openai:gpt-4o-mini", reward=1.0)
        r.update("t", "chat", "openai:gpt-4o-mini", reward=0.0, composition="rate")

    doc = r.parameters_doc()
    assert "t:chat" in doc["keys"]
    assert "t:chat|rc=rate" in doc["keys"]

    additive = doc["keys"]["t:chat"]["arms"]["openai:gpt-4o-mini"]
    rate = doc["keys"]["t:chat|rc=rate"]["arms"]["openai:gpt-4o-mini"]
    assert additive["alpha"] / (additive["alpha"] + additive["beta"]) > 0.9
    assert rate["alpha"] / (rate["alpha"] + rate["beta"]) < 0.1


def test_flipping_back_resumes_the_original_posterior(tmp_path) -> None:
    """The flag is reversible, not destructive: the untagged posterior is frozen while the tagged
    one accumulates, and a reward under the default shape lands back on it."""
    r = registry(tmp_path)
    r.update("t", "chat", "a", reward=1.0)
    frozen = dict(r.parameters_doc()["keys"]["t:chat"]["arms"]["a"])

    for _ in range(10):
        r.update("t", "chat", "a", reward=0.0, composition="rate")
    assert r.parameters_doc()["keys"]["t:chat"]["arms"]["a"] == frozen

    r.update("t", "chat", "a", reward=1.0)
    resumed = r.parameters_doc()["keys"]["t:chat"]["arms"]["a"]
    assert resumed["alpha"] > frozen["alpha"]


def test_the_tag_never_leaks_into_the_tenant_the_per_tenant_config_keys_off(tmp_path, monkeypatch) -> None:
    """M-KEY-HALVES-CLEAN, learner side. The tag is a SUFFIX, so the last ':' is still the
    tenant/task boundary and BANDIT_TENANT_CONFIG resolves for a tagged key exactly as it does for
    an untagged one. A tag inside the tenant half would silently drop every per-tenant override."""
    monkeypatch.setenv("BANDIT_TENANT_CONFIG", '{"t": {"gamma": 0.5, "cap": 42}}')
    r = registry(tmp_path)

    assert r._tenant_of("t:chat|rc=rate") == "t"
    assert r._gamma_for("t:chat|rc=rate") == 0.5
    assert r._cap_for("t:chat|rc=rate") == 42.0
    # …and identically for the untagged key, which is the point.
    assert r._gamma_for("t:chat") == 0.5


def test_the_gateways_separator_and_this_services_separator_are_the_same_string() -> None:
    """A one-character disagreement between the two sides is a SILENT permanent cold start: the
    gateway would sample a key the learner never publishes and see uniform priors forever, with no
    error anywhere. The gateway's constant is SamplingKey.TAG_SEPARATOR."""
    assert ThompsonRegistry.TAG_SEPARATOR == "|rc="


def test_partitioned_keys_survive_a_restart(tmp_path) -> None:
    """The partition is in the STORE, not just in memory: a restart reloads both keys separately."""
    db = str(tmp_path / "t.db")
    r = ThompsonRegistry(BanditStore(db))
    r.update("t", "chat", "a", reward=1.0)
    r.update("t", "chat", "a", reward=0.0, composition="rate")

    reloaded = ThompsonRegistry(BanditStore(db))
    keys = reloaded.parameters_doc()["keys"]
    assert "t:chat" in keys
    assert "t:chat|rc=rate" in keys
