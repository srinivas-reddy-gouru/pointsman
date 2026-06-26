"""SQLite persistence for per-arm Thompson Sampling state (alpha, beta, pulls)."""
from __future__ import annotations

import logging
import sqlite3

logger = logging.getLogger(__name__)


class BanditStore:
    """Thread-safe SQLite store.  Writes are infrequent (one per reward update) so the
    synchronous sqlite3 driver is fine for v0.1; upgrade to aiosqlite when needed."""

    def __init__(self, db_path: str = "bandit_state.db") -> None:
        self._db_path = db_path
        self._init_db()

    def _connect(self) -> sqlite3.Connection:
        return sqlite3.connect(self._db_path, check_same_thread=False)

    def _init_db(self) -> None:
        with self._connect() as conn:
            conn.execute("""
                CREATE TABLE IF NOT EXISTS arm_state (
                    arm_key    TEXT NOT NULL,
                    model      TEXT NOT NULL,
                    alpha      REAL NOT NULL DEFAULT 1.0,
                    beta       REAL NOT NULL DEFAULT 1.0,
                    pulls      INTEGER NOT NULL DEFAULT 0,
                    updated_at TEXT DEFAULT CURRENT_TIMESTAMP,
                    PRIMARY KEY (arm_key, model)
                )
            """)
        logger.info("BanditStore initialised at %s", self._db_path)

    def load_all(self) -> dict[str, dict[str, tuple[float, float, int]]]:
        """Returns {arm_key: {model: (alpha, beta, pulls)}}."""
        result: dict[str, dict[str, tuple[float, float, int]]] = {}
        with self._connect() as conn:
            for arm_key, model, alpha, beta, pulls in conn.execute(
                "SELECT arm_key, model, alpha, beta, pulls FROM arm_state ORDER BY arm_key, model"
            ):
                result.setdefault(arm_key, {})[model] = (alpha, beta, int(pulls))
        return result

    def save_arm(
        self, arm_key: str, model: str, alpha: float, beta: float, pulls: int
    ) -> None:
        with self._connect() as conn:
            conn.execute(
                """INSERT OR REPLACE INTO arm_state
                       (arm_key, model, alpha, beta, pulls, updated_at)
                   VALUES (?, ?, ?, ?, ?, CURRENT_TIMESTAMP)""",
                (arm_key, model, alpha, beta, pulls),
            )
