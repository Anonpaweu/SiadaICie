"""Database initialization and access for PKP Seat Optimizer."""
import json
import logging
import os
import sqlite3
import sys
import threading
import time
from pathlib import Path
from typing import Any, Optional, Set

logger = logging.getLogger(__name__)


def get_user_data_dir() -> Path:
    """Returns the OS-standard writable per-user data directory for SiadaICie."""
    if sys.platform == "darwin":
        base = Path.home() / "Library" / "Application Support" / "SiadaICie"
    elif sys.platform == "win32":
        base = Path(os.environ.get("LOCALAPPDATA") or Path.home()) / "SiadaICie"
    else:
        base = Path.home() / ".local" / "share" / "SiadaICie"
    base.mkdir(parents=True, exist_ok=True)
    return base


def get_user_logs_dir() -> Path:
    """Returns a writable logs directory inside the user data directory (safe for /Applications & Program Files)."""
    logs_dir = get_user_data_dir() / "logs"
    logs_dir.mkdir(parents=True, exist_ok=True)
    return logs_dir


if getattr(sys, "frozen", False) and hasattr(sys, "_MEIPASS"):
    DB_DIR = Path(sys._MEIPASS) / "backend" / "app" / "db"
    SCHEMA_PATH = DB_DIR / "schema.sql"
    DEFAULT_DB_PATH = get_user_data_dir() / "pkp_optimizer.db"
else:
    DB_DIR = Path(__file__).resolve().parent
    SCHEMA_PATH = DB_DIR / "schema.sql"
    DEFAULT_DB_PATH = DB_DIR / "pkp_optimizer.db"

_INITIALIZED_DBS: Set[str] = set()
_BACKGROUND_REFRESH_STARTED: Set[str] = set()


def find_bundled_stations_db() -> Optional[Path]:
    """Locates the bundled pre-seeded stations.db (1050 official stations with ic_id) for instant offline startup."""
    candidates = [
        DB_DIR / "stations.db",
        Path(__file__).resolve().parents[3] / "android" / "app" / "src" / "main" / "assets" / "stations.db",
    ]
    for candidate in candidates:
        try:
            if candidate.is_file() and candidate.stat().st_size > 0:
                return candidate
        except OSError:
            continue
    return None


def seed_stations_from_bundled_db(db_path: Optional[str] = None, bundled_path: Optional[Path] = None) -> int:
    """Copies pre-seeded official stations (including ic_id / EPA codes) from bundled stations.db offline."""
    src_path = bundled_path or find_bundled_stations_db()
    if src_path is None:
        return 0
    init_db(db_path)

    src_conn = sqlite3.connect(f"file:{src_path}?mode=ro", uri=True)
    src_conn.row_factory = sqlite3.Row
    try:
        rows = src_conn.execute(
            """
            SELECT eva_code, name, normalized_name, metropolitan_group, is_main_hub, ic_id
            FROM stations
            """
        ).fetchall()
    except Exception as e:
        logger.warning(f"[DB] Failed reading bundled stations.db ({src_path}): {e}")
        return 0
    finally:
        src_conn.close()

    if not rows:
        return 0

    records = [
        (
            row["eva_code"],
            row["name"],
            row["normalized_name"],
            row["metropolitan_group"],
            row["is_main_hub"],
            row["ic_id"],
        )
        for row in rows
        if row["eva_code"] and row["name"]
    ]
    if not records:
        return 0

    dst_conn = get_connection(db_path)
    try:
        dst_conn.executemany(
            """
            INSERT INTO stations (eva_code, name, normalized_name, metropolitan_group, is_main_hub, ic_id)
            VALUES (?, ?, ?, ?, ?, ?)
            ON CONFLICT(eva_code) DO UPDATE SET
                name = excluded.name,
                normalized_name = excluded.normalized_name,
                metropolitan_group = COALESCE(excluded.metropolitan_group, stations.metropolitan_group),
                is_main_hub = excluded.is_main_hub,
                ic_id = COALESCE(NULLIF(excluded.ic_id, ''), stations.ic_id)
            """,
            records,
        )
        dst_conn.commit()
        logger.info(f"[DB] Seeded {len(records)} official stations offline from bundled {src_path.name}.")
        return len(records)
    finally:
        dst_conn.close()


def _resolve_db_path(db_path: Optional[str] = None) -> str:
    return str(Path(db_path).resolve()) if db_path else str(DEFAULT_DB_PATH.resolve())


def get_connection(db_path: Optional[str] = None) -> sqlite3.Connection:
    """Return a SQLite connection, creating the DB file if needed."""
    path = db_path or str(DEFAULT_DB_PATH)
    conn = sqlite3.connect(path)
    conn.row_factory = sqlite3.Row
    return conn


def init_db(db_path: Optional[str] = None, force: bool = False) -> None:
    """Create tables from schema.sql once per database path (or when force=True / file missing)."""
    resolved = _resolve_db_path(db_path)
    if not force and resolved in _INITIALIZED_DBS and Path(resolved).exists():
        return

    conn = get_connection(db_path)
    try:
        with open(SCHEMA_PATH, "r", encoding="utf-8") as f:
            schema_sql = f.read()
        conn.executescript(schema_sql)
        conn.commit()
        _INITIALIZED_DBS.add(resolved)
    finally:
        conn.close()


def ensure_stations_seeded(db_path: Optional[str] = None, allow_network: bool = False) -> int:
    """
    Ensure DB schema exists and seed official stations immediately offline from bundled stations.db
    (never blocking startup on slow/missing network). If bundled DB is missing, falls back to built-in
    FALLBACK_STATIONS (or live fetch when allow_network=True).
    """
    init_db(db_path)
    conn = get_connection(db_path)
    try:
        cur = conn.cursor()
        cur.execute("SELECT COUNT(*) FROM stations")
        count = cur.fetchone()[0]
        if count >= 100:
            return count
    finally:
        conn.close()

    seeded = seed_stations_from_bundled_db(db_path=db_path)
    if seeded > 0:
        return seeded

    try:
        from backend.app.db.seed_stations import seed_fallback_stations_offline, seed_stations_table

        if allow_network:
            seeded = seed_stations_table(db_path=db_path)
        else:
            seeded = seed_fallback_stations_offline(db_path=db_path)
        logger.info(f"[DB] Auto-seeded {seeded} stations on startup (allow_network={allow_network}).")
        return seeded
    except Exception as e:
        logger.warning(f"[DB] Could not auto-seed stations table: {e}")
        return 0


def refresh_stations_in_background(db_path: Optional[str] = None) -> Optional[threading.Thread]:
    """Starts a non-blocking daemon thread to refresh stations from live e-IC 2.0 in the background."""
    resolved = _resolve_db_path(db_path)
    if resolved in _BACKGROUND_REFRESH_STARTED:
        return None
    _BACKGROUND_REFRESH_STARTED.add(resolved)

    def _worker() -> None:
        try:
            from backend.app.db.seed_stations import seed_stations_table

            count = seed_stations_table(db_path=db_path)
            logger.info(f"[DB] Background live station refresh finished ({count} stations).")
        except Exception as exc:
            logger.debug(f"[DB] Background live station refresh skipped/failed: {exc}")

    t = threading.Thread(target=_worker, name="stations-live-refresh", daemon=True)
    t.start()
    return t


def cleanup_expired_cache(ttl_seconds: int = 600, db_path: Optional[str] = None) -> int:
    """Delete expired cache entries from cached_seatmaps to prevent unbounded DB growth."""
    init_db(db_path)
    cutoff = time.time() - max(0, ttl_seconds)
    conn = get_connection(db_path)
    try:
        cur = conn.cursor()
        cur.execute(
            "DELETE FROM cached_seatmaps WHERE typeof(created_at) IN ('real', 'integer') AND created_at < ?",
            (cutoff,),
        )
        deleted = cur.rowcount
        conn.commit()
        return deleted
    finally:
        conn.close()


def get_cached_item(cache_key: str, ttl_seconds: int = 600, db_path: Optional[str] = None) -> Optional[Any]:
    """Retrieve an item from cached_seatmaps if it hasn't expired; evicts expired entries."""
    init_db(db_path)
    conn = get_connection(db_path)
    try:
        cur = conn.cursor()
        cur.execute(
            """
            SELECT data_json, created_at
            FROM cached_seatmaps
            WHERE cache_key = ?
            """,
            (cache_key,),
        )
        row = cur.fetchone()
        if row:
            created_at = row["created_at"]
            now = time.time()
            if isinstance(created_at, (int, float)):
                age = now - created_at
            else:
                try:
                    age = now - float(created_at)
                except (ValueError, TypeError):
                    age = 0.0

            if age < ttl_seconds:
                return json.loads(row["data_json"])

            # Opportunistically evict expired entry
            if ttl_seconds > 0:
                cur.execute("DELETE FROM cached_seatmaps WHERE cache_key = ?", (cache_key,))
                conn.commit()
        return None
    finally:
        conn.close()


def set_cached_item(cache_key: str, data: Any, db_path: Optional[str] = None) -> None:
    """Store or update an item in cached_seatmaps with a precise UNIX timestamp."""
    init_db(db_path)
    conn = get_connection(db_path)
    try:
        cur = conn.cursor()
        data_json = json.dumps(data, ensure_ascii=False)
        now = time.time()
        cur.execute(
            """
            INSERT INTO cached_seatmaps (cache_key, data_json, created_at)
            VALUES (?, ?, ?)
            ON CONFLICT(cache_key) DO UPDATE SET
                data_json = excluded.data_json,
                created_at = excluded.created_at
            """,
            (cache_key, data_json, now),
        )
        # Opportunistically purge stale items older than 24h to keep DB small
        cur.execute(
            "DELETE FROM cached_seatmaps WHERE typeof(created_at) IN ('real', 'integer') AND created_at < ?",
            (now - 86400,),
        )
        conn.commit()
    finally:
        conn.close()


def get_segment_cached_item(cache_key: str, ttl_seconds: int = 600, db_path: Optional[str] = None) -> Optional[Any]:
    """Alias for get_cached_item using the single unified cached_seatmaps table."""
    return get_cached_item(cache_key, ttl_seconds=ttl_seconds, db_path=db_path)


def set_segment_cached_item(cache_key: str, data: Any, db_path: Optional[str] = None) -> None:
    """Alias for set_cached_item using the single unified cached_seatmaps table."""
    set_cached_item(cache_key, data, db_path=db_path)
