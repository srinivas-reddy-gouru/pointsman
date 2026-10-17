"""The ts2 wire at POST /policy/reward (accountable-learning contract, sections 3, 4 and 8).

What the boundary refuses is part of the contract: a ts2 event never carries an invented measurement, a weight, or a
cost its own context does not state, and a legacy (ts1) event keeps its old required shape. Also here: a late rating
after a learner RESTART (durable, not the gateway's in-memory memo), and two ratings racing for one decision.
"""
from __future__ import annotations

import threading
import time

from fastapi.testclient import TestClient

from policy_service import main
from policy_service.bandits import ts2
from policy_service.bandits.store import BanditStore
from policy_service.bandits.thompson_registry import ThompsonRegistry
from policy_service.settings import LearnerSettings

KEY = "tenant:chat" + ts2.TAG
ARM = "provider:model"


def fresh(tmp_path, name: str = "wire.db") -> ThompsonRegistry:
    return ThompsonRegistry(BanditStore(str(tmp_path / name)), LearnerSettings(bandit_decay_gamma=1))


def context(cost_usd: float | None = 0.001, price_class: str = "declared", reason: str | None = "no_alternatives",
            components: dict[str, float] | None = None) -> dict[str, object]:
    return {"composition": "additive", "quality_preference": 0.5,
            "weights": {"latency": 1.0, "length": 0.5, "cost": 1.0, "explicit": 3.0, "judge": 1.0},
            "latency_target_ms": 2000, "latency_ms": 100, "components": components or {"latency": 1.0, "length": 1.0},
            "cost_absent_reason": reason, "cost_usd": cost_usd, "price_class": price_class,
            "served_provider": "provider", "served_model": "model"}


def completion(decision: str = "d1", **kw: object) -> dict[str, object]:
    ctx = kw.pop("ctx", context())
    assert isinstance(ctx, dict)
    base = {"decision_id": decision, "reward": 1.0, "latency_ms": ctx["latency_ms"], "cost_usd": ctx["cost_usd"],
            "tenant": "tenant", "task_type": "chat", "arm": ARM, "decision_provenance": "posterior",
            "signal_kind": "completion", "revision": 0, "learning_semantics": "ts2", "reward_context": ctx,
            "decision_at_ms": int(time.time() * 1000)}
    return base | kw


def rating(decision: str = "d1", quality: float | None = 0.0, revision: int = 0, **kw: object) -> dict[str, object]:
    base = {"decision_id": decision, "reward": quality or 0.0, "quality_score": quality, "tenant": "tenant",
            "task_type": "chat", "arm": ARM, "decision_provenance": "posterior", "signal_kind": "feedback",
            "revision": revision, "learning_semantics": "ts2", "decision_at_ms": int(time.time() * 1000)}
    return base | kw


def failure(decision: str = "d1", **kw: object) -> dict[str, object]:
    base = {"decision_id": decision, "reward": 0.0, "tenant": "tenant", "task_type": "chat", "arm": ARM,
            "decision_provenance": "posterior", "signal_kind": "failure", "revision": 0, "learning_semantics": "ts2",
            "decision_at_ms": int(time.time() * 1000)}
    return base | kw


def evidence(r: ThompsonRegistry) -> float:
    a = r.parameters_doc()["keys"][KEY]["arms"][ARM]
    return float(a["alpha"] + a["beta"] - 2.0)


def client_for(r: ThompsonRegistry, monkeypatch) -> TestClient:
    monkeypatch.setattr(main, "thompson_registry", r)
    return TestClient(main.app)


def test_an_unknown_price_travels_as_unknown_and_is_learned_without_a_cost(tmp_path, monkeypatch) -> None:
    c = client_for(fresh(tmp_path), monkeypatch)
    ctx = context(cost_usd=None, price_class="unknown", reason="unknown_price")
    assert c.post("/policy/reward", json=completion(ctx=ctx)).status_code == 202
    assert c.post("/policy/reward", json=completion("d2", ctx=ctx | {"cost_usd": 0.0})).status_code == 422, \
        "an unknown price must not arrive as a zero bill"


def test_a_ts2_failure_and_rating_carry_no_invented_measurement(tmp_path, monkeypatch) -> None:
    c = client_for(fresh(tmp_path), monkeypatch)
    assert c.post("/policy/reward", json=failure("f1")).status_code == 202
    assert c.post("/policy/reward", json=failure("f2", latency_ms=0, cost_usd=0.0)).status_code == 422
    assert c.post("/policy/reward", json=completion()).status_code == 202
    assert c.post("/policy/reward", json=rating(latency_ms=0, cost_usd=0.0)).status_code == 422, \
        "the audit's A2c shape: a rating posing as an instant, free service cycle"
    assert c.post("/policy/reward", json=rating()).status_code == 202


def test_the_boundary_refuses_what_a_ts2_event_may_not_say(tmp_path, monkeypatch) -> None:
    c = client_for(fresh(tmp_path), monkeypatch)
    refused = {
        "weighted rating": rating(weight=9.0),
        "completion without context": completion(reward_context=None),
        "context on a rating": rating(reward_context=context()),
        "no decision time": completion(decision_at_ms=None),
        "latency differs from context": completion(latency_ms=99),
        "cost differs from context": completion(cost_usd=0.5),
        "rating without quality or retraction": rating(quality=None),
        "retracted failure": failure(retract=True),
        "revised observation": completion(revision=1),
        "rating inside the base": completion(ctx=context(components={"latency": 1.0, "explicit": 1.0})),
        "cost component with a reason": completion(ctx=context(components={"latency": 1.0, "cost": 0.5})),
        "unknown price without its reason": completion(ctx=context(cost_usd=None, price_class="unknown",
                                                                   reason="no_usage")),
        "legacy event missing cost": {"decision_id": "l", "reward": 1.0, "latency_ms": 5, "tenant": "tenant",
                                      "task_type": "chat", "arm": ARM},
    }
    for name, body in refused.items():
        assert c.post("/policy/reward", json=body).status_code == 422, name


def test_a_composition_mismatch_is_refused_with_its_own_reason(tmp_path, monkeypatch) -> None:
    r = fresh(tmp_path)
    c = client_for(r, monkeypatch)
    resp = c.post("/policy/reward", json=completion(reward=0.2))
    assert resp.status_code == 422 and "composition_mismatch" in resp.text
    assert KEY not in r.parameters_doc()["keys"], "a refused event moved nothing"


def test_a_ts1_event_naming_a_ts2_key_is_refused_with_its_own_reason(tmp_path, monkeypatch) -> None:
    """A pre-ts2 gateway reading a ts2 envelope posts task type ``chat|ls=ts2`` with ts1 weighted evidence."""
    r = fresh(tmp_path)
    client = client_for(r, monkeypatch)
    assert client.post("/policy/reward", json=completion()).status_code == 202
    before = evidence(r)
    legacy = {"decision_id": "old-gw", "reward": 1.0, "latency_ms": 0, "cost_usd": 0.0, "tenant": "tenant",
              "task_type": "chat" + ts2.TAG, "arm": ARM, "decision_provenance": "posterior", "signal_kind": "feedback",
              "revision": 0, "weight": 3.0}
    res = client.post("/policy/reward", json=legacy)
    assert res.status_code == 422 and "semantics_mismatch" in res.json()["detail"]
    assert evidence(r) == before


def test_a_ts2_event_never_reaches_the_legacy_decide_path(tmp_path, monkeypatch) -> None:
    c = client_for(fresh(tmp_path), monkeypatch)
    body = completion(tenant=None, task_type=None, arm=None)
    assert c.post("/policy/reward", json=body).status_code == 422


def test_a_late_rating_after_a_learner_restart_corrects_the_durable_observation(tmp_path, monkeypatch) -> None:
    """Durable late feedback: the context lives in the learner's store, not in the gateway's in-memory decision memo
    and not in this process. The rating arrives after the learner restarted and still revises, never adds."""
    c = client_for(fresh(tmp_path, "restart.db"), monkeypatch)
    assert c.post("/policy/reward", json=completion()).status_code == 202
    restarted = fresh(tmp_path, "restart.db")
    c = client_for(restarted, monkeypatch)
    before = evidence(restarted)
    ack = c.post("/policy/reward", json=rating(quality=0.0))
    assert ack.status_code == 202 and ack.json()["applied"] is True
    assert ack.json()["reason"] == "applied_correction"
    assert abs(evidence(restarted) - before) < 1e-12, "a rating revised the unit; it added none"


def test_two_ratings_racing_for_one_decision_settle_on_the_higher_revision(tmp_path) -> None:
    """Serialized by the registry lock; the higher revision wins whichever lands first, and the decision is still one
    unit. Run in both arrival orders on fresh stores."""
    for order in ((1, 2), (2, 1)):
        r = fresh(tmp_path, f"race-{order[0]}.db")
        r.update("tenant", "chat", ARM, 1.0, decision_id="d", signal_kind="completion", revision=0,
                 event_hash="c", semantics="ts2", context=context(), decision_at_ms=int(time.time() * 1000))
        quality = {1: 1.0, 2: 0.0}
        start = threading.Barrier(2)

        def post(rev: int, reg: ThompsonRegistry = r, barrier: threading.Barrier = start,
                 q: dict[int, float] = quality) -> None:
            barrier.wait()
            reg.update("tenant", "chat", ARM, q[rev], decision_id="d", signal_kind="feedback", revision=rev,
                       event_hash=f"r{rev}", semantics="ts2", quality=q[rev], decision_at_ms=int(time.time() * 1000))

        threads = [threading.Thread(target=post, args=(rev,)) for rev in order]
        for t in threads:
            t.start()
        for t in threads:
            t.join()
        with r._store.transaction() as conn:
            obs = r._store.ts2_completion("d", conn)
        assert obs is not None and obs["feedback_revision"] == 2
        expected = ts2.compose(context(), 0.0)
        assert expected is not None and abs(float(obs["target"]) - expected) < 1e-12
        assert abs(evidence(r) - 1.0) < 1e-12
