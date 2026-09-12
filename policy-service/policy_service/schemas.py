from __future__ import annotations

from typing import Literal

from pydantic import BaseModel, ConfigDict, Field, field_validator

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
    """The context a decision was MADE with (September 2026 review, F03, the capture half): the
    feature schema, the task type and the raw ``ln(estimated prompt tokens)`` the gateway sampled
    with, carried unchanged on every event kind of that decision. It is accepted, bounded and
    part of the event's payload identity here; what the learner DOES with it on a feedback or
    failure event is R7 and unruled, so today it is carried and not consumed (``log_prompt_length``
    remains the field the LinTS update reads, and those events leave it absent)."""

    model_config = ConfigDict(extra="forbid", allow_inf_nan=False, populate_by_name=True)

    schema_version: Literal["lints-v1"] = Field(alias="schema")
    task_type: str
    log_prompt_length: float = Field(ge=0.0, le=64.0)

    @field_validator("task_type")
    @classmethod
    def _task_type(cls, v: str) -> str:
        return _identifier(v, "decision_context.task_type") or v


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
    latency_ms: int = Field(ge=0)
    cost_usd: float = Field(ge=0.0)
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


class ArmPosterior(BaseModel):
    alpha: float
    beta: float
    # R7 / R8: the strength the operator seeded this arm with ORIGINALLY, in pseudo-observations.
    # Renamed from ``seeded`` (September 2026 review, F11): the old name was read as a share of
    # the CURRENT belief, which it never was - the R4 discount and cap shrink alpha+beta while
    # this number stays what it was on the day of the seed. It is provenance, not evidence.
    # Additive on the wire (an older gateway ignores it, exactly as it ignores change_points).
    original_seed_strength: float = 0.0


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
