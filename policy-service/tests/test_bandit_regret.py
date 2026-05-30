"""
Simulate a 3-arm Bernoulli bandit over 10k pulls.
Assert that Thompson Sampling accumulates less regret than ε-greedy.

True arm reward probabilities: arm_0=0.3, arm_1=0.7 (best), arm_2=0.5
Expected result: Thompson converges to arm_1 faster → lower cumulative regret.
"""
import numpy as np
import pytest
from numpy.random import default_rng

from policy_service.bandits.thompson import ThompsonSampler
from policy_service.bandits.epsilon_greedy import EpsilonGreedy

TRUE_PROBS = {"arm_0": 0.3, "arm_1": 0.7, "arm_2": 0.5}
ARMS = list(TRUE_PROBS.keys())
BEST_ARM_PROB = max(TRUE_PROBS.values())
N_PULLS = 10_000
SEED = 42


def simulate(bandit, n: int, rng) -> float:
    cumulative_regret = 0.0
    for _ in range(n):
        arm, _, _ = bandit.sample(ARMS)
        reward = float(rng.random() < TRUE_PROBS[arm])
        bandit.update(arm, reward)
        cumulative_regret += BEST_ARM_PROB - TRUE_PROBS[arm]
    return cumulative_regret


def test_thompson_lower_regret_than_epsilon_greedy():
    rng = default_rng(SEED)
    thompson = ThompsonSampler(arms=ARMS, seed=SEED)
    epsilon_greedy = EpsilonGreedy(arms=ARMS, epsilon=0.1, seed=SEED)

    ts_regret = simulate(thompson, N_PULLS, rng)
    rng2 = default_rng(SEED)
    eg_regret = simulate(epsilon_greedy, N_PULLS, rng2)

    assert ts_regret < eg_regret, (
        f"Thompson ({ts_regret:.1f}) should have less regret than ε-greedy ({eg_regret:.1f})"
    )


def test_thompson_identifies_best_arm():
    rng = default_rng(SEED)
    thompson = ThompsonSampler(arms=ARMS, seed=SEED)

    for _ in range(N_PULLS):
        arm, _, _ = thompson.sample(ARMS)
        reward = float(rng.random() < TRUE_PROBS[arm])
        thompson.update(arm, reward)

    means = thompson.posterior_means()
    best = max(means, key=means.get)
    assert best == "arm_1", f"Expected arm_1 as best, got {best}. Posterior means: {means}"


def test_cold_start_no_crash():
    """Beta(1,1) prior must handle arms with zero historical data."""
    thompson = ThompsonSampler(arms=["new_model"], seed=0)
    choice, probs, _ = thompson.sample(["new_model"])
    assert choice == "new_model"
    assert abs(probs["new_model"] - 1.0) < 1e-9
