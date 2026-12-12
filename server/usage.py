"""AI quota & usage collector (Antigravity official CLI probe, Claude Code, Kiro, Codex, OpenCode / DeepSeek).

Consolidates `ai-usage` into an importable stdlib module for `pc-api` and the thin
`~/remote-pc/bin/ai-usage` CLI wrapper. Uses the official DeepMind Antigravity CLI probe
(`antigravity usage --json`), direct Anthropic OAuth usage API, Kiro CodeWhisperer
`GetUsageLimits` API, OpenAI Codex ChatGPT wham usage API / T3 cache, and DeepSeek/OpenCode
APIs — zero tmux screen scraping — and shares T3 Antigravity, Kiro, and Codex instance
discovery from `t3client.py`.
"""

from __future__ import annotations

import argparse
import concurrent.futures
import datetime
import email.utils
import json
import math
import os
import platform
import re
import shutil
import sqlite3
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from pathlib import Path
from typing import Any

from t3client import (
    DEFAULT_CODEX_HOME,
    T3_CACHES_DIR,
    T3_CODEX_PROVIDERS_DIR,
    T3_KIRO_PROVIDERS_DIR,
    T3_PROVIDERS_DIR,
    T3_SETTINGS_FILE,
    _format_codex_plan,
    list_t3_antigravity_instances,
    list_t3_codex_instances,
    list_t3_kiro_instances,
    read_codex_auth_info,
    read_t3_codex_cache,
)

ANSI_RE = re.compile(r"\x1b\[[0-?]*[ -/]*[@-~]|\x1b\][^\x07\x1b]*(?:\x07|\x1b\\)")
MODELS_RE = re.compile(r"^Models within this group:\s*(.+)$", re.IGNORECASE)
DURATION_PART_RE = re.compile(r"(\d+)\s*([dhms])", re.IGNORECASE)

AGY_SECTION_HEADERS: dict[str, tuple[str, str]] = {
    "GEMINI MODELS": ("gemini", "Gemini"),
    "CLAUDE AND GPT MODELS": ("claude_gpt", "Claude/GPT"),
    "GEMINI 4 ARGON": ("argon", "Argon"),
}
AGY_SECTION_ORDER = ("gemini", "claude_gpt", "argon")
AGY_CANONICAL_GROUP_NAMES: dict[str, str] = {
    "gemini": "Gemini Models",
    "claude_gpt": "Claude and GPT models",
    "argon": "Gemini 4 Argon",
}

DEFAULT_ANTHROPIC_USAGE_URL = "https://api.anthropic.com/api/oauth/usage"
DEFAULT_ANTHROPIC_TOKEN_URL = "https://platform.claude.com/v1/oauth/token"
DEFAULT_ANTHROPIC_CLIENT_ID = "9d1c250a-e61b-44d9-88ed-5944d1962f5e"
DEFAULT_CLAUDE_RETRY_AFTER_S = 300
MAX_CLAUDE_RETRY_AFTER_S = 7200

T3_TOOLS_DIR = os.environ.get(
    "PCAPI_T3_TOOLS_DIR",
    os.path.join(os.path.expanduser("~"), ".t3", "tools"),
)
DEFAULT_AGY_PROBE_TIMEOUT_S = 20.0
AGY_REMOVED_ENV_KEYS = frozenset({
    "GEMINI_API_KEY",
    "GOOGLE_API_KEY",
    "GOOGLE_APPLICATION_CREDENTIALS",
    "GOOGLE_CLOUD_PROJECT",
    "GOOGLE_CLOUD_LOCATION",
    "GOOGLE_CLOUD_QUOTA_PROJECT",
    "GOOGLE_GENAI_USE_VERTEXAI",
    "GCLOUD_PROJECT",
    "CLOUDSDK_CORE_PROJECT",
    "AGY_ACP_CCPA_PROJECT",
    "AGY_ACP_ENABLE_OAUTH",
    "GEMINI_HOME",
    "AGY_ACP_FORCE_FILE_STORAGE",
    "AGY_CLI_DISABLE_AUTO_UPDATE",
    "BROWSER",
    "PYTHONUNBUFFERED",
    "ELECTRON_RUN_AS_NODE",
    "CHROME_CRASHPAD_PIPE_NAME",
})
DEFAULT_DEEPSEEK_BALANCE_URL = "https://api.deepseek.com/user/balance"
DEFAULT_KIRO_REGION = "us-east-1"
DEFAULT_KIRO_USAGE_URL_TEMPLATE = "https://management.{region}.kiro.dev/"
DEFAULT_KIRO_API_TIMEOUT_S = 15.0
DEFAULT_CODEX_USAGE_URL = "https://chatgpt.com/backend-api/wham/usage"
DEFAULT_CODEX_API_TIMEOUT_S = 15.0


def strip_ansi(text: str) -> str:
    return ANSI_RE.sub("", text or "")


def redact(text: str, *secrets_list: str) -> str:
    out = text or ""
    for sec in secrets_list:
        if sec:
            out = out.replace(sec, "<REDACTED>")
    return out


def _fmt_pct(pct: float) -> str:
    return f"{pct:.2f}".rstrip("0").rstrip(".") + "%"


def _parse_iso_utc(ts: str | None) -> datetime.datetime | None:
    if not ts or not isinstance(ts, str):
        return None
    try:
        iso = ts.strip()
        if iso.endswith("Z"):
            iso = iso[:-1] + "+00:00"
        iso = re.sub(r"(\.\d{6})\d+", r"\1", iso)
        dt = datetime.datetime.fromisoformat(iso)
        if dt.tzinfo is None:
            dt = dt.replace(tzinfo=datetime.timezone.utc)
        return dt.astimezone(datetime.timezone.utc)
    except ValueError:
        return None


def format_duration_until(
    resets_at: str | None,
    now: datetime.datetime | None = None,
) -> str | None:
    target = _parse_iso_utc(resets_at)
    if target is None:
        return None
    ref = now or datetime.datetime.now(datetime.timezone.utc)
    if ref.tzinfo is None:
        ref = ref.replace(tzinfo=datetime.timezone.utc)
    delta_secs = int((target - ref).total_seconds())
    if delta_secs <= 0:
        return "now"
    total_mins = (delta_secs + 59) // 60
    hours, mins = divmod(total_mins, 60)
    if hours >= 1:
        return f"{hours}h {mins}m" if mins else f"{hours}h"
    return f"{mins}m"


def _write_json_atomic(path: Path, data: dict[str, Any], mode: int = 0o600) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.parent / f".{path.name}.{os.getpid()}.{uuid.uuid4().hex[:8]}.tmp"
    try:
        tmp.write_text(json.dumps(data, indent=2) + "\n", encoding="utf-8")
        try:
            os.chmod(tmp, mode)
        except OSError:
            pass
        os.replace(tmp, path)
    except Exception:
        try:
            tmp.unlink(missing_ok=True)
        except OSError:
            pass
        raise


def _limit_has_data(limit: dict[str, Any] | None) -> bool:
    return isinstance(limit, dict) and (
        limit.get("remaining_pct") is not None or limit.get("used_pct") is not None
    )


# ---------------------------------------------------------------------------
# 1. Antigravity / Google AI Pro (official DeepMind CLI probe: `antigravity usage --json`)
# ---------------------------------------------------------------------------


def _agy_platform_target() -> tuple[str, str]:
    sys_name = sys.platform
    if sys_name.startswith("linux"):
        plat = "linux"
    elif sys_name == "darwin":
        plat = "darwin"
    elif sys_name in ("win32", "cygwin"):
        plat = "win32"
    else:
        plat = sys_name
    machine = platform.machine().lower()
    if machine in ("x86_64", "amd64"):
        arch = "x64"
    elif machine in ("aarch64", "arm64"):
        arch = "arm64"
    else:
        arch = machine or "x64"
    exe = "agy.exe" if plat == "win32" else "antigravity"
    return f"{plat}-{arch}", exe


def resolve_antigravity_bin(
    antigravity_bin: str | Path | None = None,
    t3_tools_dir: str | Path | None = None,
) -> str | None:
    """Locate the managed Antigravity CLI executable (`antigravity usage --json`)."""
    explicit = antigravity_bin if antigravity_bin is not None else os.environ.get("AI_USAGE_ANTIGRAVITY_BIN")
    if explicit:
        p = Path(os.path.expanduser(str(explicit)))
        if p.is_file() and os.access(p, os.X_OK):
            return str(p)
        found = shutil.which(str(explicit))
        if found:
            return found

    tools_root = Path(
        os.path.expanduser(
            str(
                t3_tools_dir
                if t3_tools_dir is not None
                else os.environ.get("AI_USAGE_T3_TOOLS_DIR", T3_TOOLS_DIR)
            )
        )
    )
    target, exe_name = _agy_platform_target()
    managed_dir = tools_root / "antigravity-acp" / target
    versions_dir = managed_dir / "versions"

    active_file = managed_dir / "active.json"
    if active_file.is_file():
        try:
            active_data = json.loads(active_file.read_text(encoding="utf-8"))
            release_id = str(active_data.get("releaseId") or "").strip() if isinstance(active_data, dict) else ""
            if release_id:
                cand = versions_dir / release_id / exe_name
                if cand.is_file() and os.access(cand, os.X_OK):
                    return str(cand)
        except Exception:
            pass

    if versions_dir.is_dir():
        candidates: list[tuple[float, Path]] = []
        try:
            for entry in versions_dir.iterdir():
                if not entry.is_dir():
                    continue
                cand = entry / exe_name
                if cand.is_file() and os.access(cand, os.X_OK):
                    try:
                        mtime = cand.stat().st_mtime
                    except OSError:
                        mtime = 0.0
                    candidates.append((mtime, cand))
        except OSError:
            pass
        if candidates:
            candidates.sort(key=lambda item: item[0], reverse=True)
            return str(candidates[0][1])

    for cmd in ("antigravity", "agy"):
        found = shutil.which(cmd)
        if found:
            return found
    return None


def _resolve_ca_bundle(base_env: dict[str, str] | None = None) -> str | None:
    if not sys.platform.startswith("linux"):
        return None
    env = base_env if base_env is not None else os.environ
    for candidate in (
        env.get("NIX_SSL_CERT_FILE"),
        "/etc/ssl/certs/ca-bundle.crt",
        "/etc/ssl/certs/ca-certificates.crt",
        "/etc/pki/tls/certs/ca-bundle.crt",
        "/etc/ssl/cert.pem",
    ):
        if candidate and os.path.isabs(candidate) and os.path.exists(candidate):
            return candidate
    return None


def _build_agy_usage_env(
    usage_home: str | Path,
    base_env: dict[str, str] | None = None,
) -> dict[str, str]:
    """Build sanitized isolated HOME environment matching T3 Code's official Antigravity probe."""
    src_env = dict(base_env) if base_env is not None else dict(os.environ)
    env = {k: v for k, v in src_env.items() if k.upper() not in AGY_REMOVED_ENV_KEYS}
    if "SSL_CERT_FILE" not in src_env and "SSL_CERT_DIR" not in src_env:
        ca_bundle = _resolve_ca_bundle(src_env)
        if ca_bundle:
            env["SSL_CERT_FILE"] = ca_bundle
    home_str = str(usage_home)
    env["HOME"] = home_str
    env["USERPROFILE"] = home_str
    env["SSH_CONNECTION"] = src_env.get("SSH_CONNECTION") or "127.0.0.1 0 127.0.0.1 0"
    env["AGY_ACP_FORCE_FILE_STORAGE"] = "1"
    env["AGY_CLI_DISABLE_AUTO_UPDATE"] = "true"
    return env


def _classify_agy_group(display_name: str) -> tuple[str, str] | None:
    upper = display_name.strip().upper()
    if upper in AGY_SECTION_HEADERS:
        return AGY_SECTION_HEADERS[upper]
    if "ARGON" in upper:
        return ("argon", "Argon")
    if "GEMINI" in upper:
        return ("gemini", "Gemini")
    if "CLAUDE" in upper or "GPT" in upper:
        return ("claude_gpt", "Claude/GPT")
    return None


def _parse_agy_bucket(
    *,
    limit_key: str,
    frac: Any,
    reset_time: Any,
    description: Any,
    now: datetime.datetime | None = None,
) -> dict[str, Any] | None:
    if frac is None or isinstance(frac, bool):
        return None
    try:
        frac_f = float(frac)
    except (TypeError, ValueError):
        return None
    if not math.isfinite(frac_f):
        return None

    rem = round(max(0.0, min(100.0, frac_f * 100.0)), 2)
    used = round(max(0.0, 100.0 - rem), 2)

    resets_at: str | None = None
    reset_dt: datetime.datetime | None = None
    if isinstance(reset_time, str) and reset_time.strip():
        cand = reset_time.strip()
        parsed_dt = _parse_iso_utc(cand)
        # Official CLI returns epoch 0 ("1970-01-01T00:00:00Z") when a bucket has no active reset.
        if parsed_dt is not None and parsed_dt.timestamp() > 0:
            resets_at = cand
            reset_dt = parsed_dt

    refreshes_in = format_duration_until(resets_at, now=now) if resets_at else None
    desc_str = str(description or "").strip()

    is_rolling_full = False
    if rem >= 100.0:
        if not resets_at or not desc_str:
            is_rolling_full = True
        elif reset_dt is not None:
            ref_now = now or datetime.datetime.now(datetime.timezone.utc)
            if ref_now.tzinfo is None:
                ref_now = ref_now.replace(tzinfo=datetime.timezone.utc)
            expected_window_s = 5 * 3600 if limit_key == "five_hour" else 7 * 86400
            if abs((reset_dt - ref_now).total_seconds() - expected_window_s) <= 60:
                is_rolling_full = True

    if is_rolling_full:
        status = "Quota available"
        ref_out = None
        resets_at_out = None
    else:
        status = f"Refreshes in {refreshes_in}" if refreshes_in else (desc_str or "Quota available")
        ref_out = refreshes_in
        resets_at_out = resets_at

    return {
        "remaining_pct": rem,
        "used_pct": used,
        "status": status,
        "refreshes_in": ref_out,
        "resets_at": resets_at_out,
    }


def parse_agy_usage_cli_output(
    data: dict[str, Any] | str,
    now: datetime.datetime | None = None,
) -> dict[str, Any]:
    """Parse official `antigravity usage --json` probe output."""
    if isinstance(data, str):
        try:
            data = json.loads(data.strip())
        except ValueError as exc:
            raise ValueError(f"invalid Antigravity usage JSON: {exc}") from None
    if not isinstance(data, dict):
        raise ValueError("unexpected Antigravity usage response shape")
    status = str(data.get("status") or "").strip().upper()
    if status != "SUCCESS":
        raise ValueError(f"Antigravity usage probe status={status or 'unknown'}")
    cmd = data.get("command")
    if not isinstance(cmd, dict) or cmd.get("name") != "usage":
        raise ValueError("unexpected Antigravity usage command payload")
    cmd_data = cmd.get("data")
    groups = cmd_data.get("groups") if isinstance(cmd_data, dict) else None
    if not isinstance(groups, list):
        raise ValueError("no command.data.groups in Antigravity usage output")

    sections: dict[str, dict[str, Any]] = {}
    for group in groups:
        if not isinstance(group, dict):
            continue
        display_name = str(group.get("name") or "").strip()
        classified = _classify_agy_group(display_name)
        if classified is None:
            if not display_name:
                continue
            slug = re.sub(r"[^a-z0-9]+", "_", display_name.lower()).strip("_") or "other"
            classified = (slug, display_name)
        key, label = classified
        models: list[str] = []
        desc = str(group.get("description") or "").strip()
        m_models = MODELS_RE.match(desc)
        if m_models:
            models = [part.strip() for part in m_models.group(1).split(",") if part.strip()]

        sec = sections.setdefault(
            key,
            {
                "name": display_name or AGY_CANONICAL_GROUP_NAMES.get(key, label),
                "title": (display_name or label).upper(),
                "label": label,
                "models": models,
                "weekly": None,
                "five_hour": None,
            },
        )
        if models and not sec["models"]:
            sec["models"] = models

        buckets = group.get("buckets")
        if not isinstance(buckets, list):
            continue
        for bucket in buckets:
            if not isinstance(bucket, dict):
                continue
            win = str(bucket.get("window") or "").strip().lower()
            if win == "weekly":
                limit_key = "weekly"
            elif win == "5h":
                limit_key = "five_hour"
            else:
                win_hint = " ".join(str(bucket.get(k) or "") for k in ("id", "name", "window")).lower()
                if "weekly" in win_hint:
                    limit_key = "weekly"
                elif "5h" in win_hint or "five hour" in win_hint or "5-hour" in win_hint:
                    limit_key = "five_hour"
                else:
                    continue

            parsed_bucket = _parse_agy_bucket(
                limit_key=limit_key,
                frac=bucket.get("remaining_fraction"),
                reset_time=bucket.get("reset_time"),
                description=bucket.get("description"),
                now=now,
            )
            if parsed_bucket is not None:
                sec[limit_key] = parsed_bucket

    if not sections:
        raise ValueError("no recognized quota groups in Antigravity usage output")

    return {"source": "cli_probe", "account": None, "sections": sections}


def parse_agy_quota_status(
    data: dict[str, Any],
    now: datetime.datetime | None = None,
) -> dict[str, Any]:
    """Parse legacy retrieveUserQuotaSummary / fetchQuotaStatus JSON (kept for compatibility)."""
    if not isinstance(data, dict):
        raise ValueError("unexpected Antigravity quota response shape")
    if isinstance(data.get("command"), dict) and data.get("command", {}).get("name") == "usage":
        return parse_agy_usage_cli_output(data, now=now)
    summary = data.get("quotaSummary")
    groups = summary.get("groups") if isinstance(summary, dict) else data.get("groups")
    if not isinstance(groups, list):
        raise ValueError("no quotaSummary.groups in Antigravity response")

    sections: dict[str, dict[str, Any]] = {}
    for group in groups:
        if not isinstance(group, dict):
            continue
        display_name = str(group.get("displayName") or "").strip()
        classified = _classify_agy_group(display_name)
        if classified is None:
            continue
        key, label = classified
        models: list[str] = []
        desc = str(group.get("description") or "").strip()
        m_models = MODELS_RE.match(desc)
        if m_models:
            models = [part.strip() for part in m_models.group(1).split(",") if part.strip()]

        sec = sections.setdefault(
            key,
            {
                "name": display_name or AGY_CANONICAL_GROUP_NAMES.get(key, label),
                "title": display_name.upper(),
                "label": label,
                "models": models,
                "weekly": None,
                "five_hour": None,
            },
        )
        if models and not sec["models"]:
            sec["models"] = models

        buckets = group.get("buckets")
        if not isinstance(buckets, list):
            continue
        for bucket in buckets:
            if not isinstance(bucket, dict):
                continue
            win_hint = " ".join(
                str(bucket.get(k) or "")
                for k in ("refreshWindowLabel", "window", "bucketId", "displayName")
            ).lower()
            if "weekly" in win_hint:
                limit_key = "weekly"
            elif "5h" in win_hint or "five hour" in win_hint or "5-hour" in win_hint:
                limit_key = "five_hour"
            else:
                continue

            parsed_bucket = _parse_agy_bucket(
                limit_key=limit_key,
                frac=bucket.get("remainingFraction"),
                reset_time=bucket.get("resetTime"),
                description=bucket.get("description"),
                now=now,
            )
            if parsed_bucket is not None:
                sec[limit_key] = parsed_bucket

    if not sections:
        raise ValueError("no recognized quota groups in Antigravity response")

    return {"source": "api", "account": None, "sections": sections}


class _AgyNotSignedInError(RuntimeError):
    """Raised when the official Antigravity CLI probe reports the account is not signed in."""


def _read_agy_token_email(token_path: Path) -> str | None:
    try:
        raw = json.loads(token_path.read_text(encoding="utf-8"))
        if isinstance(raw, dict):
            email = raw.get("id_token_email")
            if isinstance(email, str) and email.strip():
                return email.strip()
    except Exception:
        pass
    return None


def _fetch_agy_cli_probe(
    token_path: Path,
    *,
    antigravity_bin: str | None = None,
    t3_tools_dir: str | Path | None = None,
    timeout: float = DEFAULT_AGY_PROBE_TIMEOUT_S,
    now: datetime.datetime | None = None,
    run_fn: Any = None,
) -> dict[str, Any]:
    """Run the official `antigravity usage --json` probe in an isolated HOME without mutating T3 state."""
    if not token_path.is_file():
        raise FileNotFoundError(f"Antigravity token file not found: {token_path}")

    resolved_bin = resolve_antigravity_bin(antigravity_bin, t3_tools_dir=t3_tools_dir)
    if not resolved_bin:
        raise RuntimeError("Antigravity CLI binary not found (install Antigravity >= 1.5.22)")

    email_str = _read_agy_token_email(token_path)
    runner = run_fn or subprocess.run

    with tempfile.TemporaryDirectory(prefix="pc-agy-usage-") as usage_home:
        dst_token = Path(usage_home) / ".gemini" / "antigravity-cli" / "antigravity-oauth-token"
        dst_token.parent.mkdir(parents=True, mode=0o700, exist_ok=True)
        shutil.copyfile(token_path, dst_token)
        try:
            os.chmod(dst_token, 0o600)
        except OSError:
            pass

        env = _build_agy_usage_env(usage_home)
        try:
            res = runner(
                [resolved_bin, "usage", "--json"],
                cwd=usage_home,
                env=env,
                stdin=subprocess.DEVNULL,
                capture_output=True,
                text=True,
                timeout=timeout,
            )
        except FileNotFoundError:
            raise RuntimeError(f"Antigravity CLI binary not found: {resolved_bin}") from None
        except subprocess.TimeoutExpired:
            raise RuntimeError(f"Antigravity usage probe timed out after {timeout:.0f}s") from None
        except Exception as exc:
            raise RuntimeError(f"Antigravity usage probe failed: {exc}") from None

    stdout = (res.stdout or "").strip()
    stderr = (res.stderr or "").strip()
    if res.returncode != 0:
        if re.search(r"please sign in", stderr, re.IGNORECASE):
            raise _AgyNotSignedInError("Sign in with Google to see Antigravity limits")
        if 'unexpected argument "usage"' in stderr:
            raise RuntimeError("Antigravity CLI too old (requires >= 1.5.22 for 'usage')")
        detail = stderr or stdout or f"exit {res.returncode}"
        raise RuntimeError(f"Antigravity usage probe failed: {detail[:200]}")

    if not stdout:
        raise RuntimeError("Antigravity usage probe returned empty output")

    parsed = parse_agy_usage_cli_output(stdout, now=now)
    if email_str:
        parsed["account"] = email_str
    return parsed


def discover_t3_antigravity_instances(
    t3_settings_path: Path | str,
    t3_providers_dir: Path | str,
) -> list[dict[str, Any]]:
    """Shared T3 Antigravity instance discovery backed by `t3client.list_t3_antigravity_instances`."""
    return list_t3_antigravity_instances(
        t3_settings_path=t3_settings_path,
        t3_providers_dir=t3_providers_dir,
        include_paths=True,
    )


def fetch_t3_antigravity_instance_usage(
    instance: dict[str, Any],
    *,
    timeout: float = DEFAULT_AGY_PROBE_TIMEOUT_S,
    antigravity_bin: str | None = None,
    t3_tools_dir: str | Path | None = None,
    now: datetime.datetime | None = None,
    run_fn: Any = None,
) -> dict[str, Any]:
    """Fetch usage for one T3 Antigravity instance via the official `antigravity usage --json` probe."""
    instance_id = str(instance.get("instance_id") or instance.get("id") or "antigravity")
    display_name = str(instance.get("display_name") or instance.get("label") or instance_id)
    token_path = Path(instance["token_path"])

    signed_in = False
    try:
        signed_in = token_path.is_file() and token_path.stat().st_size > 0
    except OSError:
        signed_in = False

    if not signed_in:
        return {
            "instance_id": instance_id,
            "display_name": display_name,
            "signed_in": False,
            "status": "not signed in",
            "account": None,
            "sections": {},
        }

    email_str = _read_agy_token_email(token_path)
    try:
        parsed = _fetch_agy_cli_probe(
            token_path,
            antigravity_bin=antigravity_bin,
            t3_tools_dir=t3_tools_dir,
            timeout=min(float(timeout), DEFAULT_AGY_PROBE_TIMEOUT_S),
            now=now,
            run_fn=run_fn,
        )
        return {
            "instance_id": instance_id,
            "display_name": display_name,
            "signed_in": True,
            "source": parsed.get("source") or "cli_probe",
            "account": parsed.get("account") or email_str,
            "sections": parsed.get("sections") or {},
        }
    except _AgyNotSignedInError as exc:
        return {
            "instance_id": instance_id,
            "display_name": display_name,
            "signed_in": False,
            "source": "cli_probe",
            "status": str(exc),
            "account": email_str,
            "sections": {},
        }
    except Exception as exc:
        return {
            "instance_id": instance_id,
            "display_name": display_name,
            "signed_in": True,
            "source": "cli_probe",
            "account": email_str,
            "sections": {},
            "error": str(exc),
        }


# ---------------------------------------------------------------------------
# 2. Claude Code (direct OAuth usage API)
# ---------------------------------------------------------------------------


def parse_claude_oauth_usage(
    data: dict[str, Any],
    now: datetime.datetime | None = None,
) -> dict[str, Any]:
    """Parse GET https://api.anthropic.com/api/oauth/usage JSON."""
    if not isinstance(data, dict):
        raise ValueError("unexpected Anthropic usage response shape")

    def _extract_window(key: str) -> dict[str, Any] | None:
        raw = data.get(key)
        if not isinstance(raw, dict):
            return None
        util = raw.get("utilization")
        if util is None:
            return None
        used = round(float(util), 2)
        rem = round(max(0.0, 100.0 - used), 2)
        resets_at = raw.get("resets_at") if isinstance(raw.get("resets_at"), str) else None
        refreshes_in = format_duration_until(resets_at, now=now)
        return {
            "used_pct": used,
            "remaining_pct": rem,
            "resets_at": resets_at,
            "refreshes_in": refreshes_in,
        }

    five_hour = _extract_window("five_hour")
    weekly = _extract_window("seven_day")
    if five_hour is None and weekly is None:
        raise ValueError("no five_hour or seven_day usage fields in Anthropic response")

    return {"source": "oauth", "five_hour": five_hour, "weekly": weekly}


class _ClaudeAuthRevokedError(RuntimeError):
    """Raised when Claude OAuth credentials are explicitly rejected/revoked."""


def _claude_has_credentials(creds_path: Path | None) -> bool:
    if creds_path is None or not creds_path.is_file():
        return False
    try:
        raw = json.loads(creds_path.read_text(encoding="utf-8"))
    except Exception:
        return False
    if not isinstance(raw, dict):
        return False
    oauth = raw.get("claudeAiOauth")
    if not isinstance(oauth, dict):
        return False
    return bool(
        str(oauth.get("accessToken") or "").strip()
        or str(oauth.get("refreshToken") or "").strip()
    )


def _load_claude_state(state_path: Path | None) -> dict[str, Any]:
    if state_path is None or not state_path.is_file():
        return {}
    try:
        raw = json.loads(state_path.read_text(encoding="utf-8"))
        return raw if isinstance(raw, dict) else {}
    except Exception:
        return {}


def _save_claude_state(state_path: Path | None, state: dict[str, Any]) -> None:
    if state_path is None:
        return
    try:
        _write_json_atomic(state_path, state, mode=0o600)
    except OSError:
        pass


def _parse_retry_after(
    header_val: str | None,
    *,
    now_ts: float | None = None,
    default: int = DEFAULT_CLAUDE_RETRY_AFTER_S,
    max_seconds: int = MAX_CLAUDE_RETRY_AFTER_S,
) -> int:
    if not header_val or not isinstance(header_val, str):
        return default
    val = header_val.strip()
    if not val:
        return default
    try:
        secs = int(math.ceil(float(val)))
        if secs <= 0:
            return default
        return max(1, min(secs, max_seconds))
    except ValueError:
        pass
    try:
        dt = email.utils.parsedate_to_datetime(val)
        if dt is not None:
            if dt.tzinfo is None:
                dt = dt.replace(tzinfo=datetime.timezone.utc)
            ref = now_ts if now_ts is not None else time.time()
            secs = int(math.ceil(dt.timestamp() - ref))
            if secs <= 0:
                return default
            return max(1, min(secs, max_seconds))
    except Exception:
        pass
    return default


def _format_retry_duration(seconds: int | float) -> str:
    secs = max(1, int(math.ceil(seconds)))
    if secs < 60:
        return f"{secs}s"
    total_mins = (secs + 59) // 60
    hours, mins = divmod(total_mins, 60)
    if hours >= 1:
        return f"{hours}h {mins}m" if mins else f"{hours}h"
    return f"{mins}m"


def _extract_usable_last_ok(
    last_ok: Any,
    now_dt: datetime.datetime,
) -> tuple[dict[str, Any] | None, dict[str, Any] | None]:
    if not isinstance(last_ok, dict):
        return None, None

    def _clean_window(key: str) -> dict[str, Any] | None:
        win = last_ok.get(key)
        if not isinstance(win, dict) or not _limit_has_data(win):
            return None
        resets_at = win.get("resets_at") if isinstance(win.get("resets_at"), str) else None
        if resets_at:
            reset_dt = _parse_iso_utc(resets_at)
            if reset_dt is not None and reset_dt <= now_dt:
                return None
        out = dict(win)
        if resets_at:
            out["refreshes_in"] = format_duration_until(resets_at, now=now_dt)
        return out

    return _clean_window("five_hour"), _clean_window("weekly")


def _build_claude_rate_limited_result(
    *,
    remaining_s: int,
    last_ok: Any,
    now_dt: datetime.datetime,
) -> dict[str, Any]:
    remaining = max(1, int(math.ceil(remaining_s)))
    retry_str = _format_retry_duration(remaining)
    five_hour, weekly = _extract_usable_last_ok(last_ok, now_dt)
    if five_hour is not None or weekly is not None:
        return {
            "source": "oauth",
            "signed_in": True,
            "stale": True,
            "rate_limited": True,
            "retry_after_s": remaining,
            "status": f"Rate limited (retry in {retry_str})",
            "five_hour": five_hour,
            "weekly": weekly,
        }
    return {
        "source": "oauth",
        "signed_in": True,
        "rate_limited": True,
        "retry_after_s": remaining,
        "status": f"Rate limited (retry in {retry_str})",
        "error": f"Anthropic HTTP 429 (retry in {retry_str})",
        "five_hour": None,
        "weekly": None,
    }


def _refresh_claude_oauth_token(
    creds_path: Path,
    raw_creds: dict[str, Any],
    *,
    token_url: str = DEFAULT_ANTHROPIC_TOKEN_URL,
    client_id: str = DEFAULT_ANTHROPIC_CLIENT_ID,
    timeout: float = 10.0,
) -> str:
    """Refresh Claude OAuth accessToken using refreshToken and persist atomically (chmod 600)."""
    oauth = raw_creds.get("claudeAiOauth")
    if not isinstance(oauth, dict):
        raise RuntimeError("claudeAiOauth missing in credentials")
    refresh_token = str(oauth.get("refreshToken") or "").strip()
    if not refresh_token:
        raise RuntimeError("claudeAiOauth.refreshToken missing in credentials")

    payload: dict[str, Any] = {
        "grant_type": "refresh_token",
        "refresh_token": refresh_token,
        "client_id": client_id,
    }
    scopes = oauth.get("scopes")
    if isinstance(scopes, list):
        scope_str = " ".join(str(s).strip() for s in scopes if str(s).strip())
        if scope_str:
            payload["scope"] = scope_str

    req = urllib.request.Request(
        token_url,
        data=json.dumps(payload).encode("utf-8"),
        headers={
            "Content-Type": "application/json",
            "Accept": "application/json",
            "User-Agent": "claude-code/2.0",
        },
        method="POST",
    )
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            data = json.loads(resp.read().decode("utf-8", errors="replace"))
    except urllib.error.HTTPError as exc:
        err_body = exc.read().decode("utf-8", errors="replace")[:200]
        msg = redact(f"Anthropic token refresh HTTP {exc.code}: {err_body}", refresh_token)
        low_body = err_body.lower()
        if exc.code in (400, 401) and ("invalid_grant" in low_body or "revoked" in low_body):
            raise _ClaudeAuthRevokedError(msg) from None
        raise RuntimeError(msg) from None
    except Exception as exc:
        raise RuntimeError(redact(f"Anthropic token refresh failed: {exc}", refresh_token)) from None

    if not isinstance(data, dict):
        raise RuntimeError("unexpected Anthropic token refresh response")
    new_access = str(data.get("access_token") or "").strip()
    if not new_access:
        raise RuntimeError("Anthropic token refresh returned no access_token")

    new_refresh = str(data.get("refresh_token") or "").strip() or refresh_token
    now_ms = int(time.time() * 1000)
    expires_in = data.get("expires_in")
    updated_oauth = dict(oauth)
    updated_oauth["accessToken"] = new_access
    updated_oauth["refreshToken"] = new_refresh
    if isinstance(expires_in, (int, float)) and expires_in > 0:
        updated_oauth["expiresAt"] = now_ms + int(expires_in * 1000)
    refresh_expires_in = data.get("refresh_token_expires_in")
    if isinstance(refresh_expires_in, (int, float)) and refresh_expires_in > 0:
        updated_oauth["refreshTokenExpiresAt"] = now_ms + int(refresh_expires_in * 1000)

    updated_creds = dict(raw_creds)
    updated_creds["claudeAiOauth"] = updated_oauth
    _write_json_atomic(creds_path, updated_creds, mode=0o600)
    return new_access


def _fetch_claude_oauth(
    creds_path: Path,
    usage_url: str,
    *,
    token_url: str = DEFAULT_ANTHROPIC_TOKEN_URL,
    client_id: str = DEFAULT_ANTHROPIC_CLIENT_ID,
    timeout: float = 10.0,
    now_ms: int | None = None,
    state_path: Path | None = None,
) -> dict[str, Any]:
    not_signed_in = {
        "source": "oauth",
        "signed_in": False,
        "status": "Run `claude auth login`",
        "five_hour": None,
        "weekly": None,
    }
    if not creds_path.is_file():
        return not_signed_in
    try:
        raw_creds = json.loads(creds_path.read_text(encoding="utf-8"))
    except Exception:
        return not_signed_in
    if not isinstance(raw_creds, dict):
        return not_signed_in
    oauth = raw_creds.get("claudeAiOauth")
    if not isinstance(oauth, dict):
        return not_signed_in

    token = str(oauth.get("accessToken") or "").strip()
    refresh_token = str(oauth.get("refreshToken") or "").strip()
    if not token and not refresh_token:
        return not_signed_in

    ref_ms = now_ms if now_ms is not None else int(time.time() * 1000)
    now_ts = ref_ms / 1000.0
    now_dt = datetime.datetime.fromtimestamp(now_ts, tz=datetime.timezone.utc)

    state = _load_claude_state(state_path)
    cooldown_until = state.get("cooldown_until")
    if isinstance(cooldown_until, (int, float)) and now_ts < cooldown_until:
        return _build_claude_rate_limited_result(
            remaining_s=int(math.ceil(cooldown_until - now_ts)),
            last_ok=state.get("last_ok"),
            now_dt=now_dt,
        )

    expires_at = oauth.get("expiresAt")
    is_expired = isinstance(expires_at, (int, float)) and expires_at <= ref_ms + 60_000
    refreshed = False

    if (not token or is_expired) and refresh_token:
        token = _refresh_claude_oauth_token(
            creds_path,
            raw_creds,
            token_url=token_url,
            client_id=client_id,
            timeout=timeout,
        )
        refreshed = True

    if not token:
        return not_signed_in

    def _call_usage(bearer: str) -> str:
        req = urllib.request.Request(
            usage_url,
            headers={
                "Authorization": f"Bearer {bearer}",
                "anthropic-beta": "oauth-2025-04-20",
                "Accept": "application/json",
                "User-Agent": "claude-code/2.0",
            },
            method="GET",
        )
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return resp.read().decode("utf-8", errors="replace")

    def _handle_429(exc: urllib.error.HTTPError) -> dict[str, Any]:
        try:
            exc.read()
        except Exception:
            pass
        retry_hdr = exc.headers.get("Retry-After") if exc.headers is not None else None
        retry_after = _parse_retry_after(retry_hdr, now_ts=now_ts)
        state["cooldown_until"] = now_ts + retry_after
        _save_claude_state(state_path, state)
        return _build_claude_rate_limited_result(
            remaining_s=retry_after,
            last_ok=state.get("last_ok"),
            now_dt=now_dt,
        )

    try:
        body = _call_usage(token)
    except urllib.error.HTTPError as exc:
        if exc.code == 429:
            return _handle_429(exc)
        if exc.code == 401 and not refreshed and refresh_token:
            token = _refresh_claude_oauth_token(
                creds_path,
                raw_creds,
                token_url=token_url,
                client_id=client_id,
                timeout=timeout,
            )
            try:
                body = _call_usage(token)
            except urllib.error.HTTPError as exc2:
                if exc2.code == 429:
                    return _handle_429(exc2)
                err_body = exc2.read().decode("utf-8", errors="replace")[:200]
                msg = redact(f"Anthropic HTTP {exc2.code}: {err_body}", token, refresh_token)
                if exc2.code == 401:
                    raise _ClaudeAuthRevokedError(msg) from None
                raise RuntimeError(msg) from None
        else:
            err_body = exc.read().decode("utf-8", errors="replace")[:200]
            msg = redact(f"Anthropic HTTP {exc.code}: {err_body}", token, refresh_token)
            if exc.code == 401:
                raise _ClaudeAuthRevokedError(msg) from None
            raise RuntimeError(msg) from None
    except _ClaudeAuthRevokedError:
        raise
    except Exception as exc:
        raise RuntimeError(redact(f"Anthropic request failed: {exc}", token, refresh_token)) from None

    data = json.loads(body)
    parsed = parse_claude_oauth_usage(data, now=now_dt)
    parsed["signed_in"] = True
    state["last_ok"] = {
        "five_hour": parsed.get("five_hour"),
        "weekly": parsed.get("weekly"),
        "fetched_at": int(now_ts),
    }
    state.pop("cooldown_until", None)
    _save_claude_state(state_path, state)
    return parsed


def _read_claude_account(claude_config_path: Path | None) -> str | None:
    if claude_config_path is None or not claude_config_path.is_file():
        return None
    try:
        raw = json.loads(claude_config_path.read_text(encoding="utf-8"))
        oa = raw.get("oauthAccount") if isinstance(raw, dict) else None
        email = oa.get("emailAddress") if isinstance(oa, dict) else None
        return str(email).strip() if isinstance(email, str) and email.strip() else None
    except Exception:
        return None


def fetch_claude_usage(
    *,
    creds_path: Path,
    usage_url: str = DEFAULT_ANTHROPIC_USAGE_URL,
    token_url: str = DEFAULT_ANTHROPIC_TOKEN_URL,
    client_id: str = DEFAULT_ANTHROPIC_CLIENT_ID,
    timeout: float = 10.0,
    claude_config_path: Path | None = None,
    state_path: Path | None = None,
    now_ms: int | None = None,
) -> dict[str, Any]:
    account = _read_claude_account(claude_config_path)
    res = _fetch_claude_oauth(
        creds_path,
        usage_url,
        token_url=token_url,
        client_id=client_id,
        timeout=min(timeout, 10.0),
        now_ms=now_ms,
        state_path=state_path,
    )
    if account:
        res["account"] = account
    return res


# ---------------------------------------------------------------------------
# 3. OpenCode (DeepSeek paid balance + OpenCode Zen / stats)
# ---------------------------------------------------------------------------


def parse_deepseek_balance(data: dict[str, Any]) -> dict[str, Any]:
    if not isinstance(data, dict):
        raise ValueError("unexpected DeepSeek balance response")
    infos = data.get("balance_infos")
    if not isinstance(infos, list) or not infos:
        return {
            "is_available": bool(data.get("is_available", False)),
            "currency": "USD",
            "total_balance": 0.0,
            "granted_balance": 0.0,
            "topped_up_balance": 0.0,
        }
    chosen = next(
        (b for b in infos if isinstance(b, dict) and str(b.get("currency", "")).upper() == "USD"),
        infos[0],
    )
    if not isinstance(chosen, dict):
        raise ValueError("invalid DeepSeek balance_infos entry")
    return {
        "is_available": bool(data.get("is_available", False)),
        "currency": str(chosen.get("currency") or "USD"),
        "total_balance": float(chosen.get("total_balance") or 0.0),
        "granted_balance": float(chosen.get("granted_balance") or 0.0),
        "topped_up_balance": float(chosen.get("topped_up_balance") or 0.0),
    }


def fetch_deepseek_balance(
    key_path: Path,
    balance_url: str = DEFAULT_DEEPSEEK_BALANCE_URL,
    timeout: float = 10.0,
) -> dict[str, Any]:
    if not key_path.is_file():
        raise FileNotFoundError(f"DeepSeek key not found: {key_path}")
    key = key_path.read_text(encoding="utf-8").strip()
    if not key:
        raise RuntimeError(f"DeepSeek key file is empty: {key_path}")
    req = urllib.request.Request(
        balance_url,
        headers={"Authorization": f"Bearer {key}", "Accept": "application/json"},
        method="GET",
    )
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            body = resp.read().decode("utf-8", errors="replace")
    except urllib.error.HTTPError as exc:
        err_body = exc.read().decode("utf-8", errors="replace")[:200]
        raise RuntimeError(redact(f"DeepSeek HTTP {exc.code}: {err_body}", key)) from None
    except Exception as exc:
        raise RuntimeError(redact(f"DeepSeek request failed: {exc}", key)) from None
    return parse_deepseek_balance(json.loads(body))


def parse_opencode_stats(text: str) -> dict[str, Any]:
    cleaned = strip_ansi(text)
    sessions: int | None = None
    messages: int | None = None
    days: int | None = None
    total_cost: str | None = None
    avg_cost_day: str | None = None
    models: list[dict[str, Any]] = []
    in_models = False
    cur_model: dict[str, Any] | None = None

    for raw_line in cleaned.splitlines():
        line = raw_line.strip()
        if not line or line.startswith(("┌", "├", "└")):
            continue
        inner = line[1:-1].strip() if (line.startswith("│") and line.endswith("│")) else line
        upper = inner.upper()
        if upper == "MODEL USAGE":
            in_models = True
            cur_model = None
            continue
        if upper in ("OVERVIEW", "COST & TOKENS", "TOOL USAGE"):
            in_models = False
            cur_model = None
            continue
        if not in_models:
            m_kv = re.match(r"^(Sessions|Messages|Days|Total Cost|Avg Cost/Day)\s+(.+)$", inner)
            if m_kv:
                k, v = m_kv.group(1), m_kv.group(2).strip()
                if k == "Sessions":
                    sessions = int(v.replace(",", ""))
                elif k == "Messages":
                    messages = int(v.replace(",", ""))
                elif k == "Days":
                    days = int(v.replace(",", ""))
                elif k == "Total Cost":
                    total_cost = v
                elif k == "Avg Cost/Day":
                    avg_cost_day = v
        else:
            m_sub = re.match(r"^(Messages|Cost)\s+(.+)$", inner)
            if m_sub and cur_model is not None:
                k, v = m_sub.group(1), m_sub.group(2).strip()
                if k == "Messages":
                    cur_model["messages"] = int(v.replace(",", ""))
                elif k == "Cost":
                    cur_model["cost"] = v
            elif "/" in inner and not inner.startswith(("Input", "Output", "Cache")):
                cur_model = {"model": inner.strip(), "messages": 0, "cost": "$0.00"}
                models.append(cur_model)

    if sessions is None and messages is None and total_cost is None:
        return {"status": "n/a"}
    zen_models = [m for m in models if str(m.get("model", "")).startswith("opencode/")]
    return {
        "status": "ok",
        "days": days or 7,
        "sessions": sessions or 0,
        "messages": messages or 0,
        "total_cost": total_cost or "$0.00",
        "avg_cost_day": avg_cost_day,
        "zen_messages": sum(int(m.get("messages") or 0) for m in zen_models),
        "models": models,
    }


def parse_opencode_stats_json(data: dict[str, Any], days: int = 7) -> dict[str, Any]:
    if not isinstance(data, dict):
        return {"status": "n/a"}
    sessions = int(data.get("sessions") or 0)
    steps = int(data.get("steps") or data.get("prompts") or 0)
    total_cost_num = float(data.get("cost") or 0.0)
    total_cost = f"${total_cost_num:.2f}"
    avg_cost_day = f"${(total_cost_num / max(1, days)):.2f}"

    merged: dict[str, dict[str, Any]] = {}
    order: list[str] = []
    for entry in data.get("models") or []:
        if not isinstance(entry, dict):
            continue
        m_obj = entry.get("model")
        if isinstance(m_obj, dict):
            pid = str(m_obj.get("providerID") or "").strip()
            mid = str(m_obj.get("id") or "").strip()
            name = f"{pid}/{mid}" if pid and mid else (mid or pid)
        else:
            name = str(m_obj or "").strip()
        if not name:
            continue
        m_steps = int(entry.get("steps") or entry.get("messages") or 0)
        m_cost = float(entry.get("cost") or 0.0)
        if name not in merged:
            merged[name] = {"model": name, "messages": 0, "cost_num": 0.0}
            order.append(name)
        merged[name]["messages"] += m_steps
        merged[name]["cost_num"] += m_cost

    models = [
        {"model": merged[k]["model"], "messages": merged[k]["messages"], "cost": f"${merged[k]['cost_num']:.4f}"}
        for k in order
    ]
    zen_models = [m for m in models if str(m.get("model", "")).startswith("opencode/")]
    return {
        "status": "ok",
        "days": days,
        "sessions": sessions,
        "messages": steps,
        "total_cost": total_cost,
        "avg_cost_day": avg_cost_day,
        "zen_messages": sum(int(m.get("messages") or 0) for m in zen_models),
        "models": models,
    }


DEFAULT_OPENCODE_DB = Path.home() / ".local/share/opencode/opencode.db"
GOOGLE_AI_PLAN_PROVIDER_ID = "google-ai-plan"
GOOGLE_AI_PLAN_DISPLAY_NAME = "Google AI Ultra"


def _fmt_compact_tokens(tokens: int | float) -> str:
    n = max(0, int(tokens))
    if n >= 1_000_000:
        val = n / 1_000_000.0
        return f"{val:.0f}M" if abs(val - round(val)) < 0.05 else f"{val:.1f}M"
    if n >= 1_000:
        val = n / 1_000.0
        return f"{val:.0f}k" if abs(val - round(val)) < 0.05 else f"{val:.1f}k"
    return str(n)


def _extract_opencode_message_tokens(d: dict[str, Any]) -> dict[str, int]:
    tok = d.get("tokens")
    if not isinstance(tok, dict):
        return {"input": 0, "output": 0, "reasoning": 0, "cache_read": 0, "cache_write": 0, "total": 0}
    inp = max(0, int(_num(tok.get("input"), 0.0)))
    out = max(0, int(_num(tok.get("output"), 0.0)))
    reas = max(0, int(_num(tok.get("reasoning"), 0.0)))
    cache = tok.get("cache") if isinstance(tok.get("cache"), dict) else {}
    c_read = max(0, int(_num(cache.get("read"), 0.0)))
    c_write = max(0, int(_num(cache.get("write"), 0.0)))
    return {
        "input": inp,
        "output": out,
        "reasoning": reas,
        "cache_read": c_read,
        "cache_write": c_write,
        "total": inp + out + reas + c_read + c_write,
    }


def _build_plan_window(
    days: int,
    sessions: set[str],
    messages: int,
    tokens: dict[str, int],
    model_agg: dict[str, dict[str, Any]],
    limit: int = 5,
) -> dict[str, Any]:
    models_sorted = sorted(
        model_agg.values(),
        key=lambda e: (-int(e["messages"]), -int(e["tokens"]), str(e["model"])),
    )
    if limit > 0:
        models_sorted = models_sorted[:limit]
    return {
        "days": days,
        "sessions": len(sessions),
        "messages": messages,
        "tokens": dict(tokens),
        "models": [
            {
                "model": str(m["model"]),
                "messages": int(m["messages"]),
                "tokens": int(m["tokens"]),
            }
            for m in models_sorted
        ],
    }


def fetch_opencode_google_ai_plan_from_db(
    db_path: Path | str | None = None,
    *,
    now: datetime.datetime | None = None,
    limit: int = 5,
) -> dict[str, Any] | None:
    """Read OpenCode Google AI Ultra (`google-ai-plan`) connection status and local 7d/30d
    session/message/token usage directly from `opencode.db` (read-only, zero CLI daemon spawn)."""
    raw_path = db_path if db_path is not None else os.environ.get("AI_USAGE_OPENCODE_DB", str(DEFAULT_OPENCODE_DB))
    if not raw_path:
        return None
    p = Path(str(raw_path)).expanduser()
    if not p.is_file():
        return None

    cur_dt = now if now is not None else datetime.datetime.now().astimezone()
    if cur_dt.tzinfo is None:
        cur_dt = cur_dt.astimezone()
    today_start = cur_dt.replace(hour=0, minute=0, second=0, microsecond=0)
    from_7d_ms = int((today_start - datetime.timedelta(days=6)).timestamp() * 1000)
    from_30d_ms = int((today_start - datetime.timedelta(days=29)).timestamp() * 1000)
    to_ms = int(cur_dt.timestamp() * 1000)

    conn: sqlite3.Connection | None = None
    cred_row: tuple[Any, ...] | None = None
    msg_rows: list[tuple[Any, ...]] = []
    use_v2 = False
    try:
        real_path = os.path.realpath(str(p))
        uri = f"file:{urllib.parse.quote(real_path)}?mode=ro"
        conn = sqlite3.connect(uri, uri=True, timeout=2.0)
        conn.execute("PRAGMA query_only = ON")
        conn.execute("PRAGMA busy_timeout = 1000")
        conn.execute("PRAGMA temp_store = MEMORY")
        tables = {
            row[0]
            for row in conn.execute("SELECT name FROM sqlite_master WHERE type='table'").fetchall()
        }
        if "credential" in tables:
            cred_row = conn.execute(
                "SELECT label, value, active FROM credential "
                "WHERE integration_id = ? ORDER BY active DESC, time_updated DESC LIMIT 1",
                (GOOGLE_AI_PLAN_PROVIDER_ID,),
            ).fetchone()
        if "session_message" in tables:
            msg_rows = conn.execute(
                "SELECT session_id, type, time_created, data FROM session_message "
                "WHERE time_created >= ? AND time_created <= ?",
                (from_30d_ms, to_ms),
            ).fetchall()
            use_v2 = True
        elif "message" in tables:
            msg_rows = conn.execute(
                "SELECT session_id, NULL, time_created, data FROM message "
                "WHERE time_created >= ? AND time_created <= ?",
                (from_30d_ms, to_ms),
            ).fetchall()
            use_v2 = False
    except sqlite3.Error:
        return None
    finally:
        if conn is not None:
            try:
                conn.close()
            except Exception:
                pass

    connected = False
    account_email: str | None = None
    if cred_row is not None:
        raw_label, raw_val, raw_active = cred_row
        if isinstance(raw_label, str) and raw_label.strip():
            account_email = raw_label.strip()
        has_token = False
        if isinstance(raw_val, str) and raw_val.strip():
            try:
                val_obj = json.loads(raw_val)
            except ValueError:
                val_obj = None
            if isinstance(val_obj, dict):
                has_token = bool(
                    str(val_obj.get("refresh") or val_obj.get("refresh_token") or "").strip()
                    or str(val_obj.get("access") or val_obj.get("access_token") or "").strip()
                )
                if not account_email:
                    meta = val_obj.get("metadata") if isinstance(val_obj.get("metadata"), dict) else {}
                    meta_email = meta.get("email")
                    if isinstance(meta_email, str) and meta_email.strip():
                        account_email = meta_email.strip()
        connected = bool(raw_active) and (has_token or cred_row is not None and bool(raw_val))

    def _empty_tokens() -> dict[str, int]:
        return {"input": 0, "output": 0, "reasoning": 0, "cache_read": 0, "cache_write": 0, "total": 0}

    s7: set[str] = set()
    m7 = 0
    t7 = _empty_tokens()
    models7: dict[str, dict[str, Any]] = {}

    s30: set[str] = set()
    m30 = 0
    t30 = _empty_tokens()
    models30: dict[str, dict[str, Any]] = {}

    for sid, msg_type, time_created, raw_json in msg_rows:
        try:
            d = json.loads(raw_json) if isinstance(raw_json, str) else None
        except ValueError:
            continue
        if not isinstance(d, dict):
            continue
        role = (str(msg_type) if (use_v2 and msg_type) else str(d.get("role") or "")).lower()
        if role != "assistant":
            continue
        m_obj = d.get("model")
        if isinstance(m_obj, dict):
            pid = str(m_obj.get("providerID") or "").strip()
            mid = str(m_obj.get("id") or "").strip()
        else:
            pid = str(d.get("providerID") or "").strip()
            mid = str(d.get("modelID") or "").strip()
        if pid != GOOGLE_AI_PLAN_PROVIDER_ID:
            continue

        model_name = f"{pid}/{mid}" if mid else pid
        toks = _extract_opencode_message_tokens(d)
        tc_ms = int(time_created or 0)

        if sid:
            s30.add(str(sid))
        m30 += 1
        for k in t30:
            t30[k] += toks[k]
        e30 = models30.setdefault(model_name, {"model": model_name, "messages": 0, "tokens": 0})
        e30["messages"] += 1
        e30["tokens"] += toks["total"]

        if tc_ms >= from_7d_ms:
            if sid:
                s7.add(str(sid))
            m7 += 1
            for k in t7:
                t7[k] += toks[k]
            e7 = models7.setdefault(model_name, {"model": model_name, "messages": 0, "tokens": 0})
            e7["messages"] += 1
            e7["tokens"] += toks["total"]

    if cred_row is None and m30 == 0:
        return None

    return {
        "connected": connected,
        "plan": GOOGLE_AI_PLAN_DISPLAY_NAME,
        "account": account_email,
        "window_days": 30,
        "seven_day": _build_plan_window(7, s7, m7, t7, models7, limit=limit),
        "monthly": _build_plan_window(30, s30, m30, t30, models30, limit=limit),
    }


def fetch_opencode_zen_from_db(
    db_path: Path | str | None = None,
    *,
    days: int = 7,
    limit: int = 5,
    now: datetime.datetime | None = None,
) -> dict[str, Any] | None:
    """Read OpenCode 7-day stats directly from SQLite (mode=ro) without spawning `opencode` CLI
    (which starts a persistent ~150 MiB `opencode.exe serve --service` background daemon)."""
    raw_path = db_path if db_path is not None else os.environ.get("AI_USAGE_OPENCODE_DB", str(DEFAULT_OPENCODE_DB))
    if not raw_path:
        return None
    p = Path(str(raw_path)).expanduser()
    if not p.is_file():
        return None

    cur_dt = now if now is not None else datetime.datetime.now().astimezone()
    if cur_dt.tzinfo is None:
        cur_dt = cur_dt.astimezone()
    start_dt = cur_dt.replace(hour=0, minute=0, second=0, microsecond=0) - datetime.timedelta(
        days=max(0, int(days) - 1)
    )
    from_ms = int(start_dt.timestamp() * 1000)
    to_ms = int(cur_dt.timestamp() * 1000)

    conn: sqlite3.Connection | None = None
    try:
        real_path = os.path.realpath(str(p))
        uri = f"file:{urllib.parse.quote(real_path)}?mode=ro"
        conn = sqlite3.connect(uri, uri=True, timeout=2.0)
        conn.execute("PRAGMA query_only = ON")
        conn.execute("PRAGMA busy_timeout = 1000")
        conn.execute("PRAGMA temp_store = MEMORY")
        tables = {
            row[0]
            for row in conn.execute("SELECT name FROM sqlite_master WHERE type='table'").fetchall()
        }
        if "session_message" in tables:
            rows = conn.execute(
                "SELECT session_id, type, data FROM session_message WHERE time_created >= ? AND time_created <= ?",
                (from_ms, to_ms),
            ).fetchall()
            use_v2 = True
        elif "message" in tables:
            rows = conn.execute(
                "SELECT session_id, NULL, data FROM message WHERE time_created >= ? AND time_created <= ?",
                (from_ms, to_ms),
            ).fetchall()
            use_v2 = False
        else:
            return None
    except sqlite3.Error:
        return None
    finally:
        if conn is not None:
            try:
                conn.close()
            except Exception:
                pass

    sessions: set[str] = set()
    prompts = 0
    steps = 0
    total_cost = 0.0
    model_agg: dict[tuple[str, str], dict[str, Any]] = {}

    for sid, msg_type, raw_json in rows:
        if sid:
            sessions.add(str(sid))
        try:
            d = json.loads(raw_json) if isinstance(raw_json, str) else None
        except ValueError:
            continue
        if not isinstance(d, dict):
            continue
        role = (str(msg_type) if (use_v2 and msg_type) else str(d.get("role") or "")).lower()
        if role == "user":
            prompts += 1
            continue
        if role != "assistant":
            continue
        steps += 1
        c = float(d.get("cost") or 0.0)
        total_cost += c
        m_obj = d.get("model")
        if isinstance(m_obj, dict):
            pid = str(m_obj.get("providerID") or "").strip()
            mid = str(m_obj.get("id") or "").strip()
        else:
            pid = str(d.get("providerID") or "").strip()
            mid = str(d.get("modelID") or "").strip()
        if pid or mid:
            key = (pid, mid)
            entry = model_agg.get(key)
            if entry is None:
                entry = {"model": {"providerID": pid, "id": mid}, "steps": 0, "cost": 0.0}
                model_agg[key] = entry
            entry["steps"] += 1
            entry["cost"] += c

    models_sorted = sorted(
        model_agg.values(),
        key=lambda e: (-e["steps"], f"{e['model']['providerID']}/{e['model']['id']}"),
    )
    if limit > 0:
        models_sorted = models_sorted[:limit]

    return parse_opencode_stats_json(
        {
            "sessions": len(sessions),
            "prompts": prompts,
            "steps": steps,
            "cost": total_cost,
            "models": models_sorted,
        },
        days=days,
    )


def fetch_opencode_zen(
    opencode_bin: str | None,
    timeout: float = 10.0,
    *,
    opencode_db: Path | str | None = None,
) -> dict[str, Any]:
    if opencode_bin == "" and opencode_db is None:
        return {"status": "n/a"}
    db_result = fetch_opencode_zen_from_db(opencode_db, days=7, limit=5)
    if db_result is not None:
        return db_result
    if not opencode_bin:
        return {"status": "n/a"}
    try:
        res = subprocess.run(
            [opencode_bin, "stats", "--days", "7", "--models", "--limit", "5", "--json"],
            capture_output=True,
            text=True,
            timeout=timeout,
        )
    except FileNotFoundError:
        return {"status": "n/a"}
    except subprocess.TimeoutExpired:
        return {"status": "n/a", "error": f"opencode stats timed out after {timeout:.0f}s"}
    except Exception as exc:
        return {"status": "n/a", "error": str(exc)}

    if res.returncode == 0:
        try:
            return parse_opencode_stats_json(json.loads(res.stdout), days=7)
        except Exception:
            return parse_opencode_stats(res.stdout)

    detail = (res.stderr or res.stdout or f"rc={res.returncode}").strip()
    return {"status": "n/a", "error": detail[:160]}


def fetch_opencode_usage(
    *,
    deepseek_key_path: Path,
    deepseek_url: str = DEFAULT_DEEPSEEK_BALANCE_URL,
    opencode_bin: str | None = None,
    opencode_db: Path | str | None = None,
    timeout: float = 10.0,
) -> dict[str, Any]:
    out: dict[str, Any] = {}
    try:
        out["deepseek"] = fetch_deepseek_balance(deepseek_key_path, deepseek_url, timeout=timeout)
    except Exception as exc:
        out["deepseek"] = {"error": str(exc)}
    out["zen"] = fetch_opencode_zen(opencode_bin, timeout=timeout, opencode_db=opencode_db)
    if not (opencode_bin == "" and opencode_db is None):
        google_ai_plan = fetch_opencode_google_ai_plan_from_db(opencode_db)
        if google_ai_plan is not None:
            out["google_ai_plan"] = google_ai_plan
    return out


# ---------------------------------------------------------------------------
# 4. Kiro (direct CodeWhisperer GetUsageLimits API per T3 XDG_DATA_HOME instance)
# ---------------------------------------------------------------------------


_KIRO_ARN_REGION_RE = re.compile(r"^arn:[^:]+:[^:]+:([a-z0-9-]+):", re.IGNORECASE)


def resolve_kiro_bin(kiro_bin: str | Path | None = None) -> str | None:
    """Locate the `kiro-cli` binary (used only as optional fallback for token refresh)."""
    explicit = kiro_bin if kiro_bin is not None else os.environ.get("AI_USAGE_KIRO_BIN")
    if explicit:
        p = Path(os.path.expanduser(str(explicit)))
        if p.is_file() and os.access(p, os.X_OK):
            return str(p)
        found = shutil.which(str(explicit))
        if found:
            return found
    found = shutil.which("kiro-cli")
    if found:
        return found
    fallback = Path.home() / ".local" / "bin" / "kiro-cli"
    if fallback.is_file() and os.access(fallback, os.X_OK):
        return str(fallback)
    return None


def discover_t3_kiro_instances(
    t3_settings_path: Path | str,
    t3_kiro_providers_dir: Path | str,
) -> list[dict[str, Any]]:
    """Shared T3 Kiro instance discovery backed by `t3client.list_t3_kiro_instances`."""
    return list_t3_kiro_instances(
        t3_settings_path=t3_settings_path,
        t3_kiro_providers_dir=t3_kiro_providers_dir,
        include_paths=True,
    )


def _kiro_region_from_arn(arn: str | None) -> str | None:
    if not arn or not isinstance(arn, str):
        return None
    m = _KIRO_ARN_REGION_RE.match(arn.strip())
    return m.group(1).lower() if m else None


def _read_kiro_auth_state(db_path: Path) -> dict[str, Any] | None:
    """Read Kiro CLI token + profile metadata from `<XDG_DATA_HOME>/kiro-cli/data.sqlite3` (read-only)."""
    if not db_path.is_file():
        return None
    conn: sqlite3.Connection | None = None
    try:
        real_path = os.path.realpath(str(db_path))
        uri = f"file:{urllib.parse.quote(real_path)}?mode=ro"
        conn = sqlite3.connect(uri, uri=True, timeout=2.0)
        conn.execute("PRAGMA query_only = ON")
        conn.execute("PRAGMA busy_timeout = 1000")
        auth_rows = dict(conn.execute("SELECT key, value FROM auth_kv").fetchall())
        state_rows = dict(conn.execute("SELECT key, value FROM state").fetchall())
    except sqlite3.Error:
        return None
    finally:
        if conn is not None:
            try:
                conn.close()
            except Exception:
                pass

    token_key: str | None = None
    token_obj: dict[str, Any] | None = None
    preferred_keys = ("kirocli:social:token", "kirocli:odic:token", "kirocli:oidc:token")
    candidate_keys = list(preferred_keys) + [
        k for k in auth_rows if isinstance(k, str) and k.endswith(":token") and k not in preferred_keys
    ]
    for key in candidate_keys:
        raw = auth_rows.get(key)
        if not raw or not isinstance(raw, str):
            continue
        try:
            parsed = json.loads(raw)
        except ValueError:
            continue
        if isinstance(parsed, dict) and (
            str(parsed.get("access_token") or "").strip()
            or str(parsed.get("refresh_token") or "").strip()
        ):
            token_key = key
            token_obj = parsed
            break

    if token_obj is None:
        return None

    profile_arn = str(token_obj.get("profile_arn") or "").strip()
    if not profile_arn:
        raw_profile = state_rows.get("api.codewhisperer.profile")
        if isinstance(raw_profile, bytes):
            raw_profile = raw_profile.decode("utf-8", errors="replace")
        if isinstance(raw_profile, str) and raw_profile.strip():
            try:
                prof = json.loads(raw_profile)
                if isinstance(prof, dict) and isinstance(prof.get("arn"), str):
                    profile_arn = prof["arn"].strip()
            except ValueError:
                pass

    region = (
        str(token_obj.get("region") or "").strip()
        or _kiro_region_from_arn(profile_arn)
        or ""
    )
    if not region:
        for reg_key in ("kirocli:odic:device-registration", "kirocli:oidc:device-registration"):
            raw_reg = auth_rows.get(reg_key)
            if isinstance(raw_reg, str) and raw_reg.strip():
                try:
                    reg_obj = json.loads(raw_reg)
                    if isinstance(reg_obj, dict) and isinstance(reg_obj.get("region"), str) and reg_obj["region"].strip():
                        region = reg_obj["region"].strip()
                        break
                except ValueError:
                    pass
    if not region:
        region = DEFAULT_KIRO_REGION

    return {
        "token_key": token_key or "",
        "is_social": (token_key == "kirocli:social:token"),
        "access_token": str(token_obj.get("access_token") or "").strip(),
        "refresh_token": str(token_obj.get("refresh_token") or "").strip(),
        "expires_at": str(token_obj.get("expires_at") or "").strip() or None,
        "provider": str(token_obj.get("provider") or "").strip() or None,
        "profile_arn": profile_arn or None,
        "region": region.lower(),
    }


def _epoch_to_iso_utc(val: Any) -> str | None:
    if val is None or isinstance(val, bool):
        return None
    try:
        ts = float(val)
    except (TypeError, ValueError):
        return None
    if not math.isfinite(ts) or ts <= 0:
        return None
    # Handle milliseconds if ever returned as > 1e12
    if ts > 1e12:
        ts /= 1000.0
    dt = datetime.datetime.fromtimestamp(ts, tz=datetime.timezone.utc)
    return dt.replace(microsecond=0).isoformat().replace("+00:00", "Z")


def _format_kiro_plan_title(raw_title: Any, raw_type: Any = None) -> str | None:
    title = str(raw_title or "").strip()
    if title:
        # Convert ALL-CAPS titles like "KIRO PRO" -> "Kiro Pro" cleanly
        if title.isupper():
            return " ".join(w.capitalize() for w in title.split())
        return title
    plan_type = str(raw_type or "").strip().upper()
    if "PRO_MAX" in plan_type:
        return "Kiro Pro Max"
    if "PRO_PLUS" in plan_type:
        return "Kiro Pro+"
    if "POWER" in plan_type:
        return "Kiro Power"
    if "STUDENT" in plan_type:
        return "Kiro Student"
    if "PRO" in plan_type:
        return "Kiro Pro"
    if "FREE" in plan_type:
        return "Kiro Free"
    return None


def _num(val: Any, default: float = 0.0) -> float:
    if val is None or isinstance(val, bool):
        return default
    try:
        f = float(val)
        return f if math.isfinite(f) else default
    except (TypeError, ValueError):
        return default


def parse_kiro_usage_limits(
    data: dict[str, Any] | str,
    now: datetime.datetime | None = None,
) -> dict[str, Any]:
    """Parse `AmazonCodeWhispererService.GetUsageLimits` response JSON."""
    if isinstance(data, str):
        try:
            data = json.loads(data.strip())
        except ValueError as exc:
            raise ValueError(f"invalid Kiro GetUsageLimits JSON: {exc}") from None
    if not isinstance(data, dict):
        raise ValueError("unexpected Kiro GetUsageLimits response shape")

    ref_now = now or datetime.datetime.now(datetime.timezone.utc)
    if ref_now.tzinfo is None:
        ref_now = ref_now.replace(tzinfo=datetime.timezone.utc)
    ref_ts = ref_now.timestamp()

    user_info = data.get("userInfo") if isinstance(data.get("userInfo"), dict) else {}
    email_str = str(user_info.get("email") or "").strip() or None

    sub_info = data.get("subscriptionInfo") if isinstance(data.get("subscriptionInfo"), dict) else {}
    plan_title = _format_kiro_plan_title(sub_info.get("subscriptionTitle"), sub_info.get("type"))
    plan_type = str(sub_info.get("type") or "").strip() or None

    overage_cfg = data.get("overageConfiguration") if isinstance(data.get("overageConfiguration"), dict) else {}
    overage_status = str(overage_cfg.get("overageStatus") or "").strip() or None

    breakdowns = data.get("usageBreakdownList")
    if not isinstance(breakdowns, list) or not breakdowns:
        raise ValueError("no usageBreakdownList in Kiro GetUsageLimits response")

    entry = next(
        (
            b
            for b in breakdowns
            if isinstance(b, dict) and str(b.get("resourceType") or "").upper() == "CREDIT"
        ),
        next((b for b in breakdowns if isinstance(b, dict)), None),
    )
    if entry is None:
        raise ValueError("no valid credit breakdown in Kiro GetUsageLimits response")

    raw_limit = entry.get("usageLimitWithPrecision")
    if raw_limit is None:
        raw_limit = entry.get("usageLimit")
    raw_used = entry.get("currentUsageWithPrecision")
    if raw_used is None:
        raw_used = entry.get("currentUsage")

    base_limit = max(0.0, _num(raw_limit, 0.0))
    base_used = max(0.0, _num(raw_used, 0.0))
    base_remaining = max(0.0, round(base_limit - base_used, 2))

    raw_reset = entry.get("nextDateReset")
    if raw_reset is None:
        raw_reset = data.get("nextDateReset")
    resets_at = _epoch_to_iso_utc(raw_reset)
    refreshes_in = format_duration_until(resets_at, now=ref_now) if resets_at else None

    bonuses_out: list[dict[str, Any]] = []
    bonus_limit_total = 0.0
    bonus_used_total = 0.0
    for bonus in entry.get("bonuses") or []:
        if not isinstance(bonus, dict):
            continue
        b_status = str(bonus.get("status") or "").strip().upper()
        if b_status and b_status != "ACTIVE":
            continue
        exp_raw = bonus.get("expiresAt")
        exp_ts = _num(exp_raw, 0.0)
        if exp_ts > 1e12:
            exp_ts /= 1000.0
        if exp_ts > 0 and exp_ts <= ref_ts:
            continue
        b_limit = max(0.0, _num(bonus.get("usageLimit"), 0.0))
        b_used = max(0.0, _num(bonus.get("currentUsage"), 0.0))
        b_rem = max(0.0, round(b_limit - b_used, 2))
        if b_limit <= 0:
            continue
        bonus_limit_total += b_limit
        bonus_used_total += b_used
        bonuses_out.append({
            "name": str(bonus.get("displayName") or bonus.get("bonusType") or "Bonus credits").strip(),
            "bonus_type": str(bonus.get("bonusType") or "").strip() or None,
            "used": round(b_used, 2),
            "limit": round(b_limit, 2),
            "remaining": b_rem,
            "expires_at": _epoch_to_iso_utc(exp_raw),
        })

    bonus_remaining_total = max(0.0, round(bonus_limit_total - bonus_used_total, 2))

    monthly_window: dict[str, Any] | None = None
    if base_limit > 0:
        rem_pct = round(max(0.0, min(100.0, (base_remaining / base_limit) * 100.0)), 2)
        used_pct = round(max(0.0, 100.0 - rem_pct), 2)
        status = f"Resets in {refreshes_in}" if refreshes_in else "Credits available"
        monthly_window = {
            "remaining_pct": rem_pct,
            "used_pct": used_pct,
            "resets_at": resets_at,
            "refreshes_in": refreshes_in,
            "status": status,
        }

    overage_used = max(0.0, _num(entry.get("currentOveragesWithPrecision", entry.get("currentOverages")), 0.0))
    overage_cap = max(0.0, _num(entry.get("overageCapWithPrecision", entry.get("overageCap")), 0.0))
    overage_charges = max(0.0, _num(entry.get("overageCharges"), 0.0))
    unit = str(entry.get("displayNamePlural") or entry.get("displayName") or "Credits").strip()

    credits = {
        "plan": plan_title,
        "plan_type": plan_type,
        "unit": unit,
        "used": round(base_used, 2),
        "limit": round(base_limit, 2),
        "remaining": base_remaining,
        "bonus_used": round(bonus_used_total, 2),
        "bonus_limit": round(bonus_limit_total, 2),
        "bonus_remaining": bonus_remaining_total,
        "bonuses": bonuses_out,
        "overage_status": overage_status,
        "overage_used": round(overage_used, 2),
        "overage_cap": round(overage_cap, 2),
        "overage_charges": round(overage_charges, 2),
        "next_reset_at": resets_at,
    }

    return {
        "source": "kiro_api",
        "account": email_str,
        "plan": plan_title,
        "monthly": monthly_window,
        "credits": credits,
    }


class _KiroAuthError(RuntimeError):
    """Raised when Kiro bearer authentication fails (401/403 or 400 AccessDeniedException)."""


def _refresh_kiro_via_cli(
    xdg_data_home: Path,
    *,
    kiro_bin: str | None = None,
    timeout: float = DEFAULT_KIRO_API_TIMEOUT_S,
    run_fn: Any = None,
) -> bool:
    """Delegate token refresh to `kiro-cli` so its own `.refresh.lock` coordinates & persists rotated tokens."""
    resolved_bin = resolve_kiro_bin(kiro_bin)
    if not resolved_bin:
        return False
    env = dict(os.environ)
    env["XDG_DATA_HOME"] = str(xdg_data_home)
    runner = run_fn or subprocess.run
    try:
        res = runner(
            [resolved_bin, "chat", "--list-models", "--format", "json"],
            env=env,
            stdin=subprocess.DEVNULL,
            capture_output=True,
            text=True,
            timeout=timeout,
        )
        return res.returncode == 0
    except Exception:
        return False


def _call_kiro_get_usage_limits(
    access_token: str,
    *,
    profile_arn: str | None = None,
    region: str = DEFAULT_KIRO_REGION,
    timeout: float = DEFAULT_KIRO_API_TIMEOUT_S,
    usage_url: str | None = None,
    urlopen_fn: Any = None,
) -> dict[str, Any]:
    url = usage_url or DEFAULT_KIRO_USAGE_URL_TEMPLATE.format(region=region)
    body: dict[str, Any] = {
        "origin": "CLI",
        "resourceType": "AGENTIC_REQUEST",
        "isEmailRequired": True,
    }
    if profile_arn:
        body["profileArn"] = profile_arn
    req = urllib.request.Request(
        url,
        data=json.dumps(body).encode("utf-8"),
        headers={
            "Authorization": f"Bearer {access_token}",
            "Content-Type": "application/x-amz-json-1.0",
            "x-amz-target": "AmazonCodeWhispererService.GetUsageLimits",
            "User-Agent": "aws-sdk-rust/1.0 os/linux lang/rust",
        },
        method="POST",
    )
    opener = urlopen_fn or urllib.request.urlopen
    try:
        with opener(req, timeout=timeout) as resp:
            raw_body = resp.read().decode("utf-8", errors="replace")
    except urllib.error.HTTPError as exc:
        err_body = exc.read().decode("utf-8", errors="replace")[:200]
        msg = redact(f"Kiro GetUsageLimits HTTP {exc.code}: {err_body}", access_token)
        low_body = err_body.lower()
        if exc.code in (401, 403) or (
            exc.code == 400
            and any(
                needle in low_body
                for needle in ("accessdenied", "expiredtoken", "invalid token", "invalidtoken", "unauthorized")
            )
        ):
            raise _KiroAuthError(msg) from None
        raise RuntimeError(msg) from None
    except Exception as exc:
        raise RuntimeError(redact(f"Kiro GetUsageLimits request failed: {exc}", access_token)) from None
    parsed = json.loads(raw_body)
    if not isinstance(parsed, dict):
        raise RuntimeError("unexpected Kiro GetUsageLimits JSON shape")
    return parsed


def fetch_t3_kiro_instance_usage(
    instance: dict[str, Any],
    *,
    timeout: float = DEFAULT_KIRO_API_TIMEOUT_S,
    kiro_bin: str | None = None,
    usage_url: str | None = None,
    now: datetime.datetime | None = None,
    urlopen_fn: Any = None,
    run_fn: Any = None,
) -> dict[str, Any]:
    """Fetch credit usage for one T3 Kiro instance directly via `GetUsageLimits`."""
    instance_id = str(instance.get("instance_id") or instance.get("id") or "kiro")
    display_name = str(instance.get("display_name") or instance.get("label") or instance_id)
    xdg_data_home = Path(instance["xdg_data_home"])
    db_path = Path(instance.get("db_path") or (xdg_data_home / "kiro-cli" / "data.sqlite3"))

    auth = _read_kiro_auth_state(db_path)
    if auth is None:
        return {
            "instance_id": instance_id,
            "display_name": display_name,
            "signed_in": False,
            "status": "not signed in",
            "account": None,
            "plan": None,
            "monthly": None,
            "credits": None,
        }

    ref_now = now or datetime.datetime.now(datetime.timezone.utc)
    if ref_now.tzinfo is None:
        ref_now = ref_now.replace(tzinfo=datetime.timezone.utc)
    eff_timeout = min(float(timeout), DEFAULT_KIRO_API_TIMEOUT_S)
    region = auth["region"]
    profile_arn = auth.get("profile_arn")
    access_token = auth["access_token"]
    refresh_token = auth["refresh_token"]

    exp_dt = _parse_iso_utc(auth.get("expires_at"))
    is_expired = exp_dt is not None and exp_dt <= ref_now + datetime.timedelta(seconds=60)
    refreshed = False

    def _attempt_refresh() -> str | None:
        nonlocal profile_arn, region
        if _refresh_kiro_via_cli(xdg_data_home, kiro_bin=kiro_bin, timeout=eff_timeout, run_fn=run_fn):
            reloaded = _read_kiro_auth_state(db_path)
            if reloaded and reloaded.get("access_token"):
                profile_arn = reloaded.get("profile_arn") or profile_arn
                region = reloaded.get("region") or region
                return reloaded["access_token"]
        return None

    try:
        if (not access_token or is_expired) and (refresh_token or xdg_data_home.is_dir()):
            new_tok = _attempt_refresh()
            if new_tok:
                access_token = new_tok
                refreshed = True

        if not access_token:
            return {
                "instance_id": instance_id,
                "display_name": display_name,
                "signed_in": False,
                "status": "Sign in with `kiro-cli login`",
                "account": None,
                "plan": None,
                "monthly": None,
                "credits": None,
            }

        try:
            raw = _call_kiro_get_usage_limits(
                access_token,
                profile_arn=profile_arn,
                region=region,
                timeout=eff_timeout,
                usage_url=usage_url,
                urlopen_fn=urlopen_fn,
            )
        except _KiroAuthError:
            if refreshed:
                raise
            new_tok = _attempt_refresh()
            if not new_tok:
                raise
            raw = _call_kiro_get_usage_limits(
                new_tok,
                profile_arn=profile_arn,
                region=region,
                timeout=eff_timeout,
                usage_url=usage_url,
                urlopen_fn=urlopen_fn,
            )

        parsed = parse_kiro_usage_limits(raw, now=ref_now)
        return {
            "instance_id": instance_id,
            "display_name": display_name,
            "signed_in": True,
            "source": parsed.get("source") or "kiro_api",
            "account": parsed.get("account"),
            "plan": parsed.get("plan"),
            "monthly": parsed.get("monthly"),
            "credits": parsed.get("credits"),
        }
    except _KiroAuthError as exc:
        return {
            "instance_id": instance_id,
            "display_name": display_name,
            "signed_in": False,
            "source": "kiro_api",
            "status": "Session expired — sign in with `kiro-cli login`",
            "account": None,
            "plan": None,
            "monthly": None,
            "credits": None,
            "error": str(exc),
        }
    except Exception as exc:
        return {
            "instance_id": instance_id,
            "display_name": display_name,
            "signed_in": True,
            "source": "kiro_api",
            "account": None,
            "plan": None,
            "monthly": None,
            "credits": None,
            "error": str(exc),
        }


# ---------------------------------------------------------------------------
# 5. Codex (OpenAI ChatGPT wham usage API + T3 usageLimits cache, read-only)
# ---------------------------------------------------------------------------


class _CodexAuthError(RuntimeError):
    """Raised when Codex bearer authentication fails (401/403)."""


def discover_t3_codex_instances(
    t3_settings_path: Path | str,
    t3_codex_providers_dir: Path | str | None = None,
    t3_caches_dir: Path | str | None = None,
    default_codex_home: Path | str | None = None,
) -> list[dict[str, Any]]:
    """Shared T3 Codex instance discovery backed by `t3client.list_t3_codex_instances`."""
    return list_t3_codex_instances(
        t3_settings_path=t3_settings_path,
        t3_codex_providers_dir=t3_codex_providers_dir,
        t3_caches_dir=t3_caches_dir,
        default_codex_home=default_codex_home,
        include_paths=True,
    )


def _build_codex_window(
    used_pct_raw: Any,
    *,
    resets_at: str | None = None,
    reset_after_s: float | None = None,
    now: datetime.datetime | None = None,
) -> dict[str, Any] | None:
    if isinstance(used_pct_raw, bool) or not isinstance(used_pct_raw, (int, float)):
        try:
            used_val = float(used_pct_raw)
        except (TypeError, ValueError):
            return None
    else:
        used_val = float(used_pct_raw)
    if math.isnan(used_val) or math.isinf(used_val):
        return None
    used_clamped = round(max(0.0, min(100.0, used_val)), 2)
    rem_clamped = round(max(0.0, 100.0 - used_clamped), 2)

    ref_now = now or datetime.datetime.now(datetime.timezone.utc)
    if ref_now.tzinfo is None:
        ref_now = ref_now.replace(tzinfo=datetime.timezone.utc)

    iso_reset = resets_at
    if not iso_reset and reset_after_s is not None and reset_after_s > 0:
        dt = ref_now + datetime.timedelta(seconds=float(reset_after_s))
        iso_reset = dt.replace(microsecond=0).isoformat().replace("+00:00", "Z")

    refreshes_in = format_duration_until(iso_reset, now=ref_now) if iso_reset else None
    if refreshes_in:
        status = f"Resets in {refreshes_in}"
    elif rem_clamped <= 0:
        status = "Limit reached"
    else:
        status = "Quota available"

    return {
        "remaining_pct": rem_clamped,
        "used_pct": used_clamped,
        "resets_at": iso_reset,
        "refreshes_in": refreshes_in,
        "status": status,
    }


def parse_codex_t3_usage_limits(
    usage_limits: dict[str, Any] | None,
    *,
    now: datetime.datetime | None = None,
) -> dict[str, Any]:
    """Parse T3 cache `usageLimits` (`windows` array) into standard five_hour / weekly dicts."""
    if not isinstance(usage_limits, dict):
        return {"five_hour": None, "weekly": None, "checked_at": None, "unavailable": None}

    five_hour: dict[str, Any] | None = None
    weekly: dict[str, Any] | None = None
    windows = usage_limits.get("windows")
    if isinstance(windows, list):
        for w in windows:
            if not isinstance(w, dict):
                continue
            used = w.get("usedPercent")
            if used is None:
                used = w.get("used_percent")
            if used is None and w.get("remainingPercent") is not None:
                try:
                    used = 100.0 - float(w["remainingPercent"])
                except (TypeError, ValueError):
                    used = None
            resets_raw = w.get("resetsAt") or w.get("resets_at")
            resets_at: str | None = None
            if isinstance(resets_raw, str) and resets_raw.strip():
                resets_at = resets_raw.strip()
            elif isinstance(resets_raw, (int, float)) and not isinstance(resets_raw, bool):
                resets_at = _epoch_to_iso_utc(resets_raw)

            win_obj = _build_codex_window(used, resets_at=resets_at, now=now)
            if win_obj is None:
                continue

            wid = str(w.get("id") or "").strip().lower()
            kind = str(w.get("kind") or "").strip().lower()
            label = str(w.get("label") or "").strip().lower()
            dur_mins = w.get("windowDurationMins")
            dur_val = float(dur_mins) if isinstance(dur_mins, (int, float)) and not isinstance(dur_mins, bool) else None

            is_weekly = (
                kind == "weekly"
                or "week" in wid
                or "seven_day" in wid
                or "7d" in wid
                or "secondary" in wid
                or "week" in label
                or (dur_val is not None and dur_val >= 1440.0)
            )
            is_session = (
                kind == "session"
                or "five_hour" in wid
                or "5h" in wid
                or "primary" in wid
                or "session" in label
                or "5-hour" in label
                or (dur_val is not None and 0 < dur_val < 1440.0)
            )
            if is_weekly and weekly is None:
                weekly = win_obj
            elif is_session and five_hour is None:
                five_hour = win_obj
            elif five_hour is None:
                five_hour = win_obj
            elif weekly is None:
                weekly = win_obj

    unavailable_msg: str | None = None
    unavail = usage_limits.get("unavailable")
    if isinstance(unavail, dict):
        msg = str(unavail.get("message") or unavail.get("reason") or "").strip()
        if msg:
            unavailable_msg = msg
    elif isinstance(unavail, str) and unavail.strip():
        unavailable_msg = unavail.strip()

    checked_at = usage_limits.get("checkedAt")
    return {
        "five_hour": five_hour,
        "weekly": weekly,
        "checked_at": str(checked_at).strip() if isinstance(checked_at, str) and checked_at.strip() else None,
        "unavailable": unavailable_msg,
    }


def parse_codex_wham_usage(
    data: dict[str, Any],
    *,
    now: datetime.datetime | None = None,
) -> dict[str, Any]:
    """Parse `GET https://chatgpt.com/backend-api/wham/usage` response into normalized usage dict."""
    if not isinstance(data, dict):
        raise RuntimeError("Codex usage payload must be a JSON object")

    ref_now = now or datetime.datetime.now(datetime.timezone.utc)
    if ref_now.tzinfo is None:
        ref_now = ref_now.replace(tzinfo=datetime.timezone.utc)

    raw_plan = data.get("plan_type") or data.get("planType") or data.get("plan")
    plan = _format_codex_plan(str(raw_plan)) if isinstance(raw_plan, str) and raw_plan.strip() else None

    raw_email = data.get("email")
    email = str(raw_email).strip() if isinstance(raw_email, str) and raw_email.strip() else None

    rate_limit = data.get("rate_limit")
    if not isinstance(rate_limit, dict):
        rate_limit = data.get("rateLimit") if isinstance(data.get("rateLimit"), dict) else {}

    def _parse_wham_window(raw_win: Any) -> tuple[dict[str, Any] | None, float | None]:
        if not isinstance(raw_win, dict):
            return None, None
        used = raw_win.get("used_percent")
        if used is None:
            used = raw_win.get("usedPercent")
        reset_at_raw = raw_win.get("reset_at")
        if reset_at_raw is None:
            reset_at_raw = raw_win.get("resetAt")
        resets_at: str | None = None
        if isinstance(reset_at_raw, str) and reset_at_raw.strip():
            resets_at = reset_at_raw.strip()
        elif isinstance(reset_at_raw, (int, float)) and not isinstance(reset_at_raw, bool) and reset_at_raw > 0:
            resets_at = _epoch_to_iso_utc(reset_at_raw)
        reset_after_raw = raw_win.get("reset_after_seconds")
        if reset_after_raw is None:
            reset_after_raw = raw_win.get("resetAfterSeconds")
        reset_after_s = (
            float(reset_after_raw)
            if isinstance(reset_after_raw, (int, float)) and not isinstance(reset_after_raw, bool)
            else None
        )
        lim_sec_raw = raw_win.get("limit_window_seconds")
        if lim_sec_raw is None:
            lim_sec_raw = raw_win.get("limitWindowSeconds")
        lim_sec = (
            float(lim_sec_raw)
            if isinstance(lim_sec_raw, (int, float)) and not isinstance(lim_sec_raw, bool)
            else None
        )
        win = _build_codex_window(used, resets_at=resets_at, reset_after_s=reset_after_s, now=ref_now)
        return win, lim_sec

    primary_win, primary_secs = _parse_wham_window(
        rate_limit.get("primary_window") or rate_limit.get("primaryWindow")
    )
    secondary_win, secondary_secs = _parse_wham_window(
        rate_limit.get("secondary_window") or rate_limit.get("secondaryWindow")
    )

    five_hour: dict[str, Any] | None = None
    weekly: dict[str, Any] | None = None
    if primary_win is not None and secondary_win is not None:
        if primary_secs is not None and secondary_secs is not None and primary_secs > secondary_secs:
            weekly = primary_win
            five_hour = secondary_win
        else:
            five_hour = primary_win
            weekly = secondary_win
    elif primary_win is not None:
        if primary_secs is not None and primary_secs >= 86400.0:
            weekly = primary_win
        else:
            five_hour = primary_win
    elif secondary_win is not None:
        weekly = secondary_win

    credits_out: dict[str, Any] | None = None
    raw_credits = data.get("credits")
    if isinstance(raw_credits, dict):
        bal_raw = raw_credits.get("balance")
        bal_val: float | None = None
        if isinstance(bal_raw, (int, float)) and not isinstance(bal_raw, bool):
            bal_val = float(bal_raw)
        elif isinstance(bal_raw, str) and bal_raw.strip():
            try:
                bal_val = float(bal_raw.strip())
            except ValueError:
                bal_val = None
        credits_out = {
            "has_credits": bool(raw_credits.get("has_credits", False)),
            "unlimited": bool(raw_credits.get("unlimited", False)),
            "balance": bal_val,
        }

    return {
        "source": "codex_api",
        "account": email,
        "plan": plan,
        "five_hour": five_hour,
        "weekly": weekly,
        "credits": credits_out,
    }


def _call_codex_wham_usage(
    access_token: str,
    *,
    account_id: str | None = None,
    timeout: float = DEFAULT_CODEX_API_TIMEOUT_S,
    usage_url: str | None = None,
    urlopen_fn: Any = None,
) -> dict[str, Any]:
    url = usage_url or os.environ.get("AI_USAGE_CODEX_URL", DEFAULT_CODEX_USAGE_URL)
    headers = {
        "Authorization": f"Bearer {access_token}",
        "Accept": "application/json",
        "User-Agent": "codex-cli",
    }
    if account_id:
        headers["ChatGPT-Account-Id"] = account_id
    req = urllib.request.Request(url, headers=headers, method="GET")
    opener = urlopen_fn or urllib.request.urlopen
    try:
        with opener(req, timeout=timeout) as resp:
            raw_body = resp.read().decode("utf-8", errors="replace")
    except urllib.error.HTTPError as exc:
        err_body = exc.read().decode("utf-8", errors="replace")[:200]
        msg = redact(f"Codex usage HTTP {exc.code}: {err_body}", access_token)
        if exc.code in (401, 403):
            raise _CodexAuthError(msg) from None
        raise RuntimeError(msg) from None
    except Exception as exc:
        raise RuntimeError(redact(f"Codex usage request failed: {exc}", access_token)) from None
    parsed = json.loads(raw_body)
    if not isinstance(parsed, dict):
        raise RuntimeError("unexpected Codex usage JSON shape")
    return parsed


def fetch_t3_codex_instance_usage(
    instance: dict[str, Any],
    *,
    timeout: float = DEFAULT_CODEX_API_TIMEOUT_S,
    usage_url: str | None = None,
    now: datetime.datetime | None = None,
    urlopen_fn: Any = None,
) -> dict[str, Any]:
    """Fetch quota usage for one T3 Codex instance (read-only ChatGPT wham API + T3 cache fallback)."""
    instance_id = str(instance.get("instance_id") or instance.get("id") or "codex")
    display_name = str(instance.get("display_name") or instance.get("label") or instance_id)
    codex_home = Path(instance.get("codex_home") or DEFAULT_CODEX_HOME)
    auth_path = Path(instance.get("auth_path") or (codex_home / "auth.json"))
    cache_path = instance.get("cache_path")

    auth_info = read_codex_auth_info(auth_path)
    cache_data: dict[str, Any] | None = None
    if cache_path is not None:
        cp = Path(cache_path)
        if cp.is_file():
            try:
                loaded = json.loads(cp.read_text(encoding="utf-8"))
                if isinstance(loaded, dict):
                    cache_data = loaded
            except Exception:
                cache_data = None
    else:
        cache_data = read_t3_codex_cache(instance_id)

    cache_auth = cache_data.get("auth") if isinstance(cache_data, dict) and isinstance(cache_data.get("auth"), dict) else {}
    cache_auth_status = str(cache_auth.get("status") or "").strip().lower()
    cache_email = (
        str(cache_auth.get("email")).strip()
        if isinstance(cache_auth.get("email"), str) and cache_auth.get("email").strip()
        else None
    )
    cache_plan_raw = cache_auth.get("plan") or cache_auth.get("label")
    cache_plan = (
        _format_codex_plan(str(cache_plan_raw))
        if isinstance(cache_plan_raw, str) and cache_plan_raw.strip()
        else None
    )
    cache_limits = parse_codex_t3_usage_limits(
        cache_data.get("usageLimits") if isinstance(cache_data, dict) else None,
        now=now,
    )
    cache_has_windows = bool(cache_limits["five_hour"] or cache_limits["weekly"])

    email = auth_info["email"] or cache_email
    plan = auth_info["plan"] or cache_plan
    signed_in = bool(auth_info["signed_in"] or cache_auth_status == "authenticated")

    if not signed_in:
        return {
            "instance_id": instance_id,
            "display_name": display_name,
            "signed_in": False,
            "source": "t3_cache" if cache_data is not None else "codex_api",
            "status": "not signed in",
            "account": email,
            "plan": plan,
            "five_hour": None,
            "weekly": None,
        }

    access_token = auth_info.get("access_token")
    if access_token and auth_info.get("auth_mode") != "api_key":
        eff_timeout = min(float(timeout), DEFAULT_CODEX_API_TIMEOUT_S)
        try:
            raw = _call_codex_wham_usage(
                access_token,
                account_id=auth_info.get("account_id"),
                timeout=eff_timeout,
                usage_url=usage_url,
                urlopen_fn=urlopen_fn,
            )
            parsed = parse_codex_wham_usage(raw, now=now)
            out: dict[str, Any] = {
                "instance_id": instance_id,
                "display_name": display_name,
                "signed_in": True,
                "source": "codex_api",
                "account": parsed.get("account") or email,
                "plan": parsed.get("plan") or plan,
                "five_hour": parsed.get("five_hour"),
                "weekly": parsed.get("weekly"),
            }
            if parsed.get("credits") is not None:
                out["credits"] = parsed["credits"]
            return out
        except _CodexAuthError as exc:
            if cache_has_windows:
                return {
                    "instance_id": instance_id,
                    "display_name": display_name,
                    "signed_in": True,
                    "source": "t3_cache",
                    "account": email,
                    "plan": plan,
                    "five_hour": cache_limits["five_hour"],
                    "weekly": cache_limits["weekly"],
                }
            return {
                "instance_id": instance_id,
                "display_name": display_name,
                "signed_in": False,
                "source": "codex_api",
                "status": "Session expired — sign in with `codex login`",
                "account": email,
                "plan": plan,
                "five_hour": None,
                "weekly": None,
                "error": str(exc),
            }
        except Exception as exc:
            if cache_has_windows:
                return {
                    "instance_id": instance_id,
                    "display_name": display_name,
                    "signed_in": True,
                    "source": "t3_cache",
                    "account": email,
                    "plan": plan,
                    "five_hour": cache_limits["five_hour"],
                    "weekly": cache_limits["weekly"],
                }
            return {
                "instance_id": instance_id,
                "display_name": display_name,
                "signed_in": True,
                "source": "codex_api",
                "account": email,
                "plan": plan,
                "five_hour": None,
                "weekly": None,
                "error": str(exc),
            }

    if cache_has_windows:
        return {
            "instance_id": instance_id,
            "display_name": display_name,
            "signed_in": True,
            "source": "t3_cache",
            "account": email,
            "plan": plan,
            "five_hour": cache_limits["five_hour"],
            "weekly": cache_limits["weekly"],
        }

    if auth_info.get("auth_mode") == "api_key" or auth_info.get("api_key"):
        return {
            "instance_id": instance_id,
            "display_name": display_name,
            "signed_in": True,
            "source": "codex_auth",
            "status": "API key auth",
            "account": email,
            "plan": plan or "API",
            "five_hour": None,
            "weekly": None,
        }

    return {
        "instance_id": instance_id,
        "display_name": display_name,
        "signed_in": True,
        "source": "t3_cache",
        "status": cache_limits.get("unavailable") or "Usage unavailable",
        "account": email,
        "plan": plan,
        "five_hour": None,
        "weekly": None,
    }


# ---------------------------------------------------------------------------
# Aggregation & Formatting
# ---------------------------------------------------------------------------


def _default_bin(env_name: str, cmd_name: str, fallback: Path) -> str:
    val = os.environ.get(env_name)
    if val:
        return val
    found = shutil.which(cmd_name)
    if found:
        return found
    return str(fallback)


def collect_all_usage(
    *,
    opencode_bin: str | None = None,
    opencode_db: Path | str | None = None,
    antigravity_bin: str | None = None,
    kiro_bin: str | None = None,
    t3_tools_dir: Path | str | None = None,
    claude_creds: Path | None = None,
    anthropic_url: str | None = None,
    anthropic_token_url: str | None = None,
    deepseek_key: Path | None = None,
    deepseek_url: str | None = None,
    timeout: float = 20.0,
    t3_settings: Path | str | None = None,
    t3_providers_dir: Path | str | None = None,
    t3_kiro_providers_dir: Path | str | None = None,
    t3_codex_providers_dir: Path | str | None = None,
    t3_caches_dir: Path | str | None = None,
    default_codex_home: Path | str | None = None,
    claude_config: Path | None = None,
    claude_state: Path | None = None,
    agy_run_fn: Any = None,
    kiro_usage_url: str | None = None,
    kiro_urlopen_fn: Any = None,
    kiro_run_fn: Any = None,
    codex_usage_url: str | None = None,
    codex_urlopen_fn: Any = None,
) -> dict[str, Any]:
    home = Path.home()
    resolved_opencode = (
        opencode_bin
        if opencode_bin is not None
        else _default_bin("AI_USAGE_OPENCODE", "opencode", home / ".bun/bin/opencode")
    )
    resolved_agy_bin = resolve_antigravity_bin(antigravity_bin, t3_tools_dir=t3_tools_dir)
    resolved_kiro_bin = resolve_kiro_bin(kiro_bin)
    resolved_claude_creds = (
        claude_creds
        if claude_creds is not None
        else Path(os.environ.get("AI_USAGE_CLAUDE_CREDS", str(home / ".claude/.credentials.json"))).expanduser()
    )
    resolved_claude_cfg = (
        claude_config
        if claude_config is not None
        else Path(os.environ.get("AI_USAGE_CLAUDE_CONFIG", str(home / ".claude.json"))).expanduser()
    )
    resolved_claude_state = (
        claude_state
        if claude_state is not None
        else Path(
            os.environ.get("AI_USAGE_CLAUDE_STATE", str(home / ".cache/ai-usage/claude-state.json"))
        ).expanduser()
    )
    resolved_deepseek_key = (
        deepseek_key
        if deepseek_key is not None
        else Path(
            os.environ.get("AI_USAGE_DEEPSEEK_KEY", str(home / ".config/opencode/deepseek.key"))
        ).expanduser()
    )
    resolved_t3_settings = Path(
        os.path.expanduser(
            str(t3_settings if t3_settings is not None else os.environ.get("AI_USAGE_T3_SETTINGS", T3_SETTINGS_FILE))
        )
    )
    resolved_t3_providers = Path(
        os.path.expanduser(
            str(
                t3_providers_dir
                if t3_providers_dir is not None
                else os.environ.get("AI_USAGE_T3_PROVIDERS_DIR", T3_PROVIDERS_DIR)
            )
        )
    )
    resolved_t3_kiro_providers = Path(
        os.path.expanduser(
            str(
                t3_kiro_providers_dir
                if t3_kiro_providers_dir is not None
                else os.environ.get("AI_USAGE_T3_KIRO_PROVIDERS_DIR", T3_KIRO_PROVIDERS_DIR)
            )
        )
    )
    resolved_t3_codex_providers = Path(
        os.path.expanduser(
            str(
                t3_codex_providers_dir
                if t3_codex_providers_dir is not None
                else os.environ.get("AI_USAGE_T3_CODEX_PROVIDERS_DIR", T3_CODEX_PROVIDERS_DIR)
            )
        )
    )
    resolved_t3_caches = Path(
        os.path.expanduser(
            str(
                t3_caches_dir
                if t3_caches_dir is not None
                else os.environ.get("AI_USAGE_T3_CACHES_DIR", T3_CACHES_DIR)
            )
        )
    )
    resolved_codex_home = Path(
        os.path.expanduser(
            str(
                default_codex_home
                if default_codex_home is not None
                else os.environ.get("AI_USAGE_CODEX_HOME", DEFAULT_CODEX_HOME)
            )
        )
    )
    eff_anthropic_url = anthropic_url or os.environ.get("AI_USAGE_ANTHROPIC_URL", DEFAULT_ANTHROPIC_USAGE_URL)
    eff_anthropic_tok_url = anthropic_token_url or os.environ.get(
        "AI_USAGE_ANTHROPIC_TOKEN_URL", DEFAULT_ANTHROPIC_TOKEN_URL
    )
    eff_deepseek_url = deepseek_url or os.environ.get("AI_USAGE_DEEPSEEK_URL", DEFAULT_DEEPSEEK_BALANCE_URL)

    t3_instances = discover_t3_antigravity_instances(resolved_t3_settings, resolved_t3_providers)
    kiro_instances = discover_t3_kiro_instances(resolved_t3_settings, resolved_t3_kiro_providers)
    codex_instances = discover_t3_codex_instances(
        resolved_t3_settings,
        t3_codex_providers_dir=resolved_t3_codex_providers,
        t3_caches_dir=resolved_t3_caches,
        default_codex_home=resolved_codex_home,
    )

    def _run_t3_instance(inst: dict[str, Any]) -> dict[str, Any]:
        return fetch_t3_antigravity_instance_usage(
            inst,
            timeout=timeout,
            antigravity_bin=resolved_agy_bin,
            t3_tools_dir=t3_tools_dir,
            run_fn=agy_run_fn,
        )

    def _run_kiro_instance(inst: dict[str, Any]) -> dict[str, Any]:
        return fetch_t3_kiro_instance_usage(
            inst,
            timeout=timeout,
            kiro_bin=resolved_kiro_bin,
            usage_url=kiro_usage_url,
            urlopen_fn=kiro_urlopen_fn,
            run_fn=kiro_run_fn,
        )

    def _run_codex_instance(inst: dict[str, Any]) -> dict[str, Any]:
        return fetch_t3_codex_instance_usage(
            inst,
            timeout=timeout,
            usage_url=codex_usage_url,
            urlopen_fn=codex_urlopen_fn,
        )

    def _run_claude() -> dict[str, Any]:
        try:
            return fetch_claude_usage(
                creds_path=resolved_claude_creds,
                usage_url=eff_anthropic_url,
                token_url=eff_anthropic_tok_url,
                timeout=timeout,
                claude_config_path=resolved_claude_cfg,
                state_path=resolved_claude_state,
            )
        except _ClaudeAuthRevokedError as exc:
            err_res: dict[str, Any] = {
                "source": "oauth",
                "signed_in": False,
                "error": str(exc),
                "five_hour": None,
                "weekly": None,
            }
            account = _read_claude_account(resolved_claude_cfg)
            if account:
                err_res["account"] = account
            return err_res
        except Exception as exc:
            err_res = {
                "source": "oauth",
                "signed_in": _claude_has_credentials(resolved_claude_creds),
                "error": str(exc),
                "five_hour": None,
                "weekly": None,
            }
            account = _read_claude_account(resolved_claude_cfg)
            if account:
                err_res["account"] = account
            return err_res

    def _run_opencode() -> dict[str, Any]:
        try:
            return fetch_opencode_usage(
                deepseek_key_path=resolved_deepseek_key,
                deepseek_url=eff_deepseek_url,
                opencode_bin=resolved_opencode,
                opencode_db=opencode_db,
                timeout=min(timeout, 10.0),
            )
        except Exception as exc:
            return {"error": str(exc)}

    workers = max(3, len(t3_instances) + len(kiro_instances) + len(codex_instances) + 2)
    overall_budget = max(float(timeout) + 2.0, 2.0)
    pool = concurrent.futures.ThreadPoolExecutor(max_workers=workers)
    timed_out_any = False
    try:
        f_claude = pool.submit(_run_claude)
        f_oc = pool.submit(_run_opencode)
        f_instances = [(inst, pool.submit(_run_t3_instance, inst)) for inst in t3_instances]
        f_kiro_instances = [(inst, pool.submit(_run_kiro_instance, inst)) for inst in kiro_instances]
        f_codex_instances = [(inst, pool.submit(_run_codex_instance, inst)) for inst in codex_instances]

        all_futures = (
            [f_claude, f_oc]
            + [f for _, f in f_instances]
            + [f for _, f in f_kiro_instances]
            + [f for _, f in f_codex_instances]
        )
        _, not_done = concurrent.futures.wait(all_futures, timeout=overall_budget)
        timed_out_any = bool(not_done)

        def _collect_future(fut: concurrent.futures.Future, fallback: dict[str, Any]) -> dict[str, Any]:
            if fut.done():
                try:
                    return fut.result()
                except Exception as exc:
                    err_fb = dict(fallback)
                    err_fb["error"] = str(exc)
                    return err_fb
            fut.cancel()
            return fallback

        accounts = [
            _collect_future(
                f,
                {
                    "instance_id": str(inst.get("instance_id") or inst.get("id") or "antigravity"),
                    "display_name": str(inst.get("display_name") or inst.get("label") or "Antigravity"),
                    "signed_in": True,
                    "source": "cli_probe",
                    "account": _read_agy_token_email(Path(inst["token_path"])) if inst.get("token_path") else None,
                    "sections": {},
                    "error": f"Antigravity usage probe timed out after {timeout:.0f}s",
                },
            )
            for inst, f in f_instances
        ]
        kiro_accounts = [
            _collect_future(
                f,
                {
                    "instance_id": str(inst.get("instance_id") or inst.get("id") or "kiro"),
                    "display_name": str(inst.get("display_name") or inst.get("label") or "Kiro"),
                    "signed_in": True,
                    "source": "kiro_api",
                    "account": None,
                    "plan": None,
                    "monthly": None,
                    "credits": None,
                    "error": f"Kiro usage probe timed out after {timeout:.0f}s",
                },
            )
            for inst, f in f_kiro_instances
        ]
        codex_accounts = [
            _collect_future(
                f,
                {
                    "instance_id": str(inst.get("instance_id") or inst.get("id") or "codex"),
                    "display_name": str(inst.get("display_name") or inst.get("label") or "Codex"),
                    "signed_in": bool(inst.get("signed_in", False)),
                    "source": "codex_api",
                    "account": inst.get("email"),
                    "plan": None,
                    "five_hour": None,
                    "weekly": None,
                    "error": f"Codex usage probe timed out after {timeout:.0f}s",
                },
            )
            for inst, f in f_codex_instances
        ]
        claude_res = _collect_future(
            f_claude,
            {
                "source": "oauth",
                "signed_in": _claude_has_credentials(resolved_claude_creds),
                "account": _read_claude_account(resolved_claude_cfg),
                "error": f"Claude usage probe timed out after {timeout:.0f}s",
                "five_hour": None,
                "weekly": None,
            },
        )
        oc_res = _collect_future(f_oc, {"error": f"OpenCode usage probe timed out after {timeout:.0f}s"})

        if accounts:
            primary = next(
                (a for a in accounts if a.get("signed_in") and not a.get("error") and a.get("sections")),
                accounts[0],
            )
            out: dict[str, Any] = {
                "antigravity": primary,
                "antigravity_accounts": accounts,
                "claude": claude_res,
                "opencode": oc_res,
            }
        else:
            out = {
                "antigravity": {"error": "no T3 Antigravity instances configured", "sections": {}},
                "antigravity_accounts": [],
                "claude": claude_res,
                "opencode": oc_res,
            }
        if kiro_accounts:
            primary_kiro = next(
                (a for a in kiro_accounts if a.get("signed_in") and not a.get("error") and a.get("credits")),
                kiro_accounts[0],
            )
            out["kiro"] = primary_kiro
            out["kiro_accounts"] = kiro_accounts
        else:
            out["kiro_accounts"] = []
        if codex_accounts:
            primary_codex = next(
                (
                    a
                    for a in codex_accounts
                    if a.get("signed_in") and not a.get("error") and (a.get("five_hour") or a.get("weekly"))
                ),
                codex_accounts[0],
            )
            out["codex"] = primary_codex
            out["codex_accounts"] = codex_accounts
        else:
            out["codex_accounts"] = []
        return out
    finally:
        pool.shutdown(wait=not timed_out_any, cancel_futures=True)


def _short_err(err: str, max_len: int = 80) -> str:
    s = " ".join((err or "unknown error").split())
    return s[: max_len - 1] + "…" if len(s) > max_len else s


def _fmt_agy_inline(limit: dict[str, Any] | None) -> str | None:
    if not _limit_has_data(limit):
        return None
    assert limit is not None
    pct = _fmt_pct(float(limit["remaining_pct"]))
    ref = limit.get("refreshes_in")
    if ref:
        return f"{pct} ({ref})"
    status = str(limit.get("status") or "").strip()
    if status and status.lower() != "quota available":
        return f"{pct} ({status})"
    return pct


def _fmt_claude_line(label: str, entry: dict[str, Any] | None) -> str | None:
    if not _limit_has_data(entry):
        return None
    assert entry is not None
    rem = _fmt_pct(float(entry["remaining_pct"]))
    used = _fmt_pct(float(entry["used_pct"]))
    ref = entry.get("refreshes_in")
    if ref:
        return f"  {label}: {rem} left ({used} used · {ref})"
    return f"  {label}: {rem} left ({used} used)"


def _format_agy_sections_lines(agy: dict[str, Any], indent: str = "  ") -> list[str]:
    sections = agy.get("sections") or {}
    lines: list[str] = []
    ordered_keys = list(AGY_SECTION_ORDER) + [k for k in sections if k not in AGY_SECTION_ORDER]
    for key in ordered_keys:
        sec = sections.get(key)
        if not isinstance(sec, dict):
            continue
        label = sec.get("label") or sec.get("name") or key
        parts: list[str] = []
        five = _fmt_agy_inline(sec.get("five_hour"))
        wk = _fmt_agy_inline(sec.get("weekly"))
        if five:
            parts.append(f"5h {five}")
        if wk:
            parts.append(f"wk {wk}")
        if parts:
            lines.append(f"{indent}{label}: {' · '.join(parts)}")
    return lines


def format_usage_summary(report: dict[str, Any]) -> str:
    """Format combined usage report into a compact phone-friendly summary."""
    blocks: list[str] = []

    agy_accounts = report.get("antigravity_accounts")
    if isinstance(agy_accounts, list) and agy_accounts:
        lines = ["Antigravity:"]
        for acc in agy_accounts:
            if not isinstance(acc, dict):
                continue
            name = str(acc.get("display_name") or acc.get("instance_id") or "Antigravity")
            email = acc.get("account")
            acc_label = f"{name} ({email})" if email else name
            if acc.get("signed_in") is False:
                status = str(acc.get("status") or "not signed in")
                lines.append(f"  {acc_label}: {status}")
            elif acc.get("error"):
                lines.append(f"  {acc_label}: error ({_short_err(str(acc['error']))})")
            else:
                sec_lines = _format_agy_sections_lines(acc, indent="    ")
                if sec_lines:
                    lines.append(f"  {acc_label}:")
                    lines.extend(sec_lines)
                else:
                    lines.append(f"  {acc_label}: n/a")
        blocks.append("\n".join(lines) if len(lines) > 1 else "Antigravity: n/a")
    else:
        agy = report.get("antigravity") or {}
        if agy.get("error"):
            blocks.append(f"Antigravity: error ({_short_err(str(agy['error']))})")
        else:
            sec_lines = _format_agy_sections_lines(agy, indent="  ")
            blocks.append("\n".join(["Antigravity:", *sec_lines]) if sec_lines else "Antigravity: n/a")

    claude = report.get("claude") or {}
    if claude.get("rate_limited"):
        status = str(claude.get("status") or claude.get("error") or "Rate limited")
        l5 = _fmt_claude_line("5h", claude.get("five_hour"))
        lw = _fmt_claude_line("Weekly", claude.get("weekly"))
        if l5 or lw:
            lines = [f"Claude Code ({status}):"]
            if l5:
                lines.append(l5)
            if lw:
                lines.append(lw)
            blocks.append("\n".join(lines))
        else:
            blocks.append(f"Claude Code: {status}")
    elif claude.get("error"):
        blocks.append(f"Claude Code: error ({_short_err(str(claude['error']))})")
    elif claude.get("signed_in") is False:
        blocks.append(f"Claude Code: {claude.get('status') or 'not signed in'}")
    else:
        lines = ["Claude Code:"]
        l5 = _fmt_claude_line("5h", claude.get("five_hour"))
        lw = _fmt_claude_line("Weekly", claude.get("weekly"))
        if l5:
            lines.append(l5)
        if lw:
            lines.append(lw)
        blocks.append("\n".join(lines) if len(lines) > 1 else "Claude Code: n/a")

    oc = report.get("opencode") or {}
    if oc.get("error"):
        blocks.append(f"OpenCode: error ({_short_err(str(oc['error']))})")
    else:
        lines = ["OpenCode:"]
        gap = oc.get("google_ai_plan")
        if isinstance(gap, dict):
            plan_name = str(gap.get("plan") or GOOGLE_AI_PLAN_DISPLAY_NAME)
            gap_acct = gap.get("account")
            gap_label = f"{plan_name} ({gap_acct})" if gap_acct else plan_name
            status_str = "connected" if gap.get("connected") else "disconnected"
            w7 = gap.get("seven_day") if isinstance(gap.get("seven_day"), dict) else {}
            w30 = gap.get("monthly") if isinstance(gap.get("monthly"), dict) else {}
            m7 = int(w7.get("messages") or 0)
            m30 = int(w30.get("messages") or 0)
            if m30 > 0 or m7 > 0:
                s7 = int(w7.get("sessions") or 0)
                t7 = int((w7.get("tokens") or {}).get("total") or 0)
                s30 = int(w30.get("sessions") or 0)
                t30 = int((w30.get("tokens") or {}).get("total") or 0)
                lines.append(
                    f"  {gap_label}: {status_str} · 7d {s7} sess/{m7} msgs/{_fmt_compact_tokens(t7)} tok"
                    f" · 30d {s30} sess/{m30} msgs/{_fmt_compact_tokens(t30)} tok"
                )
            else:
                lines.append(f"  {gap_label}: {status_str} · 0 msgs (30d pilot)")

        ds = oc.get("deepseek") or {}
        if ds.get("error"):
            lines.append(f"  DeepSeek: error ({_short_err(str(ds['error']))})")
        elif "total_balance" in ds:
            cur = ds.get("currency", "USD")
            bal = float(ds["total_balance"])
            sym = "$" if cur == "USD" else ""
            suffix = f" {cur}" if cur != "USD" else ""
            lines.append(f"  DeepSeek: {sym}{bal:.2f}{suffix}")
        else:
            lines.append("  DeepSeek: n/a")

        zen = oc.get("zen") or {}
        if zen.get("status") == "ok":
            days = zen.get("days", 7)
            sess = zen.get("sessions", 0)
            msgs = zen.get("messages", 0)
            cost = zen.get("total_cost", "$0.00")
            zen_msgs = zen.get("zen_messages")
            extra = f" (Zen {zen_msgs})" if zen_msgs else ""
            lines.append(f"  Zen ({days}d): {sess} sess · {msgs} msgs{extra} · {cost}")
        elif zen.get("error"):
            lines.append(f"  Zen: n/a ({_short_err(str(zen['error']))})")
        else:
            lines.append("  Zen: n/a")
        blocks.append("\n".join(lines))

    kiro_accounts = report.get("kiro_accounts")
    if isinstance(kiro_accounts, list) and kiro_accounts:
        lines = ["Kiro:"]
        for acc in kiro_accounts:
            if not isinstance(acc, dict):
                continue
            name = str(acc.get("display_name") or acc.get("instance_id") or "Kiro")
            email = acc.get("account")
            acc_label = f"{name} ({email})" if email else name
            if acc.get("signed_in") is False:
                status = str(acc.get("status") or "not signed in")
                lines.append(f"  {acc_label}: {status}")
            elif acc.get("error"):
                lines.append(f"  {acc_label}: error ({_short_err(str(acc['error']))})")
            else:
                cred = acc.get("credits") if isinstance(acc.get("credits"), dict) else None
                monthly = acc.get("monthly") if isinstance(acc.get("monthly"), dict) else None
                if cred and cred.get("limit"):
                    rem = float(cred.get("remaining") or 0.0)
                    lim = float(cred.get("limit") or 0.0)
                    pct_str = _fmt_pct(float(monthly["remaining_pct"])) if _limit_has_data(monthly) else ""
                    rem_s = f"{rem:.0f}" if rem.is_integer() else f"{rem:.1f}"
                    lim_s = f"{lim:.0f}" if lim.is_integer() else f"{lim:.1f}"
                    parts = [f"{rem_s}/{lim_s} credits"]
                    if pct_str:
                        parts[0] = f"{pct_str} left ({rem_s}/{lim_s})"
                    bonus_rem = float(cred.get("bonus_remaining") or 0.0)
                    if bonus_rem > 0:
                        b_s = f"{bonus_rem:.0f}" if bonus_rem.is_integer() else f"{bonus_rem:.1f}"
                        parts.append(f"+{b_s} bonus")
                    plan = cred.get("plan")
                    if plan:
                        parts.append(str(plan))
                    lines.append(f"  {acc_label}: {' · '.join(parts)}")
                else:
                    lines.append(f"  {acc_label}: n/a")
        blocks.append("\n".join(lines) if len(lines) > 1 else "Kiro: n/a")

    codex_accounts = report.get("codex_accounts")
    if isinstance(codex_accounts, list) and codex_accounts:
        lines = ["Codex:"]
        for acc in codex_accounts:
            if not isinstance(acc, dict):
                continue
            name = str(acc.get("display_name") or acc.get("instance_id") or "Codex")
            email = acc.get("account")
            acc_label = f"{name} ({email})" if email else name
            if acc.get("signed_in") is False:
                status = str(acc.get("status") or "not signed in")
                lines.append(f"  {acc_label}: {status}")
            elif acc.get("error"):
                lines.append(f"  {acc_label}: error ({_short_err(str(acc['error']))})")
            else:
                parts = []
                l5 = _fmt_agy_inline(acc.get("five_hour"))
                lw = _fmt_agy_inline(acc.get("weekly"))
                if l5:
                    parts.append(f"5h {l5}")
                if lw:
                    parts.append(f"Weekly {lw}")
                plan = acc.get("plan")
                if plan:
                    parts.append(str(plan))
                if parts:
                    lines.append(f"  {acc_label}: {' · '.join(parts)}")
                elif acc.get("status"):
                    lines.append(f"  {acc_label}: {acc['status']}")
                else:
                    lines.append(f"  {acc_label}: n/a")
        blocks.append("\n".join(lines) if len(lines) > 1 else "Codex: n/a")

    return "\n\n".join(blocks)


def _any_succeeded(report: dict[str, Any]) -> bool:
    for acc in report.get("antigravity_accounts") or []:
        if isinstance(acc, dict) and not acc.get("error") and (acc.get("sections") or {}):
            return True
    for acc in report.get("kiro_accounts") or []:
        if isinstance(acc, dict) and not acc.get("error") and (acc.get("credits") or acc.get("monthly")):
            return True
    for acc in report.get("codex_accounts") or []:
        if isinstance(acc, dict) and not acc.get("error") and (acc.get("five_hour") or acc.get("weekly")):
            return True
    agy = report.get("antigravity") or {}
    if not agy.get("error") and (agy.get("sections") or {}):
        return True
    claude = report.get("claude") or {}
    if not claude.get("error") and (claude.get("five_hour") or claude.get("weekly")):
        return True
    oc = report.get("opencode") or {}
    if not oc.get("error"):
        ds = oc.get("deepseek") or {}
        zen = oc.get("zen") or {}
        gap = oc.get("google_ai_plan") if isinstance(oc.get("google_ai_plan"), dict) else {}
        if (
            (not ds.get("error") and "total_balance" in ds)
            or zen.get("status") == "ok"
            or bool(gap.get("connected"))
        ):
            return True
    return False


def main(argv: list[str] | None = None) -> int:
    home = Path.home()
    parser = argparse.ArgumentParser(
        prog="ai-usage",
        description="Check quota/usage across Antigravity, Claude Code, and OpenCode.",
    )
    parser.add_argument("--json", action="store_true", dest="as_json", help="Output JSON.")
    parser.add_argument(
        "--timeout",
        type=float,
        default=float(os.environ.get("AI_USAGE_TIMEOUT", "25")),
        help="Per-provider timeout in seconds (default: 25).",
    )
    parser.add_argument(
        "--antigravity-bin",
        default=os.environ.get("AI_USAGE_ANTIGRAVITY_BIN"),
        help="Path to the Antigravity CLI executable (defaults to T3 managed binary).",
    )
    parser.add_argument(
        "--opencode",
        default=_default_bin("AI_USAGE_OPENCODE", "opencode", home / ".bun/bin/opencode"),
    )
    parser.add_argument(
        "--claude-creds",
        default=os.environ.get("AI_USAGE_CLAUDE_CREDS", str(home / ".claude/.credentials.json")),
    )
    parser.add_argument(
        "--deepseek-key",
        default=os.environ.get(
            "AI_USAGE_DEEPSEEK_KEY", str(home / ".config/opencode/deepseek.key")
        ),
    )
    parser.add_argument(
        "--t3-settings",
        default=os.environ.get("AI_USAGE_T3_SETTINGS", T3_SETTINGS_FILE),
    )
    parser.add_argument(
        "--t3-providers-dir",
        default=os.environ.get("AI_USAGE_T3_PROVIDERS_DIR", T3_PROVIDERS_DIR),
    )
    parser.add_argument(
        "--t3-kiro-providers-dir",
        default=os.environ.get("AI_USAGE_T3_KIRO_PROVIDERS_DIR", T3_KIRO_PROVIDERS_DIR),
    )
    parser.add_argument(
        "--t3-codex-providers-dir",
        default=os.environ.get("AI_USAGE_T3_CODEX_PROVIDERS_DIR", T3_CODEX_PROVIDERS_DIR),
    )
    parser.add_argument(
        "--t3-caches-dir",
        default=os.environ.get("AI_USAGE_T3_CACHES_DIR", T3_CACHES_DIR),
    )
    parser.add_argument(
        "--codex-home",
        default=os.environ.get("AI_USAGE_CODEX_HOME", DEFAULT_CODEX_HOME),
    )
    parser.add_argument(
        "--kiro-bin",
        default=os.environ.get("AI_USAGE_KIRO_BIN"),
        help="Path to the kiro-cli executable (optional fallback for token refresh).",
    )
    parser.add_argument(
        "--claude-config",
        default=os.environ.get("AI_USAGE_CLAUDE_CONFIG", str(home / ".claude.json")),
    )
    parser.add_argument(
        "--claude-state",
        default=os.environ.get(
            "AI_USAGE_CLAUDE_STATE", str(home / ".cache/ai-usage/claude-state.json")
        ),
    )
    args = parser.parse_args(argv)

    report = collect_all_usage(
        opencode_bin=args.opencode,
        antigravity_bin=args.antigravity_bin,
        kiro_bin=args.kiro_bin,
        claude_creds=Path(args.claude_creds).expanduser(),
        deepseek_key=Path(args.deepseek_key).expanduser(),
        timeout=args.timeout,
        t3_settings=Path(args.t3_settings).expanduser() if args.t3_settings else None,
        t3_providers_dir=Path(args.t3_providers_dir).expanduser() if args.t3_providers_dir else None,
        t3_kiro_providers_dir=Path(args.t3_kiro_providers_dir).expanduser() if args.t3_kiro_providers_dir else None,
        t3_codex_providers_dir=Path(args.t3_codex_providers_dir).expanduser() if args.t3_codex_providers_dir else None,
        t3_caches_dir=Path(args.t3_caches_dir).expanduser() if args.t3_caches_dir else None,
        default_codex_home=Path(args.codex_home).expanduser() if args.codex_home else None,
        claude_config=Path(args.claude_config).expanduser() if args.claude_config else None,
        claude_state=Path(args.claude_state).expanduser() if args.claude_state else None,
    )

    if args.as_json:
        print(json.dumps(report, indent=2))
    else:
        print(format_usage_summary(report))
    return 0 if _any_succeeded(report) else 1


if __name__ == "__main__":
    raise SystemExit(main())
