"""September 2026 review, slice 8 (F08 and the capture half of F03).

Inverted from night-run/reference/reproductions/policy_probes.py: ``deprecation_propensity``
(the reconstruction must apply the logged multipliers) and ``late_feedback_lints_unchanged``
(a feedback event now CARRIES the decision-time context; whether the learner should learn from
it is R7 and unruled, so nothing about ``lints_keys`` is asserted either way).
"""
from __future__ import annotations

import json
import tempfile
from pathlib import Path

import numpy as np
import pytest

from policy_service import main
from policy_service.bandits.store import BanditStore
from policy_service.bandits.thompson_registry import ThompsonRegistry, payload_hash
from policy_service.ope import logged_propensity, thompson_propensity
from policy_service.schemas import RewardRequest
from policy_service.settings import LearnerSettings

UNIFORM = {"deprecated": {"alpha": 1, "beta": 1}, "active": {"alpha": 1, "beta": 1}}


def test_deprecation_multiplier_is_applied_in_the_reconstruction() -> None:
    rng = np.random.default_rng(10)
    observed = float(np.mean(0.5 * rng.beta(1, 1, 200_000) > rng.beta(1, 1, 200_000)))
    reconstructed = thompson_propensity(
        UNIFORM, "deprecated", draws=100_000, selection_weights={"deprecated": 0.5}
    )
    assert abs(observed - 0.25) < 0.01
    assert abs(reconstructed - observed) < 0.01, (observed, reconstructed)
    # without the multipliers the old answer (0.50) is what a v1 row still reads as
    assert abs(thompson_propensity(UNIFORM, "deprecated", draws=50_000) - 0.5) < 0.01


def test_a_logged_row_reconstructs_from_its_decision_record() -> None:
    row = {
        "strategy": "bandit",
        "action": "deprecated",
        "propensity": None,
        "posteriors": UNIFORM,
        "context": {"v": 2, "selection_weights": {"deprecated": 0.5, "active": 1.0}},
    }
    assert abs(logged_propensity(row, draws=100_000) - 0.25) < 0.01
    numeric = {"strategy": "random", "action": "a", "propensity": 0.5}
    assert logged_propensity(numeric) == 0.5
    as_text = dict(row, context=json.dumps(row["context"]))   # the column is TEXT
    assert abs(logged_propensity(as_text, draws=50_000) - 0.25) < 0.01


def test_a_pre_v2_row_is_refused_rather_than_read_as_unit_weights() -> None:
    v1 = {"strategy": "bandit", "action": "deprecated", "propensity": None,
          "posteriors": UNIFORM, "context": {"sampling_key": "t:chat"}}
    with pytest.raises(ValueError, match="pre-v2"):
        logged_propensity(v1)


def test_a_lints_row_is_refused_not_answered_with_a_thompson_number() -> None:
    row = {
        "strategy": "lints",
        "action": "a",
        "propensity": None,
        "posteriors": {"sampler": "lints", "v": 0.5, "a": "prior", "b": "prior"},
        "context": {"v": 2, "selection_weights": {"a": 1.0, "b": 1.0}},
    }
    with pytest.raises(NotImplementedError, match="LinTS"):
        logged_propensity(row)


def _req(**kw: object) -> RewardRequest:
    base: dict[str, object] = dict(
        decision_id="one-decision", reward=1, latency_ms=20, cost_usd=0.001,
        tenant="tenant", task_type="chat", arm="provider:model",
    )
    base.update(kw)
    return RewardRequest(**base)  # type: ignore[arg-type]


def test_a_feedback_event_carries_the_decision_time_context() -> None:
    context = {"schema": "lints-v1", "task_type": "chat", "log_prompt_length": 4.60517}
    with tempfile.TemporaryDirectory() as temp:
        registry = ThompsonRegistry(
            BanditStore(str(Path(temp) / "ctx.db")), LearnerSettings(bandit_decay_gamma=1)
        )
        main.thompson_registry = registry
        main.reward(_req(log_prompt_length=4))
        feedback = _req(signal_kind="feedback", revision=1, reward=0, weight=3, decision_context=context)
        assert feedback.decision_context is not None
        assert feedback.decision_context.schema_version == "lints-v1"
        assert feedback.decision_context.log_prompt_length == pytest.approx(4.60517)
        assert feedback.log_prompt_length is None   # the field the LinTS update reads stays absent
        ack = main.reward(feedback)
        assert ack["accepted"] is True
        # the context is part of the event's payload identity: a retry with it is the same event,
        # the same identity without it is a different payload
        assert payload_hash(feedback.payload_hash_material()) == payload_hash(
            _req(signal_kind="feedback", revision=1, reward=0, weight=3,
                 decision_context=dict(context)).payload_hash_material()
        )
        assert payload_hash(feedback.payload_hash_material()) != payload_hash(
            _req(signal_kind="feedback", revision=1, reward=0, weight=3).payload_hash_material()
        )


def test_the_context_is_bounded_and_closed() -> None:
    with pytest.raises(ValueError):
        _req(decision_context={"schema": "other", "task_type": "chat", "log_prompt_length": 1})
    with pytest.raises(ValueError):
        _req(decision_context={"schema": "lints-v1", "task_type": "chat", "log_prompt_length": 99})
    with pytest.raises(ValueError):
        _req(decision_context={"schema": "lints-v1", "task_type": "chat", "log_prompt_length": 1, "x": []})


def test_contextual_feedback_revises_once_and_survives_restart(tmp_path: Path) -> None:
    path = str(tmp_path / "feedback.db")
    settings = LearnerSettings(bandit_decay_gamma=1)
    registry = ThompsonRegistry(BanditStore(path), settings)
    main.thompson_registry = registry
    context = {"schema": "lints-v1", "task_type": "chat", "log_prompt_length": 4.0}
    main.reward(_req(decision_context=context))
    before = json.dumps(registry.parameters_doc()["lints_keys"], sort_keys=True)
    negative = _req(signal_kind="feedback", revision=1, reward=0, weight=3, decision_context=context)
    main.reward(negative)
    after = json.dumps(registry.parameters_doc()["lints_keys"], sort_keys=True)
    assert before != after
    main.reward(negative)
    assert after == json.dumps(registry.parameters_doc()["lints_keys"], sort_keys=True)
    main.reward(_req(signal_kind="feedback", revision=2, reward=1, weight=3, decision_context=context))
    revised = registry.parameters_doc()["lints_keys"]
    assert after != json.dumps(revised, sort_keys=True)
    restarted = ThompsonRegistry(BanditStore(path), settings)
    assert restarted.parameters_doc()["lints_keys"] == revised


def test_contextual_precision_is_one_observation_independent_of_arrival_order(tmp_path: Path) -> None:
    settings = LearnerSettings(bandit_decay_gamma=1)
    context = {"schema": "lints-v1", "task_type": "chat", "log_prompt_length": 4.0}
    documents = []
    for feedback_first in (False, True):
        registry = ThompsonRegistry(BanditStore(str(tmp_path / f"order-{feedback_first}.db")), settings)
        main.thompson_registry = registry
        completion = _req(reward=1, decision_context=context)
        feedback = _req(signal_kind="feedback", reward=0, weight=3, decision_context=context)
        for event in ([feedback, completion] if feedback_first else [completion, feedback]):
            main.reward(event)
        documents.append(registry.parameters_doc()["lints_keys"])
    assert documents[0] == documents[1]
    # Changing quality corrects the target but never increases precision.
    before_a = registry._lints["tenant:chat"]._A["provider:model"].copy()
    main.reward(_req(signal_kind="feedback", revision=1, reward=1, weight=3, decision_context=context))
    np.testing.assert_allclose(before_a, registry._lints["tenant:chat"]._A["provider:model"])
