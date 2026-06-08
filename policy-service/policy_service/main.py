from __future__ import annotations

import logging
from collections.abc import AsyncGenerator
from contextlib import asynccontextmanager

from fastapi import FastAPI, HTTPException

from .bandits.registry import BanditRegistry
from .schemas import DecideRequest, DecideResponse, HealthResponse, RewardRequest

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

    response = DecideResponse(
        choice=choice,
        probabilities=probabilities,
        exploration=is_exploration,
    )
    logger.debug("decide: tenant=%s task=%s choice=%s explore=%s", req.tenant, req.task_type, choice, is_exploration)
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
