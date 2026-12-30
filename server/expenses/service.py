"""ExpenseService: ingest, dedupe/merge, health + notifications, background poller, confirm flow."""
from __future__ import annotations

import dataclasses
import datetime as dt
import json
import os
import re
import sys
import threading
import time
import traceback
from typing import Callable, Optional, Sequence
from zoneinfo import ZoneInfo

from . import cashew, collectors as C, parsers as P, split as S
from .categorizer import (GUESS_MEMORY, Guess, categorize, categorize_items, guess_category, item_key,
                          is_multi_category_merchant, learns_merchant_category, learns_merchant_title,
                          normalize_merchant, wallet_for_card)
from .clients import GmailClient, HeliumClient, WacliClient
from .db import ExpenseDB
from .money import fmt_display, fmt_rupees
from .splitwise import (DEFAULT_GROUP_NAME, HeliumSplitwiseTransport, SplitwiseClient, build_expense_payload,
                        ensure_config_slot)

IST = ZoneInfo("Asia/Kolkata")
CONFIG_PATH = os.path.join(os.path.expanduser("~"), ".config", "pc-control", "expenses.json")
DEFAULTS = {
    "lookback_days": 3,
    "fast_poll_seconds": 300,
    "browser_poll_hours": 6,
    "browser_poll_window": [8, 24],
    "trigger_cooldown_seconds": 600,
}
FAST_SOURCES = ("sms_bank_alerts", "gmail_bank_alerts", "swiggy_instamart", "amazon_now")
ALERT_SOURCES = ("sms_bank_alerts", "gmail_bank_alerts")
BROWSER_SOURCES = ("blinkit", "zepto")
ALL_SOURCES = FAST_SOURCES + BROWSER_SOURCES
GROCERY_GRACE_SECONDS = 30 * 60
MERGE_AMOUNT_TOLERANCE = 100       # paise
MERGE_WINDOW_SECONDS = 6 * 3600
DUPLICATE_WINDOW_SECONDS = 15 * 60  # SMS <-> email alerts for the same charge
ERROR_STATUSES = ("auth_expired", "parse_error", "needs_config", "error")
TRANSIENT_NOTIFY_AFTER = 3
SPLITWISE_CHECK_SECONDS = 12 * 3600


def _matches_merchant(source: str, merchant: str, amount_delta: int, time_delta: int) -> bool:
    if P.grocery_source_for_merchant(merchant) == source:
        return True
    # Plain Swiggy can also be a restaurant. Never defer it, and require a close, exact match.
    return (source == "swiggy_instamart" and "swiggy" in merchant.lower()
            and amount_delta == 0 and abs(time_delta) <= DUPLICATE_WINDOW_SECONDS)


def load_config(path: str | None = None) -> dict:
    cfg = dict(DEFAULTS)
    p = path or (os.environ.get("PCAPI_EXPENSES_CONFIG") or "").strip() or CONFIG_PATH
    try:
        with open(p) as f:
            user = json.load(f) or {}
        cfg.update({k: v for k, v in user.items() if k in DEFAULTS})
    except (OSError, ValueError):
        pass
    return cfg


def default_notifier(title: str, body: str, link: str | None = None, extra: dict | None = None):
    """Dry-run default: print only. Real pushes need an explicit notifier (pc-api passes its router;
    standalone scripts can pass pcnotify_notifier), so tests and dry runs can never reach the phone."""
    print(f"expenses (not pushed): {title} | {body}", file=sys.stderr)


def pcnotify_notifier(title: str, body: str, link: str | None = None, extra: dict | None = None):
    """Opt-in real push via ~/remote-pc/lib/pcnotify.py (Expenses category).
    That route has no extra data keys, so these pushes have no Log button."""
    sys.path.insert(0, os.path.join(os.path.expanduser("~"), "remote-pc", "lib"))
    import pcnotify  # type: ignore
    return pcnotify.notify("expenses", title, body, link=link)


def health_message(source: str, status: str, last_error: str | None) -> str:
    label = C.LABELS.get(source, source)
    if status == "auth_expired":
        if source in ("swiggy_instamart", "gmail_bank_alerts"):
            return "Gmail access expired. Re-authorize google-workspace-mcp for a.neekhar01@gmail.com."
        if source == "splitwise":
            return ("Splitwise is logged out. Log in at secure.splitwise.com in the Helium browser (or fix the "
                    "api_key in ~/.config/pc-control/splitwise.json), then tap Sync.")
        return f"{label} is logged out. Log in again in the Helium browser, then tap Sync."
    if status == "parse_error":
        return f"{label} changed its page or email layout; the parser needs a fix. {last_error or ''}".strip()
    if status == "needs_config":
        if source == "splitwise":
            return ("Splitwise is not connected: log in at secure.splitwise.com in Helium, or add an api_key to "
                    "~/.config/pc-control/splitwise.json.")
        return f"{label} needs setup. {last_error or ''}".strip()
    if status == "error":
        return f"{label} sync is failing: {last_error or 'unknown error'}"
    return ""


class ExpenseService:
    def __init__(self, db: ExpenseDB | None = None, *, gmail: GmailClient | None = None,
                 helium: HeliumClient | None = None, wacli: WacliClient | None = None,
                 splitwise: SplitwiseClient | None = None, notifier: Callable | None = None,
                 config: dict | None = None, now: Callable[[], float] = time.time):
        self.db = db or ExpenseDB()
        self.cfg = config or load_config()
        self.now = now
        self.notifier = notifier or default_notifier
        gmail = gmail or GmailClient()
        helium = helium or HeliumClient()
        wacli = wacli or WacliClient()
        # API key in splitwise.json wins; otherwise the logged-in helium session is used.
        self.splitwise = splitwise or SplitwiseClient(session_transport=HeliumSplitwiseTransport(helium))
        self._last_splitwise_check = 0.0
        self.collectors = {
            "amazon_now": C.AmazonNowCollector(wacli, helium),
            "swiggy_instamart": C.InstamartCollector(gmail),
            "gmail_bank_alerts": C.BankAlertCollector(gmail),
            "sms_bank_alerts": C.SmsAlertCollector(),
            "blinkit": C.BlinkitCollector(helium),
            "zepto": C.ZeptoCollector(helium),
        }
        self._sync_lock = threading.Lock()
        # A delayed receipt must not supersede a bank alert mid-confirmation (including Splitwise I/O).
        self._action_lock = threading.Lock()
        self._sms_kick_lock = threading.Lock()
        self._sms_kick_queued = False
        self._state_lock = threading.Lock()
        self._sync_state = {"running": False, "sources": [], "started_at": None, "finished_at": None,
                            "last_summary": None}
        self._trigger_last: dict[str, float] = {}
        self._trigger_pending: set[str] = set()
        self._last_fast = 0.0
        self._last_browser = 0.0
        self._stop = threading.Event()
        self._wake = threading.Event()
        self._thread: Optional[threading.Thread] = None
        try:
            ensure_config_slot()
        except OSError:
            pass

    # ------------------------------------------------------------ health
    def _set_health(self, source: str, status: str, error: str | None = None):
        now = int(self.now())
        row = self.db.one("SELECT * FROM collector_health WHERE source=?", (source,))
        fails = (row["consecutive_failures"] if row else 0) + 1 if status != "ok" else 0
        notified = row["notified_status"] if row else None
        with self.db.tx() as c:
            c.execute(
                "INSERT INTO collector_health(source,status,last_error,last_ok_at,last_run_at,status_since,"
                "consecutive_failures,notified_status) VALUES (?,?,?,?,?,?,?,?) ON CONFLICT(source) DO UPDATE SET "
                "status=excluded.status,last_error=excluded.last_error,"
                "last_ok_at=COALESCE(excluded.last_ok_at,collector_health.last_ok_at),"
                "last_run_at=excluded.last_run_at,"
                "status_since=CASE WHEN collector_health.status=excluded.status THEN collector_health.status_since "
                "ELSE excluded.status_since END,consecutive_failures=excluded.consecutive_failures",
                (source, status, (error or "")[:500] or None, now if status == "ok" else None, now, now, fails, notified))
        if status == "ok":
            if notified:
                with self.db.tx() as c:
                    c.execute("UPDATE collector_health SET notified_status=NULL WHERE source=?", (source,))
            return
        should = notified != status and (status != "error" or fails >= TRANSIENT_NOTIFY_AFTER)
        if should:
            self._notify(f"{C.LABELS.get(source, source)}: {status.replace('_', ' ').upper()}",
                         health_message(source, status, error))
            with self.db.tx() as c:
                c.execute("UPDATE collector_health SET notified_status=? WHERE source=?", (status, source))

    def _notify(self, title: str, body: str, extra: dict | None = None):
        try:
            self.notifier(title, body, "pccontrol://expenses", **({"extra": extra} if extra else {}))
        except Exception as e:  # notification failure must never break a sync
            print(f"expenses: notify failed: {type(e).__name__}: {e}", file=sys.stderr)

    def splitwise_health(self) -> dict:
        if not self.splitwise.configured():
            return {"status": "needs_config", "last_error": None}
        row = self.db.one("SELECT * FROM collector_health WHERE source='splitwise'")
        return {"status": row["status"] if row else "unknown", "last_error": row["last_error"] if row else None}

    def check_splitwise(self, force: bool = False) -> dict:
        """Read-only probe (get_group) that keeps Splitwise health fresh. -> group info or {"error"}."""
        if not self.splitwise.configured():
            return {"error": "not configured", "status": "needs_config"}
        try:
            g = self.splitwise.group_members(force=force)
        except P.CollectorError as e:
            self._set_health("splitwise", e.status, str(e))
            return {"error": str(e), "status": e.status}
        missing = [m["key"] for m in g["members"] if not m["id"]]
        if missing:
            err = f"Could not match {', '.join(missing)} in the Splitwise group"
            self._set_health("splitwise", "parse_error", err)
            return {**g, "error": err, "status": "parse_error"}
        self._set_health("splitwise", "ok")
        self._last_splitwise_check = self.now()
        return {**g, "error": None, "status": "ok"}

    def health(self) -> list[dict]:
        rows = {r["source"]: r for r in self.db.query("SELECT * FROM collector_health")}
        out = []
        for src in ALL_SOURCES + ("splitwise",):
            r = rows.get(src)
            if src == "splitwise":
                sw = self.splitwise_health()
                status, err = sw["status"], sw["last_error"]
            else:
                status = r["status"] if r else "unknown"
                err = r["last_error"] if r else None
            out.append({
                "source": src, "label": C.LABELS.get(src, src), "status": status, "last_error": err,
                "last_ok_at": r["last_ok_at"] if r else None, "last_run_at": r["last_run_at"] if r else None,
                "status_since": r["status_since"] if r else None,
                "message": health_message(src, status, err),
                "actionable": status in ERROR_STATUSES,
            })
        return out

    # ------------------------------------------------------------ sync
    def sync_state(self) -> dict:
        with self._state_lock:
            return dict(self._sync_state)

    def request_sync(self, sources: Sequence[str] | None = None, allow_browser: bool = True) -> dict:
        """Start a background sync (manual or triggered). -> {"started": bool, "sources": [...]}"""
        srcs = [s for s in (sources or ALL_SOURCES) if s in ALL_SOURCES]
        if not srcs:
            raise ValueError(f"unknown sources (one of: {', '.join(ALL_SOURCES)})")
        if self._sync_lock.locked():
            return {"started": False, "running": True, "sources": srcs}
        def run():
            self.sync(srcs, allow_browser)
            if allow_browser and set(srcs) == set(ALL_SOURCES):
                self.check_splitwise(force=True)  # manual "Sync all" also re-checks the Splitwise login

        t = threading.Thread(target=run, name="expenses-sync", daemon=True)
        t.start()
        return {"started": True, "running": True, "sources": srcs}

    def kick_sms(self) -> bool:
        """Called right after /pc/api/sms/ingest stores new SMS: parse them in the background now
        instead of waiting for the 5-min poll. Coalesces bursts into one queued run. -> queued?"""
        with self._sms_kick_lock:
            if self._sms_kick_queued:
                return False
            self._sms_kick_queued = True

        def run():
            with self._sync_lock:  # wait for any running sync, then take this burst's SMS in one pass
                with self._sms_kick_lock:
                    self._sms_kick_queued = False
                try:
                    self._sync_locked(["sms_bank_alerts"], allow_browser=False)
                except Exception:
                    traceback.print_exc()

        threading.Thread(target=run, name="expenses-sms-kick", daemon=True).start()
        return True

    def sync(self, sources: Sequence[str] | None = None, allow_browser: bool = True) -> dict:
        with self._sync_lock:
            return self._sync_locked(sources, allow_browser)

    def _sync_locked(self, sources: Sequence[str] | None, allow_browser: bool) -> dict:
        srcs = [s for s in (sources or ALL_SOURCES) if s in ALL_SOURCES]
        with self._state_lock:
            self._sync_state.update(running=True, sources=srcs, started_at=int(self.now()))
        summary = {"new": [], "merged": 0, "sources": {}}
        try:
            ctx = C.CollectContext(db=self.db, lookback_days=int(self.cfg["lookback_days"]),
                                   allow_browser=allow_browser, now=self.now)
            # Bank alerts first so grocery orders can merge with them in the same run.
            ordered = sorted(srcs, key=lambda s: 0 if s in ALERT_SOURCES else 1)
            for src in ordered:
                summary["sources"][src] = self._run_collector(src, ctx, summary)
            # After a final merchant poll, release unmatched alerts even on a collector error.
            # Delete the durable hold once so subsequent polls/restarts cannot repeat the push.
            with self.db.tx() as c:
                due = c.execute("SELECT expense_id,source FROM deferred_alerts WHERE release_at<=?",
                                (int(self.now()),)).fetchall()
                for row in due:
                    if row["source"] in srcs:
                        c.execute("DELETE FROM deferred_alerts WHERE expense_id=?", (row["expense_id"],))
                        summary["new"].append(row["expense_id"])
        finally:
            with self._state_lock:
                self._sync_state.update(running=False, finished_at=int(self.now()), last_summary={
                    "new": len(summary["new"]), "merged": summary["merged"],
                    "sources": summary["sources"]})
        self._notify_new(summary["new"])
        return summary

    def _run_collector(self, src: str, ctx: C.CollectContext, summary: dict) -> str:
        col = self.collectors[src]
        try:
            res = col.collect(ctx)
        except Exception as e:  # never let one collector crash the poller
            traceback.print_exc()
            res = C.CollectResult(error=P.CollectorError(f"{type(e).__name__}: {e}"))
        for alert in res.alerts:
            r = self.ingest_alert(alert)
            if not r["created"]:
                continue
            if r["status"] == "merged":
                summary["merged"] += 1
            elif r["deferred_source"]:
                self._trigger(r["deferred_source"])
            else:
                summary["new"].append(r["id"])
        for order in res.orders:
            r = self.ingest_order(order)
            if not r["created"]:
                continue
            if r["merged_alert"] is not None:
                summary["merged"] += 1
            if r["merged_alert"] in summary["new"]:
                summary["new"].remove(r["merged_alert"])
            elif r["already_notified"]:
                continue
            if r["status"] == "pending":
                summary["new"].append(r["id"])
        if res.error is not None:
            self._set_health(src, res.error.status, str(res.error))
            return res.error.status
        if res.skipped:
            return "skipped"
        self._set_health(src, "ok")
        return "ok"

    def _trigger(self, source: str):
        """A bank alert for a grocery merchant arrived: poll that merchant soon (rate-limited)."""
        last = self._trigger_last.get(source, 0.0)
        if self.now() - last < float(self.cfg["trigger_cooldown_seconds"]):
            return
        self._trigger_last[source] = self.now()
        self._trigger_pending.add(source)
        self._wake.set()

    def _notify_new(self, ids: list[int]):
        if not ids:
            return
        rows = self.db.query(
            f"SELECT * FROM pending_expenses WHERE id IN ({','.join('?' * len(ids))}) AND status='pending' "
            "AND id NOT IN (SELECT expense_id FROM deferred_alerts) ORDER BY occurred_at", tuple(ids))
        if not rows:
            return
        if len(rows) == 1:
            r = rows[0]
            what = "ready to split" if r["kind"] == "itemized" else "to log"
            g = self.suggest_category(r)
            label = _category_label(g.category, g.subcategory) + ("" if g.source == GUESS_MEMORY else " (guess)") \
                if g else ""
            # `expense_id` puts the Log button on the phone notification. FCM data values must be strings.
            self._notify(f"{r['merchant']} {fmt_display(r['total_paise'])} {what}",
                         " · ".join(x for x in (r["title"], label, "tap to review") if x),
                         {"expense_id": str(r["id"]), "expense_kind": r["kind"],
                          "amount": fmt_display(r["total_paise"]), "merchant": r["merchant"][:80],
                          "category": g.category if g else "", "subcategory": (g.subcategory or "") if g else ""})
        else:
            total = sum(r["total_paise"] for r in rows)
            self._notify(f"{len(rows)} new expenses to log",
                         f"{fmt_display(total)} across " + ", ".join(sorted({r['merchant'] for r in rows}))[:200])

    # ------------------------------------------------------------ poller
    def start(self) -> "ExpenseService":
        if self._thread is None:
            self._thread = threading.Thread(target=self._loop, name="expenses-poller", daemon=True)
            self._thread.start()
        return self

    def stop(self, timeout: float = 2.0):
        self._stop.set()
        self._wake.set()
        if self._thread:
            self._thread.join(timeout)

    def _browser_window_open(self) -> bool:
        start, end = self.cfg.get("browser_poll_window") or [0, 24]
        h = dt.datetime.fromtimestamp(self.now(), IST).hour
        return int(start) <= h < int(end)

    def _health_ok(self, source: str) -> bool:
        r = self.db.one("SELECT status FROM collector_health WHERE source=?", (source,))
        return r is None or r["status"] in ("ok", "unknown")

    def poll_once(self):
        """One scheduler tick: fast (no-browser) sources, triggered sources, periodic browser sources."""
        now = self.now()
        if now - self._last_fast >= float(self.cfg["fast_poll_seconds"]):
            self._last_fast = now
            # Amazon Now's helium visit only happens for freshly delivered orders, and not while
            # its session is known to be logged out (manual Sync retries those).
            self.sync(["sms_bank_alerts", "gmail_bank_alerts", "swiggy_instamart"], allow_browser=False)
            self.sync(["amazon_now"], allow_browser=self._health_ok("amazon_now"))
        # An immediate Blinkit/Zepto poll can precede delivery by several minutes.
        # Retry at the deadline instead of waiting for the six-hour browser poll.
        due = sorted(self._trigger_pending | {r["source"] for r in self.db.query(
            "SELECT DISTINCT source FROM deferred_alerts WHERE release_at<=?", (int(self.now()),))})
        if due:
            self._trigger_pending.clear()
            self.sync(due, allow_browser=True)
        if self._browser_window_open() and now - self._last_browser >= float(self.cfg["browser_poll_hours"]) * 3600:
            self._last_browser = now
            self.sync(list(BROWSER_SOURCES), allow_browser=True)
            if now - self._last_splitwise_check >= SPLITWISE_CHECK_SECONDS:
                self.check_splitwise(force=True)

    def _loop(self):
        self._stop.wait(20)  # let pc-api finish booting
        if not self._last_browser:
            self._last_browser = self.now() - float(self.cfg["browser_poll_hours"]) * 3600 + 1800
        while not self._stop.is_set():
            try:
                self.poll_once()
            except Exception:
                traceback.print_exc()
            self._wake.wait(60)
            self._wake.clear()

    # ------------------------------------------------------------ ingest
    def _rules(self):
        """Merchant rules, minus learned memory that must not apply: a learned category for a multi-category
        merchant (an old "blinkit -> Cat" confirmation) or a per-order title ("Bob's Bar" via District)."""
        out = []
        for r in self.db.rules():
            if r.source == "learned":
                if not learns_merchant_category(r.pattern):
                    continue
                if r.title and not learns_merchant_title(r.pattern):
                    r = dataclasses.replace(r, title=None)
            out.append(r)
        return out

    def _categorize(self, texts: list[str], card: str | None, payment_label: str | None):
        rules = self._rules()
        wallets = self.db.wallet_names()
        res = categorize(texts, rules, card_last4=card, payment_label=payment_label, wallets=wallets)
        if res.wallet_reason == "default" and res.title:
            # Fall back to the wallet history of the chosen title (e.g. "Groceries" -> CC: 7001 Amazon).
            hist = categorize([res.title], [r for r in rules if r.source == "history"], wallets=wallets)
            if hist.wallet_reason == "rule":
                res.wallet, res.wallet_reason = hist.wallet, "history"
        return res

    def _default_members(self, name: str) -> tuple[list[str], str, bool]:
        learned = self.db.item_rule(item_key(name))
        if learned:
            try:
                ms = S.members_for_rule(learned["rule"], learned["members"])
                return ms, learned["rule"], True
            except ValueError:
                pass
        return list(S.MEMBERS), S.RULE_SHARED, False

    def ingest_order(self, order: P.ParsedOrder) -> dict:
        with self._action_lock:
            return self._ingest_order(order)

    def _ingest_order(self, order: P.ParsedOrder) -> dict:
        key = f"{order.source}:{order.order_id}"
        existing = self.db.one("SELECT id,status FROM pending_expenses WHERE dedupe_key=?", (key,))
        if existing:
            return {"id": existing["id"], "status": existing["status"], "created": False}
        cat = self._categorize([order.merchant], order.card_last4, order.payment_label)
        alert = self._find_merge_alert(order)
        wallet, reason = cat.wallet, cat.wallet_reason
        card = order.card_last4 or (alert["card_last4"] if alert is not None else None)
        if alert is not None and reason not in ("card", "payment_label"):
            w = wallet_for_card(alert["card_last4"], self.db.wallet_names())
            if w:
                wallet, reason, card = w, "bank_alert", alert["card_last4"]
        now = int(self.now())
        occurred = order.occurred_at or (alert["occurred_at"] if alert is not None else now)
        with self.db.tx() as c:
            cur = c.execute(
                "INSERT INTO pending_expenses(dedupe_key,source,kind,merchant,order_ref,title,occurred_at,total_paise,"
                "cashback_paise,refund_paise,fees_json,card_last4,payment_label,merchant_raw,category,subcategory,"
                "wallet,wallet_reason,status,raw_json,created_at,updated_at) "
                "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,'pending',?,?,?)",
                (key, order.source, "itemized", order.merchant, order.order_id, cat.title or order.merchant,
                 occurred, order.total_paise, order.cashback_paise, order.refund_paise,
                 json.dumps([{"label": label, "amount_paise": a} for label, a in order.fees]),
                 card, order.payment_label, order.merchant, cat.category, cat.subcategory, wallet, reason,
                 json.dumps(order.to_dict())[:20000], now, now))
            eid = cur.lastrowid
            for pos, it in enumerate(order.items):
                ms, _rule, _learned = self._default_members(it.name)
                c.execute(
                    "INSERT INTO expense_items(expense_id,position,name,item_key,quantity,unit_label,amount_paise,"
                    "mrp_paise,members_json) VALUES (?,?,?,?,?,?,?,?,?)",
                    (eid, pos, it.name[:300], item_key(it.name), it.quantity, it.unit_label[:60], it.amount_paise,
                     it.mrp_paise, json.dumps(ms)))
            status = "pending"
            already_notified = False
            if alert is not None:
                held = c.execute("DELETE FROM deferred_alerts WHERE expense_id=?", (alert["id"],)).rowcount
                already_notified = not held
                if alert["status"] == "pending":
                    c.execute("UPDATE pending_expenses SET status='merged',merged_into=?,updated_at=? WHERE id=?",
                              (eid, now, alert["id"]))
                else:
                    # Keep the receipt for dedupe without reopening a confirmed or ignored charge.
                    status = "merged"
                    c.execute("UPDATE pending_expenses SET status='merged',merged_into=? WHERE id=?",
                              (alert["id"], eid))
        return {"id": eid, "status": status, "created": True, "already_notified": already_notified,
                "merged_alert": alert["id"] if alert is not None else None}

    def _merge_candidates(self, amount: int, timestamp: int):
        # Prefer exact amounts over rounded matches, then the closest transaction time.
        return self.db.query(
            "SELECT * FROM pending_expenses WHERE status IN ('pending','confirmed','ignored') "
            "AND total_paise BETWEEN ? AND ? AND occurred_at BETWEEN ? AND ? "
            "ORDER BY ABS(total_paise-?), ABS(occurred_at-?), id DESC",
            (amount - MERGE_AMOUNT_TOLERANCE, amount + MERGE_AMOUNT_TOLERANCE,
             timestamp - MERGE_WINDOW_SECONDS, timestamp + MERGE_WINDOW_SECONDS, amount, timestamp))

    def _find_merge_alert(self, order: P.ParsedOrder):
        rows = self._merge_candidates(order.total_paise, order.occurred_at or int(self.now()))
        for r in rows:
            if r["kind"] != "simple":
                continue
            if order.card_last4 and r["card_last4"] and r["card_last4"] != order.card_last4:
                continue
            if not _matches_merchant(order.source, r["merchant_raw"] or "", order.total_paise - r["total_paise"],
                                     order.occurred_at - r["occurred_at"]):
                continue
            if r["status"] != "pending" and self.db.one(
                    "SELECT 1 FROM pending_expenses WHERE kind='itemized' AND merged_into=?", (r["id"],)):
                continue  # a handled charge can absorb only one receipt
            return r
        return None

    def ingest_alert(self, alert: P.ParsedAlert) -> dict:
        key = f"sms:{alert.message_id}" if alert.source == "sms_bank_alerts" else f"alert:{alert.message_id}"
        existing = self.db.one("SELECT id,status FROM pending_expenses WHERE dedupe_key=?", (key,))
        if existing:
            return {"id": existing["id"], "status": existing["status"], "created": False}
        now = int(self.now())
        merged_into = None
        cat = self._categorize([alert.merchant_raw], alert.card_last4, None)
        wallet_names = self.db.wallet_names()
        if alert.wallet and alert.wallet in wallet_names:
            alert_wallet, wallet_reason = alert.wallet, "account"
        else:
            alert_wallet, wallet_reason = cat.wallet, cat.wallet_reason
        # 1) Same charge already captured as an itemized grocery order?
        grocery = P.grocery_source_for_merchant(alert.merchant_raw)
        cands = self._merge_candidates(alert.amount_paise, alert.occurred_at)
        for r in cands:
            if (r["kind"] == "itemized"
                    and _matches_merchant(r["source"], alert.merchant_raw, r["total_paise"] - alert.amount_paise,
                                          r["occurred_at"] - alert.occurred_at)
                    and (not r["card_last4"] or not alert.card_last4 or r["card_last4"] == alert.card_last4)):
                # A new charge hours later can have exactly the same price. Once paired,
                # only accept repeats of the original bank alert within its dedupe window.
                prior = self.db.one("SELECT occurred_at,total_paise,card_last4 FROM pending_expenses "
                                    "WHERE kind='simple' AND merged_into=? ORDER BY id LIMIT 1", (r["id"],))
                if prior and (abs(prior["occurred_at"] - alert.occurred_at) > DUPLICATE_WINDOW_SECONDS
                              or prior["total_paise"] != alert.amount_paise
                              or prior["card_last4"] != alert.card_last4):
                    continue
                merged_into = r["id"]
                if r["status"] == "pending" and r["wallet_reason"] not in ("card", "payment_label"):
                    w = wallet_for_card(alert.card_last4, self.db.wallet_names())
                    if w:
                        with self.db.tx() as c:
                            c.execute("UPDATE pending_expenses SET wallet=?,wallet_reason='bank_alert',card_last4=?,"
                                      "updated_at=? WHERE id=? AND status='pending'", (w, alert.card_last4, now, r["id"]))
                break
            # 2) Duplicate alert for the same charge: exact amount + same card/wallet within 15 min.
            #    Across channels (SMS vs email) merchant strings differ ("AMAZON PAY IN G" vs
            #    "AMAZON PAY IN GROCERY"), so only same-channel repeats also need the same merchant.
            if r["kind"] == "simple" and r["total_paise"] == alert.amount_paise and \
                    r["card_last4"] == alert.card_last4 and (alert.card_last4 or r["wallet"] == alert_wallet) and \
                    abs(r["occurred_at"] - alert.occurred_at) <= DUPLICATE_WINDOW_SECONDS and \
                    grocery == P.grocery_source_for_merchant(r["merchant_raw"]) and \
                    (grocery or r["source"] != alert.source or
                     normalize_merchant(r["merchant_raw"]) == normalize_merchant(alert.merchant_raw)):
                merged_into = r["id"]
                break
        title = cat.title or _clean_title(alert.merchant_raw)
        with self.db.tx() as c:
            cur = c.execute(
                "INSERT INTO pending_expenses(dedupe_key,source,kind,merchant,order_ref,title,occurred_at,total_paise,"
                "card_last4,merchant_raw,category,subcategory,wallet,wallet_reason,status,merged_into,raw_json,"
                "created_at,updated_at) VALUES (?,?,'simple',?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                (key, alert.source, _clean_title(alert.merchant_raw), alert.message_id, title, alert.occurred_at,
                 alert.amount_paise, alert.card_last4, alert.merchant_raw, cat.category, cat.subcategory, alert_wallet,
                 wallet_reason, "merged" if merged_into else "pending", merged_into,
                 json.dumps({"bank": alert.bank, "merchant_raw": alert.merchant_raw}), now, now))
            if grocery and not merged_into:
                c.execute("INSERT INTO deferred_alerts(expense_id,source,release_at) VALUES (?,?,?)",
                          (cur.lastrowid, grocery, now + GROCERY_GRACE_SECONDS))
        return {"id": cur.lastrowid, "status": "merged" if merged_into else "pending", "created": True,
                "merged_into": merged_into, "deferred_source": grocery if not merged_into else None}

    def suggest_category(self, row, tree: list[dict] | None = None,
                         items: Sequence[tuple[str, int]] | None = None) -> Optional[Guess]:
        """Category to prefill / log with: for an itemized order from a multi-category app, the dominant item
        category by spend (cat food -> Cat); else the rule matched at ingest, a rule learned since, or a guess.
        Guesses are never written to the row or to merchant memory, so they stay distinguishable.
        `items` are (name, amount_paise); omitted -> read from the DB."""
        tree = self.db.categories_tree() if tree is None else tree
        subs = {c["name"]: c["subcategories"] for c in tree}
        merchant = row["merchant_raw"] or row["merchant"]
        if items is None:
            items = [(r["name"], r["amount_paise"]) for r in self.db.query(
                "SELECT name,amount_paise FROM expense_items WHERE expense_id=? ORDER BY position", (row["id"],))]
        if items and (row["kind"] == "itemized" or is_multi_category_merchant(merchant)):
            by_items = categorize_items(items, tree)
            if by_items:
                return by_items
        remembered = row if row["category"] else None
        if remembered is None and learns_merchant_category(merchant):
            rule = self.db.learned_rule(merchant)
            remembered = {"category": rule.category, "subcategory": rule.subcategory} if rule else None
        # Skip memory that points at a category since removed from Cashew: logging with it would be rejected.
        if remembered and (not subs or remembered["category"] in subs):
            sub = remembered["subcategory"]
            return Guess(remembered["category"], sub if sub in subs.get(remembered["category"], [sub]) else None,
                         GUESS_MEMORY)
        hour = dt.datetime.fromtimestamp(row["occurred_at"], IST).hour if row["occurred_at"] else None
        return guess_category([row["merchant_raw"], row["merchant"], row["title"]],
                              tree, items=items, hour=hour)

    # ------------------------------------------------------------ read models
    def _items(self, eid: int) -> list[dict]:
        out = []
        for r in self.db.query("SELECT * FROM expense_items WHERE expense_id=? ORDER BY position", (eid,)):
            raw = json.loads(r["members_json"] or "[]") or S.MEMBERS
            try:
                order = S.participant_order(S.MEMBERS, raw)
                ms = S.normalize_members(raw, order)
            except ValueError:
                order, ms = list(S.MEMBERS), list(S.MEMBERS)
            learned = self.db.item_rule(r["item_key"]) is not None
            out.append({"id": r["id"], "name": r["name"], "quantity": r["quantity"], "unit_label": r["unit_label"],
                        "amount_paise": r["amount_paise"], "mrp_paise": r["mrp_paise"], "members": ms,
                        "rule": S.rule_for_members(ms, order), "learned": learned})
        return out

    def expense_payload(self, row, tree: list[dict] | None = None) -> dict:
        items = self._items(row["id"]) if row["kind"] == "itemized" else []
        fees = json.loads(row["fees_json"] or "[]")
        split_items = [(i["amount_paise"], i["members"]) for i in items] or [(row["total_paise"], [S.SELF])]
        preview = S.split_expense(split_items, row["total_paise"], cashback=row["cashback_paise"],
                                  refund=row["refund_paise"])
        guess = self.suggest_category(row, tree, [(i["name"], i["amount_paise"]) for i in items])
        return {
            "id": row["id"], "kind": row["kind"], "source": row["source"],
            "source_label": C.LABELS.get(row["source"], row["source"]),
            "merchant": row["merchant"], "order_ref": row["order_ref"],
            "title": _title_for(row, guess.category if guess else None),
            "occurred_at": row["occurred_at"], "total_paise": row["total_paise"],
            "cashback_paise": row["cashback_paise"], "refund_paise": row["refund_paise"],
            "net_paise": preview["net_total"], "items_subtotal_paise": sum(i["amount_paise"] for i in items),
            "fees": fees, "card_last4": row["card_last4"], "payment_label": row["payment_label"],
            "merchant_raw": row["merchant_raw"], "category": guess.category if guess else None,
            "subcategory": guess.subcategory if guess else None,
            "category_source": guess.source if guess else None,
            "wallet": row["wallet"], "wallet_reason": row["wallet_reason"], "status": row["status"],
            "items": items, "split_preview": preview["shares"],
        }

    def pending(self) -> dict:
        rows = self.db.query(
            "SELECT * FROM pending_expenses WHERE status='pending' "
            "AND id NOT IN (SELECT expense_id FROM deferred_alerts WHERE release_at>?) "
            "ORDER BY occurred_at DESC LIMIT 200", (int(self.now()),))
        tree = self.db.categories_tree()
        return {"expenses": [self.expense_payload(r, tree) for r in rows], "health": self.health(),
                "sync": self.sync_state(), "ts": int(self.now())}

    def meta(self) -> dict:
        sw = {"configured": self.splitwise.configured(), "mode": self.splitwise.mode,
              "group_id": self.splitwise.group_id, "group_name": DEFAULT_GROUP_NAME,
              "status": self.splitwise_health()["status"], "error": None}
        members = [{"key": k, "name": k.title(), "splitwise_id": None} for k in S.MEMBERS]
        if sw["configured"]:
            g = self.check_splitwise()
            sw["status"], sw["error"] = g["status"], g.get("error")
            if g.get("members"):
                sw["group_name"] = g["group_name"]
                members = [{"key": m["key"], "name": m["name"] or m["key"].title(), "splitwise_id": m["id"]}
                           for m in g["members"]]
        return {"categories": self.db.categories_tree(), "wallets": self.db.wallet_names(),
                "members": members, "self_member": S.SELF, "splitwise": sw}

    def splitwise_people(self, force: bool = False) -> tuple[int, dict]:
        """GET /pc/api/expenses/splitwise/people: the flat's group, other Splitwise groups and all friends."""
        if not self.splitwise.configured():
            return 409, {"error": "Splitwise is not configured", "code": "NEEDS_CONFIG",
                         "message": health_message("splitwise", "needs_config", None)}
        try:
            people = self.splitwise.people(force=force)
        except P.CollectorError as e:
            self._set_health("splitwise", e.status, str(e))
            return 502, {"error": str(e), "code": e.status.upper(), "message": health_message("splitwise", e.status,
                                                                                            str(e))}
        self._set_health("splitwise", "ok")
        return 200, {**people, "self_member": S.SELF, "ts": int(self.now())}

    # ------------------------------------------------------------ actions
    def ignore(self, eid: int) -> tuple[int, dict]:
        with self._action_lock:
            return self._ignore(eid)

    def _ignore(self, eid: int) -> tuple[int, dict]:
        row = self.db.one("SELECT id,status FROM pending_expenses WHERE id=?", (int(eid),))
        if not row:
            return 404, {"error": "expense not found"}
        if row["status"] == "confirmed":
            return 409, {"error": "already confirmed"}
        if row["status"] == "merged":
            return 409, {"error": "expense is merged"}
        with self.db.tx() as c:
            c.execute("DELETE FROM deferred_alerts WHERE expense_id=?", (eid,))
            c.execute("UPDATE pending_expenses SET status='ignored',updated_at=? WHERE id=?", (int(self.now()), eid))
        return 200, {"ok": True, "id": int(eid), "status": "ignored"}

    def confirm(self, eid: int, body: dict) -> tuple[int, dict]:
        with self._action_lock:
            return self._confirm(eid, body)

    def _confirm(self, eid: int, body: dict) -> tuple[int, dict]:
        row = self.db.one("SELECT * FROM pending_expenses WHERE id=?", (int(eid),))
        if not row:
            return 404, {"error": "expense not found"}
        if row["status"] == "confirmed":
            return 200, {"ok": True, "already_confirmed": True, "id": row["id"], "cashew_url": row["cashew_url"],
                         "cashew_edit_url": row["cashew_edit_url"], "ayush_share_paise": row["ayush_share_paise"],
                         "merchant": row["merchant"], "title": row["title"], "category": row["category"],
                         "subcategory": row["subcategory"], "category_guessed": False,
                         "splitwise": {"posted": bool(row["splitwise_expense_id"]),
                                       "expense_id": row["splitwise_expense_id"]}}
        if row["status"] not in ("pending",):
            why = {"merged": "Already part of another expense in the queue", "ignored": "This expense was ignored"}
            return 409, {"error": f"expense is {row['status']}", "message": why.get(row["status"], row["status"])}
        if not isinstance(body, dict):
            return 400, {"error": "body must be an object"}

        # --- category / wallet validation against the seeded Cashew reference data
        category = str(body.get("category") or "").strip() or None
        subcategory = str(body.get("subcategory") or "").strip() or None
        suggested = self.suggest_category(row)
        if not category and suggested:
            # Omitted/empty -> merchant memory or guess. An explicit category owns its subcategory (omitted -> none).
            category, subcategory = suggested.category, subcategory or suggested.subcategory
        # An unchanged guess is not a decision by the user, so it must not become merchant memory.
        guessed = suggested is not None and suggested.source != GUESS_MEMORY and \
            (category, subcategory) == (suggested.category, suggested.subcategory)
        wallet = str(body.get("wallet") or row["wallet"] or "").strip()
        title = str(body.get("title") or _title_for(row, category) or "").strip()[:120] or row["merchant"]
        tree = {c["name"]: c["subcategories"] for c in self.db.categories_tree()}
        if not category or category not in tree:
            return 400, {"error": "category must be one of the Cashew categories"}
        if subcategory and subcategory not in tree[category]:
            return 400, {"error": f"subcategory must belong to {category}"}
        if wallet not in self.db.wallet_names():
            return 400, {"error": "wallet must be one of the Cashew accounts"}

        # --- assignments. Participants default to the flat (Ayush/Shivam/Vansh); any Splitwise friend joins as
        # "sw:<id>". Simple expenses split equally between `members` (÷N) or by explicit `shares` (paise).
        items = self._items(row["id"]) if row["kind"] == "itemized" else []
        bulk = bool(items) and not body.get("items") and bool(body.get("members"))
        custom = body.get("shares")
        try:
            if custom is not None and not isinstance(custom, dict):
                raise ValueError("shares must be an object of member -> paise")
            raw_items = body.get("items") or []
            if not isinstance(raw_items, list) or not all(isinstance(a, dict) for a in raw_items):
                raise ValueError("items[] entries must be objects")
            participants = body.get("participants")
            if participants is not None and not isinstance(participants, list):
                raise ValueError("participants must be a list of member keys")
            members_in = body.get("members")
            if members_in is not None and not isinstance(members_in, list):
                raise ValueError("members must be a list of member keys")
            order = S.participant_order(participants if participants else S.MEMBERS, members_in,
                                        *(a.get("members") or () for a in raw_items), (custom or {}).keys())
            if bulk:  # one assignment for the whole order (the notification's Log button: all self)
                members = S.normalize_members(members_in, order)
                for it in items:
                    it["members"] = members
            elif items:
                overrides = {int(a.get("id")): S.normalize_members(a.get("members"), order) for a in raw_items}
                for it in items:
                    if it["id"] in overrides:
                        it["members"] = overrides[it["id"]]
            split_items = [(it["amount_paise"], it["members"]) for it in items] or \
                [(row["total_paise"], S.normalize_members(members_in or [S.SELF], order))]
            if custom is not None:
                res = S.split_custom(custom, row["total_paise"], cashback=row["cashback_paise"],
                                     refund=row["refund_paise"], order=order, items=split_items)
            else:
                res = S.split_expense(split_items, row["total_paise"], cashback=row["cashback_paise"],
                                      refund=row["refund_paise"], order=order)
            group_id = body.get("group_id")
            if group_id is not None and (isinstance(group_id, bool) or not isinstance(group_id, int)
                                         or not 0 <= group_id < 10 ** 12):
                raise ValueError("group_id must be a Splitwise group id, or 0 for friends outside a group")
        except (TypeError, ValueError) as e:
            return 400, {"error": str(e)}
        shares = res["shares"]
        names = _member_names(body.get("names"), order)
        others_owe = any(v > 0 for k, v in shares.items() if k != S.SELF)
        post = bool(body.get("post_to_splitwise")) and others_owe
        involved = {k for k, v in shares.items() if v > 0}
        if post and any(S.is_guest(k) for k in involved):
            return 400, {"error": "guests are not on Splitwise",
                         "message": "Pick Splitwise friends for everyone, or turn off Post to Splitwise"}
        if group_id is None:  # the flat's group when only flatmates owe, otherwise a plain friends expense
            group_id = self.splitwise.group_id if involved <= set(S.MEMBERS) else 0
        details = build_details(row, items, res, names, custom=custom is not None)

        # --- Splitwise (before marking confirmed, so a failure can be retried)
        sw_id = row["splitwise_expense_id"]
        if post and not sw_id:
            if not self.splitwise.configured():
                return 409, {"error": "Splitwise is not configured", "code": "NEEDS_CONFIG",
                             "message": health_message("splitwise", "needs_config", None)}
            try:
                g = self.splitwise.group_members()
                payload = build_expense_payload(group_id, f"{row['merchant']} · {title}", details,
                                                row["occurred_at"], res["net_total"], shares, g["ids"])
                exp = self.splitwise.create_expense(payload)
                sw_id = str(exp.get("id") or "")
                self._set_health("splitwise", "ok")
            except ValueError as e:
                return 400, {"error": f"Splitwise payload invalid: {e}"}
            except P.CollectorError as e:
                self._set_health("splitwise", e.status, str(e))
                return 502, {"error": str(e), "code": e.status.upper()}
            with self.db.tx() as c:
                c.execute("UPDATE pending_expenses SET splitwise_expense_id=?,updated_at=? WHERE id=?",
                          (sw_id, int(self.now()), row["id"]))

        # --- learn
        # A whole-order assignment or explicit ₹ shares say nothing about the individual items, and a split with
        # someone outside the flat is a one-off (the next order defaults to the flat again).
        if not bulk and custom is None:
            for it in items:
                if set(it["members"]) <= set(S.MEMBERS):
                    self.db.learn_item_rule(item_key(it["name"]), it["name"], S.rule_for_members(it["members"]),
                                            it["members"])
        merchant_key = row["merchant_raw"] or row["merchant"]
        # Quick-commerce / marketplace / dining-aggregator merchants never get merchant memory: one cat-food order
        # must not turn every Blinkit order into Cat, and one District bill must not title the next "Bob's Bar".
        if not guessed and learns_merchant_category(merchant_key):
            self.db.learn_merchant_rule(merchant_key, category, subcategory, wallet,
                                        title if learns_merchant_title(merchant_key) else None)

        # --- Cashew App Links (Ayush's net share only)
        mine = shares.get(S.SELF, 0)
        links = {"add": None, "edit": None}
        if mine > 0:
            links = cashew.build_links(mine, title, category, subcategory, wallet, details, row["occurred_at"])
        now = int(self.now())
        with self.db.tx() as c:
            c.execute("DELETE FROM deferred_alerts WHERE expense_id=?", (eid,))
            for it in items:
                c.execute("UPDATE expense_items SET members_json=? WHERE id=?", (json.dumps(it["members"]), it["id"]))
            c.execute(
                "UPDATE pending_expenses SET status='confirmed',category=?,subcategory=?,wallet=?,title=?,"
                "ayush_share_paise=?,confirm_json=?,cashew_url=?,cashew_edit_url=?,confirmed_at=?,updated_at=? "
                "WHERE id=?",
                (category, subcategory, wallet, title, mine,
                 json.dumps({"shares": shares, "post_to_splitwise": post, "group_id": group_id,
                             "participants": order, "names": names, "custom_shares": custom is not None}),
                 links["add"], links["edit"], now, now, row["id"]))
        return 200, {"ok": True, "id": row["id"], "shares": shares, "ayush_share_paise": mine,
                     "participants": order, "names": names, "group_id": group_id,
                     "net_paise": res["net_total"], "cashew_url": links["add"], "cashew_edit_url": links["edit"],
                     "merchant": row["merchant"], "title": title, "category": category, "subcategory": subcategory,
                     "category_guessed": guessed,
                     "splitwise": {"posted": bool(sw_id), "expense_id": sw_id or None}}


def _category_label(category: str | None, subcategory: str | None) -> str:
    return " · ".join(x for x in (category, subcategory) if x)


def _clean_title(raw: str) -> str:
    s = re.sub(r"^(upi[_ -]+|pos[_ -]+)", "", str(raw or "").strip(), flags=re.I)
    s = re.sub(r"[_*]+", " ", s)
    s = re.sub(r"\s+", " ", s).strip()
    return s.title()[:80] if s.isupper() or s.islower() else s[:80]


def _member_names(raw, order: Sequence[str]) -> dict[str, str]:
    """Display names for the details text: client-supplied names (display only), else the flat's names."""
    names = {m: m.title() for m in S.MEMBERS}
    if isinstance(raw, dict):
        for k, v in raw.items():
            key = str(k or "").strip().lower()
            label = re.sub(r"\s+", " ", str(v or "")).strip()[:40]
            if key in order and label:
                names[key] = label
    def fallback(m: str) -> str:
        if m.startswith(S.FRIEND_PREFIX):
            return f"Friend {m[len(S.FRIEND_PREFIX):]}"
        if S.is_guest(m):
            return f"Guest {m[len(S.GUEST_PREFIX):]}"
        return m

    return {m: names.get(m) or fallback(m) for m in order}


def _title_for(row, category: str | None) -> str:
    """A grocery app's order titled by the built-in "Groceries" rule takes its real category's name when the
    items say otherwise (a cat-food run is "Cat", not "Groceries")."""
    title = row["title"]
    if row["kind"] == "itemized" and title == "Groceries" and category and category != "Groceries":
        return category
    return title


def build_details(row, items: list[dict], res: dict, names: dict[str, str] | None = None,
                  custom: bool = False) -> str:
    """Itemized breakdown shared by the Splitwise `details` and the Cashew `notes`."""
    shares = res["shares"]
    order = list(shares)
    names = names or _member_names(None, order)
    lines = [f"{row['merchant']}" + (f" · {row['order_ref']}" if row["order_ref"] else "")]
    for it in items:
        rule = S.rule_for_members(it["members"], order)
        if custom:
            who = ""
        elif rule == S.RULE_SHARED:
            who = f"÷{len(order)}"
        elif rule == S.RULE_SELF:
            who = "me"
        else:
            who = "+".join(names.get(m, m) for m in it["members"])
        qty = f" ×{it['quantity']}" if int(it["quantity"] or 1) > 1 else ""
        lines.append(f"{it['name'][:60]}{qty} {fmt_display(it['amount_paise'])}" + (f" ({who})" if who else ""))
    for fee in json.loads(row["fees_json"] or "[]"):
        lines.append(f"{fee['label']} {fmt_display(fee['amount_paise'])}")
    if row["cashback_paise"]:
        lines.append(f"Cashback {fmt_display(row['cashback_paise'])} (not deducted)")
    if row["refund_paise"]:
        lines.append(f"Refund -{fmt_display(row['refund_paise'])}")
    lines.append(f"Paid {fmt_display(res['paid_total'])} · Net {fmt_display(res['net_total'])}")
    lines.append(" · ".join(f"{names.get(m, m)} {fmt_display(v)}" for m, v in shares.items() if v))
    return "\n".join(lines)
