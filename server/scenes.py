"""Smart-room scene orchestration for Ayush's room (`POST /pc/api/scenes/<name>`).

Orchestrates existing `pc-api` controllers (`projector.py`, `projector_remote.py`,
`watch.py`, qBittorrent `alt-speed`, `vitals`) alongside `echo_bridge.py` for
native Alexa light control, DND/quiet hours, and brief voice feedback.

All scenes degrade gracefully when `echo_bridge` is in standby (unconfigured) so
local projector/download/SyncPlay actions still succeed with zero crashes.
"""

from __future__ import annotations

import datetime
import json
import time
import urllib.error
import urllib.request
from typing import Any, Callable

try:
    from zoneinfo import ZoneInfo
except ImportError:  # pragma: no cover
    ZoneInfo = None  # type: ignore[assignment,misc]


_IST_TZ = datetime.timezone(datetime.timedelta(hours=5, minutes=30))
DEFAULT_VITALS_URL = "http://127.0.0.1:1989/vitals/api"


SCENE_CATALOG: dict[str, dict[str, Any]] = {
    "movie-night": {
        "name": "movie-night",
        "label": "Movie Night",
        "matter_device": "Movie Night",
        "description": "Wake Lumio Arc 7, launch Jellyfin, enable qBittorrent alt-speed cap, dim bedroom light.",
        "alexa_routine_tip": "When you say 'Alexa, movie night' -> Turn on Matter switch 'Movie Night' + Dim Ayush's Bedroom Light to 10%.",
    },
    "watch-together": {
        "name": "watch-together",
        "label": "Watch Together",
        "matter_device": "Watch Together",
        "description": "Cinema prep + check Jellyfin SyncPlay groups and announce whether Amrita's room is live.",
        "alexa_routine_tip": "When you say 'Alexa, watch together' -> Turn on Matter switch 'Watch Together' + Dim Ayush's Bedroom Light to 10%.",
    },
    "sleep": {
        "name": "sleep",
        "label": "Sleep Mode",
        "matter_device": "Sleep Mode",
        "description": "Sleep Lumio Arc 7, turn off bedroom light, uncap qBittorrent overnight speed, enable Echo DND & quiet hours until 08:00 IST.",
        "alexa_routine_tip": "When you say 'Alexa, goodnight' -> Turn on Matter switch 'Sleep Mode' + Turn off Ayush's Bedroom Light.",
    },
    "focus": {
        "name": "focus",
        "label": "Focus Mode",
        "matter_device": "Focus Mode",
        "description": "Sleep Lumio Arc 7, set bedroom light to bright daylight, silence non-critical Echo alerts.",
        "alexa_routine_tip": "When you say 'Alexa, focus mode' -> Turn on Matter switch 'Focus Mode' + Set Ayush's Bedroom Light to 100% Daylight.",
    },
    "good-morning": {
        "name": "good-morning",
        "label": "Good Morning",
        "matter_device": "Good Morning",
        "description": "Disable quiet hours & Echo DND, turn on bedroom light, and speak a concise morning briefing.",
        "alexa_routine_tip": "When you say 'Alexa, good morning' -> Turn on Matter switch 'Good Morning' + Turn on Ayush's Bedroom Light.",
    },
}

SCENE_ALIASES: dict[str, str] = {
    "movie": "movie-night",
    "movie_night": "movie-night",
    "cinema": "movie-night",
    "watch_together": "watch-together",
    "syncplay": "watch-together",
    "goodnight": "sleep",
    "sleep-mode": "sleep",
    "sleep_mode": "sleep",
    "focus-mode": "focus",
    "focus_mode": "focus",
    "morning": "good-morning",
    "good_morning": "good-morning",
}


def normalize_scene_name(raw: str) -> str | None:
    key = str(raw or "").strip().lower().replace(" ", "-")
    if key in SCENE_CATALOG:
        return key
    return SCENE_ALIASES.get(key)


def _now_ist(clock_fn: Callable[[], datetime.datetime] | None = None) -> datetime.datetime:
    tz: datetime.tzinfo = _IST_TZ
    if ZoneInfo is not None:
        try:
            tz = ZoneInfo("Asia/Kolkata")
        except Exception:
            tz = _IST_TZ
    if clock_fn is not None:
        dt = clock_fn()
        if dt.tzinfo is None:
            return dt.replace(tzinfo=tz)
        return dt.astimezone(tz)
    return datetime.datetime.now(tz)


def _step_from_echo(code: int, res: dict[str, Any]) -> dict[str, Any]:
    if code == 200:
        if res.get("skipped"):
            return {"ok": True, "status": "skipped", "reason": res.get("reason"), **res}
        return {"ok": True, "status": "ok", **res}
    if res.get("standby") or res.get("configured") is False or res.get("pinned") is False:
        return {
            "ok": True,
            "status": "standby",
            "skipped": True,
            "note": res.get("error") or "Echo bridge in standby",
            **{k: v for k, v in res.items() if k in ("phrase", "light", "light_action", "dnd", "text")},
        }
    return {"ok": False, "status": "error", "code": code, "error": res.get("error") or f"HTTP {code}", **res}


def _default_fetch_vitals(url: str = DEFAULT_VITALS_URL, timeout: float = 1.5) -> dict[str, Any] | None:
    try:
        with urllib.request.urlopen(url, timeout=timeout) as r:
            raw = json.loads(r.read(256 * 1024).decode("utf-8", "replace"))
        return raw if isinstance(raw, dict) else None
    except Exception:
        return None


class SceneRunner:
    """Executes named smart-room scenes across projector, Jellyfin, qBittorrent, and Echo."""

    def __init__(
        self,
        *,
        projector_fn: Callable[[], Any],
        projector_remote_fn: Callable[[], Any],
        set_alt_speed_fn: Callable[[bool], tuple[int, dict[str, Any]]],
        echo_fn: Callable[[], Any],
        syncplay_groups_fn: Callable[[], tuple[int, dict[str, Any]]] | None = None,
        downloads_fn: Callable[[], dict[str, Any]] | None = None,
        vitals_fn: Callable[[], dict[str, Any] | None] | None = None,
        clock_fn: Callable[[], datetime.datetime] | None = None,
        partner_name: str = "amrita",
    ) -> None:
        self._projector_fn = projector_fn
        self._projector_remote_fn = projector_remote_fn
        self._set_alt_speed_fn = set_alt_speed_fn
        self._echo_fn = echo_fn
        self._syncplay_groups_fn = syncplay_groups_fn
        self._downloads_fn = downloads_fn
        self._vitals_fn = vitals_fn or _default_fetch_vitals
        self._clock_fn = clock_fn
        self._partner_name = str(partner_name or "amrita").strip().lower()

    def list_scenes(self) -> dict[str, Any]:
        echo = self._echo_fn()
        light_name = None
        if echo is not None:
            try:
                light_name = echo.load_config().get("bedroom_light_name")
            except Exception:
                light_name = None
        return {
            "ok": True,
            "bedroom_light_name": light_name,
            "scenes": list(SCENE_CATALOG.values()),
        }

    # ------------------------------------------------------------------ shared helpers

    def _wake_projector_and_launch_jellyfin(self) -> tuple[dict[str, Any], dict[str, Any]]:
        proj = self._projector_fn()
        remote = self._projector_remote_fn()

        try:
            p_code, p_res = proj.handle_power_action({"action": "on"})
            proj_step: dict[str, Any] = {
                "ok": p_code == 200 and bool(p_res.get("ok", True)),
                "status": "ok" if (p_code == 200 and bool(p_res.get("ok", True))) else "error",
                "code": p_code,
                **p_res,
            }
        except Exception as e:
            proj_step = {"ok": False, "status": "error", "error": f"projector wake failed: {e}"}

        if proj_step["ok"] and remote is not None and hasattr(remote, "trigger_reconnect"):
            try:
                remote.trigger_reconnect()
            except Exception:
                pass

        try:
            r_code, r_res = remote.handle_launch({"app": "jellyfin"})
            launch_step: dict[str, Any] = {
                "ok": r_code == 200 and bool(r_res.get("ok", True)),
                "status": "ok" if (r_code == 200 and bool(r_res.get("ok", True))) else "error",
                "code": r_code,
                **r_res,
            }
        except Exception as e:
            launch_step = {"ok": False, "status": "error", "error": f"jellyfin launch failed: {e}"}

        return proj_step, launch_step

    def _sleep_projector(self) -> dict[str, Any]:
        proj = self._projector_fn()
        try:
            p_code, p_res = proj.handle_power_action({"action": "off"})
            ok = p_code == 200 and bool(p_res.get("ok", True))
            return {"ok": ok, "status": "ok" if ok else "error", "code": p_code, **p_res}
        except Exception as e:
            return {"ok": False, "status": "error", "error": f"projector sleep failed: {e}"}

    def _set_alt_speed(self, enabled: bool) -> dict[str, Any]:
        try:
            code, res = self._set_alt_speed_fn(enabled)
            ok = code == 200 and bool(res.get("ok", True))
            return {"ok": ok, "status": "ok" if ok else "error", "code": code, **res}
        except Exception as e:
            return {"ok": False, "status": "error", "error": f"alt-speed update failed: {e}"}

    def _light(self, action: str, *, brightness: int | None = None, light_name: str | None = None) -> dict[str, Any]:
        echo = self._echo_fn()
        if echo is None:
            return {"ok": True, "status": "standby", "skipped": True, "note": "Echo bridge unavailable"}
        code, res = echo.light_control(action, brightness=brightness, light_name=light_name)
        return _step_from_echo(code, res)

    def _speak(self, text: str, *, announce: bool = False, force: bool = True) -> dict[str, Any]:
        echo = self._echo_fn()
        if echo is None:
            return {"ok": True, "status": "standby", "skipped": True, "text": text, "note": "Echo bridge unavailable"}
        if announce:
            code, res = echo.announce(text, force=force)
        else:
            code, res = echo.speak(text, force=force)
        return _step_from_echo(code, res)

    def _check_syncplay(self) -> dict[str, Any]:
        if self._syncplay_groups_fn is None:
            return {
                "ok": False,
                "status": "error",
                "amrita_live": False,
                "active_groups": 0,
                "groups": [],
                "error": "SyncPlay lookup not wired",
            }
        try:
            code, payload = self._syncplay_groups_fn()
        except Exception as e:
            return {
                "ok": False,
                "status": "error",
                "amrita_live": False,
                "active_groups": 0,
                "groups": [],
                "error": f"SyncPlay lookup failed: {e}",
            }

        if code != 200 or not isinstance(payload, dict):
            return {
                "ok": False,
                "status": "error",
                "code": code,
                "amrita_live": False,
                "active_groups": 0,
                "groups": [],
                "error": (payload.get("error") if isinstance(payload, dict) else f"HTTP {code}"),
            }

        groups = payload.get("groups") if isinstance(payload.get("groups"), list) else []
        amrita_group = None
        for g in groups:
            if not isinstance(g, dict):
                continue
            participants = [str(p).strip().lower() for p in (g.get("participants") or g.get("Participants") or [])]
            group_name = str(g.get("groupName") or g.get("GroupName") or "").strip().lower()
            if any(self._partner_name in p for p in participants) or self._partner_name in group_name:
                amrita_group = g
                break

        now_playing = None
        if isinstance(amrita_group, dict):
            np = amrita_group.get("nowPlaying")
            if isinstance(np, dict):
                now_playing = np.get("title") or np.get("name")
            elif isinstance(amrita_group.get("nowPlayingTitle"), str):
                now_playing = amrita_group.get("nowPlayingTitle")

        return {
            "ok": True,
            "status": "ok",
            "amrita_live": amrita_group is not None,
            "amrita_group": amrita_group,
            "now_playing": now_playing,
            "active_groups": len(groups),
            "groups": groups,
        }

    def _build_morning_briefing(self, opts: dict[str, Any]) -> tuple[str, dict[str, Any]]:
        now = _now_ist(self._clock_fn)
        time_str = now.strftime("%-I:%M %p").lstrip("0")
        day_str = now.strftime("%A, %B %-d")
        parts = [f"Good morning Ayush. It is {time_str} on {day_str}."]
        details: dict[str, Any] = {"time_ist": now.isoformat()}

        # Optional caller-supplied weather/calendar snippets
        weather = str(opts.get("weather") or "").strip()
        if weather:
            parts.append(weather.rstrip(".") + ".")
            details["weather"] = weather

        calendar = str(opts.get("calendar") or "").strip()
        if calendar:
            parts.append(calendar.rstrip(".") + ".")
            details["calendar"] = calendar

        # Active downloads summary
        if self._downloads_fn is not None:
            try:
                dl = self._downloads_fn() or {}
                items = dl.get("downloads") if isinstance(dl.get("downloads"), list) else []
                details["active_downloads"] = len(items)
                if len(items) == 1:
                    name = str(items[0].get("name") or items[0].get("title") or "one download").strip()
                    parts.append(f"One download is active: {name}.")
                elif len(items) > 1:
                    parts.append(f"{len(items)} downloads are currently active.")
                else:
                    parts.append("No active downloads right now.")
            except Exception as e:
                details["downloads_error"] = str(e)

        # Laptop vitals summary
        if self._vitals_fn is not None:
            try:
                v = self._vitals_fn()
                if isinstance(v, dict):
                    temps = v.get("temps") if isinstance(v.get("temps"), dict) else {}
                    mem = v.get("mem") if isinstance(v.get("mem"), dict) else {}
                    cpu_t = temps.get("cpu")
                    mem_pct = mem.get("pct")
                    details["vitals"] = {"cpu_temp_c": cpu_t, "mem_pct": mem_pct}
                    if cpu_t is not None and mem_pct is not None:
                        parts.append(
                            f"Your server is healthy at {int(round(float(cpu_t)))} degrees with {int(round(float(mem_pct)))} percent memory used."
                        )
            except Exception as e:
                details["vitals_error"] = str(e)

        return " ".join(parts), details

    # ------------------------------------------------------------------ scene dispatch

    def run(self, raw_name: str, body: dict[str, Any] | None = None) -> tuple[int, dict[str, Any]]:
        name = normalize_scene_name(raw_name)
        if not name:
            return 404, {
                "ok": False,
                "error": f"unknown scene {raw_name!r} (valid: {', '.join(SCENE_CATALOG.keys())})",
            }
        opts = body if isinstance(body, dict) else {}
        started = time.monotonic()

        if name == "movie-night":
            steps, extra = self._run_movie_night(opts)
        elif name == "watch-together":
            steps, extra = self._run_watch_together(opts)
        elif name == "sleep":
            steps, extra = self._run_sleep(opts)
        elif name == "focus":
            steps, extra = self._run_focus(opts)
        elif name == "good-morning":
            steps, extra = self._run_good_morning(opts)
        else:  # pragma: no cover
            return 404, {"ok": False, "error": f"unknown scene {raw_name!r}"}

        failed_steps = [k for k, v in steps.items() if isinstance(v, dict) and v.get("status") == "error"]
        elapsed_ms = int(round((time.monotonic() - started) * 1000))
        return 200, {
            "ok": len(failed_steps) == 0,
            "scene": name,
            "label": SCENE_CATALOG[name]["label"],
            "partial": len(failed_steps) > 0,
            "failed_steps": failed_steps,
            "elapsed_ms": elapsed_ms,
            "steps": steps,
            **extra,
        }

    def _run_movie_night(self, opts: dict[str, Any]) -> tuple[dict[str, Any], dict[str, Any]]:
        steps: dict[str, Any] = {}
        proj_step, launch_step = self._wake_projector_and_launch_jellyfin()
        steps["projector"] = proj_step
        steps["jellyfin"] = launch_step
        steps["alt_speed"] = self._set_alt_speed(True)

        if opts.get("light", True) is not False:
            brightness = opts.get("brightness", 10)
            steps["light"] = self._light("dim", brightness=int(brightness), light_name=opts.get("light_name"))
        else:
            steps["light"] = {"ok": True, "status": "skipped", "reason": "disabled_by_caller"}

        if opts.get("speak", True) is not False:
            steps["echo"] = self._speak("Cinema mode ready.", announce=False, force=True)
        else:
            steps["echo"] = {"ok": True, "status": "skipped", "reason": "disabled_by_caller"}
        return steps, {}

    def _run_watch_together(self, opts: dict[str, Any]) -> tuple[dict[str, Any], dict[str, Any]]:
        steps: dict[str, Any] = {}
        proj_step, launch_step = self._wake_projector_and_launch_jellyfin()
        steps["projector"] = proj_step
        steps["jellyfin"] = launch_step
        steps["alt_speed"] = self._set_alt_speed(True)

        if opts.get("light", True) is not False:
            brightness = opts.get("brightness", 10)
            steps["light"] = self._light("dim", brightness=int(brightness), light_name=opts.get("light_name"))
        else:
            steps["light"] = {"ok": True, "status": "skipped", "reason": "disabled_by_caller"}

        syncplay = self._check_syncplay()
        steps["syncplay"] = {
            "ok": syncplay["ok"],
            "status": syncplay["status"],
            "amrita_live": syncplay["amrita_live"],
            "active_groups": syncplay["active_groups"],
            "now_playing": syncplay.get("now_playing"),
            **({"error": syncplay["error"]} if syncplay.get("error") else {}),
        }

        if syncplay["amrita_live"]:
            if syncplay.get("now_playing"):
                msg = f"Amrita's SyncPlay room is live with {syncplay['now_playing']}. Open SyncPlay on Jellyfin."
            else:
                msg = "Amrita's SyncPlay room is live. Open SyncPlay on Jellyfin."
        elif syncplay["active_groups"] > 0:
            msg = f"Watch Together ready. {syncplay['active_groups']} SyncPlay room active on Jellyfin."
        else:
            msg = "Watch Together ready. Amrita's SyncPlay room is not live yet."

        if opts.get("speak", True) is not False:
            steps["echo"] = self._speak(msg, announce=True, force=True)
        else:
            steps["echo"] = {"ok": True, "status": "skipped", "text": msg, "reason": "disabled_by_caller"}

        return steps, {
            "syncplay": {
                "amrita_live": syncplay["amrita_live"],
                "active_groups": syncplay["active_groups"],
                "now_playing": syncplay.get("now_playing"),
                "announcement": msg,
            }
        }

    def _run_sleep(self, opts: dict[str, Any]) -> tuple[dict[str, Any], dict[str, Any]]:
        steps: dict[str, Any] = {}
        steps["projector"] = self._sleep_projector()

        if opts.get("light", True) is not False:
            steps["light"] = self._light("off", light_name=opts.get("light_name"))
        else:
            steps["light"] = {"ok": True, "status": "skipped", "reason": "disabled_by_caller"}

        # Uncap overnight downloads!
        steps["alt_speed"] = self._set_alt_speed(False)

        echo = self._echo_fn()
        if opts.get("speak", False) is True:
            steps["echo"] = self._speak("Goodnight. Projector off, downloads uncapped.", announce=False, force=True)

        if echo is not None:
            quiet_until = echo.set_quiet_until_next_end()
            steps["quiet_hours"] = {"ok": True, "status": "ok", "forced_until": quiet_until}
            d_code, d_res = echo.set_dnd(True)
            steps["dnd"] = _step_from_echo(d_code, d_res)
        else:
            steps["quiet_hours"] = {"ok": True, "status": "standby", "skipped": True}
            steps["dnd"] = {"ok": True, "status": "standby", "skipped": True}

        return steps, {}

    def _run_focus(self, opts: dict[str, Any]) -> tuple[dict[str, Any], dict[str, Any]]:
        steps: dict[str, Any] = {}
        steps["projector"] = self._sleep_projector()

        if opts.get("light", True) is not False:
            brightness = opts.get("brightness", 100)
            steps["light"] = self._light("daylight", brightness=int(brightness), light_name=opts.get("light_name"))
        else:
            steps["light"] = {"ok": True, "status": "skipped", "reason": "disabled_by_caller"}

        echo = self._echo_fn()
        if echo is not None:
            echo.set_non_critical_silenced(True)
            steps["alerts"] = {"ok": True, "status": "ok", "non_critical_silenced": True}
            music_phrase = str(opts.get("music") or "").strip()
            if music_phrase:
                m_code, m_res = echo.text_command(music_phrase, force=True)
                steps["music"] = _step_from_echo(m_code, m_res)
        else:
            steps["alerts"] = {"ok": True, "status": "standby", "skipped": True}

        return steps, {}

    def _run_good_morning(self, opts: dict[str, Any]) -> tuple[dict[str, Any], dict[str, Any]]:
        steps: dict[str, Any] = {}
        echo = self._echo_fn()
        if echo is not None:
            echo.clear_quiet_override()
            steps["quiet_hours"] = {"ok": True, "status": "ok", "override_cleared": True}
            d_code, d_res = echo.set_dnd(False)
            steps["dnd"] = _step_from_echo(d_code, d_res)
        else:
            steps["quiet_hours"] = {"ok": True, "status": "standby", "skipped": True}
            steps["dnd"] = {"ok": True, "status": "standby", "skipped": True}

        if opts.get("light", True) is not False:
            brightness = opts.get("brightness", 80)
            steps["light"] = self._light("on", brightness=int(brightness), light_name=opts.get("light_name"))
        else:
            steps["light"] = {"ok": True, "status": "skipped", "reason": "disabled_by_caller"}

        briefing, briefing_meta = self._build_morning_briefing(opts)
        if opts.get("speak", True) is not False:
            steps["briefing"] = self._speak(briefing, announce=False, force=True)
        else:
            steps["briefing"] = {"ok": True, "status": "skipped", "text": briefing, "reason": "disabled_by_caller"}

        return steps, {"briefing": briefing, "briefing_meta": briefing_meta}
