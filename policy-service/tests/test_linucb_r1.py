"""R1.4 LinUCB fixes, proven: the feature-scale normalisation and the schema-gated reset."""
from __future__ import annotations

import numpy as np

from policy_service.bandits.linucb import FEATURE_SCHEMA_VERSION, LOG_PROMPT_NORM, LinUCBSampler
from policy_service.bandits.registry import BanditRegistry
from policy_service.bandits.store import BanditStore


def test_log_prompt_length_is_normalised_into_unit_range(tmp_path) -> None:
    registry = BanditRegistry(db_path=str(tmp_path / "b.db"))

    # Raw ln(tokens) spans ~1.6–11 on real prompts; the built vector must be ~[0,1].
    for raw in (1.6, 5.5, 11.0):
        x = registry._build_feature_vector({"log_prompt_length": raw}, "chat")
        assert 0.0 < x[0] <= 1.0
        assert x[0] == min(1.0, raw / LOG_PROMPT_NORM)
    # Degenerate over-long input clamps instead of swamping the one-hots.
    assert registry._build_feature_vector({"log_prompt_length": 40.0}, "chat")[0] == 1.0
    # One-hot scale parity: the normalised feature no longer dominates the bonus dimensions.
    x = registry._build_feature_vector({"log_prompt_length": 11.0}, "code")
    assert abs(x[0]) <= 1.0 and x[1] == 1.0


def test_old_schema_linucb_state_is_reset_once_with_receipts_kept(tmp_path) -> None:
    db = str(tmp_path / "b.db")
    store = BanditStore(db)
    # Simulate a pre-R1 deployment: LinUCB state accumulated under the RAW feature scale
    # (no schema marker), plus Thompson state with 1c receipts.
    store.save_linucb_arm(arm_key="t:chat", model="m1", A=np.eye(5), b=np.ones(5))
    store.save_arm("t:chat", "m1", alpha=4.0, beta=2.0, pulls=4, uniform_pulls=2)

    BanditRegistry(db_path=db)   # boots on schema v2 → reset fires

    assert store.load_linucb_all() == {}                                 # LinUCB discarded
    assert store.get_meta("linucb_feature_schema") == str(FEATURE_SCHEMA_VERSION)
    # (alpha, beta, pulls, uniform_pulls, seeded_pulls) - the R7 offline share is 0 here.
    assert store.load_all()["t:chat"]["m1"] == (4.0, 2.0, 4, 2, 0.0)     # Thompson + receipts intact

    # Second boot: schema matches → NO second reset (fresh learning survives restarts).
    store.save_linucb_arm(arm_key="t:chat", model="m1", A=np.eye(5), b=np.ones(5))
    BanditRegistry(db_path=db)
    assert store.load_linucb_all() != {}


def test_cold_start_tiebreak_is_deterministic_under_a_seed() -> None:
    first = LinUCBSampler(arms=["a", "b", "c"], seed=7)
    second = LinUCBSampler(arms=["a", "b", "c"], seed=7)
    x = np.zeros(5)
    picks1 = [first.sample(["a", "b", "c"], x)[0] for _ in range(10)]
    picks2 = [second.sample(["a", "b", "c"], x)[0] for _ in range(10)]
    assert picks1 == picks2
