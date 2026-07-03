"""Drift guard for the LinTS parity fixture (R5) — the R1.5 discipline, second sampler.
Regenerates the counts on every policy-service test run; fails loudly if the committed fixture
no longer matches the current Python sampler (code or numpy stream changed)."""
from __future__ import annotations

import json

from tests.gen_lints_parity_fixture import FIXTURE_PATH, generate_counts


def test_committed_lints_fixture_matches_current_sampler_exactly() -> None:
    assert FIXTURE_PATH.exists(), (
        f"LinTS parity fixture missing at {FIXTURE_PATH} — generate it: "
        "cd policy-service && uv run python tests/gen_lints_parity_fixture.py"
    )
    committed = json.loads(FIXTURE_PATH.read_text())
    assert generate_counts() == committed["counts"], (
        "The committed LinTS parity fixture no longer matches the CURRENT Python sampler. "
        "Regenerate — cd policy-service && uv run python tests/gen_lints_parity_fixture.py — "
        "and re-run the gateway's LinTSSamplingParityTest against the new fixture."
    )
