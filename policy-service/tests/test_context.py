"""Tests for the conversation context-condensation endpoint.

The heavy model paths (summarize/selective) require the optional ``context`` extra; those tests skip
cleanly when it isn't installed (mirrors the gateway's MiniLM skip). The formatting, dispatch, and
dependency-missing → 503 behaviour are tested without any model.
"""

from __future__ import annotations

import pytest
from fastapi.testclient import TestClient

from policy_service.context import ContextDepsMissing, format_conversation, process
from policy_service.main import app
from policy_service.schemas import ContextMessage

client = TestClient(app)


def _msgs() -> list[ContextMessage]:
    return [
        ContextMessage(role="system", content="Be concise"),
        ContextMessage(role="user", content="Capital of Germany?"),
        ContextMessage(role="assistant", content="Berlin."),
        ContextMessage(role="user", content="And of France?"),
    ]


def test_format_conversation_renders_role_lines() -> None:
    rendered = format_conversation(_msgs())
    assert rendered == (
        "system: Be concise\nuser: Capital of Germany?\nassistant: Berlin.\nuser: And of France?"
    )


def test_format_handles_none_content() -> None:
    assert format_conversation([ContextMessage(role="user", content=None)]) == "user: "


def test_unknown_mode_raises_value_error() -> None:
    with pytest.raises(ValueError, match="unsupported context mode"):
        process("bogus", _msgs())


def test_endpoint_rejects_unknown_mode_with_400() -> None:
    resp = client.post(
        "/context/process",
        json={"mode": "bogus", "messages": [{"role": "user", "content": "hi there"}]},
    )
    assert resp.status_code == 400


def test_endpoint_summarize_returns_200_or_503_depending_on_extra() -> None:
    resp = client.post(
        "/context/process",
        json={"mode": "summarize", "messages": [m.model_dump() for m in _msgs()]},
    )
    # 503 when the optional model extra isn't installed (the gateway then fails open); 200 with content
    # when it is. Both are valid — we never want a hard failure here.
    assert resp.status_code in (200, 503)
    if resp.status_code == 200:
        assert resp.json()["embedding_content"]


def test_process_summarize_runs_or_signals_missing_deps() -> None:
    try:
        out = process("summarize", _msgs())
    except ContextDepsMissing:
        pytest.skip("context extra (transformers/torch) not installed")
    assert isinstance(out, str) and out
