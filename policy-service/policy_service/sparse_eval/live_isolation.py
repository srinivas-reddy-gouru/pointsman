"""Experiment isolation for the live runner (audit A8a, accountable-bandit campaign, 17 Oct 2026).

A learning arm's state lives under sampling keys ``{org}:{task}[|rc=...]|ls=ts2``: the evaluation organization IS the
experiment's learning namespace. Two learning arms in one organization train one posterior, and a stage that starts
where another left off inherits its evidence. Nothing in the routing path can tell; the preflight here can, through the
operator's read of the belief surface for the run's organization, before anything is sent:

- at most ONE learning arm per run (``shared_learning_namespace`` otherwise) - every other arm must be static or pinned;
- the declared initial state must hold: ``fresh`` (no ts2 evidence at all in this organization) or the exact digest of
  a state a previous run recorded (a deliberate, named continuation) - ``learning_state_not_fresh`` /
  ``learning_state_mismatch`` otherwise;
- on a resume, the learner must be the one this run started with: a parameter version, or a count of observed
  decisions, LOWER than the highest this run journalled means the learner came back without its state
  (``learning_state_lost``); the runner re-reads both at every envelope recheck (``isolation_check``) and stops on the
  same condition mid-run;
- which arms learn is DERIVED from the gateway, never taken from the spec alone (``derive_learning``): a routing group
  whose effective strategy is ``bandit`` (either objective: a ``cost`` group falls back to the learner-backed path when
  its cost sampler is unavailable) and a quality arm whose promoted profile declares ``selection: bandit``. The
  declaration must equal the derivation (``undeclared_learning_arm`` / ``declared_learning_arm_does_not_learn``), and
  an arm whose strategy cannot be read refuses (``learning_unverifiable``);
- the belief surface read must be current: the gateway has fetched the learner's parameters, publishes a version, and
  its snapshot is no older than two poll intervals (``learning_state_stale``) - an unfetched or stale snapshot shows
  uniform priors whatever the learner holds, and would pass for fresh.

The record it returns is journalled once, as the run manifest's isolation entry: organization, learning arms, the
initial state digest and its semantics, the parameter version. Production cross-group sharing is not changed: the
production learning scope stays tenant x task x composition x semantics.
"""
from __future__ import annotations

import hashlib
import json
from collections.abc import Mapping, Sequence
from typing import Any

from .live import LiveRefused

INITIAL_FRESH = "fresh"


def learning_view(doc: Any) -> dict[str, dict[str, list[float]]]:
    """The organization's ts2 learning state as the gateway's belief surface publishes it: sampling key -> arm ->
    [alpha, beta]. Legacy (ts1) workloads are frozen and never sampled by a ts2 gateway, so they are not part of it."""
    out: dict[str, dict[str, list[float]]] = {}
    workloads = doc.get("workloads") if isinstance(doc, Mapping) else None
    for w in workloads if isinstance(workloads, list) else []:
        if not isinstance(w, Mapping) or w.get("learning_semantics") != "ts2":
            continue
        arms: dict[str, list[float]] = {}
        for a in w.get("arms") or []:
            if isinstance(a, Mapping) and isinstance(a.get("arm"), str):
                arms[a["arm"]] = [float(a.get("alpha", 1.0)), float(a.get("beta", 1.0))]
        out[str(w.get("sampling_key"))] = arms
    return out


def state_digest(view: Mapping[str, Mapping[str, Sequence[float]]]) -> str:
    canon = json.dumps({k: {a: [round(float(x), 12) for x in v] for a, v in arms.items()} for k, arms in view.items()},
                       sort_keys=True, separators=(",", ":"))
    return hashlib.sha256(canon.encode()).hexdigest()


def is_fresh(view: Mapping[str, Mapping[str, Sequence[float]]]) -> bool:
    """No ts2 evidence at all: every published arm is still at Beta(1, 1)."""
    return all(float(v[0]) + float(v[1]) - 2.0 <= 1e-12 for arms in view.values() for v in arms.values())


def observed_total(doc: Any) -> int:
    """The organization's ts2 observed decisions, summed over its arms: it only grows while one learner keeps its state
    (compaction never lowers it - the count is the arm's, not the history's)."""
    total = 0
    workloads = doc.get("workloads") if isinstance(doc, Mapping) else None
    for w in workloads if isinstance(workloads, list) else []:
        if not isinstance(w, Mapping) or w.get("learning_semantics") != "ts2":
            continue
        for a in w.get("arms") or []:
            n = a.get("observed_decisions") if isinstance(a, Mapping) else None
            if isinstance(n, int) and not isinstance(n, bool):
                total += n
    return total


GROUP_PREFIX = "pointsman.routing.groups."
DEFAULT_STRATEGY = "pointsman.routing.default-strategy"


def derive_learning(arms: Sequence[Any], effective: Any, quality_policy: Any) -> tuple[set[str], list[str]]:
    """Which of the run's arms train the organization's learner namespace, from what the gateway itself reports:
    (learning arm names, arms whose strategy could not be read). ``arms`` carry ``name``, ``model``, ``candidates`` and
    ``quality_mode``; ``effective`` is ``/admin/control/effective``; ``quality_policy`` the promoted policy document
    (None when the run has no quality arm)."""
    routing = effective.get("routing") if isinstance(effective, Mapping) else None
    entries = {e.get("key"): e.get("value") for e in routing if isinstance(e, Mapping)} \
        if isinstance(routing, list) else {}
    groups = {k[len(GROUP_PREFIX):]: v for k, v in entries.items()
              if isinstance(k, str) and k.startswith(GROUP_PREFIX)}
    default = entries.get(DEFAULT_STRATEGY)
    profiles = quality_policy.get("profiles") if isinstance(quality_policy, Mapping) else None
    learning: set[str] = set()
    unverifiable: list[str] = []
    for a in arms:
        if a.quality_mode:
            if not isinstance(profiles, list):
                unverifiable.append(a.name)
                continue
            mine = [p for p in profiles if isinstance(p, Mapping) and p.get("group") == a.model]
            if any(p.get("selection") == "bandit" for p in mine):
                learning.add(a.name)
            continue
        if a.model in groups:
            g = groups[a.model]
            strategy = (g.get("strategy") if isinstance(g, Mapping) else None) or default
        elif len(a.candidates) == 1:
            continue                       # a pinned model: nothing to choose, nothing learned
        else:
            strategy = default
        if not isinstance(strategy, str):
            unverifiable.append(a.name)
        elif strategy == "bandit":
            learning.add(a.name)
    return learning, unverifiable


def check_derived(declared: tuple[str, ...], derived: set[str], unverifiable: list[str]) -> None:
    if unverifiable:
        raise LiveRefused(f"learning_unverifiable: the gateway does not report the strategy of arms {sorted(unverifiable)}"
                          " - whether they learn cannot be verified, so the run's namespace cannot be")
    undeclared = sorted(derived - set(declared))
    if undeclared:
        raise LiveRefused(f"undeclared_learning_arm: arms {undeclared} route through a learning strategy but the spec "
                          "does not declare them; every learning arm needs its own organization")
    static = sorted(set(declared) - derived)
    if static:
        raise LiveRefused(f"declared_learning_arm_does_not_learn: the gateway routes arms {static} with a strategy "
                          "that learns nothing; the experiment would not test what it declares")


def check_current(org: str, doc: Mapping[str, Any]) -> None:
    """The belief surface must reflect the learner: fetched, versioned and no older than two poll intervals."""
    version = doc.get("version")
    age = doc.get("age_seconds")
    poll_ms = doc.get("poll_interval_ms")
    if doc.get("enabled") is not True or doc.get("fetched") is not True or not isinstance(version, int):
        raise LiveRefused(f"learning_state_stale: organization {org}'s belief surface is not a fetched learner snapshot "
                          f"(enabled={doc.get('enabled')}, fetched={doc.get('fetched')}, version={version}); "
                          "an unfetched snapshot reads as uniform priors whatever the learner holds")
    if not isinstance(age, (int, float)) or not isinstance(poll_ms, (int, float)) or poll_ms <= 0 \
            or age > 2 * poll_ms / 1000.0:
        raise LiveRefused(f"learning_state_stale: the gateway's learner snapshot is {age}s old against a poll interval "
                          f"of {poll_ms} ms; it may not show what the learner holds")


def parse(doc: Any, arm_names: set[str]) -> tuple[tuple[str, ...], str]:
    """The spec's ``isolation`` block: ``learning_arms`` (names of the arms that learn) and ``initial_state``."""
    if not isinstance(doc, Mapping) or set(doc) != {"learning_arms", "initial_state"}:
        raise LiveRefused("isolation must be {learning_arms, initial_state}: a live run declares which arms learn and "
                          "the state they start from")
    learning = doc["learning_arms"]
    if not isinstance(learning, list) or any(not isinstance(n, str) for n in learning) or len(set(learning)) != len(learning):
        raise LiveRefused("isolation.learning_arms must list distinct arm names")
    unknown = sorted(set(learning) - arm_names)
    if unknown:
        raise LiveRefused(f"isolation.learning_arms names arms the spec does not have: {unknown}")
    if len(learning) > 1:
        raise LiveRefused(f"shared_learning_namespace: arms {sorted(learning)} would all learn in the evaluation "
                          "organization's one namespace (one posterior per task); run each learning arm in its own "
                          "organization")
    initial = doc["initial_state"]
    if initial != INITIAL_FRESH and (not isinstance(initial, str) or len(initial) != 64
                                     or any(c not in "0123456789abcdef" for c in initial)):
        raise LiveRefused("isolation.initial_state must be \"fresh\" or the sha256 of a recorded learning state")
    return tuple(learning), str(initial)


def high_water(journal: Sequence[Mapping[str, Any]]) -> tuple[int | None, int | None]:
    """The highest parameter version and observed-decision count this run has journalled (start and every recheck)."""
    versions = [r.get("params_version") for r in journal if r.get("type") in ("isolation", "isolation_check")]
    observed = [r.get("observed") for r in journal if r.get("type") in ("isolation", "isolation_check")]
    v = [x for x in versions if isinstance(x, int) and not isinstance(x, bool)]
    o = [x for x in observed if isinstance(x, int) and not isinstance(x, bool)]
    return (max(v) if v else None), (max(o) if o else None)


def check_not_lost(journal: Sequence[Mapping[str, Any]], version: int | None, observed: int) -> str | None:
    """None, or why the learner is not the one this run has been training."""
    top_version, top_observed = high_water(journal)
    if isinstance(top_version, int) and isinstance(version, int) and version < top_version:
        return (f"learning_state_lost: the learner's parameter version went from {top_version} to {version} - it "
                "restarted without the state this run built")
    if isinstance(top_observed, int) and observed < top_observed:
        return (f"learning_state_lost: the organization's observed decisions went from {top_observed} to {observed} - "
                "the learner lost evidence this run produced")
    return None


def preflight(org: str, learning: tuple[str, ...], initial: str, status: int | None, doc: Any,
              journal: Sequence[Mapping[str, Any]]) -> dict[str, Any] | None:
    """Check the run's learning namespace before dispatch; returns the isolation record to journal (None on a resume,
    which re-verifies against the first one instead)."""
    prior = [r for r in journal if r.get("type") == "isolation"]
    readable = status == 200 and isinstance(doc, Mapping)
    if not readable:
        if learning:
            raise LiveRefused(f"learning state of organization {org} unreadable (status {status}): a learning arm's "
                              "starting state must be verified before dispatch")
        return None if prior else {"type": "isolation", "org": org, "learning_arms": [], "initial_state": initial,
                                   "initial_state_digest": None, "fresh": None, "params_version": None,
                                   "semantics": []}
    if learning:
        check_current(org, doc)
    view = learning_view(doc)
    version = doc.get("version") if isinstance(doc.get("version"), int) else None
    observed = observed_total(doc)
    if prior:
        first = prior[0]
        if first.get("org") != org or tuple(first.get("learning_arms") or ()) != learning:
            raise LiveRefused("this run's organization or learning arms changed since it started")
        lost = check_not_lost(journal, version, observed)
        if lost:
            raise LiveRefused(lost)
        return None
    digest = state_digest(view)
    fresh = is_fresh(view)
    if learning:
        if initial == INITIAL_FRESH and not fresh:
            raise LiveRefused(f"learning_state_not_fresh: organization {org} already holds ts2 evidence (state "
                              f"{digest}); a fresh experiment needs an organization nothing has trained, or name this "
                              "state's digest as a deliberate continuation")
        if initial != INITIAL_FRESH and initial != digest:
            raise LiveRefused(f"learning_state_mismatch: organization {org} holds state {digest}, not the declared "
                              f"{initial}")
    semantics = sorted({str(w.get("learning_semantics") or "ts1") for w in doc.get("workloads") or []
                        if isinstance(w, Mapping)})
    return {"type": "isolation", "org": org, "learning_arms": list(learning), "initial_state": initial,
            "initial_state_digest": digest, "fresh": fresh, "params_version": version, "observed": observed,
            "semantics": semantics}
