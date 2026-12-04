"""Lumio Arc 7 (Android TV) projector power control via Wake-on-LAN + ADB.

Verified hardware behavior (MediaTek m7332 / mt7663 Wi-Fi, network_wow=1 & network_wol=1):
- Power OFF: ADB KEYCODE_SLEEP -> Asleep -> deep STR standby (~60s later).
- Power ON (including from deep STR standby):
    1. Send standard WoL magic packet (FF*6 + MAC*16, UDP port 9) to subnet broadcast,
       255.255.255.255, and last-known IP.
    2. Poll <ip>:5555 up to ~10s, resolving current IP from `ip neigh` / `/proc/net/arp`
       by MAC (DHCP can change IP), falling back to persisted last-known IP.
    3. `adb connect <ip>:5555` -> `adb -s <ip>:5555 shell input keyevent KEYCODE_WAKEUP`
       (always with ADB_MDNS_OPENSCREEN=0 so platform-tools 35 never wedges).
"""

import ipaddress
import os
import re
import shutil
import socket
import subprocess
import threading
import time

DEFAULT_PROJECTOR_NAME = "Lumio Arc 7"
DEFAULT_PROJECTOR_MAC = "42:26:1c:59:68:4c"
DEFAULT_PROJECTOR_IP = "192.168.0.2"
DEFAULT_PROJECTOR_ADB_PORT = 5555
DEFAULT_PROJECTOR_JELLYFIN_PACKAGE = "com.neekhar.jellyfinprojectortv"
FALLBACK_PROJECTOR_JELLYFIN_PACKAGE = "org.jellyfin.androidtv"
DEFAULT_BROADCAST_ADDRS = ("192.168.0.255", "255.255.255.255")
DEFAULT_ADB_BINARY = os.path.expanduser(
    "~/remote-pc/platform-tools-35/platform-tools/adb"
)

_NEIGH_STATE_PRIORITY = {
    "PERMANENT": 4,
    "REACHABLE": 3,
    "DELAY": 2,
    "PROBE": 2,
    "STALE": 1,
}
_WAKEFULNESS_RE = re.compile(r"mWakefulness\s*=\s*(\w+)", re.IGNORECASE)
_SCREEN_STATE_RE = re.compile(r"mScreenState\s*=\s*(\w+)", re.IGNORECASE)


def normalize_mac(mac):
    """Return canonical lowercase colon-separated MAC or None if invalid."""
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


def build_wol_packet(mac):
    """Build a 102-byte Wake-on-LAN magic packet (6x 0xFF + 16x MAC)."""
    norm = normalize_mac(mac)
    if not norm:
        raise ValueError(f"invalid MAC address: {mac!r}")
    mac_bytes = bytes.fromhex(norm.replace(":", ""))
    return b"\xff" * 6 + mac_bytes * 16


def _is_valid_ipv4(value):
    if not isinstance(value, str):
        return False
    try:
        ipaddress.IPv4Address(value.strip())
        return True
    except (ValueError, ipaddress.AddressValueError):
        return False


def parse_ip_neigh_for_mac(output, target_mac):
    """Extract the best IPv4 address matching target_mac from `ip neigh` output."""
    norm_target = normalize_mac(target_mac)
    if not norm_target or not output:
        return None
    best_ip = None
    best_score = 0
    for raw_line in output.splitlines():
        tokens = raw_line.strip().split()
        if len(tokens) < 4:
            continue
        ip = tokens[0]
        if not _is_valid_ipv4(ip):
            continue
        try:
            ll_idx = tokens.index("lladdr")
        except ValueError:
            continue
        if ll_idx + 1 >= len(tokens):
            continue
        entry_mac = normalize_mac(tokens[ll_idx + 1])
        if entry_mac != norm_target:
            continue
        state = tokens[-1].upper()
        score = _NEIGH_STATE_PRIORITY.get(state, 0)
        if score <= 0:
            continue
        if score > best_score:
            best_score = score
            best_ip = ip
    return best_ip


def parse_proc_arp_for_mac(content, target_mac):
    """Extract an IPv4 address matching target_mac from `/proc/net/arp` text."""
    norm_target = normalize_mac(target_mac)
    if not norm_target or not content:
        return None
    lines = content.splitlines()
    for line in lines[1:]:
        parts = line.split()
        if len(parts) < 4:
            continue
        ip, _hw_type, flags, hw_addr = parts[0], parts[1], parts[2], parts[3]
        if flags.lower() == "0x0":
            continue
        if not _is_valid_ipv4(ip):
            continue
        if normalize_mac(hw_addr) == norm_target:
            return ip
    return None


def parse_wakefulness(dumpsys_output):
    """Parse `dumpsys power` or `dumpsys display` output -> 'on', 'asleep', or None."""
    if not dumpsys_output:
        return None
    m = _WAKEFULNESS_RE.search(dumpsys_output)
    if m:
        val = m.group(1).lower()
        if val == "awake":
            return "on"
        if val in ("asleep", "dozing", "dreaming"):
            return "asleep"
    m = _SCREEN_STATE_RE.search(dumpsys_output)
    if m:
        val = m.group(1).lower()
        if val == "on":
            return "on"
        if val in ("off", "doze", "doze_suspend"):
            return "asleep"
    return None


class ProjectorController:
    """Controls projector power state via WoL + ADB with MAC-based IP discovery."""

    def __init__(
        self,
        config_fn=None,
        save_config_fn=None,
        cache_ttl=5.0,
        wake_timeout=10.0,
        poll_interval=0.5,
        tcp_timeout=0.8,
        adb_timeout=4.0,
        arp_path="/proc/net/arp",
        subprocess_run=None,
        socket_factory=None,
        tcp_connect_fn=None,
        sleep_fn=None,
        monotonic_fn=None,
        time_fn=None,
    ):
        self._config_fn = config_fn or (lambda: {})
        self._save_config_fn = save_config_fn
        self.cache_ttl = float(cache_ttl)
        self.wake_timeout = float(wake_timeout)
        self.poll_interval = float(poll_interval)
        self.tcp_timeout = float(tcp_timeout)
        self.adb_timeout = float(adb_timeout)
        self.arp_path = arp_path
        self._subprocess_run = subprocess_run or subprocess.run
        self._socket_factory = socket_factory or socket.socket
        self._tcp_connect_fn = tcp_connect_fn or socket.create_connection
        self._sleep = sleep_fn or time.sleep
        self._monotonic = monotonic_fn or time.monotonic
        self._time = time_fn or time.time

        self._cache_lock = threading.Lock()
        self._power_lock = threading.Lock()
        self._cached_status = None  # (monotonic_ts, payload_dict)

    # ── Config helpers ────────────────────────────────────────────────────────

    def _settings(self):
        cfg = self._config_fn() or {}
        if not isinstance(cfg, dict):
            cfg = {}
        nested = cfg.get("projector")
        if not isinstance(nested, dict):
            nested = {}

        mac = normalize_mac(
            nested.get("mac")
            or cfg.get("projector_mac")
            or os.environ.get("PCAPI_PROJECTOR_MAC")
            or DEFAULT_PROJECTOR_MAC
        ) or DEFAULT_PROJECTOR_MAC

        raw_ip = (
            nested.get("ip")
            or cfg.get("projector_ip")
            or os.environ.get("PCAPI_PROJECTOR_IP")
            or DEFAULT_PROJECTOR_IP
        )
        ip = raw_ip.strip() if _is_valid_ipv4(raw_ip) else DEFAULT_PROJECTOR_IP

        name = str(
            nested.get("name")
            or cfg.get("projector_name")
            or DEFAULT_PROJECTOR_NAME
        ).strip() or DEFAULT_PROJECTOR_NAME

        raw_port = nested.get("adb_port") or cfg.get("projector_adb_port") or DEFAULT_PROJECTOR_ADB_PORT
        try:
            adb_port = int(raw_port)
            if not (1 <= adb_port <= 65535):
                adb_port = DEFAULT_PROJECTOR_ADB_PORT
        except (TypeError, ValueError):
            adb_port = DEFAULT_PROJECTOR_ADB_PORT

        adb_path = str(
            nested.get("adb_path")
            or cfg.get("projector_adb_path")
            or os.environ.get("PCAPI_ADB_PATH")
            or ""
        ).strip()

        jellyfin_package = str(
            nested.get("jellyfin_package")
            or cfg.get("projector_jellyfin_package")
            or os.environ.get("PCAPI_PROJECTOR_JELLYFIN_PACKAGE")
            or DEFAULT_PROJECTOR_JELLYFIN_PACKAGE
        ).strip() or DEFAULT_PROJECTOR_JELLYFIN_PACKAGE

        raw_bcast = nested.get("broadcast") or cfg.get("projector_broadcast")
        if isinstance(raw_bcast, (list, tuple)):
            broadcasts = tuple(str(x).strip() for x in raw_bcast if _is_valid_ipv4(str(x)))
        elif isinstance(raw_bcast, str) and _is_valid_ipv4(raw_bcast):
            broadcasts = (raw_bcast.strip(),)
        else:
            broadcasts = DEFAULT_BROADCAST_ADDRS

        return {
            "name": name,
            "mac": mac,
            "ip": ip,
            "adb_port": adb_port,
            "adb_path": adb_path,
            "jellyfin_package": jellyfin_package,
            "broadcasts": broadcasts or DEFAULT_BROADCAST_ADDRS,
        }

    def projector_name(self):
        return self._settings()["name"]

    def _resolve_adb_binary(self, configured_path=""):
        if configured_path:
            return os.path.expanduser(configured_path)
        if os.path.isfile(DEFAULT_ADB_BINARY) and os.access(DEFAULT_ADB_BINARY, os.X_OK):
            return DEFAULT_ADB_BINARY
        return shutil.which("adb") or DEFAULT_ADB_BINARY

    def _persist_ip(self, new_ip):
        if not self._save_config_fn or not _is_valid_ipv4(new_ip):
            return
        try:
            cfg = self._config_fn() or {}
            if not isinstance(cfg, dict):
                cfg = {}
            updates = {"projector_ip": new_ip}
            nested = cfg.get("projector")
            if isinstance(nested, dict):
                if nested.get("ip") == new_ip and cfg.get("projector_ip") == new_ip:
                    return
                updated_nested = dict(nested)
                updated_nested["ip"] = new_ip
                updates["projector"] = updated_nested
            elif cfg.get("projector_ip") == new_ip:
                return
            self._save_config_fn(updates)
        except Exception:
            pass

    # ── Discovery & network primitives ────────────────────────────────────────

    def discover_ip_by_mac(self, mac):
        """Find current IPv4 for MAC via `ip neigh` and `/proc/net/arp`."""
        norm_mac = normalize_mac(mac)
        if not norm_mac:
            return None

        # 1. Try `ip neigh` first because it includes neighbor reachability state.
        try:
            res = self._subprocess_run(
                ["ip", "-4", "neigh", "show"],
                capture_output=True,
                text=True,
                timeout=2,
            )
            if res.returncode == 0 and res.stdout:
                found = parse_ip_neigh_for_mac(res.stdout, norm_mac)
                if found:
                    return found
        except Exception:
            pass

        # 2. Fallback to `/proc/net/arp`.
        try:
            with open(self.arp_path, "r", encoding="utf-8", errors="ignore") as f:
                found = parse_proc_arp_for_mac(f.read(), norm_mac)
                if found:
                    return found
        except OSError:
            pass

        return None

    def resolve_ip(self, settings=None, persist=True):
        """Resolve projector IP: MAC discovery -> persisted config IP -> default."""
        st = settings or self._settings()
        discovered = self.discover_ip_by_mac(st["mac"])
        if discovered:
            if persist and discovered != st["ip"]:
                self._persist_ip(discovered)
            return discovered
        return st["ip"]

    def _tcp_reachable(self, ip, port, timeout=None):
        t = self.tcp_timeout if timeout is None else timeout
        try:
            conn = self._tcp_connect_fn((ip, int(port)), timeout=t)
            try:
                conn.close()
            except Exception:
                pass
            return True
        except OSError:
            return False

    def send_wol(self, mac, target_ip=None, broadcasts=DEFAULT_BROADCAST_ADDRS):
        """Send WoL magic packet to broadcast addresses and last-known IP (UDP port 9)."""
        packet = build_wol_packet(mac)
        targets = []
        for addr in broadcasts:
            if _is_valid_ipv4(addr) and addr not in targets:
                targets.append(addr)
        if _is_valid_ipv4(target_ip):
            # Also include the /24 subnet broadcast for target_ip if not already present.
            parts = target_ip.strip().split(".")
            subnet_bcast = f"{parts[0]}.{parts[1]}.{parts[2]}.255"
            if subnet_bcast not in targets:
                targets.append(subnet_bcast)
            if target_ip.strip() not in targets:
                targets.append(target_ip.strip())

        sent_to = []
        last_err = None
        sock = self._socket_factory(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
            for addr in targets:
                try:
                    sock.sendto(packet, (addr, 9))
                    sent_to.append(addr)
                except OSError as exc:
                    last_err = exc
        finally:
            try:
                sock.close()
            except Exception:
                pass

        if not sent_to and last_err is not None:
            raise last_err
        return sent_to

    # ── ADB helpers ───────────────────────────────────────────────────────────

    def _run_adb(self, args, adb_path="", timeout=None):
        binary = self._resolve_adb_binary(adb_path)
        env = dict(os.environ)
        env["ADB_MDNS_OPENSCREEN"] = "0"
        return self._subprocess_run(
            [binary, *args],
            capture_output=True,
            text=True,
            timeout=self.adb_timeout if timeout is None else timeout,
            env=env,
        )

    def _adb_connect(self, target, adb_path=""):
        try:
            res = self._run_adb(["connect", target], adb_path=adb_path, timeout=self.adb_timeout)
        except Exception as exc:
            return False, str(exc)
        combined = f"{res.stdout or ''}\n{res.stderr or ''}".strip()
        lower = combined.lower()
        if res.returncode != 0 or any(
            bad in lower
            for bad in ("failed to connect", "cannot connect", "unable to connect", "connection refused")
        ):
            return False, combined or f"adb connect exited with {res.returncode}"
        return True, combined

    def _adb_shell(self, target, shell_args, adb_path="", timeout=None):
        return self._run_adb(
            ["-s", target, "shell", *shell_args],
            adb_path=adb_path,
            timeout=timeout,
        )

    def _query_wakefulness(self, target, adb_path=""):
        try:
            res = self._adb_shell(
                target,
                ["dumpsys power | grep -m1 mWakefulness"],
                adb_path=adb_path,
            )
            if res.returncode == 0:
                state = parse_wakefulness(res.stdout)
                if state:
                    return state
        except Exception:
            pass

        try:
            res = self._adb_shell(
                target,
                ["dumpsys display | grep -m1 mScreenState"],
                adb_path=adb_path,
            )
            if res.returncode == 0:
                state = parse_wakefulness(res.stdout)
                if state:
                    return state
        except Exception:
            pass

        return None

    def _ensure_network_wow(self, target, adb_path=""):
        """Best-effort check that global network_wow stays 1 so WoL keeps working."""
        try:
            res = self._adb_shell(
                target,
                ["settings", "get", "global", "network_wow"],
                adb_path=adb_path,
                timeout=2.5,
            )
            if res.returncode == 0 and (res.stdout or "").strip() == "1":
                return True
            self._adb_shell(
                target,
                ["settings", "put", "global", "network_wow", "1"],
                adb_path=adb_path,
                timeout=2.5,
            )
            return True
        except Exception:
            return False

    # ── Status cache helpers ──────────────────────────────────────────────────

    def _set_cache(self, payload):
        with self._cache_lock:
            self._cached_status = (self._monotonic(), dict(payload))

    def invalidate_cache(self):
        with self._cache_lock:
            self._cached_status = None

    # ── Public API handlers ───────────────────────────────────────────────────

    def get_status(self, force_refresh=False):
        """Return (http_status, payload) describing projector power state."""
        now_mono = self._monotonic()
        if not force_refresh:
            with self._cache_lock:
                if self._cached_status is not None:
                    ts, cached = self._cached_status
                    if (now_mono - ts) < self.cache_ttl:
                        out = dict(cached)
                        out["cached"] = True
                        return 200, out

        st = self._settings()
        ip = self.resolve_ip(st, persist=True)
        port = st["adb_port"]
        adb_path = st["adb_path"]

        reachable = self._tcp_reachable(ip, port)
        # If configured IP was unreachable and we had not tried fallback IP yet, check fallback.
        if not reachable and ip != st["ip"]:
            if self._tcp_reachable(st["ip"], port):
                ip = st["ip"]
                reachable = True

        state = "off"
        if reachable:
            target = f"{ip}:{port}"
            ok, _msg = self._adb_connect(target, adb_path=adb_path)
            if ok:
                wake = self._query_wakefulness(target, adb_path=adb_path)
                state = wake or "on"
            else:
                state = "asleep"

        payload = {
            "ok": True,
            "state": state,
            "ip": ip,
            "mac": st["mac"],
            "name": st["name"],
            "adbReachable": reachable,
            "cached": False,
            "checkedAt": int(self._time() * 1000),
        }
        self._set_cache(payload)
        return 200, payload

    def power_on(self):
        """Wake projector via WoL + ADB KEYCODE_WAKEUP."""
        with self._power_lock:
            t0 = self._monotonic()
            st = self._settings()
            mac = st["mac"]
            port = st["adb_port"]
            adb_path = st["adb_path"]
            broadcasts = st["broadcasts"]
            ip = self.resolve_ip(st, persist=True)

            wol_sent = False
            reachable = self._tcp_reachable(ip, port)
            if not reachable:
                try:
                    self.send_wol(mac, target_ip=ip, broadcasts=broadcasts)
                    wol_sent = True
                except OSError as exc:
                    self.invalidate_cache()
                    return 502, {
                        "ok": False,
                        "state": "off",
                        "ip": ip,
                        "mac": mac,
                        "name": st["name"],
                        "action": "on",
                        "latencyMs": int((self._monotonic() - t0) * 1000),
                        "error": f"Failed to send Wake-on-LAN packet: {exc}",
                    }

                deadline = self._monotonic() + self.wake_timeout
                last_rebroadcast = self._monotonic()
                while self._monotonic() < deadline:
                    self._sleep(self.poll_interval)
                    now = self._monotonic()
                    if (now - last_rebroadcast) >= 2.0:
                        discovered = self.discover_ip_by_mac(mac)
                        if discovered and discovered != ip:
                            ip = discovered
                            self._persist_ip(ip)
                        try:
                            self.send_wol(mac, target_ip=ip, broadcasts=broadcasts)
                        except OSError:
                            pass
                        last_rebroadcast = now
                    if self._tcp_reachable(ip, port):
                        reachable = True
                        break

                # Final MAC lookup attempt if still not reachable
                if not reachable:
                    discovered = self.discover_ip_by_mac(mac)
                    if discovered and discovered != ip:
                        ip = discovered
                        self._persist_ip(ip)
                        reachable = self._tcp_reachable(ip, port)

            if not reachable:
                self.invalidate_cache()
                return 504, {
                    "ok": False,
                    "state": "off",
                    "ip": ip,
                    "mac": mac,
                    "name": st["name"],
                    "action": "on",
                    "wolSent": wol_sent,
                    "latencyMs": int((self._monotonic() - t0) * 1000),
                    "error": f"Projector did not wake up within {int(self.wake_timeout)}s",
                }

            target = f"{ip}:{port}"
            ok, msg = self._adb_connect(target, adb_path=adb_path)
            if not ok:
                self.invalidate_cache()
                return 502, {
                    "ok": False,
                    "state": "off",
                    "ip": ip,
                    "mac": mac,
                    "name": st["name"],
                    "action": "on",
                    "wolSent": wol_sent,
                    "latencyMs": int((self._monotonic() - t0) * 1000),
                    "error": f"ADB connect failed: {msg}",
                }

            try:
                wake_res = self._adb_shell(
                    target,
                    ["input", "keyevent", "KEYCODE_WAKEUP"],
                    adb_path=adb_path,
                )
            except Exception as exc:
                self.invalidate_cache()
                return 502, {
                    "ok": False,
                    "state": "asleep",
                    "ip": ip,
                    "mac": mac,
                    "name": st["name"],
                    "action": "on",
                    "wolSent": wol_sent,
                    "latencyMs": int((self._monotonic() - t0) * 1000),
                    "error": f"ADB wakeup failed: {exc}",
                }

            if wake_res.returncode != 0:
                err_txt = (wake_res.stderr or wake_res.stdout or "").strip() or f"exit {wake_res.returncode}"
                self.invalidate_cache()
                return 502, {
                    "ok": False,
                    "state": "asleep",
                    "ip": ip,
                    "mac": mac,
                    "name": st["name"],
                    "action": "on",
                    "wolSent": wol_sent,
                    "latencyMs": int((self._monotonic() - t0) * 1000),
                    "error": f"ADB wakeup failed: {err_txt}",
                }

            self._ensure_network_wow(target, adb_path=adb_path)

            latency_ms = int((self._monotonic() - t0) * 1000)
            payload = {
                "ok": True,
                "state": "on",
                "ip": ip,
                "mac": mac,
                "name": st["name"],
                "adbReachable": True,
                "action": "on",
                "wolSent": wol_sent,
                "latencyMs": latency_ms,
                "checkedAt": int(self._time() * 1000),
            }
            self._set_cache(payload)
            return 200, payload

    def power_off(self):
        """Put projector to sleep via ADB KEYCODE_SLEEP."""
        with self._power_lock:
            t0 = self._monotonic()
            st = self._settings()
            mac = st["mac"]
            port = st["adb_port"]
            adb_path = st["adb_path"]
            ip = self.resolve_ip(st, persist=True)

            if not self._tcp_reachable(ip, port):
                latency_ms = int((self._monotonic() - t0) * 1000)
                payload = {
                    "ok": True,
                    "state": "off",
                    "ip": ip,
                    "mac": mac,
                    "name": st["name"],
                    "adbReachable": False,
                    "action": "off",
                    "alreadyOff": True,
                    "latencyMs": latency_ms,
                    "checkedAt": int(self._time() * 1000),
                }
                self._set_cache(payload)
                return 200, payload

            target = f"{ip}:{port}"
            ok, msg = self._adb_connect(target, adb_path=adb_path)
            if not ok:
                self.invalidate_cache()
                return 502, {
                    "ok": False,
                    "state": "off",
                    "ip": ip,
                    "mac": mac,
                    "name": st["name"],
                    "action": "off",
                    "latencyMs": int((self._monotonic() - t0) * 1000),
                    "error": f"ADB connect failed: {msg}",
                }

            # Ensure WoW stays enabled before entering sleep/STR standby.
            self._ensure_network_wow(target, adb_path=adb_path)

            try:
                sleep_res = self._adb_shell(
                    target,
                    ["input", "keyevent", "KEYCODE_SLEEP"],
                    adb_path=adb_path,
                )
            except Exception as exc:
                self.invalidate_cache()
                return 502, {
                    "ok": False,
                    "state": "on",
                    "ip": ip,
                    "mac": mac,
                    "name": st["name"],
                    "action": "off",
                    "latencyMs": int((self._monotonic() - t0) * 1000),
                    "error": f"ADB sleep failed: {exc}",
                }

            if sleep_res.returncode != 0:
                err_txt = (sleep_res.stderr or sleep_res.stdout or "").strip() or f"exit {sleep_res.returncode}"
                self.invalidate_cache()
                return 502, {
                    "ok": False,
                    "state": "on",
                    "ip": ip,
                    "mac": mac,
                    "name": st["name"],
                    "action": "off",
                    "latencyMs": int((self._monotonic() - t0) * 1000),
                    "error": f"ADB sleep failed: {err_txt}",
                }

            latency_ms = int((self._monotonic() - t0) * 1000)
            payload = {
                "ok": True,
                "state": "asleep",
                "ip": ip,
                "mac": mac,
                "name": st["name"],
                "adbReachable": True,
                "action": "off",
                "latencyMs": latency_ms,
                "checkedAt": int(self._time() * 1000),
            }
            self._set_cache(payload)
            return 200, payload

    def _try_launch_package(self, target, pkg, adb_path=""):
        """Attempt to launch an Android TV package via LAUNCHER, LEANBACK_LAUNCHER, or MainActivity."""
        launch_cmds = [
            ["monkey", "-p", pkg, "-c", "android.intent.category.LAUNCHER", "1"],
            ["monkey", "-p", pkg, "-c", "android.intent.category.LEANBACK_LAUNCHER", "1"],
        ]
        if pkg == DEFAULT_PROJECTOR_JELLYFIN_PACKAGE:
            launch_cmds.append(["am", "start", "-n", f"{pkg}/.MainActivity"])

        last_err = ""
        for cmd in launch_cmds:
            try:
                res = self._adb_shell(
                    target,
                    cmd,
                    adb_path=adb_path,
                    timeout=max(self.adb_timeout, 5.0),
                )
            except Exception as exc:
                last_err = f"ADB launch failed: {exc}"
                continue

            combined = f"{res.stdout or ''}\n{res.stderr or ''}".strip()
            combined_low = combined.lower()
            failed_output = (
                "no activities found to run" in combined_low
                or "monkey aborted" in combined_low
                or "activity class" in combined_low and "does not exist" in combined_low
                or "error type 3" in combined_low
            )
            if res.returncode == 0 and not failed_output:
                return True, ""
            last_err = combined or f"exit {res.returncode}"
        return False, last_err

    def launch_jellyfin(self, ip=None):
        """Launch Jellyfin TV on the projector via ADB, falling back to stock Jellyfin TV if needed."""
        st = self._settings()
        target_ip = ip or self.resolve_ip(st, persist=True)
        target = f"{target_ip}:{st['adb_port']}"
        adb_path = st["adb_path"]
        primary_pkg = st["jellyfin_package"]

        ok, msg = self._adb_connect(target, adb_path=adb_path)
        if not ok:
            return False, f"ADB connect failed: {msg}"

        candidates = [primary_pkg]
        if primary_pkg != FALLBACK_PROJECTOR_JELLYFIN_PACKAGE:
            candidates.append(FALLBACK_PROJECTOR_JELLYFIN_PACKAGE)

        last_err = ""
        for pkg in candidates:
            launched, err = self._try_launch_package(target, pkg, adb_path=adb_path)
            if launched:
                return True, pkg
            last_err = f"{pkg}: {err}"

        return False, f"Failed to launch Jellyfin ({last_err})"

    def wake_and_launch_jellyfin(self):
        """Wake projector (if sleeping/off) and launch Jellyfin TV app."""
        code, res = self.power_on()
        if code != 200 or not res.get("ok"):
            return code, res

        ok, detail = self.launch_jellyfin(ip=res.get("ip"))
        if not ok:
            return 502, {
                **res,
                "ok": False,
                "jellyfinLaunched": False,
                "error": detail,
            }
        return 200, {
            **res,
            "jellyfinLaunched": True,
            "jellyfinPackage": detail,
        }

    def handle_power_action(self, body):
        """Handle POST /pc/api/tv/projector/power with {'action': 'on'|'off'|'toggle'}."""
        if not isinstance(body, dict):
            return 400, {"ok": False, "error": "invalid request body"}
        action = str(body.get("action") or "").strip().lower()
        if action == "on":
            return self.power_on()
        if action == "off":
            return self.power_off()
        if action == "toggle":
            _code, status = self.get_status(force_refresh=True)
            if status.get("state") == "on":
                return self.power_off()
            return self.power_on()
        return 400, {"ok": False, "error": "action must be 'on', 'off', or 'toggle'"}
