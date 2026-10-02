"""GET /policy/receipts (quality-guarded routing S1, AQ07): posted is not applied, and the learner says which."""
from __future__ import annotations

from pathlib import Path

import pytest
from fastapi.testclient import TestClient

from policy_service import main
from policy_service.bandits.store import BanditStore
from policy_service.bandits.thompson_registry import EventConflict, ThompsonRegistry
from policy_service.settings import LearnerSettings


def test_receipts_separate_applied_duplicate_stale_and_conflict(tmp_path: Path) -> None:
    r = ThompsonRegistry(BanditStore(str(tmp_path / "x.db")), LearnerSettings(bandit_decay_gamma=1))
    r.update("t", "chat", "a", 1.0, decision_id="d1", signal_kind="feedback", revision=1, weight=0.5)
    r.update("t", "chat", "a", 1.0, decision_id="d1", signal_kind="feedback", revision=1, weight=0.5)  # duplicate
    r.update("t", "chat", "a", 0.0, decision_id="d1", signal_kind="feedback", revision=0, weight=0.5)  # stale
    with pytest.raises(EventConflict):
        r.update("t", "chat", "a", 0.0, decision_id="d1", signal_kind="feedback", revision=1, weight=0.5)
    got = r.receipts()
    assert got["process_since_start"] == {"feedback": {"applied": 1, "duplicate": 1,
                                                       "stale_revision_not_applied": 1, "conflict": 1}}
    assert got["durable_ledger"] == {"feedback": {"applied_rows": 1, "not_applied_rows": 1}}


def test_the_endpoint_serves_the_registry_receipts(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    r = ThompsonRegistry(BanditStore(str(tmp_path / "y.db")), LearnerSettings())
    r.update("t", "chat", "a", 1.0, decision_id="d1")
    monkeypatch.setattr(main, "thompson_registry", r)
    body = TestClient(main.app).get("/policy/receipts").json()
    assert body["process_since_start"]["completion"]["applied"] == 1
    assert "never from HTTP 202s" in body["note"]
