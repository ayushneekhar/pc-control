"""Direct-API AI quota & usage collector (Antigravity, Claude Code, OpenCode / DeepSeek).

Consolidates `ai-usage` into an importable stdlib module for `pc-api` (no subprocess fork)
and the thin `~/remote-pc/bin/ai-usage` CLI wrapper. Uses fast direct APIs only — zero tmux
screen scraping — and shares T3 Antigravity instance discovery from `t3client.py`.
"""

from __future__ import annotations

import argparse
import concurrent.futures
import datetime
import email.utils
import json
import math
import os
import re
import shutil
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from pathlib import Path
from typing import Any

from t3client import (
    T3_PROVIDERS_DIR,
    T3_SETTINGS_FILE,
    list_t3_antigravity_instances,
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

DEFAULT_ANTHROPIC_USAGE_URL = "https://api.anthropic.com/api/oauth/usage"
DEFAULT_ANTHROPIC_TOKEN_URL = "https://platform.claude.com/v1/oauth/token"
DEFAULT_ANTHROPIC_CLIENT_ID = "9d1c250a-e61b-44d9-88ed-5944d1962f5e"
DEFAULT_CLAUDE_RETRY_AFTER_S = 300
MAX_CLAUDE_RETRY_AFTER_S = 7200

DEFAULT_AGY_QUOTA_URL = "https://daily-cloudcode-pa.googleapis.com/v1internal:retrieveUserQuotaSummary"
DEFAULT_AGY_QUOTA_FALLBACK_URL = "https://cloudcode-pa.googleapis.com/v1internal:retrieveUserQuotaSummary"
DEFAULT_AGY_USER_AGENT = "antigravity/hub/2.24.0 (aidev_client; os_type=linux; arch=x64; cl=963137146)"
DEFAULT_GOOGLE_TOKEN_URL = "https://oauth2.googleapis.com/token"
AGY_OAUTH_CONFIG_FILE = os.environ.get(
    "PCAPI_AGY_OAUTH_CONFIG",
    os.path.join(os.path.expanduser("~"), ".config", "pc-control", "agy-oauth.json"),
)
DEFAULT_DEEPSEEK_BALANCE_URL = "https://api.deepseek.com/user/balance"


def _load_agy_oauth_client(config_file: str | Path | None = None) -> tuple[str, str]:
    cid = os.environ.get("AI_USAGE_AGY_CLIENT_ID", "").strip()
    csec = os.environ.get("AI_USAGE_AGY_CLIENT_SECRET", "").strip()
    if cid and csec:
        return cid, csec
    p = Path(os.path.expanduser(str(config_file if config_file is not None else AGY_OAUTH_CONFIG_FILE)))
    try:
        raw = json.loads(p.read_text(encoding="utf-8"))
        if isinstance(raw, dict):
            cid = cid or str(raw.get("client_id") or "").strip()
            csec = csec or str(raw.get("client_secret") or "").strip()
    except Exception:
        pass
    return cid, csec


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
# 1. Antigravity / Google AI Pro (direct Cloud Code API)
# ---------------------------------------------------------------------------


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


def parse_agy_quota_status(
    data: dict[str, Any],
    now: datetime.datetime | None = None,
) -> dict[str, Any]:
    """Parse Antigravity retrieveUserQuotaSummary / fetchQuotaStatus JSON."""
    if not isinstance(data, dict):
        raise ValueError("unexpected Antigravity quota response shape")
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

            frac = bucket.get("remainingFraction")
            if frac is None:
                continue
            rem = round(max(0.0, min(100.0, float(frac) * 100.0)), 2)
            used = round(max(0.0, 100.0 - rem), 2)
            reset_time = bucket.get("resetTime")
            resets_at = str(reset_time).strip() if isinstance(reset_time, str) and reset_time.strip() else None
            refreshes_in = format_duration_until(resets_at, now=now) if resets_at else None

            is_rolling_full = False
            if rem >= 100.0:
                if not resets_at or not bucket.get("description"):
                    is_rolling_full = True
                else:
                    reset_dt = _parse_iso_utc(resets_at)
                    if reset_dt is not None:
                        ref_now = now or datetime.datetime.now(datetime.timezone.utc)
                        if ref_now.tzinfo is None:
                            ref_now = ref_now.replace(tzinfo=datetime.timezone.utc)
                        expected_window_s = 5 * 3600 if limit_key == "five_hour" else 7 * 86400
                        if abs((reset_dt - ref_now).total_seconds() - expected_window_s) <= 60:
                            is_rolling_full = True

            if is_rolling_full:
                status = "Quota available"
                ref_out = None
            else:
                status = f"Refreshes in {refreshes_in}" if refreshes_in else (
                    str(bucket.get("description") or "").strip() or "Quota available"
                )
                ref_out = refreshes_in

            sec[limit_key] = {
                "remaining_pct": rem,
                "used_pct": used,
                "status": status,
                "refreshes_in": ref_out,
                "resets_at": resets_at,
            }

    if not sections:
        raise ValueError("no recognized quota groups in Antigravity response")

    return {"source": "api", "account": None, "sections": sections}


def _refresh_google_oauth_token_in_memory(
    refresh_token: str,
    *,
    token_url: str = DEFAULT_GOOGLE_TOKEN_URL,
    client_id: str | None = None,
    client_secret: str | None = None,
    timeout: float = 10.0,
) -> str:
    """Refresh Google OAuth access token in memory without modifying any files on disk."""
    cfg_cid, cfg_csec = _load_agy_oauth_client()
    eff_cid = client_id if client_id is not None else cfg_cid
    eff_csec = client_secret if client_secret is not None else cfg_csec
    if not eff_cid or not eff_csec:
        raise RuntimeError(f"Antigravity OAuth client credentials missing ({AGY_OAUTH_CONFIG_FILE})")
    form = urllib.parse.urlencode(
        {
            "client_id": eff_cid,
            "client_secret": eff_csec,
            "refresh_token": refresh_token,
            "grant_type": "refresh_token",
        }
    ).encode("utf-8")
    req = urllib.request.Request(
        token_url,
        data=form,
        headers={"Content-Type": "application/x-www-form-urlencoded"},
        method="POST",
    )
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            data = json.loads(resp.read().decode("utf-8", errors="replace"))
    except urllib.error.HTTPError as exc:
        err_body = exc.read().decode("utf-8", errors="replace")[:200]
        raise RuntimeError(
            redact(f"Google token refresh HTTP {exc.code}: {err_body}", refresh_token, eff_csec)
        ) from None
    except Exception as exc:
        raise RuntimeError(
            redact(f"Google token refresh failed: {exc}", refresh_token, eff_csec)
        ) from None
    new_access = str(data.get("access_token") or "").strip() if isinstance(data, dict) else ""
    if not new_access:
        raise RuntimeError("Google token refresh returned no access_token")
    return new_access


def _fetch_agy_api(
    token_path: Path,
    *,
    quota_url: str = DEFAULT_AGY_QUOTA_URL,
    quota_fallback_url: str | None = None,
    google_token_url: str = DEFAULT_GOOGLE_TOKEN_URL,
    client_id: str | None = None,
    client_secret: str | None = None,
    timeout: float = 10.0,
    now: datetime.datetime | None = None,
) -> dict[str, Any]:
    """Fetch Antigravity quota directly via Cloud Code API without writing to disk."""
    if not token_path.is_file():
        raise FileNotFoundError(f"Antigravity token file not found: {token_path}")
    raw = json.loads(token_path.read_text(encoding="utf-8"))
    if not isinstance(raw, dict):
        raise ValueError("unexpected Antigravity token file format")
    tok = raw.get("token") if isinstance(raw.get("token"), dict) else raw
    access_token = str(tok.get("access_token") or "").strip()
    refresh_token = str(tok.get("refresh_token") or "").strip()
    email = raw.get("id_token_email")
    email_str = str(email).strip() if isinstance(email, str) and email.strip() else None
    project_id = str(raw.get("project_id") or tok.get("project_id") or "").strip() or None

    if not access_token and not refresh_token:
        raise RuntimeError("Antigravity token file has no access_token or refresh_token")

    ref_now = now or datetime.datetime.now(datetime.timezone.utc)
    if ref_now.tzinfo is None:
        ref_now = ref_now.replace(tzinfo=datetime.timezone.utc)
    expiry_dt = _parse_iso_utc(tok.get("expiry"))
    refreshed = False

    if (
        not access_token or (expiry_dt is not None and expiry_dt <= ref_now + datetime.timedelta(seconds=60))
    ) and refresh_token:
        access_token = _refresh_google_oauth_token_in_memory(
            refresh_token,
            token_url=google_token_url,
            client_id=client_id,
            client_secret=client_secret,
            timeout=timeout,
        )
        refreshed = True

    resolved_fallback = quota_fallback_url
    if resolved_fallback is None and quota_url == DEFAULT_AGY_QUOTA_URL:
        resolved_fallback = DEFAULT_AGY_QUOTA_FALLBACK_URL
    urls = [quota_url]
    if resolved_fallback and resolved_fallback != quota_url:
        urls.append(resolved_fallback)

    def _call_quota(url: str, bearer: str) -> dict[str, Any]:
        if ":fetchQuotaStatus" in url:
            req = urllib.request.Request(
                url,
                headers={
                    "Authorization": f"Bearer {bearer}",
                    "Accept": "application/json",
                    "User-Agent": "antigravity/1.5.14 linux/amd64",
                },
                method="GET",
            )
        else:
            payload = {"project": project_id} if project_id else {}
            req = urllib.request.Request(
                url,
                data=json.dumps(payload).encode("utf-8"),
                headers={
                    "Authorization": f"Bearer {bearer}",
                    "Content-Type": "application/json",
                    "Accept": "application/json",
                    "User-Agent": DEFAULT_AGY_USER_AGENT,
                },
                method="POST",
            )
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return json.loads(resp.read().decode("utf-8", errors="replace"))

    last_err: str | None = None
    for url in urls:
        try:
            try:
                data = _call_quota(url, access_token)
            except urllib.error.HTTPError as exc:
                if exc.code == 401 and not refreshed and refresh_token:
                    access_token = _refresh_google_oauth_token_in_memory(
                        refresh_token,
                        token_url=google_token_url,
                        client_id=client_id,
                        client_secret=client_secret,
                        timeout=timeout,
                    )
                    refreshed = True
                    data = _call_quota(url, access_token)
                else:
                    raise
        except urllib.error.HTTPError as exc:
            err_body = exc.read().decode("utf-8", errors="replace")[:200]
            last_err = redact(
                f"Antigravity quota HTTP {exc.code}: {err_body}",
                access_token,
                refresh_token,
                client_secret,
            )
            continue
        except Exception as exc:
            last_err = redact(
                f"Antigravity quota request failed: {exc}",
                access_token,
                refresh_token,
                client_secret,
            )
            continue

        try:
            parsed = parse_agy_quota_status(data, now=now)
        except Exception as exc:
            last_err = redact(
                f"Antigravity quota parse failed: {exc}",
                access_token,
                refresh_token,
                client_secret,
            )
            continue

        if email_str:
            parsed["account"] = email_str
        return parsed

    raise RuntimeError(last_err or "Antigravity quota request failed")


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
    timeout: float = 12.0,
    agy_quota_url: str = DEFAULT_AGY_QUOTA_URL,
    agy_quota_fallback_url: str | None = None,
    google_token_url: str = DEFAULT_GOOGLE_TOKEN_URL,
) -> dict[str, Any]:
    """Fetch usage for one T3 Antigravity instance via direct Cloud Code API."""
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

    try:
        parsed_api = _fetch_agy_api(
            token_path,
            quota_url=agy_quota_url,
            quota_fallback_url=agy_quota_fallback_url,
            google_token_url=google_token_url,
            timeout=min(timeout, 12.0),
        )
        return {
            "instance_id": instance_id,
            "display_name": display_name,
            "signed_in": True,
            "source": "api",
            "account": parsed_api.get("account"),
            "sections": parsed_api.get("sections") or {},
        }
    except Exception as exc:
        return {
            "instance_id": instance_id,
            "display_name": display_name,
            "signed_in": True,
            "source": "api",
            "account": None,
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


def fetch_opencode_zen(opencode_bin: str | None, timeout: float = 10.0) -> dict[str, Any]:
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
    timeout: float = 10.0,
) -> dict[str, Any]:
    out: dict[str, Any] = {}
    try:
        out["deepseek"] = fetch_deepseek_balance(deepseek_key_path, deepseek_url, timeout=timeout)
    except Exception as exc:
        out["deepseek"] = {"error": str(exc)}
    out["zen"] = fetch_opencode_zen(opencode_bin, timeout=timeout)
    return out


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
    claude_creds: Path | None = None,
    anthropic_url: str | None = None,
    anthropic_token_url: str | None = None,
    agy_quota_url: str | None = None,
    agy_quota_fallback_url: str | None = None,
    google_token_url: str | None = None,
    deepseek_key: Path | None = None,
    deepseek_url: str | None = None,
    timeout: float = 15.0,
    t3_settings: Path | str | None = None,
    t3_providers_dir: Path | str | None = None,
    claude_config: Path | None = None,
    claude_state: Path | None = None,
) -> dict[str, Any]:
    home = Path.home()
    resolved_opencode = (
        opencode_bin
        if opencode_bin is not None
        else _default_bin("AI_USAGE_OPENCODE", "opencode", home / ".bun/bin/opencode")
    )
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
    eff_anthropic_url = anthropic_url or os.environ.get("AI_USAGE_ANTHROPIC_URL", DEFAULT_ANTHROPIC_USAGE_URL)
    eff_anthropic_tok_url = anthropic_token_url or os.environ.get(
        "AI_USAGE_ANTHROPIC_TOKEN_URL", DEFAULT_ANTHROPIC_TOKEN_URL
    )
    eff_agy_url = agy_quota_url or os.environ.get("AI_USAGE_AGY_QUOTA_URL", DEFAULT_AGY_QUOTA_URL)
    eff_agy_fb = (
        agy_quota_fallback_url
        if agy_quota_fallback_url is not None
        else (os.environ.get("AI_USAGE_AGY_QUOTA_FALLBACK_URL") or None)
    )
    eff_google_tok_url = google_token_url or os.environ.get("AI_USAGE_GOOGLE_TOKEN_URL", DEFAULT_GOOGLE_TOKEN_URL)
    eff_deepseek_url = deepseek_url or os.environ.get("AI_USAGE_DEEPSEEK_URL", DEFAULT_DEEPSEEK_BALANCE_URL)

    t3_instances = discover_t3_antigravity_instances(resolved_t3_settings, resolved_t3_providers)

    def _run_t3_instance(inst: dict[str, Any]) -> dict[str, Any]:
        return fetch_t3_antigravity_instance_usage(
            inst,
            timeout=timeout,
            agy_quota_url=eff_agy_url,
            agy_quota_fallback_url=eff_agy_fb,
            google_token_url=eff_google_tok_url,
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
                timeout=min(timeout, 10.0),
            )
        except Exception as exc:
            return {"error": str(exc)}

    workers = max(3, len(t3_instances) + 2)
    with concurrent.futures.ThreadPoolExecutor(max_workers=workers) as pool:
        f_claude = pool.submit(_run_claude)
        f_oc = pool.submit(_run_opencode)
        f_instances = [pool.submit(_run_t3_instance, inst) for inst in t3_instances]
        accounts = [f.result() for f in f_instances]
        if accounts:
            primary = next(
                (a for a in accounts if a.get("signed_in") and not a.get("error") and a.get("sections")),
                accounts[0],
            )
            return {
                "antigravity": primary,
                "antigravity_accounts": accounts,
                "claude": f_claude.result(),
                "opencode": f_oc.result(),
            }
        return {
            "antigravity": {"error": "no T3 Antigravity instances configured", "sections": {}},
            "antigravity_accounts": [],
            "claude": f_claude.result(),
            "opencode": f_oc.result(),
        }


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
    for key in AGY_SECTION_ORDER:
        sec = sections.get(key)
        if not isinstance(sec, dict):
            continue
        label = sec.get("label") or key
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

    return "\n\n".join(blocks)


def _any_succeeded(report: dict[str, Any]) -> bool:
    for acc in report.get("antigravity_accounts") or []:
        if isinstance(acc, dict) and not acc.get("error") and (acc.get("sections") or {}):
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
        if (not ds.get("error") and "total_balance" in ds) or zen.get("status") == "ok":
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
        default=float(os.environ.get("AI_USAGE_TIMEOUT", "15")),
        help="Per-provider timeout in seconds (default: 15).",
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
        claude_creds=Path(args.claude_creds).expanduser(),
        deepseek_key=Path(args.deepseek_key).expanduser(),
        timeout=args.timeout,
        t3_settings=Path(args.t3_settings).expanduser() if args.t3_settings else None,
        t3_providers_dir=Path(args.t3_providers_dir).expanduser() if args.t3_providers_dir else None,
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
