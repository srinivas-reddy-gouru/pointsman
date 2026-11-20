"""ts2 composition parity against the REAL gateway (accountable-learning contract, section 3).

``Ts2ContextParityTest`` (gateway) drives the real RewardReporter over a grid and records every wire request it sends,
with what the real RewardComputer composes for the same signals when a rating of 0, 0.5 or 1 is present at request time.
Here each request must pass the learner's own schema unchanged, ``ts2.compose`` must reproduce its base (the parity
check the registry runs on every completion), and folding a LATE rating into the stored context must land exactly
where the same rating at request time would have - the property that makes a late rating a correction rather than a
second observation. A change on either side alone turns one of the two tests red.
"""
from __future__ import annotations

import json
from pathlib import Path

import pytest

from policy_service.bandits import ts2
from policy_service.schemas import RewardRequest

FIXTURE = (Path(__file__).resolve().parents[2] / "gateway" / "src" / "test" / "resources" / "bandit"
           / "ts2_context_parity.json")


def _fixture() -> dict[str, list[dict[str, object]]]:
    assert FIXTURE.exists(), f"fixture missing at {FIXTURE}; generate it with the gateway test"
    doc: dict[str, list[dict[str, object]]] = json.loads(FIXTURE.read_text())
    return doc


def _request(case: dict[str, object]) -> RewardRequest:
    """The completion the gateway sent for this case, rebuilt around its recorded context and reward (the fixture keeps
    full wire requests only for a sample); the request-level validators then check every context's consistency."""
    ctx = case["context"]
    assert isinstance(ctx, dict)
    return RewardRequest.model_validate({
        "decision_id": "d", "reward": case["reward"], "latency_ms": ctx["latency_ms"], "cost_usd": ctx["cost_usd"],
        "tenant": "t", "task_type": "chat", "arm": f"v:{ctx['served_model']}", "decision_provenance": "posterior",
        "signal_kind": "completion", "revision": 0, "learning_semantics": "ts2", "reward_context": ctx,
        "decision_at_ms": 1_700_000_000_000})


def test_the_full_wire_requests_pass_the_learners_schema_unchanged() -> None:
    requests = _fixture()["requests"]
    assert len(requests) == 6, "one per composition x price class"
    for i, raw in enumerate(requests):
        req = RewardRequest.model_validate(raw)
        assert req.learning_semantics == "ts2" and req.signal_kind == "completion" and req.weight == 1.0, i
        assert req.decision_at_ms == 1_700_000_000_000 and req.reward_context is not None, i


def test_the_grid_covers_both_compositions_every_price_class_and_every_cost_absence() -> None:
    contexts = [c["context"] for c in _fixture()["cases"]]
    assert len(contexts) > 600
    assert {c["composition"] for c in contexts} == {"additive", "rate"}  # type: ignore[index]
    assert {c["price_class"] for c in contexts} == {"declared", "free", "unknown"}  # type: ignore[index]
    assert {c["cost_absent_reason"] for c in contexts} == {None, "unknown_price", "no_alternatives"}  # type: ignore[index]
    assert any("judge" in c["components"] for c in contexts)  # type: ignore[index,operator]


def test_every_context_passes_the_learners_schema_and_recomposes_to_the_gateways_base() -> None:
    for i, case in enumerate(_fixture()["cases"]):
        req = _request(case)
        assert req.reward_context is not None
        base = ts2.compose(req.reward_context.model_dump(), None)
        if case["base_present"]:
            assert base is not None and abs(base - req.reward) <= ts2.COMPOSITION_TOLERANCE, f"case {i}"
        else:
            assert base is None and req.reward == 0.0, f"case {i}: RATE without quality has no base"


@pytest.mark.parametrize("rating", ["0.0", "0.5", "1.0"])
def test_a_late_rating_lands_where_the_same_rating_at_request_time_would_have(rating: str) -> None:
    for i, case in enumerate(_fixture()["cases"]):
        req = _request(case)
        assert req.reward_context is not None
        late = ts2.compose(req.reward_context.model_dump(), float(rating))
        expected = case["rated"][rating]  # type: ignore[index]
        assert expected is not None and late is not None, f"case {i}: a rating always gives RATE its quality"
        assert abs(late - expected) <= ts2.COMPOSITION_TOLERANCE, f"case {i}"
