"""Starting with more than one worker REFUSES, and the refusal cites the LIVE reason.

The requirement survives the retired /policy/decide path; its reason changed. What forces
single-worker today is that ThompsonRegistry._samplers (the live posteriors) and the
monotonic /policy/parameters version counter are per-process: multiple workers would hold
divergent posteriors and serve inconsistent parameter versions.

Until 2026-09-02 this was a warning, and a warning is the wrong shape twice over. On a direct
uvicorn launch the variable is what spawns the workers, so the service ran divergent and
merely said so once per worker. In the container the Dockerfile's --workers 1 wins and the
variable is decorative, so the service warned about a concurrency it was not running. Refusing
is right on both paths: the first is wrong, the second is already lying.

A message citing _pending invites exactly the wrong deletion: someone retiring the legacy path
reads it, concludes the constraint went with the path, and removes a requirement that binds.
"""

import logging

import pytest

from policy_service.main import app, lifespan


async def test_multiworker_refuses_citing_the_live_reason(monkeypatch, tmp_path):
    monkeypatch.setenv("WEB_CONCURRENCY", "2")
    monkeypatch.setenv("BANDIT_DB_PATH", str(tmp_path / "bandit_state.db"))

    with pytest.raises(RuntimeError) as refused:
        async with lifespan(app):
            pass
    text = str(refused.value)

    assert "WEB_CONCURRENCY=2" in text
    # The live reason, by name: per-process posteriors serving inconsistent parameters.
    assert "per-process" in text
    assert "parameters" in text
    assert "divergent" in text or "inconsistent" in text
    # How to comply, in the message itself.
    assert "--workers 1" in text
    # The retired reason must be gone: _pending belongs to the dormant /decide path.
    assert "_pending" not in text


def test_the_learners_own_info_lines_reach_stdout():
    # In a CLEAN interpreter (pytest attaches its own capture handler to the root, which would
    # make this pass for the wrong reason), importing the app must leave the root logger with a
    # handler at INFO. Without one, the settings line exists only for caplog and never for an
    # operator reading `docker logs`.
    import subprocess
    import sys

    probe = (
        "import logging, policy_service.main; r = logging.getLogger(); "
        "print(len(r.handlers), r.level)"
    )
    out = subprocess.run([sys.executable, "-c", probe], capture_output=True, text=True, check=True)
    handlers, level = out.stdout.split()
    assert int(handlers) >= 1, "root logger has no handler: INFO lines from the service are invisible"
    assert int(level) <= logging.INFO


async def test_single_worker_starts_and_logs_its_settings(monkeypatch, caplog, tmp_path):
    monkeypatch.setenv("WEB_CONCURRENCY", "1")
    monkeypatch.setenv("BANDIT_DB_PATH", str(tmp_path / "bandit_state.db"))
    monkeypatch.setenv("BANDIT_DECAY_GAMMA", "0.9")

    with caplog.at_level(logging.INFO, logger="policy_service.main"):
        async with lifespan(app):
            pass

    assert not any("WEB_CONCURRENCY" in r.getMessage() and r.levelno >= logging.WARNING
                   for r in caplog.records)
    # Arrival is visible in the process's own log, so a docker inspect has something to match.
    settings_lines = [r.getMessage() for r in caplog.records if "Learner settings" in r.getMessage()]
    assert settings_lines and "gamma=0.9" in settings_lines[0]
