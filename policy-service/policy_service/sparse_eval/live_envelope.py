"""The gateway execution envelope and per-attempt settlement evidence (review 23, F1).

Two facts a tenant-visible response cannot establish, read instead through an OPERATOR read credential (GET only):

1. The ENVELOPE, verified before the first dispatch and re-verified during and after the run. A change invalidates
   the run. It records the fallback ceiling (``pointsman.fallback.max-attempts``, from ``/admin/control/effective``),
   whether the Jev classifier, quality cascade and operator-funded auxiliary account are on (``/admin/control/effective``,
   ``/admin/quality/status``, ``/admin/quality/auxiliary``). Auxiliary judge, alternative-answer and cascade calls can
   only be paid through the auxiliary account, so a disabled account proves none of them can spend; an enabled one is
   REFUSED here (auxiliary accounting is not part of this evaluator's contract). Provider/SDK retries need no
   setting: every physical send - ladder rungs, every deployment of a model, every Resilience4j try - is its own
   ``provider_dispatches`` row, which is what settlement reads.

2. Per-ATTEMPT evidence: ``GET /admin/observe/requests/{id}/dispatches`` for the request the gateway served. The
   response header ``X-Attempted-Models`` is a set of distinct model NAMES (several deployments of one model appear
   once), so it is never used to count or release attempts. The rows exist only with the gateway's durable usage
   journal on; no rows, a truncated page walk or rows still UNKNOWN after the bounded wait keep the WHOLE reservation
   as unknown exposure and stop the run.

Detection is after the fact: an unexpected model in an attempt is discovered once the gateway has answered, so it can
STOP further calls and invalidate the claimed bound, but cannot un-send that call or price an unknown model.
"""
from __future__ import annotations

import base64
import hashlib
import json
import time
from collections.abc import Callable
from dataclasses import dataclass
from typing import Any

PROFILES: tuple[str, ...] = ("single_attempt_smoke", "multi_attempt")
SENT_OUTCOMES: frozenset[str] = frozenset({"OBSERVED", "ESTIMATED", "ERROR_RESPONSE", "UNKNOWN"})
PRICED_OUTCOMES: frozenset[str] = frozenset({"OBSERVED", "ESTIMATED"})
MAX_EVIDENCE_PAGES = 20


class EnvelopeRefused(RuntimeError):
    pass


Getter = Callable[[str], "tuple[int | None, Any]"]


def basic_auth(user_colon_password: str) -> str:
    return "Basic " + base64.b64encode(user_colon_password.encode()).decode()


@dataclass(frozen=True)
class Envelope:
    values: dict[str, Any]
    digest: str


def collect(get: Getter) -> Envelope:
    """Read the effective envelope. Any unreadable source refuses: an unverifiable envelope never dispatches."""
    values: dict[str, Any] = {}
    st, eff = get("/admin/control/effective")
    if st != 200 or not isinstance(eff, dict):
        raise EnvelopeRefused(f"/admin/control/effective unreadable (status {st})")
    # EffectiveConfig: sections routing / guardrails / budgets / cache, each a list of {key, value, source, ...}
    by_key = {e.get("key"): e.get("value") for section in eff.values() if isinstance(section, list)
              for e in section if isinstance(e, dict)}
    # guardrail switches are recorded (a change invalidates the run) but not gated: they are not generation spend
    keys = sorted(k for k in by_key if isinstance(k, str))
    values["guardrails"] = {k: by_key[k] for k in keys if k.endswith(".enabled") and "guardrail" in k}
    for key in ("pointsman.fallback.max-attempts", "pointsman.jev.enabled"):
        if key not in by_key:
            raise EnvelopeRefused(f"/admin/control/effective does not report {key}")
        values[key] = by_key[key]
    st, quality = get("/admin/quality/status")
    if st != 200 or not isinstance(quality, dict) or "enabled" not in quality:
        raise EnvelopeRefused(f"/admin/quality/status unreadable (status {st})")
    values["quality.enabled"] = quality.get("enabled")
    values["quality.cascade.enabled"] = (quality.get("cascade") or {}).get("enabled")
    values["quality.policy_version"] = quality.get("policy_version")
    # review 36: a policy that EXPIRES during the run changes the digest, so the run stops rather than validating evidence
    # that lapsed half-way
    values["quality.policy_expired"] = quality.get("policy_expired")
    st, aux = get("/admin/quality/auxiliary")
    if st != 200 or not isinstance(aux, dict) or "enabled" not in aux:
        raise EnvelopeRefused(f"/admin/quality/auxiliary unreadable (status {st})")
    values["quality.aux.enabled"] = aux.get("enabled")
    canon = json.dumps(values, sort_keys=True, separators=(",", ":"))
    return Envelope(values, hashlib.sha256(canon.encode()).hexdigest())


def registry_identity(rows: Any, models: set[str]) -> tuple[str | None, str | None]:
    """(canonical JSON, sha256) of the registry rows (``GET /admin/registry/models``) of exactly ``models``, or (None,
    None) when a model is missing or the rows are unreadable. The operator freezes this digest just BEFORE registering a
    calibration epoch; the runner compares its own first read against it, and every later read against the first.
    It covers every field the admin API returns for those rows (``updated_at`` included); it cannot see provider-side
    model changes, credentials or configuration outside these rows."""
    if not isinstance(rows, list):
        return None, None
    mine = sorted((r for r in rows if isinstance(r, dict) and r.get("model_id") in models),
                  key=lambda r: (str(r.get("model_id")), str(r.get("id"))))
    if {r.get("model_id") for r in mine} != models or len(mine) != len(models):
        return None, None
    canon = json.dumps(mine, sort_keys=True, separators=(",", ":"))
    return canon, hashlib.sha256(canon.encode()).hexdigest()


def check(env: Envelope, profile: str, max_upstream_attempts: int, *, quality_arms: bool = False) -> list[str]:
    """Problems that refuse the run under this profile (empty = the envelope supports it). ``quality_arms``: the spec
    runs a quality-guarded arm, which is only evaluable against an enabled feature with an active, unexpired policy."""
    if profile not in PROFILES:
        return [f"execution_profile must be one of {PROFILES}"]
    v = env.values
    problems = []
    ceiling = v.get("pointsman.fallback.max-attempts")
    if isinstance(ceiling, bool) or not isinstance(ceiling, int) or ceiling < 1:
        problems.append(f"fallback ceiling unreadable: {ceiling!r}")
    elif profile == "single_attempt_smoke" and (ceiling != 1 or max_upstream_attempts != 1):
        problems.append(f"single_attempt_smoke needs fallback.max-attempts 1 and max_upstream_attempts 1 "
                        f"(gateway {ceiling}, spec {max_upstream_attempts})")
    elif ceiling > max_upstream_attempts:
        problems.append(f"the gateway may make {ceiling} attempts but only {max_upstream_attempts} are reserved")
    if v.get("pointsman.jev.enabled") is not False:
        problems.append("the Jev classifier is not verified OFF (its calls are outside this evaluator's accounting)")
    if v.get("quality.cascade.enabled") is not False:
        problems.append("the quality cascade is not verified OFF (escalations are operator-funded auxiliary spend)")
    if quality_arms and not (v.get("quality.enabled") is True and v.get("quality.policy_version") is not None
                             and v.get("quality.policy_expired") is False):
        problems.append("a quality-guarded arm needs quality enabled with an active, unexpired promoted policy "
                        f"(enabled {v.get('quality.enabled')!r}, policy {v.get('quality.policy_version')!r}, expired "
                        f"{v.get('quality.policy_expired')!r})")
    if v.get("quality.aux.enabled") is not False:
        problems.append("the auxiliary account is not verified OFF: judge / alternative / cascade spend is unsupported "
                        "by this evaluator and is refused rather than left unaccounted")
    return problems


@dataclass(frozen=True)
class AttemptRow:
    sequence: int
    model: str
    outcome: str
    finished: bool = True    # finished_at present. UNKNOWN is also a TERMINAL outcome (sent, result unknown)


def find_attempts(get: Getter, org: str, request_id: str, t_from: str, t_to: str,
                  wait_s: float, sleep: Callable[[float], None] = time.sleep) -> list[AttemptRow] | None:
    """The physical attempts the gateway recorded for request_id, or None when they cannot be fully established.

    Waits (bounded) for the asynchronously written usage row and for every attempt to FINISH (``finished_at``).
    A finished UNKNOWN attempt is terminal - sent, result unknown - and stays unknown exposure; it is never waited
    on. An attempt still unfinished when the wait ends is evidence the record is incomplete: None. A page walk longer
    than MAX_EVIDENCE_PAGES is truncated evidence and also None.
    """
    end = time.monotonic() + wait_s
    while True:
        usage_id = _usage_id(get, org, request_id, t_from, t_to)
        rows = None if usage_id is None else _dispatches(get, usage_id)
        complete = rows is not None and rows and all(r.finished for r in rows)
        if complete:
            return rows
        if time.monotonic() >= end:
            return None                                 # no rows yet, or an attempt never finished: incomplete
        sleep(0.5)


def _usage_id(get: Getter, org: str, request_id: str, t_from: str, t_to: str) -> int | None:
    for page in range(MAX_EVIDENCE_PAGES):
        st, doc = get(f"/admin/observe/requests?org={org}&from={t_from}&to={t_to}&page={page}&size=200")
        if st != 200 or not isinstance(doc, dict):
            return None
        for item in doc.get("items") or []:
            if isinstance(item, dict) and str(item.get("request_id")) == request_id:
                return int(item["id"])
        if page + 1 >= int(doc.get("total_pages") or 0):
            return None
    return None


def _dispatches(get: Getter, usage_id: int) -> list[AttemptRow] | None:
    rows: list[AttemptRow] = []
    for page in range(MAX_EVIDENCE_PAGES):
        st, doc = get(f"/admin/observe/requests/{usage_id}/dispatches?page={page}&size=100")
        if st != 200 or not isinstance(doc, dict) or doc.get("correlation_available") is False:
            return None
        for it in doc.get("items") or []:
            rows.append(AttemptRow(int(it.get("sequence", 0)), str(it.get("model")), str(it.get("outcome")),
                                   finished=it.get("finished_at") is not None))
        if not doc.get("has_next"):
            return rows
    return None                                         # more pages than the bound: truncated, never "complete"


def settle(rows: list[AttemptRow] | None, served_model: str | None, served_exact: int | None, reserved: int,
           max_attempts: int, candidates: tuple[str, ...],
           header_models: tuple[str, ...] = ()) -> tuple[int | None, int, str | None]:
    """(actual, unknown, stop) for one gateway request, from its recorded physical attempts.

    The serving attempt is priced from the response's exact usage (when the caller has it); every other SENT
    attempt keeps the per-attempt bound as unknown exposure; NOT_SENT costs nothing. Missing evidence keeps the WHOLE
    reservation. More sent attempts than reserved, or an attempt on a model outside the arm, stops the run.
    """
    if rows is None:
        return None, reserved, "attempt_evidence_missing"
    if set(header_models) - {r.model for r in rows}:
        # the response names a model the recorded attempts do not contain: the record is incomplete
        return None, reserved, "attempt_evidence_missing"
    per = reserved // max_attempts
    stop: str | None = None
    if any(r.model not in candidates for r in rows):
        stop = "unapproved_attempted_model"
    sent = [r for r in rows if r.outcome != "NOT_SENT"]
    if any(r.outcome not in SENT_OUTCOMES | {"NOT_SENT"} for r in rows):
        return None, reserved, "attempt_evidence_unrecognised"
    if len(sent) > max_attempts:
        stop = stop or "attempts_exceed_reservation"
    serving = None
    if served_model is not None and served_exact is not None:
        priced = [r for r in sent if r.model == served_model and r.outcome in PRICED_OUTCOMES]
        if priced:
            serving = max(priced, key=lambda r: r.sequence)
    actual = served_exact if serving is not None else None
    unknown = per * sum(1 for r in sent if r is not serving)
    if served_exact is not None and serving is None and sent:
        stop = stop or "attempt_evidence_inconsistent"   # the answer's usage matches no recorded serving attempt
    return actual, unknown, stop
