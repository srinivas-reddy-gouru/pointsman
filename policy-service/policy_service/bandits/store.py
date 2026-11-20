"""SQLite persistence for bandit state.

Thompson Sampling: stores scalar alpha, beta, pulls per arm (``arm_state``).
LinTS:            stores A matrix (d x d) and b vector (d) as JSON per arm (``lints_state``).
LinUCB:           same shape, for the dormant /policy/decide path (``linucb_state``).
reward_events:    every reward EVENT the registry applied, keyed by its identity
                  (decision_id, signal_kind, revision), with the payload hash and the
                  sufficient-statistic delta it contributed - the idempotency ledger (R6).
schema_meta:      key/value schema bookkeeping, including the persisted version counter.

``_init_db`` creates all five tables; they coexist so a rollback to Thompson is possible
without data loss.

ONE TRANSACTION. Until the September 2026 review (F04) every writer opened its own connection,
so a reward that touched Thompson and LinTS was two transactions and a failure between them
left the two disagreeing on disk, with memory already ahead of both. ``transaction()`` yields
one connection under ``BEGIN IMMEDIATE``; every writer takes an optional ``conn`` and, given
one, executes on it without committing. The registry commits the event row, both algorithms'
state and the version counter together, and only then mutates memory.
"""
from __future__ import annotations

import contextlib
import json
import logging
import os
import sqlite3
from collections.abc import Iterator
from dataclasses import dataclass
from typing import Any

import numpy as np
from numpy.typing import NDArray

logger = logging.getLogger(__name__)

VERSION_META_KEY = "registry_version"


class EventCapacityError(RuntimeError):
    """The durable learning-history budget is full; do not evict deduplication identities.

    ``reason`` is ``history_full_ts1`` for the legacy ledger (ts1 rows carry no decision time, so they can never be
    fenced and are never compacted) or ``history_full_within_window`` when the ts2 history is full of decisions still
    inside the supported window - maintenance cannot free space without forgetting identities a retry may still
    present, so learning is refused, never resolved by deleting them."""

    def __init__(self, message: str, reason: str = "history_full_ts1") -> None:
        super().__init__(message)
        self.reason = reason


class StoreUnreadableError(RuntimeError):
    """The store file exists but SQLite cannot read it whole (v1 qualification gate 4, Q04.20).

    Raised before anything is written to the file, so the damaged copy is left exactly as found: it is the operator's
    only source to recover from. Starting anyway would publish learned state nobody learned - empty tables created over
    garbage, or the readable half of a truncated file - and every gateway would adopt it on its next poll.
    """

    def __init__(self, path: str, detail: str) -> None:
        super().__init__(
            f"LEARNER STORE UNREADABLE: {path} is not a whole SQLite database ({detail}). Refusing to start rather "
            "than publish empty or partial learned state; the file has not been modified. Restore the volume from a "
            "backup, or move the file aside to start deliberately from priors (every gateway will then adopt them).")


@dataclass(frozen=True)
class RewardEventRow:
    """One applied (or superseded) reward event, as the ledger recorded it."""

    decision_id: str
    signal_kind: str
    revision: int
    payload_hash: str
    arm_key: str
    model: str
    delta_alpha: float
    delta_beta: float
    delta_pulls: int
    delta_uniform: int
    lints_x: list[float] | None
    lints_reward: float | None
    ack_version: int
    applied: bool
    #: ts2 (17 Oct 2026): the original acknowledgement, stated rather than inferred. A rating that corrects an observation
    #: was applied without adding a pull, so delta_pulls cannot say so; None for every row written before this column.
    ack_flag: bool | None = None
    #: The original acknowledgement's typed reason (ignored_zero_influence, stale_revision_not_applied, pending, ...), so
    #: a retry receives the original receipt verbatim, reason included. None for rows written before this column.
    ack_reason: str | None = None
    #: ts2 only: the decision's time (gateway-minted), on which the history watermark fences; None for ts1 rows
    decision_at_ms: int | None = None

    @property
    def ack_applied(self) -> bool:
        """Whether the original event was applied, independent of later supersession.

        The immutable delta records one pull for every applied event, including a
        zero-weight event, and zero for an older revision first received too late.
        `applied` instead marks the currently active contribution and is cleared
        on supersession. Existing ledgers already preserve this distinction, so
        returning the original acknowledgment requires no migration or reseeding.
        """
        if self.ack_flag is not None:
            return self.ack_flag
        return self.delta_pulls > 0


class BanditStore:
    """Thread-safe SQLite store.  Writes are infrequent - one transaction per reward update
    and one per seed - so the synchronous sqlite3 driver is fine for v0.1; upgrade to aiosqlite
    when needed. The endpoints that call this run in FastAPI's threadpool (F09), never on the
    event loop."""

    def __init__(self, db_path: str = "bandit_state.db", timeout_secs: float = 5.0) -> None:
        if not 0 < timeout_secs <= 300:
            raise ValueError("BANDIT_DB_TIMEOUT_SECS must be in (0, 300]")
        self._timeout_secs = timeout_secs
        self._db_path = db_path
        self.reward_event_limit = 1_000_000
        #: ts2 (Phase 4): the retained-history budget for ts2 event rows, kept bounded by compaction under the watermark
        self.ts2_history_limit = 1_000_000
        self._verify_readable()
        self._init_db()

    def _verify_readable(self) -> None:
        """Refuse an existing file SQLite cannot read whole, BEFORE ``_init_db`` writes to it (Q04.20).

        A missing or empty file passes: that is a fresh store, and the learner announces it as empty. ``quick_check``
        reads every page once, so a truncated file whose schema page survived is caught here rather than serving
        whatever its readable half holds; its cost is linear in the file and paid once per process start.

        The connection only reads. A read-only URI is deliberately not used: a healthy WAL-mode store whose ``-shm``
        sidecar is absent cannot always be opened read-only, and that would refuse a good store.
        """
        if self._db_path == ":memory:" or not os.path.exists(self._db_path) or os.path.getsize(self._db_path) == 0:
            return
        conn = sqlite3.connect(self._db_path, timeout=self._timeout_secs)
        try:
            if conn.execute("SELECT count(*) FROM sqlite_master").fetchone()[0] == 0:
                return
            problems = [row[0] for row in conn.execute("PRAGMA quick_check")]
            if problems != ["ok"]:
                raise StoreUnreadableError(self._db_path, "quick_check: " + "; ".join(problems[:3]))
        except sqlite3.DatabaseError as exc:
            raise StoreUnreadableError(self._db_path, str(exc)) from exc
        finally:
            conn.close()

    def _connect(self) -> sqlite3.Connection:
        return sqlite3.connect(self._db_path, check_same_thread=False, timeout=self._timeout_secs)

    @contextlib.contextmanager
    def transaction(self) -> Iterator[sqlite3.Connection]:
        """One connection, one ``BEGIN IMMEDIATE`` ... ``COMMIT``; any exception rolls back."""
        conn = sqlite3.connect(self._db_path, check_same_thread=False, timeout=self._timeout_secs,
                               isolation_level=None)
        try:
            conn.execute("BEGIN IMMEDIATE")
            try:
                yield conn
            except BaseException:
                conn.execute("ROLLBACK")
                raise
            conn.execute("COMMIT")
        finally:
            conn.close()

    def _init_db(self) -> None:
        with self._connect() as conn:
            # WAL mode allows concurrent reads alongside the single writer, preventing
            # "database is locked" errors when reward writes overlap with decide reads.
            conn.execute("PRAGMA journal_mode=WAL")
            conn.execute("""
                CREATE TABLE IF NOT EXISTS arm_state (
                    arm_key                TEXT NOT NULL,
                    model                  TEXT NOT NULL,
                    alpha                  REAL NOT NULL DEFAULT 1.0,
                    beta                   REAL NOT NULL DEFAULT 1.0,
                    pulls                  INTEGER NOT NULL DEFAULT 0,
                    uniform_pulls          INTEGER NOT NULL DEFAULT 0,
                    original_seed_strength REAL NOT NULL DEFAULT 0,
                    updated_at             TEXT DEFAULT CURRENT_TIMESTAMP,
                    PRIMARY KEY (arm_key, model)
                )
            """)
            # Additive column for DBs created before WP3 1c (sqlite has no IF NOT EXISTS here;
            # the ALTER failing means the column is already there).
            with contextlib.suppress(sqlite3.OperationalError):
                conn.execute("ALTER TABLE arm_state ADD COLUMN uniform_pulls INTEGER NOT NULL DEFAULT 0")
            # R7 warm start, renamed by R8 (September 2026 review, F11): the strength an arm was
            # seeded with ORIGINALLY. A file from before the rename carries ``seeded_pulls``; one
            # from before R7 carries neither. Same additive posture as uniform_pulls above.
            columns = {row[1] for row in conn.execute("PRAGMA table_info(arm_state)")}
            if "seeded_pulls" in columns and "original_seed_strength" not in columns:
                conn.execute("ALTER TABLE arm_state RENAME COLUMN seeded_pulls TO original_seed_strength")
            elif "original_seed_strength" not in columns:
                conn.execute("ALTER TABLE arm_state ADD COLUMN original_seed_strength REAL NOT NULL DEFAULT 0")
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
            # R6: the event ledger. The identity is the primary key; the delta columns are what
            # a later revision subtracts; ack_version is what a duplicate is answered with.
            conn.execute("""
                CREATE TABLE IF NOT EXISTS reward_events (
                    decision_id   TEXT NOT NULL,
                    signal_kind   TEXT NOT NULL,
                    revision      INTEGER NOT NULL,
                    payload_hash  TEXT NOT NULL,
                    arm_key       TEXT NOT NULL,
                    model         TEXT NOT NULL,
                    delta_alpha   REAL NOT NULL DEFAULT 0,
                    delta_beta    REAL NOT NULL DEFAULT 0,
                    delta_pulls   INTEGER NOT NULL DEFAULT 0,
                    delta_uniform INTEGER NOT NULL DEFAULT 0,
                    lints_x       TEXT,
                    lints_reward  REAL,
                    ack_version   INTEGER NOT NULL,
                    applied       INTEGER NOT NULL DEFAULT 1,
                    applied_at    TEXT DEFAULT CURRENT_TIMESTAMP,
                    PRIMARY KEY (decision_id, signal_kind, revision)
                )
            """)
            conn.execute("""
                CREATE TABLE IF NOT EXISTS lints_decision_state (
                    decision_id TEXT NOT NULL, arm_key TEXT NOT NULL, model TEXT NOT NULL,
                    x TEXT NOT NULL, reward REAL NOT NULL,
                    PRIMARY KEY (decision_id, arm_key, model)
                )
            """)
            conn.execute("""
                CREATE TABLE IF NOT EXISTS arm_evidence_mass (
                    arm_key TEXT NOT NULL, model TEXT NOT NULL,
                    log_scale REAL NOT NULL, epoch INTEGER NOT NULL,
                    PRIMARY KEY (arm_key, model)
                )
            """)
            with contextlib.suppress(sqlite3.OperationalError):
                conn.execute("ALTER TABLE reward_events ADD COLUMN ack_applied_flag INTEGER")
            with contextlib.suppress(sqlite3.OperationalError):
                conn.execute("ALTER TABLE reward_events ADD COLUMN ack_reason TEXT")
            # Phase 4 (history lifecycle): a ts2 row's decision time, the key compaction fences on. NULL for every ts1 row,
            # which therefore is never compacted (its identity has no time to fence) and stays under the legacy cap.
            with contextlib.suppress(sqlite3.OperationalError):
                conn.execute("ALTER TABLE reward_events ADD COLUMN decision_at_ms INTEGER")
            conn.execute("CREATE INDEX IF NOT EXISTS reward_events_decision_at ON reward_events(decision_at_ms) "
                         "WHERE decision_at_ms IS NOT NULL")
            # ts2 (accountable-learning contract, 17 Oct 2026): one row per OBSERVATION (decision, attempted arm), with
            # its immutable context, its fixed uniform draw and the mass it was applied with, so a late rating can
            # replace exactly its surviving contribution. Additive: an older learner never reads these tables.
            conn.execute("""
                CREATE TABLE IF NOT EXISTS ts2_observations (
                    decision_id    TEXT NOT NULL,
                    arm            TEXT NOT NULL,
                    arm_key        TEXT NOT NULL,
                    kind           TEXT NOT NULL,
                    u              REAL NOT NULL,
                    base_target    REAL,
                    context        TEXT,
                    target         REAL,
                    b              REAL,
                    scale_at_apply REAL,
                    mass_at_apply  REAL,
                    epoch_at_apply INTEGER,
                    decision_at_ms INTEGER,
                    feedback_revision INTEGER NOT NULL DEFAULT -1,
                    rated          INTEGER NOT NULL DEFAULT 0,
                    applied        INTEGER NOT NULL DEFAULT 0,
                    lints_x        TEXT,
                    PRIMARY KEY (decision_id, arm)
                )
            """)
            conn.execute("CREATE INDEX IF NOT EXISTS ts2_observations_time ON ts2_observations (decision_at_ms)")
            conn.execute("""
                CREATE TABLE IF NOT EXISTS ts2_pending_feedback (
                    decision_id    TEXT PRIMARY KEY,
                    revision       INTEGER NOT NULL,
                    quality        REAL,
                    retract        INTEGER NOT NULL DEFAULT 0,
                    decision_at_ms INTEGER
                )
            """)
            conn.execute("""
                CREATE TABLE IF NOT EXISTS ts2_arm_counts (
                    arm_key TEXT NOT NULL, model TEXT NOT NULL, rated INTEGER NOT NULL DEFAULT 0,
                    PRIMARY KEY (arm_key, model)
                )
            """)
            conn.execute("""
                CREATE TABLE IF NOT EXISTS detector_state (
                    arm_key TEXT NOT NULL, model TEXT NOT NULL, state TEXT NOT NULL,
                    PRIMARY KEY (arm_key, model)
                )
            """)
            conn.execute("""
                CREATE TABLE IF NOT EXISTS reward_evidence_mass (
                    decision_id TEXT NOT NULL, signal_kind TEXT NOT NULL, revision INTEGER NOT NULL,
                    log_scale REAL NOT NULL, multiplier REAL NOT NULL, epoch INTEGER NOT NULL,
                    PRIMARY KEY (decision_id, signal_kind, revision)
                )
            """)
        logger.info("BanditStore initialised at %s", self._db_path)

    # ── Thompson Sampling persistence ─────────────────────────────────────────

    def load_all(self) -> dict[str, dict[str, tuple[float, float, int, int, float]]]:
        """Returns {arm_key: {model: (alpha, beta, pulls, uniform_pulls, original_seed_strength)}}."""
        result: dict[str, dict[str, tuple[float, float, int, int, float]]] = {}
        with self._connect() as conn:
            for arm_key, model, alpha, beta, pulls, uniform_pulls, seed_strength in conn.execute(
                "SELECT arm_key, model, alpha, beta, pulls, uniform_pulls, original_seed_strength"
                " FROM arm_state ORDER BY arm_key, model"
            ):
                result.setdefault(arm_key, {})[model] = (
                    alpha, beta, int(pulls), int(uniform_pulls), float(seed_strength))
        return result

    def get_meta(self, key: str) -> str | None:
        with self._connect() as conn:
            row = conn.execute("SELECT value FROM schema_meta WHERE key = ?", (key,)).fetchone()
            return row[0] if row else None

    def set_meta(self, key: str, value: str, conn: sqlite3.Connection | None = None) -> None:
        if conn is not None:
            conn.execute("INSERT OR REPLACE INTO schema_meta (key, value) VALUES (?, ?)", (key, value))
            return
        with self._connect() as own:
            own.execute("INSERT OR REPLACE INTO schema_meta (key, value) VALUES (?, ?)", (key, value))

    def save_lints_arm(
        self, arm_key: str, model: str,
        A: NDArray[np.float64], b: NDArray[np.float64],  # noqa: N803 — math notation
        conn: sqlite3.Connection | None = None,
    ) -> None:
        sql = """INSERT OR REPLACE INTO lints_state
                     (arm_key, model, d, a_matrix, b_vector, updated_at)
                 VALUES (?, ?, ?, ?, ?, CURRENT_TIMESTAMP)"""
        params = (arm_key, model, A.shape[0], json.dumps(A.tolist()), json.dumps(b.tolist()))
        if conn is not None:
            conn.execute(sql, params)
            return
        with self._connect() as own:
            own.execute(sql, params)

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
        uniform_pulls: int = 0, original_seed_strength: float = 0.0,
        conn: sqlite3.Connection | None = None,
    ) -> None:
        sql = """INSERT OR REPLACE INTO arm_state
                     (arm_key, model, alpha, beta, pulls, uniform_pulls, original_seed_strength, updated_at)
                 VALUES (?, ?, ?, ?, ?, ?, ?, CURRENT_TIMESTAMP)"""
        params = (arm_key, model, alpha, beta, pulls, uniform_pulls, original_seed_strength)
        if conn is not None:
            conn.execute(sql, params)
            return
        with self._connect() as own:
            own.execute(sql, params)

    # ── The reward-event ledger (R6) ──────────────────────────────────────────

    @staticmethod
    def _row(row: tuple[Any, ...]) -> RewardEventRow:
        (decision_id, signal_kind, revision, payload_hash, arm_key, model, d_alpha, d_beta,
         d_pulls, d_uniform, lints_x, lints_reward, ack_version, applied, ack_flag, ack_reason, decision_at) = row
        return RewardEventRow(
            str(decision_id), str(signal_kind), int(revision), str(payload_hash),
            str(arm_key), str(model), float(d_alpha), float(d_beta),
            int(d_pulls), int(d_uniform),
            None if lints_x is None else [float(v) for v in json.loads(str(lints_x))],
            None if lints_reward is None else float(lints_reward),
            int(ack_version), bool(applied), None if ack_flag is None else bool(ack_flag),
            None if ack_reason is None else str(ack_reason), None if decision_at is None else int(decision_at))

    _EVENT_COLUMNS = ("decision_id, signal_kind, revision, payload_hash, arm_key, model, "
                      "delta_alpha, delta_beta, delta_pulls, delta_uniform, lints_x, "
                      "lints_reward, ack_version, applied, ack_applied_flag, ack_reason, decision_at_ms")

    def find_event(self, decision_id: str, signal_kind: str, revision: int,
                   conn: sqlite3.Connection) -> RewardEventRow | None:
        row = conn.execute(
            f"SELECT {self._EVENT_COLUMNS} FROM reward_events"
            " WHERE decision_id = ? AND signal_kind = ? AND revision = ?",
            (decision_id, signal_kind, revision)).fetchone()
        return None if row is None else self._row(row)

    def latest_applied_event(self, decision_id: str, signal_kind: str,
                             conn: sqlite3.Connection) -> RewardEventRow | None:
        """The revision of this (decision, signal) whose contribution is currently in the state."""
        row = conn.execute(
            f"SELECT {self._EVENT_COLUMNS} FROM reward_events"
            " WHERE decision_id = ? AND signal_kind = ? AND applied = 1"
            " ORDER BY revision DESC LIMIT 1",
            (decision_id, signal_kind)).fetchone()
        return None if row is None else self._row(row)

    def _count(self, key: str, conn: sqlite3.Connection, fallback_sql: str) -> int:
        row = conn.execute("SELECT value FROM schema_meta WHERE key=?", (key,)).fetchone()
        return int(row[0]) if row is not None else int(conn.execute(fallback_sql).fetchone()[0])

    def history_counts(self, conn: sqlite3.Connection) -> tuple[int, int]:
        """(all retained event rows, ts2 event rows) - maintained in the same transaction as every insert and delete."""
        total = self._count("reward_event_count", conn, "SELECT COUNT(*) FROM reward_events")
        ts2 = self._count("ts2_event_count", conn,
                          "SELECT COUNT(*) FROM reward_events WHERE decision_at_ms IS NOT NULL")
        return total, ts2

    def insert_event(self, event: RewardEventRow, conn: sqlite3.Connection) -> None:
        total, ts2_rows = self.history_counts(conn)
        if event.decision_at_ms is not None:
            if ts2_rows >= self.ts2_history_limit:
                raise EventCapacityError(
                    f"history_full_within_window: {ts2_rows} ts2 events retained inside the supported window reach the "
                    f"budget ({self.ts2_history_limit}); maintenance cannot free space without forgetting identities "
                    "a retry may still present. Raise BANDIT_HISTORY_MAX_EVENTS or reduce the arrival rate; see the "
                    "history runbook", reason="history_full_within_window")
            self.set_meta("ts2_event_count", str(ts2_rows + 1), conn=conn)
        elif total - ts2_rows >= self.reward_event_limit:
            raise EventCapacityError("Learning history is full; preserve the database and raise its event budget "
                                     "or rotate it under an explicit replay/deduplication plan",
                                     reason="history_full_ts1")
        self.set_meta("reward_event_count", str(total + 1), conn=conn)
        conn.execute(
            f"INSERT INTO reward_events ({self._EVENT_COLUMNS}, applied_at)"
            " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CURRENT_TIMESTAMP)",
            (event.decision_id, event.signal_kind, event.revision, event.payload_hash,
             event.arm_key, event.model, event.delta_alpha, event.delta_beta, event.delta_pulls,
             event.delta_uniform, None if event.lints_x is None else json.dumps(event.lints_x),
             event.lints_reward, event.ack_version, 1 if event.applied else 0,
             None if event.ack_flag is None else (1 if event.ack_flag else 0), event.ack_reason,
             event.decision_at_ms))

    # ── Phase 4: the ts2 history watermark and its compaction ────────────────────────────────────────

    WATERMARK_META_KEY = "ts2_history_watermark_ms"

    def history_watermark(self, conn: sqlite3.Connection) -> int:
        """Every ts2 decision older than this has been compacted: its identities are gone, its contribution lives on in
        the arm state (the checkpoint). Events for such a decision are refused, never re-applied."""
        row = conn.execute("SELECT value FROM schema_meta WHERE key=?", (self.WATERMARK_META_KEY,)).fetchone()
        return int(row[0]) if row is not None else 0

    def compact_ts2(self, target: int, batch: int, conn: sqlite3.Connection) -> tuple[int, int]:
        """Advance the watermark toward ``target`` and delete every ts2 row below it, IN THIS TRANSACTION: the fence is
        committed with the deletion or not at all, so no identity is ever gone while its decision is still accepted.

        Bounded: one pass moves the fence at most past ``batch`` event rows (rows sharing one decision millisecond go
        together). Returns (watermark after, event rows deleted)."""
        current = self.history_watermark(conn)
        if target <= current:
            return current, 0
        first = conn.execute("SELECT MIN(decision_at_ms) FROM reward_events WHERE decision_at_ms IS NOT NULL "
                             "AND decision_at_ms >= ? AND decision_at_ms < ?", (current, target)).fetchone()[0]
        if first is None:
            new = target   # nothing between the fence and the target: the fence moves all the way
        else:
            row = conn.execute("SELECT decision_at_ms FROM reward_events WHERE decision_at_ms IS NOT NULL "
                               "AND decision_at_ms >= ? AND decision_at_ms < ? ORDER BY decision_at_ms "
                               "LIMIT 1 OFFSET ?", (current, target, max(batch, 1))).fetchone()
            new = target if row is None else int(row[0])
            if new <= int(first):
                # the whole batch shares one decision millisecond: take that millisecond's rows together - the fence
                # must move, and splitting one millisecond would leave half a decision's identities behind it
                new = int(first) + 1
            new = min(new, target)
        self.set_meta(self.WATERMARK_META_KEY, str(new), conn=conn)
        deleted = conn.execute("DELETE FROM reward_events WHERE decision_at_ms IS NOT NULL AND decision_at_ms < ?",
                               (new,)).rowcount
        conn.execute("DELETE FROM ts2_observations WHERE decision_at_ms < ?", (new,))
        conn.execute("DELETE FROM ts2_pending_feedback WHERE decision_at_ms IS NOT NULL AND decision_at_ms < ?", (new,))
        if deleted:
            total, ts2_rows = self.history_counts(conn)
            self.set_meta("reward_event_count", str(total - deleted), conn=conn)
            self.set_meta("ts2_event_count", str(ts2_rows - deleted), conn=conn)
        return new, int(deleted)

    def read_history(self) -> tuple[int, int, int]:
        """(retained events, ts2 events, watermark) from ONE read snapshot - no write lock, so publishing never queues
        behind a reward transaction or a compaction pass."""
        conn = sqlite3.connect(self._db_path, check_same_thread=False, timeout=self._timeout_secs, isolation_level=None)
        try:
            conn.execute("BEGIN")
            total, ts2_rows = self.history_counts(conn)
            watermark = self.history_watermark(conn)
            conn.execute("COMMIT")
            return total, ts2_rows, watermark
        finally:
            conn.close()

    def storage_bytes(self) -> dict[str, int]:
        """The store's files as they stand: database, WAL, shared memory (bounded by compaction: freed pages are reused)."""
        out: dict[str, int] = {}
        for suffix, name in (("", "db"), ("-wal", "wal"), ("-shm", "shm")):
            path = self._db_path + suffix
            out[name] = os.path.getsize(path) if self._db_path != ":memory:" and os.path.exists(path) else 0
        return out

    def evidence_mass(self, key: str, arm: str, conn: sqlite3.Connection) -> tuple[float, int]:
        row = conn.execute("SELECT log_scale, epoch FROM arm_evidence_mass WHERE arm_key=? AND model=?",
                           (key, arm)).fetchone()
        return (0.0, 0) if row is None else (float(row[0]), int(row[1]))

    def event_mass(self, event: RewardEventRow, conn: sqlite3.Connection) -> tuple[float, float, int] | None:
        row = conn.execute("SELECT log_scale, multiplier, epoch FROM reward_evidence_mass "
                           "WHERE decision_id=? AND signal_kind=? AND revision=?",
                           (event.decision_id, event.signal_kind, event.revision)).fetchone()
        return None if row is None else (float(row[0]), float(row[1]), int(row[2]))

    def save_evidence_mass(self, key: str, arm: str, log_scale: float, multiplier: float, epoch: int,
                           decision_id: str, signal_kind: str, revision: int, conn: sqlite3.Connection) -> None:
        conn.execute("INSERT OR REPLACE INTO arm_evidence_mass VALUES (?, ?, ?, ?)",
                     (key, arm, log_scale, epoch))
        conn.execute("INSERT INTO reward_evidence_mass VALUES (?, ?, ?, ?, ?, ?)",
                     (decision_id, signal_kind, revision, log_scale, multiplier, epoch))

    def save_arm_mass(self, key: str, arm: str, log_scale: float, epoch: int, conn: sqlite3.Connection) -> None:
        """The arm's evidence-mass scale WITHOUT an event row: R4 forgetting of an arm that was not observed."""
        conn.execute("INSERT OR REPLACE INTO arm_evidence_mass VALUES (?, ?, ?, ?)", (key, arm, log_scale, epoch))

    def active_decision_events(self, decision_id: str, conn: sqlite3.Connection) -> list[RewardEventRow]:
        return [self._row(row) for row in conn.execute(
            f"SELECT {self._EVENT_COLUMNS} FROM reward_events WHERE decision_id = ? AND applied = 1",
            (decision_id,)).fetchall()]

    def lints_decision_state(self, decision_id: str, conn: sqlite3.Connection) -> list[tuple[str, str, list[float], float]]:
        return [(str(k), str(m), json.loads(x), float(r)) for k, m, x, r in conn.execute(
            "SELECT arm_key, model, x, reward FROM lints_decision_state WHERE decision_id = ?",
            (decision_id,)).fetchall()]

    def save_lints_decision_state(self, decision_id: str,
                                 rows: list[tuple[str, str, list[float], float]], conn: sqlite3.Connection) -> None:
        conn.execute("DELETE FROM lints_decision_state WHERE decision_id = ?", (decision_id,))
        conn.executemany("INSERT INTO lints_decision_state VALUES (?, ?, ?, ?, ?)",
                         [(decision_id, k, m, json.dumps(x), reward) for k, m, x, reward in rows])

    def event_counts(self) -> dict[str, dict[str, int]]:
        """Ledger rows per signal kind: currently applied, and recorded-but-not-applied (stale or superseded)."""
        conn = self._connect()
        try:
            rows = conn.execute(
                "SELECT signal_kind, applied, COUNT(*) FROM reward_events GROUP BY signal_kind, applied").fetchall()
        finally:
            conn.close()
        out: dict[str, dict[str, int]] = {}
        for kind, applied, n in rows:
            out.setdefault(kind, {"applied_rows": 0, "not_applied_rows": 0})[
                "applied_rows" if applied else "not_applied_rows"] = int(n)
        return out

    def mark_superseded(self, decision_id: str, signal_kind: str, revision: int,
                        conn: sqlite3.Connection) -> None:
        conn.execute(
            "UPDATE reward_events SET applied = 0"
            " WHERE decision_id = ? AND signal_kind = ? AND revision = ?",
            (decision_id, signal_kind, revision))

    # ── ts2 observations, pending ratings, rated counts, detector state ───────────

    _OBS_COLUMNS = ("decision_id, arm, arm_key, kind, u, base_target, context, target, b, scale_at_apply, "
                    "mass_at_apply, epoch_at_apply, decision_at_ms, feedback_revision, rated, applied, lints_x")

    def ts2_observation(self, decision_id: str, arm: str, conn: sqlite3.Connection) -> dict[str, Any] | None:
        row = conn.execute(f"SELECT {self._OBS_COLUMNS} FROM ts2_observations WHERE decision_id=? AND arm=?",
                           (decision_id, arm)).fetchone()
        return None if row is None else self._obs(row)

    def ts2_completion(self, decision_id: str, conn: sqlite3.Connection) -> dict[str, Any] | None:
        row = conn.execute(f"SELECT {self._OBS_COLUMNS} FROM ts2_observations WHERE decision_id=? AND kind='completion'",
                           (decision_id,)).fetchone()
        return None if row is None else self._obs(row)

    def _obs(self, row: tuple[Any, ...]) -> dict[str, Any]:
        names = [c.strip() for c in self._OBS_COLUMNS.split(",")]
        out = dict(zip(names, row, strict=True))
        out["context"] = None if out["context"] is None else json.loads(str(out["context"]))
        out["lints_x"] = None if out["lints_x"] is None else [float(v) for v in json.loads(str(out["lints_x"]))]
        return out

    def save_ts2_observation(self, obs: dict[str, Any], conn: sqlite3.Connection) -> None:
        names = [c.strip() for c in self._OBS_COLUMNS.split(",")]
        values = [json.dumps(obs[n], sort_keys=True) if n in ("context", "lints_x") and obs.get(n) is not None
                  else obs.get(n) for n in names]
        conn.execute(f"INSERT OR REPLACE INTO ts2_observations ({self._OBS_COLUMNS}) VALUES "
                     f"({', '.join('?' for _ in names)})", values)

    def ts2_pending(self, decision_id: str, conn: sqlite3.Connection) -> tuple[int, float | None, bool] | None:
        row = conn.execute("SELECT revision, quality, retract FROM ts2_pending_feedback WHERE decision_id=?",
                           (decision_id,)).fetchone()
        return None if row is None else (int(row[0]), None if row[1] is None else float(row[1]), bool(row[2]))

    def save_ts2_pending(self, decision_id: str, revision: int, quality: float | None, retract: bool,
                         decision_at_ms: int | None, conn: sqlite3.Connection) -> None:
        conn.execute("INSERT OR REPLACE INTO ts2_pending_feedback VALUES (?, ?, ?, ?, ?)",
                     (decision_id, revision, quality, 1 if retract else 0, decision_at_ms))

    def delete_ts2_pending(self, decision_id: str, conn: sqlite3.Connection) -> None:
        conn.execute("DELETE FROM ts2_pending_feedback WHERE decision_id=?", (decision_id,))

    def add_rated(self, key: str, arm: str, delta: int, conn: sqlite3.Connection) -> None:
        conn.execute("INSERT INTO ts2_arm_counts VALUES (?, ?, MAX(?, 0)) ON CONFLICT(arm_key, model) "
                     "DO UPDATE SET rated = MAX(rated + ?, 0)", (key, arm, delta, delta))

    def rated_counts(self) -> dict[tuple[str, str], int]:
        with self._connect() as conn:
            return {(str(k), str(m)): int(n) for k, m, n in conn.execute("SELECT arm_key, model, rated FROM ts2_arm_counts")}

    def detector(self, key: str, arm: str, conn: sqlite3.Connection) -> dict[str, float] | None:
        row = conn.execute("SELECT state FROM detector_state WHERE arm_key=? AND model=?", (key, arm)).fetchone()
        return None if row is None else dict(json.loads(str(row[0])))

    def save_detector(self, key: str, arm: str, state: dict[str, float], conn: sqlite3.Connection) -> None:
        conn.execute("INSERT OR REPLACE INTO detector_state VALUES (?, ?, ?)", (key, arm, json.dumps(state, sort_keys=True)))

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
