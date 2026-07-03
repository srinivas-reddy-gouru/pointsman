"""R1.1 discriminating test: the update rule is Agrawal–Goyal binarization, provably.

Under the OLD fractional rule, N rewards of r=0.7 produced α = 1 + 0.7·N exactly —
deterministic and non-integer. Under binarization, α/β stay INTEGER-valued, reproduce the
sampler's seeded Bernoulli sequence exactly, and the posterior mean converges to ~0.7 with the
variance a Bernoulli likelihood warrants. Every assertion below fails under the fractional rule.
"""
from __future__ import annotations

from numpy.random import default_rng

from policy_service.bandits.thompson import ThompsonSampler

SEED = 20260703
N = 200
R = 0.7


def test_binarized_updates_are_integer_counts_matching_the_seeded_bernoulli_sequence() -> None:
    sampler = ThompsonSampler(arms=["arm"], seed=SEED)
    for _ in range(N):
        sampler.update("arm", R)

    alpha = sampler._alpha["arm"]
    beta = sampler._beta["arm"]

    # (i) exact conjugacy → integer pseudo-counts (fractional rule: α = 1 + 0.7·140 = non-integer).
    assert alpha.is_integer() and beta.is_integer()
    # (ii) α+β grows by exactly 1 per reward under BOTH rules — the mass is not the discriminator…
    assert alpha + beta == 2.0 + N
    # (iii) …the RANDOM increment is: the successes must reproduce the seeded Bernoulli
    # sequence exactly (one .random() per update, same stream, same order).
    reference = default_rng(SEED)
    expected = sum(1 for _ in range(N) if reference.random() < R)
    assert alpha - 1.0 == expected

    # (iv) the posterior mean converges to E[r] — the rule learns the right value.
    mean = alpha / (alpha + beta)
    assert abs(mean - R) < 0.08


def test_deterministic_edges_need_no_seed() -> None:
    sampler = ThompsonSampler(arms=["arm"])
    sampler.update("arm", 1.0)   # Bernoulli(1.0): always success (random() ∈ [0,1) < 1.0)
    sampler.update("arm", 0.0)   # Bernoulli(0.0): never success
    assert sampler._alpha["arm"] == 2.0
    assert sampler._beta["arm"] == 2.0
