"""AQ02 (S1 follow-up): LinTS uses per-decision TARGET REPLACEMENT, not Thompson pseudocounts.

A decision contributes exactly one row (x x^T) to the arm's design matrix however many signals arrive for it: a
late feedback signal and a later revision of that feedback change the decision's TARGET (b), never add a second
row to A. A second decision adds exactly one more row. Drives the real ``ThompsonRegistry`` and store; the learner
is measured, not changed.
"""
from __future__ import annotations

import numpy as np

from policy_service.bandits.store import BanditStore
from policy_service.bandits.thompson_registry import ThompsonRegistry
from policy_service.settings import LearnerSettings

TENANT, TASK, ARM = "tenant", "chat", "cheap"


def _registry(tmp_path, name: str) -> ThompsonRegistry:
    return ThompsonRegistry(BanditStore(str(tmp_path / name)), LearnerSettings(bandit_decay_gamma=1))


def _state(r: ThompsonRegistry) -> tuple[np.ndarray, np.ndarray]:
    sampler = r._lints[r._key(TENANT, TASK, None)]
    return sampler._A[ARM].copy(), sampler._b[ARM].copy()


def _signal(r: ThompsonRegistry, decision: str, kind: str, reward: float, revision: int = 0) -> dict[str, object]:
    return r.update(TENANT, TASK, ARM, reward, log_prompt_length=3.0, decision_id=decision, signal_kind=kind,
                    revision=revision)


def test_feedback_and_its_revision_replace_the_target_and_never_add_a_row(tmp_path) -> None:
    control = _registry(tmp_path, "control.db")
    _signal(control, "d1", "completion", 0.5)
    a_one, b_completion = _state(control)
    row = a_one - np.eye(a_one.shape[0])
    assert np.linalg.matrix_rank(row) == 1                     # one decision = one rank-one contribution

    r = _registry(tmp_path, "revised.db")
    _signal(r, "d1", "completion", 0.5)
    _signal(r, "d1", "feedback", 1.0, revision=0)
    a_fb, b_fb = _state(r)
    assert np.allclose(a_fb, a_one)                            # the feedback added NO second row
    assert not np.allclose(b_fb, b_completion)                 # it moved the decision's target instead

    _signal(r, "d1", "feedback", 0.0, revision=1)
    a_rev, b_rev = _state(r)
    assert np.allclose(a_rev, a_one)                           # the revision added no row either
    assert not np.allclose(b_rev, b_fb)                        # it REPLACED the earlier feedback's target

    _signal(r, "d2", "completion", 0.5)                         # a second decision: exactly one more row
    a_two, _ = _state(r)
    assert np.allclose(a_two - a_rev, row)


def test_a_duplicate_signal_is_not_a_second_contribution(tmp_path) -> None:
    r = _registry(tmp_path, "dup.db")
    _signal(r, "d1", "completion", 0.5)
    once = _state(r)
    ack = _signal(r, "d1", "completion", 0.5)
    twice = _state(r)
    assert np.allclose(once[0], twice[0]) and np.allclose(once[1], twice[1])
    assert ack["accepted"] is True
