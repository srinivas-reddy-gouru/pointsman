"""Tests for the conversation context-condensation endpoint.

The model factories (``_summarizer`` / ``_selective``) are mocked so these tests are deterministic and
never download a model or depend on the installed ``transformers`` pipeline API — CI must not fetch a
1.6 GB model or hit the HF Hub. Formatting, dispatch, and the unavailable→503 fail-open path are all
covered without real inference.
"""

from __future__ import annotations

import pytest
from fastapi.testclient import TestClient

import policy_service.context as context
from policy_service.context import format_conversation, process
from policy_service.main import app
from policy_service.schemas import ContextMessage

client = TestClient(app)


def _fake_summarizer():
    """A stand-in for the transformers summarization pipeline."""
    return lambda text, **kwargs: [{"summary_text": "a short summary"}]


class _FakeCompressor:
    def compress_prompt(self, text, rate):  # noqa: ANN001, ANN201 - test double
        return {"compressed_prompt": "compressed context"}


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


def test_summarize_dispatches_to_the_model(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setattr(context, "_summarizer", _fake_summarizer)
    assert process("summarize", _msgs()) == "a short summary"


def test_selective_dispatches_to_the_model(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setattr(context, "_selective", lambda: _FakeCompressor())
    assert process("selective", _msgs()) == "compressed context"


def test_endpoint_summarize_returns_content(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setattr(context, "_summarizer", _fake_summarizer)
    resp = client.post(
        "/context/process",
        json={"mode": "summarize", "messages": [m.model_dump() for m in _msgs()]},
    )
    assert resp.status_code == 200
    assert resp.json()["embedding_content"] == "a short summary"


def test_any_model_failure_degrades_to_503(monkeypatch: pytest.MonkeyPatch) -> None:
    # an incompatible library version / download error / OOM must become 503 (fail-open), not 500.
    def boom():  # noqa: ANN202 - test double
        raise RuntimeError("transformers has no 'summarization' task")

    monkeypatch.setattr(context, "_summarizer", boom)
    resp = client.post(
        "/context/process",
        json={"mode": "summarize", "messages": [m.model_dump() for m in _msgs()]},
    )
    assert resp.status_code == 503
