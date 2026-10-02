"""The evaluator's reward port against the grid the REAL Java RewardComputer produced.

``SparseFeedbackRewardParityTest`` (gateway) runs the Java class over the grid and writes/compares the
fixture; this test runs the Python port over the same rows. A change on either side alone turns one red.
"""
from __future__ import annotations

import json
from pathlib import Path

import pytest

from policy_service.sparse_eval.reward import completion_reward, late_rating_weight

FIXTURE = (Path(__file__).resolve().parents[2] / "gateway" / "src" / "test" / "resources" / "bandit"
           / "sparse_reward_parity.json")


def _fixture() -> dict[str, object]:
    assert FIXTURE.exists(), f"fixture missing at {FIXTURE}; generate it with the gateway test"
    loaded: dict[str, object] = json.loads(FIXTURE.read_text())
    return loaded


def test_every_completion_case_matches_the_java_computer() -> None:
    cases = _fixture()["completion_cases"]
    assert isinstance(cases, list) and len(cases) > 500
    for i, c in enumerate(cases):
        got = completion_reward(c["latency_ms"], c["prompt_tokens"], c["completion_tokens"], c["finish_reason"],
                                c["cost_usd"], c["candidate_costs"] or None, c["wrote_cache"])
        assert got == pytest.approx(c["reward"], abs=1e-12), f"case {i}: {c}"


def test_late_weights_match_the_java_computer() -> None:
    weights = _fixture()["late_weights"]
    assert isinstance(weights, list)
    for w in weights:
        assert late_rating_weight(w["preference"]) == pytest.approx(w["weight"], abs=1e-12)


def test_the_port_is_not_trivially_constant() -> None:
    """Negative control: a port that ignored cost would still pass a grid with no cost spread."""
    cheap = completion_reward(500, 300, 200, "stop", 0.0001, [0.0001, 0.03])
    dear = completion_reward(500, 300, 200, "stop", 0.03, [0.0001, 0.03])
    assert cheap > dear
