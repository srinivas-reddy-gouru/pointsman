"""Build the adaptive-routing evaluation corpus (dev + held_out) from public sources bound by hash.

Adaptive-evaluation plan, repair 6.3 (7 October 2026). The output is a corpus in exactly the live evaluator's schema
(``live_contract.load_corpus``: id, split, stratum, messages, grader), so every stage reads it with no conversion. Three
disjoint splits: dev (training feedback), calibration (labels that qualify quality-guarded routing's policy) and held_out
(final validation, never used to qualify or tune).

- Strata: ``math`` (GSM8K **train**: the August corpus consumed 1,000 of the 1,319 test items), ``knowledge`` (MMLU test)
  and ``commonsense`` (HellaSwag validation). Code is not built here: it needs an execution grader (plan repair 6.2).
- Every source file is named in a frozen build spec WITH its sha256; a mismatch refuses the build.
- De-duplication: a source item whose normalised question text occurs in any prompt of the exclusion corpus (the August
  ``chat_corpus_3000.jsonl``) is dropped, as is a repeat inside one source. dev and held_out are disjoint by construction.
- Supply that cannot fill the requested sizes REFUSES the build; nothing is silently shrunk.
- Graders are reference regexes the live grader applies with ``re.search``: math requires the final ``#### <number>``
  line at the very end of the reply and no second '####' answer (thousands separators allowed); multiple choice requires
  the reply to be the single letter alone (optional brackets or a full stop). A sidecar records each case's source reference and gold for audit (the corpus schema admits no extra keys).
"""
from __future__ import annotations

import csv
import hashlib
import json
import random
import re
import sys
from dataclasses import dataclass
from pathlib import Path
from typing import Any

SPEC_SCHEMA = "pointsman.heldout-build/v1"
RECEIPT_SCHEMA = "pointsman.heldout-build-receipt/v1"
GSM_SUFFIX = ("\n\nSolve this step by step. End your reply with the final numeric "
              "answer on its own last line, in exactly this form:\n#### <number>")
MC_SUFFIX = "\n\nAnswer with a single letter (A, B, C, or D) and nothing else."
STRATA = ("math", "knowledge", "commonsense")
# Which source each stratum is drawn from. A spec may declare a SUBSET of strata ("strata": [...]); it then names
# exactly those strata's sources and sizes, and nothing else is read (campaign 61: the math-only GSM8K evaluation;
# MMLU's named source returned 404 and HellaSwag 451, and no substitute is used). Omitted = all three, as before.
SOURCE_OF = {"math": "gsm8k_train", "knowledge": "mmlu_test_dir", "commonsense": "hellaswag_val"}
# dev trains, calibration qualifies quality-guarded routing's policy, held_out validates: disjoint by construction
SPLIT_ORDER = ("dev", "calibration", "held_out")


class BuildRefused(Exception):
    """The build cannot be made as specified; the message says why."""


@dataclass(frozen=True)
class Item:
    stratum: str
    source_ref: str        # dataset + stable index, for the audit sidecar
    question: str          # the text de-duplication compares
    prompt: str
    gold: str
    grader_regex: str


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for block in iter(lambda: f.read(1 << 20), b""):
            h.update(block)
    return h.hexdigest()


def sha256_dir(path: Path, pattern: str) -> str:
    """A directory's identity: the sha256 of its sorted (name, file sha256) list for the files matching ``pattern``."""
    rows = sorted((p.name, sha256_file(p)) for p in path.glob(pattern) if p.is_file())
    if not rows:
        raise BuildRefused(f"{path}: no files match {pattern}")
    return hashlib.sha256("".join(f"{n}\t{s}\n" for n, s in rows).encode()).hexdigest()


def normalise(text: str) -> str:
    return re.sub(r"\s+", " ", text).strip().lower()


def numeric_regex(gold: str) -> str:
    """The reply must END with ``#### <gold>``: an optional $, thousands separators and a zero decimal tail allowed."""
    g = gold.strip().replace(",", "")
    if not re.fullmatch(r"-?\d+(\.\d+)?", g):
        raise BuildRefused(f"GSM8K gold answer {gold!r} is not a number")
    sign, rest = ("-", g[1:]) if g.startswith("-") else ("", g)
    whole, _, frac = rest.partition(".")
    grouped = f"{int(whole):,}" if len(whole) > 3 else whole
    forms = sorted({whole, grouped}, key=len, reverse=True)
    number = "(?:" + "|".join(re.escape(f) for f in forms) + ")"
    tail = (r"\." + re.escape(frac.rstrip("0")) + "0*") if frac.rstrip("0") else r"(?:\.0+)?"
    # exactly ONE answer line, the last: a reply carrying two '####' answers is contradictory and fails (review 36)
    return r"\A(?![\s\S]*####[\s\S]*####)[\s\S]*####[ \t]*\$?[ \t]*" + re.escape(sign) + number + tail + r"[ \t]*\s*\Z"


def letter_regex(letter: str) -> str:
    if letter not in "ABCD" or len(letter) != 1:
        raise BuildRefused(f"multiple-choice gold {letter!r} is not A-D")
    # the prompt's contract is "a single letter and nothing else": optional brackets or a full stop, nothing more, so a
    # reply naming a second option ("B, or maybe C") cannot pass on its prefix (review 36)
    return r"\A\s*(?:\(" + letter + r"\)|" + letter + r"\)?\.?)\s*\Z"


def load_gsm8k(path: Path) -> list[Item]:
    out: list[Item] = []
    for n, line in enumerate(path.read_text(encoding="utf-8").splitlines()):
        if not line.strip():
            continue
        r = json.loads(line)
        gold = r["answer"].split("####")[-1].strip().replace(",", "")
        out.append(Item("math", f"gsm8k-train:{n}", r["question"], r["question"] + GSM_SUFFIX, gold, numeric_regex(gold)))
    return out


def load_mmlu(directory: Path) -> list[Item]:
    out: list[Item] = []
    for path in sorted(directory.glob("*_test.csv")):
        subject = path.name[:-len("_test.csv")].replace("_", " ")
        with path.open(newline="", encoding="utf-8") as fh:
            for n, r in enumerate(csv.reader(fh)):
                if len(r) != 6:
                    continue
                q, a, b, c, d, ans = r
                prompt = (f"The following is a multiple choice question about {subject}.\n\n"
                          f"{q}\nA. {a}\nB. {b}\nC. {c}\nD. {d}" + MC_SUFFIX)
                gold = ans.strip().upper()
                out.append(Item("knowledge", f"mmlu-test:{path.name}:{n}", q, prompt, gold, letter_regex(gold)))
    return out


def load_hellaswag(path: Path) -> list[Item]:
    out: list[Item] = []
    for n, line in enumerate(path.read_text(encoding="utf-8").splitlines()):
        if not line.strip():
            continue
        r = json.loads(line)
        lettered = "\n".join(f"{'ABCD'[j]}. {o}" for j, o in enumerate(r["endings"]))
        prompt = ("Choose the most plausible continuation of the passage.\n\n"
                  f"Passage: {r['ctx']}\n\n{lettered}" + MC_SUFFIX)
        gold = "ABCD"[int(r["label"])]
        out.append(Item("commonsense", f"hellaswag-val:{n}", r["ctx"], prompt, gold, letter_regex(gold)))
    return out


def exclusion_text(path: Path) -> str:
    """Every message content of the exclusion corpus, normalised and joined: an item is excluded if its question occurs in it."""
    parts: list[str] = []
    for line in path.read_text(encoding="utf-8").splitlines():
        if line.strip():
            rec = json.loads(line)
            msgs = rec.get("body", {}).get("messages") or rec.get("messages") or []
            parts.extend(normalise(m.get("content", "")) for m in msgs)
    return "\n".join(parts)


def _exact_keys(obj: Any, where: str, keys: set[str]) -> dict[str, Any]:
    if not isinstance(obj, dict) or set(obj) != keys:
        raise BuildRefused(f"{where}: exactly the keys {sorted(keys)} are required")
    return obj


def parse_spec(doc: Any) -> dict[str, Any]:
    if not isinstance(doc, dict):
        raise BuildRefused("spec must be an object")
    keys = {"schema", "seed", "sources", "exclude", "sizes"} | ({"strata"} if "strata" in doc else set())
    d = _exact_keys(doc, "spec", keys)
    if d["schema"] != SPEC_SCHEMA:
        raise BuildRefused(f"spec schema must be {SPEC_SCHEMA}")
    if not isinstance(d["seed"], int):
        raise BuildRefused("seed must be an integer")
    strata = d.get("strata", list(STRATA))
    if (not isinstance(strata, list) or not strata or len(set(strata)) != len(strata)
            or any(st not in STRATA for st in strata)):
        raise BuildRefused(f"strata must be a non-empty list of distinct names drawn from {STRATA}")
    d["strata"] = [st for st in STRATA if st in strata]   # canonical order
    src = _exact_keys(d["sources"], "sources", {SOURCE_OF[st] for st in d["strata"]})
    for k, v in src.items():
        _exact_keys(v, f"sources.{k}", {"path", "sha256"})
    _exact_keys(d["exclude"], "exclude", {"path", "sha256"})
    sizes = _exact_keys(d["sizes"], "sizes", set(d["strata"]))
    for st, s in sizes.items():
        s = _exact_keys(s, f"sizes.{st}", set(SPLIT_ORDER))
        if any(not isinstance(s[k], int) or s[k] < 0 for k in SPLIT_ORDER) or s["held_out"] == 0:
            raise BuildRefused(f"sizes.{st}: dev, calibration >= 0 and held_out >= 1 integers")
    return d


def build(spec_path: Path, out_corpus: Path, out_sidecar: Path, out_receipt: Path) -> dict[str, Any]:
    for p in (out_corpus, out_sidecar, out_receipt):
        if p.exists():
            raise BuildRefused(f"{p} exists; a build never overwrites")
    raw_spec = spec_path.read_bytes()
    base = spec_path.parent
    spec = parse_spec(json.loads(raw_spec))
    src = spec["sources"]
    paths = {name: (base / src[name]["path"]).resolve() for name in src}
    hashers = {"gsm8k_train": lambda p: sha256_file(p), "mmlu_test_dir": lambda p: sha256_dir(p, "*_test.csv"),
               "hellaswag_val": lambda p: sha256_file(p)}
    observed = {name: hashers[name](paths[name]) for name in src}
    for name, got in observed.items():
        if got != src[name]["sha256"]:
            raise BuildRefused(f"source {name} sha256 {got} does not match the spec's {src[name]['sha256']}")
    ex_path = (base / spec["exclude"]["path"]).resolve()
    if sha256_file(ex_path) != spec["exclude"]["sha256"]:
        raise BuildRefused("exclusion corpus sha256 does not match the spec")
    excluded = exclusion_text(ex_path)

    loaders = {"math": load_gsm8k, "knowledge": load_mmlu, "commonsense": load_hellaswag}
    pools = {st: loaders[st](paths[SOURCE_OF[st]]) for st in spec["strata"]}
    rng = random.Random(spec["seed"])
    cases: list[dict[str, Any]] = []
    sidecar: list[dict[str, Any]] = []
    counts: dict[str, Any] = {}
    for stratum in spec["strata"]:
        seen: set[str] = set()
        usable: list[Item] = []
        dropped_excluded = dropped_repeat = 0
        for item in pools[stratum]:
            key = normalise(item.question)
            if not key or key in seen:
                dropped_repeat += 1
                continue
            seen.add(key)
            if key in excluded:
                dropped_excluded += 1
                continue
            usable.append(item)
        want = spec["sizes"][stratum]
        need = sum(want[k] for k in SPLIT_ORDER)
        if len(usable) < need:
            raise BuildRefused(f"{stratum}: {len(usable)} usable items after exclusion, {need} requested")
        rng.shuffle(usable)
        chosen = usable[:need]
        bounds = [(k, sum(want[x] for x in SPLIT_ORDER[:j + 1])) for j, k in enumerate(SPLIT_ORDER)]
        for i, item in enumerate(chosen):
            split = next(k for k, end in bounds if i < end)
            cid = f"{stratum}-{split}-{i:05d}"
            cases.append({"id": cid, "split": split, "stratum": stratum,
                          "messages": [{"role": "user", "content": item.prompt}],
                          "grader": {"kind": "regex", "value": item.grader_regex}})
            sidecar.append({"id": cid, "source": item.source_ref, "gold": item.gold})
        counts[stratum] = {"source_items": len(pools[stratum]), "dropped_excluded": dropped_excluded,
                           "dropped_repeat_or_empty": dropped_repeat, "usable": len(usable),
                           **{k: want[k] for k in SPLIT_ORDER}}
    rng.shuffle(cases)   # interleave strata; split membership is fixed above
    corpus_bytes = "".join(json.dumps(c, ensure_ascii=False, sort_keys=True) + "\n" for c in cases).encode("utf-8")
    sidecar_bytes = "".join(json.dumps(s, sort_keys=True) + "\n" for s in sidecar).encode("utf-8")
    out_corpus.write_bytes(corpus_bytes)
    out_sidecar.write_bytes(sidecar_bytes)
    receipt = {"schema": RECEIPT_SCHEMA, "spec_sha256": hashlib.sha256(raw_spec).hexdigest(),
               "corpus_sha256": hashlib.sha256(corpus_bytes).hexdigest(),
               "sidecar_sha256": hashlib.sha256(sidecar_bytes).hexdigest(),
               "cases": len(cases), "strata": counts, "declared_strata": spec["strata"],
               "sources": {k: v["sha256"] for k, v in src.items()}, "exclude_sha256": spec["exclude"]["sha256"]}
    out_receipt.write_text(json.dumps(receipt, indent=1, sort_keys=True) + "\n")
    return receipt


def main(argv: list[str] | None = None) -> int:
    args = sys.argv[1:] if argv is None else argv
    if len(args) != 4:
        print("usage: heldout_corpus SPEC OUT_CORPUS OUT_SIDECAR OUT_RECEIPT", file=sys.stderr)
        return 2
    try:
        r = build(*(Path(a) for a in args))
    except (BuildRefused, OSError, ValueError, KeyError) as e:
        print(f"refused: {e}", file=sys.stderr)
        return 2
    print(json.dumps({"cases": r["cases"], "corpus_sha256": r["corpus_sha256"]}))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
