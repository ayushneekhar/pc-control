"""Deterministic categorizer: learned/exact match -> normalized substring match -> card last-4 wallet.

Merchants with no matching rule get a keyword guess (`guess_category`), kept separate from merchant memory.
No models. Matching precedence for (category, subcategory, title):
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


# ---------------------------------------------------------------- guesses for merchants not in memory
GUESS_MEMORY, GUESS_KEYWORD, GUESS_FALLBACK = "memory", "keyword", "fallback"
EXCLUDED_CATEGORIES = frozenset({"Balance Correction"})
MEAL = "@meal"  # Dining subcategory picked from the time of day
_FALLBACKS = ("Miscellaneous", "Misc", "Other", "Others", "Utility", "Shopping")

# (candidate (category, subcategory) pairs in order of preference, keywords). Categories missing from the
# configured Cashew tree are skipped and an unknown subcategory is dropped. A single word of 6+ letters also
# matches inside a longer word (bank alerts glue names: "DISTRICTDININGCYBS"); anything else needs word boundaries.
# The longest matching keyword wins, so "hospitality" beats "hospital" and "uber eats" beats "uber".
_KEYWORDS: tuple[tuple[tuple[tuple[str, Optional[str]], ...], tuple[str, ...]], ...] = (
    ((("Dining", MEAL),), (
        "dining", "dineout", "restaurant", "restaurants", "restro", "resto", "kitchen", "eats", "uber eats", "eatery",
        "eatclub", "zomato", "swiggy", "eatsure", "faasos", "behrouz", "biryani", "pizza", "dominos", "domino s",
        "burger", "mcdonald", "mcdonalds", "kfc", "subway", "taco bell", "dhaba", "bhavan", "bhawan",
        "darshini", "mess", "canteen", "foods", "food", "foodcourt", "hospitality", "caterers", "catering", "tiffin",
        "momos", "momo", "shawarma", "kebab", "kabab", "barbeque", "bbq", "grill", "dosa", "idli", "thali",
        "noodles", "sushi", "swish")),
    ((("Dining", "Snacks"),), (
        "cafe", "caffe", "coffee", "starbucks", "third wave", "blue tokai", "chai", "chaayos", "tea", "bakery",
        "bakers", "bakes", "cakes", "sweets", "mithai", "ice cream", "icecream", "gelato", "naturals", "waffle",
        "dessert", "desserts", "juice", "snacks", "chaat", "munchmart")),
    ((("Dining", "Fruits"), ("Groceries", None)), ("fruit", "fruits")),
    ((("Groceries", None),), (
        "grocery", "groceries", "supermarket", "super market", "hypermarket", "supermart", "mart", "dmart", "kirana",
        "provision", "provisions", "general store", "general stores", "bigbasket", "big basket", "blinkit", "zepto",
        "instamart", "amazon now", "amazon pay in g", "jiomart", "dunzo", "licious", "freshtohome", "country delight",
        "milk", "dairy", "vegetable", "vegetables", "nandini milk", "ratnadeep", "spencers", "nature s basket", "eggs",
        "chicken", "atta", "bread", "paneer", "curd")),
    ((("Bike", "Fuel"), ("Fuel", None), ("Travel", None)), (
        "petrol", "petroleum", "fuel", "fuels", "filling station", "service station", "indian oil", "indianoil",
        "iocl", "bpcl", "hpcl", "hp pay", "shell")),
    ((("Bike", "Parking"), ("Travel", None)), ("parking", "fastag")),
    ((("Bike", "Service"),), ("motors", "two wheeler", "royal enfield", "bike service", "garage", "tyres")),
    ((("Travel", "Cab"),), (
        "uber", "ola", "olacabs", "ola cabs", "rapido", "namma yatri", "nammayatri", "blusmart", "cab", "cabs",
        "taxi", "autorickshaw", "roppen")),
    ((("Travel", "Train"),), ("irctc", "railway", "railways", "metro", "bmrcl", "dmrc", "train")),
    ((("Travel", "Bus"),), ("redbus", "ksrtc", "msrtc", "bmtc", "abhibus", "zingbus", "bus")),
    ((("Travel", "Flight"),), (
        "indigo", "interglobe", "air india", "airindia", "akasa", "spicejet", "vistara", "airlines", "airways",
        "flight", "flights")),
    ((("Travel", "Hotel"),), (
        "hotel", "hotels", "oyo", "airbnb", "agoda", "booking com", "hostel", "zostel", "resort", "resorts",
        "homestay")),
    ((("Travel", None),), ("makemytrip", "goibibo", "cleartrip", "ixigo", "easemytrip", "travels", "tours")),
    ((("Subscriptions", None), ("Entertainment", None), ("Utility", None)), (
        "netflix", "spotify", "hotstar", "jiohotstar", "prime video", "youtube", "google play", "google one",
        "apple services", "icloud", "sonyliv", "zee5", "audible", "openai", "chatgpt", "anthropic", "claude",
        "github", "cursor", "subscription", "membership")),
    ((("Going out", None), ("Entertainment", None)), (
        "bookmyshow", "book my show", "pvr", "inox", "cinepolis", "cinema", "cinemas", "movie", "movies", "bar",
        "pub", "brewery", "brewpub", "brewing", "wine", "wines", "liquor", "lounge", "nightclub", "bowling")),
    ((("Entertainment", None), ("Going out", None)), ("steam", "steamgames", "playstation", "xbox", "gaming", "games")),
    ((("Cat", None), ("Pets", None)), (
        "supertails", "heads up for tails", "vet", "veterinary", "pet", "pets", "petshop", "pet shop", "pet clinic",
        "cat litter", "cat food", "whiskas")),
    ((("Health", None),), (
        "pharmacy", "pharma", "medical", "medicals", "medicine", "medicines", "medico", "medicos", "chemist",
        "chemists", "druggist", "apollo", "medplus", "netmeds", "pharmeasy", "1mg", "hospital", "hospitals",
        "clinic", "clinics", "dental", "dentist", "diagnostic", "diagnostics", "pathology", "healthcare", "practo",
        "cult fit", "cultfit", "curefit", "gym", "fitness", "protein", "ergo", "star health", "health insurance")),
    ((("Looksmaxxing", None), ("Shopping", None)), (
        "salon", "saloon", "barber", "barbers", "haircut", "spa", "nykaa", "myntra", "ajio", "zudio", "westside",
        "h and m", "zara", "uniqlo", "snitch", "souled store", "clothing", "apparel", "apparels", "fashion",
        "fashions", "footwear", "shoes", "lenskart", "lifestyle", "pantaloons", "tailor", "tailors")),
    ((("Bills & Fees", None), ("Utility", None)), (
        "insurance", "policybazaar", "lic", "bank charges", "annual fee", "late fee", "challan", "income tax",
        "passport")),
    ((("Flat", None), ("Bills & Fees", None), ("Utility", None)), (
        "rent", "nobroker", "mygate", "electricity", "bescom", "msedcl", "mahadiscom", "tata power", "adani electricity", "adani gas",
        "indane", "bharat gas", "hp gas", "gas agency", "act fibernet", "broadband", "wifi", "urban company",
        "urbancompany", "urbanclap", "pepperfry", "furniture", "hardware", "plumber", "electrician")),
    ((("Utility", None), ("Bills & Fees", None)), (
        "airtel", "jio", "vodafone", "bsnl", "recharge", "laundry", "dry cleaners", "drycleaners", "xerox",
        "stationery", "stationers", "courier", "couriers", "delhivery", "dtdc")),
    ((("Investment", None),), (
        "zerodha", "groww", "kuvera", "indmoney", "upstox", "mutual fund", "nse clearing", "iccl", "smallcase")),
    ((("Gifts", None),), ("gift", "gifts", "florist", "flowers", "ferns n petals", "igp", "archies")),
    ((("Shopping", None), ("Utility", None)), (
        "amazon", "flipkart", "meesho", "croma", "reliance digital", "vijay sales", "decathlon", "ikea", "miniso",
        "electronics", "mobiles", "bookstore", "books", "crossword", "enterprises", "traders", "bazaar", "retail",
        "shopping", "stores")),
)


@dataclass(frozen=True)
class Guess:
    category: str
    subcategory: Optional[str]
    source: str  # memory | keyword | fallback
    keyword: Optional[str] = None


def _keyword_pattern(kw: str) -> re.Pattern:
    if len(kw) >= 6 and " " not in kw:
        return re.compile(re.escape(kw))
    return re.compile(rf"(?<![a-z0-9]){re.escape(kw)}(?![a-z0-9])")


_COMPILED = tuple((kw, _keyword_pattern(kw), targets) for targets, kws in _KEYWORDS for kw in kws)


def meal_for_hour(hour: int | None) -> Optional[str]:
    if hour is None:
        return None
    if 5 <= hour < 11:
        return "Breakfast"
    if 11 <= hour < 16:
        return "Lunch"
    if 16 <= hour < 19:
        return "Snacks"
    return "Dinner"


def _resolve(targets: Sequence[tuple[str, Optional[str]]], tree: dict[str, list[str]],
             hour: int | None) -> Optional[tuple[str, Optional[str]]]:
    for cat, sub in targets:
        if cat in tree:
            if sub == MEAL:
                sub = meal_for_hour(hour)
            return cat, sub if sub in tree[cat] else None
    return None


def _keyword_guess(texts: Sequence[str], tree: dict[str, list[str]], hour: int | None) -> Optional[Guess]:
    norms = {n for t in texts for n in (normalize(t), normalize_merchant(t)) if n}
    best = None
    for kw, pat, targets in _COMPILED:
        if best is not None and len(kw) <= len(best.keyword or ""):
            continue
        if any(pat.search(n) for n in norms):
            hit = _resolve(targets, tree, hour)
            if hit:
                best = Guess(hit[0], hit[1], GUESS_KEYWORD, kw)
    if best:
        return best
    # The configured names themselves, e.g. a custom "Gym" category or "Wash" under "Bike".
    for cat, subs in tree.items():
        for name, sub in [(s, s) for s in subs] + [(cat, None)]:
            n = normalize(name)
            if len(n) >= 3 and n not in ("misc", "other", "others") and \
                    any(_keyword_pattern(n).search(t) for t in norms):
                return Guess(cat, sub, GUESS_KEYWORD, n)
    return None


def guess_category(texts: Sequence[str], categories: Sequence[dict], *, item_names: Sequence[str] = (),
                   hour: int | None = None) -> Optional[Guess]:
    """Best category for a merchant that no rule matched. `categories` is ExpenseDB.categories_tree().

    Merchant/title keywords -> majority vote of the item names -> Groceries for itemized orders (every order
    collector is a grocery app) -> a generic category. None only when no expense category is configured."""
    tree = {c["name"]: list(c["subcategories"]) for c in categories
            if not c.get("income") and c["name"] not in EXCLUDED_CATEGORIES}
    if not tree:
        return None
    hit = _keyword_guess(texts, tree, hour)
    if hit:
        return hit
    votes: dict[tuple[str, Optional[str]], int] = {}
    for name in item_names:
        g = _keyword_guess([name], tree, hour)
        if g:
            votes[(g.category, g.subcategory)] = votes.get((g.category, g.subcategory), 0) + 1
    if votes:
        (cat, sub), n = max(votes.items(), key=lambda kv: kv[1])
        if n * 2 > len(item_names):
            return Guess(cat, sub, GUESS_KEYWORD, "items")
    if item_names and "Groceries" in tree:
        return Guess("Groceries", None, GUESS_FALLBACK)
    return Guess(next((c for c in _FALLBACKS if c in tree), next(iter(tree))), None, GUESS_FALLBACK)
