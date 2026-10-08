"""Offline tests for the E-2 tooling (no network, no gateway): the fake provider's answers and cap, the driver's
builders validated by the REAL permit / spec / verdict parsers, and the damage and drop helpers.

Run from policy-service so the real modules import:  cd policy-service && uv run pytest ../load-test/e2/test_e2.py
"""
from __future__ import annotations

import importlib.util
import json
import sys
from pathlib import Path

import pytest

HERE = Path(__file__).parent
sys.path.insert(0, str(HERE.parent.parent / "policy-service"))


def _load(name: str, file: str):
    spec = importlib.util.spec_from_file_location(name, HERE / file)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


fakep = _load("e2_fake", "e2-fake-provider.py")
driver = _load("e2_driver", "e2-driver.py")
FX = json.loads((HERE / "fixture.json").read_text())


def req(model: str, text: str, stream: bool = False) -> dict:
    return {"model": model, "stream": stream, "messages": [{"role": "user", "content": text}]}


def test_every_corpus_case_gets_the_fixture_answer_with_exact_usage() -> None:
    fake = fakep.Fake(FX, cap=10**6)
    for key, split in (("calibration_Q", "calibration"), ("held_out", "held_out"), ("calibration_R", "calibration")):
        for line in driver.corpus_lines(FX["tasks"][key], split):
            for m in driver.MODELS:
                st, body, entry = fake.answer(req(m, line["messages"][0]["content"]))
                assert st == 200 and entry["task"] == line["id"]
                want = "yes" if FX["answers"][m][line["id"]] else "no"
                assert body["choices"][0]["message"]["content"] == want
                assert body["usage"] == {"prompt_tokens": 25, "completion_tokens": 5, "total_tokens": 30}
                assert body["model"] == m


def test_the_fake_refuses_streams_unknown_models_and_unknown_tasks() -> None:
    fake = fakep.Fake(FX, cap=100)
    assert fake.answer(req("fake-cheap", "E2 task q-s1-000: x", stream=True))[0] == 400
    assert fake.answer(req("gpt-4o", "E2 task q-s1-000: x"))[0] == 400
    assert fake.answer(req("fake-cheap", "no task here"))[0] == 400
    assert fake.answer(req("fake-cheap", "E2 task z-s9-999: x"))[0] == 400
    assert len(fake.log) == 4                         # refusals are logged too: the witness counts every arrival


def test_the_hard_cap_refuses_everything_after_it() -> None:
    fake = fakep.Fake(FX, cap=3)
    codes = [fake.answer(req("fake-base", "E2 task q-s1-001: x"))[0] for _ in range(5)]
    assert codes == [200, 200, 200, 429, 429]


def test_the_answer_table_matches_the_frozen_rates() -> None:
    q = [t["task_id"] for t in FX["tasks"]["calibration_Q"]]
    assert sum(FX["answers"]["fake-strong"][t] for t in q) == 180
    assert sum(FX["answers"]["fake-cheap"][t] for t in q) == 171         # 57 / 60 per group
    assert sum(FX["answers"]["fake-base"][t] for t in q) == 162          # 54 / 60 per group


def test_plan_only_builds_artifacts_the_real_parsers_accept(tmp_path: Path) -> None:
    assert driver.main(["--plan-only", "--fixture", str(HERE / "fixture.json"), "--out", str(tmp_path)]) == 0


def test_a_permit_with_another_version_is_still_a_valid_permit_so_the_runner_must_refuse_it(tmp_path: Path) -> None:
    from policy_service.sparse_eval.live import validate_permit
    p = validate_permit(driver.permit_doc(FX, gateway="http://127.0.0.1:1", commit="0" * 40, tree="1" * 40,
                                          corpus=tmp_path / "c", corpus_sha="2" * 64, spec_sha="3" * 64,
                                          org="00000000-0000-4000-8000-000000000000", max_calls=1,
                                          versions={"fake-cheap": "fc-2"}))
    assert p.models["fake-cheap"].version == "fc-2" and p.models["fake-base"].version == "fb-1"


def test_calibration_arms_pin_one_model_each() -> None:
    s = driver.calibration_spec({"id": "e", "spec_sha256": "s", "registry_sha256": "r"}, "n")
    assert [(a["name"], a["model"], a["candidates"]) for a in s["arms"]] == [
        ("base", "fake-base", ["fake-base"]), ("cheap", "fake-cheap", ["fake-cheap"]),
        ("strong", "fake-strong", ["fake-strong"])]


def test_drop_row_removes_exactly_one_row() -> None:
    b = {"schema": "x", "rows": [{"task_id": "m-s2-005", "model": "fake-cheap"}, {"task_id": "m-s2-005", "model":
                                                                                 "fake-base"}]}
    out = driver.drop_row(b, "m-s2-005", "fake-cheap")
    assert out["rows"] == [{"task_id": "m-s2-005", "model": "fake-base"}] and len(b["rows"]) == 2
    with pytest.raises(ValueError):
        driver.drop_row(b, "m-s2-999", "fake-cheap")


def test_damage_edits_a_copy_only(tmp_path: Path) -> None:
    run = tmp_path / "run"
    run.mkdir()
    lines = [{"type": "header"}, {"type": "reserve", "attempt": "qg:h:1"}, {"type": "settle", "attempt": "qg:h:1"},
             {"type": "case_result", "arm": "qg", "class": "ok", "served_model": "fake-cheap"}]
    (run / "journal.jsonl").write_text("".join(json.dumps(x) + "\n" for x in lines))
    original = (run / "journal.jsonl").read_bytes()
    driver.damage(run, tmp_path / "a", "drop_settle")
    driver.damage(run, tmp_path / "b", "served_model")
    assert (run / "journal.jsonl").read_bytes() == original
    a = [json.loads(x) for x in (tmp_path / "a" / "journal.jsonl").read_text().splitlines()]
    assert [r["type"] for r in a] == ["header", "reserve", "case_result"]
    b = [json.loads(x) for x in (tmp_path / "b" / "journal.jsonl").read_text().splitlines()]
    assert b[3]["served_model"] == "fake-strong"


def test_allotments_fit_the_fixture_budget() -> None:
    assert sum(driver.ALLOT.values()) <= FX["request_budget"]["total_max"] <= 1500
    assert driver.ALLOT["S03"] == 3 * len(FX["tasks"]["calibration_Q"])
    assert driver.ALLOT["S11"] == 2 * len(FX["tasks"]["held_out"])


def test_the_expectation_file_names_the_fixture_candidates() -> None:
    want = json.loads((HERE / "E2-EXPECTED.json").read_text())
    keys = {f"{c['model']}@{c['model_version']}" for c in FX["specs"]["Q"]["candidates"]}
    assert set(want["Q"]) == keys == set(want["N"])
