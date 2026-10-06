"""The S9 live runner: real gateway requests under a permit, a crash-safe journal and all-in cost reservations.

What it does, per (arm, case): reserve the attempt's worst-case cost and token budget (refusing - and
stopping the run - when any permit limit would be crossed), journal the reservation durably BEFORE
sending, send ONE request to ``POST {deployment}/v1/chat/completions``, read the served model, request id
and routing state from the RESPONSE (:func:`.live.from_gateway_response` semantics), settle, grade the
answer with the case's deterministic grader, and - only for training-split cases and only as the spec's
feedback mode decides - post a rating to ``/v1/feedback``.

Cost rules (the permit's money is never assumed back):

- An attempt that certainly never left the runner (connect failure) or a declared door refusal settles
  at zero. Every other outcome without exact usage - timeout, client cancellation, a 5xx, a malformed or
  oversized body, missing headers, ``x_pointsman_estimated`` usage - keeps its full reservation as
  UNKNOWN exposure. The run stops when unknown exposure passes the permit's allowance (zero is a strict,
  legitimate allowance).
- Observed usage is priced at the SERVED model's approved rates; usage above the reservation is an
  overrun and stops the run (the estimate's assumptions did not hold).
- A served model outside the arm's approved candidates stops the run (wrong identity).
- A crash leaves reservations without settlements; resuming settles each as UNKNOWN (``interrupted``)
  before anything else is sent, and a settlement is idempotent by attempt id.

What it never does: compute a route, read a key from a file or argument, write prompt or answer text,
send feedback for a held-out case, top up a limit, or call a run that stopped early anything but
INCOMPLETE. A complete run is evidence for review, never a qualification by itself.
"""
from __future__ import annotations

import contextlib
import hashlib
import http.client
import json
import os
import socket
import threading
import time
from collections import Counter
from collections.abc import Callable, Mapping
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass, field
from decimal import Decimal
from pathlib import Path
from typing import Any
from urllib.parse import urlsplit

from .live import QUALITY_HEADER, REQUIRED_HEADERS, LivePermit, LiveRefused, load_permit
from .live_contract import (
    Arm,
    Case,
    LiveSpec,
    Reservation,
    actual_micros,
    grade,
    load_corpus,
    load_spec,
    reservation,
    select_cases,
)

JOURNAL = "journal.jsonl"
RESULTS = "results.json"
EVALUATOR_SOURCES: tuple[str, ...] = ("live.py", "live_contract.py", "live_runner.py")
SERVICE_CLASSES: tuple[str, ...] = ("connect_failed", "client_timeout", "http_error", "malformed_response",
                                    "oversized_response", "missing_route_headers", "unapproved_served_model",
                                    "unapproved_attempted_model",
                                    "interrupted")


class LeakageRefused(RuntimeError):
    """A held-out case was about to produce training feedback."""


class SimulatedCrash(BaseException):
    """Test seam only: abandons the run between reservation and settlement, as a kill -9 would."""


@dataclass
class Hooks:
    after_reserve: Callable[[str], None] | None = None


def evaluator_sha256() -> str:
    h = hashlib.sha256()
    here = Path(__file__).parent
    for name in EVALUATOR_SOURCES:
        h.update(name.encode())
        h.update((here / name).read_bytes())
    return h.hexdigest()


# ── the journal ──────────────────────────────────────────────────────────────────────────────────────────

class Journal:
    """Append-only JSON lines, fsynced per record. Resume demands the identical run identity."""

    def __init__(self, path: Path, identity: dict[str, str], *, started_at: float):
        self.path = path
        self.lock = threading.Lock()
        self.records: list[dict[str, Any]] = []
        self.torn_tail = False
        if path.exists():
            raw = path.read_bytes()
            lines = raw.split(b"\n")
            good_end = 0
            for i, line in enumerate(lines):
                if not line:
                    good_end += 1 if i < len(lines) - 1 else 0
                    continue
                try:
                    self.records.append(json.loads(line))
                    good_end += len(line) + (1 if i < len(lines) - 1 else 0)
                except json.JSONDecodeError as e:
                    if i == len(lines) - 1:      # a torn final write: the crash we are recovering from
                        self.torn_tail = True
                        break
                    raise LiveRefused(f"journal {path} is corrupt at line {i + 1}; refusing to guess") from e
            if self.torn_tail:
                with path.open("r+b") as f:
                    f.truncate(good_end)
            if not self.records or self.records[0].get("type") != "header":
                raise LiveRefused(f"journal {path} has no header")
            stored = {k: self.records[0].get(k) for k in identity}
            if stored != identity:
                raise LiveRefused(f"journal {path} belongs to a different run identity {stored}; "
                                  "resume needs the same permit, spec, corpus and evaluator")
        else:
            self.append({"type": "header", "started_at": started_at, **identity})

    def append(self, rec: dict[str, Any]) -> None:
        line = (json.dumps(rec, sort_keys=True) + "\n").encode()
        with self.lock:
            with self.path.open("ab") as f:
                f.write(line)
                f.flush()
                os.fsync(f.fileno())
            self.records.append(rec)


# ── the ledger ───────────────────────────────────────────────────────────────────────────────────────────

class Exhausted(Exception):
    pass


@dataclass
class Ledger:
    permit: LivePermit
    deadline: float
    clock: Callable[[], float] = time.time
    calls: int = 0
    input_tokens: int = 0
    output_tokens: int = 0
    settled_micros: int = 0
    unknown_micros: int = 0
    outstanding: dict[str, Reservation] = field(default_factory=dict)
    settled_ids: set[str] = field(default_factory=set)
    duplicate_settlements: int = 0
    overruns: int = 0
    stop_reasons: list[str] = field(default_factory=list)
    lock: threading.Lock = field(default_factory=threading.Lock)

    def _stop(self, reason: str) -> None:
        if reason not in self.stop_reasons:
            self.stop_reasons.append(reason)

    def stop(self, reason: str) -> None:
        with self.lock:
            self._stop(reason)

    @property
    def stopped(self) -> bool:
        return bool(self.stop_reasons)

    def committed_micros(self) -> int:
        return self.settled_micros + self.unknown_micros + sum(r.micros for r in self.outstanding.values())

    def reserve(self, attempt_id: str, res: Reservation, *, replay: bool = False) -> None:
        with self.lock:
            if attempt_id in self.outstanding or attempt_id in self.settled_ids:
                raise LiveRefused(f"attempt {attempt_id} reserved twice")
            if not replay:
                if self.stop_reasons:
                    raise Exhausted(self.stop_reasons[0])
                p = self.permit
                checks = (
                    (self.clock() >= self.deadline, "wall_time_limit"),
                    (self.calls + 1 > p.max_calls, "call_limit"),
                    (self.input_tokens + res.input_tokens > p.max_input_tokens, "input_token_limit"),
                    (self.output_tokens + res.output_tokens > p.max_output_tokens, "output_token_limit"),
                    (self.committed_micros() + res.micros > p.max_spend_micros, "spend_limit"),
                )
                for hit, reason in checks:
                    if hit:
                        self._stop(reason)
                        raise Exhausted(reason)
            self.calls += 1
            self.input_tokens += res.input_tokens
            self.output_tokens += res.output_tokens
            self.outstanding[attempt_id] = res

    def settle(self, attempt_id: str, *, actual: int | None, unknown: int) -> bool:
        """Release the reservation into ``actual`` (exact) + ``unknown`` exposure. Idempotent by attempt id."""
        with self.lock:
            res = self.outstanding.pop(attempt_id, None)
            if res is None:
                self.duplicate_settlements += 1
                return False
            self.settled_ids.add(attempt_id)
            self.settled_micros += actual or 0
            self.unknown_micros += unknown
            if (actual or 0) + unknown > res.micros:
                self.overruns += 1
                self._stop("bound_overrun")
            if self.unknown_micros > self.permit.max_unknown_micros:
                self._stop("unknown_exposure_limit")
            return True


# ── the transport ────────────────────────────────────────────────────────────────────────────────────────

@dataclass
class HttpResult:
    sent: bool
    status: int | None
    headers: dict[str, str]
    body: bytes | None
    error: str | None
    latency_ms: float


def http_post(base: str, path: str, payload: bytes, headers: Mapping[str, str], timeout: float,
              max_bytes: int) -> HttpResult:
    url = urlsplit(base)
    cls = http.client.HTTPSConnection if url.scheme == "https" else http.client.HTTPConnection
    conn = cls(url.hostname or "", url.port, timeout=timeout)
    t0 = time.monotonic()
    # The socket timeout bounds each read, not the call: a peer that trickles bytes resets it on every recv. The
    # watchdog bounds the WHOLE call (connect, send, headers, body) by shutting the socket at the deadline.
    expired = threading.Event()
    held: list[socket.socket] = []      # the connected socket: http.client may drop conn.sock once a response arrives

    def expire() -> None:
        expired.set()
        for sock in held:
            with contextlib.suppress(OSError):
                sock.shutdown(socket.SHUT_RDWR)

    watchdog = threading.Timer(timeout, expire)
    watchdog.daemon = True
    watchdog.start()

    def done(sent: bool, status: int | None, hdrs: dict[str, str], body: bytes | None, err: str | None) -> HttpResult:
        return HttpResult(sent, status, hdrs, body, err, (time.monotonic() - t0) * 1000.0)

    try:
        try:
            conn.connect()
            if conn.sock is not None:
                held.append(conn.sock)
        except OSError:
            return done(False, None, {}, None, "connect_failed")     # certainly never sent
        try:
            conn.request("POST", path, body=payload, headers=dict(headers))
            resp = conn.getresponse()
        except TimeoutError:
            return done(True, None, {}, None, "client_timeout")
        except (OSError, http.client.HTTPException):
            return done(True, None, {}, None, "client_timeout")      # sent, outcome unknown
        hdrs = {k.lower(): v for k, v in resp.getheaders()}
        chunks: list[bytes] = []
        total = 0
        try:
            while True:
                chunk = resp.read1(65536)          # what has arrived, so the watchdog can interrupt between reads
                if expired.is_set() or time.monotonic() - t0 > timeout:
                    return done(True, resp.status, hdrs, None, "client_timeout")
                if not chunk:
                    break
                total += len(chunk)
                if total > max_bytes:
                    return done(True, resp.status, hdrs, None, "oversized_response")
                chunks.append(chunk)
        except (TimeoutError, OSError, http.client.HTTPException, ValueError):
            return done(True, resp.status, hdrs, None, "client_timeout")
        if expired.is_set():
            return done(True, resp.status, hdrs, None, "client_timeout")
        return done(True, resp.status, hdrs, b"".join(chunks), None)
    finally:
        watchdog.cancel()
        conn.close()


# ── one attempt's outcome ────────────────────────────────────────────────────────────────────────────────

@dataclass
class Outcome:
    cls: str                       # "ok" or one of SERVICE_CLASSES
    status: int | None
    served_model: str | None
    request_id: str | None
    quality_route: str | None
    decision_ref: str | None
    content: str | None
    actual: int | None
    unknown: int
    latency_ms: float
    retryable: bool = False
    stop: str | None = None


def classify(r: HttpResult, arm: Arm, res: Reservation, spec: LiveSpec, permit: LivePermit) -> Outcome:
    def out(cls: str, *, actual: int | None = None, unknown: int = res.micros, **kw: Any) -> Outcome:
        base: dict[str, Any] = dict(status=r.status, served_model=None, request_id=None, quality_route=None,
                                    decision_ref=None, content=None, latency_ms=r.latency_ms)
        base.update(kw)
        return Outcome(cls, actual=actual, unknown=unknown, **base)

    if not r.sent:
        return out("connect_failed", actual=0, unknown=0, retryable=True)
    if r.error == "client_timeout":
        return out("client_timeout")
    h = r.headers
    if r.error == "oversized_response":
        return out("oversized_response", served_model=h.get("x-provider-model"),
                   request_id=h.get("x-pointsman-request-id"))
    assert r.status is not None
    if not 200 <= r.status < 300:
        if r.status in spec.request.zero_exposure_statuses:
            return out("http_error", actual=0, unknown=0, request_id=h.get("x-pointsman-request-id"))
        return out("http_error", request_id=h.get("x-pointsman-request-id"),
                   retryable=r.status in spec.request.retry_statuses)
    missing = [k for k in REQUIRED_HEADERS if not h.get(k)]
    if arm.quality_mode and not h.get(QUALITY_HEADER):
        missing.append(QUALITY_HEADER)
    served = h.get("x-provider-model")
    common: dict[str, Any] = dict(served_model=served, request_id=h.get("x-pointsman-request-id"),
                                  quality_route=h.get(QUALITY_HEADER),
                                  decision_ref=h.get("x-decision-receipt") or h.get("x-decision-id"))
    if missing:
        return out("missing_route_headers", **common)
    assert served is not None
    if served not in arm.candidates:
        return out("unapproved_served_model", stop="unapproved_served_model", **common)
    attempted = [m.strip() for m in (h.get("x-attempted-models") or "").split(",") if m.strip()]
    if any(m not in arm.candidates for m in attempted):
        # a fallback rung outside the approved candidates may bill at a price no reservation covered
        return out("unapproved_attempted_model", stop="unapproved_attempted_model", **common)
    if len(attempted) > spec.request.max_upstream_attempts:
        return out("http_error", stop="upstream_attempts_exceeded_reservation", **common)
    try:
        doc = json.loads(r.body or b"")
        content = doc["choices"][0]["message"]["content"]
        if not isinstance(content, str):
            raise TypeError("content")
    except (json.JSONDecodeError, KeyError, IndexError, TypeError, UnicodeDecodeError):
        return out("malformed_response", **common)
    usage = doc.get("usage") if isinstance(doc, dict) else None
    per_attempt = res.micros // spec.request.max_upstream_attempts
    extra_unknown = per_attempt * max(0, len(attempted) - 1)   # failed ladder rungs: possibly billed
    if isinstance(usage, dict) and usage.get("x_pointsman_estimated") is not True \
            and _count(usage.get("prompt_tokens")) is not None and _count(usage.get("completion_tokens")) is not None:
        exact = actual_micros(served, _count(usage["prompt_tokens"]) or 0,
                              _count(usage["completion_tokens"]) or 0, permit)
        overrun = "bound_overrun" if exact > per_attempt else None   # the estimate's assumptions failed
        return out("ok", actual=exact, unknown=extra_unknown, content=content, stop=overrun, **common)
    return out("ok", actual=None, unknown=per_attempt + extra_unknown, content=content, **common)


def _count(v: Any) -> int | None:
    return v if isinstance(v, int) and not isinstance(v, bool) and v >= 0 else None


# ── feedback ─────────────────────────────────────────────────────────────────────────────────────────────

def feedback_rating(case: Case, arm: Arm, success: bool, spec: LiveSpec) -> int | None:
    """The rating the learner is shown for this case, or None. Never for a held-out case."""
    fb = spec.feedback
    if fb.mode == "none":
        return None
    if case.split not in fb.training_splits or case.split == "held_out":
        raise LeakageRefused(f"case {case.id} ({case.split}) is not a training case; its label stays out of training")
    u = int.from_bytes(hashlib.sha256(f"{fb.seed}:{arm.name}:{case.id}".encode()).digest()[:8], "big") / 2**64
    p = fb.rate if fb.mode == "sparse_random" else (fb.satisfied_rate if success else fb.dissatisfied_rate)
    return (1 if success else -1) if u < p else None


# ── the run ──────────────────────────────────────────────────────────────────────────────────────────────

def _pct(values: list[float], q: float) -> float | None:
    if not values:
        return None
    s = sorted(values)
    return round(s[min(len(s) - 1, int(q * len(s)))], 3)


def clopper_pearson(k: int, n: int, conf: float = 0.95) -> dict[str, Any] | None:
    if n == 0:
        return None
    from scipy.stats import beta
    a = (1 - conf) / 2
    low = 0.0 if k == 0 else float(beta.ppf(a, k, n - k + 1))
    high = 1.0 if k == n else float(beta.ppf(1 - a, k + 1, n - k))
    return {"method": "clopper-pearson-95", "low": round(low, 4), "high": round(high, 4), "k": k, "n": n}


def _usd(micros: int) -> str:
    return str(Decimal(micros) / Decimal(1_000_000))


class LiveRun:
    def __init__(self, permit_path: str, spec_path: str, out_dir: str, *,
                 env: Mapping[str, str] | None = None, hooks: Hooks | None = None,
                 clock: Callable[[], float] = time.time):
        # Everything below refuses BEFORE any network activity.
        self.permit, self.permit_sha = load_permit(permit_path)
        self.spec, self.spec_sha = load_spec(Path(spec_path), self.permit)
        corpus, self.corpus_sha = load_corpus(self.permit)
        self.cases = select_cases(corpus, self.spec)
        self._split = {c.id: c.split for c in corpus}
        environ = os.environ if env is None else env
        key = environ.get(self.permit.credential_env, "")
        if not key.strip():
            raise LiveRefused(f"environment variable {self.permit.credential_env} (named by the permit) is unset")
        self._key = key
        self.hooks = hooks or Hooks()
        self.out = Path(out_dir)
        self.out.mkdir(parents=True, exist_ok=True)
        self.identity = {"permit_sha256": self.permit_sha, "spec_sha256": self.spec_sha,
                         "corpus_sha256": self.corpus_sha, "evaluator_sha256": evaluator_sha256(),
                         "candidate_commit": self.permit.candidate_commit,
                         "candidate_tree": self.permit.candidate_tree, "stage": self.spec.stage}
        self.journal = Journal(self.out / JOURNAL, self.identity, started_at=clock())
        # The wall-clock limit runs from the FIRST start recorded in the journal: a resume never restarts it.
        started = float(self.journal.records[0].get("started_at", clock()))
        self.ledger = Ledger(self.permit, started + self.permit.max_wall_minutes * 60.0, clock)
        self.results: dict[tuple[str, str], dict[str, Any]] = {}
        self.attempt_counts: Counter[tuple[str, str]] = Counter()
        self.feedback = Counter[str]()
        self.interrupted_on_resume = 0
        self._lock = threading.Lock()
        self._abort = threading.Event()
        self._journaled_stops: set[str] = set()
        self._replay()
        self._sync_stops()

    def _replay(self) -> None:
        for rec in self.journal.records[1:]:
            t = rec.get("type")
            if t == "reserve":
                res = Reservation(rec["input_tokens"], rec["output_tokens"], rec["micros"])
                self.ledger.reserve(rec["attempt"], res, replay=True)
                self.attempt_counts[(rec["arm"], rec["case"])] += 1
            elif t == "settle":
                self.ledger.settle(rec["attempt"], actual=rec["actual"], unknown=rec["unknown"])
            elif t == "case_result":
                self.results[(rec["arm"], rec["case"])] = rec
            elif t == "feedback":
                self.feedback[rec["result"]] += 1
            elif t == "stop":
                self.ledger.stop(rec["reason"])
                self._journaled_stops.add(rec["reason"])
        for attempt_id in list(self.ledger.outstanding):     # reserved, never settled: the crash window
            res = self.ledger.outstanding[attempt_id]
            self._settle(attempt_id, actual=None, unknown=res.micros, cls="interrupted")
            self.interrupted_on_resume += 1

    def _settle(self, attempt_id: str, *, actual: int | None, unknown: int, cls: str) -> None:
        if self.ledger.settle(attempt_id, actual=actual, unknown=unknown):
            self.journal.append({"type": "settle", "attempt": attempt_id, "actual": actual, "unknown": unknown,
                                 "class": cls})

    def _sync_stops(self) -> None:
        """Journal every stop reason the ledger holds that the journal does not yet record."""
        with self._lock:
            for reason in list(self.ledger.stop_reasons):
                if reason not in self._journaled_stops:
                    self._journaled_stops.add(reason)
                    self.journal.append({"type": "stop", "reason": reason})

    def _headers(self, arm: Arm, attempt_id: str) -> dict[str, str]:
        h = {"Authorization": f"Bearer {self._key}", "Content-Type": "application/json",
             "X-Cache-Control": "no-store", "X-Request-ID": f"live-eval:{attempt_id}"}
        h.update(arm.headers)
        return h

    def _one(self, arm: Arm, case: Case) -> None:
        if self._abort.is_set():
            return
        try:
            self._attempt_case(arm, case)
        except BaseException:
            self._abort.set()        # set BEFORE the exception reaches the pool: no queued item starts after it
            raise

    def _attempt_case(self, arm: Arm, case: Case) -> None:
        key = (arm.name, case.id)
        res = reservation(case, arm, self.spec, self.permit)
        body = json.dumps({"model": arm.model, "stream": False, "max_tokens": self.spec.request.max_tokens,
                           "messages": [{"role": r, "content": c} for r, c in case.messages]}).encode()
        outcome: Outcome | None = None
        attempts_here = 0
        while attempts_here <= self.spec.request.max_retries:
            if self._abort.is_set():
                return
            n = self.attempt_counts[key] + 1
            attempt_id = f"{arm.name}:{case.id}:{n}"
            try:
                self.ledger.reserve(attempt_id, res)
            except Exhausted:
                self._sync_stops()
                return                                            # not run: stays in the denominator
            self.attempt_counts[key] = n
            attempts_here += 1
            self.journal.append({"type": "reserve", "attempt": attempt_id, "arm": arm.name, "case": case.id,
                                 "input_tokens": res.input_tokens, "output_tokens": res.output_tokens,
                                 "micros": res.micros})
            if self.hooks.after_reserve:
                self.hooks.after_reserve(attempt_id)
            r = http_post(self.permit.deployment, "/v1/chat/completions", body, self._headers(arm, attempt_id),
                          self.spec.request.timeout_seconds, self.spec.request.max_response_bytes)
            outcome = classify(r, arm, res, self.spec, self.permit)
            self._settle(attempt_id, actual=outcome.actual, unknown=outcome.unknown, cls=outcome.cls)
            if outcome.stop:
                self.ledger.stop(outcome.stop)
            self._sync_stops()
            if not (outcome.retryable and not self.ledger.stopped):
                break
        assert outcome is not None
        graded = grade(case.grader, outcome.content) if outcome.cls == "ok" else None
        rec: dict[str, Any] = {
            "type": "case_result", "arm": arm.name, "case": case.id, "split": case.split, "stratum": case.stratum,
            "grader": case.grader.kind, "measures_quality": case.grader.measures_quality, "class": outcome.cls,
            "graded_pass": graded, "status": outcome.status, "served_model": outcome.served_model,
            "request_id": outcome.request_id, "quality_route": outcome.quality_route,
            "latency_ms": round(outcome.latency_ms, 3), "attempts": self.attempt_counts[key],
            # Length only: even a hash of a short answer ("yes") is guessable, so no answer-derived digest is kept.
            "content_chars": None if outcome.content is None else len(outcome.content),
        }
        self.journal.append(rec)
        self.results[key] = rec
        if outcome.cls == "ok" and case.grader.measures_quality and graded is not None:
            self._feedback(arm, case, graded, outcome)

    def _feedback(self, arm: Arm, case: Case, success: bool, outcome: Outcome) -> None:
        if self.spec.feedback.mode == "none":
            return
        rating = feedback_rating(case, arm, success, self.spec)
        if rating is None:
            result = "not_selected"
        elif not outcome.decision_ref:
            result = "no_decision_id"
        else:
            payload = json.dumps({"decision_id": outcome.decision_ref, "rating": rating}).encode()
            r = http_post(self.permit.deployment, "/v1/feedback", payload,
                          {"Authorization": f"Bearer {self._key}", "Content-Type": "application/json"},
                          self.spec.request.timeout_seconds, 65536)
            result = "acknowledged_202" if r.status == 202 else f"not_acknowledged_{r.status or r.error}"
        with self._lock:
            self.feedback[result] += 1
        self.journal.append({"type": "feedback", "arm": arm.name, "case": case.id, "rating": rating,
                             "result": result})

    def run(self) -> dict[str, Any]:
        pending = [(a, c) for a in self.spec.arms for c in self.cases if (a.name, c.id) not in self.results]
        pool = ThreadPoolExecutor(max_workers=self.spec.request.concurrency)
        try:
            for f in [pool.submit(self._one, a, c) for a, c in pending]:
                f.result()
        except BaseException:
            # Anything unexpected (or a simulated crash) ends the run: nothing queued starts afterwards, and
            # whatever was reserved without a settlement is settled as interrupted on the next resume.
            pool.shutdown(wait=True, cancel_futures=True)
            raise
        pool.shutdown(wait=True)
        report = self.report()
        tmp = self.out / (RESULTS + ".tmp")
        tmp.write_text(json.dumps(report, indent=2, sort_keys=True))
        tmp.replace(self.out / RESULTS)
        return report

    def _held_out_feedback(self) -> int:
        """Ratings the journal shows for held-out cases: must be 0 (the guard refuses before posting)."""
        return sum(1 for r in self.journal.records if r.get("type") == "feedback" and r.get("rating") is not None
                   and self._split.get(str(r.get("case"))) == "held_out")

    def report(self) -> dict[str, Any]:
        arms: dict[str, Any] = {}
        for arm in self.spec.arms:
            rows = [self.results.get((arm.name, c.id)) for c in self.cases]
            qual = [(c, r) for c, r in zip(self.cases, rows, strict=True) if c.grader.measures_quality]
            fmt = [(c, r) for c, r in zip(self.cases, rows, strict=True) if not c.grader.measures_quality]
            success = sum(1 for _, r in qual if r and r["class"] == "ok" and r["graded_pass"])
            qfail = sum(1 for _, r in qual if r and r["class"] == "ok" and not r["graded_pass"])
            service = Counter(r["class"] for _, r in qual if r and r["class"] != "ok")
            not_run = sum(1 for _, r in qual if r is None)
            done = [r for r in rows if r]
            lat = [r["latency_ms"] for r in done if r["status"] is not None]
            arms[arm.name] = {
                "model_requested": arm.model, "quality_mode": arm.quality_mode,
                "quality": {
                    "planned": len(qual), "success": success, "quality_failure": qfail,
                    "service_failure": dict(service), "not_run": not_run,
                    "success_rate_all_planned": clopper_pearson(success, len(qual)),
                    "success_rate_given_served": clopper_pearson(success, success + qfail),
                },
                "format_only_not_quality": {
                    "planned": len(fmt),
                    "format_pass": sum(1 for _, r in fmt if r and r["class"] == "ok" and r["graded_pass"]),
                    "format_fail": sum(1 for _, r in fmt if r and r["class"] == "ok" and not r["graded_pass"]),
                    "service_failure": sum(1 for _, r in fmt if r and r["class"] != "ok"),
                    "not_run": sum(1 for _, r in fmt if r is None),
                },
                "served_models": dict(Counter(r["served_model"] for r in done if r["served_model"])),
                "quality_routes": dict(Counter(r["quality_route"] for r in done if r["quality_route"])),
                "latency_ms": {"p50": _pct(lat, 0.5), "p95": _pct(lat, 0.95), "max": max(lat) if lat else None},
                "attempts": sum(r["attempts"] for r in done),
            }
        planned = len(self.spec.arms) * len(self.cases)
        complete = len(self.results) == planned and not self.ledger.stop_reasons
        lg = self.ledger
        return {
            "mode": "live", "stage": self.spec.stage, "frozen": self.spec.frozen,
            "status": "COMPLETE" if complete else "INCOMPLETE",
            "stop_reasons": list(lg.stop_reasons),
            "identity": self.identity,
            "planned": planned, "finished": len(self.results),
            "arms": arms,
            "budget": {
                "calls": lg.calls, "max_calls": self.permit.max_calls,
                "input_tokens_reserved": lg.input_tokens, "output_tokens_reserved": lg.output_tokens,
                "settled_usd": _usd(lg.settled_micros), "unknown_exposure_usd": _usd(lg.unknown_micros),
                "outstanding_usd": _usd(sum(r.micros for r in lg.outstanding.values())),
                "max_spend_usd": _usd(self.permit.max_spend_micros),
                "max_unknown_exposure_usd": _usd(self.permit.max_unknown_micros),
                "overruns": lg.overruns, "duplicate_settlements_ignored": lg.duplicate_settlements,
                "interrupted_on_resume": self.interrupted_on_resume,
                "contract": "conditional conservative estimate under a byte-level tokenizer and declared framing; "
                            "not a provider-invoice guarantee",
            },
            "feedback": {"mode": self.spec.feedback.mode, "results": dict(self.feedback),
                         "applied": "unknown: a 202 acknowledges receipt, it does not prove the learner applied it",
                         "held_out_feedback": self._held_out_feedback()},
            "privacy": {"prompt_or_answer_text_written": False,
                        "raw_evidence_retention_hours": self.permit.raw_evidence_retention_hours},
            "qualification": "none: live results are evidence for review; qualification is the gateway's "
                             "sealed-epoch adjudication",
            "journal_torn_tail_repaired": self.journal.torn_tail,
        }


def run_live(permit_path: str, spec_path: str, out_dir: str, **kw: Any) -> dict[str, Any]:
    return LiveRun(permit_path, spec_path, out_dir, **kw).run()
