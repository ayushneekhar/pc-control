"""Tests for server/expenses/ (deterministic grocery split pipeline) and the /pc/api/expenses/* routes."""
import datetime as dt
import io
import json
import os
import random
import sqlite3
import stat
import sys
import threading
import urllib.error
import urllib.parse
import urllib.request
from unittest import mock

import pytest

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
import auth_users as auth_users_mod  # noqa: E402
import pcapi  # noqa: E402
from expenses import cashew, categorizer as CAT, collectors as C, parsers as P, split as S  # noqa: E402
from expenses import splitwise as SW  # noqa: E402
from expenses.db import ExpenseDB  # noqa: E402
from expenses.money import fmt_display, fmt_rupees, to_paise  # noqa: E402
from expenses.service import ExpenseService, build_details  # noqa: E402

FIX = os.path.join(os.path.dirname(os.path.abspath(__file__)), "fixtures", "expenses")


def fixture_json(name):
    with open(os.path.join(FIX, name), encoding="utf-8") as f:
        return json.load(f)


def fixture_text(name):
    with open(os.path.join(FIX, name), encoding="utf-8") as f:
        return f.read()


# ---------------------------------------------------------------- synthetic Cashew seed DB

def make_seed(path):
    c = sqlite3.connect(path)
    c.executescript("""
    CREATE TABLE wallets (wallet_pk TEXT PRIMARY KEY, name TEXT, "order" INTEGER, archived INTEGER DEFAULT 0);
    CREATE TABLE categories (category_pk TEXT PRIMARY KEY, name TEXT, "order" INTEGER, income INTEGER DEFAULT 0,
      main_category_pk TEXT, archived INTEGER DEFAULT 0);
    CREATE TABLE associated_titles (associated_title_pk TEXT PRIMARY KEY, category_fk TEXT, title TEXT,
      is_exact_match INTEGER DEFAULT 0, archived INTEGER DEFAULT 0);
    CREATE TABLE transactions (transaction_pk TEXT PRIMARY KEY, name TEXT, amount REAL, category_fk TEXT,
      sub_category_fk TEXT, wallet_fk TEXT, income INTEGER DEFAULT 0);
    """)
    wallets = [("0", "Bank"), ("w1", "CC: 7001 Amazon"), ("w2", "CC: 4309 Kiwi"), ("w3", "CC: 3807 PNB"),
               ("w4", "CC: 4167 Live+"), ("w5", "SBI Eternal: 1803")]
    c.executemany('INSERT INTO wallets(wallet_pk,name,"order") VALUES (?,?,?)',
                  [(pk, n, i) for i, (pk, n) in enumerate(wallets)])
    cats = [("1", "Dining", None), ("2", "Groceries", None), ("4", "Travel", None), ("u", "Utility", None),
            ("g", "Going out", None), ("11", "Income", None), ("b", "Balance Correction", None),
            ("din", "Dinner", "1"), ("cab", "Cab", "4")]
    c.executemany('INSERT INTO categories(category_pk,name,"order",income,main_category_pk) VALUES (?,?,?,?,?)',
                  [(pk, n, i, 1 if n == "Income" else 0, parent) for i, (pk, n, parent) in enumerate(cats)])
    c.executemany("INSERT INTO associated_titles(associated_title_pk,category_fk,title,is_exact_match) VALUES (?,?,?,?)", [
        ("a1", "u", "Swiggy", 0), ("a2", "2", "Zepto", 0), ("a3", "g", "Sutta", 0), ("a4", "cab", "Uber", 1),
    ])
    tx = []
    for i in range(5):
        tx.append((f"t{i}", "Groceries", -100, "2", None, "w1", 0))
    tx.append(("t10", "Groceries", -100, "2", None, "0", 0))
    for i in range(3):
        tx.append((f"c{i}", "Cab to Home", -200, "4", "cab", "0", 0))
    tx.append(("s1", "Salary", 1000, "11", None, "0", 1))
    tx.append(("bc", "CC Bill: 7001", -10, "b", None, "0", 0))
    c.executemany("INSERT INTO transactions VALUES (?,?,?,?,?,?,?)", tx)
    c.commit()
    c.close()


@pytest.fixture
def db(tmp_path):
    seed = str(tmp_path / "seed.db")
    make_seed(seed)
    d = ExpenseDB(str(tmp_path / "state" / "expenses.db"), seed_path=seed)
    yield d
    d.close()


# ---------------------------------------------------------------- money

def test_money_parsing_and_formatting():
    assert to_paise("₹1,199") == 119900
    assert to_paise("-₹21.15") == -2115
    assert to_paise("+₹13") == 1300
    assert to_paise("INR 2,46,987.63") == 24698763
    assert to_paise(80.5) == 8050
    assert to_paise(12) == 1200
    with pytest.raises(ValueError):
        to_paise("FREE")
    assert fmt_rupees(41485) == "414.85" and fmt_rupees(-5) == "-0.05" and fmt_rupees(0) == "0.00"
    assert fmt_display(123456789) == "₹12,34,567.89"
    assert fmt_display(94500) == "₹945"


# ---------------------------------------------------------------- seeding

def test_seed_creates_private_db_with_reference_data(db):
    assert stat.S_IMODE(os.stat(db.path).st_mode) == 0o600
    assert db.wallet_names() == ["Bank", "CC: 7001 Amazon", "CC: 4309 Kiwi", "CC: 3807 PNB", "CC: 4167 Live+",
                                 "SBI Eternal: 1803"]
    tree = {c["name"]: c["subcategories"] for c in db.categories_tree()}
    assert tree["Dining"] == ["Dinner"] and tree["Travel"] == ["Cab"]
    assert tree["Income"] == []
    r = db.one("SELECT card_last4 FROM cashew_wallets WHERE name='CC: 7001 Amazon'")
    assert r["card_last4"] == "7001"


def test_seed_rules_from_titles_history_and_builtins(db):
    rules = {(r.pattern, r.source): r for r in db.rules()}
    assert rules[("swiggy", "seed")].category == "Utility"
    assert rules[("uber", "seed")].match_type == "exact"
    assert rules[("uber", "seed")].category == "Travel" and rules[("uber", "seed")].subcategory == "Cab"
    g = rules[("groceries", "history")]
    assert (g.category, g.wallet, g.weight) == ("Groceries", "CC: 7001 Amazon", 6)  # most frequent wallet wins
    cab = rules[("cab to home", "history")]
    assert (cab.category, cab.subcategory) == ("Travel", "Cab")
    assert ("salary", "history") not in rules  # income excluded
    assert ("cc bill 7001", "history") not in rules  # balance corrections excluded
    assert rules[("swiggy instamart", "builtin")].category == "Groceries"


def test_seed_is_idempotent_and_missing_seed_falls_back(tmp_path, db):
    assert db.ensure_seeded() == {"seeded": False}
    d2 = ExpenseDB(str(tmp_path / "x.db"), seed_path=str(tmp_path / "nope.db"))
    assert "CC: 4309 Kiwi" in d2.wallet_names() and "Bank" in d2.wallet_names()
    assert any(r.pattern == "blinkit" for r in d2.rules())
    d2.close()


# ---------------------------------------------------------------- categorizer

def test_normalization_helpers():
    assert CAT.normalize("UPI_CHAI SUTTA BAR") == "upi chai sutta bar"
    assert CAT.normalize_merchant("UPI_CHAI SUTTA BAR") == "chai sutta bar"
    assert CAT.normalize_merchant("ZOMATO CYBS") == "zomato"
    assert CAT.item_key("Everest Garam Masala 100 g") == CAT.item_key("Everest Garam Masala")
    assert CAT.item_key("Nandu's Boneless Chicken Breast (450 g)") == "nandu s boneless chicken breast"


@pytest.mark.parametrize("last4,wallet", [
    ("4309", "CC: 4309 Kiwi"), ("4167", "CC: 4167 Live+"), ("3807", "CC: 3807 PNB"),
    ("7001", "CC: 7001 Amazon"), ("1803", "SBI Eternal: 1803"), ("XX7001", "CC: 7001 Amazon"),
])
def test_wallet_mapping_by_card(last4, wallet):
    assert CAT.wallet_for_card(last4) == wallet


def test_wallet_default_and_payment_labels(db):
    r = CAT.categorize(["Some random shop"], db.rules(), wallets=db.wallet_names())
    assert r.wallet == "Bank" and r.wallet_reason == "default" and r.category is None
    assert CAT.card_from_payment_label("Amazon Pay ICICI Credit Card") == "7001"
    assert CAT.card_from_payment_label("Paid via Card (XXXX XXXX 1803)") == "1803"
    assert CAT.card_from_payment_label("UPI") is None
    r = CAT.categorize(["Blinkit"], db.rules(), payment_label="Paid via Card (XXXX XXXX 1803)",
                       wallets=db.wallet_names())
    assert r.wallet == "SBI Eternal: 1803" and r.wallet_reason == "payment_label"
    assert CAT.wallet_for_card("9999", db.wallet_names()) is None


def test_categorizer_precedence(db):
    rules = db.rules()
    # exact beats contains
    r = CAT.categorize(["Uber"], rules, wallets=db.wallet_names())
    assert (r.category, r.subcategory, r.match_kind) == ("Travel", "Cab", "exact")
    # longest substring wins: "swiggy instamart" (builtin Groceries) over "swiggy" (seed Utility)
    r = CAT.categorize(["SWIGGY INSTAMART BANGALORE"], rules)
    assert r.category == "Groceries" and r.matched_rule == "swiggy instamart"
    r = CAT.categorize(["SWIGGY FOOD"], rules)
    assert r.category == "Utility"
    # substring with word boundaries only
    r = CAT.categorize(["UPI_SUTTA POINT"], rules)
    assert r.category == "Going out" and r.match_kind == "contains"
    r = CAT.categorize(["SUTTAPOINT"], rules)
    assert r.category is None
    # card beats rule wallet
    r = CAT.categorize(["Groceries"], rules, card_last4="4309", wallets=db.wallet_names())
    assert r.wallet == "CC: 4309 Kiwi" and r.wallet_reason == "card"
    r = CAT.categorize(["Groceries"], rules, wallets=db.wallet_names())
    assert r.wallet == "CC: 7001 Amazon" and r.wallet_reason == "rule"
    # learned beats everything for the same pattern
    db.learn_merchant_rule("UPI_SUTTA POINT", "Dining", "Dinner", "Bank", "Smoke break")
    r = CAT.categorize(["UPI_SUTTA POINT"], db.rules())
    assert (r.category, r.subcategory, r.title) == ("Dining", "Dinner", "Smoke break")


# ---------------------------------------------------------------- split engine

ALL = list(S.MEMBERS)


def test_split_shared_and_self():
    r = S.split_expense([(30000, ALL)], 30000)
    assert r["shares"] == {"ayush": 10000, "shivam": 10000, "vansh": 10000}
    r = S.split_expense([(30000, ["ayush"])], 30000)
    assert r["shares"] == {"ayush": 30000, "shivam": 0, "vansh": 0}
    assert r["involved"] == ["ayush"]


def test_split_rounding_reconciles_exactly():
    r = S.compute_split([(10000, ALL)], 10000)
    assert r["shares"] == {"ayush": 3334, "shivam": 3333, "vansh": 3333}  # extra paisa to Ayush (tie order)
    r = S.compute_split([(10000, ALL)], 10001)
    assert sum(r["shares"].values()) == 10001
    r = S.compute_split([(1, ALL)], 2)
    assert r["shares"] == {"ayush": 1, "shivam": 1, "vansh": 0}


def test_split_fees_discounts_cashback_pro_rata():
    # Blinkit-style bill: items 300 (shared) + 100 (me), fees +13, discount -20 -> paid 393, cashback 0
    items = [(30000, ALL), (10000, ["ayush"])]
    r = S.split_expense(items, 39300)
    # shared item bears 75% of 393 = 294.75 -> 98.25 each; my item 98.25
    assert r["shares"] == {"ayush": 9825 + 9825, "shivam": 9825, "vansh": 9825}
    assert r["item_costs"] == [29475, 9825]
    reward = S.split_expense(items, 39300, cashback=10000)
    assert reward["cashback"] == 10000 and reward["net_total"] == 39300
    assert reward["shares"] == r["shares"] and reward["item_costs"] == r["item_costs"]
    r = S.split_expense(items, 39300, cashback=10000, refund=10000)
    assert r["net_total"] == 29300
    assert sum(r["shares"].values()) == 29300
    assert r["shares"]["shivam"] == r["shares"]["vansh"] == 7325


def test_split_custom_subset_and_amazon_example():
    # Amazon Now 407-8449263: 945 paid, 100 cashback; deodorant mine, rest shared
    items = [(11000, ALL), (10300, ALL), (17500, ["ayush"]), (16500, ALL), (39200, ["ayush", "shivam"])]
    r = S.split_expense(items, 94500, cashback=10000)
    assert sum(r["shares"].values()) == 94500
    assert r["shares"]["vansh"] < r["shares"]["shivam"] < r["shares"]["ayush"]
    assert sum(r["item_costs"]) == 94500


def test_split_zero_subtotal_and_validation():
    r = S.compute_split([(0, ALL), (0, ["ayush"])], 600)
    assert sum(r["shares"].values()) == 600 and r["shares"]["ayush"] == 400
    with pytest.raises(ValueError):
        S.compute_split([], 100)
    with pytest.raises(ValueError):
        S.compute_split([(100, [])], 100)
    with pytest.raises(ValueError):
        S.compute_split([(100, ["mallory"])], 100)
    with pytest.raises(ValueError):
        S.compute_split([(-1, ALL)], 100)
    r = S.compute_split([(100, ALL)], -300)
    assert r["shares"] == {"ayush": -100, "shivam": -100, "vansh": -100}


def test_split_random_bills_always_reconcile():
    rnd = random.Random(42)
    subsets = [ALL, ["ayush"], ["ayush", "shivam"], ["shivam", "vansh"], ["vansh"], ["ayush", "vansh"]]
    for _ in range(500):
        items = [(rnd.randint(0, 50000), rnd.choice(subsets)) for _ in range(rnd.randint(1, 12))]
        paid = rnd.randint(1, 600000)
        cb = rnd.randint(0, paid)
        refund = rnd.randint(0, paid)
        r = S.split_expense(items, paid, cb, refund=refund)
        assert sum(r["shares"].values()) == paid - refund
        assert sum(r["item_costs"]) == paid - refund
        assert all(v >= 0 for v in r["shares"].values())


def test_rule_helpers():
    assert S.rule_for_members(["vansh", "ayush", "shivam"]) == "shared_3"
    assert S.rule_for_members(["ayush"]) == "self"
    assert S.rule_for_members(["shivam", "ayush"]) == "custom"
    assert S.members_for_rule("custom", ["vansh", "ayush"]) == ["ayush", "vansh"]
    assert S.normalize_members(["Shivam", "ayush", "ayush"]) == ["ayush", "shivam"]


# ---------------------------------------------------------------- parsers: Amazon Now

def test_amazon_now_whatsapp_parse():
    m = P.parse_amazon_now_whatsapp({
        "Text": "Your Amazon Now *order: 407-8449263-0321142* has been delivered in *8 mins*! \n\nGood news, "
                "*₹100* *cashback* will be added", "Timestamp": "2026-12-21T12:41:13Z", "MsgID": "X1"})
    assert (m.order_id, m.delivered, m.cashback_paise) == ("407-8449263-0321142", True, 10000)
    m = P.parse_amazon_now_whatsapp({"Text": "Your Amazon Now *order: 407-8449263-0321142* is on the way.",
                                     "Timestamp": "2026-12-21T12:36:51Z"})
    assert m.delivered is False and m.cashback_paise == 0
    assert P.parse_amazon_now_whatsapp({"Text": "Hello"}) is None


def test_amazon_now_page_single_delivery():
    d = fixture_json("amazon_now_407-8449263-0321142.json")
    o = P.parse_amazon_now_page(d["url"], d["text"], "407-8449263-0321142", 10000)
    assert o.total_paise == 94500 and o.cashback_paise == 10000
    assert [(i.name, i.quantity, i.amount_paise) for i in o.items][-1] == ("Nandu's Boneless Chicken Breast", 2, 39200)
    assert o.items[0].mrp_paise == 11500 and o.items[0].unit_label == "100 g"
    assert o.card_last4 == "7001" and o.payment_label == "Amazon Pay ICICI Credit Card"
    assert o.fees == []  # FREE handling / delivery dropped
    assert dt.datetime.fromtimestamp(o.occurred_at, P.IST).strftime("%Y-%m-%d %H:%M") == "2026-12-21 18:03"


def test_amazon_now_multi_delivery_cashback_only_on_first():
    d1 = fixture_json("amazon_now_407-4243401-5049923.json")
    d2 = fixture_json("amazon_now_407-9219829-3890751.json")
    o1 = P.parse_amazon_now_page(d1["url"], d1["text"], "407-4243401-5049923", 10000)
    o2 = P.parse_amazon_now_page(d2["url"], d2["text"], "407-9219829-3890751", 10000)
    assert (o1.total_paise, len(o1.items), o1.cashback_paise) == (87100, 6, 10000)
    assert (o2.total_paise, len(o2.items), o2.cashback_paise) == (18300, 1, 0)


def test_amazon_now_auth_and_parse_errors():
    with pytest.raises(P.AuthExpired):
        P.parse_amazon_now_page("https://www.amazon.in/ap/signin?openid=x", "", "407-1-1")
    with pytest.raises(P.AuthExpired):
        P.parse_amazon_now_page("https://www.amazon.in/ax/claim/intent", "Sign in", "407-1-1")
    with pytest.raises(P.ParseError):
        P.parse_amazon_now_page("https://www.amazon.in/tez/browse/orderTracking", "Your order was delivered!",
                                "407-8449263-0321142")
    d = fixture_json("amazon_now_407-8449263-0321142.json")
    broken = d["text"].replace("₹\n392", "₹\n390")  # items no longer add up to "Items total"
    with pytest.raises(P.ParseError):
        P.parse_amazon_now_page(d["url"], broken, "407-8449263-0321142")
    with pytest.raises(P.ParseError):
        P.parse_amazon_now_page(d["url"], d["text"], "407-0000000-0000000")  # page for another order


# ---------------------------------------------------------------- parsers: Swiggy Instamart

def test_instamart_email_single_with_rounding():
    o = P.parse_instamart_email(fixture_text("instamart_single.html"), 1750917890, "m1")
    assert o.order_id == "209886662725415" and o.total_paise == 29200
    assert [(i.quantity, i.amount_paise) for i in o.items] == [(1, 28000)]
    assert o.fees == [("Handling Fee", 1156), ("Rounding", 44)]


def test_instamart_email_multi_items():
    o = P.parse_instamart_email(fixture_text("instamart_multi.html"), 1750546435, "m2")
    assert [(i.name, i.quantity, i.amount_paise) for i in o.items] == [
        ("Milkybar Choo Strawberry Flavour Treats", 2, 8000),
        ("Bingo Mad Angles Achaari Masti Masala Crisps", 1, 2000),
        ("Bingo Original Style Chilli Sprinkled Potato Chips", 3, 10050),
    ]
    assert dict(o.fees) == {"Handling Fee": 1156, "Delivery Partner Fee": 3000, "Rounding": -6}
    assert o.items_subtotal + sum(a for _, a in o.fees) == o.total_paise == 24200


def test_instamart_email_parse_errors():
    with pytest.raises(P.ParseError):
        P.parse_instamart_email("<p>Hello</p>", 0)
    html = fixture_text("instamart_multi.html").replace("Grand Total", "Total Amount")
    with pytest.raises(P.ParseError):
        P.parse_instamart_email(html, 0)


# ---------------------------------------------------------------- parsers: Blinkit

def test_blinkit_order_single_with_discount_and_handling():
    d = fixture_json("blinkit_order_single.json")
    o = P.parse_blinkit_order(d["url"], d["text"])
    assert o.order_id == "ORD91893647594" and o.total_paise == 41485
    assert [(i.name, i.quantity, i.unit_label, i.amount_paise) for i in o.items] == [
        ("Abis Pro Chicken Breast Whole", 1, "2 x 450 g", 42300)]
    assert o.fees == [("5% off on all other items", -2115), ("Handling charge", 1300)]
    assert o.card_last4 == "1803"
    assert dt.datetime.fromtimestamp(o.occurred_at, P.IST).strftime("%Y-%m-%d %H:%M") == "2026-12-11 18:19"


def test_blinkit_scrolled_receipt_without_summary_or_count():
    d = fixture_json("blinkit_order_scrolled.json")
    now = dt.datetime(2026, 12, 28, 21, tzinfo=P.IST)
    o = P.parse_blinkit_order(d["url"], d["text"], now)
    assert (o.order_id, o.total_paise, o.card_last4) == ("ORD00000000438", 43800, "1234")
    assert o.occurred_at == int(now.replace(hour=17, minute=31).timestamp())
    assert o.fees == [("Handling charge", 1300)]
    assert [(i.unit_label, i.quantity, i.amount_paise) for i in o.items] == [("5 kg", 1, 42500)]
    with pytest.raises(P.ParseError, match="Item total"):
        P.parse_blinkit_order(d["url"], d["text"].replace("₹425", "₹424", 1))
    with pytest.raises(P.ParseError, match="incomplete receipt"):
        P.parse_blinkit_order(d["url"], d["text"].replace("MRP\n₹499\n", "").replace("Item total\n₹425\n", ""))


def test_blinkit_order_multi():
    d = fixture_json("blinkit_order_multi.json")
    o = P.parse_blinkit_order(d["url"], d["text"])
    assert [i.amount_paise for i in o.items] == [4900, 43500] and o.total_paise == 45980
    assert o.fees == [("5% off on all other items", -2420)]


def test_blinkit_mrp_only_bill_with_surge():
    d = fixture_json("blinkit_order_surge.json")
    o = P.parse_blinkit_order(d["url"], d["text"])
    assert [i.amount_paise for i in o.items] == [24000, 5000]
    assert o.fees == [("Handling charge", 1300), ("Convenience charge", 1800), ("Surge charge", 3000)]
    assert o.total_paise == 35100
    with pytest.raises(P.ParseError, match="Item total"):
        P.parse_blinkit_order(d["url"], d["text"].replace("₹290", "₹291"))
    with pytest.raises(P.ParseError, match="does not reconcile"):
        P.parse_blinkit_order(d["url"], d["text"].replace("Surge charge\n+₹30\n", ""))


@pytest.mark.parametrize("separator", ["x", "×"])
def test_blinkit_line_total_already_includes_quantity(separator):
    d = fixture_json("blinkit_order_today.json")
    text = d["text"].replace("330 ml x 1\n₹50", f"330 ml {separator} 2\n₹100")
    text = text.replace("₹290", "₹340").replace("₹321", "₹371")
    o = P.parse_blinkit_order(d["url"], text)
    assert (o.items[0].quantity, o.items[0].amount_paise) == (2, 10000)
    assert o.items_subtotal == 34000 and o.total_paise == 37100


def test_blinkit_product_discount_already_in_item_total():
    d = fixture_json("blinkit_order_discount.json")
    for price in ("₹529", "₹540\n₹529", "₹529\n₹540"):
        o = P.parse_blinkit_order(d["url"], d["text"].replace("₹529", price, 1))
        assert o.items_subtotal == 52900 and o.total_paise == 54200
        assert o.items[0].mrp_paise == (54000 if "\n" in price else None)
        assert o.fees == [("Handling charge", 1300)]


def test_blinkit_order_with_refund_and_free_sample():
    d = fixture_json("blinkit_order_refund.json")
    o = P.parse_blinkit_order(d["url"], d["text"])
    assert o.order_id == "ORD72447247886" and o.total_paise == 20750 and o.refund_paise == 18729
    assert [i.amount_paise for i in o.items] == [19500, 2000, 0]
    assert o.fees == [("10% off on electronics", -1950), ("5% off on all other items", -100), ("Handling charge", 1300)]


def test_blinkit_auth_and_parse_errors():
    with pytest.raises(P.AuthExpired):
        P.parse_blinkit_order("https://blinkit.com/", "Login\nPhone number")
    d = fixture_json("blinkit_order_single.json")
    with pytest.raises(P.ParseError):
        P.parse_blinkit_order(d["url"], d["text"].replace("Bill details", "Payment details"))
    with pytest.raises(P.ParseError):
        P.parse_blinkit_order(d["url"], d["text"].replace("Item total\n₹423", "Item total\n₹420"))


def test_blinkit_order_cards_and_year_inference():
    cards = P.parse_blinkit_order_cards([
        "Arrived in 7 minutes₹414.85•11 Dec, 6:20 pm", "Arrived in 7 minutes₹414.85•11 Dec, 6:20 pm",
        "Return completed09 Dec, 11:33 am•", "Use App", "Arrived in 29 minutes₹11,013•14 Nov, 6:30 pm",
    ])
    assert [(c["amount_paise"], c["when"]) for c in cards] == [(41485, "11 Dec, 6:20 pm"), (1101300, "14 Nov, 6:30 pm")]
    now = dt.datetime(2027, 1, 2, 10, 0, tzinfo=P.IST)
    ts = P.blinkit_card_epoch("11 Dec, 6:20 pm", now=now)
    assert dt.datetime.fromtimestamp(ts, P.IST).year == 2026


@pytest.mark.parametrize("day, date", [("Today", "2027-01-01"), ("Yesterday", "2026-12-31")])
def test_blinkit_relative_dates(day, date):
    now = dt.datetime(2027, 1, 1, 6, 0, tzinfo=P.IST)
    label = f"Arrived in 8 minutes₹321•{day}, 12:34 am"
    card, = P.parse_blinkit_order_cards([label, label])
    assert card == {"label": label, "amount_paise": 32100, "when": f"{day}, 12:34 am"}
    ts = P.blinkit_card_epoch(card["when"], now)
    assert dt.datetime.fromtimestamp(ts, P.IST).isoformat() == f"{date}T00:34:00+05:30"
    d = fixture_json("blinkit_order_today.json")
    o = P.parse_blinkit_order(d["url"], d["text"].replace("today", day.lower()), now=now)
    assert o.occurred_at == ts - 60
    assert o.fees == [("Handling charge", 1300), ("Convenience charge", 1800)]
    assert o.total_paise == 32100


# ---------------------------------------------------------------- parsers: Zepto

ZEPTO_SUMMARY = {
    "id": "01a23345-d124-7b5e-ba2a-46cec9088437", "code": "SLHORBHSU99664", "status": "DELIVERED",
    "grandTotalAmount": 21600, "totalRefundAmount": 0, "placedTime": "2026-12-01T20:22:30Z",
}


def test_zepto_order_from_captured_json():
    o = P.parse_zepto_order(ZEPTO_SUMMARY, fixture_json("zepto_order_detail.json"))
    assert o.order_id == "SLHORBHSU99664" and o.total_paise == 21600
    assert [(i.quantity, i.amount_paise, i.unit_label) for i in o.items] == [(1, 8500, "330 ml"), (1, 5000, "330 ml"),
                                                                              (1, 8100, "6 pcs")]
    assert o.fees == []


def test_zepto_fees_become_adjustment_line_and_errors():
    s = dict(ZEPTO_SUMMARY, grandTotalAmount=25600)
    o = P.parse_zepto_order(s, fixture_json("zepto_order_detail.json"))
    assert o.fees == [("Fees & adjustments", 4000)]
    with pytest.raises(P.ParseError):
        P.parse_zepto_order(dict(ZEPTO_SUMMARY, id="01a278f1-44b6-7851-926b-64c1d8abd924"),
                            fixture_json("zepto_order_detail.json"))
    with pytest.raises(P.ParseError):
        P.parse_zepto_order(ZEPTO_SUMMARY, {"pageLayout": {"widgets": []}})
    with pytest.raises(P.ParseError):
        P.zepto_delivered_orders({"error": "x"})
    assert P.zepto_delivered_orders({"orders": [ZEPTO_SUMMARY, {"status": "CANCELLED"}]}) == [ZEPTO_SUMMARY]


# ---------------------------------------------------------------- parsers: bank alerts

def _alert(name, subject, sender="x@bank"):
    text = " ".join(P.html_to_lines(fixture_text(name)))
    return P.parse_bank_alert(subject, sender, text, 1797000000, "mid")


def test_bank_alerts_known_banks():
    a = _alert("alert_yes.html", "YES BANK - Transaction Alert")
    assert (a.bank, a.amount_paise, a.card_last4, a.merchant_raw) == ("YES BANK", 8000, "4309", "UPI_CHAI SUTTA BAR")
    a = _alert("alert_icici.html", "Transaction alert for your ICICI Bank Credit Card")
    assert (a.bank, a.amount_paise, a.card_last4, a.merchant_raw) == ("ICICI", 94500, "7001", "AMAZON PAY IN GROCERY")
    a = _alert("alert_hsbc.html", "Credit Card Transaction Alert")
    assert (a.bank, a.amount_paise, a.card_last4, a.merchant_raw) == ("HSBC", 16088, "4167", "ZOMATO CYBS")
    assert P.grocery_source_for_merchant("AMAZON PAY IN GROCERY") == "amazon_now"


def test_bank_alert_non_debit_and_unknown_format():
    assert P.parse_bank_alert("We have received credits on your HSBC credit card", "hsbc", "credited", 0, "m") is None
    assert P.parse_bank_alert("Your statement", "x", "Statement attached", 0, "m") is None
    # SBI Card OTP mail: its boilerplate ("cannot be used for any other transaction") matches
    # ALERT_SUBJECT_RE; it must be ignored as noise, not raise ParseError.
    assert P.parse_bank_alert("One Time Password (OTP) for your online transaction at DISTRICT D",
                              "onlinesbicard@sbicard.com",
                              "Dear Cardholder, The One Time Password (OTP) for your transaction at DISTRICT D "
                              "of INR 9258.29 with your SBI Credit Card ending 1803 is 895413. This OTP is valid "
                              "for 10 minutes or 1 successful attempt, whichever is earlier. Please note that this "
                              "OTP is valid only for this transaction and cannot be used for any other transaction.",
                              0, "m") is None
    with pytest.raises(P.ParseError):
        P.parse_bank_alert("Transaction Alert", "alerts@newbank", "Something new happened with INR 5", 0, "m")
    a = P.parse_bank_alert("Transaction Alert", "sbi", "Rs.250.00 spent on your SBI Credit Card ending 1803 at "
                                                      "SWIGGY on 20/12/26.", 5, "m")
    assert (a.bank, a.amount_paise, a.card_last4, a.merchant_raw) == ("SBI Card", 25000, "1803", "SWIGGY")


# ---------------------------------------------------------------- Cashew App Links

def test_cashew_links_exact_params():
    links = cashew.build_links(13828, "Groceries", "Dining", "Dinner", "CC: 7001 Amazon", "a & b\nc",
                               int(dt.datetime(2026, 12, 21, 18, 3, 0, tzinfo=P.IST).timestamp()))
    for key, base in (("add", "https://cashewapp.web.app/addTransaction?"),
                      ("edit", "https://cashewapp.web.app/addTransactionRoute?")):
        assert links[key].startswith(base)
        q = urllib.parse.parse_qs(urllib.parse.urlsplit(links[key]).query)
        assert q == {"amount": ["-138.28"], "title": ["Groceries"], "category": ["Dining"], "subcategory": ["Dinner"],
                     "account": ["CC: 7001 Amazon"], "notes": ["a & b\nc"], "date": ["2026-12-21 18:03:00"]}
    assert "+" not in links["add"]  # spaces are %20, not '+', for Cashew's parser
    no_sub = cashew.build_links(500, "Chai", "Going out", None, "Bank", "", 0)
    q = urllib.parse.parse_qs(urllib.parse.urlsplit(no_sub["add"]).query)
    assert "subcategory" not in q and "date" not in q and "notes" not in q


# ---------------------------------------------------------------- Splitwise payload + client

MEMBER_IDS = {"ayush": 11, "shivam": 22, "vansh": 33}


def test_splitwise_payload_exact_shares():
    p = SW.build_expense_payload(98264033, "Blinkit · Groceries", "details", 1797000000, 41485,
                                 {"ayush": 20000, "shivam": 10743, "vansh": 10742}, MEMBER_IDS)
    assert p["cost"] == "414.85" and p["group_id"] == 98264033 and p["currency_code"] == "INR"
    assert p["users__0__user_id"] == 11 and p["users__0__paid_share"] == "414.85" and p["users__0__owed_share"] == "200.00"
    assert (p["users__1__user_id"], p["users__1__paid_share"], p["users__1__owed_share"]) == (22, "0.00", "107.43")
    assert (p["users__2__user_id"], p["users__2__owed_share"]) == (33, "107.42")
    assert p["date"] == "2026-12-11T14:40:00Z"


def test_splitwise_payload_skips_uninvolved_and_validates():
    p = SW.build_expense_payload(1, "x", "", 0, 1000, {"ayush": 500, "shivam": 500, "vansh": 0}, MEMBER_IDS)
    assert "users__2__user_id" not in p and p["users__1__user_id"] == 22
    with pytest.raises(ValueError):
        SW.build_expense_payload(1, "x", "", 0, 1000, {"ayush": 500, "shivam": 400, "vansh": 0}, MEMBER_IDS)
    with pytest.raises(ValueError):
        SW.build_expense_payload(1, "x", "", 0, 1000, {"ayush": 500, "shivam": 500, "vansh": 0}, {"ayush": 1})
    with pytest.raises(ValueError):
        SW.build_expense_payload(1, "x", "", 0, 0, {"ayush": 0, "shivam": 0, "vansh": 0}, MEMBER_IDS)


def test_splitwise_member_mapping():
    members = [{"id": 11, "first_name": "Ayush", "last_name": "Neekhar"},
               {"id": 22, "first_name": "Shivam", "last_name": "K"},
               {"id": 33, "first_name": "vansh"}]
    assert SW.map_members(members) == MEMBER_IDS


class FakeResp(io.BytesIO):
    def __enter__(self):
        return self

    def __exit__(self, *a):
        return False


SW_FRIENDS = {"friends": [
    {"id": 101, "first_name": "Omkar", "last_name": "Patil", "email": "o@example.com"},
    {"id": 22, "first_name": "Shivam", "last_name": "K"},
    {"id": 102, "first_name": "Kartik", "last_name": None},
    {"id": 103, "first_name": "deva", "last_name": "R"},
]}
SW_GROUPS = {"groups": [
    {"id": 0, "name": "Non-group expenses", "members": []},
    {"id": 98264033, "name": "Luxtay New", "members": [
        {"id": 11, "first_name": "Ayush", "last_name": "Neekhar"}, {"id": 22, "first_name": "Shivam"},
        {"id": 33, "first_name": "Vansh"}]},
    {"id": 555001, "name": "Goa Trip", "members": [
        {"id": 11, "first_name": "Ayush"}, {"id": 101, "first_name": "Omkar"}, {"id": 102, "first_name": "Kartik"}]},
]}


def fake_splitwise_opener(calls, create_response=None, status=200):
    def opener(req, timeout=None):
        calls.append((req.get_method(), req.full_url, req.data, dict(req.headers)))
        if status != 200:
            raise urllib.error.HTTPError(req.full_url, status, "err", {}, io.BytesIO(b"{}"))
        if req.full_url.endswith("/get_group/98264033"):
            body = {"group": {"name": "Luxtay New", "members": [
                {"id": 11, "first_name": "Ayush"}, {"id": 22, "first_name": "Shivam"}, {"id": 33, "first_name": "Vansh"}]}}
        elif req.full_url.endswith("/get_friends"):
            body = SW_FRIENDS
        elif req.full_url.endswith("/get_groups"):
            body = SW_GROUPS
        else:
            body = create_response or {"expenses": [{"id": 555}], "errors": {}}
        return FakeResp(json.dumps(body).encode())
    return opener


def test_splitwise_client_requests_and_errors():
    calls = []
    cli = SW.SplitwiseClient(config_loader=lambda: {"api_key": "k", "group_id": 98264033},
                             opener=fake_splitwise_opener(calls))
    g = cli.group_members()
    assert g["ids"] == MEMBER_IDS and g["group_name"] == "Luxtay New"
    assert cli.create_expense({"cost": "1.00"})["id"] == 555
    assert calls[0][3]["Authorization"] == "Bearer k"
    assert calls[1][1] == "https://secure.splitwise.com/api/v3.0/create_expense"
    bad = SW.SplitwiseClient(config_loader=lambda: {"api_key": "k"},
                             opener=fake_splitwise_opener([], {"expenses": [], "errors": {"base": ["nope"]}}))
    with pytest.raises(P.CollectorError):
        bad.create_expense({})
    with pytest.raises(P.AuthExpired):
        SW.SplitwiseClient(config_loader=lambda: {"api_key": "k"},
                           opener=fake_splitwise_opener([], status=401)).group_members()
    with pytest.raises(P.NeedsConfig):
        SW.SplitwiseClient(config_loader=lambda: {}).group_members()


def test_splitwise_config_slot(tmp_path, monkeypatch):
    p = str(tmp_path / "sw" / "splitwise.json")
    assert SW.ensure_config_slot(p) is True and SW.ensure_config_slot(p) is False
    assert stat.S_IMODE(os.stat(p).st_mode) == 0o600
    monkeypatch.delenv("PCAPI_SPLITWISE_API_KEY", raising=False)
    assert SW.load_config(p)["api_key"] == "" and SW.load_config(p)["group_id"] == 98264033
    monkeypatch.setenv("PCAPI_SPLITWISE_API_KEY", "envkey")
    assert SW.load_config(p)["api_key"] == "envkey"


# ---------------------------------------------------------------- service: ingest, merge, confirm, health

class FakeCollector:
    def __init__(self, name, result=None, exc=None):
        self.name = name
        self.result = result
        self.exc = exc
        self.calls = 0

    def collect(self, ctx):
        self.calls += 1
        if self.exc:
            raise self.exc
        return self.result or C.CollectResult()


@pytest.fixture
def svc(db):
    notes = []
    calls = []
    sw = SW.SplitwiseClient(config_loader=lambda: {"api_key": "k", "group_id": 98264033},
                            opener=fake_splitwise_opener(calls))
    clock = {"t": 1797856400.0}
    extras = []

    def notifier(t, b, link=None, extra=None):
        notes.append((t, b, link))
        extras.append(extra)

    s = ExpenseService(db, splitwise=sw, notifier=notifier,
                       config={"lookback_days": 3, "fast_poll_seconds": 300, "browser_poll_hours": 6,
                               "browser_poll_window": [0, 24], "trigger_cooldown_seconds": 600},
                       now=lambda: clock["t"])
    s.notes = notes
    s.extras = extras
    s.sw_calls = calls
    s.clock = clock
    return s


def amazon_order():
    d = fixture_json("amazon_now_407-8449263-0321142.json")
    return P.parse_amazon_now_page(d["url"], d["text"], "407-8449263-0321142", 10000)


def icici_alert(mid="a1", ts=None):
    return P.ParsedAlert(source="gmail_bank_alerts", bank="ICICI", amount_paise=94500, card_last4="7001",
                         merchant_raw="AMAZON PAY IN GROCERY", occurred_at=ts or 1797856410, message_id=mid)


def test_ingest_order_categorizes_and_defaults(svc):
    r = svc.ingest_order(amazon_order())
    assert r["created"]
    assert svc.ingest_order(amazon_order())["created"] is False  # dedupe by order id
    e = svc.pending()["expenses"][0]
    assert (e["kind"], e["category"], e["title"], e["wallet"], e["wallet_reason"]) == (
        "itemized", "Groceries", "Groceries", "CC: 7001 Amazon", "card")
    assert e["net_paise"] == 94500 and len(e["items"]) == 5
    assert all(i["members"] == ALL and i["rule"] == "shared_3" and not i["learned"] for i in e["items"])
    assert sum(e["split_preview"].values()) == 94500


def test_alert_then_order_merges(svc):
    a = svc.ingest_alert(icici_alert())
    assert a["status"] == "pending"
    r = svc.ingest_order(amazon_order())
    assert r["merged_alert"] == a["id"]
    pend = svc.pending()["expenses"]
    assert [e["kind"] for e in pend] == ["itemized"]


def test_order_then_alert_merges_and_duplicate_alerts(svc):
    svc.ingest_order(amazon_order())
    a = svc.ingest_alert(icici_alert())
    assert a["status"] == "merged"
    chai = P.ParsedAlert("gmail_bank_alerts", "YES BANK", 8000, "4309", "UPI_CHAI SUTTA BAR", 1797856000, "c1")
    first = svc.ingest_alert(chai)
    dup = svc.ingest_alert(P.ParsedAlert("gmail_bank_alerts", "YES BANK", 8000, "4309", "UPI_CHAI SUTTA BAR",
                                         1797856100, "c2"))
    assert first["status"] == "pending" and dup["status"] == "merged" and dup["merged_into"] == first["id"]
    assert svc.ingest_alert(chai)["created"] is False
    kinds = sorted(e["kind"] for e in svc.pending()["expenses"])
    assert kinds == ["itemized", "simple"]
    simple = [e for e in svc.pending()["expenses"] if e["kind"] == "simple"][0]
    assert simple["category"] == "Going out" and simple["wallet"] == "CC: 4309 Kiwi"


def test_confirm_posts_splitwise_learns_and_returns_cashew_links(svc):
    oid = svc.ingest_order(amazon_order())["id"]
    items = svc.pending()["expenses"][0]["items"]
    deo = [i for i in items if i["name"].startswith("Nivea")][0]
    body = {"items": [{"id": deo["id"], "members": ["ayush"]}], "category": "Groceries", "subcategory": None,
            "wallet": "CC: 7001 Amazon", "post_to_splitwise": True}
    code, res = svc.confirm(oid, body)
    assert code == 200, res
    assert sum(res["shares"].values()) == res["net_paise"] == 94500
    assert res["splitwise"] == {"posted": True, "expense_id": "555"}
    create = [c for c in svc.sw_calls if c[1].endswith("/create_expense")]
    assert len(create) == 1
    payload = json.loads(create[0][2])
    assert payload["cost"] == "945.00" and payload["group_id"] == 98264033
    owed = sum(to_paise(payload[f"users__{i}__owed_share"]) for i in range(3))
    assert owed == 94500 and payload["users__0__paid_share"] == "945.00"
    assert "Nivea Cool Kick Deodorant For Men" in payload["details"] and "(me)" in payload["details"]
    q = urllib.parse.parse_qs(urllib.parse.urlsplit(res["cashew_url"]).query)
    assert q["amount"] == [fmt_rupees(-res["ayush_share_paise"])] and q["account"] == ["CC: 7001 Amazon"]
    assert res["cashew_edit_url"].startswith("https://cashewapp.web.app/addTransactionRoute?")
    # idempotent re-confirm: no second Splitwise post
    code2, res2 = svc.confirm(oid, body)
    assert code2 == 200 and res2["already_confirmed"] and len([c for c in svc.sw_calls if "create_expense" in c[1]]) == 1
    assert svc.pending()["expenses"] == []
    # learned: next order with the same deodorant defaults to "self"
    assert svc.db.item_rule(CAT.item_key("Nivea Cool Kick Deodorant For Men"))["rule"] == "self"
    assert svc._default_members("Nivea Cool Kick Deodorant For Men 50 ml")[0] == ["ayush"]


def test_only_refund_reduces_preview_and_splitwise_cost(svc):
    order = amazon_order()
    order.refund_paise = 1234
    eid = svc.ingest_order(order)["id"]
    e, = svc.pending()["expenses"]
    assert (e["cashback_paise"], e["refund_paise"]) == (10000, 1234)
    assert sum(e["split_preview"].values()) == e["net_paise"] == 93266
    code, res = svc.confirm(eid, {"post_to_splitwise": True})
    assert code == 200 and res["shares"] == e["split_preview"]
    payload, = [json.loads(c[2]) for c in svc.sw_calls if c[1].endswith("/create_expense")]
    assert payload["cost"] == payload["users__0__paid_share"] == "932.66"
    assert "Refund -₹12.34" in payload["details"] and "Cashback ₹100 (not deducted)" in payload["details"]


def test_confirm_simple_self_skips_splitwise(svc):
    chai = svc.ingest_alert(P.ParsedAlert("gmail_bank_alerts", "YES BANK", 8000, "4309", "UPI_CHAI SUTTA BAR",
                                          1797856000, "c1"))
    code, res = svc.confirm(chai["id"], {"category": "Going out", "wallet": "CC: 4309 Kiwi", "post_to_splitwise": True,
                                         "title": "Chai"})
    assert code == 200 and res["splitwise"]["posted"] is False and res["ayush_share_paise"] == 8000
    assert not [c for c in svc.sw_calls if "create_expense" in c[1]]
    rule = [r for r in svc.db.rules() if r.source == "learned"][0]
    assert (rule.pattern, rule.category, rule.title) == ("chai sutta bar", "Going out", "Chai")


def test_confirm_validation_and_needs_config(svc, db):
    eid = svc.ingest_order(amazon_order())["id"]
    assert svc.confirm(eid, {"category": "Nope", "wallet": "Bank"})[0] == 400
    assert svc.confirm(eid, {"category": "Groceries", "subcategory": "Dinner", "wallet": "Bank"})[0] == 400
    assert svc.confirm(eid, {"category": "Groceries", "wallet": "Wallet X"})[0] == 400
    assert svc.confirm(eid, {"category": "Groceries", "wallet": "Bank", "items": [{"id": 1, "members": ["x"]}]})[0] == 400
    assert svc.confirm(9999, {})[0] == 404
    unconfigured = ExpenseService(db, splitwise=SW.SplitwiseClient(config_loader=lambda: {}),
                                  notifier=lambda *a, **k: None, config=dict(svc.cfg))
    code, res = unconfigured.confirm(eid, {"category": "Groceries", "wallet": "Bank", "post_to_splitwise": True})
    assert code == 409 and res["code"] == "NEEDS_CONFIG"
    assert db.one("SELECT status FROM pending_expenses WHERE id=?", (eid,))["status"] == "pending"
    sw = [h for h in unconfigured.health() if h["source"] == "splitwise"][0]
    assert sw["status"] == "needs_config" and sw["actionable"]
    # Splitwise down -> 502, still pending (retryable)
    failing = ExpenseService(db, splitwise=SW.SplitwiseClient(config_loader=lambda: {"api_key": "k"},
                                                              opener=fake_splitwise_opener([], status=500)),
                             notifier=lambda *a, **k: None, config=dict(svc.cfg))
    code, res = failing.confirm(eid, {"category": "Groceries", "wallet": "Bank", "post_to_splitwise": True})
    assert code == 502
    code, res = svc.ignore(eid)
    assert code == 200 and svc.pending()["expenses"] == []
    assert svc.confirm(eid, {"category": "Groceries", "wallet": "Bank"})[0] == 409


def test_health_transitions_notify_once_and_isolate_failures(svc):
    svc.collectors = {
        "blinkit": FakeCollector("blinkit", C.CollectResult(error=P.AuthExpired("Blinkit session expired"))),
        "zepto": FakeCollector("zepto", exc=RuntimeError("boom")),
        "gmail_bank_alerts": FakeCollector("gmail_bank_alerts", C.CollectResult(alerts=[icici_alert()])),
        "swiggy_instamart": FakeCollector("swiggy_instamart", C.CollectResult(
            error=P.ParseError("Swiggy Instamart: Grand Total missing"))),
        "amazon_now": FakeCollector("amazon_now", C.CollectResult(orders=[amazon_order()])),
        "sms_bank_alerts": FakeCollector("sms_bank_alerts"),
    }
    summary = svc.sync()
    assert summary["sources"] == {"sms_bank_alerts": "ok", "gmail_bank_alerts": "ok", "blinkit": "auth_expired",
                                  "zepto": "error",
                                  "swiggy_instamart": "parse_error", "amazon_now": "ok"}
    health = {h["source"]: h for h in svc.pending()["health"]}
    assert health["blinkit"]["status"] == "auth_expired" and "Log in again" in health["blinkit"]["message"]
    assert health["swiggy_instamart"]["status"] == "parse_error"
    assert health["amazon_now"]["status"] == "ok" and health["amazon_now"]["last_ok_at"]
    titles = [n[0] for n in svc.notes]
    assert "Blinkit: AUTH EXPIRED" in titles and "Swiggy Instamart: PARSE ERROR" in titles
    assert not any(t.startswith("Zepto") for t in titles)  # transient errors wait for 3 failures
    assert all(n[2] == "pccontrol://expenses" for n in svc.notes)
    # the alert merged into the Amazon order -> exactly one "ready to split" push
    assert any("ready to split" in t for t in titles)
    n_before = len(svc.notes)
    svc.collectors["amazon_now"].result = C.CollectResult()
    svc.collectors["gmail_bank_alerts"].result = C.CollectResult()
    svc.sync()
    svc.sync()
    titles = [n[0] for n in svc.notes[n_before:]]
    assert titles.count("Zepto: ERROR") == 1 and "Blinkit: AUTH EXPIRED" not in titles
    svc.collectors["blinkit"].result = C.CollectResult()
    svc.sync(["blinkit"])
    assert {h["source"]: h["status"] for h in svc.health()}["blinkit"] == "ok"
    svc.collectors["blinkit"].result = C.CollectResult(error=P.AuthExpired("again"))
    svc.sync(["blinkit"])
    assert svc.notes[-1][0] == "Blinkit: AUTH EXPIRED"  # re-notifies after a recovery


def test_grocery_alert_triggers_merchant_poll(svc):
    svc.collectors = {k: FakeCollector(k) for k in ("amazon_now", "swiggy_instamart", "blinkit", "zepto",
                                                    "sms_bank_alerts")}
    svc.collectors["gmail_bank_alerts"] = FakeCollector("gmail_bank_alerts", C.CollectResult(alerts=[
        P.ParsedAlert("gmail_bank_alerts", "YES BANK", 41485, "4309", "UPI_BLINKIT", 1797856000, "b1")]))
    svc.sync(["gmail_bank_alerts"])
    assert svc._trigger_pending == {"blinkit"}
    svc._last_fast = svc.clock["t"]
    svc._last_browser = svc.clock["t"]
    svc.poll_once()
    assert svc.collectors["blinkit"].calls == 1 and svc.collectors["zepto"].calls == 0
    assert svc._trigger_pending == set()


def test_poll_schedule_fast_and_browser(svc):
    svc.collectors = {k: FakeCollector(k) for k in ("amazon_now", "swiggy_instamart", "gmail_bank_alerts",
                                                    "blinkit", "zepto", "sms_bank_alerts")}
    svc.poll_once()
    assert all(svc.collectors[k].calls == 1 for k in svc.collectors)
    svc.clock["t"] += 301
    svc.poll_once()
    assert svc.collectors["gmail_bank_alerts"].calls == 2 and svc.collectors["blinkit"].calls == 1
    svc.clock["t"] += 6 * 3600
    svc.poll_once()
    assert svc.collectors["blinkit"].calls == 2


def test_build_details_lists_items_fees_and_shares(svc):
    eid = svc.ingest_order(amazon_order())["id"]
    row = svc.db.one("SELECT * FROM pending_expenses WHERE id=?", (eid,))
    items = svc._items(eid)
    res = S.split_expense([(i["amount_paise"], i["members"]) for i in items], row["total_paise"], 10000)
    text = build_details(row, items, res)
    assert text.splitlines()[0] == "Amazon Now · 407-8449263-0321142"
    assert "Nandu's Boneless Chicken Breast ×2 ₹392 (÷3)" in text
    assert "Cashback ₹100 (not deducted)" in text and "Paid ₹945 · Net ₹945" in text


# ---------------------------------------------------------------- collectors with fake I/O

class FakeHelium:
    """Scripted stand-in for HeliumClient: returns canned eval snapshots per step list."""

    def __init__(self, responder):
        self.responder = responder
        self.sessions = 0
        self.released = 0

    def eval_json(self, steps, tab_id=None, timeout=90.0):
        return self.responder(steps)

    def act(self, steps, tab_id=None, timeout=90.0, max_chars=0):
        return self.responder(steps)

    def net_json(self, pattern, tab_id=None):
        return self.responder([{"op": "net", "url_pattern": pattern}])

    from contextlib import contextmanager

    @contextmanager
    def session(self):
        self.sessions += 1
        try:
            yield "TAB1"
        finally:
            self.released += 1


class FakeWacli:
    def __init__(self, msgs):
        self.msgs = msgs

    def messages(self, chat, after_iso, limit=50):
        assert chat == C.AMAZON_NOW_JID
        return self.msgs


WA_DELIVERED = {"Text": "Your Amazon Now *order: 407-8449263-0321142* has been delivered in *8 mins*! Good news, "
                        "*₹100* *cashback* will be added", "Timestamp": "2026-12-21T12:41:13Z", "MsgID": "m"}


def test_amazon_collector_end_to_end_and_auth_expired(db):
    fx = fixture_json("amazon_now_407-8449263-0321142.json")

    def ok(steps):
        if any(s.get("op") == "goto" for s in steps):
            return {"url": fx["url"], "text": fx["text"]}
        return {"url": fx["url"], "text": fx["text"]}

    hel = FakeHelium(ok)
    col = C.AmazonNowCollector(FakeWacli([WA_DELIVERED]), hel)
    ctx = C.CollectContext(db=db, lookback_days=3, allow_browser=True, now=lambda: 1797856400.0)
    res = col.collect(ctx)
    assert res.error is None and len(res.orders) == 1 and res.orders[0].cashback_paise == 10000
    assert hel.sessions == hel.released == 1
    assert db.query("SELECT * FROM fetch_queue") == []

    def logged_out(steps):
        return {"url": "https://www.amazon.in/ap/signin?openid.return_to=x", "text": "Sign in"}

    hel2 = FakeHelium(logged_out)
    db2_ctx = C.CollectContext(db=db, lookback_days=3, allow_browser=True, now=lambda: 1797856400.0)
    res = C.AmazonNowCollector(FakeWacli([WA_DELIVERED]), hel2).collect(db2_ctx)
    assert isinstance(res.error, P.AuthExpired) and res.orders == []
    q = db.query("SELECT * FROM fetch_queue")
    assert len(q) == 1 and q[0]["attempts"] == 1  # kept for retry after re-login
    # no browser allowed -> stays queued, no helium session
    hel3 = FakeHelium(ok)
    res = C.AmazonNowCollector(FakeWacli([]), hel3).collect(C.CollectContext(db=db, allow_browser=False,
                                                                           now=lambda: 1797856400.0))
    assert res.skipped and hel3.sessions == 0


def test_blinkit_collector_login_wall_and_orders(db):
    fx = fixture_json("blinkit_order_single.json")

    def logged_out(steps):
        if steps[-1].get("js") == C.JS_BLINKIT_CARDS:
            raise P.CollectorError("helium step failed: wait timed out")
        return {"url": "https://blinkit.com/", "text": "Login\nEnter phone number"}

    res = C.BlinkitCollector(FakeHelium(logged_out)).collect(
        C.CollectContext(db=db, now=lambda: 1797900000.0))
    assert isinstance(res.error, P.AuthExpired)

    def ok(steps):
        if steps[-1].get("js") == C.JS_BLINKIT_CARDS:
            return ["Arrived in 7 minutes₹414.85•11 Dec, 6:20 pm", "Arrived in 8 minutes₹505•23 Oct, 6:33 pm"]
        return {"url": fx["url"], "text": fx["text"]}

    now = dt.datetime(2026, 12, 12, 10, 0, tzinfo=P.IST).timestamp()
    col = C.BlinkitCollector(FakeHelium(ok))
    res = col.collect(C.CollectContext(db=db, lookback_days=3, now=lambda: now))
    assert res.error is None and [o.order_id for o in res.orders] == ["ORD91893647594"]  # Oct order outside window
    res = col.collect(C.CollectContext(db=db, lookback_days=3, now=lambda: now))
    assert res.orders == []  # card remembered


def test_blinkit_collector_relative_card_changes_label(db):
    now = dt.datetime(2026, 12, 27, 6, tzinfo=P.IST)
    label = "Arrived in 8 minutes₹321•Today, 12:34 am"
    seen = "Arrived in 16 minutes₹542•25 Dec, 12:55 pm"
    surge = "Arrived in 27 minutes₹351•25 Dec, 2:38 am"
    db.set_state("blinkit", {"seen_cards": [seen]})
    opened = []

    def respond(steps):
        if steps[-1].get("js") == C.JS_BLINKIT_CARDS:
            return [label, label, seen, surge]
        target = next(s["target"]["name"] for s in steps if s["op"] == "click")
        opened.append(target)
        if target == surge:
            return fixture_json("blinkit_order_surge.json")
        assert target == label
        # The newest card opens a delivery screen before the bill.
        assert any("View order summary" in s.get("js", "") for s in steps)
        assert steps[-1]["js"] == C.JS_BLINKIT_RECEIPT
        assert not any(s["op"] == "scroll" for s in steps)
        return fixture_json("blinkit_order_today.json")

    col = C.BlinkitCollector(FakeHelium(respond))
    ctx = C.CollectContext(db=db, now=lambda: now.timestamp())
    res = col.collect(ctx)
    assert res.error is None and [o.total_paise for o in res.orders] == [32100, 35100]
    assert res.orders[0].occurred_at == int(now.replace(hour=0, minute=33).timestamp())
    for day in ("Yesterday", "27 Dec"):
        now += dt.timedelta(days=1)
        label = f"Arrived in 8 minutes₹321•{day}, 12:34 am"
        res = col.collect(ctx)
        assert res.error is None and res.orders == []
    assert len(opened) == 2


def test_zepto_collector_uses_captured_json(db):
    detail = fixture_json("zepto_order_detail.json")

    def responder(steps):
        if steps[0].get("op") == "net":
            return {"orders": [ZEPTO_SUMMARY]} if steps[0]["url_pattern"] == "api/v2/order/" else detail
        return "OK"

    now = dt.datetime(2026, 12, 3, 10, 0, tzinfo=P.IST).timestamp()
    res = C.ZeptoCollector(FakeHelium(responder)).collect(C.CollectContext(db=db, lookback_days=3, now=lambda: now))
    assert res.error is None and res.orders[0].order_id == "SLHORBHSU99664"

    def logged_out(steps):
        if steps[0].get("op") == "goto":
            raise P.CollectorError("wait_net timed out")
        return {"url": "https://www.zepto.com/", "text": "Login\nSearch for"}

    res = C.ZeptoCollector(FakeHelium(logged_out)).collect(C.CollectContext(db=db, now=lambda: now))
    assert isinstance(res.error, P.AuthExpired)


def test_helium_client_eval_parsing_and_errors():
    from expenses.clients import HeliumClient
    text = 'OK [2/2] goto x -> eval (1ms)\nEVAL: {"url":"u","text":"a\\nb"}\nEVAL: plain'
    assert HeliumClient.evals(text) == [{"url": "u", "text": "a\nb"}, "plain"]

    def opener(req, timeout=None):
        body = json.loads(req.data)
        if body["name"] == "browser_act":
            return FakeResp(json.dumps({"text": "Completed before error: goto\nERROR: wait timed out"}).encode())
        return FakeResp(b'{"text":"{}"}')
    cli = HeliumClient(base_url="http://h", token_file="/nonexistent", opener=opener)
    with pytest.raises(P.CollectorError):
        cli.act([{"op": "goto", "url": "x"}])

    def needs_human(req, timeout=None):
        return FakeResp(json.dumps({"text": 'x\n{\n  "status": "needs_human"\n}'}).encode())
    with pytest.raises(P.AuthExpired):
        HeliumClient(base_url="http://h", token_file="/nonexistent", opener=needs_human).act([])


def test_helium_session_sleeps_only_when_idle():
    from expenses.clients import HeliumClient

    def run(tabs_listing):
        calls = []

        def opener(req, timeout=None):
            body = json.loads(req.data)
            calls.append((body["name"], body["arguments"].get("action")))
            name, action = body["name"], body["arguments"].get("action")
            if name == "browser_tabs" and action == "open":
                text = "Opened tab T1 -> about:blank"
            elif name == "browser_tabs" and action == "list":
                text = tabs_listing
            elif name == "browser_session" and action == "status":
                text = json.dumps({"running": True, "activeTabs": 1, "activeHandoffs": 0})
            else:
                text = "ok"
            return FakeResp(json.dumps({"text": text}).encode())

        with HeliumClient(base_url="http://h", token_file="/nonexistent", opener=opener).session() as tab:
            assert tab == "T1"
        return calls

    calls = run("  [1] AAA | about:blank | about:blank")
    assert ("browser_tabs", "close") in calls and calls[-1] == ("browser_session", "sleep")
    calls = run("* [1] BBB | Gmail | https://mail.google.com/")
    assert ("browser_session", "sleep") not in calls


def test_gmail_client_refresh_errors(tmp_path):
    from expenses.clients import GmailClient
    with pytest.raises(P.NeedsConfig):
        GmailClient(cred_dir=str(tmp_path)).search("x")
    (tmp_path / "a.neekhar01@gmail.com.json").write_text(json.dumps(
        {"refresh_token": "r", "client_id": "c", "client_secret": "s"}))

    def opener(req, timeout=None):
        raise urllib.error.HTTPError(req.full_url, 400, "invalid_grant", {}, io.BytesIO(b"{}"))
    with pytest.raises(P.AuthExpired):
        GmailClient(cred_dir=str(tmp_path), opener=opener).search("x")


# ---------------------------------------------------------------- category guesses + one-tap log

TREE = [{"name": n, "income": n == "Income", "subcategories": subs} for n, subs in (
    ("Income", []), ("Balance Correction", []), ("Dining", ["Breakfast", "Lunch", "Dinner", "Snacks"]),
    ("Groceries", []), ("Shopping", []), ("Travel", ["Cab", "Train", "Hotel"]), ("Bike", ["Fuel", "Wash"]),
    ("Going out", []), ("Cat", []), ("Looksmaxxing", []), ("Health", []), ("Subscriptions", []),
    ("Miscellaneous", []))]


@pytest.mark.parametrize("merchant,hour,expected", [
    ("DISTRICTDININGCYBS", 21, ("Dining", "Dinner", "keyword")),   # glued bank string
    ("UPI_SHARMA RESTAURANT", 13, ("Dining", "Lunch", "keyword")),
    ("Uber Eats", 9, ("Dining", "Breakfast", "keyword")),          # longer keyword beats "uber"
    ("UBER INDIA SYSTEMS PVT LTD", 13, ("Travel", "Cab", "keyword")),
    ("Bharat Petroleum", 13, ("Bike", "Fuel", "keyword")),
    ("City Hospital", 13, ("Health", None, "keyword")),
    ("Blue Hospitality", 13, ("Dining", "Lunch", "keyword")),
    ("AMAZON PAY IN G", 13, ("Groceries", None, "keyword")),       # truncated by the bank
    ("AMAZON SELLER SERVICES", 13, ("Shopping", None, "keyword")),
    ("Third Wave Coffee", 13, ("Dining", "Snacks", "keyword")),
    ("Barbeque Nation", 20, ("Dining", "Dinner", "keyword")),      # not "bar"
    ("SBI Bike Wash", 13, ("Bike", "Wash", "keyword")),            # configured subcategory name
    ("Mandakini Nandi", 13, ("Miscellaneous", None, "fallback")),
    ("", None, ("Miscellaneous", None, "fallback")),
])
def test_guess_category(merchant, hour, expected):
    g = CAT.guess_category([merchant], TREE, hour=hour)
    assert (g.category, g.subcategory, g.source) == expected


def test_guess_category_respects_configured_tree():
    assert CAT.guess_category(["Uber"], []) is None
    assert CAT.guess_category(["Uber"], [{"name": "Income", "income": True, "subcategories": []}]) is None
    tree = [{"name": "Transport", "income": False, "subcategories": []},
            {"name": "Dining", "income": False, "subcategories": []}]
    assert CAT.guess_category(["Dominos"], tree, hour=13) == CAT.Guess("Dining", None, "keyword", "dominos")
    assert CAT.guess_category(["Uber"], tree).source == "fallback"  # no Travel category to map to
    items = CAT.guess_category(["Corner"], TREE, item_names=["Whiskas tuna", "Cat litter 5 kg", "Pen"])
    assert (items.category, items.source) == ("Cat", "keyword")
    assert CAT.guess_category(["Corner"], TREE, item_names=["Pen", "Tape"]).category == "Groceries"


def _new_merchant(svc, mid="n1", merchant="DISTRICTDININGCYBS", ts=1797856000):
    return svc.ingest_alert(P.ParsedAlert("sms_bank_alerts", "HSBC", 120000, "4167", merchant, ts, mid))["id"]


def test_pending_prefills_guess_without_storing_it(svc):
    eid = _new_merchant(svc)
    e = svc.pending()["expenses"][0]
    assert (e["category"], e["category_source"]) == ("Dining", "keyword")
    assert svc.db.one("SELECT category FROM pending_expenses WHERE id=?", (eid,))["category"] is None
    svc.ingest_alert(P.ParsedAlert("sms_bank_alerts", "YES BANK", 8000, "4309", "SUTTA", 1797856000, "c1"))
    known = [x for x in svc.pending()["expenses"] if x["id"] != eid][0]
    assert (known["category"], known["category_source"]) == ("Going out", "memory")


@pytest.mark.parametrize("body", [
    {}, {"category": "", "subcategory": None}, {"category": None, "members": ["ayush"], "post_to_splitwise": False}])
def test_confirm_without_category_uses_guess_and_does_not_learn(svc, body):
    eid = _new_merchant(svc)
    code, res = svc.confirm(eid, body)
    assert code == 200, res
    assert res["category"] == "Dining" and res["category_guessed"] is True and res["ayush_share_paise"] == 120000
    q = urllib.parse.parse_qs(urllib.parse.urlsplit(res["cashew_url"]).query)
    assert q["category"] == ["Dining"] and q["amount"] == ["-1200.00"]
    assert not [r for r in svc.db.rules() if r.source == "learned"]
    again = svc.confirm(eid, body)[1]
    assert again["already_confirmed"] and again["category"] == "Dining" and again["cashew_url"] == res["cashew_url"]


def test_unchanged_guess_is_not_learned_but_a_manual_pick_is(svc):
    m = "UPI_SHARMA RESTAURANT"
    first, second, third = (_new_merchant(svc, f"n{i}", merchant=m, ts=1797856000 + i * 7200) for i in range(3))
    e = [x for x in svc.pending()["expenses"] if x["id"] == first][0]
    code, res = svc.confirm(first, {"category": e["category"], "subcategory": e["subcategory"], "wallet": e["wallet"]})
    assert code == 200 and res["category_guessed"] and svc.db.learned_rule(m) is None
    code, res = svc.confirm(second, {"category": "Going out", "wallet": e["wallet"]})
    assert code == 200 and not res["category_guessed"]
    assert svc.db.learned_rule(m).category == "Going out"
    # an expense already waiting in the queue picks up the new memory
    e = svc.pending()["expenses"][0]
    assert (e["id"], e["category"], e["category_source"]) == (third, "Going out", "memory")


def test_confirm_without_category_prefers_memory(svc):
    eid = svc.ingest_alert(P.ParsedAlert("gmail_bank_alerts", "YES BANK", 8000, "4309", "UPI_CHAI SUTTA BAR",
                                         1797856000, "c1"))["id"]
    code, res = svc.confirm(eid, {})
    assert code == 200 and res["category"] == "Going out" and res["category_guessed"] is False


def test_quick_log_itemized_is_all_self_and_keeps_item_memory(svc):
    eid = svc.ingest_order(amazon_order())["id"]
    code, res = svc.confirm(eid, {"members": ["ayush"], "post_to_splitwise": False})
    assert code == 200 and res["category"] == "Groceries"
    assert res["ayush_share_paise"] == res["net_paise"] == 94500 and not res["splitwise"]["posted"]
    assert svc.db.query("SELECT * FROM item_split_rules") == []
    assert not [c for c in svc.sw_calls if "create_expense" in c[1]]


def test_push_for_single_expense_carries_expense_id(svc):
    eid = _new_merchant(svc)
    svc._notify_new([eid])
    title, body, link = svc.notes[-1]
    assert "₹1,200" in title and "Dining" in body and "(guess)" in body and link == "pccontrol://expenses"
    x = svc.extras[-1]
    assert x["expense_id"] == str(eid) and x["expense_kind"] == "simple" and x["category"] == "Dining"
    assert x["merchant"] == "Districtdiningcybs" and all(isinstance(v, str) for v in x.values())
    # several at once: a summary, nothing to log in one tap; health pushes never carry an id either
    svc._notify_new([eid, _new_merchant(svc, "n2", "OTHER SHOP", 1797866000)])
    assert svc.extras[-1] is None
    svc._set_health("blinkit", "auth_expired", "x")
    assert svc.extras[-1] is None


def test_expense_id_reaches_the_fcm_payload(svc, tmp_path, monkeypatch):
    queued = []

    class FakePush:
        tokens = {"t": {}}

        def configured(self):
            return True

        def status(self):
            return {}

        def notify(self, nid, title, body, extra=None):
            queued.append(extra)

    monkeypatch.setattr(pcapi, "NOTIFY", pcapi.Notify(FakePush(), data_dir=str(tmp_path / "nd")))
    svc.notifier = pcapi._expenses_notify
    eid = _new_merchant(svc)
    svc._notify_new([eid])
    assert len(queued) == 1
    assert queued[0]["cat"] == "expenses" and queued[0]["expense_id"] == str(eid)
    assert queued[0]["link"] == "pccontrol://expenses" and queued[0]["merchant"] == "Districtdiningcybs"


# ---------------------------------------------------------------- HTTP routes

@pytest.fixture
def exp_server(tmp_path, db):
    local_tok_file = str(tmp_path / "local-token")
    auth_store = auth_users_mod.AuthStore(users_path=str(tmp_path / "users.json"),
                                          sessions_path=str(tmp_path / "sessions.json"))
    auth_store.ensure_initialized()
    _, inv = auth_store.create_invite("amrita")
    _, _, member_token = auth_store.redeem_invite(inv["code"], "member-password-1234", device_label="t")
    calls = []
    service = ExpenseService(db, splitwise=SW.SplitwiseClient(config_loader=lambda: {"api_key": "k"},
                                                              opener=fake_splitwise_opener(calls)),
                             notifier=lambda *a, **k: None, config=dict(DEFAULTS_FOR_TEST))
    service.collectors = {k: FakeCollector(k) for k in ("amazon_now", "swiggy_instamart", "gmail_bank_alerts",
                                                        "blinkit", "zepto", "sms_bank_alerts")}
    srv = pcapi.Server(("127.0.0.1", 0), pcapi.H)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    base = f"http://127.0.0.1:{srv.server_address[1]}"
    patches = [mock.patch.object(pcapi, "LOCAL_TOKEN_FILE", local_tok_file),
               mock.patch.object(pcapi, "AUTH_USERS", auth_store),
               mock.patch.object(pcapi, "EXPENSES", service)]
    for p in patches:
        p.start()
    tok = pcapi.local_token()

    def req(method, path, body=None, headers=None):
        hdrs = {"X-PC-Local-Token": tok} if headers is None else dict(headers)
        data = json.dumps(body).encode() if body is not None else None
        if data:
            hdrs["Content-Type"] = "application/json"
        r = urllib.request.Request(base + path, data=data, headers=hdrs, method=method)
        try:
            with urllib.request.urlopen(r, timeout=10) as resp:
                return resp.status, json.loads(resp.read())
        except urllib.error.HTTPError as exc:
            raw = exc.read()
            exc.close()
            return exc.code, json.loads(raw or b"{}")

    yield {"req": req, "service": service, "member_token": member_token}
    for p in reversed(patches):
        p.stop()
    srv.shutdown()
    srv.server_close()


DEFAULTS_FOR_TEST = {"lookback_days": 3, "fast_poll_seconds": 300, "browser_poll_hours": 6,
                     "browser_poll_window": [8, 24], "trigger_cooldown_seconds": 600}


def test_http_expenses_routes(exp_server):
    req, service = exp_server["req"], exp_server["service"]
    code, meta = req("GET", "/pc/api/expenses/meta")
    assert code == 200
    assert "Groceries" in [c["name"] for c in meta["categories"]] and "CC: 4309 Kiwi" in meta["wallets"]
    assert [m["key"] for m in meta["members"]] == ["ayush", "shivam", "vansh"]
    assert meta["members"][1]["splitwise_id"] == 22 and meta["splitwise"]["group_name"] == "Luxtay New"
    eid = service.ingest_order(amazon_order())["id"]
    code, pend = req("GET", "/pc/api/expenses/pending")
    assert code == 200 and pend["expenses"][0]["id"] == eid
    assert {h["source"] for h in pend["health"]} >= {"amazon_now", "blinkit", "zepto", "swiggy_instamart",
                                                     "gmail_bank_alerts", "splitwise"}
    assert req("POST", "/pc/api/expenses/sync", {"sources": ["nope"]})[0] == 400
    assert req("POST", "/pc/api/expenses/sync", {"sources": "blinkit"})[0] == 400
    code, res = req("POST", "/pc/api/expenses/sync", {"sources": ["blinkit"]})
    assert code == 202 and res["sources"] == ["blinkit"]
    code, res = req("POST", f"/pc/api/expenses/{eid}/confirm",
                    {"category": "Groceries", "wallet": "CC: 7001 Amazon", "post_to_splitwise": False})
    assert code == 200 and res["cashew_url"].startswith("https://cashewapp.web.app/addTransaction?")
    quick = _new_merchant(service)
    code, res = req("POST", f"/pc/api/expenses/{quick}/confirm", {"members": ["ayush"], "post_to_splitwise": False})
    assert code == 200 and res["category"] == "Dining" and res["category_guessed"] is True and res["cashew_url"]
    assert req("POST", "/pc/api/expenses/424242/ignore", {})[0] == 404
    assert req("POST", "/pc/api/expenses/abc/ignore", {})[0] == 404


def test_pending_api_hides_sms_and_email_until_itemized_receipt(exp_server):
    req, service = exp_server["req"], exp_server["service"]
    pushes = []
    service.notifier = lambda *args, extra=None: pushes.append(extra)
    service.now = lambda: SMS_T0
    service.collectors["sms_bank_alerts"].result = C.CollectResult(alerts=[_sms(5)])
    service.collectors["gmail_bank_alerts"].result = C.CollectResult(alerts=[icici_alert()])
    service.sync(["sms_bank_alerts"], allow_browser=False)
    service.sync(["gmail_bank_alerts"], allow_browser=False)
    assert req("GET", "/pc/api/expenses/pending")[1]["expenses"] == [] and not pushes
    service.now = lambda: SMS_T0 + 660
    service.collectors["amazon_now"].result = C.CollectResult(orders=[amazon_order()])
    service.sync(["amazon_now"])
    order, = req("GET", "/pc/api/expenses/pending")[1]["expenses"]
    assert order["kind"] == "itemized" and order["status"] == "pending"
    assert len(pushes) == 1 and pushes[0]["expense_id"] == str(order["id"])
    assert len(service.db.query("SELECT 1 FROM pending_expenses WHERE status='merged'")) == 2


def test_http_expenses_require_admin(exp_server):
    req = exp_server["req"]
    assert req("GET", "/pc/api/expenses/pending", headers={})[0] == 403
    member = {"Authorization": f"Bearer {exp_server['member_token']}"}
    assert req("GET", "/pc/api/expenses/pending", headers=member)[0] == 403
    assert req("GET", "/pc/api/expenses/meta", headers=member)[0] == 403
    assert req("POST", "/pc/api/expenses/1/confirm", body={}, headers=member)[0] == 403


def test_expenses_notify_category_registered():
    assert "expenses" in pcapi.CAT_IDS


# ---------------------------------------------------------------- Splitwise via helium session cookies

GROUP_JSON = {"group": {"id": 98264033, "name": "Luxtay New", "members": [
    {"id": 74578774, "first_name": "Vansh", "last_name": "Sehgal"},
    {"id": 53642463, "first_name": "Ayush", "last_name": "Neekhar"},
    {"id": 66510908, "first_name": "Shivam", "last_name": "Goswami"}]}}


def test_session_script_embeds_only_json_literals():
    js = SW.session_script("post", "create_expense", {"description": "a'b\"</script>\u2028", "cost": "1.00"})
    assert 'const path="create_expense", method="POST", body={' in js
    assert "\\u2028" in js and "a'b\\\"</script>" in js
    assert "X-CSRF-Token" in js and "credentials:'include'" in js
    assert "body=null" in SW.session_script("GET", "get_group/98264033", None)


def test_parse_session_result_statuses():
    assert SW.parse_session_result(json.dumps({"auth": True, "status": 200, "body": json.dumps(GROUP_JSON)})) == GROUP_JSON
    with pytest.raises(P.AuthExpired):
        SW.parse_session_result({"auth": False, "url": "https://www.splitwise.com/login"})
    for code in (401, 403):
        with pytest.raises(P.AuthExpired):
            SW.parse_session_result({"auth": True, "status": code, "body": "{}"})
    with pytest.raises(P.CollectorError):
        SW.parse_session_result({"auth": True, "status": 500, "body": ""})
    with pytest.raises(P.CollectorError):
        SW.parse_session_result("not json")


def test_splitwise_session_mode_and_api_key_override():
    calls = []

    def transport(method, path, body):
        calls.append((method, path, body))
        if path.startswith("get_group/"):
            return GROUP_JSON
        return {"expenses": [{"id": 777}], "errors": {}}

    cli = SW.SplitwiseClient(config_loader=lambda: {"api_key": "", "group_id": 98264033}, session_transport=transport)
    assert cli.mode == "session" and cli.configured() and not cli.has_api_key()
    g = cli.group_members()
    assert g["ids"] == {"ayush": 53642463, "shivam": 66510908, "vansh": 74578774}
    assert [m["name"] for m in g["members"]] == ["Ayush Neekhar", "Shivam Goswami", "Vansh Sehgal"]
    assert cli.create_expense({"cost": "1.00"})["id"] == 777
    assert calls == [("GET", "get_group/98264033", None), ("POST", "create_expense", {"cost": "1.00"})]
    with pytest.raises(P.CollectorError):
        cli._request("GET", "delete_group/98264033")  # only whitelisted endpoints
    api_calls = []
    keyed = SW.SplitwiseClient(config_loader=lambda: {"api_key": "k"}, opener=fake_splitwise_opener(api_calls),
                               session_transport=transport)
    assert keyed.mode == "api_key"
    keyed.group_members()
    assert len(api_calls) == 1 and len(calls) == 2  # key wins, helium untouched
    assert SW.SplitwiseClient(config_loader=lambda: {}).mode == "none"


def test_helium_splitwise_transport_uses_private_session():
    seen = []

    def responder(steps):
        seen.append(steps)
        return json.dumps({"auth": True, "status": 200, "body": json.dumps(GROUP_JSON)})

    hel = FakeHelium(responder)
    res = SW.HeliumSplitwiseTransport(hel)("GET", "get_group/98264033", None)
    assert res == GROUP_JSON and hel.sessions == hel.released == 1
    assert seen[0][0] == {"op": "goto", "url": "https://secure.splitwise.com/", "wait_until": "load"}
    logged_out = FakeHelium(lambda steps: {"auth": False, "url": "https://www.splitwise.com/"})
    with pytest.raises(P.AuthExpired):
        SW.HeliumSplitwiseTransport(logged_out)("GET", "get_group/98264033", None)
    assert logged_out.released == 1


def test_service_splitwise_health_via_session(db):
    notes = []
    state = {"auth": True}

    def transport(method, path, body):
        if not state["auth"]:
            raise P.AuthExpired("Splitwise is logged out in Helium")
        return GROUP_JSON

    svc = ExpenseService(db, splitwise=SW.SplitwiseClient(config_loader=lambda: {}, session_transport=transport),
                         notifier=lambda t, b, link=None: notes.append(t), config=dict(DEFAULTS_FOR_TEST))
    sw = lambda: {h["source"]: h for h in svc.health()}["splitwise"]  # noqa: E731
    assert sw()["status"] == "unknown" and not sw()["actionable"]
    meta = svc.meta()
    assert meta["splitwise"]["status"] == "ok" and meta["splitwise"]["mode"] == "session"
    assert [m["splitwise_id"] for m in meta["members"]] == [53642463, 66510908, 74578774]
    assert sw()["status"] == "ok"
    state["auth"] = False
    assert svc.check_splitwise(force=True)["status"] == "auth_expired"
    svc.check_splitwise(force=True)
    assert sw()["status"] == "auth_expired" and "Log in at secure.splitwise.com" in sw()["message"]
    assert notes.count("Splitwise: AUTH EXPIRED") == 1
    state["auth"] = True
    assert svc.check_splitwise(force=True)["status"] == "ok"


# ---------------------------------------------------------------- bank / card SMS (sanitized synthetic copies of
# the real templates in sms.db: amounts, refs, balances and payees are made up)

import sms as sms_mod  # noqa: E402

SMS_T0 = 1797856400  # 2026-12-21 18:03:20 IST
SMS_SPENDS = [
    # (sender, body, bank, card, merchant, amount_paise, wallet)
    ("VM-PNBSMS-S", "A/c X1234 debited INR 1180.00 Dt 22-11-26 18:19:54 to TEST SHOP NAME thru UPI:600000000001."
     "Bal INR 1000.00 Not u?Fwd this SMS to 9000000000 to block UPI.-PNB", "PNB", None, "TEST SHOP NAME", 118000, "Bank"),
    ("VA-PNBCCD-S", "PNB Credit Card 3807 debited with Rs.80 [CODE:AB1234] at PRIME TOLL on 15-12-2026 20:46 through "
     "UPI: 600000000002 Avl limit Rs. 1000.00. -PNB", "PNB Card", "3807", "PRIME TOLL", 8000, "CC: 3807 PNB"),
    ("VM-PNBCCD-S", "Your PNB Credit Card 3807 debited with Rs.511.93 [CODE:CD5678] at ZOMATOCYBS             NEWDEL on "
     "04-12-2026 13:51. Your available credit limit is Rs 1000.00. PNB", "PNB Card", "3807", "ZOMATOCYBS", 51193,
     "CC: 3807 PNB"),
    ("JM-HSBCIN-S", "HSBC Credit Card xx4167 used at RAZ*AMUL for INR 4500.00 on 23/12/26. Avl limit INR 1000.00; due "
     "INR 10.00. Call +910000000000 to report fraud.", "HSBC", "4167", "RAZ*AMUL", 450000, "CC: 4167 Live+"),
    ("JM-HSBCIN-S", "HSBC Credit Card xx4167 used for INR 1500.00 at COUNTRY DELIGHT on 11/12/26 without additional "
     "factor authentication. If not you, call 18000000000.", "HSBC", "4167", "COUNTRY DELIGHT", 150000, "CC: 4167 Live+"),
    ("BP-ICICIT-S", "INR 945.00 spent using ICICI Bank Card XX7001 on 21-Dec-26 on AMAZON PAY IN G. Avl Limit: INR "
     "1,000.00. If not you, call 1800 0000/SMS BLOCK 7001 to 9000000000.", "ICICI", "7001", "AMAZON PAY IN G", 94500,
     "CC: 7001 Amazon"),
    ("BP-ICICIT-S", "Rs 30,652.76 spent on ICICI Bank Card XX7001 on 20-Dec-26 at HDFC ERGO GIC O. Avl Lmt: Rs 1,000.00. "
     "To dispute, call 18000000/SMS BLOCK 7001 to 9000000000. To convert this txn to EMI give a missed call on "
     "9000000000.", "ICICI", "7001", "HDFC ERGO GIC O", 3065276, "CC: 7001 Amazon"),
    ("VM-SBICRD-S", "Rs.414.85 spent on your SBI Credit Card ending 1803 at RSPBLINKMERCEPVT on 11/12/26. Trxn. not "
     "done by you? Report at https://example.invalid/Dispute", "SBI Card", "1803", "RSPBLINKMERCEPVT", 41485,
     "SBI Eternal: 1803"),
    ("AX-YESBNK-S", "INR 90.00 spent on YES BANK Card X4309 @UPI_CHAI SUTTA BAR 15-12-2026 12:28:32 am. Avl Lmt INR "
     "1,000.00. SMS BLKCC 4309 to 9000000000 if not you", "YES BANK", "4309", "CHAI SUTTA BAR", 9000, "CC: 4309 Kiwi"),
    ("AX-YESBNK-S", "INR 489.00 spent on YES BANK Card X4309 @UPA_GOOGLE PLAY 19-12-2026 10:02:22 am. Avl Lmt INR "
     "1,000.00. SMS BLKCC 4309 to 9000000000 if not you", "YES BANK", "4309", "GOOGLE PLAY", 48900, "CC: 4309 Kiwi"),
]

SMS_NOISE_CASES = [
    "A/c X1234 debited INR 291550.00 Dt 23-12-26 11:40:24 to MUTUAL FUNDS IC thru UPI:600000000003.Bal INR 1.00 -PNB",
    "A/c X1234 debited INR 59395.94 Dt 03-12-26 08:13:50 to CRED Club thru UPI:600000000004.Bal INR 1.00 -PNB",
    "A/c X1234 debited INR 9636.00 Dt 16-12-26 12:58:26 to GROWW INVEST TE thru UPI:600000000005.Bal INR 1.00 -PNB",
    "A/c X1234 debited INR 1.00 Dt 30-11-26 20:26:10 to SBI CREDIT CARD thru UPI:600000000006.Bal INR 1.00 -PNB",
    "A/c X1234 credited INR 500.00 Dt 23-12-26 by UPI from TEST PERSON.Bal INR 1.00 -PNB",
    "Payment of Rs 18403.45 received as payment towards your credit card ending 4167 via CRED CCBP. Thank you.",
    "Dear Customer, we have received a payment of INR 18403.45 for credit card ending 4167 on 30-NOV-26.",
    "Your COUNTRYDELIG Merchant payment e-mandate MIN - X1 for Rs 1500 is due on 11/12/2026 and will be processed "
    "through HSBC card ending with 4167.",
    "Rs.299 will be debited from your A/c X1234 on 25-12-2026 towards Apple Services UPI AutoPay.",
    "Your RuPay Credit Card has been successfully debited with Rs.489.00 on 19/12/2026 towards Google Play UPI AutoPay, "
    "x@bank.-Yes Bank",
    "Dear Customer, your transaction of JPY 100.00 on ICICI Bank Credit Card XX7001 at GOOGLE dated 09-Dec-26 has been "
    "reversed.",
    "USD 2.89 spent using ICICI Bank Card XX7001 on 04-Dec-26 on GOOGLE *GOOGLE*. Avl Limit: INR 1,000.00.",
    "JPY200 spent on your SBI Credit Card ending 1803 at GOOGLETEMPORARYHOLD on 16/12/26.",
    "Dear SBI Cardholder, Txn of USD1.95 on Card ending with XX1803 at GOOGLE on 17-12-26 has been declined.",
    "INR 2.00 transaction failed: incorrect PIN. Retry with correct PIN.",
    "123456 is your OTP for a transaction of INR 945.00 on ICICI Bank Card XX7001. Do not share.",
    "Congrats! You've earned INR 915.00 cashback on your HSBC Live+ Credit Card for Nov26 statement spends.",
    "HSBC Credit Card ending 4167 : Total due: 18403.45, minimum due: 195.63; pay by 12-Dec-26.",
    "Ac XX1234 Debited with Rs.100000.00,02-12-2026 14:23:30 via NEFT Ref:TEST/1/Ay.Charges Rs.0. Avl Bal Rs.1.00",
    "Ac XX1234 Debited with Rs.30000.00, 01-12-2026 08:57:27. Aval Bal Rs.1.00 CR. Helpline 1800-PNB",
    "Convert your purchase of Rs 13,926 to EMI at 13% p.a. Give a missed call on 9000000000.",
]


@pytest.mark.parametrize("sender,body,bank,card,merchant,amount,wallet", SMS_SPENDS)
def test_bank_sms_templates(sender, body, bank, card, merchant, amount, wallet):
    a = P.parse_bank_sms(sender, body, SMS_T0 * 1000, 7)
    assert a is not None
    assert (a.source, a.bank, a.card_last4, a.merchant_raw, a.amount_paise, a.occurred_at, a.message_id) == (
        "sms_bank_alerts", bank, card, merchant, amount, SMS_T0, "7")


@pytest.mark.parametrize("sender,body,bank,card,merchant,amount,wallet", SMS_SPENDS)
def test_bank_sms_wallets_after_ingest(svc, sender, body, bank, card, merchant, amount, wallet):
    r = svc.ingest_alert(P.parse_bank_sms(sender, body, SMS_T0 * 1000, 7))
    row = svc.db.one("SELECT wallet, dedupe_key FROM pending_expenses WHERE id=?", (r["id"],))
    assert row["wallet"] == wallet and row["dedupe_key"] == "sms:7"


@pytest.mark.parametrize("body", SMS_NOISE_CASES)
def test_bank_sms_noise_ignored(body):
    assert P.parse_bank_sms("XX-BANK-S", body, SMS_T0 * 1000, 1) is None


def _sms(i, minutes=0):
    s, b = SMS_SPENDS[i][0], SMS_SPENDS[i][1]
    return P.parse_bank_sms(s, b, (SMS_T0 + minutes * 60) * 1000, 100 + i * 10 + minutes)


@pytest.mark.parametrize("merchant,source", [
    ("Amazon Pay In G", "amazon_now"), ("AMAZON PAY IN GROCERY", "amazon_now"),
    ("Amazon Now", "amazon_now"), ("BLINK COMMERCE PVT LTD", "blinkit"),
    ("UPI_BLINKIT", "blinkit"), ("RSPBLINKMERCEPVT", "blinkit"),
    ("Zepto", "zepto"), ("Kiranakart", "zepto"), ("Swiggy Instamart", "swiggy_instamart"),
])
def test_grocery_alert_held_then_receipt_only_push(svc, merchant, source):
    alert = _sms(5)
    alert.merchant_raw = merchant
    alert.amount_paise = 51100
    svc.collectors["sms_bank_alerts"] = FakeCollector("sms", C.CollectResult(alerts=[alert]))
    assert svc.sync(["sms_bank_alerts"], allow_browser=False)["new"] == []
    assert svc._trigger_pending == {source}
    raw = svc.db.one("SELECT id FROM pending_expenses")["id"]
    svc._notify_new([raw])
    assert svc.pending()["expenses"] == [] and svc.notes == []
    svc.clock["t"] += 11 * 60
    order = P.ParsedOrder(source, merchant, "bill", alert.occurred_at - 60, 51100,
                          [P.ParsedItem("Rice", 51100)], cashback_paise=5000)
    svc.collectors[source] = FakeCollector(source, C.CollectResult(orders=[order]))
    summary = svc.sync([source])
    e, = svc.pending()["expenses"]
    assert summary["new"] == [e["id"]] and summary["merged"] == 1
    assert (e["kind"], e["net_paise"], e["wallet"]) == ("itemized", 51100, "CC: 7001 Amazon")
    assert len(svc.notes) == 1 and "₹511 ready to split" in svc.notes[0][0]
    assert svc.extras[0]["expense_id"] == str(e["id"])
    assert svc.confirm(raw, {})[0] == svc.ignore(raw)[0] == 409
    svc.clock["t"] += 3600
    svc.sync(["sms_bank_alerts", source])
    assert len(svc.notes) == 1 and not svc.db.query("SELECT * FROM deferred_alerts")


def test_fallback_survives_restart_and_late_order_replaces_it_silently(svc):
    svc.collectors["sms_bank_alerts"] = FakeCollector("sms", C.CollectResult(alerts=[_sms(5)]))
    svc.sync(["sms_bank_alerts"])
    svc.clock["t"] += 30 * 60 - 1
    restarted = ExpenseService(svc.db, now=svc.now, notifier=svc.notifier, splitwise=svc.splitwise, config=svc.cfg)
    restarted.collectors = {k: FakeCollector(k) for k in svc.collectors}
    restarted._last_fast = restarted._last_browser = svc.now()
    restarted.poll_once()
    assert not svc.notes and not restarted.pending()["expenses"]
    svc.clock["t"] += 1
    restarted.poll_once()
    raw, = restarted.pending()["expenses"]
    assert restarted.collectors["amazon_now"].calls == 1
    assert raw["kind"] == "simple" and svc.extras[0]["expense_id"] == str(raw["id"])
    restarted.poll_once()
    restarted.sync(["amazon_now"])
    assert len(svc.notes) == 1
    restarted.collectors["amazon_now"].result = C.CollectResult(orders=[amazon_order()])
    restarted.sync(["amazon_now"])
    order, = restarted.pending()["expenses"]
    assert order["kind"] == "itemized" and len(svc.notes) == 1
    assert restarted.confirm(raw["id"], {})[0] == 409


@pytest.mark.parametrize("handled", ["confirmed", "ignored"])
def test_handled_alert_absorbs_only_one_late_receipt(svc, handled):
    raw = svc.ingest_alert(icici_alert())["id"]
    svc.clock["t"] += 1800
    svc.collectors["amazon_now"] = FakeCollector("amazon_now")
    svc.sync(["amazon_now"])
    if handled == "confirmed":
        assert svc.confirm(raw, {"category": "Groceries"})[0] == 200
    else:
        assert svc.ignore(raw)[0] == 200
    before = dict(svc.db.one("SELECT * FROM pending_expenses WHERE id=?", (raw,)))
    svc.collectors["amazon_now"].result = C.CollectResult(orders=[amazon_order()])
    svc.sync(["amazon_now"])
    svc.sync(["amazon_now"])
    assert dict(svc.db.one("SELECT * FROM pending_expenses WHERE id=?", (raw,))) == before
    receipt = svc.db.one("SELECT * FROM pending_expenses WHERE kind='itemized'")
    assert receipt["status"] == "merged" and receipt["merged_into"] == raw
    assert len(svc._items(receipt["id"])) == 5
    assert not svc.pending()["expenses"] and len(svc.notes) == 1
    other = amazon_order()
    other.order_id = "second-receipt"
    assert svc.ingest_order(other)["status"] == "pending"


def test_grocery_fallback_after_collector_error_and_mixed_batch(svc):
    ordinary = _sms(8)
    svc.collectors["sms_bank_alerts"] = FakeCollector("sms", C.CollectResult(alerts=[_sms(7), ordinary]))
    svc.sync(["sms_bank_alerts"])
    e, = svc.pending()["expenses"]
    assert e["total_paise"] == 9000 and svc.extras[0]["expense_id"] == str(e["id"])
    svc.collectors["blinkit"] = FakeCollector("blinkit", C.CollectResult(error=P.CollectorError("offline")))
    svc.clock["t"] += 1800
    svc.sync(["blinkit"])
    svc.sync(["blinkit"])
    assert len(svc.pending()["expenses"]) == 2
    assert len(svc.notes) == 2 and svc.extras[-1]["amount"] == "₹414.85"


@pytest.mark.parametrize("merchant", ["AMAZON PAY IN GIFT CARDS", "SWIGGY", "OTHER SHOP"])
def test_non_grocery_alert_immediate(svc, merchant):
    alert = _sms(5)
    alert.merchant_raw = merchant
    svc.collectors["sms_bank_alerts"] = FakeCollector("sms", C.CollectResult(alerts=[alert]))
    svc.sync(["sms_bank_alerts"])
    assert len(svc.pending()["expenses"]) == len(svc.notes) == 1
    assert not svc._trigger_pending


@pytest.mark.parametrize("delta,seconds,card,merchant,match", [
    (100, 6 * 3600, "7001", "Amazon Now", True),
    (-101, 0, "7001", "Amazon Now", False),
    (0, -6 * 3600 - 1, "7001", "Amazon Now", False),
    (0, 0, "4167", "Amazon Now", False),
    (0, 0, "7001", "Blinkit", False),
])
@pytest.mark.parametrize("order_first", [True, False])
def test_grocery_match_limits_both_directions(svc, delta, seconds, card, merchant, match, order_first):
    order = amazon_order()
    alert = icici_alert(ts=order.occurred_at + seconds)
    alert.amount_paise += delta
    alert.card_last4, alert.merchant_raw = card, merchant
    if order_first:
        svc.ingest_order(order)
        assert (svc.ingest_alert(alert)["status"] == "merged") == match
    else:
        svc.ingest_alert(alert)
        assert (svc.ingest_order(order)["merged_alert"] is not None) == match


def test_repeated_amount_matches_exact_charge_and_does_not_reuse_paired_order(svc):
    order = amazon_order()
    rounded = icici_alert(ts=order.occurred_at)
    rounded.amount_paise += 50
    svc.ingest_alert(rounded)
    exact = svc.ingest_alert(icici_alert("exact", order.occurred_at + 60))
    assert svc.ingest_order(order)["merged_alert"] == exact["id"]
    assert svc.ingest_alert(icici_alert("later", order.occurred_at + 3600))["status"] == "pending"
    assert svc.ingest_alert(icici_alert("repeat", order.occurred_at + 90))["status"] == "merged"


def test_sms_and_gmail_alerts_for_same_charge_dedupe_both_ways(svc):
    gmail = icici_alert(mid="g1", ts=SMS_T0)
    first = svc.ingest_alert(gmail)
    dup = svc.ingest_alert(_sms(5, minutes=3))  # ICICI "AMAZON PAY IN G" 945 vs email "AMAZON PAY IN GROCERY"
    assert first["status"] == "pending" and dup["status"] == "merged" and dup["merged_into"] == first["id"]
    hsbc_sms = svc.ingest_alert(_sms(3))
    hsbc_mail = svc.ingest_alert(P.ParsedAlert("gmail_bank_alerts", "HSBC", 450000, "4167", "RAZ*AMUL CYBS",
                                               SMS_T0 + 600, "g2"))
    assert hsbc_sms["status"] == "pending" and hsbc_mail["status"] == "merged"
    assert hsbc_mail["merged_into"] == hsbc_sms["id"]
    assert [e["id"] for e in svc.pending()["expenses"]] == [hsbc_sms["id"]]
    svc.clock["t"] += 1800
    assert len(svc.pending()["expenses"]) == 2


def test_sms_dedupe_respects_window_card_and_amount(svc):
    base = svc.ingest_alert(_sms(3))
    later = svc.ingest_alert(_sms(3, minutes=20))                          # outside ±15 min
    other_card = svc.ingest_alert(P.ParsedAlert("gmail_bank_alerts", "ICICI", 450000, "7001", "RAZ*AMUL",
                                                SMS_T0 + 60, "g3"))       # same amount, other card
    other_amt = svc.ingest_alert(P.ParsedAlert("gmail_bank_alerts", "HSBC", 450001, "4167", "RAZ*AMUL",
                                               SMS_T0 + 60, "g4"))       # 1 paisa off
    assert [x["status"] for x in (base, later, other_card, other_amt)] == ["pending"] * 4
    repeat = svc.ingest_alert(P.parse_bank_sms(SMS_SPENDS[3][0], SMS_SPENDS[3][1], (SMS_T0 + 5) * 1000, 999))
    assert repeat["status"] == "merged" and repeat["merged_into"] == base["id"]  # same SMS stored twice
    bank1 = svc.ingest_alert(_sms(0))
    bank_mail = svc.ingest_alert(P.ParsedAlert("gmail_bank_alerts", "PNB", 118000, None, "TEST SHOP", SMS_T0 + 30,
                                               "g5", wallet="Bank"))
    assert bank1["status"] == "pending" and bank_mail["merged_into"] == bank1["id"]  # no card -> wallet match


def test_sms_merges_into_grocery_order_and_triggers_poll(svc):
    order_id = svc.ingest_order(amazon_order())["id"]
    r = svc.ingest_alert(_sms(5))
    assert r["status"] == "merged" and r["merged_into"] == order_id
    svc.collectors = {k: FakeCollector(k) for k in ("amazon_now", "swiggy_instamart", "gmail_bank_alerts",
                                                    "blinkit", "zepto")}
    svc.collectors["sms_bank_alerts"] = FakeCollector("sms_bank_alerts", C.CollectResult(alerts=[_sms(7)]))
    svc.sync(["sms_bank_alerts"])
    assert svc._trigger_pending == {"blinkit"}  # SBI "RSPBLINKMERCEPVT" -> Blinkit fast poll


def _sms_store(tmp_path, rows):
    store = sms_mod.SmsStore(db_path=str(tmp_path / "sms.db"))
    store.ingest([{"sender": s, "body": b, "received_at_ms": t} for s, b, t in rows])
    return store


def test_sms_collector_reads_new_rows_with_cursor(tmp_path, db):
    store = _sms_store(tmp_path, [
        (SMS_SPENDS[3][0], SMS_SPENDS[3][1], SMS_T0 * 1000),
        ("AX-YESBNK-S", SMS_NOISE_CASES[9], SMS_T0 * 1000 + 1),
        ("BP-ICICIT-S", "123456 is your OTP for login. Do not share.", SMS_T0 * 1000 + 2),
        (SMS_SPENDS[8][0], SMS_SPENDS[8][1], (SMS_T0 - 10 * 86400) * 1000),  # outside lookback
    ])
    col = C.SmsAlertCollector(db_path=store.db_path)
    ctx = C.CollectContext(db=db, lookback_days=3, now=lambda: SMS_T0 + 60)
    res = col.collect(ctx)
    assert res.error is None and [(a.bank, a.amount_paise) for a in res.alerts] == [("HSBC", 450000)]
    assert col.collect(ctx).alerts == []  # cursor advanced
    store.ingest([{"sender": SMS_SPENDS[5][0], "body": SMS_SPENDS[5][1], "received_at_ms": SMS_T0 * 1000 + 5}])
    assert [a.bank for a in col.collect(ctx).alerts] == ["ICICI"]
    res = C.SmsAlertCollector(db_path=str(tmp_path / "missing.db")).collect(ctx)
    assert isinstance(res.error, P.NeedsConfig)


def test_sms_ingest_route_feeds_expenses_within_seconds(exp_server, tmp_path):
    import time as _time
    req, service = exp_server["req"], exp_server["service"]
    store = sms_mod.SmsStore(db_path=str(tmp_path / "live-sms.db"))
    service.collectors["sms_bank_alerts"] = C.SmsAlertCollector(db_path=store.db_path)
    service.now = lambda: SMS_T0 + 30
    with mock.patch.object(pcapi, "SMS", store):
        code, res = req("POST", "/pc/api/sms/ingest", {"messages": [
            {"sender": SMS_SPENDS[8][0], "body": SMS_SPENDS[8][1], "received_at_ms": SMS_T0 * 1000}]})
        assert code == 200 and res["inserted"] == 1
        deadline = _time.time() + 2.0
        pend = []
        while _time.time() < deadline:
            pend = service.pending()["expenses"]
            if pend:
                break
            _time.sleep(0.02)
        assert [(e["merchant"], e["total_paise"], e["wallet"]) for e in pend] == [
            ("Chai Sutta Bar", 9000, "CC: 4309 Kiwi")]
        code, res = req("POST", "/pc/api/sms/ingest", {"messages": [
            {"sender": SMS_SPENDS[8][0], "body": SMS_SPENDS[8][1], "received_at_ms": SMS_T0 * 1000}]})
        assert res["inserted"] == 0  # duplicate SMS: no kick needed


def test_kick_sms_coalesces_bursts(svc):
    started = threading.Event()
    release = threading.Event()

    class Slow(FakeCollector):
        def collect(self, ctx):
            self.calls += 1
            started.set()
            release.wait(2)
            return C.CollectResult()

    svc.collectors["sms_bank_alerts"] = Slow("sms_bank_alerts")
    assert svc.kick_sms() is True
    started.wait(2)
    assert svc.kick_sms() is True     # one more run queued behind the running one
    assert svc.kick_sms() is False    # further kicks coalesce
    release.set()
    for _ in range(100):
        if svc.collectors["sms_bank_alerts"].calls >= 2 and not svc.sync_state()["running"]:
            break
        threading.Event().wait(0.02)
    assert svc.collectors["sms_bank_alerts"].calls == 2


def test_grocery_sms_already_merged_does_not_trigger_poll(svc):
    svc.ingest_order(amazon_order())
    svc.collectors = {k: FakeCollector(k) for k in ("amazon_now", "swiggy_instamart", "gmail_bank_alerts",
                                                    "blinkit", "zepto")}
    svc.collectors["sms_bank_alerts"] = FakeCollector("sms_bank_alerts", C.CollectResult(alerts=[_sms(5)]))
    svc.sync(["sms_bank_alerts"])
    assert svc._trigger_pending == set()


def test_imported_pcapi_never_pushes_expenses(monkeypatch):
    sent = []
    monkeypatch.setattr(pcapi, "NOTIFY", None)
    monkeypatch.setitem(sys.modules, "pcnotify", type(sys)("pcnotify"))
    sys.modules["pcnotify"].notify = lambda *a, **k: sent.append(a)
    assert pcapi._expenses_notify("t", "b", "pccontrol://expenses") is None
    from expenses import service as service_mod
    assert service_mod.default_notifier("t", "b") is None
    assert sent == []
    assert os.environ["PCNOTIFY_URL"].startswith("http://127.0.0.1:9/")
    assert "pc-control-test-" in os.environ["PCAPI_SMS_DB"]


def test_sms_ingest_route_without_patched_service_stays_isolated(exp_server, tmp_path, monkeypatch):
    # Mirrors test_sms.py: the SMS store is patched but EXPENSES is the lazily built default.
    monkeypatch.setattr(pcapi, "EXPENSES", None)
    monkeypatch.setattr(pcapi, "NOTIFY", None)
    store = sms_mod.SmsStore(db_path=str(tmp_path / "s.db"))
    with mock.patch.object(pcapi, "SMS", store):
        code, _ = exp_server["req"]("POST", "/pc/api/sms/ingest", {"messages": [
            {"sender": SMS_SPENDS[8][0], "body": SMS_SPENDS[8][1], "received_at_ms": SMS_T0 * 1000}]})
    assert code == 200
    svc = pcapi.EXPENSES
    assert svc is not None and "pc-control-test-" in svc.db.path
    assert "pc-control-test-" in C.default_sms_db_path()
    pcapi.EXPENSES = None


# ---------------------------------------------------------------- item-level categories + multi-category merchants

def _add_categories(db, *names):
    with db.tx() as c:
        for i, n in enumerate(names):
            c.execute("INSERT INTO cashew_categories(category_pk,name,income,sort) VALUES (?,?,0,?)",
                      (f"x{n}", n, 100 + i))


@pytest.fixture
def cat_svc(svc):
    _add_categories(svc.db, "Cat", "Health", "Looksmaxxing")
    return svc


def _order(source, merchant, oid, items, total=None, ts=1797856000):
    items = [P.ParsedItem(n, a) for n, a in items]
    return P.ParsedOrder(source=source, merchant=merchant, order_id=oid, occurred_at=ts,
                         total_paise=total if total is not None else sum(i.amount_paise for i in items), items=items)


CAT_RUN = [("Whiskas Adult Ocean Fish Dry Cat Food 1.2 kg", 54000), ("Me-O Tuna Cat Treat 50 g", 9900),
           ("Purepet Cat Litter 5 kg", 39900)]
GROCERY_RUN = [("Amul Taaza Milk 1 L", 7400), ("Britannia Bread", 5000), ("Onion 1 kg", 4500)]


@pytest.mark.parametrize("name,expected", [
    ("Whiskas Adult Ocean Fish Dry Cat Food 1.2 kg", "Cat"), ("Sheba Rich Tuna 35 g", "Cat"),
    ("Me-O Kitten Food", "Cat"), ("MeO Persian 1.1kg", "Cat"), ("Felix Pouch", "Cat"), ("Temptations Mix", "Cat"),
    ("Drools Focus Kitten", "Cat"), ("Farmina N&D", "Cat"), ("Royal Canin Indoor", "Cat"),
    ("Bentonite Clumping Litter 10 kg", "Cat"), ("Catnip Toy", "Cat"),
    ("Dolo 650 Tablet", "Health"), ("MuscleBlaze Whey Protein 1 kg", "Health"),
    ("The Derma Co Sunscreen SPF 50", "Looksmaxxing"), ("Gillette Mach3 Razor", "Looksmaxxing"),
    ("Amul Taaza Milk 1 L", None), ("KitKat 4 Finger", None), ("Catch Garam Masala", None), ("Onion 1 kg", None),
])
def test_item_category_keywords(name, expected):
    hit = CAT.item_category(name)
    assert (hit[0] if hit else None) == expected


def test_categorize_items_dominant_spend():
    tree = TREE
    assert CAT.categorize_items(CAT_RUN, tree) == CAT.Guess("Cat", None, "keyword", "items")
    assert CAT.categorize_items(GROCERY_RUN, tree) is None
    # Cat >= 50% of the subtotal wins, below it the order stays Groceries
    assert CAT.categorize_items([("Whiskas 1.2 kg", 50000), ("Milk", 50000)], tree).category == "Cat"
    assert CAT.categorize_items([("Whiskas 1.2 kg", 49900), ("Milk", 50100)], tree) is None
    # other categories only when the order is overwhelmingly theirs
    assert CAT.categorize_items([("Whey Protein", 70000), ("Milk", 30000)], tree).category == "Health"
    assert CAT.categorize_items([("Whey Protein", 60000), ("Milk", 40000)], tree) is None
    assert CAT.categorize_items([("Beard Oil", 80000), ("Bread", 5000)], tree).category == "Looksmaxxing"
    # free items: every item counts once; no Cat category configured: never invented
    assert CAT.categorize_items([("Sheba sample", 0), ("Felix sample", 0), ("Milk", 0)], tree).category == "Cat"
    no_cat = [c for c in TREE if c["name"] not in ("Cat",)]
    assert CAT.categorize_items(CAT_RUN, no_cat) is None
    assert CAT.categorize_items([], tree) is None


@pytest.mark.parametrize("merchant,multi,title", [
    ("Blinkit", True, False), ("UPI_BLINKIT", True, False), ("BLINK COMMERCE PVT LTD", True, False),
    ("Amazon Now", True, False), ("AMAZON PAY IN GROCERY", True, False), ("Zepto", True, False),
    ("Swiggy Instamart", True, False), ("BigBasket", True, False), ("Flipkart", True, False),
    ("DISTRICTDININGCYBS", True, False), ("Zomato", False, False), ("UPI_CHAI SUTTA BAR", False, True),
    ("UPI_SHARMA RESTAURANT", False, True), ("", False, True),
])
def test_multi_category_merchant_guards(merchant, multi, title):
    assert CAT.is_multi_category_merchant(merchant) is multi
    assert CAT.learns_merchant_category(merchant) is (not multi)
    assert CAT.learns_merchant_title(merchant) is title


@pytest.mark.parametrize("source,merchant", [("blinkit", "Blinkit"), ("amazon_now", "Amazon Now")])
def test_itemized_cat_order_categorized_by_items_and_never_learned(cat_svc, source, merchant):
    svc = cat_svc
    cat_id = svc.ingest_order(_order(source, merchant, "o-cat", CAT_RUN))["id"]
    e = [x for x in svc.pending()["expenses"] if x["id"] == cat_id][0]
    assert (e["category"], e["category_source"], e["title"]) == ("Cat", "keyword", "Cat")
    code, res = svc.confirm(cat_id, {"category": "Cat", "wallet": "Bank", "members": ["ayush"]})
    assert code == 200 and res["category"] == "Cat" and res["title"] == "Cat"
    assert not [r for r in svc.db.rules() if r.source == "learned"]
    # the next plain grocery run from the same app is still Groceries
    g_id = svc.ingest_order(_order(source, merchant, "o-groc", GROCERY_RUN, ts=1797866000))["id"]
    e = [x for x in svc.pending()["expenses"] if x["id"] == g_id][0]
    assert (e["category"], e["title"]) == ("Groceries", "Groceries")
    # even an explicit manual pick on a multi-category merchant is not merchant memory
    code, _ = svc.confirm(g_id, {"category": "Health", "wallet": "Bank", "title": "Protein"})
    assert code == 200 and not [r for r in svc.db.rules() if r.source == "learned"]
    assert svc.db.learned_rule(merchant) is None


def test_mixed_itemized_order_picks_dominant_category(cat_svc):
    svc = cat_svc
    mostly_cat = svc.ingest_order(_order("blinkit", "Blinkit", "m1", [("Whiskas 1.2 kg", 60000), ("Milk", 40000)]))
    mostly_food = svc.ingest_order(_order("blinkit", "Blinkit", "m2", [("Whiskas 1.2 kg", 30000), ("Atta 5 kg", 70000)],
                                          ts=1797866000))
    by_id = {e["id"]: e for e in svc.pending()["expenses"]}
    assert by_id[mostly_cat["id"]]["category"] == "Cat"
    assert by_id[mostly_food["id"]]["category"] == "Groceries"


def test_poisoned_learned_rules_for_multi_category_merchants_are_ignored(cat_svc):
    svc = cat_svc
    svc.db.learn_merchant_rule("blinkit", "Cat", None, "Bank", "Cat food")
    svc.db.learn_merchant_rule("DISTRICTDININGCYBS", "Going out", None, "Bank", "Bob's Bar (1/7 share)")
    svc.db.learn_merchant_rule("zomato", "Dining", None, "Bank", "Truffles")
    g = svc.ingest_order(_order("blinkit", "Blinkit", "p1", GROCERY_RUN))["id"]
    e = [x for x in svc.pending()["expenses"] if x["id"] == g][0]
    assert (e["category"], e["title"]) == ("Groceries", "Groceries")
    d = _new_merchant(svc, "d1")
    z = svc.ingest_alert(P.ParsedAlert("sms_bank_alerts", "HSBC", 45000, "4167", "ZOMATO", 1797860000, "z1"))["id"]
    by_id = {x["id"]: x for x in svc.pending()["expenses"]}
    assert by_id[d]["title"] != "Bob's Bar (1/7 share)" and by_id[d]["category_source"] == "keyword"
    assert by_id[z]["title"] == "Zomato" and (by_id[z]["category"], by_id[z]["category_source"]) == ("Dining", "memory")


def test_dining_aggregators_learn_no_title(cat_svc):
    svc = cat_svc
    d = _new_merchant(svc, "d1")
    code, _ = svc.confirm(d, {"category": "Going out", "wallet": "CC: 4167 Live+", "title": "Bob's Bar (1/7 share)"})
    assert code == 200 and svc.db.learned_rule("DISTRICTDININGCYBS") is None
    z = svc.ingest_alert(P.ParsedAlert("sms_bank_alerts", "HSBC", 45000, "4167", "ZOMATO", 1797860000, "z1"))["id"]
    code, _ = svc.confirm(z, {"category": "Dining", "wallet": "CC: 4167 Live+", "title": "Truffles"})
    rule = svc.db.learned_rule("ZOMATO")
    assert code == 200 and (rule.category, rule.title, rule.wallet) == ("Dining", None, "CC: 4167 Live+")
    again = svc.ingest_alert(P.ParsedAlert("sms_bank_alerts", "HSBC", 30000, "4167", "ZOMATO", 1797890000, "z2"))
    e = [x for x in svc.pending()["expenses"] if x["id"] == again["id"]][0]
    assert e["title"] == "Zomato" and e["category"] == "Dining"


# ---------------------------------------------------------------- flexible splits (any Splitwise friend)

def test_participant_order_and_custom_split():
    assert S.participant_order(["vansh", "sw:101"], ["SW:102", "ayush"]) == ["ayush", "vansh", "sw:101", "sw:102"]
    for bad in (["bob"], ["sw:0"], ["sw:abc"], ["sw:"]):
        with pytest.raises(ValueError):
            S.participant_order(bad)
    with pytest.raises(ValueError):
        S.participant_order([f"sw:{i}" for i in range(1, 40)])
    order = ["ayush", "sw:101", "sw:102", "sw:103"]
    r = S.split_expense([(160000, order)], 160001, order=order)
    assert r["shares"] == {"ayush": 40001, "sw:101": 40000, "sw:102": 40000, "sw:103": 40000}
    c = S.split_custom({"ayush": 40000, "sw:101": 120000}, 160000, order=order)
    assert c["shares"] == {"ayush": 40000, "sw:101": 120000, "sw:102": 0, "sw:103": 0}
    assert c["involved"] == ["ayush", "sw:101"] and c["net_total"] == 160000
    assert S.split_custom({"ayush": 100, "sw:101": 50}, 200, order=order, refund=50)["net_total"] == 150
    for bad in ({"ayush": 1000}, {"ayush": 160000, "sw:999": 0}, {"ayush": -1, "sw:101": 160001},
                {"ayush": 80000.0, "sw:101": 80000}, {"ayush": True, "sw:101": 159999}):
        with pytest.raises(ValueError):
            S.split_custom(bad, 160000, order=order)


def test_splitwise_payload_friends_outside_a_group():
    shares = {"ayush": 40000, "sw:101": 40000, "sw:102": 40000, "shivam": 40000}
    p = SW.build_expense_payload(0, "District · Bob's Bar", "d", 1797000000, 160000, shares, MEMBER_IDS)
    assert p["group_id"] == 0 and p["cost"] == "1600.00"
    assert [p[f"users__{i}__user_id"] for i in range(4)] == [11, 101, 102, 22]
    assert p["users__0__paid_share"] == "1600.00" and p["users__1__paid_share"] == "0.00"
    assert all(p[f"users__{i}__owed_share"] == "400.00" for i in range(4))
    with pytest.raises(ValueError):  # Shivam twice (by name and by Splitwise id)
        SW.build_expense_payload(0, "x", "", 0, 1000, {"ayush": 500, "shivam": 250, "sw:22": 250}, MEMBER_IDS)
    with pytest.raises(ValueError):
        SW.build_expense_payload(-1, "x", "", 0, 1000, {"ayush": 500, "sw:101": 500}, MEMBER_IDS)
    with pytest.raises(ValueError):
        SW.build_expense_payload(0, "x", "", 0, 1000, {"ayush": 1000, "sw:101": 0}, MEMBER_IDS)


def test_splitwise_people_lists_flat_groups_and_friends():
    calls = []
    cli = SW.SplitwiseClient(config_loader=lambda: {"api_key": "k", "group_id": 98264033},
                             opener=fake_splitwise_opener(calls))
    p = cli.people()
    assert p["self"] == {"key": "ayush", "id": 11}
    assert p["default_group"]["id"] == 98264033 and p["default_group"]["name"] == "Luxtay New"
    assert [m["key"] for m in p["default_group"]["members"]] == ["ayush", "shivam", "vansh"]
    assert [g["id"] for g in p["groups"]] == [555001]
    assert [m["key"] for m in p["groups"][0]["members"]] == ["ayush", "sw:101", "sw:102"]
    assert [(f["key"], f["name"]) for f in p["friends"]] == [
        ("sw:103", "deva R"), ("sw:102", "Kartik"), ("sw:101", "Omkar Patil"), ("shivam", "Shivam K")]
    assert set(p["friends"][0]) == {"key", "id", "first_name", "last_name", "name"}  # no emails
    n = len(calls)
    cli.people()
    assert len(calls) == n  # cached
    cli.people(force=True)
    assert len(calls) > n


def _district(svc, amount=160000):
    return svc.ingest_alert(P.ParsedAlert("sms_bank_alerts", "HSBC", amount, "4167", "DISTRICTDININGCYBS",
                                          1797856000, "dd1"))["id"]


def _posted(svc):
    return [json.loads(c[2]) for c in svc.sw_calls if c[1].endswith("/create_expense")]


def test_simple_expense_split_n_ways_with_friends(svc):
    eid = _district(svc)
    body = {"category": "Going out", "wallet": "CC: 4167 Live+", "title": "Bob's Bar",
            "members": ["ayush", "sw:101", "sw:102", "sw:103"], "post_to_splitwise": True,
            "names": {"sw:101": "Omkar", "sw:102": "Kartik", "sw:103": "Deva", "sw:999": "ignored"}}
    code, res = svc.confirm(eid, body)
    assert code == 200, res
    assert res["shares"] == {"ayush": 40000, "shivam": 0, "vansh": 0, "sw:101": 40000, "sw:102": 40000,
                             "sw:103": 40000}
    assert res["ayush_share_paise"] == 40000 and res["group_id"] == 0 and res["splitwise"]["posted"]
    q = urllib.parse.parse_qs(urllib.parse.urlsplit(res["cashew_url"]).query)
    assert q["amount"] == ["-400.00"]
    payload, = _posted(svc)
    assert payload["group_id"] == 0 and [payload[f"users__{i}__user_id"] for i in range(4)] == [11, 101, 102, 103]
    assert "Ayush ₹400 · Omkar ₹400 · Kartik ₹400 · Deva ₹400" in payload["details"]
    assert res["names"]["sw:101"] == "Omkar" and "sw:999" not in res["names"]
    assert svc.db.learned_rule("DISTRICTDININGCYBS") is None


def test_simple_expense_custom_shares_and_no_splitwise(svc):
    eid = _district(svc)
    code, res = svc.confirm(eid, {"category": "Going out", "wallet": "Bank", "post_to_splitwise": False,
                                  "shares": {"ayush": 22857, "sw:101": 137143}})
    assert code == 200 and res["ayush_share_paise"] == 22857 and not res["splitwise"]["posted"]
    assert not _posted(svc)
    q = urllib.parse.parse_qs(urllib.parse.urlsplit(res["cashew_url"]).query)
    assert q["amount"] == ["-228.57"]
    eid2 = svc.ingest_alert(P.ParsedAlert("sms_bank_alerts", "HSBC", 90000, "4167", "UPI_SHARMA RESTAURANT",
                                          1797866000, "dd2"))["id"]
    assert svc.confirm(eid2, {"shares": {"ayush": 1000, "sw:101": 1000}})[0] == 400  # must add up
    assert svc.confirm(eid2, {"shares": [1, 2]})[0] == 400
    assert svc.confirm(eid2, {"members": ["ayush", "bob"]})[0] == 400
    assert svc.confirm(eid2, {"members": ["ayush", "sw:101"], "group_id": "x"})[0] == 400
    code, res = svc.confirm(eid2, {"shares": {"ayush": 30000, "shivam": 30000, "vansh": 30000},
                                   "post_to_splitwise": True})
    assert code == 200 and res["group_id"] == 98264033  # only flatmates -> Luxtay New
    assert _posted(svc)[-1]["group_id"] == 98264033


def test_itemized_with_a_friend_and_explicit_group(svc):
    eid = svc.ingest_order(amazon_order())["id"]
    items = svc.pending()["expenses"][0]["items"]
    first = items[0]
    assign = [{"id": first["id"], "members": ["ayush", "sw:101"]}]
    code, res = svc.confirm(eid, {"items": assign, "participants": ["ayush", "shivam", "vansh", "sw:101"],
                                  "group_id": 555001, "post_to_splitwise": True, "names": {"sw:101": "Omkar"}})
    assert code == 200, res
    assert res["participants"] == ["ayush", "shivam", "vansh", "sw:101"] and res["shares"]["sw:101"] > 0
    assert sum(res["shares"].values()) == 94500
    payload, = _posted(svc)
    assert payload["group_id"] == 555001 and 101 in [v for k, v in payload.items() if k.endswith("__user_id")]
    assert "(Ayush+Omkar)" in payload["details"] and "(Ayush+Shivam+Vansh)" in payload["details"]
    # one-off friend splits are not item memory; flat-only items still are
    assert svc.db.item_rule(CAT.item_key(first["name"])) is None
    assert svc.db.item_rule(CAT.item_key(items[1]["name"]))["rule"] == "shared_3"


def test_http_splitwise_people_route(exp_server):
    req = exp_server["req"]
    code, res = req("GET", "/pc/api/expenses/splitwise/people")
    assert code == 200 and res["default_group"]["name"] == "Luxtay New"
    assert [f["name"] for f in res["friends"]][:1] == ["deva R"] and res["self_member"] == "ayush"
    assert req("GET", "/pc/api/expenses/splitwise/people?refresh=1")[0] == 200
    member = {"Authorization": f"Bearer {exp_server['member_token']}"}
    assert req("GET", "/pc/api/expenses/splitwise/people", headers=member)[0] == 403
    exp_server["service"].splitwise = SW.SplitwiseClient(config_loader=lambda: {})
    assert req("GET", "/pc/api/expenses/splitwise/people")[1]["code"] == "NEEDS_CONFIG"


def test_quick_n_way_split_with_guests_logs_only_my_share(svc):
    eid = _district(svc, 160000)
    body = {"category": "Going out", "wallet": "Bank", "members": ["ayush", "guest:1", "guest:2", "guest:3"],
            "participants": ["ayush", "guest:1", "guest:2", "guest:3"]}
    assert svc.confirm(eid, {**body, "post_to_splitwise": True})[0] == 400  # guests can't be posted
    code, res = svc.confirm(eid, body)
    assert code == 200 and res["ayush_share_paise"] == 40000 and not res["splitwise"]["posted"]
    assert res["names"]["guest:2"] == "Guest 2" and not _posted(svc)
    with pytest.raises(ValueError):
        S.participant_order(["guest:0"])
