from __future__ import annotations

import logging
import uuid
from collections.abc import AsyncGenerator
from contextlib import asynccontextmanager

from fastapi import FastAPI, HTTPException

from .bandits.registry import BanditRegistry
from .context import ContextDepsMissing
from .context import process as process_context
from .schemas import (
    ContextProcessRequest,
    ContextProcessResponse,
    DecideRequest,
    DecideResponse,
    HealthResponse,
    RewardRequest,
)

logger = logging.getLogger(__name__)

bandit_registry: BanditRegistry | None = None


@asynccontextmanager
async def lifespan(app: FastAPI) -> AsyncGenerator[None, None]:
    global bandit_registry
    bandit_registry = BanditRegistry()
    logger.info("Policy service started. Bandit registry initialized.")
    yield
    logger.info("Policy service shutting down.")


app = FastAPI(
    title="ILLG Policy Service",
    description="Bandit-based adaptive routing policy service",
    version="0.1.0",
    lifespan=lifespan,
)


@app.get("/health", response_model=HealthResponse)
async def health() -> HealthResponse:
    return HealthResponse(status="ok")


@app.post("/policy/decide", response_model=DecideResponse)
async def decide(req: DecideRequest) -> DecideResponse:
    if bandit_registry is None:
        raise HTTPException(status_code=503, detail="Bandit registry not initialized")

    choice, probabilities, is_exploration = bandit_registry.decide(
        tenant=req.tenant,
        task_type=req.task_type,
        candidates=req.candidates,
    )

    # Generate decision_id here so we can register it for reward correlation
    # BEFORE returning — the reward endpoint pops it from _pending, so it must
    # be registered while the response is still in-flight to the gateway.
    decision_id = str(uuid.uuid4())
    bandit_registry.register_decision(decision_id, req.tenant, req.task_type, choice)

    response = DecideResponse(
        decision_id=decision_id,
        choice=choice,
        probabilities=probabilities,
        exploration=is_exploration,
    )
    logger.debug(
        "decide: tenant=%s task=%s choice=%s explore=%s decision_id=%s",
        req.tenant, req.task_type, choice, is_exploration, decision_id,
    )
    return response


@app.post("/policy/reward", status_code=202)
async def reward(req: RewardRequest) -> dict[str, bool]:
    if bandit_registry is None:
        raise HTTPException(status_code=503, detail="Bandit registry not initialized")

    bandit_registry.update(
        decision_id=req.decision_id,
        reward=req.reward,
        latency_ms=req.latency_ms,
        cost_usd=req.cost_usd,
        quality_score=req.quality_score,
    )

    logger.debug("reward: decision_id=%s reward=%.3f latency=%dms", req.decision_id, req.reward, req.latency_ms)
    return {"accepted": True}


# A plain `def` so FastAPI runs the (blocking, CPU-heavy) model inference in a threadpool rather than
# on the event loop. The gateway calls this only for context-mode summarize/selective, with a timeout
# + fail-open, so a slow/missing model never breaks cache traffic.
@app.post("/context/process", response_model=ContextProcessResponse)
def context_process(req: ContextProcessRequest) -> ContextProcessResponse:
    try:
        content = process_context(
            req.mode,
            req.messages,
            target_length=req.target_length,
            reduce_ratio=req.reduce_ratio,
            reduce_level=req.reduce_level,
        )
    except ContextDepsMissing as e:
        # Optional model deps not installed → 503 so the gateway fails open to exact-prefix.
        raise HTTPException(status_code=503, detail=str(e)) from e
    except ValueError as e:
        raise HTTPException(status_code=400, detail=str(e)) from e

    logger.debug("context/process: mode=%s turns=%d -> %d chars",
                 req.mode, len(req.messages), len(content))
    return ContextProcessResponse(embedding_content=content)
