"""Linear Thompson Sampling (R5 Deliverable 1, docs/project/research/bandit-routing-research.md §R5).

Like LinUCB, each arm keeps ridge-regression state A (d×d, init I ⇒ λ=1) and b (d-vector),
with θ̂ = A⁻¹b. Unlike LinUCB, selection SAMPLES: θ̃ ~ Normal(θ̂, v²·A⁻¹), pick argmax θ̃ᵀx —
stochastic exploration via posterior width (v is the exploration knob, LinUCB's α analog),
which yields a known-propensity signal for OPE and no hard argmax cliff.

THE ARCHITECTURE (load-bearing, §R5): sampling happens GATEWAY-side to preserve the 1b
SPOF-removal — this class is the LEARNER half: it maintains A/b from the self-describing
reward stream and PUBLISHES per-arm θ̂ and L = chol(A⁻¹), so the JVM does zero matrix work
(θ̃ = θ̂ + v·L·z). The `sample` method here is the PYTHON REFERENCE the JVM parity gate is
proven against (gen_lints_parity_fixture.py) — same construction, same math.
"""
from __future__ import annotations

import numpy as np
from numpy.random import default_rng
from numpy.typing import NDArray

from .linucb import D


class LinTSSampler:
    """Learner-side LinTS state + the reference sampler for the JVM parity gate."""

    def __init__(self, d: int = D, v: float = 0.5, seed: int | None = None) -> None:
        self._d = d
        self._v = v
        self._rng = default_rng(seed)
        self._A: dict[str, NDArray[np.float64]] = {}
        self._b: dict[str, NDArray[np.float64]] = {}

    def _ensure_arm(self, arm: str) -> None:
        if arm not in self._A:
            self._A[arm] = np.eye(self._d, dtype=np.float64)   # ridge λ=1, like LinUCB (R1.4)
            self._b[arm] = np.zeros(self._d, dtype=np.float64)

    def update(self, arm: str, x: NDArray[np.float64], reward: float) -> None:
        self._ensure_arm(arm)
        self._A[arm] = self._A[arm] + np.outer(x, x)
        self._b[arm] = self._b[arm] + reward * x

    def publish_state(self, arm: str) -> tuple[list[float], list[list[float]]]:
        """(θ̂, L) for the parameters document — L = chol(A⁻¹), precomputed so the JVM only
        does θ̂ + v·L·z. Computed on publish (every params poll), trivial at d=5."""
        self._ensure_arm(arm)
        a_inv = np.linalg.inv(self._A[arm])
        theta = a_inv @ self._b[arm]
        chol = np.linalg.cholesky(a_inv)
        return theta.tolist(), chol.tolist()

    def arms(self) -> list[str]:
        return list(self._A.keys())

    def sample(self, candidates: list[str], x: NDArray[np.float64]) -> str:
        """The REFERENCE sampler (parity-gate source of truth): θ̃ = θ̂ + v·L·z, argmax θ̃ᵀx."""
        best_arm = candidates[0]
        best_score = -np.inf
        for arm in candidates:
            theta, chol = self.publish_state(arm)
            z = self._rng.standard_normal(self._d)
            theta_tilde = np.asarray(theta) + self._v * (np.asarray(chol) @ z)
            score = float(theta_tilde @ x)
            if score > best_score:
                best_score = score
                best_arm = arm
        return best_arm
