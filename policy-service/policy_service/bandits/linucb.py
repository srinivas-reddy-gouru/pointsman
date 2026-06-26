"""LinUCB contextual bandit sampler (Disjoint model, Li et al. 2010).

Each arm k maintains independent ridge-regression parameters:
  A_k : D×D positive-definite matrix (init: identity)
  b_k : D-vector                      (init: zeros)

Arm selection at request time (feature vector x):
  theta_k = A_k^-1 b_k               (posterior mean of reward weights)
  ucb_k   = theta_k·x + alpha * sqrt(x^T A_k^-1 x)   (estimate + exploration bonus)
  chosen  = argmax_k ucb_k

Parameter update after reward r:
  A_k += x x^T
  b_k += r x

The alpha parameter (default 0.5) controls exploration.  Higher alpha widens the
confidence interval and makes the bandit explore more; lower alpha exploits earlier.
"""
from __future__ import annotations

import random

import numpy as np
from numpy.typing import NDArray

# ── Feature contract (must stay in sync with BanditStrategy.java) ─────────────
FEATURE_NAMES: list[str] = [
    "log_prompt_length",  # ln(estimated token count); roughly 1.6 to 11
    "is_code",            # 1 if task_type == code
    "is_summarize",       # 1 if task_type == summarize
    "is_extract",         # 1 if task_type == extract
    "is_chat",            # 1 if task_type == chat (catch-all)
]
D: int = len(FEATURE_NAMES)


class LinUCBSampler:
    """Disjoint LinUCB: one linear model (A, b) per arm, shared feature space."""

    def __init__(
        self,
        arms: list[str],
        d: int = D,
        alpha: float = 0.5,
    ) -> None:
        self._d = d
        self._alpha = alpha
        self._A: dict[str, NDArray[np.float64]] = {}
        self._b: dict[str, NDArray[np.float64]] = {}
        for arm in arms:
            self._ensure_arm(arm)

    # ── Internal ──────────────────────────────────────────────────────────────

    def _ensure_arm(self, arm: str) -> None:
        if arm not in self._A:
            self._A[arm] = np.eye(self._d, dtype=np.float64)
            self._b[arm] = np.zeros(self._d, dtype=np.float64)

    # ── Public API ────────────────────────────────────────────────────────────

    def sample(
        self,
        candidates: list[str],
        x: NDArray[np.float64],
    ) -> tuple[str, dict[str, float], bool]:
        """Select the arm with the highest UCB score.

        Args:
            candidates: arm IDs to consider (may include arms not seen at init).
            x:          D-dimensional feature vector for this request.

        Returns:
            (chosen_arm, probability_map, is_exploration)
            is_exploration=True when the UCB bonus swung the decision away from
            the pure-greedy (highest theta·x) arm.
        """
        for arm in candidates:
            self._ensure_arm(arm)

        ucb_scores: dict[str, float] = {}
        exploit_scores: dict[str, float] = {}
        for arm in candidates:
            # np.linalg.solve is numerically more stable than explicit inversion:
            # it uses LU factorisation without materialising A^-1 and avoids
            # precision loss as A grows ill-conditioned over many updates.
            theta = np.linalg.solve(self._A[arm], self._b[arm])
            z = np.linalg.solve(self._A[arm], x)  # A^-1 x without explicit inverse
            exploit = float(theta @ x)
            bonus = self._alpha * float(np.sqrt(max(0.0, float(x @ z))))
            ucb_scores[arm] = exploit + bonus
            exploit_scores[arm] = exploit

        # Cold-start guard: if all UCB scores are identical (every arm has A=I, b=0),
        # pick randomly so traffic is distributed across all arms rather than always
        # going to the first arm in the list.
        score_values = list(ucb_scores.values())
        if max(score_values) - min(score_values) < 1e-10:
            chosen = random.choice(candidates)
            is_exploration = False  # no UCB divergence → not meaningful to call it exploration
        else:
            chosen = max(candidates, key=lambda a: ucb_scores[a])
            greedy = max(candidates, key=lambda a: exploit_scores[a])
            is_exploration = chosen != greedy

        # Softmax over UCB scores for a displayable probability distribution.
        # Shift by max score to prevent float overflow in exp().
        max_score = max(ucb_scores.values())
        exp_scores = {a: float(np.exp(ucb_scores[a] - max_score)) for a in candidates}
        total = sum(exp_scores.values())
        probabilities = {a: exp_scores[a] / total for a in candidates}

        return chosen, probabilities, is_exploration

    def update(self, arm: str, x: NDArray[np.float64], reward: float) -> None:
        """Update A and b for arm after observing reward r."""
        self._ensure_arm(arm)
        self._A[arm] = self._A[arm] + np.outer(x, x)
        self._b[arm] = self._b[arm] + reward * x

    # ── State access (for persistence layer) ─────────────────────────────────

    def arms(self) -> list[str]:
        return list(self._A.keys())

    def get_state(
        self, arm: str
    ) -> tuple[NDArray[np.float64], NDArray[np.float64]] | None:
        if arm not in self._A:
            return None
        return self._A[arm].copy(), self._b[arm].copy()

    def set_state(
        self,
        arm: str,
        A: NDArray[np.float64],
        b: NDArray[np.float64],
    ) -> None:
        self._A[arm] = A.copy()
        self._b[arm] = b.copy()
