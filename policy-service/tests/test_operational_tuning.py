import pytest
from pydantic import ValidationError

from policy_service.bandits.registry import BanditRegistry
from policy_service.settings import LearnerSettings


def test_sqlite_lock_budget_reaches_both_connection_paths(tmp_path, monkeypatch):
    monkeypatch.setenv("BANDIT_DB_TIMEOUT_SECS", "0.125")
    settings = LearnerSettings(bandit_db_path=str(tmp_path / "state.db"))
    registry = BanditRegistry(settings=settings)
    conn = registry._store._connect()
    try:
        assert conn.execute("PRAGMA busy_timeout").fetchone()[0] == 125
    finally:
        conn.close()
    with registry._store.transaction() as conn:
        assert conn.execute("PRAGMA busy_timeout").fetchone()[0] == 125


@pytest.mark.parametrize("name", ["BANDIT_DB_TIMEOUT_SECS", "BANDIT_PENDING_SWEEP_INTERVAL_SECS"])
def test_invalid_operational_settings_refuse_startup(name, monkeypatch):
    monkeypatch.setenv(name, "0")
    with pytest.raises(ValidationError):
        LearnerSettings()
