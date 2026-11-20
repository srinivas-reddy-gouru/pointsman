"""Frozen-replay evaluation: what a recorded trace can and cannot say.

A production trace records the arm that SERVED and, sometimes, a label for it. It does not contain what
an unselected arm would have answered. Re-running a different policy over the trace and scoring its
choices against labels that only exist for the logged arm is not an estimate of anything; it is the
logged policy's own outcomes relabelled. So this module offers two things only:

- :func:`summarize_observed` - what the logged policy itself achieved on labelled rows, with the labelled
  share stated (unlabelled rows are UNKNOWN, never success or failure);
- :func:`estimate_counterfactual` - inverse propensity scoring, and only when every row carries a
  MARGINAL action probability (the probability the whole policy chose that arm), every row is labelled,
  and the target policy is deterministic over the logged context. Anything else raises
  :class:`UnsupportedCounterfactual` with the reason.

A ``branch_conditional`` propensity - the exploration floor's ``1/n``, which is the probability GIVEN the
floor branch - is not a marginal and is refused, not repaired. The packet's AQ48 concern.
"""
from __future__ import annotations

from collections.abc import Callable
from dataclasses import dataclass

PROPENSITY_KINDS: tuple[str, ...] = ("marginal", "branch_conditional", "deterministic", "unknown")


class UnsupportedCounterfactual(ValueError):
    pass


@dataclass(frozen=True)
class TraceRow:
    decision_id: str
    task_type: str
    arm: str
    label: bool | None
    cost_usd: float | None
    propensity: float | None
    propensity_kind: str

    def __post_init__(self) -> None:
        if self.propensity_kind not in PROPENSITY_KINDS:
            raise ValueError(f"unknown propensity kind {self.propensity_kind!r}")


@dataclass(frozen=True)
class ObservedSummary:
    mode: str
    rows: int
    labelled: int
    labelled_share: float
    labelled_success: float | None
    claim: str


def summarize_observed(trace: list[TraceRow]) -> ObservedSummary:
    labelled = [r for r in trace if r.label is not None]
    success = (sum(1 for r in labelled if r.label) / len(labelled)) if labelled else None
    return ObservedSummary(
        mode="frozen_replay", rows=len(trace), labelled=len(labelled),
        labelled_share=(len(labelled) / len(trace)) if trace else 0.0, labelled_success=success,
        claim="the LOGGED policy's outcomes on labelled rows only; unlabelled rows are unknown; "
              "no statement about any other policy")


def estimate_counterfactual(trace: list[TraceRow], target: Callable[[TraceRow], str]) -> float:
    """IPS value of a deterministic ``target`` policy. Refuses every case its assumptions do not cover."""
    if not trace:
        raise UnsupportedCounterfactual("empty trace")
    total = 0.0
    for row in trace:
        if row.propensity_kind != "marginal":
            raise UnsupportedCounterfactual(
                f"row {row.decision_id}: propensity kind {row.propensity_kind!r} is not a marginal action "
                "probability (a floor-branch 1/n is conditional on the branch); IPS is not supported")
        if row.propensity is None or not (0.0 < row.propensity <= 1.0):
            raise UnsupportedCounterfactual(f"row {row.decision_id}: propensity missing or outside (0,1]")
        if row.label is None:
            raise UnsupportedCounterfactual(
                f"row {row.decision_id}: unlabelled; a missing label is not a failure and cannot be imputed")
        if target(row) == row.arm:
            total += (1.0 if row.label else 0.0) / row.propensity
    return total / len(trace)
