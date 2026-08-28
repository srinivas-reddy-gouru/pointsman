from __future__ import annotations

from pydantic import BaseModel, Field


class DecideRequest(BaseModel):
    tenant: str
    task_type: str  # code | summarize | chat | extract
    candidates: list[str] = Field(min_length=1)
    context: dict[str, float] | None = None  # LinUCB feature vector from gateway


class DecideResponse(BaseModel):
    # decision_id is always set explicitly by the /decide endpoint before returning.
    # No default: a missing decision_id would create a UUID that is never registered
    # in _pending, silently dropping every reward that follows.
    decision_id: str
    choice: str
    probabilities: dict[str, float]
    exploration: bool  # True if bandit explored a non-greedy arm


class RewardRequest(BaseModel):
    decision_id: str
    reward: float = Field(ge=0.0, le=1.0)
    latency_ms: int
    cost_usd: float
    quality_score: float | None = None  # thumbs-up/down or LLM-as-judge; None = default 0.5
    # WP3 1b — SELF-DESCRIBING rewards (gateway samples in-process, decision_id is
    # gateway-minted): all three present → the Thompson posterior for (tenant, task_type)
    # updates arm directly, no _pending lookup. Absent → legacy LinUCB /decide correlation.
    tenant: str | None = None
    task_type: str | None = None
    arm: str | None = None
    # WP3 1c — how the gateway decided: "posterior" (learned) vs "uniform_prior" (blind/cold).
    # Persisted per arm so blind-period data stays distinguishable/excludable later; today the
    # posterior update is identical for both (see thompson_registry for the reasoning).
    decision_provenance: str | None = None
    # How many OBSERVATIONS this event is worth. The gateway composes most signals into one
    # reward at request time, but a signal arriving later (an explicit human rating, a judge
    # score) cannot be composed with them — it travels as its own event carrying the weight it
    # would have had in the composition. 1.0 = an ordinary event. See ThompsonSampler.update
    # for the pseudocount's cost (it narrows the posterior, not just moves it).
    weight: float = Field(default=1.0, ge=0.0, le=100.0)
    # R5: raw ln(prompt tokens) so the learner can build the LinTS feature vector for this
    # reward (normalised learner-side; absent → LinTS state simply doesn't update).
    log_prompt_length: float | None = None
    # The reward COMPOSITION this scalar was computed under. It is the THIRD part of the
    # posterior key, not metadata: a Beta posterior is a belief about one reward definition, and
    # blending two definitions into one distribution is worse than either. Absent or empty is the
    # default additive shape, which composes exactly the key this service always composed - so an
    # older gateway, and every row already in the store, keep working untouched.
    #
    # It is a SEPARATE field rather than a tag inside tenant or task_type on purpose: tenant keys
    # the per-tenant decay/cap/change-point config below, and task_type is one-hot encoded into
    # the LinTS feature vector, so a tag inside either would silently corrupt both.
    reward_composition: str | None = None


class ArmPosterior(BaseModel):
    alpha: float
    beta: float
    # R7: how much of alpha+beta is an OFFLINE prior rather than observed traffic. Additive on
    # the wire (an older gateway ignores it, exactly as it ignores change_points below), and it
    # exists so a belief can be DECOMPOSED on a surface: "10 observations of a bake-off and 4 of
    # your traffic" is an explanation, "alpha=8.2 beta=6.8" is not.
    seeded: float = 0.0


class KeyPosteriors(BaseModel):
    arms: dict[str, ArmPosterior]


class LinTSArm(BaseModel):
    theta: list[float]
    chol: list[list[float]]


class LinTSKey(BaseModel):
    arms: dict[str, LinTSArm]


class ParametersResponse(BaseModel):
    """The published bandit parameters the gateway polls and snapshots (WP3 1b)."""
    version: int
    sampler: str
    keys: dict[str, KeyPosteriors]
    # R5: gateway-side LinTS samples from these (theta + chol(A_inv) per arm) — additive.
    lints_keys: dict[str, LinTSKey] = {}
    # R4: change-point detections since learner start (monitoring; additive — the gateway
    # tolerates unknown fields and ignores this one).
    change_points: int = 0


class SeedRequest(BaseModel):
    """Warm-start posteriors from offline measurements (R7). An EXPLICIT operator action.

    ``keys`` maps a FULLY COMPOSED sampling key ("{tenant}:{task_type}", plus "|rc={composition}"
    when the gateway runs a non-default reward composition) to {arm: prior mean reward in [0,1]}.
    The key is given whole rather than as parts because the caller has to know which partition it
    is seeding: a prior computed under one reward composition is not a prior for another, and
    naming the key makes that a decision instead of an accident.
    """
    keys: dict[str, dict[str, float]]
    # None means the service default (10 - the ruling is at ThompsonRegistry.seed).
    strength: float | None = Field(default=None, gt=0.0, le=1000.0)
    # Where these numbers came from. REQUIRED, and free text on purpose: it is written to the
    # log line that will one day be the only record of why an arm started where it did.
    source: str = Field(min_length=1, max_length=200)
    # Overwrite arms that already carry live evidence. Off by default because overwriting learned
    # belief with offline data is the one thing an operator running this would not expect.
    force: bool = False


class SeedResponse(BaseModel):
    strength: float
    source: str
    seeded: list[dict[str, object]]
    refused: list[dict[str, object]]
    version: int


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
