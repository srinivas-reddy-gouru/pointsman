"""The learner's configuration: one typed, validated surface.

Until 2026-09-02 every knob was an ``os.environ`` read scattered across two registries, no
document named any of them, nothing validated them, and one (``BANDIT_LINTS_V``) was read into
a field nothing used. This class is the single place a knob is declared, defaulted, bounded and
described. ``pydantic-settings`` was already a declared dependency; it had simply never been
adopted.

Every default is exactly the literal it replaced. A value outside its range refuses the boot
with the field named, rather than being floored or applied as nonsense.

Two things are deliberately not knobs here: the worker count is read (``WEB_CONCURRENCY``) only
so the service can REFUSE more than one worker (invariant 7), and the LinTS width the live path
samples with is the gateway's ``pointsman.bandit.lints.v``, because the learner publishes LinTS
state and never samples it.
"""

from __future__ import annotations

import json
import logging
from typing import Any

from pydantic import Field, field_validator
from pydantic_settings import BaseSettings, SettingsConfigDict

logger = logging.getLogger(__name__)

DEFAULT_DB_PATH = "bandit_state.db"


class LearnerSettings(BaseSettings):
    """Read from the environment at construction, once per registry; never at import."""

    model_config = SettingsConfigDict(extra="ignore")

    #: Where the SQLite state lives. The compose stack sets it to the mounted volume.
    bandit_db_path: str = DEFAULT_DB_PATH

    #: R4 non-stationarity: the per-observation discount on every arm's posterior.
    bandit_decay_gamma: float = Field(default=0.999, gt=0.0, le=1.0)
    #: The ceiling on alpha+beta per arm after discounting.
    bandit_posterior_cap: float = Field(default=1000.0, gt=0.0)
    #: Page-Hinkley change-point detection and its two parameters.
    bandit_changepoint_enabled: bool = False
    bandit_changepoint_delta: float = Field(default=0.02, ge=0.0)
    bandit_changepoint_lambda: float = Field(default=5.0, gt=0.0)

    #: R7: how many live observations an offline prior is worth when /policy/seed names none.
    #: The shipped ten is ruled at ThompsonRegistry.seed.
    bandit_seed_strength: float = Field(default=10.0, gt=0.0)

    #: Per-tenant overrides of gamma, cap and changepoint as a JSON map - the one map that CAN
    #: be set from the environment, because the learner parses it itself.
    bandit_tenant_config: str = ""

    #: DORMANT: govern only the retired /policy/decide path (LinUCB). They reach the process
    #: and change nothing live.
    linucb_alpha: float = Field(default=0.5, gt=0.0)
    bandit_pending_ttl_secs: float = Field(default=30.0, gt=0.0)

    #: Not a knob. Read so the service can refuse more than one worker.
    web_concurrency: int = Field(default=1, ge=1)

    @field_validator("bandit_db_path", mode="before")
    @classmethod
    def _empty_path_is_the_default(cls, value: Any) -> Any:
        # BANDIT_DB_PATH set to an empty string used to survive as BanditStore("") and a
        # broken path; empty means unset.
        if value is None or (isinstance(value, str) and not value.strip()):
            return DEFAULT_DB_PATH
        return value

    def tenant_overrides(self) -> dict[str, dict[str, Any]]:
        """The parsed per-tenant map; invalid JSON is ignored with a warning, never half-applied."""
        raw = self.bandit_tenant_config
        if not raw.strip():
            return {}
        try:
            parsed = json.loads(raw)
        except json.JSONDecodeError:
            logger.warning("BANDIT_TENANT_CONFIG is not valid JSON - ignoring per-tenant overrides")
            return {}
        return parsed if isinstance(parsed, dict) else {}

    def describe(self) -> str:
        """One line for the startup log, so arrival can be read back from the process."""
        return (
            f"gamma={self.bandit_decay_gamma} cap={self.bandit_posterior_cap} "
            f"changepoint={'on' if self.bandit_changepoint_enabled else 'off'} "
            f"delta={self.bandit_changepoint_delta} lambda={self.bandit_changepoint_lambda} "
            f"seed_strength={self.bandit_seed_strength} tenants={len(self.tenant_overrides())} "
            f"db={self.bandit_db_path} "
            f"(dormant: linucb_alpha={self.linucb_alpha} pending_ttl={self.bandit_pending_ttl_secs})"
        )
