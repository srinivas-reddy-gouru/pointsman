"""Turn a COMPLETE calibration run into the gateway's quality adjudication input (review 36, adaptive-evaluation plan v2).

quality-guarded routing qualifies a model only through ``POST /admin/quality/epochs`` (a frozen spec whose manifest is the
exact cohort) and ``POST /admin/quality/epochs/{id}/adjudicate`` (one sealed batch, every expected (task, model) pair
once). This module builds both pieces from the live runner's calibration-stage artifacts, so the labels that qualify a
model come from fully accounted gateway calls on the CALIBRATION split - never from dev data and never from the final
held-out split:

  manifest   ``{"tasks": [{"task_id", "group"}]}`` - every calibration case of the frozen corpus, group = stratum;
  batch      ``{"schema": "pointsman.quality-eval-batch/v2", "rows": [...]}`` - per case per pinned arm: ``success``
             (class ok, graded pass), ``failure`` (class ok, graded fail) or ``missing`` (any service failure or timeout:
             the doc's rule; a failure is a row, never an omission).

It REFUSES a run that is not COMPLETE, whose stage is not calibration, whose identity differs between the journal header
and results.json or names another corpus, that left any reservation unsettled, that lacks a result for any (arm, case),
or whose served model differs from the arm's single pinned model. ``model_version`` comes from the permit's approved
list. Nothing here calls the gateway: the operator registers the epoch and submits the batch, and the server binds the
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


def build(run_dir: str | Path, corpus_path: str | Path, permit_path: str | Path) -> dict[str, Any]:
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
    versions = {m["model"]: m["version"] for m in permit["live_evaluation"]["approved_models_and_versions"]}
    tasks = []
    for line in corpus.read_text().splitlines():
        if line.strip():
            c = json.loads(line)
            if c["split"] == "calibration":
                tasks.append({"task_id": c["id"], "group": c["stratum"]})
    if not tasks:
        raise BatchRefused("the corpus has no calibration split")
    reserves = {r["attempt"] for r in lines if r.get("type") == "reserve"}
    settles = [r["attempt"] for r in lines if r.get("type") == "settle"]
    if len(settles) != len(set(settles)) or set(settles) != reserves:
        raise BatchRefused("reservations and settlements do not reconcile one to one")
    arms = {name: a["model_requested"] for name, a in (report.get("arms") or {}).items()}
    results: dict[tuple[str, str], dict[str, Any]] = {}
    for r in lines:
        if r.get("type") == "case_result":
            key = (r["arm"], r["case"])
            if key in results:
                raise BatchRefused(f"duplicate result {key}")
            results[key] = r
    rows = []
    for arm, model in sorted(arms.items()):
        if model not in versions:
            raise BatchRefused(f"arm {arm} model {model} is not in the permit's approved list")
        for t in tasks:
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
    return {"manifest": {"tasks": tasks}, "batch": {"schema": BATCH_SCHEMA, "rows": rows},
            "source": {"identity": ident, "rows": len(rows)}}


def main(argv: list[str] | None = None) -> int:
    args = sys.argv[1:] if argv is None else argv
    if len(args) != 4:
        print("usage: quality_batch RUN_DIR CORPUS PERMIT OUT_JSON", file=sys.stderr)
        return 2
    try:
        out = build(*args[:3])
    except (BatchRefused, OSError, ValueError, KeyError) as e:
        print(f"refused: {e}", file=sys.stderr)
        return 2
    target = Path(args[3])
    if target.exists():
        print(f"refused: {target} exists", file=sys.stderr)
        return 2
    target.write_text(json.dumps(out, indent=1, sort_keys=True))
    print(json.dumps(out["source"]))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
