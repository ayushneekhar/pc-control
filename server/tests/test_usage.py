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


if __name__ == "__main__":
    unittest.main()
