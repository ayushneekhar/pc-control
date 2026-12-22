"""Cashew App Link builder (https://cashewapp.web.app/faq.html#app-links).

Parameters used (documented): amount, title, category, subcategory, account, notes, date.
Ayush logs only his net share, as an expense (negative amount). Date format is one of Cashew's
getCommonDateFormats(): "yyyy-MM-dd HH:mm:ss" in local (IST) time.
"""
from __future__ import annotations

import datetime as dt
import urllib.parse
from typing import Optional
from zoneinfo import ZoneInfo

from .money import fmt_rupees

CASHEW_BASE = "https://cashewapp.web.app"
IST = ZoneInfo("Asia/Kolkata")
MAX_NOTES = 1800


def cashew_date(epoch: int) -> str:
    return dt.datetime.fromtimestamp(int(epoch), IST).strftime("%Y-%m-%d %H:%M:%S")


def build_params(amount_paise: int, title: str, category: Optional[str], subcategory: Optional[str],
                 account: Optional[str], notes: str, occurred_at: int) -> list[tuple[str, str]]:
    params = [("amount", fmt_rupees(-abs(int(amount_paise)))), ("title", title or "")]
    if category:
        params.append(("category", category))
    if subcategory:
        params.append(("subcategory", subcategory))
    if account:
        params.append(("account", account))
    if notes:
        params.append(("notes", notes[:MAX_NOTES]))
    if occurred_at:
        params.append(("date", cashew_date(occurred_at)))
    return params


def build_links(amount_paise: int, title: str, category: Optional[str], subcategory: Optional[str],
                account: Optional[str], notes: str, occurred_at: int) -> dict:
    """-> {"add": .../addTransaction?..., "edit": .../addTransactionRoute?...}"""
    params = build_params(amount_paise, title, category, subcategory, account, notes, occurred_at)
    q = urllib.parse.urlencode(params, quote_via=urllib.parse.quote)
    return {
        "add": f"{CASHEW_BASE}/addTransaction?{q}",
        "edit": f"{CASHEW_BASE}/addTransactionRoute?{q}",
    }
