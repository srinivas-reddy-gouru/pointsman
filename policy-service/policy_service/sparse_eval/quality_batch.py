"""Turn a COMPLETE calibration run into the gateway's quality adjudication input (review 36, adaptive-evaluation plan v2).

quality-guarded routing qualifies a model only through ``POST /admin/quality/epochs`` (a frozen spec whose manifest is the
exact cohort) and ``POST /admin/quality/epochs/{id}/adjudicate`` (one sealed batch, every expected (task, model) pair
once). This module builds both pieces from the live runner's calibration-stage artifacts, so the labels that qualify a
model come from fully accounted gateway calls on the CALIBRATION split - never from dev data and never from the final
held-out split:

  cohort     the REGISTERED epoch's manifest and model versions (review 39: the epoch is registered before the
             calibration run, which the runner verifies; this module re-derives nothing from the corpus);
  batch      ``{"schema": "pointsman.quality-eval-batch/v2", "rows": [...]}`` - per case per pinned arm: ``success``
             (class ok, graded pass), ``failure`` (class ok, graded fail) or ``missing`` (any service failure or timeout:
             the doc's rule; a failure is a row, never an omission).

It REFUSES a run that is not COMPLETE, whose stage is not calibration, whose identity differs between the journal header
and results.json or names another corpus, that left any reservation unsettled, that lacks a result for any (arm, case),
or whose served model differs from the arm's single pinned model; or whose epoch is not the expected registered one.
``model_version`` comes from the registered epoch; every arm model must also be in the permit's approved list. Nothing here calls the gateway: the operator registers the epoch and submits the batch, and the server binds the
evaluated registry identity itself."""
from __future__ import annotations

import hashlib
import json
import sys
from pathlib import Path
from typing import Any

BATCH_SCHEMA = "pointsman.quality-eval-batch/v2"


class BatchRefused(Exception):
    pass


def build(run_dir: str | Path, corpus_path: str | Path, permit_path: str | Path, expected_epoch_id: str) -> dict[str, Any]:
    run, corpus = Path(run_dir), Path(corpus_path)
    report = json.loads((run / "results.json").read_text())
    lines = [json.loads(x) for x in (run / "journal.jsonl").read_text().splitlines() if x.strip()]
    if not lines or lines[0].get("type") != "header":
        raise BatchRefused("journal has no header")
    ident = report.get("identity") or {}
    if any(lines[0].get(k) != v for k, v in ident.items()) or not ident:
        raise BatchRefused("journal header and results.json identities differ")
    if ident.get("stage") != "calibration":
        raise BatchRefused(f"stage {ident.get('stage')!r} is not calibration")
    if report.get("status") != "COMPLETE" or report.get("stop_reasons"):
        raise BatchRefused(f"run is {report.get('status')} (stops {report.get('stop_reasons')})")
    if hashlib.sha256(corpus.read_bytes()).hexdigest() != ident.get("corpus_sha256"):
        raise BatchRefused("the corpus is not the run's corpus")
    permit = json.loads(Path(permit_path).read_text())
    approved = {m["model"]: m["version"] for m in permit["live_evaluation"]["approved_models_and_versions"]}
    # review 39: the cohort is the REGISTERED epoch's, verified by the runner before dispatch and kept beside the journal
    recs = [r for r in lines if r.get("type") == "calibration_epoch"]
    try:
        raw = (run / "calibration-epoch.json").read_bytes()
        epoch = json.loads(raw)
    except (OSError, ValueError) as e:
        raise BatchRefused(f"calibration-epoch.json missing or unreadable: {e}") from e
    if len(recs) != 1 or recs[0].get("view_sha256") != hashlib.sha256(raw).hexdigest():
        raise BatchRefused("calibration-epoch.json is not the epoch view the runner verified")
    if epoch.get("id") != expected_epoch_id or recs[0].get("id") != expected_epoch_id:
        raise BatchRefused(f"this run produced evidence for epoch {epoch.get('id')}, not {expected_epoch_id}")
    spec = epoch.get("spec") or {}
    refs = [spec.get("baseline") or {}, *(spec.get("candidates") or [])]
    versions = {m.get("model"): m.get("model_version") for m in refs}
    for model, version in versions.items():                  # F1 (review 40): model AND version, never the name alone
        if not version or approved.get(model) != version:
            raise BatchRefused(f"the epoch evaluates {model}@{version}; the permit approves {model}@{approved.get(model)}")
    # F2 (review 40): one registry identity for the whole run, resumes included
    start = [r for r in lines if r.get("type") == "registry_snapshot" and r.get("phase") == "start"]
    if len(start) != 1 or start[0].get("sha256") != recs[0].get("registry_sha256"):
        raise BatchRefused("the run has no single initial registry snapshot equal to the one frozen before registration")
    if any(r.get("type") == "registry_changed" for r in lines):
        raise BatchRefused("the evaluated registry rows changed during the run")
    if any(r.get("type") == "resume_check" and (r.get("registry_sha256") != start[0].get("sha256")
                                                or r.get("view_sha256") != recs[0].get("view_sha256")) for r in lines):
        raise BatchRefused("a resume observed a different epoch view or registry identity")
    tasks = [{"task_id": t["task_id"], "group": t["group"], "models": t.get("models")}
             for t in (spec.get("manifest") or {}).get("tasks") or []]
    if not tasks:
        raise BatchRefused("the registered epoch has no manifest")
    reserves = {r["attempt"] for r in lines if r.get("type") == "reserve"}
    settles = [r["attempt"] for r in lines if r.get("type") == "settle"]
    if len(settles) != len(set(settles)) or set(settles) != reserves:
        raise BatchRefused("reservations and settlements do not reconcile one to one")
    arms = {name: a["model_requested"] for name, a in (report.get("arms") or {}).items()}
    if set(arms.values()) != set(versions):
        raise BatchRefused(f"the run's arms {sorted(set(arms.values()))} are not the epoch's models {sorted(versions)}")
    results: dict[tuple[str, str], dict[str, Any]] = {}
    for r in lines:
        if r.get("type") == "case_result":
            key = (r["arm"], r["case"])
            if key in results:
                raise BatchRefused(f"duplicate result {key}")
            results[key] = r
    rows = []
    for arm, model in sorted(arms.items()):
        if approved.get(model) != versions.get(model):
            raise BatchRefused(f"arm {arm} model {model} is not approved at the epoch's version")
        for t in tasks:
            if t["models"] and model not in t["models"]:
                continue                                       # the manifest assigns this task to other models only
            r = results.get((arm, t["task_id"]))
            if r is None:
                raise BatchRefused(f"no result for {arm}/{t['task_id']}")
            if r.get("class") == "ok":
                if r.get("served_model") != model:
                    raise BatchRefused(f"{arm}/{t['task_id']} was served by {r.get('served_model')!r}, not {model}")
                outcome = "success" if r.get("graded_pass") is True else "failure"
            else:
                outcome = "missing"
            rows.append({"task_id": t["task_id"], "group": t["group"], "model": model, "model_version": versions[model],
                         "outcome": outcome})
    return {"epoch_id": expected_epoch_id, "epoch_spec_sha256": epoch.get("spec_sha256"),
            "batch": {"schema": BATCH_SCHEMA, "rows": rows}, "source": {"identity": ident, "rows": len(rows)}}


def main(argv: list[str] | None = None) -> int:
    args = sys.argv[1:] if argv is None else argv
    if len(args) != 5:
        print("usage: quality_batch RUN_DIR CORPUS PERMIT EXPECTED_EPOCH_ID OUT_JSON", file=sys.stderr)
        return 2
    try:
        out = build(*args[:4])
    except (BatchRefused, OSError, ValueError, KeyError) as e:
        print(f"refused: {e}", file=sys.stderr)
        return 2
    target = Path(args[4])
    if target.exists():
        print(f"refused: {target} exists", file=sys.stderr)
        return 2
    target.write_text(json.dumps(out, indent=1, sort_keys=True))
    print(json.dumps(out["source"]))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
