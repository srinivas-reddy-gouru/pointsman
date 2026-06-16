from __future__ import annotations

import uuid
from typing import Any

from pydantic import BaseModel, Field


class DecideRequest(BaseModel):
    tenant: str
    task_type: str  # code | summarize | chat | extract
    candidates: list[str] = Field(min_length=1)
    context: dict[str, Any] | None = None  # week 9: prompt embedding + metadata


class DecideResponse(BaseModel):
    decision_id: str = Field(default_factory=lambda: str(uuid.uuid4()))
    choice: str
    probabilities: dict[str, float]
    exploration: bool  # True if bandit explored a non-greedy arm


class RewardRequest(BaseModel):
    decision_id: str
    reward: float = Field(ge=0.0, le=1.0)
    latency_ms: int
    cost_usd: float
    quality_score: float | None = None  # thumbs-up/down or LLM-as-judge; None = default 0.5


class HealthResponse(BaseModel):
    status: str
    version: str = "0.1.0"


class ContextMessage(BaseModel):
    role: str
    content: str | None = None


class ContextProcessRequest(BaseModel):
    """A conversation to condense for the gateway's model-backed cache context modes."""

    mode: str  # summarize | selective
    messages: list[ContextMessage] = Field(min_length=1)
    target_length: int = 512  # summarize: approx tokens to summarise down to
    reduce_ratio: float = Field(default=0.35, ge=0.0, le=1.0)  # selective: fraction to drop
    reduce_level: str = "phrase"  # selective: sent | phrase | token


class ContextProcessResponse(BaseModel):
    embedding_content: str  # the condensed text the gateway should embed for L2
