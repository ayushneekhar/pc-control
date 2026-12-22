#!/usr/bin/env python3
"""CLI helper to query synced financial SMS (and active temporary OTPs) directly from SQLite.

Usage examples:
  sms-query --days 7
  sms-query --q "HDFC debited" --days 30
  sms-query --sender VM-PNBSMS --limit 20
  sms-query --otp --limit 5
  sms-query --status --json
"""
import argparse
import datetime
import json
import os
import sys
import time

_SERVER_DIR = os.path.dirname(os.path.realpath(__file__))
if _SERVER_DIR not in sys.path:
    sys.path.insert(0, _SERVER_DIR)

import sms as sms_mod  # noqa: E402


def _fmt_ts(ms: int | None) -> str:
    if ms is None:
        return "never"
    dt = datetime.datetime.fromtimestamp(ms / 1000.0).astimezone()
    return dt.strftime("%Y-%m-%d %H:%M:%S")


def build_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(
        prog="sms-query",
        description="Query synced financial SMS and temporary OTPs from ~/.local/state/pc-control/sms.db",
    )
    p.add_argument("--days", type=int, default=30, help="Lookback window in days (default: 30; 0 = all)")
    p.add_argument("--q", type=str, default=None, help="FTS5 search query over sender and body")
    p.add_argument("--sender", type=str, default=None, help="Filter by sender (case-insensitive substring)")
    p.add_argument("--otp", action="store_true", help="Include active temporary OTP messages")
    p.add_argument("--limit", type=int, default=50, help="Maximum results to return (default: 50)")
    p.add_argument("--json", action="store_true", dest="as_json", help="Emit machine-readable JSON")
    p.add_argument("--status", action="store_true", help="Show sync database status summary")
    p.add_argument("--db", type=str, default=None, help="Override SQLite DB path")
    return p


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    store = sms_mod.SmsStore(db_path=args.db)

    if args.status:
        st = store.status()
        if args.as_json:
            print(json.dumps(st, ensure_ascii=False, indent=2))
        else:
            print(
                f"Total SMS: {st['total_count']} | "
                f"Latest: {_fmt_ts(st['latest_received_at_ms'])} | "
                f"Active OTPs: {st['active_otp_count']}"
            )
        return 0

    try:
        msgs = store.query(
            q=args.q,
            sender=args.sender,
            days=args.days,
            include_otp=bool(args.otp),
            limit=args.limit,
        )
    except ValueError as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 2

    if args.as_json:
        print(json.dumps({"ok": True, "count": len(msgs), "messages": msgs}, ensure_ascii=False, indent=2))
        return 0

    if not msgs:
        print("No matching SMS messages.")
        return 0

    now_ms = int(time.time() * 1000)
    for m in msgs:
        ts = _fmt_ts(m["received_at_ms"])
        tag = ""
        if m.get("is_otp"):
            exp = m.get("expires_at_ms")
            if exp is not None:
                rem_s = max(0, (exp - now_ms) // 1000)
                tag = f" [OTP · {rem_s // 60}m{rem_s % 60:02d}s left]"
            else:
                tag = " [OTP]"
        body = " ".join(str(m["body"]).splitlines()).strip()
        print(f"[{ts}] {m['sender']}{tag}: {body}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
