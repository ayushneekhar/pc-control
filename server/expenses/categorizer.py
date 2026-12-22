"""Deterministic categorizer: learned/exact match -> normalized substring match -> card last-4 wallet.

No fuzzy scoring, no models. Matching precedence for (category, subcategory, title):
  1. exact normalized match, preferring source learned > builtin > history > seed, then weight
  2. longest normalized rule pattern contained in the expense text (ties: source rank, weight)
Wallet precedence: parsed card last-4 -> payment-label hint -> matched rule wallet -> "Bank".
"""
from __future__ import annotations

import re
import unicodedata
from dataclasses import dataclass
from typing import Iterable, Optional, Sequence

DEFAULT_WALLET = "Bank"
CARD_WALLETS: dict[str, str] = {
    "4309": "CC: 4309 Kiwi",
    "4167": "CC: 4167 Live+",
    "3807": "CC: 3807 PNB",
    "7001": "CC: 7001 Amazon",
    "1803": "SBI Eternal: 1803",
}
# Deterministic payment-method label hints (lower-case substring -> card last-4).
PAYMENT_LABEL_HINTS: tuple[tuple[str, str], ...] = (
    ("amazon pay icici", "7001"),
    ("icici", "7001"),
    ("hsbc", "4167"),
    ("live+", "4167"),
    ("kiwi", "4309"),
    ("yes bank", "4309"),
    ("pnb", "3807"),
    ("punjab national", "3807"),
    ("sbi", "1803"),
)
SOURCE_RANK = {"learned": 0, "builtin": 1, "history": 2, "seed": 3}

_MERCHANT_NOISE = re.compile(
    r"\b(upi|pos|ecom|www|com|in|pvt|ltd|private|limited|india|payu|razorpay|cybs|bbps|paytm|"
    r"ccavenue|billdesk)\b"
)


def normalize(text: str | None) -> str:
    """Lower-case, strip accents/punctuation/UPI prefixes, collapse spaces."""
    s = unicodedata.normalize("NFKD", str(text or ""))
    s = "".join(ch for ch in s if not unicodedata.combining(ch)).lower()
    s = s.replace("&", " and ").replace("_", " ")
    s = re.sub(r"[^a-z0-9+ ]+", " ", s)
    return re.sub(r"\s+", " ", s).strip()


def normalize_merchant(text: str | None) -> str:
    s = _MERCHANT_NOISE.sub(" ", normalize(text))
    return re.sub(r"\s+", " ", s).strip()


_SIZE_RE = re.compile(
    r"\b\d+(?:\.\d+)?\s*(?:g|gm|gms|kg|ml|l|ltr|litre|pcs?|pieces?|pack|units?|x)\b|\b(?:pack of|combo of)\s*\d+\b"
)


def item_key(name: str | None) -> str:
    """Stable key for learned per-item split rules: normalized name without pack sizes."""
    s = normalize(name)
    s = _SIZE_RE.sub(" ", s)
    s = re.sub(r"\b\d+\b", " ", s)
    return re.sub(r"\s+", " ", s).strip()[:120]


def wallet_for_card(last4: str | None, wallets: Iterable[str] | None = None) -> Optional[str]:
    d = re.sub(r"\D", "", str(last4 or ""))[-4:]
    if len(d) != 4:
        return None
    if d in CARD_WALLETS:
        return CARD_WALLETS[d]
    for w in wallets or ():
        if re.search(rf"(?<!\d){d}(?!\d)", w):
            return w
    return None


def card_from_payment_label(label: str | None) -> Optional[str]:
    s = str(label or "").lower()
    m = re.search(r"(?:x{2,}|\*{2,}|ending(?: with)?|card)\s*[x* ]*(\d{4})\b", s)
    if m:
        return m.group(1)
    for hint, last4 in PAYMENT_LABEL_HINTS:
        if hint in s:
            return last4
    return None


@dataclass(frozen=True)
class Rule:
    pattern: str
    match_type: str  # exact | contains
    category: str
    subcategory: Optional[str]
    wallet: Optional[str]
    title: Optional[str]
    source: str
    weight: int = 1


@dataclass
class Categorization:
    category: Optional[str]
    subcategory: Optional[str]
    title: Optional[str]
    wallet: str
    matched_rule: Optional[str]
    match_kind: str  # exact | contains | none
    wallet_reason: str  # card | payment_label | rule | default


def _rank(rule: Rule) -> tuple:
    return (SOURCE_RANK.get(rule.source, 9), -int(rule.weight or 0))


def match_rule(texts: Sequence[str], rules: Sequence[Rule]) -> tuple[Optional[Rule], str]:
    norms = [n for n in (normalize_merchant(t) for t in texts) if n]
    norms += [n for n in (normalize(t) for t in texts) if n and n not in norms]
    if not norms:
        return None, "none"
    exact = [r for r in rules if r.pattern in norms]
    if exact:
        return sorted(exact, key=_rank)[0], "exact"
    best = None
    for r in rules:
        if r.match_type != "contains" or len(r.pattern) < 3:
            continue
        pat = rf"(?<![a-z0-9]){re.escape(r.pattern)}(?![a-z0-9])"
        if any(re.search(pat, n) for n in norms):
            key = (-len(r.pattern),) + _rank(r)
            if best is None or key < best[0]:
                best = (key, r)
    return (best[1], "contains") if best else (None, "none")


def categorize(texts: Sequence[str], rules: Sequence[Rule], card_last4: str | None = None,
               payment_label: str | None = None, wallets: Iterable[str] | None = None,
               default_wallet: str = DEFAULT_WALLET) -> Categorization:
    wallets = list(wallets or ())
    rule, kind = match_rule(texts, rules)
    wallet, reason = None, "default"
    w = wallet_for_card(card_last4, wallets)
    if w:
        wallet, reason = w, "card"
    else:
        hint = card_from_payment_label(payment_label)
        w = wallet_for_card(hint, wallets) if hint else None
        if w:
            wallet, reason = w, "payment_label"
        elif rule and rule.wallet:
            wallet, reason = rule.wallet, "rule"
    if wallets and wallet and wallet not in wallets:
        wallet, reason = None, "default"
    return Categorization(
        category=rule.category if rule else None,
        subcategory=rule.subcategory if rule else None,
        title=rule.title if rule else None,
        wallet=wallet or default_wallet,
        matched_rule=rule.pattern if rule else None,
        match_kind=kind,
        wallet_reason=reason,
    )
