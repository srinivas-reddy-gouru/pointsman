"""F10 (September 2026 review, slice 7): tenant bandit overrides are typed and bounded.

Inverted from policy_probes.py, which got gamma -1.0, cap 0.0 and changepoint True out of
{"gamma": -1, "cap": 0, "changepoint": "false"}. settings.py calls itself one typed, validated
surface; the per-tenant map was the hole in that claim.
"""
from __future__ import annotations

import pytest
from pydantic import ValidationError

from policy_service.bandits.store import BanditStore
from policy_service.bandits.thompson_registry import ThompsonRegistry
from policy_service.settings import LearnerSettings


@pytest.mark.parametrize("override, field", [
    ('{"tenant": {"gamma": -1}}', "gamma"),
    ('{"tenant": {"gamma": 1.5}}', "gamma"),
    ('{"tenant": {"cap": 0}}', "cap"),
    # 17 Oct 2026: a cap at or below the prior's own mass (2) leaves no room for evidence - learning would stop silently
    ('{"tenant": {"cap": 2}}', "cap"),
    ('{"tenant": {"changepoint": "false"}}', "changepoint"),
    ('{"tenant": {"changepoint": 1}}', "changepoint"),
    ('{"tenant": {"gamma": "NaN"}}', "gamma"),
    ('{"tenant": {"gamm": 0.5}}', "gamm"),
])
def test_an_invalid_tenant_override_refuses_the_boot_naming_tenant_and_field(override, field):
    with pytest.raises((ValidationError, ValueError)) as e:
        LearnerSettings(bandit_tenant_config=override)
    message = str(e.value)
    assert "tenant" in message and field in message


@pytest.mark.parametrize("global_env, tenant_json", [
    ({"BANDIT_DECAY_GAMMA": "-1"}, '{"t": {"gamma": -1}}'),
    ({"BANDIT_POSTERIOR_CAP": "0"}, '{"t": {"cap": 0}}'),
    ({"BANDIT_POSTERIOR_CAP": "2"}, '{"t": {"cap": 2}}'),
])
def test_the_same_nonsense_is_refused_on_both_paths(monkeypatch, global_env, tenant_json):
    for k, v in global_env.items():
        monkeypatch.setenv(k, v)
    with pytest.raises(ValidationError):
        LearnerSettings()
    for k in global_env:
        monkeypatch.delenv(k)
    with pytest.raises((ValidationError, ValueError)):
        LearnerSettings(bandit_tenant_config=tenant_json)


def test_a_valid_partial_override_still_inherits_the_defaults(tmp_path):
    s = LearnerSettings(bandit_decay_gamma=1.0, bandit_posterior_cap=500.0,
                        bandit_tenant_config='{"tenant": {"gamma": 0.5}}')
    r = ThompsonRegistry(BanditStore(str(tmp_path / "t.db")), s)
    assert r._gamma_for("tenant:chat") == 0.5
    assert r._cap_for("tenant:chat") == 500.0
    assert r._changepoint_for("tenant:chat") is True    # inherits the default (on since 15 Oct 2026)
    assert r._gamma_for("other:chat") == 1.0


def test_a_json_boolean_is_the_only_accepted_changepoint_value(tmp_path):
    s = LearnerSettings(bandit_tenant_config='{"tenant": {"changepoint": false}}')
    r = ThompsonRegistry(BanditStore(str(tmp_path / "t.db")), s)
    assert r._changepoint_for("tenant:chat") is False
