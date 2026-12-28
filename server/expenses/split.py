"""Deterministic pro-rata split engine (integer paise, exact reconciliation).

Every fee, tax, discount and refund is spread over the items in proportion to each item's
subtotal: an item's effective cost is ``item_amount * target_total / items_subtotal``. Inside an
item the cost is split equally between the members assigned to it. Member shares are rounded with
the largest-remainder method (ties go to the earlier member in ``MEMBERS``), so the shares always
sum to exactly ``target_total``.

The Android app ports this algorithm 1:1 (``ExpenseSplitMath.kt``) for the live summary bar; the
server result is the one that gets posted to Splitwise and Cashew.
"""
from __future__ import annotations

from math import gcd
from typing import Iterable, Sequence

MEMBERS: tuple[str, ...] = ("ayush", "shivam", "vansh")
SELF = "ayush"
RULE_SHARED = "shared_3"
RULE_SELF = "self"
RULE_CUSTOM = "custom"


def normalize_members(members: Iterable[str] | None, order: Sequence[str] = MEMBERS) -> list[str]:
    """Dedupe + validate + sort members into canonical order. Raises ValueError on unknown/empty."""
    seen = []
    for m in members or ():
        k = str(m or "").strip().lower()
        if k not in order:
            raise ValueError(f"unknown member {m!r}")
        if k not in seen:
            seen.append(k)
    if not seen:
        raise ValueError("an item needs at least one member")
    return [m for m in order if m in seen]


def rule_for_members(members: Sequence[str], order: Sequence[str] = MEMBERS) -> str:
    ms = normalize_members(members, order)
    if len(ms) == len(order):
        return RULE_SHARED
    if ms == [SELF]:
        return RULE_SELF
    return RULE_CUSTOM


def members_for_rule(rule: str, custom: Sequence[str] | None = None, order: Sequence[str] = MEMBERS) -> list[str]:
    if rule == RULE_SHARED:
        return list(order)
    if rule == RULE_SELF:
        return [SELF]
    return normalize_members(custom, order)


def _lcm(values: Iterable[int]) -> int:
    out = 1
    for v in values:
        out = out * v // gcd(out, v)
    return out


def _largest_remainder(nums: list[int], den: int, total: int) -> list[int]:
    """nums/den are exact rationals summing to `total` (>= 0). Floor, then hand the leftover paise
    to the largest remainders (ties: lower index first)."""
    floors = [n // den for n in nums]
    rems = [n % den for n in nums]
    left = total - sum(floors)
    order = sorted(range(len(nums)), key=lambda i: (-rems[i], i))
    for i in order[:max(0, left)]:
        floors[i] += 1
    return floors


def compute_split(items: Sequence[tuple[int, Sequence[str]]], target_total: int,
                  order: Sequence[str] = MEMBERS) -> dict:
    """items: [(amount_paise, members)], target_total: paise to distribute (paid - refunds).

    Returns {"shares": {member: paise}, "item_costs": [paise per item]} where both sum to
    target_total exactly. Members with nothing assigned get 0.
    """
    target = int(target_total)
    if not items:
        raise ValueError("no items to split")
    norm = [(int(a), normalize_members(ms, order)) for a, ms in items]
    if any(a < 0 for a, _ in norm):
        raise ValueError("item amounts must be >= 0")
    sign = -1 if target < 0 else 1
    t = abs(target)
    subtotal = sum(a for a, _ in norm)
    # Zero subtotal (all items free): weigh every item equally.
    weights = [a for a, _ in norm] if subtotal > 0 else [1] * len(norm)
    wsum = sum(weights)
    lcm = _lcm(len(ms) for _, ms in norm)
    den = wsum * lcm
    member_nums = {m: 0 for m in order}
    for w, (_, ms) in zip(weights, norm):
        per = w * t * (lcm // len(ms))
        for m in ms:
            member_nums[m] += per
    shares_list = _largest_remainder([member_nums[m] for m in order], den, t)
    item_costs = _largest_remainder([w * t for w in weights], wsum, t)
    return {
        "shares": {m: sign * s for m, s in zip(order, shares_list)},
        "item_costs": [sign * c for c in item_costs],
    }


def split_expense(items: Sequence[tuple[int, Sequence[str]]], paid_total: int, cashback: int = 0,
                  order: Sequence[str] = MEMBERS, *, refund: int = 0) -> dict:
    """Only refunds reduce the paid amount. Wallet or statement cashback is informational."""
    net = int(paid_total) - int(refund or 0)
    res = compute_split(items, net, order)
    res["net_total"] = net
    res["paid_total"] = int(paid_total)
    res["cashback"] = int(cashback or 0)
    res["items_subtotal"] = sum(int(a) for a, _ in items)
    res["involved"] = [m for m in order if res["shares"][m] != 0]
    return res
