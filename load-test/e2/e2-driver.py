#!/usr/bin/env python3
"""E-2 driver: the real gateway + deterministic fakes, quality-guarded path end to end (E2-INTEGRATION-DRYRUN-PLAN rev 2).

Runs INSIDE a container of the deployment's own policy-service image (python 3.12, the locked dependencies) on the host
network, with the RC checkout mounted: ``PYTHONPATH=<checkout>/policy-service``. The runner, the batch builder and the
verdict are the real modules, imported, so the crash and in-flight controls use the runner's own ``Hooks`` seam (a crash
between reserve and settle, exactly as a kill -9 would leave it).

Credentials: ``E2_ADMIN`` (user:password of the deployment's bootstrap admin) comes from the environment (a root-only env
file), never argv; the tenant key is created here, held in memory and passed to the runner through its env mapping only.
Nothing is printed except identifiers, counts and verdicts.

Every step writes one line to OUT/steps.jsonl ({step, name, pass, detail, fake_requests}); OUT/summary.json holds the
aggregate. The fake provider's own request count is read before and after every step and checked against that step's
allotment, and the driver refuses to continue past its wall deadline. Exit 0 = every step PASS, 1 = some FAIL,
2 = refused before any request (bad inputs), 3 = aborted (budget, deadline or an infrastructure error).

Usage (inside the container):
  e2-driver.py --gateway http://127.0.0.1:PORT --fake http://127.0.0.1:PORT --fixture /e2/fixture.json \
               --out /ev/out --commit SHA40 --tree SHA40 [--deadline-minutes 45]
  e2-driver.py --plan-only --fixture fixture.json --out DIR      # build and validate every artifact offline, no network
"""
from __future__ import annotations

import argparse
import base64
import copy
import hashlib
import json
import os
import shutil
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path
from typing import Any, Callable

from policy_service.sparse_eval import live_envelope as envelope
from policy_service.sparse_eval import quality_batch
from policy_service.sparse_eval.live import LiveRefused, validate_permit
from policy_service.sparse_eval.live_contract import parse_spec as parse_live_spec
from policy_service.sparse_eval.live_runner import Hooks, SimulatedCrash, evaluator_sha256, run_live
from policy_service.sparse_eval import live_verdict

KEY_ENV, OP_ENV = "E2_EVAL_KEY", "E2_EVAL_OPERATOR"
MODELS = ("fake-base", "fake-cheap", "fake-strong")
GROUP, GROUP_BASE = "qg-dry", "qg-base"
POLICY_SCHEMA = "pointsman.quality-policy/v1"
# per-step allotments of FAKE requests (the fake's own counter is the witness); the sum stays inside the 1,460 bound
ALLOT = {"S00": 0, "S01": 0, "S02": 0, "S02C": 5, "S02W": 1, "S03": 540, "S03M": 180, "S03N": 180, "S04": 1, "S04R": 0, "S05": 36,
         "S06": 0, "S07": 0, "S08": 0, "S09": 0, "S10": 0, "S11": 360, "S12": 0, "S13": 20, "S14": 60, "S15": 0}
VERDICT_MARGIN = 0.10           # synthetic, for this dry run only; NOT the application's quality contract


class Abort(RuntimeError):
    pass


def sha(raw: bytes) -> str:
    return hashlib.sha256(raw).hexdigest()


def dump(path: Path, obj: Any) -> str:
    raw = json.dumps(obj, indent=1, sort_keys=True).encode()
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(raw)
    return sha(raw)


# ── pure builders (unit-tested offline) ─────────────────────────────────────────────────────────────────────────────

def corpus_lines(tasks: list[dict[str, str]], split: str) -> list[dict[str, Any]]:
    """One case per task: the fake reads the task id from the user text and says yes when that model is right."""
    return [{"id": t["task_id"], "split": split, "stratum": t["group"],
             "messages": [{"role": "user", "content": f"E2 task {t['task_id']}: is this task answered correctly? "
                                                      "Reply yes or no."}],
             "grader": {"kind": "exact", "value": "yes"}} for t in tasks]


def write_corpus(path: Path, lines: list[dict[str, Any]]) -> str:
    raw = "".join(json.dumps(x, sort_keys=True) + "\n" for x in lines).encode()
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(raw)
    return sha(raw)


def calibration_spec(epoch: dict[str, str], note: str, concurrency: int = 4) -> dict[str, Any]:
    return {"schema": "pointsman.live-eval-spec/v1", "stage": "calibration", "frozen": True, "splits": ["calibration"],
            "arms": [{"name": m.split("-")[1], "model": m, "candidates": [m]} for m in MODELS],
            "feedback": {"mode": "none"}, "calibration_epoch": dict(epoch), "note": note,
            "request": {"max_tokens": 8, "timeout_seconds": 30, "max_response_bytes": 65536,
                        "concurrency": concurrency}}


def held_out_spec(group: str, case_limit: int | None, note: str, concurrency: int = 4) -> dict[str, Any]:
    d: dict[str, Any] = {
        "schema": "pointsman.live-eval-spec/v1", "stage": "held_out", "frozen": True, "splits": ["held_out"],
        "arms": [{"name": "qg", "model": group, "quality_mode": True, "candidates": list(MODELS)},
                 {"name": "base", "model": "fake-base", "candidates": ["fake-base"]}],
        "feedback": {"mode": "none"}, "note": note,
        "request": {"max_tokens": 8, "timeout_seconds": 30, "max_response_bytes": 65536, "concurrency": concurrency}}
    if case_limit is not None:
        d["case_limit"] = case_limit
    return d


def permit_doc(fx: dict[str, Any], *, gateway: str, commit: str, tree: str, corpus: Path, corpus_sha: str,
               spec_sha: str, org: str, max_calls: int, versions: dict[str, str] | None = None) -> dict[str, Any]:
    v = dict(fx["models"], **(versions or {}))
    live = {
        "enabled": True, "authorized_by_user": True, "deployment": gateway, "candidate_commit": commit,
        "candidate_tree": tree, "corpus_path": str(corpus), "corpus_sha256": corpus_sha, "corpus_use_authorized": True,
        "evaluation_spec_sha256": spec_sha,
        "approved_models_and_versions": [{"model": m, "version": v[m], "input_per_1k": str(fx["prices_per_1k"][m][0]),
                                          "output_per_1k": str(fx["prices_per_1k"][m][1])} for m in MODELS],
        "credential_reference_names_only": [KEY_ENV], "billing_owner": "operator", "account_id": "e2-dry-run",
        "max_total_calls_including_retries_and_assessment": max(1, max_calls), "max_input_tokens": 1_000_000,
        "max_output_tokens": 1_000_000, "max_total_spend_usd_including_reserved_exposure": "1.00",
        "max_unknown_exposure_usd": "0.50", "max_concurrency": 4, "max_wall_minutes": 15,
        "external_judge_enabled": False, "raw_evidence_retention_hours": 72, "automatic_top_up": False,
        "execution_profile": "single_attempt_smoke", "operator_credential_reference": OP_ENV, "evaluation_org_id": org}
    return {"schema_version": "pointsman-quality-run-permit-v1", "remote": {"enabled": False}, "live_evaluation": live,
            "deployment_actions": {"production_canary_enabled": False, "endurance_enabled": False,
                                   "merge_enabled": False, "push_enabled": False},
            "note": "E-2 synthetic dry run: fake providers only, no real credential; generated by e2-driver.py"}


def profile(pid: str, group: str, qualified: list[dict[str, str]]) -> dict[str, Any]:
    return {"id": pid, "group": group, "default_for_group": True, "rubric": {"id": "e2-exact", "version": "1"},
            "baseline": "fake-base", "baseline_fallbacks": [], "orgs": [], "hints": None,
            "pipeline": {"task_source": "group_default", "classifier": None}, "exploration": None,
            "qualified": qualified}


def policy_draft(profiles: list[dict[str, Any]], expires_at: str) -> dict[str, Any]:
    return {"schema": POLICY_SCHEMA, "expires_at": expires_at, "profiles": profiles}


def drop_row(batch: dict[str, Any], task: str, model: str) -> dict[str, Any]:
    out = copy.deepcopy(batch)
    before = len(out["rows"])
    out["rows"] = [r for r in out["rows"] if not (r["task_id"] == task and r["model"] == model)]
    if len(out["rows"]) != before - 1:
        raise ValueError(f"expected exactly one row {task}/{model}")
    return out


def verdict_spec(identity: dict[str, str], population: dict[str, int], policy_version: int) -> dict[str, Any]:
    family = len(population)
    level = 0.05 / family
    receipts = []
    for n in sorted(set(population.values())):
        c = live_verdict.calibrate(n, VERDICT_MARGIN, level)
        receipts.append({k: c[k] for k in ("n", "margin", "level", "intervals", "z_critical")})
    return {"schema": live_verdict.SPEC_SCHEMA, "method": live_verdict.METHOD, "identity": identity,
            "baseline_arm": "base", "candidate_arms": ["qg"], "comparator_arms": [], "regime": "e2-synthetic-dry-run",
            "population": population, "family_size": family, "alpha": 0.05, "quality_margin": VERDICT_MARGIN,
            "cost_ratio_max": 1.0, "cost_ratio_upper_max": 1.0, "latency_p95_ratio_max": 5.0, "failure_rate_max": 0.02,
            "failure_excess_max": 0.02, "bootstrap_samples": 2000, "bootstrap_seed": 20261008, "quality_arms": ["qg"],
            "quality_policy_version": policy_version, "calibration": receipts}


def damage(run: Path, dest: Path, kind: str) -> None:
    """A damaged COPY of a held-out run (the original is never touched)."""
    shutil.copytree(run, dest)
    lines = (dest / "journal.jsonl").read_text().splitlines()
    if kind == "drop_settle":
        i = next(i for i, x in enumerate(lines) if json.loads(x).get("type") == "settle")
        del lines[i]
    elif kind == "served_model":
        for i, x in enumerate(lines):
            r = json.loads(x)
            if r.get("type") == "case_result" and r.get("arm") == "qg" and r.get("class") == "ok":
                r["served_model"] = "fake-strong" if r.get("served_model") != "fake-strong" else "fake-cheap"
                lines[i] = json.dumps(r)
                break
    else:
        raise ValueError(kind)
    (dest / "journal.jsonl").write_text("\n".join(lines) + "\n")


# ── the live part ───────────────────────────────────────────────────────────────────────────────────────────────────

class Http:
    def __init__(self, base: str, auth: str | None):
        self.base, self.auth = base.rstrip("/"), auth

    def call(self, method: str, path: str, body: Any = None, timeout: float = 30) -> tuple[int | None, Any]:
        req = urllib.request.Request(self.base + path, method=method,
                                     data=None if body is None else json.dumps(body).encode())
        req.add_header("Content-Type", "application/json")
        if self.auth:
            req.add_header("Authorization", self.auth)
        try:
            with urllib.request.urlopen(req, timeout=timeout) as r:
                raw = r.read()
                return r.status, json.loads(raw) if raw else None
        except urllib.error.HTTPError as e:
            raw = e.read() or b""
            try:
                return e.code, json.loads(raw)
            except ValueError:
                return e.code, raw[:300].decode(errors="replace")
        except (urllib.error.URLError, TimeoutError, ConnectionError) as e:
            return None, str(e)[:200]


class Driver:
    def __init__(self, a: argparse.Namespace, admin: str):
        self.a = a
        self.fx = json.loads(Path(a.fixture).read_text())
        self.out = Path(a.out)
        self.out.mkdir(parents=True, exist_ok=False)
        self.admin = Http(a.gateway, envelope.basic_auth(admin))
        self.fake = Http(a.fake, None)
        self.env = {OP_ENV: admin}
        self.deadline = time.time() + 60 * a.deadline_minutes
        self.steps: list[dict[str, Any]] = []
        self.ctx: dict[str, Any] = {}

    # infrastructure ------------------------------------------------------------------------------------------------
    def need(self, cond: bool, what: str) -> None:
        if not cond:
            raise Abort(what)

    def fake_count(self) -> int:
        st, doc = self.fake.call("GET", "/__count")
        self.need(st == 200 and isinstance(doc, dict), f"fake witness unreadable ({st})")
        return int(doc["received"])

    def step(self, sid: str, name: str, fn: Callable[[], tuple[bool, Any]]) -> bool:
        if time.time() > self.deadline:
            raise Abort(f"wall deadline reached before {sid}")
        before = self.fake_count()
        t0 = time.time()
        try:
            ok, detail = fn()
        except Abort:
            raise
        except Exception as e:   # a step's own failure is a FAIL line, never a silent pass
            ok, detail = False, {"exception": type(e).__name__, "message": str(e)[:500]}
        used = self.fake_count() - before
        if used > ALLOT[sid]:
            ok = False
            detail = {"over_allotment": {"used": used, "allot": ALLOT[sid]}, "detail": detail}
        line = {"step": sid, "name": name, "pass": bool(ok), "fake_requests": used,
                "seconds": round(time.time() - t0, 3), "detail": detail}
        self.steps.append(line)
        with open(self.out / "steps.jsonl", "a") as f:
            f.write(json.dumps(line, sort_keys=True, default=str) + "\n")
        print(f"{sid} {'PASS' if ok else 'FAIL'} {name} (fake +{used})", flush=True)
        if used > ALLOT[sid] or sum(s["fake_requests"] for s in self.steps) > self.fx["request_budget"]["total_max"]:
            raise Abort(f"request budget exceeded at {sid}")
        return bool(ok)

    def post(self, path: str, body: Any) -> tuple[int | None, Any]:
        return self.admin.call("POST", path, body)

    def get(self, path: str) -> tuple[int | None, Any]:
        return self.admin.call("GET", path)

    # setup ---------------------------------------------------------------------------------------------------------
    def setup(self) -> None:
        st, p = self.post("/admin/registry/providers", {"name": "e2-fake", "adapter_type": "openai_compatible",
                                                         "base_url": "http://e2-fake:9100",
                                                         "credential_ref": "env:E2_FAKE_KEY", "enabled": True})
        self.need(st in (200, 201), f"provider row ({st} {str(p)[:200]})")
        self.model_ids: dict[str, str] = {}
        for m in MODELS:
            i, o = self.fx["prices_per_1k"][m]
            st, row = self.post("/admin/registry/models", {"provider_name": "e2-fake", "model_id": m, "input_per1k": i,
                                                            "output_per1k": o, "context_window": 8192, "max_output": 64,
                                                            "enabled": True})
            self.need(st in (200, 201), f"model row {m} ({st} {str(row)[:200]})")
            self.model_ids[m] = row["id"]
        st, org = self.post("/admin/organizations", {"name": "e2-eval", "max_budget": 1})
        self.need(st in (200, 201), f"org ({st})")
        st, key = self.post(f"/admin/organizations/{org['id']}/keys", {"label": "e2-eval-key", "kind": "service",
                                                                      "rate_limit_rpm": 6000, "rate_limit_tpm": 1000000})
        self.need(st in (200, 201) and key.get("key"), f"key ({st})")
        self.org = org["id"]
        self.env[KEY_ENV] = key["key"]
        # a SECOND, untouched tenant for the cold-start contract case (S02C), so the evaluation tenant's runs never
        # depend on how its own first requests raced
        st, cold = self.post("/admin/organizations", {"name": "e2-cold", "max_budget": 1})
        self.need(st in (200, 201), f"cold org ({st})")
        st, ckey = self.post(f"/admin/organizations/{cold['id']}/keys", {"label": "e2-cold-key", "kind": "service",
                                                                        "rate_limit_rpm": 6000, "rate_limit_tpm": 1000000})
        self.need(st in (200, 201) and ckey.get("key"), f"cold key ({st})")
        self.cold_key = ckey["key"]
        # the registry reload is asynchronous after commit: wait until the three rows are visible through the operator GET
        for _ in range(30):
            if self.registry_sha() is not None:
                break
            time.sleep(1)
        self.need(self.registry_sha() is not None, "registry rows not visible")
        # frozen inputs
        tasks = self.fx["tasks"]
        self.corpora = {}
        for name, split, ts in (("Q", "calibration", tasks["calibration_Q"]), ("M", "calibration", tasks["calibration_M"]),
                                ("N", "calibration", tasks["calibration_N"]), ("R", "calibration", tasks["calibration_R"]),
                                ("H", "held_out", tasks["held_out"])):
            path = self.out / "frozen" / f"corpus-{name}.jsonl"
            self.corpora[name] = (path, write_corpus(path, corpus_lines(ts, split)))
        dump(self.out / "setup.json", {"org": self.org, "models": self.model_ids, "fixture_sha256":
                                       sha(Path(self.a.fixture).read_bytes()),
                                       "corpora": {k: v[1] for k, v in self.corpora.items()}})

    def registry_sha(self) -> str | None:
        st, rows = self.get("/admin/registry/models")
        return envelope.registry_identity(rows, set(MODELS))[1] if st == 200 else None

    def edit_and_revert(self, model: str) -> None:
        """A PRICE edit and its revert: the row's updated_at moves (the runner's identity sees it); the server's
        evaluated digest excludes prices, so promotion is unaffected."""
        i, o = self.fx["prices_per_1k"][model]
        base = {"provider_name": "e2-fake", "model_id": model, "output_per1k": o, "context_window": 8192,
                "max_output": 64, "enabled": True}
        for price in (i * 2, i):
            st, row = self.admin.call("PUT", f"/admin/registry/models/{self.model_ids[model]}",
                                      dict(base, input_per1k=price))
            self.need(st == 200, f"registry edit {model} ({st} {str(row)[:200]})")

    def register(self, name: str) -> tuple[int | None, Any]:
        return self.post("/admin/quality/epochs", self.fx["specs"][name])

    # one live run --------------------------------------------------------------------------------------------------
    def prepare(self, tag: str, corpus: str, spec: dict[str, Any], max_calls: int,
                versions: dict[str, str] | None = None) -> tuple[str, str, str]:
        d = self.out / "runs" / tag
        spec_path = d / "spec.json"
        spec_sha = dump(spec_path, spec)
        cpath, csha = self.corpora[corpus]
        permit_path = d / "permit.json"
        dump(permit_path, permit_doc(self.fx, gateway=self.a.gateway, commit=self.a.commit, tree=self.a.tree,
                                     corpus=cpath, corpus_sha=csha, spec_sha=spec_sha, org=self.org,
                                     max_calls=max_calls, versions=versions))
        return str(permit_path), str(spec_path), str(d / "out")

    def run(self, prepared: tuple[str, str, str], hooks: Hooks | None = None) -> dict[str, Any]:
        return run_live(*prepared, env=dict(self.env), hooks=hooks)

    def journal(self, out: str) -> list[dict[str, Any]]:
        return [json.loads(x) for x in (Path(out) / "journal.jsonl").read_text().splitlines() if x.strip()]

    # the steps -----------------------------------------------------------------------------------------------------
    def s00(self) -> tuple[bool, Any]:
        st, q = self.get("/admin/quality/status")
        prep = self.prepare("s00-heldout-no-policy", "H", held_out_spec(GROUP, 10, "S00"), 20)
        try:
            self.run(prep)
            return False, {"status": q, "refused": False}
        except LiveRefused as e:
            return ("quality-guarded arm needs" in str(e) and not Path(prep[2]).exists(),
                    {"policy_loaded": (q or {}).get("policy_loaded"), "refusal": str(e)[:300]})

    def s01(self) -> tuple[bool, Any]:
        self.ctx["reg_Q"] = self.registry_sha()
        st1, e1 = self.register("Q")
        st2, e2 = self.register("Q")
        self.ctx["Q"] = e1.get("id") if isinstance(e1, dict) else None
        ok = st1 == 201 and st2 == 200 and e2.get("id") == e1.get("id") and e1.get("status") == "REGISTERED"
        return ok, {"first": st1, "again": st2, "id": self.ctx["Q"], "spec_sha256": (e1 or {}).get("spec_sha256")}

    def epoch_ref(self, name: str, reg: str) -> dict[str, str]:
        st, ep = self.get(f"/admin/quality/epochs/{self.ctx[name]}")
        self.need(st == 200, f"epoch {name} unreadable")
        return {"id": self.ctx[name], "spec_sha256": ep["spec_sha256"], "registry_sha256": reg}

    def s02(self) -> tuple[bool, Any]:
        prep = self.prepare("s02-f1-version-mismatch", "Q", calibration_spec(self.epoch_ref("Q", self.ctx["reg_Q"]),
                                                                              "S02 F1 control"), 540,
                            versions={"fake-cheap": "fc-2"})
        try:
            self.run(prep)
            return False, {"refused": False}
        except LiveRefused as e:
            return "model and version must both match" in str(e), {"refusal": str(e)[:300]}

    def chat(self, key: str, content: str) -> tuple[int, str]:
        req = urllib.request.Request(self.a.gateway.rstrip("/") + "/v1/chat/completions", method="POST",
                                     data=json.dumps({"model": "fake-base", "max_tokens": 8, "stream": False,
                                                      "messages": [{"role": "user", "content": content}]}).encode())
        req.add_header("Content-Type", "application/json")
        req.add_header("Authorization", "Bearer " + key)
        req.add_header("X-Cache-Control", "no-store")
        try:
            with urllib.request.urlopen(req, timeout=30) as r:
                return r.status, r.read().decode(errors="replace")[:500]
        except urllib.error.HTTPError as e:
            return e.code, (e.read() or b"").decode(errors="replace")[:500]

    def s02c(self) -> tuple[bool, Any]:
        """THE COLD-START CONTRACT, as its own case (review 46): concurrent FIRST requests of a brand-new tenant. While
        one of them activates the tag's budget epoch, the others are refused 503 budget_recovering BEFORE dispatch (a
        transient, retryable refusal - public behaviour, not hidden by the warm-up below). Every request is 200 or that
        503; the fake provider sees exactly the 200s (nothing refused was sent); and a request after them is served."""
        import threading
        before = self.fake_count()
        results: list[tuple[int, str]] = []
        lock = threading.Lock()

        def one(i: int) -> None:
            r = self.chat(self.cold_key, f"E2 task r-s2-00{i}: cold-start contract")
            with lock:
                results.append(r)
        threads = [threading.Thread(target=one, args=(i,)) for i in range(4)]
        for t in threads:
            t.start()
        for t in threads:
            t.join()
        served = sum(1 for st, _ in results if st == 200)
        refused = [b for st, b in results if st == 503]
        odd = [st for st, _ in results if st not in (200, 503)]
        dispatched = self.fake_count() - before
        after_status, _ = self.chat(self.cold_key, "E2 task r-s2-003: after the cold start")
        ok = (not odd and served >= 1 and all("budget_recovering" in b for b in refused) and dispatched == served
              and after_status == 200)
        return ok, {"statuses": sorted(st for st, _ in results), "served": served, "refused_503": len(refused),
                    "dispatched_to_provider": dispatched, "after_status": after_status,
                    "contract": "transient 503 budget_recovering before dispatch for concurrent first requests"}

    def s02w(self) -> tuple[bool, Any]:
        """Attempt-2 repair: ONE sequential request activates the tenant's budget epoch before any concurrent run.
        Concurrent first requests of a brand-new tag are refused 503 (transient, while one of them activates the
        epoch); a refusal with no recorded attempt cannot be priced, so the runner rightly stops on it. A real
        deployment's first traffic meets the same transient; it is warmed here so the evidence runs start ACTIVE.
        no-store, as every runner request, so this answer is never cached for the runs that follow."""
        tenant = Http(self.a.gateway, "Bearer " + self.env[KEY_ENV])
        req = urllib.request.Request(self.a.gateway.rstrip("/") + "/v1/chat/completions", method="POST",
                                     data=json.dumps({"model": "fake-base", "max_tokens": 8, "stream": False,
                                                      "messages": [{"role": "user", "content":
                                                                    "E2 task r-s1-000: budget epoch warm-up"}]}).encode())
        req.add_header("Content-Type", "application/json")
        req.add_header("Authorization", tenant.auth)
        req.add_header("X-Cache-Control", "no-store")
        try:
            with urllib.request.urlopen(req, timeout=30) as r:
                status = r.status
        except urllib.error.HTTPError as e:
            status = e.code
        return status == 200, {"status": status}

    def calibrate(self, name: str, note: str) -> tuple[bool, Any]:
        n = len(self.fx["tasks"][f"calibration_{name}"]) * len(MODELS)
        prep = self.prepare(f"cal-{name}", name, calibration_spec(self.epoch_ref(name, self.ctx[f"reg_{name}"]), note), n)
        rep = self.run(prep)
        self.ctx[f"cal_{name}"] = prep
        j = self.journal(prep[2])
        snaps = [r for r in j if r.get("type") == "registry_snapshot"]
        reserves = {r["attempt"] for r in j if r.get("type") == "reserve"}
        settles = [r["attempt"] for r in j if r.get("type") == "settle"]
        ok = (rep["status"] == "COMPLETE" and not rep["stop_reasons"] and rep["finished"] == n
              and len([s for s in snaps if s.get("phase") == "start"]) == 1 and set(settles) == reserves
              and len(settles) == len(reserves))
        return ok, {"status": rep["status"], "finished": rep["finished"], "planned": rep["planned"],
                    "stops": rep["stop_reasons"], "settled_usd": rep["budget"]["settled_usd"],
                    "unknown_usd": rep["budget"]["unknown_exposure_usd"],
                    "success": {a: v["quality"]["success"] for a, v in rep["arms"].items()}}

    def register_fresh(self, name: str) -> tuple[bool, Any]:
        self.ctx[f"reg_{name}"] = self.registry_sha()
        st, e = self.register(name)
        self.ctx[name] = e.get("id") if isinstance(e, dict) else None
        return st == 201, {"status": st, "id": self.ctx[name]}

    def s04(self) -> tuple[bool, Any]:
        ok, d = self.register_fresh("R")
        if not ok:
            return False, d
        # concurrency 1 (attempt 2 repair): "crashed after ONE request" is only deterministic with one request in flight
        prep = self.prepare("s04-crash-resume", "R", calibration_spec(self.epoch_ref("R", self.ctx["reg_R"]),
                                                                       "S04 crash and resume control", 1), 36)
        seen = []

        def after_reserve(attempt: str) -> None:
            seen.append(attempt)
            if len(seen) == 2:
                raise SimulatedCrash(attempt)
        cfg = Hooks(after_reserve=after_reserve)
        old = None
        try:
            self.run(prep, cfg)
        except SimulatedCrash:
            old = "crashed"
        self.ctx["s04"] = prep
        return old == "crashed" and len(seen) == 2, {"epoch": self.ctx["R"], "reserves_before_crash": len(seen)}

    def s04r(self) -> tuple[bool, Any]:
        self.edit_and_revert("fake-base")
        try:
            self.run(self.ctx["s04"])
            return False, {"refused": False}
        except LiveRefused as e:
            return "registry rows differ" in str(e), {"refusal": str(e)[:300]}

    def s05(self) -> tuple[bool, Any]:
        reg = self.registry_sha()
        prep = self.prepare("s05-inflight-change", "R", calibration_spec(self.epoch_ref("R", reg),
                                                                          "S05 in-flight registry change", 1), 36)
        n = [0]

        def after_reserve(_: str) -> None:
            n[0] += 1
            if n[0] == 3:
                self.edit_and_revert("fake-cheap")
        rep = self.run(prep, Hooks(after_reserve=after_reserve))
        j = self.journal(prep[2])
        changed = [r for r in j if r.get("type") == "registry_changed"]
        return (rep["status"] == "INCOMPLETE" and bool(changed),
                {"status": rep["status"], "stops": rep["stop_reasons"], "finished": rep["finished"],
                 "registry_changed_records": len(changed)})

    def s06(self) -> tuple[bool, Any]:
        cpath = self.corpora["Q"][0]
        try:
            quality_batch.build(self.ctx["cal_Q"][2], cpath, self.ctx["cal_Q"][0], self.ctx["M"])
            return False, {"refused": False}
        except quality_batch.BatchRefused as e:
            return "not " + self.ctx["M"] in str(e), {"refusal": str(e)[:300]}

    def batch(self, name: str) -> dict[str, Any]:
        b = quality_batch.build(self.ctx[f"cal_{name}"][2], self.corpora[name][0], self.ctx[f"cal_{name}"][0],
                                self.ctx[name])
        dump(self.out / "batches" / f"batch-{name}.json", b)
        return b

    def s07(self) -> tuple[bool, Any]:
        b = self.batch("Q")
        st, e = self.post(f"/admin/quality/epochs/{self.ctx['Q']}/adjudicate", b["batch"])
        verdicts = {k: v.get("verdict") for k, v in ((e or {}).get("result") or {}).get("candidates", {}).items()} \
            if isinstance(e, dict) else {}
        want = self.fx_expected["Q"]
        return (st == 200 and e.get("result_status") == "ADJUDICATED" and verdicts == want,
                {"status": st, "result_status": (e or {}).get("result_status"), "verdicts": verdicts, "expected": want})

    def s08(self) -> tuple[bool, Any]:
        b = json.loads((self.out / "batches" / "batch-Q.json").read_text())
        st, e = self.post(f"/admin/quality/epochs/{self.ctx['Q']}/adjudicate", b["batch"])
        code = e.get("code") if isinstance(e, dict) else None
        return st == 409 and "epoch_already_adjudicated" in json.dumps(e), {"status": st, "code": code}

    def s09(self) -> tuple[bool, Any]:
        b = self.batch("M")
        bad = drop_row(b["batch"], "m-s2-005", "fake-cheap")
        st, e = self.post(f"/admin/quality/epochs/{self.ctx['M']}/adjudicate", bad)
        refusal = ((e or {}).get("result") or {}).get("refusal") if isinstance(e, dict) else None
        st2, e2 = self.post(f"/admin/quality/epochs/{self.ctx['M']}/adjudicate", b["batch"])
        want = self.fx_expected["M_refusal"]
        return (st == 200 and e.get("result_status") == "REFUSED" and refusal is not None and want in refusal
                and st2 == 409, {"status": st, "result_status": (e or {}).get("result_status"),
                                 "refusal": refusal, "retry_status": st2})

    def expires(self) -> str:
        return time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(time.time() + 6 * 3600))

    def s10(self) -> tuple[bool, Any]:
        draft = policy_draft([profile("e2-q", GROUP, [{"model": "fake-cheap", "model_version": "fc-1",
                                                       "epoch_id": self.ctx["Q"]}])], self.expires())
        self.ctx["P_draft"] = draft
        st, pv = self.post("/admin/quality/policy/preview", draft)
        if st != 200 or not pv.get("valid"):
            return False, {"preview_status": st, "preview": pv}
        st, v = self.post("/admin/quality/policy/promote", {"document": draft, "expected_version": None,
                                                           "reason": "E-2 dry run P"})
        st2, q = self.get("/admin/quality/status")
        self.ctx["P"] = (v or {}).get("version")
        return (st == 200 and v.get("status") == "ACTIVE" and q.get("policy_version") == self.ctx["P"],
                {"promote_status": st, "version": self.ctx["P"], "status_policy_version": (q or {}).get("policy_version"),
                 "warnings": pv.get("warnings")})

    def s11(self) -> tuple[bool, Any]:
        prep = self.prepare("s11-heldout", "H", held_out_spec(GROUP, None, "S11 held-out under P"), 360)
        # the verdict spec is FROZEN before the run: its identity is computed from the same inputs and the same envelope
        env = envelope.collect(lambda p: self.get(p))
        ident = {"permit_sha256": sha(Path(prep[0]).read_bytes()), "spec_sha256": sha(Path(prep[1]).read_bytes()),
                 "corpus_sha256": self.corpora["H"][1], "evaluator_sha256": evaluator_sha256(),
                 "candidate_commit": self.a.commit, "candidate_tree": self.a.tree, "stage": "held_out",
                 "envelope_sha256": env.digest}
        pop = {g: len([t for t in self.fx["tasks"]["held_out"] if t["group"] == g]) for g in self.fx["strata"]}
        vs = self.out / "frozen" / "verdict-spec-s11.json"
        dump(vs, verdict_spec(ident, pop, self.ctx["P"]))
        self.ctx["s11"], self.ctx["s11_vspec"] = prep, vs
        rep = self.run(prep)
        j = self.journal(prep[2])
        qg = [r for r in j if r.get("type") == "case_result" and r.get("arm") == "qg"]
        routes = [str(r.get("quality_route") or "") for r in qg]
        qualified = sum(1 for x in routes if x.startswith("qualified"))
        served = {r.get("served_model") for r in qg}
        policy_rec = [r for r in j if r.get("type") == "quality_policy"]
        ok = (rep["status"] == "COMPLETE" and qualified > 0 and served <= {"fake-cheap", "fake-base"}
              and len(policy_rec) == 1 and (Path(prep[2]) / "quality-policy.json").exists()
              and rep["identity"] == ident)
        return ok, {"status": rep["status"], "stops": rep["stop_reasons"], "qualified_routes": qualified,
                    "routes": rep["arms"]["qg"]["quality_routes"], "served": rep["arms"]["qg"]["served_models"],
                    "identity_equals_frozen": rep["identity"] == ident}

    def verdict(self, run: Path, vspec: Path, out: Path) -> dict[str, Any]:
        spec = live_verdict.parse_spec(json.loads(vspec.read_text()))
        report = live_verdict.qualify(run, spec, self.corpora["H"][0])
        dump(out, report)
        return report

    def s12(self) -> tuple[bool, Any]:
        rep = self.verdict(Path(self.ctx["s11"][2]), self.ctx["s11_vspec"], self.out / "verdict-s11.json")
        v = {k: a["verdict"] for k, a in rep["arms"].items()}
        problems = rep.get("evidence_problems") or []
        return (bool(v) and all(x in ("PASS", "FAIL") for x in v.values()) and not problems,
                {"verdicts": v, "problems": problems[:5]})

    def s13(self) -> tuple[bool, Any]:
        b = self.batch("N")
        st, e = self.post(f"/admin/quality/epochs/{self.ctx['N']}/adjudicate", b["batch"])
        verdicts = {k: v.get("verdict") for k, v in (e.get("result") or {}).get("candidates", {}).items()}
        if st != 200 or verdicts != self.fx_expected["N"]:
            return False, {"adjudicate": st, "verdicts": verdicts}
        bad = policy_draft([self.ctx["P_draft"]["profiles"][0],
                            profile("e2-n", GROUP_BASE, [{"model": "fake-cheap", "model_version": "fc-1",
                                                          "epoch_id": self.ctx["N"]}])], self.expires())
        st, pv = self.post("/admin/quality/policy/preview", bad)
        refused = st == 200 and pv.get("valid") is False and any("INSUFFICIENT" in x for x in pv.get("errors", []))
        p2 = policy_draft([self.ctx["P_draft"]["profiles"][0], profile("e2-n", GROUP_BASE, [])], self.expires())
        st, v = self.post("/admin/quality/policy/promote", {"document": p2, "expected_version": self.ctx["P"],
                                                           "reason": "E-2 dry run P2 (qg-base: no qualified model)"})
        if st != 200:
            return False, {"insufficient_refused": refused, "promote_p2": st, "body": v}
        self.ctx["P2"] = v["version"]
        prep = self.prepare("s13-qg-base", "H", held_out_spec(GROUP_BASE, 10, "S13 qg-base under P2"), 20)
        rep = self.run(prep)
        routes = rep["arms"]["qg"]["quality_routes"]
        served = rep["arms"]["qg"]["served_models"]
        ok = (refused and rep["status"] == "COMPLETE" and routes and all(k.startswith("baseline") for k in routes)
              and set(served) == {"fake-base"})
        return ok, {"insufficient_refused": refused, "P2": self.ctx["P2"], "routes": routes, "served": served}

    def s14(self) -> tuple[bool, Any]:
        prep = self.prepare("s14-rollback-mid-run", "H", held_out_spec(GROUP, 30, "S14 rollback mid-run", 1), 60)
        n = [0]
        rolled: list[Any] = []

        def after_reserve(_: str) -> None:
            n[0] += 1
            if n[0] == 5:
                rolled.append(self.post("/admin/quality/policy/rollback", {"target_version": self.ctx["P"],
                                                                           "expected_version": self.ctx["P2"],
                                                                           "reason": "E-2 rollback control"}))
        rep = self.run(prep, Hooks(after_reserve=after_reserve))
        j = self.journal(prep[2])
        changed = [r for r in j if r.get("type") in ("envelope_changed", "stop")]
        ok = (rolled and rolled[0][0] == 200 and rep["status"] == "INCOMPLETE" and bool(changed)
              and rep["finished"] < rep["planned"])
        return ok, {"rollback_status": rolled[0][0] if rolled else None, "status": rep["status"],
                    "stops": rep["stop_reasons"], "finished": rep["finished"], "planned": rep["planned"]}

    def s15(self) -> tuple[bool, Any]:
        out = {}
        for kind in ("drop_settle", "served_model"):
            d = self.out / "damaged" / kind
            damage(Path(self.ctx["s11"][2]), d, kind)
            rep = self.verdict(d, self.ctx["s11_vspec"], self.out / "damaged" / f"verdict-{kind}.json")
            out[kind] = rep["arms"]["qg"]["verdict"]
        return all(v in ("INCOMPLETE", "FAIL") for v in out.values()), out

    def main(self) -> int:
        self.fx_expected = json.loads(Path(self.a.expected).read_text())
        self.setup()
        S = self.step
        S("S00", "held-out QG before any promotion is refused before dispatch", self.s00)
        S("S01", "register Q: 201, then the same spec 200 with the same id", self.s01)
        S("S02", "F1: calibration with an arm version unlike the permit is refused", self.s02)
        S("S02C", "cold-start contract: concurrent first requests are served or refused 503 before dispatch", self.s02c)
        S("S02W", "one sequential request activates the tenant's budget epoch before the concurrent runs", self.s02w)
        S("S03", "calibration Q complete, one registry snapshot, every reserve settled",
          lambda: self.calibrate("Q", "S03 calibration Q"))
        S("S03M", "register M and calibrate it (complete)",
          lambda: (lambda r: r if not r[0] else self.calibrate("M", "S09 calibration M"))(self.register_fresh("M")))
        S("S03N", "register N and calibrate it (complete)",
          lambda: (lambda r: r if not r[0] else self.calibrate("N", "S13 calibration N"))(self.register_fresh("N")))
        S("S04", "R: crash after one request", self.s04)
        S("S04R", "F2: a registry row edited and reverted refuses the resume before any request", self.s04r)
        S("S05", "a registry edit and revert while a run is in flight stops it (registry_changed)", self.s05)
        S("S06", "quality_batch against another epoch's id is refused", self.s06)
        S("S07", "adjudicate Q: ADJUDICATED with the frozen verdicts", self.s07)
        S("S08", "adjudicate Q again: 409 epoch_already_adjudicated", self.s08)
        S("S09", "M with one row dropped: stored REFUSED with the frozen reason, then 409", self.s09)
        S("S10", "preview and promote P (fake-cheap qualified in qg-dry)", self.s10)
        S("S11", "held-out under P: complete, qualified routes > 0, every answer inside P", self.s11)
        S("S12", "verdict v2 on S11 (frozen spec): no evidence problems", self.s12)
        S("S13", "N adjudicated INSUFFICIENT, its promotion refused; qg-base serves only baseline", self.s13)
        S("S14", "rollback while a held-out run is in flight stops it", self.s14)
        S("S15", "damaged copies of S11 are INCOMPLETE or FAIL", self.s15)
        return 0 if all(s["pass"] for s in self.steps) else 1


def plan_only(a: argparse.Namespace) -> int:
    """Every artifact the live run would write, built and validated by the real parsers - offline, no network."""
    fx = json.loads(Path(a.fixture).read_text())
    out = Path(a.out)
    org, commit, tree = "00000000-0000-4000-8000-000000000000", "0" * 40, "1" * 40
    checks = []
    for name, split, key in (("Q", "calibration", "calibration_Q"), ("H", "held_out", "held_out")):
        path = out / f"corpus-{name}.jsonl"
        csha = write_corpus(path, corpus_lines(fx["tasks"][key], split))
        spec = calibration_spec({"id": "x", "spec_sha256": "y", "registry_sha256": "z"}, "plan") \
            if split == "calibration" else held_out_spec(GROUP, None, "plan")
        ssha = dump(out / f"spec-{name}.json", spec)
        permit = validate_permit(permit_doc(fx, gateway="http://127.0.0.1:28650", commit=commit, tree=tree,
                                            corpus=path, corpus_sha=csha, spec_sha=ssha, org=org, max_calls=540))
        parse_live_spec(spec, permit)
        checks.append(f"{name}: permit + spec valid")
    vs = verdict_spec({k: "x" for k in live_verdict.IDENTITY_KEYS} | {"stage": "held_out"},
                      {g: 60 for g in fx["strata"]}, 1)
    live_verdict.parse_spec(vs)
    checks.append("verdict spec valid")
    print("\n".join(checks))
    return 0


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--fixture", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--plan-only", action="store_true")
    ap.add_argument("--gateway")
    ap.add_argument("--fake")
    ap.add_argument("--expected")
    ap.add_argument("--commit")
    ap.add_argument("--tree")
    ap.add_argument("--deadline-minutes", type=int, default=45)
    a = ap.parse_args(argv)
    if a.plan_only:
        return plan_only(a)
    admin = os.environ.get("E2_ADMIN", "")
    if ":" not in admin or not all([a.gateway, a.fake, a.expected, a.commit, a.tree]):
        print("refused: E2_ADMIN (user:password) and --gateway --fake --expected --commit --tree are required",
              file=sys.stderr)
        return 2
    d = Driver(a, admin)
    try:
        rc = d.main()
    except Abort as e:
        print(f"ABORT: {e}", file=sys.stderr)
        rc = 3
    dump(d.out / "summary.json", {"rc": rc, "steps": [{k: s[k] for k in ("step", "pass", "fake_requests")}
                                                       for s in d.steps],
                                  "fake_requests_total": sum(s["fake_requests"] for s in d.steps)})
    return rc


if __name__ == "__main__":
    raise SystemExit(main())
