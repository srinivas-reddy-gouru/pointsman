from __future__ import annotations

from typing import Literal

from pydantic import BaseModel, ConfigDict, Field, field_validator, model_validator

#: The longest identifier the learner keys on. Tenants, task types, arms and composition tags
#: become SQLite keys and log lines; nothing legitimate is anywhere near this.
IDENTIFIER_MAX = 256


def _identifier(value: str | None, name: str) -> str | None:
    """An identifier is one non-empty token: no whitespace, no control characters, bounded."""
    if value is None:
        return None
    if not value or len(value) > IDENTIFIER_MAX:
        raise ValueError(f"{name} must be 1 to {IDENTIFIER_MAX} characters")
    if any(c.isspace() or ord(c) < 0x20 or ord(c) == 0x7F for c in value):
        raise ValueError(f"{name} must not contain whitespace or control characters")
    return value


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


class DecisionContext(BaseModel):
    """Decision-time features, carried unchanged on completion, failure and feedback.
    LinTS corrects one observation per decision using this context, including cross-instance feedback.
    The context is bounded and contributes to the event's payload identity."""

    model_config = ConfigDict(extra="forbid", allow_inf_nan=False, populate_by_name=True)

    schema_version: Literal["lints-v1"] = Field(alias="schema")
    task_type: str
    log_prompt_length: float = Field(ge=0.0, le=64.0)

    @field_validator("task_type")
    @classmethod
    def _task_type(cls, v: str) -> str:
        return _identifier(v, "decision_context.task_type") or v


#: The cost_absent_reason values under which the request's cost itself is unknown (not merely uninformative).
UNKNOWN_COST_REASONS = frozenset({"unknown_price", "no_usage", "estimated_usage", "invalid_usage"})


class RewardContext(BaseModel):
    """ts2 (accountable-learning contract, section 3): the IMMUTABLE context of one decision's outcome, captured by the
    gateway when the outcome was known - the composition, the preference and weights in force, what was measured and how
    it was priced. The learner recomposes from this, never from the current configuration, so a later edit cannot
    reprice or reweight a past decision. Values are bounded here, at the boundary."""

    model_config = ConfigDict(allow_inf_nan=False, extra="forbid")

    composition: Literal["additive", "rate"]
    quality_preference: float = Field(ge=0.0, le=1.0)
    weights: dict[str, float]
    latency_target_ms: int = Field(gt=0, le=86_400_000)
    latency_ms: int = Field(ge=0, le=86_400_000)
    components: dict[str, float]
    cost_absent_reason: Literal["unknown_price", "cache_write", "no_alternatives", "degenerate_range", "no_usage",
                                "estimated_usage", "invalid_usage"] | None = None
    cost_usd: float | None = Field(default=None, ge=0.0)
    price_class: Literal["declared", "free", "unknown"]
    served_provider: str | None = None
    served_model: str | None = None

    @field_validator("weights")
    @classmethod
    def _weights(cls, value: dict[str, float]) -> dict[str, float]:
        if len(value) > 16 or any(not 0.0 <= w <= 1000.0 for w in value.values()):
            raise ValueError("weights must be at most 16 components with values in [0, 1000]")
        return value

    @field_validator("components")
    @classmethod
    def _components(cls, value: dict[str, float]) -> dict[str, float]:
        if len(value) > 16 or any(not 0.0 <= v <= 1.0 for v in value.values()) or "explicit" in value:
            raise ValueError("components are at most 16 present values in [0, 1]; a rating is never part of the base")
        return value


class RewardRequest(BaseModel):
    """One reward EVENT. Its identity is ``decision_id`` + ``signal_kind`` + ``revision`` (ruling R6,
    September 2026 review): a completion observation, a failure and an explicit rating legitimately
    share a decision id, and ``signal_kind`` keeps them distinct; a re-submitted rating is a new
    ``revision`` that REPLACES its predecessor's contribution rather than counting again. The same
    identity posted twice with the same payload is a duplicate and returns the original
    acknowledgement; the same identity with a different payload is a conflict (409).

    Every field is bounded here, at the boundary, so the store and the log lines never see an
    unbounded or non-finite value (F10's second half).
    """

    model_config = ConfigDict(allow_inf_nan=False)

    decision_id: str
    signal_kind: Literal["completion", "failure", "feedback"] = "completion"
    revision: int = Field(default=0, ge=0)
    reward: float = Field(ge=0.0, le=1.0)
    # Measured facts of the request. Every ts1 event carries both (required below). Under ts2 none is ever invented: a
    # rating carries neither (it must not create an instant, free service cycle - audit A2c), a failure carries neither
    # (its target is the floor), and a completion carries its measured latency and its cost only when the price was known
    # (an unpriced model is unknown, never free - audit A3); both must equal what its reward_context recorded.
    latency_ms: int | None = Field(default=None, ge=0)
    cost_usd: float | None = Field(default=None, ge=0.0)
    quality_score: float | None = Field(default=None, ge=0.0, le=1.0)  # thumbs-up/down or LLM-as-judge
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
    log_prompt_length: float | None = Field(default=None, ge=0.0, le=64.0)
    # F03: the decision-time context, on every event kind; carried, not yet consumed (see
    # DecisionContext). Absent from a pre-F03 gateway or a rating correlated only by envelope.
    decision_context: DecisionContext | None = None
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
    # ts2 (accountable-learning contract, 17 Oct 2026). Absent = ts1, the legacy weighted semantics an older gateway
    # posts, kept readable and attributable to its own algorithm. ts2 events carry the decision time the gateway minted
    # (the history window is measured against it), the completion's immutable context, and a rating's quality (or a
    # retraction) - never a caller-supplied weight, cost or timestamp beyond the decision's own.
    learning_semantics: Literal["ts1", "ts2"] | None = None
    reward_context: RewardContext | None = None
    decision_at_ms: int | None = Field(default=None, ge=0)
    retract: bool = False

    @model_validator(mode="after")
    def _ts2_shape(self) -> RewardRequest:
        if self.learning_semantics != "ts2":
            if self.latency_ms is None or self.cost_usd is None:
                raise ValueError("latency_ms and cost_usd are required on a ts1 event")
            return self
        if self.signal_kind != "completion" and (self.latency_ms is not None or self.cost_usd is not None):
            raise ValueError("a ts2 rating or failure carries no latency or cost: nothing is invented for it")
        if self.decision_at_ms is None:
            raise ValueError("a ts2 event carries the decision time the gateway minted (decision_at_ms)")
        if self.weight != 1.0:
            raise ValueError("ts2 has no event weights: a rating revises its decision, it is never worth more answers")
        if self.signal_kind == "completion":
            ctx = self.reward_context
            if ctx is None:
                raise ValueError("a ts2 completion carries its immutable reward_context")
            if self.latency_ms != ctx.latency_ms or self.cost_usd != ctx.cost_usd:
                raise ValueError("a ts2 completion's latency_ms and cost_usd are its reward_context's, unchanged")
            if (ctx.cost_usd is None) != (ctx.cost_absent_reason in UNKNOWN_COST_REASONS):
                raise ValueError("cost_usd is absent exactly when the cost cannot be known (price or usage)")
            if (ctx.price_class == "unknown") != (ctx.cost_absent_reason == "unknown_price"):
                raise ValueError("an unknown price is the unknown_price reason, and only it")
            if ("cost" in ctx.components) != (ctx.cost_absent_reason is None):
                raise ValueError("a cost component is present exactly when no cost_absent_reason is given")
        if self.signal_kind != "completion" and self.reward_context is not None:
            raise ValueError("only a completion carries a reward_context")
        if self.signal_kind == "feedback" and self.quality_score is None and not self.retract:
            raise ValueError("a ts2 rating carries a quality_score, or retract=true")
        if self.signal_kind != "feedback" and self.retract:
            raise ValueError("only a rating can be retracted")
        if self.signal_kind in ("completion", "failure") and self.revision != 0:
            raise ValueError("a ts2 observation is terminal; it is revised only through a rating of its decision")
        return self

    @field_validator("decision_id", "tenant", "task_type", "arm", "decision_provenance")
    @classmethod
    def _bounded_identifier(cls, value: str | None, info: object) -> str | None:
        name = getattr(info, "field_name", "identifier")
        return _identifier(value, name)

    @field_validator("reward_composition")
    @classmethod
    def _empty_composition_is_the_default(cls, value: str | None) -> str | None:
        # The gateway sends "" for the default additive composition (RewardComposition.wireTag),
        # and the docstring above promises "absent or empty is the default": an empty string is
        # None here, never a refused identifier. (The first cut of this validator refused it and
        # would have answered every ordinary reward 422; caught in review before it shipped.)
        if value is None or value == "":
            return None
        return _identifier(value, "reward_composition")

    def payload_hash_material(self) -> dict[str, object]:
        """The fields that make two posts of one identity the SAME event: exactly what the
        registry's update reads, in the same shape the registry hashes when it is called without
        a request (``ThompsonRegistry.update``), so one event hashes identically on both paths.
        Delivery facts (latency, cost, the raw quality score) are not in the update and not here."""
        return {
            "reward": self.reward, "weight": self.weight, "arm": self.arm, "tenant": self.tenant,
            "task_type": self.task_type, "reward_composition": self.reward_composition or "",
            "decision_provenance": self.decision_provenance,
            "log_prompt_length": None if self.log_prompt_length is None
            else round(self.log_prompt_length, 9),
            # part of the payload: a retry carries the same context, a different context is a
            # different event and must not be answered as a duplicate
            "decision_context": None if self.decision_context is None else {
                "schema": self.decision_context.schema_version,
                "task_type": self.decision_context.task_type,
                "log_prompt_length": round(self.decision_context.log_prompt_length, 9),
            },
            # ts2 fields join the material only for ts2, so every ts1 event keeps the hash it always had
            **({} if self.learning_semantics != "ts2" else {
                "learning_semantics": "ts2", "signal_kind": self.signal_kind,
                "decision_at_ms": self.decision_at_ms, "quality_score": self.quality_score, "retract": self.retract,
                "reward_context": None if self.reward_context is None else self.reward_context.model_dump(),
            }),
        }


class RewardAck(BaseModel):
    """What /policy/reward answers, and what a duplicate of the same event answers AGAIN."""
    accepted: bool = True
    #: Whether this EVENT ever moved the state. A duplicate post repeats the original
    #: acknowledgement verbatim, so this stays True for a retry of an applied event; it is False
    #: only for an event that was superseded by a later revision before it arrived.
    applied: bool
    #: The registry version after this event was first applied; a duplicate repeats it.
    version: int
    #: ts2: why an accepted event was not applied (pending_awaiting_completion, stale_revision_not_applied,
    #: ignored_zero_influence, outside_history_window); absent when it was applied.
    reason: str | None = None


class ArmPosterior(BaseModel):
    alpha: float
    beta: float
    # R7 / R8: the strength the operator seeded this arm with ORIGINALLY, in pseudo-observations.
    # Renamed from ``seeded`` (September 2026 review, F11): the old name was read as a share of
    # the CURRENT belief, which it never was - the R4 discount and cap shrink alpha+beta while
    # this number stays what it was on the day of the seed. It is provenance, not evidence.
    # Additive on the wire (an older gateway ignores it, exactly as it ignores change_points).
    original_seed_strength: float = 0.0
    # ts2 (accountable-learning contract): three DIFFERENT quantities, published apart; null for a ts1 key. Declared here
    # because this model filters the response - an undeclared field never reaches the gateway.
    observed: int | None = None
    rated: int | None = None
    effective_mass: float | None = None


class KeyPosteriors(BaseModel):
    arms: dict[str, ArmPosterior]
    learning_semantics: Literal["ts1", "ts2"] | None = None


class HistorySummary(BaseModel):
    """The learning-history lifecycle as the gateway sees it (contract, section 9): the supported window and the
    envelope validity it assumes, the retained ts2 events against their budget, and the committed watermark."""
    window_ms: int
    skew_ms: int
    envelope_ttl_ms: int
    watermark_ms: int
    ts2_events: int
    ts2_limit: int
    utilization: float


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
    # Phase 4: the history lifecycle (additive; an older gateway ignores it)
    history: HistorySummary | None = None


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
