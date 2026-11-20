"""LinUCB contextual bandit sampler (Disjoint model, Li et al. 2010).

Each arm k maintains independent ridge-regression parameters:
  A_k : D×D positive-definite matrix (init: identity ⇒ RIDGE λ = 1 — documented per R1.4:
        keeps A invertible from the first update and shrinks weights sensibly for features
        in ~[0,1]; previously implicit, now stated)
  b_k : D-vector                      (init: zeros)

Arm selection at request time (feature vector x):
  theta_k = A_k^-1 b_k               (posterior mean of reward weights)
  ucb_k   = theta_k·x + alpha * sqrt(x^T A_k^-1 x)   (estimate + exploration bonus)
  chosen  = argmax_k ucb_k

Parameter update after reward r:
  A_k += x x^T
  b_k += r x

The alpha parameter controls exploration (env ``LINUCB_ALPHA``, default 0.5 — a conventional
starting point for d≈5 with rewards in [0,1]; higher widens the confidence bonus). Decaying
schedules are an R5 topic. Numerics (R1.4): selection recomputes via ``np.linalg.solve`` per
decision — LU factorisation, A⁻¹ never materialised; at d=5 the cost is trivial and
Sherman–Morrison incremental inverses would add drift risk for no gain, so recompute is the
deliberate verdict. See docs/project/research/bandit-routing-research.md §R1.4.
"""
from __future__ import annotations

import random

import numpy as np
from numpy.typing import NDArray

# ── Feature contract (v2, R1.4) ───────────────────────────────────────────────
# Callers of /policy/decide send RAW values (log_prompt_length = ln(est. tokens)); the
# registry normalises at vector build. Since WP3 1b the gateway samples in-process and no
# longer calls /decide — this contract serves external/debug callers of the endpoint.
FEATURE_NAMES: list[str] = [
    # ln(estimated token count), NORMALISED to ~[0,1] at vector build by dividing by
    # LOG_PROMPT_NORM (clamped at 1). Raw range ~1.6–11 swamped the one-hot dimensions in the
    # UCB bonus √(xᵀA⁻¹x) and was relatively under-regularised by λ=1 — the one outright-broken
    # feature R1.4 found. Persisted A/b from the raw era are reset (feature schema v2).
    "log_prompt_length",
    # Task-type one-hots: MUTUALLY EXCLUSIVE (classify() yields exactly one), so they sum to 1
    # and an intercept already lives in their span — no missing-bias defect (R1.4 audit).
    "is_code",            # 1 if task_type == code
    "is_summarize",       # 1 if task_type == summarize
    "is_extract",         # 1 if task_type == extract
    "is_chat",            # 1 if task_type == chat (catch-all)
]
D: int = len(FEATURE_NAMES)

# ln(128_000) — a 128k context window's worth of tokens maps to 1.0; larger clamps to 1.
LOG_PROMPT_NORM: float = 11.7599
# Bump when the feature semantics/scaling change: persisted A/b accumulated under an older
# schema are silently-misweighted garbage against new vectors, so the registry resets
# linucb_state on mismatch (WARN; low-stakes — off the 1b serving path, relearns live).
FEATURE_SCHEMA_VERSION: int = 2


def build_feature_vector(
    context: dict[str, float] | None,
    task_type: str,
    d: int = D,
) -> NDArray[np.float64]:
    """The d=5 feature contract, one build for LinUCB and LinTS (R5): raw ln(tokens) from the
    caller, NORMALISED here (R1.4), plus the mutually-exclusive task one-hots. The JVM's
    LinTSFeatures mirrors this exactly — lockstep-tested by the LinTS parity fixture, whose
    contexts are RAW so each side runs its own build."""
    if context is None:
        context = {}
    x = np.zeros(d, dtype=np.float64)
    raw_log_len = float(context.get("log_prompt_length", 5.5))
    x[0] = min(1.0, raw_log_len / LOG_PROMPT_NORM)
    x[1] = float(context.get("is_code",      1.0 if task_type == "code"      else 0.0))
    x[2] = float(context.get("is_summarize", 1.0 if task_type == "summarize" else 0.0))
    x[3] = float(context.get("is_extract",   1.0 if task_type == "extract"   else 0.0))
    x[4] = float(context.get("is_chat",      1.0 if task_type == "chat"      else 0.0))
    return x


class LinUCBSampler:
    """Disjoint LinUCB: one linear model (A, b) per arm, shared feature space."""

    def __init__(
        self,
        arms: list[str],
        d: int = D,
        alpha: float = 0.5,
        seed: int | None = None,
    ) -> None:
        self._d = d
        self._alpha = alpha
        # Cold-start tiebreak RNG — instance-owned and seedable (R1.4: was module-level
        # random.choice, unseeded — nondeterministic in tests for no reason).
        self._rng = random.Random(seed)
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
            chosen = self._rng.choice(candidates)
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
