"""F02 + F04 (September 2026 review, slice 7): the reward path has an event identity and one
transaction.

Inverted from night-run/reference/reproductions/policy_probes.py. The probe asserted the
defects: a retried reward moved the posterior twice (alpha 1, 2, 3 on two identical posts), and a
failed save left memory ahead of disk with LinTS durable and Thompson not. These assert the
ruling R6: an event's identity is decision_id + signal_kind + revision, a duplicate returns the
original acknowledgement and mutates nothing, the same identity with a different payload is a
conflict, a revision replaces its predecessor's contribution, and nothing in memory runs ahead
of what is durable.
"""
from __future__ import annotations

from unittest.mock import patch

import pytest
from fastapi.testclient import TestClient

from policy_service import main
from policy_service.bandits.store import BanditStore
from policy_service.bandits.thompson_registry import ThompsonRegistry
from policy_service.settings import LearnerSettings


def fresh(tmp_path, name="events.db") -> ThompsonRegistry:
    return ThompsonRegistry(BanditStore(str(tmp_path / name)), LearnerSettings(bandit_decay_gamma=1))


def body(**kw) -> dict:
    base = {"decision_id": "one-decision", "reward": 1, "latency_ms": 20, "cost_usd": 0.001,
            "tenant": "tenant", "task_type": "chat", "arm": "provider:model"}
    return base | kw


def arm(r: ThompsonRegistry) -> dict:
    return r.parameters_doc()["keys"]["tenant:chat"]["arms"]["provider:model"]


def test_a_retried_reward_is_applied_once_and_returns_the_original_acknowledgement(tmp_path, monkeypatch):
    r = fresh(tmp_path)
    monkeypatch.setattr(main, "thompson_registry", r)
    client = TestClient(main.app)

    first = client.post("/policy/reward", json=body())
    assert first.status_code == 202
    assert arm(r)["alpha"] == 2.0
    version_after_first = r.parameters_doc()["version"]

    retry = client.post("/policy/reward", json=body())     # the identical request object, again
    assert retry.status_code == 202
    assert retry.json() == first.json()                     # the ORIGINAL acknowledgement
    assert arm(r)["alpha"] == 2.0                           # not 3
    assert r.parameters_doc()["version"] == version_after_first


def test_the_same_identity_with_a_different_payload_is_a_conflict_not_an_update(tmp_path, monkeypatch):
    r = fresh(tmp_path)
    monkeypatch.setattr(main, "thompson_registry", r)
    client = TestClient(main.app)

    assert client.post("/policy/reward", json=body(reward=1)).status_code == 202
    conflict = client.post("/policy/reward", json=body(reward=0))
    assert conflict.status_code == 409
    assert arm(r) == arm(r) and arm(r)["alpha"] == 2.0 and arm(r)["beta"] == 1.0


def test_signal_kinds_of_one_decision_are_distinct_events(tmp_path, monkeypatch):
    """A completion observation, a failure and an explicit rating legitimately share a decision
    id; signal_kind is what keeps them from colliding as duplicates."""
    r = fresh(tmp_path)
    monkeypatch.setattr(main, "thompson_registry", r)
    client = TestClient(main.app)

    assert client.post("/policy/reward", json=body(reward=1, signal_kind="completion")).status_code == 202
    assert client.post("/policy/reward", json=body(reward=0, signal_kind="feedback")).status_code == 202
    assert arm(r)["alpha"] == 2.0 and arm(r)["beta"] == 2.0


def test_a_revision_replaces_its_predecessors_contribution(tmp_path, monkeypatch):
    """R6: a re-submitted rating is a revision that REPLACES, not a new observation."""
    r = fresh(tmp_path)
    monkeypatch.setattr(main, "thompson_registry", r)
    client = TestClient(main.app)

    assert client.post("/policy/reward", json=body(reward=1, signal_kind="feedback", revision=1)).status_code == 202
    assert arm(r)["alpha"] == 2.0 and arm(r)["beta"] == 1.0
    assert client.post("/policy/reward", json=body(reward=0, signal_kind="feedback", revision=2)).status_code == 202
    # One rating's worth of evidence, now saying the opposite: alpha back to 1, beta up to 2.
    assert arm(r)["alpha"] == 1.0 and arm(r)["beta"] == 2.0
    # A late duplicate of revision 1 is a duplicate, not a re-application.
    assert client.post("/policy/reward", json=body(reward=1, signal_kind="feedback", revision=1)).status_code == 202
    assert arm(r)["alpha"] == 1.0 and arm(r)["beta"] == 2.0


def test_a_failed_write_leaves_memory_and_disk_both_unchanged(tmp_path, monkeypatch):
    """F04: the probe observed memory advanced, LinTS durable and Thompson not after an injected
    OSError. Now the whole event commits in one transaction before memory moves, so a failure
    leaves memory, Thompson and LinTS exactly where they were, and a reload matches memory."""
    r = fresh(tmp_path, "atomic.db")
    monkeypatch.setattr(main, "thompson_registry", r)
    client = TestClient(main.app, raise_server_exceptions=False)

    with patch.object(r._store, "save_arm", side_effect=OSError("injected disk failure")):
        failed = client.post("/policy/reward", json=body(log_prompt_length=4))
    assert failed.status_code == 500

    live = r.parameters_doc()
    assert "tenant:chat" not in live["keys"]
    assert "tenant:chat" not in live["lints_keys"]
    restarted = ThompsonRegistry(BanditStore(str(tmp_path / "atomic.db")), LearnerSettings(bandit_decay_gamma=1))
    reloaded = restarted.parameters_doc()
    assert reloaded["keys"] == live["keys"]
    assert reloaded["lints_keys"] == live["lints_keys"]


def test_a_retry_after_a_failed_attempt_ends_in_the_same_state_as_one_clean_application(tmp_path, monkeypatch):
    """The binarisation draw is deterministic from the event identity, so a replay is well
    defined rather than a new coin flip; and a restart between the attempts changes nothing."""
    r = fresh(tmp_path, "replay.db")
    monkeypatch.setattr(main, "thompson_registry", r)
    client = TestClient(main.app, raise_server_exceptions=False)
    fractional = body(reward=0.37, log_prompt_length=4)     # a genuinely random draw

    with patch.object(r._store, "save_arm", side_effect=OSError("injected disk failure")):
        assert client.post("/policy/reward", json=fractional).status_code == 500
    # Restart between attempts.
    r2 = ThompsonRegistry(BanditStore(str(tmp_path / "replay.db")), LearnerSettings(bandit_decay_gamma=1))
    monkeypatch.setattr(main, "thompson_registry", r2)
    client = TestClient(main.app)
    assert client.post("/policy/reward", json=fractional).status_code == 202
    replayed = r2.parameters_doc()

    clean = fresh(tmp_path, "clean.db")
    monkeypatch.setattr(main, "thompson_registry", clean)
    client = TestClient(main.app)
    assert client.post("/policy/reward", json=fractional).status_code == 202
    assert clean.parameters_doc()["keys"] == replayed["keys"]
    assert clean.parameters_doc()["lints_keys"] == replayed["lints_keys"]


def test_the_default_composition_travels_as_an_empty_string_and_is_accepted(tmp_path, monkeypatch):
    """The gateway's RewardComposition.wireTag is "" for ADDITIVE, and the schema promises absent
    or empty means the default. Found in review: the first identifier validator refused "", which
    would have answered every ordinary reward 422 and dropped it after three retries."""
    r = fresh(tmp_path)
    monkeypatch.setattr(main, "thompson_registry", r)
    client = TestClient(main.app)
    assert client.post("/policy/reward", json=body(reward_composition="")).status_code == 202
    assert "tenant:chat" in r.parameters_doc()["keys"]          # the UNTAGGED key, as always


def test_a_reward_with_an_unbounded_field_is_refused_at_the_boundary(tmp_path, monkeypatch):
    r = fresh(tmp_path)
    monkeypatch.setattr(main, "thompson_registry", r)
    client = TestClient(main.app)
    for bad in [body(arm="x" * 300), body(latency_ms=-1), body(cost_usd=-0.01),
                body(log_prompt_length=1e9), body(task_type="chat with spaces"),
                body(signal_kind="rumour"), body(revision=-1)]:
        assert client.post("/policy/reward", json=bad).status_code == 422, bad


def test_revision_removes_only_evidence_surviving_decay(tmp_path, monkeypatch):
    import pytest
    r = ThompsonRegistry(BanditStore(str(tmp_path / "decay.db")),
                         LearnerSettings(bandit_decay_gamma=0.5))
    monkeypatch.setattr(main, "thompson_registry", r)
    client = TestClient(main.app)
    assert client.post("/policy/reward", json=body(signal_kind="feedback")).status_code == 202
    assert client.post("/policy/reward", json=body(decision_id="other", reward=0)).status_code == 202
    assert client.post("/policy/reward", json=body(signal_kind="feedback", revision=1, reward=0)).status_code == 202
    assert arm(r)["alpha"] == pytest.approx(0.125)
    assert arm(r)["beta"] == pytest.approx(1.625)


def test_revision_removes_only_evidence_surviving_confidence_cap(tmp_path, monkeypatch):
    import pytest
    # cap 2 is no longer configurable (17 Oct 2026: a cap at or below the prior's mass learns nothing under ts2); the
    # ts1 arithmetic this pins still handles it, so the settings are built without validation
    r = ThompsonRegistry(BanditStore(str(tmp_path / "cap.db")),
                         LearnerSettings.model_construct(bandit_decay_gamma=1, bandit_posterior_cap=2))
    monkeypatch.setattr(main, "thompson_registry", r)
    client = TestClient(main.app)
    assert client.post("/policy/reward", json=body(signal_kind="feedback")).status_code == 202
    assert client.post("/policy/reward", json=body(decision_id="other", reward=0)).status_code == 202
    assert client.post("/policy/reward", json=body(signal_kind="feedback", revision=1, reward=0)).status_code == 202
    assert arm(r)["alpha"] == pytest.approx(8 / 23)
    assert arm(r)["beta"] == pytest.approx(38 / 23)


def test_force_seed_discards_the_old_revisions_evidence_mass(tmp_path, monkeypatch):
    r = fresh(tmp_path)
    monkeypatch.setattr(main, "thompson_registry", r)
    client = TestClient(main.app)
    assert client.post("/policy/reward", json=body(signal_kind="feedback")).status_code == 202
    r.seed({"tenant:chat": {"provider:model": 0.5}}, strength=10, force=True)
    assert client.post("/policy/reward", json=body(signal_kind="feedback", revision=1, reward=0)).status_code == 202
    assert arm(r)["alpha"] == 6
    assert arm(r)["beta"] == 7


def test_history_capacity_preserves_deduplication_and_rolls_back_new_learning(tmp_path, monkeypatch):
    r = ThompsonRegistry(BanditStore(str(tmp_path / "bounded.db")),
                         LearnerSettings(bandit_reward_event_limit=1))
    monkeypatch.setattr(main, "thompson_registry", r)
    client = TestClient(main.app)
    first = client.post("/policy/reward", json=body())
    assert first.status_code == 202
    before = r.parameters_doc()
    assert client.post("/policy/reward", json=body(decision_id="new")).status_code == 503
    assert r.parameters_doc() == before
    assert client.post("/policy/reward", json=body()).json() == first.json()


@pytest.mark.parametrize("weight", [0, 1])
def test_superseded_revision_keeps_its_original_ack_across_restart(tmp_path, monkeypatch, weight):
    registry = fresh(tmp_path)
    monkeypatch.setattr(main, "thompson_registry", registry)
    client = TestClient(main.app)
    first = body(signal_kind="feedback", revision=1, weight=weight)
    ack = client.post("/policy/reward", json=first).json()
    # a zero-weight event is an IGNORED receipt since 17 Oct 2026 (accountable-learning contract, section 5: zero
    # influence moves nothing and is acknowledged as not applied); this test's subject - the original acknowledgement
    # survives supersession and restart - holds for both
    assert ack["applied"] is (weight > 0)
    assert client.post("/policy/reward", json=body(
        signal_kind="feedback", revision=2, reward=0, weight=weight)).status_code == 202
    state = registry.parameters_doc()
    assert client.post("/policy/reward", json=first).json() == ack
    assert registry.parameters_doc() == state
    restarted = fresh(tmp_path)
    monkeypatch.setattr(main, "thompson_registry", restarted)
    assert client.post("/policy/reward", json=first).json() == ack
    assert restarted.parameters_doc() == state


def test_first_arrival_of_old_revision_keeps_unapplied_ack_across_restart(tmp_path, monkeypatch):
    registry = fresh(tmp_path)
    monkeypatch.setattr(main, "thompson_registry", registry)
    client = TestClient(main.app)
    assert client.post("/policy/reward", json=body(signal_kind="feedback", revision=2)).status_code == 202
    state = registry.parameters_doc()
    old = body(signal_kind="feedback", revision=1, reward=0)
    ack = client.post("/policy/reward", json=old).json()
    assert ack["applied"] is False
    assert registry.parameters_doc() == state
    restarted = fresh(tmp_path)
    monkeypatch.setattr(main, "thompson_registry", restarted)
    assert client.post("/policy/reward", json=old).json() == ack
    assert restarted.parameters_doc() == state
