"""Synthetic full-information worlds for the sparse-feedback experiment (quality-guarded routing, S1).

Arms are ANONYMOUS (``arm-a``, ``arm-b``, ``arm-c``). Nothing here says anything about a named
provider or model; a world is a controlled hypothesis, not a measurement.

Every task instance has an outcome for EVERY arm - the full-information table. Only the
:class:`Oracle` holds it. The runner reveals exactly one row per decision (the served arm's
operational observation) to the learner side, and the answer's correctness never: correctness
reaches a learner only as a rating, and only through the declared feedback mask.

Correctness is COUPLED within an instance: one hidden difficulty ``u ~ U(0,1)`` per instance,
and an arm succeeds when ``u < p_arm(task)``. Harder instances fail the weaker arms first, which
is how real model families behave on a shared prompt, and it keeps "the best fixed arm" a
well-defined comparison.
"""
from __future__ import annotations

import math
from dataclasses import dataclass

import numpy as np

TASK_TYPES: tuple[str, ...] = ("chat", "extract", "code")


@dataclass(frozen=True)
class ArmProfile:
    """One anonymous arm: per-task success probability, service shape and declared price."""

    name: str
    success: dict[str, float]
    latency_ms: float
    latency_sigma: float
    input_per_m: float
    output_per_m: float
    output_tokens: dict[str, int]

    def price(self, prompt_tokens: int, completion_tokens: int) -> float:
        return (prompt_tokens * self.input_per_m + completion_tokens * self.output_per_m) / 1_000_000


@dataclass(frozen=True)
class WorldSpec:
    name: str
    description: str
    arms: tuple[ArmProfile, ...]
    task_mix: dict[str, float]
    prompt_tokens: dict[str, int]

    def arm(self, name: str) -> ArmProfile:
        for a in self.arms:
            if a.name == name:
                return a
        raise KeyError(name)

    @property
    def arm_names(self) -> list[str]:
        return [a.name for a in self.arms]


@dataclass(frozen=True)
class TaskInstance:
    """What the gateway can see before it decides: the task type hint and the prompt size."""

    index: int
    task_type: str
    prompt_tokens: int


@dataclass(frozen=True)
class ArmOutcome:
    """One hidden cell of the full-information table."""

    success: bool
    latency_ms: int
    prompt_tokens: int
    completion_tokens: int
    cost_usd: float
    finish_reason: str


_MIX = {"chat": 0.60, "extract": 0.25, "code": 0.15}
_PROMPT = {"chat": 300, "extract": 1500, "code": 800}
_OUT = {"chat": 200, "extract": 120, "code": 450}


def _arm(name: str, success: dict[str, float], latency: float, inp: float, out: float) -> ArmProfile:
    return ArmProfile(name=name, success=success, latency_ms=latency, latency_sigma=0.25,
                      input_per_m=inp, output_per_m=out, output_tokens=dict(_OUT))


WORLDS: dict[str, WorldSpec] = {
    # The failure world the user worries about: the fast, cheap arm wins every operational
    # signal and fails hard (code) tasks. Operational reward alone prefers it everywhere.
    "cheap_fails_hard": WorldSpec(
        name="cheap_fails_hard",
        description="fast inexpensive arm is worse on hard (code) tasks; slow arm is accurate",
        arms=(
            _arm("arm-a", {"chat": 0.93, "extract": 0.88, "code": 0.30}, 500, 0.15, 0.60),
            _arm("arm-b", {"chat": 0.95, "extract": 0.94, "code": 0.90}, 4000, 3.00, 15.00),
            _arm("arm-c", {"chat": 0.92, "extract": 0.90, "code": 0.65}, 1500, 0.50, 2.00),
        ),
        task_mix=dict(_MIX), prompt_tokens=dict(_PROMPT)),
    # The opposite world: the cheap arm really is best. A test that passes only by preferring
    # expensive arms fails here.
    "cheap_is_best": WorldSpec(
        name="cheap_is_best",
        description="fast inexpensive arm is truly the most accurate on every task",
        arms=(
            _arm("arm-a", {"chat": 0.95, "extract": 0.94, "code": 0.90}, 500, 0.15, 0.60),
            _arm("arm-b", {"chat": 0.90, "extract": 0.88, "code": 0.80}, 4000, 3.00, 15.00),
            _arm("arm-c", {"chat": 0.88, "extract": 0.86, "code": 0.70}, 1500, 0.50, 2.00),
        ),
        task_mix=dict(_MIX), prompt_tokens=dict(_PROMPT)),
    # Task-dependent winners: no single arm is best.
    "task_dependent": WorldSpec(
        name="task_dependent",
        description="each task type has a different best arm",
        arms=(
            _arm("arm-a", {"chat": 0.95, "extract": 0.70, "code": 0.40}, 500, 0.15, 0.60),
            _arm("arm-b", {"chat": 0.85, "extract": 0.80, "code": 0.92}, 4000, 3.00, 15.00),
            _arm("arm-c", {"chat": 0.80, "extract": 0.95, "code": 0.60}, 1500, 0.50, 2.00),
        ),
        task_mix=dict(_MIX), prompt_tokens=dict(_PROMPT)),
}


class Oracle:
    """The hidden full-information table. The runner's evaluator side is its only reader.

    Generated eagerly from one seeded generator, so a seed names the table exactly and two
    learners compared on the same seed face the same instances in the same order.
    """

    def __init__(self, world: WorldSpec, n: int, seed: int) -> None:
        if n <= 0:
            raise ValueError("n must be positive")
        rng = np.random.default_rng(seed)
        tasks = list(world.task_mix)
        probs = np.array([world.task_mix[t] for t in tasks], dtype=np.float64)
        probs = probs / probs.sum()
        self.world = world
        self._instances: list[TaskInstance] = []
        self._table: list[dict[str, ArmOutcome]] = []
        for i in range(n):
            task = tasks[int(rng.choice(len(tasks), p=probs))]
            prompt = max(1, int(round(rng.lognormal(math.log(world.prompt_tokens[task]), 0.4))))
            u = float(rng.random())
            row: dict[str, ArmOutcome] = {}
            for arm in world.arms:
                success = u < arm.success[task]
                latency = max(1, int(round(rng.lognormal(math.log(arm.latency_ms), arm.latency_sigma))))
                completion = max(1, int(round(rng.lognormal(math.log(arm.output_tokens[task]), 0.3))))
                row[arm.name] = ArmOutcome(
                    success=success, latency_ms=latency, prompt_tokens=prompt,
                    completion_tokens=completion, cost_usd=arm.price(prompt, completion),
                    finish_reason="stop")
            self._instances.append(TaskInstance(index=i, task_type=task, prompt_tokens=prompt))
            self._table.append(row)

    def __len__(self) -> int:
        return len(self._instances)

    def instance(self, i: int) -> TaskInstance:
        return self._instances[i]

    def outcome(self, i: int, arm: str) -> ArmOutcome:
        return self._table[i][arm]

    def best_fixed_arm(self, task_type: str) -> tuple[str, float]:
        """The arm with the highest DECLARED success for a task type (ties: cheaper first)."""
        ranked = sorted(self.world.arms, key=lambda a: (-a.success[task_type], a.output_per_m))
        return ranked[0].name, ranked[0].success[task_type]
