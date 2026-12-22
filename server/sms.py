#!/usr/bin/env python3
"""Privacy-first financial SMS storage with WAL, FTS5 search, deduplication, and OTP auto-expiry.

Database lives at ~/.local/state/pc-control/sms.db (chmod 600).
Temporary OTP rows (is_otp=1) get expires_at_ms = now + 15 min and are purged on every
ingest, query, and status call so OTPs never linger on disk.
"""
import hashlib
import os
import re
import sqlite3
import threading
import time

DEFAULT_SMS_DB_PATH = os.path.join(
    os.path.expanduser("~"), ".local", "state", "pc-control", "sms.db"
)
OTP_TTL_MS = 15 * 60 * 1000
MAX_INGEST_BATCH = 500
MAX_BODY_CHARS = 8192
MAX_SENDER_CHARS = 128

_FTS_OPERATORS = frozenset({"AND", "OR", "NOT"})
_SIMPLE_TOKEN_RE = re.compile(r"^[A-Za-z0-9_]+$")


def default_sms_db_path() -> str:
    override = (os.environ.get("PCAPI_SMS_DB") or "").strip()
    return override if override else DEFAULT_SMS_DB_PATH


def compute_dedupe_hash(sender: str, received_at_ms: int, body: str) -> str:
    raw = f"{sender}|{int(received_at_ms)}|{body}".encode("utf-8")
    return hashlib.sha256(raw).hexdigest()


def _sanitize_fts_query(raw_q: str) -> str:
    """Convert arbitrary user text into a safe FTS5 MATCH expression."""
    text = (raw_q or "").strip()
    if not text:
        return ""
    tokens = re.findall(r'"[^"]+"|\S+', text)
    parts = []
    for tok in tokens:
        if tok in _FTS_OPERATORS:
            parts.append(tok)
        elif tok.startswith('"') and tok.endswith('"') and len(tok) >= 2:
            inner = tok[1:-1].replace('"', '""')
            if inner:
                parts.append(f'"{inner}"')
        elif _SIMPLE_TOKEN_RE.match(tok):
            parts.append(tok)
        else:
            escaped = tok.replace('"', '""')
            parts.append(f'"{escaped}"')
    # Avoid dangling boolean operators at start/end
    while parts and parts[0] in _FTS_OPERATORS:
        parts.pop(0)
    while parts and parts[-1] in _FTS_OPERATORS:
        parts.pop()
    return " ".join(parts)


def _fallback_fts_query(raw_q: str) -> str:
    """Strict quoted-token fallback if an FTS5 query fails to parse."""
    words = [w for w in re.split(r"\s+", (raw_q or "").strip()) if w]
    return " ".join('"' + w.replace('"', '""') + '"' for w in words)


def _parse_bool(val, default: bool = False) -> bool:
    if val is None:
        return default
    if isinstance(val, bool):
        return val
    if isinstance(val, (int, float)):
        return bool(val)
    s = str(val).strip().lower()
    if s in ("1", "true", "yes", "on"):
        return True
    if s in ("0", "false", "no", "off", ""):
        return False
    return default


class SmsStore:
    """Thread-safe SQLite (WAL + FTS5) store for synced financial SMS and temporary OTPs."""

    def __init__(self, db_path: str | None = None):
        self.db_path = db_path or default_sms_db_path()
        self._lock = threading.RLock()
        self._init_db()

    def _ensure_permissions(self) -> None:
        parent = os.path.dirname(os.path.abspath(self.db_path))
        if parent:
            os.makedirs(parent, mode=0o700, exist_ok=True)
            try:
                os.chmod(parent, 0o700)
            except OSError:
                pass
        for suffix in ("", "-wal", "-shm"):
            p = self.db_path + suffix
            if os.path.exists(p):
                try:
                    os.chmod(p, 0o600)
                except OSError:
                    pass

    def _connect(self) -> sqlite3.Connection:
        parent = os.path.dirname(os.path.abspath(self.db_path))
        if parent:
            os.makedirs(parent, mode=0o700, exist_ok=True)
        conn = sqlite3.connect(self.db_path, timeout=10.0)
        conn.row_factory = sqlite3.Row
        conn.execute("PRAGMA journal_mode=WAL;")
        conn.execute("PRAGMA synchronous=NORMAL;")
        conn.execute("PRAGMA busy_timeout=5000;")
        return conn

    def _init_db(self) -> None:
        with self._lock:
            parent = os.path.dirname(os.path.abspath(self.db_path))
            if parent:
                os.makedirs(parent, mode=0o700, exist_ok=True)
            # Pre-create with 0600 if it does not yet exist so there is no permissive window.
            if not os.path.exists(self.db_path):
                fd = os.open(self.db_path, os.O_RDWR | os.O_CREAT, 0o600)
                os.close(fd)
            conn = self._connect()
            try:
                conn.executescript(
                    """
                    CREATE TABLE IF NOT EXISTS sms_messages (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        sender TEXT NOT NULL,
                        body TEXT NOT NULL,
                        received_at_ms INTEGER NOT NULL,
                        synced_at_ms INTEGER NOT NULL,
                        is_otp INTEGER NOT NULL DEFAULT 0,
                        expires_at_ms INTEGER,
                        dedupe_hash TEXT NOT NULL UNIQUE
                    );

                    CREATE INDEX IF NOT EXISTS idx_sms_received_at
                        ON sms_messages(received_at_ms DESC);
                    CREATE INDEX IF NOT EXISTS idx_sms_sender
                        ON sms_messages(sender);
                    CREATE INDEX IF NOT EXISTS idx_sms_expires_at
                        ON sms_messages(expires_at_ms)
                        WHERE expires_at_ms IS NOT NULL;

                    CREATE VIRTUAL TABLE IF NOT EXISTS sms_fts USING fts5(
                        sender,
                        body,
                        content='sms_messages',
                        content_rowid='id',
                        tokenize='unicode61'
                    );

                    CREATE TRIGGER IF NOT EXISTS sms_messages_ai AFTER INSERT ON sms_messages BEGIN
                        INSERT INTO sms_fts(rowid, sender, body)
                        VALUES (new.id, new.sender, new.body);
                    END;

                    CREATE TRIGGER IF NOT EXISTS sms_messages_ad AFTER DELETE ON sms_messages BEGIN
                        INSERT INTO sms_fts(sms_fts, rowid, sender, body)
                        VALUES ('delete', old.id, old.sender, old.body);
                    END;

                    CREATE TRIGGER IF NOT EXISTS sms_messages_au AFTER UPDATE ON sms_messages BEGIN
                        INSERT INTO sms_fts(sms_fts, rowid, sender, body)
                        VALUES ('delete', old.id, old.sender, old.body);
                        INSERT INTO sms_fts(rowid, sender, body)
                        VALUES (new.id, new.sender, new.body);
                    END;
                    """
                )
                conn.commit()
            finally:
                conn.close()
            self._ensure_permissions()

    def _purge_expired(self, conn: sqlite3.Connection, now_ms: int) -> int:
        cur = conn.execute(
            "DELETE FROM sms_messages WHERE expires_at_ms IS NOT NULL AND expires_at_ms <= ?",
            (int(now_ms),),
        )
        return cur.rowcount if cur.rowcount is not None else 0

    def ingest(self, messages, now_ms: int | None = None) -> dict:
        """Ingest a batch of SMS messages with deduplication and OTP TTL enforcement."""
        if not isinstance(messages, list):
            raise ValueError("messages must be a list")
        if len(messages) > MAX_INGEST_BATCH:
            raise ValueError(f"batch too large (max {MAX_INGEST_BATCH})")

        ts_now = int(time.time() * 1000) if now_ms is None else int(now_ms)
        rows = []
        for idx, item in enumerate(messages):
            if not isinstance(item, dict):
                raise ValueError(f"messages[{idx}] must be an object")
            sender = str(item.get("sender") or "").strip()
            body = str(item.get("body") or "").strip()
            if not sender:
                raise ValueError(f"messages[{idx}].sender is required")
            if not body:
                raise ValueError(f"messages[{idx}].body is required")
            if len(sender) > MAX_SENDER_CHARS:
                sender = sender[:MAX_SENDER_CHARS]
            if len(body) > MAX_BODY_CHARS:
                body = body[:MAX_BODY_CHARS]
            raw_received = item.get("received_at_ms")
            if raw_received is None or isinstance(raw_received, bool):
                raise ValueError(f"messages[{idx}].received_at_ms is required")
            try:
                received_at_ms = int(raw_received)
            except (TypeError, ValueError) as exc:
                raise ValueError(f"messages[{idx}].received_at_ms must be an integer") from exc
            if received_at_ms <= 0:
                raise ValueError(f"messages[{idx}].received_at_ms must be positive")
            is_otp = 1 if _parse_bool(item.get("is_otp"), default=False) else 0
            expires_at_ms = (ts_now + OTP_TTL_MS) if is_otp else None
            dedupe_hash = compute_dedupe_hash(sender, received_at_ms, body)
            rows.append((sender, body, received_at_ms, ts_now, is_otp, expires_at_ms, dedupe_hash))

        inserted = 0
        duplicates = 0
        with self._lock:
            conn = self._connect()
            try:
                self._purge_expired(conn, ts_now)
                for row in rows:
                    cur = conn.execute(
                        """
                        INSERT OR IGNORE INTO sms_messages
                            (sender, body, received_at_ms, synced_at_ms, is_otp, expires_at_ms, dedupe_hash)
                        VALUES (?, ?, ?, ?, ?, ?, ?)
                        """,
                        row,
                    )
                    if cur.rowcount == 1:
                        inserted += 1
                    else:
                        duplicates += 1
                conn.commit()
            finally:
                conn.close()
            self._ensure_permissions()

        return {"ok": True, "inserted": inserted, "duplicates": duplicates}

    def query(
        self,
        q: str | None = None,
        sender: str | None = None,
        days: int | None = 30,
        include_otp: bool = False,
        limit: int = 50,
        now_ms: int | None = None,
    ) -> list[dict]:
        """Search synced SMS messages with auto-purge of expired OTPs."""
        ts_now = int(time.time() * 1000) if now_ms is None else int(now_ms)
        eff_days = 30 if days is None else int(days)
        if eff_days < 0:
            raise ValueError("days must be >= 0")
        eff_limit = max(1, min(int(limit), 500))
        q_clean = (q or "").strip()
        sender_clean = (sender or "").strip()

        with self._lock:
            conn = self._connect()
            try:
                purged = self._purge_expired(conn, ts_now)
                if purged:
                    conn.commit()

                def _run_select(fts_expr: str | None):
                    where = []
                    params = []
                    if fts_expr:
                        sql_from = "FROM sms_messages m JOIN sms_fts ON sms_fts.rowid = m.id"
                        where.append("sms_fts MATCH ?")
                        params.append(fts_expr)
                    else:
                        sql_from = "FROM sms_messages m"

                    if not include_otp:
                        where.append("m.is_otp = 0")
                    if eff_days > 0:
                        cutoff_ms = ts_now - eff_days * 86_400_000
                        where.append("m.received_at_ms >= ?")
                        params.append(cutoff_ms)
                    if sender_clean:
                        where.append("LOWER(m.sender) LIKE ?")
                        params.append(f"%{sender_clean.lower()}%")

                    where_sql = ("WHERE " + " AND ".join(where)) if where else ""
                    sql = f"""
                        SELECT m.id, m.sender, m.body, m.received_at_ms, m.synced_at_ms,
                               m.is_otp, m.expires_at_ms
                        {sql_from}
                        {where_sql}
                        ORDER BY m.received_at_ms DESC, m.id DESC
                        LIMIT ?
                    """
                    params.append(eff_limit)
                    return conn.execute(sql, params).fetchall()

                if q_clean:
                    fts_expr = _sanitize_fts_query(q_clean)
                    if not fts_expr:
                        rows = _run_select(None)
                    else:
                        try:
                            rows = _run_select(fts_expr)
                        except sqlite3.OperationalError:
                            fb = _fallback_fts_query(q_clean)
                            rows = _run_select(fb) if fb else []
                else:
                    rows = _run_select(None)
            finally:
                conn.close()

        return [
            {
                "id": int(r["id"]),
                "sender": r["sender"],
                "body": r["body"],
                "received_at_ms": int(r["received_at_ms"]),
                "synced_at_ms": int(r["synced_at_ms"]),
                "is_otp": bool(r["is_otp"]),
                "expires_at_ms": int(r["expires_at_ms"]) if r["expires_at_ms"] is not None else None,
            }
            for r in rows
        ]

    def status(self, now_ms: int | None = None) -> dict:
        """Return total count, latest received_at_ms, and active OTP count after purging expired OTPs."""
        ts_now = int(time.time() * 1000) if now_ms is None else int(now_ms)
        with self._lock:
            conn = self._connect()
            try:
                purged = self._purge_expired(conn, ts_now)
                if purged:
                    conn.commit()
                row = conn.execute(
                    """
                    SELECT
                        COUNT(*) AS total_count,
                        MAX(received_at_ms) AS latest_received_at_ms,
                        COALESCE(SUM(CASE WHEN is_otp = 1 THEN 1 ELSE 0 END), 0) AS active_otp_count
                    FROM sms_messages
                    """
                ).fetchone()
            finally:
                conn.close()
        return {
            "ok": True,
            "total_count": int(row["total_count"] or 0),
            "latest_received_at_ms": (
                int(row["latest_received_at_ms"]) if row["latest_received_at_ms"] is not None else None
            ),
            "active_otp_count": int(row["active_otp_count"] or 0),
        }

    # ---- HTTP handler helpers for pcapi.py ----

    def handle_ingest(self, body: dict) -> tuple[int, dict]:
        if not isinstance(body, dict) or "messages" not in body:
            return 400, {"error": "messages list is required"}
        try:
            res = self.ingest(body.get("messages"))
            return 200, res
        except ValueError as exc:
            return 400, {"error": str(exc)}

    def handle_query(self, qs: dict) -> tuple[int, dict]:
        q = (qs.get("q") or [None])[0]
        sender = (qs.get("sender") or [None])[0]
        raw_days = (qs.get("days") or ["30"])[0]
        raw_limit = (qs.get("limit") or ["50"])[0]
        raw_include_otp = (qs.get("include_otp") or ["false"])[0]
        try:
            days = int(raw_days)
        except (TypeError, ValueError):
            return 400, {"error": "invalid days parameter"}
        try:
            limit = int(raw_limit)
        except (TypeError, ValueError):
            return 400, {"error": "invalid limit parameter"}
        if days < 0 or days > 3650:
            return 400, {"error": "days must be between 0 and 3650"}
        if limit < 1 or limit > 500:
            return 400, {"error": "limit must be between 1 and 500"}
        include_otp = _parse_bool(raw_include_otp, default=False)
        try:
            msgs = self.query(
                q=q,
                sender=sender,
                days=days,
                include_otp=include_otp,
                limit=limit,
            )
        except ValueError as exc:
            return 400, {"error": str(exc)}
        return 200, {"ok": True, "messages": msgs, "count": len(msgs)}

    def handle_status(self) -> tuple[int, dict]:
        return 200, self.status()
