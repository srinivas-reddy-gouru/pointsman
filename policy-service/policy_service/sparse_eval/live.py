"""The live evaluator's contract with the REAL gateway route, and the permit it runs under.

Live evaluation (S9) measures what the Java gateway actually served, not what a Python re-implementation
of its ranking would have served. This module is the seam that makes the substitution impossible: a live
observation is accepted only when its served model and routing state come from a gateway RESPONSE
(``X-Provider-Model``, ``X-Pointsman-Request-ID`` and, in quality-guarded mode, ``X-Quality-Route``),
and nothing here computes a route.

Running live needs an enabled run permit naming the deployment, corpus, budget and credentials by
reference. :func:`validate_permit` is STRICT: an unknown key, a wrong type, a non-finite or negative
number, a missing identity or an enabled deployment action refuses the run before any network activity.
A zero unknown-exposure allowance is a legitimate strict limit (the first uncertain call stops the run),
never a missing value. The module that sends requests imports this one; nothing here sends or routes.
"""
from __future__ import annotations

import hashlib
import json
import re
from dataclasses import dataclass
from decimal import Decimal, InvalidOperation
from pathlib import Path
from typing import Any
from urllib.parse import urlsplit

REQUIRED_HEADERS: tuple[str, ...] = ("x-provider-model", "x-pointsman-request-id")
QUALITY_HEADER = "x-quality-route"

PERMIT_SCHEMA = "pointsman-quality-run-permit-v1"
LIVE_KEYS: frozenset[str] = frozenset({
    "enabled", "authorized_by_user", "deployment", "candidate_commit", "candidate_tree", "corpus_path",
    "corpus_sha256", "corpus_use_authorized", "evaluation_spec_sha256", "approved_models_and_versions",
    "credential_reference_names_only", "billing_owner", "account_id",
    "max_total_calls_including_retries_and_assessment", "max_input_tokens", "max_output_tokens",
    "max_total_spend_usd_including_reserved_exposure", "max_unknown_exposure_usd", "max_concurrency",
    "max_wall_minutes", "external_judge_enabled", "raw_evidence_retention_hours", "automatic_top_up",
    # review 23 F1: the gateway envelope is verified and every attempt settled through an operator READ credential
    "execution_profile", "operator_credential_reference", "evaluation_org_id",
})
EXECUTION_PROFILES: tuple[str, ...] = ("single_attempt_smoke", "multi_attempt")
_UUID = re.compile(r"^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
DEPLOYMENT_ACTIONS: tuple[str, ...] = ("production_canary_enabled", "endurance_enabled", "merge_enabled",
                                       "push_enabled")
_HEX40 = re.compile(r"^[0-9a-f]{40}$")
_HEX64 = re.compile(r"^[0-9a-f]{64}$")
_ENV_NAME = re.compile(r"^[A-Z][A-Z0-9_]{2,63}$")
MAX_CONCURRENCY = 64
LOOPBACK_HOSTS: frozenset[str] = frozenset({"127.0.0.1", "localhost", "::1"})
MAX_WALL_MINUTES = 24 * 60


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


# ── the permit ───────────────────────────────────────────────────────────────────────────────────────────

@dataclass(frozen=True)
class ApprovedModel:
    """One model the gateway may serve during the run, with the per-1k USD rates reservations use."""
    model: str
    version: str
    input_per_1k: Decimal
    output_per_1k: Decimal


@dataclass(frozen=True)
class LivePermit:
    deployment: str
    candidate_commit: str
    candidate_tree: str
    corpus_path: str
    corpus_sha256: str
    evaluation_spec_sha256: str
    models: dict[str, ApprovedModel]
    credential_env: str
    account_id: str
    max_calls: int
    max_input_tokens: int
    max_output_tokens: int
    max_spend_micros: int
    max_unknown_micros: int
    max_concurrency: int
    max_wall_minutes: int
    raw_evidence_retention_hours: int
    execution_profile: str
    operator_env: str
    evaluation_org_id: str


def _reject_constant(name: str) -> Any:
    raise LiveRefused(f"the permit contains the non-finite JSON constant {name}")


def parse_json_strict(text: str) -> Any:
    """JSON without NaN/Infinity (Python's json accepts them by default; a limit must be finite)."""
    return json.loads(text, parse_constant=_reject_constant)


def _int(live: dict[str, Any], key: str, *, low: int, high: int | None = None) -> int:
    v = live.get(key)
    if isinstance(v, bool) or not isinstance(v, int):
        raise LiveRefused(f"permit field {key} must be an integer, was {v!r}")
    if v < low or (high is not None and v > high):
        raise LiveRefused(f"permit field {key}={v} is outside [{low}, {high if high is not None else 'inf'}]")
    return v


def _usd(value: Any, key: str) -> Decimal:
    if isinstance(value, bool) or not isinstance(value, (int, float, str)):
        raise LiveRefused(f"permit field {key} must be a number or decimal string, was {value!r}")
    try:
        d = Decimal(str(value))
    except InvalidOperation as e:
        raise LiveRefused(f"permit field {key}={value!r} is not a decimal") from e
    if not d.is_finite() or d < 0:
        raise LiveRefused(f"permit field {key}={value!r} must be finite and non-negative")
    return d


def usd_to_micros(d: Decimal) -> int:
    """USD to integer micro-USD, rounded UP (a limit or a reservation is never understated)."""
    return int((d * 1_000_000).to_integral_value(rounding="ROUND_CEILING"))


def _str(live: dict[str, Any], key: str, pattern: re.Pattern[str] | None = None) -> str:
    v = live.get(key)
    if not isinstance(v, str) or not v.strip():
        raise LiveRefused(f"permit field {key} is unset")
    if pattern is not None and not pattern.match(v):
        raise LiveRefused(f"permit field {key}={v!r} has the wrong form")
    return v


def _true(live: dict[str, Any], key: str) -> None:
    if live.get(key) is not True:
        raise LiveRefused(f"permit field {key} must be true")


def _false(section: dict[str, Any], key: str, why: str) -> None:
    if section.get(key) is not False:
        raise LiveRefused(f"permit field {key} must be false: {why}")


def validate_permit(permit: Any) -> LivePermit:
    """Every field typed, finite and present; refuses before any network activity."""
    if not isinstance(permit, dict):
        raise LiveRefused("the run permit is not a JSON object")
    if permit.get("example_only"):
        raise LiveRefused("the run permit is the disabled example template, not an authorization")
    live = permit.get("live_evaluation") or {}
    if not isinstance(live, dict) or not (live.get("enabled") is True and live.get("authorized_by_user") is True):
        raise LiveRefused("live_evaluation is not enabled and authorized in the permit")
    if permit.get("schema_version") != PERMIT_SCHEMA:
        raise LiveRefused(f"schema_version must be {PERMIT_SCHEMA}")
    unknown = sorted(set(live) - LIVE_KEYS)
    if unknown:
        raise LiveRefused(f"live_evaluation has unknown fields {unknown}; a misspelt limit is not a limit")
    absent = sorted(LIVE_KEYS - set(live))
    if absent:
        raise LiveRefused(f"live_evaluation lacks fields {absent}")
    actions = permit.get("deployment_actions")
    if not isinstance(actions, dict):
        raise LiveRefused("deployment_actions must be present (every action false)")
    for key in DEPLOYMENT_ACTIONS:
        _false(actions, key, "a live evaluation never enables a deployment action")

    deployment = _str(live, "deployment")
    url = urlsplit(deployment)
    if url.scheme not in ("http", "https") or not url.hostname or url.username or url.password \
            or url.query or url.fragment or url.path not in ("", "/"):
        raise LiveRefused("deployment must be a bare http(s) base URL with no credentials, path or query")
    if url.scheme == "http" and url.hostname not in LOOPBACK_HOSTS:
        raise LiveRefused("deployment must use https unless it is a loopback address: the gateway key is a bearer "
                          "credential and is never sent in cleartext over a network")
    _true(live, "corpus_use_authorized")
    _false(live, "automatic_top_up", "automatic top-up is never permitted")
    _false(live, "external_judge_enabled", "live evaluation has no judge; a judge needs its own contract")
    if live.get("billing_owner") != "operator":
        raise LiveRefused("billing_owner must be operator: evaluation spend is never a tenant charge")

    raw_models = live.get("approved_models_and_versions")
    if not isinstance(raw_models, list) or not raw_models:
        raise LiveRefused("approved_models_and_versions must list at least one model")
    models: dict[str, ApprovedModel] = {}
    for i, m in enumerate(raw_models):
        if not isinstance(m, dict) or set(m) != {"model", "version", "input_per_1k", "output_per_1k"}:
            raise LiveRefused(f"approved model #{i} must have exactly model, version, input_per_1k, output_per_1k")
        name, version = m["model"], m["version"]
        if not isinstance(name, str) or not name or not isinstance(version, str) or not version:
            raise LiveRefused(f"approved model #{i} needs a non-empty model and version")
        if name in models:
            raise LiveRefused(f"approved model {name} is listed twice")
        models[name] = ApprovedModel(name, version, _usd(m["input_per_1k"], f"{name}.input_per_1k"),
                                     _usd(m["output_per_1k"], f"{name}.output_per_1k"))

    creds = live.get("credential_reference_names_only")
    if not isinstance(creds, list) or len(creds) != 1 or not isinstance(creds[0], str) \
            or not _ENV_NAME.match(creds[0]):
        raise LiveRefused("credential_reference_names_only must be exactly one environment variable NAME "
                          "(the gateway virtual key); a key value is never a permit field")

    profile = live.get("execution_profile")
    if profile not in EXECUTION_PROFILES:
        raise LiveRefused(f"execution_profile must be one of {EXECUTION_PROFILES}")
    operator = live.get("operator_credential_reference")
    if not isinstance(operator, str) or not _ENV_NAME.match(operator) or operator == creds[0]:
        raise LiveRefused("operator_credential_reference must be the NAME of an environment variable (user:password of a "
                          "read-only operator, distinct from the tenant key): it verifies the gateway envelope and reads "
                          "each request's recorded attempts")
    spend = _usd(live.get("max_total_spend_usd_including_reserved_exposure"),
                 "max_total_spend_usd_including_reserved_exposure")
    if spend <= 0:
        raise LiveRefused("max_total_spend_usd_including_reserved_exposure must be positive")
    unknown_usd = _usd(live.get("max_unknown_exposure_usd"), "max_unknown_exposure_usd")
    if unknown_usd > spend:
        raise LiveRefused("max_unknown_exposure_usd cannot exceed the total spend limit")

    return LivePermit(
        deployment=deployment.rstrip("/"),
        candidate_commit=_str(live, "candidate_commit", _HEX40),
        candidate_tree=_str(live, "candidate_tree", _HEX40),
        corpus_path=_str(live, "corpus_path"),
        corpus_sha256=_str(live, "corpus_sha256", _HEX64),
        evaluation_spec_sha256=_str(live, "evaluation_spec_sha256", _HEX64),
        models=models,
        credential_env=creds[0],
        account_id=_str(live, "account_id"),
        max_calls=_int(live, "max_total_calls_including_retries_and_assessment", low=1),
        max_input_tokens=_int(live, "max_input_tokens", low=1),
        max_output_tokens=_int(live, "max_output_tokens", low=1),
        max_spend_micros=usd_to_micros(spend),
        max_unknown_micros=usd_to_micros(unknown_usd),
        max_concurrency=_int(live, "max_concurrency", low=1, high=MAX_CONCURRENCY),
        max_wall_minutes=_int(live, "max_wall_minutes", low=1, high=MAX_WALL_MINUTES),
        raw_evidence_retention_hours=_int(live, "raw_evidence_retention_hours", low=0),
        execution_profile=profile,
        operator_env=operator,
        evaluation_org_id=_str(live, "evaluation_org_id", _UUID),
    )


def load_permit(path: str | None) -> tuple[LivePermit, str]:
    """Read, hash and validate a permit file; returns the permit and the sha256 of its exact bytes."""
    if not path:
        raise LiveRefused("no run permit given; live evaluation is blocked")
    p = Path(path)
    if not p.exists():
        raise LiveRefused(f"run permit {path} does not exist")
    raw = p.read_bytes()
    try:
        doc = parse_json_strict(raw.decode("utf-8"))
    except (UnicodeDecodeError, json.JSONDecodeError) as e:
        raise LiveRefused(f"run permit {path} is not valid JSON: {e}") from e
    return validate_permit(doc), hashlib.sha256(raw).hexdigest()


def require_permit(path: str | None) -> dict[str, Any]:
    """Refuse unless a real permit enables live evaluation with every limit set (strict; see validate_permit)."""
    load_permit(path)
    return dict(parse_json_strict(Path(str(path)).read_text()))
