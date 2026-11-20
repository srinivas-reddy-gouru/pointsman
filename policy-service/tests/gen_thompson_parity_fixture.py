"""Generates the chi-squared parity fixture for the JVM Thompson sampler port (WP3 1b).

Draws N selections from the REAL Python ``ThompsonSampler`` under FIXED posteriors and a
FIXED seed, and writes the selection counts to the gateway's test resources. The gateway's
``ThompsonSamplingParityTest`` draws the same N with its own (hand-rolled, seeded) sampler
and asserts the two distributions match by two-sample chi-squared — proving the JVM sampler
is a faithful port without the Java suite ever needing Python.

Provenance/drift: the fixture JSON embeds the git commit, generation date, and this command.
**Re-run this script whenever the Python sampler (or numpy) changes**; the committed
``test_thompson_parity_fixture_drift.py`` regenerates these counts on every policy-service
test run and fails if they no longer match the committed fixture, so drift is caught at the
source instead of the JVM test silently validating against a Python that no longer exists.

Usage (from policy-service/):
    uv run python tests/gen_thompson_parity_fixture.py
"""
from __future__ import annotations

import json
import subprocess
from datetime import UTC, datetime
from pathlib import Path

from policy_service.bandits.thompson import ThompsonSampler

# The fixture contract — mirrored EXACTLY by ThompsonSamplingParityTest.java.
POSTERIORS: dict[str, tuple[float, float]] = {
    "openai:gpt-4o-mini":        (20.0, 10.0),   # strong-ish winner
    "anthropic:claude-haiku-4-5": (10.0, 20.0),  # clear loser
    "ollama:llama3.2":            (2.0, 2.0),    # wide/uncertain — real exploration mass
}
DRAWS = 10_000
SEED = 42

FIXTURE_PATH = (
    Path(__file__).resolve().parents[2]
    / "gateway" / "src" / "test" / "resources" / "bandit" / "thompson_parity_10k.json"
)


def generate_counts() -> dict[str, int]:
    """The single code path both the generator and the drift test run."""
    sampler = ThompsonSampler(arms=list(POSTERIORS.keys()), seed=SEED)
    for arm, (alpha, beta) in POSTERIORS.items():
        sampler._alpha[arm] = alpha
        sampler._beta[arm] = beta
    counts = {arm: 0 for arm in POSTERIORS}
    candidates = list(POSTERIORS.keys())
    for _ in range(DRAWS):
        chosen, _, _ = sampler.sample(candidates)
        counts[chosen] += 1
    return counts


def main() -> None:
    try:
        commit = subprocess.run(
            ["git", "rev-parse", "--short", "HEAD"], capture_output=True, text=True, check=True
        ).stdout.strip()
    except Exception:
        commit = "unknown"
    import numpy
    fixture = {
        "_provenance": {
            "generated_from_commit": commit,
            "generated_at": datetime.now(UTC).isoformat(),
            "generator": "policy-service/tests/gen_thompson_parity_fixture.py",
            "regenerate_when": "the Python ThompsonSampler or numpy changes",
            "command": "cd policy-service && uv run python tests/gen_thompson_parity_fixture.py",
            "numpy_version": numpy.__version__,
        },
        "posteriors": {arm: {"alpha": a, "beta": b} for arm, (a, b) in POSTERIORS.items()},
        "draws": DRAWS,
        "seed": SEED,
        "counts": generate_counts(),
    }
    FIXTURE_PATH.parent.mkdir(parents=True, exist_ok=True)
    FIXTURE_PATH.write_text(json.dumps(fixture, indent=2) + "\n")
    print(f"fixture written: {FIXTURE_PATH}")
    print(json.dumps(fixture["counts"], indent=2))


if __name__ == "__main__":
    main()
