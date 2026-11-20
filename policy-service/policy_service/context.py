"""Conversation context condensation for the gateway's model-backed cache context modes.

Mirrors GPTCache's ``SummarizationContextProcess`` / ``SelectiveContextProcess`` (same models and
libraries), exposed to the gateway over HTTP so the heavy weights live here, not in the JVM. The
gateway sends the full conversation and embeds the returned ``embedding_content`` for L2 similarity.

The model libraries (``transformers`` / ``torch`` / ``selective_context``) are an OPTIONAL install
(the ``context`` extra). They are imported lazily so the base policy-service stays light; if a caller
selects ``summarize``/``selective`` without the extra, a :class:`ContextDepsMissing` is raised and the
endpoint returns 503 — the gateway then fails open to its exact-prefix mode.
"""

from __future__ import annotations

import logging
from collections.abc import Callable
from functools import lru_cache
from typing import Any

from .schemas import ContextMessage

logger = logging.getLogger(__name__)

# summarize uses GPTCache's default BART; selective uses LLMLingua-2 (the maintained successor to
# GPTCache's `selective_context`, which is incompatible with pydantic v2).
SUMMARY_MODEL = "facebook/bart-large-cnn"
SELECTIVE_MODEL = "microsoft/llmlingua-2-xlm-roberta-large-meetingbank"


class ContextDepsMissing(RuntimeError):
    """Raised when a model-backed mode is requested but its optional dependencies aren't installed."""


def format_conversation(messages: list[ContextMessage]) -> str:
    """Render the conversation as ``"<role>: <content>"`` lines, in order (GPTCache's content view)."""
    return "\n".join(f"{m.role}: {m.content or ''}" for m in messages)


@lru_cache(maxsize=1)
def _summarizer() -> Any:
    try:
        from transformers import pipeline
    except ImportError as e:  # pragma: no cover - depends on optional extra
        raise ContextDepsMissing(
            "context-mode 'summarize' needs the 'context' extra: uv sync --extra context "
            "(transformers + torch)"
        ) from e
    logger.info("loading summarization model %s (first call only)", SUMMARY_MODEL)
    # transformers' `pipeline` is a heavily @overload-ed stub; call it through an Any reference so the
    # task string isn't matched against task-specific Literal overloads.
    factory: Any = pipeline
    return factory("summarization", model=SUMMARY_MODEL)


@lru_cache(maxsize=1)
def _selective() -> Any:
    try:
        from llmlingua import PromptCompressor
    except ImportError as e:  # pragma: no cover - depends on optional extra
        raise ContextDepsMissing(
            "context-mode 'selective' needs the 'context' extra: uv sync --extra context (llmlingua)"
        ) from e
    logger.info("loading LLMLingua-2 compressor %s (first call only)", SELECTIVE_MODEL)
    return PromptCompressor(model_name=SELECTIVE_MODEL, use_llmlingua2=True)


def process(
    mode: str,
    messages: list[ContextMessage],
    *,
    target_length: int = 512,
    reduce_ratio: float = 0.35,
    reduce_level: str = "phrase",
) -> str:
    """Condense ``messages`` per ``mode`` and return the text the gateway should embed.

    Raises :class:`ValueError` for an unknown mode and :class:`ContextDepsMissing` when the model-backed
    mode is unavailable for ANY reason — deps not installed, an incompatible library version (e.g. a
    transformers release without the ``summarization`` pipeline), a download failure, or OOM. Treating
    every model failure as "unavailable" lets the endpoint return 503 and the gateway fail open to its
    exact-prefix mode, rather than 500 on a best-effort optional feature.
    """
    text = format_conversation(messages)
    if not text.strip():
        return ""

    if mode == "summarize":
        return _run("summarize", lambda: _summary_text(text, target_length))

    if mode == "selective":
        return _run("selective", lambda: _selective_text(text, reduce_ratio))

    raise ValueError(f"unsupported context mode: {mode!r} (expected 'summarize' or 'selective')")


def _summary_text(text: str, target_length: int) -> str:
    out = _summarizer()(text, max_length=target_length, truncation=True)
    return str(out[0]["summary_text"]).strip()


def _selective_text(text: str, reduce_ratio: float) -> str:
    # LLMLingua's `rate` is the fraction to KEEP; our reduce_ratio is the fraction to DROP.
    rate = max(0.0, min(1.0, 1.0 - reduce_ratio))
    result = _selective().compress_prompt(text, rate=rate)
    return str(result["compressed_prompt"]).strip()


def _run(mode: str, fn: Callable[[], str]) -> str:
    try:
        return fn()
    except ContextDepsMissing:
        raise
    except Exception as e:  # noqa: BLE001 - any model failure degrades to "unavailable" (fail-open)
        raise ContextDepsMissing(f"context-mode {mode!r} unavailable: {e}") from e
