"""F09 (September 2026 review, slice 7): the learner's endpoints do not block the event loop.

Inverted from policy_probes.py, which measured a 10 ms timer firing at 255.5 ms while a reward
with a 250 ms injected store delay ran on the loop. The fix is the one /context/process already
had: a plain def, so FastAPI runs the handler in its threadpool.
"""
from __future__ import annotations

import asyncio
import time
from unittest.mock import patch

from httpx import ASGITransport, AsyncClient

from policy_service import main
from policy_service.bandits.store import BanditStore
from policy_service.bandits.thompson_registry import ThompsonRegistry
from policy_service.settings import LearnerSettings


def body(**kw) -> dict:
    base = {"decision_id": "d", "reward": 1, "latency_ms": 20, "cost_usd": 0.001,
            "tenant": "tenant", "task_type": "chat", "arm": "provider:model"}
    return base | kw


async def _timer_delay_during(coro) -> float:
    async def tick() -> float:
        await asyncio.sleep(0.01)
        return time.perf_counter() - start
    start = time.perf_counter()
    t = asyncio.create_task(tick())
    await asyncio.sleep(0)
    await coro
    return await t


async def test_a_slow_store_write_does_not_stall_the_loop(tmp_path, monkeypatch):
    r = ThompsonRegistry(BanditStore(str(tmp_path / "t.db")), LearnerSettings(bandit_decay_gamma=1))
    monkeypatch.setattr(main, "thompson_registry", r)
    original = r._store.save_arm

    def slow(*a, **kw):
        time.sleep(0.25)
        return original(*a, **kw)

    async with AsyncClient(transport=ASGITransport(app=main.app), base_url="http://test") as client:
        with patch.object(r._store, "save_arm", side_effect=slow):
            delay = await _timer_delay_during(client.post("/policy/reward", json=body()))
    assert delay < 0.05, f"10 ms timer fired after {delay * 1000:.1f} ms"


async def test_a_slow_parameters_publish_does_not_stall_the_loop(tmp_path, monkeypatch):
    r = ThompsonRegistry(BanditStore(str(tmp_path / "t.db")), LearnerSettings(bandit_decay_gamma=1))
    monkeypatch.setattr(main, "thompson_registry", r)
    original = r.parameters_doc

    def slow():
        time.sleep(0.25)
        return original()

    async with AsyncClient(transport=ASGITransport(app=main.app), base_url="http://test") as client:
        with patch.object(r, "parameters_doc", side_effect=slow):
            delay = await _timer_delay_during(client.get("/policy/parameters"))
    assert delay < 0.05, f"10 ms timer fired after {delay * 1000:.1f} ms"
