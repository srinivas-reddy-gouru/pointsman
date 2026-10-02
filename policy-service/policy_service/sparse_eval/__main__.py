"""``python -m policy_service.sparse_eval --out DIR [--workers N]``: run the preregistered synthetic matrix.

``--mode live`` is accepted only to refuse it: live evaluation measures the real gateway and needs a
permit (see :mod:`.live`).
"""
from __future__ import annotations

import argparse
import sys
from pathlib import Path

from .live import LiveRefused, require_permit
from .matrix import SPEC_PATH, execute, load_spec, write_report


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description="Sparse-feedback experiment (synthetic)")
    ap.add_argument("--out", required=True)
    ap.add_argument("--spec", default=str(SPEC_PATH))
    ap.add_argument("--workers", type=int, default=1)
    ap.add_argument("--mode", choices=("synthetic", "live"), default="synthetic")
    ap.add_argument("--permit", default=None)
    args = ap.parse_args(argv)
    if args.mode == "live":
        try:
            require_permit(args.permit)
        except LiveRefused as refused:
            print(f"live mode refused: {refused}", file=sys.stderr)
            return 2
        print("live mode: the gateway client is not part of this release; refusing rather than simulating",
              file=sys.stderr)
        return 2
    spec, sha = load_spec(Path(args.spec))
    results = execute(spec, workers=max(1, min(args.workers, 4)))
    path = write_report(Path(args.out), spec, sha, results)
    print(path)
    return 0


if __name__ == "__main__":
    sys.exit(main())
