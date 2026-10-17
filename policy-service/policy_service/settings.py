"""The learner's configuration: one typed, validated surface.

Until 2026-09-02 every knob was an ``os.environ`` read scattered across two registries, no
document named any of them, nothing validated them, and one (``BANDIT_LINTS_V``) was read into
a field nothing used. This class is the single place a knob is declared, defaulted, bounded and
described. ``pydantic-settings`` was already a declared dependency; it had simply never been
adopted.

Every default is exactly the literal it replaced. A value outside its range refuses the boot
with the field named, rather than being floored or applied as nonsense. That includes the
per-tenant map: until the September 2026 review (F10) ``BANDIT_TENANT_CONFIG`` was parsed as
JSON and its values cast at first use, so ``{"gamma": -1, "cap": 0, "changepoint": "false"}``
reached the registry as gamma -1.0, cap 0.0 and changepoint True (a non-empty string is
truthy). The map is now parsed into :class:`TenantBanditSettings` at construction, under the
same bounds as the globals, and an invalid override refuses the boot naming the tenant and the
field. Unparseable JSON refuses too, because a config that was silently dropped whole is the
same defect class as a value silently cast.

Two things are deliberately not knobs here: the worker count is read (``WEB_CONCURRENCY``) only
so the service can REFUSE more than one worker (invariant 7), and the LinTS width the live path
samples with is the gateway's ``pointsman.bandit.lints.v``, because the learner publishes LinTS
state and never samples it.
"""

from __future__ import annotations

import json
import logging
from typing import Any

from pydantic import (
    BaseModel,
    ConfigDict,
    Field,
    PrivateAttr,
    StrictBool,
    ValidationError,
    field_validator,
    model_validator,
)
from pydantic_settings import BaseSettings, SettingsConfigDict

logger = logging.getLogger(__name__)

DEFAULT_DB_PATH = "bandit_state.db"


class TenantBanditSettings(BaseModel):
    """One tenant's overrides of the R4 knobs, bounded exactly as the globals are.

    ``changepoint`` is a STRICT boolean: a JSON ``true``/``false``, never a string, because the
    string ``"false"`` is truthy and was accepted as an enabled detector. An unknown key is
    refused rather than ignored, so a typo cannot read as "no override".
    """

    model_config = ConfigDict(extra="forbid")

    gamma: float | None = Field(default=None, gt=0.0, le=1.0, allow_inf_nan=False)
    #: alpha+beta; above 2, because the prior's own mass is 2 and a cap at or below it leaves no room for evidence
    cap: float | None = Field(default=None, gt=2.0, allow_inf_nan=False)
    changepoint: StrictBool | None = None


class LearnerSettings(BaseSettings):
    """Read from the environment at construction, once per registry; never at import."""

    model_config = SettingsConfigDict(extra="ignore")

    #: Where the SQLite state lives. The compose stack sets it to the mounted volume.
    bandit_db_path: str = DEFAULT_DB_PATH
    bandit_db_timeout_secs: float = Field(default=5.0, gt=0.0, le=300.0)

    #: Durable reward identities are never silently evicted: once full, new learning returns 503. Since the history
    #: lifecycle (17 Oct 2026) this caps the LEGACY ts1 rows only: they carry no decision time, so they are never compacted.
    bandit_reward_event_limit: int = Field(default=1_000_000, ge=1, le=100_000_000)

    #: ts2 learning-history lifecycle (accountable-learning contract, section 9). The supported window W: an event for a
    #: decision older than W (+ skew) is refused ``outside_history_window`` and ts2 history older than that is compacted
    #: under a committed watermark - its contribution stays in the arm state, its identities go. W must cover the
    #: gateway's feedback-envelope validity + the reward retry and queue horizon + the clock-skew allowance; the service
    #: REFUSES to start below that floor (``history_window_floor_s``) rather than silently shorten accepted feedback.
    bandit_history_window_s: int = Field(default=7200, ge=60, le=30 * 86_400)
    #: The clock-skew allowance between gateway and learner clocks (also how far in the future a decision may be dated).
    bandit_history_skew_s: int = Field(default=300, ge=0, le=86_400)
    #: The gateway's decision-envelope validity this learner assumes (pointsman.bandit.decision-memory-ttl-min x 60).
    bandit_history_envelope_ttl_s: int = Field(default=900, ge=60, le=30 * 86_400)
    #: The longest a gateway may hold a reward before its last delivery attempt (bounded queue x bounded retries).
    bandit_history_retry_horizon_s: int = Field(default=1800, ge=0, le=86_400)
    #: The retained ts2 event budget. Steady state is about arrival rate x W; when decisions still inside W fill it,
    #: learning is refused ``history_full_within_window`` (never resolved by deleting identities).
    bandit_history_max_events: int = Field(default=1_000_000, ge=1, le=100_000_000)
    #: How often background maintenance compacts, and the most event rows one compaction pass removes under the lock.
    bandit_history_maintenance_s: float = Field(default=60.0, gt=0.0, le=3600.0)
    bandit_history_batch: int = Field(default=5000, ge=1, le=1_000_000)

    #: R4 non-stationarity: the per-observation discount on every arm's posterior.
    bandit_decay_gamma: float = Field(default=0.999, gt=0.0, le=1.0)
    #: The ceiling on alpha+beta per arm after discounting.
    #: Above 2: the cap bounds alpha+beta and the prior alone is 2, so a cap at or below 2 would learn nothing, silently.
    bandit_posterior_cap: float = Field(default=1000.0, gt=2.0)
    #: Page-Hinkley change-point detection and its two parameters.
    #: ON by default since 15 Oct 2026: in the drift replays it cut the exit from a degraded arm to near-immediate and
    #: failed calls 4-6x further, with ~0 false resets on stationary data (adaptive-q1 cpcontrol).
    bandit_changepoint_enabled: bool = True
    bandit_changepoint_delta: float = Field(default=0.02, ge=0.0)
    bandit_changepoint_lambda: float = Field(default=5.0, gt=0.0)

    #: R7: how many live observations an offline prior is worth when /policy/seed names none.
    #: The shipped ten is ruled at ThompsonRegistry.seed.
    bandit_seed_strength: float = Field(default=10.0, gt=0.0)

    #: Per-tenant overrides of gamma, cap and changepoint as a JSON map - the one map that CAN
    #: be set from the environment, because the learner parses it itself. Parsed and bounded at
    #: construction (see the module docstring); the typed result is ``tenant_settings()``.
    bandit_tenant_config: str = ""

    #: DORMANT: govern only the retired /policy/decide path (LinUCB). They reach the process
    #: and change nothing live.
    linucb_alpha: float = Field(default=0.5, gt=0.0)
    bandit_pending_ttl_secs: float = Field(default=30.0, gt=0.0)
    bandit_pending_sweep_interval_secs: float = Field(default=60.0, gt=0.0, le=3600.0)

    #: Not a knob. Read so the service can refuse more than one worker.
    web_concurrency: int = Field(default=1, ge=1)

    _tenant_settings: dict[str, TenantBanditSettings] = PrivateAttr(default_factory=dict)

    @field_validator("bandit_db_path", mode="before")
    @classmethod
    def _empty_path_is_the_default(cls, value: Any) -> Any:
        # BANDIT_DB_PATH set to an empty string used to survive as BanditStore("") and a
        # broken path; empty means unset.
        if value is None or (isinstance(value, str) and not value.strip()):
            return DEFAULT_DB_PATH
        return value

    @model_validator(mode="after")
    def _parse_tenant_config(self) -> LearnerSettings:
        self._tenant_settings = _parse_tenant_config(self.bandit_tenant_config)
        return self

    @property
    def history_window_floor_s(self) -> int:
        """The smallest W that keeps every supported event deduplicable: envelope validity + retry horizon + skew."""
        return self.bandit_history_envelope_ttl_s + self.bandit_history_retry_horizon_s + self.bandit_history_skew_s

    def tenant_settings(self) -> dict[str, TenantBanditSettings]:
        """The typed per-tenant overrides, validated at construction."""
        return dict(self._tenant_settings)

    def tenant_overrides(self) -> dict[str, dict[str, Any]]:
        """The per-tenant map as plain values (only the keys a tenant actually set)."""
        return {tenant: s.model_dump(exclude_none=True) for tenant, s in self._tenant_settings.items()}

    def describe(self) -> str:
        """One line for the startup log, so arrival can be read back from the process."""
        return (
            f"gamma={self.bandit_decay_gamma} cap={self.bandit_posterior_cap} "
            f"changepoint={'on' if self.bandit_changepoint_enabled else 'off'} "
            f"delta={self.bandit_changepoint_delta} lambda={self.bandit_changepoint_lambda} "
            f"seed_strength={self.bandit_seed_strength} tenants={len(self._tenant_settings)} "
            f"db={self.bandit_db_path} history_window={self.bandit_history_window_s}s "
            f"(floor {self.history_window_floor_s}s) history_max_events={self.bandit_history_max_events} "
            f"(dormant: linucb_alpha={self.linucb_alpha} pending_ttl={self.bandit_pending_ttl_secs})"
        )


def _parse_tenant_config(raw: str) -> dict[str, TenantBanditSettings]:
    """Parse BANDIT_TENANT_CONFIG or refuse, naming the tenant and the field that is wrong."""
    if not raw.strip():
        return {}
    try:
        parsed = json.loads(raw)
    except json.JSONDecodeError as e:
        raise ValueError(f"BANDIT_TENANT_CONFIG is not valid JSON: {e.msg} at position {e.pos}") from e
    if not isinstance(parsed, dict):
        raise ValueError("BANDIT_TENANT_CONFIG must be a JSON object mapping tenant to overrides")
    result: dict[str, TenantBanditSettings] = {}
    for tenant, overrides in parsed.items():
        if not isinstance(overrides, dict):
            raise ValueError(
                f"BANDIT_TENANT_CONFIG: tenant {tenant!r}: overrides must be a JSON object")
        try:
            result[str(tenant)] = TenantBanditSettings.model_validate(overrides)
        except ValidationError as e:
            problems = "; ".join(
                f"{'.'.join(str(p) for p in err['loc']) or '(root)'}: {err['msg']}"
                for err in e.errors())
            raise ValueError(f"BANDIT_TENANT_CONFIG: tenant {tenant!r}: {problems}") from e
    return result
