"""Experiment isolation for the live runner (audit A8a, accountable-bandit campaign, 17 Oct 2026).

A learning arm's state lives under sampling keys ``{org}:{task}[|rc=...]|ls=ts2``: the evaluation organization IS the
experiment's learning namespace. Two learning arms in one organization train one posterior, and a stage that starts
where another left off inherits its evidence. Nothing in the routing path can tell; the preflight here can, through the
operator's read of the belief surface for the run's organization, before anything is sent:

- at most ONE learning arm per run (``shared_learning_namespace`` otherwise) - every other arm must be static or pinned;
- the declared initial state must hold: ``fresh`` (no ts2 evidence at all in this organization) or the exact digest of
  a state a previous run recorded (a deliberate, named continuation) - ``learning_state_not_fresh`` /
  ``learning_state_mismatch`` otherwise;
- on a resume, the learner must be the one this run started with: a parameter version LOWER than the one journalled
  at the start means the learner came back without its state (``learning_state_lost``).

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
    view = learning_view(doc)
    version = doc.get("version") if isinstance(doc.get("version"), int) else None
    if prior:
        first = prior[0]
        if first.get("org") != org or tuple(first.get("learning_arms") or ()) != learning:
            raise LiveRefused("this run's organization or learning arms changed since it started")
        before = first.get("params_version")
        if isinstance(before, int) and isinstance(version, int) and version < before:
            raise LiveRefused(f"learning_state_lost: the learner's parameter version went from {before} to {version} - "
                              "it restarted without the state this run started with")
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
            "initial_state_digest": digest, "fresh": fresh, "params_version": version, "semantics": semantics}
