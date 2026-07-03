"""Drift guard for the JVM parity fixture (WP3 1b).

The gateway's chi-squared parity test validates its hand-rolled sampler against a COMMITTED
snapshot of this service's ThompsonSampler output. A golden fixture is a snapshot of Python's
behavior at generation time — if the sampler (or numpy's Beta stream) changes, the JVM test
would silently keep validating against a Python that no longer exists. This test regenerates
the counts on every policy-service test run (same posteriors, same seed — deterministic) and
fails loudly if they diverge from the committed fixture.

On failure: the message tells you to re-run the generator and re-verify the JVM parity test —
that's the intended workflow, not an inconvenience to suppress.
"""
from __future__ import annotations

import json

from tests.gen_thompson_parity_fixture import FIXTURE_PATH, generate_counts


def test_committed_fixture_matches_current_sampler_exactly() -> None:
    assert FIXTURE_PATH.exists(), (
        f"parity fixture missing at {FIXTURE_PATH} — generate it: "
        "cd policy-service && uv run python tests/gen_thompson_parity_fixture.py"
    )
    committed = json.loads(FIXTURE_PATH.read_text())
    assert generate_counts() == committed["counts"], (
        "The committed parity fixture no longer matches the CURRENT Python sampler "
        "(sampler code or numpy RNG stream changed). Regenerate it — "
        "cd policy-service && uv run python tests/gen_thompson_parity_fixture.py — "
        "and re-run the gateway's ThompsonSamplingParityTest against the new fixture."
    )
