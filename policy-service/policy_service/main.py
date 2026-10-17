from __future__ import annotations

import asyncio
import contextlib
import logging
import sqlite3
import uuid
from collections.abc import AsyncGenerator
from contextlib import asynccontextmanager

from fastapi import FastAPI, HTTPException

from .bandits.registry import BanditRegistry
from .bandits.store import EventCapacityError
from .bandits.thompson_registry import EventConflict, HistoryRefusal, ThompsonRegistry, payload_hash
from .bandits.ts2 import CompositionMismatch, SemanticsMismatch
from .context import ContextDepsMissing
from .context import process as process_context
from .schemas import (
    ContextProcessRequest,
    ContextProcessResponse,
    DecideRequest,
    DecideResponse,
    HealthResponse,
    ParametersResponse,
    RewardAck,
    RewardRequest,
    SeedRequest,
    SeedResponse,
)
from .settings import LearnerSettings

logger = logging.getLogger(__name__)

# uvicorn configures only its own loggers; the root logger has no handler, so every INFO line
# this service writes (the settings it started with, the registry coming up) was invisible in
# the container log until 2026-09-02. WARNING and above showed because Python's last-resort
# handler prints those. One stream handler on the root, only if nothing configured one first,
# so an embedding process (tests, an OTel distro) keeps its own.
if not logging.getLogger().handlers:
    logging.basicConfig(level=logging.INFO, format="%(levelname)s:     %(name)s - %(message)s")

bandit_registry: BanditRegistry | None = None
thompson_registry: ThompsonRegistry | None = None


@asynccontextmanager
async def lifespan(app: FastAPI) -> AsyncGenerator[None, None]:
    settings = LearnerSettings()

    # REFUSE more than one worker (invariant 7). The live reason (post-WP3 1b):
    # ThompsonRegistry._samplers (the posteriors) and the monotonic version counter are
    # per-process - store-backed by sqlite but not shared between workers - so multiple
    # workers would hold divergent posteriors and serve inconsistent /policy/parameters
    # versions. Until 2026-09-02 this warned and carried on; on a bare `uvicorn` launch the
    # variable is what spawns the workers, so the service ran split and merely said so, and
    # in the shipped image (--workers 1) it warned about a concurrency it was not running.
    # (The old reason, _pending dropping rewards routed to the wrong worker, belongs to the
    # dormant legacy /policy/decide path.)
    # The history window is a supported-feedback contract (accountable-learning contract, section 9): below the floor an
    # authentic late rating or a retried reward could arrive after its decision's identities were compacted. Refused at
    # startup, never silently shortened.
    if settings.bandit_history_window_s < settings.history_window_floor_s:
        raise RuntimeError(
            f"LEARNING HISTORY: BANDIT_HISTORY_WINDOW_S={settings.bandit_history_window_s} is below its floor "
            f"{settings.history_window_floor_s}s (envelope validity {settings.bandit_history_envelope_ttl_s}s + retry "
            f"horizon {settings.bandit_history_retry_horizon_s}s + skew {settings.bandit_history_skew_s}s). Raise the "
            "window, or lower those only if the gateway's own settings really are lower.")

    if settings.web_concurrency > 1:
        raise RuntimeError(
            f"THOMPSON REGISTRY: refusing to start with WEB_CONCURRENCY={settings.web_concurrency}. "
            "The posteriors and their version counter are per-process, so workers would hold "
            "divergent posteriors and serve inconsistent /policy/parameters versions. Run ONE "
            "worker: `uvicorn policy_service.main:app --workers 1` (the shipped image does) and "
            "unset WEB_CONCURRENCY."
        )

    global bandit_registry
    bandit_registry = BanditRegistry(settings=settings)
    global thompson_registry
    thompson_registry = ThompsonRegistry(bandit_registry._store, settings=settings)
    logger.info("Learner settings: %s", settings.describe())
    # Q04.20 (v1 qualification gate 4): every gateway adopts whatever this process publishes, so starting from an
    # EMPTY store - a first start, or a volume that was lost or replaced - resets every learned posterior in routing.
    # A first start cannot be told apart from a lost volume here, so it is announced, not refused. (A store SQLite
    # cannot read whole never gets this far: BanditStore refuses it and leaves the file untouched.)
    loaded = thompson_registry.loaded_state()
    store_path = bandit_registry._store._db_path
    if loaded["keys"] == 0 and loaded["lints_keys"] == 0:
        logger.warning(
            "LEARNER STORE EMPTY: %s holds no learned state, so every posterior starts from its prior and every "
            "gateway will adopt those priors on its next poll. Expected on a first start; after a restart it means the "
            "volume was lost or replaced - restore it from a backup to recover what was learned.", store_path)
    else:
        logger.info("Learner store loaded: %s, %d Thompson keys, %d LinTS keys, version %d",
                    store_path, loaded["keys"], loaded["lints_keys"], loaded["version"])

    # Background task: sweep pending decisions that never received a reward.
    # Orphaned entries accumulate when the gateway restarts between decide and reward.
    async def _evict_loop() -> None:
        while True:
            await asyncio.sleep(settings.bandit_pending_sweep_interval_secs)
            if bandit_registry is not None:
                bandit_registry.evict_stale_pending()

    evict_task = asyncio.create_task(_evict_loop())

    # Phase 4: background history maintenance (one pass at startup catches up after downtime). Each compaction pass is
    # one transaction under the registry lock; a failed pass is logged and counted, and the next tick retries it.
    async def _maintenance_loop() -> None:
        while True:
            try:
                if thompson_registry is not None:
                    await asyncio.to_thread(thompson_registry.maintain)
            except Exception:  # never fatal to the service: refusals stay typed while it fails
                logger.exception("history maintenance failed; the next tick retries")
            await asyncio.sleep(settings.bandit_history_maintenance_s)

    maintenance_task = asyncio.create_task(_maintenance_loop())
    logger.info("Policy service started. Bandit registry initialized.")

    yield

    evict_task.cancel()
    maintenance_task.cancel()
    with contextlib.suppress(asyncio.CancelledError):
        await evict_task
    with contextlib.suppress(asyncio.CancelledError):
        await maintenance_task
    logger.info("Policy service shutting down.")


app = FastAPI(
    title="POINTSMAN Policy Service",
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

    choice, probabilities, is_exploration, x = bandit_registry.decide(
        tenant=req.tenant,
        task_type=req.task_type,
        candidates=req.candidates,
        context=req.context,
    )

    # Generate decision_id here so we can register it for reward correlation
    # BEFORE returning — the reward endpoint pops it from _pending, so it must
    # be registered while the response is still in-flight to the gateway.
    decision_id = str(uuid.uuid4())
    bandit_registry.register_decision(decision_id, req.tenant, req.task_type, choice, x)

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


# THE LEARNER'S ENDPOINTS ARE PLAIN `def` (September 2026 review, F09), so FastAPI runs them in
# its threadpool: `update` holds the registry lock across the SQLite transaction and
# `parameters_doc` holds it while publish_state inverts and factorises a matrix per LinTS arm.
# As `async def` both ran on the event loop, and a 250 ms store stall held health, rewards and
# parameter polling together (a 10 ms timer fired at 255 ms). /context/process had the comment
# and the shape already; these two now match it.
# exclude_none: a ts1 key publishes exactly the shape it always did (the ts2 quantities are null for it, and omitted)
@app.get("/policy/parameters", response_model=ParametersResponse, response_model_exclude_none=True)
def parameters() -> ParametersResponse:
    """WP3 1b: the gateway polls this and samples IN-PROCESS — /policy/decide is no longer
    on the gateway's hot path. This service is the background learner publishing its state."""
    if thompson_registry is None:
        raise HTTPException(status_code=503, detail="Thompson registry not initialized")
    return ParametersResponse.model_validate(thompson_registry.parameters_doc())


@app.post("/policy/seed", response_model=SeedResponse)
def seed(req: SeedRequest) -> SeedResponse:
    """R7 warm start: replace Beta(1,1) cold-start priors with offline measurements.

    Deliberately an ENDPOINT and not a startup step. An operator decides to seed, with what data,
    at what strength, and the log line and the response say what happened - a service that
    silently pre-loaded beliefs from a file at boot would be a service whose routing nobody could
    explain, and the explanation is most of what this endpoint is for.

    Arms that already carry live evidence are REFUSED and listed, not overwritten. The prior's
    strength is an equivalent-observation count and its default is ruled at ThompsonRegistry.seed.
    """
    if thompson_registry is None:
        raise HTTPException(status_code=503, detail="Thompson registry not initialized")
    try:
        result = thompson_registry.seed(req.keys, strength=req.strength,
                                        source=req.source, force=req.force)
    except ValueError as e:
        raise HTTPException(status_code=400, detail=str(e)) from e
    return SeedResponse.model_validate(result)


@app.get("/policy/history")
def history() -> dict[str, object]:
    """The learning-history lifecycle (contract, section 9): budget and retained ts2 events, the window, the committed
    watermark, maintenance results, typed refusals and the store's file sizes."""
    if thompson_registry is None:
        raise HTTPException(status_code=503, detail="Thompson registry not initialized")
    return thompson_registry.history_doc()


@app.get("/policy/receipts")
def receipts() -> dict[str, object]:
    """What happened to posted reward events (quality-guarded routing S1): applied versus duplicate, stale and
    conflicting posts. The live evaluator reconciles feedback against THIS, never against gateway 202s."""
    if thompson_registry is None:
        raise HTTPException(status_code=503, detail="Thompson registry not initialized")
    return thompson_registry.receipts()


@app.post("/policy/reward", status_code=202)
def reward(req: RewardRequest) -> dict[str, object]:
    # WP3 1b self-describing path: the gateway decided in-process and names the arm that
    # actually served — attribution is structural, no _pending correlation to go stale.
    if req.tenant is not None and req.task_type is not None and req.arm is not None:
        if thompson_registry is None:
            raise HTTPException(status_code=503, detail="Thompson registry not initialized")
        # R6: the event's identity is decision_id + signal_kind + revision; the payload hash is
        # what tells a retry (same event, answered again) from a conflict (same identity, other
        # payload, refused). The gateway's bounded retry re-sends the identical request object,
        # which is exactly the duplicate case.
        try:
            ack = thompson_registry.update(
                req.tenant, req.task_type, req.arm, req.reward,
                provenance=req.decision_provenance,
                log_prompt_length=(req.decision_context.log_prompt_length
                                   if req.decision_context is not None else req.log_prompt_length),
                weight=req.weight,
                composition=req.reward_composition,
                decision_id=req.decision_id,
                signal_kind=req.signal_kind,
                revision=req.revision,
                event_hash=payload_hash(req.payload_hash_material()),
                semantics=req.learning_semantics,
                context=None if req.reward_context is None else req.reward_context.model_dump(),
                quality=req.quality_score,
                retract=req.retract,
                decision_at_ms=req.decision_at_ms,
            )
        except EventCapacityError as e:
            # ts1's cap keeps its 503; a ts2 history full of decisions still inside the window is 507 - storage, typed
            thompson_registry.record_refusal(req.signal_kind, e.reason)
            raise HTTPException(status_code=503 if e.reason == "history_full_ts1" else 507,
                                detail=f"{e.reason}: {e}") from e
        except HistoryRefusal as e:
            # the decision's history is gone (410) or its time is not credible (422); refused, never re-applied
            thompson_registry.record_refusal(req.signal_kind, e.reason)
            raise HTTPException(status_code=410 if e.reason == "outside_history_window" else 422,
                                detail=f"{e.reason}: {e}") from e
        except EventConflict as e:
            raise HTTPException(status_code=409, detail=str(e)) from e
        except sqlite3.OperationalError as e:
            # the store is unavailable (locked past its timeout, disk full, gone): nothing committed, nothing moved; the
            # gateway retries within its bound, then drops and counts (contract, section 10)
            thompson_registry.record_refusal(req.signal_kind, "store_unavailable")
            raise HTTPException(status_code=503, detail=f"store_unavailable: {e}") from e
        except CompositionMismatch as e:
            # ts2: the gateway's composed reward and this service's recomposition of the same context disagree - two
            # implementations drifted. Refused at the first event, never trained on.
            raise HTTPException(status_code=422, detail=f"composition_mismatch: {e}") from e
        except SemanticsMismatch as e:
            # a ts1 event naming a key another learning semantics owns: refused, never pooled
            raise HTTPException(status_code=422, detail=f"semantics_mismatch: {e}") from e
        logger.debug(
            "reward(self-describing): key=%s:%s composition=%s arm=%s reward=%.3f event=%s/%s/%d applied=%s",
            req.tenant, req.task_type, req.reward_composition or "additive",
            req.arm, req.reward, req.decision_id, req.signal_kind, req.revision, ack["applied"],
        )
        return RewardAck.model_validate(ack).model_dump()

    # the legacy decide path is ts1 only: it reads both measured facts, which a ts2 event may lawfully omit. A malformed
    # request is refused as such whatever the legacy registry's state (checked first, so the answer does not depend on it)
    if req.learning_semantics == "ts2" or req.latency_ms is None or req.cost_usd is None:
        raise HTTPException(status_code=422, detail="a ts2 event is self-describing (tenant, task_type, arm)")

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
