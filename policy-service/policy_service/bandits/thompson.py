"""Bernoulli Thompson Sampling with Beta(α, β) posteriors per arm."""
from __future__ import annotations

from numpy.random import default_rng


class ThompsonSampler:
    """
    Each arm maintains Beta(α, β) where:
      α = successes + 1  (prior: Beta(1,1) = uniform — handles cold start naturally)
      β = failures  + 1

    On each pull:
      - Sample θ_i ~ Beta(α_i, β_i) for each candidate arm
      - Choose arm with highest θ_i (exploration emerges from posterior uncertainty)

    In THIS service only ``update()`` runs: the gateway polls the posteriors and does the
    pull in-process (its ThompsonSampling class; see the /policy/parameters note in main.py),
    and no service code calls ``sample()``. ``sample()`` is kept as the reference/parity
    implementation the tests exercise (regret and parity-fixture tests).

    Update rule (R1.1 — Agrawal–Goyal binarization): for a continuous reward r ∈ [0,1],
    draw a Bernoulli pseudo-reward b ~ Bernoulli(r) and update α += 1 (b=1) or β += 1 (b=0).
    The posterior is then an EXACT Bayesian update under the Bernoulli likelihood, with
    integer-count α/β and the Agrawal–Goyal (2012) regret guarantees intact.

    Why not the fractional rule (α += r, β += 1−r) this replaced: both rules grow α+β by
    exactly 1 per reward with an unbiased mean, but the fractional rule adds a DETERMINISTIC
    increment where the Bernoulli model assumes a random one — the posterior ends up tighter
    than the evidence warrants, and Thompson sampling explores through posterior width, so it
    silently under-explores. See docs/project/research/bandit-routing-research.md §R1.1. The binarization draw
    uses this sampler's own seeded RNG (deterministic in tests; one draw per reward, on the
    learner, off the hot path).
    """

    def __init__(
        self,
        arms: list[str],
        seed: int | None = None,
        gamma: float = 1.0,
        cap: float | None = None,
    ) -> None:
        # R4 non-stationarity knobs (docs/project/research/bandit-routing-research.md §R4). Sampler DEFAULTS are
        # γ=1.0 / no cap — pure R1 behavior, so the R1 integer-count discriminating proof stays
        # exactly true at this level; the registry passes the service defaults (γ=0.999, cap=1000)
        # when constructing per-key samplers.
        self._gamma = gamma
        self._cap = cap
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

    def update(self, arm: str, reward: float, weight: float = 1.0) -> None:
        """Binarized Bernoulli update (R1.1) with R4 forgetting and bounded confidence:

        α ← γ·α + b,  β ← γ·β + (w−b)   (b = sum of w Bernoulli(reward) draws)

        then, if α+β exceeds the cap, both rescale proportionally to sum to the cap —
        preserving the mean, bounding the confidence, keeping exploration alive forever.
        Effective memory ≈ 1/(1−γ) observations. γ=1.0 (this class's default) is exact R1.

        ``weight`` is a PSEUDOCOUNT: the event counts as w observations, which is how the
        gateway's reward weights (an explicit human rating outweighs latency) survive the
        trip over the wire when a signal arrives too late to be composed with the others.
        Drawn w times rather than scaled once — w·Bernoulli has w² the variance of w draws,
        and "three observations" should behave like three observations, not like one loud one.

        THE COST, stated because it is easy to miss: a pseudocount inflates CONFIDENCE, not
        just influence. α+β is the evidence count every downstream reader trusts — the σ
        convergence predicate on the belief surface reads it directly — so a w=3 event
        narrows the posterior three times faster than three independent requests would
        justify. A workload that rates everything reaches "converged" on roughly a third of
        the traffic an unrated workload needs. That is a real distortion of a real surface,
        accepted deliberately: the alternative (recomposing the reward once, late) requires
        per-decision state in this service, which is exactly what the self-describing design
        removed and what the single-worker invariant exists around.
        """
        self._ensure_arm(arm)
        whole, frac = divmod(max(weight, 0.0), 1.0)
        b = sum(1.0 if self._rng.random() < reward else 0.0 for _ in range(int(whole)))
        if frac > 0.0:
            b += frac * (1.0 if self._rng.random() < reward else 0.0)
        w = whole + frac
        self._alpha[arm] = self._gamma * self._alpha[arm] + b
        self._beta[arm] = self._gamma * self._beta[arm] + (w - b)
        if self._cap is not None:
            total = self._alpha[arm] + self._beta[arm]
            if total > self._cap:
                scale = self._cap / total
                self._alpha[arm] *= scale
                self._beta[arm] *= scale
        self._pulls[arm] += 1

    def posterior_means(self) -> dict[str, float]:
        return {arm: self._alpha[arm] / (self._alpha[arm] + self._beta[arm]) for arm in self._alpha}

    def pull_counts(self) -> dict[str, int]:
        return dict(self._pulls)
