"""What the learner does with a lost or damaged store (v1 qualification gate 4, Q04.20, 25 September 2026).

A missing volume starts EMPTY, which is also a new deployment's state, so it cannot be refused; it must be SAID, because
every gateway adopts the empty learner's priors on its next poll and all learned posteriors are gone from routing. A
DAMAGED file must refuse to start and name the file: serving from a store SQLite cannot read, or from the readable half
of one, would publish learned state that nobody learned. The refusal must leave the damaged file exactly as it was
found, since it is the operator's only copy to recover from.
"""

import logging
import sqlite3

import pytest

from policy_service.bandits.store import BanditStore
from policy_service.bandits.thompson_registry import ThompsonRegistry
from policy_service.main import app, lifespan


@pytest.fixture
def db(monkeypatch, tmp_path):
    monkeypatch.delenv("WEB_CONCURRENCY", raising=False)
    path = tmp_path / "bandit_state.db"
    monkeypatch.setenv("BANDIT_DB_PATH", str(path))
    return path


async def test_an_empty_store_is_announced_as_empty(db, caplog):
    with caplog.at_level(logging.INFO):
        async with lifespan(app):
            pass
    empty = [r for r in caplog.records if "LEARNER STORE EMPTY" in r.getMessage()]
    assert len(empty) == 1, [r.getMessage() for r in caplog.records]
    assert empty[0].levelno == logging.WARNING
    assert str(db) in empty[0].getMessage()


async def test_a_store_with_learned_state_says_what_it_loaded(db, caplog):
    registry = ThompsonRegistry(BanditStore(str(db)))
    registry.update("t", "chat", "openai:a", 1.0, decision_id="d-1")
    registry.update("t", "chat", "openai:b", 0.0, decision_id="d-2", log_prompt_length=3.0)
    with caplog.at_level(logging.INFO):
        async with lifespan(app):
            pass
    messages = [r.getMessage() for r in caplog.records]
    assert not [m for m in messages if "LEARNER STORE EMPTY" in m], messages
    loaded = [m for m in messages if "Learner store loaded" in m]
    assert len(loaded) == 1, messages
    assert str(db) in loaded[0] and "1 Thompson keys" in loaded[0] and "1 LinTS keys" in loaded[0]


async def test_a_file_that_is_not_a_database_refuses_and_is_left_untouched(db):
    from policy_service.bandits.store import StoreUnreadableError
    db.write_bytes(bytes(range(256)) * 256)
    before = db.read_bytes()
    with pytest.raises(StoreUnreadableError) as refused:
        async with lifespan(app):
            pass
    text = str(refused.value)
    assert str(db) in text and "Refusing to start" in text
    assert "backup" in text   # how to recover, in the message itself
    assert db.read_bytes() == before


async def test_a_truncated_store_refuses_rather_than_serving_the_readable_half(db):
    from policy_service.bandits.store import StoreUnreadableError
    registry = ThompsonRegistry(BanditStore(str(db)))
    for n in range(3000):
        registry.update(f"t{n % 7}", "chat", f"openai:m{n % 5}", n % 2, decision_id=f"d-{n}",
                        log_prompt_length=float(n % 9))
    with sqlite3.connect(db) as conn:
        conn.execute("PRAGMA wal_checkpoint(TRUNCATE)")
    del registry
    whole = db.read_bytes()
    db.write_bytes(whole[: len(whole) // 2])
    before = db.read_bytes()
    with pytest.raises(StoreUnreadableError) as refused:
        async with lifespan(app):
            pass
    assert str(db) in str(refused.value) and "Refusing to start" in str(refused.value)
    assert db.read_bytes() == before
