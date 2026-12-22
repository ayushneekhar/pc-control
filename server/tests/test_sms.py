"""Tests for server/sms.py, server/sms_query.py, and /pc/api/sms* endpoints in server/pcapi.py."""
import json
import os
import sqlite3
import stat
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from unittest import mock

import pytest

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
import auth_users as auth_users_mod  # noqa: E402
import pcapi  # noqa: E402
import sms as sms_mod  # noqa: E402
import sms_query as sms_query_mod  # noqa: E402


# ---------------------------------------------------------------- Unit tests: SmsStore


def test_db_created_with_wal_and_0600_permissions(tmp_path):
    db_path = str(tmp_path / "state" / "sms.db")
    store = sms_mod.SmsStore(db_path=db_path)

    mode = stat.S_IMODE(os.stat(db_path).st_mode)
    assert mode == 0o600

    conn = sqlite3.connect(db_path)
    try:
        journal = conn.execute("PRAGMA journal_mode;").fetchone()[0]
        assert str(journal).lower() == "wal"
    finally:
        conn.close()

    st = store.status()
    assert st == {
        "ok": True,
        "total_count": 0,
        "latest_received_at_ms": None,
        "active_otp_count": 0,
    }


def test_ingest_deduplication_and_status(tmp_path):
    db_path = str(tmp_path / "sms.db")
    store = sms_mod.SmsStore(db_path=db_path)
    now = 1_760_000_000_000

    batch = [
        {
            "sender": "AD-HDFCBK",
            "body": "Rs. 450.00 debited from A/c XX1234 via UPI to ZOMATO.",
            "received_at_ms": now - 60_000,
            "is_otp": False,
        },
        {
            "sender": "VM-PNBSMS",
            "body": "Your A/c XX5678 is credited with INR 12,500.00.",
            "received_at_ms": now - 30_000,
            "is_otp": False,
        },
        # Exact duplicate inside the same batch
        {
            "sender": "AD-HDFCBK",
            "body": "Rs. 450.00 debited from A/c XX1234 via UPI to ZOMATO.",
            "received_at_ms": now - 60_000,
            "is_otp": False,
        },
    ]
    res1 = store.ingest(batch, now_ms=now)
    assert res1 == {"ok": True, "inserted": 2, "duplicates": 1}

    # Re-ingesting the same batch reports all duplicates
    res2 = store.ingest(batch, now_ms=now + 1000)
    assert res2 == {"ok": True, "inserted": 0, "duplicates": 3}

    st = store.status(now_ms=now + 1000)
    assert st["ok"] is True
    assert st["total_count"] == 2
    assert st["latest_received_at_ms"] == now - 30_000
    assert st["active_otp_count"] == 0


def test_fts5_search_sender_days_and_limit(tmp_path):
    db_path = str(tmp_path / "sms.db")
    store = sms_mod.SmsStore(db_path=db_path)
    now = 1_760_000_000_000
    day_ms = 86_400_000

    store.ingest(
        [
            {
                "sender": "AD-HDFCBK",
                "body": "Rs. 1,299.00 spent on HDFC Bank Card XX4321 at SWIGGY.",
                "received_at_ms": now - 1 * day_ms,
                "is_otp": False,
            },
            {
                "sender": "JD-ICICIB",
                "body": "Acct XX9988 debited with Rs. 500.00 on UPI/412345678901 to AMAZON.",
                "received_at_ms": now - 5 * day_ms,
                "is_otp": False,
            },
            {
                "sender": "AX-GROWW",
                "body": "SIP order executed for Nifty 50 Index Fund Rs. 5000.",
                "received_at_ms": now - 45 * day_ms,
                "is_otp": False,
            },
        ],
        now_ms=now,
    )

    # Default days=30 excludes 45-day-old message
    recent = store.query(days=30, now_ms=now)
    assert [m["sender"] for m in recent] == ["AD-HDFCBK", "JD-ICICIB"]

    # days=60 includes all 3 in reverse chronological order
    all_msgs = store.query(days=60, now_ms=now)
    assert [m["sender"] for m in all_msgs] == ["AD-HDFCBK", "JD-ICICIB", "AX-GROWW"]

    # FTS5 keyword search
    swiggy = store.query(q="SWIGGY", days=30, now_ms=now)
    assert len(swiggy) == 1
    assert swiggy[0]["sender"] == "AD-HDFCBK"

    # FTS5 search with punctuation (dots, slashes, hyphens) must not crash
    punct = store.query(q="Rs. 500.00 UPI/412345678901", days=30, now_ms=now)
    assert len(punct) == 1
    assert punct[0]["sender"] == "JD-ICICIB"

    # Sender substring filter (case-insensitive)
    by_sender = store.query(sender="icicib", days=30, now_ms=now)
    assert len(by_sender) == 1
    assert by_sender[0]["sender"] == "JD-ICICIB"

    # Limit enforcement
    limited = store.query(days=60, limit=1, now_ms=now)
    assert len(limited) == 1
    assert limited[0]["sender"] == "AD-HDFCBK"


def test_otp_hidden_by_default_and_auto_purged_after_15_min(tmp_path):
    db_path = str(tmp_path / "sms.db")
    store = sms_mod.SmsStore(db_path=db_path)
    t0 = 1_760_000_000_000

    res = store.ingest(
        [
            {
                "sender": "AX-GROWW",
                "body": "482910 is your OTP to login to Groww. Do not share.",
                "received_at_ms": t0 - 1000,
                "is_otp": True,
            },
            {
                "sender": "AD-HDFCBK",
                "body": "Rs. 250 debited via UPI.",
                "received_at_ms": t0 - 2000,
                "is_otp": False,
            },
        ],
        now_ms=t0,
    )
    assert res == {"ok": True, "inserted": 2, "duplicates": 0}

    # Hidden by default when include_otp=False
    default_msgs = store.query(now_ms=t0 + 60_000)
    assert len(default_msgs) == 1
    assert default_msgs[0]["sender"] == "AD-HDFCBK"
    assert default_msgs[0]["is_otp"] is False
    assert default_msgs[0]["expires_at_ms"] is None

    # Visible when include_otp=True before 15 min expiry
    with_otp = store.query(include_otp=True, now_ms=t0 + 60_000)
    assert len(with_otp) == 2
    otp_row = with_otp[0]
    assert otp_row["is_otp"] is True
    assert otp_row["expires_at_ms"] == t0 + sms_mod.OTP_TTL_MS

    st_before = store.status(now_ms=t0 + 60_000)
    assert st_before["total_count"] == 2
    assert st_before["active_otp_count"] == 1

    # At exactly t0 + 15 min, auto-purge removes the OTP row completely from DB and FTS5
    t_expired = t0 + sms_mod.OTP_TTL_MS
    after_msgs = store.query(q="482910", include_otp=True, now_ms=t_expired)
    assert after_msgs == []

    st_after = store.status(now_ms=t_expired)
    assert st_after["total_count"] == 1
    assert st_after["active_otp_count"] == 0

    # Verify directly on disk that the OTP row is physically gone from sms_messages and sms_fts
    conn = sqlite3.connect(db_path)
    try:
        raw_count = conn.execute("SELECT COUNT(*) FROM sms_messages WHERE is_otp = 1").fetchone()[0]
        fts_hits = conn.execute("SELECT COUNT(*) FROM sms_fts WHERE sms_fts MATCH '482910'").fetchone()[0]
        assert raw_count == 0
        assert fts_hits == 0
    finally:
        conn.close()


# ---------------------------------------------------------------- CLI helper tests


def test_sms_query_cli_json_and_human_output(tmp_path, capsys):
    db_path = str(tmp_path / "sms.db")
    store = sms_mod.SmsStore(db_path=db_path)
    now_ms = int(time.time() * 1000)

    store.ingest(
        [
            {
                "sender": "AD-HDFCBK",
                "body": "Rs. 799 debited for NETFLIX subscription.",
                "received_at_ms": now_ms - 5_000,
                "is_otp": False,
            },
            {
                "sender": "AX-GROWW",
                "body": "991122 is your OTP for Groww login.",
                "received_at_ms": now_ms - 2_000,
                "is_otp": True,
            },
        ],
        now_ms=now_ms,
    )

    rc = sms_query_mod.main(["--db", db_path, "--q", "NETFLIX", "--json"])
    assert rc == 0
    out = json.loads(capsys.readouterr().out)
    assert out["ok"] is True
    assert out["count"] == 1
    assert out["messages"][0]["sender"] == "AD-HDFCBK"

    # Without --otp, OTP is omitted
    rc = sms_query_mod.main(["--db", db_path, "--json"])
    assert rc == 0
    out = json.loads(capsys.readouterr().out)
    assert out["count"] == 1

    # With --otp, OTP is included
    rc = sms_query_mod.main(["--db", db_path, "--otp", "--json"])
    assert rc == 0
    out = json.loads(capsys.readouterr().out)
    assert out["count"] == 2

    # Human output with --otp shows [OTP ...] tag
    rc = sms_query_mod.main(["--db", db_path, "--otp", "--sender", "GROWW"])
    assert rc == 0
    text = capsys.readouterr().out
    assert "AX-GROWW" in text
    assert "[OTP" in text

    # Status output
    rc = sms_query_mod.main(["--db", db_path, "--status", "--json"])
    assert rc == 0
    st = json.loads(capsys.readouterr().out)
    assert st["total_count"] == 2
    assert st["active_otp_count"] == 1


# ---------------------------------------------------------------- HTTP endpoint & auth tests


@pytest.fixture
def sms_server(tmp_path):
    local_tok_file = str(tmp_path / "local-token")
    api_tok_file = str(tmp_path / "api-token")
    sms_db_path = str(tmp_path / "sms.db")
    auth_db_path = str(tmp_path / "auth.db")

    api_token = "api-test-secret-" + "x" * 32
    with open(api_tok_file, "w", encoding="utf-8") as f:
        f.write(api_token + "\n")

    sms_store = sms_mod.SmsStore(db_path=sms_db_path)
    auth_store = auth_users_mod.AuthStore(
        users_path=str(tmp_path / "users.json"),
        sessions_path=str(tmp_path / "sessions.json"),
    )
    auth_store.ensure_initialized()
    # Redeem an invite for the seeded non-admin member user to verify RBAC blocks members
    inv_code_status, inv = auth_store.create_invite("amrita")
    assert inv_code_status == 200
    redeem_status, _, member_token = auth_store.redeem_invite(
        inv["code"],
        "member-password-1234",
        device_label="test",
    )
    assert redeem_status == 200 and member_token

    srv = pcapi.Server(("127.0.0.1", 0), pcapi.H)
    t = threading.Thread(target=srv.serve_forever, daemon=True)
    t.start()
    base = f"http://127.0.0.1:{srv.server_address[1]}"

    patches = [
        mock.patch.object(pcapi, "LOCAL_TOKEN_FILE", local_tok_file),
        mock.patch.object(pcapi, "API_TOKEN_FILE", api_tok_file),
        mock.patch.object(pcapi, "SMS", sms_store),
        mock.patch.object(pcapi, "AUTH_USERS", auth_store),
        mock.patch.object(pcapi, "ALLOWED_LOGINS", {"owner@example.com"}),
    ]
    for p in patches:
        p.start()

    local_tok = pcapi.local_token()

    def req(method, path, body=None, headers=None):
        hdrs = dict(headers or {})
        data = None
        if body is not None:
            data = json.dumps(body).encode("utf-8")
            hdrs.setdefault("Content-Type", "application/json")
        r = urllib.request.Request(base + path, data=data, headers=hdrs, method=method)
        try:
            with urllib.request.urlopen(r, timeout=5) as resp:
                return resp.status, json.loads(resp.read())
        except urllib.error.HTTPError as exc:
            raw = exc.read()
            exc.close()
            try:
                return exc.code, json.loads(raw)
            except ValueError:
                return exc.code, {"raw": raw.decode("utf-8", errors="replace")}

    yield {
        "req": req,
        "local_token": local_tok,
        "api_token": api_token,
        "member_token": member_token,
        "store": sms_store,
    }

    for p in reversed(patches):
        p.stop()
    srv.shutdown()
    srv.server_close()


def test_sms_endpoints_require_admin_auth(sms_server):
    req = sms_server["req"]

    # Unauthenticated requests rejected
    for method, path, body in [
        ("GET", "/pc/api/sms/status", None),
        ("GET", "/pc/api/sms", None),
        ("POST", "/pc/api/sms/ingest", {"messages": []}),
    ]:
        code, _ = req(method, path, body=body)
        assert code == 403

    # Wrong bearer token rejected
    code, _ = req(
        "GET",
        "/pc/api/sms/status",
        headers={"Authorization": "Bearer wrong-token"},
    )
    assert code == 403

    # Non-admin member user session rejected by RBAC (403)
    member_hdr = {"Authorization": f"Bearer {sms_server['member_token']}"}
    assert req("GET", "/pc/api/sms/status", headers=member_hdr)[0] == 403
    assert req("GET", "/pc/api/sms", headers=member_hdr)[0] == 403
    assert req("POST", "/pc/api/sms/ingest", body={"messages": []}, headers=member_hdr)[0] == 403

    # Accepted auth methods: X-PC-Local-Token, Bearer local-token, Bearer api-token, Tailscale login
    for hdr in [
        {"X-PC-Local-Token": sms_server["local_token"]},
        {"Authorization": f"Bearer {sms_server['local_token']}"},
        {"X-Forwarded-For": "203.0.113.10", "Authorization": f"Bearer {sms_server['api_token']}"},
        {"Tailscale-User-Login": "owner@example.com", "X-Forwarded-For": "100.64.0.2"},
    ]:
        code, data = req("GET", "/pc/api/sms/status", headers=hdr)
        assert code == 200
        assert data["ok"] is True


def test_sms_http_ingest_query_and_status_flow(sms_server):
    req = sms_server["req"]
    hdr = {"X-PC-Local-Token": sms_server["local_token"]}
    now_ms = int(time.time() * 1000)

    # Validation error on malformed payload
    code, err = req("POST", "/pc/api/sms/ingest", body={"messages": "not-a-list"}, headers=hdr)
    assert code == 400
    assert "error" in err

    # Ingest 1 transactional + 1 live OTP
    code, res = req(
        "POST",
        "/pc/api/sms/ingest",
        body={
            "messages": [
                {
                    "sender": "VM-PNBSMS",
                    "body": "Your A/c XX7890 debited INR 2,400.00 via UPI Ref 123456.",
                    "received_at_ms": now_ms - 10_000,
                    "is_otp": False,
                },
                {
                    "sender": "AX-GROWW",
                    "body": "654321 is your OTP to sign in to Groww.",
                    "received_at_ms": now_ms - 5_000,
                    "is_otp": True,
                },
            ]
        },
        headers=hdr,
    )
    assert code == 200
    assert res == {"ok": True, "inserted": 2, "duplicates": 0}

    # Re-ingest duplicates
    code, res_dup = req(
        "POST",
        "/pc/api/sms/ingest",
        body={
            "messages": [
                {
                    "sender": "VM-PNBSMS",
                    "body": "Your A/c XX7890 debited INR 2,400.00 via UPI Ref 123456.",
                    "received_at_ms": now_ms - 10_000,
                    "is_otp": False,
                }
            ]
        },
        headers=hdr,
    )
    assert code == 200
    assert res_dup == {"ok": True, "inserted": 0, "duplicates": 1}

    # Status shows 2 total, 1 active OTP
    code, st = req("GET", "/pc/api/sms/status", headers=hdr)
    assert code == 200
    assert st["total_count"] == 2
    assert st["active_otp_count"] == 1
    assert st["latest_received_at_ms"] == now_ms - 5_000

    # Default GET /pc/api/sms excludes OTP
    code, q1 = req("GET", "/pc/api/sms", headers=hdr)
    assert code == 200
    assert q1["count"] == 1
    assert q1["messages"][0]["sender"] == "VM-PNBSMS"

    # include_otp=true includes OTP
    code, q2 = req("GET", "/pc/api/sms?include_otp=true&q=" + urllib.parse.quote("654321"), headers=hdr)
    assert code == 200
    assert q2["count"] == 1
    assert q2["messages"][0]["is_otp"] is True

    # Invalid query params return 400
    code, _ = req("GET", "/pc/api/sms?days=abc", headers=hdr)
    assert code == 400
    code, _ = req("GET", "/pc/api/sms?limit=9999", headers=hdr)
    assert code == 400
