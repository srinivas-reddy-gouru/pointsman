"""SQLite persistence for bandit state.

Thompson Sampling: stores scalar alpha, beta, pulls per arm (``arm_state``).
LinTS:            stores A matrix (d x d) and b vector (d) as JSON per arm (``lints_state``).
LinUCB:           same shape, for the dormant /policy/decide path (``linucb_state``).
schema_meta:      key/value schema bookkeeping.

``_init_db`` creates all four tables; they coexist so a rollback to Thompson is possible
without data loss. (Until 2026-09-03 this header said two tables; the count is four.)
"""
from __future__ import annotations

import contextlib
import json
import logging
import sqlite3

import numpy as np
from numpy.typing import NDArray

logger = logging.getLogger(__name__)


class BanditStore:
    """Thread-safe SQLite store.  Writes are infrequent - one or two per reward update
    (``save_arm`` always; ``save_lints_arm`` too when the reward carries log_prompt_length,
    see ``ThompsonRegistry.update``) and one ``save_arm`` per arm on a seed - so the
    synchronous sqlite3 driver is fine for v0.1; upgrade to aiosqlite when needed."""

    def __init__(self, db_path: str = "bandit_state.db") -> None:
        self._db_path = db_path
        self._init_db()

    def _connect(self) -> sqlite3.Connection:
        return sqlite3.connect(self._db_path, check_same_thread=False)

    def _init_db(self) -> None:
        with self._connect() as conn:
            # WAL mode allows concurrent reads alongside the single writer, preventing
            # "database is locked" errors when reward writes overlap with decide reads.
            conn.execute("PRAGMA journal_mode=WAL")
            conn.execute("""
                CREATE TABLE IF NOT EXISTS arm_state (
                    arm_key       TEXT NOT NULL,
                    model         TEXT NOT NULL,
                    alpha         REAL NOT NULL DEFAULT 1.0,
                    beta          REAL NOT NULL DEFAULT 1.0,
                    pulls         INTEGER NOT NULL DEFAULT 0,
                    uniform_pulls INTEGER NOT NULL DEFAULT 0,
                    updated_at    TEXT DEFAULT CURRENT_TIMESTAMP,
                    PRIMARY KEY (arm_key, model)
                )
            """)
            # Additive column for DBs created before WP3 1c (sqlite has no IF NOT EXISTS here;
            # the ALTER failing means the column is already there).
            with contextlib.suppress(sqlite3.OperationalError):
                conn.execute("ALTER TABLE arm_state ADD COLUMN uniform_pulls INTEGER NOT NULL DEFAULT 0")
            # R7 warm start: how much of this arm's alpha+beta came from an OFFLINE prior rather
            # than from live traffic. Same additive shape as uniform_pulls above, and the same
            # reason: the posterior update does not depend on it, but the ability to say later
            # "this belief is N observations of a bake-off and M of your traffic" does, and a
            # belief you cannot decompose is a belief an operator cannot argue with.
            with contextlib.suppress(sqlite3.OperationalError):
                conn.execute("ALTER TABLE arm_state ADD COLUMN seeded_pulls REAL NOT NULL DEFAULT 0")
            conn.execute("""
                CREATE TABLE IF NOT EXISTS lints_state (
                    arm_key    TEXT NOT NULL,
                    model      TEXT NOT NULL,
                    d          INTEGER NOT NULL,
                    a_matrix   TEXT NOT NULL,
                    b_vector   TEXT NOT NULL,
                    updated_at TEXT DEFAULT CURRENT_TIMESTAMP,
                    PRIMARY KEY (arm_key, model)
                )
            """)
            conn.execute("""
                CREATE TABLE IF NOT EXISTS schema_meta (
                    key   TEXT PRIMARY KEY,
                    value TEXT NOT NULL
                )
            """)
            conn.execute("""
                CREATE TABLE IF NOT EXISTS linucb_state (
                    arm_key    TEXT NOT NULL,
                    model      TEXT NOT NULL,
                    d          INTEGER NOT NULL,
                    a_matrix   TEXT NOT NULL,
                    b_vector   TEXT NOT NULL,
                    updated_at TEXT DEFAULT CURRENT_TIMESTAMP,
                    PRIMARY KEY (arm_key, model)
                )
            """)
        logger.info("BanditStore initialised at %s", self._db_path)

    # ── Thompson Sampling persistence ─────────────────────────────────────────

    def load_all(self) -> dict[str, dict[str, tuple[float, float, int, int, float]]]:
        """Returns {arm_key: {model: (alpha, beta, pulls, uniform_pulls, seeded_pulls)}}."""
        result: dict[str, dict[str, tuple[float, float, int, int, float]]] = {}
        with self._connect() as conn:
            for arm_key, model, alpha, beta, pulls, uniform_pulls, seeded_pulls in conn.execute(
                "SELECT arm_key, model, alpha, beta, pulls, uniform_pulls, seeded_pulls"
                " FROM arm_state ORDER BY arm_key, model"
            ):
                result.setdefault(arm_key, {})[model] = (
                    alpha, beta, int(pulls), int(uniform_pulls), float(seeded_pulls))
        return result

    def get_meta(self, key: str) -> str | None:
        with self._connect() as conn:
            row = conn.execute("SELECT value FROM schema_meta WHERE key = ?", (key,)).fetchone()
            return row[0] if row else None

    def set_meta(self, key: str, value: str) -> None:
        with self._connect() as conn:
            conn.execute(
                "INSERT OR REPLACE INTO schema_meta (key, value) VALUES (?, ?)", (key, value)
            )

    def save_lints_arm(
        self, arm_key: str, model: str,
        A: NDArray[np.float64], b: NDArray[np.float64],  # noqa: N803 — math notation
    ) -> None:
        with self._connect() as conn:
            conn.execute(
                """INSERT OR REPLACE INTO lints_state
                       (arm_key, model, d, a_matrix, b_vector, updated_at)
                   VALUES (?, ?, ?, ?, ?, CURRENT_TIMESTAMP)""",
                (arm_key, model, A.shape[0], json.dumps(A.tolist()), json.dumps(b.tolist())),
            )

    def load_lints_all(self) -> dict[str, dict[str, tuple[NDArray[np.float64], NDArray[np.float64]]]]:
        """Returns {arm_key: {model: (A, b)}} for the LinTS state (R5)."""
        result: dict[str, dict[str, tuple[NDArray[np.float64], NDArray[np.float64]]]] = {}
        with self._connect() as conn:
            for arm_key, model, a_json, b_json in conn.execute(
                "SELECT arm_key, model, a_matrix, b_vector FROM lints_state ORDER BY arm_key, model"
            ):
                result.setdefault(arm_key, {})[model] = (
                    np.array(json.loads(a_json)), np.array(json.loads(b_json)))
        return result

    def clear_linucb(self) -> None:
        """R1.4 feature-schema reset: discard LinUCB state only (Thompson arm_state untouched)."""
        with self._connect() as conn:
            conn.execute("DELETE FROM linucb_state")

    def save_arm(
        self, arm_key: str, model: str, alpha: float, beta: float, pulls: int,
        uniform_pulls: int = 0, seeded_pulls: float = 0.0,
    ) -> None:
        with self._connect() as conn:
            conn.execute(
                """INSERT OR REPLACE INTO arm_state
                       (arm_key, model, alpha, beta, pulls, uniform_pulls, seeded_pulls, updated_at)
                   VALUES (?, ?, ?, ?, ?, ?, ?, CURRENT_TIMESTAMP)""",
                (arm_key, model, alpha, beta, pulls, uniform_pulls, seeded_pulls),
            )

    # ── LinUCB persistence ────────────────────────────────────────────────────

    def load_linucb_all(
        self,
    ) -> dict[str, dict[str, tuple[NDArray[np.float64], NDArray[np.float64]]]]:
        """Returns {arm_key: {model: (A_matrix, b_vector)}}."""
        result: dict[
            str, dict[str, tuple[NDArray[np.float64], NDArray[np.float64]]]
        ] = {}
        with self._connect() as conn:
            for arm_key, model, a_json, b_json in conn.execute(
                "SELECT arm_key, model, a_matrix, b_vector FROM linucb_state "
                "ORDER BY arm_key, model"
            ):
                A = np.array(json.loads(a_json), dtype=np.float64)
                b = np.array(json.loads(b_json), dtype=np.float64)
                result.setdefault(arm_key, {})[model] = (A, b)
        return result

    def save_linucb_arm(
        self,
        arm_key: str,
        model: str,
        A: NDArray[np.float64],
        b: NDArray[np.float64],
    ) -> None:
        with self._connect() as conn:
            conn.execute(
                """INSERT OR REPLACE INTO linucb_state
                       (arm_key, model, d, a_matrix, b_vector, updated_at)
                   VALUES (?, ?, ?, ?, ?, CURRENT_TIMESTAMP)""",
                (
                    arm_key,
                    model,
                    len(b),
                    json.dumps(A.tolist()),
                    json.dumps(b.tolist()),
                ),
            )
