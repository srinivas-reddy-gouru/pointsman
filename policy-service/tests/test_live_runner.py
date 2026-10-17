"""The S9 live runner against a FAKE gateway on localhost: no paid call, no secret, no real provider.

Every protection is exercised by driving the fake into the failure it guards against, and every refusal
is checked to happen before the fake sees a single request.
"""
from __future__ import annotations

import hashlib
import json
import threading
import time
from collections.abc import Iterator
from dataclasses import dataclass, field
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any

import pytest

from policy_service.sparse_eval import __main__ as cli
from policy_service.sparse_eval.live import LiveRefused, validate_permit
from policy_service.sparse_eval.live_contract import Arm, Case, Grader, parse_spec
from policy_service.sparse_eval.live_envelope import registry_identity
from policy_service.sparse_eval.live_runner import (
    JOURNAL,
    Hooks,
    LeakageRefused,
    SimulatedCrash,
    feedback_rating,
    run_live,
)

KEY_ENV = "POINTSMAN_EVAL_KEY"
KEY = "pm-test-key-not-a-secret-4f1c"
OP_ENV = "POINTSMAN_EVAL_OPERATOR"
OP = "viewer:op-test-password-not-a-secret"
ORG = "11111111-2222-3333-4444-555555555555"


# ── the fake gateway ─────────────────────────────────────────────────────────────────────────────────────

@dataclass
class Fake:
    """behaviours: a list consumed one per chat request (last one repeats); answers: last user text -> reply."""
    behaviours: list[str] = field(default_factory=lambda: ["ok"])
    answers: dict[str, str] = field(default_factory=dict)
    served: str = "model-a"
    requests: list[dict[str, Any]] = field(default_factory=list)
    feedback: list[dict[str, Any]] = field(default_factory=list)
    in_flight: int = 0
    max_in_flight: int = 0
    lock: threading.Lock = field(default_factory=threading.Lock)
    url: str = ""
    # the operator surface (review 23 F1): effective envelope and the attempts recorded per request
    envelope: dict[str, Any] = field(default_factory=lambda: {"max_attempts": 1, "jev": False, "cascade": False,
                                                             "aux": False})
    dispatches: dict[str, list[tuple[int, str, str]]] = field(default_factory=dict)
    truncated: set[str] = field(default_factory=set)
    pending: dict[str, int] = field(default_factory=dict)     # request id -> reads that still show an unfinished row
    admin_gets: int = 0
    bandit_reads: int = 0
    registry_reads: int = 0

    def next_behaviour(self) -> str:
        with self.lock:
            n = len(self.requests)
        return self.behaviours[min(n - 1, len(self.behaviours) - 1)]


def handler_for(fake: Fake) -> type[BaseHTTPRequestHandler]:
    class H(BaseHTTPRequestHandler):
        def log_message(self, *a: Any) -> None:
            pass

        def _send(self, status: int, headers: dict[str, str], body: bytes) -> None:
            self.send_response(status)
            for k, v in headers.items():
                self.send_header(k, v)
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def do_GET(self) -> None:  # noqa: N802
            import base64
            from urllib.parse import parse_qs, urlsplit
            with fake.lock:
                fake.admin_gets += 1
            if self.headers.get("Authorization") != "Basic " + base64.b64encode(OP.encode()).decode():
                self._send(401, {}, b"{}")
                return
            u = urlsplit(self.path)
            e = fake.envelope
            if u.path == "/admin/control/effective":
                # the gateway's own entries (ControlEffectiveService): groups keyed pointsman.routing.groups.<name>
                groups = e.get("groups", {"bandit-group": {"strategy": "bandit", "objective": "balanced"},
                                          "quality-group": {"strategy": "quality-guarded", "objective": None}})
                doc: Any = {"routing": [{"key": "pointsman.fallback.max-attempts", "value": e["max_attempts"]},
                                        {"key": "pointsman.jev.enabled", "value": e["jev"]},
                                        *([{"key": "pointsman.routing.default-strategy",
                                            "value": e.get("default_strategy", "priority")}]
                                          if e.get("default_strategy", "priority") is not None else []),
                                        *({"key": "pointsman.routing.groups." + n, "value": g}
                                          for n, g in groups.items())],
                            "guardrails": [], "budgets": [], "cache": []}
            elif u.path == "/admin/quality/status":
                doc = {"enabled": e.get("quality", True), "cascade": {"enabled": e["cascade"]},
                       "policy_version": e.get("policy_version", 1), "policy_expired": e.get("policy_expired", False)}
            elif u.path.startswith("/admin/quality/epochs/"):
                doc = e.get("epoch", default_epoch())
                if doc is None:
                    self._send(404, {}, b"{}")
                    return
            elif u.path == "/admin/registry/models":
                with fake.lock:
                    fake.registry_reads += 1
                    changed = fake.registry_reads > e.get("registry_change_after", 10**9)
                doc = fake_registry_rows(changed or e.get("registry_changed_now", False))
            elif u.path == "/admin/bandit/state":
                assert parse_qs(u.query)["org"] == [ORG]
                with fake.lock:
                    fake.bandit_reads += 1
                    version = fake.bandit_reads
                    hook = e.get("bandit_hook")
                    if hook is not None:
                        hook(fake.bandit_reads, e)
                # the gateway's own shape (BeliefStateResponse, snake_case), not an invented one
                doc = {"enabled": True, "fetched": e.get("bandit_fetched", True),
                       "version": version + e.get("bandit_version_offset", 0),
                       "age_seconds": e.get("bandit_age_s", 1), "poll_interval_ms": 10000,
                       "lints_key_count": 0,
                       "workloads": e.get("bandit_workloads", [{"sampling_key": f"{ORG}:chat|ls=ts2",
                                                                 "learning_semantics": "ts2", "arms": []}])}
            elif u.path.startswith("/admin/quality/policy/versions/"):
                doc = {"version": int(u.path.rsplit("/", 1)[1]), "document": e.get("policy_doc", {
                    "profiles": [{"id": "p1", "group": "quality-group", "baseline": "model-b", "baseline_fallbacks": [],
                                  "qualified": [{"model": "model-a"}]}]})}
            elif u.path == "/admin/quality/auxiliary":
                doc = {"enabled": e["aux"]}
            elif u.path == "/admin/observe/requests":
                assert parse_qs(u.query)["org"] == [ORG]
                with fake.lock:
                    rids = list(fake.dispatches)
                doc = {"items": [{"id": i, "request_id": r} for i, r in enumerate(rids)], "page": 0, "size": 200,
                       "total_items": len(rids), "total_pages": 1}
            elif u.path.startswith("/admin/observe/requests/") and u.path.endswith("/dispatches"):
                i = int(u.path.split("/")[4])
                with fake.lock:
                    rid = list(fake.dispatches)[i]
                    rows = fake.dispatches[rid]
                pending = rid in fake.pending and fake.pending[rid] > 0
                if pending:
                    fake.pending[rid] -= 1                      # unfinished for the first N reads, then finished
                doc = {"request_id": rid, "correlation_available": True, "page": 0,
                       "has_next": rid in fake.truncated,
                       "items": [{"sequence": q, "model": m, "outcome": o,
                                  "finished_at": None if pending and q == rows[-1][0] else "2026-10-06T00:00:00Z"}
                                 for q, m, o in rows]}
            else:
                self._send(404, {}, b"{}")
                return
            self._send(200, {}, json.dumps(doc).encode())

        def do_POST(self) -> None:  # noqa: N802
            body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
            hdrs = {k.lower(): v for k, v in self.headers.items()}
            if self.path == "/v1/feedback":
                with fake.lock:
                    fake.feedback.append({"body": body, "headers": hdrs})
                self._send(202, {}, b'{"accepted":true}')
                return
            with fake.lock:
                fake.requests.append({"body": body, "headers": hdrs})
                fake.in_flight += 1
                fake.max_in_flight = max(fake.max_in_flight, fake.in_flight)
            try:
                self._chat(body, hdrs, fake.next_behaviour())
            finally:
                with fake.lock:
                    fake.in_flight -= 1

        def _chat(self, body: dict[str, Any], hdrs: dict[str, str], b: str) -> None:
            n = len(fake.requests)
            text = fake.answers.get(body["messages"][-1]["content"], "nothing")
            served = "model-z" if b == "wrong_model" else fake.served
            headers = {"X-Provider-Model": served, "X-Pointsman-Request-ID": f"req-{n}",
                       "X-Decision-Id": f"dec-{n}", "X-Quality-Route": "qualified; profile=p1; policy=1"}
            rows = {"500": [(1, served, "ERROR_RESPONSE")], "503": [(1, served, "ERROR_RESPONSE")],
                    "429": [(1, served, "ERROR_RESPONSE")],
                    # two deployments of ONE model: the header names it once, the gateway recorded two attempts
                    "dep2_fail_then_ok": [(1, served, "UNKNOWN"), (2, served, "OBSERVED")],
                    "dep3": [(1, served, "ERROR_RESPONSE"), (2, served, "ERROR_RESPONSE"), (3, served, "OBSERVED")],
                    "intermediate_unapproved": [(1, "model-z", "ERROR_RESPONSE"), (2, served, "OBSERVED")],
                    "excess": [(1, served, "NOT_SENT"), (2, served, "ERROR_RESPONSE"), (3, served, "OBSERVED")],
                    "not_sent_then_ok": [(1, served, "NOT_SENT"), (2, served, "OBSERVED")],
                    # what the REAL gateway records for a deployment that answered 500: a FINISHED, terminal UNKNOWN
                    "terminal_unknown_then_ok": [(1, served, "UNKNOWN"), (2, served, "OBSERVED")],
                    "excess_zero_usage": [(1, served, "ERROR_RESPONSE"), (2, served, "ERROR_RESPONSE"),
                                          (3, served, "OBSERVED")],
                    }.get(b, [(1, served, "OBSERVED")])
            if b in ("dep2_fail_then_ok", "dep3"):
                headers["X-Attempted-Models"] = served
            if b == "env_change":
                fake.envelope["max_attempts"] = 5
            if b != "evidence_missing":
                with fake.lock:
                    fake.dispatches[f"req-{n}"] = rows
                    if b == "evidence_truncated":
                        fake.truncated.add(f"req-{n}")
                    if b == "pending_then_finished":
                        fake.pending[f"req-{n}"] = 2
                    if b == "never_finishes":
                        fake.pending[f"req-{n}"] = 10 ** 6
            usage: dict[str, Any] | None = {"prompt_tokens": 10, "completion_tokens": 5, "total_tokens": 15}
            if b == "slow":
                time.sleep(1.5)
            if b in ("503", "429", "401", "500"):
                self._send(int(b), {"X-Pointsman-Request-ID": f"req-{n}"}, b'{"error":{}}')
                return
            if b == "missing_headers":
                headers.pop("X-Provider-Model")
            if b == "no_usage":
                usage = None
            if b == "estimated_usage":
                usage = {"prompt_tokens": 10, "completion_tokens": 5, "x_pointsman_estimated": True}
            if b == "huge_usage":
                usage = {"prompt_tokens": 10_000_000, "completion_tokens": 10_000_000}
            if b == "drip":                     # headers at once, then the body one byte at a time
                body = json.dumps({"choices": [{"message": {"role": "assistant", "content": "yes"}}],
                                   "usage": {"prompt_tokens": 1, "completion_tokens": 1}}).encode()
                self.send_response(200)
                for k, v in headers.items():
                    self.send_header(k, v)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                for i in range(len(body)):
                    try:
                        self.wfile.write(body[i:i + 1])
                        self.wfile.flush()
                    except OSError:
                        return
                    time.sleep(0.25)
                return
            if b == "drip_headers":              # the status line, then one header byte at a time
                raw = b"X-Provider-Model: model-a\r\nX-Pointsman-Request-ID: r\r\n" * 20
                try:
                    self.wfile.write(b"HTTP/1.0 200 OK\r\n")
                    for i in range(len(raw)):
                        self.wfile.write(raw[i:i + 1])
                        self.wfile.flush()
                        time.sleep(0.05)
                except OSError:
                    pass
                return
            if b == "ladder_unapproved":
                headers["X-Attempted-Models"] = "model-z,model-a"
            if b == "excess_zero_usage":
                usage = {"prompt_tokens": 0, "completion_tokens": 0}   # the money backstop sees no overrun
            if b == "share_overrun":
                usage = {"prompt_tokens": 30, "completion_tokens": 200}   # at model-a: 0.0003 + 0.006 = 0.0063
            if b == "ladder3":
                headers["X-Attempted-Models"] = "model-a,model-b,model-a"
            if b == "malformed":
                self._send(200, headers, b"{not json")
                return
            if b == "oversized":
                self._send(200, headers, b"x" * 300_000)
                return
            doc: dict[str, Any] = {"choices": [{"message": {"role": "assistant", "content": text}}]}
            if usage is not None:
                doc["usage"] = usage
            self._send(200, headers, json.dumps(doc).encode())
    return H


@pytest.fixture
def fake() -> Iterator[Fake]:
    f = Fake()
    srv = ThreadingHTTPServer(("127.0.0.1", 0), handler_for(f))
    f.url = f"http://127.0.0.1:{srv.server_address[1]}"
    t = threading.Thread(target=srv.serve_forever, daemon=True)
    t.start()
    yield f
    srv.shutdown()
    srv.server_close()


# ── fixtures on disk ─────────────────────────────────────────────────────────────────────────────────────

def corpus_lines() -> list[dict[str, Any]]:
    def case(cid: str, split: str, question: str, kind: str = "exact", value: str | None = "yes") -> dict[str, Any]:
        g: dict[str, Any] = {"kind": kind}
        if value is not None:
            g["value"] = value
        return {"id": cid, "split": split, "stratum": "plain",
                "messages": [{"role": "user", "content": question}], "grader": g}
    return [case("d1", "dev", "q-d1"), case("d2", "dev", "q-d2"), case("d3", "dev", "q-d3"),
            case("d4", "dev", "q-d4"), case("h1", "held_out", "q-h1"), case("h2", "held_out", "q-h2")]


def spec_doc(**over: Any) -> dict[str, Any]:
    doc: dict[str, Any] = {
        "schema": "pointsman.live-eval-spec/v1", "stage": "pilot", "frozen": False, "splits": ["dev"],
        "arms": [{"name": "baseline", "model": "quality-group", "candidates": ["model-a", "model-b"],
                  "quality_mode": True}],
        "feedback": {"mode": "none"},
        "request": {"max_tokens": 64, "timeout_seconds": 1.0, "max_response_bytes": 200_000},
        "isolation": {"learning_arms": [], "initial_state": "fresh"},
    }
    doc.update(over)
    return doc


def live_section(**over: Any) -> dict[str, Any]:
    live: dict[str, Any] = {
        "enabled": True, "authorized_by_user": True, "deployment": "http://127.0.0.1:1",
        "candidate_commit": "1ae7cfebff80901f1e9306ce9f6e747449e01de4",
        "candidate_tree": "c189e4231e4d3f6f23b1d4f9e7b6394d0af75f42",
        "corpus_path": "/nonexistent/corpus.jsonl", "corpus_sha256": "0" * 64, "corpus_use_authorized": True,
        "evaluation_spec_sha256": "0" * 64,
        "approved_models_and_versions": [
            {"model": "model-a", "version": "a-2026-10", "input_per_1k": "0.01", "output_per_1k": "0.03"},
            {"model": "model-b", "version": "b-2026-10", "input_per_1k": "0.02", "output_per_1k": "0.06"}],
        "credential_reference_names_only": [KEY_ENV], "billing_owner": "operator", "account_id": "eval-acct",
        "max_total_calls_including_retries_and_assessment": 100, "max_input_tokens": 1_000_000,
        "max_output_tokens": 1_000_000, "max_total_spend_usd_including_reserved_exposure": "5.00",
        "max_unknown_exposure_usd": "1.00", "max_concurrency": 4, "max_wall_minutes": 10,
        "external_judge_enabled": False, "raw_evidence_retention_hours": 0, "automatic_top_up": False,
        "execution_profile": "single_attempt_smoke", "operator_credential_reference": OP_ENV,
        "evaluation_org_id": ORG,
    }
    live.update(over)
    return live


def permit_doc(live: dict[str, Any]) -> dict[str, Any]:
    return {"schema_version": "pointsman-quality-run-permit-v1", "remote": {"enabled": False},
            "live_evaluation": live,
            "deployment_actions": {"production_canary_enabled": False, "endurance_enabled": False,
                                   "merge_enabled": False, "push_enabled": False}}


@dataclass
class Setup:
    permit: str
    spec: str
    out: str
    env: dict[str, str]


def setup(tmp: Path, fake: Fake, *, spec: dict[str, Any] | None = None, corpus: list[dict[str, Any]] | None = None,
          **live_over: Any) -> Setup:
    tmp.mkdir(parents=True, exist_ok=True)
    corpus_path = tmp / "corpus.jsonl"
    corpus_path.write_text("".join(json.dumps(c) + "\n" for c in (corpus or corpus_lines())))
    spec_path = tmp / "spec.json"
    spec_path.write_text(json.dumps(spec or spec_doc()))
    live = live_section(deployment=fake.url, corpus_path=str(corpus_path),
                        corpus_sha256=hashlib.sha256(corpus_path.read_bytes()).hexdigest(),
                        evaluation_spec_sha256=hashlib.sha256(spec_path.read_bytes()).hexdigest())
    live.update(live_over)
    permit_path = tmp / "permit.json"
    permit_path.write_text(json.dumps(permit_doc(live)))
    return Setup(str(permit_path), str(spec_path), str(tmp / "out"), {KEY_ENV: KEY, OP_ENV: OP})


def go(s: Setup, **kw: Any) -> dict[str, Any]:
    return run_live(s.permit, s.spec, s.out, env=s.env, **kw)


def outputs(s: Setup) -> str:
    return "".join(p.read_text() for p in Path(s.out).iterdir())


# ── refusals before any network activity ─────────────────────────────────────────────────────────────────

@pytest.mark.parametrize("override, match", [
    ({"surprise": 1}, "unknown fields"),
    ({"max_total_calls_including_retries_and_assessment": 0}, "outside"),
    ({"max_total_calls_including_retries_and_assessment": 10.0}, "integer"),
    ({"max_total_calls_including_retries_and_assessment": True}, "integer"),
    ({"max_total_spend_usd_including_reserved_exposure": "-1"}, "non-negative"),
    ({"max_total_spend_usd_including_reserved_exposure": "0"}, "positive"),
    ({"max_unknown_exposure_usd": "NaN"}, "finite"),
    ({"max_unknown_exposure_usd": None}, "number"),
    ({"max_unknown_exposure_usd": "9"}, "cannot exceed"),
    ({"max_concurrency": 65}, "outside"),
    ({"automatic_top_up": True}, "top-up"),
    ({"external_judge_enabled": True}, "judge"),
    ({"billing_owner": "tenant"}, "operator"),
    ({"credential_reference_names_only": ["sk-live-abc"]}, "NAME"),
    ({"credential_reference_names_only": [KEY_ENV, "OTHER_KEY"]}, "exactly one"),
    ({"approved_models_and_versions": []}, "at least one"),
    ({"candidate_commit": "1ae7cfeb"}, "wrong form"),
    ({"corpus_use_authorized": False}, "corpus_use_authorized"),
    ({"deployment": "http://user:pw@127.0.0.1:1"}, "bare"),
    ({"deployment": "http://gateway.example.com"}, "https"),
    ({"deployment": "http://10.0.0.5:8080"}, "https"),
])
def test_an_invalid_permit_refuses_before_any_request(tmp_path: Path, fake: Fake, override: dict[str, Any],
                                                      match: str) -> None:
    s = setup(tmp_path, fake, **override)
    with pytest.raises(LiveRefused, match=match):
        go(s)
    assert fake.requests == [] and fake.feedback == []
    assert not Path(s.out).exists()


def test_https_or_loopback_deployments_are_accepted() -> None:
    for url in ("https://gateway.example.com", "http://127.0.0.1:8080", "http://localhost:8080", "http://[::1]:8080"):
        validate_permit(permit_doc(live_section(deployment=url)))


def test_non_finite_json_constants_are_refused(tmp_path: Path, fake: Fake) -> None:
    s = setup(tmp_path, fake)
    text = Path(s.permit).read_text().replace('"max_unknown_exposure_usd": "1.00"', '"max_unknown_exposure_usd": NaN')
    Path(s.permit).write_text(text)
    with pytest.raises(LiveRefused, match="non-finite"):
        go(s)
    assert fake.requests == []


def test_a_deployment_action_in_the_permit_refuses(tmp_path: Path, fake: Fake) -> None:
    s = setup(tmp_path, fake)
    doc = json.loads(Path(s.permit).read_text())
    doc["deployment_actions"]["endurance_enabled"] = True
    Path(s.permit).write_text(json.dumps(doc))
    with pytest.raises(LiveRefused, match="endurance_enabled"):
        go(s)
    assert fake.requests == []


def test_identity_mismatches_refuse_before_any_request(tmp_path: Path, fake: Fake) -> None:
    s = setup(tmp_path / "a", fake, corpus_sha256="1" * 64)
    with pytest.raises(LiveRefused, match="corpus sha256"):
        go(s)
    s = setup(tmp_path / "b", fake, evaluation_spec_sha256="2" * 64)
    with pytest.raises(LiveRefused, match="evaluation spec sha256"):
        go(s)
    assert fake.requests == []


def test_a_missing_credential_reference_refuses_and_no_key_is_read_elsewhere(tmp_path: Path, fake: Fake) -> None:
    s = setup(tmp_path, fake)
    with pytest.raises(LiveRefused, match=KEY_ENV):
        run_live(s.permit, s.spec, s.out, env={"OPENAI_API_KEY": "ambient"})
    assert fake.requests == []


@pytest.mark.parametrize("spec_over, match", [
    ({"splits": ["dev", "held_out"]}, "may not read the held_out"),
    ({"stage": "held_out", "splits": ["held_out"], "frozen": False}, "frozen"),
    ({"stage": "held_out", "splits": ["held_out"], "frozen": True, "feedback": {"mode": "sparse_random", "rate": 0.1}},
     "no feedback"),
    ({"feedback": {"mode": "sparse_random", "rate": 0.1, "training_splits": ["held_out"]}}, "only dev"),
    ({"arms": [{"name": "x", "model": "g", "candidates": ["unlisted"]}]}, "approved"),
    ({"arms": [{"name": "x", "model": "g", "candidates": ["model-a"], "headers": {"Authorization": "x"}}]}, "headers"),
    ({"request": {"max_tokens": 64, "timeout_seconds": 1, "max_response_bytes": 2048, "zero_exposure_statuses": [500]}},
     "door refusals"),
    ({"request": {"max_tokens": 64, "timeout_seconds": 1, "max_response_bytes": 2048, "max_retries": 9}}, "max_retries"),
    ({"extra": 1}, "keys"),
])
def test_an_invalid_spec_refuses_before_any_request(tmp_path: Path, fake: Fake, spec_over: dict[str, Any],
                                                    match: str) -> None:
    s = setup(tmp_path, fake, spec=spec_doc(**spec_over))
    with pytest.raises(LiveRefused, match=match):
        go(s)
    assert fake.requests == []


def test_zero_unknown_exposure_is_a_strict_limit_not_a_missing_value(tmp_path: Path, fake: Fake) -> None:
    validate_permit(permit_doc(live_section(max_unknown_exposure_usd=0)))      # accepted
    fake.behaviours = ["no_usage"]
    s = setup(tmp_path, fake, max_unknown_exposure_usd="0")
    r = go(s)
    assert len(fake.requests) == 1                    # the first uncertain call stops the run
    assert r["status"] == "INCOMPLETE" and r["stop_reasons"] == ["unknown_exposure_limit"]
    assert r["arms"]["baseline"]["quality"]["not_run"] == 3


# ── the healthy path ─────────────────────────────────────────────────────────────────────────────────────

def test_a_complete_run_records_what_the_gateway_served_and_writes_no_text_or_key(tmp_path: Path, fake: Fake) -> None:
    fake.answers = {"q-d1": "yes", "q-d2": "yes", "q-d3": "no", "q-d4": "yes"}
    s = setup(tmp_path, fake)
    r = go(s)
    assert r["status"] == "COMPLETE" and r["mode"] == "live" and r["stop_reasons"] == []
    q = r["arms"]["baseline"]["quality"]
    assert (q["planned"], q["success"], q["quality_failure"], q["not_run"]) == (4, 3, 1, 0)
    assert q["success_rate_all_planned"]["method"] == "clopper-pearson-95"
    assert r["arms"]["baseline"]["served_models"] == {"model-a": 4}
    assert r["arms"]["baseline"]["quality_routes"] == {"qualified; profile=p1; policy=1": 4}
    # 10 prompt + 5 completion tokens at model-a's approved rates, per call: 0.0001 + 0.00015
    assert r["budget"]["settled_usd"] == "0.001" and r["budget"]["unknown_exposure_usd"] == "0"
    assert r["budget"]["outstanding_usd"] == "0" and r["budget"]["calls"] == 4
    assert len(fake.requests) == 4
    sent = fake.requests[0]
    assert sent["headers"]["authorization"] == f"Bearer {KEY}"
    assert sent["headers"]["x-cache-control"] == "no-store"     # evaluator calls never use or fill the cache
    assert sent["body"]["model"] == "quality-group" and sent["body"]["max_tokens"] == 64
    text = outputs(s)
    assert KEY not in text and "q-d1" not in text and '"yes"' not in text
    assert hashlib.sha256(b"yes").hexdigest() not in text and hashlib.sha256(b"no").hexdigest() not in text
    results = [json.loads(x) for x in (Path(s.out) / JOURNAL).read_text().splitlines()]
    assert {x["request_id"] for x in results if x["type"] == "case_result"} == {"req-1", "req-2", "req-3", "req-4"}


def test_concurrency_never_exceeds_the_spec(tmp_path: Path, fake: Fake) -> None:
    fake.behaviours = ["ok"]
    spec = spec_doc(request={"max_tokens": 8, "timeout_seconds": 2, "max_response_bytes": 4096, "concurrency": 2})
    corpus = [dict(c, id=f"c{i}", split="dev") for i, c in enumerate(corpus_lines() * 3)]
    s = setup(tmp_path, fake, spec=spec, corpus=corpus)
    assert go(s)["status"] == "COMPLETE"
    assert 1 <= fake.max_in_flight <= 2


def test_format_only_cases_never_count_as_quality(tmp_path: Path, fake: Fake) -> None:
    fake.answers = {"q-d1": '{"a":1}', "q-d2": "yes"}
    corpus = [dict(corpus_lines()[0], grader={"kind": "json_format"}), corpus_lines()[1]]
    s = setup(tmp_path, fake, corpus=corpus)
    r = go(s)["arms"]["baseline"]
    assert r["quality"]["planned"] == 1 and r["quality"]["success"] == 1
    assert r["format_only_not_quality"] == {"planned": 1, "format_pass": 1, "format_fail": 0,
                                            "service_failure": 0, "not_run": 0}


# ── limits and exposure ──────────────────────────────────────────────────────────────────────────────────

def test_the_call_limit_stops_the_run_and_unrun_cases_stay_in_the_denominator(tmp_path: Path, fake: Fake) -> None:
    s = setup(tmp_path, fake, max_total_calls_including_retries_and_assessment=2,
              spec=spec_doc(request={"max_tokens": 64, "timeout_seconds": 1, "max_response_bytes": 4096,
                                     "concurrency": 1}))
    fake.answers = {f"q-d{i}": "yes" for i in range(1, 5)}
    r = go(s)
    assert len(fake.requests) == 2
    assert r["status"] == "INCOMPLETE" and r["stop_reasons"] == ["call_limit"]
    q = r["arms"]["baseline"]["quality"]
    assert (q["success"], q["not_run"], q["planned"]) == (2, 2, 4)
    assert q["success_rate_all_planned"]["n"] == 4         # never 2/2 = a cherry-picked 100 %


def test_the_spend_limit_refuses_a_reservation_before_sending(tmp_path: Path, fake: Fake) -> None:
    # one reservation: (32 + 16 + 4 + 4 bytes) * 0.02/1k + 64 * 0.06/1k at model-b's price = 0.00496 USD
    s = setup(tmp_path, fake, max_total_spend_usd_including_reserved_exposure="0.005", max_unknown_exposure_usd="0",
              spec=spec_doc(request={"max_tokens": 64, "timeout_seconds": 1, "max_response_bytes": 4096,
                                     "concurrency": 1}))
    r = go(s)
    assert len(fake.requests) == 1          # the second: 0.00025 settled + 0.00496 reserved > 0.005
    assert r["stop_reasons"] == ["spend_limit"] and r["status"] == "INCOMPLETE"


@pytest.mark.parametrize("behaviour, cls", [
    ("slow", "client_timeout"), ("malformed", "malformed_response"), ("oversized", "oversized_response"),
    ("missing_headers", "missing_route_headers"), ("500", "http_error"),
])
def test_service_failures_keep_full_exposure_and_are_not_quality_failures(tmp_path: Path, fake: Fake,
                                                                          behaviour: str, cls: str) -> None:
    fake.behaviours = [behaviour]
    s = setup(tmp_path, fake, corpus=corpus_lines()[:1])
    r = go(s)
    q = r["arms"]["baseline"]["quality"]
    assert q["service_failure"] == {cls: 1} and q["quality_failure"] == 0 and q["success"] == 0
    assert q["success_rate_all_planned"]["n"] == 1          # the failure stays in the denominator
    assert r["budget"]["unknown_exposure_usd"] == "0.00496"  # never zero for an uncertain outcome


def test_estimated_usage_is_unknown_exposure_not_a_settled_cost(tmp_path: Path, fake: Fake) -> None:
    fake.behaviours = ["estimated_usage"]
    r = go(setup(tmp_path, fake, corpus=corpus_lines()[:1]))
    assert r["budget"]["settled_usd"] == "0" and r["budget"]["unknown_exposure_usd"] == "0.00496"


def test_a_door_refusal_is_zero_exposure_and_a_retryable_error_keeps_its_exposure(tmp_path: Path, fake: Fake) -> None:
    fake.behaviours = ["401"]
    r = go(setup(tmp_path / "a", fake, corpus=corpus_lines()[:1]))
    assert r["budget"]["unknown_exposure_usd"] == "0" and r["budget"]["calls"] == 1
    fake.requests.clear()
    fake.behaviours = ["503", "ok"]
    fake.answers = {"q-d1": "yes"}
    spec = spec_doc(request={"max_tokens": 64, "timeout_seconds": 1, "max_response_bytes": 4096, "max_retries": 1})
    r = go(setup(tmp_path / "b", fake, corpus=corpus_lines()[:1], spec=spec))
    assert r["arms"]["baseline"]["quality"]["success"] == 1 and r["budget"]["calls"] == 2
    assert r["budget"]["unknown_exposure_usd"] == "0.00496"     # the 503 attempt may have been billed


def test_a_served_model_outside_the_arm_stops_the_run(tmp_path: Path, fake: Fake) -> None:
    fake.behaviours = ["wrong_model"]
    r = go(setup(tmp_path, fake, spec=spec_doc(request={"max_tokens": 64, "timeout_seconds": 1,
                                                        "max_response_bytes": 4096, "concurrency": 1})))
    assert r["stop_reasons"] == ["unapproved_served_model"] and len(fake.requests) == 1
    assert r["arms"]["baseline"]["quality"]["service_failure"] == {"unapproved_served_model": 1}


def test_usage_above_the_reservation_is_an_overrun_that_stops_the_run(tmp_path: Path, fake: Fake) -> None:
    fake.behaviours = ["huge_usage"]
    r = go(setup(tmp_path, fake, max_total_spend_usd_including_reserved_exposure="10000",
                 spec=spec_doc(request={"max_tokens": 64, "timeout_seconds": 1, "max_response_bytes": 4096,
                                        "concurrency": 1})))
    assert "bound_overrun" in r["stop_reasons"] and len(fake.requests) == 1
    assert r["budget"]["overruns"] == 1


def test_one_attempt_above_its_share_is_an_overrun_even_inside_the_total(tmp_path: Path, fake: Fake) -> None:
    # Two upstream attempts reserved (2 x 0.00496); the served attempt alone bills 0.0063 > its 0.00496 share.
    fake.behaviours = ["share_overrun"]
    fake.envelope["max_attempts"] = 2
    spec = spec_doc(request={"max_tokens": 64, "timeout_seconds": 1, "max_response_bytes": 4096, "concurrency": 1,
                             "max_upstream_attempts": 2})
    r = go(setup(tmp_path, fake, corpus=corpus_lines()[:1], spec=spec, execution_profile="multi_attempt"))
    assert r["stop_reasons"] == ["bound_overrun"]


def test_a_dripping_response_is_bounded_by_the_total_timeout(tmp_path: Path, fake: Fake) -> None:
    # every byte arrives within the per-read timeout, but the whole body takes ~20 s against a 1 s request timeout
    fake.behaviours = ["drip"]
    t = time.monotonic()
    r = go(setup(tmp_path, fake, corpus=corpus_lines()[:1]))
    assert time.monotonic() - t < 6
    assert r["arms"]["baseline"]["quality"]["service_failure"] == {"client_timeout": 1}
    assert r["budget"]["unknown_exposure_usd"] == "0.00496"


def test_dripping_headers_are_bounded_by_the_total_timeout(tmp_path: Path, fake: Fake) -> None:
    fake.behaviours = ["drip_headers"]
    t = time.monotonic()
    r = go(setup(tmp_path, fake, corpus=corpus_lines()[:1]))
    assert time.monotonic() - t < 6
    assert r["arms"]["baseline"]["quality"]["service_failure"] == {"client_timeout": 1}


def test_a_fallback_rung_outside_the_approved_candidates_stops_the_run(tmp_path: Path, fake: Fake) -> None:
    fake.behaviours = ["ladder_unapproved"]
    fake.envelope["max_attempts"] = 2
    spec = spec_doc(request={"max_tokens": 64, "timeout_seconds": 1, "max_response_bytes": 4096, "concurrency": 1,
                             "max_upstream_attempts": 2})
    r = go(setup(tmp_path, fake, corpus=corpus_lines()[:1], spec=spec, execution_profile="multi_attempt"))
    assert r["stop_reasons"] == ["unapproved_attempted_model"]
    assert r["budget"]["unknown_exposure_usd"] == "0.00992"     # nothing about the unapproved rung is assumed


# ── F1 (review 23): attempts are settled from the gateway's recorded attempts, never from header NAMES ─────────

def multi(tmp: Path, fake: Fake, k: int, **kw: Any) -> Setup:
    fake.envelope["max_attempts"] = k
    spec = spec_doc(request={"max_tokens": 64, "timeout_seconds": 1, "max_response_bytes": 4096, "concurrency": 1,
                             "max_upstream_attempts": k})
    return setup(tmp, fake, corpus=corpus_lines()[:1], spec=spec, execution_profile="multi_attempt", **kw)


def test_three_deployments_of_one_model_keep_both_failed_attempts_as_exposure(tmp_path: Path, fake: Fake) -> None:
    # the header says "model-a" once; the gateway recorded three physical attempts, two failed (possibly billed)
    fake.behaviours = ["dep3"]
    fake.answers = {"q-d1": "yes"}
    r = go(multi(tmp_path, fake, 3))
    assert r["arms"]["baseline"]["quality"]["success"] == 1
    # served attempt priced exactly (0.00025); each failed attempt keeps its share of the 3-attempt reservation
    assert r["budget"]["settled_usd"] == "0.00025"
    assert r["budget"]["unknown_exposure_usd"] == "0.00992"     # 2 x 0.00496, never released by a name count


def test_an_uncertain_failed_attempt_then_success_is_not_released(tmp_path: Path, fake: Fake) -> None:
    fake.behaviours = ["dep2_fail_then_ok"]
    r = go(multi(tmp_path, fake, 2))
    assert r["budget"]["settled_usd"] == "0.00025" and r["budget"]["unknown_exposure_usd"] == "0.00496"
    assert r["stop_reasons"] == []


def test_a_finished_unknown_attempt_is_terminal_exposure_and_not_waited_on(tmp_path: Path, fake: Fake) -> None:
    # found by the Java-route integration: the gateway finishes a 500'd attempt as UNKNOWN; it is never "pending"
    fake.behaviours = ["terminal_unknown_then_ok"]
    t = time.monotonic()
    r = go(multi(tmp_path, fake, 2))
    assert time.monotonic() - t < 5                    # no 15 s wait for an UNKNOWN that will never change
    assert r["budget"]["settled_usd"] == "0.00025" and r["budget"]["unknown_exposure_usd"] == "0.00496"
    assert r["stop_reasons"] == []


def test_an_unfinished_attempt_is_waited_for_then_settled(tmp_path: Path, fake: Fake) -> None:
    fake.behaviours = ["pending_then_finished"]
    r = go(setup(tmp_path, fake, corpus=corpus_lines()[:1]))
    assert r["stop_reasons"] == [] and r["budget"]["settled_usd"] == "0.00025"


def test_an_attempt_that_never_finishes_keeps_the_whole_reservation(tmp_path: Path, fake: Fake, monkeypatch: pytest.MonkeyPatch) -> None:
    import policy_service.sparse_eval.live_envelope as le
    real = le.find_attempts
    monkeypatch.setattr(le, "find_attempts", lambda *a, **k: real(*a[:5], 1.0, *a[6:], **k))   # a short wait
    fake.behaviours = ["never_finishes"]
    r = go(setup(tmp_path, fake, corpus=corpus_lines()[:1]))
    assert "attempt_evidence_missing" in r["stop_reasons"]
    assert r["budget"]["settled_usd"] == "0" and r["budget"]["unknown_exposure_usd"] == "0.00496"


def test_a_proven_not_sent_retry_costs_nothing(tmp_path: Path, fake: Fake) -> None:
    fake.behaviours = ["not_sent_then_ok"]
    r = go(setup(tmp_path, fake, corpus=corpus_lines()[:1]))
    assert r["budget"]["settled_usd"] == "0.00025" and r["budget"]["unknown_exposure_usd"] == "0"


@pytest.mark.parametrize("behaviour, stop", [("evidence_missing", "attempt_evidence_missing"),
                                             ("evidence_truncated", "attempt_evidence_missing")])
def test_absent_or_truncated_attempt_history_keeps_the_whole_reservation(tmp_path: Path, fake: Fake,
                                                                        behaviour: str, stop: str) -> None:
    fake.behaviours = [behaviour]
    r = go(multi(tmp_path, fake, 3))
    assert stop in r["stop_reasons"] and r["status"] == "INCOMPLETE"
    assert r["budget"]["settled_usd"] == "0" and r["budget"]["unknown_exposure_usd"] == "0.01488"   # all 3 shares


def test_a_disallowed_intermediate_model_stops_further_calls(tmp_path: Path, fake: Fake) -> None:
    # the header does not even name it: only the recorded attempts reveal it (after the fact, never prevented)
    fake.behaviours = ["intermediate_unapproved"]
    s = multi(tmp_path, fake, 2)
    s2 = Setup(s.permit, s.spec, s.out, s.env)
    corpus = corpus_lines()[:3]
    s2 = setup(tmp_path / "b", fake, corpus=corpus, execution_profile="multi_attempt",
               spec=spec_doc(request={"max_tokens": 64, "timeout_seconds": 1, "max_response_bytes": 4096,
                                      "concurrency": 1, "max_upstream_attempts": 2}))
    n0 = len(fake.requests)
    r = go(s2)
    assert "unapproved_attempted_model" in r["stop_reasons"] and len(fake.requests) - n0 == 1
    assert r["budget"]["unknown_exposure_usd"] == "0.00496"     # the unapproved attempt is exposure, never priced


def test_excess_attempts_stop_even_when_the_money_adds_up(tmp_path: Path, fake: Fake) -> None:
    # 3 sent attempts against 2 reserved, the served one free: actual 0 + 2 shares == the reservation, so the
    # ledger's overrun backstop is silent - only the explicit attempt count can stop this (mutant BR12)
    fake.behaviours = ["excess_zero_usage"]
    r = go(multi(tmp_path, fake, 2))
    assert "attempts_exceed_reservation" in r["stop_reasons"] and r["status"] == "INCOMPLETE"
    assert r["budget"]["overruns"] == 0


def test_more_recorded_attempts_than_reserved_stops_the_run(tmp_path: Path, fake: Fake) -> None:
    fake.behaviours = ["excess"]                    # NOT_SENT + 2 sent against 1 reserved
    r = go(setup(tmp_path, fake, corpus=corpus_lines()[:1]))
    assert "attempts_exceed_reservation" in r["stop_reasons"] or "bound_overrun" in r["stop_reasons"]
    assert r["status"] == "INCOMPLETE"


@pytest.mark.parametrize("env_over, match", [
    ({"max_attempts": 3}, "single_attempt_smoke needs"),
    ({"jev": True}, "Jev"),
    ({"cascade": True}, "cascade"),
    ({"aux": True}, "auxiliary account"),
])
def test_an_unsupported_envelope_refuses_before_any_request(tmp_path: Path, fake: Fake, env_over: dict[str, Any],
                                                           match: str) -> None:
    fake.envelope.update(env_over)
    with pytest.raises(LiveRefused, match=match):
        go(setup(tmp_path, fake))
    assert fake.requests == []


def test_a_multi_attempt_envelope_wider_than_the_reservation_refuses(tmp_path: Path, fake: Fake) -> None:
    fake.envelope["max_attempts"] = 5
    with pytest.raises(LiveRefused, match="only 2 are reserved"):
        go(setup(tmp_path, fake, execution_profile="multi_attempt",
                 spec=spec_doc(request={"max_tokens": 64, "timeout_seconds": 1, "max_response_bytes": 4096,
                                        "max_upstream_attempts": 2})))
    assert fake.requests == []


def test_an_unreadable_envelope_refuses_and_a_wrong_operator_credential_refuses(tmp_path: Path, fake: Fake) -> None:
    s = setup(tmp_path, fake)
    with pytest.raises(LiveRefused, match="not verifiable"):
        run_live(s.permit, s.spec, s.out, env={KEY_ENV: KEY, OP_ENV: "viewer:wrong"})
    with pytest.raises(LiveRefused, match=OP_ENV):
        run_live(s.permit, s.spec, s.out, env={KEY_ENV: KEY})
    assert fake.requests == []


def test_an_envelope_change_during_the_run_invalidates_it(tmp_path: Path, fake: Fake) -> None:
    fake.behaviours = ["env_change", "ok"]
    r = go(setup(tmp_path, fake))
    assert "envelope_changed" in r["stop_reasons"] and r["status"] == "INCOMPLETE"


def test_a_wall_clock_deadline_is_incomplete(tmp_path: Path, fake: Fake) -> None:
    s = setup(tmp_path, fake)
    ticks = iter([0.0] + [0.0] * 2 + [10_000.0] * 100)
    r = run_live(s.permit, s.spec, s.out, env=s.env, clock=lambda: next(ticks))
    assert r["status"] == "INCOMPLETE" and r["stop_reasons"] == ["wall_time_limit"]


# ── crash safety ─────────────────────────────────────────────────────────────────────────────────────────

def crash_after_first_reserve() -> Hooks:
    def boom(attempt_id: str) -> None:
        raise SimulatedCrash(attempt_id)
    return Hooks(after_reserve=boom)


def test_an_interrupted_attempt_is_unknown_exposure_on_resume(tmp_path: Path, fake: Fake) -> None:
    fake.answers = {f"q-d{i}": "yes" for i in range(1, 5)}
    spec = spec_doc(request={"max_tokens": 64, "timeout_seconds": 1, "max_response_bytes": 4096, "concurrency": 1})
    s = setup(tmp_path, fake, spec=spec)
    with pytest.raises(SimulatedCrash):
        go(s, hooks=crash_after_first_reserve())
    assert fake.requests == []                         # crashed between the durable reserve and the send
    r = go(s)
    assert r["budget"]["interrupted_on_resume"] == 1
    assert r["budget"]["unknown_exposure_usd"] == "0.00496"
    assert r["status"] == "COMPLETE" and r["budget"]["calls"] == 5
    assert r["arms"]["baseline"]["quality"]["success"] == 4
    assert len(fake.requests) == 4                     # completed cases are never re-sent


def test_a_resumed_run_does_not_resend_finished_cases_or_double_settle(tmp_path: Path, fake: Fake) -> None:
    s = setup(tmp_path, fake, corpus=corpus_lines()[:2])
    first = go(s)
    journal = Path(s.out) / JOURNAL
    settle = next(line for line in journal.read_text().splitlines() if '"settle"' in line)
    with journal.open("a") as f:
        f.write(settle + "\n")                         # a duplicate settlement delivered twice
    again = go(s)
    assert len(fake.requests) == 2
    assert again["budget"]["duplicate_settlements_ignored"] == 1
    assert again["budget"]["settled_usd"] == first["budget"]["settled_usd"]


def test_a_torn_final_journal_line_is_repaired_and_a_corrupt_one_refuses(tmp_path: Path, fake: Fake) -> None:
    s = setup(tmp_path, fake, corpus=corpus_lines()[:1])
    go(s)
    journal = Path(s.out) / JOURNAL
    with journal.open("a") as f:
        f.write('{"type": "settle", "attem')
    assert go(s)["journal_torn_tail_repaired"] is True
    lines = journal.read_text().splitlines()
    lines.insert(1, "{broken")
    journal.write_text("\n".join(lines) + "\n")
    with pytest.raises(LiveRefused, match="corrupt"):
        go(s)


def test_a_resume_does_not_restart_the_wall_clock_limit(tmp_path: Path, fake: Fake) -> None:
    spec = spec_doc(request={"max_tokens": 64, "timeout_seconds": 1, "max_response_bytes": 4096, "concurrency": 1})
    s = setup(tmp_path, fake, spec=spec, max_wall_minutes=10)
    with pytest.raises(SimulatedCrash):
        run_live(s.permit, s.spec, s.out, env=s.env, hooks=crash_after_first_reserve(), clock=lambda: 1000.0)
    # resumed 11 minutes after the FIRST start: the 10-minute limit has passed, nothing more is sent
    r = run_live(s.permit, s.spec, s.out, env=s.env, clock=lambda: 1000.0 + 11 * 60)
    assert r["stop_reasons"] == ["wall_time_limit"] and fake.requests == []


def test_a_journal_from_another_identity_refuses_to_resume(tmp_path: Path, fake: Fake) -> None:
    s = setup(tmp_path, fake, corpus=corpus_lines()[:1])
    go(s)
    other = setup(tmp_path / "other", fake, corpus=corpus_lines()[:2])
    with pytest.raises(LiveRefused, match="different run identity"):
        run_live(other.permit, other.spec, s.out, env=s.env)


# ── feedback: separate from quality, never from held-out ─────────────────────────────────────────────────

def feedback_run(tmp: Path, fake: Fake, feedback: dict[str, Any]) -> dict[str, Any]:
    fake.answers = {"q-d1": "yes", "q-d2": "no", "q-d3": "yes", "q-d4": "no"}
    fake.feedback.clear()
    return go(setup(tmp, fake, spec=spec_doc(feedback=feedback)))


def test_no_feedback_sends_none(tmp_path: Path, fake: Fake) -> None:
    feedback_run(tmp_path, fake, {"mode": "none"})
    assert fake.feedback == []


def test_sparse_random_feedback_rates_what_the_grader_saw(tmp_path: Path, fake: Fake) -> None:
    r = feedback_run(tmp_path, fake, {"mode": "sparse_random", "rate": 1.0, "seed": 7})
    ratings = sorted(f["body"]["rating"] for f in fake.feedback)
    assert ratings == [-1, -1, 1, 1]
    assert all(f["body"]["decision_id"].startswith("dec-") for f in fake.feedback)
    assert r["feedback"]["results"] == {"acknowledged_202": 4}
    assert r["feedback"]["applied"].startswith("unknown")


def test_biased_feedback_follows_the_declared_mechanism(tmp_path: Path, fake: Fake) -> None:
    feedback_run(tmp_path, fake, {"mode": "biased", "satisfied_rate": 0.0, "dissatisfied_rate": 1.0, "seed": 7})
    assert sorted(f["body"]["rating"] for f in fake.feedback) == [-1, -1]


def test_quality_is_measured_the_same_whatever_feedback_the_learner_gets(tmp_path: Path, fake: Fake) -> None:
    runs = [feedback_run(tmp_path / m, fake, fb) for m, fb in
            (("n", {"mode": "none"}), ("s", {"mode": "sparse_random", "rate": 0.5, "seed": 3}),
             ("b", {"mode": "biased", "satisfied_rate": 0.1, "dissatisfied_rate": 0.9, "seed": 3}))]
    assert len({json.dumps(r["arms"]["baseline"]["quality"], sort_keys=True) for r in runs}) == 1


def test_a_held_out_case_can_never_produce_training_feedback(fake: Fake) -> None:
    permit = validate_permit(permit_doc(live_section()))
    spec = parse_spec(spec_doc(feedback={"mode": "sparse_random", "rate": 1.0}), permit)
    held = Case("h1", "held_out", "plain", (("user", "q"),), Grader("exact", "yes"))
    arm = Arm("baseline", "g", {}, False, ("model-a",))
    with pytest.raises(LeakageRefused):
        feedback_rating(held, arm, True, spec)


def test_a_held_out_stage_reads_only_held_out_and_sends_no_feedback(tmp_path: Path, fake: Fake) -> None:
    fake.answers = {"q-h1": "yes", "q-h2": "yes"}
    s = setup(tmp_path, fake, spec=spec_doc(stage="held_out", splits=["held_out"], frozen=True))
    r = go(s)
    assert r["status"] == "COMPLETE" and r["planned"] == 2
    assert {q["body"]["messages"][0]["content"] for q in fake.requests} == {"q-h1", "q-h2"}
    assert fake.feedback == [] and r["feedback"]["held_out_feedback"] == 0


# ── structure and CLI ────────────────────────────────────────────────────────────────────────────────────

def test_the_live_runner_computes_no_route() -> None:
    root = Path(__file__).resolve().parents[1] / "policy_service" / "sparse_eval"
    for name in ("live_runner.py", "live_contract.py"):
        source = (root / name).read_text()
        for forbidden in ("learners", "ThompsonPolicy", "LinTSPolicy", "select(", "pick(", "from .runner",
                          "thompson_registry"):
            assert forbidden not in source, (name, forbidden)


def test_cli_exit_codes(tmp_path: Path, fake: Fake, monkeypatch: pytest.MonkeyPatch,
                        capsys: pytest.CaptureFixture[str]) -> None:
    monkeypatch.setenv(KEY_ENV, KEY)
    monkeypatch.setenv(OP_ENV, OP)
    s = setup(tmp_path / "ok", fake, corpus=corpus_lines()[:1])
    assert cli.main(["--mode", "live", "--permit", s.permit, "--live-spec", s.spec, "--out", s.out]) == 0
    s = setup(tmp_path / "inc", fake, max_total_calls_including_retries_and_assessment=1)
    assert cli.main(["--mode", "live", "--permit", s.permit, "--live-spec", s.spec, "--out", s.out]) == 3
    assert cli.main(["--mode", "live", "--permit", s.permit, "--out", s.out]) == 2
    assert cli.main(["--mode", "live", "--permit", str(tmp_path / "none.json"), "--live-spec", s.spec,
                     "--out", s.out]) == 2


# ── review 36: quality-guarded arms need an evaluable policy; calibration is its own frozen split ──────────

@pytest.mark.parametrize("env_over, match", [({"policy_version": None}, "active, unexpired"),
                                             ({"policy_expired": True}, "active, unexpired"),
                                             ({"quality": False}, "active, unexpired")])
def test_a_quality_arm_refuses_without_an_active_unexpired_policy(tmp_path: Path, fake: Fake,
                                                                  env_over: dict[str, Any], match: str) -> None:
    fake.envelope.update(env_over)
    s = setup(tmp_path, fake)       # the default arm is quality_mode: true
    with pytest.raises(LiveRefused, match=match):
        go(s)
    assert fake.requests == []


def test_a_non_quality_arm_runs_without_a_policy(tmp_path: Path, fake: Fake) -> None:
    fake.envelope.update({"policy_version": None})
    s = setup(tmp_path, fake, spec=spec_doc(arms=[{"name": "pinned", "model": "model-a", "candidates": ["model-a"]}]))
    assert go(s)["status"] == "COMPLETE"


def fake_registry_rows(changed: bool = False) -> list[dict[str, Any]]:
    return [{"id": "r-a", "model_id": "model-a", "provider_name": "openai",
             "updated_at": "2026-10-07T00:00:01Z" if changed else "2026-10-07T00:00:00Z"},
            {"id": "r-b", "model_id": "model-b", "provider_name": "openai", "updated_at": "2026-10-07T00:00:00Z"}]


# the permit's approved versions (live_section): an epoch must evaluate exactly these model@version identities
VERSIONS = {"model-a": "a-2026-10", "model-b": "b-2026-10"}
CAL_EPOCH = {"id": "ep-1", "spec_sha256": "s" * 64,
             "registry_sha256": registry_identity(fake_registry_rows(), {"model-a"})[1]}


def default_epoch(tasks: Any = None, models: tuple[str, ...] = ("model-a",), status: str = "REGISTERED",
                  versions: dict[str, str] | None = None) -> dict[str, Any]:
    tasks = tasks if tasks is not None else [{"task_id": f"k{i}", "group": "plain"} for i in range(3)]
    v = versions or VERSIONS
    return {"id": "ep-1", "status": status, "spec_sha256": "s" * 64, "adjudicated_at": None,
            "spec": {"baseline": {"model": models[0], "model_version": v.get(models[0])},
                     "candidates": [{"model": m, "model_version": v.get(m)} for m in models[1:]],
                     "manifest": {"tasks": tasks}}}


def calibration_corpus() -> list[dict[str, Any]]:
    return corpus_lines() + [{"id": f"k{i}", "split": "calibration", "stratum": "plain",
                              "messages": [{"role": "user", "content": f"q-k{i}"}],
                              "grader": {"kind": "exact", "value": "yes"}} for i in range(3)]


@pytest.mark.parametrize("spec_over, match", [
    ({"stage": "calibration", "splits": ["calibration"], "frozen": False}, "frozen"),
    ({"stage": "calibration", "splits": ["calibration", "dev"], "frozen": True}, "exactly the calibration"),
    ({"stage": "pilot", "splits": ["dev", "calibration"]}, "may not read the calibration"),
    ({"stage": "calibration", "splits": ["calibration"], "frozen": True, "calibration_epoch": CAL_EPOCH}, "pin exactly one model"),
    ({"stage": "calibration", "splits": ["calibration"], "frozen": True, "feedback": {"mode": "sparse_random", "rate": 0.5},
      "arms": [{"name": "a", "model": "model-a", "candidates": ["model-a"]}], "calibration_epoch": CAL_EPOCH}, "no feedback"),
    ({"stage": "calibration", "splits": ["calibration"], "frozen": True,
      "arms": [{"name": "a", "model": "model-a", "candidates": ["model-a"]}]}, "calibration_epoch"),
    ({"stage": "pilot", "splits": ["dev"], "calibration_epoch": CAL_EPOCH}, "only a calibration stage"),
])
def test_calibration_stage_rules(tmp_path: Path, fake: Fake, spec_over: dict[str, Any], match: str) -> None:
    s = setup(tmp_path, fake, spec=spec_doc(**spec_over), corpus=calibration_corpus())
    with pytest.raises(LiveRefused, match=match):
        go(s)
    assert fake.requests == []


def test_a_calibration_stage_reads_only_calibration_cases_per_pinned_model(tmp_path: Path, fake: Fake) -> None:
    # one pinned arm: the fake serves model-a whatever is requested (a second pinned arm would correctly stop the run as
    # an unexpected-model attempt)
    arms = [{"name": "a", "model": "model-a", "candidates": ["model-a"]}]
    fake.answers = {f"q-k{i}": "yes" for i in range(3)}
    s = setup(tmp_path, fake, spec=spec_doc(stage="calibration", splits=["calibration"], frozen=True, arms=arms,
                                            calibration_epoch=CAL_EPOCH), corpus=calibration_corpus())
    r = go(s)
    assert r["status"] == "COMPLETE" and r["planned"] == 3, (r["status"], r["stop_reasons"])
    sent = {q["body"]["messages"][0]["content"] for q in fake.requests}
    assert sent == {"q-k0", "q-k1", "q-k2"}


def test_an_unreadable_promoted_policy_refuses_before_any_request(tmp_path: Path, fake: Fake) -> None:
    fake.envelope["policy_version"] = 99
    fake.envelope["policy_doc"] = None
    s = setup(tmp_path, fake)
    with pytest.raises(LiveRefused, match="promoted quality policy"):
        go(s)
    assert fake.requests == []



# E-2 batch 47: the REAL gateway returns the promoted policy's `document` as a JSON-encoded STRING (the stored text,
# QualityPolicyVersion.getDocument), not an object; every fake above served an object, so the first real held-out run was
# refused before dispatch ("promoted quality policy 1 unreadable (status 200)").
POLICY_OBJ = {"profiles": [{"id": "p1", "group": "quality-group", "baseline": "model-b", "baseline_fallbacks": [],
                            "qualified": [{"model": "model-a"}]}]}


def test_a_policy_document_served_as_a_json_string_is_read_and_recorded(tmp_path: Path, fake: Fake) -> None:
    fake.answers = {"q-d1": "yes"}
    fake.envelope["policy_doc"] = json.dumps(POLICY_OBJ)          # the shape the real gateway returns
    s = setup(tmp_path, fake)
    r = go(s)
    assert r["status"] == "COMPLETE", (r["status"], r["stop_reasons"])
    saved = json.loads((Path(s.out) / "quality-policy.json").read_text())
    assert saved == POLICY_OBJ                                     # the parsed document, canonical, not the string
    rec = [json.loads(x) for x in (Path(s.out) / JOURNAL).read_text().splitlines() if '"quality_policy"' in x][0]
    assert rec["sha256"] == hashlib.sha256(json.dumps(POLICY_OBJ, sort_keys=True, separators=(",", ":"))
                                           .encode()).hexdigest()


@pytest.mark.parametrize("document", ["not json", json.dumps([1, 2]), json.dumps("a string"), "", 7])
def test_a_policy_document_that_is_not_an_object_refuses_before_any_request(tmp_path: Path, fake: Fake,
                                                                           document: Any) -> None:
    fake.envelope["policy_doc"] = document
    s = setup(tmp_path, fake)
    with pytest.raises(LiveRefused, match="promoted quality policy"):
        go(s)
    assert fake.requests == []


def test_the_learner_state_of_the_evaluation_org_is_recorded_before_and_after(tmp_path: Path, fake: Fake) -> None:
    fake.answers = {"q-d1": "yes"}
    s = setup(tmp_path, fake)
    assert go(s)["status"] == "COMPLETE"
    recs = [json.loads(x) for x in (Path(s.out) / JOURNAL).read_text().splitlines()]
    states = [r for r in recs if r.get("type") == "learner_state"]
    assert [r["phase"] for r in states] == ["before", "after"]
    # read 1 is the isolation preflight, read 3 the final envelope recheck's isolation check; the record then reads
    # the gateway's own field names
    assert [r["version"] for r in states] == [2, 4] and states[0]["workloads"][0]["sampling_key"] == f"{ORG}:chat|ls=ts2"
    assert [r["params_version"] for r in recs if r.get("type") == "isolation_check"] == [3]
    assert states[0]["lints_key_count"] == 0
    iso = [r for r in recs if r.get("type") == "isolation"]
    assert len(iso) == 1 and iso[0]["org"] == ORG and iso[0]["fresh"] is True and iso[0]["params_version"] == 1


# ── A8a: experiment isolation (accountable-bandit campaign, 17 Oct 2026) ─────────────────────────────────

def two_arms(learning: list[str], initial: str = "fresh") -> dict[str, Any]:
    return spec_doc(arms=[
        {"name": "learner", "model": "bandit-group", "candidates": ["model-a", "model-b"]},
        {"name": "pinned", "model": "model-a", "candidates": ["model-a"]}],
        isolation={"learning_arms": learning, "initial_state": initial})


def test_two_learning_arms_in_one_organization_are_refused_before_anything_is_sent(tmp_path: Path, fake: Fake) -> None:
    """The control that INTENTIONALLY shares a namespace: both arms would train one posterior per task."""
    s = setup(tmp_path, fake, spec=two_arms(["learner", "pinned"]))
    with pytest.raises(LiveRefused, match="shared_learning_namespace"):
        go(s)
    assert fake.requests == []


def test_a_learning_arm_refuses_an_organization_something_already_trained(tmp_path: Path, fake: Fake) -> None:
    fake.envelope["bandit_workloads"] = [{"sampling_key": f"{ORG}:chat|ls=ts2", "learning_semantics": "ts2",
                                          "arms": [{"arm": "v:model-a", "alpha": 6.0, "beta": 2.0}]}]
    s = setup(tmp_path, fake, spec=two_arms(["learner"]))
    with pytest.raises(LiveRefused, match="learning_state_not_fresh"):
        go(s)
    assert fake.requests == []


def test_a_named_continuation_starts_only_from_exactly_that_state(tmp_path: Path, fake: Fake) -> None:
    from policy_service.sparse_eval.live_isolation import learning_view, state_digest
    trained = [{"sampling_key": f"{ORG}:chat|ls=ts2", "learning_semantics": "ts2",
                "arms": [{"arm": "v:model-a", "alpha": 6.0, "beta": 2.0}]},
               {"sampling_key": f"{ORG}:chat", "learning_semantics": "ts1",     # frozen legacy: not part of the state
                "arms": [{"arm": "v:model-a", "alpha": 90.0, "beta": 9.0}]}]
    fake.envelope["bandit_workloads"] = trained
    digest = state_digest(learning_view({"workloads": trained}))
    fake.answers = {"q-d1": "yes"}
    s = setup(tmp_path / "ok", fake, spec=two_arms(["learner"], digest))
    assert go(s)["status"] == "COMPLETE"
    other = setup(tmp_path / "other", fake, spec=two_arms(["learner"], "f" * 64))
    with pytest.raises(LiveRefused, match="learning_state_mismatch"):
        go(other)


def test_a_resume_refuses_a_learner_that_came_back_without_this_runs_state(tmp_path: Path, fake: Fake) -> None:
    fake.answers = {"q-d1": "yes"}
    s = setup(tmp_path, fake, spec=two_arms(["learner"]))
    go(s)                                            # journalled: the isolation record and the learner it started with
    fake.envelope["bandit_version_offset"] = -1000   # the learner's version went backwards: a lost or replaced store
    with pytest.raises(LiveRefused, match="learning_state_lost"):
        go(s)


def test_a_resume_compares_with_the_highest_version_the_run_journalled_not_only_the_first(tmp_path: Path,
                                                                                        fake: Fake) -> None:
    """Review (17 Oct): the first record alone let a learner that lost only the run's LATER evidence pass a resume."""
    fake.answers = {"q-d1": "yes"}
    s = setup(tmp_path, fake, spec=two_arms(["learner"]))
    go(s)
    recs = [json.loads(x) for x in (Path(s.out) / JOURNAL).read_text().splitlines()]
    first = next(r["params_version"] for r in recs if r.get("type") == "isolation")
    top = max(r["params_version"] for r in recs if r.get("type") in ("isolation", "isolation_check"))
    assert top > first + 1
    # the next read would return fake.bandit_reads + 1 + offset: put it strictly between the first and the highest
    fake.envelope["bandit_version_offset"] = (first + 1) - (fake.bandit_reads + 1)
    with pytest.raises(LiveRefused, match="learning_state_lost"):
        go(s)


def test_a_resume_refuses_an_organization_whose_observed_decisions_went_down(tmp_path: Path, fake: Fake) -> None:
    fake.answers = {"q-d1": "yes"}
    fake.envelope["bandit_workloads"] = [{"sampling_key": f"{ORG}:chat|ls=ts2", "learning_semantics": "ts2",
                                          "arms": [{"arm": "v:model-a", "alpha": 1.0, "beta": 1.0,
                                                    "observed_decisions": 0}]}]

    def grow(n: int, e: dict[str, Any]) -> None:   # the run's evidence arrives after the preflight read
        if n > 1:
            e["bandit_workloads"][0]["arms"][0].update(alpha=4.0, observed_decisions=3)
    fake.envelope["bandit_hook"] = grow
    s = setup(tmp_path, fake, spec=two_arms(["learner"]))
    go(s)
    fake.envelope["bandit_hook"] = None
    fake.envelope["bandit_workloads"][0]["arms"][0].update(alpha=1.0, observed_decisions=0)   # versions still rise
    with pytest.raises(LiveRefused, match="observed decisions went from 3 to 0"):
        go(s)


def test_a_learner_that_loses_its_state_mid_run_stops_the_run(tmp_path: Path, fake: Fake) -> None:
    fake.answers = {"q-d1": "yes"}

    def lose(n: int, e: dict[str, Any]) -> None:
        if n == 3:                                   # the final recheck: the learner came back empty
            e["bandit_version_offset"] = -1000
    fake.envelope["bandit_hook"] = lose
    r = go(setup(tmp_path, fake, spec=two_arms(["learner"])))
    assert r["status"] == "INCOMPLETE" and "learning_state_lost" in r["stop_reasons"]


@pytest.mark.parametrize("over, match", [
    ({"bandit_fetched": False}, "learning_state_stale"),
    ({"bandit_age_s": 21}, "learning_state_stale"),
])
def test_a_learning_arm_refuses_a_belief_surface_that_does_not_reflect_the_learner(tmp_path: Path, fake: Fake,
                                                                                   over: dict[str, Any],
                                                                                   match: str) -> None:
    """An unfetched or stale snapshot shows uniform priors whatever the learner holds: it would pass for fresh."""
    fake.envelope.update(over)
    with pytest.raises(LiveRefused, match=match):
        go(setup(tmp_path, fake, spec=two_arms(["learner"])))
    assert fake.requests == []


def test_a_static_run_does_not_need_a_current_learner_snapshot(tmp_path: Path, fake: Fake) -> None:
    fake.envelope["bandit_fetched"] = False
    fake.answers = {"q-d1": "yes"}
    spec = spec_doc(arms=[{"name": "pinned", "model": "model-a", "candidates": ["model-a"]}])
    assert go(setup(tmp_path, fake, spec=spec))["status"] == "COMPLETE"


@pytest.mark.parametrize("groups, default, declared, match", [
    # the spec says nothing learns, the gateway routes the arm through the learner
    (None, "priority", [], "undeclared_learning_arm"),
    # a cost-objective group still counts: its fallback is the learner-backed path
    ({"bandit-group": {"strategy": "bandit", "objective": "cost"}}, "priority", [], "undeclared_learning_arm"),
    # the spec says the arm learns, the gateway routes it statically
    ({"bandit-group": {"strategy": "priority", "objective": None}}, "priority", ["learner"],
     "declared_learning_arm_does_not_learn"),
    # a group with no strategy of its own takes the default, which the gateway does not report
    ({"bandit-group": {"strategy": None, "objective": None}}, None, ["learner"], "learning_unverifiable"),
    # not a named group, several candidates: the default strategy decides
    ({}, "bandit", [], "undeclared_learning_arm"),
])
def test_which_arms_learn_is_derived_from_the_gateway_not_taken_from_the_spec(tmp_path: Path, fake: Fake,
                                                                             groups: Any, default: Any,
                                                                             declared: list[str], match: str) -> None:
    if groups is not None:
        fake.envelope["groups"] = groups
    fake.envelope["default_strategy"] = default
    with pytest.raises(LiveRefused, match=match):
        go(setup(tmp_path, fake, spec=two_arms(declared)))
    assert fake.requests == []


def test_a_quality_arm_whose_profile_selects_by_bandit_is_a_learning_arm(tmp_path: Path, fake: Fake) -> None:
    fake.envelope["policy_doc"] = {"profiles": [{"id": "p1", "group": "quality-group", "baseline": "model-b",
                                                 "baseline_fallbacks": [], "qualified": [{"model": "model-a"}],
                                                 "selection": "bandit"}]}
    with pytest.raises(LiveRefused, match="undeclared_learning_arm"):
        go(setup(tmp_path, fake))                    # spec_doc's quality arm, declared as learning nothing
    assert fake.requests == []



# ── review 39: the calibration design is registered BEFORE its answers ───────────────────────────────

def _cal_setup(tmp_path: Path, fake: Fake) -> Setup:
    arms = [{"name": "a", "model": "model-a", "candidates": ["model-a"]}]
    fake.answers = {f"q-k{i}": "yes" for i in range(3)}
    return setup(tmp_path, fake, spec=spec_doc(stage="calibration", splits=["calibration"], frozen=True, arms=arms,
                                               calibration_epoch=CAL_EPOCH), corpus=calibration_corpus())


@pytest.mark.parametrize("epoch, match", [
    (None, "register it before dispatch"),
    ({**default_epoch(), "spec_sha256": "t" * 64}, "spec digest"),
    (default_epoch(status="ADJUDICATED"), "REGISTERED"),
    (default_epoch(tasks=[{"task_id": "k0", "group": "plain"}]), "manifest"),
    (default_epoch(tasks=[{"task_id": f"k{i}", "group": "other"} for i in range(3)]), "manifest"),
    (default_epoch(models=("model-a", "model-b")), "evaluates"),
])
def test_calibration_refuses_without_the_matching_registered_epoch(tmp_path: Path, fake: Fake, epoch: Any,
                                                                   match: str) -> None:
    fake.envelope["epoch"] = epoch
    with pytest.raises(LiveRefused, match=match):
        go(_cal_setup(tmp_path, fake))
    assert fake.requests == []


def test_a_registry_change_during_calibration_stops_the_run_even_if_reverted_later(tmp_path: Path, fake: Fake) -> None:
    fake.envelope["registry_change_after"] = 1        # the first read (the snapshot) is clean; later reads differ
    r = go(_cal_setup(tmp_path, fake))
    assert r["status"] == "INCOMPLETE" and "registry_changed" in r["stop_reasons"]
    recs = [json.loads(x) for x in (tmp_path / "out" / JOURNAL).read_text().splitlines()]
    assert any(x.get("type") == "registry_changed" for x in recs)


def test_a_clean_calibration_run_records_its_epoch_and_registry_snapshot(tmp_path: Path, fake: Fake) -> None:
    s = _cal_setup(tmp_path, fake)
    assert go(s)["status"] == "COMPLETE"
    recs = [json.loads(x) for x in (Path(s.out) / JOURNAL).read_text().splitlines()]
    assert [x["id"] for x in recs if x.get("type") == "calibration_epoch"] == ["ep-1"]
    assert [x["phase"] for x in recs if x.get("type") == "registry_snapshot"] == ["start"]
    assert (Path(s.out) / "calibration-epoch.json").exists()



# ── review 40: model@version identity, and one registry identity across resumes ──────────────────────

@pytest.mark.parametrize("versions, match", [({"model-a": "v"}, "permit approves model-a@a-2026-10"),
                                             ({"model-a": ""}, "model and version must both match")])
def test_an_epoch_version_the_permit_does_not_approve_refuses_with_zero_requests(tmp_path: Path, fake: Fake,
                                                                                versions: dict[str, str], match: str) -> None:
    fake.envelope["epoch"] = default_epoch(versions=versions)
    with pytest.raises(LiveRefused, match=match):
        go(_cal_setup(tmp_path, fake))
    assert fake.requests == []


def test_a_registry_that_moved_between_freeze_and_dispatch_refuses(tmp_path: Path, fake: Fake) -> None:
    fake.envelope["registry_changed_now"] = True     # differs from the digest frozen before registration
    with pytest.raises(LiveRefused, match="frozen just before registration"):
        go(_cal_setup(tmp_path, fake))
    assert fake.requests == []


def _crash_after_first(tmp_path: Path, fake: Fake) -> Setup:
    s = _cal_setup(tmp_path, fake)
    seen = {"n": 0}

    def after_reserve(_: str) -> None:
        seen["n"] += 1
        if seen["n"] == 2:
            raise SimulatedCrash()
    with pytest.raises(SimulatedCrash):
        go(s, hooks=Hooks(after_reserve=after_reserve))
    return s


def test_an_unchanged_resume_completes_with_one_identity(tmp_path: Path, fake: Fake) -> None:
    s = _crash_after_first(tmp_path, fake)
    r = go(s)
    assert r["status"] == "COMPLETE"
    recs = [json.loads(x) for x in (Path(s.out) / JOURNAL).read_text().splitlines()]
    assert len([x for x in recs if x.get("type") == "registry_snapshot"]) == 1
    assert len([x for x in recs if x.get("type") == "resume_check"]) == 1


def test_a_resume_after_a_registry_change_refuses_before_any_new_request(tmp_path: Path, fake: Fake) -> None:
    s = _crash_after_first(tmp_path, fake)
    sent = len(fake.requests)
    fake.envelope["registry_changed_now"] = True
    with pytest.raises(LiveRefused, match="registry rows differ from the run's first snapshot"):
        go(s)
    assert len(fake.requests) == sent


def test_a_resume_with_a_changed_epoch_cannot_overwrite_the_original_view(tmp_path: Path, fake: Fake) -> None:
    s = _crash_after_first(tmp_path, fake)
    kept = (Path(s.out) / "calibration-epoch.json").read_bytes()
    fake.envelope["epoch"] = {**default_epoch(), "registered_by": "someone-else"}
    with pytest.raises(LiveRefused, match="epoch view differs"):
        go(s)
    assert (Path(s.out) / "calibration-epoch.json").read_bytes() == kept


# ── campaign 61: interleaved dispatch order ─────────────────────────────────────────────────────────────────────────

def test_dispatch_order_default_is_arm_major_and_interleaved_is_seeded_case_major():
    from types import SimpleNamespace as N

    from policy_service.sparse_eval.live_runner import dispatch_order, order_digest
    arms = [N(name=n) for n in ("a", "b", "c")]
    cases = [N(id=f"k{i}") for i in range(30)]
    am = dispatch_order(arms, cases, "arm_major", 0)
    assert [x[0].name for x in am[:30]] == ["a"] * 30            # unchanged default: all of arm a first
    il = dispatch_order(arms, cases, "interleaved", 20261010)
    assert il == dispatch_order(arms, cases, "interleaved", 20261010)                       # reproducible from the seed
    assert order_digest(il) != order_digest(dispatch_order(arms, cases, "interleaved", 1))  # the seed matters
    assert [x[1].id for x in il][::3] == [c.id for c in cases]                              # case by case
    for i in range(0, 90, 3):
        assert sorted(x[0].name for x in il[i:i + 3]) == ["a", "b", "c"]                     # every arm once per case
    firsts = {x[0].name for x in il[::3]}
    assert len(firsts) == 3                                                                 # no arm always goes first


def test_the_spec_order_field_is_strict_and_defaults_to_arm_major(tmp_path):
    from policy_service.sparse_eval import live_contract as lc
    permit = validate_permit(permit_doc(live_section()))
    assert parse_spec(spec_doc(), permit).order_mode == "arm_major"
    sp = parse_spec(spec_doc(order={"mode": "interleaved", "seed": 7}), permit)
    assert (sp.order_mode, sp.order_seed) == ("interleaved", 7)
    for bad in ({"mode": "interleaved"}, {"mode": "random", "seed": 1}, {"mode": "interleaved", "seed": 1, "x": 2},
                {"mode": "interleaved", "seed": -1}):
        with pytest.raises(lc.LiveRefused):
            parse_spec(spec_doc(order=bad), permit)



def test_answer_capture_is_allowed_only_for_a_pilot_on_dev() -> None:
    from policy_service.sparse_eval import live_contract as lc
    permit = validate_permit(permit_doc(live_section()))
    assert parse_spec(spec_doc(stage="pilot", splits=["dev"], capture_answers=True), permit).capture_answers is True
    assert parse_spec(spec_doc(), permit).capture_answers is False
    for over in ({"stage": "held_out", "splits": ["held_out"], "frozen": True},
                 {"stage": "calibration", "splits": ["calibration"], "frozen": True},
                 {"stage": "smoke", "splits": ["dev"]}, {"capture_answers": "yes"}):
        doc = spec_doc(capture_answers=True)
        doc.update(over)
        with pytest.raises(lc.LiveRefused):
            parse_spec(doc, permit)


def test_a_pilot_capture_writes_answers_to_their_own_file_and_nowhere_else(tmp_path: Path, fake: Fake) -> None:
    fake.behaviours = ["ok"]
    s = setup(tmp_path, fake, spec=spec_doc(capture_answers=True))
    assert go(s)["status"] == "COMPLETE"
    ans = [json.loads(x) for x in (Path(s.out) / "answers.jsonl").read_text().splitlines()]
    assert sorted(a["case"] for a in ans) == ["d1", "d2", "d3", "d4"]
    assert all(isinstance(a["content"], str) and a["content"] for a in ans) and all("graded_pass" in a for a in ans)
    others = "".join(p.read_text() for p in Path(s.out).iterdir() if p.name != "answers.jsonl")
    for a in ans:                                                   # the journal and results still hold no answer text
        assert json.dumps(a["content"]) not in others
    assert "q-d1" not in others
