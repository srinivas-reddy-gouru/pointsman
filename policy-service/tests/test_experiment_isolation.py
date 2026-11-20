"""Experiment isolation at the learner (audit A8a, accountable-bandit campaign, 17 Oct 2026).

The control the prompt names: experiment A learns STRONGLY - hundreds of completions, failures and rating revisions,
enough to trip the change detector - and experiment B, in another organization, sees nothing change: not its
published parameters, not its stored observations, not its detector. The learning namespace is the organization.
"""
from __future__ import annotations

import sqlite3
import time

from policy_service.bandits import ts2
from policy_service.bandits.store import BanditStore
from policy_service.bandits.thompson_registry import ThompsonRegistry
from policy_service.settings import LearnerSettings


def context(latency: int) -> dict[str, object]:
    return {"composition": "additive", "quality_preference": 0.75,
            "weights": {"latency": 1.0, "length": 0.5, "cost": 1.0, "explicit": 3.0, "judge": 1.0},
            "latency_target_ms": 2000, "latency_ms": latency,
            "components": {"latency": min(1.0, max(0.0, 1.0 - (latency - 2000) / 2000)), "length": 1.0},
            "cost_absent_reason": "no_alternatives", "cost_usd": 0.001, "price_class": "declared",
            "served_provider": "v", "served_model": "m"}


def complete(r: ThompsonRegistry, org: str, arm: str, decision: str, latency: int = 100) -> None:
    ctx = context(latency)
    base = ts2.compose(ctx, None)
    assert base is not None
    r.update(org, "chat", arm, base, decision_id=decision, signal_kind="completion", revision=0,
             event_hash=f"c|{decision}", semantics="ts2", context=ctx, decision_at_ms=int(time.time() * 1000))


def published(r: ThompsonRegistry, org: str) -> dict[str, object]:
    keys = r.parameters_doc()["keys"]
    assert isinstance(keys, dict)
    return {k: v for k, v in keys.items() if k.startswith(f"{org}:")}


def stored_rows(r: ThompsonRegistry, org: str) -> list[tuple[object, ...]]:
    with sqlite3.connect(r._store._db_path) as conn:
        return conn.execute("SELECT * FROM ts2_observations WHERE arm_key LIKE ? ORDER BY decision_id, arm",
                            (f"{org}:%",)).fetchall()


def test_experiment_a_learning_strongly_changes_nothing_of_experiment_b(tmp_path) -> None:
    r = ThompsonRegistry(BanditStore(str(tmp_path / "iso.db")), LearnerSettings(bandit_changepoint_enabled=True))
    for i in range(30):
        complete(r, "org-b", "v:a" if i % 2 else "v:b", f"b-{i}")
    b_params = published(r, "org-b")
    b_rows = stored_rows(r, "org-b")
    b_detectors = r._store.detector("org-b:chat" + ts2.TAG, "v:a", sqlite3.connect(r._store._db_path))
    a_before = published(r, "org-a")

    # experiment A: 300 good completions, a burst of failures (a change point), and rating revisions
    for i in range(300):
        complete(r, "org-a", "v:a", f"a-{i}")
    for i in range(80):
        r.update("org-a", "chat", "v:a", 0.0, decision_id=f"a-fail-{i}", signal_kind="failure", revision=0,
                 event_hash=f"f|{i}", semantics="ts2", decision_at_ms=int(time.time() * 1000))
    for i in range(0, 300, 3):
        r.update("org-a", "chat", "v:a", 0.0, decision_id=f"a-{i}", signal_kind="feedback", revision=0,
                 event_hash=f"r|{i}", semantics="ts2", quality=0.0, decision_at_ms=int(time.time() * 1000))

    assert published(r, "org-a") != a_before, "the control's own premise: A really learned"
    assert r.parameters_doc()["change_points"] >= 1, "and its detector fired"
    assert published(r, "org-b") == b_params, "B's published parameters moved"
    assert stored_rows(r, "org-b") == b_rows, "B's stored observations moved"
    assert r._store.detector("org-b:chat" + ts2.TAG, "v:a", sqlite3.connect(r._store._db_path)) == b_detectors
