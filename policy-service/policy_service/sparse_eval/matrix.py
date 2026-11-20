"""Expand the preregistered spec into runs, execute them all, and write the primary report.

Every preregistered seed of every cell is run and reported, including results that look bad. Nothing is
filtered, tuned or re-run selectively: the report's run count must equal the expansion's.
"""
from __future__ import annotations

import hashlib
import json
import statistics
from concurrent.futures import ProcessPoolExecutor
from dataclasses import asdict
from pathlib import Path
from typing import Any

from .feedback import FeedbackConfig
from .runner import RunConfig, RunResult, run
from .world import WORLDS

SPEC_PATH = Path(__file__).with_name("spec.v1.json")


def load_spec(path: Path = SPEC_PATH) -> tuple[dict[str, Any], str]:
    raw = path.read_bytes()
    spec: dict[str, Any] = json.loads(raw)
    if spec.get("schema") != "sparse-eval-spec/v1":
        raise ValueError(f"unknown spec schema {spec.get('schema')!r}")
    if spec.get("mode") != "synthetic":
        raise ValueError("this matrix runs synthetic experiments only")
    return spec, hashlib.sha256(raw).hexdigest()


def expand(spec: dict[str, Any]) -> list[tuple[str, RunConfig]]:
    runs: list[tuple[str, RunConfig]] = []
    for block in spec["blocks"]:
        faults = block.get("faults", {})
        for world in block.get("worlds", spec["worlds"]):
            for learner in spec["learners"]:
                for mechanism in block["mechanisms"]:
                    for rate in block["rates"]:
                        for preference in block["preferences"]:
                            for seed in spec["seeds"]:
                                fb = FeedbackConfig(rate=rate, mechanism=mechanism, preference=preference,
                                                    loss=faults.get("loss", 0.0),
                                                    duplicate=faults.get("duplicate", 0.0),
                                                    max_delay=faults.get("max_delay", 0),
                                                    revise=faults.get("revise", 0.0),
                                                    reorder=faults.get("reorder", False))
                                runs.append((block["name"], RunConfig(
                                    world=world, learner=learner, feedback=fb, seed=seed,
                                    decisions=spec["decisions"], params_refresh=spec["params_refresh_decisions"],
                                    exploration_floor=spec["exploration_floor"], lints_v=spec["lints_v"],
                                    change_world_at=block.get("change_at"),
                                    change_world_to=block.get("change_world_to"))))
    return runs


def _execute(item: tuple[str, RunConfig]) -> tuple[str, RunResult]:
    block, cfg = item
    return block, run(cfg)


def execute(spec: dict[str, Any], workers: int = 1) -> list[tuple[str, RunResult]]:
    runs = expand(spec)
    if workers <= 1:
        return [_execute(r) for r in runs]
    with ProcessPoolExecutor(max_workers=workers) as pool:
        return list(pool.map(_execute, runs, chunksize=4))


def _cell_key(block: str, r: RunResult) -> tuple[str, str, str, str]:
    c = r.config
    world = c["world"] + (f"->{c['change_world_to']}@{c['change_world_at']}" if c.get("change_world_at") else "")
    return block, world, c["learner"], c["feedback_label"]


def summarize(results: list[tuple[str, RunResult]]) -> list[dict[str, Any]]:
    cells: dict[tuple[str, str, str, str], list[RunResult]] = {}
    for block, r in results:
        cells.setdefault(_cell_key(block, r), []).append(r)
    rows = []
    for (block, world, learner, label), rs in cells.items():
        def stat(values: list[float]) -> dict[str, float]:
            return {"median": statistics.median(values), "min": min(values), "max": max(values)}
        code_share_a = [
            (r.late_window_selection.get("code", {}).get("arm-a", 0)
             / max(1, sum(r.late_window_selection.get("code", {}).values()))) for r in rs]
        rows.append({
            "block": block, "world": world, "learner": learner, "feedback": label, "seeds": len(rs),
            "applied_feedback_fraction": stat([r.applied_feedback_fraction for r in rs]),
            "quality_mass_share": stat([r.quality_mass_share for r in rs]),
            "late_success_all": stat([r.late_window_success.get("all", 0.0) for r in rs]),
            "late_success_code": stat([r.late_window_success.get("code", 0.0) for r in rs]),
            "late_code_share_arm_a": stat(code_share_a),
            "spend_usd": stat([r.spend_usd for r in rs]),
            "best_fixed_success": stat([max(b["success"] for b in r.fixed_arm_baselines.values()) for r in rs]),
            "reconcile_problems": sorted({p for r in rs for p in r.reconcile_problems}),
        })
    return rows


def dilution_verdict(rows: list[dict[str, Any]], learner: str) -> dict[str, Any]:
    """The preregistered rule (spec ``verdict_rule``), evaluated on the median seed. Reported either way."""
    def find(rate: str) -> dict[str, Any] | None:
        for row in rows:
            if (row["block"] == "rate_sweep" and row["world"] == "cheap_fails_hard" and row["learner"] == learner
                    and row["feedback"] == f"random@{rate} p=0.3"):
                return row
        return None
    zero, one = find("0"), find("0.01")
    if zero is None or one is None:
        return {"learner": learner, "verdict": "not evaluable", "reason": "cells missing"}
    best = one["best_fixed_success"]["median"]
    c0 = zero["late_success_code"]["median"]
    c1 = one["late_success_code"]["median"]
    best_code = max(a.success["code"] for a in WORLDS["cheap_fails_hard"].arms)
    reproduced = abs(c1 - c0) <= 0.05 and (best_code - c1) >= 0.25
    return {"learner": learner, "verdict": "reproduced" if reproduced else "not reproduced",
            "late_code_success_at_0pct": c0, "late_code_success_at_1pct": c1,
            "best_declared_code_success": best_code, "best_fixed_arm_overall_success": best}


def write_report(out: Path, spec: dict[str, Any], spec_sha: str, results: list[tuple[str, RunResult]]) -> Path:
    out.mkdir(parents=True, exist_ok=True)
    rows = summarize(results)
    verdicts = [dilution_verdict(rows, learner) for learner in spec["learners"]]
    doc = {
        "schema": "sparse-eval-report/v1",
        "mode": "synthetic",
        "qualification": "not_applicable_synthetic",
        "claim": "Synthetic anonymous arms. Characterises learner mechanics under declared assumptions; says "
                 "nothing about any provider, model, workload, live quality or cost saving.",
        "spec_sha256": spec_sha,
        "spec": spec,
        "runs_expected": len(expand(spec)),
        "runs_reported": len(results),
        "dilution_verdicts": verdicts,
        "cells": rows,
        "runs": [{"block": b, **asdict(r)} for b, r in results],
    }
    path = out / "sparse-eval-report.json"
    path.write_text(json.dumps(doc, indent=1, sort_keys=True, default=str) + "\n")
    (out / "sparse-eval-summary.md").write_text(_markdown(doc))
    return path


def _fmt(s: dict[str, float]) -> str:
    return f"{s['median']:.3f} [{s['min']:.3f}-{s['max']:.3f}]"


def _markdown(doc: dict[str, Any]) -> str:
    lines = [
        "# Sparse-feedback experiment (SYNTHETIC)",
        "",
        f"Spec sha256 `{doc['spec_sha256']}`. Runs expected {doc['runs_expected']}, reported {doc['runs_reported']}.",
        "Mode: synthetic. Qualification: not applicable. Values are median [min-max] over the preregistered seeds.",
        "",
        "## Preregistered dilution verdicts",
        "",
    ]
    for v in doc["dilution_verdicts"]:
        lines.append(f"- **{v['learner']}**: {v['verdict']} - {json.dumps({k: v[k] for k in v if k != 'learner'})}")
    lines += ["", "## Cells", "",
              "| block | world | learner | feedback | applied fraction | quality mass share | late success (all) "
              "| late success (code) | late code share arm-a | spend USD | reconcile |",
              "|---|---|---|---|---|---|---|---|---|---|---|"]
    for r in doc["cells"]:
        lines.append(f"| {r['block']} | {r['world']} | {r['learner']} | {r['feedback']} | "
                     f"{_fmt(r['applied_feedback_fraction'])} | {_fmt(r['quality_mass_share'])} | "
                     f"{_fmt(r['late_success_all'])} | {_fmt(r['late_success_code'])} | "
                     f"{_fmt(r['late_code_share_arm_a'])} | {_fmt(r['spend_usd'])} | "
                     f"{'ok' if not r['reconcile_problems'] else ';'.join(r['reconcile_problems'])} |")
    return "\n".join(lines) + "\n"
