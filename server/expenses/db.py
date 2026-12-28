"""SQLite store for the expenses pipeline (~/.local/state/pc-control/expenses.db, chmod 600, WAL)."""
from __future__ import annotations

import json
import os
import sqlite3
import threading
import time
from contextlib import contextmanager
from typing import Iterator, Optional

from .categorizer import CARD_WALLETS, Rule, normalize, normalize_merchant

DEFAULT_DB_PATH = os.path.join(os.path.expanduser("~"), ".local", "state", "pc-control", "expenses.db")
DEFAULT_SEED_PATH = os.path.join(os.path.expanduser("~"), ".config", "pc-control", "cashew-seed.db")

SCHEMA = """
CREATE TABLE IF NOT EXISTS meta (key TEXT PRIMARY KEY, value TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS cashew_wallets (
  wallet_pk TEXT PRIMARY KEY, name TEXT NOT NULL UNIQUE, card_last4 TEXT, sort INTEGER NOT NULL DEFAULT 0,
  archived INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE IF NOT EXISTS cashew_categories (
  category_pk TEXT PRIMARY KEY, name TEXT NOT NULL, parent_pk TEXT, parent_name TEXT,
  income INTEGER NOT NULL DEFAULT 0, sort INTEGER NOT NULL DEFAULT 0, archived INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE IF NOT EXISTS merchant_rules (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  pattern TEXT NOT NULL, match_type TEXT NOT NULL CHECK (match_type IN ('exact','contains')),
  category TEXT NOT NULL, subcategory TEXT, wallet TEXT, title TEXT,
  source TEXT NOT NULL CHECK (source IN ('learned','builtin','history','seed')),
  weight INTEGER NOT NULL DEFAULT 1, updated_at INTEGER NOT NULL,
  UNIQUE (pattern, match_type, source)
);
CREATE TABLE IF NOT EXISTS item_split_rules (
  item_key TEXT PRIMARY KEY, display_name TEXT NOT NULL,
  rule TEXT NOT NULL CHECK (rule IN ('shared_3','self','custom')), members_json TEXT NOT NULL,
  times_used INTEGER NOT NULL DEFAULT 1, updated_at INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS pending_expenses (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  dedupe_key TEXT NOT NULL UNIQUE,
  source TEXT NOT NULL, kind TEXT NOT NULL CHECK (kind IN ('itemized','simple')),
  merchant TEXT NOT NULL, order_ref TEXT, title TEXT NOT NULL,
  occurred_at INTEGER NOT NULL, total_paise INTEGER NOT NULL,
  cashback_paise INTEGER NOT NULL DEFAULT 0, refund_paise INTEGER NOT NULL DEFAULT 0,
  fees_json TEXT NOT NULL DEFAULT '[]',
  card_last4 TEXT, payment_label TEXT, merchant_raw TEXT,
  category TEXT, subcategory TEXT, wallet TEXT NOT NULL, wallet_reason TEXT,
  status TEXT NOT NULL DEFAULT 'pending' CHECK (status IN ('pending','confirmed','ignored','merged')),
  merged_into INTEGER REFERENCES pending_expenses(id),
  splitwise_expense_id TEXT, ayush_share_paise INTEGER, confirm_json TEXT,
  cashew_url TEXT, cashew_edit_url TEXT,
  raw_json TEXT, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL, confirmed_at INTEGER
);
CREATE INDEX IF NOT EXISTS idx_pending_status ON pending_expenses(status, occurred_at);
CREATE TABLE IF NOT EXISTS deferred_alerts (
  expense_id INTEGER PRIMARY KEY REFERENCES pending_expenses(id) ON DELETE CASCADE,
  source TEXT NOT NULL, release_at INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS expense_items (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  expense_id INTEGER NOT NULL REFERENCES pending_expenses(id) ON DELETE CASCADE,
  position INTEGER NOT NULL, name TEXT NOT NULL, item_key TEXT NOT NULL,
  quantity INTEGER NOT NULL DEFAULT 1, unit_label TEXT NOT NULL DEFAULT '',
  amount_paise INTEGER NOT NULL, mrp_paise INTEGER,
  members_json TEXT, UNIQUE (expense_id, position)
);
CREATE TABLE IF NOT EXISTS collector_health (
  source TEXT PRIMARY KEY, status TEXT NOT NULL, last_error TEXT, last_ok_at INTEGER, last_run_at INTEGER,
  status_since INTEGER, consecutive_failures INTEGER NOT NULL DEFAULT 0, notified_status TEXT
);
CREATE TABLE IF NOT EXISTS collector_state (source TEXT PRIMARY KEY, state_json TEXT NOT NULL, updated_at INTEGER NOT NULL);
CREATE TABLE IF NOT EXISTS fetch_queue (
  source TEXT NOT NULL, ref TEXT NOT NULL, payload_json TEXT NOT NULL DEFAULT '{}',
  attempts INTEGER NOT NULL DEFAULT 0, last_error TEXT, created_at INTEGER NOT NULL,
  PRIMARY KEY (source, ref)
);
"""

# Built-in deterministic rules for the grocery merchants (beats the seed's "Swiggy -> Utility").
BUILTIN_RULES: tuple[tuple[str, str, str, Optional[str], Optional[str], str], ...] = (
    ("amazon now", "contains", "Groceries", None, None, "Groceries"),
    ("amazon pay in grocery", "contains", "Groceries", None, None, "Groceries"),
    ("swiggy instamart", "contains", "Groceries", None, None, "Groceries"),
    ("instamart", "contains", "Groceries", None, None, "Groceries"),
    ("blinkit", "contains", "Groceries", None, None, "Groceries"),
    ("zepto", "contains", "Groceries", None, None, "Groceries"),
)


def default_db_path() -> str:
    return (os.environ.get("PCAPI_EXPENSES_DB") or "").strip() or DEFAULT_DB_PATH


def default_seed_path() -> str:
    return (os.environ.get("PCAPI_CASHEW_SEED_DB") or "").strip() or DEFAULT_SEED_PATH


class ExpenseDB:
    def __init__(self, db_path: str | None = None, seed_path: str | None = None):
        self.path = db_path or default_db_path()
        self.seed_path = seed_path if seed_path is not None else default_seed_path()
        os.makedirs(os.path.dirname(self.path), mode=0o700, exist_ok=True)
        fresh = not os.path.exists(self.path)
        if fresh:
            fd = os.open(self.path, os.O_CREAT | os.O_WRONLY, 0o600)
            os.close(fd)
        self._lock = threading.RLock()
        self._conn = sqlite3.connect(self.path, check_same_thread=False, timeout=10)
        self._conn.row_factory = sqlite3.Row
        self._conn.execute("PRAGMA journal_mode=WAL")
        self._conn.execute("PRAGMA foreign_keys=ON")
        self._conn.executescript(SCHEMA)
        self._conn.commit()
        try:
            os.chmod(self.path, 0o600)
        except OSError:
            pass
        self.ensure_seeded()

    # ------------------------------------------------------------ plumbing
    @contextmanager
    def tx(self) -> Iterator[sqlite3.Connection]:
        with self._lock:
            try:
                yield self._conn
                self._conn.commit()
            except BaseException:
                self._conn.rollback()
                raise

    def query(self, sql: str, args: tuple = ()) -> list[sqlite3.Row]:
        with self._lock:
            return self._conn.execute(sql, args).fetchall()

    def one(self, sql: str, args: tuple = ()) -> Optional[sqlite3.Row]:
        with self._lock:
            return self._conn.execute(sql, args).fetchone()

    def get_meta(self, key: str) -> Optional[str]:
        r = self.one("SELECT value FROM meta WHERE key=?", (key,))
        return r["value"] if r else None

    def close(self):
        with self._lock:
            self._conn.close()

    # ------------------------------------------------------------ seeding from the Cashew export
    def ensure_seeded(self, force: bool = False) -> dict:
        if not force and self.get_meta("seeded_from"):
            return {"seeded": False}
        if not self.seed_path or not os.path.exists(self.seed_path):
            self._seed_builtin_only()
            return {"seeded": False, "reason": "seed db missing"}
        return self.seed_from_cashew(self.seed_path)

    def _seed_builtin_only(self):
        now = int(time.time())
        with self.tx() as c:
            if not c.execute("SELECT 1 FROM cashew_wallets LIMIT 1").fetchone():
                c.execute("INSERT OR IGNORE INTO cashew_wallets(wallet_pk,name,card_last4,sort) VALUES ('0','Bank',NULL,0)")
                for i, (last4, name) in enumerate(CARD_WALLETS.items(), 1):
                    c.execute("INSERT OR IGNORE INTO cashew_wallets(wallet_pk,name,card_last4,sort) VALUES (?,?,?,?)",
                              (f"card-{last4}", name, last4, i))
            self._insert_builtin_rules(c, now)

    @staticmethod
    def _insert_builtin_rules(c: sqlite3.Connection, now: int):
        for pat, mt, cat, sub, wallet, title in BUILTIN_RULES:
            c.execute(
                "INSERT INTO merchant_rules(pattern,match_type,category,subcategory,wallet,title,source,weight,updated_at) "
                "VALUES (?,?,?,?,?,?,'builtin',1000,?) ON CONFLICT(pattern,match_type,source) DO UPDATE SET "
                "category=excluded.category, title=excluded.title, updated_at=excluded.updated_at",
                (normalize(pat), mt, cat, sub, wallet, title, now))

    def seed_from_cashew(self, seed_path: str) -> dict:
        src = sqlite3.connect(f"file:{seed_path}?mode=ro", uri=True)
        src.row_factory = sqlite3.Row
        try:
            wallets = src.execute('SELECT wallet_pk,name,"order" AS sort,archived FROM wallets ORDER BY "order"').fetchall()
            cats = src.execute(
                'SELECT c.category_pk,c.name,c.main_category_pk,p.name AS parent_name,c.income,c."order" AS sort,c.archived '
                'FROM categories c LEFT JOIN categories p ON p.category_pk=c.main_category_pk').fetchall()
            titles = src.execute(
                "SELECT a.title,a.is_exact_match,c.name AS cname,p.name AS pname FROM associated_titles a "
                "JOIN categories c ON c.category_pk=a.category_fk LEFT JOIN categories p ON p.category_pk=c.main_category_pk "
                "WHERE a.archived=0").fetchall()
            hist = src.execute(
                "SELECT t.name AS name,c.name AS cname,p.name AS pname,s.name AS sname,w.name AS wname,COUNT(*) AS n "
                "FROM transactions t JOIN categories c ON c.category_pk=t.category_fk "
                "LEFT JOIN categories p ON p.category_pk=c.main_category_pk "
                "LEFT JOIN categories s ON s.category_pk=t.sub_category_fk "
                "JOIN wallets w ON w.wallet_pk=t.wallet_fk "
                "WHERE t.income=0 AND TRIM(t.name)<>'' AND c.name<>'Balance Correction' "
                "GROUP BY LOWER(TRIM(t.name)),c.name,s.name,w.name").fetchall()
        finally:
            src.close()
        now = int(time.time())
        with self.tx() as c:
            c.execute("DELETE FROM cashew_wallets")
            c.execute("DELETE FROM cashew_categories")
            c.execute("DELETE FROM merchant_rules WHERE source IN ('seed','history')")
            for w in wallets:
                last4 = next((k for k, v in CARD_WALLETS.items() if v == w["name"]), None)
                c.execute("INSERT INTO cashew_wallets(wallet_pk,name,card_last4,sort,archived) VALUES (?,?,?,?,?)",
                          (w["wallet_pk"], w["name"], last4, w["sort"], w["archived"]))
            for r in cats:
                c.execute("INSERT INTO cashew_categories(category_pk,name,parent_pk,parent_name,income,sort,archived) "
                          "VALUES (?,?,?,?,?,?,?)",
                          (r["category_pk"], r["name"], r["main_category_pk"], r["parent_name"], r["income"],
                           r["sort"], r["archived"]))
            n_titles = 0
            for t in titles:
                pat = normalize(t["title"])
                if not pat:
                    continue
                main, sub = (t["pname"], t["cname"]) if t["pname"] else (t["cname"], None)
                c.execute(
                    "INSERT INTO merchant_rules(pattern,match_type,category,subcategory,wallet,title,source,weight,updated_at) "
                    "VALUES (?,?,?,?,NULL,?,'seed',1,?) ON CONFLICT(pattern,match_type,source) DO NOTHING",
                    (pat, "exact" if t["is_exact_match"] else "contains", main, sub, t["title"].strip(), now))
                n_titles += 1
            # History: per normalized title keep the most frequent (category, sub, wallet) combination.
            combos: dict[str, dict[tuple, int]] = {}
            for h in hist:
                pat = normalize(h["name"])
                if not pat:
                    continue
                main = h["pname"] or h["cname"]
                sub = h["sname"] or (h["cname"] if h["pname"] else None)
                key = (main, sub or "", h["wname"], h["name"].strip())
                combos.setdefault(pat, {})
                combos[pat][key] = combos[pat].get(key, 0) + int(h["n"])
            best = {}
            for pat, by_combo in combos.items():
                (main, sub, wname, title), _n = sorted(by_combo.items(), key=lambda kv: (-kv[1], kv[0]))[0]
                best[pat] = (main, sub or None, wname, title, sum(by_combo.values()))
            for pat, (main, sub, wname, title, total_n) in best.items():
                c.execute(
                    "INSERT INTO merchant_rules(pattern,match_type,category,subcategory,wallet,title,source,weight,updated_at) "
                    "VALUES (?,?,?,?,?,?,'history',?,?) ON CONFLICT(pattern,match_type,source) DO UPDATE SET "
                    "category=excluded.category,subcategory=excluded.subcategory,wallet=excluded.wallet,"
                    "title=excluded.title,weight=excluded.weight,updated_at=excluded.updated_at",
                    (pat, "contains" if len(pat) >= 4 else "exact", main, sub, wname, title, total_n, now))
            self._insert_builtin_rules(c, now)
            c.execute("INSERT OR REPLACE INTO meta(key,value) VALUES ('seeded_from',?)", (seed_path,))
            c.execute("INSERT OR REPLACE INTO meta(key,value) VALUES ('seeded_at',?)", (str(now),))
        return {"seeded": True, "wallets": len(wallets), "categories": len(cats), "titles": n_titles,
                "history_rules": len(best)}

    # ------------------------------------------------------------ rules / reference data
    def rules(self) -> list[Rule]:
        return [Rule(r["pattern"], r["match_type"], r["category"], r["subcategory"], r["wallet"], r["title"],
                     r["source"], r["weight"])
                for r in self.query("SELECT * FROM merchant_rules")]

    def learned_rule(self, merchant_text: str | None) -> Optional[Rule]:
        """The learned rule for exactly this merchant (same key as learn_merchant_rule), if any."""
        pat = normalize_merchant(merchant_text) or normalize(merchant_text)
        r = self.one("SELECT * FROM merchant_rules WHERE source='learned' AND match_type='exact' AND pattern=?", (pat,))
        return Rule(r["pattern"], r["match_type"], r["category"], r["subcategory"], r["wallet"], r["title"],
                    r["source"], r["weight"]) if r else None

    def wallet_names(self) -> list[str]:
        return [r["name"] for r in self.query("SELECT name FROM cashew_wallets WHERE archived=0 ORDER BY sort")]

    def categories_tree(self) -> list[dict]:
        rows = self.query("SELECT * FROM cashew_categories WHERE archived=0 ORDER BY sort, name")
        mains = [r for r in rows if not r["parent_pk"]]
        out = []
        for m in mains:
            out.append({
                "name": m["name"], "income": bool(m["income"]),
                "subcategories": [s["name"] for s in rows if s["parent_pk"] == m["category_pk"]],
            })
        return out

    def learn_merchant_rule(self, pattern_text: str, category: str, subcategory: Optional[str], wallet: Optional[str],
                            title: Optional[str]):
        pat = normalize_merchant(pattern_text) or normalize(pattern_text)
        if not pat or not category:
            return
        with self.tx() as c:
            c.execute(
                "INSERT INTO merchant_rules(pattern,match_type,category,subcategory,wallet,title,source,weight,updated_at) "
                "VALUES (?,'exact',?,?,?,?,'learned',1,?) ON CONFLICT(pattern,match_type,source) DO UPDATE SET "
                "category=excluded.category,subcategory=excluded.subcategory,wallet=excluded.wallet,title=excluded.title,"
                "weight=merchant_rules.weight+1,updated_at=excluded.updated_at",
                (pat, category, subcategory, wallet, title, int(time.time())))

    def item_rule(self, key: str) -> Optional[dict]:
        r = self.one("SELECT * FROM item_split_rules WHERE item_key=?", (key,))
        if not r:
            return None
        return {"rule": r["rule"], "members": json.loads(r["members_json"]), "times_used": r["times_used"]}

    def learn_item_rule(self, key: str, display: str, rule: str, members: list[str]):
        if not key:
            return
        with self.tx() as c:
            c.execute(
                "INSERT INTO item_split_rules(item_key,display_name,rule,members_json,times_used,updated_at) "
                "VALUES (?,?,?,?,1,?) ON CONFLICT(item_key) DO UPDATE SET display_name=excluded.display_name,"
                "rule=excluded.rule,members_json=excluded.members_json,times_used=item_split_rules.times_used+1,"
                "updated_at=excluded.updated_at",
                (key, display[:200], rule, json.dumps(members), int(time.time())))

    # ------------------------------------------------------------ collector state
    def get_state(self, source: str) -> dict:
        r = self.one("SELECT state_json FROM collector_state WHERE source=?", (source,))
        try:
            return json.loads(r["state_json"]) if r else {}
        except ValueError:
            return {}

    def set_state(self, source: str, state: dict):
        with self.tx() as c:
            c.execute("INSERT OR REPLACE INTO collector_state(source,state_json,updated_at) VALUES (?,?,?)",
                      (source, json.dumps(state), int(time.time())))
