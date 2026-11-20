"""Page–Hinkley change-point detector (R4 Technique 4, docs/project/research/bandit-routing-research.md §R4).

One-sided, DOWNWARD shifts only — a degrading arm is the actionable direction. Fed the RAW
reward values (pre-binarization: less noise than the Bernoulli draws). Standard formulation:
track the cumulative deviation of observations below the running mean minus a tolerance δ;
alarm when it exceeds λ. In-memory state (resets on learner restart — an acceptable property
for a backstop, documented). ON by default since 15 Oct 2026: in the drift replays it made the exit from a degraded
arm near-immediate with ~0 false resets on stationary data; a false positive costs a re-learn, not a wrong route.
"""
from __future__ import annotations


class PageHinkley:
    """Alarm when the reward stream's mean has dropped by more than δ, with threshold λ."""

    def __init__(self, delta: float = 0.02, lam: float = 5.0) -> None:
        self._delta = delta
        self._lambda = lam
        self._count = 0
        self._mean = 0.0
        self._cumulative = 0.0   # Σ (mean_i − x_i − δ): grows when observations run BELOW the mean
        self._minimum = 0.0

    def to_state(self) -> dict[str, float]:
        """The detector as data, persisted with the posterior in one transaction (ts2: detection continues across a
        restart instead of silently starting cold)."""
        return {"delta": self._delta, "lambda": self._lambda, "count": float(self._count), "mean": self._mean,
                "cumulative": self._cumulative, "minimum": self._minimum}

    @classmethod
    def from_state(cls, state: dict[str, float]) -> PageHinkley:
        d = cls(float(state["delta"]), float(state["lambda"]))
        d._count = int(state["count"])
        d._mean = float(state["mean"])
        d._cumulative = float(state["cumulative"])
        d._minimum = float(state["minimum"])
        return d

    def observe(self, x: float) -> bool:
        """Feed one raw reward; True = change detected (caller resets the posterior AND this)."""
        self._count += 1
        self._mean += (x - self._mean) / self._count
        self._cumulative += self._mean - x - self._delta
        self._minimum = min(self._minimum, self._cumulative)
        return (self._cumulative - self._minimum) > self._lambda
