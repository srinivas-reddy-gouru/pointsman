"""One causally valid online run: decide, serve, observe what the gateway would observe, learn, repeat.

Two sides, kept apart by construction:

- The LEARNER side sees a :class:`~.learners.DecisionView` before deciding, then the served arm's
  operational observation as the gateway's completion reward, and sometimes a rating through the
  feedback mask. Never the served answer's correctness directly, never an unselected arm's row.
- The EVALUATOR side reads the oracle's full table to score what actually happened (true success,
  spend) and what fixed alternatives would have done. Its numbers are never fed back.

A run asked to give the learner the full table is REFUSED (:class:`LeakageRefused`): that is not a
sparse-feedback experiment, and its result must not exist under that name.

Every rating is counted at each stage - attempted, lost before delivery, posted, duplicate post,
acknowledged, applied, not applied (stale revision), conflict - and the stages must reconcile. A post is
not an application, and a duplicate's ack repeats ``applied: true`` without applying anything.
"""
from __future__ import annotations

import math
import shutil
import tempfile
from dataclasses import asdict, dataclass, field
from pathlib import Path
from typing import Any

import numpy as np

from ..bandits.store import BanditStore
from ..bandits.thompson_registry import ThompsonRegistry
from ..settings import LearnerSettings
from . import feedback as fb
from .learners import DecisionView, LinTSPolicy, RegistryLearner, ThompsonPolicy
from .reward import completion_reward, late_rating_weight
from .world import WORLDS, Oracle, WorldSpec

MODES: tuple[str, ...] = ("synthetic", "frozen_replay", "live")
LEARNER_VIEWS: tuple[str, ...] = ("masked", "full_table")


class LeakageRefused(RuntimeError):
    """A run configured so the learner could see hidden outcomes. Not a sparse-feedback experiment."""


class LiveModeRefused(RuntimeError):
    """The synthetic runner cannot produce live evidence; live mode needs the gateway and a permit."""


@dataclass(frozen=True)
class RunConfig:
    world: str
    learner: str
    feedback: fb.FeedbackConfig
    seed: int
    decisions: int = 3000
    params_refresh: int = 50
    exploration_floor: float = 0.05
    lints_v: float = 0.5
    tenant: str = "sim"
    change_world_at: int | None = None
    change_world_to: str | None = None
    mode: str = "synthetic"
    learner_view: str = "masked"


@dataclass
class Receipts:
    decisions: int = 0
    completion_posts: int = 0
    completion_applied: int = 0
    feedback_attempted: int = 0
    feedback_lost: int = 0
    feedback_posts: int = 0
    feedback_duplicate_posts: int = 0
    feedback_duplicate_acks_saying_applied: int = 0
    feedback_revision_posts: int = 0
    feedback_acknowledged: int = 0
    feedback_applied: int = 0
    feedback_not_applied: int = 0
    feedback_conflicts: int = 0
    decisions_with_applied_feedback: int = 0
    applied_feedback_weight: float = 0.0
    applied_completion_weight: float = 0.0

    def reconcile(self) -> list[str]:
        """Every identity the stages must satisfy. Empty means reconciled."""
        problems = []
        if self.feedback_posts != (self.feedback_acknowledged + self.feedback_conflicts):
            problems.append("posts != acknowledged + conflicts")
        if self.feedback_acknowledged != (self.feedback_applied + self.feedback_not_applied
                                          + self.feedback_duplicate_posts):
            problems.append("acknowledged != applied + not_applied + duplicate")
        if self.decisions_with_applied_feedback > self.feedback_attempted - self.feedback_lost:
            problems.append("more decisions applied than ratings delivered")
        if self.completion_posts != self.decisions:
            problems.append("a decision without exactly one completion post")
        return problems


@dataclass
class RunResult:
    config: dict[str, Any]
    receipts: dict[str, Any]
    reconcile_problems: list[str]
    applied_feedback_fraction: float
    quality_mass_share: float
    selection: dict[str, dict[str, int]]
    true_success: dict[str, float]
    late_window_success: dict[str, float]
    late_window_selection: dict[str, dict[str, int]]
    spend_usd: float
    cost_per_success_usd: float | None
    fixed_arm_baselines: dict[str, dict[str, float]]
    posterior_summary: dict[str, Any]
    branches: dict[str, int]
    rating_coverage: dict[str, dict[str, dict[str, float]]] = field(default_factory=dict)
    mode: str = "synthetic"
    qualification: str = "not_applicable_synthetic"
    notes: list[str] = field(default_factory=list)


def _world(cfg: RunConfig) -> WorldSpec:
    if cfg.world not in WORLDS:
        raise ValueError(f"unknown world {cfg.world!r}")
    return WORLDS[cfg.world]


def run(cfg: RunConfig) -> RunResult:
    if cfg.mode == "live":
        raise LiveModeRefused("the synthetic runner never produces live evidence; live evaluation measures the "
                              "real gateway route and requires an enabled run permit")
    if cfg.mode != "synthetic":
        raise ValueError(f"run() executes synthetic experiments only; mode {cfg.mode!r} has its own entry point")
    if cfg.learner_view != "masked":
        raise LeakageRefused(f"learner_view={cfg.learner_view!r}: a learner offered the complete hidden outcome table "
                             "is not an online sparse-feedback experiment; only the evaluator may read it")
    world = _world(cfg)
    oracle = Oracle(world, cfg.decisions, cfg.seed)
    second = None
    if cfg.change_world_at is not None:
        if cfg.change_world_to is None or cfg.change_world_to not in WORLDS:
            raise ValueError("change_world_to must name a world when change_world_at is set")
        second = Oracle(WORLDS[cfg.change_world_to], cfg.decisions, cfg.seed)

    workdir = Path(tempfile.mkdtemp(prefix="sparse-eval-"))
    try:
        # The preregistered S1 spec says "change-point off" (spec.v1.json): pinned here, so the shipped default turning
        # on (15 Oct 2026) does not silently change what the registered matrix measures.
        registry = ThompsonRegistry(BanditStore(str(workdir / "learner.db")),
                                    LearnerSettings(bandit_changepoint_enabled=False))
        learner = RegistryLearner(registry, cfg.tenant)
        policy: ThompsonPolicy | LinTSPolicy
        if cfg.learner == "thompson":
            policy = ThompsonPolicy(cfg.tenant, cfg.exploration_floor)
        elif cfg.learner == "lints":
            policy = LinTSPolicy(cfg.tenant, cfg.lints_v)
        else:
            raise ValueError(f"unknown learner {cfg.learner!r}")
        return _loop(cfg, world, oracle, second, learner, policy, registry)
    finally:
        shutil.rmtree(workdir, ignore_errors=True)


def _loop(cfg: RunConfig, world: WorldSpec, oracle: Oracle, second: Oracle | None, learner: RegistryLearner,
          policy: ThompsonPolicy | LinTSPolicy, registry: ThompsonRegistry) -> RunResult:
    rng_select = np.random.default_rng([cfg.seed, 1])
    rng_feedback = np.random.default_rng([cfg.seed, 2])
    weight = late_rating_weight(cfg.feedback.preference)
    candidates = world.arm_names
    receipts = Receipts()
    pending: list[fb.FeedbackPost] = []
    applied_decisions: set[str] = set()
    final_rating: dict[str, tuple[str, str, float, int]] = {}
    selection: dict[str, dict[str, int]] = {}
    late_selection: dict[str, dict[str, int]] = {}
    served_ok: dict[str, list[int]] = {}
    late_ok: dict[str, list[int]] = {}
    branches: dict[str, int] = {}
    spend = 0.0
    late_from = max(0, cfg.decisions - 1000)
    params: dict[str, Any] = {}

    def deliver(post: fb.FeedbackPost) -> None:
        receipts.feedback_posts += 1
        if post.duplicate:
            receipts.feedback_duplicate_posts += 1
        if post.revision > 0:
            receipts.feedback_revision_posts += 1
        ack = learner.observe(task_type=post.task_type, arm=post.arm, reward=post.score, weight=weight,
                              decision_id=post.decision_id, signal_kind="feedback", revision=post.revision,
                              log_prompt_length=post.log_prompt_length, provenance="posterior")
        if ack.conflict:
            receipts.feedback_conflicts += 1
            return
        receipts.feedback_acknowledged += 1
        if post.duplicate:
            if ack.applied:
                receipts.feedback_duplicate_acks_saying_applied += 1
            return
        if ack.applied:
            receipts.feedback_applied += 1
            receipts.applied_feedback_weight += weight
            applied_decisions.add(post.decision_id)
            previous = final_rating.get(post.decision_id)
            if previous is None or post.revision >= previous[3]:
                final_rating[post.decision_id] = (post.task_type, post.arm, post.score, post.revision)
        else:
            receipts.feedback_not_applied += 1

    for i in range(cfg.decisions):
        if i % cfg.params_refresh == 0:
            params = learner.params()
        source = second if (second is not None and cfg.change_world_at is not None
                            and i >= cfg.change_world_at) else oracle
        inst = source.instance(i)
        log_len = math.log(max(1, inst.prompt_tokens))
        choice = policy.select(params, DecisionView(inst.task_type, log_len), candidates, rng_select)
        branches[choice.branch] = branches.get(choice.branch, 0) + 1
        served = source.outcome(i, choice.arm)
        decision_id = f"d{i}"
        # What the gateway observes about the served call: latency, tokens, cost, and the candidate set's
        # hypothetical costs at THIS call's token counts. Correctness is not among them.
        candidate_costs = [source.world.arm(a).price(served.prompt_tokens, served.completion_tokens)
                           for a in candidates]
        reward = completion_reward(served.latency_ms, served.prompt_tokens, served.completion_tokens,
                                   served.finish_reason, served.cost_usd, candidate_costs)
        ack = learner.observe(task_type=inst.task_type, arm=choice.arm, reward=reward, weight=1.0,
                              decision_id=decision_id, signal_kind="completion", revision=0,
                              log_prompt_length=log_len,
                              provenance="posterior" if choice.branch == "posterior" else choice.branch)
        receipts.decisions += 1
        receipts.completion_posts += 1
        if ack.applied:
            receipts.completion_applied += 1
            receipts.applied_completion_weight += 1.0

        # ── evaluator side (the hidden truth of what was served) ──
        spend += served.cost_usd
        selection.setdefault(inst.task_type, {}).setdefault(choice.arm, 0)
        selection[inst.task_type][choice.arm] += 1
        served_ok.setdefault(inst.task_type, []).append(1 if served.success else 0)
        if i >= late_from:
            late_selection.setdefault(inst.task_type, {}).setdefault(choice.arm, 0)
            late_selection[inst.task_type][choice.arm] += 1
            late_ok.setdefault(inst.task_type, []).append(1 if served.success else 0)

        # ── the rater ──
        planned = fb.plan(cfg.feedback, rng_feedback, step=i, decision_id=decision_id, success=served.success,
                          arm=choice.arm, task_type=inst.task_type, log_prompt_length=log_len)
        if planned.attempted:
            receipts.feedback_attempted += 1
        if planned.lost:
            receipts.feedback_lost += 1
        pending.extend(planned.posts)
        if pending:
            pending.sort(key=lambda p: p.due)
            while pending and pending[0].due <= i:
                deliver(pending.pop(0))
    for post in sorted(pending, key=lambda p: p.due):
        deliver(post)
    receipts.decisions_with_applied_feedback = len(applied_decisions)

    total_weight = receipts.applied_feedback_weight + receipts.applied_completion_weight
    successes = sum(sum(v) for v in served_ok.values())
    return RunResult(
        config=_config_dict(cfg),
        receipts=asdict(receipts),
        reconcile_problems=receipts.reconcile(),
        applied_feedback_fraction=receipts.decisions_with_applied_feedback / max(1, receipts.decisions),
        quality_mass_share=(receipts.applied_feedback_weight / total_weight) if total_weight else 0.0,
        selection=selection,
        true_success={**{t: float(np.mean(v)) for t, v in served_ok.items()},
                      "all": successes / max(1, receipts.decisions)},
        late_window_success={**{t: float(np.mean(v)) for t, v in late_ok.items()},
                             "all": float(np.mean([x for v in late_ok.values() for x in v])) if late_ok else 0.0},
        late_window_selection=late_selection,
        spend_usd=spend,
        cost_per_success_usd=(spend / successes) if successes else None,
        fixed_arm_baselines=_fixed_baselines(oracle, second, cfg),
        posterior_summary=_posterior_summary(registry.parameters_doc(), cfg.tenant),
        branches=branches,
        rating_coverage=_coverage(final_rating, selection),
    )


def _coverage(final_rating: dict[str, tuple[str, str, float, int]],
              selection: dict[str, dict[str, int]]) -> dict[str, dict[str, dict[str, float]]]:
    """Applied ratings per task and arm, and the share positive AMONG THE RATED.

    The positive share is what a naive dashboard would display. It is labelled ``representative: 0``
    (false) always: voluntary ratings are self-selected, so their mean is not the population's success
    rate, whatever the mechanism. Coverage (rated / selected) is reported beside it per cell.
    """
    out: dict[str, dict[str, dict[str, float]]] = {}
    for task_type, arm, score, _ in final_rating.values():
        cell = out.setdefault(task_type, {}).setdefault(arm, {"rated": 0.0, "positive": 0.0})
        cell["rated"] += 1
        cell["positive"] += score
    for task_type, arms in out.items():
        for arm, cell in arms.items():
            selected = selection.get(task_type, {}).get(arm, 0)
            cell["coverage"] = cell["rated"] / selected if selected else 0.0
            cell["rated_positive_share"] = cell["positive"] / cell["rated"] if cell["rated"] else 0.0
            cell["representative"] = 0.0
    return out


def _config_dict(cfg: RunConfig) -> dict[str, Any]:
    d = asdict(cfg)
    d["feedback_label"] = cfg.feedback.label()
    return d


def _fixed_baselines(oracle: Oracle, second: Oracle | None, cfg: RunConfig) -> dict[str, dict[str, float]]:
    """Evaluator-only counterfactuals: what always serving one arm would have achieved on THIS table."""
    out: dict[str, dict[str, float]] = {}
    for arm in oracle.world.arm_names:
        ok = 0
        cost = 0.0
        for i in range(cfg.decisions):
            src = second if (second is not None and cfg.change_world_at is not None
                             and i >= cfg.change_world_at) else oracle
            o = src.outcome(i, arm)
            ok += 1 if o.success else 0
            cost += o.cost_usd
        out[arm] = {"success": ok / cfg.decisions, "spend_usd": cost}
    return out


def _posterior_summary(doc: dict[str, Any], tenant: str) -> dict[str, Any]:
    summary: dict[str, Any] = {}
    for key, state in doc.get("keys", {}).items():
        if not key.startswith(f"{tenant}:"):
            continue
        summary[key] = {arm: {"mean": s["alpha"] / (s["alpha"] + s["beta"]), "mass": s["alpha"] + s["beta"]}
                        for arm, s in state["arms"].items()}
    return summary
