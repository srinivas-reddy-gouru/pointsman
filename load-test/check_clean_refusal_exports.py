#!/usr/bin/env python3
"""Seal real HTTP-test exports with their captured asynchronous log evidence, then verify each case."""
import argparse
import hashlib
import json
from pathlib import Path
import re
from clean_refusals_v1 import verify

PATTERN = re.compile(r"clean_refusal_v1 boot=([0-9a-f-]{36}) sequence=([0-9]+) request_id=([0-9a-f-]{36}) "
                     r"reason=([a-z_]+) path=(sync|stream) status=([0-9]{3}) cleanup_returned=true(?:\s|$)")


def seal(log, exports, output, expected):
    payload = Path(log).read_bytes()
    proofs = []
    for match in PATTERN.finditer(payload.decode()):
        boot, seq, rid, reason, path, status = match.groups()
        proofs.append({"version": 1, "boot": boot, "sequence": int(seq), "request_id": rid,
                       "reason": reason, "path": path, "status": int(status), "cleanup_returned": True})
    files = sorted(Path(exports).glob("*.json"))
    if len(files) != expected or expected < 1:
        raise ValueError(f"expected {expected} real exported cases, found {len(files)}")
    output = Path(output); output.mkdir(exist_ok=False)
    (output / "captured.log").write_bytes(payload)
    results = []
    for f in files:
        raw = f.read_bytes(); (output / (f.stem + ".raw.json")).write_bytes(raw)
        b = json.loads(raw)
        if b["proofs"] or b["coverage"]["evidence_sealed"] is not False:
            raise ValueError("raw export already asserts a proof; actual log join is mandatory")
        ids = {c["request_id"] for c in b["clients"]}
        b["proofs"] = [p for p in proofs if p["request_id"] in ids]
        b["coverage"]["evidence_sealed"] = True
        result = verify(b)
        if result["unexplained"] or result["violations"] or set(result["explained_clean_refusals"]) != ids:
            raise ValueError(f"{f.name}: {result}")
        (output / (f.stem + ".verified-input.json")).write_text(json.dumps(b, indent=2) + "\n")
        results.append(result)
    (output / "RESULT.json").write_text(json.dumps(results, indent=2) + "\n")
    manifest = {p.name: hashlib.sha256(p.read_bytes()).hexdigest() for p in output.iterdir() if p.is_file()}
    (output / "SHA256.json").write_text(json.dumps(manifest, indent=2) + "\n")
    return len(results)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("log"); parser.add_argument("exports"); parser.add_argument("output")
    parser.add_argument("--expected", type=int, required=True)
    args = parser.parse_args()
    print("Verified real refusal exports:", seal(args.log, args.exports, args.output, args.expected))
