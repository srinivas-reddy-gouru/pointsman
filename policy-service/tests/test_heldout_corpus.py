"""The held-out corpus builder (adaptive-evaluation plan, repair 6.3): hash-bound sources, exclusion of the August corpus,
disjoint splits, refusal on short supply, and graders that accept the right answer and reject wrong or misplaced ones.
Synthetic sources in the real formats; no download."""
import csv
import hashlib
import json

import pytest

from policy_service.sparse_eval import heldout_corpus as hc
from policy_service.sparse_eval.live_contract import Grader, grade


def write_sources(d, n_gsm=40, n_mmlu=40, n_hs=40):
    (d / "gsm.jsonl").write_text("".join(
        json.dumps({"question": f"Tom has {i} apples and buys {i} more. How many?", "answer": f"steps\n#### {2 * i + 1000}"}) + "\n"
        for i in range(n_gsm)))
    (d / "mmlu").mkdir()
    for subj in ("astronomy", "law"):
        with (d / "mmlu" / f"{subj}_test.csv").open("w", newline="") as fh:
            w = csv.writer(fh)
            for i in range(n_mmlu // 2):
                w.writerow([f"{subj} question number {i}?", "a", "b", "c", "d", "ABCD"[i % 4]])
    (d / "hs.jsonl").write_text("".join(
        json.dumps({"ctx": f"A person walks to shop {i} and", "endings": ["w", "x", "y", "z"], "label": str(i % 4)}) + "\n"
        for i in range(n_hs)))


def sha(p):
    return hashlib.sha256(p.read_bytes()).hexdigest()


def spec(d, exclude_lines=(), sizes=None, **over):
    (d / "aug.jsonl").write_text("".join(json.dumps({"body": {"messages": [{"role": "user", "content": c}]}}) + "\n"
                                         for c in exclude_lines))
    doc = {"schema": hc.SPEC_SCHEMA, "seed": 7,
           "sources": {"gsm8k_train": {"path": "gsm.jsonl", "sha256": sha(d / "gsm.jsonl")},
                       "mmlu_test_dir": {"path": "mmlu", "sha256": hc.sha256_dir(d / "mmlu", "*_test.csv")},
                       "hellaswag_val": {"path": "hs.jsonl", "sha256": sha(d / "hs.jsonl")}},
           "exclude": {"path": "aug.jsonl", "sha256": sha(d / "aug.jsonl")},
           "sizes": sizes or {s: {"dev": 10, "calibration": 5, "held_out": 15} for s in hc.STRATA}}
    doc.update(over)
    (d / "spec.json").write_text(json.dumps(doc))
    return d / "spec.json"


def run(d, sp, tag="o"):
    return hc.build(sp, d / f"{tag}.jsonl", d / f"{tag}.sidecar.jsonl", d / f"{tag}.receipt.json")


def cases(d, tag="o"):
    return [json.loads(line) for line in (d / f"{tag}.jsonl").read_text().splitlines()]


def test_builds_the_live_schema_with_disjoint_splits(tmp_path):
    write_sources(tmp_path)
    r = run(tmp_path, spec(tmp_path))
    cs = cases(tmp_path)
    assert r["cases"] == len(cs) == 90
    for c in cs:
        assert set(c) == {"id", "split", "stratum", "messages", "grader"}
        assert c["grader"]["kind"] == "regex" and c["split"] in hc.SPLIT_ORDER
    for st in hc.STRATA:
        got = {sp: {c["messages"][0]["content"] for c in cs if c["stratum"] == st and c["split"] == sp}
               for sp in hc.SPLIT_ORDER}
        assert [len(got[sp]) for sp in hc.SPLIT_ORDER] == [10, 5, 15]
        assert not (got["dev"] & got["calibration"]) and not (got["dev"] & got["held_out"]) \
            and not (got["calibration"] & got["held_out"])
    assert r["corpus_sha256"] == sha(tmp_path / "o.jsonl")


def test_items_in_the_exclusion_corpus_are_never_drawn(tmp_path):
    write_sources(tmp_path, n_gsm=31)
    excluded = "Tom has 3 apples and buys 3 more. How many?" + hc.GSM_SUFFIX
    r = run(tmp_path, spec(tmp_path, exclude_lines=[excluded]))
    assert r["strata"]["math"]["dropped_excluded"] == 1 and r["strata"]["math"]["usable"] == 30
    assert all("Tom has 3 apples" not in c["messages"][0]["content"] for c in cases(tmp_path))


def test_short_supply_refuses_rather_than_shrinking(tmp_path):
    write_sources(tmp_path, n_hs=29)
    with pytest.raises(hc.BuildRefused, match="commonsense: 29 usable"):
        run(tmp_path, spec(tmp_path))
    assert not (tmp_path / "o.jsonl").exists()


def test_a_changed_source_refuses(tmp_path):
    write_sources(tmp_path)
    sp = spec(tmp_path)
    with (tmp_path / "mmlu" / "law_test.csv").open("a") as fh:
        fh.write("extra?,a,b,c,d,A\n")
    with pytest.raises(hc.BuildRefused, match="mmlu_test_dir sha256"):
        run(tmp_path, sp)


def test_the_build_is_deterministic_and_never_overwrites(tmp_path):
    write_sources(tmp_path)
    sp = spec(tmp_path)
    a = run(tmp_path, sp, "a")
    b = run(tmp_path, sp, "b")
    assert a["corpus_sha256"] == b["corpus_sha256"]
    with pytest.raises(hc.BuildRefused, match="never overwrites"):
        run(tmp_path, sp, "a")


@pytest.mark.parametrize("bad", [{"extra": 1}, {"schema": "x"}, {"seed": "7"}])
def test_spec_is_strict(tmp_path, bad):
    write_sources(tmp_path)
    with pytest.raises(hc.BuildRefused):
        run(tmp_path, spec(tmp_path, **bad))


def g(regex, reply):
    return grade(Grader("regex", regex), reply)


@pytest.mark.parametrize("gold,right,wrong", [
    ("1018", ["work\n#### 1018", "#### 1,018\n", "#### $1018.00", "x\n####1018"],
     ["#### 1018\nso the answer", "#### 10180", "#### 1019", "the answer is 1018", "#### 11018",
      "#### 7\nactually\n#### 1018"]),
    ("-3", ["#### -3"], ["#### 3", "#### --3"]),
    ("0.5", ["#### 0.5", "#### 0.50"], ["#### 0.55", "#### 5"]),
    ("7", ["#### 7", "#### 7.0"], ["#### 70", "#### 17"]),
])
def test_math_grader_requires_the_final_answer_line(gold, right, wrong):
    rx = hc.numeric_regex(gold)
    assert all(g(rx, r) for r in right), [r for r in right if not g(rx, r)]
    assert not any(g(rx, w) for w in wrong), [w for w in wrong if g(rx, w)]


def test_letter_grader_requires_the_leading_letter():
    rx = hc.letter_regex("B")
    assert all(g(rx, r) for r in ["B", " B.", "(B)", "B\n", "B)"])
    assert not any(g(rx, w) for w in ["A", "Because B", "BA", "b", "The answer is B", "B) because", "B, or maybe C",
                                      "B\nC", "(B", "B or C"])


def test_cli_refusal_exit_code(tmp_path):
    assert hc.main([str(tmp_path / "missing.json"), "a", "b", "c"]) == 2


# ── campaign 61: a declared strata SUBSET (the math-only GSM8K evaluation) ───────────────────────────────────────────

def math_only_spec(d, **over):
    (d / "aug.jsonl").write_text("")
    doc = {"schema": hc.SPEC_SCHEMA, "seed": 7, "strata": ["math"],
           "sources": {"gsm8k_train": {"path": "gsm.jsonl", "sha256": sha(d / "gsm.jsonl")}},
           "exclude": {"path": "aug.jsonl", "sha256": sha(d / "aug.jsonl")},
           "sizes": {"math": {"dev": 10, "calibration": 10, "held_out": 15}}}
    doc.update(over)
    (d / "spec.json").write_text(json.dumps(doc))
    return d / "spec.json"


def test_a_math_only_spec_builds_only_the_math_stratum_without_reading_other_sources(tmp_path):
    write_sources(tmp_path)
    (tmp_path / "hs.jsonl").write_text("not json at all")   # would break the build if it were read
    r = run(tmp_path, math_only_spec(tmp_path))
    cs = cases(tmp_path)
    assert {c["stratum"] for c in cs} == {"math"} and len(cs) == 35
    assert r["declared_strata"] == ["math"] and set(r["sources"]) == {"gsm8k_train"}
    assert sorted({c["split"] for c in cs}) == ["calibration", "dev", "held_out"]


@pytest.mark.parametrize("over", [
    {"strata": []}, {"strata": ["math", "math"]}, {"strata": ["code"]}, {"strata": "math"},
    {"sizes": {"math": {"dev": 1, "calibration": 1, "held_out": 1}, "knowledge": {"dev": 1, "calibration": 1, "held_out": 1}}},
])
def test_a_strata_subset_is_strict(tmp_path, over):
    write_sources(tmp_path)
    with pytest.raises(hc.BuildRefused):
        run(tmp_path, math_only_spec(tmp_path, **over))


def test_a_subset_spec_naming_an_undeclared_source_is_refused(tmp_path):
    write_sources(tmp_path)
    sp = math_only_spec(tmp_path, sources={"gsm8k_train": {"path": "gsm.jsonl", "sha256": sha(tmp_path / "gsm.jsonl")},
                                           "hellaswag_val": {"path": "hs.jsonl", "sha256": sha(tmp_path / "hs.jsonl")}})
    with pytest.raises(hc.BuildRefused):
        run(tmp_path, sp)


def test_omitting_strata_still_requires_all_three(tmp_path):
    write_sources(tmp_path)
    sp = spec(tmp_path, sources={"gsm8k_train": {"path": "gsm.jsonl", "sha256": sha(tmp_path / "gsm.jsonl")}})
    with pytest.raises(hc.BuildRefused):
        run(tmp_path, sp)
