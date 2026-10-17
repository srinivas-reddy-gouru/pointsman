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
import errno
import hashlib
import http.client
import ipaddress
import json
import os
import socket
import ssl
import threading
import time
from collections import Counter
from collections.abc import Callable, Mapping
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass, field
from decimal import Decimal
from pathlib import Path
from select import (
    select as _io_wait,  # I/O readiness (stdlib), aliased: no route is ever 'selected' here
)
from typing import Any
from urllib.parse import urlsplit

from . import live_envelope as envelope
from . import live_isolation as isolation
from .live import (
    QUALITY_HEADER,
    REQUIRED_HEADERS,
    LivePermit,
    LiveRefused,
    load_permit,
    parse_json_strict,
)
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
ENVELOPE_RECHECK_EVERY = 20
RESULTS = "results.json"
CALIBRATION_EPOCH = "calibration-epoch.json"
QUALITY_POLICY = "quality-policy.json"
EVALUATOR_SOURCES: tuple[str, ...] = ("live.py", "live_contract.py", "live_envelope.py", "live_runner.py")
SERVICE_CLASSES: tuple[str, ...] = ("connect_failed", "connect_timeout", "resolver_busy", "run_deadline", "client_timeout", "http_error", "malformed_response",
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


def dispatch_order(arms: Any, cases: Any, mode: str, seed: int) -> list[tuple[Any, Any]]:
    """The (arm, case) dispatch sequence. arm_major: every case of the first arm, then the next arm (the original
    behaviour). interleaved: case by case, each case's arms in a permutation drawn from random.Random(seed), so the
    sequence is reproducible from the seed and no arm systematically runs earlier or later than another."""
    if mode == "arm_major":
        return [(a, c) for a in arms for c in cases]
    import random
    rng = random.Random(seed)
    out: list[tuple[Any, Any]] = []
    for c in cases:
        perm = list(arms)
        rng.shuffle(perm)
        out.extend((a, c) for a in perm)
    return out


def order_digest(seq: list[tuple[Any, Any]]) -> str:
    return hashlib.sha256("\n".join(f"{a.name}\t{c.id}" for a, c in seq).encode()).hexdigest()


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


# Process-local seams (tests patch them; production uses the defaults).
def _new_socket(family: int) -> Any:
    return socket.socket(family, socket.SOCK_STREAM)


def _before_send() -> None:
    """Called once, immediately before the request's first byte is written (a test seam; a no-op)."""


RESOLVER_SLOTS_MAX = 4
_RESOLVER_SLOTS = threading.BoundedSemaphore(RESOLVER_SLOTS_MAX)


class _NotSent(Exception):
    """The call ended before any request byte could have been written: certainly not sent."""

    def __init__(self, reason: str):
        super().__init__(reason)
        self.reason = reason


def _remaining(deadline: float) -> float:
    left = deadline - time.monotonic()
    if left <= 0:
        raise _NotSent("connect_timeout")
    return left


def _resolve(host: str, port: int, deadline: float) -> list[Any]:
    """getaddrinfo has no timeout of its own. It runs in a resolver thread that can ONLY resolve (it never touches a
    socket), bounded to RESOLVER_SLOTS_MAX at a time; a late answer is simply dropped."""
    try:
        ip = ipaddress.ip_address(host.strip("[]"))   # a literal address needs no resolver (and never calls one)
        family = socket.AF_INET6 if ip.version == 6 else socket.AF_INET
        return [(family, socket.SOCK_STREAM, socket.IPPROTO_TCP, "", (str(ip), port))]
    except ValueError:
        pass                                            # a name: resolve it under the deadline
    if not _RESOLVER_SLOTS.acquire(blocking=False):
        raise _NotSent("resolver_busy")
    box: dict[str, Any] = {}

    def work() -> None:
        try:
            box["addrs"] = socket.getaddrinfo(host, port, type=socket.SOCK_STREAM)
        except OSError as e:
            box["error"] = e
        finally:
            _RESOLVER_SLOTS.release()

    t = threading.Thread(target=work, name="live-resolve", daemon=True)
    t.start()
    t.join(_remaining(deadline))
    if t.is_alive():
        raise _NotSent("connect_timeout")
    if "error" in box or not box.get("addrs"):
        raise _NotSent("connect_failed")
    return list(box["addrs"])


def _connect(addrs: list[Any], deadline: float) -> Any:
    """Non-blocking connect, gated by select: waiting for the handshake is bounded by the deadline."""
    last = "connect_failed"
    for family, _type, _proto, _canon, sockaddr in addrs:
        sock = _new_socket(family)
        try:
            sock.setblocking(False)
            err = sock.connect_ex(sockaddr)
            if err not in (0, errno.EINPROGRESS, errno.EWOULDBLOCK, errno.EALREADY):
                last = "connect_failed"
                sock.close()
                continue
            if err != 0:
                _, writable, _ = _io_wait([], [sock], [], _remaining(deadline))
                if not writable:
                    raise _NotSent("connect_timeout")
                if sock.getsockopt(socket.SOL_SOCKET, socket.SO_ERROR) != 0:
                    last = "connect_failed"
                    sock.close()
                    continue
            return sock
        except BaseException:
            sock.close()
            raise
    raise _NotSent(last)


def _tls(sock: Any, host: str, deadline: float) -> Any:
    """Non-blocking TLS handshake under the deadline. A handshake carries no request bytes or credentials."""
    ctx = ssl.create_default_context()
    tls = ctx.wrap_socket(sock, server_hostname=host, do_handshake_on_connect=False)
    try:
        while True:
            try:
                tls.do_handshake()
                return tls
            except ssl.SSLWantReadError:
                readable, _, _ = _io_wait([tls], [], [], _remaining(deadline))
                if not readable:
                    raise _NotSent("connect_timeout") from None
            except ssl.SSLWantWriteError:
                _, writable, _ = _io_wait([], [tls], [], _remaining(deadline))
                if not writable:
                    raise _NotSent("connect_timeout") from None
            except (ssl.SSLError, OSError):
                raise _NotSent("connect_failed") from None
    except BaseException:
        tls.close()
        raise


def http_post(base: str, path: str, payload: bytes, headers: Mapping[str, str], timeout: float,
              max_bytes: int, run_deadline: float | None = None) -> HttpResult:
    return http_request("POST", base, path, payload, headers, timeout, max_bytes, run_deadline)


def http_request(method: str, base: str, path: str, payload: bytes | None, headers: Mapping[str, str],
                 timeout: float, max_bytes: int, run_deadline: float | None = None) -> HttpResult:
    """One POST under ONE monotonic deadline covering resolution, connect, TLS, send, headers and body (review 23 F2).

    The deadline is the call timeout, further bounded by the run's own wall-clock deadline (``run_deadline``, epoch
    seconds). Until the request's first byte is written the outcome is certainly NOT SENT (``sent=False``): an expiry
    there sends nothing, ever - no resolver or socket survives that could dispatch later. After the first byte,
    every failure is SENT and uncertain.
    """
    t0 = time.monotonic()
    budget = timeout if run_deadline is None else min(timeout, run_deadline - time.time())

    def done(sent: bool, status: int | None, hdrs: dict[str, str], body: bytes | None, err: str | None) -> HttpResult:
        return HttpResult(sent, status, hdrs, body, err, (time.monotonic() - t0) * 1000.0)

    if budget <= 0:
        return done(False, None, {}, None, "run_deadline")
    deadline = t0 + budget
    url = urlsplit(base)
    host = url.hostname or ""
    port = url.port or (443 if url.scheme == "https" else 80)
    sock: Any = None
    try:
        addrs = _resolve(host, port, deadline)
        sock = _connect(addrs, deadline)
        if url.scheme == "https":
            sock = _tls(sock, host, deadline)
        sock.setblocking(True)
        sock.settimeout(_remaining(deadline))
    except _NotSent as e:
        if sock is not None:
            sock.close()
        return done(False, None, {}, None, e.reason)
    cls = http.client.HTTPSConnection if url.scheme == "https" else http.client.HTTPConnection
    conn = cls(host, port, timeout=max(0.001, deadline - time.monotonic()))
    conn.sock = sock                                 # established under the deadline; never reconnected by http.client
    # The socket timeout bounds each read, not the call: a peer that trickles bytes resets it on every recv. The
    # watchdog bounds the rest of the call by shutting THIS socket (registered before anything is sent) at the deadline.
    expired = threading.Event()

    def expire() -> None:
        expired.set()
        with contextlib.suppress(OSError):
            sock.shutdown(socket.SHUT_RDWR)

    watchdog = threading.Timer(max(0.0, deadline - time.monotonic()), expire)
    watchdog.daemon = True
    watchdog.start()
    try:
        _before_send()
        if expired.is_set() or time.monotonic() >= deadline:
            return done(False, None, {}, None, "connect_timeout")   # nothing written yet: certainly not sent
        try:
            conn.request(method, path, body=payload, headers=dict(headers))
            resp = conn.getresponse()
        except (TimeoutError, OSError, http.client.HTTPException):
            return done(True, None, {}, None, "client_timeout")      # bytes may have been written: uncertain
        hdrs = {k.lower(): v for k, v in resp.getheaders()}
        chunks: list[bytes] = []
        total = 0
        try:
            while True:
                chunk = resp.read1(65536)          # what has arrived, so the watchdog can interrupt between reads
                if expired.is_set() or time.monotonic() >= deadline:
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
        with contextlib.suppress(OSError):
            sock.close()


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
    served_exact: int | None = None    # the serving attempt's cost from the response's exact usage, if known
    header_models: tuple[str, ...] = ()   # X-Attempted-Models: a cross-check on the recorded attempts, never a count


def classify(r: HttpResult, arm: Arm, res: Reservation, spec: LiveSpec, permit: LivePermit) -> Outcome:
    def out(cls: str, *, actual: int | None = None, unknown: int = res.micros, **kw: Any) -> Outcome:
        base: dict[str, Any] = dict(status=r.status, served_model=None, request_id=None, quality_route=None,
                                    decision_ref=None, content=None, latency_ms=r.latency_ms)
        base.update(kw)
        return Outcome(cls, actual=actual, unknown=unknown, **base)

    if not r.sent:      # nothing was written: certainly not billed (reason kept: connect_failed / connect_timeout / ...)
        reason = r.error or "connect_failed"
        return out(reason, actual=0, unknown=0, retryable=reason != "run_deadline")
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
                                  header_models=tuple(m.strip() for m in (h.get("x-attempted-models") or "").split(",")
                                                      if m.strip()),
                                  quality_route=h.get(QUALITY_HEADER),
                                  decision_ref=h.get("x-decision-receipt") or h.get("x-decision-id"))
    if missing:
        return out("missing_route_headers", **common)
    assert served is not None
    if served not in arm.candidates:
        return out("unapproved_served_model", stop="unapproved_served_model", **common)
    # X-Attempted-Models is a set of distinct NAMES (several deployments of one model appear once): an early STOP
    # signal for a model outside the arm, never a count of attempts (settlement reads the recorded attempts).
    attempted = [m.strip() for m in (h.get("x-attempted-models") or "").split(",") if m.strip()]
    if any(m not in arm.candidates for m in attempted):
        return out("unapproved_attempted_model", stop="unapproved_attempted_model", **common)
    try:
        doc = json.loads(r.body or b"")
        content = doc["choices"][0]["message"]["content"]
        if not isinstance(content, str):
            raise TypeError("content")
    except (json.JSONDecodeError, KeyError, IndexError, TypeError, UnicodeDecodeError):
        return out("malformed_response", **common)
    usage = doc.get("usage") if isinstance(doc, dict) else None
    per_attempt = res.micros // spec.request.max_upstream_attempts
    if isinstance(usage, dict) and usage.get("x_pointsman_estimated") is not True \
            and _count(usage.get("prompt_tokens")) is not None and _count(usage.get("completion_tokens")) is not None:
        exact = actual_micros(served, _count(usage["prompt_tokens"]) or 0,
                              _count(usage["completion_tokens"]) or 0, permit)
        overrun = "bound_overrun" if exact > per_attempt else None   # the estimate's assumptions failed
        return out("ok", content=content, stop=overrun, served_exact=exact, **common)
    return out("ok", content=content, **common)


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
        operator = environ.get(self.permit.operator_env, "")
        if ":" not in operator:
            raise LiveRefused(f"environment variable {self.permit.operator_env} (the operator read credential named by "
                              "the permit) is unset or not user:password")
        self._operator = envelope.basic_auth(operator)
        self.hooks = hooks or Hooks()
        self._clock = clock
        # The gateway envelope (review 23 F1): verified BEFORE the first dispatch, through operator GETs only. An
        # unverifiable or unsupported envelope refuses; no tenant request has been sent at this point.
        try:
            self.envelope = envelope.collect(self._operator_get)
        except envelope.EnvelopeRefused as e:
            raise LiveRefused(f"gateway envelope not verifiable: {e}") from e
        problems = envelope.check(self.envelope, self.permit.execution_profile, self.spec.request.max_upstream_attempts,
                                  quality_arms=any(a.quality_mode for a in self.spec.arms))
        if problems:
            raise LiveRefused("gateway envelope does not support this run: " + "; ".join(problems))
        self.out = Path(out_dir)
        self.out.mkdir(parents=True, exist_ok=True)
        self.identity = {"permit_sha256": self.permit_sha, "spec_sha256": self.spec_sha,
                         "corpus_sha256": self.corpus_sha, "evaluator_sha256": evaluator_sha256(),
                         "candidate_commit": self.permit.candidate_commit,
                         "candidate_tree": self.permit.candidate_tree, "stage": self.spec.stage,
                         "envelope_sha256": self.envelope.digest}
        self.journal = Journal(self.out / JOURNAL, self.identity, started_at=clock())
        self._quality_policy: dict[str, Any] | None = None
        if any(a.quality_mode for a in self.spec.arms):
            self._record_quality_policy()
        self._registry_snapshot: str | None = None
        if self.spec.stage == "calibration":
            self._verify_calibration_epoch()
        self._verify_isolation()
        self._record_learner_state("before")
        # The wall-clock limit runs from the FIRST start recorded in the journal: a resume never restarts it.
        started = float(self.journal.records[0].get("started_at", clock()))
        self.ledger = Ledger(self.permit, started + self.permit.max_wall_minutes * 60.0, clock)
        self._answers_lock = threading.Lock()
        self.results: dict[tuple[str, str], dict[str, Any]] = {}
        self.attempt_counts: Counter[tuple[str, str]] = Counter()
        self.feedback = Counter[str]()
        self.interrupted_on_resume = 0
        self._lock = threading.Lock()
        self._abort = threading.Event()
        self._journaled_stops: set[str] = set()
        self._settled_count = 0
        self._replay()
        self._sync_stops()

    def _operator_get(self, path: str) -> tuple[int | None, Any]:
        """A GET with the operator read credential - the only thing this credential is ever used for."""
        # bounded by the request timeout, not the run deadline: verification reads spend nothing and the FINAL
        # envelope check must still run after the wall-clock limit has stopped dispatch
        r = http_request("GET", self.permit.deployment, path, None, {"Authorization": self._operator},
                         self.spec.request.timeout_seconds, 4 * 1024 * 1024)
        if r.status is None or r.body is None:
            return None, None
        try:
            return r.status, json.loads(r.body)
        except ValueError:
            return r.status, None

    def _record_quality_policy(self) -> None:
        """The promoted policy the quality arms are served under (review 38, E-1): read once through the operator GET,
        kept beside the journal and its sha256 journalled, so the verdict can check every served model against the
        profile's qualified set and baseline chain - not only the textual X-Quality-Route disclosure."""
        version = self.envelope.values.get("quality.policy_version")
        st, doc = self._operator_get(f"/admin/quality/policy/versions/{version}")
        document = doc.get("document") if isinstance(doc, dict) else None
        if isinstance(document, str):
            # the real gateway returns the stored policy TEXT (QualityPolicyVersion.getDocument), a JSON string; parse it
            # strictly - E-2, batch 47: every fake served an object, so the first real held-out run refused here
            try:
                document = parse_json_strict(document)
            except (ValueError, LiveRefused):
                document = None
        if st != 200 or not isinstance(document, dict):
            raise LiveRefused(f"promoted quality policy {version} unreadable (status {st})")
        raw = json.dumps(document, sort_keys=True, separators=(",", ":")).encode()
        sha = hashlib.sha256(raw).hexdigest()
        prior = [r for r in self.journal.records if r.get("type") == "quality_policy"]
        if prior and (prior[0].get("version"), prior[0].get("sha256")) != (version, sha):
            raise LiveRefused("the promoted quality policy changed since this run started")
        (self.out / QUALITY_POLICY).write_bytes(raw)
        self._quality_policy = document
        if not prior:
            self.journal.append({"type": "quality_policy", "version": version, "sha256": sha})

    def _verify_calibration_epoch(self) -> None:
        """Review 39/40: the epoch is registered BEFORE its answers, and ONE identity holds for the whole run, resumes
        included. Refuse to dispatch unless the named epoch exists, is still REGISTERED, has the frozen spec digest,
        lists exactly this corpus's calibration cases, and evaluates exactly the pinned arms' models AT the permit's
        approved versions (model@version, never the name alone). On a first start, the evaluated models' registry rows
        must hash to the registry_sha256 frozen just before registration. On a resume, the epoch view and the registry
        must equal what the first start journalled - checked before anything is written or sent; the original evidence
        is never overwritten."""
        ref = self.spec.calibration_epoch or {}
        st, ep = self._operator_get(f"/admin/quality/epochs/{ref.get('id')}")
        if st != 200 or not isinstance(ep, dict) or not isinstance(ep.get("spec"), dict):
            raise LiveRefused(f"calibration epoch {ref.get('id')} unreadable (status {st}): register it before dispatch")
        if ep.get("spec_sha256") != ref.get("spec_sha256"):
            raise LiveRefused("the registered epoch's spec digest is not the frozen one")
        if ep.get("status") != "REGISTERED" or ep.get("adjudicated_at") is not None:
            raise LiveRefused(f"calibration epoch is {ep.get('status')}: evidence can only be produced for a REGISTERED one")
        spec = ep["spec"]
        tasks = {(t.get("task_id"), t.get("group")) for t in (spec.get("manifest") or {}).get("tasks") or []}
        cases = {(c.id, c.stratum) for c in self.cases}
        if tasks != cases:
            raise LiveRefused(f"the epoch manifest ({len(tasks)} tasks) is not this corpus's calibration split "
                              f"({len(cases)} cases)")
        refs = [spec.get("baseline") or {}, *(spec.get("candidates") or [])]
        models = {m.get("model") for m in refs}
        pinned = {a.model for a in self.spec.arms}
        if models != pinned:
            raise LiveRefused(f"the epoch evaluates {sorted(models)} but the arms pin {sorted(pinned)}")
        for m in refs:
            pm = self.permit.models.get(m.get("model"))
            approved = pm.version if pm is not None else None
            if not m.get("model_version") or approved is None or m.get("model_version") != approved:
                raise LiveRefused(f"the epoch evaluates {m.get('model')}@{m.get('model_version')} but the permit approves "
                                  f"{m.get('model')}@{approved}: model and version must both match")
        raw = json.dumps(ep, sort_keys=True, separators=(",", ":")).encode()
        view_sha = hashlib.sha256(raw).hexdigest()
        self._registry_models = models
        self._registry_snapshot = self._read_registry()
        if self._registry_snapshot is None:
            raise LiveRefused("the evaluated models' registry rows are unreadable")
        reg_sha = hashlib.sha256(self._registry_snapshot.encode()).hexdigest()
        prior = [r for r in self.journal.records if r.get("type") == "calibration_epoch"]
        if prior:
            first = prior[0]
            start = [r for r in self.journal.records if r.get("type") == "registry_snapshot" and r.get("phase") == "start"]
            kept = self.out / CALIBRATION_EPOCH
            if first.get("id") != ref.get("id") or first.get("view_sha256") != view_sha:
                raise LiveRefused("on resume the epoch view differs from the one this run started with")
            if not kept.exists() or hashlib.sha256(kept.read_bytes()).hexdigest() != first.get("view_sha256"):
                raise LiveRefused("the kept calibration-epoch.json is not the view this run started with")
            if len(start) != 1 or start[0].get("sha256") != reg_sha:
                raise LiveRefused("on resume the evaluated models' registry rows differ from the run's first snapshot")
            self.journal.append({"type": "resume_check", "view_sha256": view_sha, "registry_sha256": reg_sha})
            return
        if reg_sha != ref.get("registry_sha256"):
            raise LiveRefused("the evaluated models' registry rows are not those frozen just before registration")
        (self.out / CALIBRATION_EPOCH).write_bytes(raw)
        self.journal.append({"type": "calibration_epoch", "id": ref.get("id"), "spec_sha256": ep.get("spec_sha256"),
                             "view_sha256": view_sha, "registry_sha256": ref.get("registry_sha256"),
                             "models": sorted(f"{m.get('model')}@{m.get('model_version')}" for m in refs)})
        self.journal.append({"type": "registry_snapshot", "phase": "start", "sha256": reg_sha})

    def _read_registry(self) -> str | None:
        st, rows = self._operator_get("/admin/registry/models")
        if st != 200:
            return None
        return envelope.registry_identity(rows, self._registry_models)[0]

    def _recheck_registry(self, phase: str) -> None:
        """Any change to an evaluated model's registry row - updated_at included, so a change that was reverted is still
        seen - stops the run: its answers would not all come from the identity the epoch evaluates."""
        if self._registry_snapshot is None:
            return
        now = self._read_registry()
        if now != self._registry_snapshot:
            self.ledger.stop("registry_changed" if now is not None else "registry_unverifiable")
            self.journal.append({"type": "registry_changed", "phase": phase,
                                 "sha256": None if now is None else hashlib.sha256(now.encode()).hexdigest()})

    def _verify_isolation(self) -> None:
        """A8a: the run's learning namespace (its evaluation organization) holds at most one learning arm and starts from
        the declared state; a resume reconnects only to the learner this run started with. Refuses before dispatch."""
        est, effective = self._operator_get("/admin/control/effective")
        if est != 200:
            raise LiveRefused(f"/admin/control/effective unreadable (status {est}): which arms learn cannot be derived")
        derived, unverifiable = isolation.derive_learning(self.spec.arms, effective, self._quality_policy)
        isolation.check_derived(self.spec.learning_arms, derived, unverifiable)
        st, doc = self._operator_get(f"/admin/bandit/state?org={self.permit.evaluation_org_id}")
        rec = isolation.preflight(str(self.permit.evaluation_org_id), self.spec.learning_arms, self.spec.initial_state,
                                  st, doc, self.journal.records)
        if rec is not None:
            self.journal.append(rec)

    def _recheck_isolation(self) -> None:
        """A8a during the run: the learner this run trains must keep its state. A parameter version or an observed count
        below this run's high-water mark stops the run (``learning_state_lost``); every read is journalled, so a resume
        compares against the highest, not only the first."""
        st, doc = self._operator_get(f"/admin/bandit/state?org={self.permit.evaluation_org_id}")
        if st != 200 or not isinstance(doc, dict):
            self.journal.append({"type": "isolation_check", "status": st, "params_version": None, "observed": None})
            if self.spec.learning_arms:
                self.ledger.stop("learning_state_unverifiable")
            return
        version = doc.get("version") if isinstance(doc.get("version"), int) else None
        observed = isolation.observed_total(doc)
        lost = isolation.check_not_lost(self.journal.records, version, observed)
        self.journal.append({"type": "isolation_check", "status": st, "params_version": version, "observed": observed,
                             "fetched": doc.get("fetched")})
        if lost and self.spec.learning_arms:
            self.ledger.stop("learning_state_lost")

    def _record_learner_state(self, phase: str) -> None:
        """E-3 (review 36): the legacy bandit routing belief for the evaluation org, read through the operator GET before and
        after the run. Sampling keys are ``org:taskType``, so this org's workloads are exactly what the run could have
        trained; the record shows whether completion rewards moved them. Recorded, never gated: a disabled or unfetched
        learner is a state to disclose, not a refusal."""
        st, doc = self._operator_get(f"/admin/bandit/state?org={self.permit.evaluation_org_id}")
        rec: dict[str, Any] = {"type": "learner_state", "phase": phase, "status": st}
        if st == 200 and isinstance(doc, dict):
            # the gateway's own field names (BeliefStateResponse); "lintsCount" was read here until 17 Oct 2026 and the
            # real gateway never sends it, so that field always recorded null
            rec.update({k: doc.get(k) for k in ("enabled", "fetched", "version", "lints_key_count")})
            rec["workloads"] = doc.get("workloads") if isinstance(doc.get("workloads"), list) else None
        self.journal.append(rec)

    def _recheck_envelope(self) -> None:
        """The envelope must not change during the experiment: any difference invalidates further execution."""
        try:
            now = envelope.collect(self._operator_get)
        except envelope.EnvelopeRefused:
            self.ledger.stop("envelope_unverifiable")
            return
        if now.digest != self.envelope.digest:
            self.ledger.stop("envelope_changed")
            self.journal.append({"type": "envelope_changed", "before": self.envelope.values, "after": now.values})
        self._recheck_registry("during")
        self._recheck_isolation()

    def _settle_from_attempts(self, outcome: Outcome, res: Reservation, arm: Arm, t_send: float,
                              attempt_id: str) -> tuple[int | None, int, str | None]:
        """Settle one SENT gateway request from the attempts the gateway recorded for it (never from header names)."""
        if outcome.request_id is None:
            return None, res.micros, None                       # no response to correlate: the whole reservation
        fmt = "%Y-%m-%dT%H:%M:%SZ"
        t_from = time.strftime(fmt, time.gmtime(t_send - 120))
        t_to = time.strftime(fmt, time.gmtime(self._clock() + 120))
        wait = max(0.0, min(15.0, self.ledger.deadline - self._clock()))
        rows = envelope.find_attempts(self._operator_get, self.permit.evaluation_org_id, outcome.request_id,
                                      t_from, t_to, wait)
        actual, unknown, stop = envelope.settle(rows, outcome.served_model if outcome.cls == "ok" else None,
                                                outcome.served_exact, res.micros, self.spec.request.max_upstream_attempts,
                                                arm.candidates, header_models=outcome.header_models)
        self.journal.append({"type": "attempt_evidence", "attempt": attempt_id, "request_id": outcome.request_id,
                             "rows": None if rows is None else [[r.sequence, r.model, r.outcome] for r in rows]})
        return actual, unknown, stop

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
            self._settle(attempt_id, actual=None, unknown=res.micros, cls="interrupted", sent=None, status=None)
            self.interrupted_on_resume += 1

    def _settle(self, attempt_id: str, *, actual: int | None, unknown: int, cls: str, sent: bool | None,
                status: int | None) -> None:
        # sent/status (review 38): the verdict proves a zero or null cost from them - not sent, a door refusal, or
        # recorded attempts that were all NOT_SENT - instead of reading a missing cost as free inference
        if self.ledger.settle(attempt_id, actual=actual, unknown=unknown):
            self.journal.append({"type": "settle", "attempt": attempt_id, "actual": actual, "unknown": unknown,
                                 "class": cls, "sent": sent, "status": status})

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
            t_send = self._clock()
            r = http_post(self.permit.deployment, "/v1/chat/completions", body, self._headers(arm, attempt_id),
                          self.spec.request.timeout_seconds, self.spec.request.max_response_bytes,
                          run_deadline=self.ledger.deadline)
            outcome = classify(r, arm, res, self.spec, self.permit)
            actual, unknown, stop = outcome.actual, outcome.unknown, outcome.stop
            if r.sent and not (outcome.cls == "http_error" and outcome.unknown == 0):
                actual, unknown, evidence_stop = self._settle_from_attempts(outcome, res, arm, t_send, attempt_id)
                stop = stop or evidence_stop
            self._settle(attempt_id, actual=actual, unknown=unknown, cls=outcome.cls, sent=r.sent, status=r.status)
            if stop:
                self.ledger.stop(stop)
            with self._lock:
                self._settled_count += 1
                due = self._settled_count % ENVELOPE_RECHECK_EVERY == 0
            if due:
                self._recheck_envelope()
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
        if self.spec.capture_answers and case.split == "dev":   # pilot/dev only (enforced by parse_spec), restricted file
            line = (json.dumps({"arm": arm.name, "case": case.id, "graded_pass": graded, "class": outcome.cls,
                                "served_model": outcome.served_model, "content": outcome.content}, sort_keys=True)
                    + "\n").encode()
            with self._answers_lock, (self.out / "answers.jsonl").open("ab") as f:
                f.write(line)
                f.flush()
                os.fsync(f.fileno())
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
                          self.spec.request.timeout_seconds, 65536, run_deadline=self.ledger.deadline)
            result = "acknowledged_202" if r.status == 202 else f"not_acknowledged_{r.status or r.error}"
        with self._lock:
            self.feedback[result] += 1
        self.journal.append({"type": "feedback", "arm": arm.name, "case": case.id, "rating": rating,
                             "result": result})

    def run(self) -> dict[str, Any]:
        sequence = dispatch_order(self.spec.arms, self.cases, self.spec.order_mode, self.spec.order_seed)
        if not any(r.get("type") == "order" for r in self.journal.records):
            self.journal.append({"type": "order", "mode": self.spec.order_mode, "seed": self.spec.order_seed,
                                 "pairs": len(sequence), "sha256": order_digest(sequence)})
        pending = [(a, c) for a, c in sequence if (a.name, c.id) not in self.results]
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
        self._recheck_envelope()           # the envelope held for the WHOLE experiment, or the run is INCOMPLETE
        self._recheck_registry("end")
        self._record_learner_state("after")
        self._sync_stops()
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
            "envelope": {"profile": self.permit.execution_profile, "values": self.envelope.values,
                         "sha256": self.envelope.digest,
                         "verified": f"before the first dispatch, every {ENVELOPE_RECHECK_EVERY} settled attempts and "
                                     "at the end; a change stops the run",
                         "settlement": "from the gateway's recorded physical attempts (provider_dispatches), never "
                                       "from X-Attempted-Models; missing evidence keeps the whole reservation",
                         "limits": "an attempt on an unexpected model is detected after the gateway answered: it stops "
                                   "further calls but cannot un-send that call or price an unknown model"},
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
