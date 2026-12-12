"""Unit tests for the official DeepMind Antigravity CLI usage probe (`antigravity usage --json`)."""

from __future__ import annotations

import datetime
import hashlib
import json
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
import pcapi  # noqa: E402
import usage as usage_mod  # noqa: E402


SAMPLE_OFFICIAL_CLI_OUTPUT = {
    "conversation_id": "",
    "status": "SUCCESS",
    "response": "Gemini Models\tWeekly Limit Remaining\t98%\t2026-12-12T21:52:21Z\n",
    "duration_seconds": 0,
    "num_turns": 0,
    "usage": {
        "input_tokens": 0,
        "output_tokens": 0,
        "thinking_tokens": 0,
        "cache_read_tokens": 0,
        "total_tokens": 0,
    },
    "command": {
        "name": "usage",
        "data": {
            "description": "Within each group, models share a weekly limit and a 5-hour limit.",
            "groups": [
                {
                    "name": "Gemini Models",
                    "description": "Models within this group: Gemini 4 Neon, Gemini 4 Carbon",
                    "buckets": [
                        {
                            "id": "gemini-weekly",
                            "name": "Weekly Limit Remaining",
                            "description": "You have used some of your weekly limit, it will fully refresh in 5 days, 5 hours.",
                            "window": "weekly",
                            "remaining_fraction": 0.9825,
                            "reset_time": "2026-12-12T21:52:21Z",
                        },
                        {
                            "id": "gemini-5h",
                            "name": "Five Hour Limit Remaining",
                            "description": "You have used some of your 5-hour limit, it will fully refresh in 3 hours, 23 minutes.",
                            "window": "5h",
                            "remaining_fraction": 0.9878,
                            "reset_time": "2026-12-07T20:08:13Z",
                        },
                    ],
                },
                {
                    "name": "Claude and GPT models",
                    "description": "Models within this group: Claude Opus 5.5, Claude Sonnet 5.5",
                    "buckets": [
                        {
                            "id": "3p-weekly",
                            "name": "Weekly Limit Remaining",
                            "window": "weekly",
                            "remaining_fraction": 1,
                            "reset_time": "1970-01-01T00:00:00Z",
                        },
                        {
                            "id": "3p-5h",
                            "name": "Five Hour Limit Remaining",
                            "window": "5h",
                            "remaining_fraction": 0.72,
                            "reset_time": "2026-12-07T19:15:00Z",
                        },
                    ],
                },
            ],
        },
    },
}


class OfficialAntigravityProbeTests(unittest.TestCase):
    def test_parse_official_cli_output_parses_both_groups_and_epoch_zero(self):
        now = datetime.datetime(2026, 12, 7, 16, 45, 0, tzinfo=datetime.timezone.utc)
        parsed = usage_mod.parse_agy_usage_cli_output(SAMPLE_OFFICIAL_CLI_OUTPUT, now=now)

        self.assertEqual(parsed["source"], "cli_probe")
        sections = parsed["sections"]
        self.assertIn("gemini", sections)
        self.assertIn("claude_gpt", sections)

        gem = sections["gemini"]
        self.assertEqual(gem["name"], "Gemini Models")
        self.assertEqual(gem["models"], ["Gemini 4 Neon", "Gemini 4 Carbon"])
        self.assertEqual(gem["five_hour"]["remaining_pct"], 98.78)
        self.assertEqual(gem["five_hour"]["used_pct"], 1.22)
        self.assertEqual(gem["five_hour"]["resets_at"], "2026-12-07T20:08:13Z")
        self.assertEqual(gem["five_hour"]["refreshes_in"], "3h 24m")
        self.assertEqual(gem["weekly"]["remaining_pct"], 98.25)
        self.assertEqual(gem["weekly"]["used_pct"], 1.75)
        self.assertEqual(gem["weekly"]["resets_at"], "2026-12-12T21:52:21Z")

        cg = sections["claude_gpt"]
        self.assertEqual(cg["name"], "Claude and GPT models")
        self.assertEqual(cg["models"], ["Claude Opus 5.5", "Claude Sonnet 5.5"])
        # Epoch 0 ("1970-01-01T00:00:00Z") must be treated as no active reset timer
        self.assertEqual(cg["weekly"]["remaining_pct"], 100.0)
        self.assertEqual(cg["weekly"]["used_pct"], 0.0)
        self.assertIsNone(cg["weekly"]["resets_at"])
        self.assertIsNone(cg["weekly"]["refreshes_in"])
        self.assertEqual(cg["weekly"]["status"], "Quota available")
        # Active Claude & GPT 5h window retains countdown & resets_at
        self.assertEqual(cg["five_hour"]["remaining_pct"], 72.0)
        self.assertEqual(cg["five_hour"]["used_pct"], 28.0)
        self.assertEqual(cg["five_hour"]["resets_at"], "2026-12-07T19:15:00Z")
        self.assertEqual(cg["five_hour"]["refreshes_in"], "2h 30m")

    def test_parse_official_cli_output_treats_rolling_full_100pct_as_idle(self):
        now = datetime.datetime(2026, 12, 7, 16, 44, 21, tzinfo=datetime.timezone.utc)
        payload = {
            "status": "SUCCESS",
            "command": {
                "name": "usage",
                "data": {
                    "groups": [
                        {
                            "name": "Gemini Models",
                            "buckets": [
                                {
                                    "id": "gemini-5h",
                                    "window": "5h",
                                    "remaining_fraction": 1,
                                    "reset_time": "2026-12-07T21:44:21Z",
                                }
                            ],
                        }
                    ]
                },
            },
        }
        parsed = usage_mod.parse_agy_usage_cli_output(payload, now=now)
        five = parsed["sections"]["gemini"]["five_hour"]
        self.assertEqual(five["remaining_pct"], 100.0)
        self.assertEqual(five["status"], "Quota available")
        self.assertIsNone(five["refreshes_in"])
        self.assertIsNone(five["resets_at"])

    def test_parse_official_cli_output_rejects_bad_status_or_payload(self):
        with self.assertRaises(ValueError):
            usage_mod.parse_agy_usage_cli_output({"status": "ERROR", "command": {"name": "usage", "data": {"groups": []}}})
        with self.assertRaises(ValueError):
            usage_mod.parse_agy_usage_cli_output("not valid json")
        with self.assertRaises(ValueError):
            usage_mod.parse_agy_usage_cli_output({"status": "SUCCESS", "command": {"name": "usage", "data": {"groups": []}}})

    def test_resolve_antigravity_bin_reads_active_json_and_falls_back_to_versions(self):
        with tempfile.TemporaryDirectory() as tmp:
            tools_dir = Path(tmp)
            target, exe = usage_mod._agy_platform_target()
            managed = tools_dir / "antigravity-acp" / target
            v1 = managed / "versions" / "rel-old" / exe
            v2 = managed / "versions" / "rel-active" / exe
            for p in (v1, v2):
                p.parent.mkdir(parents=True, exist_ok=True)
                p.write_text("#!/bin/sh\nexit 0\n", encoding="utf-8")
                os.chmod(p, 0o755)
            (managed / "active.json").write_text(json.dumps({"releaseId": "rel-active"}), encoding="utf-8")

            self.assertEqual(usage_mod.resolve_antigravity_bin(t3_tools_dir=tools_dir), str(v2))

            # Remove active.json -> falls back to newest executable in versions/
            (managed / "active.json").unlink()
            os.utime(v1, (1000, 1000))
            os.utime(v2, (2000, 2000))
            self.assertEqual(usage_mod.resolve_antigravity_bin(t3_tools_dir=tools_dir), str(v2))

    def test_build_agy_usage_env_strips_sensitive_vars_and_isolates_home(self):
        base = {
            "PATH": "/usr/bin",
            "GEMINI_HOME": "/should/be/stripped",
            "GEMINI_API_KEY": "secret-key",
            "GOOGLE_API_KEY": "secret-google",
            "BROWSER": "/bin/false",
            "ELECTRON_RUN_AS_NODE": "1",
        }
        env = usage_mod._build_agy_usage_env("/tmp/private-home", base_env=base)
        self.assertEqual(env["HOME"], "/tmp/private-home")
        self.assertEqual(env["USERPROFILE"], "/tmp/private-home")
        self.assertEqual(env["AGY_ACP_FORCE_FILE_STORAGE"], "1")
        self.assertEqual(env["AGY_CLI_DISABLE_AUTO_UPDATE"], "true")
        self.assertTrue(env["SSH_CONNECTION"])
        for stripped in ("GEMINI_HOME", "GEMINI_API_KEY", "GOOGLE_API_KEY", "BROWSER", "ELECTRON_RUN_AS_NODE"):
            self.assertNotIn(stripped, env)

    def test_multi_instance_probe_copies_token_isolated_and_handles_edge_cases(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            settings_path = root / "settings.json"
            providers_dir = root / "providers"
            fake_bin = root / "antigravity"
            fake_bin.write_text("#!/bin/sh\nexit 0\n", encoding="utf-8")
            os.chmod(fake_bin, 0o755)

            settings_path.write_text(
                json.dumps(
                    {
                        "providerInstances": {
                            "antigravity": {"driver": "antigravity", "displayName": "Antigravity 1", "enabled": True},
                            "antigravity-2": {"driver": "antigravity", "displayName": "Antigravity 2", "enabled": True},
                            "antigravity-3": {"driver": "antigravity", "displayName": "Antigravity 3", "enabled": True},
                            "antigravity-4": {"driver": "antigravity", "displayName": "Antigravity 4", "enabled": False},
                        }
                    }
                ),
                encoding="utf-8",
            )

            # antigravity: valid token -> succeeds
            h1 = hashlib.sha256(b"antigravity").hexdigest()
            t1 = providers_dir / h1 / "antigravity-acp" / "antigravity-oauth-token"
            t1.parent.mkdir(parents=True, exist_ok=True)
            t1.write_text(json.dumps({"id_token_email": "one@gmail.com", "token": {"access_token": "tok1"}}))

            # antigravity-2: token exists, CLI returns "please sign in"
            h2 = hashlib.sha256(b"antigravity-2").hexdigest()
            t2 = providers_dir / h2 / "antigravity-acp" / "antigravity-oauth-token"
            t2.parent.mkdir(parents=True, exist_ok=True)
            t2.write_text(json.dumps({"id_token_email": "two@gmail.com", "token": {"access_token": "tok2"}}))

            # antigravity-3: no token file -> not signed in without running probe
            seen_calls: list[dict] = []

            def fake_run(argv, **kwargs):
                home = Path(kwargs["env"]["HOME"])
                copied_tok = home / ".gemini" / "antigravity-cli" / "antigravity-oauth-token"
                self.assertTrue(copied_tok.is_file())
                tok_data = json.loads(copied_tok.read_text(encoding="utf-8"))
                seen_calls.append({"argv": argv, "email": tok_data.get("id_token_email"), "home": str(home)})
                if tok_data.get("id_token_email") == "one@gmail.com":
                    return subprocess.CompletedProcess(argv, 0, json.dumps(SAMPLE_OFFICIAL_CLI_OUTPUT), "")
                return subprocess.CompletedProcess(argv, 1, "", "Please sign in with Google first.")

            report = usage_mod.collect_all_usage(
                antigravity_bin=str(fake_bin),
                t3_settings=settings_path,
                t3_providers_dir=providers_dir,
                claude_creds=root / "no-claude-creds.json",
                deepseek_key=root / "no-deepseek.key",
                opencode_bin="",
                agy_run_fn=fake_run,
            )

            accs = report["antigravity_accounts"]
            self.assertEqual([a["instance_id"] for a in accs], ["antigravity", "antigravity-2", "antigravity-3"])
            # Disabled antigravity-4 excluded
            self.assertEqual(len(seen_calls), 2)
            for call in seen_calls:
                self.assertEqual(call["argv"], [str(fake_bin), "usage", "--json"])

            self.assertTrue(accs[0]["signed_in"])
            self.assertEqual(accs[0]["source"], "cli_probe")
            self.assertEqual(accs[0]["account"], "one@gmail.com")
            self.assertIn("gemini", accs[0]["sections"])
            self.assertIn("claude_gpt", accs[0]["sections"])

            self.assertFalse(accs[1]["signed_in"])
            self.assertIn("Sign in", accs[1]["status"])
            self.assertEqual(accs[1]["account"], "two@gmail.com")

            self.assertFalse(accs[2]["signed_in"])
            self.assertEqual(accs[2]["status"], "not signed in")

            # Verify pcapi normalization exposes both groups while keeping top-level 5h/weekly for gemini
            normalized, emails = pcapi._normalize_usage_report(report)
            self.assertEqual(emails, {"antigravity": "one@gmail.com", "antigravity-2": "two@gmail.com"})
            n1 = next(a for a in normalized if a["id"] == "antigravity")
            self.assertEqual(n1["five_hour"]["remaining_pct"], 98.78)
            self.assertEqual(n1["weekly"]["remaining_pct"], 98.25)
            self.assertEqual([g["id"] for g in n1["groups"]], ["gemini", "claude_gpt"])
            self.assertEqual(n1["groups"][0]["label"], "Gemini Models")
            self.assertEqual(n1["groups"][1]["label"], "Claude and GPT models")
            self.assertEqual(n1["groups"][1]["five_hour"]["remaining_pct"], 72.0)
            self.assertEqual(n1["groups"][1]["weekly"]["remaining_pct"], 100.0)

    def test_probe_timeout_and_old_cli_errors(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            tok = root / "antigravity-oauth-token"
            tok.write_text(json.dumps({"id_token_email": "u@gmail.com"}))
            fake_bin = root / "antigravity"
            fake_bin.write_text("#!/bin/sh\nexit 0\n", encoding="utf-8")
            os.chmod(fake_bin, 0o755)
            inst = {"instance_id": "antigravity", "display_name": "Antigravity 1", "token_path": tok}

            def timeout_run(argv, **kwargs):
                raise subprocess.TimeoutExpired(argv, kwargs.get("timeout", 5))

            res_to = usage_mod.fetch_t3_antigravity_instance_usage(
                inst, timeout=5.0, antigravity_bin=str(fake_bin), run_fn=timeout_run
            )
            self.assertTrue(res_to["signed_in"])
            self.assertIn("timed out", res_to["error"])
            self.assertEqual(res_to["account"], "u@gmail.com")

            def old_cli_run(argv, **kwargs):
                return subprocess.CompletedProcess(argv, 2, "", 'error: unexpected argument "usage"')

            res_old = usage_mod.fetch_t3_antigravity_instance_usage(
                inst, timeout=5.0, antigravity_bin=str(fake_bin), run_fn=old_cli_run
            )
            self.assertIn("1.5.22", res_old["error"])


SAMPLE_KIRO_USAGE_LIMITS = {
    "nextDateReset": 1798761600.0,
    "overageConfiguration": {"overageStatus": "DISABLED"},
    "subscriptionInfo": {
        "overageCapability": "OVERAGE_CAPABLE",
        "subscriptionManagementTarget": "MANAGE",
        "subscriptionTitle": "KIRO PRO",
        "type": "Q_DEVELOPER_STANDALONE_PRO",
        "upgradeCapability": "UPGRADE_CAPABLE",
    },
    "usageBreakdownList": [
        {
            "bonuses": [
                {
                    "bonusCode": "promo-1",
                    "currentUsage": 250.0,
                    "displayName": "Kiro re:Invent bonus credits",
                    "expiresAt": 1801440000.0,
                    "status": "ACTIVE",
                    "usageLimit": 10000.0,
                },
                {
                    "bonusCode": "trial-1",
                    "bonusType": "FIRST_UPGRADE_TRIAL",
                    "currentUsage": 0.0,
                    "displayName": "Trial credits",
                    "expiresAt": 1827639543.45,
                    "status": "ACTIVE",
                    "usageLimit": 500.0,
                },
                {
                    "bonusCode": "expired-1",
                    "currentUsage": 0.0,
                    "displayName": "Old promo",
                    "expiresAt": 1700000000.0,
                    "status": "ACTIVE",
                    "usageLimit": 100.0,
                },
            ],
            "currency": "USD",
            "currentOverages": 0,
            "currentOveragesWithPrecision": 0.0,
            "currentUsage": 100,
            "currentUsageWithPrecision": 100.0,
            "displayName": "Credit",
            "displayNamePlural": "Credits",
            "nextDateReset": 1798761600.0,
            "overageCap": 10000,
            "overageCapWithPrecision": 10000.0,
            "overageCharges": 0.0,
            "resourceType": "CREDIT",
            "usageLimit": 1000,
            "usageLimitWithPrecision": 1000.0,
        }
    ],
    "userInfo": {"email": "kiro1@example.com", "userId": "u-1"},
}


def _create_kiro_db(db_path: Path, auth_kv: dict[str, str], state: dict[str, str] | None = None) -> None:
    import sqlite3

    db_path.parent.mkdir(parents=True, exist_ok=True)
    conn = sqlite3.connect(str(db_path))
    try:
        conn.execute("CREATE TABLE auth_kv (key TEXT PRIMARY KEY, value TEXT)")
        conn.execute("CREATE TABLE state (key TEXT PRIMARY KEY, value BLOB)")
        for k, v in auth_kv.items():
            conn.execute("INSERT INTO auth_kv (key, value) VALUES (?, ?)", (k, v))
        for k, v in (state or {}).items():
            conn.execute("INSERT INTO state (key, value) VALUES (?, ?)", (k, v))
        conn.commit()
    finally:
        conn.close()


class _FakeHttpResp:
    def __init__(self, payload: dict):
        self._raw = json.dumps(payload).encode("utf-8")

    def read(self) -> bytes:
        return self._raw

    def __enter__(self):
        return self

    def __exit__(self, exc_type, exc, tb):
        return False


class KiroUsageTests(unittest.TestCase):
    def test_parse_kiro_usage_limits_extracts_monthly_bonuses_and_filters_expired(self):
        now = datetime.datetime(2026, 12, 10, 2, 0, 0, tzinfo=datetime.timezone.utc)
        parsed = usage_mod.parse_kiro_usage_limits(SAMPLE_KIRO_USAGE_LIMITS, now=now)

        self.assertEqual(parsed["source"], "kiro_api")
        self.assertEqual(parsed["account"], "kiro1@example.com")
        self.assertEqual(parsed["plan"], "Kiro Pro")

        monthly = parsed["monthly"]
        self.assertEqual(monthly["remaining_pct"], 90.0)
        self.assertEqual(monthly["used_pct"], 10.0)
        self.assertEqual(monthly["resets_at"], "2027-01-01T00:00:00Z")
        self.assertIsNotNone(monthly["refreshes_in"])

        credits = parsed["credits"]
        self.assertEqual(credits["limit"], 1000.0)
        self.assertEqual(credits["used"], 100.0)
        self.assertEqual(credits["remaining"], 900.0)
        self.assertEqual(credits["bonus_limit"], 10500.0)
        self.assertEqual(credits["bonus_used"], 250.0)
        self.assertEqual(credits["bonus_remaining"], 10250.0)
        self.assertEqual(len(credits["bonuses"]), 2)
        self.assertEqual(credits["overage_status"], "DISABLED")

    def test_multi_instance_kiro_discovery_refresh_and_normalization(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            settings_path = root / "settings.json"
            kiro_providers_dir = root / "providers" / "kiro"
            k1_xdg = kiro_providers_dir / "kiro-1"
            k2_xdg = kiro_providers_dir / "kiro-2"
            k3_xdg = kiro_providers_dir / "kiro-3"

            settings_path.write_text(
                json.dumps(
                    {
                        "providerInstances": {
                            "kiro": {
                                "driver": "kiro",
                                "displayName": "Kiro 1",
                                "enabled": True,
                                "environment": [{"name": "XDG_DATA_HOME", "value": str(k1_xdg)}],
                            },
                            "kiro-2": {
                                "driver": "kiro",
                                "displayName": "Kiro 2",
                                "enabled": True,
                                "environment": [{"name": "XDG_DATA_HOME", "value": str(k2_xdg)}],
                            },
                            "kiro-3": {
                                "driver": "kiro",
                                "displayName": "Kiro 3",
                                "enabled": False,
                                "environment": [{"name": "XDG_DATA_HOME", "value": str(k3_xdg)}],
                            },
                        }
                    }
                ),
                encoding="utf-8",
            )

            # Kiro 1: expired access token -> delegates refresh to `kiro-cli`, then calls GetUsageLimits
            k1_db = k1_xdg / "kiro-cli" / "data.sqlite3"
            _create_kiro_db(
                k1_db,
                {
                    "kirocli:social:token": json.dumps(
                        {
                            "access_token": "old-tok",
                            "refresh_token": "ref-tok-1",
                            "expires_at": "2020-01-01T00:00:00Z",
                            "provider": "google",
                            "profile_arn": "arn:aws:codewhisperer:us-east-1:123456789012:profile/ABC",
                        }
                    )
                },
            )
            # Kiro 2: empty auth_kv -> signed out without making network requests
            _create_kiro_db(k2_xdg / "kiro-cli" / "data.sqlite3", {})

            fake_kiro_bin = root / "kiro-cli"
            fake_kiro_bin.write_text("#!/bin/sh\nexit 0\n", encoding="utf-8")
            os.chmod(fake_kiro_bin, 0o755)

            cli_refreshes: list[str] = []
            seen_urls: list[str] = []

            def fake_kiro_run(argv, **kwargs):
                cli_refreshes.append(kwargs["env"]["XDG_DATA_HOME"])
                import sqlite3

                conn = sqlite3.connect(str(k1_db))
                conn.execute(
                    "UPDATE auth_kv SET value=? WHERE key='kirocli:social:token'",
                    (
                        json.dumps(
                            {
                                "access_token": "fresh-tok-1",
                                "refresh_token": "ref-tok-2",
                                "expires_at": "2099-01-01T00:00:00Z",
                                "provider": "google",
                                "profile_arn": "arn:aws:codewhisperer:us-east-1:123456789012:profile/ABC",
                            }
                        ),
                    ),
                )
                conn.commit()
                conn.close()
                return subprocess.CompletedProcess(argv, 0, '{"models":[]}', "")

            def fake_urlopen(req, timeout=10):
                url = req.full_url
                seen_urls.append(url)
                self.assertEqual(req.get_header("Authorization"), "Bearer fresh-tok-1")
                self.assertEqual(req.get_header("X-amz-target"), "AmazonCodeWhispererService.GetUsageLimits")
                return _FakeHttpResp(SAMPLE_KIRO_USAGE_LIMITS)

            report = usage_mod.collect_all_usage(
                kiro_bin=str(fake_kiro_bin),
                t3_settings=settings_path,
                t3_providers_dir=root / "providers" / "antigravity",
                t3_kiro_providers_dir=kiro_providers_dir,
                claude_creds=root / "no-claude-creds.json",
                deepseek_key=root / "no-deepseek.key",
                opencode_bin="",
                kiro_urlopen_fn=fake_urlopen,
                kiro_run_fn=fake_kiro_run,
            )

            k_accs = report["kiro_accounts"]
            self.assertEqual([a["instance_id"] for a in k_accs], ["kiro", "kiro-2"])
            self.assertEqual(cli_refreshes, [str(k1_xdg)])
            self.assertEqual(len(seen_urls), 1)
            self.assertIn("management.us-east-1.kiro.dev", seen_urls[0])

            self.assertTrue(k_accs[0]["signed_in"])
            self.assertEqual(k_accs[0]["account"], "kiro1@example.com")
            self.assertEqual(k_accs[0]["monthly"]["remaining_pct"], 90.0)
            self.assertEqual(k_accs[0]["credits"]["bonus_remaining"], 10250.0)

            self.assertFalse(k_accs[1]["signed_in"])
            self.assertEqual(k_accs[1]["status"], "not signed in")

            # Verify _any_succeeded & summary formatting
            self.assertTrue(usage_mod._any_succeeded(report))
            summary = usage_mod.format_usage_summary(report)
            self.assertIn("Kiro:", summary)
            self.assertIn("Kiro 1 (kiro1@example.com)", summary)
            self.assertIn("90% left", summary)
            self.assertIn("+10250 bonus", summary)
            self.assertIn("Kiro 2: not signed in", summary)

            # Verify pcapi normalization & email caching
            normalized, emails = pcapi._normalize_usage_report(report)
            self.assertEqual(emails.get("kiro"), "kiro1@example.com")
            nk1 = next(a for a in normalized if a["id"] == "kiro")
            self.assertEqual(nk1["harness"], "kiro")
            self.assertEqual(nk1["monthly"]["remaining_pct"], 90.0)
            self.assertEqual(nk1["kiro"]["plan"], "Kiro Pro")
            nk2 = next(a for a in normalized if a["id"] == "kiro-2")
            self.assertFalse(nk2["signed_in"])


def _create_opencode_db(
    db_path: Path,
    *,
    credentials: list[tuple] | None = None,
    messages: list[tuple] | None = None,
) -> None:
    import sqlite3

    db_path.parent.mkdir(parents=True, exist_ok=True)
    conn = sqlite3.connect(str(db_path))
    try:
        conn.execute(
            "CREATE TABLE credential ("
            "id TEXT PRIMARY KEY, integration_id TEXT, label TEXT, value TEXT, "
            "connector_id TEXT, method_id TEXT, active INTEGER, time_created INTEGER, time_updated INTEGER)"
        )
        conn.execute(
            "CREATE TABLE session_message ("
            "id TEXT PRIMARY KEY, session_id TEXT, type TEXT, seq INTEGER, "
            "time_created INTEGER, time_updated INTEGER, data TEXT)"
        )
        for row in credentials or []:
            conn.execute(
                "INSERT INTO credential VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                row,
            )
        for row in messages or []:
            conn.execute(
                "INSERT INTO session_message VALUES (?, ?, ?, ?, ?, ?, ?)",
                row,
            )
        conn.commit()
    finally:
        conn.close()


class OpenCodeGoogleAiPlanTests(unittest.TestCase):
    def test_reads_google_ai_ultra_auth_and_7d_30d_usage_without_leaking_secrets(self):
        with tempfile.TemporaryDirectory() as tmp:
            db = Path(tmp) / "opencode.db"
            now = datetime.datetime(2026, 12, 10, 12, 0, 0, tzinfo=datetime.timezone.utc)
            now_ms = int(now.timestamp() * 1000)
            day_ms = 86_400 * 1000

            cred_json = json.dumps({
                "type": "oauth",
                "methodID": "google",
                "refresh": "super-secret-refresh-token",
                "access": "super-secret-access-token",
                "expires": now_ms + 3600_000,
                "metadata": {"email": "billlangston64@gmail.com"},
            })
            messages = [
                # Inside 7d window (2 days ago): google-ai-plan/gemini-4-neon
                (
                    "m1", "sess-1", "assistant", 1, now_ms - 2 * day_ms, now_ms - 2 * day_ms,
                    json.dumps({
                        "model": {"providerID": "google-ai-plan", "id": "gemini-4-neon"},
                        "tokens": {"input": 1000, "output": 500, "reasoning": 200, "cache": {"read": 10000, "write": 300}},
                        "cost": 0,
                    }),
                ),
                # Inside 7d window (1 day ago): google-ai-plan/gemini-4-carbon
                (
                    "m2", "sess-2", "assistant", 1, now_ms - 1 * day_ms, now_ms - 1 * day_ms,
                    json.dumps({
                        "model": {"providerID": "google-ai-plan", "id": "gemini-4-carbon"},
                        "tokens": {"input": 2000, "output": 1000, "reasoning": 0, "cache": {"read": 5000, "write": 0}},
                        "cost": 0,
                    }),
                ),
                # Inside 30d window but outside 7d (15 days ago): google-ai-plan/gemini-4-neon
                (
                    "m3", "sess-3", "assistant", 1, now_ms - 15 * day_ms, now_ms - 15 * day_ms,
                    json.dumps({
                        "model": {"providerID": "google-ai-plan", "id": "gemini-4-neon"},
                        "tokens": {"input": 3000, "output": 1500, "reasoning": 500, "cache": {"read": 20000, "write": 0}},
                        "cost": 0,
                    }),
                ),
                # Outside 30d window (45 days ago) -> must be ignored
                (
                    "m4", "sess-old", "assistant", 1, now_ms - 45 * day_ms, now_ms - 45 * day_ms,
                    json.dumps({
                        "model": {"providerID": "google-ai-plan", "id": "gemini-4-neon"},
                        "tokens": {"input": 99999, "output": 99999},
                    }),
                ),
                # Other provider -> must be ignored for google-ai-plan stats
                (
                    "m5", "sess-other", "assistant", 1, now_ms - 1 * day_ms, now_ms - 1 * day_ms,
                    json.dumps({
                        "model": {"providerID": "opencode", "id": "deepseek-v4.1-flash-free"},
                        "tokens": {"input": 5000, "output": 2000},
                    }),
                ),
            ]
            _create_opencode_db(
                db,
                credentials=[("cred_1", "google-ai-plan", "billlangston64@gmail.com", cred_json, None, None, 1, now_ms, now_ms)],
                messages=messages,
            )

            gap = usage_mod.fetch_opencode_google_ai_plan_from_db(db, now=now)
            self.assertIsNotNone(gap)
            assert gap is not None
            serialized = json.dumps(gap)
            self.assertNotIn("super-secret", serialized)
            self.assertTrue(gap["connected"])
            self.assertEqual(gap["plan"], "Google AI Ultra")
            self.assertEqual(gap["account"], "billlangston64@gmail.com")
            self.assertEqual(gap["window_days"], 30)

            w7 = gap["seven_day"]
            self.assertEqual(w7["sessions"], 2)
            self.assertEqual(w7["messages"], 2)
            self.assertEqual(w7["tokens"]["input"], 3000)
            self.assertEqual(w7["tokens"]["output"], 1500)
            self.assertEqual(w7["tokens"]["reasoning"], 200)
            self.assertEqual(w7["tokens"]["cache_read"], 15000)
            self.assertEqual(w7["tokens"]["cache_write"], 300)
            self.assertEqual(w7["tokens"]["total"], 20000)

            w30 = gap["monthly"]
            self.assertEqual(w30["sessions"], 3)
            self.assertEqual(w30["messages"], 3)
            self.assertEqual(w30["tokens"]["total"], 45000)
            self.assertEqual(w30["models"][0]["model"], "google-ai-plan/gemini-4-neon")
            self.assertEqual(w30["models"][0]["messages"], 2)
            self.assertEqual(w30["models"][0]["tokens"], 37000)

            report = {"opencode": {"deepseek": {"total_balance": 3.38, "currency": "USD"}, "zen": {"status": "n/a"}, "google_ai_plan": gap}}
            self.assertTrue(usage_mod._any_succeeded(report))
            summary = usage_mod.format_usage_summary(report)
            self.assertIn("Google AI Ultra (billlangston64@gmail.com)", summary)
            self.assertIn("7d 2 sess/2 msgs/20k tok", summary)
            self.assertIn("30d 3 sess/3 msgs/45k tok", summary)

            normalized, _ = pcapi._normalize_usage_report(report)
            oc = next(a for a in normalized if a["id"] == "opencode")
            self.assertEqual(oc["google_ai_plan"]["account"], "billlangston64@gmail.com")
            self.assertTrue(oc["google_ai_plan"]["connected"])
            self.assertEqual(oc["google_ai_plan"]["monthly"]["messages"], 3)

    def test_connected_with_zero_usage_still_surfaces_and_succeeds(self):
        with tempfile.TemporaryDirectory() as tmp:
            db = Path(tmp) / "opencode.db"
            now = datetime.datetime(2026, 12, 10, 12, 0, 0, tzinfo=datetime.timezone.utc)
            now_ms = int(now.timestamp() * 1000)
            cred_json = json.dumps({"type": "oauth", "refresh": "r-tok"})
            _create_opencode_db(
                db,
                credentials=[("cred_1", "google-ai-plan", "billlangston64@gmail.com", cred_json, None, None, 1, now_ms, now_ms)],
                messages=[],
            )
            gap = usage_mod.fetch_opencode_google_ai_plan_from_db(db, now=now)
            self.assertIsNotNone(gap)
            assert gap is not None
            self.assertTrue(gap["connected"])
            self.assertEqual(gap["monthly"]["messages"], 0)
            report = {"opencode": {"deepseek": {"error": "no key"}, "zen": {"status": "n/a"}, "google_ai_plan": gap}}
            self.assertTrue(usage_mod._any_succeeded(report))
            summary = usage_mod.format_usage_summary(report)
            self.assertIn("Google AI Ultra (billlangston64@gmail.com): connected · 0 msgs (30d pilot)", summary)


def _make_fake_jwt(payload: dict) -> str:
    import base64
    hdr = base64.urlsafe_b64encode(json.dumps({"alg": "none"}).encode()).decode().rstrip("=")
    body = base64.urlsafe_b64encode(json.dumps(payload).encode()).decode().rstrip("=")
    return f"{hdr}.{body}.sig"


class CodexUsageTests(unittest.TestCase):
    def test_discover_codex_instances_custom_home_and_cache(self):
        import t3client

        with tempfile.TemporaryDirectory() as tmp:
            tmp_p = Path(tmp)
            settings_p = tmp_p / "settings.json"
            providers_p = tmp_p / "providers" / "codex"
            caches_p = tmp_p / "caches"
            caches_p.mkdir(parents=True)
            default_home = tmp_p / "default-codex"
            default_home.mkdir()
            custom_home = tmp_p / "custom-codex-2"
            custom_home.mkdir()

            id_tok = _make_fake_jwt(
                {
                    "email": "codex1@example.com",
                    "https://api.openai.com/auth": {
                        "chatgpt_account_id": "acct-111",
                        "chatgpt_plan_type": "plus",
                    },
                }
            )
            auth_payload = {
                "auth_mode": "chatgpt",
                "tokens": {
                    "id_token": id_tok,
                    "access_token": "tok-secret-abc",
                    "refresh_token": "ref-secret-xyz",
                    "account_id": "acct-111",
                },
            }
            auth_file = default_home / "auth.json"
            auth_file.write_text(json.dumps(auth_payload), encoding="utf-8")
            orig_bytes = auth_file.read_bytes()

            # Second instance signed in via T3 cache only (no auth.json)
            (caches_p / "codex-2.json").write_text(
                json.dumps(
                    {
                        "displayName": "Codex Work",
                        "auth": {"status": "authenticated", "email": "work@example.com", "label": "ChatGPT Pro Subscription"},
                    }
                ),
                encoding="utf-8",
            )
            # Third instance unauthenticated
            (caches_p / "codex-3.json").write_text(
                json.dumps({"auth": {"status": "unauthenticated"}}),
                encoding="utf-8",
            )

            settings_p.write_text(
                json.dumps(
                    {
                        "providerInstances": {
                            "codex": {"driver": "codex", "usageAccess": "allowed"},
                            "codex-2": {
                                "driver": "codex",
                                "displayName": "Codex 2",
                                "environment": [{"name": "CODEX_HOME", "value": str(custom_home)}],
                            },
                            "codex-3": {
                                "driver": "codex",
                                "environment": [{"name": "CODEX_HOME", "value": str(tmp_p / "missing-home")}],
                            },
                            "codex-disabled": {"driver": "codex", "enabled": False},
                        }
                    }
                ),
                encoding="utf-8",
            )

            insts = t3client.list_t3_codex_instances(
                t3_settings_path=settings_p,
                t3_codex_providers_dir=providers_p,
                t3_caches_dir=caches_p,
                default_codex_home=default_home,
                include_paths=True,
            )
            self.assertEqual([i["id"] for i in insts], ["codex", "codex-2", "codex-3"])
            self.assertEqual(insts[0]["label"], "Codex")
            self.assertTrue(insts[0]["signed_in"])
            self.assertEqual(insts[0]["email"], "codex1@example.com")
            self.assertEqual(insts[0]["codex_home"], default_home)

            self.assertEqual(insts[1]["label"], "Codex 2")
            self.assertTrue(insts[1]["signed_in"])
            self.assertEqual(insts[1]["email"], "work@example.com")
            self.assertEqual(insts[1]["codex_home"], custom_home)

            self.assertFalse(insts[2]["signed_in"])
            # Read-only guarantee: auth.json untouched
            self.assertEqual(auth_file.read_bytes(), orig_bytes)

    def test_fetch_codex_usage_wham_api_cache_fallback_and_unauthenticated(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_p = Path(tmp)
            now = datetime.datetime(2026, 12, 12, 13, 0, 0, tzinfo=datetime.timezone.utc)
            home1 = tmp_p / "codex-1"
            home1.mkdir()
            id_tok = _make_fake_jwt(
                {
                    "email": "user@example.com",
                    "https://api.openai.com/auth": {
                        "chatgpt_account_id": "acct-999",
                        "chatgpt_plan_type": "plus",
                    },
                }
            )
            (home1 / "auth.json").write_text(
                json.dumps(
                    {
                        "auth_mode": "chatgpt",
                        "tokens": {
                            "id_token": id_tok,
                            "access_token": "tok-super-secret",
                            "account_id": "acct-999",
                        },
                    }
                ),
                encoding="utf-8",
            )
            cache1 = tmp_p / "codex.json"
            cache1.write_text(
                json.dumps(
                    {
                        "auth": {"status": "authenticated", "label": "ChatGPT Plus Subscription"},
                        "usageLimits": {
                            "checkedAt": "2026-12-12T12:55:00Z",
                            "windows": [
                                {
                                    "id": "primary",
                                    "kind": "session",
                                    "label": "Session",
                                    "usedPercent": 12,
                                    "windowDurationMins": 300,
                                    "resetsAt": "2026-12-12T17:00:00Z",
                                },
                                {
                                    "id": "secondary",
                                    "kind": "weekly",
                                    "label": "Weekly",
                                    "usedPercent": 25,
                                    "windowDurationMins": 10080,
                                    "resetsAt": "2026-12-19T12:00:00Z",
                                },
                            ],
                        },
                    }
                ),
                encoding="utf-8",
            )

            seen_headers = {}

            class FakeResp:
                def __init__(self, body_dict):
                    self._raw = json.dumps(body_dict).encode("utf-8")

                def read(self):
                    return self._raw

                def __enter__(self):
                    return self

                def __exit__(self, *args):
                    return False

            def fake_urlopen(req, timeout=15):
                seen_headers.update(dict(req.header_items()))
                return FakeResp(
                    {
                        "plan_type": "plus",
                        "rate_limit": {
                            "primary_window": {
                                "used_percent": 15,
                                "limit_window_seconds": 18000,
                                "reset_at": int((now + datetime.timedelta(hours=4)).timestamp()),
                            },
                            "secondary_window": {
                                "used_percent": 40,
                                "limit_window_seconds": 604800,
                                "reset_at": int((now + datetime.timedelta(days=5)).timestamp()),
                            },
                        },
                        "credits": {"has_credits": False, "unlimited": False, "balance": "0"},
                    }
                )

            inst = {
                "instance_id": "codex",
                "display_name": "Codex",
                "codex_home": home1,
                "auth_path": home1 / "auth.json",
                "cache_path": cache1,
            }
            res = usage_mod.fetch_t3_codex_instance_usage(inst, now=now, urlopen_fn=fake_urlopen)
            self.assertTrue(res["signed_in"])
            self.assertEqual(res["source"], "codex_api")
            self.assertEqual(res["account"], "user@example.com")
            self.assertEqual(res["plan"], "Plus")
            self.assertEqual(res["five_hour"]["remaining_pct"], 85.0)
            self.assertEqual(res["weekly"]["remaining_pct"], 60.0)
            self.assertEqual(seen_headers.get("Chatgpt-account-id"), "acct-999")

            # Fallback to T3 cache when wham API fails
            def fail_urlopen(req, timeout=15):
                raise RuntimeError("network down tok-super-secret")

            res_fb = usage_mod.fetch_t3_codex_instance_usage(inst, now=now, urlopen_fn=fail_urlopen)
            self.assertTrue(res_fb["signed_in"])
            self.assertEqual(res_fb["source"], "t3_cache")
            self.assertEqual(res_fb["five_hour"]["remaining_pct"], 88.0)
            self.assertEqual(res_fb["weekly"]["remaining_pct"], 75.0)

            # Error redacts token when cache has no windows
            empty_cache = tmp_p / "empty-cache.json"
            empty_cache.write_text(json.dumps({"auth": {"status": "authenticated"}, "usageLimits": {"windows": []}}), encoding="utf-8")
            res_err = usage_mod.fetch_t3_codex_instance_usage(
                {**inst, "cache_path": empty_cache},
                now=now,
                urlopen_fn=fail_urlopen,
            )
            self.assertIn("error", res_err)
            self.assertNotIn("tok-super-secret", res_err["error"])

            # Unauthenticated instance handled cleanly with no error
            unauth_res = usage_mod.fetch_t3_codex_instance_usage(
                {
                    "instance_id": "codex-unauth",
                    "display_name": "Codex Unauth",
                    "codex_home": tmp_p / "none",
                    "auth_path": tmp_p / "none" / "auth.json",
                    "cache_path": tmp_p / "none" / "cache.json",
                },
                now=now,
            )
            self.assertFalse(unauth_res["signed_in"])
            self.assertEqual(unauth_res["status"], "not signed in")
            self.assertNotIn("error", unauth_res)

            # API-key auth mode handled cleanly
            api_home = tmp_p / "api-codex"
            api_home.mkdir()
            (api_home / "auth.json").write_text(json.dumps({"OPENAI_API_KEY": "sk-test-123"}), encoding="utf-8")
            api_res = usage_mod.fetch_t3_codex_instance_usage(
                {
                    "instance_id": "codex-api",
                    "display_name": "Codex API",
                    "codex_home": api_home,
                    "auth_path": api_home / "auth.json",
                    "cache_path": tmp_p / "missing-cache.json",
                },
                now=now,
            )
            self.assertTrue(api_res["signed_in"])
            self.assertEqual(api_res["status"], "API key auth")
            self.assertEqual(api_res["plan"], "API")

            # Aggregation, summary formatting, and pcapi normalization
            report = {"codex": res, "codex_accounts": [res, unauth_res]}
            self.assertTrue(usage_mod._any_succeeded(report))
            summary = usage_mod.format_usage_summary(report)
            self.assertIn("Codex:", summary)
            self.assertIn("Codex (user@example.com): 5h 85%", summary)
            self.assertIn("Codex Unauth: not signed in", summary)

            normalized, emails = pcapi._normalize_usage_report(report)
            codex_norm = [a for a in normalized if a["harness"] == "codex"]
            self.assertEqual(len(codex_norm), 2)
            self.assertEqual(emails.get("codex"), "user@example.com")
            self.assertEqual(codex_norm[0]["five_hour"]["remaining_pct"], 85.0)
            self.assertEqual(codex_norm[0]["codex"]["plan"], "Plus")
            self.assertFalse(codex_norm[1]["signed_in"])


if __name__ == "__main__":
    unittest.main()
