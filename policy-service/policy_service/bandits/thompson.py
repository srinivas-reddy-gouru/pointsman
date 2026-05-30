"""Bernoulli Thompson Sampling with Beta(α, β) posteriors per arm."""
from __future__ import annotations
import numpy as np
from numpy.random import default_rng


class ThompsonSampler:
    """
    Each arm maintains Beta(α, β) where:
      α = successes + 1  (prior: Beta(1,1) = uniform — handles cold start naturally)
      β = failures  + 1

    On each pull:
      - Sample θ_i ~ Beta(α_i, β_i) for each candidate arm
      - Choose arm with highest θ_i (exploration emerges from posterior uncertainty)

    Update rule: success → α += reward, failure → β += (1 - reward)
    With a binary reward this is exact Bernoulli TS. With continuous rewards [0,1]
    it approximates the Bayesian update and works well in practice.
    """

    def __init__(self, arms: list[str], seed: int | None = None) -> None:
        self._rng = default_rng(seed)
        # Initialize Beta(1,1) — uniform prior for all arms (cold-start safe)
        self._alpha: dict[str, float] = {arm: 1.0 for arm in arms}
        self._beta: dict[str, float] = {arm: 1.0 for arm in arms}
        self._pulls: dict[str, int] = {arm: 0 for arm in arms}

    def _ensure_arm(self, arm: str) -> None:
        if arm not in self._alpha:
            self._alpha[arm] = 1.0
            self._beta[arm] = 1.0
            self._pulls[arm] = 0

    def sample(self, candidates: list[str]) -> tuple[str, dict[str, float], bool]:
        for arm in candidates:
            self._ensure_arm(arm)

        samples = {arm: self._rng.beta(self._alpha[arm], self._beta[arm]) for arm in candidates}
        chosen = max(samples, key=lambda a: samples[a])

        total = sum(samples.values())
        probabilities = {arm: v / total for arm, v in samples.items()} if total > 0 else {arm: 1.0 / len(candidates) for arm in candidates}

        # exploration = True when chosen arm is not the one with the highest posterior mean
        greedy = max(candidates, key=lambda a: self._alpha[a] / (self._alpha[a] + self._beta[a]))
        is_exploration = chosen != greedy

        return chosen, probabilities, is_exploration

    def update(self, arm: str, reward: float) -> None:
        self._ensure_arm(arm)
        self._alpha[arm] += reward
        self._beta[arm] += 1.0 - reward
        self._pulls[arm] += 1

    def posterior_means(self) -> dict[str, float]:
        return {arm: self._alpha[arm] / (self._alpha[arm] + self._beta[arm]) for arm in self._alpha}

    def pull_counts(self) -> dict[str, int]:
        return dict(self._pulls)
