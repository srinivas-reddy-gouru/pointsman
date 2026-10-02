"""How voluntary ratings are attempted and delivered in the sparse-feedback experiment.

A rating is ATTEMPTED by a simulated user who knows whether the answer helped (the served arm's hidden
success). Whether it is attempted depends on the mechanism; whether it then reaches the learner depends
on the delivery faults. The experiment counts each stage separately, because "posted" is not "applied".

Mechanisms (``rate`` is the base attempt probability per decision):

- ``random``: every decision is rated with probability ``rate``, independent of the outcome.
- ``dissatisfied``: a failure is rated with probability ``min(1, 4*rate)``, a success with ``rate/2`` -
  unhappy users speak up eight times as often. The realised fraction is measured, not assumed.
- ``positive_only``: only successes are ever rated (``rate``); silence is never a negative.
- ``arm_dependent``: the probability depends on the arm that served (``rate`` times a per-arm multiplier;
  default arm-a x2, arm-b x0.5, arm-c x1), as when one product surface asks for ratings more often.

Ratings are truthful (+1 success, -1 failure). Truthfulness is the FAVOURABLE assumption: the experiment
measures dilution, not rater noise, so a red result here is not an artefact of lying raters.
"""
from __future__ import annotations

from dataclasses import dataclass, field

import numpy as np

MECHANISMS: tuple[str, ...] = ("random", "dissatisfied", "positive_only", "arm_dependent")
DEFAULT_ARM_MULTIPLIERS: dict[str, float] = {"arm-a": 2.0, "arm-b": 0.5, "arm-c": 1.0}


@dataclass(frozen=True)
class FeedbackConfig:
    rate: float
    mechanism: str = "random"
    preference: float = 0.3
    loss: float = 0.0
    duplicate: float = 0.0
    max_delay: int = 0
    revise: float = 0.0
    reorder: bool = False
    arm_multipliers: dict[str, float] = field(default_factory=lambda: dict(DEFAULT_ARM_MULTIPLIERS))

    def __post_init__(self) -> None:
        if self.mechanism not in MECHANISMS:
            raise ValueError(f"unknown feedback mechanism {self.mechanism!r}; expected one of {MECHANISMS}")
        for name in ("rate", "preference", "loss", "duplicate", "revise"):
            v = getattr(self, name)
            if not (0.0 <= v <= 1.0) or v != v:
                raise ValueError(f"{name} must be a finite probability in [0,1], got {v!r}")
        if self.max_delay < 0:
            raise ValueError("max_delay must be >= 0")

    def attempt_probability(self, success: bool, arm: str) -> float:
        if self.mechanism == "random":
            return self.rate
        if self.mechanism == "dissatisfied":
            return min(1.0, 4.0 * self.rate) if not success else self.rate / 2.0
        if self.mechanism == "positive_only":
            return self.rate if success else 0.0
        return min(1.0, self.rate * self.arm_multipliers.get(arm, 1.0))

    def label(self) -> str:
        faults = []
        if self.loss:
            faults.append(f"loss={self.loss}")
        if self.duplicate:
            faults.append(f"dup={self.duplicate}")
        if self.max_delay:
            faults.append(f"delay<={self.max_delay}")
        if self.revise:
            faults.append(f"revise={self.revise}")
        if self.reorder:
            faults.append("reorder")
        tail = (" " + ",".join(faults)) if faults else ""
        return f"{self.mechanism}@{self.rate:g} p={self.preference:g}{tail}"


@dataclass(frozen=True)
class FeedbackPost:
    """One POST of a rating to the learner (a duplicate is a second post of the same identity)."""

    decision_id: str
    revision: int
    score: float
    due: int
    task_type: str
    arm: str
    log_prompt_length: float
    duplicate: bool


@dataclass
class FeedbackPlan:
    """The rater's intentions for one decision, before delivery faults are applied."""

    attempted: bool
    lost: bool
    posts: list[FeedbackPost]


def plan(cfg: FeedbackConfig, rng: np.random.Generator, *, step: int, decision_id: str, success: bool,
         arm: str, task_type: str, log_prompt_length: float) -> FeedbackPlan:
    """Decide (with ``rng`` only) whether and how this decision's rating is posted."""
    if rng.random() >= cfg.attempt_probability(success, arm):
        return FeedbackPlan(False, False, [])
    if rng.random() < cfg.loss:
        return FeedbackPlan(True, True, [])
    score = 1.0 if success else 0.0
    delay = int(rng.integers(0, cfg.max_delay + 1)) if cfg.max_delay else 0
    posts = [FeedbackPost(decision_id, 0, score, step + delay, task_type, arm, log_prompt_length, False)]
    if rng.random() < cfg.revise:
        # The rater changes their mind later. Under ``reorder`` the revision overtakes the original.
        later = step + delay + 1 + (int(rng.integers(0, cfg.max_delay + 1)) if cfg.max_delay else 0)
        revised = FeedbackPost(decision_id, 1, 1.0 - score, later, task_type, arm, log_prompt_length, False)
        if cfg.reorder:
            posts = [FeedbackPost(revised.decision_id, 1, revised.score, step + delay, task_type, arm,
                                  log_prompt_length, False),
                     FeedbackPost(decision_id, 0, score, later, task_type, arm, log_prompt_length, False)]
        else:
            posts.append(revised)
    if rng.random() < cfg.duplicate:
        first = posts[0]
        posts.append(FeedbackPost(first.decision_id, first.revision, first.score, first.due + 1, task_type,
                                  arm, log_prompt_length, True))
    return FeedbackPlan(True, False, posts)
