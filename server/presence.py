"""Home/Away presence state machine with 5-minute away hysteresis.

Detects whether Ayush is home using LAN ARP (`ip neigh` / `/proc/net/arp`) and
ICMP ping probes against a configurable phone IP and/or MAC address, plus
manual/app hints via `POST /pc/api/presence/hint`.

Key invariants:
- Never false-flips to `away` on brief Android Doze drops: a confirmed `home`
  state requires `away_hysteresis_sec` (default 300 s = 5 minutes) of continuous
  missed probes before transitioning to `away`.
- Starts in `unknown` (never falsely `away`) when no phone IP/MAC is configured,
  so Echo alerts are never unexpectedly silenced before configuration.
- Exposes `on_away` and `on_welcome_home` hooks (welcome-home fires when
  returning after >= `welcome_away_min_sec`, default 30 minutes).
"""

from __future__ import annotations

import ipaddress
import json
import os
import subprocess
import threading
import time
from typing import Any, Callable


DEFAULT_CONF_DIR = os.path.expanduser("~/.config/pc-control")
DEFAULT_CONFIG_PATH = os.path.join(DEFAULT_CONF_DIR, "presence-config.json")

DEFAULT_POLL_INTERVAL_SEC = 30.0
DEFAULT_AWAY_HYSTERESIS_SEC = 300.0  # 5 minutes — absorbs Android Doze
DEFAULT_WELCOME_AWAY_MIN_SEC = 1800.0  # 30 minutes away before welcome-home hook
DEFAULT_PING_TIMEOUT_SEC = 1.0

_ACTIVE_NEIGH_STATES = frozenset({"PERMANENT", "REACHABLE", "DELAY"})
_RESOLVABLE_NEIGH_STATES = frozenset({"PERMANENT", "REACHABLE", "DELAY", "PROBE", "STALE"})


def normalize_mac(mac: Any) -> str | None:
    if not isinstance(mac, str):
        return None
    cleaned = mac.strip().lower().replace("-", ":")
    parts = cleaned.split(":")
    if len(parts) != 6 or any(len(p) != 2 for p in parts):
        return None
    try:
        bytes.fromhex("".join(parts))
    except ValueError:
        return None
    return ":".join(parts)


def is_valid_ipv4(value: Any) -> bool:
    if not isinstance(value, str):
        return False
    try:
        ipaddress.IPv4Address(value.strip())
        return True
    except (ValueError, ipaddress.AddressValueError):
        return False


def parse_ip_neigh(output: str) -> list[dict[str, str]]:
    """Parse `ip neigh show` output into records `{ip, mac, state, dev}`."""
    rows: list[dict[str, str]] = []
    if not output:
        return rows
    for raw_line in output.splitlines():
        tokens = raw_line.strip().split()
        if len(tokens) < 4:
            continue
        ip = tokens[0]
        if not is_valid_ipv4(ip):
            continue
        dev = ""
        mac = ""
        if "dev" in tokens:
            idx = tokens.index("dev")
            if idx + 1 < len(tokens):
                dev = tokens[idx + 1]
        if "lladdr" in tokens:
            idx = tokens.index("lladdr")
            if idx + 1 < len(tokens):
                mac = normalize_mac(tokens[idx + 1]) or ""
        state = tokens[-1].upper()
        rows.append({"ip": ip, "mac": mac, "state": state, "dev": dev})
    return rows


def parse_proc_arp(content: str) -> list[dict[str, str]]:
    """Parse `/proc/net/arp` into records `{ip, mac, flags, dev}`."""
    rows: list[dict[str, str]] = []
    if not content:
        return rows
    for line in content.splitlines()[1:]:
        parts = line.split()
        if len(parts) < 4:
            continue
        ip = parts[0]
        if not is_valid_ipv4(ip):
            continue
        mac = normalize_mac(parts[3]) or ""
        if not mac or mac == "00:00:00:00:00:00":
            continue
        flags = parts[2]
        dev = parts[5] if len(parts) >= 6 else ""
        rows.append({"ip": ip, "mac": mac, "flags": flags, "dev": dev})
    return rows


def default_presence_config() -> dict[str, Any]:
    return {
        "enabled": True,
        "phone_name": "Ayush's S23 Ultra",
        "phone_ip": "",
        "phone_mac": "",
        "interface": "",
        "poll_interval_sec": DEFAULT_POLL_INTERVAL_SEC,
        "away_hysteresis_sec": DEFAULT_AWAY_HYSTERESIS_SEC,
        "welcome_away_min_sec": DEFAULT_WELCOME_AWAY_MIN_SEC,
    }


def _atomic_write_json(path: str, data: dict[str, Any], mode: int = 0o600) -> None:
    parent = os.path.dirname(os.path.abspath(path))
    os.makedirs(parent, mode=0o700, exist_ok=True)
    tmp = f"{path}.tmp.{os.getpid()}.{threading.get_ident()}"
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, mode)
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as f:
            json.dump(data, f, indent=2, ensure_ascii=False)
            f.write("\n")
        os.chmod(tmp, mode)
        os.replace(tmp, path)
    finally:
        if os.path.exists(tmp):
            try:
                os.unlink(tmp)
            except OSError:
                pass


def _load_json_dict(path: str) -> dict[str, Any] | None:
    try:
        with open(path, encoding="utf-8") as f:
            raw = json.load(f)
        return raw if isinstance(raw, dict) else None
    except (OSError, ValueError):
        return None


def _merge_config(raw: dict[str, Any] | None) -> dict[str, Any]:
    cfg = default_presence_config()
    if not isinstance(raw, dict):
        return cfg
    if isinstance(raw.get("enabled"), bool):
        cfg["enabled"] = raw["enabled"]
    for k in ("phone_name", "interface"):
        if isinstance(raw.get(k), str):
            cfg[k] = raw[k].strip()
    if isinstance(raw.get("phone_ip"), str):
        ip = raw["phone_ip"].strip()
        cfg["phone_ip"] = ip if (not ip or is_valid_ipv4(ip)) else ""
    if isinstance(raw.get("phone_mac"), str):
        mac = raw["phone_mac"].strip()
        cfg["phone_mac"] = (normalize_mac(mac) or "") if mac else ""
    for k, lo, hi in (
        ("poll_interval_sec", 5.0, 600.0),
        ("away_hysteresis_sec", 30.0, 3600.0),
        ("welcome_away_min_sec", 60.0, 86400.0),
    ):
        if k in raw:
            try:
                val = float(raw[k])
                if lo <= val <= hi:
                    cfg[k] = val
            except (TypeError, ValueError):
                pass
    return cfg


class PresenceEngine:
    """Thread-safe Home/Away state machine backed by LAN ARP/ICMP probes and hints."""

    def __init__(
        self,
        *,
        config_path: str | None = None,
        now_fn: Callable[[], float] | None = None,
        probe_fn: Callable[[dict[str, Any]], dict[str, Any]] | None = None,
        run_fn: Callable[..., Any] | None = None,
        read_arp_fn: Callable[[], str] | None = None,
        on_away: Callable[[dict[str, Any]], None] | None = None,
        on_welcome_home: Callable[[dict[str, Any]], None] | None = None,
        sync_hooks: bool = False,
    ) -> None:
        self.config_path = os.path.expanduser(
            config_path or os.environ.get("PCAPI_PRESENCE_CONFIG", DEFAULT_CONFIG_PATH)
        )
        self._now_fn = now_fn or time.time
        self._probe_fn = probe_fn
        self._run_fn = run_fn or subprocess.run
        self._read_arp_fn = read_arp_fn or self._default_read_proc_arp
        self._sync_hooks = sync_hooks

        self._lock = threading.RLock()
        self._away_hooks: list[Callable[[dict[str, Any]], None]] = []
        self._welcome_hooks: list[Callable[[dict[str, Any]], None]] = []
        if on_away is not None:
            self._away_hooks.append(on_away)
        if on_welcome_home is not None:
            self._welcome_hooks.append(on_welcome_home)

        self._state: str = "unknown"  # "home" | "away" | "unknown"
        self._state_since: float = self._now_fn()
        self._last_seen_at: float | None = None
        self._first_missed_at: float | None = None
        self._away_since: float | None = None
        self._last_probe_at: float | None = None
        self._last_probe_result: dict[str, Any] | None = None
        self._last_source: str = "init"
        self._last_transition: dict[str, Any] | None = None
        self._consecutive_misses: int = 0

        self._stop_event = threading.Event()
        self._thread: threading.Thread | None = None

    @staticmethod
    def _default_read_proc_arp() -> str:
        try:
            with open("/proc/net/arp", encoding="utf-8") as f:
                return f.read()
        except OSError:
            return ""

    # ------------------------------------------------------------------ config & hooks

    def load_config(self) -> dict[str, Any]:
        return _merge_config(_load_json_dict(self.config_path))

    def save_config(self, patch: dict[str, Any]) -> tuple[int, dict[str, Any]]:
        if not isinstance(patch, dict):
            return 400, {"ok": False, "error": "config must be an object"}
        with self._lock:
            cur = _load_json_dict(self.config_path) or {}
            merged = dict(cur)
            if "phone_ip" in patch:
                raw_ip = str(patch["phone_ip"] or "").strip()
                if raw_ip and not is_valid_ipv4(raw_ip):
                    return 400, {"ok": False, "error": f"invalid phone_ip: {raw_ip!r}"}
                merged["phone_ip"] = raw_ip
            if "phone_mac" in patch:
                raw_mac = str(patch["phone_mac"] or "").strip()
                if raw_mac and not normalize_mac(raw_mac):
                    return 400, {"ok": False, "error": f"invalid phone_mac: {raw_mac!r}"}
                merged["phone_mac"] = normalize_mac(raw_mac) if raw_mac else ""
            for k in ("phone_name", "interface"):
                if k in patch:
                    if not isinstance(patch[k], str):
                        return 400, {"ok": False, "error": f"{k} must be a string"}
                    merged[k] = patch[k].strip()
            if "enabled" in patch:
                if not isinstance(patch["enabled"], bool):
                    return 400, {"ok": False, "error": "enabled must be boolean"}
                merged["enabled"] = patch["enabled"]
            for k, lo, hi in (
                ("poll_interval_sec", 5.0, 600.0),
                ("away_hysteresis_sec", 30.0, 3600.0),
                ("welcome_away_min_sec", 60.0, 86400.0),
            ):
                if k in patch:
                    try:
                        val = float(patch[k])
                    except (TypeError, ValueError):
                        return 400, {"ok": False, "error": f"{k} must be numeric"}
                    if not (lo <= val <= hi):
                        return 400, {"ok": False, "error": f"{k} must be between {lo:g} and {hi:g}"}
                    merged[k] = val
            normalized = _merge_config(merged)
            _atomic_write_json(self.config_path, normalized, mode=0o600)
            return 200, {"ok": True, "config": normalized, "presence": self.status()}

    def register_on_away(self, fn: Callable[[dict[str, Any]], None]) -> None:
        with self._lock:
            self._away_hooks.append(fn)

    def register_on_welcome_home(self, fn: Callable[[dict[str, Any]], None]) -> None:
        with self._lock:
            self._welcome_hooks.append(fn)

    def _dispatch_hooks(self, hooks: list[Callable[[dict[str, Any]], None]], event: dict[str, Any]) -> None:
        if not hooks:
            return

        def _invoke() -> None:
            for fn in hooks:
                try:
                    fn(dict(event))
                except Exception:
                    pass

        if self._sync_hooks:
            _invoke()
        else:
            threading.Thread(target=_invoke, name="pcapi-presence-hook", daemon=True).start()

    # ------------------------------------------------------------------ LAN probing

    def _run_lan_probe(self, cfg: dict[str, Any]) -> dict[str, Any]:
        if self._probe_fn is not None:
            res = self._probe_fn(cfg)
            return res if isinstance(res, dict) else {"seen": bool(res), "method": "custom"}

        phone_ip = str(cfg.get("phone_ip") or "").strip()
        phone_mac = str(cfg.get("phone_mac") or "").strip()
        iface = str(cfg.get("interface") or "").strip()
        if not phone_ip and not phone_mac:
            return {"seen": None, "configured": False, "method": "unconfigured"}

        def _read_neigh() -> list[dict[str, str]]:
            cmd = ["ip", "neigh", "show"]
            if iface:
                cmd.extend(["dev", iface])
            try:
                p = self._run_fn(cmd, capture_output=True, text=True, timeout=3)
                if p.returncode == 0 and p.stdout:
                    return parse_ip_neigh(p.stdout)
            except Exception:
                pass
            return []

        neigh = _read_neigh()
        resolved_ip = phone_ip
        if not resolved_ip and phone_mac:
            for row in neigh:
                if row["mac"] == phone_mac and row["state"] in _RESOLVABLE_NEIGH_STATES:
                    resolved_ip = row["ip"]
                    break
            if not resolved_ip:
                for row in parse_proc_arp(self._read_arp_fn()):
                    if row["mac"] == phone_mac:
                        resolved_ip = row["ip"]
                        break

        ping_ok = False
        if resolved_ip:
            ping_cmd = ["ping", "-c", "1", "-W", str(int(max(1, DEFAULT_PING_TIMEOUT_SEC)))]
            if iface:
                ping_cmd.extend(["-I", iface])
            ping_cmd.append(resolved_ip)
            try:
                p = self._run_fn(ping_cmd, capture_output=True, text=True, timeout=3)
                ping_ok = p.returncode == 0
            except Exception:
                ping_ok = False

        # Re-read kernel neighbor cache after ping (ARP often replies even when ICMP is filtered)
        neigh_after = _read_neigh() if resolved_ip else neigh
        arp_active = False
        matched_ip = resolved_ip or None
        matched_state = ""

        for row in neigh_after:
            mac_match = bool(phone_mac and row["mac"] == phone_mac)
            ip_match = bool(resolved_ip and row["ip"] == resolved_ip)
            if (phone_mac and mac_match) or (not phone_mac and ip_match):
                matched_ip = row["ip"]
                matched_state = row["state"]
                if row["state"] in _ACTIVE_NEIGH_STATES:
                    arp_active = True
                    break

        seen = bool(ping_ok or arp_active)
        method = "icmp" if ping_ok else ("arp" if arp_active else "none")
        return {
            "seen": seen,
            "configured": True,
            "method": method,
            "ip": matched_ip,
            "arp_state": matched_state or None,
            "ping_ok": ping_ok,
            "arp_active": arp_active,
        }

    # ------------------------------------------------------------------ state machine

    def observe(self, seen: bool, *, source: str = "probe", detail: dict[str, Any] | None = None) -> dict[str, Any]:
        """Feed one presence observation (`seen=True|False`) into the hysteresis state machine."""
        cfg = self.load_config()
        hysteresis = float(cfg.get("away_hysteresis_sec", DEFAULT_AWAY_HYSTERESIS_SEC))
        welcome_min = float(cfg.get("welcome_away_min_sec", DEFAULT_WELCOME_AWAY_MIN_SEC))
        now = float(self._now_fn())

        away_event: dict[str, Any] | None = None
        welcome_event: dict[str, Any] | None = None
        away_hooks: list[Callable[[dict[str, Any]], None]] = []
        welcome_hooks: list[Callable[[dict[str, Any]], None]] = []

        with self._lock:
            self._last_probe_at = now
            if detail is not None:
                self._last_probe_result = dict(detail)

            if seen:
                prev_state = self._state
                prev_away_since = self._away_since
                self._last_seen_at = now
                self._first_missed_at = None
                self._consecutive_misses = 0
                self._last_source = source
                if prev_state != "home":
                    self._state = "home"
                    self._state_since = now
                    self._away_since = None
                    away_duration = (now - prev_away_since) if (prev_state == "away" and prev_away_since is not None) else 0.0
                    trans = {
                        "from": prev_state,
                        "to": "home",
                        "source": source,
                        "ts": now,
                        "away_duration_sec": round(away_duration, 1),
                    }
                    self._last_transition = trans
                    if prev_state == "away" and away_duration >= welcome_min:
                        welcome_event = dict(trans)
                        welcome_hooks = list(self._welcome_hooks)
            else:
                self._consecutive_misses += 1
                if self._first_missed_at is None:
                    self._first_missed_at = now

                if self._state == "home":
                    ref = self._last_seen_at if self._last_seen_at is not None else self._first_missed_at
                    missing_for = max(0.0, now - ref)
                    if missing_for >= hysteresis:
                        self._state = "away"
                        self._state_since = now
                        self._away_since = now
                        self._last_source = source
                        trans = {
                            "from": "home",
                            "to": "away",
                            "source": source,
                            "ts": now,
                            "missing_for_sec": round(missing_for, 1),
                        }
                        self._last_transition = trans
                        away_event = dict(trans)
                        away_hooks = list(self._away_hooks)
                elif self._state == "unknown":
                    missing_for = max(0.0, now - self._first_missed_at)
                    if missing_for >= hysteresis:
                        self._state = "away"
                        self._state_since = now
                        self._away_since = now
                        self._last_source = source
                        trans = {
                            "from": "unknown",
                            "to": "away",
                            "source": source,
                            "ts": now,
                            "missing_for_sec": round(missing_for, 1),
                        }
                        self._last_transition = trans
                        away_event = dict(trans)
                        away_hooks = list(self._away_hooks)

            snap = self.status()

        if away_event is not None:
            self._dispatch_hooks(away_hooks, away_event)
        if welcome_event is not None:
            self._dispatch_hooks(welcome_hooks, welcome_event)
        return snap

    def poll_once(self) -> dict[str, Any]:
        """Run one LAN probe cycle and update state if configured."""
        cfg = self.load_config()
        if not cfg.get("enabled", True):
            return self.status()
        res = self._run_lan_probe(cfg)
        seen = res.get("seen")
        if seen is None:
            with self._lock:
                self._last_probe_at = float(self._now_fn())
                self._last_probe_result = dict(res)
            return self.status()
        return self.observe(bool(seen), source=f"lan:{res.get('method', 'probe')}", detail=res)

    def handle_hint(self, body: Any) -> tuple[int, dict[str, Any]]:
        """Handle `POST /pc/api/presence/hint` with state hint, probe observation, or config update."""
        if not isinstance(body, dict):
            return 400, {"ok": False, "error": "request body must be a JSON object"}

        # Optional inline config update
        if isinstance(body.get("config"), dict):
            code, cfg_res = self.save_config(body["config"])
            if code != 200:
                return code, cfg_res
            if "state" not in body and "seen" not in body:
                return 200, cfg_res

        source = str(body.get("source") or "hint").strip()[:48] or "hint"

        if "seen" in body:
            if not isinstance(body["seen"], bool):
                return 400, {"ok": False, "error": "seen must be true or false"}
            snap = self.observe(body["seen"], source=source, detail={"seen": body["seen"], "method": source})
            return 200, {"ok": True, "presence": snap}

        raw_state = str(body.get("state") or "").strip().lower()
        if raw_state not in ("home", "away", "unknown"):
            return 400, {"ok": False, "error": "state must be 'home', 'away', or 'unknown' (or provide boolean 'seen' / 'config')"}

        if raw_state == "home":
            snap = self.observe(True, source=source, detail={"seen": True, "method": source})
            return 200, {"ok": True, "presence": snap}

        if raw_state == "unknown":
            now = float(self._now_fn())
            with self._lock:
                self._state = "unknown"
                self._state_since = now
                self._first_missed_at = None
                self._away_since = None
                self._consecutive_misses = 0
                self._last_source = source
                snap = self.status()
            return 200, {"ok": True, "presence": snap}

        # raw_state == "away"
        immediate = body.get("immediate")
        if immediate is None:
            immediate = True
        elif not isinstance(immediate, bool):
            return 400, {"ok": False, "error": "immediate must be boolean"}

        if not immediate:
            snap = self.observe(False, source=source, detail={"seen": False, "method": source})
            return 200, {"ok": True, "presence": snap}

        # Immediate away hint (manual or high-confidence app departure)
        now = float(self._now_fn())
        away_event: dict[str, Any] | None = None
        away_hooks: list[Callable[[dict[str, Any]], None]] = []
        with self._lock:
            prev = self._state
            self._state = "away"
            self._state_since = now
            self._away_since = now
            self._last_source = source
            self._first_missed_at = self._first_missed_at or now
            if prev != "away":
                trans = {
                    "from": prev,
                    "to": "away",
                    "source": source,
                    "ts": now,
                    "immediate": True,
                }
                self._last_transition = trans
                away_event = dict(trans)
                away_hooks = list(self._away_hooks)
            snap = self.status()

        if away_event is not None:
            self._dispatch_hooks(away_hooks, away_event)
        return 200, {"ok": True, "presence": snap}

    # ------------------------------------------------------------------ status & lifecycle

    def state(self) -> str:
        with self._lock:
            return self._state

    def status(self) -> dict[str, Any]:
        cfg = self.load_config()
        now = float(self._now_fn())
        hysteresis = float(cfg.get("away_hysteresis_sec", DEFAULT_AWAY_HYSTERESIS_SEC))
        configured = bool(cfg.get("phone_ip") or cfg.get("phone_mac"))

        with self._lock:
            cur_state = self._state
            last_seen = self._last_seen_at
            first_missed = self._first_missed_at
            away_since = self._away_since
            in_grace = False
            missing_for = 0.0
            away_in = None

            if cur_state == "home" and first_missed is not None:
                ref = last_seen if last_seen is not None else first_missed
                missing_for = max(0.0, now - ref)
                in_grace = True
                away_in = round(max(0.0, hysteresis - missing_for), 1)
            elif cur_state == "unknown" and first_missed is not None:
                missing_for = max(0.0, now - first_missed)
                in_grace = True
                away_in = round(max(0.0, hysteresis - missing_for), 1)

            return {
                "ok": True,
                "state": cur_state,
                "is_home": cur_state == "home",
                "is_away": cur_state == "away",
                "configured": configured,
                "enabled": bool(cfg.get("enabled", True)),
                "phone_name": cfg.get("phone_name") or "",
                "phone_ip": cfg.get("phone_ip") or None,
                "phone_mac": cfg.get("phone_mac") or None,
                "away_hysteresis_sec": hysteresis,
                "welcome_away_min_sec": float(cfg.get("welcome_away_min_sec", DEFAULT_WELCOME_AWAY_MIN_SEC)),
                "poll_interval_sec": float(cfg.get("poll_interval_sec", DEFAULT_POLL_INTERVAL_SEC)),
                "state_since": self._state_since,
                "last_seen_at": last_seen,
                "away_since": away_since,
                "away_duration_sec": round(max(0.0, now - away_since), 1) if (cur_state == "away" and away_since) else 0.0,
                "in_grace_window": in_grace,
                "missing_for_sec": round(missing_for, 1) if in_grace else 0.0,
                "away_in_sec": away_in,
                "consecutive_misses": self._consecutive_misses,
                "last_source": self._last_source,
                "last_probe_at": self._last_probe_at,
                "last_probe": dict(self._last_probe_result) if self._last_probe_result else None,
                "last_transition": dict(self._last_transition) if self._last_transition else None,
            }

    def start(self) -> "PresenceEngine":
        with self._lock:
            if self._thread is not None and self._thread.is_alive():
                return self
            self._stop_event.clear()

            def _loop() -> None:
                while not self._stop_event.is_set():
                    cfg = self.load_config()
                    if cfg.get("enabled", True) and (cfg.get("phone_ip") or cfg.get("phone_mac")):
                        try:
                            self.poll_once()
                        except Exception:
                            pass
                    interval = max(5.0, float(cfg.get("poll_interval_sec", DEFAULT_POLL_INTERVAL_SEC)))
                    self._stop_event.wait(timeout=interval)

            self._thread = threading.Thread(target=_loop, name="pcapi-presence", daemon=True)
            self._thread.start()
            return self

    def stop(self, timeout: float = 2.0) -> None:
        self._stop_event.set()
        with self._lock:
            t = self._thread
            self._thread = None
        if t is not None and t.is_alive():
            t.join(timeout=timeout)
