"""The live evaluation spec, the corpus, the grader and the per-attempt cost reservation - no transport here.

The spec (``pointsman.live-eval-spec/v1``) fixes everything a live run's numbers depend on: the stage
(``smoke`` -> ``pilot`` -> ``held_out``), which corpus splits it reads, the arms (each one a request shape
sent to the REAL gateway, never a Python ranking), the feedback mode the learner sees, and the per-request
limits. Its sha256 must equal the permit's ``evaluation_spec_sha256``; the corpus is read from the permit's
``corpus_path`` and its sha256 must equal ``corpus_sha256``.

Separation rules enforced here:

- ``held_out`` is read ONLY by a ``held_out`` stage, and only with ``frozen: true``; a smoke or pilot that
  names it is refused (no peeking at the final set while tuning).
- Feedback is derived only for cases in ``training_splits`` (never ``held_out``): quality is measured on
  every evaluated case, but held-out labels never reach the learner.
- A ``json_format`` grader is FORMAT-ONLY and keeps that name in every report; it is never counted as a
  quality success. Only reference graders (``exact``, ``contains``, ``regex``) measure answer quality.

The reservation is the gateway's auxiliary cost rule applied per attempt: UTF-8 bytes of every billed
field plus framing, the output cap, at the HIGHEST approved price among the arm's possible served models,
times the upstream attempts one gateway request may make. It is a conditional conservative estimate under
a byte-level-tokenizer assumption, not a provider-invoice guarantee; observed usage above it is an overrun
that stops the run.
"""
from __future__ import annotations

import hashlib
import json
import re
from dataclasses import dataclass
from decimal import Decimal
from pathlib import Path
from typing import Any

from .live import LivePermit, LiveRefused, parse_json_strict, usd_to_micros

SPEC_SCHEMA = "pointsman.live-eval-spec/v1"
# calibration (7 Oct 2026, review 36): the split that produces quality-guarded routing's evaluated policy - labelled
# per candidate model, pinned, never trained on and never reported as held-out success. dev trains, calibration
# qualifies, held_out validates; each stage reads exactly its own split.
STAGES: tuple[str, ...] = ("smoke", "pilot", "calibration", "held_out")
SPLITS: tuple[str, ...] = ("dev", "calibration", "held_out")
FEEDBACK_MODES: tuple[str, ...] = ("none", "sparse_random", "biased")
ARM_HEADERS: frozenset[str] = frozenset({"X-Task-Type", "X-Route-Preference", "X-Routing-Mode"})
REFERENCE_GRADERS: frozenset[str] = frozenset({"exact", "contains", "regex"})
FORMAT_GRADERS: frozenset[str] = frozenset({"json_format"})
TEXT_ROLES: frozenset[str] = frozenset({"system", "user", "assistant"})
MAX_RESPONSE_BYTES = 16 * 1024 * 1024
MAX_RETRIES = 3
MAX_UPSTREAM_ATTEMPTS = 8


@dataclass(frozen=True)
class Arm:
    name: str
    model: str
    headers: dict[str, str]
    quality_mode: bool
    candidates: tuple[str, ...]


@dataclass(frozen=True)
class FeedbackSpec:
    mode: str
    rate: float
    satisfied_rate: float
    dissatisfied_rate: float
    seed: int
    training_splits: tuple[str, ...]


@dataclass(frozen=True)
class RequestSpec:
    max_tokens: int
    timeout_seconds: float
    max_response_bytes: int
    max_retries: int
    retry_statuses: tuple[int, ...]
    zero_exposure_statuses: tuple[int, ...]
    max_upstream_attempts: int
    concurrency: int


@dataclass(frozen=True)
class LiveSpec:
    stage: str
    frozen: bool
    splits: tuple[str, ...]
    case_limit: int | None
    arms: tuple[Arm, ...]
    feedback: FeedbackSpec
    request: RequestSpec
    per_message: int
    per_request: int
    calibration_epoch: dict[str, str] | None = None
    # campaign 61: the dispatch order. "arm_major" (the default, unchanged) sends every case of one arm before the
    # next arm; "interleaved" sends case by case with a SEEDED per-case permutation of the arms, so provider drift over
    # time is not confounded with an arm. The order's hash is journalled.
    order_mode: str = "arm_major"
    order_seed: int = 0
    # A8a (17 Oct 2026): the experiment's learning namespace - which arm (at most one) learns in the evaluation
    # organization, and the state it must start from ("fresh" or a recorded digest); checked before dispatch
    learning_arms: tuple[str, ...] = ()
    initial_state: str = "fresh"
    # campaign 61: the development grader audit needs the answer TEXT of a pilot on dev, which the runner otherwise
    # never writes. Allowed ONLY for stage "pilot" reading exactly the dev split; written to a separate restricted file
    # (answers.jsonl in the run directory), never to the journal. Calibration and held-out can never capture.
    capture_answers: bool = False


@dataclass(frozen=True)
class Grader:
    kind: str
    value: str | None

    @property
    def measures_quality(self) -> bool:
        return self.kind in REFERENCE_GRADERS


@dataclass(frozen=True)
class Case:
    id: str
    split: str
    stratum: str
    messages: tuple[tuple[str, str], ...]
    grader: Grader


def _exact_keys(obj: Any, where: str, required: set[str], optional: frozenset[str] = frozenset()) -> dict[str, Any]:
    if not isinstance(obj, dict):
        raise LiveRefused(f"{where} must be an object")
    keys = set(obj)
    if not required <= keys or not keys <= (required | optional):
        raise LiveRefused(f"{where} must have keys {sorted(required)} (+ optional {sorted(optional)}), "
                          f"had {sorted(keys)}")
    return obj


def _int(v: Any, where: str, low: int, high: int) -> int:
    if isinstance(v, bool) or not isinstance(v, int) or not low <= v <= high:
        raise LiveRefused(f"{where} must be an integer in [{low}, {high}], was {v!r}")
    return v


def _rate(v: Any, where: str) -> float:
    if isinstance(v, bool) or not isinstance(v, (int, float)) or not 0.0 <= float(v) <= 1.0:
        raise LiveRefused(f"{where} must be a number in [0, 1], was {v!r}")
    return float(v)


def sha256_bytes(raw: bytes) -> str:
    return hashlib.sha256(raw).hexdigest()


def load_spec(path: Path, permit: LivePermit) -> tuple[LiveSpec, str]:
    raw = path.read_bytes()
    sha = sha256_bytes(raw)
    if sha != permit.evaluation_spec_sha256:
        raise LiveRefused(f"evaluation spec sha256 {sha} does not match the permit's {permit.evaluation_spec_sha256}")
    return parse_spec(parse_json_strict(raw.decode("utf-8")), permit), sha


def parse_spec(doc: Any, permit: LivePermit) -> LiveSpec:
    d = _exact_keys(doc, "spec", {"schema", "stage", "frozen", "splits", "arms", "feedback", "request", "isolation"},
                    frozenset({"case_limit", "framing", "note", "calibration_epoch", "order", "capture_answers"}))
    if d["schema"] != SPEC_SCHEMA:
        raise LiveRefused(f"spec schema must be {SPEC_SCHEMA}")
    stage = d["stage"]
    if stage not in STAGES:
        raise LiveRefused(f"stage must be one of {STAGES}")
    if not isinstance(d["frozen"], bool):
        raise LiveRefused("frozen must be a boolean")
    splits = d["splits"]
    if not isinstance(splits, list) or not splits or any(s not in SPLITS for s in splits) \
            or len(set(splits)) != len(splits):
        raise LiveRefused(f"splits must be a non-empty list drawn from {SPLITS}")
    if stage in ("calibration", "held_out"):
        if splits != [stage] or d["frozen"] is not True:
            raise LiveRefused(f"a {stage} stage reads exactly the {stage} split and requires frozen: true")
    elif "held_out" in splits:
        raise LiveRefused(f"a {stage} stage may not read the held_out split; freeze the plan first")
    elif "calibration" in splits:
        raise LiveRefused(f"a {stage} stage may not read the calibration split: it qualifies the policy")
    case_limit = None if d.get("case_limit") is None else _int(d["case_limit"], "case_limit", 1, 1_000_000)
    # review 39: the calibration design is REGISTERED before any of its answers exist. A calibration stage names the
    # epoch it produces evidence for; the runner verifies it against the gateway before the first dispatch.
    cal_epoch = d.get("calibration_epoch")
    if stage == "calibration":
        cal_epoch = _exact_keys(cal_epoch, "calibration_epoch", {"id", "spec_sha256", "registry_sha256"})
        if not all(isinstance(cal_epoch[k], str) and cal_epoch[k] for k in ("id", "spec_sha256", "registry_sha256")):
            raise LiveRefused("calibration_epoch needs the registered epoch's id and spec_sha256, and the registry_sha256 "
                              "frozen just before registration")
        if case_limit is not None:
            raise LiveRefused("a calibration stage runs the whole registered cohort: case_limit is refused")
    elif cal_epoch is not None:
        raise LiveRefused("only a calibration stage names a calibration_epoch")

    arms_raw = d["arms"]
    if not isinstance(arms_raw, list) or not arms_raw:
        raise LiveRefused("arms must be a non-empty list")
    arms: list[Arm] = []
    for i, a in enumerate(arms_raw):
        a = _exact_keys(a, f"arm #{i}", {"name", "model", "candidates"}, frozenset({"headers", "quality_mode"}))
        name, model = a["name"], a["model"]
        if not isinstance(name, str) or not re.match(r"^[a-z0-9][a-z0-9_-]{0,39}$", name):
            raise LiveRefused(f"arm #{i} name must be a short lowercase identifier")
        if any(x.name == name for x in arms):
            raise LiveRefused(f"arm {name} appears twice")
        if not isinstance(model, str) or not model:
            raise LiveRefused(f"arm {name} needs the gateway model or group it requests")
        headers = a.get("headers") or {}
        if not isinstance(headers, dict) or any(k not in ARM_HEADERS or not isinstance(v, str)
                                                for k, v in headers.items()):
            raise LiveRefused(f"arm {name} headers must be string values drawn from {sorted(ARM_HEADERS)}")
        cands = a["candidates"]
        if not isinstance(cands, list) or not cands or any(c not in permit.models for c in cands):
            raise LiveRefused(f"arm {name} candidates must be a non-empty subset of the permit's approved models; "
                              "an arm that could be served by an unapproved model cannot be priced")
        quality_mode = a.get("quality_mode", False)
        if not isinstance(quality_mode, bool):
            raise LiveRefused(f"arm {name} quality_mode must be a boolean")
        if stage == "calibration" and (quality_mode or cands != [model]):
            raise LiveRefused(f"calibration arm {name} must pin exactly one model (candidates == [model], quality_mode "
                              "false): its labels are evidence for that model alone")
        arms.append(Arm(name, model, dict(headers), quality_mode, tuple(cands)))

    f = _exact_keys(d["feedback"], "feedback", {"mode"},
                    frozenset({"rate", "satisfied_rate", "dissatisfied_rate", "seed", "training_splits"}))
    mode = f["mode"]
    if mode not in FEEDBACK_MODES:
        raise LiveRefused(f"feedback.mode must be one of {FEEDBACK_MODES}")
    training = f.get("training_splits", ["dev"])
    if not isinstance(training, list) or any(s != "dev" for s in training):
        raise LiveRefused("feedback.training_splits may name only dev: held-out labels never train the policy")
    feedback = FeedbackSpec(
        mode=mode,
        rate=_rate(f.get("rate", 0.0), "feedback.rate"),
        satisfied_rate=_rate(f.get("satisfied_rate", 0.0), "feedback.satisfied_rate"),
        dissatisfied_rate=_rate(f.get("dissatisfied_rate", 0.0), "feedback.dissatisfied_rate"),
        seed=_int(f.get("seed", 0), "feedback.seed", 0, 2**31 - 1),
        training_splits=tuple(training),
    )
    if mode == "sparse_random" and not 0.0 < feedback.rate <= 1.0:
        raise LiveRefused("sparse_random feedback needs 0 < rate <= 1")
    if mode == "biased" and feedback.satisfied_rate == feedback.dissatisfied_rate:
        raise LiveRefused("biased feedback needs satisfied_rate != dissatisfied_rate")
    if mode != "none" and stage in ("calibration", "held_out"):
        raise LiveRefused(f"a {stage} stage sends no feedback")

    r = _exact_keys(d["request"], "request", {"max_tokens", "timeout_seconds", "max_response_bytes"},
                    frozenset({"max_retries", "retry_statuses", "zero_exposure_statuses", "max_upstream_attempts",
                               "concurrency"}))
    timeout = r["timeout_seconds"]
    if isinstance(timeout, bool) or not isinstance(timeout, (int, float)) or not 0 < float(timeout) <= 600:
        raise LiveRefused("request.timeout_seconds must be in (0, 600]")
    statuses_retry = r.get("retry_statuses", [429, 502, 503, 504])
    statuses_zero = r.get("zero_exposure_statuses", [401, 403])
    for where, st in (("retry_statuses", statuses_retry), ("zero_exposure_statuses", statuses_zero)):
        if not isinstance(st, list) or any(isinstance(x, bool) or not isinstance(x, int) or not 400 <= x <= 599
                                           for x in st):
            raise LiveRefused(f"request.{where} must list 4xx/5xx status codes")
    if set(statuses_zero) - {400, 401, 403, 404, 413, 415, 422}:
        raise LiveRefused("zero_exposure_statuses may name only door refusals (400 401 403 404 413 415 422)")
    request = RequestSpec(
        max_tokens=_int(r["max_tokens"], "request.max_tokens", 1, permit.max_output_tokens),
        timeout_seconds=float(timeout),
        max_response_bytes=_int(r["max_response_bytes"], "request.max_response_bytes", 1024, MAX_RESPONSE_BYTES),
        max_retries=_int(r.get("max_retries", 0), "request.max_retries", 0, MAX_RETRIES),
        retry_statuses=tuple(statuses_retry),
        zero_exposure_statuses=tuple(statuses_zero),
        max_upstream_attempts=_int(r.get("max_upstream_attempts", 1), "request.max_upstream_attempts", 1,
                                   MAX_UPSTREAM_ATTEMPTS),
        concurrency=_int(r.get("concurrency", 1), "request.concurrency", 1, permit.max_concurrency),
    )
    capture = d.get("capture_answers", False)
    if not isinstance(capture, bool):
        raise LiveRefused("capture_answers must be a boolean")
    if capture and (stage != "pilot" or list(splits) != ["dev"]):
        raise LiveRefused("capture_answers is allowed only for a pilot stage reading exactly the dev split: calibration "
                          "and held-out answer text is never written")
    order = _exact_keys(d.get("order") or {"mode": "arm_major"}, "order", {"mode"}, frozenset({"seed"}))
    if order["mode"] not in ("arm_major", "interleaved"):
        raise LiveRefused("order.mode must be arm_major or interleaved")
    if order["mode"] == "interleaved" and "seed" not in order:
        raise LiveRefused("an interleaved order needs its seed (recorded, so the order is reproducible)")
    order_seed = _int(order.get("seed", 0), "order.seed", 0, 2**31 - 1)
    framing = _exact_keys(d.get("framing") or {"per_message": 16, "per_request": 32}, "framing",
                          {"per_message", "per_request"})
    from .live_isolation import parse as parse_isolation
    learning_arms, initial_state = parse_isolation(d["isolation"], {a.name for a in arms})
    return LiveSpec(stage=stage, frozen=d["frozen"], splits=tuple(splits), case_limit=case_limit,
                    arms=tuple(arms), feedback=feedback, request=request,
                    per_message=_int(framing["per_message"], "framing.per_message", 16, 4096),
                    per_request=_int(framing["per_request"], "framing.per_request", 32, 4096),
                    calibration_epoch=dict(cal_epoch) if cal_epoch else None,
                    order_mode=order["mode"], order_seed=order_seed, capture_answers=capture,
                    learning_arms=learning_arms, initial_state=initial_state)


def load_corpus(permit: LivePermit) -> tuple[list[Case], str]:
    raw = Path(permit.corpus_path).read_bytes()
    sha = sha256_bytes(raw)
    if sha != permit.corpus_sha256:
        raise LiveRefused(f"corpus sha256 {sha} does not match the permit's {permit.corpus_sha256}")
    cases: list[Case] = []
    seen: set[str] = set()
    for n, line in enumerate(raw.decode("utf-8").splitlines(), 1):
        if not line.strip():
            continue
        try:
            c = _exact_keys(parse_json_strict(line), f"corpus line {n}",
                            {"id", "split", "stratum", "messages", "grader"})
        except json.JSONDecodeError as e:
            raise LiveRefused(f"corpus line {n} is not JSON") from e
        cid = c["id"]
        if not isinstance(cid, str) or not cid or cid in seen:
            raise LiveRefused(f"corpus line {n}: id must be a unique non-empty string")
        seen.add(cid)
        if c["split"] not in SPLITS:
            raise LiveRefused(f"case {cid}: split must be one of {SPLITS}")
        msgs = c["messages"]
        if not isinstance(msgs, list) or not msgs:
            raise LiveRefused(f"case {cid}: messages must be a non-empty list")
        parsed: list[tuple[str, str]] = []
        for m in msgs:
            m = _exact_keys(m, f"case {cid} message", {"role", "content"})
            if m["role"] not in TEXT_ROLES or not isinstance(m["content"], str):
                raise LiveRefused(f"case {cid}: plain text system/user/assistant messages only")
            parsed.append((m["role"], m["content"]))
        g = _exact_keys(c["grader"], f"case {cid} grader", {"kind"}, frozenset({"value"}))
        kind = g["kind"]
        if kind not in REFERENCE_GRADERS | FORMAT_GRADERS:
            raise LiveRefused(f"case {cid}: grader kind {kind!r} is not supported")
        value = g.get("value")
        if kind in REFERENCE_GRADERS:
            if not isinstance(value, str) or not value:
                raise LiveRefused(f"case {cid}: a reference grader needs a non-empty value")
            if kind == "regex":
                try:
                    re.compile(value)
                except re.error as e:
                    raise LiveRefused(f"case {cid}: grader regex does not compile") from e
        if not isinstance(c["stratum"], str):
            raise LiveRefused(f"case {cid}: stratum must be a string")
        cases.append(Case(cid, c["split"], c["stratum"], tuple(parsed), Grader(kind, value)))
    if not cases:
        raise LiveRefused("the corpus is empty")
    return cases, sha


def select_cases(cases: list[Case], spec: LiveSpec) -> list[Case]:
    """The evaluated cases: the spec's splits, in corpus order, optionally the first case_limit of them."""
    chosen = [c for c in cases if c.split in spec.splits]
    if spec.case_limit is not None:
        chosen = chosen[: spec.case_limit]
    if not chosen:
        raise LiveRefused("the spec selects no cases from the corpus")
    return chosen


def grade(grader: Grader, content: str | None) -> bool:
    """Deterministic grading of the served answer. A missing answer never passes."""
    if content is None:
        return False
    if grader.kind == "exact":
        return content.strip() == (grader.value or "").strip()
    if grader.kind == "contains":
        return (grader.value or "") in content
    if grader.kind == "regex":
        return re.search(grader.value or "", content) is not None
    if grader.kind == "json_format":   # FORMAT-ONLY: shape, not correctness
        try:
            return isinstance(json.loads(content), (dict, list))
        except json.JSONDecodeError:
            return False
    raise LiveRefused(f"unknown grader {grader.kind}")


@dataclass(frozen=True)
class Reservation:
    input_tokens: int
    output_tokens: int
    micros: int


def reservation(case: Case, arm: Arm, spec: LiveSpec, permit: LivePermit) -> Reservation:
    """The most one gateway request for (case, arm) may cost, at the highest approved price it could serve at."""
    prompt = spec.per_request + sum(spec.per_message + len(role.encode()) + len(content.encode())
                                    for role, content in case.messages)
    completion = spec.request.max_tokens
    worst = max((permit.models[m].input_per_1k * prompt + permit.models[m].output_per_1k * completion)
                / Decimal(1000) for m in arm.candidates)
    k = spec.request.max_upstream_attempts
    return Reservation(input_tokens=prompt * k, output_tokens=completion * k, micros=usd_to_micros(worst) * k)


def actual_micros(model: str, prompt_tokens: int, completion_tokens: int, permit: LivePermit) -> int:
    m = permit.models[model]
    usd = (m.input_per_1k * prompt_tokens + m.output_per_1k * completion_tokens) / Decimal(1000)
    return usd_to_micros(usd)
