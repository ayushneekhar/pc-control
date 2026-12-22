"""Integer-paise money helpers. Every amount inside the expenses pipeline is an int number of paise."""
from __future__ import annotations

import re
from decimal import ROUND_HALF_UP, Decimal, InvalidOperation

_AMOUNT_RE = re.compile(r"-?\d[\d,]*(?:\.\d+)?|-?\.\d+")


def to_paise(value) -> int:
    """'₹1,199.50' / 'INR 80.00' / 1199.5 / '-₹21.15' -> paise (int). Raises ValueError if no number."""
    if isinstance(value, bool):
        raise ValueError("bool is not an amount")
    if isinstance(value, int):
        return value * 100
    if isinstance(value, float):
        return int((Decimal(repr(value)) * 100).quantize(Decimal(1), rounding=ROUND_HALF_UP))
    s = str(value or "").replace("\u2212", "-").replace("\xa0", " ")
    neg = bool(re.search(r"-\s*(?:₹|rs\.?|inr)?\s*\d", s, re.I))
    m = _AMOUNT_RE.search(s.replace(" ", ""))
    if not m:
        raise ValueError(f"no amount in {value!r}")
    raw = m.group(0).replace(",", "").lstrip("-")
    try:
        d = Decimal(raw)
    except InvalidOperation as e:
        raise ValueError(f"bad amount {value!r}") from e
    p = int((d * 100).quantize(Decimal(1), rounding=ROUND_HALF_UP))
    return -p if neg else p


def fmt_rupees(paise: int) -> str:
    """12345 -> '123.45'; -5 -> '-0.05'. Always 2 decimals, no grouping (API / URL friendly)."""
    p = int(paise)
    sign = "-" if p < 0 else ""
    p = abs(p)
    return f"{sign}{p // 100}.{p % 100:02d}"


def fmt_display(paise: int) -> str:
    """12345 -> '₹123.45', 12300 -> '₹123' (Indian digit grouping)."""
    p = int(paise)
    sign = "-" if p < 0 else ""
    p = abs(p)
    rupees, rem = divmod(p, 100)
    s = str(rupees)
    if len(s) > 3:
        head, tail = s[:-3], s[-3:]
        groups = []
        while len(head) > 2:
            groups.insert(0, head[-2:])
            head = head[:-2]
        if head:
            groups.insert(0, head)
        s = ",".join(groups + [tail])
    return f"{sign}₹{s}" + (f".{rem:02d}" if rem else "")
