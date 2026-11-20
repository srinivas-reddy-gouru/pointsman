"""The learner side of the experiment: the REAL registry, and selection the way the gateway does it.

Learning is not simulated. Every observation goes through :meth:`ThompsonRegistry.update` - the same
transaction, ledger, binarisation, forgetting, cap, revision and LinTS target-replacement code the
service runs - backed by a real SQLite store in a temporary directory.

Selection is the gateway's in-process sampling over the PUBLISHED parameters document, refreshed every
``params_refresh`` decisions as the gateway's poller would:

- Thompson (``BanditStrategy``): with probability ``exploration_floor`` a uniform pick (the floor branch);
  otherwise one Beta(alpha, beta) draw per arm, Beta(1, 1) for an arm or key not yet published, argmax.
  Java draws Beta as a ratio of two Gamma draws; NumPy's ``beta`` is the same distribution. Sampler parity
  between the two languages is pinned separately (``thompson_parity_10k.json``).
- LinTS (``LinTSStrategy``): theta~ = theta + v * chol @ z per arm, argmax theta~ . x, cold arm theta = 0,
  chol = I, no floor (the gateway's LinTS has none). Parity is pinned by ``lints_parity_10k.json``.

The policy receives a :class:`DecisionView` and nothing else: the task-type hint and the decision-time
log prompt length - exactly what the gateway knows before it calls a provider.
"""
from __future__ import annotations

import math
from dataclasses import dataclass
from typing import Any

import numpy as np

from ..bandits.linucb import D, build_feature_vector
from ..bandits.thompson_registry import EventConflict, ThompsonRegistry


@dataclass(frozen=True)
class DecisionView:
    """Everything a policy may see. Adding a field here is adding a channel for leakage; the leakage
    test enumerates these fields."""

    task_type: str
    log_prompt_length: float


@dataclass(frozen=True)
class Choice:
    arm: str
    branch: str  # "floor" | "posterior" | "uniform_prior"


class ThompsonPolicy:
    name = "thompson"

    def __init__(self, tenant: str, exploration_floor: float) -> None:
        if not 0.0 <= exploration_floor <= 1.0:
            raise ValueError("exploration_floor must be in [0,1]")
        self.tenant = tenant
        self.floor = exploration_floor

    def select(self, params: dict[str, Any], view: DecisionView, candidates: list[str],
               rng: np.random.Generator) -> Choice:
        if self.floor > 0 and rng.random() < self.floor:
            return Choice(candidates[int(rng.integers(0, len(candidates)))], "floor")
        arms = params.get("keys", {}).get(f"{self.tenant}:{view.task_type}", {}).get("arms", {})
        best, best_draw = candidates[0], -1.0
        for arm in candidates:
            state = arms.get(arm)
            a, b = (state["alpha"], state["beta"]) if state else (1.0, 1.0)
            draw = float(rng.beta(max(a, 1e-300), max(b, 1e-300)))
            if draw > best_draw:
                best, best_draw = arm, draw
        return Choice(best, "posterior" if arms else "uniform_prior")


class LinTSPolicy:
    name = "lints"

    def __init__(self, tenant: str, v: float) -> None:
        self.tenant = tenant
        self.v = v

    def select(self, params: dict[str, Any], view: DecisionView, candidates: list[str],
               rng: np.random.Generator) -> Choice:
        x = build_feature_vector({"log_prompt_length": view.log_prompt_length}, view.task_type)
        arms = params.get("lints_keys", {}).get(f"{self.tenant}:{view.task_type}", {}).get("arms", {})
        best, best_score = candidates[0], -math.inf
        for arm in candidates:
            state = arms.get(arm)
            theta = np.asarray(state["theta"]) if state else np.zeros(D)
            chol = np.asarray(state["chol"]) if state else np.eye(D)
            score = float((theta + self.v * (chol @ rng.standard_normal(D))) @ x)
            if score > best_score:
                best, best_score = arm, score
        return Choice(best, "posterior" if arms else "uniform_prior")


@dataclass
class Ack:
    accepted: bool
    applied: bool
    conflict: bool = False


class RegistryLearner:
    """The real learner behind one narrow door: ``observe`` posts one event and returns its ack."""

    def __init__(self, registry: ThompsonRegistry, tenant: str) -> None:
        self.registry = registry
        self.tenant = tenant

    def params(self) -> dict[str, Any]:
        return self.registry.parameters_doc()

    def observe(self, *, task_type: str, arm: str, reward: float, weight: float, decision_id: str,
                signal_kind: str, revision: int, log_prompt_length: float, provenance: str) -> Ack:
        try:
            ack = self.registry.update(self.tenant, task_type, arm, reward, provenance=provenance,
                                       log_prompt_length=log_prompt_length, weight=weight,
                                       decision_id=decision_id, signal_kind=signal_kind, revision=revision)
        except EventConflict:
            return Ack(False, False, True)
        return Ack(bool(ack.get("accepted")), bool(ack.get("applied")))
