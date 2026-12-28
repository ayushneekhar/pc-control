"""Collectors: fetch raw data (wacli, Gmail, helium-pilot) and hand it to the pure parsers.

Each collector returns a ``CollectResult`` with whatever it parsed plus the first error it hit, so
one broken order never hides the others and one broken collector never stops the rest.
"""
from __future__ import annotations

import datetime as dt
import json
import os
import re
import sqlite3
import time
from dataclasses import dataclass, field
from typing import Callable, Optional

from . import parsers as P
from .clients import GmailClient, HeliumClient, WacliClient, gmail_body, gmail_epoch, gmail_headers

AMAZON_NOW_JID = "918061770104@s.whatsapp.net"
AMAZON_ORDER_URL = "https://www.amazon.in/gp/your-account/order-details?orderID={oid}"
BLINKIT_ORDERS_URL = "https://blinkit.com/account/orders"
ZEPTO_ORDERS_URL = "https://www.zepto.com/account/orders"
ZEPTO_ORDER_URL = "https://www.zepto.com/order/{oid}"
INSTAMART_QUERY = 'from:noreply@swiggy.in subject:(Instamart) newer_than:{days}d'
BANK_ALERT_SENDERS = (
    "alerts@yes.bank.in", "credit_cards@icici.bank.in", "hsbc@hsbc.bank.in", "alerts@mail.hsbc.bank.in",
    "onlinesbicard@sbicard.com", "creditcard@pnbmail.bank.in", "alerts@pnb.bank.in",
)
BANK_QUERY = "from:({senders}) newer_than:{days}d -subject:statement"
MAX_BROWSER_ORDERS_PER_RUN = 8
SEEN_LIMIT = 600

LABELS = {
    "amazon_now": "Amazon Now",
    "swiggy_instamart": "Swiggy Instamart",
    "blinkit": "Blinkit",
    "zepto": "Zepto",
    "gmail_bank_alerts": "Bank alerts (Gmail)",
    "sms_bank_alerts": "Bank alerts (SMS)",
    "splitwise": "Splitwise",
}

# Fixed DOM scripts (run in helium's isolated world). No model decides anything here.
JS_SNAPSHOT = "JSON.stringify({url:location.href,text:(document.body&&document.body.innerText)||''})"
JS_AMAZON_CLICK_DETAILS = (
    "(()=>{const els=[...document.querySelectorAll('a,button,[role=button],div,span')]"
    ".filter(e=>/^View (order )?details$/i.test((e.innerText||'').trim()));"
    "els.sort((a,b)=>a.innerText.length-b.innerText.length||b.querySelectorAll('*').length-a.querySelectorAll('*').length);"
    "if(!els[0])return 'missing';els[0].click();return 'clicked'})()"
)
JS_BLINKIT_CARDS = (
    "JSON.stringify([...document.querySelectorAll('[role=button]')]"
    ".map(e=>(e.innerText||'').replace(/\\n/g,'').trim()).filter(t=>t.length>0&&t.length<140))"
)
# Recent deliveries open a tracking screen. Only the inner button navigates to
# the bill, even though its wrapper also has role=button and the same text.
JS_BLINKIT_OPEN_SUMMARY = (
    "[...document.querySelectorAll('button')]"
    ".find(e=>(e.innerText||'').trim()==='View order summary')?.click()"
)

# Blinkit virtualizes the receipt: scrolling to Order placed evicts the heading
# and sometimes entire items. Keep each indexed row once, in receipt order.
JS_BLINKIT_RECEIPT = r"""
(async () => {
    const rows = new Map();
    window.scrollTo(0, 0);
    for (let page = 0; page < 40; page++) {
        await new Promise(resolve => setTimeout(resolve, 150));
        for (const el of document.querySelectorAll('[data-index]')) {
            rows.set(Number(el.dataset.index), el.innerText);
        }
        if (document.body.innerText.includes('Order placed') ||
            window.scrollY + window.innerHeight >= document.documentElement.scrollHeight - 1) break;
        window.scrollBy(0, Math.floor(window.innerHeight * 0.8));
    }
    const receipt = [...rows.keys()].sort((a, b) => a - b).map(i => rows.get(i)).join('\n');
    return JSON.stringify({url: location.href,
        text: receipt.includes('Bill details') ? receipt : document.body.innerText});
})()
"""


@dataclass
class CollectContext:
    db: object  # ExpenseDB
    lookback_days: int = 3
    allow_browser: bool = True
    now: Callable[[], float] = time.time

    def known(self, dedupe_key: str) -> bool:
        return self.db.one("SELECT 1 FROM pending_expenses WHERE dedupe_key=?", (dedupe_key,)) is not None


@dataclass
class CollectResult:
    orders: list = field(default_factory=list)
    alerts: list = field(default_factory=list)
    error: Optional[P.CollectorError] = None
    skipped: Optional[str] = None
    triggered: list = field(default_factory=list)

    def fail(self, e: P.CollectorError):
        # Auth problems outrank parse problems outrank transient errors.
        rank = {"auth_expired": 0, "needs_config": 1, "parse_error": 2, "error": 3}
        if self.error is None or rank.get(e.status, 9) < rank.get(self.error.status, 9):
            self.error = e


def _remember(seen: list, value: str) -> list:
    if value in seen:
        return seen
    return (seen + [value])[-SEEN_LIMIT:]


# ---------------------------------------------------------------- Amazon Now

class AmazonNowCollector:
    name = "amazon_now"
    browser = True  # detection is wacli-only; the itemized bill needs one helium visit per new order

    def __init__(self, wacli: WacliClient, helium: HeliumClient):
        self.wacli = wacli
        self.helium = helium

    def detect(self, ctx: CollectContext) -> list[P.AmazonNowMessage]:
        st = ctx.db.get_state(self.name)
        floor = ctx.now() - ctx.lookback_days * 86400
        after = max(floor, float(st.get("after_ts") or 0) - 86400)
        after_iso = dt.datetime.fromtimestamp(after, dt.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
        msgs = self.wacli.messages(AMAZON_NOW_JID, after_iso, limit=100)
        by_order: dict[str, P.AmazonNowMessage] = {}
        max_ts = float(st.get("after_ts") or 0)
        for m in msgs:
            p = P.parse_amazon_now_whatsapp(m)
            if not p:
                continue
            max_ts = max(max_ts, p.ts)
            cur = by_order.get(p.order_id)
            if cur is None:
                by_order[p.order_id] = p
            else:
                cur.delivered = cur.delivered or p.delivered
                cur.cashback_paise = max(cur.cashback_paise, p.cashback_paise)
                cur.ts = max(cur.ts, p.ts)
        queued = 0
        with ctx.db.tx() as c:
            for oid, p in by_order.items():
                if not p.delivered or ctx.known(f"amazon_now:{oid}"):
                    continue
                c.execute(
                    "INSERT INTO fetch_queue(source,ref,payload_json,created_at) VALUES (?,?,?,?) "
                    "ON CONFLICT(source,ref) DO UPDATE SET payload_json=excluded.payload_json",
                    (self.name, oid, json.dumps({"cashback_paise": p.cashback_paise, "ts": p.ts}), int(ctx.now())))
                queued += 1
        st["after_ts"] = max_ts
        ctx.db.set_state(self.name, st)
        return list(by_order.values())

    def collect(self, ctx: CollectContext) -> CollectResult:
        res = CollectResult()
        try:
            self.detect(ctx)
        except P.CollectorError as e:
            res.fail(e)
        queue = ctx.db.query("SELECT * FROM fetch_queue WHERE source=? ORDER BY created_at LIMIT ?",
                             (self.name, MAX_BROWSER_ORDERS_PER_RUN))
        queue = [q for q in queue if not ctx.known(f"amazon_now:{q['ref']}")]
        if not queue:
            return res
        if not ctx.allow_browser:
            res.skipped = f"{len(queue)} order(s) waiting for a browser poll"
            return res
        try:
            with self.helium.session() as tab:
                for q in queue:
                    payload = json.loads(q["payload_json"] or "{}")
                    try:
                        order = self.fetch_order(tab, q["ref"], int(payload.get("cashback_paise") or 0))
                        if not order.occurred_at:
                            order.occurred_at = int(payload.get("ts") or ctx.now())
                        res.orders.append(order)
                        with ctx.db.tx() as c:
                            c.execute("DELETE FROM fetch_queue WHERE source=? AND ref=?", (self.name, q["ref"]))
                    except P.CollectorError as e:
                        res.fail(e)
                        with ctx.db.tx() as c:
                            c.execute("UPDATE fetch_queue SET attempts=attempts+1,last_error=? WHERE source=? AND ref=?",
                                      (str(e)[:300], self.name, q["ref"]))
                        if isinstance(e, P.AuthExpired):
                            break
        except P.CollectorError as e:
            res.fail(e)
        # Give up on orders that kept failing for two weeks.
        with ctx.db.tx() as c:
            c.execute("DELETE FROM fetch_queue WHERE source=? AND created_at<?", (self.name, int(ctx.now()) - 14 * 86400))
        return res

    def fetch_order(self, tab: str, oid: str, cashback_paise: int) -> P.ParsedOrder:
        if not P.AMAZON_ORDER_RE.fullmatch(oid):
            raise P.ParseError(f"bad Amazon order id {oid!r}")
        try:
            snap = self.helium.eval_json([
                {"op": "goto", "url": AMAZON_ORDER_URL.format(oid=oid), "wait_until": "load"},
                {"op": "wait", "text": "Order summary", "timeout_ms": 20000},
                {"op": "eval", "js": JS_SNAPSHOT},
            ], tab_id=tab)
        except P.CollectorError:
            snap = self._snapshot(tab)
            if P.is_amazon_login_url(snap.get("url", "")):
                raise P.AuthExpired("Amazon session expired (sign-in page)")
            raise P.ParseError(f"Amazon Now: order page for {oid} never showed 'Order summary'")
        if P.is_amazon_login_url(snap.get("url", "")):
            raise P.AuthExpired("Amazon session expired (sign-in page)")
        if "Bill summary" not in snap.get("text", ""):
            try:
                snap = self.helium.eval_json([
                    {"op": "eval", "js": JS_AMAZON_CLICK_DETAILS},
                    {"op": "wait", "text": "Bill summary", "timeout_ms": 12000},
                    {"op": "eval", "js": JS_SNAPSHOT},
                ], tab_id=tab)
            except P.CollectorError:
                raise P.ParseError(f"Amazon Now: 'View order details' did not open the bill for {oid}") from None
        return P.parse_amazon_now_page(snap.get("url", ""), snap.get("text", ""), oid, cashback_paise)

    def _snapshot(self, tab: str) -> dict:
        try:
            v = self.helium.eval_json([{"op": "eval", "js": JS_SNAPSHOT}], tab_id=tab)
            return v if isinstance(v, dict) else {}
        except P.CollectorError:
            return {}


# ---------------------------------------------------------------- Swiggy Instamart (Gmail)

class InstamartCollector:
    name = "swiggy_instamart"
    browser = False

    def __init__(self, gmail: GmailClient):
        self.gmail = gmail

    def collect(self, ctx: CollectContext) -> CollectResult:
        res = CollectResult()
        st = ctx.db.get_state(self.name)
        seen = list(st.get("seen") or [])
        try:
            ids = self.gmail.search(INSTAMART_QUERY.format(days=max(1, ctx.lookback_days)), max_results=30)
            for mid in ids:
                if mid in seen:
                    continue
                msg = self.gmail.message(mid)
                subject = gmail_headers(msg).get("subject", "")
                if not re.search(r"instamart order was .*delivered", subject, re.I):
                    seen = _remember(seen, mid)
                    continue
                try:
                    res.orders.append(P.parse_instamart_email(gmail_body(msg), gmail_epoch(msg), mid))
                    seen = _remember(seen, mid)
                except P.ParseError as e:
                    res.fail(e)
        except P.CollectorError as e:
            res.fail(e)
        st["seen"] = seen
        ctx.db.set_state(self.name, st)
        return res


# ---------------------------------------------------------------- Bank / card alerts (Gmail)

class BankAlertCollector:
    name = "gmail_bank_alerts"
    browser = False

    def __init__(self, gmail: GmailClient):
        self.gmail = gmail

    def collect(self, ctx: CollectContext) -> CollectResult:
        res = CollectResult()
        st = ctx.db.get_state(self.name)
        seen = list(st.get("seen") or [])
        q = BANK_QUERY.format(senders=" OR ".join(BANK_ALERT_SENDERS), days=max(1, ctx.lookback_days))
        try:
            for mid in self.gmail.search(q, max_results=60):
                if mid in seen:
                    continue
                msg = self.gmail.message(mid)
                h = gmail_headers(msg)
                html = gmail_body(msg) or gmail_body(msg, "text/plain")
                text = " ".join(P.html_to_lines(html))
                try:
                    alert = P.parse_bank_alert(h.get("subject", ""), h.get("from", ""), text, gmail_epoch(msg), mid)
                    if alert:
                        res.alerts.append(alert)
                    seen = _remember(seen, mid)
                except P.ParseError as e:
                    res.fail(e)
                    seen = _remember(seen, mid)  # report once, don't re-alert every poll
        except P.CollectorError as e:
            res.fail(e)
        st["seen"] = seen
        ctx.db.set_state(self.name, st)
        return res


# ---------------------------------------------------------------- Blinkit (helium DOM)

class BlinkitCollector:
    name = "blinkit"
    browser = True

    def __init__(self, helium: HeliumClient):
        self.helium = helium

    def collect(self, ctx: CollectContext) -> CollectResult:
        res = CollectResult()
        if not ctx.allow_browser:
            res.skipped = "browser polls disabled for this run"
            return res
        st = ctx.db.get_state(self.name)
        seen = list(st.get("seen_cards") or [])
        now = dt.datetime.fromtimestamp(ctx.now(), P.IST)
        floor = now.timestamp() - ctx.lookback_days * 86400
        try:
            with self.helium.session() as tab:
                labels = self._list_cards(tab)
                opened = 0
                for card in P.parse_blinkit_order_cards(labels):
                    timestamp = P.blinkit_card_epoch(card["when"], now)
                    # Today -> Yesterday -> calendar date. Keep the live label for clicking
                    # and recognize existing collector state saved under the original label.
                    key = f"{card['label'].partition('•')[0]}•{timestamp}"
                    if timestamp < floor or key in seen or card["label"] in seen:
                        continue
                    if opened >= MAX_BROWSER_ORDERS_PER_RUN:
                        break
                    opened += 1
                    try:
                        snap = self.helium.eval_json([
                            {"op": "goto", "url": BLINKIT_ORDERS_URL, "wait_until": "load"},
                            {"op": "wait", "text": "Arrived", "timeout_ms": 15000},
                            {"op": "click", "target": {"role": "button", "name": card["label"]}},
                            {"op": "wait", "text": "Order summary", "timeout_ms": 12000},
                            {"op": "eval", "js": JS_BLINKIT_OPEN_SUMMARY},
                            {"op": "wait", "text": "in this order", "timeout_ms": 12000},
                            {"op": "eval", "js": JS_BLINKIT_RECEIPT},
                        ], tab_id=tab)
                        order = P.parse_blinkit_order(snap.get("url", ""), snap.get("text", ""), now=now)
                        if not order.occurred_at:
                            order.occurred_at = timestamp
                        res.orders.append(order)
                        seen = _remember(seen, key)
                    except P.ParseError as e:
                        res.fail(e)
                    except P.CollectorError as e:
                        res.fail(P.ParseError(f"Blinkit: could not open order '{card['label']}': {e}"))
        except P.CollectorError as e:
            res.fail(e)
        st["seen_cards"] = seen
        ctx.db.set_state(self.name, st)
        return res

    def _list_cards(self, tab: str) -> list[str]:
        try:
            labels = self.helium.eval_json([
                {"op": "goto", "url": BLINKIT_ORDERS_URL, "wait_until": "load"},
                {"op": "wait", "text": "Arrived", "timeout_ms": 15000},
                {"op": "eval", "js": JS_BLINKIT_CARDS},
            ], tab_id=tab)
        except P.CollectorError:
            snap = self.helium.eval_json([{"op": "eval", "js": JS_SNAPSHOT}], tab_id=tab)
            snap = snap if isinstance(snap, dict) else {}
            if P.blinkit_login_wall(snap.get("url", ""), snap.get("text", "")):
                raise P.AuthExpired("Blinkit session expired (login wall on /account/orders)")
            raise P.ParseError("Blinkit: order list never rendered any 'Arrived in' cards")
        if not isinstance(labels, list):
            raise P.ParseError("Blinkit: order card script returned no list")
        return [str(x) for x in labels]


# ---------------------------------------------------------------- Zepto (helium captured JSON)

_ZEPTO_ID_RE = re.compile(r"^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")


class ZeptoCollector:
    name = "zepto"
    browser = True

    def __init__(self, helium: HeliumClient):
        self.helium = helium

    def collect(self, ctx: CollectContext) -> CollectResult:
        res = CollectResult()
        if not ctx.allow_browser:
            res.skipped = "browser polls disabled for this run"
            return res
        floor = ctx.now() - ctx.lookback_days * 86400
        try:
            with self.helium.session() as tab:
                listing = self._listing(tab)
                todo = []
                for o in P.zepto_delivered_orders(listing):
                    code = str(o.get("code") or "")
                    try:
                        placed = dt.datetime.fromisoformat(str(o.get("placedTime")).replace("Z", "+00:00")).timestamp()
                    except ValueError:
                        placed = 0
                    if placed < floor or not _ZEPTO_ID_RE.match(str(o.get("id") or "")) or ctx.known(f"zepto:{code}"):
                        continue
                    todo.append(o)
                for o in todo[:MAX_BROWSER_ORDERS_PER_RUN]:
                    try:
                        self.helium.act([
                            {"op": "goto", "url": ZEPTO_ORDER_URL.format(oid=o["id"]), "wait_until": "load"},
                            {"op": "wait_net", "url_pattern": "get-page/ORDER_DETAILS", "timeout_ms": 20000},
                        ], tab_id=tab)
                        detail = self.helium.net_json("get-page/ORDER_DETAILS", tab_id=tab)
                        res.orders.append(P.parse_zepto_order(o, detail))
                    except P.ParseError as e:
                        res.fail(e)
                    except P.CollectorError as e:
                        res.fail(P.ParseError(f"Zepto: order detail for {o.get('code')} not captured: {e}"))
        except P.CollectorError as e:
            res.fail(e)
        return res

    def _listing(self, tab: str) -> dict:
        try:
            self.helium.act([
                {"op": "goto", "url": ZEPTO_ORDERS_URL, "wait_until": "load"},
                {"op": "wait_net", "url_pattern": "api/v2/order/", "timeout_ms": 20000},
            ], tab_id=tab)
        except P.CollectorError:
            snap = self.helium.eval_json([{"op": "eval", "js": JS_SNAPSHOT}], tab_id=tab)
            snap = snap if isinstance(snap, dict) else {}
            text = str(snap.get("text") or "")
            if "Log Out" not in text and re.search(r"\blog ?in\b", text, re.I):
                raise P.AuthExpired("Zepto session expired (login wall)")
            raise P.ParseError("Zepto: order list API (/api/v2/order/) was never called")
        listing = self.helium.net_json("api/v2/order/", tab_id=tab)
        if not isinstance(listing, dict):
            raise P.ParseError("Zepto: order list is not a JSON object")
        return listing


# ---------------------------------------------------------------- Bank / card SMS (synced by the phone)

def default_sms_db_path() -> str:
    return (os.environ.get("PCAPI_SMS_DB") or "").strip() or os.path.join(
        os.path.expanduser("~"), ".local", "state", "pc-control", "sms.db")


class SmsAlertCollector:
    """Reads new non-OTP rows from the phone-synced sms.db (read-only, id cursor) and parses debit SMS."""
    name = "sms_bank_alerts"
    browser = False

    def __init__(self, db_path: str | None = None):
        self.db_path = db_path

    def collect(self, ctx: CollectContext) -> CollectResult:
        res = CollectResult()
        path = self.db_path or default_sms_db_path()
        if not os.path.exists(path):
            res.fail(P.NeedsConfig("SMS sync has not created sms.db yet (enable SMS sync in the app)"))
            return res
        st = ctx.db.get_state(self.name)
        last_id = int(st.get("last_id") or 0)
        floor_ms = int((ctx.now() - ctx.lookback_days * 86400) * 1000)
        try:
            conn = sqlite3.connect(f"file:{path}?mode=ro", uri=True, timeout=5)
            try:
                rows = conn.execute(
                    "SELECT id, sender, body, received_at_ms FROM sms_messages "
                    "WHERE is_otp = 0 AND id > ? AND received_at_ms >= ? ORDER BY id LIMIT 1000",
                    (last_id, floor_ms)).fetchall()
            finally:
                conn.close()
        except sqlite3.Error as e:
            res.fail(P.CollectorError(f"sms.db unreadable: {type(e).__name__}"))
            return res
        unknown = int(st.get("unparsed_debits") or 0)
        for sid, sender, body, received_ms in rows:
            alert = P.parse_bank_sms(sender, body, received_ms, sid)
            if alert:
                res.alerts.append(alert)
            elif P.looks_like_debit_sms(body):
                unknown += 1
            last_id = max(last_id, int(sid))
        st.update(last_id=last_id, unparsed_debits=unknown)
        ctx.db.set_state(self.name, st)
        return res
