"""The multi-worker startup warning must cite the LIVE reason for WEB_CONCURRENCY=1.

The requirement survives the retired /policy/decide path; its reason changed. What
forces single-worker today is that ThompsonRegistry._samplers (the live posteriors)
and the monotonic /policy/parameters version counter are per-process: multiple
workers would hold divergent posteriors and serve inconsistent parameter versions.

A warning citing _pending invites exactly the wrong deletion: someone retiring the
legacy path reads it, concludes the constraint went with the path, and removes a
requirement that still binds.
"""

import logging

from policy_service.main import app, lifespan


async def test_multiworker_warning_cites_the_live_reason(monkeypatch, caplog, tmp_path):
    monkeypatch.setenv("WEB_CONCURRENCY", "2")
    monkeypatch.setenv("BANDIT_DB_PATH", str(tmp_path / "bandit_state.db"))

    with caplog.at_level(logging.WARNING, logger="policy_service.main"):
        async with lifespan(app):
            pass

    multiworker = [
        r.getMessage()
        for r in caplog.records
        if r.levelno >= logging.WARNING and "WEB_CONCURRENCY" in r.getMessage()
    ]
    assert multiworker, "starting with WEB_CONCURRENCY=2 must warn"
    text = multiworker[0]

    # The live reason, by name: per-process posteriors serving inconsistent parameters.
    assert "per-process" in text
    assert "parameters" in text
    assert "divergent" in text or "inconsistent" in text

    # The retired reason must be gone: _pending belongs to the dormant /decide path.
    assert "_pending" not in text


async def test_single_worker_does_not_warn(monkeypatch, caplog, tmp_path):
    monkeypatch.setenv("WEB_CONCURRENCY", "1")
    monkeypatch.setenv("BANDIT_DB_PATH", str(tmp_path / "bandit_state.db"))

    with caplog.at_level(logging.WARNING, logger="policy_service.main"):
        async with lifespan(app):
            pass

    assert not any("WEB_CONCURRENCY" in r.getMessage() for r in caplog.records)
