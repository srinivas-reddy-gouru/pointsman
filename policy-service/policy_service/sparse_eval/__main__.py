"""``python -m policy_service.sparse_eval --out DIR [--workers N]``: run the preregistered synthetic matrix.

``--mode live --permit P --live-spec S --out DIR`` runs the S9 live runner (:mod:`.live_runner`) against the
REAL gateway the permit names. Every refusal (permit, spec, corpus identity, credential reference) happens
before any network activity and exits 2. A run that stops early exits 3 (INCOMPLETE); a complete one exits 0.
"""
from __future__ import annotations

import argparse
import sys
from pathlib import Path

from .live import LiveRefused
from .matrix import SPEC_PATH, execute, load_spec, write_report


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description="Sparse-feedback experiment (synthetic)")
    ap.add_argument("--out", required=True)
    ap.add_argument("--spec", default=str(SPEC_PATH))
    ap.add_argument("--workers", type=int, default=1)
    ap.add_argument("--mode", choices=("synthetic", "live"), default="synthetic")
    ap.add_argument("--permit", default=None)
    ap.add_argument("--live-spec", default=None)
    args = ap.parse_args(argv)
    if args.mode == "live":
        from .live_runner import run_live
        try:
            if not args.live_spec:
                raise LiveRefused("--live-spec is required in live mode")
            report = run_live(args.permit, args.live_spec, args.out)
        except LiveRefused as refused:
            print(f"live mode refused: {refused}", file=sys.stderr)
            return 2
        print(f"{report['status']} {Path(args.out) / 'results.json'}")
        return 0 if report["status"] == "COMPLETE" else 3
    spec, sha = load_spec(Path(args.spec))
    results = execute(spec, workers=max(1, min(args.workers, 4)))
    path = write_report(Path(args.out), spec, sha, results)
    print(path)
    return 0


if __name__ == "__main__":
    sys.exit(main())
