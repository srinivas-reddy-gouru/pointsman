"""The learner's configuration, as one typed and validated surface.

Every knob was an os.environ read scattered across two registries, with no document naming
it and no validation. These pins say three things: the defaults are exactly the literals they
replace, a value in the environment reaches the process, and nonsense is refused at boot.
"""

from pathlib import Path

import pytest
from pydantic import ValidationError

from policy_service.bandits.store import BanditStore
from policy_service.bandits.thompson_registry import ThompsonRegistry
from policy_service.settings import LearnerSettings


def test_the_defaults_are_the_old_literals(monkeypatch):
    for name in ["BANDIT_DB_PATH", "BANDIT_DECAY_GAMMA", "BANDIT_POSTERIOR_CAP",
                 "BANDIT_CHANGEPOINT_ENABLED", "BANDIT_CHANGEPOINT_DELTA", "BANDIT_CHANGEPOINT_LAMBDA",
                 "BANDIT_SEED_STRENGTH", "BANDIT_TENANT_CONFIG", "LINUCB_ALPHA",
                 "BANDIT_PENDING_TTL_SECS", "WEB_CONCURRENCY"]:
        monkeypatch.delenv(name, raising=False)
    s = LearnerSettings()
    assert s.bandit_db_path == "bandit_state.db"
    assert s.bandit_decay_gamma == 0.999
    assert s.bandit_posterior_cap == 1000.0
    assert s.bandit_changepoint_enabled is True   # on by default since 15 Oct 2026
    assert s.bandit_changepoint_delta == 0.02
    assert s.bandit_changepoint_lambda == 5.0
    assert s.bandit_seed_strength == 10.0
    assert s.tenant_overrides() == {}
    assert s.linucb_alpha == 0.5
    assert s.bandit_pending_ttl_secs == 30.0
    assert s.web_concurrency == 1


def test_every_knob_arrives_from_the_environment(monkeypatch):
    monkeypatch.setenv("BANDIT_DB_PATH", "/tmp/elsewhere.db")
    monkeypatch.setenv("BANDIT_DECAY_GAMMA", "0.9")
    monkeypatch.setenv("BANDIT_POSTERIOR_CAP", "500")
    monkeypatch.setenv("BANDIT_CHANGEPOINT_ENABLED", "true")
    monkeypatch.setenv("BANDIT_CHANGEPOINT_DELTA", "0.05")
    monkeypatch.setenv("BANDIT_CHANGEPOINT_LAMBDA", "7")
    monkeypatch.setenv("BANDIT_SEED_STRENGTH", "25")
    monkeypatch.setenv("BANDIT_TENANT_CONFIG", '{"tenant-x": {"gamma": 0.99}}')
    monkeypatch.setenv("LINUCB_ALPHA", "0.7")
    monkeypatch.setenv("BANDIT_PENDING_TTL_SECS", "45")
    monkeypatch.setenv("WEB_CONCURRENCY", "1")
    s = LearnerSettings()
    assert (s.bandit_db_path, s.bandit_decay_gamma, s.bandit_posterior_cap) == ("/tmp/elsewhere.db", 0.9, 500.0)
    assert (s.bandit_changepoint_enabled, s.bandit_changepoint_delta, s.bandit_changepoint_lambda) == (True, 0.05, 7.0)
    assert s.bandit_seed_strength == 25.0
    assert s.tenant_overrides() == {"tenant-x": {"gamma": 0.99}}
    assert (s.linucb_alpha, s.bandit_pending_ttl_secs) == (0.7, 45.0)


def test_nonsense_is_refused_not_floored(monkeypatch):
    for name, bad in [("BANDIT_DECAY_GAMMA", "0"), ("BANDIT_DECAY_GAMMA", "1.5"),
                      ("BANDIT_POSTERIOR_CAP", "-1"), ("BANDIT_SEED_STRENGTH", "0"),
                      ("BANDIT_CHANGEPOINT_LAMBDA", "0"), ("WEB_CONCURRENCY", "0"),
                      ("BANDIT_DECAY_GAMMA", "fast")]:
        monkeypatch.setenv(name, bad)
        with pytest.raises(ValidationError):
            LearnerSettings()
        monkeypatch.delenv(name)


def test_an_empty_db_path_means_the_default_not_a_broken_store(monkeypatch):
    monkeypatch.setenv("BANDIT_DB_PATH", "")
    assert LearnerSettings().bandit_db_path == "bandit_state.db"


def test_an_invalid_tenant_map_refuses_the_boot(monkeypatch):
    # Until the September 2026 review (F10) this was "ignored loudly": a warning, and every
    # per-tenant override silently dropped. A config that cannot be parsed is refused now, like a
    # value out of range, because a whole map dropped on the floor is the same defect class as
    # a value cast to nonsense - and it names the variable.
    monkeypatch.setenv("BANDIT_TENANT_CONFIG", "{not json")
    with pytest.raises(ValidationError) as e:
        LearnerSettings()
    assert "BANDIT_TENANT_CONFIG" in str(e.value)


def test_seed_strength_is_read_per_process_not_per_import(monkeypatch, tmp_path):
    # Set AFTER the module was imported: the registry must still see it, because the default is
    # read when the registry is built, like every other knob. The ruled shipped value stays a
    # class constant so the ruling's pin (test_seed_warm_start) keeps meaning what it says.
    monkeypatch.setenv("BANDIT_SEED_STRENGTH", "25")
    reg = ThompsonRegistry(BanditStore(str(tmp_path / "t.db")))
    assert reg.seed_strength == 25.0
    assert ThompsonRegistry.DEFAULT_SEED_STRENGTH == 10.0
    result = reg.seed({"k": {"a": 0.8}}, source="test")
    assert result["strength"] == 25.0


def test_the_dead_lints_width_variable_is_gone(monkeypatch, tmp_path):
    # BANDIT_LINTS_V was read into a field nothing used; the width the live path samples with is
    # the gateway's pointsman.bandit.lints.v. The learner must not pretend otherwise.
    monkeypatch.setenv("BANDIT_LINTS_V", "9")
    reg = ThompsonRegistry(BanditStore(str(tmp_path / "t.db")))
    assert not hasattr(reg, "_lints_v")
    src = Path(__file__).parent.parent / "policy_service" / "bandits" / "thompson_registry.py"
    text = src.read_text()
    assert 'environ.get("BANDIT_LINTS_V"' not in text
    assert "lints_v" not in text
    pkg = Path(__file__).parent.parent / "policy_service"
    assert not any("DATABASE_URL" in f.read_text() for f in pkg.rglob("*.py"))
