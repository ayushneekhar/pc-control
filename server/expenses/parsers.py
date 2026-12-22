"""Pure, deterministic parsers for merchant order pages / emails / WhatsApp messages and bank alerts.

Every parser takes already-fetched text/JSON and returns a ``ParsedOrder`` (or ``ParsedAlert``),
raising ``ParseError`` when the expected structure is missing or the bill does not reconcile, so a
markup change surfaces as a collector ``parse_error`` instead of a silently wrong split.
"""
from __future__ import annotations

import datetime as dt
import html as html_mod
import re
from dataclasses import asdict, dataclass, field
from typing import Optional
from zoneinfo import ZoneInfo

from .money import to_paise

IST = ZoneInfo("Asia/Kolkata")
ROUNDING_TOLERANCE_PAISE = 100  # merchants round the grand total to the rupee


class CollectorError(Exception):
    status = "error"


class AuthExpired(CollectorError):
    status = "auth_expired"


class ParseError(CollectorError):
    status = "parse_error"


class NeedsConfig(CollectorError):
    status = "needs_config"


@dataclass
class ParsedItem:
    name: str
    amount_paise: int
    quantity: int = 1
    unit_label: str = ""
    mrp_paise: Optional[int] = None


@dataclass
class ParsedOrder:
    source: str
    merchant: str
    order_id: str
    occurred_at: int
    total_paise: int
    items: list[ParsedItem] = field(default_factory=list)
    fees: list[tuple[str, int]] = field(default_factory=list)
    cashback_paise: int = 0
    refund_paise: int = 0
    card_last4: Optional[str] = None
    payment_label: Optional[str] = None
    raw_ref: Optional[str] = None

    @property
    def items_subtotal(self) -> int:
        return sum(i.amount_paise for i in self.items)

    def to_dict(self) -> dict:
        d = asdict(self)
        d["fees"] = [{"label": label, "amount_paise": a} for label, a in self.fees]
        return d


@dataclass
class ParsedAlert:
    source: str
    bank: str
    amount_paise: int
    card_last4: Optional[str]
    merchant_raw: str
    occurred_at: int
    message_id: str


# ---------------------------------------------------------------- shared helpers

def html_to_lines(html: str) -> list[str]:
    t = re.sub(r"(?is)<(script|style|head)\b.*?</\1>", " ", html or "")
    t = re.sub(r"(?i)<br\s*/?>|</(p|div|tr|td|th|li|h\d|table|span)>", "\n", t)
    t = re.sub(r"<[^>]+>", " ", t)
    t = html_mod.unescape(t)
    return text_lines(t)


def text_lines(text: str) -> list[str]:
    out = []
    for raw in str(text or "").replace("\r", "\n").split("\n"):
        line = re.sub(r"[ \t\xa0\u200b\u200c]+", " ", raw).strip()
        if line:
            out.append(line)
    return out


_AMT_LINE = re.compile(r"^[-+]?\s*₹\s*[\d,]+(?:\.\d+)?$")


def _is_amount(line: str) -> bool:
    return bool(_AMT_LINE.match(line))


def _reconcile(order: ParsedOrder, strict: bool = True) -> ParsedOrder:
    """Ensure items + fees == total. Small differences become a 'Rounding' line; large ones fail."""
    if not order.items:
        raise ParseError(f"{order.merchant}: no items parsed for order {order.order_id}")
    if order.total_paise <= 0:
        raise ParseError(f"{order.merchant}: missing/zero total for order {order.order_id}")
    order.fees = [(label, a) for label, a in order.fees if a]
    diff = order.total_paise - order.items_subtotal - sum(a for _, a in order.fees)
    if diff:
        if abs(diff) <= ROUNDING_TOLERANCE_PAISE or not strict:
            order.fees.append(("Rounding" if abs(diff) <= ROUNDING_TOLERANCE_PAISE else "Fees & adjustments", diff))
        else:
            raise ParseError(
                f"{order.merchant}: bill does not reconcile for {order.order_id} "
                f"(items {order.items_subtotal} + fees {sum(a for _, a in order.fees)} != total {order.total_paise} paise)"
            )
    return order


def _epoch(d: dt.datetime) -> int:
    if d.tzinfo is None:
        d = d.replace(tzinfo=IST)
    return int(d.timestamp())


# ---------------------------------------------------------------- Amazon Now (WhatsApp + tracking page)

AMAZON_ORDER_RE = re.compile(r"\b(\d{3}-\d{7}-\d{7})\b")


@dataclass
class AmazonNowMessage:
    order_id: str
    delivered: bool
    cashback_paise: int
    ts: int
    msg_id: str


def parse_amazon_now_whatsapp(msg: dict) -> Optional[AmazonNowMessage]:
    """One wacli message dict (Text/Timestamp/MsgID) -> AmazonNowMessage or None if not an order msg."""
    text = str(msg.get("Text") or msg.get("DisplayText") or "").replace("*", "")
    m = re.search(r"order:?\s*(\d{3}-\d{7}-\d{7})", text, re.I)
    if not m:
        return None
    delivered = bool(re.search(r"\bhas been delivered\b|\bwas delivered\b", text, re.I))
    cb = re.search(r"₹\s*([\d,]+(?:\.\d+)?)\s*cashback", text, re.I)
    ts_raw = str(msg.get("Timestamp") or "")
    try:
        ts = int(dt.datetime.fromisoformat(ts_raw.replace("Z", "+00:00")).timestamp())
    except ValueError:
        ts = 0
    return AmazonNowMessage(
        order_id=m.group(1),
        delivered=delivered,
        cashback_paise=to_paise(cb.group(1)) if cb else 0,
        ts=ts,
        msg_id=str(msg.get("MsgID") or ""),
    )


def is_amazon_login_url(url: str) -> bool:
    u = str(url or "")
    return "/ap/signin" in u or "/ax/claim" in u or "/ap/mfa" in u


_AMZ_ITEM_RE = re.compile(
    r"^(?P<name>[^\n]+)\n(?:(?P<size>[^\n]+)\n)?\.\n(?P<qty>\d+) units?\n₹\n(?P<price>[\d,]+(?:\.\d+)?)"
    r"(?:\n₹(?P<mrp>[\d,]+(?:\.\d+)?))?$",
    re.M | re.I,
)


def _bill_groups(lines: list[str]) -> list[tuple[str, list[str]]]:
    """['Items total','₹1,199','₹945','Handling fee','Free for','₹10','FREE'] -> [(label, [values])]."""
    groups: list[tuple[str, list[str]]] = []
    for ln in lines:
        low = ln.lower()
        if _is_amount(ln) or low in ("free", "free for", "inclusive of taxes"):
            if groups:
                groups[-1][1].append(ln)
            continue
        groups.append((ln, []))
    return groups


def _group_value(values: list[str]) -> Optional[int]:
    if any(v.lower() == "free" for v in values):
        return 0
    amts = [v for v in values if _is_amount(v)]
    return to_paise(amts[-1]) if amts else None


def parse_amazon_now_page(url: str, text: str, order_id: str, cashback_paise: int = 0) -> ParsedOrder:
    if is_amazon_login_url(url):
        raise AuthExpired("Amazon session expired (sign-in page)")
    lines = text_lines(text)
    if any(ln.lower() in ("sign in", "sign-in") for ln in lines[:15]) and "Bill summary" not in lines:
        raise AuthExpired("Amazon session expired (sign-in wall)")
    try:
        start = max(i for i, ln in enumerate(lines) if ln == "Order details")
        bill = lines.index("Bill summary", start)
    except ValueError:
        raise ParseError("Amazon Now: 'Order details' / 'Bill summary' section not found") from None
    item_start = start + 1
    for i in range(start, bill):
        if re.match(r"^\d+ items? in order$", lines[i], re.I):
            item_start = i + 1
            break
    block = "\n".join(lines[item_start:bill])
    items = []
    for m in _AMZ_ITEM_RE.finditer(block):
        items.append(ParsedItem(
            name=m.group("name").strip(),
            quantity=int(m.group("qty")),
            unit_label=(m.group("size") or "").strip(),
            amount_paise=to_paise(m.group("price")),
            mrp_paise=to_paise(m.group("mrp")) if m.group("mrp") else None,
        ))
    end = len(lines)
    for i in range(bill + 1, len(lines)):
        if lines[i] in ("Reorder Items", "Order ID"):
            end = i
            break
    groups = _bill_groups(lines[bill + 1:end])
    total = None
    items_total = None
    fees: list[tuple[str, int]] = []
    for label, values in groups:
        val = _group_value(values)
        low = label.lower()
        if val is None:
            continue
        if low == "you pay":
            total = val
        elif low == "items total":
            items_total = val
        else:
            fees.append((label, val))
    if total is None:
        raise ParseError("Amazon Now: 'You pay' total not found")
    sub = sum(i.amount_paise for i in items)
    if items_total is not None and items_total != sub:
        raise ParseError(f"Amazon Now: items total {items_total} != parsed items {sub} for {order_id}")
    tail = lines[end:]
    page_oid = None
    payment = None
    placed = None
    for i, ln in enumerate(tail):
        if ln == "Payment" and i + 1 < len(tail):
            payment = tail[i + 1]
        elif ln == "Order placed" and i + 1 < len(tail):
            placed = tail[i + 1]
        m = AMAZON_ORDER_RE.search(ln)
        if m and page_oid is None:
            page_oid = m.group(1)
    if page_oid and page_oid != order_id:
        raise ParseError(f"Amazon Now: page shows order {page_oid}, expected {order_id}")
    occurred = 0
    if placed:
        try:
            occurred = _epoch(dt.datetime.strptime(placed, "%a, %B %d, %Y at %I:%M %p"))
        except ValueError:
            occurred = 0
    # Multi-delivery orders get ONE cashback; credit it to delivery 1 only.
    head = "\n".join(lines[:start])
    if cashback_paise and re.search(r"single cashback for (both|all) deliveries", head, re.I):
        m = re.search(r"Delivery (\d+): ORDER ID\n#?(\d{3}-\d{7}-\d{7})", head)
        if m and m.group(2) == order_id and m.group(1) != "1":
            cashback_paise = 0
    from .categorizer import card_from_payment_label
    order = ParsedOrder(
        source="amazon_now", merchant="Amazon Now", order_id=order_id, occurred_at=occurred,
        total_paise=total, items=items, fees=fees, cashback_paise=cashback_paise,
        card_last4=card_from_payment_label(payment), payment_label=payment, raw_ref=url,
    )
    return _reconcile(order)


# ---------------------------------------------------------------- Swiggy Instamart (Gmail)

def parse_instamart_email(html: str, email_ts: int, message_id: str = "") -> ParsedOrder:
    lines = html_to_lines(html)
    joined = "\n".join(lines)
    m = re.search(r"Instamart order id:?\s*(\d{6,})", joined, re.I)
    if not m:
        raise ParseError("Swiggy Instamart: order id not found in email")
    oid = m.group(1)
    try:
        i0 = lines.index("Order Items")
        i1 = lines.index("Order Summary", i0)
    except ValueError:
        raise ParseError("Swiggy Instamart: 'Order Items' / 'Order Summary' blocks missing") from None
    items = []
    k = i0 + 1
    while k < i1:
        im = re.match(r"^(\d+)\s*x\s+(.+)$", lines[k])
        if im and k + 1 < i1 and _is_amount(lines[k + 1]):
            items.append(ParsedItem(name=im.group(2).strip(), quantity=int(im.group(1)),
                                    amount_paise=to_paise(lines[k + 1])))
            k += 2
            continue
        k += 1
    groups = _bill_groups(lines[i1 + 1:])
    total = None
    item_bill = None
    fees: list[tuple[str, int]] = []
    for label, values in groups:
        val = _group_value(values)
        if val is None:
            if total is not None:
                break
            continue
        low = label.lower()
        if low == "grand total":
            total = val
            break
        if low == "item bill":
            item_bill = val
        else:
            neg = any(v.strip().startswith("-") for v in values) or "discount" in low
            fees.append((label, -abs(val) if neg else val))
    if total is None:
        raise ParseError(f"Swiggy Instamart: Grand Total missing for {oid}")
    if item_bill is not None and item_bill != sum(i.amount_paise for i in items):
        raise ParseError(f"Swiggy Instamart: Item Bill {item_bill} != parsed items for {oid}")
    order = ParsedOrder(source="swiggy_instamart", merchant="Swiggy Instamart", order_id=oid,
                        occurred_at=int(email_ts), total_paise=total, items=items, fees=fees,
                        raw_ref=message_id)
    return _reconcile(order)


# ---------------------------------------------------------------- Blinkit (helium DOM text)

BLINKIT_CARD_RE = re.compile(
    r"^(?P<status>Arrived in \d+ minutes?|Delivered[^₹]*|Order delivered[^₹]*)\s*₹(?P<amt>[\d,]+(?:\.\d+)?)\s*•\s*"
    r"(?P<when>\d{1,2} [A-Z][a-z]{2}, \d{1,2}:\d{2} [ap]m)$",
    re.I,
)


def blinkit_login_wall(url: str, text: str) -> bool:
    lines = text_lines(text)
    low = "\n".join(lines).lower()
    if "/account/orders" not in str(url or ""):
        return True
    return ("log in" in low or "login" in low) and "arrived in" not in low and "order summary" not in low


def parse_blinkit_order_cards(labels: list[str]) -> list[dict]:
    """Order list button labels -> [{"label", "amount_paise", "when"}] for delivered orders only."""
    out, seen = [], set()
    for lab in labels:
        s = re.sub(r"\s+", " ", str(lab or "")).strip()
        m = BLINKIT_CARD_RE.match(s)
        if not m or s in seen:
            continue
        seen.add(s)
        out.append({"label": s, "amount_paise": to_paise(m.group("amt")), "when": m.group("when")})
    return out


def blinkit_card_epoch(when: str, now: dt.datetime | None = None) -> int:
    """'11 Dec, 6:20 pm' -> epoch, choosing the most recent year that is not in the future."""
    now = now or dt.datetime.now(IST)
    for year in (now.year, now.year - 1):
        try:
            d = dt.datetime.strptime(f"{when} {year}", "%d %b, %I:%M %p %Y").replace(tzinfo=IST)
        except ValueError:
            return 0
        if d <= now + dt.timedelta(hours=1):
            return int(d.timestamp())
    return 0


def parse_blinkit_order(url: str, text: str) -> ParsedOrder:
    lines = text_lines(text)
    if blinkit_login_wall(url, text):
        raise AuthExpired("Blinkit session expired (login wall)")
    try:
        s0 = lines.index("Order summary")
        b0 = lines.index("Bill details", s0)
    except ValueError:
        raise ParseError("Blinkit: 'Order summary' / 'Bill details' not found") from None
    k = s0 + 1
    while k < b0 and not re.match(r"^\d+ items? in this order$", lines[k], re.I):
        k += 1
    k += 1
    items_end = next((i for i in range(k, b0) if lines[i] == "Refund status"), b0)
    items = []
    while k < items_end:
        name = lines[k]
        if k + 1 < items_end:
            qm = re.match(r"^(?P<unit>.*?)\s*x\s*(?P<qty>\d+)$", lines[k + 1])
            amts = []
            j = k + 2
            while j < items_end and _is_amount(lines[j]):
                amts.append(to_paise(lines[j]))
                j += 1
            if qm and amts:
                items.append(ParsedItem(name=name, quantity=int(qm.group("qty")),
                                        unit_label=qm.group("unit").strip(),
                                        amount_paise=min(amts),
                                        mrp_paise=max(amts) if len(amts) > 1 else None))
                k = j
                continue
        k += 1
    rest = lines[b0 + 1:]
    groups = _bill_groups(rest)
    total = None
    item_total = None
    fees: list[tuple[str, int]] = []
    after_items = False
    refund = 0
    for label, values in groups:
        low = label.lower()
        if low == "order details":
            break
        val = _group_value(values)
        if val is None:
            continue
        neg = any(v.strip().startswith("-") for v in values)
        val = -abs(val) if neg else abs(val)
        if low == "item total":
            item_total = val
            after_items = True
        elif low == "bill total":
            total = val
        elif "refund" in low:
            refund += abs(val)
        elif after_items and total is None:
            fees.append((label, val))
    if total is None:
        raise ParseError("Blinkit: 'Bill total' not found")
    # Post-delivery refunds are listed in a "Refund status" block, one "Refund of ₹X ..." line each.
    for ln in lines[s0:b0]:
        rm = re.match(r"^Refund of ₹\s*([\d,]+(?:\.\d+)?)\b", ln)
        if rm:
            refund += to_paise(rm.group(1))
    if item_total is not None and item_total != sum(i.amount_paise for i in items):
        raise ParseError(f"Blinkit: Item total {item_total} != parsed items {sum(i.amount_paise for i in items)}")
    oid = None
    payment = None
    placed = None
    for i, ln in enumerate(lines):
        if ln == "Order id" and i + 1 < len(lines):
            oid = lines[i + 1].strip()
        elif ln == "Payment" and i + 1 < len(lines):
            payment = lines[i + 1]
        elif ln.lower().startswith("placed on "):
            placed = ln[len("placed on "):]
    if not oid:
        raise ParseError("Blinkit: order id not found")
    occurred = 0
    if placed:
        try:
            occurred = _epoch(dt.datetime.strptime(placed.strip(), "%a, %d %b'%y, %I:%M %p"))
        except ValueError:
            occurred = 0
    from .categorizer import card_from_payment_label
    order = ParsedOrder(source="blinkit", merchant="Blinkit", order_id=oid, occurred_at=occurred,
                        total_paise=total, items=items, fees=fees, refund_paise=refund,
                        card_last4=card_from_payment_label(payment), payment_label=payment, raw_ref=url)
    return _reconcile(order)


# ---------------------------------------------------------------- Zepto (helium captured JSON)

def zepto_delivered_orders(listing: dict) -> list[dict]:
    if not isinstance(listing, dict) or not isinstance(listing.get("orders"), list):
        raise ParseError("Zepto: order list JSON missing 'orders'")
    return [o for o in listing["orders"] if str(o.get("status") or "").upper() == "DELIVERED"]


def _walk(obj):
    if isinstance(obj, dict):
        yield obj
        for v in obj.values():
            yield from _walk(v)
    elif isinstance(obj, list):
        for v in obj:
            yield from _walk(v)


def parse_zepto_order(summary: dict, detail: dict) -> ParsedOrder:
    oid = str(summary.get("id") or "")
    code = str(summary.get("code") or oid)
    total = summary.get("grandTotalAmount")
    if not oid or not isinstance(total, int):
        raise ParseError("Zepto: order summary missing id / grandTotalAmount")
    products = []
    for node in _walk(detail):
        if isinstance(node.get("orderProducts"), list):
            products.extend(node["orderProducts"])
    detail_ids = {str(n.get("orderId")) for n in _walk(detail) if n.get("orderId")}
    if detail_ids and oid not in detail_ids:
        raise ParseError(f"Zepto: detail JSON is for another order (expected {oid})")
    items = []
    for p in products:
        sp = p.get("storeProduct") or {}
        name = ((sp.get("product") or {}).get("name") or "").strip()
        amt = p.get("totalFinalSellingPrice")
        if not name or not isinstance(amt, int):
            raise ParseError(f"Zepto: product without name/price in {code}")
        items.append(ParsedItem(
            name=name,
            quantity=int(p.get("quantityFulfilled") or p.get("quantityOrdered") or 1),
            unit_label=str((sp.get("productVariant") or {}).get("formattedPacksize") or ""),
            amount_paise=amt,
            mrp_paise=p.get("totalMrp") if isinstance(p.get("totalMrp"), int) else None,
        ))
    if not items:
        raise ParseError(f"Zepto: no products in order detail for {code}")
    placed = str(summary.get("placedTime") or "")
    try:
        occurred = int(dt.datetime.fromisoformat(placed.replace("Z", "+00:00")).timestamp())
    except ValueError:
        occurred = 0
    order = ParsedOrder(source="zepto", merchant="Zepto", order_id=code, occurred_at=occurred,
                        total_paise=total, items=items,
                        refund_paise=int(summary.get("totalRefundAmount") or 0), raw_ref=oid)
    # Zepto's detail JSON carries item prices but not the fee rows; the remainder (handling /
    # delivery / small-cart fees minus coupons) is a single deterministic adjustment line.
    return _reconcile(order, strict=False)


# ---------------------------------------------------------------- Bank / card alert emails (Gmail)

_BANK_PATTERNS: tuple[tuple[str, re.Pattern], ...] = (
    ("YES BANK", re.compile(
        r"INR\s*(?P<amt>[\d,]+(?:\.\d+)?) has been spent on your YES BANK Credit Card ending with (?P<card>\d{4}) "
        r"at (?P<merchant>.+?) on \d{2}-\d{2}-\d{4}", re.I | re.S)),
    ("ICICI", re.compile(
        r"Credit Card XX(?P<card>\d{4}) has been used for a transaction of INR\s*(?P<amt>[\d,]+(?:\.\d+)?) "
        r"on .+? Info:\s*(?P<merchant>.+?)\.(?:\s|$)", re.I | re.S)),
    ("HSBC", re.compile(
        r"HSBC Credit Card xx(?P<card>\d{4}) was used for a transaction of INR\s*(?P<amt>[\d,]+(?:\.\d+)?) "
        r"at (?P<merchant>.+?) on \d{2}/\d{2}/\d{2}", re.I | re.S)),
    ("SBI Card", re.compile(
        r"Rs\.?\s*(?P<amt>[\d,]+(?:\.\d+)?) spent on your SBI Credit Card ending (?:with )?(?P<card>\d{4}) "
        r"at (?P<merchant>.+?) on ", re.I | re.S)),
    ("PNB", re.compile(
        r"(?:INR|Rs\.?)\s*(?P<amt>[\d,]+(?:\.\d+)?) (?:has been )?(?:spent|debited|used).{0,60}?"
        r"PNB.{0,40}?(?:ending|XX)\s*(?:with )?(?P<card>\d{4}).{0,40}? at (?P<merchant>.+?) on ", re.I | re.S)),
)
_CREDIT_HINT = re.compile(r"\b(received credits?|credited|refund(?:ed)?|payment received|reversal)\b", re.I)
ALERT_SUBJECT_RE = re.compile(r"transaction alert|transaction notification|spent on your|used for", re.I)


def parse_bank_alert(subject: str, sender: str, body_text: str, email_ts: int, message_id: str) -> Optional[ParsedAlert]:
    """-> ParsedAlert, None for non-debit mails (credits, statements). ParseError if it looks like a
    transaction alert but no deterministic pattern matched."""
    text = re.sub(r"\s+", " ", body_text or "")
    if _CREDIT_HINT.search(subject or "") or not ALERT_SUBJECT_RE.search(f"{subject} {text[:400]}"):
        return None
    for bank, pat in _BANK_PATTERNS:
        m = pat.search(text)
        if m:
            merchant = re.sub(r"\s+", " ", m.group("merchant")).strip(" .")
            return ParsedAlert(source="gmail_bank_alerts", bank=bank, amount_paise=to_paise(m.group("amt")),
                               card_last4=m.group("card"), merchant_raw=merchant[:80],
                               occurred_at=int(email_ts), message_id=message_id)
    if _CREDIT_HINT.search(text[:300]):
        return None
    raise ParseError(f"bank alert from {sender!r} ({subject!r}) did not match any known pattern")


GROCERY_ALERT_HINTS: tuple[tuple[str, str], ...] = (
    ("amazon pay in grocery", "amazon_now"),
    ("amazon now", "amazon_now"),
    ("blinkit", "blinkit"),
    ("grofers", "blinkit"),
    ("zepto", "zepto"),
    ("kiranakart", "zepto"),
    ("instamart", "swiggy_instamart"),
)


def grocery_source_for_merchant(merchant_raw: str) -> Optional[str]:
    low = str(merchant_raw or "").lower()
    for hint, src in GROCERY_ALERT_HINTS:
        if hint in low:
            return src
    return None
