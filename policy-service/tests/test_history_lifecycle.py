"""The learning-history lifecycle (accountable-learning contract, section 9; audit A8b = prior finding N3).

Before: one million durable events and learning stopped for good until an operator intervened. Now the ts2 history is
bounded by a supported window W: decisions older than W are compacted under a committed watermark - their contribution
stays in the arm state (the checkpoint), their identities go - and an event for such a decision is refused, never
applied a second time. These tests cross many maintenance cycles with a tiny budget and a controlled clock, and compare
every acknowledgement and the final state with an UNCOMPACTED reference fed the same events.
"""
from __future__ import annotations

import random
import sqlite3
import threading

import pytest
from fastapi.testclient import TestClient

from policy_service import main
from policy_service.bandits import ts2
from policy_service.bandits.store import BanditStore, EventCapacityError
from policy_service.bandits.thompson_registry import EventConflict, HistoryRefusal, ThompsonRegistry
from policy_service.main import app, lifespan
from policy_service.settings import LearnerSettings

KEY = "t:code" + ts2.TAG
WINDOW_S = 60


class Clock:
    def __init__(self, t: float = 1_000_000.0) -> None:
        self.t = t

    def __call__(self) -> float:
        return self.t

    def ms(self) -> int:
        return int(self.t * 1000)


def registry(tmp_path, name: str, clock: Clock, *, limit: int = 1_000_000, batch: int = 5) -> ThompsonRegistry:
    settings = LearnerSettings(bandit_history_window_s=WINDOW_S, bandit_history_skew_s=0, bandit_history_max_events=limit,
                               bandit_history_batch=batch, bandit_decay_gamma=0.99, bandit_changepoint_enabled=False)
    return ThompsonRegistry(BanditStore(str(tmp_path / f"{name}.db")), settings, clock=clock)


def context(latency: int = 100) -> dict[str, object]:
    return {"composition": "additive", "quality_preference": 0.5,
            "weights": {"latency": 1.0, "length": 0.5, "cost": 1.0, "explicit": 3.0, "judge": 1.0},
            "latency_target_ms": 2000, "latency_ms": latency,
            "components": {"latency": min(1.0, max(0.0, 1.0 - (latency - 2000) / 2000)), "length": 1.0},
            "cost_absent_reason": "no_alternatives", "cost_usd": 0.001, "price_class": "declared",
            "served_provider": "v", "served_model": "m"}


def complete(r: ThompsonRegistry, arm: str, decision: str, at: int, latency: int = 100) -> dict[str, object]:
    ctx = context(latency)
    reward = ts2.compose(ctx, None)
    assert reward is not None
    return r.update("t", "code", arm, reward, decision_id=decision, signal_kind="completion", revision=0,
                    event_hash=f"c|{decision}|{arm}|{latency}", semantics="ts2", context=ctx, decision_at_ms=at)


def rate(r: ThompsonRegistry, arm: str, decision: str, quality: float, revision: int, at: int,
         hash_suffix: str = "") -> dict[str, object]:
    return r.update("t", "code", arm, quality, decision_id=decision, signal_kind="feedback", revision=revision,
                    event_hash=f"r|{decision}|{revision}|{quality}{hash_suffix}", semantics="ts2", quality=quality,
                    decision_at_ms=at)


def state(r: ThompsonRegistry) -> dict[str, tuple[float, float, int]]:
    s = r._samplers.get(KEY)
    return {} if s is None else {a: s.state(a) for a in s._alpha}


def logical_bytes(r: ThompsonRegistry) -> int:
    """The store's committed size (pages, free ones included, as a reader sees it with the WAL applied)."""
    with sqlite3.connect(r._store._db_path) as conn:
        pages = int(conn.execute("PRAGMA page_count").fetchone()[0])
        size = int(conn.execute("PRAGMA page_size").fetchone()[0])
    return pages * size


def rows(r: ThompsonRegistry, table: str) -> int:
    with sqlite3.connect(r._store._db_path) as conn:
        return int(conn.execute(f"SELECT COUNT(*) FROM {table}").fetchone()[0])


# ── the fence ──────────────────────────────────────────────────────────────────────────────────


def test_an_event_for_a_decision_outside_the_window_is_refused_and_moves_nothing(tmp_path) -> None:
    clock = Clock()
    r = registry(tmp_path, "window", clock)
    decided = clock.ms()
    complete(r, "a", "d", decided)
    clock.t += WINDOW_S + 1
    before = state(r)
    with pytest.raises(HistoryRefusal) as refused:
        rate(r, "a", "d", 0.0, 0, decided)
    assert refused.value.reason == "outside_history_window"
    assert state(r) == before
    # the same answer before and after maintenance: the window decides, not whether compaction ran yet
    r.maintain()
    with pytest.raises(HistoryRefusal):
        rate(r, "a", "d", 0.0, 0, decided)


def test_a_decision_dated_beyond_the_skew_allowance_is_refused(tmp_path) -> None:
    clock = Clock()
    r = registry(tmp_path, "future", clock)
    with pytest.raises(HistoryRefusal) as refused:
        complete(r, "a", "d", clock.ms() + 5_000)
    assert refused.value.reason == "decision_time_in_future"
    assert state(r) == {}


def test_maintenance_commits_the_fence_with_the_deletion_and_leaves_the_checkpoint_alone(tmp_path) -> None:
    clock = Clock()
    r = registry(tmp_path, "fence", clock, batch=3)
    for i in range(10):
        complete(r, "a" if i % 2 else "b", f"old-{i}", clock.ms())
        clock.t += 1
    clock.t += WINDOW_S + 1
    complete(r, "a", "new", clock.ms())
    before = r.parameters_doc()
    doc = r.maintain()
    after = r.parameters_doc()
    assert after["keys"] == before["keys"] and after["version"] == before["version"], \
        "maintenance never moves the published state"
    assert doc["ts2_events"] == 1 and rows(r, "ts2_observations") == 1
    assert doc["watermark_ms"] == clock.ms() - WINDOW_S * 1000
    assert doc["maintenance"]["passes"] >= 4, "batch 3: the ten old events took several bounded passes"


def test_a_failure_inside_a_compaction_pass_moves_neither_the_fence_nor_the_rows(tmp_path, monkeypatch) -> None:
    clock = Clock()
    r = registry(tmp_path, "crash", clock)
    for i in range(6):
        complete(r, "a", f"d{i}", clock.ms())
    clock.t += WINDOW_S + 1
    original = BanditStore.compact_ts2

    def crashing(self, target, batch, conn):  # the deletion ran inside the transaction; then the process "dies"
        original(self, target, batch, conn)
        raise sqlite3.OperationalError("disk I/O error")

    monkeypatch.setattr(BanditStore, "compact_ts2", crashing)
    with pytest.raises(sqlite3.OperationalError):
        r.maintain()
    with r._store.transaction() as conn:
        assert r._store.history_watermark(conn) == 0
    assert rows(r, "ts2_observations") == 6 and r.history_doc()["maintenance"]["last_error"] == "OperationalError"
    monkeypatch.setattr(BanditStore, "compact_ts2", original)
    assert r.maintain()["ts2_events"] == 0, "the next pass completes what the failed one rolled back"


# ── capacity: full inside the window is refused, typed, and recovers ─────────────────────────────


def test_a_history_full_of_decisions_inside_the_window_refuses_typed_and_recovers_by_itself(tmp_path) -> None:
    clock = Clock()
    r = registry(tmp_path, "full", clock, limit=10)
    for i in range(10):
        complete(r, "a", f"d{i}", clock.ms())
        clock.t += 1
    r.maintain()   # nothing is old enough: maintenance cannot free space without forgetting live identities
    before = state(r)
    with pytest.raises(EventCapacityError) as full:
        complete(r, "a", "d-over", clock.ms())
    assert full.value.reason == "history_full_within_window"
    assert state(r) == before and r.history_doc()["utilization"] == 1.0
    clock.t += WINDOW_S
    r.maintain()
    complete(r, "a", "d-after", clock.ms())   # the window moved on: learning resumes with no operator action
    assert r.history_doc()["ts2_events"] <= 10


def test_a_full_budget_of_rows_outside_the_window_is_compacted_inline_never_refused(tmp_path) -> None:
    """Review (17 Oct): the budget was reached by rows that were only waiting for the next maintenance run, and the
    event was refused history_full_within_window. They are compacted in the event's own transaction now."""
    clock = Clock()
    r = registry(tmp_path, "inline", clock, limit=10, batch=3)
    for i in range(10):
        complete(r, "a", f"old{i}", clock.ms())
    clock.t += WINDOW_S + 1          # every retained decision is now outside the window; maintenance has not run
    before = state(r)
    ack = complete(r, "a", "new", clock.ms())
    assert ack["applied"] is True
    doc = r.history_doc()
    assert doc["ts2_events"] == 1 and doc["maintenance"]["inline_compacted_events"] == 10
    assert doc["watermark_ms"] == clock.ms() - WINDOW_S * 1000
    assert state(r) != before
    with pytest.raises(HistoryRefusal):
        rate(r, "a", "old0", 0.5, 1, clock.ms() - (WINDOW_S + 1) * 1000)


def test_ts1_rows_are_never_compacted_and_keep_their_own_cap(tmp_path) -> None:
    clock = Clock()
    r = registry(tmp_path, "ts1", clock)
    r._store.reward_event_limit = 3
    for i in range(3):
        r.update("t", "code", "a", 1.0, decision_id=f"legacy-{i}")
    clock.t += 10 * WINDOW_S
    r.maintain()
    assert rows(r, "reward_events") == 3, "a ts1 identity carries no decision time: it is never fenced, never deleted"
    with pytest.raises(EventCapacityError) as full:
        r.update("t", "code", "a", 1.0, decision_id="legacy-over")
    assert full.value.reason == "history_full_ts1"
    complete(r, "a", "ts2-still-learns", clock.ms())   # ts2 has its own budget


# ── the multi-cycle lifecycle against an uncompacted reference ───────────────────────────────────


def test_a_tiny_budget_crosses_many_cycles_with_stable_acks_and_the_reference_state(tmp_path) -> None:
    """2,000 decisions, one every 2 s, W = 60 s: about 30 decisions live in the window and the budget is 120 events,
    so the history turns over about 65 times. Every 10 s maintenance runs; every acknowledgement and the final state
    must equal an uncompacted reference fed exactly the same events at the same times."""
    clock = Clock()
    compacted = registry(tmp_path, "compacted", clock, limit=120, batch=7)
    reference = registry(tmp_path, "reference", clock)
    rnd = random.Random(7)
    recent: list[tuple[str, str, int]] = []   # (decision, arm, decided_at)
    revision: dict[str, int] = {}
    latency_of: dict[str, int] = {}
    sizes: list[int] = []
    cycles = 0
    for i in range(2000):
        arm = rnd.choice(["a", "b", "c"])
        decided = clock.ms()
        latency = rnd.choice([100, 900, 2600])
        acks = [complete(x, arm, f"d{i}", decided, latency) for x in (compacted, reference)]
        assert acks[0] == acks[1]
        latency_of[f"d{i}"] = latency
        recent.append((f"d{i}", arm, decided))
        recent = recent[-25:]
        if rnd.random() < 0.3:   # a revision of a recent decision (inside the window)
            d, a, at = rnd.choice(recent)
            revision[d] = revision.get(d, -1) + 1
            q = rnd.choice([0.0, 0.5, 1.0])
            acks = [rate(x, a, d, q, revision[d], at) for x in (compacted, reference)]
            assert acks[0] == acks[1]
        if rnd.random() < 0.2:   # a retry of a recent completion: the original acknowledgement, from both
            d, a, at = rnd.choice(recent)
            acks = [complete(x, a, d, at, latency_of[d]) for x in (compacted, reference)]
            assert acks[0] == acks[1] and acks[0]["applied"] is True
            with pytest.raises(EventConflict):
                complete(compacted, a, d, at, 5)   # the same identity with another payload
        clock.t += 2
        if i % 5 == 4:
            before = compacted.history_doc()["watermark_ms"]
            doc = compacted.maintain()
            cycles += int(doc["watermark_ms"] != before)
            assert doc["ts2_events"] <= 120
            if i % 250 == 249:
                sizes.append(logical_bytes(compacted))
    assert cycles >= 60, "the watermark advanced through the whole run"
    for arm in ("a", "b", "c"):
        a1, b1, p1 = compacted._samplers[KEY].state(arm)
        a2, b2, p2 = reference._samplers[KEY].state(arm)
        assert a1 == pytest.approx(a2, abs=1e-9) and b1 == pytest.approx(b2, abs=1e-9) and p1 == p2, arm
    assert rows(compacted, "reward_events") <= 120 < rows(reference, "reward_events")
    assert max(sizes[2:]) <= sizes[1] * 1.25, f"storage grew instead of reusing freed pages: {sizes}"
    assert logical_bytes(reference) > 2 * sizes[-1], "the uncompacted reference keeps growing (the control)"
    old_decision = "d0"
    with pytest.raises(HistoryRefusal):
        rate(compacted, "a", old_decision, 1.0, 9, 1_000_000_000)


def test_updates_and_retries_during_maintenance_never_double_apply(tmp_path) -> None:
    clock = Clock()
    r = registry(tmp_path, "concurrent", clock, limit=10_000, batch=2)
    reference = registry(tmp_path, "concurrent-ref", clock)
    stop = threading.Event()
    errors: list[BaseException] = []

    def maintain_forever() -> None:
        while not stop.is_set():
            try:
                r.maintain()
            except BaseException as e:  # noqa: BLE001 - surfaced below
                errors.append(e)

    worker = threading.Thread(target=maintain_forever)
    worker.start()
    try:
        for i in range(400):
            for x in (r, reference):
                complete(x, "a" if i % 3 else "b", f"d{i}", clock.ms())
                complete(x, "a" if i % 3 else "b", f"d{i}", clock.ms())   # an immediate retry
            clock.t += 0.5
    finally:
        stop.set()
        worker.join()
    assert not errors
    for arm in ("a", "b"):
        assert r._samplers[KEY].state(arm) == pytest.approx(reference._samplers[KEY].state(arm))


# ── restart, restore ─────────────────────────────────────────────────────────────────────────────


def test_a_restart_and_a_restore_of_the_learner_keep_the_fence_and_never_double_apply(tmp_path) -> None:
    clock = Clock()
    r = registry(tmp_path, "live", clock, batch=3)
    for i in range(20):
        complete(r, "a", f"d{i}", clock.ms())
        clock.t += 5
    r.maintain()
    backup = tmp_path / "backup.db"
    with sqlite3.connect(r._store._db_path) as src, sqlite3.connect(backup) as dst:
        src.backup(dst)
    state_at_backup = state(r)
    complete(r, "a", "after-backup", clock.ms())

    restarted = ThompsonRegistry(BanditStore(r._store._db_path), r_settings(), clock=clock)
    assert state(restarted) == state(r), "a restart reloads exactly what was committed"
    with restarted._store.transaction() as conn:
        assert restarted._store.history_watermark(conn) == r.history_doc()["watermark_ms"]

    restored = ThompsonRegistry(BanditStore(str(backup)), r_settings(), clock=clock)
    assert state(restored) == state_at_backup
    retry = complete(restored, "a", "d19", clock.ms() - 5_000)   # acknowledged before the backup: the original ack
    assert retry["applied"] is True and state(restored) == state_at_backup
    with pytest.raises(HistoryRefusal):
        complete(restored, "a", "d0", clock.ms() - 100_000)   # compacted before the backup: still refused


def r_settings() -> LearnerSettings:
    return LearnerSettings(bandit_history_window_s=WINDOW_S, bandit_history_skew_s=0, bandit_history_batch=3,
                           bandit_decay_gamma=0.99, bandit_changepoint_enabled=False)


# ── the service boundary ───────────────────────────────────────────────────────────────────────


def test_the_service_answers_typed_refusals_and_publishes_the_history(tmp_path, monkeypatch) -> None:
    clock = Clock()
    r = registry(tmp_path, "http", clock, limit=2)
    monkeypatch.setattr(main, "thompson_registry", r)
    c = TestClient(main.app)
    ctx = context()
    body = {"decision_id": "d1", "reward": ts2.compose(ctx, None), "latency_ms": 100, "cost_usd": 0.001, "tenant": "t",
            "task_type": "code", "arm": "a", "signal_kind": "completion", "learning_semantics": "ts2",
            "reward_context": ctx, "decision_at_ms": clock.ms()}
    assert c.post("/policy/reward", json=body).status_code == 202
    gone = c.post("/policy/reward", json=body | {"decision_id": "old", "decision_at_ms": clock.ms() - 10 * 60_000})
    assert gone.status_code == 410 and "outside_history_window" in gone.text
    assert c.post("/policy/reward", json=body | {"decision_id": "d2"}).status_code == 202
    full = c.post("/policy/reward", json=body | {"decision_id": "d3"})
    assert full.status_code == 507 and "history_full_within_window" in full.text
    history = c.get("/policy/history").json()
    assert history["ts2_events"] == 2 and history["ts2_limit"] == 2
    assert history["refused"]["completion"] == {"outside_history_window": 1, "history_full_within_window": 1}
    published = c.get("/policy/parameters").json()
    assert published["history"]["window_ms"] == WINDOW_S * 1000
    arm = published["keys"][KEY]["arms"]["a"]
    assert published["keys"][KEY]["learning_semantics"] == "ts2"
    assert arm["observed"] == 2 and arm["rated"] == 0 and arm["effective_mass"] > 0, \
        "the ts2 quantities reach the wire (the response model used to drop them)"


def test_an_unavailable_store_is_a_typed_503_and_moves_nothing(tmp_path, monkeypatch) -> None:
    clock = Clock()
    r = registry(tmp_path, "down", clock)
    monkeypatch.setattr(main, "thompson_registry", r)

    def unavailable(*_args, **_kwargs):
        raise sqlite3.OperationalError("database is locked")

    monkeypatch.setattr(BanditStore, "insert_event", unavailable)
    ctx = context()
    resp = TestClient(main.app).post("/policy/reward", json={
        "decision_id": "d1", "reward": ts2.compose(ctx, None), "latency_ms": 100, "cost_usd": 0.001, "tenant": "t",
        "task_type": "code", "arm": "a", "learning_semantics": "ts2", "reward_context": ctx,
        "decision_at_ms": clock.ms()})
    assert resp.status_code == 503 and "store_unavailable" in resp.text
    assert state(r) == {}


async def test_the_service_refuses_a_window_below_its_derived_floor(monkeypatch, tmp_path) -> None:
    monkeypatch.setenv("BANDIT_DB_PATH", str(tmp_path / "floor.db"))
    monkeypatch.setenv("BANDIT_HISTORY_WINDOW_S", "1800")   # floor: 900 + 1800 + 300 = 3000
    with pytest.raises(RuntimeError) as refused:
        async with lifespan(app):
            pass
    assert "below its floor 3000s" in str(refused.value)
