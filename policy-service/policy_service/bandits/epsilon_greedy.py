"""ε-greedy bandit as a baseline comparator to Thompson Sampling."""
from __future__ import annotations
import numpy as np
from numpy.random import default_rng


class EpsilonGreedy:
    """
    Classical ε-greedy with annealing: ε_t = ε_0 / sqrt(t).
    Simpler than Thompson but converges slower under uncertainty.
    Used as a baseline in the pytest regret simulation.
    """

    def __init__(self, arms: list[str], epsilon: float = 0.1, seed: int | None = None) -> None:
        self._rng = default_rng(seed)
        self._epsilon = epsilon
        self._counts: dict[str, int] = {arm: 0 for arm in arms}
        self._values: dict[str, float] = {arm: 0.0 for arm in arms}
        self._total_pulls = 0

    def _ensure_arm(self, arm: str) -> None:
        if arm not in self._counts:
            self._counts[arm] = 0
            self._values[arm] = 0.0

    def _effective_epsilon(self) -> float:
        t = max(1, self._total_pulls)
        return self._epsilon / (t ** 0.5)

    def sample(self, candidates: list[str]) -> tuple[str, dict[str, float], bool]:
        for arm in candidates:
            self._ensure_arm(arm)

        eps = self._effective_epsilon()
        if self._rng.random() < eps:
            chosen = self._rng.choice(candidates)
            is_exploration = True
        else:
            chosen = max(candidates, key=lambda a: self._values[a])
            is_exploration = False

        n = len(candidates)
        probabilities = {arm: eps / n + (1 - eps if arm == chosen and not is_exploration else 0) for arm in candidates}
        return chosen, probabilities, is_exploration

    def update(self, arm: str, reward: float) -> None:
        self._ensure_arm(arm)
        self._counts[arm] += 1
        self._total_pulls += 1
        n = self._counts[arm]
        self._values[arm] += (reward - self._values[arm]) / n
