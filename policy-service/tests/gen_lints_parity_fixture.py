"""Generates the LinTS parity fixture for the JVM sampler port (R5, §R5).

A NEW sampler needs its OWN parity gate — never assumed covered by the Thompson fixture
(docs/project/research/bandit-routing-research.md §R5). This draws N selections from the REAL Python
LinTSSampler under FIXED per-arm state over FIXED **RAW** contexts (task_type + raw
ln-token-length): each side runs its OWN feature-vector build, so the d=5 contract's lockstep
is tested implicitly by the distributional gate. Same provenance/drift discipline as the
Thompson fixture: re-run when the Python sampler (or numpy) changes;
test_lints_parity_fixture_drift.py regenerates on every policy-service test run.

Usage (from policy-service/):
    uv run python tests/gen_lints_parity_fixture.py
"""
from __future__ import annotations

import json
import subprocess
from datetime import UTC, datetime
from pathlib import Path

import numpy as np

from policy_service.bandits.lints import LinTSSampler
from policy_service.bandits.linucb import build_feature_vector

# The fixture contract — mirrored EXACTLY by LinTSSamplingParityTest.java.
SEED = 2026
DRAWS = 10_000
V = 0.5
ARMS = ["openai:gpt-4o-mini", "anthropic:claude-haiku-4-5", "ollama:llama3.2"]
# Raw contexts (task_type, raw ln tokens) — cycled; each side builds its own vector.
RAW_CONTEXTS: list[tuple[str, float]] = [("chat", 5.5), ("code", 8.0), ("summarize", 10.5)]
# Per-arm accumulated state as (A_diag_boost, b): arm 0 strong on chat, arm 1 strong on code,
# arm 2 weakly learned — gives a non-degenerate selection spread across contexts.
STATE: dict[str, tuple[float, list[float]]] = {
    ARMS[0]: (40.0, [4.0, 1.0, 0.2, 0.2, 8.0]),
    ARMS[1]: (40.0, [4.0, 8.0, 0.2, 0.2, 1.0]),
    ARMS[2]: (4.0,  [0.5, 0.5, 0.1, 0.1, 0.5]),
}

FIXTURE_PATH = (
    Path(__file__).resolve().parents[2]
    / "gateway" / "src" / "test" / "resources" / "bandit" / "lints_parity_10k.json"
)


def build_reference() -> LinTSSampler:
    sampler = LinTSSampler(v=V, seed=SEED)
    for arm, (a_boost, b) in STATE.items():
        sampler._ensure_arm(arm)
        sampler._A[arm] = np.eye(5) * a_boost
        sampler._b[arm] = np.array(b)
    return sampler


def generate_counts() -> dict[str, int]:
    sampler = build_reference()
    counts = {arm: 0 for arm in ARMS}
    for i in range(DRAWS):
        task, raw_len = RAW_CONTEXTS[i % len(RAW_CONTEXTS)]
        x = build_feature_vector({"log_prompt_length": raw_len}, task)
        counts[sampler.sample(ARMS, x)] += 1
    return counts


def main() -> None:
    try:
        commit = subprocess.run(
            ["git", "rev-parse", "--short", "HEAD"], capture_output=True, text=True, check=True
        ).stdout.strip()
    except Exception:
        commit = "unknown"
    import numpy
    reference = build_reference()
    published = {arm: dict(zip(("theta", "chol"), reference.publish_state(arm), strict=True))
                 for arm in ARMS}
    fixture = {
        "_provenance": {
            "generated_from_commit": commit,
            "generated_at": datetime.now(UTC).isoformat(),
            "generator": "policy-service/tests/gen_lints_parity_fixture.py",
            "regenerate_when": "the Python LinTSSampler, the feature build, or numpy changes",
            "command": "cd policy-service && uv run python tests/gen_lints_parity_fixture.py",
            "numpy_version": numpy.__version__,
        },
        "v": V,
        "draws": DRAWS,
        "seed": SEED,
        "raw_contexts": [{"task_type": task, "log_prompt_length": raw} for task, raw in RAW_CONTEXTS],
        "published": published,
        "counts": generate_counts(),
    }
    FIXTURE_PATH.parent.mkdir(parents=True, exist_ok=True)
    FIXTURE_PATH.write_text(json.dumps(fixture, indent=2) + "\n")
    print(f"fixture written: {FIXTURE_PATH}")
    print(json.dumps(fixture["counts"], indent=2))


if __name__ == "__main__":
    main()
