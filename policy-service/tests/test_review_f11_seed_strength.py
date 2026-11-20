"""F11 (September 2026 review, slice 7): the published seed field says what it is.

Inverted from policy_probes.py, which measured alpha+beta at about 2.00001 under gamma 0.5 with
"seeded" still publishing 10.0, presented as a share of current belief. Ruling R8: the field is
renamed original_seed_strength and nothing presents it as current evidence.
"""
from __future__ import annotations

from policy_service.bandits.store import BanditStore
from policy_service.bandits.thompson_registry import ThompsonRegistry
from policy_service.settings import LearnerSettings


def test_the_published_field_is_the_original_strength_not_a_current_share(tmp_path):
    r = ThompsonRegistry(BanditStore(str(tmp_path / "seed.db")), LearnerSettings(bandit_decay_gamma=0.5))
    r.seed({"tenant:chat": {"a": 0.8}}, strength=10, source="review")
    for _ in range(20):
        r.update("tenant", "chat", "a", 1)
    p = r.parameters_doc()["keys"]["tenant:chat"]["arms"]["a"]
    assert "seeded" not in p
    assert p["original_seed_strength"] == 10.0
    # The belief has decayed far below the original strength; the field does not pretend otherwise
    # by name, and nothing in the document claims it is current evidence.
    assert p["alpha"] + p["beta"] < p["original_seed_strength"]


def test_the_store_carries_the_renamed_column_and_migrates_an_old_file(tmp_path):
    import sqlite3
    path = str(tmp_path / "old.db")
    with sqlite3.connect(path) as conn:
        conn.execute("""CREATE TABLE arm_state (arm_key TEXT NOT NULL, model TEXT NOT NULL,
            alpha REAL NOT NULL DEFAULT 1.0, beta REAL NOT NULL DEFAULT 1.0,
            pulls INTEGER NOT NULL DEFAULT 0, uniform_pulls INTEGER NOT NULL DEFAULT 0,
            seeded_pulls REAL NOT NULL DEFAULT 0, updated_at TEXT DEFAULT CURRENT_TIMESTAMP,
            PRIMARY KEY (arm_key, model))""")
        conn.execute("INSERT INTO arm_state (arm_key, model, alpha, beta, pulls, uniform_pulls, seeded_pulls)"
                     " VALUES ('t:chat', 'a', 9.0, 3.0, 0, 0, 10.0)")
    store = BanditStore(path)
    columns = {row[1] for row in sqlite3.connect(path).execute("PRAGMA table_info(arm_state)")}
    assert "original_seed_strength" in columns and "seeded_pulls" not in columns
    assert store.load_all()["t:chat"]["a"] == (9.0, 3.0, 0, 0, 10.0)
