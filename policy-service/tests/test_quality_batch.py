"""quality_batch: a COMPLETE calibration run becomes exactly the gateway's adjudication cohort; anything less refuses.
Real runner artifacts from the fake gateway (test_live_runner's fixtures), plus damaged copies."""
from __future__ import annotations

import json
import re
import threading
from collections.abc import Iterator
from http.server import ThreadingHTTPServer
from pathlib import Path
from typing import Any

import pytest

from policy_service.sparse_eval import quality_batch as qb
from tests import test_live_runner as tlr

# The gateway's EvaluationBatch.Row JSON properties (gateway/.../quality/adjudication/EvaluationBatch.java)
JAVA_ROW = Path(__file__).resolve().parents[2] / "gateway/src/main/java/dev/pointsman/gateway/quality/adjudication/EvaluationBatch.java"


@pytest.fixture
def gateway() -> Iterator[Any]:
    f = tlr.Fake()
    srv = ThreadingHTTPServer(("127.0.0.1", 0), tlr.handler_for(f))
    f.url = f"http://127.0.0.1:{srv.server_address[1]}"
    t = threading.Thread(target=srv.serve_forever, daemon=True)
    t.start()
    yield f
    srv.shutdown()
    srv.server_close()


def calibration_run(tmp: Path, fake: Any, answers: dict[str, str]) -> tlr.Setup:
    fake.answers = answers
    arms = [{"name": "a", "model": "model-a", "candidates": ["model-a"]}]
    s = tlr.setup(tmp, fake, corpus=tlr.calibration_corpus(),
                  spec=tlr.spec_doc(stage="calibration", splits=["calibration"], frozen=True, arms=arms,
                                    calibration_epoch=tlr.CAL_EPOCH))
    assert tlr.go(s)["status"] == "COMPLETE"
    return s


def test_a_complete_calibration_run_is_exactly_the_cohort(tmp_path: Path, gateway: Any) -> None:
    s = calibration_run(tmp_path, gateway, {"q-k0": "yes", "q-k1": "no", "q-k2": "yes"})
    out = qb.build(s.out, tmp_path / "corpus.jsonl", s.permit, "ep-1")
    assert out["epoch_id"] == "ep-1" and out["epoch_spec_sha256"] == "s" * 64
    rows = out["batch"]["rows"]
    assert [(r["task_id"], r["outcome"]) for r in rows] == [("k0", "success"), ("k1", "failure"), ("k2", "success")]
    assert {r["model"] for r in rows} == {"model-a"} and {r["model_version"] for r in rows} == {"a-2026-10"}   # the epoch's, equal to the permit's
    java = set(re.findall(r'@JsonProperty\("([a-z_]+)"\)', JAVA_ROW.read_text().split("public record Row(")[1]))
    assert set(rows[0]) <= java, (set(rows[0]), java)
    assert out["batch"]["schema"] == "pointsman.quality-eval-batch/v2"


@pytest.mark.parametrize("damage", ["drop_settle", "drop_result", "other_model", "incomplete", "other_stage",
                                    "duplicate_result", "tampered_epoch", "no_epoch_view", "no_epoch_record",
                                    "second_start_snapshot", "registry_changed", "resume_mismatch", "permit_version"])
def test_damaged_calibration_artifacts_refuse(tmp_path: Path, gateway: Any, damage: str) -> None:
    s = calibration_run(tmp_path, gateway, {f"q-k{i}": "yes" for i in range(3)})
    run = Path(s.out)
    lines = [json.loads(x) for x in (run / "journal.jsonl").read_text().splitlines() if x.strip()]
    report = json.loads((run / "results.json").read_text())
    if damage == "drop_settle":
        lines.remove(next(r for r in lines if r.get("type") == "settle"))
    elif damage == "drop_result":
        lines.remove(next(r for r in lines if r.get("type") == "case_result"))
    elif damage == "other_model":
        next(r for r in lines if r.get("type") == "case_result")["served_model"] = "model-b"
    elif damage == "incomplete":
        report["status"] = "INCOMPLETE"
    elif damage == "other_stage":
        report["identity"]["stage"] = "held_out"
        lines[0]["stage"] = "held_out"
    elif damage == "duplicate_result":
        lines.append(next(r for r in lines if r.get("type") == "case_result"))
    elif damage == "tampered_epoch":
        doc = json.loads((run / "calibration-epoch.json").read_text())
        doc["spec"]["manifest"]["tasks"].pop()
        (run / "calibration-epoch.json").write_text(json.dumps(doc))
    elif damage == "no_epoch_view":
        (run / "calibration-epoch.json").unlink()
    elif damage == "no_epoch_record":
        lines = [r for r in lines if r.get("type") != "calibration_epoch"]
    elif damage == "second_start_snapshot":
        lines.append({"type": "registry_snapshot", "phase": "start", "sha256": "f" * 64})
    elif damage == "registry_changed":
        lines.append({"type": "registry_changed", "phase": "during", "sha256": "f" * 64})
    elif damage == "resume_mismatch":
        lines.append({"type": "resume_check", "view_sha256": "e" * 64, "registry_sha256": "f" * 64})
    elif damage == "permit_version":
        doc = json.loads(Path(s.permit).read_text())
        doc["live_evaluation"]["approved_models_and_versions"][0]["version"] = "a-2026-11"
        Path(s.permit).write_text(json.dumps(doc))
    (run / "journal.jsonl").write_text("".join(json.dumps(r) + "\n" for r in lines))
    (run / "results.json").write_text(json.dumps(report))
    with pytest.raises(qb.BatchRefused):
        qb.build(run, tmp_path / "corpus.jsonl", s.permit, "ep-1")


def test_a_service_failure_is_a_missing_row_not_an_omission(tmp_path: Path, gateway: Any) -> None:
    s = calibration_run(tmp_path, gateway, {f"q-k{i}": "yes" for i in range(3)})
    run = Path(s.out)
    lines = [json.loads(x) for x in (run / "journal.jsonl").read_text().splitlines() if x.strip()]
    r = next(x for x in lines if x.get("type") == "case_result" and x["case"] == "k1")
    r.update({"class": "timeout", "graded_pass": None, "served_model": None})
    (run / "journal.jsonl").write_text("".join(json.dumps(x) + "\n" for x in lines))
    rows = qb.build(run, tmp_path / "corpus.jsonl", s.permit, "ep-1")["batch"]["rows"]
    assert [(x["task_id"], x["outcome"]) for x in rows] == [("k0", "success"), ("k1", "missing"), ("k2", "success")]



def test_conversion_against_another_epoch_refuses(tmp_path: Path, gateway: Any) -> None:
    s = calibration_run(tmp_path, gateway, {f"q-k{i}": "yes" for i in range(3)})
    with pytest.raises(qb.BatchRefused, match="not ep-2"):
        qb.build(s.out, tmp_path / "corpus.jsonl", s.permit, "ep-2")
