"""The live evaluator's contract with the REAL gateway route (no network code lives here yet).

Live evaluation (S9) measures what the Java gateway actually served, not what a Python re-implementation
of its ranking would have served. This module is the seam that makes the substitution impossible: a live
observation is accepted only when its served model and routing state come from a gateway RESPONSE
(``X-Provider-Model``, ``X-Pointsman-Request-ID`` and, in quality-guarded mode, ``X-Quality-Route``),
and nothing here computes a route.

Running live needs an enabled run permit naming the deployment, corpus, budget and credentials by
reference; :func:`require_permit` refuses everything else before any work.
"""
from __future__ import annotations

import json
from dataclasses import dataclass
from pathlib import Path
from typing import Any

REQUIRED_HEADERS: tuple[str, ...] = ("x-provider-model", "x-pointsman-request-id")
QUALITY_HEADER = "x-quality-route"


class LiveRefused(RuntimeError):
    pass


@dataclass(frozen=True)
class LiveObservation:
    case_id: str
    served_model: str
    request_id: str
    quality_route: str | None
    http_status: int
    label: bool | None
    mode: str = "live"


def from_gateway_response(case_id: str, status: int, headers: dict[str, str], *, quality_mode: bool,
                          label: bool | None) -> LiveObservation:
    """The ONLY constructor for a live observation: everything about the route is read from the response."""
    lower = {k.lower(): v for k, v in headers.items()}
    missing = [h for h in REQUIRED_HEADERS if not lower.get(h)]
    if quality_mode and not lower.get(QUALITY_HEADER):
        missing.append(QUALITY_HEADER)
    if missing:
        raise LiveRefused(f"case {case_id}: gateway response lacks {missing}; a live observation must name the "
                          "model the gateway served, never a model a local simulation would have chosen")
    return LiveObservation(case_id=case_id, served_model=lower["x-provider-model"],
                           request_id=lower["x-pointsman-request-id"], quality_route=lower.get(QUALITY_HEADER),
                           http_status=status, label=label)


def require_permit(path: str | None) -> dict[str, Any]:
    """Refuse unless a real permit enables live evaluation with every limit set."""
    if not path:
        raise LiveRefused("no run permit given; live evaluation is blocked")
    p = Path(path)
    if not p.exists():
        raise LiveRefused(f"run permit {path} does not exist")
    permit: dict[str, Any] = json.loads(p.read_text())
    if permit.get("example_only"):
        raise LiveRefused("the run permit is the disabled example template, not an authorization")
    live = permit.get("live_evaluation") or {}
    if not (live.get("enabled") and live.get("authorized_by_user")):
        raise LiveRefused("live_evaluation is not enabled and authorized in the permit")
    for key in ("max_total_calls_including_retries_and_assessment", "max_total_spend_usd_including_reserved_exposure",
                "max_unknown_exposure_usd", "max_concurrency", "max_wall_minutes"):
        if not live.get(key):
            raise LiveRefused(f"permit limit {key} is unset or zero")
    for key in ("deployment", "candidate_commit", "corpus_sha256", "evaluation_spec_sha256"):
        if not live.get(key):
            raise LiveRefused(f"permit field {key} is unset")
    if live.get("automatic_top_up"):
        raise LiveRefused("automatic top-up is never permitted")
    return permit
