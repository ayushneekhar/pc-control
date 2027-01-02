#!/usr/bin/python3 -I
"""pc-api: the pc-control app's backend (user service, 127.0.0.1:1990, tailnet via `tailscale serve /pc`).

GET  /pc/api/info                     host, rootd status, latest APK/GitHub release info
GET  /pc/api/watch/info               standalone Watch app release info (strictly watch-v* / neekhar-watch.apk)
POST /pc/api/watch/quick-connect/authorize {code} authorize a Jellyfin Quick Connect code as the caller's Jellyfin user
GET  /pc/api/routes[?all=1]           tailscale serve routes + app tiles as friendly cards (API-only/HIDDEN hidden)
GET  /pc/api/services                 user systemd units from ~/.config/systemd/user
POST /pc/api/services/<unit>/restart
GET  /pc/api/services/<unit>/logs     last journal lines
GET  /pc/api/health                   one-call health overview: problems, services, downloads, Radarr/Sonarr queues,
                                      Jellyfin streams and disks. Each source has a ~2 s budget and runs
                                      concurrently; a source that is down only marks its section unavailable.
GET  /pc/api/root/pending             pending + running root requests
GET  /pc/api/root/history?limit=N
GET  /pc/api/root/request/<id>        one request incl. output
POST /pc/api/root/approve|deny        {id, device, signature}: relayed to rootd, which verifies the signature
POST /pc/api/enroll                   {name, pubkey}: proposes a phone key; only `sudo rootd-admin enroll` confirms
GET  /pc/api/enroll/status?fingerprint=...
GET  /pc/api/events                   SSE for the open app (live Root tab): hello, request, update, rootd, enrolled, ping
POST /pc/api/push/register            {token, name, app?}: store the phone's FCM token (app: pccontrol|watch)
POST /pc/api/push/unregister          {token}
GET  /pc/api/push/status?token=...    {configured, registered, devices, by_app, registered_devices}
POST /pc/api/push/test                {token?, app?}: send a test notification through FCM now, report per-token results
POST /pc/api/notify                   {category, title, body, image_b64?, link?, cam?, ts?}: the
                                      notification router: sends to the app (FCM) per category settings.
                                      cam/ts (a sighting's camera key and epoch ms) ride in the app push,
                                      so a cat alert opens Replay at that moment.
GET  /pc/api/notify/settings          {masters: {app, echo}, categories: [...], channels: {...}}
POST /pc/api/notify/settings          {masters?: {app?, echo?}, categories?: {<id>: {app?, echo?}}}
POST /pc/api/notify/test              {channel: app|echo}: a labelled test message on the chosen channel
GET  /pc/api/scenes                   list available smart-room scenes and Alexa routine pairing tips
POST /pc/api/scenes/<name>            run a smart-room scene (movie-night|watch-together|sleep|focus|good-morning)
GET  /pc/api/echo/status              Echo bridge readiness, pinned serial, quiet hours, presence gating
POST /pc/api/echo/config              update Echo config (bedroom_light_name, quiet_hours, presence_gating, pinned_serial)
POST /pc/api/echo/speak               speak text on pinned Echo Dot (quiet-hours + presence gated unless force/urgent)
POST /pc/api/echo/announce            announcement chime + speech on pinned Echo Dot
POST /pc/api/echo/command             silent Alexa text command on pinned Echo Dot
POST /pc/api/echo/dnd                 {enabled: bool}: toggle Echo Do Not Disturb on pinned Echo Dot
POST /pc/api/echo/light               {action, brightness?, color_temp?, light_name?}: control bedroom light via Echo
GET  /pc/api/presence                 home/away presence state machine status
POST /pc/api/presence/hint            feed home/away hint, probe observation, or presence config update
POST /pc/api/projector/volume         {volume: 0..100}: set Jellyfin TV volume or fallback to projector media volume
GET  /pc/api/notify/image/<id>        a notification's picture (the app fetches it for a big-picture notification)
GET  /pc/api/downloads                active qBittorrent downloads (all categories) for the app's live progress
                                      notification: {enabled, qbt, downloads: [...], total: {...}}. Read-only.
GET  /pc/api/vpn                      {enabled, tunnel_up, forwarded_port, qbt_interface, public_ip, last_error}
POST /pc/api/vpn                      {enabled: bool}: route qBittorrent through Proton WireGuard (or back).
GET  /pc/api/agent                    {engine, claude_active, gemini_active, available, switching, options}
POST /pc/api/agent                    {engine: "claude"|"gemini"}: detached switch via systemd-run --user (202)
GET  /pc/api/agent/usage[?refresh=1]  per-account usage across harnesses (via ai-usage --json, cached ~60 s)
GET  /pc/api/agent/settings           Claude & Gemini model, effort, account/instance, auto-rotate & options
POST /pc/api/agent/settings           update Claude and/or Gemini agent settings
POST /pc/api/agent/reset              start a fresh agent conversation via ~/remote-pc/bin/agent-reset
GET  /pc/api/agentview/state          {enabled, state, web_reachable, services}: Agentview capture.state + web probe
POST /pc/api/agentview/toggle         {enabled: bool}: atomically toggle capture.state and sync agentview-web.service
GET  /pc/api/keyring                  {locked: bool, rdp: <gnome-remote-desktop active state>}
POST /pc/api/keyring/unlock           {password}: unlock GNOME login keyring via --stdin and restart RDP
POST /pc/api/downloads/started        {hash?, title?}: "a download just started" (the Qwen bot calls it): wakes the
                                      phone's live progress (FCM "downloads") if that category is on
POST /pc/api/hook/radarr|sonarr|seerr|jellyfin webhook ingest, needs the shared secret in ~/.config/pc-control/hook-secret
                                      (Authorization: Bearer/Basic password, X-PC-Hook-Secret, or X-Hook-Secret); maps events to categories.
                                      A Grab also starts the Qwen bot's low-space check (~/tools/localagent/lowspace.py)
POST /pc/api/crash                   {kind, ts, reason, where, text, trace_b64?, app, device, android}: a crash report
                                      the app uploads on its next start (stored in DATA_DIR/crashes, newest 30)
GET  /pc/api/crash                    stored crash reports (no traces)
POST /pc/api/apex/sync                raw SQLite snapshot from Apex fitness app (dedicated apex-sync-token auth)
GET  /pc/api/apex/status              Apex snapshot metadata + pending ops counts (dedicated apex-sync-token auth)
GET  /pc/api/apex/ops                 list queued PC -> phone Apex write ops (dedicated apex-sync-token auth)
POST /pc/api/apex/ops                 enqueue a validated Apex write op (dedicated apex-sync-token auth)
POST /pc/api/apex/ops/ack             acknowledge applied/errored ops by opId (dedicated apex-sync-token auth)
POST /pc/api/apex/ops/cancel          cancel a pending op by opId (dedicated apex-sync-token auth)
POST /pc/api/sms/ingest               ingest financial SMS / temp OTPs from phone (deduped, 15m OTP TTL)
GET  /pc/api/sms                      query synced SMS (?q=&sender=&days=30&include_otp=false&limit=50)
GET  /pc/api/sms/status               total count, latest received_at_ms, active OTP count
GET  /pc/api/expenses/pending         pending grocery/bank expenses (items + learned splits) + collector health + sync state
GET  /pc/api/expenses/meta            Cashew categories/subcategories/wallets + Luxtay New Splitwise members
GET  /pc/api/expenses/splitwise/people  (?refresh=1) Luxtay New + other Splitwise groups + all friends, keyed
                                      "ayush"/"shivam"/"vansh" or "sw:<user id>" for splits with anyone
POST /pc/api/expenses/sync            {sources?: [...], browser?: true} start an on-demand collector sync (202)
POST /pc/api/expenses/<id>/confirm    {items:[{id,members}]|members, category, subcategory, wallet, title?,
                                      post_to_splitwise, participants?, shares?: {key: paise}, group_id? (0 = friends,
                                      no group), names?}: split, post to Splitwise, learn rules, return Cashew App Links.
                                      Without a category: merchant memory, else a keyword guess (not learned)
POST /pc/api/expenses/<id>/ignore     drop a pending expense
GET  /pc/app.apk                      LEGACY (pre-1.2 builds' updater): serves the last laptop-hosted APK. Releases now
                                      go to GitHub Releases (scripts/release-apk.sh); remove this with apk_info/send_apk.

Push: events are also sent through Firebase Cloud Messaging (HTTP v1, service account in
~/.config/pc-control/fcm-service-account.json) to the registered phones. FCM payloads carry only notification
text and ids: root requests say "Root approval needed" + the reason, never the command, and approval still
happens over the tailnet with the phone's biometric signature.

pc-api is NOT a security boundary for root: it runs as the agent's user, so it is treated as untrusted
by rootd. Only the phone's signature releases a command. The tailnet identity check below just keeps
other tailnet nodes/users away from the service controls.
"""
import base64, collections, concurrent.futures, contextvars, datetime, fcntl, glob, gzip, hashlib, hmac, ipaddress, json, math, mimetypes, os, queue, secrets, re, select, signal, socket, sqlite3, stat, struct, subprocess, sys, tempfile, threading, time, urllib.error, urllib.parse, zlib
import urllib.request
import html as html_mod
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

_SERVER_DIR = os.path.dirname(os.path.abspath(__file__))
if _SERVER_DIR not in sys.path:
    sys.path.insert(0, _SERVER_DIR)
import apex_ops as apex_ops_mod  # noqa: E402
import auth_users as auth_users_mod  # noqa: E402
import browser_handoff as browser_handoff_mod  # noqa: E402
import chat as chat_mod  # noqa: E402
import echo_bridge as echo_bridge_mod  # noqa: E402
import expenses as expenses_mod  # noqa: E402
import event_bus as event_bus_mod  # noqa: E402
import http_pool as http_pool_mod  # noqa: E402
import jobs as jobs_mod  # noqa: E402
import link_preview as link_preview_mod  # noqa: E402
import mcp_servers as mcp_servers_mod  # noqa: E402
import places as places_mod  # noqa: E402
import activities as activities_mod
import trips as trips_mod
import movies as movies_mod  # noqa: E402
import media_lifecycle as media_lifecycle_mod  # noqa: E402
import presence as presence_mod  # noqa: E402
import projector as projector_mod  # noqa: E402
import projector_remote as projector_remote_mod  # noqa: E402
import scenes as scenes_mod  # noqa: E402
import scheduler as scheduler_mod  # noqa: E402
import sms as sms_mod  # noqa: E402
import subsync as subsync_mod  # noqa: E402
import subtitle_offset as subtitle_offset_mod  # noqa: E402
import t3client as t3client_mod  # noqa: E402
import usage as usage_mod  # noqa: E402
import watch as watch_mod  # noqa: E402

CHAT = None
BROWSER_HANDOFF = None
WATCH = None
SUBTITLE_OFFSETS = None
PROJECTOR = None
PROJECTOR_REMOTE = None
T3_OAUTH_WATCHER = None
SCHEDULER = None
ECHO = None
PRESENCE = None
SCENES = None
JOBS = None
AUTH_USERS = None
SMS = None
EXPENSES = None
PLACES = None
MOVIES = None
ACTIVITIES = None
TRIPS = None
EVENT_BUS = event_bus_mod.TopicEventBus()
DOWNLOADS_PUBLISHER = None
SYNCPLAY_PUBLISHER = None
VITALS_BRIDGE = None
AUTO_SUBSYNC = None
SEEDING_MGR = None
STALLED_CLEANER = None
_SERVICES_PUSH_LOCK = threading.Lock()
_SERVICES_PUSH_TIMER = None
_EVENT_BUS_HOOKS_INSTALLED = False


def _presence_engine():
    global PRESENCE
    if PRESENCE is None:
        PRESENCE = presence_mod.PresenceEngine()
    return PRESENCE


def _echo_bridge():
    global ECHO
    if ECHO is None:
        ECHO = echo_bridge_mod.EchoBridge(
            presence_fn=lambda: _presence_engine().state(),
        )
    return ECHO


def _auth_users():
    global AUTH_USERS
    if AUTH_USERS is None:
        AUTH_USERS = auth_users_mod.AuthStore()
    return AUTH_USERS


def _jobs_service():
    global JOBS
    if JOBS is None:
        # One isolated JobsService per profile (ayush = SWE default, amrita = law), routed by ?profile=.
        JOBS = jobs_mod.JobsRegistry(publish=lambda topic, payload: EVENT_BUS.publish(topic, topic, payload))
    return JOBS


def _places_service():
    global PLACES
    if PLACES is None:
        PLACES = places_mod.PlacesService()
    return PLACES


def _movies_service():
    global MOVIES
    if MOVIES is None:
        MOVIES = movies_mod.MoviesService(seerr_fn=lambda: SEERR)
    return MOVIES


def _activities_service():
    global ACTIVITIES
    if ACTIVITIES is None:
        ACTIVITIES = activities_mod.ActivitiesService()
    return ACTIVITIES


def _trips_service():
    global TRIPS
    if TRIPS is None:
        TRIPS = trips_mod.TripsService()
    return TRIPS


def _ensure_trips_schema():
    """Create the Trips tables in places.db at start-up (schema only, never any rows)."""
    try:
        _trips_service().store
    except Exception as e:  # a broken logbook must never stop pc-api
        print(f"trips: schema setup failed: {type(e).__name__}: {e}", file=sys.stderr)


def _move_outings_to_activities():
    """One-time move of old Places outings into Activities; retried on the next start if it fails."""
    try:
        moved = activities_mod.migrate_from_places(_places_service(), _activities_service())
        if moved:
            print(f"activities: moved {len(moved)} places: {', '.join(moved)}", flush=True)
    except Exception as e:  # a broken logbook must never stop pc-api
        print(f"activities: move from places failed: {type(e).__name__}: {e}", file=sys.stderr)


def _sms_store():
    global SMS
    if SMS is None:
        SMS = sms_mod.SmsStore()
    return SMS


def _expenses_notify(title, body, link=None, extra=None):
    """Expense pushes go through the same router as pcnotify.py, under their own category.
    Only the running server (main() sets NOTIFY) may push; imported copies (tests, scripts) never do."""
    if NOTIFY is None:
        print(f"expenses: push suppressed (no notify router in this process): {title}", file=sys.stderr)
        return None
    return NOTIFY.send("expenses", title, body, link=link, extra=extra)


def _expenses_service():
    global EXPENSES
    if EXPENSES is None:
        EXPENSES = expenses_mod.ExpenseService(notifier=_expenses_notify)
    return EXPENSES


def _expenses_post(path, b):
    """POST /api/expenses/{sync,<id>/confirm,<id>/ignore} -> (code, payload) or None if not an expenses path."""
    if path == "/api/expenses/sync":
        srcs = b.get("sources")
        if srcs is not None and (not isinstance(srcs, list) or not all(isinstance(x, str) for x in srcs)):
            return 400, {"error": "sources must be a list of strings"}
        try:
            res = _expenses_service().request_sync(srcs or None, allow_browser=bool(b.get("browser", True)))
        except ValueError as e:
            return 400, {"error": str(e)}
        return 202, {"ok": True, **res}
    m = re.fullmatch(r"/api/expenses/(\d{1,12})/(confirm|ignore)", path)
    if not m:
        return None
    svc = _expenses_service()
    if m.group(2) == "ignore":
        return svc.ignore(int(m.group(1)))
    return svc.confirm(int(m.group(1)), b)


def _scene_runner():
    global SCENES
    if SCENES is None:
        SCENES = scenes_mod.SceneRunner(
            projector_fn=_projector_controller,
            projector_remote_fn=_projector_remote_controller,
            echo_fn=_echo_bridge,
            syncplay_groups_fn=lambda: _watch_service().syncplay_groups(),
            downloads_fn=lambda: DOWNLOADS.active() if DOWNLOADS is not None else {"downloads": []},
        )
    return SCENES


def _projector_controller():
    global PROJECTOR
    if PROJECTOR is None:
        PROJECTOR = projector_mod.ProjectorController(
            config_fn=lambda: CONFIG,
            save_config_fn=save_config,
        )
    return PROJECTOR


def _on_projector_remote_status_change(payload):
    """Fan out live androidtvremote2 TLS callbacks into unified SSE & TV session streams."""
    EVENT_BUS.publish("projector", "projector", payload)
    hub = _TV_SESSION_HUB
    if hub is not None:
        hub.broadcast_projector_remote(payload)


def _projector_remote_controller():
    global PROJECTOR_REMOTE
    if PROJECTOR_REMOTE is None:
        PROJECTOR_REMOTE = projector_remote_mod.ProjectorRemoteController(
            projector_controller=_projector_controller(),
        )
        PROJECTOR_REMOTE.add_status_listener(_on_projector_remote_status_change)
    return PROJECTOR_REMOTE


def _schedule_services_bus_publish(delay_s=0.15):
    """Coalesce bursts of systemd/VPN/agent state changes into one debounced SSE push."""
    global _SERVICES_PUSH_TIMER
    if EVENT_BUS.subscriber_count("services") == 0:
        return
    with _SERVICES_PUSH_LOCK:
        if _SERVICES_PUSH_TIMER is not None:
            return

        def _fire():
            global _SERVICES_PUSH_TIMER
            with _SERVICES_PUSH_LOCK:
                _SERVICES_PUSH_TIMER = None
            if EVENT_BUS.subscriber_count("services") == 0:
                return
            try:
                invalidate_services_cache()
                invalidate_health_cache()
                report = health_report()
                EVENT_BUS.publish("services", "health", report)
                units = ((report.get("services") or {}).get("units") or []) if isinstance(report, dict) else []
                EVENT_BUS.publish("services", "services", {"services": units, "ts": int(time.time())})
            except Exception as exc:
                print(f"event-bus services publish failed: {type(exc).__name__}: {exc}", file=sys.stderr, flush=True)

        t = threading.Timer(max(0.01, float(delay_s)), _fire)
        t.daemon = True
        _SERVICES_PUSH_TIMER = t
        t.start()


def _subtitle_offset_store():
    global SUBTITLE_OFFSETS
    if SUBTITLE_OFFSETS is None or SUBTITLE_OFFSETS.data_dir != DATA_DIR:
        SUBTITLE_OFFSETS = subtitle_offset_mod.SubtitleOffsetStore(DATA_DIR)
    return SUBTITLE_OFFSETS


def _browser_handoff():
    global BROWSER_HANDOFF
    if BROWSER_HANDOFF is None:
        BROWSER_HANDOFF = browser_handoff_mod.BrowserHandoffManager(
            push_notify_fn=lambda sess, ev: NOTIFY.send_browser_handoff(sess, ev) if NOTIFY is not None else None,
            hub_publish_fn=lambda ev_name, payload: HUB.publish(ev_name, payload) if HUB is not None else None,
            chat_emit_fn=lambda _ev_name, payload: CHAT.emit_browser_handoff(payload) if CHAT is not None else None,
            wake_fn=lambda payload: _chat_manager().handle_wake(payload),
        )
    return BROWSER_HANDOFF


def _chat_manager():
    global CHAT
    if CHAT is None:
        CHAT = chat_mod.ChatManager(
            notify=NOTIFY,
            watch_t3_events=True,
            jobs_fn=_jobs_service,
            browser_handoffs_fn=lambda: _browser_handoff().list_active_cached(),
        )
    return CHAT


MEMBER_CHATS = {}
_MEMBER_CHATS_LOCK = threading.Lock()


def _agent_usage_snapshot():
    """Cached agent usage only: a chat message must never wait for a usage refresh."""
    if AGENT_USAGE._cached is None:
        AGENT_USAGE._ensure_bg_refresh()
        return {}
    return AGENT_USAGE.get()[1]


def _member_chat_manager(principal):
    """The isolated ChatManager of one member: own history, uploads, SSE stream and T3 thread."""
    uid = str(principal.user_id).strip().lower()
    with _MEMBER_CHATS_LOCK:
        mgr = MEMBER_CHATS.get(uid)
        if mgr is None:
            mgr = MEMBER_CHATS[uid] = chat_mod.MemberChatManager(
                user_id=uid,
                display_name=principal.display_name,
                data_dir=DATA_DIR,
                usage_fn=_agent_usage_snapshot,
                notify=NOTIFY,
                watch_t3_events=True,
                jobs_fn=_jobs_service,
            )
        return mgr


def _request_chat_manager():
    """Chat of whoever made this request. `_chat_manager()` is always the admin's."""
    principal = auth_users_mod.get_current_principal()
    if principal is not None and not principal.is_admin:
        return _member_chat_manager(principal)
    return _chat_manager()


def _scheduler():
    global SCHEDULER
    if SCHEDULER is None:
        SCHEDULER = scheduler_mod.AgentScheduler(
            wake_fn=lambda payload: _chat_manager().handle_wake(payload),
        )
    return SCHEDULER


def _watch_service():
    global WATCH
    if WATCH is None:
        WATCH = watch_mod.WatchService(
            seerr_client_fn=lambda: SEERR,
            jellyfin_url_fn=lambda: JELLYFIN_URL,
            jellyfin_key_fn=_jellyfin_api_key,
            arr_config_fn=lambda: ARR,
            downloads_fn=lambda: DOWNLOADS,
            preferred_user_fn=lambda: auth_users_mod.get_active_jellyfin_user(str(CONFIG.get("jellyfin_user") or "ayush")),
            jellyfin_public_url_fn=lambda: str(CONFIG.get("jellyfin_public_url") or "").strip(),
            subtitle_offset_fn=lambda item_id: _subtitle_offset_store().get_offset(item_id),
        )
    return WATCH

_FILE_KEY_CACHE_LOCK = threading.Lock()
_FILE_KEY_CACHE = {}  # (kind, path) -> (mtime_ns, value)


def _read_cached_text_key(path):
    """Read a single-line secret key file, cached in memory by (path, mtime_ns)."""
    try:
        mtime_ns = os.stat(path).st_mtime_ns
    except OSError:
        with _FILE_KEY_CACHE_LOCK:
            _FILE_KEY_CACHE.pop(("text", path), None)
        raise
    cache_key = ("text", path)
    with _FILE_KEY_CACHE_LOCK:
        cached = _FILE_KEY_CACHE.get(cache_key)
        if cached and cached[0] == mtime_ns:
            return cached[1]
    with open(path) as f:
        key = f.read().strip()
    if not key:
        raise ValueError(f"empty key file: {path}")
    with _FILE_KEY_CACHE_LOCK:
        _FILE_KEY_CACHE[cache_key] = (mtime_ns, key)
    return key


def _read_arr_api_key(conf):
    """Read Radarr/Sonarr XML <ApiKey>, cached in memory by (path, mtime_ns)."""
    try:
        mtime_ns = os.stat(conf).st_mtime_ns
    except OSError:
        with _FILE_KEY_CACHE_LOCK:
            _FILE_KEY_CACHE.pop(("arr", conf), None)
        raise
    cache_key = ("arr", conf)
    with _FILE_KEY_CACHE_LOCK:
        cached = _FILE_KEY_CACHE.get(cache_key)
        if cached and cached[0] == mtime_ns:
            return cached[1]
    with open(conf) as f:
        m = re.search(r"<ApiKey>(\w+)</ApiKey>", f.read())
    if not m:
        raise ValueError(f"ApiKey missing in {conf}")
    key = m.group(1)
    with _FILE_KEY_CACHE_LOCK:
        _FILE_KEY_CACHE[cache_key] = (mtime_ns, key)
    return key


def _read_seerr_api_key(settings_file):
    """Read Seerr main.apiKey from settings.json, cached in memory by (path, mtime_ns)."""
    try:
        mtime_ns = os.stat(settings_file).st_mtime_ns
    except OSError:
        with _FILE_KEY_CACHE_LOCK:
            _FILE_KEY_CACHE.pop(("seerr", settings_file), None)
        raise
    cache_key = ("seerr", settings_file)
    with _FILE_KEY_CACHE_LOCK:
        cached = _FILE_KEY_CACHE.get(cache_key)
        if cached and cached[0] == mtime_ns:
            return cached[1]
    with open(settings_file) as f:
        key = (json.load(f).get("main") or {}).get("apiKey") or ""
    if not key:
        raise ValueError("Seerr API key missing")
    with _FILE_KEY_CACHE_LOCK:
        _FILE_KEY_CACHE[cache_key] = (mtime_ns, key)
    return key


def _accepts_gzip(header_val):
    if not header_val:
        return False
    for part in header_val.lower().split(","):
        tok = part.strip()
        if not tok:
            continue
        name, _, params = tok.partition(";")
        if name.strip() == "gzip":
            if "q=0" in params.replace(" ", ""):
                # Respect explicit q=0 / q=0.0 rejection while allowing q=0.5 etc.
                q_val = params.replace(" ", "").split("q=", 1)[1].split(";", 1)[0]
                try:
                    if float(q_val) <= 0.0:
                        return False
                except ValueError:
                    pass
            return True
    return False


HOME = os.path.expanduser("~")
PORT = int(os.environ.get("PCAPI_PORT", "1990"))
ROOTD_SOCK = os.environ.get("ROOTD_SOCK", "/run/rootd/rootd.sock")
ROOTD_INSTALLED_MARK = os.environ.get("ROOTD_INSTALLED_MARK", "/usr/local/lib/rootd/rootd.py")
CONF_DIR = os.path.join(HOME, ".config", "pc-control")
DATA_DIR = os.environ.get("PCAPI_DATA", os.path.join(HOME, ".local", "share", "pc-control"))
UNIT_DIR = os.path.join(HOME, ".config", "systemd", "user")
VERSION = 1


def load_json(p, default):
    try:
        with open(p) as f: return json.load(f)
    except (FileNotFoundError, ValueError):
        return default


CONFIG = load_json(os.path.join(CONF_DIR, "pcapi.json"), {})
PCAPI_CONF = os.path.join(CONF_DIR, "pcapi.json")


def save_config(updates, path=None):
    """Merge a few settings into ~/.config/pc-control/pcapi.json (mode 600) without dropping the rest."""
    path = path or PCAPI_CONF
    current = load_json(path, {})
    if not isinstance(current, dict): current = {}
    current.update(updates)
    os.makedirs(os.path.dirname(path), mode=0o700, exist_ok=True)
    tmp = path + ".tmp"
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    try:
        with os.fdopen(fd, "w") as f: json.dump(current, f, indent=1)
        os.replace(tmp, path)
    except Exception:
        try: os.remove(tmp)
        except OSError: pass
        raise
    if os.path.abspath(path) == os.path.abspath(PCAPI_CONF): CONFIG.update(updates)


def tailnet_owner():
    try:
        d = json.loads(subprocess.run(["tailscale", "status", "--json"], capture_output=True, timeout=10).stdout)
        login = d["User"][str(d["Self"]["UserID"])]["LoginName"]
        return login.strip() if isinstance(login, str) and login.strip() else None
    except Exception:
        return None


_ALLOWED_LOGINS_LOCK = threading.Lock()
_ALLOWED_LOGINS_RETRY_INTERVAL = 5.0
_ALLOWED_LOGINS_LAST_ATTEMPT = None


def _configured_allowed_logins():
    """Return explicitly configured allowed logins (env or pcapi.json), or None if auto-discovery applies."""
    env_val = os.environ.get("PCAPI_ALLOWED_LOGINS")
    if env_val is not None:
        return {s.strip() for s in env_val.split(",") if s.strip()}
    cfg_val = CONFIG.get("allowed_logins")
    if cfg_val:
        if isinstance(cfg_val, str):
            return {s.strip() for s in cfg_val.split(",") if s.strip()}
        return {str(s).strip() for s in cfg_val if str(s).strip()}
    return None


def _init_allowed_logins():
    configured = _configured_allowed_logins()
    if configured is not None:
        return configured
    owner = tailnet_owner()
    return {owner} if owner else set()


def get_allowed_logins():
    """Return allowed tailnet logins, lazily retrying tailnet discovery if startup raced tailscaled."""
    global ALLOWED_LOGINS, _ALLOWED_LOGINS_LAST_ATTEMPT
    logins = ALLOWED_LOGINS
    if logins:
        return logins
    configured = _configured_allowed_logins()
    if configured is not None:
        if configured:
            ALLOWED_LOGINS = configured
        return configured
    with _ALLOWED_LOGINS_LOCK:
        logins = ALLOWED_LOGINS
        if logins:
            return logins
        now = time.monotonic()
        if (_ALLOWED_LOGINS_LAST_ATTEMPT is not None
                and (now - _ALLOWED_LOGINS_LAST_ATTEMPT) < _ALLOWED_LOGINS_RETRY_INTERVAL):
            return logins
        try:
            owner = tailnet_owner()
        finally:
            _ALLOWED_LOGINS_LAST_ATTEMPT = time.monotonic()
        if owner:
            ALLOWED_LOGINS = {owner}
            print(f"pc-api discovered allowed tailnet logins: {sorted(ALLOWED_LOGINS)}", flush=True)
            return ALLOWED_LOGINS
        return logins


def _start_allowed_logins_retry(stop_event, intervals=None):
    """Lightweight startup retry loop when initial tailscale discovery raced tailscaled at boot."""
    if ALLOWED_LOGINS or _configured_allowed_logins() is not None:
        return None
    if intervals is None:
        intervals = (2.0,) + (_ALLOWED_LOGINS_RETRY_INTERVAL + 0.25,) * 12

    def _run():
        for delay in intervals:
            if stop_event.wait(delay):
                return
            if ALLOWED_LOGINS or _configured_allowed_logins() is not None:
                return
            if get_allowed_logins():
                return

    t = threading.Thread(target=_run, name="pcapi-tailnet-discover", daemon=True)
    t.start()
    return t


ALLOWED_LOGINS = _init_allowed_logins()
ALLOW_UNAUTH_LOCAL = os.environ.get("PCAPI_ALLOW_LOCAL", "1") == "1"
LOCAL_TOKEN_FILE = os.environ.get("PCAPI_LOCAL_TOKEN", os.path.join(CONF_DIR, "local-token"))
API_TOKEN_FILE = os.path.join(CONF_DIR, "api-token")
APEX_SYNC_TOKEN_FILE = os.environ.get("PCAPI_APEX_SYNC_TOKEN", os.path.join(CONF_DIR, "apex-sync-token"))
APEX_DATA_DIR = os.environ.get("PCAPI_APEX_DATA", os.path.join(HOME, ".local", "share", "apex"))
APEX_MAX_UPLOAD_BYTES = 50 * 1024 * 1024
APEX_SQLITE_MAGIC = b"SQLite format 3\x00"
APEX_REQUIRED_TABLES = frozenset({"workouts", "workout_sessions", "workout_session_sets"})
CF_ACCESS_TOKEN_FILE = os.path.join(CONF_DIR, "cf-access-token.json")
DEFAULT_PUBLIC_API_URL = "https://api.neekhar.dev"
SSE_KEEPALIVE_SEC = 20

PROXY_UPSTREAMS = {
    "vitals": os.environ.get("PCAPI_VITALS_URL", "http://127.0.0.1:1989/vitals/api").rstrip("/"),
    "detect": os.environ.get("PCAPI_DETECT_URL", "http://127.0.0.1:1986/detect").rstrip("/"),
    "ptz": os.environ.get("PCAPI_PTZ_URL", "http://127.0.0.1:1985/ptz").rstrip("/"),
    "music": os.environ.get("PCAPI_MUSIC_URL", "http://127.0.0.1:1988/music").rstrip("/"),
}
PROXY_TIMEOUT = 15
PROXY_MUSIC_PLAY_TIMEOUT = 60
PROXY_MAX_REQ_BODY = 2 * 1024 * 1024
PROXY_MAX_RESP_BODY = 16 * 1024 * 1024


_TOKEN_FILE_CACHE_LOCK = threading.Lock()
_TOKEN_FILE_CACHE = {}  # path -> (mtime_ns, size, value)


def _read_token_file_cached(path):
    """Read a small token file with mtime/size-keyed in-memory caching."""
    try:
        st = os.stat(path)
    except OSError:
        with _TOKEN_FILE_CACHE_LOCK:
            _TOKEN_FILE_CACHE.pop(path, None)
        return None
    sig = (st.st_mtime_ns, st.st_size)
    with _TOKEN_FILE_CACHE_LOCK:
        cached = _TOKEN_FILE_CACHE.get(path)
        if cached is not None and cached[0] == sig:
            return cached[1]
    try:
        with open(path, encoding="utf-8") as f:
            s = f.read().strip() or None
    except OSError:
        return None
    with _TOKEN_FILE_CACHE_LOCK:
        _TOKEN_FILE_CACHE[path] = (sig, s)
    return s


def local_token():
    """Shared bearer token for localhost requests without tailscale-serve headers, auto-created (0600)."""
    cached = _read_token_file_cached(LOCAL_TOKEN_FILE)
    if cached:
        return cached
    os.makedirs(os.path.dirname(LOCAL_TOKEN_FILE), mode=0o700, exist_ok=True)
    s = secrets.token_urlsafe(32)
    fd = os.open(LOCAL_TOKEN_FILE, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w") as f: f.write(s + "\n")
    _read_token_file_cached(LOCAL_TOKEN_FILE)
    return s


def local_token_authorized(headers):
    tok = local_token()
    cands = [headers.get("X-PC-Local-Token") or ""]
    a = (headers.get("Authorization") or "").strip()
    if a.lower().startswith("bearer "):
        cands.append(a[7:].strip())
    return any(c and secrets.compare_digest(c, tok) for c in cands)


def load_api_token():
    """Read unified API bearer token from PCAPI_API_TOKEN env var (path or literal) or ~/.config/pc-control/api-token."""
    env_val = os.environ.get("PCAPI_API_TOKEN")
    if env_val is not None:
        raw = env_val.strip()
        if not raw:
            return None
        if os.path.sep in raw:
            return _read_token_file_cached(raw)
        return raw
    return _read_token_file_cached(API_TOKEN_FILE)


def api_token_authorized(headers):
    """Verify `Authorization: Bearer <token>` against the unified public API bearer token."""
    tok = load_api_token()
    if not tok:
        return False
    auth = (headers.get("Authorization") or "").strip() if headers is not None else ""
    if not auth.lower().startswith("bearer "):
        return False
    cand = auth[7:].strip()
    return bool(cand) and secrets.compare_digest(cand, tok)


def apex_sync_token():
    """Dedicated bearer token for /pc/api/apex/* only, auto-created (mode 600)."""
    try:
        with open(APEX_SYNC_TOKEN_FILE, encoding="utf-8") as f:
            s = f.read().strip()
            if s:
                return s
    except FileNotFoundError:
        pass
    os.makedirs(os.path.dirname(APEX_SYNC_TOKEN_FILE), mode=0o700, exist_ok=True)
    s = secrets.token_urlsafe(32)
    fd = os.open(APEX_SYNC_TOKEN_FILE, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w", encoding="utf-8") as f:
        f.write(s + "\n")
    try:
        os.chmod(APEX_SYNC_TOKEN_FILE, 0o600)
    except OSError:
        pass
    return s


def apex_sync_token_authorized(headers):
    """Verify `Authorization: Bearer <token>` against the scoped Apex sync token."""
    tok = apex_sync_token()
    if not tok:
        return False
    auth = (headers.get("Authorization") or "").strip() if headers is not None else ""
    if not auth.lower().startswith("bearer "):
        return False
    cand = auth[7:].strip()
    return bool(cand) and hmac.compare_digest(cand, tok)


def load_cf_access_token():
    """Read Cloudflare Access service token JSON from PCAPI_CF_ACCESS_TOKEN (JSON or path) or ~/.config/pc-control/cf-access-token.json."""
    env_val = os.environ.get("PCAPI_CF_ACCESS_TOKEN")
    if env_val is not None:
        raw = env_val.strip()
        if not raw:
            return {}
        if raw.startswith("{"):
            try:
                parsed = json.loads(raw)
                return parsed if isinstance(parsed, dict) else {}
            except ValueError:
                return {}
        data = load_json(raw, {})
        return data if isinstance(data, dict) else {}
    data = load_json(CF_ACCESS_TOKEN_FILE, {})
    return data if isinstance(data, dict) else {}


def public_config():
    """Build the Tailscale/local-only public API sync payload for the Android app."""
    tok = load_api_token() or ""
    cf = load_cf_access_token()
    client_id = str(cf.get("client_id") or cf.get("cf_access_client_id") or "").strip()
    client_secret = str(cf.get("client_secret") or cf.get("cf_access_client_secret") or "").strip()
    hostname = str(cf.get("hostname") or "").strip()
    cfg_url = str(os.environ.get("PCAPI_PUBLIC_API_URL") or CONFIG.get("public_api_url") or "").strip()
    if cfg_url:
        api_url = cfg_url.rstrip("/")
    elif hostname:
        api_url = hostname.rstrip("/") if hostname.startswith(("http://", "https://")) else f"https://{hostname.rstrip('/')}"
    else:
        api_url = DEFAULT_PUBLIC_API_URL
    return {
        "api_url": api_url,
        "api_token": tok,
        "cf_access_client_id": client_id,
        "cf_access_client_secret": client_secret,
    }


def _has_path_traversal(raw_path):
    """Return True if raw or percent-decoded path contains '..' segments, backslashes, or NUL bytes."""
    for candidate in (raw_path, urllib.parse.unquote(raw_path)):
        if "\\" in candidate or "\x00" in candidate:
            return True
        if any(seg == ".." for seg in candidate.split("/")):
            return True
    return False


# ---------------------------------------------------------------- Watch Web SPA (/pc/watch/)

DEFAULT_WATCH_WEB_DIST_DIR = os.path.realpath(os.path.join(os.path.dirname(_SERVER_DIR), "web", "dist"))

WATCH_WEB_MIME_TYPES = {
    ".html": "text/html; charset=utf-8",
    ".js": "application/javascript; charset=utf-8",
    ".mjs": "application/javascript; charset=utf-8",
    ".css": "text/css; charset=utf-8",
    ".json": "application/json; charset=utf-8",
    ".webmanifest": "application/manifest+json; charset=utf-8",
    ".svg": "image/svg+xml",
    ".png": "image/png",
    ".jpg": "image/jpeg",
    ".jpeg": "image/jpeg",
    ".webp": "image/webp",
    ".ico": "image/x-icon",
    ".woff": "font/woff",
    ".woff2": "font/woff2",
    ".txt": "text/plain; charset=utf-8",
    ".map": "application/json; charset=utf-8",
    ".wasm": "application/wasm",
}

_WATCH_WEB_STATIC_EXTS = frozenset(WATCH_WEB_MIME_TYPES.keys()) - {".html"}
_WATCH_WEB_COMPRESSIBLE_PREFIXES = (
    "text/",
    "application/javascript",
    "application/json",
    "application/manifest+json",
    "image/svg+xml",
)


def _watch_web_dist_dir():
    override = (os.environ.get("PCAPI_WATCH_WEB_DIST") or "").strip()
    if override:
        return os.path.realpath(override)
    return DEFAULT_WATCH_WEB_DIST_DIR


def _watch_web_mime_type(file_path):
    ext = os.path.splitext(file_path)[1].lower()
    if ext in WATCH_WEB_MIME_TYPES:
        return WATCH_WEB_MIME_TYPES[ext]
    guessed, _ = mimetypes.guess_type(file_path)
    return guessed or "application/octet-stream"


# ---------------------------------------------------------------- rootd client

def rootd_call(msg, timeout=15):
    s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    s.settimeout(timeout)
    try:
        s.connect(ROOTD_SOCK)
        s.sendall((json.dumps(msg) + "\n").encode())
        data = b""
        while not data.endswith(b"\n"):
            c = s.recv(65536)
            if not c: break
            data += c
        return json.loads(data or b'{"error":"no reply from rootd"}')
    finally:
        s.close()


def rootd_state():
    if os.path.exists(ROOTD_SOCK):
        try:
            r = rootd_call({"op": "ping"}, timeout=3)
            return {"state": "ok", "version": r.get("version"), "devices": r.get("devices", 0)}
        except OSError:
            return {"state": "down"}
    return {"state": "down" if os.path.exists(ROOTD_INSTALLED_MARK) else "not_installed"}


# ---------------------------------------------------------------- event hub (rootd watch -> SSE clients)

class Hub:
    def __init__(self):
        self.clients, self.lock = set(), threading.Lock()
        self.status = "starting"
        threading.Thread(target=self.watch_loop, daemon=True, name="rootd-watch").start()

    def subscribe(self):
        q = queue.Queue(maxsize=200)
        with self.lock: self.clients.add(q)
        return q

    def unsubscribe(self, q):
        with self.lock: self.clients.discard(q)

    def publish(self, event, data):
        msg = (event, data)
        with self.lock:
            for q in list(self.clients):
                try: q.put_nowait(msg)
                except queue.Full:      # client is not reading: drop it, the app reconnects
                    self.clients.discard(q)
                    try: q.get_nowait(); q.put_nowait(None)
                    except (queue.Empty, queue.Full): pass
        if EVENT_BUS.subscriber_count("root") > 0:
            EVENT_BUS.publish("root", event, data)

    def set_status(self, st, pending=None):
        if st != self.status or pending is not None:
            self.status = st
            self.publish("rootd", {"state": st, **({"pending": pending} if pending is not None else {})})

    def watch_loop(self):
        while True:
            try:
                s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
                s.settimeout(60)        # rootd pings every 20 s while watchers are attached
                s.connect(ROOTD_SOCK)
                s.sendall(b'{"op":"watch"}\n')
                f = s.makefile("rb")
                for line in f:
                    ev = json.loads(line)
                    t = ev.get("type")
                    if t == "hello": self.set_status("ok", ev.get("pending", []))
                    elif t in ("request", "update"):
                        self.publish(t, ev["request"])
                        if NOTIFY: NOTIFY.on_root_event(t, ev["request"])
                    elif t == "enrolled": self.publish("enrolled", {"fingerprint": ev.get("fingerprint")})
                    elif t == "rate_limited":
                        self.publish("rate_limited", ev)
                        if NOTIFY:
                            NOTIFY.send_async("system", "Root approval rate limited",
                                              "rootd rate-limited command submissions from the laptop.")
                raise OSError("watch closed")
            except (OSError, ValueError):
                self.set_status(rootd_state()["state"])
                time.sleep(float(os.environ.get("PCAPI_ROOTD_RETRY_SEC", "3")))


HUB = None
PUSH = None


# ---------------------------------------------------------------- push (FCM HTTP v1)

FCM_SA = os.environ.get("PCAPI_FCM_SA", os.path.join(CONF_DIR, "fcm-service-account.json"))
FCM_API = os.environ.get("PCAPI_FCM_API", "https://fcm.googleapis.com").rstrip("/")
FCM_SCOPE = "https://www.googleapis.com/auth/firebase.messaging"
TOKEN_RE = re.compile(r"^[A-Za-z0-9_:\-]{20,4096}$")
MAX_TOKENS = 10

PUSH_APPS = frozenset({"pccontrol", "watch"})
DEFAULT_PUSH_APP = "pccontrol"
DEFAULT_PUSH_USER = "ayush"

# Categories and payload kinds owned by the standalone Watch app (com.neekhar.watch).
# Everything else belongs to PC Control (com.neekhar.pccontrol) and NEVER routes to Watch tokens.
WATCH_PUSH_CATEGORIES = frozenset({
    "available",
    "grabbed",
    "problems",
    "qwen_done",
    "live",
    "media",
    "jellyfin",
    "watch",
    "downloads",
    "syncplay",
})

WATCH_PUSH_KINDS = frozenset({
    "downloads",
    "tv_session",
    "tv_remote",
    "watch",
    "jellyfin",
    "syncplay",
    "media_ready",
    "media",
})


def _normalize_push_app(raw):
    """Normalize optional push app ('pccontrol' | 'watch'). None/empty -> 'pccontrol'; invalid -> None."""
    if raw is None:
        return DEFAULT_PUSH_APP
    if not isinstance(raw, str):
        return None
    val = raw.strip().lower()
    if not val:
        return DEFAULT_PUSH_APP
    return val if val in PUSH_APPS else None


def _token_app(meta):
    """Return normalized app ('pccontrol' | 'watch') for a stored token record; legacy records default to 'pccontrol'."""
    if isinstance(meta, dict):
        raw = meta.get("app")
        if isinstance(raw, str):
            val = raw.strip().lower()
            if val in PUSH_APPS:
                return val
    return DEFAULT_PUSH_APP


def _token_user(meta):
    """Return normalized user_id owner for a stored token record; legacy records default to admin ('ayush')."""
    if isinstance(meta, dict):
        raw = meta.get("user_id")
        if isinstance(raw, str) and raw.strip():
            return raw.strip().lower()
    return DEFAULT_PUSH_USER


def resolve_push_target_app(data, target_app=None):
    """Determine which app ('watch' or 'pccontrol') owns a given FCM data payload."""
    if target_app is not None:
        norm = _normalize_push_app(target_app)
        if norm is not None:
            return norm
    if not isinstance(data, dict):
        return DEFAULT_PUSH_APP
    explicit = data.get("target_app")
    if explicit is not None:
        norm = _normalize_push_app(explicit)
        if norm is not None:
            return norm
    kind = str(data.get("kind") or "").strip().lower()
    if kind in WATCH_PUSH_KINDS:
        return "watch"
    cat = str(data.get("cat") or "").strip().lower()
    if cat in WATCH_PUSH_CATEGORIES:
        return "watch"
    return DEFAULT_PUSH_APP


def b64url(b):
    return base64.urlsafe_b64encode(b).rstrip(b"=").decode()


def short(token):
    return "…" + token[-6:]


def clip(s, n):
    s = " ".join(str(s or "").split())
    return s if len(s) <= n else s[:n - 1] + "…"


class Push:
    """Registered FCM tokens (DATA_DIR/push-tokens.json, mode 600) + an FCM HTTP v1 sender.
    The service-account key is read from disk, kept in memory and never logged or returned."""

    def __init__(self, sa_path=FCM_SA, data_dir=DATA_DIR, api=FCM_API):
        self.sa_path, self.api = sa_path, api
        self.tokens_file = os.path.join(data_dir, "push-tokens.json")
        self.lock = threading.Lock()
        t = load_json(self.tokens_file, {})
        self.tokens = {k: v for k, v in t.items() if TOKEN_RE.match(k) and isinstance(v, dict)} \
            if isinstance(t, dict) else {}
        self._sa, self._access = None, (None, 0.0)
        self.q = queue.Queue(maxsize=500)
        threading.Thread(target=self.send_loop, daemon=True).start()

    # ---- tokens
    def configured(self):
        return os.path.exists(self.sa_path)

    def save(self):
        os.makedirs(os.path.dirname(self.tokens_file), exist_ok=True)
        tmp = self.tokens_file + ".tmp"
        fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        with os.fdopen(fd, "w") as f: json.dump(self.tokens, f, indent=1)
        os.replace(tmp, self.tokens_file)

    def register(self, token, name, app=None, user_id=None):
        if not isinstance(token, str) or not TOKEN_RE.match(token): return 400, {"error": "bad token"}
        app_val = _normalize_push_app(app)
        if app_val is None:
            return 400, {"error": "invalid app (must be pccontrol or watch)"}
        uid = str(user_id).strip().lower() if isinstance(user_id, str) and user_id.strip() else None
        now = int(time.time())
        with self.lock:
            old = self.tokens.get(token) or {}
            rec = {
                "name": clip(name, 80) or "phone",
                "app": app_val,
                "added": old.get("added", now),
                "seen": now,
            }
            eff_uid = uid or (old.get("user_id") if isinstance(old.get("user_id"), str) and old.get("user_id").strip() else None)
            if eff_uid:
                rec["user_id"] = eff_uid
            self.tokens[token] = rec
            while len(self.tokens) > MAX_TOKENS:     # keep the most recently seen phones
                del self.tokens[min(self.tokens, key=lambda k: self.tokens[k].get("seen", 0))]
            self.save()
            n = len(self.tokens)
        return 200, {"ok": True, "registered": True, "app": app_val, "devices": n, "configured": self.configured()}

    def unregister(self, token):
        with self.lock:
            found = self.tokens.pop(token, None) is not None
            if found: self.save()
        return found

    def status(self, token=None):
        with self.lock:
            devices_list = []
            by_app = {a: 0 for a in sorted(PUSH_APPS)}
            for tok, meta in self.tokens.items():
                app_name = _token_app(meta)
                by_app[app_name] = by_app.get(app_name, 0) + 1
                entry = {
                    "token": short(tok),
                    "name": meta.get("name") or "phone",
                    "app": app_name,
                    "added": meta.get("added"),
                    "seen": meta.get("seen"),
                }
                if meta.get("user_id"):
                    entry["user_id"] = meta["user_id"]
                devices_list.append(entry)
            out = {
                "configured": self.configured(),
                "devices": len(self.tokens),
                "by_app": by_app,
                "registered_devices": devices_list,
            }
            if token is not None:
                reg = token in self.tokens
                out["registered"] = reg
                if reg:
                    out["app"] = _token_app(self.tokens[token])
            return out

    # ---- OAuth2 (service-account JWT -> access token, cached until shortly before it expires)
    def service_account(self):
        if self._sa is None:
            with open(self.sa_path) as f: sa = json.load(f)
            from cryptography.hazmat.primitives import serialization
            key = serialization.load_pem_private_key(sa["private_key"].encode(), password=None)
            self._sa = {"key": key, "email": sa["client_email"], "kid": sa.get("private_key_id"),
                        "token_uri": sa.get("token_uri") or "https://oauth2.googleapis.com/token",
                        "project": sa["project_id"]}
        return self._sa

    def access_token(self, force=False):
        with self.lock:
            tok, exp = self._access
            if tok and not force and time.time() < exp - 120: return tok
        from cryptography.hazmat.primitives import hashes
        from cryptography.hazmat.primitives.asymmetric import padding
        sa = self.service_account()
        now = int(time.time())
        head = {"alg": "RS256", "typ": "JWT", **({"kid": sa["kid"]} if sa["kid"] else {})}
        claims = {"iss": sa["email"], "scope": FCM_SCOPE, "aud": sa["token_uri"], "iat": now, "exp": now + 3600}
        signing = b64url(json.dumps(head).encode()) + "." + b64url(json.dumps(claims).encode())
        sig = sa["key"].sign(signing.encode(), padding.PKCS1v15(), hashes.SHA256())
        form = urllib.parse.urlencode({"grant_type": "urn:ietf:params:oauth:grant-type:jwt-bearer",
                                       "assertion": signing + "." + b64url(sig)}).encode()
        try:
            _, _, raw = http_pool_mod.request_bytes(
                "POST",
                sa["token_uri"],
                headers={"Content-Type": "application/x-www-form-urlencoded"},
                body=form,
                timeout=20.0,
            )
            d = json.loads(raw)
        except urllib.error.HTTPError as e:
            try: err = json.load(e).get("error", "")
            except ValueError: err = ""
            raise RuntimeError(f"OAuth token request failed: HTTP {e.code} {err}") from None
        with self.lock:
            self._access = (d["access_token"], time.time() + int(d.get("expires_in", 3600)))
        return d["access_token"]

    # ---- sending
    def send_one(self, token, data, high=True, ttl=3600):
        """-> (ok, error_code_or_None, dead_token)"""
        sa = self.service_account()
        msg = {"message": {"token": token, "data": {k: str(v) for k, v in data.items()},
                           "android": {"priority": "HIGH" if high else "NORMAL", "ttl": f"{max(1, int(ttl))}s"}}}
        body = json.dumps(msg, ensure_ascii=False).encode()
        url = f"{self.api}/v1/projects/{sa['project']}/messages:send"
        for attempt in (0, 1):
            headers = {
                "Authorization": "Bearer " + self.access_token(force=attempt > 0),
                "Content-Type": "application/json; charset=utf-8",
            }
            try:
                _, _, raw = http_pool_mod.request_bytes("POST", url, headers=headers, body=body, timeout=20.0)
                if raw:
                    json.loads(raw)
                return True, None, False
            except urllib.error.HTTPError as e:
                try: err = json.load(e).get("error", {})
                except ValueError: err = {}
                if e.code == 401 and attempt == 0: continue        # stale access token: refresh once
                codes = [d.get("errorCode") for d in err.get("details", []) if isinstance(d, dict)]
                code = next((c for c in codes if c), None) or err.get("status") or f"HTTP {e.code}"
                dead = e.code == 404 or "UNREGISTERED" in codes or (
                    code == "INVALID_ARGUMENT" and "registration token" in str(err.get("message", "")).lower())
                return False, code, dead
        return False, "UNAUTHENTICATED", False

    def _select_targets_locked(self, data, only=None, target_app=None, user_id=None):
        """Select (token, meta) pairs respecting explicit `only`, per-user ownership, and smart app routing.

        Routing policy:
        - `watch` alerts: for each matching user, send ONLY to that user's 'watch' tokens if any exist;
          otherwise fall back to that user's 'pccontrol' tokens (zero dropped alerts on single-app phones).
        - `pccontrol` alerts: send ONLY to 'pccontrol' tokens (never leak chat/root/system/handoff to 'watch').
        """
        if only is not None:
            return [(only, self.tokens[only])] if only in self.tokens else []
        resolved_app = resolve_push_target_app(data, target_app=target_app)
        raw_uid = user_id if user_id is not None else (data.get("user_id") if isinstance(data, dict) else None)
        target_uid = str(raw_uid).strip().lower() if isinstance(raw_uid, str) and raw_uid.strip() else None

        by_owner = {}
        for tok, meta in self.tokens.items():
            owner = _token_user(meta)
            if target_uid is not None and owner != target_uid:
                continue
            by_owner.setdefault(owner, []).append((tok, meta))

        selected = []
        for owner_items in by_owner.values():
            if resolved_app == "watch":
                watch_items = [(t, m) for t, m in owner_items if _token_app(m) == "watch"]
                if watch_items:
                    selected.extend(watch_items)
                else:
                    selected.extend((t, m) for t, m in owner_items if _token_app(m) == "pccontrol")
            else:
                selected.extend((t, m) for t, m in owner_items if _token_app(m) == "pccontrol")
        return selected

    def send_all(self, data, high=True, ttl=3600, only=None, target_app=None, user_id=None):
        with self.lock:
            targets = self._select_targets_locked(data, only=only, target_app=target_app, user_id=user_id)
        results = []
        for t, meta in targets:
            try: ok, code, dead = self.send_one(t, data, high, ttl)
            except Exception as e:  # network, OAuth, bad key file: report the kind, never the key
                ok, code, dead = False, clip(f"{type(e).__name__}: {e}", 200), False
            if dead: self.unregister(t)
            if not ok: print(f"push: {data.get('kind')} to {short(t)} failed: {code}{' (token dropped)' if dead else ''}",
                             file=sys.stderr, flush=True)
            results.append({"token": short(t), "app": _token_app(meta), "ok": ok, "error": code, "dropped": dead})
        return results

    def enqueue(self, data, high=True, ttl=3600, target_app=None, user_id=None):
        if not self.configured() or not self.tokens: return
        try: self.q.put_nowait((data, high, ttl, target_app, user_id))
        except queue.Full: pass

    def send_loop(self):
        while True:
            item = self.q.get()
            if len(item) == 3:
                data, high, ttl = item
                target_app, user_id = None, None
            else:
                data, high, ttl, target_app, user_id = item
            try: self.send_all(data, high, ttl, target_app=target_app, user_id=user_id)
            except Exception as e: print(f"push: send failed: {type(e).__name__}", file=sys.stderr, flush=True)

    # ---- what gets pushed. Only notification text + ids: never the command, output or anything secret.
    def on_root_event(self, t, r):
        rid, st = str(r.get("id", "")), r.get("status")
        if not rid: return
        reason = clip(r.get("reason"), 300)
        if t == "request" and st == "pending":
            ttl = int(r.get("expires", 0)) - int(time.time())
            if ttl <= 0: return
            self.enqueue({"kind": "request", "id": rid, "title": "Root approval needed",
                          "body": reason or "A command is waiting for your fingerprint.",
                          "expires": int(r.get("expires", 0))}, True, ttl)
        elif t == "update" and st == "done":
            ex = r.get("exit", -1)
            self.enqueue({"kind": "result", "id": rid,
                          "title": "Command finished" if ex == 0 else f"Command failed (exit {ex})",
                          "body": reason}, True, 600)
        elif t == "update" and st != "pending":
            self.enqueue({"kind": "dismiss", "id": rid}, False, 600)

    def notify(self, nid, title, body, extra=None):
        self.enqueue({"kind": "notify", "id": nid, "title": title, "body": body, **(extra or {})}, True, 3600)


# ---------------------------------------------------------------- notification router (FCM)

# id, label, description, default app, icon. App defaults are on for things worth a phone buzz.
CATEGORIES = [
    ("cats", "Cat alerts", "A cat on one of the cams. App gets a big-picture alert.", False, "cat"),
    ("grabbed", "Download started", "Radarr or Sonarr grabbed a release.", False, "download-outline"),
    ("available", "Available to watch", "A Seerr request is ready in Jellyfin.", False, "play-circle-outline"),
    ("problems", "Download problems", "Failed requests, stuck or manual imports.", True, "alert-outline"),
    ("qwen_done", "Qwen downloads finished", "Downloads you started through the Qwen bot.", False,
     "check-circle-outline"),
    ("system", "Backups & system alerts", "Config backup failures, kernel fixes, recording digests.", True,
     "server-outline"),
    ("service_down", "Service down", "A long-running user service stopped or failed, and when it recovers.", True,
     "server-off"),
    ("vpn_down", "Torrent VPN down", "qBittorrent lost its Proton VPN route or its forwarded port, and when it recovers.",
     True, "shield-off-outline"),
    ("usage_limits", "Usage limits", "An AI account is running low on 5-hour or weekly quota.", True, "gauge"),
    ("keyring", "Keyring locked", "GNOME keyring is locked after a reboot; tap to unlock RDP.", True,
     "key-outline"),
    ("root", "Root approvals", "A root command is waiting for your fingerprint.", True, "shield-key-outline"),
    ("results", "Command results", "An approved root command finished or failed.", True, "console"),
    ("other", "Other messages", "Anything else sent to /pc/api/notify.", True, "message-outline"),
    ("chat", "Agent chat", "Replies from the PC agent in the Chat tab.", True, "message-text-outline"),
    ("expenses", "Expenses", "New grocery orders to split, and expense collectors that are logged out or broken.",
     True, "cash"),
    ("live", "Live download progress", "Progress in the status bar and Now Bar while something downloads.",
     True, "progress-download"),
]
CAT_IDS = [c[0] for c in CATEGORIES]
_CAT_APP_DEFAULTS = {c[0]: c[3] for c in CATEGORIES}
NON_NOTIFY_CATS = {"live"}  # live progress is woken via live_kick(), not /pc/api/notify
CHANNELS = ("app", "echo")
HOOK_SECRET_FILE = os.environ.get("PCAPI_HOOK_SECRET", os.path.join(CONF_DIR, "hook-secret"))
IMG_RE = re.compile(r"^[0-9a-f]{16}$")
MAX_IMAGES = 40
POSTER_HOSTS = ("image.tmdb.org",)          # remote images pc-api may fetch for a webhook (Seerr posters)


# Reserved FCM / notification core keys that callers' `extra` dict may never overwrite.
_FCM_RESERVED_EXTRA_KEYS = frozenset({
    "kind", "id", "title", "body", "cat", "image", "link", "cam", "ts",
    "from", "notification", "message_type", "collapse_key",
})
_FCM_EXTRA_KEY_RE = re.compile(r"^[A-Za-z0-9_]{1,48}$")
FCM_DATA_MAX_BYTES = 3400  # Ample headroom below FCM's 4096-byte data payload cap.


def _fcm_data_size(payload: dict) -> int:
    return len(json.dumps({k: str(v) for k, v in payload.items()}, ensure_ascii=False).encode("utf-8"))


def _fit_fcm_extra(base_payload: dict, extra: dict | None, max_bytes: int = FCM_DATA_MAX_BYTES) -> dict:
    """Return a copy of safe extra fields that fits together with `base_payload` under `max_bytes` UTF-8 bytes.
    Large `chat_text` is trimmed cleanly on character boundaries (setting `chat_text_truncated="1"`)."""
    if not isinstance(extra, dict) or not extra:
        return {}
    merged = {k: str(v) for k, v in base_payload.items()}
    fitted: dict[str, str] = {}
    deferred_text: str | None = None

    for raw_k, raw_v in extra.items():
        if raw_v is None or not isinstance(raw_k, str):
            continue
        k = raw_k.strip()
        if not k or k in _FCM_RESERVED_EXTRA_KEYS or not _FCM_EXTRA_KEY_RE.fullmatch(k):
            continue
        val = str(raw_v)
        if k == "chat_text":
            deferred_text = val
            continue
        candidate = dict(merged)
        candidate[k] = val
        if _fcm_data_size(candidate) <= max_bytes:
            merged[k] = val
            fitted[k] = val

    if deferred_text is not None:
        candidate = dict(merged)
        candidate["chat_text"] = deferred_text
        if _fcm_data_size(candidate) <= max_bytes:
            merged["chat_text"] = deferred_text
            fitted["chat_text"] = deferred_text
        else:
            # Binary-search the longest prefix that fits together with `chat_text_truncated="1"`.
            probe = dict(merged)
            probe["chat_text_truncated"] = "1"
            lo, hi = 0, len(deferred_text)
            best = 0
            while lo <= hi:
                mid = (lo + hi) // 2
                probe["chat_text"] = deferred_text[:mid]
                if _fcm_data_size(probe) <= max_bytes:
                    best = mid
                    lo = mid + 1
                else:
                    hi = mid - 1
            if best > 0:
                fitted["chat_text"] = deferred_text[:best]
                fitted["chat_text_truncated"] = "1"
            else:
                # Even an empty prefix didn't fit; signal truncation if room allows.
                probe_only = dict(merged)
                probe_only["chat_text_truncated"] = "1"
                if _fcm_data_size(probe_only) <= max_bytes:
                    fitted["chat_text_truncated"] = "1"

    return fitted


def image_type(b):
    if b[:3] == b"\xff\xd8\xff": return "image/jpeg"
    if b[:8] == b"\x89PNG\r\n\x1a\n": return "image/png"
    if b[:4] == b"RIFF" and b[8:12] == b"WEBP": return "image/webp"
    return None


def _format_echo_notification(title, body=""):
    """Format a notification title + body into clean, concise spoken text for Echo."""
    def _clean(s):
        txt = re.sub(r"https?://\S+", "", str(s or ""))
        txt = re.sub(r"[*_`~#>]+", "", txt)
        txt = re.sub(r"[^\w\s.,:;!?'\-()/&+%°]", " ", txt)
        return re.sub(r"\s+", " ", txt).strip()

    t = _clean(title)
    b = _clean(body)
    if t and b:
        if b.lower().startswith(t.lower()):
            out = b
        else:
            out = f"{t.rstrip('.!?')}. {b}"
    else:
        out = t or b or "Notification from your PC."
    return out[:240].strip()


class Notify:
    """Routes a notification of a category to the app (FCM) and optionally the pinned Echo Dot,
    per the settings in DATA_DIR/notify-settings.json. Gracefully ignores any legacy keys
    (e.g. telegram) in persisted JSON."""

    def __init__(self, push, data_dir=DATA_DIR, echo=None):
        self.push = push
        self.echo = echo
        self.file = os.path.join(data_dir, "notify-settings.json")
        self.img_dir = os.path.join(data_dir, "notify-images")
        self.lock = threading.Lock()
        s = load_json(self.file, {})
        self.s = s if isinstance(s, dict) else {}

    def _echo_configured(self):
        return bool(self.echo is not None and self.echo.is_configured())

    def _echo_channel_status(self):
        if self.echo is not None:
            try:
                return self.echo.status()
            except Exception:
                pass
        return {"available": False, "configured": False, "pinned": False, "mode": "standby"}

    # ---- settings
    def settings(self):
        echo_default_master = self._echo_configured()
        with self.lock:
            m, c = self.s.get("masters") or {}, self.s.get("categories") or {}
            cats = []
            for cid, label, desc, d_app, icon in CATEGORIES:
                cur = c.get(cid) or {}
                d_echo = False  # Echo channel defaults OFF per category
                cat_channels = ["app"] if cid in NON_NOTIFY_CATS else list(CHANNELS)
                cats.append({"id": cid, "label": label, "description": desc, "icon": icon,
                             "app": bool(cur.get("app", d_app)),
                             "echo": False if cid in NON_NOTIFY_CATS else bool(cur.get("echo", d_echo)),
                             "defaults": {"app": d_app, "echo": d_echo},
                             "channels": cat_channels})
            masters = {
                "app": bool(m.get("app", True)),
                "echo": bool(m.get("echo", echo_default_master)),
            }
        return {"masters": masters, "categories": cats,
                "channels": {"app": self.push.status(), "echo": self._echo_channel_status()}}

    def update(self, b):
        m, c = b.get("masters"), b.get("categories")
        if m is not None and not (isinstance(m, dict) and all(k in CHANNELS and isinstance(v, bool) for k, v in m.items())):
            return 400, {"error": "masters must be {app?: bool, echo?: bool}"}
        if c is not None and not (isinstance(c, dict) and all(
                k in CAT_IDS and isinstance(v, dict) and all(ch in CHANNELS and isinstance(x, bool) for ch, x in v.items())
                for k, v in c.items())):
            return 400, {"error": "categories must be {<category>: {app?: bool, echo?: bool}}"}
        with self.lock:
            self.s.setdefault("masters", {}).update(m or {})
            for k, v in (c or {}).items(): self.s.setdefault("categories", {}).setdefault(k, {}).update(v)
            os.makedirs(os.path.dirname(self.file), exist_ok=True)
            tmp = self.file + ".tmp"
            with open(tmp, "w") as f: json.dump(self.s, f, indent=1)
            os.replace(tmp, self.file)
        return 200, self.settings()

    def wants(self, cat):
        """-> {"app": bool, "echo": bool} after master switches (fast O(1) lock read, no status probes)."""
        if cat not in _CAT_APP_DEFAULTS:
            raise StopIteration(cat)
        d_app = _CAT_APP_DEFAULTS[cat]
        with self.lock:
            m = self.s.get("masters") or {}
            c = self.s.get("categories") or {}
            cur = c.get(cat) or {}
            master_app = bool(m.get("app", True))
            has_master_echo = "echo" in m
            master_echo = bool(m["echo"]) if has_master_echo else False
            row_app = bool(cur.get("app", d_app))
            row_echo = False if cat in NON_NOTIFY_CATS else bool(cur.get("echo", False))
        if not has_master_echo and row_echo:
            master_echo = self._echo_configured()
        return {"app": master_app and row_app, "echo": master_echo and row_echo}

    # ---- images (kept so the phone can fetch a big picture over the tailnet)
    def store_image(self, nid, data):
        os.makedirs(self.img_dir, mode=0o700, exist_ok=True)
        with open(os.path.join(self.img_dir, nid), "wb") as f: f.write(data)
        files = sorted(os.scandir(self.img_dir), key=lambda e: e.stat().st_mtime)
        for e in files[:-MAX_IMAGES]:
            try: os.remove(e.path)
            except OSError: pass

    def image(self, nid):
        if not IMG_RE.match(nid): return None
        try:
            with open(os.path.join(self.img_dir, nid), "rb") as f: return f.read()
        except OSError:
            return None

    @staticmethod
    def fetch_poster(url):
        try:
            u = urllib.parse.urlsplit(url)
            if u.scheme != "https" or u.hostname not in POSTER_HOSTS: return None
            with urllib.request.urlopen(url, timeout=15) as r: data = r.read(8 * 1024 * 1024 + 1)
            return data if len(data) <= 8 * 1024 * 1024 and image_type(data) else None
        except (OSError, ValueError):
            return None

    # ---- send
    def send(self, cat, title, body="", image=None, link=None, cam=None, ts=None, extra=None):
        """-> (http code, result).
        cam/ts are optional app-push extras (a sighting's camera key and epoch ms); invalid ones are dropped.
        `extra` is an optional dict of additional scalar FCM data keys (size-capped well under 4 KB)."""
        if cat not in CAT_IDS or cat in NON_NOTIFY_CATS:
            return 400, {"error": f"unknown category (one of: {', '.join(c for c in CAT_IDS if c not in NON_NOTIFY_CATS)})"}
        title, body = clip(title, 120), str(body or "").strip()[:3000]
        if not title: return 400, {"error": "title required"}
        if image is not None and (len(image) > 10 * 1024 * 1024 or not image_type(image)):
            return 400, {"error": "image must be a JPEG, PNG or WebP under 10 MB"}
        if link is not None and not re.fullmatch(r"(?:https?|pccontrol|neekharwatch)://[^\s]{1,500}", str(link)):
            return 400, {"error": "link must be an http(s), pccontrol, or neekharwatch URL"}
        w, nid, res = self.wants(cat), secrets.token_hex(8), {"ok": True, "category": cat}
        res["id"] = nid
        if w["app"]:
            if not self.push.configured(): res["app"] = "not configured"
            elif not self.push.tokens: res["app"] = "no phones registered"
            else:
                clipped_body = clip(body, 500)
                fcm_extra = {"cat": cat, **({"link": link} if link else {})}
                if cam is not None and re.fullmatch(r"[A-Za-z0-9_-]{1,32}", str(cam)):
                    fcm_extra["cam"] = str(cam)
                if ts is not None:
                    try: ts_ms = int(float(ts))
                    except (TypeError, ValueError): ts_ms = None
                    if ts_ms is not None and 0 < ts_ms < 4102444800000: fcm_extra["ts"] = ts_ms
                if image:
                    self.store_image(nid, image)
                    fcm_extra["image"] = f"/pc/api/notify/image/{nid}"
                if isinstance(extra, dict) and extra:
                    base_data = {"kind": "notify", "id": nid, "title": title, "body": clipped_body, **fcm_extra}
                    fcm_extra.update(_fit_fcm_extra(base_data, extra))
                self.push.notify(nid, title, clipped_body, fcm_extra)
                res["app"] = "queued"
        else: res["app"] = "off"

        if w.get("echo"):
            if self.echo is None or not self.echo.is_configured():
                res["echo"] = "not configured"
            elif not self.echo.is_ready():
                res["echo"] = "not pinned"
            else:
                spoken = _format_echo_notification(title, body)
                e_code, e_res = self.echo.announce(spoken, display_text=title, force=False, urgent=False)
                if e_code == 200 and e_res.get("skipped"):
                    res["echo"] = f"skipped:{e_res.get('reason') or 'gated'}"
                elif e_code == 200:
                    res["echo"] = "sent"
                else:
                    res["echo"] = "error"
                    res["echo_error"] = e_res.get("error") or f"HTTP {e_code}"
        else:
            res["echo"] = "off"
        return 200, res

    def send_to_user(self, user_id, cat, title, body="", link=None, extra=None):
        """App push to one person's own devices only. No Echo, no broadcast: without a registered device it is dropped."""
        uid = str(user_id or "").strip().lower()
        if not uid or not self.push.configured():
            return False
        with self.push.lock:
            if not any(_token_user(meta) == uid for meta in self.push.tokens.values()):
                return False
        data = {"kind": "notify", "id": secrets.token_hex(8), "title": clip(title, 120),
                "body": clip(str(body or "").strip(), 500), "cat": cat, **({"link": link} if link else {})}
        data.update(_fit_fcm_extra(data, extra))
        self.push.enqueue(data, True, 3600, user_id=uid)
        return True

    def live_kick(self, why=""):
        """A download started: wake the phone's live progress notification with a high-priority data message
        (the app then polls /pc/api/downloads over the tailnet for a while). No names in the payload.
        Throttled, so a season pack's dozen grabs make one push. -> "queued" | "off" | "throttled" | why not."""
        if not self.wants("live")["app"]: return "off"
        if not self.push.configured(): return "not configured"
        if not self.push.tokens: return "no phones registered"
        now = time.time()
        with self.lock:
            if now - getattr(self, "_live_at", 0) < LIVE_KICK_GAP: return "throttled"
            self._live_at = now
        self.push.enqueue({"kind": "downloads", "id": "live", **({"why": why} if why else {})}, True, 300)
        return "queued"

    def send_downloads_milestone(self, info):
        """Send a lightweight discrete FCM data push for background download milestones/completion."""
        if not self.wants("live")["app"]:
            return "off"
        if not self.push.configured():
            return "not configured"
        if not self.push.tokens:
            return "no phones registered"
        payload = {"kind": "downloads", "id": "live", "event": str(info.get("event") or "milestone")}
        if info.get("count") is not None:
            payload["count"] = str(int(info["count"]))
        if info.get("pct") is not None:
            payload["pct"] = str(int(info["pct"]))
        if isinstance(info.get("progress"), (int, float)):
            payload["progress"] = f"{float(info['progress']):.4f}"
        done_names = info.get("done_names")
        if isinstance(done_names, list) and done_names:
            payload["done_names"] = clip(", ".join(str(x) for x in done_names[:4]), 300)
        self.push.enqueue(payload, True, 180)
        return "queued"

    def send_tv_session_transition(self, info):
        """Send a lightweight discrete FCM data push on TV playback state transitions (play/pause/item/stop)."""
        if not self.wants("live")["app"]:
            return "off"
        if not self.push.configured():
            return "not configured"
        if not self.push.tokens:
            return "no phones registered"
        payload = {"kind": "tv_session", "id": "tv-session"}
        for k in (
            "state", "session_id", "device_name", "item_id", "title", "subtitle",
            "series_name", "position_ms", "duration_ms", "playback_rate", "ts_ms",
        ):
            v = info.get(k)
            if v is not None and str(v) != "":
                payload[k] = clip(str(v), 240) if k in ("title", "subtitle", "series_name", "device_name") else str(v)
        self.push.enqueue(payload, True, 60)
        return "queued"

    def send_browser_handoff(self, session, event="created"):
        """Send high-priority FCM push when helium-pilot creates a remote browser handoff,
        or silent dismissal when the handoff completes/cancels/expires."""
        if not isinstance(session, dict):
            return "ignored"
        sid = str(session.get("id") or "").strip()
        if not sid:
            return "ignored"
        if not self.push.configured():
            return "not configured"
        if not self.push.tokens:
            return "no phones registered"
        if event == "created":
            if not self.wants("chat")["app"]:
                return "off"
            domain = clip(session.get("domain") or "", 120)
            reason = clip(session.get("reason") or "", 300)
            body = f"{domain} — {reason}" if (domain and reason) else (domain or reason or "Action needed in browser")
            expires_at = int(session.get("expires_at") or 0)
            now_ms = int(time.time() * 1000)
            ttl = max(60, min(3600, int((expires_at - now_ms) / 1000))) if expires_at > now_ms else 600
            payload = {
                "kind": "browser_handoff",
                "id": sid,
                "handoff_id": sid,
                "domain": domain,
                "title": "Browser action needed",
                "body": body,
                "expires_at": str(expires_at),
            }
            self.push.enqueue(payload, True, ttl)
            return "queued"
        if event in ("completed", "cancelled", "expired"):
            self.push.enqueue(
                {"kind": "browser_handoff_dismiss", "id": sid, "handoff_id": sid, "event": event},
                False,
                300,
            )
            return "queued"
        return "ignored"

    def send_async(self, *a, **kw):
        def run():
            try:
                code, r = self.send(*a, **kw)
                if code != 200: print(f"notify: {a[0]}: {r}", file=sys.stderr, flush=True)
            except Exception as e:
                print(f"notify: {a[0]} failed: {type(e).__name__}", file=sys.stderr, flush=True)
        threading.Thread(target=run, daemon=True).start()

    def test(self, channel):
        host = socket.gethostname()
        if channel == "app":
            if not self.push.configured(): return 503, {"error": "FCM is not configured on the laptop"}
            r = self.push.send_all({"kind": "notify", "id": "test-" + secrets.token_hex(6), "cat": "other",
                                    "title": "Test notification", "body": f"Push from {host} works."}, True, 300)
            return 200, {"ok": any(x["ok"] for x in r), "sent": sum(x["ok"] for x in r), "results": r}
        if channel == "echo":
            if self.echo is None or not self.echo.is_configured():
                return 503, {"error": "Echo bridge is not configured on the laptop"}
            return self.echo.announce(f"Test announcement from {host} works.", force=True)
        return 400, {"error": "channel must be app or echo"}

    # ---- rootd events: the app gets the usual push; Echo announces pending approvals if enabled
    def on_root_event(self, t, r):
        st = r.get("status")
        cat = "root" if t == "request" and st == "pending" else "results" if t == "update" and st == "done" else None
        w = self.wants(cat) if cat else {"app": True, "echo": False}      # dismissals always go to the app
        if w["app"] and self.push.configured(): self.push.on_root_event(t, r)
        if cat == "root" and w.get("echo") and self.echo is not None and self.echo.is_ready():
            reason = clip(str(r.get("reason") or "approval requested"), 140)
            msg = f"Root approval waiting on your phone: {reason}."
            threading.Thread(
                target=lambda: self.echo.announce(msg, display_text="Root approval needed", force=False, urgent=False),
                name="pcapi-echo-root",
                daemon=True,
            ).start()


# ---------------------------------------------------------------- webhooks (Radarr, Sonarr, Seerr -> categories)

def hook_secret():
    """Shared secret for /pc/api/hook/*, created on first use (mode 600, never logged)."""
    try:
        with open(HOOK_SECRET_FILE) as f:
            s = f.read().strip()
            if len(s) >= 32: return s
    except OSError:
        pass
    os.makedirs(os.path.dirname(HOOK_SECRET_FILE), exist_ok=True)
    s = secrets.token_urlsafe(32)
    fd = os.open(HOOK_SECRET_FILE, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w") as f: f.write(s + "\n")
    return s


def hook_authorized(headers, secret):
    """Accepts `Authorization: Bearer <s>`, a bare `Authorization: <s>` (Seerr's auth header field), Basic auth
    with the secret as password (Radarr/Sonarr username/password fields), `X-PC-Hook-Secret: <s>`, or
    `X-Hook-Secret: <s>`."""
    cands = [headers.get("X-PC-Hook-Secret") or "", headers.get("X-Hook-Secret") or ""]
    a = (headers.get("Authorization") or "").strip()
    if a.lower().startswith("bearer "): cands.append(a[7:].strip())
    elif a.lower().startswith("basic "):
        try: cands.append(base64.b64decode(a[6:].strip()).decode().partition(":")[2])
        except (ValueError, UnicodeDecodeError): pass
    else: cands.append(a)
    return any(c and secrets.compare_digest(c.encode(), secret.encode()) for c in cands)


def human_size(n):
    try: n = float(n)
    except (TypeError, ValueError): return ""
    for u in ("B", "KB", "MB", "GB", "TB"):
        if n < 1024 or u == "TB": return f"{n:.1f} {u}" if u in ("GB", "TB") else f"{n:.0f} {u}"
        n /= 1024


def map_hook(source, p):
    """Webhook payload -> dict(category, title, body[, link, image_url]) or None (event we don't notify about)."""
    if source in ("radarr", "sonarr"):
        app, ev = source.title(), p.get("eventType")
        if ev == "Test":
            return {"category": "grabbed", "title": f"🧪 {app} test",
                    "body": f"Test from {app}: its webhook to pc-api works."}
        if source == "radarr":
            m = p.get("movie") or p.get("remoteMovie") or {}
            name = f"{m.get('title', '?')}" + (f" ({m['year']})" if m.get("year") else "")
        else:
            s = p.get("series") or {}
            eps = p.get("episodes") or []
            tag = ", ".join(f"S{e.get('seasonNumber', 0):02d}E{e.get('episodeNumber', 0):02d}" for e in eps[:4])
            name = f"{s.get('title', '?')}" + (f" {tag}" if tag else "")
            if len(eps) == 1 and eps[0].get("title"): name += f" · {eps[0]['title']}"
        rel = p.get("release") or {}
        if ev == "Grab":
            bits = [x for x in (rel.get("quality"), human_size(rel.get("size")), rel.get("indexer")) if x]
            return {"category": "grabbed", "title": f"{'🎬 Movie' if source == 'radarr' else '📺 Episode'} grabbed",
                    "body": name + (f"\n{' · '.join(bits)}" if bits else ""), "name": name}
        if ev == "ManualInteractionRequired":
            msgs = [m for s in (p.get("downloadStatusMessages") or []) for m in (s.get("messages") or [])]
            why = msgs[0] if msgs else (p.get("downloadStatus") or "needs a manual import")
            return {"category": "problems", "title": f"⚠️ {app} needs manual interaction",
                    "body": f"{name}\n{clip(why, 300)}"}
        if ev in ("ImportFailed", "DownloadFailed"):
            msgs = [m for s in (p.get("downloadStatusMessages") or []) for m in (s.get("messages") or [])]
            why = msgs[0] if msgs else (p.get("message") or p.get("downloadStatus") or "import failed")
            return {"category": "problems", "title": f"⚠️ {app} import failed",
                    "body": f"{name}\n{clip(why, 300)}"}
        if ev == "Health":
            lvl = str(p.get("level") or "").lower()
            icon = "🔴" if lvl == "error" else "⚠️"
            msg = clip(p.get("message") or p.get("type") or "Health issue", 350)
            return {"category": "problems", "title": f"{icon} {app} health issue", "body": msg}
        if ev == "HealthRestored":
            msg = clip(p.get("message") or p.get("type") or "Health issue resolved", 350)
            return {"category": "problems", "title": f"✅ {app} health restored", "body": msg}
        return None
    if source == "seerr":
        nt = p.get("notification_type")
        cat = {"MEDIA_AVAILABLE": "available", "MEDIA_FAILED": "problems", "TEST_NOTIFICATION": "available"}.get(nt)
        if not cat: return None
        title = clip(p.get("event") or ("Seerr test" if nt == "TEST_NOTIFICATION" else "Seerr"), 120)
        if nt == "TEST_NOTIFICATION": title = "🧪 " + title
        elif nt == "MEDIA_AVAILABLE": title = "🍿 " + title
        else: title = "⚠️ " + title
        body = "\n".join(x for x in (clip(p.get("subject"), 200), clip(p.get("message"), 400)) if x)
        out = {"category": cat, "title": title, "body": body}
        media = p.get("media") or {}
        jf = str(CONFIG.get("jellyfin_public_url") or "").rstrip("/")   # Jellyfin's public URL, from pcapi.json
        jf_id = media.get("jellyfinId")
        if (nt == "MEDIA_AVAILABLE" and jf and isinstance(jf_id, str)
                and re.fullmatch(r"[0-9a-fA-F]{32}", jf_id)):
            out["link"] = f"{jf}/web/#/details?id={jf_id}"
            sid = str(CONFIG.get("jellyfin_server_id") or "")
            if re.fullmatch(r"[0-9a-fA-F]{32}", sid): out["link"] += f"&serverId={sid}"
        else:
            base = str(CONFIG.get("seerr_url") or "").rstrip("/")     # Seerr's public URL, from pcapi.json
            if base and media.get("media_type") in ("movie", "tv") and str(media.get("tmdbId", "")).isdigit():
                out["link"] = f"{base}/{media['media_type']}/{media['tmdbId']}"
        if p.get("image"): out["image_url"] = p["image"]
        return out
    return None


JELLYFIN_ADDED_DEDUP_SEC = 15.0
_JELLYFIN_ADDED_LOCK = threading.Lock()
_JELLYFIN_ADDED_SEEN = {}


def _jellyfin_extract_tmdb_id(p):
    for key in ("Provider_tmdb", "Provider_Tmdb", "provider_tmdb", "TmdbId", "tmdbId"):
        raw = p.get(key)
        if raw is not None:
            s = str(raw).strip()
            if s.isdigit() and int(s) > 0:
                return s
    return None


def _jellyfin_num(val):
    if val is None or isinstance(val, bool):
        return None
    s = str(val).strip()
    if s.isdigit():
        return int(s)
    return None


def _jellyfin_extract_item_path(p):
    """Extract a filesystem path from a Jellyfin webhook payload if present."""
    if not isinstance(p, dict):
        return None
    for key in ("Path", "ItemPath", "MediaPath", "FilePath", "path", "itemPath", "mediaPath", "filePath"):
        raw = p.get(key)
        if isinstance(raw, str) and raw.strip():
            return raw.strip()
    item = p.get("Item")
    if isinstance(item, dict):
        for key in ("Path", "path"):
            raw = item.get(key)
            if isinstance(raw, str) and raw.strip():
                return raw.strip()
    return None


def _jellyfin_resolve_item_path(item_id):
    """Best-effort lookup of a Jellyfin item's media path via the local Jellyfin API."""
    norm_id = watch_mod.normalize_jf_id(item_id)
    if not norm_id:
        return None
    try:
        ws = _watch_service()
    except Exception:
        return None

    def _path_from_item(obj):
        if not isinstance(obj, dict):
            return None
        raw = obj.get("Path")
        if isinstance(raw, str) and raw.strip():
            return raw.strip()
        sources = obj.get("MediaSources")
        if isinstance(sources, list):
            for src in sources:
                if isinstance(src, dict):
                    sp = src.get("Path")
                    if isinstance(sp, str) and sp.strip():
                        return sp.strip()
        return None

    try:
        res = ws._jf_get(
            f"/Items?{urllib.parse.urlencode({'Ids': norm_id, 'Fields': 'Path,MediaSources'})}",
            timeout=3,
        )
        if isinstance(res, dict):
            items = res.get("Items")
            if isinstance(items, list) and items:
                found = _path_from_item(items[0])
                if found:
                    return found
            found = _path_from_item(res)
            if found:
                return found
    except Exception as e:
        if hasattr(e, "close"):
            try:
                e.close()
            except Exception:
                pass
        return None

    try:
        uid = ws._jf_user_id(timeout=2)
        item = ws._jf_get(
            f"/Users/{uid}/Items/{norm_id}?{urllib.parse.urlencode({'Fields': 'Path,MediaSources'})}",
            timeout=3,
        )
        return _path_from_item(item)
    except Exception as e:
        if hasattr(e, "close"):
            try:
                e.close()
            except Exception:
                pass
        return None


def _jellyfin_item_added_suppression_reason(
    p,
    *,
    item_type,
    item_id="",
    tmdb_id=None,
    name="",
    series_name="",
    season_number=None,
    year=None,
):
    """Return suppression reason ('offloaded_gdrive' | 'space_transfer') or None for ItemAdded."""
    item_path = _jellyfin_extract_item_path(p)
    if not item_path and item_id:
        item_path = _jellyfin_resolve_item_path(item_id)

    mgr = None
    try:
        mgr = _gdrive_offload_manager()
    except Exception:
        mgr = None

    if item_path:
        try:
            if mgr is not None and hasattr(mgr, "is_gdrive_path"):
                if mgr.is_gdrive_path(item_path):
                    return "offloaded_gdrive"
            else:
                here = os.path.dirname(os.path.abspath(__file__))
                if here not in sys.path:
                    sys.path.insert(0, here)
                import gdrive_offload as _gdrive_mod
                if _gdrive_mod.is_gdrive_media_path(item_path):
                    return "offloaded_gdrive"
        except Exception:
            pass

    if mgr is not None and hasattr(mgr, "matches_recent_transfer"):
        try:
            if mgr.matches_recent_transfer(
                item_type=item_type,
                tmdb_id=tmdb_id,
                title=name,
                series_name=series_name,
                season_number=season_number,
                year=year,
                path=item_path,
            ):
                return "space_transfer"
        except Exception:
            pass

    return None


def _jellyfin_dedup_check(key, now=None):
    """Return True if key was seen within JELLYFIN_ADDED_DEDUP_SEC; otherwise record it and return False."""
    ts = time.monotonic() if now is None else float(now)
    with _JELLYFIN_ADDED_LOCK:
        cutoff = ts - JELLYFIN_ADDED_DEDUP_SEC
        if len(_JELLYFIN_ADDED_SEEN) > 256:
            stale = [k for k, v in _JELLYFIN_ADDED_SEEN.items() if v < cutoff]
            for k in stale:
                _JELLYFIN_ADDED_SEEN.pop(k, None)
        prev = _JELLYFIN_ADDED_SEEN.get(key)
        if prev is not None and (ts - prev) < JELLYFIN_ADDED_DEDUP_SEC:
            return True
        _JELLYFIN_ADDED_SEEN[key] = ts
        return False


def _handle_jellyfin_hook(p):
    """Process a Jellyfin Webhook payload -> (http_code, response_dict)."""
    nt = str(p.get("NotificationType") or "").strip().lower()
    if nt in ("playbackstart", "playbackstop", "userdatasaved", "playbackprogress"):
        if nt != "playbackprogress":
            _watch_service().invalidate_caches(clear_library=False)
        if _TV_SESSION_HUB is not None:
            if nt == "playbackstart":
                _TV_SESSION_HUB.notify_background_playback_hint(active=True)
            elif nt == "playbackstop":
                _TV_SESSION_HUB.notify_activity()
            else:
                _TV_SESSION_HUB.notify_activity()
        if SYNCPLAY_PUBLISHER is not None:
            SYNCPLAY_PUBLISHER.notify_activity()
        return 200, {"ok": True, "action": "cache_invalidated"}
    if nt in ("itemupdated", "subtitledownload", "librarychanged"):
        _watch_service().notify_item_updated(p.get("ItemId"))
        if _TV_SESSION_HUB is not None:
            _TV_SESSION_HUB.notify_activity()
        if nt in ("subtitledownload", "itemupdated") and AUTO_SUBSYNC is not None:
            AUTO_SUBSYNC.enqueue(
                path=_jellyfin_extract_item_path(p),
                item_id=str(p.get("ItemId") or "").strip() or None,
            )
        return 200, {"ok": True, "action": "item_updated"}
    if nt == "itemdeleted":
        _watch_service().invalidate_caches(clear_library=True, clear_segments=True)
        _watch_service().notify_item_updated(p.get("ItemId"))
        if SEERR is not None:
            SEERR.clear_details_cache()
        return 200, {"ok": True, "action": "cache_invalidated"}
    if nt == "itemadded":
        _watch_service().invalidate_caches(clear_library=True)
        _watch_service().notify_item_updated(p.get("ItemId"))
        if SEERR is not None:
            SEERR.clear_details_cache()
        if AUTO_SUBSYNC is not None:
            AUTO_SUBSYNC.enqueue(
                path=_jellyfin_extract_item_path(p),
                item_id=str(p.get("ItemId") or "").strip() or None,
            )
        item_type = str(p.get("ItemType") or "").strip().lower()
        if item_type not in ("movie", "episode"):
            return 200, {"ok": True, "action": "cache_invalidated"}

        tmdb_id = _jellyfin_extract_tmdb_id(p)
        item_id = str(p.get("ItemId") or "").strip()
        name = clip(p.get("Name") or "", 160)
        year = _jellyfin_num(p.get("Year"))

        if item_type == "movie":
            if not name:
                return 200, {"ok": True, "action": "cache_invalidated"}
            suppressed = _jellyfin_item_added_suppression_reason(
                p,
                item_type=item_type,
                item_id=item_id,
                tmdb_id=tmdb_id,
                name=name,
                year=year,
            )
            if suppressed:
                return 200, {"ok": True, "action": "cache_invalidated", "suppressed": suppressed}
            dedup_key = f"movie:{tmdb_id or item_id or name.lower()}"
            if _jellyfin_dedup_check(dedup_key):
                return 200, {"ok": True, "action": "cache_invalidated", "deduped": True}
            body = f"{name} ({year})" if year else name
            link = f"pccontrol://watch/movie/{tmdb_id}" if tmdb_id else None
        else:
            series_name = clip(p.get("SeriesName") or "", 160)
            series_id = str(p.get("SeriesId") or "").strip()
            s_num = _jellyfin_num(p.get("SeasonNumber00"))
            if s_num is None:
                s_num = _jellyfin_num(p.get("SeasonNumber"))
            e_num = _jellyfin_num(p.get("EpisodeNumber00"))
            if e_num is None:
                e_num = _jellyfin_num(p.get("EpisodeNumber"))

            if not series_name and not name:
                return 200, {"ok": True, "action": "cache_invalidated"}
            suppressed = _jellyfin_item_added_suppression_reason(
                p,
                item_type=item_type,
                item_id=item_id,
                tmdb_id=tmdb_id,
                name=name,
                series_name=series_name,
                season_number=s_num,
                year=year,
            )
            if suppressed:
                return 200, {"ok": True, "action": "cache_invalidated", "suppressed": suppressed}
            dedup_key = f"series:{series_id or series_name.lower() or item_id or name.lower()}"
            if _jellyfin_dedup_check(dedup_key):
                return 200, {"ok": True, "action": "cache_invalidated", "deduped": True}

            ep_code = f"S{s_num:02d}E{e_num:02d}" if (s_num is not None and e_num is not None) else ""
            if series_name and ep_code:
                body = f"{series_name} · {ep_code}"
                if name and name.lower() != series_name.lower():
                    body = f"{body}\n{name}"
            elif series_name and name and name.lower() != series_name.lower():
                body = f"{series_name} · {name}"
            else:
                body = series_name or name
            link = f"pccontrol://watch/tv/{tmdb_id}" if tmdb_id else None

        code, res = NOTIFY.send("available", "🍿 Ready to watch", body, link=link)
        if isinstance(res, dict):
            res = {**res, "action": "cache_invalidated"}
        return code, res

    return 200, {"ok": True, "ignored": True}


NOTIFY = None
WATCHER = None

LOWSPACE = os.environ.get("PCAPI_LOWSPACE", os.path.join(HOME, "tools", "localagent", "lowspace.py"))


def space_check(source, p):
    """A Radarr/Sonarr grab: start the low-space check (will the downloads in progress take the HDD
    below its line? It alerts at most once a day). Background, fire and forget: never raises, so it
    can't get in the way of the grab notification. Hash and size go as separate argv items, never a shell.
    -> "started" | why not."""
    try:
        if not os.path.isfile(LOWSPACE): return "no lowspace.py"
        args = ["/usr/bin/python3", LOWSPACE, "event", "--source", source]
        h = str(p.get("downloadId") or "")
        if re.fullmatch(r"[0-9A-Fa-f]{40}", h): args += ["--hash", h.upper()]
        size = (p.get("release") or {}).get("size")
        if isinstance(size, int) and not isinstance(size, bool) and size > 0: args += ["--size", str(size)]
        proc = subprocess.Popen(args, cwd=os.path.dirname(LOWSPACE), stdin=subprocess.DEVNULL, start_new_session=True)
        threading.Thread(target=proc.wait, daemon=True).start()     # reaps it
        return "started"
    except Exception as e:
        print(f"lowspace: {source} check didn't start: {type(e).__name__}: {e}", file=sys.stderr, flush=True)
        return "failed"


# ---------------------------------------------------------------- downloads (qBittorrent -> the app's live progress)

LIVE_KICK_GAP = 20          # s between "downloads active" pushes
QBT_URL = os.environ.get("PCAPI_QBT_URL", CONFIG.get("qbt_url") or "http://127.0.0.1:8080").rstrip("/")
QBT_USER = CONFIG.get("qbt_user") or "admin"
QBT_PASSWORD_FILE = os.environ.get("PCAPI_QBT_PASSWORD_FILE", CONFIG.get("qbt_password_file")
                                   or os.path.join(HOME, "tools", "localagent", ".qbt-password"))
# qBittorrent category -> (app, base URL, config.xml holding its API key). Used only to show the movie/show title
# instead of the release name; the key is read from disk when needed and never logged or returned.
ARR = {"radarr": ("radarr", "http://127.0.0.1:7878", os.path.join(HOME, ".config", "Radarr", "config.xml")),
       "tv-sonarr": ("sonarr", "http://127.0.0.1:8989", os.path.join(HOME, ".config", "Sonarr", "config.xml"))}
# qBittorrent states that count as "downloading" -> what the app shows. Paused/stopped, errored and complete
# torrents are left out, so they never keep the phone's live notification (and its polling) alive.
DL_STATE = {"downloading": "downloading", "forcedDL": "downloading", "stalledDL": "stalled", "metaDL": "metadata",
            "forcedMetaDL": "metadata", "queuedDL": "queued", "checkingDL": "checking",
            "checkingResumeData": "checking", "allocating": "checking", "moving": "moving"}
HASH_RE = re.compile(r"^[0-9A-Fa-f]{40}$")
MAX_TITLES = 300


def release_title(name):
    """Release name -> something readable: 'Dallas.Buyers.Club.2013.1080p.BluRay' -> 'Dallas Buyers Club (2013)',
    'Show.Name.S02E05.720p' -> 'Show Name S02E05'. Falls back to the cleaned name."""
    n = re.sub(r"^www\.\S+\s*-\s*", "", " ".join(str(name or "").split()))
    n = re.sub(r"\.(mkv|mp4|avi)$", "", n, flags=re.I)
    if " " not in n: n = re.sub(r"[._]", " ", n)
    m = re.match(r"(.+?)[\s.(\[-]+(S\d{1,2}(?:E\d{1,3})?(?:-?E\d{1,3})?)\b", n, re.I)
    if m: return f"{m.group(1).strip(' -')} {m.group(2).upper()}"
    m = re.match(r"(.+?)[\s(\[]+((?:19|20)\d{2})(?:[\s)\]]|$)", n)
    if m and m.group(1).strip(): return f"{m.group(1).strip(' -')} ({m.group(2)})"
    return n.strip() or str(name or "")


class Downloads:
    """Read-only view of qBittorrent's active downloads, with Radarr/Sonarr titles when they're cheap to get:
    first from their Grab webhooks (downloadId -> title, kept in DATA_DIR/download-titles.json), then from their
    queue API (at most once per 30 s per app, only for torrents we have no title for)."""

    def __init__(self, url=QBT_URL, user=QBT_USER, password_file=QBT_PASSWORD_FILE, arr=None, data_dir=DATA_DIR):
        self.url, self.user, self.password_file = url, user, password_file
        self.arr = ARR if arr is None else arr
        self.titles_file = os.path.join(data_dir, "download-titles.json")
        t = load_json(self.titles_file, {})
        self.titles = {k: v for k, v in t.items() if HASH_RE.match(k) and isinstance(v, str)} if isinstance(t, dict) else {}
        self.lock, self.opener = threading.Lock(), None
        self.arr_at = {}
        self.cache = (0.0, None)

    # ---- titles
    def remember(self, h, title):
        if not (isinstance(h, str) and HASH_RE.match(h) and title): return False
        with self.lock:
            self.titles[h.upper()] = clip(title, 120)
            while len(self.titles) > MAX_TITLES: del self.titles[next(iter(self.titles))]
            try:
                os.makedirs(os.path.dirname(self.titles_file), exist_ok=True)
                tmp = self.titles_file + ".tmp"
                with open(tmp, "w") as f: json.dump(self.titles, f, indent=1)
                os.replace(tmp, self.titles_file)
            except OSError: pass
        return True

    def arr_lookup(self, cat, timeout=5):
        """Radarr/Sonarr queue -> {HASH: title}. Errors (app down, no key) just mean no titles."""
        app, base, conf = self.arr[cat]
        try:
            key = _read_arr_api_key(conf)
            q = "includeMovie=true" if app == "radarr" else "includeSeries=true&includeEpisode=true"
            recs = http_pool_mod.request_json(
                "GET",
                f"{base}/api/v3/queue?pageSize=200&{q}",
                headers={"X-Api-Key": key},
                timeout=timeout,
            ).get("records") or []
        except (OSError, ValueError, TypeError, AttributeError):
            return {}
        out = {}
        for x in recs:
            h = str(x.get("downloadId") or "").upper()
            if not HASH_RE.match(h): continue
            if app == "radarr":
                m = x.get("movie") or {}
                if m.get("title"): out[h] = m["title"] + (f" ({m['year']})" if m.get("year") else "")
            else:
                s, e = x.get("series") or {}, x.get("episode") or {}
                if not s.get("title"): continue
                tag = f" S{e['seasonNumber']:02d}E{e['episodeNumber']:02d}" if isinstance(e.get("seasonNumber"), int) \
                    and isinstance(e.get("episodeNumber"), int) else ""
                # a season pack is several queue records with the same downloadId: keep just the season
                if h in out and tag: tag = f" S{e['seasonNumber']:02d}"
                out[h] = s["title"] + tag
        return out

    # ---- qBittorrent
    def qbt(self, method, timeout=8, get=False, **params):
        data = None if get else urllib.parse.urlencode(params).encode()
        for attempt in (0, 1):
            if self.opener is None:
                import http.cookiejar
                jar = http.cookiejar.CookieJar()
                op = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(jar))
                with open(self.password_file) as f: pw = f.read().strip()
                form = urllib.parse.urlencode({"username": self.user, "password": pw}).encode()
                op.open(f"{self.url}/api/v2/auth/login", form, timeout=timeout).close()
                if not any("SID" in c.name for c in jar): raise PermissionError("qBittorrent login failed")
                self.opener = op
            try:
                with self.opener.open(f"{self.url}/api/v2/{method}", data, timeout=timeout) as r:
                    raw = r.read()
                return json.loads(raw) if raw.strip() else {}
            except urllib.error.HTTPError as e:
                self.opener = None
                if e.code in (401, 403) and attempt == 0: continue      # session expired (qBittorrent restarted)
                raise
        raise PermissionError("qBittorrent login failed")

    def preferences(self, timeout=8):
        return self.qbt("app/preferences", get=True, timeout=timeout)

    def set_preferences(self, prefs, timeout=8):
        return self.qbt("app/setPreferences", timeout=timeout, json=json.dumps(prefs))

    def active(self, timeout=8):
        """-> {"qbt": "ok"|"down"|"auth", "downloads": [...], "total": {...}}. Cached ~1.5 s (one phone polls ~3 s)."""
        with self.lock:
            at, res = self.cache
            if res is not None and time.time() - at < 1.5: return res
            try:
                items, st = self.qbt("torrents/info", timeout=timeout, filter="all", sort="added_on"), "ok"
            except PermissionError:
                items, st = [], "auth"
            except (OSError, ValueError):
                items, st = [], "down"
            items = [t for t in items if isinstance(t, dict) and t.get("state") in DL_STATE]
        missing = {t.get("category") for t in items if t.get("category") in self.arr
                   and str(t.get("hash", "")).upper() not in self.titles}
        for cat in missing:
            if time.time() - self.arr_at.get(cat, 0) < 30: continue
            self.arr_at[cat] = time.time()
            for h, title in self.arr_lookup(cat, timeout=timeout).items():
                if h not in self.titles: self.remember(h, title)
        out = []
        for t in items:
            h = str(t.get("hash", "")).upper()
            size, done = int(t.get("size") or 0), int(t.get("completed") or 0)
            eta = int(t.get("eta") or 0)
            state = DL_STATE[t["state"]]
            if state == "downloading" and int(t.get("dlspeed") or 0) == 0: state = "stalled"
            out.append({"id": h[:16].lower(), "name": self.titles.get(h) or release_title(t.get("name")),
                        "torrent": clip(t.get("name"), 200), "category": str(t.get("category") or ""),
                        "state": state, "progress": round(min(1.0, max(0.0, float(t.get("progress") or 0))), 4),
                        "speed": int(t.get("dlspeed") or 0), "upspeed": int(t.get("upspeed") or 0),
                        "eta": eta if 0 < eta < 8640000 else None,
                        "size": size, "done": min(done, size) if size else done,
                        "seeds": int(t.get("num_seeds") or 0), "added": int(t.get("added_on") or 0)})
        rank = {"downloading": 0, "stalled": 1, "metadata": 2, "checking": 3, "moving": 3, "queued": 4}
        out.sort(key=lambda d: (rank.get(d["state"], 5), d["added"]))
        sized = [d for d in out if d["size"] > 0]
        etas = [d["eta"] for d in out if d["eta"]]
        total = {"count": len(out), "downloading": sum(d["state"] == "downloading" for d in out),
                 "progress": round(sum(d["done"] for d in sized) / sum(d["size"] for d in sized), 4) if sized else None,
                 "speed": sum(d["speed"] for d in out), "upspeed": sum(d["upspeed"] for d in out),
                 "eta": max(etas) if etas else None,
                 "size": sum(d["size"] for d in sized), "done": sum(d["done"] for d in sized)}
        res = {"qbt": st, "downloads": out, "total": total}
        with self.lock: self.cache = (time.time(), res)
        return res


DOWNLOADS = None


# ---------------------------------------------------------------- torrent VPN (qBittorrent -> Proton WireGuard)

VPN_INTERFACE = os.environ.get("PCAPI_VPN_INTERFACE", "proton0")
VPN_SOURCE_IP4 = "10.2.0.2"
VPN_DEFAULT_PORT = 28655
VPN_NATPMP_GATEWAY = os.environ.get("PCAPI_NATPMP_GATEWAY", "10.2.0.1")
VPN_NATPMP_PORT = int(os.environ.get("PCAPI_NATPMP_PORT", "5351"))
VPN_HANDSHAKE_MAX = 180          # s, a WireGuard handshake older than this means the tunnel is down
VPN_RENEW = 45                   # s, NAT-PMP mappings are requested with a 60 s lifetime
VPN_ALERT_AFTER = 180            # s unhealthy before one vpn_down alert
VPN_IP_INTERVAL = 600            # s between public-IP lookups
VPN_NATPMP_BACKOFF = 60          # s to wait after result 4 (out of resources)
VPN_WG_KICK = os.environ.get("PCAPI_WG_KICK", "/run/proton-wg-kick/kick")


class NatPmpError(Exception):
    def __init__(self, result, message=""):
        super().__init__(message or f"NAT-PMP result {result}")
        self.result = result


class NatPmp:
    """Minimal RFC 6886 NAT-PMP client (UDP, addr 10.2.0.1:5351). bound to 10.2.0.2 so the gateway maps the
    Proton tunnel address, never the normal LAN one. request(1) = UDP, request(2) = TCP."""

    def __init__(self, gateway=VPN_NATPMP_GATEWAY, port=VPN_NATPMP_PORT, bind=VPN_SOURCE_IP4, timeout=1.5):
        self.gateway, self.port, self.bind, self.timeout = gateway, port, bind, timeout

    def request(self, opcode, internal, suggested=0, lifetime=60):
        if opcode not in (1, 2): raise ValueError("opcode must be 1 (UDP) or 2 (TCP)")
        # version, opcode, reserved, internal port, suggested external port, lifetime
        req = struct.pack("!BBHHHI", 0, opcode, 0, int(internal) & 0xffff, int(suggested) & 0xffff,
                          max(0, min(int(lifetime), 0xffffffff)))
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            s.bind((self.bind, 0))
            s.settimeout(self.timeout)
            s.sendto(req, (self.gateway, self.port))
            data, _ = s.recvfrom(128)
        finally:
            s.close()
        if len(data) < 16:
            raise NatPmpError(-1, "short NAT-PMP reply")
        version, op, result = struct.unpack("!BBH", data[:4])
        if version != 0 or op != 128 + opcode:
            raise NatPmpError(-1, "bad NAT-PMP reply")
        if result:
            raise NatPmpError(result, f"NAT-PMP refused the mapping (result {result})")
        _, internal_port, external_port, life = struct.unpack("!IHHI", data[4:16])
        return {"internal": internal_port, "external": external_port, "lifetime": life}


def fetch_public_ip(source=VPN_SOURCE_IP4, host="ifconfig.me", timeout=4):
    """The public IP as seen through proton0: a plain HTTP request whose socket is bound to 10.2.0.2."""
    s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    try:
        s.settimeout(timeout)
        s.bind((source, 0))
        s.connect((host, 80))
        s.sendall(b"GET /ip HTTP/1.1\r\nHost: ifconfig.me\r\nConnection: close\r\nUser-Agent: pc-control\r\n\r\n")
        data = b""
        while len(data) < 8192:
            chunk = s.recv(4096)
            if not chunk: break
            data += chunk
    finally:
        s.close()
    body = data.split(b"\r\n\r\n", 1)[-1].decode("ascii", "ignore").strip()
    return str(ipaddress.ip_address(body))


class VpnManager:
    """qBittorrent -> Proton WireGuard only, switchable from the app.

    enabled: qBittorrent's outgoing interface is proton0 (libtorrent binds to it, so a down tunnel leaks nothing)
    and a NAT-PMP mapping for the public port is kept alive (UDP + TCP, renewed every ~45 s). disabled: the
    interface goes back to automatic and the listen port returns to the stored one. State lives in pcapi.json.
    """

    def __init__(self, notify, qbt=None, conf_file=None, net=None, ip_fetcher=None,
                 renew=VPN_RENEW, check_interval=15, alert_after=VPN_ALERT_AFTER, kick_file=None,
                 on_change=None):
        self.notify = notify
        self.qbt = qbt
        self.conf_file = conf_file or PCAPI_CONF
        self.net = net or NatPmp()
        self.ip_fetcher = ip_fetcher or fetch_public_ip
        self.renew, self.interval, self.alert_after = renew, check_interval, alert_after
        self.kick_file = kick_file
        self.on_change = on_change
        self.lock = threading.RLock()
        self.stop = threading.Event()
        self._wake = threading.Event()
        self._wake_r, self._wake_w = -1, -1
        try:
            r_fd, w_fd = os.pipe()
            for fd in (r_fd, w_fd):
                flags = fcntl.fcntl(fd, fcntl.F_GETFL)
                fcntl.fcntl(fd, fcntl.F_SETFL, flags | os.O_NONBLOCK)
                os.set_inheritable(fd, False)
            self._wake_r, self._wake_w = r_fd, w_fd
        except OSError:
            self._wake_r, self._wake_w = -1, -1
        conf = load_json(self.conf_file, {})
        if not isinstance(conf, dict): conf = {}
        self.enabled = bool(conf.get("torrent_vpn_enabled", False))
        self.previous_port = self._port(conf.get("torrent_vpn_previous_port"), VPN_DEFAULT_PORT)
        self.forwarded_port = None
        self.public_ip = None
        self.last_error = None
        self.qbt_interface = ""
        self.natpmp_ok = False
        self._qbt_listen_port = None
        self._ip_at = 0.0
        self._next_renew = 0.0
        self._unhealthy_since = None
        self._alerted = False
        self._started_enabled = False
        self._kick_missing_logged = False
        self._wg_perm_denied = False

    @staticmethod
    def _port(value, default):
        try:
            p = int(value)
            return p if 1 <= p <= 65535 else default
        except (TypeError, ValueError):
            return default

    # ---- tunnel / qBittorrent
    def _iface_exists(self):
        return os.path.exists(f"/sys/class/net/{VPN_INTERFACE}")

    def _handshake_age(self):
        """Seconds since the newest handshake, or None when `wg` can't be read (pc-api is not root)."""
        if self._wg_perm_denied:
            return None
        try:
            p = subprocess.run(["wg", "show", VPN_INTERFACE, "latest-handshakes"],
                               capture_output=True, text=True, timeout=3)
            if p.returncode != 0:
                err = (p.stderr or "").lower()
                if "operation not permitted" in err or "permission denied" in err:
                    self._wg_perm_denied = True
                return None
            stamps = [int(line.split()[1]) for line in p.stdout.splitlines()
                      if len(line.split()) >= 2 and line.split()[1].isdigit()]
            newest = max(stamps, default=0)
            if newest <= 0: return None
            return max(0.0, time.time() - newest)
        except (OSError, ValueError, subprocess.SubprocessError):
            return None

    def _tunnel_up(self):
        if not self._iface_exists(): return False
        age = self._handshake_age()
        if age is not None: return age <= VPN_HANDSHAKE_MAX
        return self.natpmp_ok

    def _notify(self, title, body):
        fn = getattr(self.notify, "send_async", None) or getattr(self.notify, "send", None)
        if fn:
            try: fn("vpn_down", title, body)
            except Exception as e: print(f"vpn: notify failed: {type(e).__name__}", file=sys.stderr, flush=True)

    def _set_qbt_port(self, port):
        port = self._port(port, 0)
        if not port or port == self._qbt_listen_port: return
        self.qbt.set_preferences({"listen_port": port})
        self._qbt_listen_port = port

    # ---- state changes
    def _enable_locked(self, persist=True):
        if not self.qbt: raise RuntimeError("qBittorrent client is not configured")
        prefs = self.qbt.preferences()
        if isinstance(prefs, dict):
            current = self._port(prefs.get("listen_port"), 0)
            self._qbt_listen_port = current or None
            if persist: self.previous_port = current or self.previous_port
        self.qbt.set_preferences({"current_network_interface": VPN_INTERFACE, "upnp": False})
        self.qbt_interface = VPN_INTERFACE
        self.enabled = True
        self._unhealthy_since, self._alerted = None, False
        self._next_renew = 0.0
        self._ip_at = 0.0
        if persist:
            save_config({"torrent_vpn_enabled": True, "torrent_vpn_previous_port": self.previous_port},
                        self.conf_file)

    def _disable_locked(self):
        if self.qbt:
            self.qbt.set_preferences({"current_network_interface": "", "listen_port": self.previous_port})
        self.qbt_interface = ""
        self._qbt_listen_port = None
        self.enabled = False
        self.forwarded_port = None
        self.public_ip = None
        self.natpmp_ok = False
        self.last_error = None
        self._unhealthy_since, self._alerted = None, False
        save_config({"torrent_vpn_enabled": False}, self.conf_file)

    def _signal_wake(self):
        self._wake.set()
        w_fd = self._wake_w
        if w_fd >= 0:
            try:
                os.write(w_fd, b"\x01")
            except OSError:
                pass

    def _drain_wake_pipe(self):
        r_fd = self._wake_r
        if r_fd < 0:
            return
        while True:
            try:
                if not os.read(r_fd, 4096):
                    break
            except (BlockingIOError, OSError):
                break

    def _emit_change(self):
        cb = self.on_change
        if cb is not None:
            try:
                cb()
            except Exception:
                pass

    def set_enabled(self, enabled):
        with self.lock:
            if enabled == self.enabled:
                if enabled: self._renew_locked()
                res = self._status_locked()
            elif enabled:
                self._enable_locked()
                self._renew_locked()
                res = self._status_locked()
            else:
                self._disable_locked()
                res = self._status_locked()
        self._signal_wake()
        self._emit_change()
        return res

    # ---- NAT-PMP mapping (both protocols). Proton expects internal=0, suggested=1 and forwards the public
    # port P to the same port P on 10.2.0.2; passing qBittorrent's port gets a new P on every request.
    def _map(self):
        udp = self.net.request(1, 0, 1, 60)
        tcp = self.net.request(2, 0, 1, 60)
        return udp, tcp

    def _kick_watchdog_locked(self):
        path = self.kick_file if self.kick_file is not None else os.environ.get("PCAPI_WG_KICK", VPN_WG_KICK)
        if not path: return
        parent = os.path.dirname(path)
        if parent and not os.path.isdir(parent):
            if not self._kick_missing_logged:
                self._kick_missing_logged = True
                print(f"vpn: watchdog kick dir missing ({parent}); skipping kick",
                      file=sys.stderr, flush=True)
            return
        tmp = f"{path}.tmp"
        fd = -1
        try:
            fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o644)
            with os.fdopen(fd, "w") as f:
                fd = -1
                f.write(f"{int(time.time())}\n")
            os.replace(tmp, path)
            self._kick_missing_logged = False
        except OSError as e:
            if fd >= 0:
                try: os.close(fd)
                except OSError: pass
            try: os.remove(tmp)
            except OSError: pass
            if not self._kick_missing_logged:
                self._kick_missing_logged = True
                print(f"vpn: watchdog kick failed ({path}): {type(e).__name__}: {e}",
                      file=sys.stderr, flush=True)

    def _renew_locked(self):
        natpmp_failed = False
        try:
            try:
                udp, tcp = self._map()
                external = self._port(udp.get("external"), 0)
                if not external: raise NatPmpError(-1, "NAT-PMP returned no external port")
                tcp_external = self._port(tcp.get("external"), 0)
            except Exception:
                natpmp_failed = True
                raise
            if tcp_external and tcp_external != external:
                print(f"vpn: NAT-PMP ports differ (udp={external}, tcp={tcp_external}); using UDP",
                      file=sys.stderr, flush=True)
            self._set_qbt_port(external)
            self.forwarded_port = external
            self.natpmp_ok = True
            self.last_error = None
            self._next_renew = time.time() + self.renew
        except Exception as e:
            self.natpmp_ok = False
            self.forwarded_port = None
            self.last_error = clip(f"{type(e).__name__}: {e}", 240)
            backoff = VPN_NATPMP_BACKOFF if isinstance(e, NatPmpError) and e.result == 4 else 15
            self._next_renew = time.time() + backoff
            if natpmp_failed and self.enabled: self._kick_watchdog_locked()

    def _refresh_public_ip_locked(self):
        now = time.time()
        # A known IP is refreshed every 10 min; until the first success, retry on each loop tick.
        if self.public_ip is not None and now - self._ip_at < VPN_IP_INTERVAL: return
        if not self._iface_exists() or not self.natpmp_ok: return
        try:
            ip = self.ip_fetcher()
        except Exception:
            return
        if ip:
            self.public_ip = str(ip)
            self._ip_at = now

    def _status_check_locked(self):
        healthy = self._iface_exists() and self.natpmp_ok
        age = self._handshake_age() if healthy else None
        if healthy and age is not None and age > VPN_HANDSHAKE_MAX: healthy = False
        now = time.time()
        if healthy:
            self._unhealthy_since = None
            if self._alerted:
                self._alerted = False
                self._notify("Torrent VPN back up", "qBittorrent is routed through Proton again.")
            return
        if self._unhealthy_since is None:
            self._unhealthy_since = now
        elif not self._alerted and now - self._unhealthy_since >= self.alert_after:
            self._alerted = True
            why = self.last_error or ("proton0 is not up" if not self._iface_exists()
                                      else "Proton's NAT-PMP gateway is not answering")
            self._notify("Torrent VPN down", f"qBittorrent is not routed through Proton. {why}")

    # ---- status / loop
    def _status_locked(self):
        return {"enabled": self.enabled,
                "tunnel_up": self._tunnel_up() if self.enabled else False,
                "forwarded_port": self.forwarded_port if self.enabled else None,
                "qbt_interface": self.qbt_interface if self.enabled else "",
                "public_ip": self.public_ip if self.enabled else None,
                "last_error": self.last_error}

    def status(self):
        with self.lock:
            return self._status_locked()

    def start(self):
        threading.Thread(target=self.loop, daemon=True, name="torrent-vpn").start()
        return self

    def shutdown(self):
        self.stop.set()
        self._signal_wake()
        for attr in ("_wake_r", "_wake_w"):
            fd = getattr(self, attr, -1)
            setattr(self, attr, -1)
            if fd >= 0:
                try:
                    os.close(fd)
                except OSError:
                    pass

    def _next_wait_seconds_locked(self):
        """Compute exact seconds until next VPN maintenance action, or None when disabled (0 idle wakeups!)."""
        if not self.enabled:
            return None
        if not self._started_enabled:
            return max(1.0, float(self.interval))
        now = time.time()
        deadlines = [max(1.0, self._next_renew - now)]
        if self.public_ip is not None:
            deadlines.append(max(1.0, (self._ip_at + VPN_IP_INTERVAL) - now))
        if self._unhealthy_since is not None and not self._alerted:
            deadlines.append(max(1.0, (self._unhealthy_since + self.alert_after) - now))
        return max(1.0, min(deadlines))

    def _wait_with_netlink(self, timeout):
        """Wait until timeout, wake event, or Linux RTNETLINK link change event."""
        if self.stop.is_set():
            return
        nl_sock = None
        if timeout is not None and self._wake_r >= 0 and hasattr(socket, "AF_NETLINK"):
            try:
                nl_sock = socket.socket(socket.AF_NETLINK, socket.SOCK_RAW, socket.NETLINK_ROUTE)
                nl_sock.setblocking(False)
                # RTMGRP_LINK = 1
                nl_sock.bind((0, 1))
            except OSError:
                if nl_sock is not None:
                    try:
                        nl_sock.close()
                    except OSError:
                        pass
                nl_sock = None
        try:
            if nl_sock is not None and self._wake_r >= 0:
                rlist, _, _ = select.select([nl_sock, self._wake_r], [], [], timeout)
                if self._wake_r in rlist:
                    self._drain_wake_pipe()
                    self._wake.clear()
                if nl_sock in rlist:
                    try:
                        nl_sock.recv(65536)
                    except OSError:
                        pass
            elif self._wake_r >= 0:
                rlist, _, _ = select.select([self._wake_r], [], [], timeout)
                if self._wake_r in rlist:
                    self._drain_wake_pipe()
                    self._wake.clear()
            else:
                self._wake.wait(timeout=timeout)
                self._wake.clear()
        except (OSError, ValueError):
            self.stop.wait(min(timeout, 5.0) if timeout is not None else 1.0)
        finally:
            if nl_sock is not None:
                try:
                    nl_sock.close()
                except OSError:
                    pass

    def loop(self):
        last_sig = None
        while not self.stop.is_set():
            wait_s = None
            changed = False
            try:
                with self.lock:
                    if self.enabled:
                        if not self._started_enabled:
                            self._started_enabled = True
                            try:
                                self._enable_locked(persist=False)
                            except Exception as e:
                                self._started_enabled = False      # qBittorrent may still be starting; retry
                                self.last_error = clip(f"{type(e).__name__}: {e}", 240)
                        if time.time() >= self._next_renew: self._renew_locked()
                        self._refresh_public_ip_locked()
                        self._status_check_locked()
                        sig = (self.enabled, self.natpmp_ok, self.forwarded_port, self.public_ip, self.last_error)
                    else:
                        self._started_enabled = False
                        sig = (False, False, None, None, None)
                    if last_sig is not None and sig != last_sig:
                        changed = True
                    last_sig = sig
                    wait_s = self._next_wait_seconds_locked()
            except Exception as e:
                print(f"vpn: {type(e).__name__}: {e}", file=sys.stderr, flush=True)
                wait_s = float(self.interval)
            if changed:
                self._emit_change()
            if self.stop.is_set():
                return
            self._wait_with_netlink(wait_s)


def vpn_health():
    return VPN.status() if VPN else {"enabled": False, "tunnel_up": False, "forwarded_port": None,
                                     "qbt_interface": "", "public_ip": None, "last_error": None}


VPN = None


# ---------------------------------------------------------------- always-on PC agent switch (/pc/api/agent)

AGENT_ENGINE_FILE = os.environ.get("PCAPI_AGENT_ENGINE_FILE", os.path.join(HOME, "remote-pc", "agent-engine"))
AGENT_SWITCH = os.environ.get("PCAPI_AGENT_SWITCH", os.path.join(HOME, "remote-pc", "bin", "agent-switch"))
AGENT_OPTIONS = (
    {"id": "claude", "label": "Claude", "model": "Opus 5.5"},
    {"id": "gemini", "label": "Gemini", "model": "Gemini 4 Neon"},
    {"id": "kiro", "label": "Kiro", "model": "Auto"},
    {"id": "codex", "label": "Codex", "model": "GPT-6.3-Astra"},
)
AGENT_ENGINES = frozenset(o["id"] for o in AGENT_OPTIONS)
AGENT_SWITCH_TTL = 35.0


class AgentManager:
    """Manage active PC agent engine ('claude' or 'gemini') via atomic config flip on ~/remote-pc/agent-engine.

    Both Claude and Gemini run on persistent T3 Code threads inside pc-api, so switching engines
    is an instant config flip with zero systemd service toggling.
    """

    def __init__(self, engine_file=None, script=None, run_fn=None, clock=time.monotonic, switch_ttl=AGENT_SWITCH_TTL):
        self.engine_file = engine_file
        self.script = script
        self.run_fn = run_fn
        self.clock = clock
        self.switch_ttl = switch_ttl
        self.lock = threading.Lock()

    def _engine_path(self):
        p = self.engine_file if self.engine_file is not None else AGENT_ENGINE_FILE
        return os.path.abspath(os.path.expanduser(p))

    def _read_engine(self):
        try:
            with open(self._engine_path(), "r", encoding="utf-8") as f:
                val = f.read().strip().lower()
            if val in AGENT_ENGINES:
                return val
        except OSError:
            pass
        return "claude"

    def _write_engine(self, engine):
        path = self._engine_path()
        parent = os.path.dirname(path)
        if parent:
            os.makedirs(parent, exist_ok=True)
        tmp = f"{path}.{os.getpid()}.{threading.get_ident()}.tmp"
        fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        try:
            with os.fdopen(fd, "w", encoding="utf-8") as f:
                f.write(f"{engine}\n")
                f.flush()
            os.replace(tmp, path)
        except Exception:
            try:
                os.remove(tmp)
            except OSError:
                pass
            raise

    @staticmethod
    def _options():
        return [dict(o) for o in AGENT_OPTIONS]

    def _build_state(self, engine):
        return {
            "engine": engine,
            "claude_active": engine == "claude",
            "gemini_active": engine == "gemini",
            "kiro_active": engine == "kiro",
            "codex_active": engine == "codex",
            "available": True,
            "switching": False,
            "options": self._options(),
        }

    def status(self, timeout=5):
        with self.lock:
            engine = self._read_engine()
        return self._build_state(engine)

    def switch(self, engine, timeout=10):
        if not isinstance(engine, str) or engine not in AGENT_ENGINES:
            return 400, {"error": "engine must be 'claude', 'gemini', 'kiro', or 'codex'"}
        try:
            with self.lock:
                self._write_engine(engine)
        except OSError as e:
            return 502, {"error": clip(f"agent switch failed: {e}", 240)}
        state = self._build_state(engine)
        if CHAT is not None:
            try:
                if getattr(CHAT, "captains", None) and CHAT.captains.enabled:
                    CHAT._pending_poll_wake.set()
                if hasattr(CHAT, "emit_state_change"):
                    CHAT.emit_state_change(engine=engine)
                else:
                    CHAT._emit("state", {"running": CHAT.is_running(), "engine": engine, "ts": int(time.time())})
            except Exception:
                pass
        EVENT_BUS.publish("agent", "agent", state)
        _schedule_services_bus_publish(0.05)
        return 200, state


def agent_health(timeout=None):
    return AGENT.status(timeout=HEALTH_TIMEOUT if timeout is None else timeout)


AGENT = AgentManager()


# ---------------------------------------------------------------- agent usage, settings & reset (/pc/api/agent/*)

AI_USAGE_BIN = os.environ.get("PCAPI_AI_USAGE", os.path.join(HOME, "remote-pc", "bin", "ai-usage"))
AGENT_RESET_BIN = os.environ.get("PCAPI_AGENT_RESET", os.path.join(HOME, "remote-pc", "bin", "agent-reset"))
CLAUDE_AGENT_SETTINGS = os.environ.get(
    "PCAPI_CLAUDE_AGENT_SETTINGS", os.path.join(HOME, ".config", "claude-agent", "settings.json")
)
GEMINI_AGENT_SETTINGS = os.environ.get(
    "PCAPI_GEMINI_AGENT_SETTINGS", os.path.join(HOME, ".config", "gemini-agent", "settings.json")
)
KIRO_AGENT_SETTINGS = os.environ.get(
    "PCAPI_KIRO_AGENT_SETTINGS", os.path.join(HOME, ".config", "kiro-agent", "settings.json")
)
CODEX_AGENT_SETTINGS = os.environ.get(
    "PCAPI_CODEX_AGENT_SETTINGS", os.path.join(HOME, ".config", "codex-agent", "settings.json")
)
GEMINI_FRESH_FLAG = os.environ.get(
    "PCAPI_GEMINI_FRESH_FLAG", os.path.join(HOME, "remote-pc", ".fresh-gemini")
)
T3_SETTINGS_FILE = os.environ.get(
    "PCAPI_T3_SETTINGS", os.path.join(HOME, ".t3", "userdata", "settings.json")
)
T3_PROVIDERS_DIR = os.environ.get(
    "PCAPI_T3_PROVIDERS_DIR", os.path.join(HOME, ".t3", "userdata", "providers", "antigravity")
)
T3_KIRO_PROVIDERS_DIR = os.environ.get(
    "PCAPI_T3_KIRO_PROVIDERS_DIR", os.path.join(HOME, ".t3", "userdata", "providers", "kiro")
)
T3_CODEX_PROVIDERS_DIR = os.environ.get(
    "PCAPI_T3_CODEX_PROVIDERS_DIR", os.path.join(HOME, ".t3", "userdata", "providers", "codex")
)
T3_CACHES_DIR = os.environ.get(
    "PCAPI_T3_CACHES_DIR", os.path.join(HOME, ".t3", "caches")
)
DEFAULT_CODEX_HOME = os.environ.get(
    "PCAPI_CODEX_HOME", os.environ.get("CODEX_HOME", os.path.join(HOME, ".codex"))
)
CLAUDE_CONFIG_FILE = os.environ.get("PCAPI_CLAUDE_CONFIG", os.path.join(HOME, ".claude.json"))
CLAUDE_CREDS_FILE = os.environ.get(
    "PCAPI_CLAUDE_CREDS", os.path.join(HOME, ".claude", ".credentials.json")
)
AGENT_USAGE_CACHE_FILE = os.environ.get(
    "PCAPI_AGENT_USAGE_CACHE", os.path.join(HOME, ".cache", "pc-api", "agent-usage.json")
)
AGENT_USAGE_CACHE_TTL = 60.0
AGENT_USAGE_REFRESH_WAIT_BUDGET = 3.0

CLAUDE_MODELS = (
    {"id": "claude-opus-5-5", "label": "Opus 5.5"},
    {"id": "claude-sonnet-5-5", "label": "Sonnet 5.5"},
    {"id": "claude-haiku-5-5", "label": "Haiku 5.5"},
    {"id": "claude-fable-5-2", "label": "Fable 5.2"},
)
CLAUDE_MODEL_IDS = frozenset(m["id"] for m in CLAUDE_MODELS)
CLAUDE_EFFORTS = ("low", "medium", "high", "xhigh", "max")

GEMINI_MODELS = (
    {"id": "gemini-4-carbon", "label": "Gemini 4 Carbon"},
    {"id": "gemini-4-neon", "label": "Gemini 4 Neon"},
    {"id": "gemini-4-argon", "label": "Gemini 4 Argon"},
    {"id": "gemini-4-hydrogen", "label": "Gemini 4 Hydrogen"},
    {"id": "gemini-3.8-flash", "label": "Gemini 3.8 Flash"},
    {"id": "gemini-pro-orchestrator", "label": "Orchestrator (Carbon)"},
    {"id": "gemini-pro-orchestrator-neon", "label": "Orchestrator (Neon)"},
    {"id": "gemini-pro-orchestrator-g1-pro", "label": "Orchestrator (Argon)"},
)
GEMINI_MODEL_IDS = frozenset(m["id"] for m in GEMINI_MODELS)
GEMINI_EFFORTS = ("low", "medium", "high", "xhigh")

_KIRO_CLAUDE_EFFORTS = ("low", "medium", "high", "xhigh", "max")
_KIRO_GPT_EFFORTS = ("none", "low", "medium", "high", "xhigh", "max")
KIRO_MODELS = (
    {"id": "default", "label": "Auto", "efforts": ()},
    {"id": "claude-opus-5.5", "label": "Claude Opus 5.5", "efforts": _KIRO_CLAUDE_EFFORTS},
    {"id": "claude-sonnet-5.5", "label": "Claude Sonnet 5.5", "efforts": _KIRO_CLAUDE_EFFORTS},
    {"id": "claude-haiku-5.5", "label": "Claude Haiku 5.5", "efforts": ()},
    {"id": "gpt-5.6-sol", "label": "GPT 5.6 Sol", "efforts": _KIRO_GPT_EFFORTS},
    {"id": "gpt-5.6-terra", "label": "GPT 5.6 Terra", "efforts": _KIRO_GPT_EFFORTS},
    {"id": "gpt-5.6-luna", "label": "GPT 5.6 Luna", "efforts": _KIRO_GPT_EFFORTS},
    {"id": "amazon-ergo", "label": "Amazon Ergo", "efforts": ()},
    {"id": "grok-4.7", "label": "Grok 4.7", "efforts": ()},
    {"id": "kimi-k3", "label": "Kimi K3", "efforts": ()},
    {"id": "claude-opus-5", "label": "Claude Opus 5", "efforts": _KIRO_CLAUDE_EFFORTS},
    {"id": "claude-sonnet-5", "label": "Claude Sonnet 5", "efforts": _KIRO_CLAUDE_EFFORTS},
    {"id": "claude-opus-4.8", "label": "Claude Opus 4.8", "efforts": _KIRO_CLAUDE_EFFORTS},
    {"id": "claude-opus-4.7", "label": "Claude Opus 4.7", "efforts": _KIRO_CLAUDE_EFFORTS},
    {"id": "claude-opus-4.6", "label": "Claude Opus 4.6", "efforts": _KIRO_CLAUDE_EFFORTS},
    {"id": "claude-sonnet-4.6", "label": "Claude Sonnet 4.6", "efforts": _KIRO_CLAUDE_EFFORTS},
    {"id": "deepseek-3.2", "label": "DeepSeek 3.2", "efforts": ()},
    {"id": "minimax-m2.5", "label": "MiniMax M2.5", "efforts": ()},
    {"id": "glm-5", "label": "GLM 5", "efforts": ()},
    {"id": "qwen3-coder-next", "label": "Qwen3 Coder Next", "efforts": ()},
)
KIRO_EFFORTS = ("none", "low", "medium", "high", "xhigh", "max")
KIRO_MODES = ("vibe", "spec", "quick-spec", "bug-fix", "plan", "autonomous", "semantic_reviewer")

_CODEX_DEFAULT_EFFORTS = ("low", "medium", "high", "xhigh", "max", "ultra")
_CODEX_ASTRA_EFFORTS = ("low", "medium", "high", "xhigh", "max", "ultra", "persistent")
_CODEX_LUNA_EFFORTS = ("low", "medium", "high", "xhigh", "max")
CODEX_MODELS = (
    {"id": "gpt-6.3-astra", "label": "GPT-6.3-Astra", "efforts": _CODEX_ASTRA_EFFORTS, "supports_fast_mode": True},
    {"id": "gpt-6.2-sol", "label": "GPT-6.2-Sol", "efforts": _CODEX_DEFAULT_EFFORTS, "supports_fast_mode": True},
    {"id": "gpt-6.2-astra", "label": "GPT-6.2-Astra", "efforts": _CODEX_DEFAULT_EFFORTS, "supports_fast_mode": True},
    {"id": "gpt-6.1-terra", "label": "GPT-6.1 Terra", "efforts": _CODEX_DEFAULT_EFFORTS, "supports_fast_mode": True},
    {"id": "gpt-6.1-sol", "label": "GPT-6.1-Sol", "efforts": _CODEX_DEFAULT_EFFORTS, "supports_fast_mode": True},
    {"id": "gpt-6-astra", "label": "GPT-6-Astra", "efforts": _CODEX_DEFAULT_EFFORTS, "supports_fast_mode": True},
    {"id": "gpt-6-sol", "label": "GPT-6-Sol", "efforts": _CODEX_DEFAULT_EFFORTS, "supports_fast_mode": True},
    {"id": "gpt-6-luna", "label": "GPT-6-Luna", "efforts": _CODEX_LUNA_EFFORTS, "supports_fast_mode": True},
    {"id": "gpt-5.6-luna", "label": "GPT-5.6-Luna", "efforts": _CODEX_LUNA_EFFORTS, "supports_fast_mode": True},
)
CODEX_EFFORTS = ("none", "minimal", "low", "medium", "high", "xhigh", "max", "ultra", "persistent")
CODEX_SERVICE_TIERS = ("default", "priority", "fast", "flex")


def _read_json_file(path, default=None):
    try:
        with open(path, "r", encoding="utf-8") as f:
            d = json.load(f)
        return d if isinstance(d, dict) else (default if default is not None else {})
    except Exception:
        return default if default is not None else {}


def _write_json_atomic(path, data, mode=0o600):
    d = os.path.dirname(os.path.abspath(path))
    os.makedirs(d, exist_ok=True)
    tmp = f"{path}.{os.getpid()}.{threading.get_ident()}.tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(data, f, indent=2)
        f.write("\n")
    try:
        os.chmod(tmp, mode)
    except OSError:
        pass
    os.replace(tmp, path)


_CLAUDE_EMAIL_CACHE_LOCK = threading.Lock()
_CLAUDE_EMAIL_CACHE = {}  # path -> ((ino, mtime_ns, size), email_or_none)


def _read_claude_email(claude_config_path=None):
    p = os.path.expanduser(claude_config_path if claude_config_path is not None else CLAUDE_CONFIG_FILE)
    try:
        st = os.stat(p)
    except OSError:
        with _CLAUDE_EMAIL_CACHE_LOCK:
            _CLAUDE_EMAIL_CACHE.pop(p, None)
        return None
    sig = (st.st_ino, st.st_mtime_ns, st.st_size)
    with _CLAUDE_EMAIL_CACHE_LOCK:
        cached = _CLAUDE_EMAIL_CACHE.get(p)
        if cached is not None and cached[0] == sig:
            return cached[1]
    raw = _read_json_file(p)
    oa = raw.get("oauthAccount") if isinstance(raw, dict) else None
    email = oa.get("emailAddress") if isinstance(oa, dict) else None
    val = email.strip() if isinstance(email, str) and email.strip() else None
    with _CLAUDE_EMAIL_CACHE_LOCK:
        if len(_CLAUDE_EMAIL_CACHE) > 32:
            _CLAUDE_EMAIL_CACHE.clear()
        _CLAUDE_EMAIL_CACHE[p] = (sig, val)
    return val


def _claude_has_credentials(claude_creds_path=None):
    p = claude_creds_path if claude_creds_path is not None else CLAUDE_CREDS_FILE
    raw = _read_json_file(os.path.expanduser(p))
    oauth = raw.get("claudeAiOauth") if isinstance(raw, dict) else None
    if not isinstance(oauth, dict):
        return False
    return bool(
        str(oauth.get("accessToken") or "").strip()
        or str(oauth.get("refreshToken") or "").strip()
    )


def _parse_iso_utc(ts):
    if not ts or not isinstance(ts, str):
        return None
    try:
        iso = ts.strip()
        if iso.endswith("Z"):
            iso = iso[:-1] + "+00:00"
        dt = datetime.datetime.fromisoformat(iso)
        if dt.tzinfo is None:
            dt = dt.replace(tzinfo=datetime.timezone.utc)
        return dt.astimezone(datetime.timezone.utc)
    except ValueError:
        return None


def _window_is_unexpired(win, now_dt=None):
    if not isinstance(win, dict):
        return False
    if win.get("remaining_pct") is None and win.get("used_pct") is None:
        return False
    resets_at = win.get("resets_at")
    if isinstance(resets_at, str) and resets_at.strip():
        reset_dt = _parse_iso_utc(resets_at)
        if reset_dt is not None:
            ref = now_dt or datetime.datetime.now(datetime.timezone.utc)
            if reset_dt <= ref:
                return False
    return True


def _is_rate_limit_error(acc):
    if not isinstance(acc, dict):
        return False
    if acc.get("rate_limited"):
        return True
    text = f"{acc.get('error') or ''} {acc.get('status') or ''}".lower()
    return "429" in text or "rate limit" in text or "rate_limit" in text


def _list_t3_antigravity_instances(t3_settings_path=None, t3_providers_dir=None, email_map=None):
    return t3client_mod.list_t3_antigravity_instances(
        t3_settings_path=t3_settings_path if t3_settings_path is not None else T3_SETTINGS_FILE,
        t3_providers_dir=t3_providers_dir if t3_providers_dir is not None else T3_PROVIDERS_DIR,
        email_map=email_map,
    )


def _list_t3_kiro_instances(t3_settings_path=None, t3_kiro_providers_dir=None, email_map=None):
    return t3client_mod.list_t3_kiro_instances(
        t3_settings_path=t3_settings_path if t3_settings_path is not None else T3_SETTINGS_FILE,
        t3_kiro_providers_dir=(
            t3_kiro_providers_dir if t3_kiro_providers_dir is not None else T3_KIRO_PROVIDERS_DIR
        ),
        email_map=email_map,
    )


def _list_t3_codex_instances(
    t3_settings_path=None,
    t3_codex_providers_dir=None,
    t3_caches_dir=None,
    default_codex_home=None,
    email_map=None,
):
    return t3client_mod.list_t3_codex_instances(
        t3_settings_path=t3_settings_path if t3_settings_path is not None else T3_SETTINGS_FILE,
        t3_codex_providers_dir=(
            t3_codex_providers_dir if t3_codex_providers_dir is not None else T3_CODEX_PROVIDERS_DIR
        ),
        t3_caches_dir=t3_caches_dir if t3_caches_dir is not None else T3_CACHES_DIR,
        default_codex_home=default_codex_home if default_codex_home is not None else DEFAULT_CODEX_HOME,
        email_map=email_map,
    )


def _resolve_codex_models(instance_id="codex", t3_caches_dir=None):
    caches_dir = t3_caches_dir if t3_caches_dir is not None else T3_CACHES_DIR
    cache_data = t3client_mod.read_t3_codex_cache(instance_id, t3_caches_dir=caches_dir)
    if cache_data is None and instance_id != "codex":
        cache_data = t3client_mod.read_t3_codex_cache("codex", t3_caches_dir=caches_dir)
    live = t3client_mod.extract_codex_models_from_cache(cache_data)
    if live:
        return live
    return [
        {
            "id": m["id"],
            "label": m["label"],
            "efforts": list(m["efforts"]),
            **({"supports_fast_mode": True} if m.get("supports_fast_mode") else {}),
        }
        for m in CODEX_MODELS
    ]


_DURATION_PART_RE = re.compile(r"(\d+)\s*([dhms])", re.IGNORECASE)


def _duration_to_resets_at(dur):
    if not dur or not isinstance(dur, str):
        return None
    parts = _DURATION_PART_RE.findall(dur)
    if not parts:
        return None
    secs = 0
    for n_s, unit in parts:
        n = int(n_s)
        u = unit.lower()
        if u == "d":
            secs += n * 86400
        elif u == "h":
            secs += n * 3600
        elif u == "m":
            secs += n * 60
        elif u == "s":
            secs += n
    if secs <= 0:
        return None
    dt = datetime.datetime.now(datetime.timezone.utc) + datetime.timedelta(seconds=secs)
    return dt.replace(microsecond=0).isoformat().replace("+00:00", "Z")


def _normalize_usage_window(win):
    if not isinstance(win, dict):
        return None
    rem = win.get("remaining_pct")
    used = win.get("used_pct")
    if rem is None and used is None:
        return None
    resets_at = win.get("resets_at")
    if not resets_at and win.get("refreshes_in"):
        resets_at = _duration_to_resets_at(win.get("refreshes_in"))
    return {
        "remaining_pct": rem,
        "used_pct": used,
        "refreshes_in": win.get("refreshes_in"),
        "resets_at": resets_at,
        "status": win.get("status"),
    }


_AGY_GROUP_ORDER = ("gemini", "claude_gpt", "argon")
_AGY_GROUP_LABELS = {
    "gemini": "Gemini Models",
    "claude_gpt": "Claude and GPT models",
    "argon": "Gemini 4 Argon",
}


def _normalize_agy_groups(sections):
    if not isinstance(sections, dict):
        return []
    ordered_keys = list(_AGY_GROUP_ORDER) + [k for k in sections if k not in _AGY_GROUP_ORDER]
    groups = []
    for key in ordered_keys:
        sec = sections.get(key)
        if not isinstance(sec, dict):
            continue
        fh = _normalize_usage_window(sec.get("five_hour"))
        wk = _normalize_usage_window(sec.get("weekly"))
        if fh is None and wk is None:
            continue
        raw_name = sec.get("name")
        if isinstance(raw_name, str) and raw_name.strip():
            label = raw_name.strip()
        else:
            label = _AGY_GROUP_LABELS.get(key) or str(sec.get("label") or key)
        models_raw = sec.get("models")
        models = [str(m).strip() for m in models_raw if str(m).strip()] if isinstance(models_raw, list) else []
        groups.append({
            "id": str(key),
            "label": label,
            "models": models,
            "five_hour": fh,
            "weekly": wk,
        })
    return groups


def _normalize_usage_report(raw, claude_config_path=None, claude_creds_path=None):
    accounts = []
    emails = {}
    agy_accounts = raw.get("antigravity_accounts")
    if isinstance(agy_accounts, list) and agy_accounts:
        for acc in agy_accounts:
            if not isinstance(acc, dict):
                continue
            inst_id = str(acc.get("instance_id") or "antigravity")
            label = str(acc.get("display_name") or inst_id)
            email = acc.get("account")
            if isinstance(email, str) and email.strip():
                emails[inst_id] = email.strip()
            sections = acc.get("sections") if isinstance(acc.get("sections"), dict) else {}
            groups = _normalize_agy_groups(sections)
            primary_group = next((g for g in groups if g["id"] == "gemini"), groups[0] if groups else None)
            entry = {
                "id": inst_id,
                "harness": "gemini",
                "label": label,
                "email": email,
                "signed_in": bool(acc.get("signed_in", True)),
                "status": acc.get("status"),
                "error": acc.get("error"),
                "five_hour": primary_group["five_hour"] if primary_group else None,
                "weekly": primary_group["weekly"] if primary_group else None,
            }
            if groups:
                entry["groups"] = groups
            accounts.append(entry)
    else:
        agy = raw.get("antigravity")
        if isinstance(agy, dict):
            sections = agy.get("sections") if isinstance(agy.get("sections"), dict) else {}
            groups = _normalize_agy_groups(sections)
            primary_group = next((g for g in groups if g["id"] == "gemini"), groups[0] if groups else None)
            entry = {
                "id": "antigravity",
                "harness": "gemini",
                "label": "Antigravity",
                "email": agy.get("account"),
                "signed_in": bool(agy.get("signed_in", not bool(agy.get("error")))),
                "status": agy.get("status"),
                "error": agy.get("error"),
                "five_hour": primary_group["five_hour"] if primary_group else None,
                "weekly": primary_group["weekly"] if primary_group else None,
            }
            if groups:
                entry["groups"] = groups
            accounts.append(entry)

    claude = raw.get("claude")
    if isinstance(claude, dict):
        c_email = claude.get("account") or _read_claude_email(claude_config_path)
        if "signed_in" in claude:
            c_signed_in = bool(claude["signed_in"])
        elif not claude.get("error"):
            c_signed_in = True
        else:
            c_signed_in = bool(c_email) or _claude_has_credentials(claude_creds_path)
        c_acc = {
            "id": "claude",
            "harness": "claude",
            "label": "Claude",
            "email": c_email,
            "signed_in": c_signed_in,
            "status": claude.get("status"),
            "error": claude.get("error"),
            "five_hour": _normalize_usage_window(claude.get("five_hour")),
            "weekly": _normalize_usage_window(claude.get("weekly")),
        }
        if claude.get("stale"):
            c_acc["stale"] = True
        if claude.get("rate_limited"):
            c_acc["rate_limited"] = True
        if claude.get("retry_after_s") is not None:
            c_acc["retry_after_s"] = claude.get("retry_after_s")
        accounts.append(c_acc)

    oc = raw.get("opencode")
    if isinstance(oc, dict):
        oc_err = oc.get("error")
        ds = oc.get("deepseek") if isinstance(oc.get("deepseek"), dict) else {}
        zen = oc.get("zen") if isinstance(oc.get("zen"), dict) else {}

        ds_info = None
        if ds:
            if ds.get("error"):
                ds_info = {"error": str(ds["error"])}
            elif "total_balance" in ds:
                cur = str(ds.get("currency") or "USD")
                bal = float(ds["total_balance"])
                sym = "$" if cur == "USD" else ""
                suffix = f" {cur}" if cur != "USD" else ""
                ds_info = {
                    "is_available": bool(ds.get("is_available", False)),
                    "currency": cur,
                    "total_balance": bal,
                    "formatted": f"{sym}{bal:.2f}{suffix}",
                }

        zen_info = None
        if zen:
            if zen.get("status") == "ok":
                models_raw = zen.get("models") if isinstance(zen.get("models"), list) else []
                models = [
                    {
                        "model": str(m.get("model") or ""),
                        "messages": int(m.get("messages") or 0),
                        "cost": m.get("cost"),
                    }
                    for m in models_raw
                    if isinstance(m, dict) and m.get("model")
                ]
                zen_info = {
                    "status": "ok",
                    "days": int(zen.get("days") or 7),
                    "sessions": int(zen.get("sessions") or 0),
                    "messages": int(zen.get("messages") or 0),
                    "total_cost": str(zen.get("total_cost") or "$0.00"),
                    "zen_messages": int(zen.get("zen_messages") or 0),
                    "models": models,
                }
            elif zen.get("error"):
                zen_info = {"status": "n/a", "error": str(zen["error"])}

        gap = oc.get("google_ai_plan") if isinstance(oc.get("google_ai_plan"), dict) else None
        gap_info = None
        if gap is not None:
            def _norm_plan_window(raw_w, default_days):
                if not isinstance(raw_w, dict):
                    return None
                raw_toks = raw_w.get("tokens") if isinstance(raw_w.get("tokens"), dict) else {}
                toks = {
                    "input": int(raw_toks.get("input") or 0),
                    "output": int(raw_toks.get("output") or 0),
                    "reasoning": int(raw_toks.get("reasoning") or 0),
                    "cache_read": int(raw_toks.get("cache_read") or 0),
                    "cache_write": int(raw_toks.get("cache_write") or 0),
                    "total": int(raw_toks.get("total") or 0),
                }
                raw_models = raw_w.get("models") if isinstance(raw_w.get("models"), list) else []
                models = [
                    {
                        "model": str(m.get("model") or ""),
                        "messages": int(m.get("messages") or 0),
                        "tokens": int(m.get("tokens") or 0),
                    }
                    for m in raw_models
                    if isinstance(m, dict) and m.get("model")
                ]
                return {
                    "days": int(raw_w.get("days") or default_days),
                    "sessions": int(raw_w.get("sessions") or 0),
                    "messages": int(raw_w.get("messages") or 0),
                    "tokens": toks,
                    "models": models,
                }

            gap_acct = gap.get("account")
            gap_info = {
                "connected": bool(gap.get("connected", False)),
                "plan": str(gap.get("plan") or "Google AI Ultra"),
                "account": str(gap_acct).strip() if isinstance(gap_acct, str) and gap_acct.strip() else None,
                "window_days": int(gap.get("window_days") or 30),
                "seven_day": _norm_plan_window(gap.get("seven_day"), 7),
                "monthly": _norm_plan_window(gap.get("monthly"), 30),
            }

        has_oc_data = bool(
            (ds_info and not ds_info.get("error"))
            or (zen_info and zen_info.get("status") == "ok")
            or (gap_info and gap_info.get("connected"))
        )
        oc_entry = {
            "id": "opencode",
            "harness": "opencode",
            "label": "OpenCode / DeepSeek",
            "email": None,
            "signed_in": not bool(oc_err) and (has_oc_data or not (ds_info and ds_info.get("error"))),
            "status": None,
            "error": oc_err,
            "five_hour": None,
            "weekly": None,
            "deepseek": ds_info,
            "zen": zen_info,
        }
        if gap_info is not None:
            oc_entry["google_ai_plan"] = gap_info
        accounts.append(oc_entry)

    kiro_accounts = raw.get("kiro_accounts")
    if isinstance(kiro_accounts, list) and kiro_accounts:
        for acc in kiro_accounts:
            if not isinstance(acc, dict):
                continue
            inst_id = str(acc.get("instance_id") or "kiro")
            label = str(acc.get("display_name") or inst_id)
            email = acc.get("account")
            if isinstance(email, str) and email.strip():
                emails[inst_id] = email.strip()
            entry = {
                "id": inst_id,
                "harness": "kiro",
                "label": label,
                "email": email,
                "signed_in": bool(acc.get("signed_in", True)),
                "status": acc.get("status"),
                "error": acc.get("error"),
                "five_hour": None,
                "weekly": None,
                "monthly": _normalize_usage_window(acc.get("monthly")),
            }
            if isinstance(acc.get("credits"), dict):
                entry["kiro"] = dict(acc["credits"])
            accounts.append(entry)
    else:
        kiro = raw.get("kiro")
        if isinstance(kiro, dict):
            inst_id = str(kiro.get("instance_id") or "kiro")
            label = str(kiro.get("display_name") or "Kiro")
            email = kiro.get("account")
            if isinstance(email, str) and email.strip():
                emails[inst_id] = email.strip()
            entry = {
                "id": inst_id,
                "harness": "kiro",
                "label": label,
                "email": email,
                "signed_in": bool(kiro.get("signed_in", not bool(kiro.get("error")))),
                "status": kiro.get("status"),
                "error": kiro.get("error"),
                "five_hour": None,
                "weekly": None,
                "monthly": _normalize_usage_window(kiro.get("monthly")),
            }
            if isinstance(kiro.get("credits"), dict):
                entry["kiro"] = dict(kiro["credits"])
            accounts.append(entry)

    codex_accounts = raw.get("codex_accounts")
    if isinstance(codex_accounts, list) and codex_accounts:
        for acc in codex_accounts:
            if not isinstance(acc, dict):
                continue
            inst_id = str(acc.get("instance_id") or "codex")
            label = str(acc.get("display_name") or inst_id)
            email = acc.get("account")
            if isinstance(email, str) and email.strip():
                emails[inst_id] = email.strip()
            entry = {
                "id": inst_id,
                "harness": "codex",
                "label": label,
                "email": email,
                "signed_in": bool(acc.get("signed_in", True)),
                "status": acc.get("status"),
                "error": acc.get("error"),
                "five_hour": _normalize_usage_window(acc.get("five_hour")),
                "weekly": _normalize_usage_window(acc.get("weekly")),
            }
            plan = acc.get("plan")
            credits_obj = acc.get("credits") if isinstance(acc.get("credits"), dict) else None
            if plan or credits_obj:
                codex_meta = {}
                if isinstance(plan, str) and plan.strip():
                    codex_meta["plan"] = plan.strip()
                if credits_obj is not None:
                    codex_meta["has_credits"] = bool(credits_obj.get("has_credits", False))
                    codex_meta["unlimited"] = bool(credits_obj.get("unlimited", False))
                    if credits_obj.get("balance") is not None:
                        codex_meta["balance"] = credits_obj["balance"]
                if codex_meta:
                    entry["codex"] = codex_meta
            accounts.append(entry)
    else:
        codex = raw.get("codex")
        if isinstance(codex, dict):
            inst_id = str(codex.get("instance_id") or "codex")
            label = str(codex.get("display_name") or "Codex")
            email = codex.get("account")
            if isinstance(email, str) and email.strip():
                emails[inst_id] = email.strip()
            entry = {
                "id": inst_id,
                "harness": "codex",
                "label": label,
                "email": email,
                "signed_in": bool(codex.get("signed_in", not bool(codex.get("error")))),
                "status": codex.get("status"),
                "error": codex.get("error"),
                "five_hour": _normalize_usage_window(codex.get("five_hour")),
                "weekly": _normalize_usage_window(codex.get("weekly")),
            }
            plan = codex.get("plan")
            credits_obj = codex.get("credits") if isinstance(codex.get("credits"), dict) else None
            if plan or credits_obj:
                codex_meta = {}
                if isinstance(plan, str) and plan.strip():
                    codex_meta["plan"] = plan.strip()
                if credits_obj is not None:
                    codex_meta["has_credits"] = bool(credits_obj.get("has_credits", False))
                    codex_meta["unlimited"] = bool(credits_obj.get("unlimited", False))
                    if credits_obj.get("balance") is not None:
                        codex_meta["balance"] = credits_obj["balance"]
                if codex_meta:
                    entry["codex"] = codex_meta
            accounts.append(entry)

    return accounts, emails


class AgentUsageManager:
    """Query usage directly via `server/usage.py` (in-process, no subprocess fork) with disk cache & SWR."""

    def __init__(self, script=None, run_fn=None, collect_fn=None, clock=time.monotonic, ttl=AGENT_USAGE_CACHE_TTL,
                 claude_config_path=None, claude_creds_path=None, cache_path=None, on_update=None,
                 refresh_wait_budget=AGENT_USAGE_REFRESH_WAIT_BUDGET):
        self.script = script
        self.run_fn = run_fn
        self.collect_fn = collect_fn
        self.clock = clock
        self.ttl = ttl
        self.claude_config_path = claude_config_path
        self.claude_creds_path = claude_creds_path
        self.cache_path = cache_path
        self.on_update = on_update
        self.refresh_wait_budget = float(refresh_wait_budget)
        self.lock = threading.Lock()
        self._fetch_lock = threading.Lock()
        self._cached = None
        self._cached_at = None
        self._refreshing = False
        self._refresh_done = None
        self._refresh_box = None
        self.emails = {}
        self._load_disk_cache()

    def _cache_file(self):
        p = self.cache_path if self.cache_path is not None else AGENT_USAGE_CACHE_FILE
        return os.path.expanduser(p) if p else ""

    def _load_disk_cache(self):
        path = self._cache_file()
        if not path:
            return
        data = _read_json_file(path, default={})
        if not isinstance(data, dict) or not isinstance(data.get("accounts"), list):
            return
        ts = int(data.get("ts") or 0)
        accounts = data["accounts"]
        emails = {}
        raw_emails = data.get("emails")
        if isinstance(raw_emails, dict):
            for k, v in raw_emails.items():
                if isinstance(k, str) and isinstance(v, str) and v.strip():
                    emails[k] = v.strip()
        for acc in accounts:
            if isinstance(acc, dict) and acc.get("harness") in ("gemini", "kiro", "codex"):
                em = acc.get("email")
                aid = acc.get("id")
                if isinstance(aid, str) and isinstance(em, str) and em.strip():
                    emails.setdefault(aid, em.strip())
        with self.lock:
            self._cached = {
                "ts": ts,
                "accounts": accounts,
            }
            # Loaded from disk -> treat as stale so first request returns instantly & refreshes in bg.
            self._cached_at = None
            self.emails.update(emails)

    def _save_disk_cache(self, payload, emails):
        path = self._cache_file()
        if not path:
            return
        try:
            _write_json_atomic(
                path,
                {
                    "ts": payload["ts"],
                    "accounts": payload["accounts"],
                    "emails": dict(emails),
                },
                mode=0o600,
            )
        except OSError:
            pass

    def _script_path(self):
        p = self.script if self.script is not None else AI_USAGE_BIN
        return os.path.abspath(os.path.expanduser(p))

    def _is_available(self, path):
        return os.path.isfile(path) and os.access(path, os.X_OK)

    def _run(self, argv, timeout=45):
        fn = self.run_fn or subprocess.run
        return fn(argv, stdin=subprocess.DEVNULL, capture_output=True, text=True, timeout=timeout)

    def _fetch_and_store(self, timeout=45):
        with self._fetch_lock:
            if self.run_fn is not None or self.script is not None:
                path = self._script_path()
                if not self._is_available(path):
                    return 503, {"error": "ai-usage is not installed"}
                try:
                    r = self._run([path, "--json"], timeout=timeout)
                except Exception as e:
                    return 502, {"error": clip(f"ai-usage failed: {e}", 240)}
                stdout = (r.stdout or "").strip()
                if not stdout:
                    detail = (r.stderr or f"exit {r.returncode}").strip()
                    return 502, {"error": clip(f"ai-usage failed: {detail}", 240)}
                try:
                    raw = json.loads(stdout)
                except ValueError as e:
                    return 502, {"error": clip(f"bad ai-usage JSON: {e}", 240)}
            else:
                collector = self.collect_fn or usage_mod.collect_all_usage
                try:
                    kwargs = {"timeout": min(float(timeout), 20.0)}
                    if self.claude_config_path is not None:
                        kwargs["claude_config"] = usage_mod.Path(os.path.expanduser(self.claude_config_path))
                    if self.claude_creds_path is not None:
                        kwargs["claude_creds"] = usage_mod.Path(os.path.expanduser(self.claude_creds_path))
                    raw = collector(**kwargs)
                except Exception as e:
                    return 502, {"error": clip(f"usage collection failed: {e}", 240)}
            if not isinstance(raw, dict):
                return 502, {"error": "ai-usage JSON must be an object"}

            accounts, emails = _normalize_usage_report(raw, self.claude_config_path, self.claude_creds_path)
            with self.lock:
                prev_cached = self._cached
            prev_claude = None
            if isinstance(prev_cached, dict) and isinstance(prev_cached.get("accounts"), list):
                prev_claude = next(
                    (a for a in prev_cached["accounts"]
                     if isinstance(a, dict) and (a.get("id") == "claude" or a.get("harness") == "claude")),
                    None,
                )
            now_dt = datetime.datetime.now(datetime.timezone.utc)
            for acc in accounts:
                if not isinstance(acc, dict) or (acc.get("id") != "claude" and acc.get("harness") != "claude"):
                    continue
                if acc.get("five_hour") is None and acc.get("weekly") is None and _is_rate_limit_error(acc):
                    if prev_claude is not None and prev_claude.get("signed_in"):
                        acc["signed_in"] = True
                    if prev_claude is not None:
                        prev_fh = (
                            prev_claude.get("five_hour")
                            if _window_is_unexpired(prev_claude.get("five_hour"), now_dt)
                            else None
                        )
                        prev_wk = (
                            prev_claude.get("weekly")
                            if _window_is_unexpired(prev_claude.get("weekly"), now_dt)
                            else None
                        )
                        if prev_fh is not None or prev_wk is not None:
                            acc["five_hour"] = prev_fh
                            acc["weekly"] = prev_wk
                            acc["stale"] = True
                            acc["rate_limited"] = True
                            if not acc.get("status"):
                                acc["status"] = acc.get("error") or "Rate limited"
                            acc["error"] = None
            payload = {
                "ts": int(time.time()),
                "cached": False,
                "stale": False,
                "accounts": accounts,
            }
            with self.lock:
                self._cached = {
                    "ts": payload["ts"],
                    "accounts": accounts,
                }
                self._cached_at = self.clock()
                self.emails.update(emails)
                emails_snapshot = dict(self.emails)
            self._save_disk_cache(self._cached, emails_snapshot)
            cb = self.on_update
            if cb is not None:
                try:
                    cb(accounts)
                except Exception as e:
                    print(f"usage-alerts callback error: {type(e).__name__}: {e}", file=sys.stderr, flush=True)
            EVENT_BUS.publish("usage", "usage", {**payload, "refreshing": False})
            return 200, payload

    def _ensure_bg_refresh(self, timeout=25):
        """Start a background usage refresh or coalesce onto an already in-flight refresh."""
        with self.lock:
            if self._refreshing and self._refresh_done is not None and self._refresh_box is not None:
                return self._refresh_done, self._refresh_box
            done = threading.Event()
            box = {"result": None}
            self._refreshing = True
            self._refresh_done = done
            self._refresh_box = box

        def _worker():
            res = None
            try:
                res = self._fetch_and_store(timeout=timeout)
            except Exception as e:
                res = (502, {"error": clip(f"usage refresh failed: {e}", 240)})
            finally:
                box["result"] = res
                with self.lock:
                    if self._refresh_done is done:
                        self._refreshing = False
                        self._refresh_done = None
                        self._refresh_box = None
                done.set()

        t = threading.Thread(target=_worker, name="agent-usage-refresh", daemon=True)
        t.start()
        return done, box

    def _start_bg_refresh(self, timeout=25):
        self._ensure_bg_refresh(timeout=timeout)

    def get(self, force_refresh=False, timeout=25, wait_budget=None):
        if not force_refresh:
            now = self.clock()
            with self.lock:
                cached = self._cached
                cached_at = self._cached_at
                refreshing = self._refreshing
            if cached is not None:
                if refreshing:
                    return 200, {**cached, "cached": True, "stale": True, "refreshing": True}
                is_fresh = cached_at is not None and (now - cached_at) < self.ttl
                if is_fresh:
                    return 200, {**cached, "cached": True, "stale": False}
                self._ensure_bg_refresh(timeout=timeout)
                return 200, {**cached, "cached": True, "stale": True, "refreshing": True}

        done, box = self._ensure_bg_refresh(timeout=timeout)
        with self.lock:
            has_cache = self._cached is not None

        if has_cache:
            budget = self.refresh_wait_budget if wait_budget is None else max(0.0, float(wait_budget))
            if budget > 0.0 and done.wait(timeout=budget) and box["result"] is not None:
                return box["result"]
            with self.lock:
                cached = self._cached
                still_refreshing = self._refreshing
            if not still_refreshing and box["result"] is not None:
                return box["result"]
            if cached is not None:
                return 200, {**cached, "cached": True, "stale": True, "refreshing": True}

        if done.wait(timeout=max(1.0, float(timeout) + 2.0)) and box["result"] is not None:
            return box["result"]
        with self.lock:
            cached = self._cached
        if cached is not None:
            return 200, {**cached, "cached": True, "stale": True, "refreshing": True}
        return 504, {"error": "usage refresh timed out"}


USAGE_ALERTS_CONFIG_FILE = os.environ.get(
    "PCAPI_USAGE_ALERTS_CONFIG", os.path.join(DATA_DIR, "usage-alerts.json")
)
USAGE_ALERTS_STATE_FILE = os.environ.get(
    "PCAPI_USAGE_ALERTS_STATE", os.path.join(DATA_DIR, "usage-alerts-state.json")
)
DEFAULT_USAGE_ALERTS = {"enabled": True, "five_hour_pct": 20, "weekly_pct": 10}


class AgentSettingsManager:
    """Persist and validate Claude (~/.config/claude-agent/settings.json), Gemini
    (~/.config/gemini-agent/settings.json), Kiro (~/.config/kiro-agent/settings.json),
    Codex (~/.config/codex-agent/settings.json), and usage alert thresholds."""

    def __init__(self, claude_path=None, gemini_path=None, gemini_fresh_flag=None,
                 t3_settings_path=None, t3_providers_dir=None, claude_config_path=None,
                 usage_mgr=None, usage_alerts_path=None,
                 claude_thread_file=None, gemini_thread_file=None, t3_client=None,
                 kiro_path=None, t3_kiro_providers_dir=None, kiro_thread_file=None,
                 codex_path=None, t3_codex_providers_dir=None, t3_caches_dir=None,
                 default_codex_home=None, codex_thread_file=None):
        self.claude_path = claude_path
        self.gemini_path = gemini_path
        self.kiro_path = kiro_path
        self.codex_path = codex_path
        self.gemini_fresh_flag = gemini_fresh_flag
        self.t3_settings_path = t3_settings_path
        self.t3_providers_dir = t3_providers_dir
        self.t3_kiro_providers_dir = t3_kiro_providers_dir
        self.t3_codex_providers_dir = t3_codex_providers_dir
        self.t3_caches_dir = t3_caches_dir
        self.default_codex_home = default_codex_home
        self.claude_config_path = claude_config_path
        self.usage_mgr = usage_mgr
        self.usage_alerts_path = usage_alerts_path
        self.claude_thread_file = claude_thread_file
        self.gemini_thread_file = gemini_thread_file
        self.kiro_thread_file = kiro_thread_file
        self.codex_thread_file = codex_thread_file
        self.t3_client = t3_client
        self.lock = threading.Lock()

    def _claude_thread_file(self):
        if self.claude_thread_file is not None:
            return os.path.expanduser(self.claude_thread_file)
        return None

    def _gemini_thread_file(self):
        if self.gemini_thread_file is not None:
            return os.path.expanduser(self.gemini_thread_file)
        return None

    def _kiro_thread_file(self):
        if self.kiro_thread_file is not None:
            return os.path.expanduser(self.kiro_thread_file)
        return None

    def _codex_thread_file(self):
        if self.codex_thread_file is not None:
            return os.path.expanduser(self.codex_thread_file)
        return None

    def _configure_t3_thread(self, engine):
        """Best-effort: apply updated model/effort settings to an active T3 Code thread.

        Returns None on success, False if there is no thread to configure, else the error text.
        A failure is retried by the chat adapter before the next send on that thread.
        """
        if engine == "claude":
            tf = self._claude_thread_file()
            is_default_path = self.claude_path is None
        elif engine == "kiro":
            tf = self._kiro_thread_file()
            is_default_path = self.kiro_path is None
        elif engine == "codex":
            tf = self._codex_thread_file()
            is_default_path = self.codex_path is None
        else:
            tf = self._gemini_thread_file()
            is_default_path = self.gemini_path is None
        thread_id = None
        if tf:
            state = _read_json_file(tf)
            raw_tid = state.get("thread_id")
            if isinstance(raw_tid, str) and raw_tid.strip():
                thread_id = raw_tid.strip()
        elif is_default_path:
            thread_id = chat_mod.read_active_thread_id(engine)
        if not thread_id:
            return False
        if engine == "claude":
            model_sel = chat_mod.build_claude_model_selection(self._claude_file())
        elif engine == "kiro":
            model_sel = chat_mod.build_kiro_model_selection(self._kiro_file())
        elif engine == "codex":
            model_sel = chat_mod.build_codex_model_selection(self._codex_file())
        else:
            model_sel = chat_mod.build_gemini_model_selection(self._gemini_file())
        try:
            client = self.t3_client or t3client_mod.get_shared_client()
            client.call_tool(
                "t3_thread_configure",
                {"threadId": thread_id, "modelSelection": model_sel},
            )
        except Exception as e:
            print(
                f"agent settings: t3_thread_configure failed ({engine}, {thread_id}): {type(e).__name__}: {e}",
                file=sys.stderr,
                flush=True,
            )
            return clip(str(e) or type(e).__name__, 240)
        try:
            chat_mod.record_configured_selection(engine, thread_id, model_sel, thread_file=tf)
        except OSError as e:
            print(f"agent settings: thread state write failed ({engine}): {e}", file=sys.stderr, flush=True)
        return None

    def _claude_file(self):
        return os.path.expanduser(self.claude_path if self.claude_path is not None else CLAUDE_AGENT_SETTINGS)

    def _gemini_file(self):
        return os.path.expanduser(self.gemini_path if self.gemini_path is not None else GEMINI_AGENT_SETTINGS)

    def _kiro_file(self):
        return os.path.expanduser(self.kiro_path if self.kiro_path is not None else KIRO_AGENT_SETTINGS)

    def _codex_file(self):
        return os.path.expanduser(self.codex_path if self.codex_path is not None else CODEX_AGENT_SETTINGS)

    def _fresh_flag(self):
        return os.path.expanduser(self.gemini_fresh_flag if self.gemini_fresh_flag is not None else GEMINI_FRESH_FLAG)

    def _usage_alerts_file(self):
        p = self.usage_alerts_path if self.usage_alerts_path is not None else USAGE_ALERTS_CONFIG_FILE
        return os.path.expanduser(p)

    def get_usage_alerts(self):
        with self.lock:
            raw = _read_json_file(self._usage_alerts_file())
        enabled = raw.get("enabled") if isinstance(raw.get("enabled"), bool) else DEFAULT_USAGE_ALERTS["enabled"]
        fh = raw.get("five_hour_pct")
        fh = int(fh) if isinstance(fh, (int, float)) and not isinstance(fh, bool) and 1 <= fh <= 95 else DEFAULT_USAGE_ALERTS["five_hour_pct"]
        wk = raw.get("weekly_pct")
        wk = int(wk) if isinstance(wk, (int, float)) and not isinstance(wk, bool) and 1 <= wk <= 95 else DEFAULT_USAGE_ALERTS["weekly_pct"]
        return {"enabled": enabled, "five_hour_pct": fh, "weekly_pct": wk}

    def get(self):
        with self.lock:
            c_raw = _read_json_file(self._claude_file())
            g_raw = _read_json_file(self._gemini_file())
            k_raw = _read_json_file(self._kiro_file())
            x_raw = _read_json_file(self._codex_file())

        email_map = dict(self.usage_mgr.emails) if self.usage_mgr is not None else {}
        instances = _list_t3_antigravity_instances(self.t3_settings_path, self.t3_providers_dir, email_map)
        default_inst = next((i["id"] for i in instances if i["signed_in"]), instances[0]["id"] if instances else "antigravity")

        kiro_instances = _list_t3_kiro_instances(self.t3_settings_path, self.t3_kiro_providers_dir, email_map)
        default_kiro_inst = next(
            (i["id"] for i in kiro_instances if i["signed_in"]),
            kiro_instances[0]["id"] if kiro_instances else "kiro",
        )

        codex_instances = _list_t3_codex_instances(
            self.t3_settings_path,
            self.t3_codex_providers_dir,
            self.t3_caches_dir,
            self.default_codex_home,
            email_map,
        )
        default_codex_inst = next(
            (i["id"] for i in codex_instances if i["signed_in"]),
            codex_instances[0]["id"] if codex_instances else "codex",
        )

        c_model = c_raw.get("model") if c_raw.get("model") in CLAUDE_MODEL_IDS else "claude-opus-5-5"
        c_effort = c_raw.get("effort") if c_raw.get("effort") in CLAUDE_EFFORTS else "high"

        g_inst = g_raw.get("instance_id") if isinstance(g_raw.get("instance_id"), str) and g_raw.get("instance_id").strip() else default_inst
        g_model = g_raw.get("model") if isinstance(g_raw.get("model"), str) and g_raw.get("model").strip() else "gemini-4-neon"
        g_thought = g_raw.get("thought_level") if g_raw.get("thought_level") in GEMINI_EFFORTS else "medium"
        g_auto = bool(g_raw.get("auto_rotate", False))

        k_inst = k_raw.get("instance_id") if isinstance(k_raw.get("instance_id"), str) and k_raw.get("instance_id").strip() else default_kiro_inst
        k_model = k_raw.get("model") if isinstance(k_raw.get("model"), str) and k_raw.get("model").strip() else "default"
        k_effort = k_raw.get("reasoning_effort") if k_raw.get("reasoning_effort") in KIRO_EFFORTS else "medium"
        k_mode = k_raw.get("mode") if k_raw.get("mode") in KIRO_MODES else "vibe"

        x_inst = x_raw.get("instance_id") if isinstance(x_raw.get("instance_id"), str) and x_raw.get("instance_id").strip() else default_codex_inst
        codex_models = _resolve_codex_models(x_inst, self.t3_caches_dir)
        default_codex_model = next(
            (m["id"] for m in codex_models if m.get("is_default")),
            codex_models[0]["id"] if codex_models else "gpt-6.3-astra",
        )
        x_model = x_raw.get("model") if isinstance(x_raw.get("model"), str) and x_raw.get("model").strip() else default_codex_model
        x_effort = x_raw.get("reasoning_effort") if x_raw.get("reasoning_effort") in CODEX_EFFORTS else "medium"
        x_tier = x_raw.get("service_tier") if x_raw.get("service_tier") in CODEX_SERVICE_TIERS else None
        if x_tier is None:
            x_fast = bool(x_raw.get("fast_mode", False))
            x_tier = "priority" if x_fast else "default"
        else:
            x_fast = bool(x_raw.get("fast_mode", x_tier in ("priority", "fast")))
        codex_efforts = []
        for m in codex_models:
            for ef in m.get("efforts") or ():
                if ef not in codex_efforts:
                    codex_efforts.append(ef)
        if not codex_efforts:
            codex_efforts = list(_CODEX_DEFAULT_EFFORTS)

        return {
            "claude": {
                "account": _read_claude_email(self.claude_config_path),
                "model": c_model,
                "effort": c_effort,
                "models": [dict(m) for m in CLAUDE_MODELS],
                "efforts": list(CLAUDE_EFFORTS),
            },
            "gemini": {
                "instance_id": g_inst,
                "model": g_model,
                "thought_level": g_thought,
                "auto_rotate": g_auto,
                "instances": instances,
                "models": [dict(m) for m in GEMINI_MODELS],
                "efforts": list(GEMINI_EFFORTS),
            },
            "kiro": {
                "instance_id": k_inst,
                "model": k_model,
                "reasoning_effort": k_effort,
                "mode": k_mode,
                "instances": kiro_instances,
                "models": [
                    {"id": m["id"], "label": m["label"], "efforts": list(m["efforts"])}
                    for m in KIRO_MODELS
                ],
                "efforts": list(KIRO_EFFORTS),
                "modes": list(KIRO_MODES),
            },
            "codex": {
                "instance_id": x_inst,
                "model": x_model,
                "reasoning_effort": x_effort,
                "fast_mode": x_fast,
                "service_tier": x_tier,
                "instances": codex_instances,
                "models": [
                    {
                        "id": m["id"],
                        "label": m["label"],
                        "efforts": list(m.get("efforts") or ()),
                        **({"supports_fast_mode": True} if m.get("supports_fast_mode") else {}),
                    }
                    for m in codex_models
                ],
                "efforts": codex_efforts,
                "service_tiers": list(CODEX_SERVICE_TIERS),
            },
            "usage_alerts": self.get_usage_alerts(),
            "t3_captains_enabled": bool(getattr(CHAT, "captains", None) and CHAT.captains.enabled),
        }

    def update(self, body):
        if not isinstance(body, dict):
            return 400, {"error": "body must be a JSON object"}
        c_upd = body.get("claude")
        g_upd = body.get("gemini")
        k_upd = body.get("kiro")
        x_upd = body.get("codex")
        u_upd = body.get("usage_alerts")
        toggle = "t3_captains_enabled" in body
        if toggle and not isinstance(body["t3_captains_enabled"], bool):
            return 400, {"error": "t3_captains_enabled must be boolean"}
        if not toggle and all(x is None for x in (c_upd, g_upd, k_upd, x_upd, u_upd)):
            return 400, {"error": "provide 'claude', 'gemini', 'kiro', 'codex', 't3_captains_enabled' and/or 'usage_alerts' settings"}

        if c_upd is not None:
            if not isinstance(c_upd, dict):
                return 400, {"error": "claude must be an object"}
            if "model" in c_upd and c_upd["model"] not in CLAUDE_MODEL_IDS:
                return 400, {"error": f"invalid claude model: {c_upd['model']!r}"}
            if "effort" in c_upd and c_upd["effort"] not in CLAUDE_EFFORTS:
                return 400, {"error": f"invalid claude effort: {c_upd['effort']!r}"}

        if g_upd is not None:
            if not isinstance(g_upd, dict):
                return 400, {"error": "gemini must be an object"}
            if "instance_id" in g_upd:
                iid = g_upd["instance_id"]
                if not isinstance(iid, str) or not iid.strip():
                    return 400, {"error": "invalid gemini instance_id"}
                instances = _list_t3_antigravity_instances(self.t3_settings_path, self.t3_providers_dir)
                known_ids = {i["id"] for i in instances}
                if known_ids and iid not in known_ids:
                    return 400, {"error": f"unknown gemini instance_id: {iid!r}"}
            if "model" in g_upd:
                m = g_upd["model"]
                if not isinstance(m, str) or not m.strip() or len(m) > 100:
                    return 400, {"error": "invalid gemini model"}
            if "thought_level" in g_upd and g_upd["thought_level"] not in GEMINI_EFFORTS:
                return 400, {"error": f"invalid gemini thought_level: {g_upd['thought_level']!r}"}
            if "auto_rotate" in g_upd and not isinstance(g_upd["auto_rotate"], bool):
                return 400, {"error": "gemini auto_rotate must be boolean"}

        if k_upd is not None:
            if not isinstance(k_upd, dict):
                return 400, {"error": "kiro must be an object"}
            if "instance_id" in k_upd:
                iid = k_upd["instance_id"]
                if not isinstance(iid, str) or not iid.strip():
                    return 400, {"error": "invalid kiro instance_id"}
                k_instances = _list_t3_kiro_instances(self.t3_settings_path, self.t3_kiro_providers_dir)
                known_k_ids = {i["id"] for i in k_instances}
                if known_k_ids and iid not in known_k_ids:
                    return 400, {"error": f"unknown kiro instance_id: {iid!r}"}
            if "model" in k_upd:
                m = k_upd["model"]
                if not isinstance(m, str) or not m.strip() or len(m) > 100:
                    return 400, {"error": "invalid kiro model"}
            if "reasoning_effort" in k_upd and k_upd["reasoning_effort"] not in KIRO_EFFORTS:
                return 400, {"error": f"invalid kiro reasoning_effort: {k_upd['reasoning_effort']!r}"}
            if "mode" in k_upd and k_upd["mode"] not in KIRO_MODES:
                return 400, {"error": f"invalid kiro mode: {k_upd['mode']!r}"}

        if x_upd is not None:
            if not isinstance(x_upd, dict):
                return 400, {"error": "codex must be an object"}
            if "instance_id" in x_upd:
                iid = x_upd["instance_id"]
                if not isinstance(iid, str) or not iid.strip():
                    return 400, {"error": "invalid codex instance_id"}
                x_instances = _list_t3_codex_instances(
                    self.t3_settings_path,
                    self.t3_codex_providers_dir,
                    self.t3_caches_dir,
                    self.default_codex_home,
                )
                known_x_ids = {i["id"] for i in x_instances}
                if known_x_ids and iid not in known_x_ids:
                    return 400, {"error": f"unknown codex instance_id: {iid!r}"}
            if "model" in x_upd:
                m = x_upd["model"]
                if not isinstance(m, str) or not m.strip() or len(m) > 100:
                    return 400, {"error": "invalid codex model"}
            if "reasoning_effort" in x_upd and x_upd["reasoning_effort"] not in CODEX_EFFORTS:
                return 400, {"error": f"invalid codex reasoning_effort: {x_upd['reasoning_effort']!r}"}
            if "fast_mode" in x_upd and not isinstance(x_upd["fast_mode"], bool):
                return 400, {"error": "codex fast_mode must be boolean"}
            if "service_tier" in x_upd and x_upd["service_tier"] not in CODEX_SERVICE_TIERS:
                return 400, {"error": f"invalid codex service_tier: {x_upd['service_tier']!r}"}

        if u_upd is not None:
            if not isinstance(u_upd, dict):
                return 400, {"error": "usage_alerts must be an object"}
            if "enabled" in u_upd and not isinstance(u_upd["enabled"], bool):
                return 400, {"error": "usage_alerts.enabled must be boolean"}
            for field in ("five_hour_pct", "weekly_pct"):
                if field in u_upd:
                    v = u_upd[field]
                    if isinstance(v, bool) or not isinstance(v, (int, float)) or not (1 <= v <= 95):
                        return 400, {"error": f"usage_alerts.{field} must be between 1 and 95"}

        if toggle:
            try:
                _chat_manager().set_captains(body["t3_captains_enabled"])
            except chat_mod.CaptainError as exc:
                return 409, {"error": str(exc)}

        with self.lock:
            if c_upd is not None:
                c_path = self._claude_file()
                cur = _read_json_file(c_path)
                if "model" in c_upd:
                    cur["model"] = c_upd["model"]
                if "effort" in c_upd:
                    cur["effort"] = c_upd["effort"]
                _write_json_atomic(c_path, cur)

            if g_upd is not None:
                g_path = self._gemini_file()
                cur = _read_json_file(g_path)
                prev_inst = cur.get("instance_id")
                if "instance_id" in g_upd:
                    cur["instance_id"] = g_upd["instance_id"].strip()
                if "model" in g_upd:
                    cur["model"] = g_upd["model"].strip()
                if "thought_level" in g_upd:
                    cur["thought_level"] = g_upd["thought_level"]
                if "auto_rotate" in g_upd:
                    cur["auto_rotate"] = g_upd["auto_rotate"]
                _write_json_atomic(g_path, cur)
                if "instance_id" in g_upd and cur.get("instance_id") != prev_inst:
                    flag = self._fresh_flag()
                    try:
                        os.makedirs(os.path.dirname(os.path.abspath(flag)), exist_ok=True)
                        with open(flag, "a", encoding="utf-8"):
                            pass
                    except OSError:
                        pass

            if k_upd is not None:
                k_path = self._kiro_file()
                cur = _read_json_file(k_path)
                if "instance_id" in k_upd:
                    cur["instance_id"] = k_upd["instance_id"].strip()
                if "model" in k_upd:
                    cur["model"] = k_upd["model"].strip()
                if "reasoning_effort" in k_upd:
                    cur["reasoning_effort"] = k_upd["reasoning_effort"]
                if "mode" in k_upd:
                    cur["mode"] = k_upd["mode"]
                _write_json_atomic(k_path, cur)

            if x_upd is not None:
                x_path = self._codex_file()
                cur = _read_json_file(x_path)
                if "instance_id" in x_upd:
                    cur["instance_id"] = x_upd["instance_id"].strip()
                if "model" in x_upd:
                    cur["model"] = x_upd["model"].strip()
                if "reasoning_effort" in x_upd:
                    cur["reasoning_effort"] = x_upd["reasoning_effort"]
                if "service_tier" in x_upd:
                    cur["service_tier"] = x_upd["service_tier"]
                    if "fast_mode" not in x_upd:
                        cur["fast_mode"] = x_upd["service_tier"] in ("priority", "fast")
                if "fast_mode" in x_upd:
                    cur["fast_mode"] = x_upd["fast_mode"]
                    if "service_tier" not in x_upd:
                        cur["service_tier"] = "priority" if x_upd["fast_mode"] else "default"
                _write_json_atomic(x_path, cur)

            if u_upd is not None:
                u_path = self._usage_alerts_file()
                cur = _read_json_file(u_path)
                if "enabled" in u_upd:
                    cur["enabled"] = u_upd["enabled"]
                if "five_hour_pct" in u_upd:
                    cur["five_hour_pct"] = int(u_upd["five_hour_pct"])
                if "weekly_pct" in u_upd:
                    cur["weekly_pct"] = int(u_upd["weekly_pct"])
                _write_json_atomic(u_path, cur)

        results = {}
        if c_upd is not None and ("model" in c_upd or "effort" in c_upd):
            results["claude"] = self._configure_t3_thread("claude")
        if g_upd is not None and ("model" in g_upd or "thought_level" in g_upd or "instance_id" in g_upd):
            results["gemini"] = self._configure_t3_thread("gemini")
        if k_upd is not None and (
            "model" in k_upd or "reasoning_effort" in k_upd or "mode" in k_upd or "instance_id" in k_upd
        ):
            results["kiro"] = self._configure_t3_thread("kiro")
        if x_upd is not None and (
            "model" in x_upd
            or "reasoning_effort" in x_upd
            or "fast_mode" in x_upd
            or "service_tier" in x_upd
            or "instance_id" in x_upd
        ):
            results["codex"] = self._configure_t3_thread("codex")

        payload = self.get()
        attempted = {eng: err for eng, err in results.items() if err is not False}
        if attempted:
            errors = [f"{eng}: {err}" for eng, err in attempted.items() if err is not None]
            payload["t3_configure_ok"] = not errors
            payload["t3_configure_error"] = "; ".join(errors) or None
        return 200, payload


def agent_reset(script=None, run_fn=None, timeout=10):
    path = os.path.abspath(os.path.expanduser(script if script is not None else AGENT_RESET_BIN))
    if not (os.path.isfile(path) and os.access(path, os.X_OK)):
        return 503, {"error": "agent-reset is not installed"}
    fn = run_fn or subprocess.run
    try:
        r = fn([path], stdin=subprocess.DEVNULL, capture_output=True, text=True, timeout=timeout)
    except Exception as e:
        return 502, {"error": clip(f"agent reset failed: {e}", 240)}
    if r.returncode != 0:
        detail = (r.stderr or r.stdout or f"exit {r.returncode}").strip()
        return 502, {"error": clip(f"agent reset failed: {detail}", 240)}
    msg = (r.stdout or "Reset requested").strip()
    return 200, {"ok": True, "message": msg}


AGENT_USAGE = AgentUsageManager()
AGENT_SETTINGS = AgentSettingsManager(usage_mgr=AGENT_USAGE)
MCP_SERVERS = mcp_servers_mod.McpServers()


# ---------------------------------------------------------------- usage alerts (activity-triggered, no polling)

def _stat_tree_sig(paths):
    """Cheap local-only (max_mtime_ns, entry_count) across watched paths (zero network)."""
    max_mtime = 0
    count = 0
    for spec in paths:
        if isinstance(spec, tuple):
            pattern, depth = spec
        else:
            pattern, depth = spec, 1
        expanded = os.path.expanduser(pattern)
        roots = glob.glob(expanded) if any(c in expanded for c in "*?[") else [expanded]
        for root in roots:
            try:
                st = os.stat(root)
            except OSError:
                continue
            count += 1
            if st.st_mtime_ns > max_mtime:
                max_mtime = st.st_mtime_ns
            if depth <= 0 or not os.path.isdir(root):
                continue
            stack = [(root, depth)]
            while stack:
                d, rem = stack.pop()
                try:
                    with os.scandir(d) as it:
                        for entry in it:
                            try:
                                est = entry.stat(follow_symlinks=False)
                            except OSError:
                                continue
                            count += 1
                            if est.st_mtime_ns > max_mtime:
                                max_mtime = est.st_mtime_ns
                            if rem > 1 and entry.is_dir(follow_symlinks=False):
                                stack.append((entry.path, rem - 1))
                except OSError:
                    continue
    return (max_mtime, count)


def _default_activity_paths():
    return [
        (os.path.join(HOME, ".t3", "userdata", "providers", "antigravity", "*", "antigravity-acp", "log"), 1),
        (os.path.join(HOME, ".t3", "userdata", "providers", "kiro", "*", "kiro-cli", "data.sqlite3"), 0),
        (os.path.join(HOME, ".t3", "userdata", "providers", "kiro", "*", "kiro-cli", "data.sqlite3-wal"), 0),
        (os.path.join(HOME, ".codex", "state_5.sqlite"), 0),
        (os.path.join(HOME, ".codex", "state_5.sqlite-wal"), 0),
        (os.path.join(HOME, ".codex", "log"), 1),
        (os.path.join(HOME, ".t3", "caches", "codex*.json"), 0),
        (os.path.join(HOME, ".claude", "projects"), 2),
        (os.path.join(HOME, ".local", "state", "gemini-agent"), 1),
        (os.path.join(HOME, ".local", "share", "opencode", "opencode.db"), 0),
        (os.path.join(HOME, ".local", "share", "opencode", "opencode.db-wal"), 0),
        (os.path.join(HOME, ".local", "share", "opencode", "log"), 1),
    ]


class UsageAlertWatcher:
    """Watches local agent activity mtimes and runs ai-usage at most once per min_interval (30 min)
    when activity is seen. When nothing is running there are zero network calls."""

    # A reset time must move forward by more than this to count as a new window.
    RESET_ADVANCE_S = 600.0
    # Remaining quota must climb this far above the threshold before an alert re-arms.
    REARM_MARGIN_PCT = 5

    def __init__(self, notify, usage_mgr, settings_mgr, state_file=None, watch_paths=None,
                 min_interval=1800.0, poll_interval=60.0, clock=time.monotonic):
        self.notify = notify
        self.usage_mgr = usage_mgr
        self.settings_mgr = settings_mgr
        self.state_file = state_file
        self.watch_paths = watch_paths
        self.min_interval = min_interval
        self.poll_interval = poll_interval
        self.clock = clock
        self.lock = threading.Lock()
        self.stop = threading.Event()
        self._last_sig = None
        self._pending = False
        self._last_refresh = None
        self._dedupe = self._load_state()

    def _state_path(self):
        p = self.state_file if self.state_file is not None else USAGE_ALERTS_STATE_FILE
        return os.path.expanduser(p) if p else ""

    def _load_state(self):
        p = self._state_path()
        if not p:
            return {}
        raw = _read_json_file(p, default={})
        return {str(k): str(v) for k, v in raw.items() if isinstance(k, str) and isinstance(v, str)}

    def _save_state(self, state):
        p = self._state_path()
        if not p:
            return
        try:
            _write_json_atomic(p, state, mode=0o600)
        except OSError:
            pass

    @classmethod
    def _same_window(cls, stored, token):
        """True when `token` belongs to the reset window already alerted on as `stored`.

        Providers recompute reset times per request (Codex `reset_at` flips by a second between
        calls) and fallback sources format them differently, so compare instants, not strings.
        An unknown reset time never counts as a new window; recovery re-arms those.
        """
        if stored is None:
            return False
        old, new = _parse_iso_utc(stored), _parse_iso_utc(token)
        if old is None or new is None:
            return True
        return (new - old).total_seconds() <= cls.RESET_ADVANCE_S

    @classmethod
    def _supersedes(cls, stored, token):
        """True when `token` should replace `stored`: new window, or first known reset time."""
        if not cls._same_window(stored, token):
            return True
        return _parse_iso_utc(stored) is None and _parse_iso_utc(token) is not None

    def activity_signature(self):
        paths = self.watch_paths if self.watch_paths is not None else _default_activity_paths()
        return _stat_tree_sig(paths)

    def _send(self, title, body):
        fn = getattr(self.notify, "send_async", None) or getattr(self.notify, "send", None)
        if fn:
            fn("usage_limits", title, body)

    def evaluate(self, accounts):
        """Evaluate normalized usage accounts against configured thresholds and send deduped alerts.
        Returns list of (account_id, alert_kind, title, body) sent."""
        if not isinstance(accounts, list):
            return []
        cfg = self.settings_mgr.get_usage_alerts() if self.settings_mgr is not None else dict(DEFAULT_USAGE_ALERTS)
        if not cfg.get("enabled", True):
            return []
        five_pct = cfg.get("five_hour_pct", DEFAULT_USAGE_ALERTS["five_hour_pct"])
        week_pct = cfg.get("weekly_pct", DEFAULT_USAGE_ALERTS["weekly_pct"])

        to_send = []
        changed = False
        with self.lock:
            dedupe = self._dedupe
            for acc in accounts:
                if not isinstance(acc, dict):
                    continue
                if not acc.get("signed_in") or acc.get("error") or acc.get("harness") == "opencode":
                    continue
                aid = str(acc.get("id") or "")
                if not aid:
                    continue
                name = str(acc.get("email") or acc.get("label") or aid)

                for win_key, low_pct, alerts in (
                    ("five_hour", five_pct, {
                        "zero": ("5h limit reached", "5-hour quota is at 0% remaining."),
                        "low": ("5h quota low", "{pct}% remaining on 5-hour limit."),
                    }),
                    ("weekly", week_pct, {
                        "low": ("weekly quota low", "{pct}% remaining on weekly limit."),
                    }),
                    ("monthly", week_pct, {
                        "zero": ("monthly credits exhausted", "Monthly credit limit is at 0% remaining."),
                        "low": ("monthly credits low", "{pct}% remaining on monthly credit limit."),
                    }),
                ):
                    win = acc.get(win_key)
                    if not isinstance(win, dict):
                        continue
                    rem = win.get("remaining_pct")
                    if not isinstance(rem, (int, float)) or isinstance(rem, bool):
                        continue
                    token = str(win.get("resets_at") or "window")
                    prefix = f"{aid}:{win_key}_"
                    if rem <= low_pct:
                        kind = "zero" if rem <= 0 and "zero" in alerts else "low"
                        fire = not self._same_window(dedupe.get(prefix + kind), token)
                        # A "limit reached" alert also covers the milder "low" one for this window.
                        for k in {kind, "low"}:
                            if self._supersedes(dedupe.get(prefix + k), token):
                                dedupe[prefix + k] = token
                                changed = True
                        if fire:
                            suffix, body = alerts[kind]
                            to_send.append((aid, f"{win_key}_{kind}", f"{name}: {suffix}", body.format(pct=round(rem))))
                    elif rem >= min(100, low_pct + self.REARM_MARGIN_PCT):
                        for k in alerts:
                            stored = dedupe.get(prefix + k)
                            # Same known window: a stale fallback reading can look like a recovery, so
                            # stay quiet until the reset time itself moves on.
                            if stored is None or (
                                _parse_iso_utc(stored) and _parse_iso_utc(token) and self._same_window(stored, token)
                            ):
                                continue
                            del dedupe[prefix + k]
                            changed = True

            if changed:
                self._save_state(dict(dedupe))

        for _, _, title, body in to_send:
            self._send(title, body)
        return to_send

    def check_activity(self):
        """Check local activity mtimes; trigger ai-usage refresh only if activity changed and
        at least min_interval has elapsed since the previous activity-triggered refresh."""
        sig = self.activity_signature()
        with self.lock:
            if self._last_sig is None:
                self._last_sig = sig
                return False
            if sig != self._last_sig:
                self._last_sig = sig
                self._pending = True
            if not self._pending:
                return False
            cfg = self.settings_mgr.get_usage_alerts() if self.settings_mgr is not None else dict(DEFAULT_USAGE_ALERTS)
            if not cfg.get("enabled", True):
                self._pending = False
                return False
            now = self.clock()
            if self._last_refresh is not None and (now - self._last_refresh) < self.min_interval:
                return False
            self._pending = False
            self._last_refresh = now

        if self.usage_mgr is not None:
            code, payload = self.usage_mgr.get(force_refresh=True)
            # If usage_mgr does not have our callback wired, evaluate directly.
            if code == 200 and getattr(self.usage_mgr, "on_update", None) is None:
                self.evaluate(payload.get("accounts") or [])
        return True

    def notify_activity(self):
        """Signal local agent activity directly (e.g. from chat.py turn completion) without directory polling."""
        with self.lock:
            self._pending = True
        watcher = getattr(self, "_inotify", None)
        if watcher is not None:
            watcher.wake()

    def _next_wait_seconds(self):
        """Return remaining rate-limit seconds when activity is pending, else None (0 idle wakeups!)."""
        with self.lock:
            if not self._pending:
                return None
            if self._last_refresh is None:
                return 0.5
            rem = self.min_interval - (self.clock() - self._last_refresh)
            return max(0.5, rem)

    def start(self):
        self._last_sig = self.activity_signature()
        self._inotify = event_bus_mod.InotifyWatcher()
        threading.Thread(target=self._loop, daemon=True, name="usage-alert-watcher").start()
        return self

    def stop_watcher(self):
        self.stop.set()
        watcher = getattr(self, "_inotify", None)
        if watcher is not None:
            watcher.close()

    def _loop(self):
        watcher = getattr(self, "_inotify", None)
        if watcher is None:
            watcher = event_bus_mod.InotifyWatcher()
            self._inotify = watcher
        try:
            while not self.stop.is_set():
                try:
                    paths = self.watch_paths if self.watch_paths is not None else _default_activity_paths()
                    if watcher.available:
                        watcher.sync_paths(event_bus_mod.expand_watch_directories(paths))
                    self.check_activity()
                except Exception as e:
                    print(f"usage-alert-watcher: {type(e).__name__}: {e}", file=sys.stderr, flush=True)
                if self.stop.is_set():
                    return
                if watcher.available:
                    wait_s = self._next_wait_seconds()
                    watcher.wait(timeout=wait_s)
                else:
                    self.stop.wait(self.poll_interval)
        finally:
            watcher.close()


# ---------------------------------------------------------------- T3 OAuth expiry alert watcher

T3_OAUTH_ALERT_STATE_FILE = os.environ.get(
    "PCAPI_T3_OAUTH_ALERT_STATE", os.path.join(DATA_DIR, "t3-oauth-alert-state.json")
)
T3_OAUTH_ALERT_TIERS_HOURS = (72, 24, 4, 0)


class T3OAuthExpiryWatcher:
    """Monitors `~/.claude/.credentials.json` (`mcpOAuth['t3|*'].expiresAt`) and alerts at 72h / 24h / 4h."""

    def __init__(
        self,
        notify,
        *,
        credentials_file=None,
        state_file=None,
        poll_interval=1800.0,
        clock=time.time,
    ):
        self.notify = notify
        self.credentials_file = credentials_file
        self.state_file = state_file
        self.poll_interval = float(poll_interval)
        self.clock = clock
        self.lock = threading.Lock()
        self.stop = threading.Event()
        self._state = self._load_state()

    def _creds_path(self):
        p = self.credentials_file if self.credentials_file is not None else t3client_mod.T3_CREDENTIALS_FILE
        return os.path.expanduser(p)

    def _state_path(self):
        p = self.state_file if self.state_file is not None else T3_OAUTH_ALERT_STATE_FILE
        return os.path.expanduser(p) if p else ""

    def _load_state(self):
        p = self._state_path()
        if not p:
            return {}
        raw = _read_json_file(p, default={})
        return dict(raw) if isinstance(raw, dict) else {}

    def _save_state(self, state):
        p = self._state_path()
        if not p:
            return
        try:
            _write_json_atomic(p, state, mode=0o600)
        except OSError:
            pass

    def _send(self, title, body):
        fn = getattr(self.notify, "send_async", None) or getattr(self.notify, "send", None)
        if fn:
            fn("system", title, body)

    def check_once(self):
        """Check T3 OAuth expiry once; returns list of `(tier_label, title, body)` alerts sent."""
        exp_ms = t3client_mod.read_t3_oauth_expiry_ms(self._creds_path())
        if exp_ms is None:
            return []
        now_s = float(self.clock())
        rem_s = (exp_ms / 1000.0) - now_s
        rem_h = rem_s / 3600.0
        exp_dt = datetime.datetime.fromtimestamp(exp_ms / 1000.0, tz=datetime.timezone.utc)
        exp_iso = exp_dt.strftime("%Y-%m-%d %H:%M UTC")

        # Determine the most urgent crossed threshold (0h = expired, 4h, 24h, 72h).
        crossed_tier = None
        for tier_h in sorted(T3_OAUTH_ALERT_TIERS_HOURS):
            if rem_h <= tier_h:
                crossed_tier = tier_h
                break
        if crossed_tier is None:
            return []

        token_key = str(exp_ms)
        tier_label = "expired" if crossed_tier == 0 else f"{crossed_tier}h"
        with self.lock:
            sent_for_token = self._state.get(token_key)
            if not isinstance(sent_for_token, list):
                # New token expiry -> prune stale keys and start fresh.
                self._state = {token_key: []}
                sent_for_token = self._state[token_key]
            if tier_label in sent_for_token:
                return []
            # Mark this tier and any less-urgent tiers as handled for this token.
            for t in T3_OAUTH_ALERT_TIERS_HOURS:
                if t >= crossed_tier:
                    lbl = "expired" if t == 0 else f"{t}h"
                    if lbl not in sent_for_token:
                        sent_for_token.append(lbl)
            self._save_state(dict(self._state))

        if crossed_tier == 0:
            title = "T3 MCP OAuth token expired"
            body = f"T3 Code MCP OAuth token expired at {exp_iso}. Re-authenticate T3 MCP to restore chat & glue."
        else:
            hrs_left = max(1, int(round(rem_h)))
            title = f"T3 MCP OAuth expires in ~{hrs_left}h"
            body = f"T3 Code MCP OAuth token expires at {exp_iso} ({tier_label} alert). Re-authenticate before expiry."
        self._send(title, body)
        return [(tier_label, title, body)]

    def next_alert_delay_seconds(self):
        """Compute exact seconds until the next un-alerted expiry tier, or None if none pending."""
        exp_ms = t3client_mod.read_t3_oauth_expiry_ms(self._creds_path())
        if exp_ms is None:
            return None
        now_s = float(self.clock())
        exp_s = exp_ms / 1000.0
        token_key = str(exp_ms)
        with self.lock:
            sent_for_token = self._state.get(token_key)
            sent = set(sent_for_token) if isinstance(sent_for_token, list) else set()
        next_delays = []
        for tier_h in sorted(T3_OAUTH_ALERT_TIERS_HOURS, reverse=True):
            lbl = "expired" if tier_h == 0 else f"{tier_h}h"
            if lbl in sent:
                continue
            fire_at = exp_s - (tier_h * 3600.0)
            delta = fire_at - now_s
            next_delays.append(max(0.5, delta))
        return min(next_delays) if next_delays else None

    def start(self):
        self._inotify = event_bus_mod.InotifyWatcher()
        threading.Thread(target=self._loop, daemon=True, name="t3-oauth-expiry-watcher").start()
        return self

    def stop_watcher(self):
        self.stop.set()
        watcher = getattr(self, "_inotify", None)
        if watcher is not None:
            watcher.close()

    def _loop(self):
        watcher = getattr(self, "_inotify", None)
        if watcher is None:
            watcher = event_bus_mod.InotifyWatcher()
            self._inotify = watcher
        try:
            while not self.stop.is_set():
                try:
                    creds = self._creds_path()
                    if watcher.available:
                        watcher.sync_paths([creds, os.path.dirname(creds)])
                    self.check_once()
                except Exception as e:
                    print(f"t3-oauth-expiry-watcher: {type(e).__name__}: {e}", file=sys.stderr, flush=True)
                if self.stop.is_set():
                    return
                if watcher.available:
                    wait_s = self.next_alert_delay_seconds()
                    watcher.wait(timeout=wait_s)
                else:
                    self.stop.wait(self.poll_interval)
        finally:
            watcher.close()


# ---------------------------------------------------------------- cat cam master switch (/pc/api/catcam)

CATCAM_UNITS = ("catcam", "cam-ptz", "camrec", "catdetect", "cam-music")
CATCAM_STATE_FILE = os.environ.get("PCAPI_CATCAM_STATE", os.path.join(DATA_DIR, "catcam-state.json"))


class CatCamManager:
    """Master switch for the cat cam systemd user stack: disable --now when off, enable --now when on."""

    def __init__(self, unit_dir=None, state_file=None, run_fn=None):
        self.unit_dir = unit_dir
        self.state_file = state_file
        self.run_fn = run_fn
        self.lock = threading.Lock()

    def _unit_dir(self):
        return os.path.expanduser(self.unit_dir if self.unit_dir is not None else UNIT_DIR)

    def _state_file(self):
        return os.path.expanduser(self.state_file if self.state_file is not None else CATCAM_STATE_FILE)

    def existing_units(self):
        udir = self._unit_dir()
        return [name for name in CATCAM_UNITS if os.path.exists(os.path.join(udir, f"{name}.service"))]

    def _run(self, argv, timeout=20):
        fn = self.run_fn or subprocess.run
        return fn(argv, stdin=subprocess.DEVNULL, capture_output=True, text=True, timeout=timeout)

    def _unit_states(self, units):
        if not units:
            return {}
        try:
            r = self._run(["systemctl", "--user", "is-active", *[f"{u}.service" for u in units]], timeout=10)
            lines = [ln.strip() for ln in (r.stdout or "").splitlines()]
        except Exception:
            lines = []
        out = {}
        for i, name in enumerate(units):
            out[name] = lines[i] if i < len(lines) and lines[i] else "unknown"
        return out

    def _load_enabled(self):
        raw = _read_json_file(self._state_file(), default={})
        if isinstance(raw.get("enabled"), bool):
            return raw["enabled"]
        return True

    def status(self):
        with self.lock:
            enabled = self._load_enabled()
        units = self.existing_units()
        return {"enabled": enabled, "units": self._unit_states(units)}

    def set_enabled(self, enabled):
        if not isinstance(enabled, bool):
            return 400, {"error": "enabled must be true or false"}
        with self.lock:
            units = self.existing_units()
            if units:
                action = "enable" if enabled else "disable"
                try:
                    r = self._run(["systemctl", "--user", action, "--now", *[f"{u}.service" for u in units]], timeout=25)
                except Exception as e:
                    return 502, {"error": clip(f"systemctl {action} failed: {e}", 240)}
                if r.returncode != 0:
                    detail = (r.stderr or r.stdout or f"exit {r.returncode}").strip()
                    return 502, {"error": clip(f"systemctl {action} failed: {detail}", 240)}
            _write_json_atomic(self._state_file(), {"enabled": enabled}, mode=0o600)
        return 200, self.status()


CATCAM = CatCamManager()


# ---------------------------------------------------------------- catdetect snapshots (/pc/api/catdetect/snaps*)

CATDETECT_SNAPS_DIR = os.environ.get(
    "PCAPI_CATDETECT_SNAPS_DIR",
    os.path.join(HOME, "remote-pc", "snaps", "detections"),
)
CATDETECT_SNAP_RE = re.compile(r"^([a-z0-9_-]+)-(\d{8})-(\d{6})\.jpg$")
CATDETECT_CAM_RE = re.compile(r"^[a-z0-9_-]+$")
CATDETECT_SNAPS_DEFAULT_LIMIT = 300
CATDETECT_SNAPS_MAX_LIMIT = 300


def _parse_catdetect_snap_ts_ms(date_s, time_s, fallback_mtime):
    try:
        dt = datetime.datetime.strptime(f"{date_s}{time_s}", "%Y%m%d%H%M%S")
        return int(dt.timestamp() * 1000)
    except (ValueError, OSError):
        return int(fallback_mtime * 1000)


def list_catdetect_snaps(cam=None, limit=CATDETECT_SNAPS_DEFAULT_LIMIT, snaps_dir=None):
    """Scan saved catdetect detection JPEGs and return newest-first metadata + per-cam counts."""
    cam_filter = (cam or "").strip()
    if cam_filter == "all":
        cam_filter = ""
    if cam_filter and not CATDETECT_CAM_RE.fullmatch(cam_filter):
        return 400, {"error": "invalid cam filter"}

    try:
        lim = int(limit) if limit is not None and str(limit).strip() != "" else CATDETECT_SNAPS_DEFAULT_LIMIT
    except (TypeError, ValueError):
        return 400, {"error": "invalid limit"}
    lim = max(1, min(lim, CATDETECT_SNAPS_MAX_LIMIT))

    base_dir = os.path.expanduser(snaps_dir if snaps_dir is not None else CATDETECT_SNAPS_DIR)
    counts = {"all": 0, "cat": 0, "cat2": 0, "cat3": 0}
    items = []
    if os.path.isdir(base_dir):
        try:
            with os.scandir(base_dir) as it:
                for entry in it:
                    m = CATDETECT_SNAP_RE.fullmatch(entry.name)
                    if not m:
                        continue
                    try:
                        if not entry.is_file():
                            continue
                        st = entry.stat()
                    except OSError:
                        continue
                    cam_key, date_s, time_s = m.group(1), m.group(2), m.group(3)
                    counts["all"] += 1
                    counts[cam_key] = counts.get(cam_key, 0) + 1
                    if cam_filter and cam_key != cam_filter:
                        continue
                    items.append({
                        "filename": entry.name,
                        "cam": cam_key,
                        "ts_ms": _parse_catdetect_snap_ts_ms(date_s, time_s, st.st_mtime),
                        "size_bytes": st.st_size,
                        "url": f"/pc/api/catdetect/snaps/{entry.name}",
                    })
        except OSError:
            pass

    items.sort(key=lambda s: (s["ts_ms"], s["filename"]), reverse=True)
    return 200, {
        "snaps": items[:lim],
        "total": len(items),
        "counts": counts,
    }


def read_catdetect_snap(raw_filename, snaps_dir=None):
    """Strictly validate a detection snapshot filename and return (code, bytes_or_error_dict)."""
    if not isinstance(raw_filename, str) or not raw_filename:
        return 400, {"error": "invalid snapshot filename"}
    decoded = urllib.parse.unquote(raw_filename)
    for cand in (raw_filename, decoded):
        if "/" in cand or "\\" in cand or ".." in cand or "\x00" in cand:
            return 400, {"error": "invalid snapshot filename"}
    if not CATDETECT_SNAP_RE.fullmatch(raw_filename) or decoded != raw_filename:
        return 400, {"error": "invalid snapshot filename"}

    base_dir = os.path.expanduser(snaps_dir if snaps_dir is not None else CATDETECT_SNAPS_DIR)
    base_real = os.path.realpath(base_dir)
    full_path = os.path.realpath(os.path.join(base_real, raw_filename))
    if not full_path.startswith(base_real + os.sep):
        return 400, {"error": "invalid snapshot filename"}
    if not os.path.isfile(full_path):
        return 404, {"error": "snapshot not found"}
    try:
        with open(full_path, "rb") as f:
            return 200, f.read()
    except OSError:
        return 404, {"error": "snapshot not found"}


# ---------------------------------------------------------------- Agentview master switch (/pc/api/agentview/*)

AGENTVIEW_STATE_FILE = os.environ.get(
    "PCAPI_AGENTVIEW_STATE",
    os.path.join(HOME, "tools", "agentview", "state", "capture.state"),
)
AGENTVIEW_RULES_FILE = os.environ.get(
    "PCAPI_AGENTVIEW_RULES",
    os.path.join(HOME, "tools", "agentview", "rules.json"),
)
AGENTVIEW_WEB_URL = os.environ.get(
    "PCAPI_AGENTVIEW_WEB_URL",
    "http://127.0.0.1:1991/agentview/api/state",
)
AGENTVIEW_WEB_UNIT = "agentview-web.service"
AGENTVIEW_SYSTEM_UNITS = (
    ("agentview-front", "agentview-front.service"),
    ("agentview-agentproxy", "agentview-agentproxy.service"),
    ("agentview-agentproxy-watch.timer", "agentview-agentproxy-watch.timer"),
)
AGENTVIEW_USER_UNITS = (
    ("agentview-mitm", "agentview-mitm.service"),
    ("agentview-web", "agentview-web.service"),
)


class AgentViewManager:
    """Master switch for the entire Agentview stack via capture.state + agentview-web.service sync."""

    def __init__(
        self,
        state_file=None,
        rules_file=None,
        web_url=None,
        run_fn=None,
        probe_fn=None,
        sleep_fn=None,
        monotonic_fn=None,
        start_timeout=6.0,
        stop_timeout=4.0,
        poll_interval=0.25,
    ):
        self.state_file = state_file
        self.rules_file = rules_file
        self.web_url = web_url
        self.run_fn = run_fn
        self.probe_fn = probe_fn
        self.sleep_fn = sleep_fn
        self.monotonic_fn = monotonic_fn
        self.start_timeout = float(start_timeout)
        self.stop_timeout = float(stop_timeout)
        self.poll_interval = float(poll_interval)
        self.lock = threading.Lock()

    def _state_file(self):
        return os.path.expanduser(self.state_file if self.state_file is not None else AGENTVIEW_STATE_FILE)

    def _rules_file(self):
        if self.rules_file is not None:
            return os.path.expanduser(self.rules_file)
        # Do not touch the real ~/tools/agentview/rules.json when state_file is overridden (e.g. unit tests).
        if self.state_file is not None:
            return None
        return os.path.expanduser(AGENTVIEW_RULES_FILE)

    def _web_url(self):
        return self.web_url if self.web_url is not None else AGENTVIEW_WEB_URL

    def _now(self):
        return (self.monotonic_fn or time.monotonic)()

    def _sleep(self, secs):
        if secs > 0:
            (self.sleep_fn or time.sleep)(secs)

    def _run(self, argv, timeout=10):
        fn = self.run_fn or subprocess.run
        return fn(argv, stdin=subprocess.DEVNULL, capture_output=True, text=True, timeout=timeout)

    def _read_capture_state(self):
        path = self._state_file()
        try:
            fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
        except FileNotFoundError:
            return "off"
        except OSError:
            return "off"
        try:
            st = os.fstat(fd)
            if not stat.S_ISREG(st.st_mode) or st.st_size > 64:
                return "off"
            with os.fdopen(fd, "rb") as f:
                fd = -1
                raw = f.read(64)
        except OSError:
            return "off"
        finally:
            if fd >= 0:
                try:
                    os.close(fd)
                except OSError:
                    pass
        text = raw.decode("utf-8", "replace").strip()
        return "on" if text == "on" else "off"

    def _write_capture_state(self, enabled):
        target = os.path.abspath(self._state_file())
        parent = os.path.dirname(target)
        if os.path.lexists(parent):
            pst = os.lstat(parent)
            if stat.S_ISLNK(pst.st_mode) or not stat.S_ISDIR(pst.st_mode):
                raise ValueError("capture.state parent directory is a symlink or not a directory")
        else:
            os.makedirs(parent, mode=0o700, exist_ok=True)

        prev_st = None
        if os.path.lexists(target):
            prev_st = os.lstat(target)
            if stat.S_ISLNK(prev_st.st_mode) or not stat.S_ISREG(prev_st.st_mode):
                raise ValueError("capture.state must be a regular file, not a symlink")

        payload = b"on\n" if enabled else b"off\n"
        fd, tmp = tempfile.mkstemp(prefix=".capture.state.", dir=parent)
        try:
            os.fchmod(fd, 0o600)
            if prev_st is not None and os.geteuid() == 0:
                os.fchown(fd, prev_st.st_uid, prev_st.st_gid)
            with os.fdopen(fd, "wb") as f:
                fd = -1
                f.write(payload)
                f.flush()
                os.fsync(f.fileno())
            if os.path.lexists(target):
                cur_st = os.lstat(target)
                if stat.S_ISLNK(cur_st.st_mode) or not stat.S_ISREG(cur_st.st_mode):
                    raise ValueError("capture.state must be a regular file, not a symlink")
            os.replace(tmp, target)
            tmp = None
        finally:
            if fd >= 0:
                try:
                    os.close(fd)
                except OSError:
                    pass
            if tmp is not None:
                try:
                    os.unlink(tmp)
                except OSError:
                    pass
        try:
            dfd = os.open(parent, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
            try:
                os.fsync(dfd)
            finally:
                os.close(dfd)
        except OSError:
            pass

    def _sync_rules_enabled(self, enabled):
        """Best-effort sync of rules.json's top-level enabled flag so agentview-web doesn't revert capture.state."""
        rules_path = self._rules_file()
        if not rules_path:
            return
        target = os.path.abspath(rules_path)
        parent = os.path.dirname(target)
        try:
            if not os.path.lexists(target):
                return
            prev_st = os.lstat(target)
            if stat.S_ISLNK(prev_st.st_mode) or not stat.S_ISREG(prev_st.st_mode):
                return
            fd = os.open(target, os.O_RDONLY | os.O_NOFOLLOW)
            try:
                with os.fdopen(fd, "r", encoding="utf-8") as f:
                    fd = -1
                    data = json.load(f)
            finally:
                if fd >= 0:
                    os.close(fd)
            if not isinstance(data, dict) or data.get("enabled") is enabled:
                return
            data["enabled"] = enabled
            raw = (json.dumps(data, indent=2, ensure_ascii=False) + "\n").encode("utf-8")
            wfd, tmp = tempfile.mkstemp(prefix=".rules.json.", dir=parent)
            try:
                mode = stat.S_IMODE(prev_st.st_mode) or 0o600
                os.fchmod(wfd, mode)
                if os.geteuid() == 0:
                    os.fchown(wfd, prev_st.st_uid, prev_st.st_gid)
                with os.fdopen(wfd, "wb") as f:
                    wfd = -1
                    f.write(raw)
                    f.flush()
                    os.fsync(f.fileno())
                os.replace(tmp, target)
                tmp = None
            finally:
                if wfd >= 0:
                    try:
                        os.close(wfd)
                    except OSError:
                        pass
                if tmp is not None:
                    try:
                        os.unlink(tmp)
                    except OSError:
                        pass
        except Exception:
            pass

    def _probe_web(self, timeout=1.0):
        url = self._web_url()
        if self.probe_fn is not None:
            try:
                return bool(self.probe_fn(url, timeout))
            except Exception:
                return False
        req = urllib.request.Request(url, method="GET", headers={"Accept": "application/json"})
        try:
            with urllib.request.urlopen(req, timeout=timeout) as resp:
                return 200 <= getattr(resp, "status", 200) < 300
        except Exception:
            return False

    def _query_units(self, units, user=False):
        out = {key: "unknown" for key, _ in units}
        if not units:
            return out
        cmd = ["systemctl"]
        if user:
            cmd.append("--user")
        cmd.append("is-active")
        cmd.extend(unit for _, unit in units)
        try:
            r = self._run(cmd, timeout=2)
            lines = [ln.strip() for ln in (r.stdout or "").splitlines()]
        except Exception:
            return out
        for (key, _), val in zip(units, lines):
            if val:
                out[key] = val
        return out

    def _services_status(self):
        out = self._query_units(AGENTVIEW_SYSTEM_UNITS, user=False)
        out.update(self._query_units(AGENTVIEW_USER_UNITS, user=True))
        return out

    def _systemctl_web(self, action):
        try:
            self._run(["systemctl", "--user", action, AGENTVIEW_WEB_UNIT], timeout=10)
        except Exception:
            pass

    def status(self):
        with self.lock:
            state = self._read_capture_state()
        return {
            "enabled": state == "on",
            "state": state,
            "web_reachable": self._probe_web(timeout=1.0),
            "services": self._services_status(),
        }

    def toggle(self, enabled):
        if not isinstance(enabled, bool):
            return 400, {"error": "enabled must be true or false"}
        with self.lock:
            self._sync_rules_enabled(enabled)
            try:
                self._write_capture_state(enabled)
            except Exception as e:
                return 500, {"error": clip(f"failed to write capture.state: {e}", 240)}

            start = self._now()
            if enabled:
                deadline = start + self.start_timeout
                fallback_at = start + min(1.0, self.start_timeout / 2.0)
                tried_systemctl = False
                reachable = False
                while True:
                    reachable = self._probe_web(timeout=1.0)
                    if reachable:
                        break
                    now = self._now()
                    if not tried_systemctl and now >= fallback_at:
                        tried_systemctl = True
                        self._systemctl_web("start")
                        reachable = self._probe_web(timeout=1.0)
                        if reachable:
                            break
                        now = self._now()
                    if now >= deadline:
                        if not tried_systemctl:
                            tried_systemctl = True
                            self._systemctl_web("start")
                            reachable = self._probe_web(timeout=1.0)
                        break
                    self._sleep(min(self.poll_interval, max(0.0, deadline - now)))
                return 200, {
                    "enabled": True,
                    "state": "on",
                    "web_reachable": reachable,
                    "services": self._services_status(),
                }
            else:
                deadline = start + self.stop_timeout
                fallback_at = start + min(1.0, self.stop_timeout / 2.0)
                tried_systemctl = False
                reachable = True
                while True:
                    reachable = self._probe_web(timeout=1.0)
                    if not reachable:
                        break
                    now = self._now()
                    if not tried_systemctl and now >= fallback_at:
                        tried_systemctl = True
                        self._systemctl_web("stop")
                        reachable = self._probe_web(timeout=1.0)
                        if not reachable:
                            break
                        now = self._now()
                    if now >= deadline:
                        if not tried_systemctl:
                            tried_systemctl = True
                            self._systemctl_web("stop")
                            reachable = self._probe_web(timeout=1.0)
                        break
                    self._sleep(min(self.poll_interval, max(0.0, deadline - now)))
                return 200, {
                    "enabled": False,
                    "state": "off",
                    "web_reachable": reachable,
                    "services": self._services_status(),
                }


AGENTVIEW = AgentViewManager()


# ---------------------------------------------------------------- GNOME keyring unlock (/pc/api/keyring*)

KEYRING_UNLOCK_BIN = os.environ.get("PCAPI_KEYRING_UNLOCK", os.path.join(HOME, "remote-pc", "bin", "keyring-unlock"))
KEYRING_RDP_UNIT = "gnome-remote-desktop"
KEYRING_MAX_FAILURES = 5
KEYRING_WINDOW_SECS = 600


class KeyringManager:
    """Checks GNOME login keyring lock state over the session D-Bus and unlocks it via keyring-unlock --stdin.
    The password is never passed in argv/env, never stored on disk, and never logged or echoed."""

    def __init__(self, notify=None, unlock_bin=KEYRING_UNLOCK_BIN, run_fn=None, clock=time.monotonic,
                 max_failures=KEYRING_MAX_FAILURES, window_secs=KEYRING_WINDOW_SECS):
        self.notify = notify
        self.unlock_bin = unlock_bin
        self._run = run_fn or subprocess.run
        self._clock = clock
        self.max_failures = max_failures
        self.window_secs = window_secs
        self._lock = threading.Lock()
        self._failures = []

    def _env(self):
        env = dict(os.environ)
        env.setdefault("DBUS_SESSION_BUS_ADDRESS", f"unix:path=/run/user/{os.getuid()}/bus")
        return env

    def _is_locked(self):
        r = self._run(
            ["busctl", "--user", "get-property", "org.freedesktop.secrets",
             "/org/freedesktop/secrets/collection/login", "org.freedesktop.Secret.Collection", "Locked"],
            capture_output=True, text=True, timeout=5, env=self._env(),
        )
        if r.returncode != 0:
            raise RuntimeError("could not read keyring status")
        out = (r.stdout or "").strip()
        if out == "b true":
            return True
        if out == "b false":
            return False
        raise RuntimeError("unexpected keyring status")

    def _rdp_state(self):
        try:
            r = self._run(
                ["systemctl", "--user", "is-active", KEYRING_RDP_UNIT],
                capture_output=True, text=True, timeout=5, env=self._env(),
            )
            return (r.stdout or "").strip() or "unknown"
        except (OSError, subprocess.TimeoutExpired):
            return "unknown"

    def status(self):
        return {"locked": self._is_locked(), "rdp": self._rdp_state()}

    def _prune_failures_locked(self, now):
        cutoff = now - self.window_secs
        self._failures = [t for t in self._failures if t > cutoff]

    def unlock(self, password):
        if not isinstance(password, str) or not password or any(ch in password for ch in ("\n", "\r", "\x00")):
            return 400, {"ok": False, "error": "invalid password"}
        with self._lock:
            now = self._clock()
            self._prune_failures_locked(now)
            if len(self._failures) >= self.max_failures:
                retry_after = max(1, int(self.window_secs - (now - self._failures[0])) + 1)
                return 429, {"ok": False, "error": "Too many failed unlock attempts. Try again later.",
                             "retry_after": retry_after}
        try:
            r = self._run(
                [self.unlock_bin, "--stdin"],
                input=password + "\n",
                capture_output=True, text=True, timeout=30, env=self._env(),
            )
        except FileNotFoundError:
            return 503, {"ok": False, "error": "keyring-unlock helper is not installed"}
        except subprocess.TimeoutExpired:
            return 504, {"ok": False, "error": "keyring unlock timed out"}
        except OSError:
            return 502, {"ok": False, "error": "could not run keyring-unlock"}
        finally:
            password = ""

        if r.returncode != 0:
            with self._lock:
                now = self._clock()
                self._prune_failures_locked(now)
                self._failures.append(now)
            return 401, {"ok": False, "error": "Wrong keyring password"}

        with self._lock:
            self._failures.clear()

        try:
            self._run(
                ["systemctl", "--user", "restart", KEYRING_RDP_UNIT],
                capture_output=True, text=True, timeout=20, env=self._env(),
            )
        except (OSError, subprocess.TimeoutExpired):
            pass

        try:
            locked = self._is_locked()
        except Exception:
            locked = False
        return 200, {"ok": True, "locked": locked, "rdp": self._rdp_state()}

    def notify_if_locked_on_startup(self):
        try:
            st = self.status()
        except Exception:
            return False
        if st.get("locked") and self.notify is not None:
            self.notify.send_async("keyring", "Keyring locked", "Keyring locked after reboot: tap to unlock RDP")
            return True
        return False


KEYRING = KeyringManager()


# ---------------------------------------------------------------- GitHub Releases OTA/APK proxy (/pc/api/ota/*)


def _load_app_github_config():
    app_json = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "app.json")
    cfg = load_json(app_json, {})
    gh = (cfg.get("expo") or {}).get("extra", {}).get("github") or {}
    return (
        gh.get("repo") or "ayushneekhar/pc-control",
        gh.get("otaTag") or "ota-android",
    )


_APP_GH_REPO, _APP_OTA_TAG = _load_app_github_config()
OTA_GITHUB_REPO = os.environ.get("PCAPI_GITHUB_REPO") or _APP_GH_REPO
OTA_GITHUB_TAG = os.environ.get("PCAPI_OTA_TAG") or _APP_OTA_TAG
OTA_RELEASES_BASE = os.environ.get("PCAPI_OTA_RELEASES_BASE") or ""
OTA_MANIFEST_TTL = float(os.environ.get("PCAPI_OTA_MANIFEST_TTL", "15"))

OTA_ALLOWED_FILES = {
    "ota.version.json": "application/json; charset=utf-8",
    "bundle.zip": "application/zip",
    "apk/version.json": "application/json; charset=utf-8",
    "apk/pc-control.apk": "application/vnd.android.package-archive",
}
OTA_PATCH_RE = re.compile(r"^patch-\d+-to-\d+\.zip$")
OTA_MANIFEST_FILES = frozenset({"ota.version.json", "apk/version.json"})


def ota_content_type(filename):
    if filename in OTA_ALLOWED_FILES:
        return OTA_ALLOWED_FILES[filename]
    if OTA_PATCH_RE.fullmatch(filename):
        return "application/zip"
    return None


def ota_upstream_url(filename, repo=None, ota_tag=None, releases_base=None):
    if not ota_content_type(filename):
        return None
    base = (releases_base if releases_base is not None else OTA_RELEASES_BASE).rstrip("/")
    if not base:
        r = repo or OTA_GITHUB_REPO
        base = f"https://github.com/{r}/releases"
    if filename == "apk/version.json":
        return f"{base}/latest/download/version.json"
    if filename == "apk/pc-control.apk":
        return f"{base}/latest/download/pc-control.apk"
    tag = ota_tag or OTA_GITHUB_TAG
    return f"{base}/download/{tag}/{filename}"


def _ota_default_open(url, timeout):
    req = urllib.request.Request(url, headers={"User-Agent": "pc-api/1", "Accept": "*/*"})
    return urllib.request.urlopen(req, timeout=timeout)


def _github_api_default_open(url, timeout):
    headers = {
        "User-Agent": "pc-api/1",
        "Accept": "application/vnd.github+json",
    }
    gh_tok = os.environ.get("PCAPI_GITHUB_TOKEN") or ""
    if gh_tok.strip():
        headers["Authorization"] = f"Bearer {gh_tok.strip()}"
    req = urllib.request.Request(url, headers=headers)
    return urllib.request.urlopen(req, timeout=timeout)


GITHUB_RELEASES_API_URL = os.environ.get("PCAPI_GITHUB_RELEASES_API_URL") or ""
GITHUB_RELEASES_TTL = float(os.environ.get("PCAPI_GITHUB_RELEASES_TTL", "300"))
GITHUB_RELEASES_TIMEOUT = float(os.environ.get("PCAPI_GITHUB_RELEASES_TIMEOUT", "8"))

WATCH_RELEASE_TAG_RE = re.compile(r"^watch-v(\d+)\.(\d+)\.(\d+)(?:-([0-9A-Za-z.-]+))?$")
PCCONTROL_RELEASE_TAG_RE = re.compile(r"^v(\d+)\.(\d+)\.(\d+)(?:-([0-9A-Za-z.-]+))?$")
WATCH_APK_ASSET_NAME = "neekhar-watch.apk"
PCCONTROL_APK_ASSET_NAME = "pc-control.apk"
_SHA256_HEX_RE = re.compile(r"^[0-9a-fA-F]{64}$")
_VERSION_CODE_BODY_RE = re.compile(r"\bversion[_\s]?code\s*[:=]\s*(\d+)\b", re.IGNORECASE)
_VERSION_CODE_TITLE_RE = re.compile(r"\(\s*(\d+)\s*\)\s*$")


def _extract_version_code_from_release(rel):
    """Extract an integer Android versionCode from release metadata, body, or title if present."""
    for key in ("version_code", "versionCode"):
        raw = rel.get(key)
        if isinstance(raw, int) and not isinstance(raw, bool) and raw > 0:
            return raw
    body = str(rel.get("body") or "")
    m = _VERSION_CODE_BODY_RE.search(body)
    if m:
        try:
            v = int(m.group(1))
            if v > 0:
                return v
        except ValueError:
            pass
    title = str(rel.get("name") or "").strip()
    m = _VERSION_CODE_TITLE_RE.search(title)
    if m:
        try:
            v = int(m.group(1))
            if v > 0:
                return v
        except ValueError:
            pass
    return None


def _parse_github_release_for_app(rel, app):
    """Parse one GitHub Release JSON object for `app` ('watch' | 'pccontrol').

    Strictly separates tag namespaces and APK asset names so PC Control (`v*` / `pc-control.apk`)
    and Watch (`watch-v*` / `neekhar-watch.apk`) can never cross-contaminate each other.
    Returns `(sort_key, info_dict, manifest_url_or_None)` or None if not a match.
    """
    if not isinstance(rel, dict):
        return None
    if rel.get("draft") or rel.get("prerelease"):
        return None
    tag = str(rel.get("tag_name") or "").strip()
    if app == "watch":
        m = WATCH_RELEASE_TAG_RE.fullmatch(tag)
        expected_apk = WATCH_APK_ASSET_NAME
        manifest_names = ("watch-version.json", "version.json")
    elif app == "pccontrol":
        m = PCCONTROL_RELEASE_TAG_RE.fullmatch(tag)
        expected_apk = PCCONTROL_APK_ASSET_NAME
        manifest_names = ("version.json",)
    else:
        return None
    if not m:
        return None

    assets = rel.get("assets")
    if not isinstance(assets, list):
        return None

    apk_asset = None
    manifest_url = None
    for a in assets:
        if not isinstance(a, dict):
            continue
        aname = str(a.get("name") or "").strip().lower()
        dl_url = str(a.get("browser_download_url") or "").strip()
        if aname == expected_apk and dl_url.startswith(("https://", "http://")):
            apk_asset = a
        elif manifest_url is None and aname in manifest_names and dl_url.startswith(("https://", "http://")):
            manifest_url = dl_url

    if apk_asset is None:
        return None

    major, minor, patch = int(m.group(1)), int(m.group(2)), int(m.group(3))
    pre = m.group(4) or ""
    version = f"{major}.{minor}.{patch}" + (f"-{pre}" if pre else "")
    published_at = str(rel.get("published_at") or "").strip() or None
    notes = str(rel.get("body") or "").strip() or None
    raw_size = apk_asset.get("size")
    size = int(raw_size) if isinstance(raw_size, int) and not isinstance(raw_size, bool) and raw_size >= 0 else 0
    raw_digest = str(apk_asset.get("digest") or "").strip()
    sha256_cand = raw_digest.removeprefix("sha256:")
    sha256 = sha256_cand if _SHA256_HEX_RE.fullmatch(sha256_cand) else None

    info = {
        "version": version,
        "version_code": _extract_version_code_from_release(rel),
        "tag": tag,
        "apk_url": str(apk_asset.get("browser_download_url") or "").strip(),
        "sha256": sha256,
        "size": size,
        "notes": notes,
        "published_at": published_at,
    }
    # Stable release outranks prerelease of the same major.minor.patch.
    sort_key = (major, minor, patch, 0 if pre else 1, pre, published_at or "")
    return sort_key, info, manifest_url


def select_latest_github_release(releases, app):
    """Select the highest-version matching GitHub release dict for `app` ('watch' | 'pccontrol')."""
    if not isinstance(releases, list):
        return None
    best = None
    for rel in releases:
        parsed = _parse_github_release_for_app(rel, app)
        if parsed is None:
            continue
        if best is None or parsed[0] > best[0]:
            best = parsed
    return best[1] if best is not None else None


def _is_watch_version_manifest(raw_bytes):
    """Return True if a fetched version.json payload belongs to Watch rather than PC Control."""
    try:
        d = json.loads(raw_bytes)
    except (ValueError, TypeError):
        return False
    if not isinstance(d, dict):
        return False
    app_field = str(d.get("app") or "").strip().lower()
    if app_field == "watch":
        return True
    tag = str(d.get("tag") or "").strip().lower()
    if tag.startswith("watch-v"):
        return True
    dl = str(d.get("downloadUrl") or d.get("apk_url") or "").strip().lower()
    if WATCH_APK_ASSET_NAME in dl:
        return True
    return False


def _synthesize_version_json_bytes(release_info):
    """Convert a parsed GitHub release dict into PC Control's `version.json` schema."""
    payload = {
        "versionName": release_info["version"],
        "versionCode": int(release_info["version_code"]) if release_info.get("version_code") else 0,
        "sha256": release_info.get("sha256") or "",
        "size": int(release_info.get("size") or 0),
        "downloadUrl": release_info["apk_url"],
        "tag": release_info["tag"],
    }
    if release_info.get("notes"):
        payload["releaseNotes"] = release_info["notes"]
    return json.dumps(payload, ensure_ascii=False).encode("utf-8")


class GitHubReleaseCatalog:
    """Cached, tag-filtered GitHub Releases catalog separating PC Control (`v*`) and Watch (`watch-v*`)."""

    def __init__(self, repo=None, api_url=None, opener=None, ttl=None, timeout=None, auto_refresh=False):
        self._repo = repo
        self._api_url = api_url
        self._opener = opener
        self._ttl = ttl
        self._timeout = timeout
        self.auto_refresh = bool(auto_refresh)
        self._lock = threading.Lock()
        self._cache_ts = 0.0
        self._last_attempt_ts = 0.0
        self._latest = {"pccontrol": None, "watch": None}
        self._bg_inflight = False

    def _get_repo(self):
        return self._repo or OTA_GITHUB_REPO

    def _get_api_url(self):
        if self._api_url:
            return self._api_url
        if GITHUB_RELEASES_API_URL:
            return GITHUB_RELEASES_API_URL
        return f"https://api.github.com/repos/{self._get_repo()}/releases?per_page=30"

    def _get_ttl(self):
        return GITHUB_RELEASES_TTL if self._ttl is None else float(self._ttl)

    def _get_timeout(self):
        return GITHUB_RELEASES_TIMEOUT if self._timeout is None else float(self._timeout)

    def _open(self, url, timeout):
        fn = self._opener or _github_api_default_open
        return fn(url, timeout)

    def clear_cache(self):
        with self._lock:
            self._cache_ts = 0.0
            self._last_attempt_ts = 0.0
            self._latest = {"pccontrol": None, "watch": None}

    def _enrich_from_manifest(self, info, manifest_url):
        if not manifest_url:
            return info
        try:
            with self._open(manifest_url, min(5.0, self._get_timeout())) as r:
                raw = r.read(256 * 1024)
            m = json.loads(raw)
        except Exception:
            return info
        if not isinstance(m, dict):
            return info
        out = dict(info)
        vc = m.get("versionCode") if "versionCode" in m else m.get("version_code")
        if isinstance(vc, int) and not isinstance(vc, bool) and vc > 0:
            out["version_code"] = vc
        sha = str(m.get("sha256") or "").strip()
        if _SHA256_HEX_RE.fullmatch(sha) and not out.get("sha256"):
            out["sha256"] = sha
        rn = str(m.get("releaseNotes") or m.get("notes") or "").strip()
        if rn and not out.get("notes"):
            out["notes"] = rn
        return out

    def refresh(self):
        """Fetch GitHub Releases list and update cached latest releases for both apps."""
        url = self._get_api_url()
        timeout = self._get_timeout()
        with self._lock:
            self._last_attempt_ts = time.monotonic()
        try:
            with self._open(url, timeout) as r:
                raw = r.read(2 * 1024 * 1024)
            releases = json.loads(raw)
        except Exception:
            return False
        if not isinstance(releases, list):
            return False

        parsed = {}
        for app_name in ("pccontrol", "watch"):
            best = None
            for rel in releases:
                cand = _parse_github_release_for_app(rel, app_name)
                if cand is None:
                    continue
                if best is None or cand[0] > best[0]:
                    best = cand
            if best is not None:
                info = self._enrich_from_manifest(best[1], best[2])
                parsed[app_name] = info
            else:
                parsed[app_name] = None

        with self._lock:
            self._latest = parsed
            self._cache_ts = time.monotonic()
        return True

    def _schedule_bg_refresh(self):
        with self._lock:
            if self._bg_inflight:
                return
            now = time.monotonic()
            if self._last_attempt_ts > 0 and (now - self._last_attempt_ts) < 30.0:
                return
            self._bg_inflight = True

        def _run():
            try:
                self.refresh()
            finally:
                with self._lock:
                    self._bg_inflight = False

        threading.Thread(target=_run, name="pcapi-gh-releases", daemon=True).start()

    def get_latest(self, app, refresh=False, blocking=True):
        app_norm = _normalize_push_app(app)
        if app_norm is None:
            return None
        ttl = self._get_ttl()
        now = time.monotonic()
        with self._lock:
            is_fresh = self._cache_ts > 0 and ttl > 0 and (now - self._cache_ts) < ttl
            cached = dict(self._latest[app_norm]) if isinstance(self._latest.get(app_norm), dict) else None
        if not refresh and is_fresh:
            return cached
        if not blocking:
            if self.auto_refresh or self._opener is not None:
                self._schedule_bg_refresh()
            return cached
        ok = self.refresh()
        with self._lock:
            cur = self._latest.get(app_norm)
            if ok:
                return dict(cur) if isinstance(cur, dict) else None
            return dict(cur) if isinstance(cur, dict) else None

    def watch_info(self, refresh=False):
        latest = self.get_latest("watch", refresh=refresh, blocking=True)
        return {
            "app": "watch",
            "host": socket.gethostname(),
            "server_version": VERSION,
            "repo": self._get_repo(),
            "latest": latest,
        }


RELEASE_CATALOG = GitHubReleaseCatalog()


class OtaProxy:
    """Live GitHub Releases proxy for /pc/api/ota/* with short-TTL in-memory caching for small JSON manifests
    and chunked streaming (zero RAM buffering) for binary assets (bundle.zip, patch-*.zip, apk/pc-control.apk)."""

    def __init__(self, opener=None, ttl=None):
        self._opener = opener
        self._ttl = ttl
        self._lock = threading.Lock()
        self._manifest_cache = {}  # filename -> (monotonic_ts, bytes)

    def _open(self, url, timeout):
        fn = self._opener or _ota_default_open
        return fn(url, timeout)

    def _get_ttl(self):
        return OTA_MANIFEST_TTL if self._ttl is None else self._ttl

    def clear_cache(self):
        with self._lock:
            self._manifest_cache.clear()

    def fetch_manifest(self, filename, refresh=False):
        url = ota_upstream_url(filename)
        if not url:
            return 404, {"error": f"no OTA resource {filename}"}
        ttl = self._get_ttl()
        now = time.monotonic()
        if not refresh and ttl > 0:
            with self._lock:
                entry = self._manifest_cache.get(filename)
                if entry and (now - entry[0]) < ttl:
                    return 200, entry[1]
        try:
            with self._open(url, 15) as r:
                data = r.read(1024 * 1024)
        except urllib.error.HTTPError as e:
            if filename == "apk/version.json" and e.code == 404 and (RELEASE_CATALOG._opener is not None or RELEASE_CATALOG.auto_refresh):
                rel = RELEASE_CATALOG.get_latest("pccontrol", refresh=refresh, blocking=True)
                if rel is not None:
                    data = _synthesize_version_json_bytes(rel)
                    if ttl > 0:
                        with self._lock:
                            self._manifest_cache[filename] = (time.monotonic(), data)
                    return 200, data
            code = 404 if e.code == 404 else 502
            return code, {"error": f"upstream GitHub returned HTTP {e.code} for {filename}"}
        except (OSError, ValueError) as e:
            return 502, {"error": clip(f"upstream GitHub fetch failed for {filename}: {type(e).__name__}: {e}", 240)}
        # Guard against GitHub `/releases/latest` accidentally pointing at a Watch (`watch-v*`) release.
        if filename == "apk/version.json" and _is_watch_version_manifest(data):
            rel = RELEASE_CATALOG.get_latest("pccontrol", refresh=refresh, blocking=True)
            if rel is None:
                return 404, {"error": "latest GitHub release is not a pc-control release"}
            data = _synthesize_version_json_bytes(rel)
        if ttl > 0:
            with self._lock:
                self._manifest_cache[filename] = (time.monotonic(), data)
        return 200, data

    def open_stream(self, filename):
        url = ota_upstream_url(filename)
        if not url:
            return 404, {"error": f"no OTA resource {filename}"}
        try:
            resp = self._open(url, 30)
            return 200, resp
        except urllib.error.HTTPError as e:
            if filename == "apk/pc-control.apk" and e.code == 404 and (RELEASE_CATALOG._opener is not None or RELEASE_CATALOG.auto_refresh):
                rel = RELEASE_CATALOG.get_latest("pccontrol", blocking=True)
                if rel is not None and rel.get("apk_url"):
                    try:
                        return 200, self._open(rel["apk_url"], 30)
                    except urllib.error.HTTPError as e2:
                        code2 = 404 if e2.code == 404 else 502
                        return code2, {"error": f"upstream GitHub returned HTTP {e2.code} for {filename}"}
                    except (OSError, ValueError) as e2:
                        return 502, {"error": clip(f"upstream GitHub fetch failed for {filename}: {type(e2).__name__}: {e2}", 240)}
            code = 404 if e.code == 404 else 502
            return code, {"error": f"upstream GitHub returned HTTP {e.code} for {filename}"}
        except (OSError, ValueError) as e:
            return 502, {"error": clip(f"upstream GitHub fetch failed for {filename}: {type(e).__name__}: {e}", 240)}


OTA_PROXY = OtaProxy()

OTA_VERSION_RE = re.compile(r"^\d{1,9}$")
OTA_TRIGGER_FILE = os.environ.get(
    "PCAPI_OTA_TRIGGER_FILE",
    os.path.join(HOME, ".local", "state", "pc-control", "ota-trigger.json"),
)


class OtaTriggerStore:
    """Persists the latest agent-triggered OTA version and broadcasts live wakeups over SSE (/pc/api/events).

    We deliberately do NOT send a cat=chat FCM push for OTA triggers because PushService.kt only suppresses
    Android notifications when ChatScreen is in the foreground; SSE (/pc/api/events) wakes foreground JS
    immediately on every tab with zero notification tray noise, and GET /pc/api/ota/trigger + SSE hello
    catch up as soon as a backgrounded app returns to the foreground."""

    def __init__(self, path=None):
        self._path = path or OTA_TRIGGER_FILE
        self._lock = threading.Lock()
        self._state = self._load()

    def _load(self):
        d = load_json(self._path, None)
        if not isinstance(d, dict):
            return None
        v = str(d.get("version") or "").strip()
        if not OTA_VERSION_RE.fullmatch(v):
            return None
        return {
            "version": v,
            "notes": clip(d.get("notes") or "", 300),
            "triggered_at": int(d.get("triggered_at") or 0),
        }

    def get(self):
        with self._lock:
            return dict(self._state) if self._state else {"version": None}

    def record(self, version, notes=""):
        state = {
            "version": str(version).strip(),
            "notes": clip(notes or "", 300),
            "triggered_at": int(time.time()),
        }
        with self._lock:
            self._state = state
            parent = os.path.dirname(self._path)
            if parent:
                os.makedirs(parent, mode=0o700, exist_ok=True)
            tmp = self._path + ".tmp"
            fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
            try:
                with os.fdopen(fd, "w") as f:
                    json.dump(state, f, indent=1)
                os.replace(tmp, self._path)
            except Exception:
                try:
                    os.remove(tmp)
                except OSError:
                    pass
                raise
            return dict(state)

    def trigger(self, body=None, ota_proxy=None, hub=None):
        b = body if isinstance(body, dict) else {}
        proxy = ota_proxy if ota_proxy is not None else OTA_PROXY
        raw_ver = b.get("version")
        raw_notes = b.get("notes")

        if raw_ver is not None and str(raw_ver).strip() != "":
            ver = str(raw_ver).strip()
            if not OTA_VERSION_RE.fullmatch(ver):
                return 400, {"error": "version must be a numeric OTA version"}
            notes = clip(raw_notes or "", 300)
            proxy.clear_cache()
        else:
            code, payload = proxy.fetch_manifest("ota.version.json", refresh=True)
            if code != 200:
                return code, payload
            try:
                manifest = json.loads(payload)
            except (ValueError, TypeError):
                return 502, {"error": "upstream ota.version.json is not valid JSON"}
            if not isinstance(manifest, dict):
                return 502, {"error": "upstream ota.version.json is not a JSON object"}
            mver = manifest.get("version")
            ver = str(mver).strip() if isinstance(mver, (int, str)) and not isinstance(mver, bool) else ""
            if not OTA_VERSION_RE.fullmatch(ver):
                return 502, {"error": "upstream ota.version.json has no valid version"}
            notes_src = raw_notes if raw_notes is not None and str(raw_notes).strip() else manifest.get("releaseNotes")
            notes = clip(notes_src or "", 300)

        state = self.record(ver, notes)
        target_hub = hub if hub is not None else HUB
        sse_clients = 0
        if target_hub is not None:
            with target_hub.lock:
                sse_clients = len(target_hub.clients)
            target_hub.publish("ota_trigger", state)
        return 200, {"ok": True, **state, "sse_clients": sse_clients}


OTA_TRIGGER = OtaTriggerStore()


# ---------------------------------------------------------------- health overview (/pc/api/health)

HEALTH_TIMEOUT = 2.0        # seconds, shared by all sources (they run concurrently)
JELLYFIN_URL = os.environ.get("PCAPI_JELLYFIN_URL", CONFIG.get("jellyfin_url") or "http://127.0.0.1:8096").rstrip("/")
JELLYFIN_KEY_FILE = os.environ.get("PCAPI_JELLYFIN_KEY_FILE", CONFIG.get("jellyfin_key_file")
                                   or os.path.join(HOME, "tools", "localagent", ".jellyfin-key"))


def watched_service(s):
    """A unit the Health tab and the down watcher care about. Oneshot and timer-driven units are normally
    inactive, and static/disabled units aren't expected to run, so none of those should ever raise an alert."""
    return s.get("enabled") == "enabled" and s.get("type") != "oneshot" and not s.get("timer")


def service_name(unit):
    return str(unit or "service").removesuffix(".service")


def health_services(timeout=HEALTH_TIMEOUT):
    return {"units": list_services(timeout=timeout)}


def health_downloads(timeout=HEALTH_TIMEOUT):
    r = DOWNLOADS.active(timeout=timeout)
    items = r.get("downloads") or []
    stalled = [d for d in items if d.get("state") == "stalled"]
    return {"qbt": r.get("qbt"), "total": r.get("total"), "items": items[:6],
            "stalled": len(stalled), "stalled_items": [d.get("name") for d in stalled[:3]]}


def _arr_needs_action(x):
    status = str(x.get("status") or "").lower()
    tracked = str(x.get("trackedDownloadStatus") or "").lower()
    state = str(x.get("trackedDownloadState") or "").lower()
    return status in ("warning", "failed") or tracked in ("warning", "error") or \
        state in ("importpending", "importblocked", "importfailed")


def _arr_record_title(app, x):
    if app == "radarr":
        m = x.get("movie") or {}
        return str(m.get("title") or x.get("title") or "Movie") + (f" ({m['year']})" if m.get("year") else "")
    s, e = x.get("series") or {}, x.get("episode") or {}
    title = str(s.get("title") or x.get("title") or "Episode")
    sn, en = e.get("seasonNumber"), e.get("episodeNumber")
    if isinstance(sn, int) and isinstance(en, int):
        title += f" S{sn:02d}E{en:02d}"
    return title


def _arr_reason(x):
    if x.get("errorMessage"): return clip(x["errorMessage"], 220)
    for m in x.get("statusMessages") or []:
        msgs = m.get("messages") if isinstance(m, dict) else None
        if msgs: return clip(msgs[0], 220)
    return str(x.get("trackedDownloadState") or x.get("status") or "needs attention").replace("_", " ")


def arr_queue(cat, timeout=HEALTH_TIMEOUT):
    """Radarr/Sonarr queue summary. The API key is read from their local config.xml and never returned/logged."""
    app, base, conf = ARR[cat]
    key = _read_arr_api_key(conf)
    q = "includeMovie=true" if app == "radarr" else "includeSeries=true&includeEpisode=true"
    recs = http_pool_mod.request_json(
        "GET",
        f"{base}/api/v3/queue?pageSize=200&{q}",
        headers={"X-Api-Key": key},
        timeout=timeout,
    ).get("records") or []
    need = []
    for x in recs:
        if not isinstance(x, dict) or not _arr_needs_action(x): continue
        need.append({"title": _arr_record_title(app, x), "state": str(x.get("trackedDownloadState")
                    or x.get("status") or "attention").replace("_", " "), "reason": _arr_reason(x)})
    return {"queue": len(recs), "needs_action": len(need), "items": need[:5]}


def jellyfin_streams(timeout=HEALTH_TIMEOUT):
    """Now-playing sessions from Jellyfin's local API. Key from ~/tools/localagent/.jellyfin-key (never logged)."""
    key = _jellyfin_api_key()
    sessions = http_pool_mod.request_json(
        "GET",
        f"{JELLYFIN_URL}/Sessions",
        headers={"Authorization": f'MediaBrowser Token="{key}"'},
        timeout=timeout,
    )
    out = []
    for s in sessions if isinstance(sessions, list) else []:
        item, play = s.get("NowPlayingItem") or {}, s.get("PlayState") or {}
        if not isinstance(item, dict) or not item: continue
        method = str(play.get("PlayMethod") or ("Transcode" if s.get("TranscodingInfo") else "DirectPlay"))
        method = {"DirectPlay": "direct", "DirectStream": "direct_stream", "Transcode": "transcode"}.get(
            method, method.lower())
        series, sn, en = item.get("SeriesName") or "", item.get("ParentIndexNumber"), item.get("IndexNumber")
        subtitle = series + (f" S{sn:02d}E{en:02d}" if isinstance(sn, int) and isinstance(en, int) else "")
        run, pos = item.get("RunTimeTicks"), play.get("PositionTicks")
        progress = round(min(1.0, max(0.0, pos / run)), 4) if isinstance(run, int) and run > 0 and isinstance(pos, int) else None
        out.append({"user": str(s.get("UserName") or "Someone"),
                    "title": str(item.get("Name") or series or "Something"),
                    "subtitle": subtitle, "method": method, "paused": bool(play.get("IsPaused")),
                    "device": str(s.get("DeviceName") or s.get("Client") or ""), "progress": progress})
    return {"streams": out}


def _disk_kind(device, mount):
    base = re.sub(r"p?\d+$", "", os.path.basename(device or "")) or ""
    try:
        with open(f"/sys/block/{base}/queue/rotational") as f:
            return "HDD" if f.read().strip() == "1" else "SSD"
    except OSError:
        return "HDD" if re.search(r"/(media|mnt)/", mount or "") else "SSD"


def health_disks():
    """SSD/HDD usage. Uses psutil when available (same source as the Vitals page), with a / fallback."""
    disks, seen = [], set()
    try:
        import psutil
        for part in psutil.disk_partitions():
            if part.fstype in ("squashfs", "vfat") or part.device.startswith("/dev/loop") or part.mountpoint in seen:
                continue
            try: u = psutil.disk_usage(part.mountpoint)
            except OSError: continue
            seen.add(part.mountpoint)
            disks.append({"mount": part.mountpoint, "kind": _disk_kind(part.device, part.mountpoint),
                          "used": u.used, "total": u.total, "pct": round(u.percent, 1)})
    except ImportError:
        pass
    if not disks:
        import shutil
        u = shutil.disk_usage("/")
        disks.append({"mount": "/", "kind": "SSD", "used": u.used, "total": u.total,
                      "pct": round(u.used / u.total * 100, 1) if u.total else 0})
    return {"disks": disks}


def health_sources(timeout=HEALTH_TIMEOUT):
    return {
        "services": lambda: health_services(timeout),
        "downloads": lambda: health_downloads(timeout),
        "radarr": lambda: arr_queue("radarr", timeout),
        "sonarr": lambda: arr_queue("tv-sonarr", timeout),
        "jellyfin": lambda: jellyfin_streams(timeout),
        "disks": health_disks,
        "vpn": vpn_health,
        "agent": lambda: agent_health(timeout),
    }


def _health_gather(sources, timeout):
    """Run every source in its own daemon thread, then wait at most `timeout` for all of them together. A source
    that errors or is still running is reported as unavailable, never as a failed call."""
    out = {}

    def run(key, fn):
        try: out[key] = ("ok", fn())
        except Exception as e: out[key] = ("error", type(e).__name__)

    threads = []
    for key, fn in sources.items():
        t = threading.Thread(target=run, args=(key, fn), daemon=True, name=f"health-{key}")
        t.start()
        threads.append((key, t))
    deadline = time.monotonic() + max(0.05, timeout)
    for key, t in threads:
        t.join(max(0.0, deadline - time.monotonic()))
    return dict(out)


def _health_section(raw, key):
    if key not in raw: return {"available": False, "error": "timeout"}
    ok, value = raw[key]
    if ok != "ok": return {"available": False, "error": value}
    return {"available": True, **(value or {})}


_HEALTH_CACHE_TTL = 3.0
_HEALTH_CACHE_LOCK = threading.Lock()
_HEALTH_CACHE_TS = 0.0
_HEALTH_CACHE_VALUE = None
_HEALTH_INFLIGHT_EVENT = None


def invalidate_health_cache():
    global _HEALTH_CACHE_TS, _HEALTH_CACHE_VALUE
    with _HEALTH_CACHE_LOCK:
        _HEALTH_CACHE_TS = 0.0
        _HEALTH_CACHE_VALUE = None


def health_report(sources=None, timeout=HEALTH_TIMEOUT):
    if sources is not None or timeout != HEALTH_TIMEOUT:
        return _health_report_uncached(sources=sources, timeout=timeout)

    global _HEALTH_CACHE_TS, _HEALTH_CACHE_VALUE, _HEALTH_INFLIGHT_EVENT
    now = time.monotonic()
    wait_event = None
    with _HEALTH_CACHE_LOCK:
        if _HEALTH_CACHE_VALUE is not None and (now - _HEALTH_CACHE_TS) < _HEALTH_CACHE_TTL:
            return _HEALTH_CACHE_VALUE
        if _HEALTH_INFLIGHT_EVENT is not None:
            wait_event = _HEALTH_INFLIGHT_EVENT
        else:
            _HEALTH_INFLIGHT_EVENT = threading.Event()
            my_event = _HEALTH_INFLIGHT_EVENT

    if wait_event is not None:
        wait_event.wait(timeout=max(0.5, float(timeout) + 1.0))
        with _HEALTH_CACHE_LOCK:
            if _HEALTH_CACHE_VALUE is not None:
                return _HEALTH_CACHE_VALUE
        return _health_report_uncached(sources=None, timeout=timeout)

    try:
        report = _health_report_uncached(sources=None, timeout=timeout)
        with _HEALTH_CACHE_LOCK:
            _HEALTH_CACHE_VALUE = report
            _HEALTH_CACHE_TS = time.monotonic()
        return report
    finally:
        with _HEALTH_CACHE_LOCK:
            if _HEALTH_INFLIGHT_EVENT is my_event:
                _HEALTH_INFLIGHT_EVENT = None
            my_event.set()


def _health_report_uncached(sources=None, timeout=HEALTH_TIMEOUT):
    raw = _health_gather(sources if sources is not None else health_sources(timeout), timeout)
    services = _health_section(raw, "services")
    downloads = _health_section(raw, "downloads")
    radarr = _health_section(raw, "radarr")
    sonarr = _health_section(raw, "sonarr")
    jellyfin = _health_section(raw, "jellyfin")
    disks = _health_section(raw, "disks")
    vpn = _health_section(raw, "vpn")
    agent = _health_section(raw, "agent")

    if services["available"]:
        counts = {"running": 0, "failed": 0, "inactive": 0, "other": 0}
        for s in services.get("units") or []:
            a = s.get("active")
            counts["running" if a == "active" else "failed" if a == "failed"
                   else "inactive" if a == "inactive" else "other"] += 1
        services["counts"] = counts

    problems = []

    def source_problem(label, section):
        if not section["available"]:
            problems.append({"kind": "source", "severity": "warn", "title": f"{label} unavailable",
                             "detail": section.get("error") or "no answer"})

    source_problem("Services", services)
    source_problem("Downloads", downloads)
    source_problem("Radarr", radarr)
    source_problem("Sonarr", sonarr)
    source_problem("Jellyfin", jellyfin)
    source_problem("Disks", disks)
    if "vpn" in raw:
        source_problem("VPN", vpn)
        if vpn["available"] and vpn.get("enabled") and not vpn.get("tunnel_up"):
            problems.append({"kind": "vpn", "severity": "warn", "title": "Torrent VPN is down",
                             "detail": vpn.get("last_error") or "qBittorrent is not routed through Proton"})
    if "agent" in raw and not agent["available"] and agent.get("error"):
        source_problem("Agent", agent)

    if services["available"]:
        for s in services.get("units") or []:
            if not watched_service(s) or s.get("active") == "active": continue
            a = s.get("active") or "inactive"
            problems.append({"kind": "service", "unit": s.get("unit"),
                             "severity": "bad" if a == "failed" else "warn",
                             "title": f"{service_name(s.get('unit'))} is {a}",
                             "detail": s.get("description") or s.get("sub") or ""})

    if downloads["available"]:
        if downloads.get("qbt") in ("down", "auth"):
            problems.append({"kind": "downloads", "severity": "warn", "title": "qBittorrent unavailable",
                             "detail": "sign-in failed" if downloads.get("qbt") == "auth" else "not answering"})
        if downloads.get("stalled"):
            n = downloads["stalled"]
            names = ", ".join(x for x in downloads.get("stalled_items") or [] if x)
            problems.append({"kind": "stalled", "severity": "warn",
                             "title": f"{n} stalled download{'s' if n != 1 else ''}",
                             "detail": names})

    for label, section in (("Radarr", radarr), ("Sonarr", sonarr)):
        if not section["available"] or not section.get("needs_action"): continue
        n = section["needs_action"]
        first = (section.get("items") or [{}])[0]
        detail = " · ".join(x for x in (first.get("title"), first.get("reason")) if x)
        problems.append({"kind": "arr", "severity": "bad" if n > 0 else "warn",
                         "title": f"{label}: {n} need{'s' if n == 1 else ''} manual action",
                         "detail": detail})

    if disks["available"]:
        for d in disks.get("disks") or []:
            total, used = d.get("total") or 0, d.get("used") or 0
            if total and (total - used) / total < 0.10:
                problems.append({"kind": "disk", "severity": "bad",
                                 "title": f"{d.get('kind') or 'Disk'} under 10% free",
                                 "detail": f"{d.get('mount')}: {human_size(total - used)} free of {human_size(total)}"})

    return {"ts": int(time.time()), "problems": problems, "services": services, "downloads": downloads,
            "radarr": radarr, "sonarr": sonarr, "jellyfin": jellyfin, "disks": disks, "vpn": vpn,
            "agent": agent}


# ---------------------------------------------------------------- app crash reports

class Crashes:
    """Crash reports the app uploads on its next start (POST /pc/api/crash): a Java/JS stack it wrote itself, or
    Android's ApplicationExitInfo for a native crash or ANR (with the tombstone / trace when Android has one).
    Kept as DATA_DIR/crashes/<time>-<kind>-<id>.json (+ .trace, the raw tombstone protobuf or ANR text; `strings`
    shows the backtrace), mode 600, newest KEEP only. GET /pc/api/crash lists them (no traces)."""
    KEEP = 30
    KINDS = {"java", "js", "native", "anr", "other"}
    MAX_TRACE = 1024 * 1024

    def __init__(self, data_dir=DATA_DIR):
        self.dir = os.path.join(data_dir, "crashes")
        self.lock = threading.Lock()

    def store(self, b):
        kind = str(b.get("kind") or "other")
        if kind not in self.KINDS: kind = "other"
        try: ts = float(b.get("ts") or time.time())
        except (TypeError, ValueError): ts = time.time()
        trace = None
        if b.get("trace_b64"):
            try: trace = base64.b64decode(str(b["trace_b64"]), validate=True)
            except ValueError: return 400, {"error": "trace_b64 is not base64"}
            if len(trace) > self.MAX_TRACE: trace = trace[:self.MAX_TRACE]
        rec = {"kind": kind, "ts": ts, "received": time.time(),
               "app": clip(b.get("app") or "", 40), "device": clip(b.get("device") or "", 80),
               "android": clip(b.get("android") or "", 20), "reason": clip(b.get("reason") or "", 200),
               "where": clip(b.get("where") or "", 200), "text": str(b.get("text") or "")[:200_000],
               "trace_bytes": len(trace) if trace else 0}
        name = time.strftime("%Y%m%d-%H%M%S", time.localtime(ts)) + f"-{kind}-{secrets.token_hex(3)}"
        with self.lock:
            os.makedirs(self.dir, mode=0o700, exist_ok=True)
            for ext, data in ((".json", json.dumps(rec, indent=1).encode()), (".trace", trace)):
                if data is None: continue
                fd = os.open(os.path.join(self.dir, name + ext), os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
                with os.fdopen(fd, "wb") as f: f.write(data)
            self.prune()
        print(f"pc-api: crash report {name} ({rec['app']}, {rec['reason'] or kind})", flush=True)
        return 200, {"ok": True, "id": name}

    def prune(self):
        names = sorted({f.rsplit(".", 1)[0] for f in os.listdir(self.dir) if f.endswith(".json")})
        for old in names[:-self.KEEP]:
            for ext in (".json", ".trace"):
                try: os.remove(os.path.join(self.dir, old + ext))
                except FileNotFoundError: pass

    def list(self):
        out = []
        try: files = sorted((f for f in os.listdir(self.dir) if f.endswith(".json")), reverse=True)
        except FileNotFoundError: files = []
        for f in files:
            r = load_json(os.path.join(self.dir, f), None)
            if r: out.append({**{k: r.get(k) for k in ("kind", "ts", "app", "reason", "where", "trace_bytes")},
                              "id": f[:-5], "head": (r.get("text") or "").splitlines()[:3]})
        return out


CRASHES = Crashes()


# ---------------------------------------------------------------- Apex fitness SQLite snapshots (/pc/api/apex/*)

class ApexSync:
    """Stores validated SQLite snapshots uploaded by the Apex fitness app (POST /pc/api/apex/sync).

    Snapshots live in APEX_DATA_DIR/snapshots/apex-<UTC timestamp>.db (newest KEEP retained),
    APEX_DATA_DIR/apex.db is atomically updated to point at the latest snapshot, and
    APEX_DATA_DIR/meta.json tracks receivedAt, sizeBytes, clientTime, appVersion, and sha256.
    """

    KEEP = 10

    def __init__(self, data_dir=None):
        self._data_dir = data_dir
        self.lock = threading.Lock()
        self._ops_store = None
        self._ops_store_dir = None

    @property
    def data_dir(self):
        return self._data_dir if self._data_dir is not None else APEX_DATA_DIR

    @property
    def snapshots_dir(self):
        return os.path.join(self.data_dir, "snapshots")

    @property
    def db_link_path(self):
        return os.path.join(self.data_dir, "apex.db")

    @property
    def meta_path(self):
        return os.path.join(self.data_dir, "meta.json")

    @property
    def ops(self):
        cur_dir = self.data_dir
        if self._ops_store is None or self._ops_store_dir != cur_dir:
            self._ops_store = apex_ops_mod.ApexOpsStore(data_dir=cur_dir)
            self._ops_store_dir = cur_dir
        return self._ops_store

    def _validate_sqlite(self, tmp_path):
        uri = f"file:{urllib.parse.quote(tmp_path)}?mode=ro&immutable=1"
        conn = None
        try:
            conn = sqlite3.connect(uri, uri=True, timeout=5.0)
            conn.execute("PRAGMA query_only = ON")
            rows = conn.execute("PRAGMA quick_check").fetchall()
            if rows != [("ok",)]:
                return f"sqlite quick_check failed: {rows[:3]}"
            tables = {
                row[0]
                for row in conn.execute(
                    "SELECT name FROM sqlite_master WHERE type = 'table'"
                ).fetchall()
            }
            missing = sorted(APEX_REQUIRED_TABLES - tables)
            if missing:
                return f"missing required Apex tables: {', '.join(missing)}"
            return None
        except sqlite3.Error as e:
            return f"invalid SQLite database: {e}"
        finally:
            if conn is not None:
                try:
                    conn.close()
                except Exception:
                    pass

    def _write_meta(self, meta):
        os.makedirs(self.data_dir, mode=0o700, exist_ok=True)
        tmp_meta = os.path.join(self.data_dir, f".meta-{secrets.token_hex(6)}.json.tmp")
        fd = os.open(tmp_meta, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        try:
            with os.fdopen(fd, "w", encoding="utf-8") as f:
                json.dump(meta, f, indent=2)
                f.write("\n")
                f.flush()
                os.fsync(f.fileno())
            os.replace(tmp_meta, self.meta_path)
        except Exception:
            try:
                os.remove(tmp_meta)
            except OSError:
                pass
            raise

    def _update_latest_link(self, snap_name):
        tmp_link = os.path.join(self.data_dir, f".apex.db.{secrets.token_hex(6)}.tmp")
        target = os.path.join("snapshots", snap_name)
        try:
            os.symlink(target, tmp_link)
            os.replace(tmp_link, self.db_link_path)
        except Exception:
            try:
                os.remove(tmp_link)
            except OSError:
                pass
            raise

    def _prune(self, keep_name=None):
        try:
            names = sorted(
                f for f in os.listdir(self.snapshots_dir)
                if f.startswith("apex-") and f.endswith(".db")
            )
        except FileNotFoundError:
            return
        if len(names) <= self.KEEP:
            return
        for old in names[:-self.KEEP]:
            if keep_name and old == keep_name:
                continue
            try:
                os.remove(os.path.join(self.snapshots_dir, old))
            except FileNotFoundError:
                pass

    def status(self):
        meta = load_json(self.meta_path, None)
        ops_counts = self.ops.counts()
        if not isinstance(meta, dict):
            return 200, {
                "receivedAt": None,
                "sizeBytes": None,
                "clientTime": None,
                "appVersion": None,
                "sha256": None,
                "pendingOpsCount": ops_counts["pending"],
                "opsCounts": ops_counts,
            }
        return 200, {
            **meta,
            "pendingOpsCount": ops_counts["pending"],
            "opsCounts": ops_counts,
        }

    def ingest_stream(self, rfile, content_length, client_time=None, app_version=None, content_encoding=None):
        """Read raw or gzip-compressed SQLite bytes from rfile, validate, dedupe, and store atomically."""
        encoding = (content_encoding or "").strip().lower()
        if encoding not in ("", "identity", "gzip"):
            return 415, {"error": f"unsupported Content-Encoding: {encoding}"}, False
        is_gzip = encoding == "gzip"

        os.makedirs(self.snapshots_dir, mode=0o700, exist_ok=True)
        tmp_path = None
        hasher = hashlib.sha256()
        total_read = 0
        total_written = 0
        header = bytearray()
        drained = True
        decompressor = zlib.decompressobj(16 + zlib.MAX_WBITS) if is_gzip else None
        try:
            fd, tmp_path = tempfile.mkstemp(prefix=".tmp-apex-", suffix=".db", dir=self.snapshots_dir)
            try:
                os.chmod(tmp_path, 0o600)
            except OSError:
                pass
            with os.fdopen(fd, "wb") as f:
                remaining = content_length
                while remaining > 0:
                    chunk = rfile.read(min(remaining, 256 * 1024))
                    if not chunk:
                        break
                    total_read += len(chunk)
                    remaining -= len(chunk)
                    if total_read > APEX_MAX_UPLOAD_BYTES:
                        drained = False
                        return 413, {"error": "payload too large"}, drained

                    if decompressor is not None:
                        try:
                            max_out = APEX_MAX_UPLOAD_BYTES - total_written + 1
                            out_chunk = decompressor.decompress(chunk, max_out)
                        except zlib.error as e:
                            if 0 < remaining <= 256 * 1024:
                                rfile.read(remaining)
                            elif remaining > 256 * 1024:
                                drained = False
                            return 400, {"error": f"invalid gzip payload: {e}"}, drained
                        if len(out_chunk) > APEX_MAX_UPLOAD_BYTES - total_written or decompressor.unconsumed_tail:
                            drained = False
                            return 413, {"error": "decompressed payload too large"}, drained
                    else:
                        out_chunk = chunk

                    if out_chunk:
                        total_written += len(out_chunk)
                        if total_written > APEX_MAX_UPLOAD_BYTES:
                            drained = False
                            return 413, {"error": "payload too large"}, drained
                        if len(header) < len(APEX_SQLITE_MAGIC):
                            need = len(APEX_SQLITE_MAGIC) - len(header)
                            header.extend(out_chunk[:need])
                            if len(header) == len(APEX_SQLITE_MAGIC) and bytes(header) != APEX_SQLITE_MAGIC:
                                if 0 < remaining <= 256 * 1024:
                                    rfile.read(remaining)
                                elif remaining > 256 * 1024:
                                    drained = False
                                return 400, {"error": "invalid SQLite header"}, drained
                        hasher.update(out_chunk)
                        f.write(out_chunk)

                if total_read != content_length:
                    return 400, {"error": "incomplete request body"}, False

                if decompressor is not None:
                    try:
                        max_out = APEX_MAX_UPLOAD_BYTES - total_written + 1
                        tail = decompressor.flush(max_out)
                    except zlib.error as e:
                        return 400, {"error": f"invalid gzip payload: {e}"}, True
                    if not decompressor.eof:
                        return 400, {"error": "incomplete gzip payload"}, True
                    if tail:
                        if len(tail) > APEX_MAX_UPLOAD_BYTES - total_written:
                            return 413, {"error": "decompressed payload too large"}, True
                        total_written += len(tail)
                        if len(header) < len(APEX_SQLITE_MAGIC):
                            need = len(APEX_SQLITE_MAGIC) - len(header)
                            header.extend(tail[:need])
                        hasher.update(tail)
                        f.write(tail)

                f.flush()
                os.fsync(f.fileno())

            if len(header) < len(APEX_SQLITE_MAGIC) or bytes(header) != APEX_SQLITE_MAGIC:
                return 400, {"error": "invalid SQLite header"}, True

            err = self._validate_sqlite(tmp_path)
            if err:
                return 400, {"error": err}, True

            digest = hasher.hexdigest()
            now = datetime.datetime.now(datetime.timezone.utc)
            received_at = now.isoformat(timespec="milliseconds").replace("+00:00", "Z")
            clean_client_time = clip(client_time, 128) if client_time else None
            clean_app_version = clip(app_version, 64) if app_version else None

            with self.lock:
                existing = load_json(self.meta_path, None)
                if (
                    isinstance(existing, dict)
                    and existing.get("sha256") == digest
                    and os.path.exists(self.db_link_path)
                ):
                    meta = {
                        "receivedAt": received_at,
                        "sizeBytes": total_written,
                        "clientTime": clean_client_time if clean_client_time is not None else existing.get("clientTime"),
                        "appVersion": clean_app_version if clean_app_version is not None else existing.get("appVersion"),
                        "sha256": digest,
                    }
                    self._write_meta(meta)
                    pending_cnt = self.ops.counts()["pending"]
                    return 200, {
                        "ok": True,
                        "receivedAt": received_at,
                        "sizeBytes": total_written,
                        "pendingOpsCount": pending_cnt,
                    }, True

                snap_name = f"apex-{now.strftime('%Y%m%dT%H%M%S_%fZ')}.db"
                snap_path = os.path.join(self.snapshots_dir, snap_name)
                os.replace(tmp_path, snap_path)
                tmp_path = None
                self._update_latest_link(snap_name)
                self._prune(keep_name=snap_name)
                meta = {
                    "receivedAt": received_at,
                    "sizeBytes": total_written,
                    "clientTime": clean_client_time,
                    "appVersion": clean_app_version,
                    "sha256": digest,
                }
                self._write_meta(meta)
                pending_cnt = self.ops.counts()["pending"]
                return 200, {
                    "ok": True,
                    "receivedAt": received_at,
                    "sizeBytes": total_written,
                    "pendingOpsCount": pending_cnt,
                }, True
        finally:
            if tmp_path is not None:
                try:
                    os.remove(tmp_path)
                except OSError:
                    pass


APEX_SYNC = ApexSync()


# ---------------------------------------------------------------- routes

# key -> (name, icon, subtitle, kind). Keys: ":<port>" for non-443 ports, the backend port for "/" on 443,
# otherwise the path. kind "api" = backend endpoint used by another page (e.g. the Cat cams page), not a page
# you'd open yourself: hidden from the app's Routes list unless routes.json says otherwise.
KNOWN = {
    "1984": ("Cameras", "cctv", "go2rtc live streams", "page"),
    "/cams/": ("Cat cams", "cat", "Camera wall", "page"),
    "/detect": ("Cat detector", "eye-outline", "Cat cams backend: detections", "api"),
    "/music": ("Cat music", "music", "Cat cams backend: speaker audio", "api"),
    "/ptz": ("Pan / tilt", "arrow-all", "Cat cams backend: camera movement", "api"),
    "/rec": ("Recordings", "record-rec", "Cat cams backend: recordings", "api"),
    "/vitals": ("Vitals", "heart-pulse", "Laptop vitals API (app)", "api"),
    ":5055": ("Seerr", "movie-search-outline", "Requests", "page"),
    ":6767": ("Bazarr", "subtitles-outline", "Subtitles", "page"),
    ":7878": ("Radarr", "filmstrip", "Movies", "page"),
    ":8989": ("Sonarr", "television-classic", "TV shows", "page"),
    ":8096": ("Jellyfin", "play-box-multiple-outline", "Media server", "page"),
    ":8920": ("Jellyfin", "play-box-multiple-outline", "Media server", "page"),
    ":8925": ("Watch Together Transcoder", "video-outline", "Watch Together backend API", "api"),
    ":9696": ("Prowlarr", "radar", "Indexers", "page"),
    ":8080": ("qBittorrent", "download-outline", "Torrents", "page"),
}
# Real pages you just don't want as tiles (KNOWN keys). The tailscale serve routes stay up; this only hides the
# cards. routes.json {"<key>": {"hidden": false}} shows one again.
HIDDEN = {"1984", ":5055", ":6767", ":7878", ":8989"}  # Cameras (go2rtc), Seerr, Bazarr, Radarr, Sonarr
# Tiles for apps that aren't `tailscale serve` routes: key -> (name, icon, subtitle, android package, port).
# The app launches the package; without it (or on builds before 1.5.2) it opens https://<tailnet host>:<port>/.
APPS = {"jellyfin": ("Jellyfin", "play-box-multiple-outline", "Movies & TV (opens the app)", "org.jellyfin.mobile", 8920)}
ROUTES_CONF = os.path.join(CONF_DIR, "routes.json")
_serve_cache = [0.0, None]


def serve_status():
    if time.time() - _serve_cache[0] < 10 and _serve_cache[1] is not None:
        return _serve_cache[1]
    p = subprocess.run(["tailscale", "serve", "status", "--json"], capture_output=True, timeout=10)
    d = json.loads(p.stdout or b"{}")
    _serve_cache[:] = [time.time(), d]
    return d


def build_routes(status, overrides):
    """tailscale serve status JSON -> route cards. overrides (routes.json) is keyed by the path for :443
    routes, or ":<port>" for other ports: {"name","icon","subtitle","kind","hidden"}; read on every call, so
    hiding a new API-only route needs no restart and no app rebuild."""
    out = []
    for hostport, web in (status.get("Web") or {}).items():
        host, _, port = hostport.rpartition(":")
        for path, h in (web.get("Handlers") or {}).items():
            if path.rstrip("/") == "/pc": continue
            target = h.get("Proxy") or h.get("Path") or h.get("Text") or ""
            url = f"https://{host}{'' if port == '443' else ':' + port}{path}"
            m = re.search(r":(\d+)", h.get("Proxy", ""))
            backend_port = m.group(1) if m else None
            if port != "443": key = ":" + port
            elif path == "/" and backend_port: key = backend_port
            else: key = path if path in KNOWN else path.rstrip("/")
            name, icon, sub, kind = KNOWN.get(key) or KNOWN.get(path) or (
                path.strip("/").replace("-", " ").title() or f"Port {port}", "web", "", "page")
            okey = path if port == "443" else ":" + port
            o = overrides.get(okey) or overrides.get(okey.rstrip("/")) or {}
            if not isinstance(o, dict): o = {}
            kind = o.get("kind", kind)
            out.append({"id": f"{port}{path}", "name": o.get("name", name), "icon": o.get("icon", icon),
                        "subtitle": o.get("subtitle", sub), "url": url, "path": path, "port": int(port),
                        "target": target, "kind": kind, "hidden": bool(o.get("hidden", kind == "api" or key in HIDDEN))})
    host = next((hp.rpartition(":")[0] for hp in (status.get("Web") or {})), None)
    for key, (name, icon, sub, pkg, port) in APPS.items():
        o = overrides.get(key) if isinstance(overrides.get(key), dict) else {}
        if not host: continue
        existing = next((r for r in out if r["port"] == port), None)
        if existing is not None:
            port_o = overrides.get(f":{port}") if isinstance(overrides.get(f":{port}"), dict) else {}
            merged_o = {**port_o, **o}
            existing["name"] = merged_o.get("name", name)
            existing["icon"] = merged_o.get("icon", icon)
            existing["subtitle"] = merged_o.get("subtitle", sub)
            existing["kind"] = merged_o.get("kind", "app")
            existing["app"] = merged_o.get("app", pkg)
            if "url" in merged_o:
                existing["url"] = merged_o["url"]
            if "hidden" in merged_o:
                existing["hidden"] = bool(merged_o["hidden"])
            continue
        default_url = f"https://{host}:{port}/"
        if key == "jellyfin":
            pub = str(CONFIG.get("jellyfin_public_url") or "").strip()
            if pub:
                default_url = pub if pub.endswith("/") else pub + "/"
        out.append({"id": key, "name": o.get("name", name), "icon": o.get("icon", icon),
                    "subtitle": o.get("subtitle", sub), "url": o.get("url", default_url), "path": "/",
                    "port": port, "target": f"app:{pkg}", "kind": "app", "app": o.get("app", pkg),
                    "hidden": bool(o.get("hidden", False))})
    out.sort(key=lambda r: (r["port"] != 443, r["path"] == "/", r["name"].lower()))
    return out


def list_routes(include_hidden=False):
    routes = build_routes(serve_status(), load_json(ROUTES_CONF, {}))
    return routes if include_hidden else [r for r in routes if not r["hidden"]]


# ---------------------------------------------------------------- services

UNIT_RE = re.compile(r"^[A-Za-z0-9@._:-]+\.service$")


def own_units():
    units = []
    for p in sorted(glob.glob(os.path.join(UNIT_DIR, "*.service"))):
        name = os.path.basename(p)
        if "@." in name or not UNIT_RE.match(name): continue
        if os.path.islink(p) and os.path.realpath(p) == "/dev/null": continue   # masked
        units.append(name)
    return units


PROPS = ["Id", "Description", "ActiveState", "SubState", "UnitFileState", "ActiveEnterTimestamp",
         "ActiveEnterTimestampMonotonic", "MainPID", "MemoryCurrent", "NRestarts", "Type", "Result"]


def _service_since(block, now_wall=None, now_mono=None):
    """Derive active service start time from monotonic clock so pre-NTP boot timestamps don't skew uptime."""
    raw_mono = block.get("ActiveEnterTimestampMonotonic", "")
    if block.get("ActiveState") == "active" and raw_mono.isdigit():
        mono_us = int(raw_mono)
        if mono_us > 0:
            wall = time.time() if now_wall is None else now_wall
            mono = time.monotonic() if now_mono is None else now_mono
            elapsed = mono - (mono_us / 1_000_000.0)
            if elapsed >= 0:
                return time.strftime("%a %Y-%m-%d %H:%M:%S %Z", time.localtime(wall - elapsed))
    return block.get("ActiveEnterTimestamp")


_ORIG_SUBPROCESS_RUN = subprocess.run
_SERVICES_CACHE_TTL = 3.0
_SERVICES_CACHE_LOCK = threading.Lock()
_SERVICES_CACHE_TS = 0.0
_SERVICES_CACHE_VALUE = None
_SERVICES_INFLIGHT_EVENT = None
_KBD_LOCK_CACHE_LOCK = threading.Lock()
_KBD_LOCK_CACHE_TS = 0.0
_KBD_LOCK_CACHE_VALUE = None


def invalidate_services_cache():
    global _SERVICES_CACHE_TS, _SERVICES_CACHE_VALUE, _KBD_LOCK_CACHE_TS, _KBD_LOCK_CACHE_VALUE
    with _SERVICES_CACHE_LOCK:
        _SERVICES_CACHE_TS = 0.0
        _SERVICES_CACHE_VALUE = None
    with _KBD_LOCK_CACHE_LOCK:
        _KBD_LOCK_CACHE_TS = 0.0
        _KBD_LOCK_CACHE_VALUE = None


def _list_services_uncached(timeout=15):
    units = own_units()
    if not units: return []
    p = subprocess.run(["systemctl", "--user", "show", "--no-pager", "-p", ",".join(PROPS), *units],
                       capture_output=True, text=True, timeout=timeout)
    blocks, cur = [], {}
    for line in p.stdout.splitlines():
        if not line.strip():
            if cur: blocks.append(cur); cur = {}
            continue
        k, _, v = line.partition("=")
        cur[k] = v
    if cur: blocks.append(cur)
    timers = {os.path.basename(t)[:-6] for t in glob.glob(os.path.join(UNIT_DIR, "*.timer"))}
    now_wall, now_mono = time.time(), time.monotonic()
    out = []
    for b in blocks:
        mem = b.get("MemoryCurrent", "")
        out.append({
            "unit": b.get("Id"), "description": b.get("Description", ""), "active": b.get("ActiveState"),
            "sub": b.get("SubState"), "enabled": b.get("UnitFileState"),
            "since": _service_since(b, now_wall=now_wall, now_mono=now_mono),
            "pid": int(b.get("MainPID") or 0), "memory": int(mem) if mem.isdigit() else None,
            "restarts": int(b["NRestarts"]) if b.get("NRestarts", "").isdigit() else None,
            "type": b.get("Type"), "result": b.get("Result"),
            "timer": b.get("Id", "").removesuffix(".service") in timers,
        })
    return out


def list_services(timeout=15, force=False):
    # Bypass cache if tests monkeypatched subprocess.run or forced refresh
    if force or subprocess.run is not _ORIG_SUBPROCESS_RUN:
        return _list_services_uncached(timeout=timeout)

    global _SERVICES_CACHE_TS, _SERVICES_CACHE_VALUE, _SERVICES_INFLIGHT_EVENT
    now = time.monotonic()
    wait_event = None
    my_event = None
    with _SERVICES_CACHE_LOCK:
        if _SERVICES_CACHE_VALUE is not None and (now - _SERVICES_CACHE_TS) < _SERVICES_CACHE_TTL:
            return _SERVICES_CACHE_VALUE
        if _SERVICES_INFLIGHT_EVENT is not None:
            wait_event = _SERVICES_INFLIGHT_EVENT
        else:
            _SERVICES_INFLIGHT_EVENT = threading.Event()
            my_event = _SERVICES_INFLIGHT_EVENT

    if wait_event is not None:
        wait_event.wait(timeout=max(0.5, float(timeout) + 1.0))
        with _SERVICES_CACHE_LOCK:
            if _SERVICES_CACHE_VALUE is not None:
                return _SERVICES_CACHE_VALUE
        return _list_services_uncached(timeout=timeout)

    try:
        res = _list_services_uncached(timeout=timeout)
        with _SERVICES_CACHE_LOCK:
            _SERVICES_CACHE_VALUE = res
            _SERVICES_CACHE_TS = time.monotonic()
        return res
    finally:
        with _SERVICES_CACHE_LOCK:
            if _SERVICES_INFLIGHT_EVENT is my_event:
                _SERVICES_INFLIGHT_EVENT = None
            if my_event is not None:
                my_event.set()


PROTECTED_STOP_UNITS = {"pc-api.service"}


def service_action(unit, action):
    if action not in ("start", "stop", "restart"):
        return 400, {"error": "action must be start, stop, or restart"}
    if unit not in own_units():
        return 404, {"error": "not one of your user services"}
    if action == "stop" and unit in PROTECTED_STOP_UNITS:
        return 403, {"error": f"cannot stop {unit}"}
    p = subprocess.run(["systemctl", "--user", action, "--no-block", unit], capture_output=True, text=True,
                       timeout=15)
    if p.returncode:
        return 500, {"error": p.stderr.strip() or f"{action} failed"}
    invalidate_services_cache()
    invalidate_health_cache()
    _schedule_services_bus_publish(0.25)
    return 200, {"ok": True}


def restart_service(unit):
    return service_action(unit, "restart")


def service_logs(unit, n):
    if unit not in own_units(): return 404, {"error": "not one of your user services"}
    p = subprocess.run(["journalctl", "--user", "-u", unit, "-n", str(n), "--no-pager", "-o", "short-iso"],
                       capture_output=True, text=True, timeout=15)
    return 200, {"lines": p.stdout.splitlines()[-n:]}


class ServiceWatcher:
    """Watch enabled long-running user units via session D-Bus (`org.freedesktop.systemd1.Manager`)
    with graceful fallback to polling if D-Bus is unavailable.

    - Preserves `check(services)` 2-bad-check logic for direct callers and fallback mode.
    - In D-Bus mode: zero 60s `systemctl` subprocess forks! Uses a short debounce timer
      (`crash_debounce_s`) when a previously-active unit enters `failed`/`inactive` so normal
      restarts never false-alert while real crashes alert in seconds, and pushes live diffs
      into `EVENT_BUS` (`services` / `agent`).
    """

    def __init__(self, notify, list_fn=None, interval=60, checks=2,
                 dbus_watcher_factory=None, crash_debounce_s=10.0, on_change=None):
        self.notify = notify
        self.list_fn = list_fn or (lambda: list_services(timeout=15))
        self.interval, self.checks = interval, checks
        self.crash_debounce_s = max(0.05, float(crash_debounce_s))
        self.on_change = on_change
        self._dbus_factory = dbus_watcher_factory
        self._dbus_watcher = None
        self.state = {}
        self._pending_down_timers = {}
        self.lock = threading.Lock()
        self.stop = threading.Event()
        self._wake = threading.Event()
        self._own_units_cache = (0.0, set())

    def _is_own_unit(self, unit):
        now = time.monotonic()
        ts, units = self._own_units_cache
        if now - ts > 30.0 or not units:
            units = set(own_units())
            self._own_units_cache = (now, units)
        return unit in units

    def start(self):
        if self._dbus_watcher is None:
            factory = self._dbus_factory or (
                lambda cb: event_bus_mod.SystemdDbusWatcher(
                    cb,
                    unit_filter=self._is_own_unit,
                )
            )
            try:
                self._dbus_watcher = factory(self.on_dbus_unit_event)
                if self._dbus_watcher is not None:
                    self._dbus_watcher.start()
            except Exception as exc:
                print(f"service-watcher: D-Bus init failed, using poll fallback: {exc}", file=sys.stderr, flush=True)
                self._dbus_watcher = None
        threading.Thread(target=self.loop, daemon=True, name="service-watcher").start()
        return self

    def shutdown(self):
        self.stop.set()
        self._wake.set()
        with self.lock:
            timers = list(self._pending_down_timers.values())
            self._pending_down_timers.clear()
        for t in timers:
            try:
                t.cancel()
            except Exception:
                pass
        if self._dbus_watcher is not None:
            try:
                self._dbus_watcher.stop(timeout=2.0)
            except Exception:
                pass

    def _emit_change(self, unit=None):
        invalidate_services_cache()
        invalidate_health_cache()
        if unit == "pc-agent.service":
            try:
                EVENT_BUS.publish("agent", "agent", AGENT.status())
            except Exception:
                pass
        cb = self.on_change
        if cb is not None:
            try:
                cb()
            except Exception:
                pass
        else:
            _schedule_services_bus_publish(0.15)

    def _cancel_down_timer_locked(self, unit):
        t = self._pending_down_timers.pop(unit, None)
        if t is not None:
            try:
                t.cancel()
            except Exception:
                pass

    def _confirm_unit_down(self, unit):
        with self.lock:
            self._pending_down_timers.pop(unit, None)
        if self.stop.is_set():
            return
        try:
            services = self.list_fn()
        except Exception:
            return
        target = next((s for s in services if s.get("unit") == unit), None)
        if target is None or not watched_service(target):
            return
        name = service_name(unit)
        with self.lock:
            st = self.state.setdefault(unit, {"seen_active": False, "bad": 0, "alerted": False})
            if target.get("active") == "active":
                st["seen_active"], st["bad"] = True, 0
                if st["alerted"]:
                    st["alerted"] = False
                    self._send(f"{name} recovered", target.get("description") or "It is running again.")
                return
            if not st["seen_active"] or st["alerted"]:
                return
            st["bad"] = max(st["bad"] + 1, self.checks)
            st["alerted"] = True
            self._send(
                f"{name} is {target.get('active') or 'inactive'}",
                target.get("description") or "The unit is not running.",
            )

    def on_dbus_unit_event(self, unit, active_state, sub_state):
        """Handle real-time systemd session D-Bus PropertiesChanged signal (never forks systemctl)."""
        if not unit or active_state is None:
            return
        self._emit_change(unit=unit)

        name = service_name(unit)
        with self.lock:
            st = self.state.setdefault(unit, {"seen_active": False, "bad": 0, "alerted": False})
            if active_state == "active":
                self._cancel_down_timer_locked(unit)
                st["seen_active"], st["bad"] = True, 0
                if st["alerted"]:
                    st["alerted"] = False
                    self._send(f"{name} recovered", "It is running again.")
                return
            if active_state in ("failed", "inactive") and st["seen_active"] and not st["alerted"]:
                if unit not in self._pending_down_timers:
                    t = threading.Timer(self.crash_debounce_s, self._confirm_unit_down, args=(unit,))
                    t.daemon = True
                    self._pending_down_timers[unit] = t
                    t.start()

    def loop(self):
        # One initial check seeds `seen_active` for all watched services.
        try:
            self.check()
        except Exception as e:
            print(f"service-watcher: {type(e).__name__}: {e}", file=sys.stderr, flush=True)

        while not self.stop.is_set():
            dbus_ok = bool(self._dbus_watcher is not None and self._dbus_watcher.is_connected)
            if dbus_ok:
                # D-Bus signals handle everything with 0 forks; only re-verify connectivity slowly if woken.
                self._wake.wait(timeout=300.0)
                self._wake.clear()
                continue
            # D-Bus not yet connected or temporarily lost: poll until it comes up.
            if self.stop.wait(self.interval):
                return
            if self._dbus_watcher is not None and self._dbus_watcher.is_connected:
                continue
            try:
                self.check()
            except Exception as e:
                print(f"service-watcher: {type(e).__name__}: {e}", file=sys.stderr, flush=True)

    def _send(self, title, body):
        fn = getattr(self.notify, "send_async", None) or getattr(self.notify, "send", None)
        if fn: fn("service_down", title, body)

    def check(self, services=None):
        services = self.list_fn() if services is None else services
        with self.lock:
            for s in services:
                if not watched_service(s): continue
                unit = s.get("unit")
                if not unit: continue
                st = self.state.setdefault(unit, {"seen_active": False, "bad": 0, "alerted": False})
                name = service_name(unit)
                if s.get("active") == "active":
                    self._cancel_down_timer_locked(unit)
                    st["seen_active"], st["bad"] = True, 0
                    if st["alerted"]:
                        st["alerted"] = False
                        self._send(f"{name} recovered", s.get("description") or "It is running again.")
                    continue
                if not st["seen_active"]: continue
                st["bad"] += 1
                if st["bad"] >= self.checks and not st["alerted"]:
                    st["alerted"] = True
                    self._send(f"{name} is {s.get('active') or 'inactive'}",
                               s.get("description") or "The unit is not running.")


# ---------------------------------------------------------------- APK

def apk_info():
    meta = load_json(os.path.join(DATA_DIR, "app.json"), None)
    if not meta or not os.path.exists(os.path.join(DATA_DIR, "app.apk")): return None
    return meta


# ---------------------------------------------------------------- round 4 features

QBT_ADD_CATEGORY = "qwen"
SEERR_URL = os.environ.get("PCAPI_SEERR_URL", CONFIG.get("seerr_url_local") or "http://127.0.0.1:5055").rstrip("/")
SEERR_SETTINGS = os.environ.get("PCAPI_SEERR_SETTINGS", os.path.join(HOME, ".config", "seerr", "settings.json"))
KBD_LOCK_UNIT = "kbd-lock.service"

ALL_TORRENT_STATE = {
    **DL_STATE,
    "stoppedDL": "paused", "pausedDL": "paused",
    "stoppedUP": "stopped", "pausedUP": "stopped",
    "uploading": "seeding", "forcedUP": "seeding", "stalledUP": "seeding",
    "queuedUP": "seeding", "checkingUP": "checking",
    "error": "error", "missingFiles": "error",
}
PAUSED_RAW_STATES = {"stoppedDL", "pausedDL", "stoppedUP", "pausedUP"}
LETTERBOXD_HOSTS = {"letterboxd.com", "www.letterboxd.com", "boxd.it"}


def _qbt_invalidate_cache():
    if DOWNLOADS is not None:
        with DOWNLOADS.lock:
            DOWNLOADS.cache = (0.0, None)


def downloads_all(dl=None, timeout=8):
    """All qBittorrent torrents (active, paused, seeding, stopped, error) + Arr queues."""
    dl = DOWNLOADS if dl is None else dl

    def _fetch_arr(cat):
        try:
            return {"available": True, **arr_queue(cat, timeout=3)}
        except Exception as e:
            return {"available": False, "error": type(e).__name__}

    f_radarr = http_pool_mod.SHARED_EXECUTOR.submit(_fetch_arr, "radarr")
    f_sonarr = http_pool_mod.SHARED_EXECUTOR.submit(_fetch_arr, "tv-sonarr")

    try:
        items = dl.qbt("torrents/info", timeout=timeout, filter="all", sort="added_on")
        st = "ok"
    except PermissionError:
        items, st = [], "auth"
    except (OSError, ValueError):
        items, st = [], "down"
    items = [t for t in (items if isinstance(items, list) else []) if isinstance(t, dict)]
    missing = {t.get("category") for t in items if t.get("category") in dl.arr
               and str(t.get("hash", "")).upper() not in dl.titles}
    for cat in missing:
        if time.time() - dl.arr_at.get(cat, 0) < 30:
            continue
        dl.arr_at[cat] = time.time()
        for h, title in dl.arr_lookup(cat, timeout=timeout).items():
            if h not in dl.titles:
                dl.remember(h, title)
    out = []
    for t in items:
        h = str(t.get("hash", "")).upper()
        size, done = int(t.get("size") or 0), int(t.get("completed") or 0)
        eta = int(t.get("eta") or 0)
        raw_state = str(t.get("state") or "")
        state = ALL_TORRENT_STATE.get(raw_state, raw_state or "unknown")
        if state == "downloading" and int(t.get("dlspeed") or 0) == 0:
            state = "stalled"
        out.append({
            "hash": h.lower(),
            "id": h[:16].lower(),
            "name": dl.titles.get(h) or release_title(t.get("name")),
            "torrent": clip(t.get("name"), 200),
            "category": str(t.get("category") or ""),
            "state": state,
            "raw_state": raw_state,
            "paused": raw_state in PAUSED_RAW_STATES,
            "progress": round(min(1.0, max(0.0, float(t.get("progress") or 0))), 4),
            "speed": int(t.get("dlspeed") or 0),
            "upspeed": int(t.get("upspeed") or 0),
            "eta": eta if state in ("downloading", "stalled", "metadata") and 0 < eta < 8640000 else None,
            "size": size,
            "done": min(done, size) if size else done,
            "seeds": int(t.get("num_seeds") or 0),
            "ratio": round(float(t.get("ratio") or 0), 2),
            "added": int(t.get("added_on") or 0),
        })
    rank = {"downloading": 0, "stalled": 1, "metadata": 2, "checking": 3, "moving": 3,
            "queued": 4, "paused": 5, "error": 6, "seeding": 7, "stopped": 8}
    out.sort(key=lambda d: (rank.get(d["state"], 9), -d["added"]))
    active = [d for d in out if d["raw_state"] in DL_STATE]
    sized = [d for d in active if d["size"] > 0]
    etas = [d["eta"] for d in active if d["eta"]]
    total = {
        "count": len(out),
        "active": len(active),
        "downloading": sum(d["state"] == "downloading" for d in active),
        "progress": round(sum(d["done"] for d in sized) / sum(d["size"] for d in sized), 4) if sized else None,
        "speed": sum(d["speed"] for d in out),
        "upspeed": sum(d["upspeed"] for d in out),
        "eta": max(etas) if etas else None,
    }
    arr_res = {"radarr": f_radarr.result(), "sonarr": f_sonarr.result()}
    return {"qbt": st, "torrents": out, "total": total,
            "radarr": arr_res["radarr"], "sonarr": arr_res["sonarr"], "ts": int(time.time())}


def downloads_action(action, body, dl=None):
    dl = DOWNLOADS if dl is None else dl
    h = str(body.get("hash") or "").strip()
    if not HASH_RE.match(h):
        return 400, {"error": "invalid torrent hash"}
    try:
        if action == "pause":
            dl.qbt("torrents/stop", hashes=h.lower())
        elif action == "resume":
            dl.qbt("torrents/start", hashes=h.lower())
        elif action == "delete":
            del_files = "true" if bool(body.get("delete_files")) else "false"
            dl.qbt("torrents/delete", hashes=h.lower(), deleteFiles=del_files)
        else:
            return 400, {"error": "unknown action"}
    except (OSError, ValueError, PermissionError) as e:
        return 502, {"error": clip(f"qBittorrent {action} failed: {e}", 240)}
    _qbt_invalidate_cache()
    if DOWNLOADS_PUBLISHER is not None:
        DOWNLOADS_PUBLISHER.notify_activity(arm_seconds=30.0)
    return 200, {"ok": True}


def downloads_add_magnet(body, dl=None, notify=None):
    dl = DOWNLOADS if dl is None else dl
    notify = NOTIFY if notify is None else notify
    uri = str(body.get("uri") or "").strip()
    if not uri.lower().startswith("magnet:?") or len(uri) > 4096:
        return 400, {"error": "uri must be a magnet: link"}
    already = False
    try:
        dl.qbt("torrents/add", urls=uri, category=QBT_ADD_CATEGORY)
    except urllib.error.HTTPError as e:
        if e.code == 409:
            already = True
        else:
            return 502, {"error": clip(f"qBittorrent add failed: HTTP {e.code}", 240)}
    except (OSError, ValueError, PermissionError) as e:
        return 502, {"error": clip(f"qBittorrent add failed: {e}", 240)}
    _qbt_invalidate_cache()
    if DOWNLOADS_PUBLISHER is not None:
        DOWNLOADS_PUBLISHER.notify_activity(arm_seconds=60.0)
    if notify is not None and not already:
        try:
            notify.live_kick("app")
        except Exception:
            pass
    return 200, {"ok": True, "already_exists": already, "category": QBT_ADD_CATEGORY}


def arr_retry_import(body):
    app = str(body.get("app") or "").strip().lower()
    cat = {"radarr": "radarr", "sonarr": "tv-sonarr"}.get(app)
    if not cat or cat not in ARR:
        return 400, {"error": "app must be radarr or sonarr"}
    _, base, conf = ARR[cat]
    try:
        key = _read_arr_api_key(conf)
        data = json.dumps({"name": "RefreshMonitoredDownloads"}).encode()
        req = urllib.request.Request(
            f"{base}/api/v3/command", data=data, method="POST",
            headers={"X-Api-Key": key, "Content-Type": "application/json"},
        )
        with urllib.request.urlopen(req, timeout=10) as r:
            res = json.loads(r.read() or b"{}")
    except (OSError, ValueError, TypeError, AttributeError) as e:
        return 502, {"error": clip(f"{app} retry failed: {e}", 240)}
    return 200, {"ok": True, "app": app, "command_id": res.get("id")}


def _jellyfin_api_key():
    try:
        return _read_cached_text_key(JELLYFIN_KEY_FILE)
    except ValueError:
        raise ValueError("no Jellyfin API key")


def jellyfin_refresh_library():
    try:
        key = _jellyfin_api_key()
        req = urllib.request.Request(
            f"{JELLYFIN_URL}/Library/Refresh", data=b"", method="POST",
            headers={"Authorization": f'MediaBrowser Token="{key}"'},
        )
        with urllib.request.urlopen(req, timeout=10) as r:
            r.read()
    except (OSError, ValueError) as e:
        return 502, {"error": clip(f"Jellyfin refresh failed: {e}", 240)}
    return 200, {"ok": True}


JELLYFIN_ITEM_ID_RE = re.compile(r"^[0-9a-fA-F]{32}$")


def _jellyfin_extract_item_id(media_url):
    """Extract a 32-hex Jellyfin item ID from a mediaUrl's query/fragment `id` param or path segment."""
    if not isinstance(media_url, str) or not media_url.strip():
        return None
    parts = urllib.parse.urlsplit(media_url.strip())
    # Check `id` query parameter in both URL query and hash-router fragment (e.g. #/details?id=...)
    frag_path, _, frag_query = parts.fragment.partition("?")
    for qs in (parts.query, frag_query):
        if not qs:
            continue
        for val in urllib.parse.parse_qs(qs).get("id", ()):
            if JELLYFIN_ITEM_ID_RE.match(val):
                return val
    # Fallback: check path segments in URL path and fragment path
    for raw_path in (parts.path, frag_path):
        for seg in raw_path.split("/"):
            if JELLYFIN_ITEM_ID_RE.match(seg):
                return seg
    return None


def _jellyfin_lookup_item_by_tmdb(key, tmdb_id, media_type):
    include_type = "Series" if media_type == "tv" else "Movie"
    qs = urllib.parse.urlencode({
        "Recursive": "true",
        "IncludeItemTypes": include_type,
        "AnyProviderIdEquals": f"tmdb.{tmdb_id}",
        "Fields": "ProviderIds",
    })
    req = urllib.request.Request(
        f"{JELLYFIN_URL}/Items?{qs}",
        headers={"Authorization": f'MediaBrowser Token="{key}"'},
    )
    with urllib.request.urlopen(req, timeout=10) as r:
        data = json.loads(r.read() or b"{}")
    items = data.get("Items") if isinstance(data, dict) else None
    matched = watch_mod._match_item_by_tmdb(items, tmdb_id)
    if matched:
        return str(matched["Id"])
    return None


JELLYFIN_TICKS_PER_SEC = 10_000_000
JELLYFIN_IMAGE_TYPES = {
    "primary": "Primary",
    "backdrop": "Backdrop",
    "thumb": "Thumb",
    "logo": "Logo",
    "chapter": "Chapter",
}
JELLYFIN_PLAYSTATE_COMMANDS = {
    c.lower(): c for c in (
        "PlayPause", "Pause", "Unpause", "Stop",
        "NextTrack", "PreviousTrack", "Rewind", "FastForward", "Seek",
    )
}
JELLYFIN_GENERAL_COMMANDS = {
    c.lower(): c for c in (
        "SetAudioStreamIndex", "SetSubtitleStreamIndex",
        "VolumeUp", "VolumeDown", "ToggleMute", "SetVolume",
        "SetPlaybackRate",
    )
}


def _jellyfin_preferred_user():
    return auth_users_mod.get_active_jellyfin_user(str(CONFIG.get("jellyfin_user") or "ayush")).strip()


def _jellyfin_session_matches_preferred_user(session):
    """Return True if a Jellyfin session belongs to the preferred user (or omits UserName)."""
    if not isinstance(session, dict):
        return False
    preferred = _jellyfin_preferred_user().lower()
    if not preferred:
        return True
    uname = str(session.get("UserName") or "").strip().lower()
    if not uname:
        return True
    return uname == preferred


def _jellyfin_resolve_target_device(device_name=None):
    explicit_device = isinstance(device_name, str) and bool(device_name.strip())
    target_device = (
        device_name.strip() if explicit_device
        else (str(CONFIG.get("jellyfin_tv_device") or "").strip() or "Lumio Arc 7")
    )
    return target_device, explicit_device


def _jellyfin_get_sessions(key, timeout=10):
    req = urllib.request.Request(
        f"{JELLYFIN_URL}/Sessions",
        headers={"Authorization": f'MediaBrowser Token="{key}"'},
    )
    with urllib.request.urlopen(req, timeout=timeout) as r:
        data = json.loads(r.read() or b"[]")
    return data if isinstance(data, list) else []


JELLYFIN_TV_SUBSTRINGS = (
    "android tv", "androidtv", "fire tv", "firetv", "apple tv", "appletv",
    "webos", "tizen", "roku", "shield", "projector", "chromecast",
    "google tv", "googletv", "bravia", "lumio", "kodi", "xbox", "playstation",
)
JELLYFIN_TV_WORD_RE = re.compile(r"\btv\b", re.IGNORECASE)


def _jellyfin_is_tv_session(session):
    if not isinstance(session, dict):
        return False
    fields = " ".join(
        str(session.get(k) or "")
        for k in ("Client", "DeviceName", "DeviceType")
    ).strip()
    if not fields:
        return False
    low = fields.lower()
    if any(kw in low for kw in JELLYFIN_TV_SUBSTRINGS):
        return True
    return bool(JELLYFIN_TV_WORD_RE.search(fields))


def _jellyfin_pick_best_session(matches):
    if not matches:
        return None
    for s in matches:
        if isinstance(s.get("NowPlayingItem"), dict):
            return s
    return matches[0]


def _jellyfin_find_tv_session(sessions, device_name=None, explicit_device=False, session_id=None):
    controllable = [
        s for s in (sessions if isinstance(sessions, list) else [])
        if isinstance(s, dict)
        and s.get("SupportsRemoteControl") is True
        and s.get("Id")
        and _jellyfin_session_matches_preferred_user(s)
    ]
    # 1. Exact sessionId match (if provided and still online)
    sid = str(session_id or "").strip()
    if sid:
        for s in controllable:
            if str(s.get("Id") or "") == sid:
                return s
        # If sessionId was explicitly requested without a fallback deviceName, still allow
        # explicit deviceName if provided; otherwise if neither matches, fall through below.

    needle = str(device_name or "").strip().lower()
    if needle:
        # 2. Exact DeviceName match (case-insensitive)
        exact = [s for s in controllable if str(s.get("DeviceName") or "").strip().lower() == needle]
        if exact:
            return _jellyfin_pick_best_session(exact)
        # 3. Substring DeviceName match (case-insensitive)
        substr = [s for s in controllable if needle in str(s.get("DeviceName") or "").lower()]
        if substr:
            return _jellyfin_pick_best_session(substr)

    # 4. Dynamic multi-TV fallback when deviceName was not explicitly overridden
    if not explicit_device:
        tv_matches = [s for s in controllable if _jellyfin_is_tv_session(s)]
        if tv_matches:
            return _jellyfin_pick_best_session(tv_matches)
    return None


def _jellyfin_tv_offline_response(target_device=None, explicit_device=False):
    if explicit_device and target_device:
        msg = f"{target_device} isn't open in Jellyfin right now. Open Jellyfin on {target_device} and try again."
    else:
        msg = "No TVs are open in Jellyfin right now. Open Jellyfin on any TV and try again."
    return 409, {
        "ok": False,
        "code": "tv_offline",
        "error": msg,
    }


def _jellyfin_build_devices_payload(sessions):
    """Build sorted remote-controllable Jellyfin device payload from a /Sessions list."""
    default_device, _ = _jellyfin_resolve_target_device(None)
    default_low = default_device.lower()
    devices = []
    for s in sessions if isinstance(sessions, list) else []:
        if not isinstance(s, dict):
            continue
        sid = str(s.get("Id") or "").strip()
        if not sid or s.get("SupportsRemoteControl") is not True:
            continue
        if not _jellyfin_session_matches_preferred_user(s):
            continue
        dev_name = str(s.get("DeviceName") or s.get("Client") or "Jellyfin Device").strip()
        client = str(s.get("Client") or "").strip() or None
        user_name = str(s.get("UserName") or "").strip() or None
        now_item = s.get("NowPlayingItem") if isinstance(s.get("NowPlayingItem"), dict) else None
        is_playing = now_item is not None
        now_title = None
        if is_playing:
            series_name = str(now_item.get("SeriesName") or "").strip()
            item_name = str(now_item.get("Name") or "").strip()
            now_title = f"{series_name} · {item_name}" if (series_name and item_name) else (series_name or item_name or None)
        devices.append({
            "sessionId": sid,
            "deviceName": dev_name,
            "client": client,
            "userName": user_name,
            "isTv": _jellyfin_is_tv_session(s),
            "isPlaying": is_playing,
            "nowPlayingTitle": clip(now_title, 120) if now_title else None,
        })

    def _sort_key(d):
        dname = d["deviceName"].lower()
        is_default = (dname == default_low) or (bool(default_low) and default_low in dname)
        return (
            0 if d["isTv"] else 1,
            0 if d["isPlaying"] else 1,
            0 if is_default else 1,
            dname,
        )

    devices.sort(key=_sort_key)
    return {
        "ok": True,
        "devices": devices,
        "defaultDevice": default_device,
    }


def jellyfin_tv_devices():
    """Return all active remote-controllable Jellyfin sessions, sorted TVs first."""
    try:
        key = _jellyfin_api_key()
        sessions = _jellyfin_get_sessions(key, timeout=10)
    except (OSError, ValueError) as e:
        return 502, {"ok": False, "error": clip(f"Jellyfin TV devices lookup failed: {e}", 240)}
    return 200, _jellyfin_build_devices_payload(sessions)


def _jellyfin_safe_int(val):
    if val is None or isinstance(val, bool):
        return None
    try:
        return int(val)
    except (TypeError, ValueError):
        return None


def _jellyfin_safe_float(val):
    if val is None or isinstance(val, bool):
        return None
    try:
        f = float(val)
        return f if math.isfinite(f) else None
    except (TypeError, ValueError):
        return None


def _jellyfin_image_proxy_url(item_id, image_type="Primary", series_id=None):
    if not isinstance(item_id, str) or not JELLYFIN_ITEM_ID_RE.match(item_id):
        return None
    params = {"type": image_type}
    if isinstance(series_id, str) and JELLYFIN_ITEM_ID_RE.match(series_id) and series_id != item_id:
        params["seriesId"] = series_id
    return f"/pc/api/jellyfin/image/{item_id}?{urllib.parse.urlencode(params)}"


def _jellyfin_build_tv_session_payload(sessions, device_name=None, session_id=None):
    """Build structured playback state dict from a Jellyfin /Sessions list."""
    explicit_sid = str(session_id or "").strip() or None
    target_device, explicit_device = _jellyfin_resolve_target_device(device_name)

    session = _jellyfin_find_tv_session(
        sessions,
        target_device,
        explicit_device=explicit_device,
        session_id=explicit_sid,
    )
    if not session:
        return {
            "connected": False,
            "sessionId": None,
            "deviceName": target_device,
            "client": None,
            "appVersion": None,
            "isPlaying": False,
            "isPaused": False,
            "isMuted": False,
            "volumeLevel": None,
            "playbackRate": None,
            "positionTicks": 0,
            "runTimeTicks": 0,
            "positionSeconds": 0.0,
            "durationSeconds": 0.0,
            "canSeek": False,
            "audioStreamIndex": None,
            "subtitleStreamIndex": None,
            "subtitleOffsetSeconds": 0.0,
            "nowPlaying": None,
            "audioTracks": [],
            "subtitleTracks": [],
            "segments": [],
            "chapters": [],
            "trickplay": None,
            "supportedCommands": [],
        }

    play_state = session.get("PlayState") if isinstance(session.get("PlayState"), dict) else {}
    now_item = session.get("NowPlayingItem") if isinstance(session.get("NowPlayingItem"), dict) else None
    is_playing = now_item is not None

    pos_ticks = max(0, _jellyfin_safe_int(play_state.get("PositionTicks")) or 0) if is_playing else 0
    runtime_ticks = max(0, _jellyfin_safe_int(now_item.get("RunTimeTicks")) or 0) if is_playing else 0
    vol_raw = _jellyfin_safe_int(play_state.get("VolumeLevel"))
    volume_level = max(0, min(100, vol_raw)) if vol_raw is not None else None
    rate_raw = _jellyfin_safe_float(play_state.get("PlaybackRate"))
    playback_rate = round(rate_raw, 2) if (rate_raw is not None and 0.25 <= rate_raw <= 4.0) else None

    if "CanSeek" in play_state:
        can_seek = bool(play_state.get("CanSeek")) and is_playing
    else:
        can_seek = is_playing and runtime_ticks > 0

    now_playing = None
    audio_tracks = []
    subtitle_tracks = []
    item_subtitle_tracks = []
    segments = []
    chapters = []
    trickplay = None
    subtitle_offset_sec = 0.0
    if is_playing:
        item_id = str(now_item.get("Id") or "").strip()
        item_type = str(now_item.get("Type") or "").strip()
        series_id_raw = str(now_item.get("SeriesId") or "").strip()
        series_id = series_id_raw if JELLYFIN_ITEM_ID_RE.match(series_id_raw) else None
        parent_backdrop_raw = str(now_item.get("ParentBackdropItemId") or "").strip()
        parent_backdrop_id = parent_backdrop_raw if JELLYFIN_ITEM_ID_RE.match(parent_backdrop_raw) else None
        raw_now_path = str(now_item.get("Path") or "").strip()
        file_name = os.path.basename(raw_now_path) if raw_now_path else None

        chapters = watch_mod.parse_chapters(now_item, item_id) if item_id else []
        tmdb_id = (
            watch_mod._parse_provider_tmdb(now_item.get("ProviderIds"))
            if item_type.lower() != "episode"
            else None
        )
        if item_id and JELLYFIN_ITEM_ID_RE.match(item_id):
            active_sub_idx = _jellyfin_safe_int(play_state.get("SubtitleStreamIndex"))
            active_ms_id = str(play_state.get("MediaSourceId") or "").strip() or None
            subtitle_offset_sec = _subtitle_offset_store().get_offset(item_id, stream_index=active_sub_idx)
            sess_uid = str(session.get("UserId") or "").strip() or None
            try:
                segments = _watch_service().get_media_segments(item_id, uid=sess_uid, use_cache=True)
            except Exception:
                segments = []
            try:
                meta = _watch_service().get_tv_item_metadata(
                    item_id,
                    series_id=series_id,
                    uid=sess_uid,
                    use_cache=True,
                    media_source_id=active_ms_id,
                )
                if not chapters and meta.get("chapters"):
                    chapters = meta["chapters"]
                if meta.get("trickplay"):
                    trickplay = meta["trickplay"]
                if not tmdb_id and meta.get("tmdbId"):
                    tmdb_id = meta["tmdbId"]
                if not file_name and meta.get("fileName"):
                    file_name = meta["fileName"]
                if meta.get("subtitleTracks"):
                    item_subtitle_tracks = meta["subtitleTracks"]
            except Exception:
                pass

        poster_url = _jellyfin_image_proxy_url(item_id, "Primary", series_id=series_id)
        if not poster_url and series_id:
            poster_url = _jellyfin_image_proxy_url(series_id, "Primary")

        has_own_backdrop = bool(now_item.get("BackdropImageTags"))
        backdrop_target = item_id if has_own_backdrop else (parent_backdrop_id or series_id or item_id)
        backdrop_url = _jellyfin_image_proxy_url(backdrop_target, "Backdrop", series_id=series_id)

        now_playing = {
            "itemId": item_id,
            "name": str(now_item.get("Name") or ""),
            "type": item_type,
            "seriesId": series_id,
            "seriesName": (str(now_item["SeriesName"]) if now_item.get("SeriesName") else None),
            "seasonName": (str(now_item["SeasonName"]) if now_item.get("SeasonName") else None),
            "seasonNumber": _jellyfin_safe_int(now_item.get("ParentIndexNumber")),
            "episodeNumber": _jellyfin_safe_int(now_item.get("IndexNumber")),
            "year": _jellyfin_safe_int(now_item.get("ProductionYear")),
            "tmdbId": tmdb_id,
            "fileName": file_name,
            "posterUrl": poster_url,
            "backdropUrl": backdrop_url,
        }

        for stream in (now_item.get("MediaStreams") or []):
            if not isinstance(stream, dict):
                continue
            s_type = str(stream.get("Type") or "")
            s_idx = _jellyfin_safe_int(stream.get("Index"))
            if s_idx is None:
                continue
            title = str(
                stream.get("DisplayTitle")
                or stream.get("Title")
                or stream.get("Language")
                or f"{s_type} {s_idx}"
            ).strip()
            if s_type == "Audio":
                audio_tracks.append({
                    "index": s_idx,
                    "displayTitle": title,
                    "language": (str(stream["Language"]) if stream.get("Language") else None),
                    "codec": (str(stream["Codec"]) if stream.get("Codec") else None),
                    "channels": _jellyfin_safe_int(stream.get("Channels")),
                    "isDefault": bool(stream.get("IsDefault")),
                })
            elif s_type == "Subtitle":
                subtitle_tracks.append({
                    "index": s_idx,
                    "displayTitle": title,
                    "language": (str(stream["Language"]) if stream.get("Language") else None),
                    "codec": (str(stream["Codec"]) if stream.get("Codec") else None),
                    "isExternal": bool(stream.get("IsExternal")),
                    "isDefault": bool(stream.get("IsDefault")),
                })

        subtitle_tracks = subtitle_offset_mod.merge_subtitle_tracks(subtitle_tracks, item_subtitle_tracks)

    supported = [
        str(c) for c in (session.get("SupportedCommands") or [])
        if isinstance(c, str) and c.strip()
    ]

    return {
        "connected": True,
        "sessionId": str(session["Id"]),
        "deviceName": str(session.get("DeviceName") or session.get("Client") or target_device),
        "client": (str(session["Client"]) if session.get("Client") else None),
        "appVersion": (str(session["ApplicationVersion"]) if session.get("ApplicationVersion") else None),
        "isPlaying": is_playing,
        "isPaused": bool(play_state.get("IsPaused")) if is_playing else False,
        "isMuted": bool(play_state.get("IsMuted")),
        "volumeLevel": volume_level,
        "playbackRate": playback_rate,
        "positionTicks": pos_ticks,
        "runTimeTicks": runtime_ticks,
        "positionSeconds": round(pos_ticks / JELLYFIN_TICKS_PER_SEC, 3),
        "durationSeconds": round(runtime_ticks / JELLYFIN_TICKS_PER_SEC, 3),
        "canSeek": can_seek,
        "audioStreamIndex": _jellyfin_safe_int(play_state.get("AudioStreamIndex")) if is_playing else None,
        "subtitleStreamIndex": _jellyfin_safe_int(play_state.get("SubtitleStreamIndex")) if is_playing else None,
        "subtitleOffsetSeconds": subtitle_offset_sec,
        "nowPlaying": now_playing,
        "audioTracks": audio_tracks,
        "subtitleTracks": subtitle_tracks,
        "segments": segments,
        "chapters": chapters,
        "trickplay": trickplay,
        "supportedCommands": supported,
    }


def jellyfin_tv_session(device_name=None, session_id=None):
    """Return structured playback state for the active controllable Jellyfin TV session."""
    try:
        key = _jellyfin_api_key()
        sessions = _jellyfin_get_sessions(key, timeout=10)
    except (OSError, ValueError) as e:
        return 502, {"ok": False, "error": clip(f"Jellyfin TV session lookup failed: {e}", 240)}
    return 200, _jellyfin_build_tv_session_payload(sessions, device_name=device_name, session_id=session_id)


def jellyfin_tv_command(body):
    """Send a playstate, seek, track-switch, or volume command to the active Jellyfin TV session."""
    raw_cmd = str(body.get("command") or "").strip()
    if not raw_cmd:
        return 400, {"ok": False, "error": "command is required"}
    cmd_key = raw_cmd.lower()

    is_seek_relative = cmd_key == "seekrelative"
    playstate_cmd = JELLYFIN_PLAYSTATE_COMMANDS.get(cmd_key)
    general_cmd = JELLYFIN_GENERAL_COMMANDS.get(cmd_key)
    if not (is_seek_relative or playstate_cmd or general_cmd):
        return 400, {"ok": False, "error": f"Unsupported TV command: {raw_cmd}"}

    # Validate command-specific parameters before hitting Jellyfin
    seek_ticks = None
    delta_seconds = None
    cmd_args = {}
    if playstate_cmd == "Seek":
        raw_ticks = _jellyfin_safe_int(body.get("seekPositionTicks"))
        raw_secs = _jellyfin_safe_float(body.get("positionSeconds"))
        if raw_ticks is not None and raw_ticks >= 0:
            seek_ticks = raw_ticks
        elif raw_secs is not None and raw_secs >= 0:
            seek_ticks = int(round(raw_secs * JELLYFIN_TICKS_PER_SEC))
        else:
            return 400, {"ok": False, "error": "Seek requires non-negative seekPositionTicks or positionSeconds"}
    elif is_seek_relative:
        delta_seconds = _jellyfin_safe_float(body.get("deltaSeconds"))
        if delta_seconds is None:
            return 400, {"ok": False, "error": "SeekRelative requires numeric deltaSeconds"}
    elif general_cmd == "SetAudioStreamIndex":
        idx = _jellyfin_safe_int(body.get("index"))
        if idx is None or idx < 0:
            return 400, {"ok": False, "error": "SetAudioStreamIndex requires non-negative integer index"}
        cmd_args = {"Index": str(idx)}
    sub_idx_target = None
    sub_reload_requested = bool(body.get("reload"))
    if general_cmd == "SetSubtitleStreamIndex":
        sub_idx_target = _jellyfin_safe_int(body.get("index"))
        if sub_idx_target is None or sub_idx_target < -1:
            return 400, {"ok": False, "error": "SetSubtitleStreamIndex requires integer index >= -1"}
        cmd_args = {"Index": str(sub_idx_target)}
    elif general_cmd == "SetVolume":
        vol = _jellyfin_safe_float(body.get("volume"))
        if vol is None:
            return 400, {"ok": False, "error": "SetVolume requires numeric volume (0..100)"}
        cmd_args = {"Volume": str(max(0, min(100, int(round(vol)))))}
    elif general_cmd == "SetPlaybackRate":
        rate = _jellyfin_safe_float(body.get("playbackRate"))
        if rate is None or rate < 0.25 or rate > 4.0:
            return 400, {"ok": False, "error": "SetPlaybackRate requires numeric playbackRate (0.25..4.0)"}
        cmd_args = {"PlaybackRate": f"{rate:g}"}

    explicit_sid = str(body.get("sessionId") or "").strip() or None
    target_device, explicit_device = _jellyfin_resolve_target_device(body.get("deviceName"))
    need_session_lookup = is_seek_relative or (
        general_cmd == "SetSubtitleStreamIndex" and (sub_reload_requested or (sub_idx_target is not None and sub_idx_target >= 0))
    )

    try:
        key = _jellyfin_api_key()
        session = None
        if explicit_sid and not need_session_lookup:
            session_id = explicit_sid
        else:
            sessions = _jellyfin_get_sessions(key, timeout=10)
            session = _jellyfin_find_tv_session(
                sessions,
                target_device,
                explicit_device=explicit_device,
                session_id=explicit_sid,
            )
            if not session:
                return _jellyfin_tv_offline_response(target_device, explicit_device=explicit_device)
            session_id = str(session["Id"])

        sid_quoted = urllib.parse.quote(session_id, safe="")
        headers = {"Authorization": f'MediaBrowser Token="{key}"'}

        if is_seek_relative:
            play_state = session.get("PlayState") if isinstance(session.get("PlayState"), dict) else {}
            now_item = session.get("NowPlayingItem") if isinstance(session.get("NowPlayingItem"), dict) else {}
            cur_ticks = max(0, _jellyfin_safe_int(play_state.get("PositionTicks")) or 0)
            runtime_ticks = max(0, _jellyfin_safe_int(now_item.get("RunTimeTicks")) or 0)
            target_ticks = cur_ticks + int(round(delta_seconds * JELLYFIN_TICKS_PER_SEC))
            if runtime_ticks > 0:
                target_ticks = max(0, min(runtime_ticks, target_ticks))
            else:
                target_ticks = max(0, target_ticks)
            qs = urllib.parse.urlencode({"SeekPositionTicks": str(target_ticks)})
            req = urllib.request.Request(
                f"{JELLYFIN_URL}/Sessions/{sid_quoted}/Playing/Seek?{qs}",
                data=b"",
                method="POST",
                headers=headers,
            )
            with urllib.request.urlopen(req, timeout=10) as r:
                r.read()
            if _TV_SESSION_HUB is not None:
                _TV_SESSION_HUB.notify_activity()
            return 200, {
                "ok": True,
                "command": "SeekRelative",
                "sessionId": session_id,
                "positionTicks": target_ticks,
                "positionSeconds": round(target_ticks / JELLYFIN_TICKS_PER_SEC, 3),
            }

        if playstate_cmd:
            url = f"{JELLYFIN_URL}/Sessions/{sid_quoted}/Playing/{playstate_cmd}"
            if playstate_cmd == "Seek":
                url += "?" + urllib.parse.urlencode({"SeekPositionTicks": str(seek_ticks)})
            req = urllib.request.Request(url, data=b"", method="POST", headers=headers)
            with urllib.request.urlopen(req, timeout=10) as r:
                r.read()
            if _TV_SESSION_HUB is not None:
                _TV_SESSION_HUB.notify_activity()
            res = {"ok": True, "command": playstate_cmd, "sessionId": session_id}
            if playstate_cmd == "Seek":
                res["positionTicks"] = seek_ticks
                res["positionSeconds"] = round(seek_ticks / JELLYFIN_TICKS_PER_SEC, 3)
            return 200, res

        if general_cmd == "SetSubtitleStreamIndex" and session is not None:
            now_item = session.get("NowPlayingItem") if isinstance(session.get("NowPlayingItem"), dict) else {}
            playing_item_id = str(now_item.get("Id") or "").strip() or None
            action = _jellyfin_select_or_reload_tv_subtitle(
                key,
                session,
                playing_item_id,
                sub_idx_target,
                force_reload=sub_reload_requested,
            )
            if _TV_SESSION_HUB is not None:
                _TV_SESSION_HUB.notify_activity()
            return 200, {
                "ok": True,
                "command": general_cmd,
                "sessionId": session_id,
                "reloaded": action == "reloaded",
            }

        payload = json.dumps({"Name": general_cmd, "Arguments": cmd_args}).encode("utf-8")
        headers["Content-Type"] = "application/json"
        req = urllib.request.Request(
            f"{JELLYFIN_URL}/Sessions/{sid_quoted}/Command",
            data=payload,
            method="POST",
            headers=headers,
        )
        with urllib.request.urlopen(req, timeout=10) as r:
            r.read()
        if _TV_SESSION_HUB is not None:
            _TV_SESSION_HUB.notify_activity()
        return 200, {"ok": True, "command": general_cmd, "sessionId": session_id}
    except urllib.error.HTTPError as e:
        if e.code == 404 and explicit_sid:
            return _jellyfin_tv_offline_response(target_device, explicit_device=explicit_device)
        return 502, {"ok": False, "error": clip(f"Jellyfin TV command failed: HTTP {e.code}", 240)}
    except (OSError, ValueError) as e:
        return 502, {"ok": False, "error": clip(f"Jellyfin TV command failed: {e}", 240)}


def _subtitle_file_version_token(path):
    """Return monotonic version token for subtitle reload commands (file mtime_ns or current epoch ms)."""
    if isinstance(path, str) and path.strip():
        try:
            return str(int(os.stat(path.strip()).st_mtime_ns))
        except OSError:
            pass
    return str(int(time.time() * 1000))


def _jellyfin_select_or_reload_tv_subtitle(
    key,
    session,
    item_id,
    target_sub_index,
    force_reload=False,
    version_token=None,
):
    """Switch or reload TV subtitle stream via GeneralCommand SetSubtitleStreamIndex (never PlayNow)."""
    sid = str(session["Id"])
    sid_quoted = urllib.parse.quote(sid, safe="")
    headers = {
        "Authorization": f'MediaBrowser Token="{key}"',
        "Content-Type": "application/json",
    }
    now_item = session.get("NowPlayingItem") if isinstance(session.get("NowPlayingItem"), dict) else {}

    raw_streams = now_item.get("MediaStreams") if isinstance(now_item.get("MediaStreams"), list) else []
    known_sub_indices = set()
    for st in raw_streams:
        if isinstance(st, dict) and str(st.get("Type") or "") == "Subtitle":
            s_idx = _jellyfin_safe_int(st.get("Index"))
            if s_idx is not None:
                known_sub_indices.add(s_idx)

    needs_reload = bool(force_reload) or (
        target_sub_index is not None
        and target_sub_index >= 0
        and bool(item_id)
        and bool(raw_streams)
        and target_sub_index not in known_sub_indices
    )
    args = {"Index": str(target_sub_index)}
    if needs_reload:
        args["Reload"] = "true"
        args["Version"] = str(version_token if version_token is not None else int(time.time() * 1000))

    payload = json.dumps({
        "Name": "SetSubtitleStreamIndex",
        "Arguments": args,
    }).encode("utf-8")
    req = urllib.request.Request(
        f"{JELLYFIN_URL}/Sessions/{sid_quoted}/Command",
        data=payload,
        method="POST",
        headers=headers,
    )
    with urllib.request.urlopen(req, timeout=10) as r:
        r.read()
    return "reloaded" if needs_reload else "switched"


_IMAGE_SUBTITLE_CODECS = {"pgssub", "hdmv_pgs_subtitle", "dvdsub", "dvd_subtitle", "vobsub", "dvbsub", "dvb_subtitle"}


def _extract_subtitle_srt_text(key, item_id, media_source_id, media_path, source_stream):
    """Read or extract the original SRT subtitle content without ever modifying the source file."""
    src_path = str(source_stream.get("Path") or "").strip()
    is_external = bool(source_stream.get("IsExternal"))
    codec = str(source_stream.get("Codec") or "").strip().lower()
    src_index = _jellyfin_safe_int(source_stream.get("Index"))

    if is_external and src_path and src_path.lower().endswith(".srt") and os.path.isfile(src_path):
        with open(src_path, "rb") as f:
            return subtitle_offset_mod.decode_subtitle_bytes(f.read())

    if codec in _IMAGE_SUBTITLE_CODECS:
        raise ValueError("Image-based subtitles (PGS/VobSub) cannot be time-shifted. Download an online SRT subtitle instead.")

    # Try Jellyfin's native subtitle-to-SRT extraction endpoint first (handles embedded & ASS/VTT external)
    if media_source_id and src_index is not None:
        url = f"{JELLYFIN_URL}/Videos/{item_id}/{media_source_id}/Subtitles/{src_index}/0/Stream.srt"
        req = urllib.request.Request(url, headers={"Authorization": f'MediaBrowser Token="{key}"'})
        try:
            with urllib.request.urlopen(req, timeout=20) as r:
                raw = r.read(16 * 1024 * 1024)
            text = subtitle_offset_mod.decode_subtitle_bytes(raw)
            if text.strip():
                return text
        except Exception:
            pass

    # Fallback: extract locally via jellyfin-ffmpeg / ffmpeg if the media file is accessible on disk
    ffmpeg_bin = "/usr/lib/jellyfin-ffmpeg/ffmpeg" if os.path.isfile("/usr/lib/jellyfin-ffmpeg/ffmpeg") else "ffmpeg"
    if media_path and os.path.isfile(media_path) and src_index is not None:
        try:
            proc = subprocess.run(
                [ffmpeg_bin, "-nostdin", "-v", "error", "-i", media_path, "-map", f"0:{src_index}", "-f", "srt", "pipe:1"],
                capture_output=True,
                timeout=25,
                check=False,
            )
            if proc.returncode == 0 and proc.stdout:
                text = subtitle_offset_mod.decode_subtitle_bytes(proc.stdout)
                if text.strip():
                    return text
        except Exception:
            pass

    raise RuntimeError("Could not extract subtitle text for time-shifting.")


def _parse_tv_subtitle_tracks_from_item(item, media_source_id=None):
    if not isinstance(item, dict):
        return []
    streams = subsync_mod.get_media_streams(item, media_source_id=media_source_id)
    out = []
    for st in streams:
        if not isinstance(st, dict) or str(st.get("Type") or "") != "Subtitle":
            continue
        s_idx = _jellyfin_safe_int(st.get("Index"))
        if s_idx is None:
            continue
        title = str(
            st.get("DisplayTitle") or st.get("Title") or st.get("Language") or f"Subtitle {s_idx}"
        ).strip()
        out.append({
            "index": s_idx,
            "displayTitle": title,
            "language": (str(st["Language"]) if st.get("Language") else None),
            "codec": (str(st["Codec"]) if st.get("Codec") else None),
            "isExternal": bool(st.get("IsExternal")),
            "isDefault": bool(st.get("IsDefault")),
        })
    return out


def _find_stream_by_path_or_suffix(item, target_path, media_source_id=None):
    if not isinstance(item, dict):
        return None
    streams = subsync_mod.get_media_streams(item, media_source_id=media_source_id)
    target_norm = os.path.normpath(target_path) if target_path else ""
    fallback = None
    for st in streams:
        if not isinstance(st, dict) or str(st.get("Type") or "") != "Subtitle":
            continue
        p = str(st.get("Path") or "").strip()
        if p and target_norm and os.path.normpath(p) == target_norm:
            return st
        if subtitle_offset_mod.is_offset_subtitle_path(p):
            fallback = st
    return fallback


def _safe_remove_offset_file(path):
    """Validate an `.offset.srt` path as writable under media roots and remove it under the shared file lock."""
    if not subtitle_offset_mod.is_offset_subtitle_path(path):
        return False
    if not os.path.exists(path):
        return False
    real_p = subsync_mod.validate_media_path(path, require_writable=True)
    if not subtitle_offset_mod.is_offset_subtitle_path(real_p):
        raise subsync_mod.SubsyncError(403, "Refusing to remove non-offset subtitle path")
    with subsync_mod.path_lock(real_p):
        return subtitle_offset_mod.remove_offset_subtitle_file(real_p)


def jellyfin_tv_subtitle_offset(body):
    """Apply or reset a server-side time-shifted `.offset.srt` subtitle copy for the playing TV item."""
    if not isinstance(body, dict):
        return 400, {"ok": False, "error": "JSON object required"}

    item_id = watch_mod.normalize_jf_id(body.get("itemId"))
    if not item_id:
        return 400, {"ok": False, "error": "Valid itemId is required"}
    offset_sec = subtitle_offset_mod.clamp_offset_seconds(body.get("offsetSeconds"))
    if offset_sec is None:
        return 400, {"ok": False, "error": "offsetSeconds must be a finite number (-60..60)"}

    req_sub_idx = _jellyfin_safe_int(body.get("subtitleStreamIndex"))
    explicit_sid = str(body.get("sessionId") or "").strip() or None
    target_device, explicit_device = _jellyfin_resolve_target_device(body.get("deviceName"))

    try:
        key = _jellyfin_api_key()
        sessions = _jellyfin_get_sessions(key, timeout=10)
    except (OSError, ValueError) as e:
        return 502, {"ok": False, "error": clip(f"Jellyfin session lookup failed: {e}", 240)}

    session = _jellyfin_find_tv_session(
        sessions,
        target_device,
        explicit_device=explicit_device,
        session_id=explicit_sid,
    )
    play_state = session.get("PlayState") if isinstance(session, dict) and isinstance(session.get("PlayState"), dict) else {}
    req_ms_id = str(body.get("mediaSourceId") or play_state.get("MediaSourceId") or "").strip() or None
    sess_uid = str(session.get("UserId") or "").strip() if isinstance(session, dict) else None
    watch_svc = _watch_service()
    if not sess_uid:
        try:
            sess_uid = watch_svc._jf_user_id(timeout=5)
        except Exception as e:
            return 502, {"ok": False, "error": clip(f"Jellyfin user lookup failed: {e}", 240)}

    active_idx = req_sub_idx if req_sub_idx is not None else _jellyfin_safe_int(play_state.get("SubtitleStreamIndex"))
    store = _subtitle_offset_store()
    existing_entry = store.get(item_id, stream_index=active_idx) or store.get(item_id)

    # --- Reset (offset == 0.0): remove generated/orphan `.offset.srt` files, refresh item, restore original track ---
    if abs(offset_sec) < 0.05:
        source_index = _jellyfin_safe_int(existing_entry.get("sourceIndex")) if existing_entry else None
        candidate_paths = []
        for ent in store.get_all(item_id):
            sp = ent.get("shiftedPath")
            if sp and sp not in candidate_paths:
                candidate_paths.append(sp)

        # Scan MediaStreams for orphan `.offset.srt` files even when existing_entry is absent
        try:
            reset_item = watch_svc._jf_get(
                f"/Users/{sess_uid}/Items/{item_id}?{urllib.parse.urlencode({'Fields': 'MediaSources,MediaStreams,Path'})}",
                timeout=8,
            )
        except Exception:
            reset_item = None
        if isinstance(reset_item, dict):
            for st in subsync_mod.get_media_streams(reset_item, media_source_id=req_ms_id):
                if not isinstance(st, dict) or str(st.get("Type") or "") != "Subtitle":
                    continue
                p = str(st.get("Path") or "").strip()
                if p and subtitle_offset_mod.is_offset_subtitle_path(p) and p not in candidate_paths:
                    candidate_paths.append(p)

        removed_any = False
        try:
            for sp in candidate_paths:
                if _safe_remove_offset_file(sp):
                    removed_any = True
        except subsync_mod.SubsyncError as e:
            return e.status, {"ok": False, "error": e.message}

        store.delete(item_id)

        def _no_offset_streams(it):
            return not any(
                isinstance(s, dict)
                and str(s.get("Type") or "") == "Subtitle"
                and subtitle_offset_mod.is_offset_subtitle_path(s.get("Path"))
                for s in subsync_mod.get_media_streams(it, media_source_id=req_ms_id)
            )

        refreshed = watch_svc.refresh_item_and_wait(
            item_id,
            uid=sess_uid,
            predicate=_no_offset_streams if (removed_any or candidate_paths) else None,
            timeout=5.0,
            fields="MediaSources,MediaStreams,Path",
        )
        updated_tracks = _parse_tv_subtitle_tracks_from_item(refreshed, media_source_id=req_ms_id)
        valid_indices = {t["index"] for t in updated_tracks}
        restored_idx = source_index if (source_index is not None and source_index in valid_indices) else None

        if session is not None and restored_idx is not None:
            try:
                _jellyfin_select_or_reload_tv_subtitle(key, session, item_id, restored_idx, force_reload=True)
            except Exception:
                pass
        if _TV_SESSION_HUB is not None:
            _TV_SESSION_HUB.notify_activity()
        return 200, {
            "ok": True,
            "offsetSeconds": 0.0,
            "subtitleStreamIndex": restored_idx,
            "subtitleTracks": updated_tracks,
        }

    # --- Non-zero offset: read pristine source subtitle, shift timestamps, write `.offset.srt`, refresh & switch TV ---
    try:
        item = watch_svc._jf_get(
            f"/Users/{sess_uid}/Items/{item_id}?{urllib.parse.urlencode({'Fields': 'MediaSources,MediaStreams,Path'})}",
            timeout=8,
        )
    except Exception as e:
        return 502, {"ok": False, "error": clip(f"Jellyfin item lookup failed: {e}", 240)}

    if not isinstance(item, dict) or not item.get("Id"):
        return 404, {"ok": False, "error": "Jellyfin item not found"}

    ms0 = subsync_mod.select_media_source(item, media_source_id=req_ms_id)
    media_source_id = str(ms0.get("Id") or item_id).strip()
    media_path = str(ms0.get("Path") or item.get("Path") or "").strip()
    if not media_path:
        return 422, {"ok": False, "error": "Media file path unavailable for subtitle offset"}

    try:
        real_media_path = subsync_mod.validate_media_path(media_path, require_writable=True)
    except subsync_mod.SubsyncError as e:
        return e.status, {"ok": False, "error": e.message}

    raw_streams = subsync_mod.get_media_streams(item, media_source_id=req_ms_id)
    sub_streams = {
        _jellyfin_safe_int(st.get("Index")): st
        for st in raw_streams
        if isinstance(st, dict) and str(st.get("Type") or "") == "Subtitle" and _jellyfin_safe_int(st.get("Index")) is not None
    }

    # Resolve original source stream (never re-shift an already-shifted `.offset.srt` file)
    source_stream = None
    active_stream = sub_streams.get(active_idx) if (active_idx is not None and active_idx >= 0) else None
    is_on_shifted = (
        active_stream is not None and subtitle_offset_mod.is_offset_subtitle_path(active_stream.get("Path"))
    ) or (
        existing_entry is not None and active_idx is not None and active_idx == _jellyfin_safe_int(existing_entry.get("shiftedIndex"))
    )

    if is_on_shifted and existing_entry is not None:
        orig_idx = _jellyfin_safe_int(existing_entry.get("sourceIndex"))
        if orig_idx is not None and orig_idx in sub_streams:
            source_stream = sub_streams[orig_idx]
        else:
            orig_path = existing_entry.get("sourcePath")
            if orig_path:
                for st in sub_streams.values():
                    if str(st.get("Path") or "").strip() == orig_path:
                        source_stream = st
                        break
    elif active_stream is not None:
        source_stream = active_stream
    elif existing_entry is not None:
        orig_idx = _jellyfin_safe_int(existing_entry.get("sourceIndex"))
        if orig_idx is not None and orig_idx in sub_streams:
            source_stream = sub_streams[orig_idx]

    if source_stream is None:
        return 400, {"ok": False, "error": "Select a subtitle track before adjusting subtitle delay."}

    try:
        raw_srt = _extract_subtitle_srt_text(key, item_id, media_source_id, real_media_path, source_stream)
    except ValueError as e:
        return 422, {"ok": False, "error": str(e)}
    except Exception as e:
        return 502, {"ok": False, "error": clip(str(e), 240)}

    shifted_srt = subtitle_offset_mod.shift_srt_content(raw_srt, offset_sec)
    if not shifted_srt.strip():
        return 422, {"ok": False, "error": "Subtitle shift produced no valid cues."}

    lang = subtitle_offset_mod.sanitize_language_code(source_stream.get("Language"))
    target_path = subtitle_offset_mod.build_offset_subtitle_path(real_media_path, lang)
    if not target_path:
        return 422, {"ok": False, "error": "Could not determine target path for offset subtitle."}

    # If the user switched to a different language track, clean up any old `.offset.srt`
    prev_shifted_path = existing_entry.get("shiftedPath") if existing_entry else None
    try:
        if prev_shifted_path and os.path.normpath(prev_shifted_path) != os.path.normpath(target_path):
            _safe_remove_offset_file(prev_shifted_path)
        with subsync_mod.path_lock(target_path):
            subtitle_offset_mod.write_offset_subtitle_file(target_path, shifted_srt)
    except subsync_mod.SubsyncError as e:
        return e.status, {"ok": False, "error": e.message}
    except PermissionError:
        return 500, {"ok": False, "error": "Permission denied writing offset subtitle next to media file."}
    except OSError as e:
        return 500, {"ok": False, "error": clip(f"Failed to write offset subtitle: {e}", 240)}

    refreshed = watch_svc.refresh_item_and_wait(
        item_id,
        uid=sess_uid,
        predicate=lambda it: _find_stream_by_path_or_suffix(it, target_path, media_source_id=req_ms_id) is not None,
        timeout=6.0,
        fields="MediaSources,MediaStreams,Path",
    )
    shifted_stream = _find_stream_by_path_or_suffix(refreshed, target_path, media_source_id=req_ms_id)
    shifted_idx = _jellyfin_safe_int(shifted_stream.get("Index")) if isinstance(shifted_stream, dict) else None
    updated_tracks = _parse_tv_subtitle_tracks_from_item(refreshed, media_source_id=req_ms_id)

    store.set(item_id, {
        "offsetSeconds": offset_sec,
        "language": lang,
        "sourceIndex": _jellyfin_safe_int(source_stream.get("Index")),
        "sourcePath": str(source_stream.get("Path") or "").strip() or None,
        "sourceIsExternal": bool(source_stream.get("IsExternal")),
        "shiftedPath": target_path,
        "shiftedIndex": shifted_idx,
    })

    if session is not None and shifted_idx is not None:
        try:
            _jellyfin_select_or_reload_tv_subtitle(
                key,
                session,
                item_id,
                shifted_idx,
                force_reload=True,
                version_token=_subtitle_file_version_token(target_path),
            )
        except Exception as e:
            return 502, {"ok": False, "error": clip(f"Wrote shifted subtitle but failed switching TV: {e}", 240)}

    if _TV_SESSION_HUB is not None:
        _TV_SESSION_HUB.notify_activity()

    return 200, {
        "ok": True,
        "offsetSeconds": offset_sec,
        "subtitleStreamIndex": shifted_idx,
        "shiftedPath": target_path,
        "subtitleTracks": updated_tracks,
    }


def watch_player_subtitle_offset(body):
    """POST /pc/api/watch/subtitles/offset — server-side `.offset.srt` shift for the phone/DeX player."""
    if not isinstance(body, dict):
        return 400, {"ok": False, "error": "JSON object required"}
    item_id = watch_mod.normalize_jf_id(body.get("jellyfinItemId") or body.get("itemId"))
    if not item_id:
        return 400, {"ok": False, "error": "Valid jellyfinItemId is required"}

    offset_sec = subtitle_offset_mod.clamp_offset_seconds(body.get("offsetSeconds"))
    if offset_sec is None:
        return 400, {"ok": False, "error": "offsetSeconds must be a finite number"}

    req_sub_idx = _jellyfin_safe_int(body.get("subtitleStreamIndex"))
    req_ms_id = str(body.get("mediaSourceId") or "").strip() or None
    try:
        key = _jellyfin_api_key()
        ws = _watch_service()
        uid = ws._jf_user_id(timeout=5)
        item = ws._jf_get(
            f"/Users/{uid}/Items/{item_id}?Fields=Path,MediaSources,MediaStreams,SeriesId,ParentBackdropItemId,ImageTags,ProviderIds",
            timeout=8,
        )
    except (OSError, ValueError) as e:
        return 502, {"ok": False, "error": clip(f"Failed to load item for subtitle offset: {e}", 240)}

    if not isinstance(item, dict) or not item.get("Id"):
        return 404, {"ok": False, "error": "Jellyfin item not found"}

    ms = subsync_mod.select_media_source(item, media_source_id=req_ms_id)
    media_source_id = str(ms.get("Id") or item_id).strip() or item_id
    media_path = str(ms.get("Path") or item.get("Path") or "").strip()
    raw_streams = subsync_mod.get_media_streams(item, media_source_id=req_ms_id)
    sub_streams = [s for s in raw_streams if isinstance(s, dict) and str(s.get("Type") or "") == "Subtitle"]
    store = _subtitle_offset_store()
    existing_entry = store.get(item_id, stream_index=req_sub_idx) or store.get(item_id)

    def _build_player_sub_tracks(refreshed_item):
        ref_ms = subsync_mod.select_media_source(refreshed_item, media_source_id=req_ms_id)
        ctx = ws._extract_item_media_context(uid, refreshed_item, ref_ms)
        return ctx.get("subtitleTracks") or []

    # --- Reset to 0.0 s ---
    if offset_sec == 0.0:
        candidate_paths = []
        for ent in store.get_all(item_id):
            sp = ent.get("shiftedPath")
            if sp and sp not in candidate_paths:
                candidate_paths.append(sp)
        for s in sub_streams:
            p = str(s.get("Path") or "").strip()
            if p and subtitle_offset_mod.is_offset_subtitle_path(p) and p not in candidate_paths:
                candidate_paths.append(p)
        try:
            for sp in candidate_paths:
                _safe_remove_offset_file(sp)
        except subsync_mod.SubsyncError as e:
            return e.status, {"ok": False, "error": e.message}
        store.delete(item_id)
        try:
            refreshed = ws.refresh_item_and_wait(
                item_id,
                uid=uid,
                predicate=lambda it: not any(
                    subtitle_offset_mod.is_offset_subtitle_path(s.get("Path"))
                    for s in subsync_mod.get_media_streams(it, media_source_id=req_ms_id)
                    if isinstance(s, dict) and s.get("Type") == "Subtitle"
                ),
                timeout=6.0,
                fields="MediaStreams,MediaSources,Path,SeriesId,ParentBackdropItemId,ImageTags,ProviderIds",
            ) or item
        except Exception:
            refreshed = item
        restored_idx = (existing_entry or {}).get("sourceIndex")
        player_tracks = _build_player_sub_tracks(refreshed)
        if restored_idx is None and player_tracks:
            restored_idx = player_tracks[0].get("index")
        return 200, {
            "ok": True,
            "jellyfinItemId": item_id,
            "offsetSeconds": 0.0,
            "subtitleStreamIndex": restored_idx,
            "subtitleTracks": player_tracks,
        }

    # --- Non-zero offset ---
    if not media_path:
        return 422, {"ok": False, "error": "Media file path unavailable for subtitle offset"}
    try:
        real_media_path = subsync_mod.validate_media_path(media_path, require_writable=True)
    except subsync_mod.SubsyncError as e:
        return e.status, {"ok": False, "error": e.message}

    active_stream = None
    if req_sub_idx is not None and req_sub_idx >= 0:
        active_stream = next((s for s in sub_streams if _jellyfin_safe_int(s.get("Index")) == req_sub_idx), None)
    if active_stream is None:
        active_stream = next(
            (s for s in sub_streams if s.get("IsDefault") and not subtitle_offset_mod.is_offset_subtitle_path(s.get("Path"))),
            None,
        ) or next((s for s in sub_streams if not subtitle_offset_mod.is_offset_subtitle_path(s.get("Path"))), None)

    is_active_shifted = active_stream is not None and subtitle_offset_mod.is_offset_subtitle_path(active_stream.get("Path"))
    source_stream = None
    if is_active_shifted and existing_entry:
        prev_src_path = existing_entry.get("sourcePath")
        prev_src_idx = existing_entry.get("sourceIndex")
        if prev_src_path:
            source_stream = next(
                (s for s in sub_streams if str(s.get("Path") or "").strip() == prev_src_path),
                None,
            )
        if source_stream is None and prev_src_idx is not None:
            source_stream = next(
                (s for s in sub_streams if _jellyfin_safe_int(s.get("Index")) == prev_src_idx
                 and not subtitle_offset_mod.is_offset_subtitle_path(s.get("Path"))),
                None,
            )
    if source_stream is None and active_stream is not None and not is_active_shifted:
        source_stream = active_stream
    if source_stream is None:
        return 400, {"ok": False, "error": "Select a subtitle track before adjusting subtitle delay."}

    try:
        raw_srt = _extract_subtitle_srt_text(key, item_id, media_source_id, real_media_path, source_stream)
    except ValueError as e:
        return 422, {"ok": False, "error": str(e)}
    except Exception as e:
        return 502, {"ok": False, "error": clip(f"Failed to read source subtitle: {e}", 240)}

    shifted_srt = subtitle_offset_mod.shift_srt_content(raw_srt, offset_sec)
    if not shifted_srt.strip():
        return 422, {"ok": False, "error": "Shifted subtitle has no remaining cues at this offset."}

    lang = subtitle_offset_mod.sanitize_language_code(source_stream.get("Language"))
    target_path = subtitle_offset_mod.build_offset_subtitle_path(real_media_path, lang)
    if not target_path:
        return 422, {"ok": False, "error": "Could not determine target path for offset subtitle."}

    prev_shifted_path = (existing_entry or {}).get("shiftedPath")
    try:
        if prev_shifted_path and os.path.normpath(prev_shifted_path) != os.path.normpath(target_path):
            _safe_remove_offset_file(prev_shifted_path)
        with subsync_mod.path_lock(target_path):
            subtitle_offset_mod.write_offset_subtitle_file(target_path, shifted_srt)
    except subsync_mod.SubsyncError as e:
        return e.status, {"ok": False, "error": e.message}
    except PermissionError:
        return 500, {"ok": False, "error": "Permission denied writing offset subtitle next to media file."}
    except OSError as e:
        return 500, {"ok": False, "error": clip(f"Failed to write offset subtitle: {e}", 240)}

    target_norm = os.path.normpath(target_path)

    def _has_shifted(it):
        for s in subsync_mod.get_media_streams(it, media_source_id=req_ms_id):
            if isinstance(s, dict) and s.get("Type") == "Subtitle":
                sp = str(s.get("Path") or "").strip()
                if sp and os.path.normpath(sp) == target_norm:
                    return True
        return False

    try:
        refreshed = ws.refresh_item_and_wait(
            item_id,
            uid=uid,
            predicate=_has_shifted,
            timeout=6.0,
            fields="MediaStreams,MediaSources,Path,SeriesId,ParentBackdropItemId,ImageTags,ProviderIds",
        ) or item
    except Exception:
        refreshed = item

    ref_streams = subsync_mod.get_media_streams(refreshed, media_source_id=req_ms_id)
    shifted_stream = next(
        (
            s for s in ref_streams
            if isinstance(s, dict)
            and s.get("Type") == "Subtitle"
            and str(s.get("Path") or "").strip()
            and os.path.normpath(str(s.get("Path") or "").strip()) == target_norm
        ),
        None,
    )
    shifted_idx = _jellyfin_safe_int(shifted_stream.get("Index")) if isinstance(shifted_stream, dict) else None
    player_tracks = _build_player_sub_tracks(refreshed)

    store.set(item_id, {
        "offsetSeconds": offset_sec,
        "language": lang,
        "sourceIndex": _jellyfin_safe_int(source_stream.get("Index")),
        "sourcePath": str(source_stream.get("Path") or "").strip() or None,
        "sourceIsExternal": bool(source_stream.get("IsExternal")),
        "shiftedPath": target_path,
        "shiftedIndex": shifted_idx,
    })

    return 200, {
        "ok": True,
        "jellyfinItemId": item_id,
        "offsetSeconds": offset_sec,
        "subtitleStreamIndex": shifted_idx,
        "shiftedPath": target_path,
        "subtitleTracks": player_tracks,
    }


def _subsync_build_player_tracks(ws, uid, item_dict, media_source_id=None):
    if not isinstance(item_dict, dict):
        return []
    ref_ms = subsync_mod.select_media_source(item_dict, media_source_id=media_source_id)
    try:
        ctx = ws._extract_item_media_context(uid, item_dict, ref_ms)
        return ctx.get("subtitleTracks") or []
    except Exception:
        return []


def _subsync_clear_offset_sidecar(item_id):
    """Remove any temporary `.offset.srt` copy & store entry after baking/syncing/restoring the real file."""
    store = _subtitle_offset_store()
    entries = store.get_all(item_id)
    removed_path = None
    for entry in entries:
        shifted_path = entry.get("shiftedPath")
        if shifted_path and subtitle_offset_mod.is_offset_subtitle_path(shifted_path):
            try:
                _safe_remove_offset_file(shifted_path)
            except Exception:
                subtitle_offset_mod.remove_offset_subtitle_file(shifted_path)
            removed_path = shifted_path
    if entries:
        store.delete(item_id)
    return removed_path


def _subsync_resolve_for_item(ws, uid, item_id, raw_sub_idx, media_source_id=None):
    """Resolve subtitle stream for subsync, transparently unwrapping any active `.offset.srt` sidecar."""
    store = _subtitle_offset_store()
    req_idx = _jellyfin_safe_int(raw_sub_idx)
    entry = store.get(item_id, stream_index=req_idx) or store.get(item_id)

    # If the caller passed the temporary `.offset.srt` stream index, unwrap straight to sourceIndex
    if entry is not None and req_idx is not None and req_idx == _jellyfin_safe_int(entry.get("shiftedIndex")):
        src_idx = _jellyfin_safe_int(entry.get("sourceIndex"))
        if src_idx is not None and src_idx >= 0:
            try:
                cand = subsync_mod.resolve_jellyfin_subtitle(
                    jf_get=ws._jf_get,
                    uid=uid,
                    item_id=item_id,
                    subtitle_index=src_idx,
                    media_source_id=media_source_id,
                )
                if not subtitle_offset_mod.is_offset_subtitle_path(cand.get("subPath")):
                    return cand
            except subsync_mod.SubsyncError:
                pass

    resolved = subsync_mod.resolve_jellyfin_subtitle(
        jf_get=ws._jf_get,
        uid=uid,
        item_id=item_id,
        subtitle_index=raw_sub_idx,
        media_source_id=media_source_id,
    )

    # Secondary guard: if the resolved stream itself is an `.offset.srt` sidecar, map back to the pristine source
    if subtitle_offset_mod.is_offset_subtitle_path(resolved.get("subPath")):
        item = resolved.get("item") or {}
        raw_streams = subsync_mod.get_media_streams(item, media_source_id=media_source_id)
        src_idx = None
        if entry is not None:
            orig_path = str(entry.get("sourcePath") or "").strip()
            if orig_path:
                for st in raw_streams:
                    if (
                        isinstance(st, dict)
                        and str(st.get("Type") or "") == "Subtitle"
                        and str(st.get("Path") or "").strip() == orig_path
                    ):
                        src_idx = _jellyfin_safe_int(st.get("Index"))
                        break
            if src_idx is None:
                cand_idx = _jellyfin_safe_int(entry.get("sourceIndex"))
                if cand_idx is not None and cand_idx >= 0:
                    src_idx = cand_idx
        if src_idx is None:
            # Fallback: find a non-offset external subtitle matching the same language
            lang = str(resolved.get("language") or "").strip().lower()
            for st in raw_streams:
                if not isinstance(st, dict) or str(st.get("Type") or "") != "Subtitle":
                    continue
                p = str(st.get("Path") or "").strip()
                if subtitle_offset_mod.is_offset_subtitle_path(p):
                    continue
                if bool(st.get("IsExternal")) and (not lang or str(st.get("Language") or "").strip().lower() == lang):
                    src_idx = _jellyfin_safe_int(st.get("Index"))
                    break
        if src_idx is not None and src_idx != resolved.get("subtitleIndex"):
            return subsync_mod.resolve_jellyfin_subtitle(
                jf_get=ws._jf_get,
                uid=uid,
                item_id=item_id,
                subtitle_index=src_idx,
                media_source_id=media_source_id,
            )
        raise subsync_mod.SubsyncError(
            422,
            "Active subtitle is a temporary offset copy and its original track could not be located.",
        )

    return resolved


def _subsync_find_stream_index_after_refresh(refreshed_item, sub_path, fallback_idx, media_source_id=None):
    """Locate the refreshed Jellyfin stream index for `sub_path` after a refresh/sidecar cleanup."""
    if not isinstance(refreshed_item, dict) or not sub_path:
        return fallback_idx
    streams = subsync_mod.get_media_streams(refreshed_item, media_source_id=media_source_id)
    target_norm = os.path.normpath(sub_path)
    target_real = os.path.realpath(sub_path)
    for st in streams:
        if not isinstance(st, dict) or str(st.get("Type") or "") != "Subtitle":
            continue
        p = str(st.get("Path") or "").strip()
        if not p:
            continue
        if os.path.normpath(p) == target_norm or os.path.realpath(p) == target_real:
            idx = _jellyfin_safe_int(st.get("Index"))
            if idx is not None:
                return idx
    return fallback_idx


def _subsync_reload_tv_if_requested(
    body,
    item_id,
    refreshed_item,
    target_sub_path,
    fallback_sub_idx,
    media_source_id=None,
):
    """Reload the active subtitle track on the projector TV session via SetSubtitleStreamIndex(Reload=true)."""
    final_sub_idx = _subsync_find_stream_index_after_refresh(
        refreshed_item,
        target_sub_path,
        fallback_sub_idx,
        media_source_id=media_source_id,
    )
    tv_tracks = _parse_tv_subtitle_tracks_from_item(refreshed_item, media_source_id=media_source_id)
    explicit_reload = body.get("reloadTv")
    explicit_sid = str(body.get("sessionId") or "").strip() or None
    explicit_dev = body.get("deviceName")
    should_reload = (explicit_reload is True) or (
        explicit_reload is not False and (explicit_sid is not None or bool(str(explicit_dev or "").strip()))
    )
    if not should_reload:
        return False, final_sub_idx, tv_tracks

    try:
        key = _jellyfin_api_key()
        sessions = _jellyfin_get_sessions(key, timeout=8)
        target_device, has_explicit_device = _jellyfin_resolve_target_device(explicit_dev)
        session = _jellyfin_find_tv_session(
            sessions,
            target_device,
            explicit_device=has_explicit_device,
            session_id=explicit_sid,
        )
        if not isinstance(session, dict):
            return False, final_sub_idx, tv_tracks
        now_item = session.get("NowPlayingItem") if isinstance(session.get("NowPlayingItem"), dict) else None
        playing_id = watch_mod.normalize_jf_id(now_item.get("Id")) if now_item else None
        if not playing_id or playing_id != item_id:
            return False, final_sub_idx, tv_tracks
        if final_sub_idx is None or final_sub_idx < 0:
            return False, final_sub_idx, tv_tracks
        _jellyfin_select_or_reload_tv_subtitle(
            key,
            session,
            item_id,
            final_sub_idx,
            force_reload=True,
            version_token=_subtitle_file_version_token(target_sub_path),
        )
        return True, final_sub_idx, tv_tracks
    except Exception:
        return False, final_sub_idx, tv_tracks


def watch_subtitles_cues(qs):
    """GET /pc/api/watch/subtitles/cues?itemId=...&subtitleIndex=...&positionMs=...[&windowMs=...]"""
    item_id = watch_mod.normalize_jf_id(
        (qs.get("itemId") or qs.get("jellyfinItemId") or [None])[0]
    )
    if not item_id:
        return 400, {"ok": False, "error": "Valid itemId is required"}

    raw_sub_idx = (qs.get("subtitleIndex") or qs.get("subtitleStreamIndex") or [None])[0]
    raw_pos_ms = (qs.get("positionMs") or ["0"])[0]
    raw_win_ms = (qs.get("windowMs") or [str(subsync_mod.DEFAULT_CUES_WINDOW_MS)])[0]
    media_source_id = (qs.get("mediaSourceId") or [None])[0]

    try:
        pos_ms = max(0, int(float(raw_pos_ms)))
    except (TypeError, ValueError):
        return 400, {"ok": False, "error": "positionMs must be a non-negative integer"}
    try:
        win_ms = max(1_000, min(subsync_mod.MAX_CUES_WINDOW_MS, int(float(raw_win_ms))))
    except (TypeError, ValueError):
        win_ms = subsync_mod.DEFAULT_CUES_WINDOW_MS

    try:
        key = _jellyfin_api_key()
        ws = _watch_service()
        uid = ws._jf_user_id(timeout=5)
        resolved = _subsync_resolve_for_item(
            ws=ws,
            uid=uid,
            item_id=item_id,
            raw_sub_idx=raw_sub_idx,
            media_source_id=media_source_id,
        )
        sub_path = resolved["subPath"]
        ext = os.path.splitext(sub_path)[1].lower() if sub_path else ""
        if resolved["isExternal"] and sub_path and ext in subsync_mod.SHIFT_SUPPORTED_EXTS and os.path.isfile(sub_path):
            cues = subsync_mod.list_subtitle_cues(
                sub_path=sub_path,
                position_ms=pos_ms,
                window_ms=win_ms,
            )
        else:
            raw_srt = _extract_subtitle_srt_text(
                key,
                item_id,
                resolved["mediaSourceId"],
                resolved["videoPath"],
                resolved["stream"],
            )
            cues = subsync_mod.list_subtitle_cues(
                sub_path=None,
                position_ms=pos_ms,
                window_ms=win_ms,
                raw_text=raw_srt,
                fmt="srt",
            )
    except subsync_mod.SubsyncError as e:
        return e.status, {"ok": False, "error": e.message}
    except ValueError as e:
        return 422, {"ok": False, "error": str(e)}
    except Exception as e:
        return 502, {"ok": False, "error": clip(f"Failed to load subtitle cues: {e}", 240)}

    return 200, {
        "ok": True,
        "itemId": item_id,
        "subtitleIndex": resolved["subtitleIndex"],
        "positionMs": pos_ms,
        "windowMs": win_ms,
        "isExternal": resolved["isExternal"],
        "canWrite": resolved["canWrite"],
        "canAutoSync": resolved["canAutoSync"],
        "canShiftFile": resolved["canShiftFile"],
        "hasBackup": resolved["hasBackup"],
        "cues": cues,
    }


def watch_subtitles_auto_sync(body):
    """POST /pc/api/watch/subtitles/auto-sync — ffsubsync audio alignment on an external subtitle."""
    if not isinstance(body, dict):
        return 400, {"ok": False, "error": "JSON object required"}
    item_id = watch_mod.normalize_jf_id(body.get("itemId") or body.get("jellyfinItemId"))
    if not item_id:
        return 400, {"ok": False, "error": "Valid itemId is required"}
    sub_idx = body.get("subtitleIndex")
    if sub_idx is None:
        sub_idx = body.get("subtitleStreamIndex")
    media_source_id = body.get("mediaSourceId")

    try:
        ws = _watch_service()
        uid = ws._jf_user_id(timeout=5)
        resolved = _subsync_resolve_for_item(
            ws=ws,
            uid=uid,
            item_id=item_id,
            raw_sub_idx=sub_idx,
            media_source_id=media_source_id,
        )
        if not resolved["isExternal"] or not resolved["subPath"]:
            return 422, {
                "ok": False,
                "error": "Auto-sync requires an external subtitle file (.srt/.vtt/.ass). Download an online subtitle first.",
            }

        refreshed_box = [resolved["item"]]

        def _refresh():
            removed_offset = _subsync_clear_offset_sidecar(item_id)
            pred = (
                (lambda it: _find_stream_by_path_or_suffix(it, removed_offset) is None)
                if removed_offset
                else None
            )
            ref = ws.refresh_item_and_wait(
                item_id,
                uid=uid,
                predicate=pred,
                timeout=5.0,
                fields="MediaStreams,MediaSources,Path,SeriesId,ParentBackdropItemId,ImageTags,ProviderIds",
            )
            if isinstance(ref, dict) and ref.get("Id"):
                refreshed_box[0] = ref

        result = subsync_mod.auto_sync_subtitle(
            video_path=resolved["videoPath"],
            sub_path=resolved["subPath"],
            trigger_refresh=_refresh,
        )
    except subsync_mod.SubsyncError as e:
        return e.status, {"ok": False, "error": e.message}
    except Exception as e:
        return 500, {"ok": False, "error": clip(f"Auto-sync failed: {e}", 240)}

    tv_reloaded, final_sub_idx, tv_tracks = _subsync_reload_tv_if_requested(
        body=body,
        item_id=item_id,
        refreshed_item=refreshed_box[0],
        target_sub_path=resolved["subPath"],
        fallback_sub_idx=resolved["subtitleIndex"],
        media_source_id=media_source_id,
    )

    if _TV_SESSION_HUB is not None:
        _TV_SESSION_HUB.notify_activity()

    tracks = _subsync_build_player_tracks(ws, uid, refreshed_box[0], media_source_id=media_source_id)
    return 200, {
        **result,
        "itemId": item_id,
        "subtitleIndex": final_sub_idx,
        "subtitleTracks": tracks,
        "tvReloaded": tv_reloaded,
        "tvSubtitleTracks": tv_tracks,
    }


def watch_subtitles_shift(body):
    """POST /pc/api/watch/subtitles/shift — permanently shift an external .srt/.vtt file by offsetMs."""
    if not isinstance(body, dict):
        return 400, {"ok": False, "error": "JSON object required"}
    item_id = watch_mod.normalize_jf_id(body.get("itemId") or body.get("jellyfinItemId"))
    if not item_id:
        return 400, {"ok": False, "error": "Valid itemId is required"}
    sub_idx = body.get("subtitleIndex")
    if sub_idx is None:
        sub_idx = body.get("subtitleStreamIndex")
    offset_ms = body.get("offsetMs")
    media_source_id = body.get("mediaSourceId")

    try:
        subsync_mod.parse_offset_ms(offset_ms)
        ws = _watch_service()
        uid = ws._jf_user_id(timeout=5)
        resolved = _subsync_resolve_for_item(
            ws=ws,
            uid=uid,
            item_id=item_id,
            raw_sub_idx=sub_idx,
            media_source_id=media_source_id,
        )
        if not resolved["isExternal"] or not resolved["subPath"]:
            return 422, {
                "ok": False,
                "error": "Saving to .srt requires an external subtitle file.",
            }

        refreshed_box = [resolved["item"]]

        def _refresh():
            removed_offset = _subsync_clear_offset_sidecar(item_id)
            pred = (
                (lambda it: _find_stream_by_path_or_suffix(it, removed_offset, media_source_id=media_source_id) is None)
                if removed_offset
                else None
            )
            ref = ws.refresh_item_and_wait(
                item_id,
                uid=uid,
                predicate=pred,
                timeout=5.0,
                fields="MediaStreams,MediaSources,Path,SeriesId,ParentBackdropItemId,ImageTags,ProviderIds",
            )
            if isinstance(ref, dict) and ref.get("Id"):
                refreshed_box[0] = ref

        result = subsync_mod.shift_subtitle(
            sub_path=resolved["subPath"],
            offset_ms=offset_ms,
            trigger_refresh=_refresh,
        )
    except subsync_mod.SubsyncError as e:
        return e.status, {"ok": False, "error": e.message}
    except Exception as e:
        return 500, {"ok": False, "error": clip(f"Subtitle shift failed: {e}", 240)}

    tv_reloaded, final_sub_idx, tv_tracks = _subsync_reload_tv_if_requested(
        body=body,
        item_id=item_id,
        refreshed_item=refreshed_box[0],
        target_sub_path=resolved["subPath"],
        fallback_sub_idx=resolved["subtitleIndex"],
        media_source_id=media_source_id,
    )

    if _TV_SESSION_HUB is not None:
        _TV_SESSION_HUB.notify_activity()

    tracks = _subsync_build_player_tracks(ws, uid, refreshed_box[0], media_source_id=media_source_id)
    return 200, {
        **result,
        "itemId": item_id,
        "subtitleIndex": final_sub_idx,
        "subtitleTracks": tracks,
        "tvReloaded": tv_reloaded,
        "tvSubtitleTracks": tv_tracks,
    }


def watch_subtitles_restore(body):
    """POST /pc/api/watch/subtitles/restore — restore `<sub_path>.orig` backup."""
    if not isinstance(body, dict):
        return 400, {"ok": False, "error": "JSON object required"}
    item_id = watch_mod.normalize_jf_id(body.get("itemId") or body.get("jellyfinItemId"))
    if not item_id:
        return 400, {"ok": False, "error": "Valid itemId is required"}
    sub_idx = body.get("subtitleIndex")
    if sub_idx is None:
        sub_idx = body.get("subtitleStreamIndex")
    media_source_id = body.get("mediaSourceId")

    try:
        ws = _watch_service()
        uid = ws._jf_user_id(timeout=5)
        resolved = _subsync_resolve_for_item(
            ws=ws,
            uid=uid,
            item_id=item_id,
            raw_sub_idx=sub_idx,
            media_source_id=media_source_id,
        )
        if not resolved["isExternal"] or not resolved["subPath"]:
            return 422, {
                "ok": False,
                "error": "Restore requires an external subtitle file.",
            }

        refreshed_box = [resolved["item"]]

        def _refresh():
            removed_offset = _subsync_clear_offset_sidecar(item_id)
            pred = (
                (lambda it: _find_stream_by_path_or_suffix(it, removed_offset, media_source_id=media_source_id) is None)
                if removed_offset
                else None
            )
            ref = ws.refresh_item_and_wait(
                item_id,
                uid=uid,
                predicate=pred,
                timeout=5.0,
                fields="MediaStreams,MediaSources,Path,SeriesId,ParentBackdropItemId,ImageTags,ProviderIds",
            )
            if isinstance(ref, dict) and ref.get("Id"):
                refreshed_box[0] = ref

        result = subsync_mod.restore_subtitle(
            sub_path=resolved["subPath"],
            trigger_refresh=_refresh,
        )
    except subsync_mod.SubsyncError as e:
        return e.status, {"ok": False, "error": e.message}
    except Exception as e:
        return 500, {"ok": False, "error": clip(f"Subtitle restore failed: {e}", 240)}

    tv_reloaded, final_sub_idx, tv_tracks = _subsync_reload_tv_if_requested(
        body=body,
        item_id=item_id,
        refreshed_item=refreshed_box[0],
        target_sub_path=resolved["subPath"],
        fallback_sub_idx=resolved["subtitleIndex"],
        media_source_id=media_source_id,
    )

    if _TV_SESSION_HUB is not None:
        _TV_SESSION_HUB.notify_activity()

    tracks = _subsync_build_player_tracks(ws, uid, refreshed_box[0], media_source_id=media_source_id)
    return 200, {
        **result,
        "itemId": item_id,
        "subtitleIndex": final_sub_idx,
        "subtitleTracks": tracks,
        "tvReloaded": tv_reloaded,
        "tvSubtitleTracks": tv_tracks,
    }


_WS_MAGIC_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"


class _JellyfinWebSocketClient:
    """Minimal RFC 6455 WebSocket client (stdlib-only) for Jellyfin's /socket session push stream."""

    def __init__(self, base_url, api_key, device_id="pc-control-tv-hub", connect_timeout=8.0):
        self.base_url = base_url.rstrip("/")
        self.api_key = api_key
        self.device_id = device_id
        self.connect_timeout = connect_timeout
        self._sock = None
        self._buf = bytearray()
        self._close_sent = False

    def connect(self):
        parsed = urllib.parse.urlsplit(self.base_url)
        use_tls = parsed.scheme.lower() in ("https", "wss")
        host = parsed.hostname or "127.0.0.1"
        port = parsed.port or (443 if use_tls else 80)
        base_path = parsed.path.rstrip("/")
        qs = urllib.parse.urlencode({"api_key": self.api_key, "deviceId": self.device_id})
        ws_path = f"{base_path}/socket?{qs}"

        raw_sock = socket.create_connection((host, port), timeout=self.connect_timeout)
        try:
            if use_tls:
                import ssl
                ctx = ssl.create_default_context()
                sock = ctx.wrap_socket(raw_sock, server_hostname=host)
            else:
                sock = raw_sock
            ws_key = base64.b64encode(os.urandom(16)).decode("ascii")
            host_hdr = host if port in (80, 443) else f"{host}:{port}"
            req = (
                f"GET {ws_path} HTTP/1.1\r\n"
                f"Host: {host_hdr}\r\n"
                f"Upgrade: websocket\r\n"
                f"Connection: Upgrade\r\n"
                f"Sec-WebSocket-Key: {ws_key}\r\n"
                f"Sec-WebSocket-Version: 13\r\n"
                f"Authorization: MediaBrowser Token=\"{self.api_key}\"\r\n"
                f"\r\n"
            ).encode("ascii")
            sock.sendall(req)

            hdr_buf = bytearray()
            while b"\r\n\r\n" not in hdr_buf:
                chunk = sock.recv(4096)
                if not chunk:
                    raise OSError("Jellyfin WebSocket closed during handshake")
                hdr_buf.extend(chunk)
                if len(hdr_buf) > 32768:
                    raise OSError("Jellyfin WebSocket handshake header too large")

            sep_idx = hdr_buf.index(b"\r\n\r\n")
            raw_hdr = bytes(hdr_buf[:sep_idx]).decode("latin-1", errors="replace")
            leftover = bytes(hdr_buf[sep_idx + 4:])
            lines = raw_hdr.split("\r\n")
            if not lines or " 101 " not in lines[0]:
                raise OSError(f"Jellyfin WebSocket handshake rejected: {lines[0] if lines else 'empty'}")

            hdrs = {}
            for line in lines[1:]:
                if ":" in line:
                    k, v = line.split(":", 1)
                    hdrs[k.strip().lower()] = v.strip()
            expected_accept = base64.b64encode(
                hashlib.sha1((ws_key + _WS_MAGIC_GUID).encode("ascii")).digest()
            ).decode("ascii")
            if hdrs.get("sec-websocket-accept") != expected_accept:
                raise OSError("Jellyfin WebSocket handshake accept mismatch")

            self._sock = sock
            self._buf = bytearray(leftover)
            self._close_sent = False
        except Exception:
            try:
                raw_sock.close()
            except OSError:
                pass
            raise

    def _send_close_frame(self, sock, code=1000, reason=""):
        if self._close_sent or sock is None:
            return
        self._close_sent = True
        payload = b""
        if code is not None:
            reason_bytes = (reason or "").encode("utf-8")[:123]
            payload = struct.pack("!H", int(code)) + reason_bytes
        mask = os.urandom(4)
        n = len(payload)
        header = bytearray([0x88, 0x80 | n])
        header.extend(mask)
        masked = bytes(b ^ mask[i & 3] for i, b in enumerate(payload))
        sock.sendall(bytes(header) + masked)

    def close(self, code=1000, reason="", wait_handshake=0.5):
        sock = self._sock
        self._sock = None
        if sock is not None:
            try:
                if not self._close_sent:
                    sock.settimeout(min(1.0, max(0.2, float(wait_handshake or 0.2))))
                    self._send_close_frame(sock, code=code, reason=reason)
                    if wait_handshake and wait_handshake > 0:
                        deadline = time.monotonic() + float(wait_handshake)
                        while time.monotonic() < deadline:
                            rem = deadline - time.monotonic()
                            if rem <= 0:
                                break
                            sock.settimeout(rem)
                            chunk = sock.recv(1024)
                            if not chunk:
                                break
                            # Server's Close frame reply (opcode 0x8) or EOF completes the handshake
                            if (chunk[0] & 0x0F) == 0x8:
                                break
            except OSError:
                pass
            try:
                sock.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass
            try:
                sock.close()
            except OSError:
                pass

    def _read_exact(self, n):
        while len(self._buf) < n:
            chunk = self._sock.recv(max(4096, n - len(self._buf)))
            if not chunk:
                raise EOFError("WebSocket EOF")
            self._buf.extend(chunk)
        out = bytes(self._buf[:n])
        del self._buf[:n]
        return out

    def send_frame(self, opcode, payload=b""):
        if self._sock is None:
            raise OSError("WebSocket not connected")
        data = payload if isinstance(payload, (bytes, bytearray)) else payload.encode("utf-8")
        mask = os.urandom(4)
        n = len(data)
        header = bytearray([0x80 | (opcode & 0x0F)])
        if n < 126:
            header.append(0x80 | n)
        elif n < 65536:
            header.append(0x80 | 126)
            header.extend(struct.pack("!H", n))
        else:
            header.append(0x80 | 127)
            header.extend(struct.pack("!Q", n))
        header.extend(mask)
        masked = bytes(b ^ mask[i & 3] for i, b in enumerate(data))
        self._sock.sendall(bytes(header) + masked)

    def send_json(self, obj):
        self.send_frame(0x1, json.dumps(obj, separators=(",", ":")).encode("utf-8"))

    def recv_text(self, timeout=1.0):
        """Return next complete text message, None on timeout, or raise EOFError/OSError on close."""
        if self._sock is None:
            raise OSError("WebSocket not connected")
        self._sock.settimeout(timeout)
        fragments = []
        msg_opcode = None
        while True:
            self._sock.settimeout(timeout)
            try:
                b1, b2 = self._read_exact(2)
            except socket.timeout:
                if not fragments:
                    return None
                continue
            # Once a frame header has been received, allow sufficient time to read its full body.
            self._sock.settimeout(max(float(timeout), 5.0))
            fin = (b1 & 0x80) != 0
            opcode = b1 & 0x0F
            masked = (b2 & 0x80) != 0
            length = b2 & 0x7F
            if length == 126:
                length = struct.unpack("!H", self._read_exact(2))[0]
            elif length == 127:
                length = struct.unpack("!Q", self._read_exact(8))[0]
            if length > 8 * 1024 * 1024:
                raise OSError("WebSocket frame too large")
            mask_key = self._read_exact(4) if masked else None
            payload = self._read_exact(length) if length > 0 else b""
            if mask_key is not None:
                payload = bytes(b ^ mask_key[i & 3] for i, b in enumerate(payload))

            if opcode == 0x8:  # Close
                try:
                    self._send_close_frame(self._sock, code=1000)
                except OSError:
                    pass
                raise EOFError("WebSocket closed by server")
            if opcode == 0x9:  # Ping
                try:
                    self.send_frame(0xA, payload)
                except OSError:
                    pass
                continue
            if opcode == 0xA:  # Pong
                continue
            if opcode in (0x1, 0x2):
                msg_opcode = opcode
                fragments = [payload]
            elif opcode == 0x0 and msg_opcode is not None:
                fragments.append(payload)
            else:
                continue

            if fin and msg_opcode == 0x1:
                return b"".join(fragments).decode("utf-8", errors="replace")
            if fin:
                fragments = []
                msg_opcode = None


class TvSessionHub:
    """Event-driven TV session broadcaster backed by Jellyfin's native WebSocket /socket stream.

    - Uses a nonblocking wakeable pipe + `select()` on real WebSocket sockets so the worker
      sleeps the full ~25s keepalive interval with <1ms wake latency on WS frames, activity,
      subscribe/unsubscribe, or stop (zero 1 Hz busy wakeups!).
    - Supports one-shot `wait_for_session()` waiters (eliminating 0.5s HTTP polling after wake).
    - Fans out discrete TV playback transitions (play/pause/item-change/stop) to FCM when no
      foreground SSE subscriber is attached so Android `TvMediaControlService` needs zero
      screen-off WakeLocks or polling!
    """

    def __init__(
        self,
        ws_factory=None,
        idle_disconnect_sec=60.0,
        auto_start=True,
        initial_backoff_sec=1.5,
        max_backoff_sec=30.0,
        on_tv_transition=None,
    ):
        self._lock = threading.Lock()
        self._subscribers = {}  # queue -> {"session_id": str|None, "device_name": str|None, "last_sig": str|None, "last_pos": float, "last_ts": float}
        self._waiters = []  # list of (predicate, threading.Event, box_dict)
        self._wake = threading.Event()
        self._activity = threading.Event()
        self._stop = threading.Event()
        self._worker = None
        self._ws_factory = ws_factory
        self._idle_disconnect_sec = float(idle_disconnect_sec)
        self._auto_start = auto_start
        self._initial_backoff_sec = float(initial_backoff_sec)
        self._max_backoff_sec = float(max_backoff_sec)
        self._on_tv_transition = on_tv_transition
        self._bg_watch_active = False
        self._last_tv_push_state = None
        self._wake_r, self._wake_w = -1, -1
        try:
            r_fd, w_fd = os.pipe()
            for fd in (r_fd, w_fd):
                flags = fcntl.fcntl(fd, fcntl.F_GETFL)
                fcntl.fcntl(fd, fcntl.F_SETFL, flags | os.O_NONBLOCK)
                os.set_inheritable(fd, False)
            self._wake_r, self._wake_w = r_fd, w_fd
        except OSError:
            self._wake_r, self._wake_w = -1, -1

    def _signal_wake(self):
        self._wake.set()
        w_fd = self._wake_w
        if w_fd >= 0:
            try:
                os.write(w_fd, b"\x01")
            except OSError:
                pass

    def _drain_wake_pipe(self):
        r_fd = self._wake_r
        if r_fd < 0:
            return
        while True:
            try:
                if not os.read(r_fd, 4096):
                    break
            except (BlockingIOError, OSError):
                break

    def _close_wake_pipe(self):
        for attr in ("_wake_r", "_wake_w"):
            fd = getattr(self, attr, -1)
            setattr(self, attr, -1)
            if fd >= 0:
                try:
                    os.close(fd)
                except OSError:
                    pass

    def _ensure_worker_locked(self):
        if self._auto_start and not self._stop.is_set() and (self._worker is None or not self._worker.is_alive()):
            self._worker = threading.Thread(target=self._run_loop, name="tv-session-hub", daemon=True)
            self._worker.start()

    def subscribe(self, session_id=None, device_name=None):
        q = queue.Queue(maxsize=64)
        sub_info = {
            "session_id": str(session_id or "").strip() or None,
            "device_name": str(device_name or "").strip() or None,
            "last_sig": None,
            "last_pos": -1.0,
            "last_ts": 0.0,
        }
        with self._lock:
            self._subscribers[q] = sub_info
            self._ensure_worker_locked()
        self._signal_wake()
        return q

    def unsubscribe(self, q):
        with self._lock:
            self._subscribers.pop(q, None)
        self._signal_wake()

    def stop(self, timeout=2.0):
        self._stop.set()
        self._signal_wake()
        with self._lock:
            worker = self._worker
            waiters = list(self._waiters)
            self._waiters.clear()
        for _, ev, _ in waiters:
            ev.set()
        if worker is not None and worker.is_alive() and worker is not threading.current_thread():
            worker.join(timeout=timeout)
        self._close_wake_pipe()

    def notify_activity(self):
        self._activity.set()
        self._signal_wake()

    def notify_background_playback_hint(self, active=True):
        """Activate lightweight local Jellyfin WS watching while a projector TV playback is active."""
        with self._lock:
            self._bg_watch_active = bool(active) and self._on_tv_transition is not None
            if self._bg_watch_active:
                self._ensure_worker_locked()
        self._activity.set()
        self._signal_wake()

    def subscriber_count(self):
        with self._lock:
            return len(self._subscribers) + len(self._waiters) + (1 if self._bg_watch_active else 0)

    def _try_exit_worker(self):
        with self._lock:
            if self._stop.is_set() or (not self._subscribers and not self._waiters and not self._bg_watch_active):
                self._worker = None
                return True
            return False

    def wait_for_session(self, predicate, timeout_sec=15.0):
        """Subscribe a one-shot waiter woken immediately by the next matching Jellyfin WS Sessions frame."""
        ev = threading.Event()
        box = {"match": None}
        entry = (predicate, ev, box)
        with self._lock:
            self._waiters.append(entry)
            self._ensure_worker_locked()
        self._activity.set()
        self._signal_wake()
        try:
            ev.wait(timeout=max(0.0, float(timeout_sec)))
            return box["match"]
        finally:
            with self._lock:
                try:
                    self._waiters.remove(entry)
                except ValueError:
                    pass
            self._signal_wake()

    def broadcast_projector_remote(self, remote_payload):
        """Push live `projector_remote` status directly over all open `/pc/api/jellyfin/tv/stream` SSE connections."""
        with self._lock:
            queues = list(self._subscribers.keys())
        if not queues:
            return
        msg = ("projector_remote", remote_payload)
        for q in queues:
            try:
                q.put_nowait(msg)
            except queue.Full:
                try:
                    q.get_nowait()
                    q.put_nowait(msg)
                except (queue.Empty, queue.Full):
                    pass

    def _signature(self, payload, devices):
        # Compare all semantic fields except fine-grained positionTicks/positionSeconds
        sess_copy = dict(payload)
        sess_copy.pop("positionTicks", None)
        sess_copy.pop("positionSeconds", None)
        return json.dumps({"s": sess_copy, "d": devices}, sort_keys=True, separators=(",", ":"))

    def _maybe_emit_tv_transition_push(self, sessions, has_foreground_subs):
        cb = self._on_tv_transition
        if cb is None:
            return
        sess = _jellyfin_build_tv_session_payload(sessions)
        is_active = bool(sess.get("connected") and sess.get("isPlaying") and sess.get("nowPlaying"))
        np = sess.get("nowPlaying") if isinstance(sess.get("nowPlaying"), dict) else {}
        item_id = str(np.get("itemId") or "")
        is_paused = bool(sess.get("isPaused"))
        pos_ms = int(round(float(sess.get("positionSeconds") or 0.0) * 1000.0))
        dur_ms = int(round(float(sess.get("durationSeconds") or 0.0) * 1000.0))
        rate = float(sess.get("playbackRate") or 1.0)
        now_mono = time.monotonic()

        transition = None
        with self._lock:
            prev = self._last_tv_push_state
            if is_active:
                self._bg_watch_active = True
                state_str = "paused" if is_paused else "playing"
                seek_jumped = False
                if prev is not None and prev["state"] == state_str and prev["item_id"] == item_id:
                    expected_pos = prev["pos_ms"] if is_paused else (prev["pos_ms"] + int((now_mono - prev["mono"]) * 1000.0 * prev["rate"]))
                    if abs(pos_ms - expected_pos) >= 5000:
                        seek_jumped = True
                if prev is None or prev["state"] != state_str or prev["item_id"] != item_id or seek_jumped:
                    self._last_tv_push_state = {
                        "state": state_str,
                        "item_id": item_id,
                        "pos_ms": pos_ms,
                        "rate": rate,
                        "mono": now_mono,
                    }
                    if not has_foreground_subs:
                        transition = {
                            "state": state_str,
                            "session_id": sess.get("sessionId"),
                            "device_name": sess.get("deviceName"),
                            "item_id": item_id,
                            "title": np.get("title") or np.get("name") or "",
                            "subtitle": np.get("episodeCode") or "",
                            "series_name": np.get("seriesName") or "",
                            "position_ms": pos_ms,
                            "duration_ms": dur_ms,
                            "playback_rate": rate,
                            "ts_ms": int(time.time() * 1000),
                        }
            else:
                self._bg_watch_active = False
                if prev is not None and prev["state"] != "stopped":
                    self._last_tv_push_state = None
                    if not has_foreground_subs:
                        transition = {
                            "state": "stopped",
                            "session_id": sess.get("sessionId"),
                            "device_name": sess.get("deviceName"),
                            "ts_ms": int(time.time() * 1000),
                        }
                else:
                    self._last_tv_push_state = None

        if transition is not None:
            try:
                cb(transition)
            except Exception:
                pass

    def broadcast_sessions(self, sessions, force=False):
        with self._lock:
            subs = list(self._subscribers.items())
            waiters = list(self._waiters)
        # Wake any one-shot session waiters immediately!
        for pred, ev, box in waiters:
            if ev.is_set():
                continue
            try:
                matched = pred(sessions)
            except Exception:
                matched = None
            if matched:
                box["match"] = matched
                ev.set()

        bus_has_tv = EVENT_BUS.subscriber_count("tv_session") > 0
        has_fg_subs = bool(subs) or bus_has_tv
        self._maybe_emit_tv_transition_push(sessions, has_foreground_subs=has_fg_subs)

        if SYNCPLAY_PUBLISHER is not None:
            SYNCPLAY_PUBLISHER.notify_activity()

        if not subs and not bus_has_tv:
            return
        devices = _jellyfin_build_devices_payload(sessions)["devices"]
        if bus_has_tv:
            default_sess = _jellyfin_build_tv_session_payload(sessions)
            EVENT_BUS.publish("tv_session", "tv_session", {"session": default_sess, "devices": devices})
        now = time.monotonic()
        for q, info in subs:
            sess_payload = _jellyfin_build_tv_session_payload(
                sessions,
                device_name=info["device_name"],
                session_id=info["session_id"],
            )
            sig = self._signature(sess_payload, devices)
            pos = float(sess_payload.get("positionSeconds") or 0.0)
            is_playing = bool(sess_payload.get("isPlaying"))
            pos_changed = is_playing and abs(pos - info["last_pos"]) >= 0.75
            periodic_sync = is_playing and (now - info["last_ts"]) >= 4.0
            if not force and sig == info["last_sig"] and not pos_changed and not periodic_sync:
                continue
            info["last_sig"] = sig
            info["last_pos"] = pos
            info["last_ts"] = now
            msg = ("session", {"session": sess_payload, "devices": devices})
            try:
                q.put_nowait(msg)
            except queue.Full:
                try:
                    q.get_nowait()
                    q.put_nowait(msg)
                except (queue.Empty, queue.Full):
                    pass

    def _refresh_via_http(self, force=True):
        try:
            key = _jellyfin_api_key()
            sessions = _jellyfin_get_sessions(key, timeout=8)
            self.broadcast_sessions(sessions, force=force)
        except Exception:
            pass

    def _wait_ws_or_wake(self, ws, poll_timeout):
        """Wait for WebSocket data or wake-pipe signal using `select()` on real sockets (0 idle 1s wakeups)."""
        sock = getattr(ws, "_sock", None)
        buf = getattr(ws, "_buf", None)
        if sock is not None and self._wake_r >= 0:
            try:
                sfd = sock.fileno()
            except Exception:
                sfd = -1
            if sfd >= 0:
                if buf:
                    return ws.recv_text(timeout=min(poll_timeout, 5.0))
                rlist, _, _ = select.select([sfd, self._wake_r], [], [], poll_timeout)
                if self._wake_r in rlist:
                    self._drain_wake_pipe()
                    self._wake.clear()
                if sfd not in rlist:
                    return None
                return ws.recv_text(timeout=5.0)
        return ws.recv_text(timeout=min(1.0, poll_timeout))

    def _run_loop(self):
        backoff = self._initial_backoff_sec
        while not self._stop.is_set():
            if self.subscriber_count() == 0:
                if self._try_exit_worker():
                    return
                continue

            ws = None
            sessions_active = False
            clean_exit = False
            try:
                key = _jellyfin_api_key()
                ws = self._ws_factory(JELLYFIN_URL, key) if self._ws_factory else _JellyfinWebSocketClient(JELLYFIN_URL, key)
                ws.connect()
                ws.send_json({"MessageType": "SessionsStart", "Data": "0,1500"})
                sessions_active = True
                backoff = self._initial_backoff_sec
                keepalive_interval = 25.0
                last_keepalive = time.monotonic()
                empty_since = None

                while not self._stop.is_set():
                    subs = self.subscriber_count()
                    if subs == 0:
                        if sessions_active:
                            ws.send_json({"MessageType": "SessionsStop"})
                            sessions_active = False
                        if empty_since is None:
                            empty_since = time.monotonic()
                        if time.monotonic() - empty_since >= self._idle_disconnect_sec:
                            if self._try_exit_worker():
                                clean_exit = True
                                break
                            empty_since = None
                            continue
                    else:
                        empty_since = None
                        if not sessions_active:
                            ws.send_json({"MessageType": "SessionsStart", "Data": "0,1500"})
                            sessions_active = True

                    if self._activity.is_set():
                        self._activity.clear()
                        if self.subscriber_count() > 0:
                            self._refresh_via_http(force=True)

                    now = time.monotonic()
                    if now - last_keepalive >= keepalive_interval:
                        ws.send_json({"MessageType": "KeepAlive"})
                        last_keepalive = now

                    poll_timeout = max(0.05, keepalive_interval - (time.monotonic() - last_keepalive))
                    if empty_since is not None:
                        rem_idle = self._idle_disconnect_sec - (time.monotonic() - empty_since)
                        if rem_idle <= 0:
                            if self._try_exit_worker():
                                clean_exit = True
                                break
                            empty_since = None
                            continue
                        poll_timeout = min(poll_timeout, max(0.05, rem_idle))

                    raw = self._wait_ws_or_wake(ws, poll_timeout)
                    if raw is None:
                        continue
                    try:
                        frame = json.loads(raw)
                    except ValueError:
                        continue
                    if not isinstance(frame, dict):
                        continue
                    mtype = str(frame.get("MessageType") or "")
                    if mtype == "Sessions" and isinstance(frame.get("Data"), list):
                        self.broadcast_sessions(frame["Data"], force=False)
                    elif mtype == "LibraryChanged":
                        data_obj = frame.get("Data") if isinstance(frame.get("Data"), dict) else {}
                        changed_ids = []
                        for k in ("ItemsUpdated", "ItemsAdded", "ItemsRemoved"):
                            vals = data_obj.get(k)
                            if isinstance(vals, list):
                                changed_ids.extend(v for v in vals if isinstance(v, str) and v.strip())
                        if changed_ids:
                            for cid in changed_ids:
                                _watch_service().notify_item_updated(cid)
                        else:
                            _watch_service().notify_item_updated(None)
                        self._refresh_via_http(force=True)
                    elif mtype == "ForceKeepAlive":
                        sec = _jellyfin_safe_int(frame.get("Data"))
                        if sec and sec >= 2:
                            keepalive_interval = max(1.0, min(30.0, sec / 2.0))
                        ws.send_json({"MessageType": "KeepAlive"})
                        last_keepalive = time.monotonic()
                    elif mtype == "KeepAlive":
                        # Server-sent KeepAlive is only an acknowledgement; never echo it back
                        # or we enter an infinite ping-pong loop with Jellyfin.
                        pass

                if sessions_active:
                    try:
                        ws.send_json({"MessageType": "SessionsStop"})
                    except OSError:
                        pass
                if clean_exit or self._stop.is_set():
                    return
            except Exception:
                if ws is not None:
                    ws.close()
                    ws = None
                if self._stop.is_set():
                    self._try_exit_worker()
                    return
                if self.subscriber_count() == 0:
                    if self._try_exit_worker():
                        return
                    continue
                # Back off exponentially on real failures without letting _wake bypass backoff
                deadline = time.monotonic() + backoff
                while not self._stop.is_set() and self.subscriber_count() > 0:
                    rem = deadline - time.monotonic()
                    if rem <= 0:
                        break
                    if self._wake.wait(timeout=min(rem, 1.0)):
                        self._wake.clear()
                        self._drain_wake_pipe()
                        if self._activity.is_set():
                            self._activity.clear()
                            if self.subscriber_count() > 0:
                                self._refresh_via_http(force=True)
                backoff = min(self._max_backoff_sec, backoff * 2.0)
            finally:
                if ws is not None:
                    ws.close()
        self._try_exit_worker()


_TV_SESSION_HUB = None
_TV_SESSION_HUB_LOCK = threading.Lock()


def _tv_session_hub():
    global _TV_SESSION_HUB
    with _TV_SESSION_HUB_LOCK:
        if _TV_SESSION_HUB is None:
            on_tx = (lambda info: NOTIFY.send_tv_session_transition(info)) if NOTIFY is not None else None
            _TV_SESSION_HUB = TvSessionHub(on_tv_transition=on_tx)
        return _TV_SESSION_HUB


_JF_IMAGE_CACHE_LOCK = threading.Lock()
_JF_IMAGE_CACHE = collections.OrderedDict()  # key -> (ts, data, ctype, etag)
_JF_IMAGE_CACHE_BYTES = 0
_JF_IMAGE_CACHE_MAX_BYTES = 20 * 1024 * 1024
_JF_IMAGE_CACHE_MAX_ITEM_BYTES = 4 * 1024 * 1024
_JF_IMAGE_CACHE_TTL_SEC = 3600.0


def _etag_matches(if_none_match, etag):
    if not if_none_match or not etag:
        return False
    def _norm(tag):
        t = tag.strip()
        if t.startswith("W/"):
            t = t[2:].strip()
        return t
    target = _norm(etag)
    for cand in if_none_match.split(","):
        c = cand.strip()
        if c == "*" or _norm(c) == target:
            return True
    return False


def _jf_image_cache_get(cache_key):
    global _JF_IMAGE_CACHE_BYTES
    now = time.monotonic()
    with _JF_IMAGE_CACHE_LOCK:
        entry = _JF_IMAGE_CACHE.get(cache_key)
        if not entry:
            return None
        ts, data, ctype, etag = entry
        if (now - ts) > _JF_IMAGE_CACHE_TTL_SEC:
            _JF_IMAGE_CACHE.pop(cache_key, None)
            _JF_IMAGE_CACHE_BYTES = max(0, _JF_IMAGE_CACHE_BYTES - len(data))
            return None
        _JF_IMAGE_CACHE.move_to_end(cache_key)
        return data, ctype, etag


def _jf_image_cache_put(cache_key, data, ctype, etag):
    global _JF_IMAGE_CACHE_BYTES
    n = len(data)
    if n <= 0 or n > _JF_IMAGE_CACHE_MAX_ITEM_BYTES:
        return
    now = time.monotonic()
    with _JF_IMAGE_CACHE_LOCK:
        prev = _JF_IMAGE_CACHE.pop(cache_key, None)
        if prev is not None:
            _JF_IMAGE_CACHE_BYTES = max(0, _JF_IMAGE_CACHE_BYTES - len(prev[1]))
        _JF_IMAGE_CACHE[cache_key] = (now, data, ctype, etag)
        _JF_IMAGE_CACHE_BYTES += n
        while _JF_IMAGE_CACHE_BYTES > _JF_IMAGE_CACHE_MAX_BYTES and len(_JF_IMAGE_CACHE) > 1:
            _, evicted = _JF_IMAGE_CACHE.popitem(last=False)
            _JF_IMAGE_CACHE_BYTES = max(0, _JF_IMAGE_CACHE_BYTES - len(evicted[1]))


def jellyfin_proxy_image(item_id, image_type_name="Primary", series_id=None, max_width=None, quality=None, include_etag=False, image_index=None):
    """Fetch a Jellyfin item image (Primary/Backdrop/Thumb/Logo/Chapter) server-side without exposing API credentials."""
    def _ret(code, payload, ctype, etag=None):
        return (code, payload, ctype, etag) if include_etag else (code, payload, ctype)

    if not isinstance(item_id, str) or not JELLYFIN_ITEM_ID_RE.match(item_id):
        return _ret(400, {"error": "invalid Jellyfin item id"}, None)
    img_type = JELLYFIN_IMAGE_TYPES.get(str(image_type_name or "Primary").strip().lower())
    if not img_type:
        return _ret(400, {"error": "unsupported image type"}, None)

    chapter_idx = None
    if img_type == "Chapter":
        chapter_idx = _jellyfin_safe_int(image_index)
        if chapter_idx is None or chapter_idx < 0 or chapter_idx > 10000:
            return _ret(400, {"error": "invalid chapter imageIndex"}, None)

    mw = _jellyfin_safe_int(max_width)
    mw = max(64, min(1920, mw)) if mw is not None else 600
    qual = _jellyfin_safe_int(quality)
    qual = max(10, min(100, qual)) if qual is not None else 85

    fallback_series_id = (
        series_id.strip()
        if isinstance(series_id, str) and JELLYFIN_ITEM_ID_RE.match(series_id.strip()) and series_id.strip() != item_id
        else None
    )

    cache_key = (JELLYFIN_URL, item_id, img_type, fallback_series_id, mw, qual, chapter_idx)
    cached = _jf_image_cache_get(cache_key)
    if cached is not None:
        c_data, c_ctype, c_etag = cached
        return _ret(200, c_data, c_ctype, c_etag)

    try:
        key = _jellyfin_api_key()
    except (OSError, ValueError) as e:
        return _ret(502, {"error": clip(f"Jellyfin key error: {e}", 240)}, None)

    qs = urllib.parse.urlencode({"maxWidth": str(mw), "quality": str(qual)})
    headers = {"Authorization": f'MediaBrowser Token="{key}"'}
    candidates = [item_id] + ([fallback_series_id] if fallback_series_id else [])

    for idx, candidate in enumerate(candidates):
        if img_type == "Chapter":
            url = f"{JELLYFIN_URL}/Items/{candidate}/Images/Chapter/{chapter_idx}?{qs}"
        else:
            url = f"{JELLYFIN_URL}/Items/{candidate}/Images/{img_type}?{qs}"
        try:
            _, resp_hdrs, data = http_pool_mod.request_bytes(
                "GET", url, headers=headers, timeout=10, max_bytes=8 * 1024 * 1024
            )
            raw_ct = (resp_hdrs.get("content-type") or "").split(";", 1)[0].strip().lower()
            ctype = raw_ct if raw_ct.startswith("image/") else (image_type(data) or "image/jpeg")
            etag = (resp_hdrs.get("etag") or "").strip() or f'"{hashlib.sha256(data).hexdigest()[:16]}"'
            _jf_image_cache_put(cache_key, data, ctype, etag)
            return _ret(200, data, ctype, etag)
        except urllib.error.HTTPError as e:
            if e.code == 404 and idx + 1 < len(candidates):
                continue
            if e.code == 404:
                return _ret(404, {"error": "image not found"}, None)
            return _ret(502, {"error": clip(f"Jellyfin image fetch failed: HTTP {e.code}", 240)}, None)
        except (OSError, ValueError) as e:
            return _ret(502, {"error": clip(f"Jellyfin image fetch failed: {e}", 240)}, None)
    return _ret(404, {"error": "image not found"}, None)


def _jellyfin_send_remote_command(key, session_id, item_id, media_type, title="", start_position_ticks=None):
    sid = urllib.parse.quote(session_id, safe="")
    if media_type == "tv":
        qs = urllib.parse.urlencode({
            "itemId": item_id,
            "itemType": "Series",
            "itemName": title,
        })
        url = f"{JELLYFIN_URL}/Sessions/{sid}/Viewing?{qs}"
        action = "view"
    else:
        params = {
            "itemIds": item_id,
            "playCommand": "PlayNow",
        }
        if isinstance(start_position_ticks, int) and start_position_ticks > 0:
            params["startPositionTicks"] = str(start_position_ticks)
        qs = urllib.parse.urlencode(params)
        url = f"{JELLYFIN_URL}/Sessions/{sid}/Playing?{qs}"
        action = "play"
    req = urllib.request.Request(
        url, data=b"", method="POST",
        headers={"Authorization": f'MediaBrowser Token="{key}"'},
    )
    with urllib.request.urlopen(req, timeout=10) as r:
        r.read()
    return action


_PROJECTOR_WAKE_SESSION_ID = "projector:wake"
_PROJECTOR_SESSION_WAIT_TIMEOUT = 15.0
_PROJECTOR_SESSION_POLL_INTERVAL = 0.5


def _is_projector_target_device(target_device, projector_name):
    t = str(target_device or "").strip().lower()
    p = str(projector_name or "").strip().lower()
    if not t:
        return True
    if p and (t == p or p in t or t in p):
        return True
    return "projector" in t or "lumio" in t


def _wait_for_projector_jellyfin_session(api_key, projector_name, timeout_sec=None, poll_interval=None):
    """Wait for the projector's Jellyfin TV session via TvSessionHub WS stream (fallback to HTTP check)."""
    wait_s = _PROJECTOR_SESSION_WAIT_TIMEOUT if timeout_sec is None else float(timeout_sec)
    step_s = _PROJECTOR_SESSION_POLL_INTERVAL if poll_interval is None else float(poll_interval)

    def _find_match(sessions):
        return _jellyfin_find_tv_session(
            sessions,
            projector_name,
            explicit_device=True,
        ) or _jellyfin_find_tv_session(
            sessions,
            projector_name,
            explicit_device=False,
        )

    # Fast initial check in case the TV app is already registered.
    try:
        sessions = _jellyfin_get_sessions(api_key, timeout=6)
    except (OSError, ValueError):
        sessions = []
    match = _find_match(sessions)
    if match or wait_s <= 0:
        return match

    # Use TvSessionHub WebSocket stream when running in live server mode (skip if tests patched _jellyfin_get_sessions).
    hub = _TV_SESSION_HUB
    if hub is not None and poll_interval is None:
        ws_match = hub.wait_for_session(_find_match, timeout_sec=wait_s)
        if ws_match:
            return ws_match
        try:
            sessions = _jellyfin_get_sessions(api_key, timeout=6)
        except (OSError, ValueError):
            sessions = []
        return _find_match(sessions)

    deadline = time.monotonic() + max(wait_s, 0.0)
    while time.monotonic() < deadline:
        time.sleep(min(step_s, max(0.01, deadline - time.monotonic())))
        try:
            sessions = _jellyfin_get_sessions(api_key, timeout=6)
        except (OSError, ValueError):
            sessions = []
        session = _find_match(sessions)
        if session:
            return session
    return None


def _jellyfin_send_syncplay_handoff_command(
    key,
    session_id,
    item_id,
    group_id=None,
    group_name="Watch Together",
    start_position_ticks=None,
):
    """Send a Jellyfin-valid GeneralCommand (`SendString`) instructing Projector TV to start/join SyncPlay."""
    sid = urllib.parse.quote(session_id, safe="")
    clean_gid = str(group_id or "").strip()
    clean_name = str(group_name or "").strip()[:80] or "Watch Together"
    if clean_gid:
        sp_action = "join"
        cmd_str = f"syncplay:join:{clean_gid}"
    else:
        sp_action = "create"
        cmd_str = "syncplay:create"

    args = {
        "String": cmd_str,
        "SyncPlayAction": sp_action,
        "SyncPlayGroupId": clean_gid,
        "SyncPlayGroupName": clean_name,
        "ItemId": str(item_id or ""),
        "StartPositionTicks": str(int(start_position_ticks) if isinstance(start_position_ticks, int) and start_position_ticks > 0 else 0),
    }
    payload = json.dumps({"Name": "SendString", "Arguments": args}).encode("utf-8")
    req = urllib.request.Request(
        f"{JELLYFIN_URL}/Sessions/{sid}/Command",
        data=payload,
        method="POST",
        headers={
            "Authorization": f'MediaBrowser Token="{key}"',
            "Content-Type": "application/json",
        },
    )
    with urllib.request.urlopen(req, timeout=10) as r:
        r.read()
    return {
        "requested": True,
        "action": sp_action,
        "groupId": clean_gid or None,
        "groupName": clean_name,
        "dispatched": True,
    }


def jellyfin_play_on_tv(body):
    """Send an available movie, TV show, or specific episode to the configured Jellyfin Android TV session.
    Accepts optional `jellyfinItemId` (32-hex) to play a specific item/episode directly on TV.
    When `autoWake=True` (or `sessionId="projector:wake"`) and no session is active for the projector,
    wakes the Lumio Arc 7 via WoL + ADB, launches Jellyfin TV, waits for its session, and dispatches playback.
    When `startSyncPlay=True` or `syncPlayGroupId` is provided, also dispatches a SyncPlay create/join
    handoff command to the target TV session."""
    raw_jf_item_id = body.get("jellyfinItemId")
    explicit_item_id = None
    if raw_jf_item_id is not None and str(raw_jf_item_id).strip():
        cand = str(raw_jf_item_id).strip()
        if not JELLYFIN_ITEM_ID_RE.match(cand):
            return 400, {"ok": False, "error": "Invalid jellyfinItemId."}
        explicit_item_id = cand

    media_url = body.get("mediaUrl")
    tmdb_id_raw = body.get("tmdbId")
    tmdb_id = None
    if tmdb_id_raw is not None and not isinstance(tmdb_id_raw, bool):
        try:
            val = int(tmdb_id_raw)
            if val > 0:
                tmdb_id = val
        except (TypeError, ValueError):
            pass
    raw_mt = str(body.get("mediaType") or "").strip().lower()
    if raw_mt == "episode":
        media_type = "episode"
    elif raw_mt == "tv":
        media_type = "tv"
    else:
        media_type = "movie"
    start_pos_ticks = _jellyfin_safe_int(body.get("startPositionTicks"))
    if start_pos_ticks is not None and start_pos_ticks <= 0:
        start_pos_ticks = None
    title = str(body.get("title") or "").strip()
    explicit_sid = str(body.get("sessionId") or "").strip() or None
    auto_wake = bool(body.get("autoWake"))
    if explicit_sid == _PROJECTOR_WAKE_SESSION_ID:
        explicit_sid = None
        auto_wake = True
    raw_sp_gid = str(body.get("syncPlayGroupId") or "").strip()
    if raw_sp_gid and not re.fullmatch(r"[0-9A-Za-z_-]{4,80}", raw_sp_gid):
        return 400, {"ok": False, "error": "Invalid syncPlayGroupId."}
    syncplay_group_id = raw_sp_gid or None
    start_syncplay = bool(body.get("startSyncPlay")) or (syncplay_group_id is not None)
    syncplay_group_name = str(body.get("syncPlayGroupName") or "").strip()[:80] or "Watch Together"
    target_device, explicit_device = _jellyfin_resolve_target_device(body.get("deviceName"))

    try:
        key = _jellyfin_api_key()
        item_id = explicit_item_id or _jellyfin_extract_item_id(media_url)
        if not item_id and tmdb_id is not None:
            lookup_mt = "tv" if media_type == "tv" else "movie"
            item_id = _jellyfin_lookup_item_by_tmdb(key, tmdb_id, lookup_mt)
        if not item_id:
            return 404, {"ok": False, "error": "Item not found in Jellyfin library."}

        # For a TV series, resolve the resume / next-up / first episode so the projector plays directly
        # instead of only opening the Series details page (/Sessions/{sid}/Viewing).
        if media_type == "tv":
            try:
                ws = _watch_service()
                uid = ws._jf_user_id(timeout=4)
                resolved_ep, resolved_pos_ticks = ws._resolve_series_episode(uid, item_id)
                if resolved_ep:
                    item_id = resolved_ep
                    media_type = "episode"
                    if start_pos_ticks is None and resolved_pos_ticks:
                        start_pos_ticks = resolved_pos_ticks
            except Exception:
                pass

        sessions = _jellyfin_get_sessions(key, timeout=10)
        session = _jellyfin_find_tv_session(
            sessions,
            target_device,
            explicit_device=explicit_device,
            session_id=explicit_sid,
        )
        woke_projector = False
        if not session and auto_wake:
            proj_ctrl = _projector_controller()
            proj_name = proj_ctrl.projector_name()
            if not explicit_device or _is_projector_target_device(target_device, proj_name):
                wcode, wres = proj_ctrl.wake_and_launch_jellyfin()
                if wcode != 200 or not wres.get("ok"):
                    return wcode, {
                        "ok": False,
                        "code": "projector_wake_failed",
                        "error": wres.get("error") or f"Failed to wake {proj_name}.",
                    }
                session = _wait_for_projector_jellyfin_session(key, proj_name)
                if not session:
                    return 504, {
                        "ok": False,
                        "code": "tv_session_timeout",
                        "error": (
                            f"{proj_name} woke up, but Jellyfin TV did not connect "
                            f"within {int(_PROJECTOR_SESSION_WAIT_TIMEOUT)}s."
                        ),
                    }
                woke_projector = True

        if not session:
            return _jellyfin_tv_offline_response(target_device, explicit_device=explicit_device)

        sid = str(session["Id"])
        action = _jellyfin_send_remote_command(
            key, sid, item_id, media_type, title=title, start_position_ticks=start_pos_ticks
        )
        syncplay_info = None
        if start_syncplay:
            try:
                syncplay_info = _jellyfin_send_syncplay_handoff_command(
                    key,
                    sid,
                    item_id,
                    group_id=syncplay_group_id,
                    group_name=syncplay_group_name,
                    start_position_ticks=start_pos_ticks,
                )
            except (OSError, ValueError) as e:
                syncplay_info = {
                    "requested": True,
                    "action": "join" if syncplay_group_id else "create",
                    "groupId": syncplay_group_id,
                    "groupName": syncplay_group_name,
                    "dispatched": False,
                    "error": clip(f"SyncPlay handoff failed: {e}", 200),
                }
        if _TV_SESSION_HUB is not None:
            _TV_SESSION_HUB.notify_activity()
        device_label = str(session.get("DeviceName") or session.get("Client") or target_device)
        out = {"ok": True, "device": device_label, "sessionId": sid, "action": action, "itemId": item_id}
        if woke_projector:
            out["wokeProjector"] = True
        if syncplay_info is not None:
            out["syncPlay"] = syncplay_info
        return 200, out
    except (OSError, ValueError) as e:
        return 502, {"ok": False, "error": clip(f"Jellyfin play on TV failed: {e}", 240)}


def kbd_lock_status(run_fn=None):
    global _KBD_LOCK_CACHE_TS, _KBD_LOCK_CACHE_VALUE
    use_cache = run_fn is None and subprocess.run is _ORIG_SUBPROCESS_RUN
    if use_cache:
        now = time.monotonic()
        with _KBD_LOCK_CACHE_LOCK:
            if _KBD_LOCK_CACHE_VALUE is not None and (now - _KBD_LOCK_CACHE_TS) < _SERVICES_CACHE_TTL:
                return dict(_KBD_LOCK_CACHE_VALUE)
        # Reuse warm list_services() cache if available (zero subprocess forks)
        with _SERVICES_CACHE_LOCK:
            if _SERVICES_CACHE_VALUE is not None and (now - _SERVICES_CACHE_TS) < _SERVICES_CACHE_TTL:
                for svc in _SERVICES_CACHE_VALUE:
                    if svc.get("unit") == KBD_LOCK_UNIT:
                        state = svc.get("active") or "inactive"
                        res = {"available": True, "enabled": state == "active", "active": state}
                        with _KBD_LOCK_CACHE_LOCK:
                            _KBD_LOCK_CACHE_VALUE = res
                            _KBD_LOCK_CACHE_TS = now
                        return dict(res)
    if KBD_LOCK_UNIT not in own_units():
        return {"available": False, "enabled": False, "active": "missing"}
    run = run_fn or subprocess.run
    p = run(["systemctl", "--user", "is-active", KBD_LOCK_UNIT], capture_output=True, text=True, timeout=10)
    state = (p.stdout or "").strip() or "inactive"
    res = {"available": True, "enabled": state == "active", "active": state}
    if use_cache:
        with _KBD_LOCK_CACHE_LOCK:
            _KBD_LOCK_CACHE_VALUE = res
            _KBD_LOCK_CACHE_TS = time.monotonic()
    return dict(res)


def kbd_lock_set(body, run_fn=None):
    enabled = body.get("enabled")
    if not isinstance(enabled, bool):
        return 400, {"error": "enabled must be true or false"}
    if KBD_LOCK_UNIT not in own_units():
        return 404, {"error": f"{KBD_LOCK_UNIT} is not installed"}
    action = "start" if enabled else "stop"
    run = run_fn or subprocess.run
    p = run(["systemctl", "--user", action, KBD_LOCK_UNIT], capture_output=True, text=True, timeout=15)
    if p.returncode:
        return 500, {"error": p.stderr.strip() or f"{action} failed"}
    invalidate_services_cache()
    invalidate_health_cache()
    return 200, kbd_lock_status(run_fn=run_fn)


SEERR_NATIVE_FILTERS = (
    "all", "pending", "approved", "processing", "available",
    "unavailable", "failed", "deleted", "completed",
)
SEERR_LOCAL_FILTERS = ("partial", "grabbing", "requested", "declined", "blocklisted")
SEERR_ALL_FILTERS = set(SEERR_NATIVE_FILTERS) | set(SEERR_LOCAL_FILTERS)
_SEERR_CERT_COUNTRIES = ("US", "IN", "GB", "CA", "AU")
_SEERR_MOVIE_CREW_JOBS = (
    "Director", "Screenplay", "Writer", "Story",
    "Director of Photography", "Original Music Composer",
)
_SEERR_TV_CREW_JOBS = ("Creator", "Showrunner", "Executive Producer", "Director")
_SEERR_REQ_STATUS_MAP = {
    1: "pending",
    2: "approved",
    3: "declined",
    4: "failed",
    5: "completed",
}


class SeerrClient:
    """Thin authenticated proxy to the local Seerr API + IMDb/TMDB/Letterboxd link resolver."""

    _DETAILS_CACHE_TTL_SEC = 600.0
    _DETAILS_CACHE_MAX_ITEMS = 128

    def __init__(self, url=SEERR_URL, settings_file=SEERR_SETTINGS):
        self.url = url.rstrip("/")
        self.settings_file = settings_file
        self._lock = threading.Lock()
        self._meta_cache = {}  # (media_type, tmdb_id) -> {title, year, poster, collection}
        self._details_static_cache = collections.OrderedDict()  # (media_type, tid) -> (ts, dict)

    def invalidate_details(self, media_type=None, tmdb_id=None):
        with self._lock:
            if media_type and tmdb_id is not None:
                try:
                    self._details_static_cache.pop((str(media_type), int(tmdb_id)), None)
                except (TypeError, ValueError):
                    pass
            else:
                self._details_static_cache.clear()

    def clear_details_cache(self):
        self.invalidate_details()

    def _api_key(self):
        return _read_seerr_api_key(self.settings_file)

    def _req(self, method, path, body=None, timeout=10):
        key = self._api_key()
        headers = {"X-Api-Key": key, "Accept": "application/json"}
        data = None
        if body is not None:
            data = json.dumps(body).encode()
            headers["Content-Type"] = "application/json"
        return http_pool_mod.request_json(method, f"{self.url}/api/v1{path}", headers=headers, body=data, timeout=timeout)

    @staticmethod
    def _poster(path, size="w300"):
        if not path or not isinstance(path, str):
            return None
        if path.startswith("http://") or path.startswith("https://"):
            return path
        return f"https://image.tmdb.org/t/p/{size}{path}"

    @staticmethod
    def _media_status(media_info):
        if not isinstance(media_info, dict):
            return "none"
        st = media_info.get("status")
        dl = media_info.get("downloadStatus") or []
        if st == 5:
            return "available"
        if st == 7:
            return "deleted"
        if st == 6:
            return "blocklisted"
        if st == 4:
            return "partial"
        if dl:
            return "grabbing"
        if st in (2, 3):
            return "requested"
        return "none"

    @staticmethod
    def _year(date_str):
        m = re.match(r"^(\d{4})", str(date_str or ""))
        return int(m.group(1)) if m else None

    @staticmethod
    def _vote_avg(val):
        try:
            f = float(val)
            return round(f, 1) if f > 0 else None
        except (TypeError, ValueError):
            return None

    @staticmethod
    def _pos_int(val):
        try:
            n = int(val)
            return n if n > 0 else None
        except (TypeError, ValueError):
            return None

    def _extract_collection(self, d):
        col = d.get("collection") or d.get("belongs_to_collection")
        if not isinstance(col, dict):
            return None
        try:
            cid = int(col.get("id") or 0)
        except (TypeError, ValueError):
            return None
        if cid <= 0:
            return None
        cname = col.get("name") or col.get("title") or ""
        if not cname:
            return None
        return {
            "id": cid,
            "name": clip(cname, 160),
            "poster": self._poster(col.get("posterPath") or col.get("poster_path")),
        }

    def _normalize_item(self, x, forced_type=None):
        mtype = forced_type or x.get("mediaType")
        if mtype == "collection":
            title = x.get("name") or x.get("title") or "Untitled Collection"
            return {
                "id": int(x.get("id") or 0),
                "mediaType": "collection",
                "title": clip(title, 160),
                "year": None,
                "poster": self._poster(x.get("posterPath")),
                "overview": clip(x.get("overview") or "", 240),
                "status": "none",
            }
        if mtype not in ("movie", "tv"):
            return None
        title = x.get("title") or x.get("name") or x.get("originalTitle") or x.get("originalName") or "Untitled"
        year = self._year(x.get("releaseDate") or x.get("firstAirDate"))
        item = {
            "id": int(x.get("id") or 0),
            "mediaType": mtype,
            "title": clip(title, 160),
            "year": year,
            "poster": self._poster(x.get("posterPath")),
            "overview": clip(x.get("overview") or "", 240),
            "status": self._media_status(x.get("mediaInfo")),
        }
        va = self._vote_avg(x.get("voteAverage"))
        if va is not None:
            item["voteAverage"] = va
        return item

    @staticmethod
    def _extract_certification(d, media_type):
        if media_type == "movie":
            results = (d.get("releases") or {}).get("results") or []
            by_country = {}
            for entry in results:
                if not isinstance(entry, dict):
                    continue
                cc = str(entry.get("iso_3166_1") or "").upper()
                rdates = entry.get("release_dates") or []
                theatrical = None
                fallback = None
                for rd in rdates:
                    if not isinstance(rd, dict):
                        continue
                    cert = str(rd.get("certification") or "").strip()
                    if not cert:
                        continue
                    if rd.get("type") == 3 and theatrical is None:
                        theatrical = cert
                    if fallback is None:
                        fallback = cert
                chosen = theatrical or fallback
                if chosen and cc not in by_country:
                    by_country[cc] = chosen
            for cc in _SEERR_CERT_COUNTRIES:
                if cc in by_country:
                    return by_country[cc]
            return next(iter(by_country.values()), None)
        results = (d.get("contentRatings") or {}).get("results") or []
        by_country = {}
        for entry in results:
            if not isinstance(entry, dict):
                continue
            cc = str(entry.get("iso_3166_1") or "").upper()
            rating = str(entry.get("rating") or "").strip()
            if rating and cc not in by_country:
                by_country[cc] = rating
        for cc in _SEERR_CERT_COUNTRIES:
            if cc in by_country:
                return by_country[cc]
        return next(iter(by_country.values()), None)

    def _fetch_remote_ratings(self, media_type, tid):
        if media_type == "movie":
            try:
                return self._req("GET", f"/movie/{tid}/ratingscombined", timeout=6)
            except urllib.error.HTTPError as e:
                if e.code != 404:
                    return None
                try:
                    return self._req("GET", f"/movie/{tid}/ratings", timeout=6)
                except Exception:
                    return None
            except Exception:
                return None
        try:
            return self._req("GET", f"/tv/{tid}/ratings", timeout=6)
        except Exception:
            return None

    def _build_ratings(self, d, remote):
        ratings = {}
        va = self._vote_avg(d.get("voteAverage"))
        vc = self._pos_int(d.get("voteCount"))
        if va is not None:
            ratings["tmdb"] = {"score": va, "count": vc or 0}
        if isinstance(remote, dict):
            rt_raw = remote.get("rt") if isinstance(remote.get("rt"), dict) else (
                remote if ("criticsScore" in remote or "audienceScore" in remote) else None
            )
            if isinstance(rt_raw, dict):
                cs = rt_raw.get("criticsScore")
                aus = rt_raw.get("audienceScore")
                if cs is not None or aus is not None:
                    rt_out = {}
                    if cs is not None:
                        try:
                            rt_out["criticsScore"] = int(round(float(cs)))
                        except (TypeError, ValueError):
                            pass
                    if rt_raw.get("criticsRating"):
                        rt_out["criticsRating"] = str(rt_raw["criticsRating"])
                    if aus is not None:
                        try:
                            rt_out["audienceScore"] = int(round(float(aus)))
                        except (TypeError, ValueError):
                            pass
                    if rt_raw.get("audienceRating"):
                        rt_out["audienceRating"] = str(rt_raw["audienceRating"])
                    if rt_raw.get("url"):
                        rt_out["url"] = str(rt_raw["url"])
                    if rt_out:
                        ratings["rt"] = rt_out
            imdb_raw = remote.get("imdb")
            if isinstance(imdb_raw, dict) and imdb_raw.get("criticsScore") is not None:
                sc = self._vote_avg(imdb_raw.get("criticsScore"))
                if sc is not None:
                    imdb_out = {"score": sc}
                    cnt = self._pos_int(imdb_raw.get("criticsScoreCount"))
                    if cnt is not None:
                        imdb_out["count"] = cnt
                    if imdb_raw.get("url"):
                        imdb_out["url"] = str(imdb_raw["url"])
                    ratings["imdb"] = imdb_out
        return ratings

    def _extract_cast_and_crew(self, d, media_type):
        credits_raw = d.get("credits") if isinstance(d.get("credits"), dict) else {}
        cast = []
        seen_cast = set()
        for c in credits_raw.get("cast") or []:
            if not isinstance(c, dict):
                continue
            pid = self._pos_int(c.get("id"))
            name = str(c.get("name") or "").strip()
            if not pid or not name or pid in seen_cast:
                continue
            seen_cast.add(pid)
            cast.append({
                "id": pid,
                "name": clip(name, 100),
                "character": clip(str(c.get("character") or "").strip(), 120),
                "profilePath": self._poster(c.get("profilePath") or c.get("profile_path"), "w185"),
            })
            if len(cast) >= 20:
                break

        priority_jobs = _SEERR_MOVIE_CREW_JOBS if media_type == "movie" else _SEERR_TV_CREW_JOBS
        job_rank = {job: idx for idx, job in enumerate(priority_jobs)}
        crew_by_id = {}

        def _add_crew(pid, name, job, dept, ppath, rank):
            if not pid or not name:
                return
            if pid not in crew_by_id:
                crew_by_id[pid] = {
                    "id": pid,
                    "name": clip(name, 100),
                    "jobs": [job],
                    "department": dept,
                    "profilePath": self._poster(ppath, "w185"),
                    "rank": rank,
                }
            else:
                entry = crew_by_id[pid]
                if job not in entry["jobs"]:
                    entry["jobs"].append(job)
                if rank < entry["rank"]:
                    entry["rank"] = rank
                if not entry["profilePath"] and ppath:
                    entry["profilePath"] = self._poster(ppath, "w185")

        if media_type == "tv":
            for creator in d.get("createdBy") or []:
                if not isinstance(creator, dict):
                    continue
                _add_crew(
                    self._pos_int(creator.get("id")),
                    str(creator.get("name") or "").strip(),
                    "Creator",
                    "Directing",
                    creator.get("profilePath") or creator.get("profile_path"),
                    0,
                )

        for c in credits_raw.get("crew") or []:
            if not isinstance(c, dict):
                continue
            job = str(c.get("job") or "").strip()
            if job not in job_rank:
                continue
            _add_crew(
                self._pos_int(c.get("id")),
                str(c.get("name") or "").strip(),
                job,
                str(c.get("department") or "").strip(),
                c.get("profilePath") or c.get("profile_path"),
                job_rank[job],
            )

        sorted_crew = sorted(crew_by_id.values(), key=lambda x: x["rank"])[:8]
        crew = [
            {
                "id": entry["id"],
                "name": entry["name"],
                "job": clip(", ".join(sorted(entry["jobs"], key=lambda j: job_rank.get(j, 99))[:3]), 100),
                "department": entry["department"],
                "profilePath": entry["profilePath"],
            }
            for entry in sorted_crew
        ]
        return cast, crew

    def _fetch_recommendations(self, media_type, tid):
        try:
            data = self._req("GET", f"/{media_type}/{tid}/recommendations?page=1", timeout=6)
        except Exception:
            return []
        out = []
        seen = set()
        for x in (data.get("results") or []):
            if not isinstance(x, dict):
                continue
            item = self._normalize_item(x, forced_type=x.get("mediaType") or media_type)
            if not item or not item["id"]:
                continue
            key = (item["mediaType"], item["id"])
            if key in seen:
                continue
            seen.add(key)
            out.append(item)
            if len(out) >= 12:
                break
        return out

    def _discover_collections(self, query, items):
        seen_ids = {item["id"] for item in items if item.get("mediaType") == "collection"}
        top_movies = [item for item in items if item.get("mediaType") == "movie"][:4]
        if not top_movies:
            return []

        def _fetch_col(movie_id):
            try:
                meta = self._meta("movie", movie_id)
                return meta.get("collection") if isinstance(meta, dict) else None
            except Exception:
                return None

        with concurrent.futures.ThreadPoolExecutor(max_workers=4) as pool:
            cols = list(pool.map(_fetch_col, [m["id"] for m in top_movies]))

        discovered = {}
        for idx, col in enumerate(cols):
            if not isinstance(col, dict):
                continue
            cid = col.get("id")
            if not cid or cid in seen_ids:
                continue
            if cid not in discovered:
                discovered[cid] = {"col": col, "count": 0, "first": idx}
            discovered[cid]["count"] += 1

        if not discovered:
            return []

        q_lower = str(query or "").strip().lower()
        q_tokens = [tok for tok in re.split(r"\s+", q_lower) if len(tok) >= 2]

        def _rank(entry):
            name_lower = str(entry["col"].get("name") or "").lower()
            exact_sub = bool(q_lower and q_lower in name_lower)
            all_tokens = bool(q_tokens and all(tok in name_lower for tok in q_tokens))
            return (1 if exact_sub else 0, 1 if all_tokens else 0, entry["count"], -entry["first"])

        ranked = sorted(discovered.values(), key=_rank, reverse=True)[:2]
        return [
            {
                "id": entry["col"]["id"],
                "mediaType": "collection",
                "title": entry["col"]["name"],
                "year": None,
                "poster": entry["col"].get("poster"),
                "overview": "",
                "status": "none",
            }
            for entry in ranked
        ]

    def media_statuses(self, timeout=5):
        """`{(media_type, tmdb_id): status}` for everything Seerr tracks, in one local call."""
        data = self._req("GET", "/media?take=5000&skip=0&filter=all", timeout=timeout)
        return {
            (m["mediaType"], m["tmdbId"]): self._media_status(m)
            for m in data["results"]
            if m.get("mediaType") in ("movie", "tv") and isinstance(m.get("tmdbId"), int)
        }

    def search(self, query, with_collections=True):
        q = str(query or "").strip()
        if not q:
            return 200, {"results": []}
        try:
            data = self._req("GET", f"/search?query={urllib.parse.quote(q)}&page=1")
        except (OSError, ValueError) as e:
            return 502, {"error": clip(f"Seerr search failed: {e}", 240)}
        out = []
        for x in (data.get("results") or []):
            if not isinstance(x, dict):
                continue
            item = self._normalize_item(x)
            if item and item["id"]:
                out.append(item)
            if len(out) >= 20:
                break
        discovered = self._discover_collections(q, out) if with_collections else []
        if discovered:
            out = discovered + out
        return 200, {"results": out}

    def details(self, media_type, tmdb_id, force_refresh=False):
        if media_type not in ("movie", "tv"):
            return 400, {"error": "type must be movie or tv"}
        try:
            tid = int(tmdb_id)
            if tid <= 0:
                raise ValueError("bad id")
        except (TypeError, ValueError):
            return 400, {"error": "invalid tmdb id"}

        def _safe_resume():
            try:
                return _watch_service().get_resume_state(media_type, tid)
            except Exception:
                return None

        def _safe_in_watchlist():
            try:
                return bool(_watch_service().watchlist.contains(media_type, tid))
            except Exception:
                return False

        def _safe_gdrive_archive(title_val, year_val):
            p = auth_users_mod.get_current_principal()
            if p is not None and not p.is_admin:
                return None
            try:
                return _gdrive_offload_manager().find_archived_for_media(
                    media_type,
                    tmdb_id=tid,
                    title=title_val,
                    year=year_val,
                )
            except Exception:
                return None

        cache_key = (media_type, tid)
        cached_item = None
        if not force_refresh:
            now = time.monotonic()
            with self._lock:
                entry = self._details_static_cache.get(cache_key)
                if entry is not None:
                    ts, base_item = entry
                    if (now - ts) < self._DETAILS_CACHE_TTL_SEC:
                        self._details_static_cache.move_to_end(cache_key)
                        cached_item = dict(base_item)
                    else:
                        self._details_static_cache.pop(cache_key, None)

        if cached_item is not None:
            item = cached_item
            resume_info = _safe_resume()
            if isinstance(resume_info, dict):
                item.update(resume_info)
                if resume_info.get("jellyfinItemId") and item.get("status") in ("none", "deleted", "requested", "grabbing"):
                    item["status"] = "available"
            item["inWatchlist"] = _safe_in_watchlist()
            gdrive_info = _safe_gdrive_archive(item.get("title"), item.get("year"))
            if gdrive_info is not None:
                item["gdriveArchive"] = gdrive_info
            else:
                item.pop("gdriveArchive", None)
            return 200, item

        pool = http_pool_mod.SHARED_EXECUTOR
        f_detail = pool.submit(self._req, "GET", f"/{media_type}/{tid}")
        f_ratings = pool.submit(self._fetch_remote_ratings, media_type, tid)
        f_recs = pool.submit(self._fetch_recommendations, media_type, tid)
        _resume_ctx = contextvars.copy_context()
        f_resume = pool.submit(_resume_ctx.run, _safe_resume)
        try:
            d = f_detail.result()
        except urllib.error.HTTPError as e:
            return (404 if e.code == 404 else 502), {"error": f"Seerr HTTP {e.code}"}
        except (OSError, ValueError) as e:
            return 502, {"error": clip(f"Seerr details failed: {e}", 240)}
        remote_ratings = f_ratings.result()
        recommendations = f_recs.result()
        resume_info = f_resume.result()

        if not isinstance(d, dict):
            return 404, {"error": "not found"}
        item = self._normalize_item(d, forced_type=media_type)
        if not item:
            return 404, {"error": "not found"}

        # Full overview + rich metadata
        item["overview"] = clip(d.get("overview") or "", 4000)
        item["backdrop"] = self._poster(d.get("backdropPath"), "w780")
        orig = str(d.get("originalTitle") or d.get("originalName") or "").strip()
        item["originalTitle"] = clip(orig, 160) if orig else None
        tagline = str(d.get("tagline") or "").strip()
        item["tagline"] = clip(tagline, 300) if tagline else None
        item["releaseDate"] = (d.get("releaseDate") or d.get("firstAirDate") or None)
        if media_type == "tv":
            item["lastAirDate"] = d.get("lastAirDate") or None
        if media_type == "movie":
            item["runtime"] = self._pos_int(d.get("runtime"))
        else:
            ert = [self._pos_int(x) for x in (d.get("episodeRunTime") or [])]
            ert = [x for x in ert if x]
            last_ep_rt = self._pos_int((d.get("lastEpisodeToAir") or {}).get("runtime")) if isinstance(d.get("lastEpisodeToAir"), dict) else None
            item["runtime"] = ert[0] if ert else last_ep_rt
        item["mediaStatus"] = str(d.get("status") or "").strip() or None
        item["genres"] = [
            clip(g["name"], 60)
            for g in (d.get("genres") or [])
            if isinstance(g, dict) and g.get("name")
        ]
        item["certification"] = self._extract_certification(d, media_type)
        item["spokenLanguages"] = [
            clip(str(lang.get("english_name") or lang.get("name")), 60)
            for lang in (d.get("spokenLanguages") or [])
            if isinstance(lang, dict) and (lang.get("english_name") or lang.get("name"))
        ][:6]
        item["countries"] = [
            clip(str(c.get("name") or c.get("iso_3166_1")), 60)
            for c in (d.get("productionCountries") or [])
            if isinstance(c, dict) and (c.get("name") or c.get("iso_3166_1"))
        ][:6]
        networks = [
            clip(str(n.get("name")), 80)
            for n in (d.get("networks") or [])
            if isinstance(n, dict) and n.get("name")
        ][:5]
        companies = [
            clip(str(c.get("name")), 80)
            for c in (d.get("productionCompanies") or [])
            if isinstance(c, dict) and c.get("name")
        ][:5]
        item["studios"] = companies if media_type == "movie" else (networks or companies)
        if media_type == "tv":
            item["networks"] = networks
            item["numberOfSeasons"] = self._pos_int(d.get("numberOfSeasons"))
            item["numberOfEpisodes"] = self._pos_int(d.get("numberOfEpisodes"))
        else:
            item["budget"] = self._pos_int(d.get("budget"))
            item["revenue"] = self._pos_int(d.get("revenue"))

        imdb_id = d.get("imdbId") or (d.get("externalIds") or {}).get("imdbId")
        item["imdbId"] = str(imdb_id).strip() if imdb_id else None
        media_info = d.get("mediaInfo") if isinstance(d.get("mediaInfo"), dict) else {}
        item["mediaUrl"] = media_info.get("mediaUrl") or None
        item["voteAverage"] = self._vote_avg(d.get("voteAverage"))
        item["voteCount"] = self._pos_int(d.get("voteCount"))
        item["ratings"] = self._build_ratings(d, remote_ratings)
        cast, crew = self._extract_cast_and_crew(d, media_type)
        item["cast"] = cast
        item["crew"] = crew
        item["recommendations"] = recommendations

        # Extract YouTube trailers/teasers from Seerr's relatedVideos
        _vid_priority = {"trailer": 0, "teaser": 1, "clip": 2, "featurette": 3}
        trailers = []
        seen_keys = set()
        for rv in d.get("relatedVideos") or []:
            if not isinstance(rv, dict):
                continue
            site = str(rv.get("site") or "").strip()
            if site.lower() != "youtube":
                continue
            key = str(rv.get("key") or "").strip()
            if not key or not re.fullmatch(r"[A-Za-z0-9_-]{6,32}", key) or key in seen_keys:
                continue
            seen_keys.add(key)
            vtype = str(rv.get("type") or "Trailer").strip() or "Trailer"
            vname = clip(str(rv.get("name") or vtype), 120)
            vurl = str(rv.get("url") or "").strip()
            if not vurl.startswith(("https://", "http://")):
                vurl = f"https://www.youtube.com/watch?v={key}"
            trailers.append({
                "key": key,
                "name": vname,
                "type": vtype,
                "site": "YouTube",
                "url": vurl,
                "_prio": _vid_priority.get(vtype.lower(), 9),
            })
        trailers.sort(key=lambda t: (t["_prio"], 0 if "official" in t["name"].lower() else 1))
        cleaned_trailers = [
            {k: v for k, v in t.items() if k != "_prio"}
            for t in trailers[:5]
        ]
        if cleaned_trailers:
            item["trailers"] = cleaned_trailers
            item["trailerUrl"] = cleaned_trailers[0]["url"]

        media_reqs = []
        for req in media_info.get("requests") or []:
            if not isinstance(req, dict):
                continue
            req_by = req.get("requestedBy") or {}
            who = req_by.get("displayName") or req_by.get("username") or req_by.get("jellyfinUsername") or ""
            media_reqs.append({
                "id": int(req.get("id") or 0),
                "requestStatus": _SEERR_REQ_STATUS_MAP.get(req.get("status"), "unknown"),
                "requestedBy": clip(who, 60),
                "createdAt": req.get("createdAt") or "",
                "seasons": [
                    s.get("seasonNumber")
                    for s in (req.get("seasons") or [])
                    if isinstance(s, dict) and isinstance(s.get("seasonNumber"), int)
                ],
            })
        if media_reqs:
            item["requests"] = media_reqs

        col = self._extract_collection(d) if media_type == "movie" else None
        if col:
            item["collection"] = col
        with self._lock:
            self._meta_cache[(media_type, tid)] = {
                "title": item["title"], "year": item["year"], "poster": item["poster"], "collection": col,
            }
        if media_type == "tv":
            info_seasons = {
                s.get("seasonNumber"): s.get("status")
                for s in (media_info.get("seasons") or [])
                if isinstance(s, dict)
            }
            seasons = []
            for s in d.get("seasons") or []:
                if not isinstance(s, dict):
                    continue
                sn = s.get("seasonNumber")
                if not isinstance(sn, int) or sn < 1:
                    continue
                st_code = info_seasons.get(sn)
                s_status = (
                    "available" if st_code == 5 else
                    "deleted" if st_code == 7 else
                    "blocklisted" if st_code == 6 else
                    "partial" if st_code == 4 else
                    "requested" if st_code in (2, 3) else
                    "none"
                )
                season_obj = {
                    "seasonNumber": sn,
                    "name": clip(s.get("name") or f"Season {sn}", 80),
                    "episodeCount": int(s.get("episodeCount") or 0),
                    "status": s_status,
                }
                if s.get("airDate"):
                    season_obj["airDate"] = s.get("airDate")
                if s.get("posterPath"):
                    season_obj["poster"] = self._poster(s.get("posterPath"))
                if s.get("overview"):
                    season_obj["overview"] = clip(s.get("overview"), 400)
                seasons.append(season_obj)
            item["seasons"] = seasons
        # Cache static metadata snapshot (pre-resume/watchlist overlay) for 10 min
        with self._lock:
            self._details_static_cache[cache_key] = (time.monotonic(), dict(item))
            self._details_static_cache.move_to_end(cache_key)
            while len(self._details_static_cache) > self._DETAILS_CACHE_MAX_ITEMS:
                self._details_static_cache.popitem(last=False)

        if isinstance(resume_info, dict) and (
            item.get("status") in ("available", "partial") or resume_info.get("jellyfinItemId")
        ):
            item.update(resume_info)
            if resume_info.get("jellyfinItemId") and item.get("status") in ("none", "deleted", "requested", "grabbing"):
                item["status"] = "available"
        item["inWatchlist"] = _safe_in_watchlist()
        gdrive_info = _safe_gdrive_archive(item.get("title"), item.get("year"))
        if gdrive_info is not None:
            item["gdriveArchive"] = gdrive_info
        return 200, item

    def person(self, person_id):
        try:
            pid = int(person_id)
            if pid <= 0:
                raise ValueError("bad id")
        except (TypeError, ValueError):
            return 400, {"error": "invalid person id"}

        def _fetch_credits():
            try:
                return self._req("GET", f"/person/{pid}/combined_credits", timeout=10)
            except Exception:
                return {}

        with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
            f_person = pool.submit(self._req, "GET", f"/person/{pid}", None, 10)
            f_credits = pool.submit(_fetch_credits)
            try:
                p = f_person.result()
            except urllib.error.HTTPError as e:
                return (404 if e.code == 404 else 502), {"error": f"Seerr HTTP {e.code}"}
            except (OSError, ValueError) as e:
                return 502, {"error": clip(f"Seerr person failed: {e}", 240)}
            raw_credits = f_credits.result()

        if not isinstance(p, dict) or not p.get("id"):
            return 404, {"error": "not found"}

        known_dept = str(p.get("knownForDepartment") or "").strip() or None
        merged = {}

        def _ingest(entries, is_cast):
            for c in entries or []:
                if not isinstance(c, dict):
                    continue
                mtype = c.get("mediaType")
                if mtype not in ("movie", "tv"):
                    continue
                mid = self._pos_int(c.get("id"))
                if not mid:
                    continue
                title = c.get("title") or c.get("name") or c.get("originalTitle") or c.get("originalName") or ""
                if not title:
                    continue
                rel = str(c.get("releaseDate") or c.get("firstAirDate") or "").strip() or None
                key = (mtype, mid)
                entry = merged.get(key)
                if entry is None:
                    entry = {
                        "id": mid,
                        "mediaType": mtype,
                        "title": clip(title, 160),
                        "releaseDate": rel,
                        "year": self._year(rel),
                        "poster": self._poster(c.get("posterPath")),
                        "characters": [],
                        "jobs": [],
                        "isCast": False,
                        "isCrew": False,
                        "voteAverage": self._vote_avg(c.get("voteAverage")),
                        "voteCount": self._pos_int(c.get("voteCount")) or 0,
                        "popularity": float(c.get("popularity") or 0.0),
                        "status": self._media_status(c.get("mediaInfo")),
                        "episodeCount": self._pos_int(c.get("episodeCount")),
                    }
                    merged[key] = entry
                else:
                    if not entry["poster"] and c.get("posterPath"):
                        entry["poster"] = self._poster(c.get("posterPath"))
                    if not entry["releaseDate"] and rel:
                        entry["releaseDate"] = rel
                        entry["year"] = self._year(rel)
                    if entry["status"] == "none" and c.get("mediaInfo"):
                        entry["status"] = self._media_status(c.get("mediaInfo"))
                    vc = self._pos_int(c.get("voteCount")) or 0
                    if vc > entry["voteCount"]:
                        entry["voteCount"] = vc
                        entry["voteAverage"] = self._vote_avg(c.get("voteAverage"))
                    pop = float(c.get("popularity") or 0.0)
                    if pop > entry["popularity"]:
                        entry["popularity"] = pop
                if is_cast:
                    entry["isCast"] = True
                    ch = str(c.get("character") or "").strip()
                    if ch and ch not in entry["characters"]:
                        entry["characters"].append(ch)
                else:
                    entry["isCrew"] = True
                    jb = str(c.get("job") or "").strip()
                    if jb and jb not in entry["jobs"]:
                        entry["jobs"].append(jb)

        if isinstance(raw_credits, dict):
            _ingest(raw_credits.get("cast"), True)
            _ingest(raw_credits.get("crew"), False)

        credits_list = []
        cast_count = 0
        crew_count = 0
        _job_prio = {
            "Director": 0, "Creator": 1, "Showrunner": 2, "Writer": 3,
            "Screenplay": 4, "Story": 5, "Executive Producer": 6, "Producer": 7,
            "Director of Photography": 8, "Original Music Composer": 9,
        }
        _self_re = re.compile(r"^(?:self|himself|herself)(?:\b|\s|[-–(])", re.I)
        for entry in merged.values():
            if entry["isCast"]:
                cast_count += 1
            if entry["isCrew"]:
                crew_count += 1
            sorted_jobs = sorted(entry["jobs"], key=lambda j: (_job_prio.get(j, 50), j))
            character = clip(", ".join(entry["characters"][:2]), 120) or None
            job = clip(", ".join(sorted_jobs[:2]), 120) or None
            if known_dept and known_dept != "Acting" and job:
                role = job
            else:
                role = character or job or ""
            is_self_tv = (
                entry["isCast"]
                and not entry["isCrew"]
                and entry["mediaType"] == "tv"
                and (not entry["characters"] or all(_self_re.match(ch) for ch in entry["characters"]))
            )
            notability = entry["popularity"] + min(entry["voteCount"], 25000) / 250.0
            sort_key = (
                0 if is_self_tv else 1,
                1 if entry["poster"] else 0,
                round(notability, 2),
                entry["releaseDate"] or "",
            )
            item_out = {
                "id": entry["id"],
                "mediaType": entry["mediaType"],
                "title": entry["title"],
                "year": entry["year"],
                "releaseDate": entry["releaseDate"],
                "poster": entry["poster"],
                "character": character,
                "job": job,
                "role": role,
                "isCast": entry["isCast"],
                "isCrew": entry["isCrew"],
                "voteAverage": entry["voteAverage"],
                "voteCount": entry["voteCount"] or None,
                "popularity": round(entry["popularity"], 2),
                "status": entry["status"],
            }
            if entry["episodeCount"]:
                item_out["episodeCount"] = entry["episodeCount"]
            credits_list.append((sort_key, item_out))

        credits_list.sort(key=lambda pair: pair[0], reverse=True)
        credits_out = [item for _, item in credits_list[:120]]

        return 200, {
            "id": int(p.get("id") or pid),
            "name": clip(str(p.get("name") or f"Person #{pid}"), 120),
            "biography": clip(str(p.get("biography") or "").strip(), 6000),
            "birthday": p.get("birthday") or None,
            "deathday": p.get("deathday") or None,
            "placeOfBirth": clip(str(p.get("placeOfBirth") or "").strip(), 160) or None,
            "knownForDepartment": known_dept,
            "profilePath": self._poster(p.get("profilePath") or p.get("profile_path"), "w300"),
            "imdbId": str(p.get("imdbId")).strip() if p.get("imdbId") else None,
            "alsoKnownAs": [clip(str(a), 100) for a in (p.get("alsoKnownAs") or []) if a][:6],
            "credits": credits_out,
            "castCount": cast_count,
            "crewCount": crew_count,
        }

    def collection(self, collection_id):
        try:
            cid = int(collection_id)
            if cid <= 0:
                raise ValueError("bad id")
        except (TypeError, ValueError):
            return 400, {"error": "invalid collection id"}
        try:
            d = self._req("GET", f"/collection/{cid}")
        except urllib.error.HTTPError as e:
            return (404 if e.code == 404 else 502), {"error": f"Seerr HTTP {e.code}"}
        except (OSError, ValueError) as e:
            return 502, {"error": clip(f"Seerr collection failed: {e}", 240)}
        if not isinstance(d, dict):
            return 404, {"error": "not found"}
        raw_parts = []
        for idx, p in enumerate(d.get("parts") or []):
            if not isinstance(p, dict):
                continue
            item = self._normalize_item(p, forced_type="movie")
            if not item or not item["id"]:
                continue
            rel = str(p.get("releaseDate") or "").strip()
            has_date = bool(re.match(r"^\d{4}", rel))
            raw_parts.append(((0, rel, idx) if has_date else (1, "", idx), item))
        raw_parts.sort(key=lambda pair: pair[0])
        return 200, {
            "id": int(d.get("id") or cid),
            "name": clip(d.get("name") or f"Collection #{cid}", 160),
            "overview": clip(d.get("overview") or "", 600),
            "poster": self._poster(d.get("posterPath")),
            "backdrop": self._poster(d.get("backdropPath"), "w780"),
            "parts": [item for _, item in raw_parts],
        }

    def _meta(self, media_type, tmdb_id):
        key = (media_type, tmdb_id)
        with self._lock:
            if key in self._meta_cache:
                return self._meta_cache[key]
        try:
            d = self._req("GET", f"/{media_type}/{int(tmdb_id)}", timeout=8)
            item = self._normalize_item(d, forced_type=media_type) if isinstance(d, dict) else None
            if item:
                col = self._extract_collection(d) if media_type == "movie" else None
                meta = {
                    "title": item["title"], "year": item["year"], "poster": item["poster"],
                    "collection": col,
                }
                with self._lock:
                    self._meta_cache[key] = meta
                return meta
        except Exception:
            pass
        return {"title": f"TMDB #{tmdb_id}", "year": None, "poster": None, "collection": None}

    @staticmethod
    def _normalize_request_status(r, media):
        m_st = media.get("status")
        dl = media.get("downloadStatus") or []
        r_st = r.get("status")
        if m_st == 5:
            return "available"
        if m_st == 7:
            return "deleted"
        if m_st == 6:
            return "blocklisted"
        if dl:
            return "grabbing"
        if m_st == 4:
            return "partial"
        if r_st == 3:
            return "declined"
        if r_st == 4:
            return "failed"
        if r_st == 1:
            return "pending"
        return "requested"

    def requests(self, take=50, status_filter="all"):
        flt = str(status_filter or "all").strip().lower() or "all"
        if flt not in SEERR_ALL_FILTERS:
            return 400, {"error": f"invalid filter: {flt}"}
        take = max(1, min(100, int(take or 50)))
        if flt == "all":
            qs = f"take={take}&sort=added"
        elif flt in SEERR_NATIVE_FILTERS:
            qs = f"take={take}&sort=added&filter={urllib.parse.quote(flt)}"
        else:
            qs = f"take={max(take, 100)}&sort=added"
        try:
            data = self._req("GET", f"/request?{qs}")
        except (OSError, ValueError) as e:
            return 502, {"error": clip(f"Seerr requests failed: {e}", 240)}

        raw_results = [r for r in (data.get("results") or []) if isinstance(r, dict)]
        # Warm uncached metadata in parallel so first load stays fast
        to_warm = []
        seen_warm = set()
        with self._lock:
            cached_keys = set(self._meta_cache.keys())
        for r in raw_results:
            media = r.get("media") or {}
            mtype = r.get("type") or media.get("mediaType")
            tid = media.get("tmdbId")
            if mtype in ("movie", "tv") and isinstance(tid, int):
                k = (mtype, tid)
                if k not in cached_keys and k not in seen_warm:
                    seen_warm.add(k)
                    to_warm.append(k)
        if len(to_warm) > 1:
            with concurrent.futures.ThreadPoolExecutor(max_workers=6) as pool:
                list(pool.map(lambda pair: self._meta(pair[0], pair[1]), to_warm))

        out = []
        for r in raw_results:
            media = r.get("media") or {}
            mtype = r.get("type") or media.get("mediaType")
            tid = media.get("tmdbId")
            if mtype not in ("movie", "tv") or not isinstance(tid, int):
                continue
            meta = self._meta(mtype, tid)
            status = self._normalize_request_status(r, media)
            req_by = r.get("requestedBy") or {}
            who = req_by.get("displayName") or req_by.get("username") or req_by.get("jellyfinUsername") or ""
            seasons = [
                s.get("seasonNumber")
                for s in (r.get("seasons") or [])
                if isinstance(s, dict) and isinstance(s.get("seasonNumber"), int)
            ]
            out.append({
                "id": int(r.get("id") or 0),
                "tmdbId": tid,
                "mediaType": mtype,
                "title": meta["title"],
                "year": meta["year"],
                "poster": meta["poster"],
                "status": status,
                "requestStatus": _SEERR_REQ_STATUS_MAP.get(r.get("status"), "unknown"),
                "seasons": seasons,
                "requestedBy": clip(who, 60),
                "createdAt": r.get("createdAt") or "",
            })

        counts = None
        if flt == "all":
            page_info = data.get("pageInfo") if isinstance(data.get("pageInfo"), dict) else {}
            total = int(page_info.get("results")) if isinstance(page_info.get("results"), int) else len(out)
            counts = {
                "all": total,
                "pending": 0,
                "processing": 0,
                "available": 0,
                "partial": 0,
                "failed": 0,
                "deleted": 0,
                "declined": 0,
                "blocklisted": 0,
                "grabbing": 0,
                "requested": 0,
            }
            for item in out:
                st = item["status"]
                if st in counts:
                    counts[st] += 1
                if st in ("requested", "grabbing"):
                    counts["processing"] += 1
        elif flt in SEERR_LOCAL_FILTERS:
            out = [item for item in out if item["status"] == flt]
            total = len(out)
        else:
            page_info = data.get("pageInfo") if isinstance(data.get("pageInfo"), dict) else {}
            total = int(page_info.get("results")) if isinstance(page_info.get("results"), int) else len(out)

        res = {"requests": out, "filter": flt, "total": total}
        if counts is not None:
            res["counts"] = counts
        return 200, res

    def create_request(self, body):
        mtype = str(body.get("mediaType") or "").strip().lower()
        if mtype not in ("movie", "tv"):
            return 400, {"error": "mediaType must be movie or tv"}
        try:
            mid = int(body.get("mediaId"))
            if mid <= 0:
                raise ValueError("bad id")
        except (TypeError, ValueError):
            return 400, {"error": "invalid mediaId"}
        payload = {"mediaType": mtype, "mediaId": mid}
        if mtype == "tv":
            seasons = body.get("seasons")
            if seasons == "all" or seasons is None:
                payload["seasons"] = "all"
            elif isinstance(seasons, list) and all(isinstance(s, int) and s >= 1 for s in seasons) and seasons:
                payload["seasons"] = seasons
            else:
                return 400, {"error": "seasons must be a non-empty list of season numbers or 'all'"}
        try:
            res = self._req("POST", "/request", payload, timeout=15)
        except urllib.error.HTTPError as e:
            raw = ""
            try:
                raw = e.read().decode("utf-8", "replace")
                msg = json.loads(raw).get("message") or raw
            except Exception:
                msg = raw or f"Seerr HTTP {e.code}"
            return (e.code if 400 <= e.code < 500 else 502), {"error": clip(str(msg), 240)}
        except (OSError, ValueError) as e:
            return 502, {"error": clip(f"Seerr request failed: {e}", 240)}
        self.invalidate_details(mtype, mid)
        return 200, {"ok": True, "id": res.get("id"), "status": res.get("status")}

    def _arr_imdb_lookup(self, imdb_id):
        # Try Radarr (movies) first, then Sonarr (TV) using local Arr APIs.
        try:
            _, base, conf = ARR["radarr"]
            key = _read_arr_api_key(conf)
            req = urllib.request.Request(f"{base}/api/v3/movie/lookup/imdb?imdbId={imdb_id}", headers={"X-Api-Key": key})
            with urllib.request.urlopen(req, timeout=8) as r:
                m = json.load(r)
            if isinstance(m, dict) and m.get("tmdbId"):
                return "movie", int(m["tmdbId"])
        except Exception:
            pass
        try:
            _, base, conf = ARR["tv-sonarr"]
            key = _read_arr_api_key(conf)
            req = urllib.request.Request(f"{base}/api/v3/series/lookup?term=imdb:{imdb_id}", headers={"X-Api-Key": key})
            with urllib.request.urlopen(req, timeout=8) as r:
                s = json.load(r)
            if isinstance(s, list) and s and isinstance(s[0], dict) and s[0].get("tmdbId"):
                return "tv", int(s[0]["tmdbId"])
        except Exception:
            pass
        return None, None

    def _resolve_letterboxd(self, url):
        u = urllib.parse.urlsplit(url)
        host = (u.hostname or "").lower()
        if u.scheme not in ("http", "https") or host not in LETTERBOXD_HOSTS:
            return None, None, None
        slug = None
        m_slug = re.search(r"/film/([^/?#]+)", u.path)
        if m_slug:
            slug = m_slug.group(1).replace("-", " ").strip()
        try:
            req = urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0 (compatible; pc-control/1)"})
            with urllib.request.urlopen(req, timeout=6) as r:
                html = r.read(256 * 1024).decode("utf-8", "replace")
            m_tmdb = re.search(r'data-tmdb-id="(\d+)"[^>]*data-tmdb-type="(movie|tv)"', html)
            if m_tmdb:
                return m_tmdb.group(2), int(m_tmdb.group(1)), None
            m_link = re.search(r"themoviedb\.org/(movie|tv)/(\d+)", html)
            if m_link:
                return m_link.group(1), int(m_link.group(2)), None
            m_og = re.search(r'<meta[^>]+property="og:title"[^>]+content="([^"]+)"', html)
            if m_og:
                title = re.sub(r"\s*\(\d{4}\)\s*$", "", m_og.group(1)).strip()
                if title:
                    return None, None, title
        except Exception:
            pass
        return None, None, slug

    def resolve_url(self, body):
        url = str(body.get("url") or "").strip()
        if not url or len(url) > 1000:
            return 400, {"error": "url required"}
        m_tmdb = re.search(r"themoviedb\.org/(movie|tv)/(\d+)", url, re.I)
        if m_tmdb:
            return self.details(m_tmdb.group(1).lower(), int(m_tmdb.group(2)))
        m_imdb = re.search(r"imdb\.com/title/(tt\d+)", url, re.I)
        if m_imdb:
            mtype, tid = self._arr_imdb_lookup(m_imdb.group(1).lower())
            if mtype and tid:
                return self.details(mtype, tid)
            return 404, {"error": f"Could not resolve IMDb {m_imdb.group(1)}"}
        m_lb = re.search(r"(?:letterboxd\.com/film/|boxd\.it/)", url, re.I)
        if m_lb:
            mtype, tid, query = self._resolve_letterboxd(url)
            if mtype and tid:
                return self.details(mtype, tid)
            if query:
                code, srch = self.search(query)
                if code == 200 and srch.get("results"):
                    top = next((r for r in srch["results"] if r.get("mediaType") in ("movie", "tv")), None)
                    if top:
                        return self.details(top["mediaType"], top["id"])
            return 404, {"error": "Could not resolve Letterboxd link"}
        return 400, {"error": "Unsupported media link (use IMDb, TMDB, or Letterboxd)"}


SEERR = SeerrClient()


def _space_module():
    here = os.path.dirname(os.path.abspath(__file__))
    if here not in sys.path:
        sys.path.insert(0, here)
    import space
    return space


def _gdrive_offload_manager():
    here = os.path.dirname(os.path.abspath(__file__))
    if here not in sys.path:
        sys.path.insert(0, here)
    import gdrive_offload
    notify_fn = (lambda cat, title, body: NOTIFY.send_async(cat, title, body)) if NOTIFY is not None else None
    return gdrive_offload.get_manager(notify_fn=notify_fn)


def projector_set_volume(body):
    """Set projector media volume (0..100): tries active Jellyfin TV session first, falls back to ADB media volume."""
    if not isinstance(body, dict):
        return 400, {"ok": False, "error": "invalid request body"}
    raw = body.get("volume", body.get("level"))
    try:
        vol = int(round(float(raw)))
    except (TypeError, ValueError):
        return 400, {"ok": False, "error": "volume (0..100) is required"}
    vol = max(0, min(100, vol))

    jf_code, jf_res = jellyfin_tv_command({"command": "SetVolume", "volume": vol})
    if jf_code == 200:
        return 200, {**(jf_res if isinstance(jf_res, dict) else {}), "ok": True, "volume": vol, "transport": "jellyfin"}

    # Fallback: Android TV media stream 3 volume (0..15) via ADB
    proj = _projector_controller()
    st = proj._settings()
    ip = proj.resolve_ip(st, persist=False)
    target = f"{ip}:{st['adb_port']}"
    adb_path = st["adb_path"]
    adb_step = max(0, min(15, int(round(vol * 15 / 100.0))))
    ok, msg = proj._adb_connect(target, adb_path=adb_path)
    if ok:
        try:
            env = dict(os.environ, ADB_MDNS_OPENSCREEN="0")
            p = proj._subprocess_run(
                [adb_path, "-s", target, "shell", "cmd", "media_session", "volume", "--stream", "3", "--set", str(adb_step)],
                capture_output=True, text=True, timeout=6, env=env,
            )
            if p.returncode == 0:
                return 200, {"ok": True, "volume": vol, "android_step": adb_step, "transport": "adb"}
        except Exception as e:
            msg = str(e)
    return 502, {
        "ok": False,
        "volume": vol,
        "error": clip(f"Volume update failed (Jellyfin: {jf_res.get('error') if isinstance(jf_res, dict) else jf_code}; ADB: {msg})", 240),
    }


def route_round4_get(path, qs):
    jobs_res = _jobs_service().route_get(path, qs)
    if jobs_res is not None:
        return jobs_res
    if path == "/api/scenes":
        return 200, _scene_runner().list_scenes()
    if path == "/api/echo/status":
        return 200, _echo_bridge().status()
    if path == "/api/presence":
        return 200, _presence_engine().status()
    if path == "/api/space":
        scope = (qs.get("scope") or ["watched"])[0]
        refresh = (qs.get("refresh") or [""])[0] in ("1", "true", "yes")
        return _space_module().get_space(scope=scope, force_refresh=refresh)
    if path == "/api/space/drive":
        refresh = (qs.get("refresh") or [""])[0] in ("1", "true", "yes")
        return _gdrive_offload_manager().drive_status(force_refresh=refresh)
    if path == "/api/space/jobs":
        return 200, {"jobs": _gdrive_offload_manager().snapshot_jobs(), "ts": int(time.time())}
    if path == "/api/downloads/all":
        return 200, downloads_all()
    if path == "/api/kbd-lock":
        return 200, kbd_lock_status()
    if path == "/api/seerr/search":
        return SEERR.search(qs.get("q", [""])[0])
    if path == "/api/seerr/details":
        refresh = (qs.get("refresh") or [""])[0] in ("1", "true", "yes")
        return SEERR.details(qs.get("type", [""])[0], qs.get("id", [""])[0], force_refresh=refresh)
    if path == "/api/seerr/collection":
        return SEERR.collection(qs.get("id", [""])[0])
    if path == "/api/seerr/person":
        return SEERR.person(qs.get("id", [""])[0])
    if path == "/api/seerr/requests":
        flt = (qs.get("filter") or ["all"])[0]
        take_raw = (qs.get("take") or [""])[0]
        try:
            take = int(take_raw) if take_raw else 50
        except ValueError:
            return 400, {"error": "invalid take"}
        return SEERR.requests(take=take, status_filter=flt)
    if path == "/api/jellyfin/tv/devices":
        return jellyfin_tv_devices()
    if path == "/api/jellyfin/tv/session":
        return jellyfin_tv_session(
            device_name=(qs.get("deviceName") or [None])[0],
            session_id=(qs.get("sessionId") or [None])[0],
        )
    if path == "/api/tv/projector/power":
        refresh = (qs.get("refresh") or [""])[0] in ("1", "true", "yes")
        return _projector_controller().get_status(force_refresh=refresh)
    if path == "/api/projector/remote/status":
        return _projector_remote_controller().get_status()
    if path == "/api/watch/home":
        refresh = (qs.get("refresh") or [""])[0] in ("1", "true", "yes")
        return _watch_service().home(force_refresh=refresh)
    if path == "/api/watch/discover":
        return _watch_service().discover(
            category=(qs.get("category") or ["all"])[0],
            media_type=(qs.get("mediaType") or [None])[0],
            genre_id=(qs.get("genreId") or [None])[0],
            network_id=(qs.get("networkId") or [None])[0],
            page=(qs.get("page") or ["1"])[0],
            sort=(qs.get("sort") or [None])[0],
        )
    if path == "/api/watch/watchlist":
        return _watch_service().get_watchlist()
    if path == "/api/watch/episodes":
        return _watch_service().episodes(
            tmdb_id_raw=(qs.get("tmdbId") or [None])[0],
            season_raw=(qs.get("season") or [None])[0],
        )
    if path == "/api/watch/downloads":
        return _watch_service().downloads(
            tmdb_id_raw=(qs.get("tmdbId") or [None])[0],
            media_type_raw=(qs.get("mediaType") or [None])[0],
        )
    if path == "/api/watch/download-info":
        return _watch_service().download_info(
            jellyfin_item_id_raw=(qs.get("jellyfinItemId") or [None])[0],
            tmdb_id_raw=(qs.get("tmdbId") or [None])[0],
            media_type_raw=(qs.get("mediaType") or [None])[0],
            season_raw=(qs.get("season") or [None])[0],
            episode_raw=(qs.get("episode") or [None])[0],
            media_source_id_raw=(qs.get("mediaSourceId") or [None])[0],
        )
    if path == "/api/watch/transcode/health":
        return _watch_service().transcoder_health()
    if path == "/api/watch/transcode":
        return _watch_service().transcoder_list_jobs()
    m = re.fullmatch(r"/api/watch/transcode/([A-Za-z0-9_-]{1,80})", path)
    if m:
        return _watch_service().transcoder_get_job(m.group(1))
    if path == "/api/watch/surprise":
        return _watch_service().surprise_me()
    if path == "/api/watch/collections":
        return _watch_service().list_collections()
    m = re.fullmatch(r"/api/watch/collections/([^/]+)", path)
    if m:
        return _watch_service().collection_items(m.group(1))
    if path == "/api/watch/subtitles/search":
        return _watch_service().search_subtitles(
            jellyfin_item_id_raw=(qs.get("jellyfinItemId") or [None])[0],
            language_raw=(qs.get("language") or ["eng"])[0],
        )
    if path == "/api/watch/subtitles/cues":
        return watch_subtitles_cues(qs)
    if path == "/api/watch/syncplay/groups":
        return _watch_service().syncplay_groups()
    return None


def route_round4_post(path, b, qs=None):
    jobs_res = _jobs_service().route_post(path, b, qs)
    if jobs_res is not None:
        return jobs_res
    m = re.fullmatch(r"/api/scenes/([A-Za-z0-9_-]{1,64})", path)
    if m:
        return _scene_runner().run(m.group(1), b)
    if path == "/api/echo/speak":
        return _echo_bridge().speak(
            b.get("text"),
            force=bool(b.get("force", False)),
            urgent=bool(b.get("urgent", False)),
            serial=b.get("serial"),
        )
    if path == "/api/echo/announce":
        return _echo_bridge().announce(
            b.get("text"),
            display_text=b.get("display_text"),
            force=bool(b.get("force", False)),
            urgent=bool(b.get("urgent", False)),
            serial=b.get("serial"),
        )
    if path == "/api/echo/command":
        return _echo_bridge().text_command(
            b.get("phrase") or b.get("text") or b.get("command"),
            force=bool(b.get("force", True)),
            urgent=bool(b.get("urgent", False)),
            serial=b.get("serial"),
        )
    if path == "/api/echo/dnd":
        return _echo_bridge().set_dnd(b.get("enabled"), serial=b.get("serial"))
    if path == "/api/echo/light":
        return _echo_bridge().light_control(
            b.get("action"),
            brightness=b.get("brightness"),
            color_temp=b.get("color_temp"),
            light_name=b.get("light_name"),
            serial=b.get("serial"),
        )
    if path == "/api/echo/config":
        return _echo_bridge().save_config(b)
    if path == "/api/presence/hint":
        return _presence_engine().handle_hint(b)
    if path == "/api/projector/volume":
        return projector_set_volume(b)
    if path == "/api/space/free":
        return _space_module().free_space(b)
    if path == "/api/space/offload":
        return _gdrive_offload_manager().enqueue_offload(b)
    if path == "/api/space/restore":
        return _gdrive_offload_manager().enqueue_restore(b)
    if path == "/api/space/drive/delete":
        return _gdrive_offload_manager().delete_from_drive(b)
    m = re.fullmatch(r"/api/space/jobs/([0-9a-zA-Z_-]+)/cancel", path)
    if m:
        return _gdrive_offload_manager().cancel_job(m.group(1))
    if path == "/api/downloads/pause":
        return downloads_action("pause", b)
    if path == "/api/downloads/resume":
        return downloads_action("resume", b)
    if path == "/api/downloads/delete":
        return downloads_action("delete", b)
    if path == "/api/downloads/add":
        return downloads_add_magnet(b)
    if path == "/api/arr/retry":
        return arr_retry_import(b)
    if path == "/api/jellyfin/refresh":
        return jellyfin_refresh_library()
    if path == "/api/jellyfin/play-on-tv":
        return jellyfin_play_on_tv(b)
    if path == "/api/jellyfin/tv/command":
        return jellyfin_tv_command(b)
    if path == "/api/jellyfin/tv/subtitle-offset":
        return jellyfin_tv_subtitle_offset(b)
    if path == "/api/tv/projector/power":
        code, res = _projector_controller().handle_power_action(b)
        if code == 200 and isinstance(res, dict) and res.get("state") == "on" and PROJECTOR_REMOTE is not None:
            PROJECTOR_REMOTE.trigger_reconnect()
        return code, res
    if path == "/api/projector/remote/pair/start":
        return _projector_remote_controller().handle_pair_start()
    if path == "/api/projector/remote/pair/finish":
        return _projector_remote_controller().handle_pair_finish(b)
    if path == "/api/projector/remote/unpair":
        return _projector_remote_controller().handle_unpair()
    if path == "/api/projector/remote/key":
        return _projector_remote_controller().handle_key(b)
    if path == "/api/projector/remote/text":
        return _projector_remote_controller().handle_text(b)
    if path == "/api/projector/remote/launch":
        return _projector_remote_controller().handle_launch(b)
    if path == "/api/kbd-lock":
        return kbd_lock_set(b)
    if path == "/api/seerr/request":
        return SEERR.create_request(b)
    if path == "/api/seerr/resolve":
        return SEERR.resolve_url(b)
    if path == "/api/watch/watchlist":
        return _watch_service().update_watchlist(b)
    if path == "/api/watch/playback-info":
        return _watch_service().playback_info(b)
    if path == "/api/watch/progress":
        return _watch_service().report_progress(b)
    if path == "/api/watch/watched":
        return _watch_service().set_watched(b)
    if path == "/api/watch/subtitles/download":
        code, res = _watch_service().download_subtitle(b)
        if code == 200 and _TV_SESSION_HUB is not None:
            _TV_SESSION_HUB.notify_activity()
        return code, res
    if path == "/api/watch/subtitles/offset":
        return watch_player_subtitle_offset(b)
    if path == "/api/watch/subtitles/auto-sync":
        return watch_subtitles_auto_sync(b)
    if path == "/api/watch/subtitles/shift":
        return watch_subtitles_shift(b)
    if path == "/api/watch/subtitles/restore":
        return watch_subtitles_restore(b)
    if path == "/api/watch/transcode":
        return _watch_service().transcoder_start_job(b)
    if path == "/api/watch/syncplay/session":
        return _watch_service().syncplay_session(b)
    if path == "/api/watch/quick-connect/authorize":
        return _watch_service().quick_connect_authorize(b)
    return None


TAILSCALE_REQUIRED_ERROR = {
    "error": "Video streaming and offline downloads require Tailscale",
    "tailscaleRequired": True,
}


def _is_watch_tailscale_only_path(path):
    if path in (
        "/pc/api/watch/subtitles/search",
        "/pc/api/watch/subtitles/download",
        "/pc/api/watch/subtitles/offset",
        "/pc/api/watch/subtitles/cues",
        "/pc/api/watch/subtitles/auto-sync",
        "/pc/api/watch/subtitles/shift",
        "/pc/api/watch/subtitles/restore",
    ):
        return False
    return (
        path == "/pc/api/watch/playback-info"
        or path == "/pc/api/watch/download-info"
        or path == "/pc/api/watch/syncplay/session"
        or path == "/pc/api/watch/transcode"
        or path.startswith("/pc/api/watch/transcode/")
        or path == "/pc/api/watch/stream"
        or path.startswith("/pc/api/watch/stream/")
        or path == "/pc/api/watch/download"
        or path.startswith("/pc/api/watch/download/")
        or path == "/pc/api/watch/subtitles"
        or path.startswith("/pc/api/watch/subtitles/")
        or path == "/pc/api/watch/trickplay"
        or path.startswith("/pc/api/watch/trickplay/")
    )


def _is_public_api_request(headers):
    """Detect requests arriving via Cloudflare Tunnel / Public API (never allowed for video bytes)."""
    if headers is None:
        return False
    for hdr in ("CF-Access-Client-Id", "CF-Access-Jwt-Assertion", "CF-Connecting-IP", "CF-Ray"):
        if headers.get(hdr):
            return True
    pub_hosts = {"api.neekhar.dev"}
    cfg_url = str(os.environ.get("PCAPI_PUBLIC_API_URL") or CONFIG.get("public_api_url") or DEFAULT_PUBLIC_API_URL).strip()
    parsed_pub = urllib.parse.urlsplit(cfg_url).hostname
    if parsed_pub:
        pub_hosts.add(parsed_pub.lower())
    for hdr in ("X-Forwarded-Host", "Host"):
        raw = str(headers.get(hdr) or "").strip().lower()
        host_only = raw.split(",", 1)[0].strip().split(":", 1)[0]
        if host_only and host_only in pub_hosts:
            return True
    return False


PLACES_HOSTS = frozenset({"places.neekhar.dev"})

# Link previews (WhatsApp / iMessage / Slack) for the SPA shell: (title, description, image under /pc/watch/).
LINK_PREVIEWS = {
    "places": ("Table for Two · Ayush & Amrita", "Our shared archive of places, plates & plans.", "og-places.jpg"),
    "jobs": ("Jobs · Career Tracker", "Curated roles & tailored resumes.", "og-jobs.jpg"),
    "watch": ("Watch · Personal Cinema", "Personal cinema & library.", "og-watch.jpg"),
}
_PUBLIC_HOST_RE = re.compile(r"[A-Za-z0-9.-]{1,253}(:[0-9]{1,5})?")


def _link_preview_key(rel, headers):
    """Which preview the shell gets: by host (places.neekhar.dev), else by the SPA route it renders."""
    if _is_places_host(headers):
        return "places"
    head = rel.split("/", 1)[0]
    return head if head in ("places", "jobs") else "watch"


def _public_origin(headers):
    """`https://host` for absolute og:image URLs (crawlers need them); '' if the Host header looks wrong."""
    if headers is None:
        return ""
    proto = str(headers.get("X-Forwarded-Proto") or "").split(",", 1)[0].strip().lower()
    if proto not in ("http", "https"):
        proto = "https"
    host = str(headers.get("X-Forwarded-Host") or headers.get("Host") or "").split(",", 1)[0].strip()
    if not _PUBLIC_HOST_RE.fullmatch(host):
        return ""
    return f"{proto}://{host}"


def inject_link_preview(index_html, key, origin):
    """Swap the shell's <title> for a route-specific title plus Open Graph / Twitter card tags."""
    title, desc, image = LINK_PREVIEWS.get(key) or LINK_PREVIEWS["watch"]
    esc = lambda v: html_mod.escape(v, quote=True)  # noqa: E731
    img = f"{origin}/pc/watch/{image}"
    tags = "\n    ".join((
        f"<title>{esc(title)}</title>",
        f'<meta name="description" content="{esc(desc)}" />',
        '<meta property="og:type" content="website" />',
        f'<meta property="og:title" content="{esc(title)}" />',
        f'<meta property="og:description" content="{esc(desc)}" />',
        f'<meta property="og:image" content="{esc(img)}" />',
        '<meta property="og:image:width" content="1200" />',
        '<meta property="og:image:height" content="630" />',
        '<meta name="twitter:card" content="summary_large_image" />',
        f'<meta name="twitter:title" content="{esc(title)}" />',
        f'<meta name="twitter:description" content="{esc(desc)}" />',
        f'<meta name="twitter:image" content="{esc(img)}" />',
    ))
    text = index_html.decode("utf-8", "replace")
    out, n = re.subn(r"<title>.*?</title>", lambda _m: tags, text, count=1, flags=re.S | re.I)
    if not n:
        out = re.sub(r"</head>", lambda _m: tags + "\n  </head>", text, count=1, flags=re.I)
    return out.encode("utf-8")


def _is_places_host(headers):
    """True when the request is for the Places hostname (first X-Forwarded-Host value, else Host; port ignored)."""
    if headers is None:
        return False
    for hdr in ("X-Forwarded-Host", "Host"):
        raw = str(headers.get(hdr) or "").strip().lower()
        if not raw:
            continue
        host_only = raw.split(",", 1)[0].strip().split(":", 1)[0].rstrip(".")
        return host_only in PLACES_HOSTS
    return False


# ---------------------------------------------------------------- HTTP

def rootd_or_503(msg, timeout=15):
    try:
        res = rootd_call(msg, timeout)
    except OSError:
        st = rootd_state()["state"]
        return 503, {"error": "rootd is not installed" if st == "not_installed" else "rootd is not running",
                     "rootd": st}
    if "error" in res:
        e = res["error"]
        code = 403 if "signature" in e or "forbidden" in e else 404 if "unknown request" in e else 409
        return code, res
    return 200, res


class H(BaseHTTPRequestHandler):
    server_version = "pc-api/1"
    protocol_version = "HTTP/1.1"
    disable_nagle_algorithm = True

    def log_message(self, fmt, *a):
        if os.environ.get("PCAPI_LOG"): super().log_message(fmt, *a)

    def _is_plain_local(self):
        return bool(
            ALLOW_UNAUTH_LOCAL
            and not self.headers.get("X-Forwarded-For")
            and not self.headers.get("Tailscale-User-Login")
            and self.client_address[0] in ("127.0.0.1", "::1")
        )

    def authorized(self, is_hook=False):
        login = self.headers.get("Tailscale-User-Login")
        if login:
            if is_hook:
                return False
            return login in get_allowed_logins()
        # No tailnet identity: only plain local requests (never proxied ones from tagged/shared nodes).
        if not (ALLOW_UNAUTH_LOCAL and not self.headers.get("X-Forwarded-For") and
                self.client_address[0] in ("127.0.0.1", "::1")):
            return False
        # Webhooks (Radarr/Sonarr/Seerr) arrive as other local users and authenticate with hook_secret().
        if is_hook:
            return True
        return local_token_authorized(self.headers)

    def _client_ip(self):
        cf_ip = (self.headers.get("CF-Connecting-IP") or "").strip()
        if cf_ip:
            return cf_ip
        xff = (self.headers.get("X-Forwarded-For") or "").strip()
        if xff:
            first = xff.split(",", 1)[0].strip()
            if first:
                return first
        try:
            return str(self.client_address[0])
        except Exception:
            return ""

    def _clear_session_cookie_headers(self):
        return [(
            "Set-Cookie",
            auth_users_mod.build_session_cookie_header(
                None,
                secure=auth_users_mod.is_https_request(self.headers),
            ),
        )]

    def _set_session_cookie_headers(self, raw_token):
        return [(
            "Set-Cookie",
            auth_users_mod.build_session_cookie_header(
                raw_token,
                max_age=_auth_users().session_ttl_sec,
                secure=auth_users_mod.is_https_request(self.headers),
            ),
        )]

    def send_json(self, code, obj, extra_headers=None):
        body = json.dumps(obj, ensure_ascii=False, separators=(",", ":")).encode("utf-8", errors="replace")
        use_gzip = len(body) >= 1024 and _accepts_gzip(self.headers.get("Accept-Encoding") or "")
        if use_gzip:
            body = gzip.compress(body, compresslevel=2)
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        if use_gzip:
            self.send_header("Content-Encoding", "gzip")
            self.send_header("Vary", "Accept-Encoding")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        if extra_headers:
            for k, v in extra_headers:
                self.send_header(k, v)
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(body)

    def body(self, limit=64 * 1024):
        n = int(self.headers.get("Content-Length") or 0)
        if n > limit: raise ValueError("body too large")
        data = json.loads(self.rfile.read(n) or b"{}")
        if not isinstance(data, dict): raise ValueError("body must be an object")
        return data

    def _proxy_local(self, service_key, method, subpath, query):
        """Reverse-proxy a local auxiliary service under /pc/api/* so it inherits pc-api auth."""
        base = PROXY_UPSTREAMS.get(service_key)
        if not base:
            return self.send_json(404, {"error": "unknown proxy target"})
        if subpath is not None:
            if _has_path_traversal(subpath):
                return self.send_json(400, {"error": "invalid proxy path"})
            clean_sub = subpath.lstrip("/")
            if not clean_sub:
                return self.send_json(404, {"error": "not found"})
            target_url = f"{base}/{clean_sub}"
        else:
            target_url = base
        if query:
            target_url = f"{target_url}?{query}"

        req_body = None
        if method == "POST":
            try:
                n = int(self.headers.get("Content-Length") or 0)
            except ValueError:
                return self.send_json(400, {"error": "invalid content-length"})
            if n < 0 or n > PROXY_MAX_REQ_BODY:
                return self.send_json(413, {"error": "body too large"})
            req_body = self.rfile.read(n) if n > 0 else b""

        fwd_headers = {}
        ct = self.headers.get("Content-Type")
        if ct:
            fwd_headers["Content-Type"] = ct
        accept = self.headers.get("Accept")
        if accept:
            fwd_headers["Accept"] = accept

        timeout = PROXY_MUSIC_PLAY_TIMEOUT if (
            service_key == "music" and method == "POST" and (subpath or "").strip("/") == "api/play"
        ) else PROXY_TIMEOUT

        try:
            status, resp_hdrs, data = http_pool_mod.request_bytes(
                method,
                target_url,
                headers=fwd_headers,
                body=req_body,
                timeout=timeout,
                max_bytes=PROXY_MAX_RESP_BODY + 1,
            )
            resp_ct = resp_hdrs.get("content-type") or "application/octet-stream"
            resp_cc = resp_hdrs.get("cache-control") or "no-store"
        except urllib.error.HTTPError as e:
            status = e.code
            resp_ct = (e.headers.get("Content-Type") if e.headers else None) or "application/octet-stream"
            resp_cc = (e.headers.get("Cache-Control") if e.headers else None) or "no-store"
            try:
                data = e.read(PROXY_MAX_RESP_BODY + 1)
            finally:
                e.close()
        except urllib.error.URLError as e:
            reason = getattr(e, "reason", e)
            err_s = str(reason).lower()
            is_refused = isinstance(reason, ConnectionRefusedError) or "connection refused" in err_s
            is_timeout = isinstance(reason, (TimeoutError, socket.timeout)) or "timed out" in err_s
            if is_timeout:
                return self.send_json(502, {"error": f"upstream {service_key} timed out"})
            code = 503 if is_refused else 502
            return self.send_json(code, {"error": clip(f"upstream {service_key} unreachable: {reason}", 240)})
        except (TimeoutError, socket.timeout):
            return self.send_json(502, {"error": f"upstream {service_key} timed out"})
        except OSError as e:
            code = 503 if isinstance(e, ConnectionRefusedError) else 502
            return self.send_json(code, {"error": clip(f"upstream {service_key} error: {e}", 240)})

        if len(data) > PROXY_MAX_RESP_BODY:
            return self.send_json(502, {"error": f"upstream {service_key} response too large"})

        self.send_response(status)
        self.send_header("Content-Type", resp_ct)
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", resp_cc)
        self.end_headers()
        self.wfile.write(data)

    @staticmethod
    def _etag_matches_if_none_match(inm_header, current_etag):
        if not inm_header or not current_etag:
            return False
        cur_clean = str(current_etag).strip()
        if cur_clean.startswith("W/"):
            cur_clean = cur_clean[2:].strip()
        for raw_part in str(inm_header).split(","):
            part = raw_part.strip()
            if not part:
                continue
            if part == "*":
                return True
            if part.startswith("W/"):
                part = part[2:].strip()
            if part == cur_clean:
                return True
        return False

    def _proxy_jellyfin_media(
        self,
        upstream_url,
        head_only=False,
        sanitize_playlist=False,
        subtitle_shift_ms=0,
        subtitle_fmt=None,
        content_type_override=None,
        cache_control="no-store",
        timeout=60,
    ):
        """Stream Jellyfin video/HLS/subtitle bytes over Tailscale-only pc-api without leaking Jellyfin credentials."""
        try:
            fwd_headers = _watch_service().jellyfin_auth_headers(include_client_meta=True)
        except (OSError, ValueError) as e:
            return self.send_json(502, {"error": clip(f"Jellyfin auth error: {e}", 240)})

        is_subtitle = subtitle_fmt in ("vtt", "srt")
        needs_full_body = bool(sanitize_playlist or (is_subtitle and not head_only))
        if not needs_full_body:
            for hdr in ("Range", "If-Range", "Accept"):
                val = self.headers.get(hdr)
                if val:
                    fwd_headers[hdr] = val

        req = urllib.request.Request(
            upstream_url,
            headers=fwd_headers,
            method="HEAD" if (head_only and not sanitize_playlist) else "GET",
        )

        resp = None
        try:
            resp = urllib.request.urlopen(req, timeout=timeout)
            status = getattr(resp, "status", 200)
            resp_headers = resp.headers
        except urllib.error.HTTPError as e:
            resp = e
            status = e.code
            resp_headers = e.headers or {}
        except urllib.error.URLError as e:
            reason = getattr(e, "reason", e)
            code = 503 if isinstance(reason, ConnectionRefusedError) else 502
            return self.send_json(code, {"error": clip(f"Jellyfin stream unreachable: {reason}", 240)})
        except (TimeoutError, socket.timeout):
            return self.send_json(504, {"error": "Jellyfin stream timed out"})
        except OSError as e:
            return self.send_json(502, {"error": clip(f"Jellyfin stream error: {e}", 240)})

        try:
            if sanitize_playlist and status == 200:
                raw_bytes = resp.read(2 * 1024 * 1024)
                cleaned = watch_mod.sanitize_m3u8(raw_bytes.decode("utf-8", "replace")).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/vnd.apple.mpegurl; charset=utf-8")
                self.send_header("Content-Length", str(len(cleaned)))
                self.send_header("Cache-Control", "no-store")
                self.end_headers()
                if not head_only:
                    self.wfile.write(cleaned)
                return

            if is_subtitle and status == 200:
                ct = content_type_override or ("text/vtt; charset=utf-8" if subtitle_fmt == "vtt" else "application/x-subrip; charset=utf-8")
                if head_only:
                    # Avoid downloading/shifting the full subtitle file on HEAD requests
                    self.send_response(200)
                    self.send_header("Content-Type", ct)
                    if not subtitle_shift_ms:
                        clen = resp_headers.get("Content-Length") if resp_headers else None
                        if clen is not None and str(clen).isdigit():
                            self.send_header("Content-Length", str(clen))
                        up_etag = resp_headers.get("ETag") if resp_headers else None
                        if up_etag:
                            self.send_header("ETag", up_etag)
                        up_lm = resp_headers.get("Last-Modified") if resp_headers else None
                        if up_lm:
                            self.send_header("Last-Modified", up_lm)
                    self.send_header("Cache-Control", "no-cache")
                    self.send_header("X-Content-Type-Options", "nosniff")
                    self.end_headers()
                    return

                raw_bytes = resp.read(16 * 1024 * 1024)
                if subtitle_shift_ms:
                    text = subsync_mod.decode_subtitle_bytes(raw_bytes)
                    shifted_text, cue_count = subsync_mod.shift_subtitle_text(text, subtitle_shift_ms, fmt=subtitle_fmt)
                    out_bytes = (shifted_text if cue_count > 0 else ("WEBVTT\n\n" if subtitle_fmt == "vtt" else "")).encode("utf-8")
                else:
                    out_bytes = raw_bytes

                strong_etag = f'"{hashlib.sha256(out_bytes).hexdigest()[:24]}"'
                if self._etag_matches_if_none_match(self.headers.get("If-None-Match"), strong_etag):
                    self.send_response(304)
                    self.send_header("ETag", strong_etag)
                    self.send_header("Cache-Control", "no-cache")
                    self.send_header("X-Content-Type-Options", "nosniff")
                    self.end_headers()
                    return

                self.send_response(200)
                self.send_header("Content-Type", ct)
                self.send_header("Content-Length", str(len(out_bytes)))
                self.send_header("ETag", strong_etag)
                self.send_header("Cache-Control", "no-cache")
                self.send_header("X-Content-Type-Options", "nosniff")
                self.end_headers()
                self.wfile.write(out_bytes)
                return

            ct = (
                content_type_override if (content_type_override and status in (200, 206)) else None
            ) or (resp_headers.get("Content-Type") if resp_headers else None) or "application/octet-stream"
            clen = resp_headers.get("Content-Length") if resp_headers else None
            crange = resp_headers.get("Content-Range") if resp_headers else None
            aranges = resp_headers.get("Accept-Ranges") if resp_headers else None
            etag = resp_headers.get("ETag") if resp_headers else None
            lastmod = resp_headers.get("Last-Modified") if resp_headers else None
            eff_cc = cache_control if status in (200, 206) else "no-store"
            has_known_len = clen is not None and str(clen).isdigit()

            self.send_response(status)
            self.send_header("Content-Type", ct)
            if has_known_len:
                self.send_header("Content-Length", str(clen))
            elif not head_only:
                # Without Content-Length on HTTP/1.1, close connection on EOF so clients know stream ended
                self.send_header("Connection", "close")
                self.close_connection = True
            if crange:
                self.send_header("Content-Range", crange)
            if aranges:
                self.send_header("Accept-Ranges", aranges)
            elif status in (200, 206) and has_known_len:
                self.send_header("Accept-Ranges", "bytes")
            if etag:
                self.send_header("ETag", etag)
            if lastmod:
                self.send_header("Last-Modified", lastmod)
            self.send_header("Cache-Control", eff_cc)
            self.send_header("X-Content-Type-Options", "nosniff")
            self.end_headers()

            if head_only:
                return

            while True:
                chunk = resp.read(256 * 1024)
                if not chunk:
                    break
                self.wfile.write(chunk)
                self.wfile.flush()
        except (BrokenPipeError, ConnectionResetError, OSError):
            pass
        finally:
            try:
                resp.close()
            except Exception:
                pass

    def _proxy_transcoder_file(self, upstream_url, head_only=False, timeout=120):
        """Stream a completed NVENC-transcoded MKV file from watch-together-transcoder with Range support."""
        resp = None
        status = 502
        resp_headers = {}
        for attempt in range(2):
            try:
                token = _watch_service().get_user_access_token(force_refresh=(attempt > 0))
            except (OSError, ValueError) as e:
                return self.send_json(502, {"error": clip(f"Transcoder auth error: {e}", 240)})

            fwd_headers = {"X-Emby-Token": token}
            for hdr in ("Range", "If-Range", "Accept"):
                val = self.headers.get(hdr)
                if val:
                    fwd_headers[hdr] = val

            req = urllib.request.Request(
                upstream_url,
                headers=fwd_headers,
                method="HEAD" if head_only else "GET",
            )
            try:
                resp = urllib.request.urlopen(req, timeout=timeout)
                status = getattr(resp, "status", 200)
                resp_headers = resp.headers
                break
            except urllib.error.HTTPError as e:
                if e.code == 401 and attempt == 0:
                    try:
                        e.close()
                    except Exception:
                        pass
                    continue
                resp = e
                status = e.code
                resp_headers = e.headers or {}
                break
            except urllib.error.URLError as e:
                reason = getattr(e, "reason", e)
                code = 503 if isinstance(reason, ConnectionRefusedError) else 502
                return self.send_json(code, {"error": clip(f"Transcoder stream unreachable: {reason}", 240)})
            except (TimeoutError, socket.timeout):
                return self.send_json(504, {"error": "Transcoder stream timed out"})
            except OSError as e:
                return self.send_json(502, {"error": clip(f"Transcoder stream error: {e}", 240)})

        if resp is None:
            return self.send_json(502, {"error": "Transcoder stream failed"})

        try:
            ct = (resp_headers.get("Content-Type") if resp_headers else None) or "video/x-matroska"
            clen = resp_headers.get("Content-Length") if resp_headers else None
            crange = resp_headers.get("Content-Range") if resp_headers else None
            aranges = resp_headers.get("Accept-Ranges") if resp_headers else None
            etag = resp_headers.get("ETag") if resp_headers else None
            cdisp = resp_headers.get("Content-Disposition") if resp_headers else None

            has_known_len = clen is not None and str(clen).isdigit()
            self.send_response(status)
            self.send_header("Content-Type", ct)
            if has_known_len:
                self.send_header("Content-Length", str(clen))
            elif not head_only:
                self.send_header("Connection", "close")
                self.close_connection = True
            if crange:
                self.send_header("Content-Range", crange)
            if aranges:
                self.send_header("Accept-Ranges", aranges)
            elif status in (200, 206) and has_known_len:
                self.send_header("Accept-Ranges", "bytes")
            if etag:
                self.send_header("ETag", etag)
            if cdisp:
                self.send_header("Content-Disposition", cdisp)
            self.send_header("Cache-Control", "no-store")
            self.send_header("X-Content-Type-Options", "nosniff")
            self.end_headers()

            if head_only:
                return

            while True:
                chunk = resp.read(256 * 1024)
                if not chunk:
                    break
                self.wfile.write(chunk)
                self.wfile.flush()
        except (BrokenPipeError, ConnectionResetError, OSError):
            pass
        finally:
            try:
                resp.close()
            except Exception:
                pass

    def route(self, method):
        u = urllib.parse.urlsplit(self.path)
        raw_path = u.path
        path, qs = raw_path.rstrip("/"), urllib.parse.parse_qs(u.query)
        has_traversal = _has_path_traversal(raw_path)

        # places.neekhar.dev (Cloudflare tunnel) has no page at its root: send the bare host to the Places board.
        if method in ("GET", "HEAD") and raw_path == "/" and _is_places_host(self.headers):
            self.send_response(302)
            self.send_header("Location", "/places" + (f"?{u.query}" if u.query else ""))
            self.send_header("Cache-Control", "no-cache")
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        # Static Watch + Projector Remote Web SPA shell (/pc/watch and /pc/watch/*).
        # Served directly without API auth so the shell loads on both Tailscale and Cloudflare;
        # all /pc/api/* endpoints keep full Tailscale / Bearer token enforcement.
        if method in ("GET", "HEAD") and (raw_path == "/pc/watch" or raw_path.startswith("/pc/watch/")):
            return self.send_watch_web(raw_path, query=u.query, head_only=(method == "HEAD"))
        # Jobs desktop webapp: same SPA shell at /jobs (Cloudflare host root) and /pc/jobs (tailnet /pc mount),
        # plus per-profile deep links (/jobs/amrita, /pc/jobs/ayush, ...).
        # The shell is static; every /pc/api/jobs/* call it makes stays behind normal API auth.
        if method in ("GET", "HEAD") and raw_path in _jobs_service().spa_paths():
            return self.send_watch_web("/pc/watch/jobs", query=u.query, head_only=(method == "HEAD"))
        # Shared Places Logbook: same SPA shell at /places, /pc/places and per-place deep links (/places/12).
        if method in ("GET", "HEAD") and not has_traversal and places_mod.is_spa_path(raw_path):
            return self.send_watch_web("/pc/watch/places", query=u.query, head_only=(method == "HEAD"))
        # Login and 1-tap invite redemption SPA shells (/login, /pc/login, /invite/<code>, /pc/invite/<code>).
        if method in ("GET", "HEAD") and not has_traversal and (
            path in ("/login", "/pc/login", "/invite", "/pc/invite")
            or raw_path.startswith("/invite/")
            or raw_path.startswith("/pc/invite/")
        ):
            return self.send_watch_web("/pc/watch/", query=u.query, head_only=(method == "HEAD"))

        # Pre-auth public auth endpoints (exempt from session auth; rate-limited in auth_users.py).
        if not has_traversal:
            if method == "POST" and path == "/pc/api/auth/login":
                try:
                    b = self.body(8 * 1024)
                except ValueError:
                    return self.send_json(400, {"error": "invalid request body"})
                uname = b.get("username")
                pw = b.get("password")
                dev_label = b.get("device_label") or self.headers.get("User-Agent") or ""
                b.clear()
                code, res, raw_tok = _auth_users().login(
                    uname,
                    pw,
                    device_label=dev_label,
                    client_ip=self._client_ip(),
                )
                extra = []
                if raw_tok:
                    extra.extend(self._set_session_cookie_headers(raw_tok))
                if code == 429 and res.get("retry_after"):
                    extra.append(("Retry-After", str(res["retry_after"])))
                return self.send_json(code, res, extra_headers=extra or None)
            if method == "GET" and path == "/pc/api/auth/invite/info":
                code, res = _auth_users().invite_info(
                    (qs.get("code") or [""])[0],
                    client_ip=self._client_ip(),
                )
                extra = [("Retry-After", str(res["retry_after"]))] if (code == 429 and res.get("retry_after")) else None
                return self.send_json(code, res, extra_headers=extra)
            if method == "POST" and path == "/pc/api/auth/invite/redeem":
                try:
                    b = self.body(8 * 1024)
                except ValueError:
                    return self.send_json(400, {"error": "invalid request body"})
                inv_code = b.get("code")
                pw = b.get("password")
                dev_label = b.get("device_label") or self.headers.get("User-Agent") or ""
                b.clear()
                code, res, raw_tok = _auth_users().redeem_invite(
                    inv_code,
                    pw,
                    device_label=dev_label,
                    client_ip=self._client_ip(),
                )
                extra = []
                if raw_tok:
                    extra.extend(self._set_session_cookie_headers(raw_tok))
                if code == 429 and res.get("retry_after"):
                    extra.append(("Retry-After", str(res["retry_after"])))
                return self.send_json(code, res, extra_headers=extra or None)

        is_hook = method == "POST" and bool(re.fullmatch(r"/pc/api/hook/(radarr|sonarr|seerr|jellyfin)", path))
        is_chat_push = method == "POST" and path == "/pc/api/chat/push"
        is_chat_local_ctrl = (
            (method == "POST" and path in ("/pc/api/chat/wake", "/pc/api/chat/watch-thread"))
            or (method in ("GET", "DELETE") and path == "/pc/api/chat/watch-thread")
        )
        is_ota_trigger = method == "POST" and path == "/pc/api/ota/trigger"
        is_browser_handoff_notify = method == "POST" and path == "/pc/api/local/browser-handoff/notify"
        is_browser_handoff = (
            path == "/pc/api/browser-handoff" or path.startswith("/pc/api/browser-handoff/")
        ) and not has_traversal
        _ho_match = (
            re.fullmatch(r"/pc/api/browser-handoff/([A-Za-z0-9_-]{3,80})(?:/(view|stream|input|complete))?", path)
            if is_browser_handoff
            else None
        )
        handoff_sub_id = _ho_match.group(1) if (_ho_match and _ho_match.group(1) != "active") else None
        handoff_sub_action = _ho_match.group(2) if (_ho_match and handoff_sub_id) else None
        is_public_config = method == "GET" and path == "/pc/api/public-config"
        is_apex = (
            path in (
                "/pc/api/apex/sync",
                "/pc/api/apex/status",
                "/pc/api/apex/ops",
                "/pc/api/apex/ops/ack",
                "/pc/api/apex/ops/cancel",
            )
            and not has_traversal
        )
        is_watch_tailscale_only = _is_watch_tailscale_only_path(path)

        bearer_tok = auth_users_mod.extract_bearer_token(self.headers)
        cookie_tok = auth_users_mod.extract_session_cookie(self.headers)
        query_tok = (
            (qs.get("token") or [None])[0]
            if (
                method == "GET"
                and (
                    path in ("/pc/api/stream", "/pc/api/jellyfin/tv/stream")
                    or handoff_sub_action in ("view", "stream")
                )
            )
            else None
        )
        bearer_is_user = bool(bearer_tok and bearer_tok.startswith(auth_users_mod.SESSION_TOKEN_PREFIX))
        query_is_user = bool(query_tok and str(query_tok).startswith(auth_users_mod.SESSION_TOKEN_PREFIX))

        auth_mode = None
        principal = None
        active_session_token = None

        if is_apex:
            if not apex_sync_token_authorized(self.headers):
                if method == "POST":
                    try:
                        n = int(self.headers.get("Content-Length") or 0)
                    except ValueError:
                        n = 0
                    if 0 < n <= 256 * 1024:
                        self.rfile.read(n)
                    elif n > 256 * 1024:
                        self.close_connection = True
                # If a valid non-admin user session called an apex endpoint, enforce RBAC 403.
                cand_u = bearer_tok if bearer_is_user else cookie_tok
                if cand_u:
                    up = _auth_users().authenticate_token(cand_u)
                    if up is not None and not up.is_admin:
                        return self.send_json(403, {"error": "Forbidden: insufficient permissions for this endpoint"})
                return self.send_json(401, {"error": "bad or missing apex sync token"})
            auth_mode = "apex_token"
            principal = auth_users_mod.admin_principal("apex_token")
        elif is_browser_handoff_notify:
            if bearer_is_user or cookie_tok:
                return self.send_json(403, {"error": "local token required"})
            if not self._is_plain_local():
                return self.send_json(403, {"error": "localhost required"})
            if not local_token_authorized(self.headers):
                return self.send_json(401, {"error": "bad or missing local token"})
            auth_mode = "local"
            principal = auth_users_mod.admin_principal("local")
        elif is_chat_push or is_chat_local_ctrl or is_ota_trigger:
            if bearer_is_user or cookie_tok:
                return self.send_json(403, {"error": "local token required"})
            if not (self._is_plain_local() and local_token_authorized(self.headers)):
                return self.send_json(403, {"error": "local token required"})
            auth_mode = "local"
            principal = auth_users_mod.admin_principal("local")
        elif is_hook:
            if not self._is_plain_local():
                return self.send_json(403, {"error": "localhost required for webhook"})
            auth_mode = "local"
            principal = auth_users_mod.admin_principal("local")
        elif is_public_config:
            if bearer_is_user or cookie_tok:
                return self.send_json(403, {"error": "tailscale or local auth required"})
            login = self.headers.get("Tailscale-User-Login")
            if login and login in get_allowed_logins():
                auth_mode = "tailscale"
                principal = auth_users_mod.admin_principal("tailscale")
            elif self._is_plain_local() and local_token_authorized(self.headers):
                auth_mode = "local"
                principal = auth_users_mod.admin_principal("local")
            else:
                return self.send_json(403, {"error": "tailscale or local auth required"})
        elif is_watch_tailscale_only:
            # Strict Tailscale-only enforcement: video bytes & streaming metadata never traverse Cloudflare Tunnel.
            if _is_public_api_request(self.headers):
                return self.send_json(403, TAILSCALE_REQUIRED_ERROR)
            if bearer_is_user:
                principal = _auth_users().authenticate_token(bearer_tok)
                if principal is None:
                    return self.send_json(401, {"error": "Invalid or expired session token"})
                auth_mode = "user_session"
                active_session_token = bearer_tok
            elif cookie_tok and not bearer_tok and not self.headers.get("X-PC-Local-Token"):
                principal = _auth_users().authenticate_token(cookie_tok)
                if principal is None:
                    return self.send_json(
                        401,
                        {"error": "Session expired or invalid"},
                        extra_headers=self._clear_session_cookie_headers(),
                    )
                auth_mode = "user_session"
                active_session_token = cookie_tok
            else:
                login = self.headers.get("Tailscale-User-Login")
                if login and login in get_allowed_logins():
                    auth_mode = "tailscale"
                    principal = auth_users_mod.admin_principal("tailscale")
                elif self._is_plain_local() and local_token_authorized(self.headers):
                    auth_mode = "local"
                    principal = auth_users_mod.admin_principal("local")
                else:
                    return self.send_json(403, TAILSCALE_REQUIRED_ERROR)
        else:
            if bearer_is_user:
                principal = _auth_users().authenticate_token(bearer_tok)
                if principal is None:
                    return self.send_json(401, {"error": "Invalid or expired session token"})
                auth_mode = "user_session"
                active_session_token = bearer_tok
            elif query_is_user:
                principal = _auth_users().authenticate_token(str(query_tok))
                if principal is None:
                    return self.send_json(401, {"error": "Invalid or expired session token"})
                auth_mode = "user_session"
                active_session_token = str(query_tok)
            elif cookie_tok and not bearer_tok and not self.headers.get("X-PC-Local-Token"):
                principal = _auth_users().authenticate_token(cookie_tok)
                if principal is None:
                    return self.send_json(
                        401,
                        {"error": "Session expired or invalid"},
                        extra_headers=self._clear_session_cookie_headers(),
                    )
                auth_mode = "user_session"
                active_session_token = cookie_tok
            else:
                login = self.headers.get("Tailscale-User-Login")
                if login:
                    if login in get_allowed_logins():
                        auth_mode = "tailscale"
                        principal = auth_users_mod.admin_principal("tailscale")
                elif self._is_plain_local() and local_token_authorized(self.headers):
                    auth_mode = "local"
                    principal = auth_users_mod.admin_principal("local")

                if auth_mode is None:
                    is_api_path = path == "/pc/api" or path.startswith("/pc/api/")
                    is_chat = (path == "/pc/api/chat" or path.startswith("/pc/api/chat/")) and not has_traversal
                    if not login and is_api_path and api_token_authorized(self.headers):
                        auth_mode = "api_token"
                        principal = auth_users_mod.admin_principal("api_token")
                    elif not login and (is_chat or is_browser_handoff) and chat_mod.chat_token_authorized(self.headers):
                        auth_mode = "chat_token"
                        principal = auth_users_mod.admin_principal("chat_token")
                    elif not login and is_browser_handoff and handoff_sub_id is not None:
                        vt = (
                            (self.headers.get("X-Handoff-Token") or "").strip()
                            or str((qs.get("ht") or [""])[0] or "").strip()
                            or str((qs.get("token") or [""])[0] or "").strip()
                        )
                        if vt and _browser_handoff().validate_view_token(vt, handoff_sub_id):
                            auth_mode = "handoff_view_token"
                            principal = auth_users_mod.admin_principal("handoff_view_token")
                        elif method == "GET" and handoff_sub_action == "view" and vt:
                            api_tok = load_api_token()
                            chat_tok = chat_mod.load_chat_token() if hasattr(chat_mod, "load_chat_token") else None
                            if api_tok and secrets.compare_digest(vt, api_tok):
                                auth_mode = "api_token"
                                principal = auth_users_mod.admin_principal("api_token")
                            elif chat_tok and secrets.compare_digest(vt, chat_tok):
                                auth_mode = "chat_token"
                                principal = auth_users_mod.admin_principal("chat_token")

                if auth_mode is None or principal is None:
                    if is_browser_handoff and not login:
                        return self.send_json(401, {"error": "unauthorized"})
                    return self.send_json(403, {"error": "not allowed for this tailnet identity"})

        if not path.startswith("/pc"):
            return self.send_json(404, {"error": "not found"})

        path = path[3:]

        # A member's own agent calls in with the local token. This header only ever lowers its rights to that member.
        act_as = (self.headers.get("X-PC-Act-As") or "").strip()
        if act_as and auth_mode == "local":
            principal = _auth_users().member_principal(act_as, auth_mode)
            if principal is None:
                return self.send_json(403, {"error": "unknown member in X-PC-Act-As"})

        # Strict default-deny RBAC check for non-admin principals
        rbac_ok, rbac_err = auth_users_mod.check_rbac(principal, method, path)
        if not rbac_ok:
            return self.send_json(403, {"error": rbac_err or "forbidden"})
        if path == "/api/jobs" or path.startswith("/api/jobs/"):
            jp_ok, jp_err = auth_users_mod.check_jobs_profile_access(principal, qs=qs, path=path)
            if not jp_ok:
                return self.send_json(403, {"error": jp_err or "forbidden"})

        ctx_token = auth_users_mod.set_current_principal(principal)
        try:
            return self._dispatch_authenticated(
                method,
                raw_path,
                path,
                u,
                qs,
                has_traversal,
                auth_mode,
                principal,
                active_session_token,
            )
        finally:
            auth_users_mod.reset_current_principal(ctx_token)

    def _whoami_payload(self, auth_mode, principal):
        if auth_mode == "api_token":
            owner = next(iter(sorted(get_allowed_logins())), None) or "api-token"
            who_login, who_name = owner, "API Token"
        elif auth_mode == "chat_token":
            who_login, who_name = "chat-token", "Chat Token"
        elif auth_mode == "user_session":
            who_login, who_name = principal.username, principal.display_name
        else:
            who_login = self.headers.get("Tailscale-User-Login")
            who_name = self.headers.get("Tailscale-User-Name")
        return {
            "login": who_login,
            "name": who_name,
            "auth": auth_mode,
            "proxied": bool(self.headers.get("X-Forwarded-For")),
            "user_id": principal.user_id,
            "username": principal.username,
            "display_name": principal.display_name,
            "role": principal.role,
            "job_profile": principal.job_profile,
            "jellyfin_user": principal.jellyfin_user,
            "capabilities": auth_users_mod.capabilities_for_principal(principal),
        }

    def _dispatch_authenticated(
        self,
        method,
        raw_path,
        path,
        u,
        qs,
        has_traversal,
        auth_mode,
        principal,
        active_session_token,
    ):

        # Tailscale-only Watch video streaming, offline file downloads, and subtitle delivery (GET & HEAD)
        if method in ("GET", "HEAD"):
            head_only = method == "HEAD"
            # Chat attachments (videos stream with Range / 206 for ExoPlayer seeking).
            m = re.fullmatch(r"/api/chat/file/([0-9a-f]{16})/poster", path)
            if m:
                poster = _request_chat_manager().video_poster_path(m.group(1))
                if poster is None:
                    return self.send_json(404, {"error": "poster not found"})
                try:
                    size = os.path.getsize(poster)
                except OSError:
                    return self.send_json(404, {"error": "poster not found"})
                return self.send_file_ranged(
                    poster, "image/jpeg", size, f'"{m.group(1)}-poster"',
                    extra=[("X-Content-Type-Options", "nosniff")],
                    cache_control="private, max-age=604800, immutable, no-transform",
                )
            m = re.fullmatch(r"/api/chat/file/([0-9a-f]{16})", path)
            if m:
                att_id = m.group(1)
                etag = f'"{att_id}"'
                res = _request_chat_manager().resolve_file_for_serving(att_id)
                if res is None:
                    return self.send_json(404, {"error": "attachment not found"})
                abs_path, ctype, filename, size = res
                want_download = (qs.get("download") or [""])[0].strip().lower() in ("1", "true", "yes")
                disposition = "attachment" if want_download else "inline"
                safe_disp_name = re.sub(r'[\r\n"\\]', "_", filename) or "attachment"
                return self.send_file_ranged(
                    abs_path, ctype, size, etag,
                    extra=[
                        ("X-Content-Type-Options", "nosniff"),
                        ("Content-Disposition", f'{disposition}; filename="{safe_disp_name}"'),
                    ],
                    cache_control="private, max-age=604800, immutable, no-transform",
                )
            if path.startswith("/api/watch/stream/"):
                if has_traversal:
                    return self.send_json(400, {"error": "invalid stream path"})
                rest = raw_path[len("/pc/api/watch/stream/"):]
                item_id, _, subpath = rest.partition("/")
                upstream = _watch_service().build_stream_upstream_url(item_id, subpath, u.query)
                if not upstream:
                    return self.send_json(400, {"error": "invalid stream target"})
                is_m3u8 = subpath.lower().endswith(".m3u8")
                return self._proxy_jellyfin_media(
                    upstream,
                    head_only=head_only,
                    sanitize_playlist=is_m3u8,
                    cache_control="no-store",
                )
            m = re.fullmatch(r"/api/watch/download/([^/]+)", path)
            if m:
                upstream = _watch_service().build_download_upstream_url(m.group(1), u.query)
                if not upstream:
                    return self.send_json(400, {"error": "invalid download item id"})
                return self._proxy_jellyfin_media(
                    upstream,
                    head_only=head_only,
                    cache_control="no-store",
                    timeout=120,
                )
            m = re.fullmatch(r"/api/watch/transcode/([A-Za-z0-9_-]{1,80})/file", path)
            if m:
                upstream = _watch_service().build_transcode_file_upstream_url(m.group(1))
                if not upstream:
                    return self.send_json(400, {"error": "invalid transcode job id"})
                return self._proxy_transcoder_file(
                    upstream,
                    head_only=head_only,
                    timeout=120,
                )
            m = re.fullmatch(r"/api/watch/subtitles/([^/]+)/([^/]+)/(\d+)\.(vtt|srt)", path, re.IGNORECASE)
            if m:
                ext = m.group(4).lower()
                upstream = _watch_service().build_subtitle_upstream_url(m.group(1), m.group(2), m.group(3), ext)
                if not upstream:
                    return self.send_json(400, {"error": "invalid subtitle target"})
                shift_ms = 0
                raw_offset_ms = (qs.get("offsetMs") or [None])[0]
                if raw_offset_ms is not None and str(raw_offset_ms).strip() != "":
                    try:
                        shift_ms = subsync_mod.parse_offset_ms(raw_offset_ms)
                    except subsync_mod.SubsyncError as e:
                        return self.send_json(e.status, {"error": e.message})
                ctype = "text/vtt; charset=utf-8" if ext == "vtt" else "application/x-subrip; charset=utf-8"
                return self._proxy_jellyfin_media(
                    upstream,
                    head_only=head_only,
                    subtitle_shift_ms=shift_ms,
                    subtitle_fmt=ext,
                    content_type_override=ctype,
                    cache_control="no-cache",
                    timeout=30,
                )
            m = re.fullmatch(r"/api/watch/trickplay/([^/]+)/(\d+)/(\d+)\.jpg", path, re.IGNORECASE)
            if m:
                if has_traversal:
                    return self.send_json(400, {"error": "invalid trickplay path"})
                ms_id = (qs.get("mediaSourceId") or [None])[0]
                upstream = _watch_service().build_trickplay_upstream_url(
                    m.group(1), m.group(2), m.group(3), media_source_id=ms_id
                )
                if not upstream:
                    return self.send_json(400, {"error": "invalid trickplay target"})
                return self._proxy_jellyfin_media(
                    upstream,
                    head_only=head_only,
                    content_type_override="image/jpeg",
                    cache_control="public, max-age=86400",
                    timeout=20,
                )

        # Proxied local auxiliary services under /pc/api/* (handled before JSON body parsing).
        if method == "GET" and path == "/api/vitals":
            return self._proxy_local("vitals", "GET", None, u.query)
        if method == "GET" and path == "/api/vitals/stream":
            want_procs = (qs.get("procs") or ["0"])[0].strip().lower() in ("1", "true", "yes")
            return self.sse_stream({"topics": ["vitals_procs" if want_procs else "vitals"]})
        for proxy_key in ("detect", "ptz", "music"):
            prefix = f"/pc/api/{proxy_key}/"
            if raw_path.startswith(prefix) and method in ("GET", "POST"):
                return self._proxy_local(proxy_key, method, raw_path[len(prefix):], u.query)

        if method == "GET":
            if path == "/app.apk": return self.send_apk()
            if path == "/api/public-config":
                return self.send_json(200, public_config())
            if path == "/api/notify/settings": return self.send_json(200, NOTIFY.settings())
            m = re.fullmatch(r"/api/notify/image/([0-9a-f]{16})", path)
            if m:
                img = NOTIFY.image(m.group(1))
                if img is None: return self.send_json(404, {"error": "no such image"})
                return self.send_bytes(img, image_type(img) or "application/octet-stream")
            if path == "/api/info":
                refresh = qs.get("refresh", [""])[0] in ("1", "true", "yes")
                info_payload = {
                    "host": socket.gethostname(),
                    "version": VERSION,
                    "rootd": rootd_state(),
                    "apk": apk_info(),
                    "latest_release": RELEASE_CATALOG.get_latest("pccontrol", refresh=refresh, blocking=refresh),
                    "latest_watch_release": RELEASE_CATALOG.get_latest("watch", refresh=refresh, blocking=refresh),
                    "push": PUSH.status(),
                }
                return self.send_json(200, auth_users_mod.sanitize_info_for_principal(principal, info_payload))
            if path == "/api/watch/info":
                refresh = qs.get("refresh", [""])[0] in ("1", "true", "yes")
                return self.send_json(200, RELEASE_CATALOG.watch_info(refresh=refresh))
            if path == "/api/watch/apk":
                refresh = qs.get("refresh", [""])[0] in ("1", "true", "yes")
                return self.send_watch_apk(refresh=refresh)
            if path == "/api/push/status":
                return self.send_json(200, PUSH.status(qs.get("token", [""])[0]))
            if path in ("/api/whoami", "/api/auth/me"):
                return self.send_json(200, self._whoami_payload(auth_mode, principal))
            if path == "/api/auth/users":
                if not principal.is_admin:
                    return self.send_json(403, {"error": "Forbidden: admin only"})
                return self.send_json(200, _auth_users().list_users())
            if path == "/api/auth/invites":
                if not principal.is_admin:
                    return self.send_json(403, {"error": "Forbidden: admin only"})
                return self.send_json(200, _auth_users().list_invites())
            if path == "/api/routes":
                include_all = (qs.get("all", ["0"])[0] == "1") and principal.is_admin
                routes = auth_users_mod.filter_routes_for_principal(principal, list_routes(include_all))
                return self.send_json(200, {"routes": routes})
            if path == "/api/services": return self.send_json(200, {"services": list_services()})
            if path == "/api/health": return self.send_json(200, health_report())
            m = re.fullmatch(r"/api/services/([^/]+)/logs", path)
            if m: return self.send_json(*service_logs(m.group(1), min(int(qs.get("n", ["80"])[0]), 500)))
            if path == "/api/root/pending":
                code, res = rootd_or_503({"op": "list"})
                if code == 200:
                    res = {"requests": [r for r in res["requests"] if r["status"] in ("pending", "running")]}
                return self.send_json(code, res)
            if path == "/api/root/history":
                return self.send_json(*rootd_or_503({"op": "history", "limit": int(qs.get("limit", ["50"])[0])}))
            m = re.fullmatch(r"/api/root/request/([0-9a-f]{16})", path)
            if m: return self.send_json(*rootd_or_503({"op": "get", "id": m.group(1)}))
            if path == "/api/enroll/status":
                return self.send_json(*rootd_or_503({"op": "enroll_status",
                                                     "fingerprint": qs.get("fingerprint", [""])[0]}))
            if path == "/api/events": return self.sse()
            if path == "/api/stream": return self.sse_stream(qs, principal=principal)
            if path == "/api/space/jobs/stream": return self.sse_space_jobs()
            if path == "/api/jellyfin/tv/stream": return self.sse_tv_session(qs)
            if path == "/api/crash": return self.send_json(200, {"crashes": CRASHES.list()})
            if path == "/api/sms":
                return self.send_json(*_sms_store().handle_query(qs))
            if path == "/api/sms/status":
                return self.send_json(*_sms_store().handle_status())
            if path == "/api/expenses/pending":
                return self.send_json(200, _expenses_service().pending())
            if path == "/api/expenses/meta":
                return self.send_json(200, _expenses_service().meta())
            if path == "/api/expenses/splitwise/people":
                refresh = (qs.get("refresh") or ["0"])[0] in ("1", "true")
                return self.send_json(*_expenses_service().splitwise_people(force=refresh))
            if path == "/api/apex/status": return self.send_json(*APEX_SYNC.status())
            if path == "/api/apex/ops":
                status_filter = (qs.get("status") or ["pending"])[0]
                batch_id = (qs.get("batchId") or [None])[0]
                try:
                    lim = int((qs.get("limit") or ["200"])[0])
                except ValueError:
                    return self.send_json(400, {"error": "invalid limit"})
                try:
                    ops = APEX_SYNC.ops.list_ops(status=status_filter, batch_id=batch_id, limit=lim)
                    counts = APEX_SYNC.ops.counts()
                except ValueError as e:
                    return self.send_json(400, {"error": str(e)})
                return self.send_json(200, {
                    "ok": True,
                    "ops": ops,
                    "pendingCount": counts["pending"],
                    "counts": counts,
                })
            if path == "/api/downloads":
                return self.send_json(200, {**DOWNLOADS.active(), "enabled": NOTIFY.wants("live")["app"],
                                            "ts": int(time.time())})
            if path == "/api/vpn": return self.send_json(200, VPN.status())
            if path == "/api/agent":
                try:
                    return self.send_json(200, AGENT.status())
                except Exception as e:
                    return self.send_json(502, {"error": clip(f"agent status failed: {e}", 240)})
            if path == "/api/agent/usage":
                refresh = qs.get("refresh", [""])[0] in ("1", "true", "yes")
                async_mode = qs.get("async", [""])[0] in ("1", "true", "yes")
                wait_budget = 0.0 if async_mode else None
                return self.send_json(*AGENT_USAGE.get(force_refresh=refresh, wait_budget=wait_budget))
            if path == "/api/agent/settings":
                return self.send_json(200, AGENT_SETTINGS.get())
            if path == "/api/mcp":
                return self.send_json(200, MCP_SERVERS.list())
            if path == "/api/schedules":
                return self.send_json(200, {"schedules": _scheduler().list_schedules()})
            if path == "/api/catcam":
                return self.send_json(200, CATCAM.status())
            if path == "/api/catdetect/snaps":
                return self.send_json(
                    *list_catdetect_snaps(
                        cam=(qs.get("cam") or [None])[0],
                        limit=(qs.get("limit") or [None])[0],
                    )
                )
            if path.startswith("/api/catdetect/snaps/"):
                raw_name = path[len("/api/catdetect/snaps/"):]
                code, res = read_catdetect_snap(raw_name)
                if code != 200:
                    return self.send_json(code, res)
                return self.send_bytes(res, "image/jpeg", cache_control="public, max-age=86400")
            if path == "/api/agentview/state":
                return self.send_json(200, AGENTVIEW.status())
            if path == "/api/keyring":
                try:
                    return self.send_json(200, KEYRING.status())
                except Exception as e:
                    return self.send_json(502, {"error": f"keyring status failed: {type(e).__name__}"})
            if path == "/api/ota/trigger":
                return self.send_json(200, OTA_TRIGGER.get())
            if path.startswith("/api/ota/"):
                ota_name = path[len("/api/ota/"):]
                if ota_content_type(ota_name):
                    refresh = qs.get("refresh", [""])[0] in ("1", "true", "yes")
                    return self.send_ota_file(ota_name, refresh=refresh)
            if path == "/api/chat/messages":
                return self.send_json(*_request_chat_manager().handle_get_messages(qs))
            if path == "/api/chat/search":
                return self.send_json(*_request_chat_manager().handle_search(qs))
            if path == "/api/chat/events":
                return self.sse_chat()
            if path == "/api/chat/agent":
                return self.send_json(200, AGENT_SETTINGS.get())
            if path == "/api/chat/link-preview":
                return self.send_json(*link_preview_mod.handle_link_preview((qs.get("url") or [""])[0]))
            if path == "/api/chat/threads":
                return self.send_json(*_request_chat_manager().handle_get_threads(qs))
            if path == "/api/chat/t3-thread":
                return self.send_json(*_request_chat_manager().handle_t3_thread_peek(qs))
            if path == "/api/chat/pending-requests":
                return self.send_json(*_request_chat_manager().handle_get_pending_requests(qs))
            if path == "/api/chat/pending-input":
                return self.send_json(*_request_chat_manager().handle_get_pending_inputs(qs))
            if path == "/api/chat/queue":
                return self.send_json(*_request_chat_manager().handle_get_queue(qs))
            if path == "/api/chat/watch-thread":
                return self.send_json(*_chat_manager().handle_list_watched_threads())
            if path == "/api/browser-handoff/active":
                return self.send_json(*_browser_handoff().list_active())
            m = re.fullmatch(r"/api/browser-handoff/([A-Za-z0-9_-]{3,80})/stream", path)
            if m:
                return _browser_handoff().proxy_stream(m.group(1), self)
            m = re.fullmatch(r"/api/browser-handoff/([A-Za-z0-9_-]{3,80})/view", path)
            if m:
                ho_id = m.group(1)
                mgr = _browser_handoff()
                existing_vt = (
                    (self.headers.get("X-Handoff-Token") or "").strip()
                    or str((qs.get("ht") or [""])[0] or "").strip()
                )
                view_tok = existing_vt if (existing_vt and mgr.validate_view_token(existing_vt, ho_id)) else mgr.mint_view_token(ho_id)
                sess = mgr.get_cached(ho_id)
                if sess is None:
                    sc, sd = mgr.get_session(ho_id)
                    if sc == 200 and isinstance(sd, dict):
                        sess = sd
                html_doc = mgr.render_viewer_html(ho_id, view_tok, session=sess).encode("utf-8")
                return self.send_bytes(
                    html_doc,
                    "text/html; charset=utf-8",
                    extra=[
                        ("X-Content-Type-Options", "nosniff"),
                        ("X-Frame-Options", "DENY"),
                        ("Referrer-Policy", "no-referrer"),
                    ],
                    cache_control="no-store",
                )
            m = re.fullmatch(r"/api/browser-handoff/([A-Za-z0-9_-]{3,80})", path)
            if m and m.group(1) != "active":
                return self.send_json(*_browser_handoff().get_session(m.group(1)))
            m = re.fullmatch(r"/api/jellyfin/image/([^/]+)", path)
            if m:
                code, data_or_err, ctype, etag = jellyfin_proxy_image(
                    m.group(1),
                    image_type_name=(qs.get("type") or ["Primary"])[0],
                    series_id=(qs.get("seriesId") or [None])[0],
                    max_width=(qs.get("maxWidth") or [None])[0],
                    quality=(qs.get("quality") or [None])[0],
                    include_etag=True,
                    image_index=(qs.get("imageIndex") or [None])[0],
                )
                if code != 200:
                    return self.send_json(code, data_or_err)
                inm = self.headers.get("If-None-Match") or ""
                if etag and _etag_matches(inm, etag):
                    self.send_response(304)
                    self.send_header("ETag", etag)
                    self.send_header("Cache-Control", "public, max-age=86400")
                    self.send_header("X-Content-Type-Options", "nosniff")
                    self.send_header("Content-Length", "0")
                    self.end_headers()
                    return
                extra_hdrs = [("X-Content-Type-Options", "nosniff")]
                if etag:
                    extra_hdrs.append(("ETag", etag))
                return self.send_bytes(
                    data_or_err,
                    ctype,
                    extra=extra_hdrs,
                    cache_control="public, max-age=86400",
                )
            photo_ref = places_mod.match_photo_path(path)
            if photo_ref is not None:
                return self.send_logbook_photo(_places_service(), *photo_ref, qs)
            photo_ref = activities_mod.match_photo_path(path)
            if photo_ref is not None:
                return self.send_logbook_photo(_activities_service(), *photo_ref, qs)
            photo_ref = trips_mod.match_photo_path(path)
            if photo_ref is not None:
                return self.send_logbook_photo(_trips_service(), *photo_ref, qs)
            ticket_ref = trips_mod.match_ticket_file_path(path)
            if ticket_ref is not None:
                return self.send_ticket_file(*ticket_ref)
            thumb_place_id = places_mod.match_thumbnail_path(path)
            if thumb_place_id is not None:
                code, res = _places_service().thumbnail_file(thumb_place_id)
                if code != 200:
                    return self.send_json(code, res)
                data, ctype = res
                return self.send_bytes(data, ctype, extra=[("X-Content-Type-Options", "nosniff")],
                                       cache_control="private, max-age=604800")
            places_res = _places_service().route(method, path, None, qs)
            if places_res is not None:
                return self.send_json(*places_res)
            if path == movies_mod.POSTER_PATH:
                code, res = _movies_service().poster_file(qs)
                if code != 200:
                    return self.send_json(code, res)
                # TMDB never reuses a file name, so a poster can be kept for good.
                return self.send_bytes(res[0], res[1], extra=[("X-Content-Type-Options", "nosniff")],
                                       cache_control="private, max-age=31536000, immutable")
            movies_res = _movies_service().route(method, path, None, qs)
            if movies_res is not None:
                return self.send_json(*movies_res)
            activities_res = _activities_service().route(method, path, None, qs)
            if activities_res is not None:
                return self.send_json(*activities_res)
            trips_res = _trips_service().route(method, path, None, qs)
            if trips_res is not None:
                return self.send_json(*trips_res)
            if path == activities_mod.SUMMARY_PATH:
                return self.send_json(*activities_mod.scrapbook_summary(
                    _places_service(), _movies_service(), _activities_service()))
            pdf_job_id = jobs_mod.JobsService.match_pdf_path(path)
            if pdf_job_id is not None:
                return self.send_job_pdf(pdf_job_id, (qs.get("resume_id") or [None])[0], qs)
            r4 = route_round4_get(path, qs)
            if r4 is not None:
                return self.send_json(*r4)
        elif method == "POST":
            m = re.fullmatch(r"/api/hook/(radarr|sonarr|seerr|jellyfin)", path)
            if m: return self.hook(m.group(1))
            if path == "/api/apex/sync":
                return self.apex_sync()
            if path == "/api/chat/upload":
                ct = (self.headers.get("Content-Type") or "").split(";", 1)[0].strip().lower()
                if ct and ct != "application/json":
                    return self.chat_upload_binary(qs)
            upload_place_id = places_mod.match_photos_upload_path(path)
            if upload_place_id is not None:
                return self.logbook_photo_upload(_places_service(), upload_place_id)
            upload_activity_id = activities_mod.match_photos_upload_path(path)
            if upload_activity_id is not None:
                return self.logbook_photo_upload(_activities_service(), upload_activity_id)
            upload_trip_id = trips_mod.match_photos_upload_path(path)
            if upload_trip_id is not None:
                return self.logbook_photo_upload(_trips_service(), upload_trip_id)
            ticket_ref = trips_mod.match_ticket_file_path(path)
            if ticket_ref is not None:
                return self.ticket_file_upload(*ticket_ref)
            if path == trips_mod.PARSE_TICKET_PATH:
                return self.ticket_parse_upload()
            limit = {
                "/api/notify": 16 * 1024 * 1024,
                "/api/crash": 2 * 1024 * 1024,
                "/api/chat/upload": 22 * 1024 * 1024,
                "/api/apex/ops": 1024 * 1024,
                "/api/apex/ops/ack": 1024 * 1024,
                "/api/sms/ingest": 2 * 1024 * 1024,
            }.get(path, 64 * 1024)
            is_handoff_input = bool(re.fullmatch(r"/api/browser-handoff/[^/]+/input", path))
            try: b = self.body(limit)
            except ValueError as e:
                return self.send_json(400, {"error": "invalid request body" if (is_handoff_input or path in ("/api/keyring/unlock", "/api/chat/pending-input/answer", "/api/auth/change-password")) else str(e)})
            if path == "/api/jobs" or path.startswith("/api/jobs/"):
                jp_ok, jp_err = auth_users_mod.check_jobs_profile_access(principal, qs=qs, body=b, path=path)
                if not jp_ok:
                    return self.send_json(403, {"error": jp_err or "forbidden"})
            if path == "/api/auth/logout":
                code, res = _auth_users().logout(raw_token=active_session_token, session_id=principal.session_id)
                return self.send_json(code, res, extra_headers=self._clear_session_cookie_headers())
            if path == "/api/auth/change-password":
                cur_pw = b.get("current_password")
                new_pw = b.get("new_password")
                revoke_others = bool(b.get("revoke_other_sessions", False))
                b.clear()
                return self.send_json(
                    *_auth_users().change_password(
                        principal,
                        current_password=cur_pw,
                        new_password=new_pw,
                        revoke_other_sessions=revoke_others,
                    )
                )
            if path == "/api/auth/invites":
                if not principal.is_admin:
                    return self.send_json(403, {"error": "Forbidden: admin only"})
                pub = public_config()
                return self.send_json(
                    *_auth_users().create_invite(
                        b.get("username"),
                        ttl_hours=b.get("ttl_hours", auth_users_mod.DEFAULT_INVITE_TTL_HOURS),
                        public_api_url=pub.get("api_url") or DEFAULT_PUBLIC_API_URL,
                        cf_access_client_id=pub.get("cf_access_client_id") or "",
                        cf_access_client_secret=pub.get("cf_access_client_secret") or "",
                    )
                )
            m = re.fullmatch(r"/api/auth/users/([a-zA-Z0-9_-]{1,32})/revoke-sessions", path)
            if m:
                if not principal.is_admin:
                    return self.send_json(403, {"error": "Forbidden: admin only"})
                return self.send_json(*_auth_users().revoke_user_sessions(m.group(1)))
            m = re.fullmatch(r"/api/auth/users/([a-zA-Z0-9_-]{1,32})/enabled", path)
            if m:
                if not principal.is_admin:
                    return self.send_json(403, {"error": "Forbidden: admin only"})
                return self.send_json(*_auth_users().set_user_enabled(m.group(1), b.get("enabled")))
            if path == "/api/apex/ops":
                try:
                    op = APEX_SYNC.ops.enqueue(
                        str(b.get("type") or ""),
                        b.get("payload") if isinstance(b.get("payload"), dict) else {},
                        agent_name=b.get("agentName") or b.get("agent_name"),
                        op_id=b.get("opId") or b.get("op_id"),
                        batch_id=b.get("batchId") or b.get("batch_id"),
                        reason=b.get("reason"),
                        strict_exercise_match=bool(b.get("strictExerciseMatch", False)),
                    )
                    return self.send_json(200, {"ok": True, "op": op})
                except ValueError as e:
                    return self.send_json(400, {"error": str(e)})
            if path == "/api/apex/ops/ack":
                try:
                    res = APEX_SYNC.ops.ack_ops(b.get("acks"))
                    return self.send_json(200, res)
                except ValueError as e:
                    return self.send_json(400, {"error": str(e)})
            if path == "/api/apex/ops/cancel":
                ok, msg, op = APEX_SYNC.ops.cancel_op(str(b.get("opId") or b.get("op_id") or ""))
                return self.send_json(200 if ok else 400, {"ok": ok, "message": msg, "op": op})
            m = re.fullmatch(r"/api/services/([^/]+)/(start|stop|restart)", path)
            if m: return self.send_json(*service_action(m.group(1), m.group(2)))
            if path in ("/api/root/approve", "/api/root/deny"):
                op = path.rsplit("/", 1)[1]
                return self.send_json(*rootd_or_503({"op": op, "id": str(b.get("id", "")),
                                                     "device": str(b.get("device", "")),
                                                     "signature": str(b.get("signature", ""))}))
            if path == "/api/push/register":
                return self.send_json(*PUSH.register(
                    b.get("token"),
                    b.get("name"),
                    app=b.get("app"),
                    user_id=principal.user_id if principal is not None else None,
                ))
            if path == "/api/push/unregister":
                return self.send_json(200, {"ok": True, "removed": PUSH.unregister(str(b.get("token", "")))})
            if path == "/api/push/test":
                if not PUSH.configured(): return self.send_json(503, {"error": "FCM is not configured on the laptop"})
                only = b.get("token") or None
                if only and not PUSH.status(only)["registered"]:
                    return self.send_json(404, {"error": "this phone's token is not registered"})
                raw_app = b.get("app")
                test_target_app = None
                if raw_app is not None and str(raw_app).strip() != "":
                    test_target_app = _normalize_push_app(raw_app)
                    if test_target_app is None:
                        return self.send_json(400, {"error": "invalid app (must be pccontrol or watch)"})
                res = PUSH.send_all({"kind": "notify", "id": "test-" + secrets.token_hex(6),
                                     "title": "Test notification",
                                     "body": f"Push from {socket.gethostname()} works."}, True, 300, only,
                                    target_app=test_target_app)
                return self.send_json(200, {"sent": sum(r["ok"] for r in res), "results": res})
            if path == "/api/notify":
                img = None
                if b.get("image_b64"):
                    try: img = base64.b64decode(str(b["image_b64"]), validate=True)
                    except ValueError: return self.send_json(400, {"error": "image_b64 is not base64"})
                return self.send_json(*NOTIFY.send(str(b.get("category") or "other"), b.get("title"), b.get("body"),
                                                   img, b.get("link") or None,
                                                   b.get("cam"), b.get("ts")))
            if path == "/api/crash": return self.send_json(*CRASHES.store(b))
            if path == "/api/sms/ingest":
                code, res = _sms_store().handle_ingest(b)
                if code == 200 and int(res.get("inserted") or 0) > 0:
                    try:  # new bank SMS reach the Expenses queue in ~1 s, not on the next 5-min poll
                        _expenses_service().kick_sms()
                    except Exception as e:
                        print(f"expenses: sms kick failed: {type(e).__name__}", file=sys.stderr)
                return self.send_json(code, res)
            if path.startswith("/api/expenses/"):
                r_exp = _expenses_post(path, b)
                if r_exp is not None:
                    return self.send_json(*r_exp)
            if path == "/api/notify/settings": return self.send_json(*NOTIFY.update(b))
            if path == "/api/notify/test": return self.send_json(*NOTIFY.test(str(b.get("channel", ""))))
            if path == "/api/downloads/started":
                if b.get("hash") and b.get("title"): DOWNLOADS.remember(str(b["hash"]), str(b["title"]))
                if DOWNLOADS_PUBLISHER is not None:
                    DOWNLOADS_PUBLISHER.notify_activity(arm_seconds=60.0)
                return self.send_json(200, {"ok": True, "app": NOTIFY.live_kick(clip(b.get("source") or "", 20))})
            if path == "/api/vpn":
                if not isinstance(b.get("enabled"), bool):
                    return self.send_json(400, {"error": "enabled must be true or false"})
                try:
                    res = VPN.set_enabled(b["enabled"])
                    invalidate_health_cache()
                    return self.send_json(200, res)
                except Exception as e:
                    return self.send_json(502, {"error": clip(f"qBittorrent did not take the change: {e}", 240)})
            if path == "/api/agent":
                return self.send_json(*AGENT.switch(b.get("engine")))
            if path == "/api/agent/settings":
                return self.send_json(*AGENT_SETTINGS.update(b))
            if path == "/api/agent/reset":
                return self.send_json(*agent_reset())
            if path == "/api/mcp/refresh":
                return self.send_json(200, MCP_SERVERS.refresh())
            if path == "/api/mcp/toggle":
                try:
                    return self.send_json(200, MCP_SERVERS.toggle(b.get("name"), b.get("enabled")))
                except mcp_servers_mod.McpError as e:
                    return self.send_json(e.status, {"error": e.message})
            if path == "/api/catcam":
                return self.send_json(*CATCAM.set_enabled(b.get("enabled")))
            if path == "/api/agentview/toggle":
                return self.send_json(*AGENTVIEW.toggle(b.get("enabled")))
            if path == "/api/keyring/unlock":
                pw = b.get("password")
                b.clear()
                return self.send_json(*KEYRING.unlock(pw))
            if path == "/api/enroll":
                return self.send_json(*rootd_or_503({"op": "enroll_request", "name": str(b.get("name", "phone")),
                                                     "pubkey": str(b.get("pubkey", ""))}))
            if path == "/api/ota/trigger":
                return self.send_json(*OTA_TRIGGER.trigger(b))
            if path == "/api/chat/upload":
                return self.send_json(*_request_chat_manager().handle_upload(b))
            if path == "/api/chat/send":
                return self.send_json(*_request_chat_manager().handle_send(b))
            if path == "/api/chat/steer":
                return self.send_json(*_request_chat_manager().handle_steer(b))
            if path == "/api/chat/queued/delete":
                return self.send_json(*_request_chat_manager().handle_delete_queued(b))
            chat_reaction = re.fullmatch(r"/api/chat/messages/([A-Za-z0-9_-]+)/reaction", path)
            if chat_reaction:
                return self.send_json(*_request_chat_manager().handle_message_reaction(chat_reaction.group(1), b))
            if path == "/api/chat/push":
                return self.send_json(*_chat_manager().handle_push(b))
            if path == "/api/chat/wake":
                return self.send_json(*_chat_manager().handle_wake(b))
            if path == "/api/chat/watch-thread":
                return self.send_json(*_chat_manager().handle_watch_thread(b))
            if path == "/api/chat/new":
                return self.send_json(*_request_chat_manager().handle_new(b))
            if path in ("/api/chat/threads/stop", "/api/chat/threads/unwatch"):
                return self.send_json(*_request_chat_manager().handle_thread_action(b, unwatch=path.endswith("/unwatch")))
            if path == "/api/chat/threads/clear-recent":
                return self.send_json(*_request_chat_manager().handle_clear_recent())
            if path == "/api/chat/stop":
                return self.send_json(*_request_chat_manager().handle_stop(b))
            if path == "/api/chat/prewarm":
                return self.send_json(*_request_chat_manager().handle_prewarm(b))
            if path == "/api/chat/agent":
                return self.send_json(*AGENT_SETTINGS.update(b))
            if path == "/api/chat/agent/switch":
                return self.send_json(*AGENT.switch(b.get("engine")))
            if path == "/api/chat/pending-requests/respond":
                return self.send_json(*_request_chat_manager().handle_respond_pending_request(b))
            if path == "/api/chat/pending-input/answer":
                return self.send_json(*_request_chat_manager().handle_answer_pending_input(b))
            if path == "/api/chat/queue/action":
                return self.send_json(*_request_chat_manager().handle_queue_action(b))
            if path == "/api/local/browser-handoff/notify":
                return self.send_json(*_browser_handoff().handle_notify(b))
            m = re.fullmatch(r"/api/browser-handoff/([A-Za-z0-9_-]{3,80})/input", path)
            if m:
                try:
                    code_ho, res_ho = _browser_handoff().send_input(m.group(1), b)
                finally:
                    if isinstance(b, dict):
                        b.clear()
                return self.send_json(code_ho, res_ho)
            m = re.fullmatch(r"/api/browser-handoff/([A-Za-z0-9_-]{3,80})/complete", path)
            if m:
                return self.send_json(*_browser_handoff().complete_session(m.group(1), b))
            if path == "/api/schedules":
                try:
                    sched = _scheduler().create_schedule(b)
                    return self.send_json(201, {"ok": True, "schedule": sched})
                except scheduler_mod.ScheduleError as e:
                    return self.send_json(e.status, {"error": e.message})
            places_res = _places_service().route("POST", path, b, qs)
            if places_res is not None:
                return self.send_json(*places_res)
            movies_res = _movies_service().route("POST", path, b, qs)
            if movies_res is not None:
                return self.send_json(*movies_res)
            activities_res = _activities_service().route("POST", path, b, qs)
            if activities_res is not None:
                return self.send_json(*activities_res)
            trips_res = _trips_service().route("POST", path, b, qs)
            if trips_res is not None:
                return self.send_json(*trips_res)
            r4 = route_round4_post(path, b, qs)
            if r4 is not None:
                return self.send_json(*r4)
        elif method in ("PUT", "PATCH"):
            try:
                b = self.body(64 * 1024)
            except ValueError as e:
                return self.send_json(400, {"error": str(e)})
            if path == "/api/jobs" or path.startswith("/api/jobs/"):
                jp_ok, jp_err = auth_users_mod.check_jobs_profile_access(principal, qs=qs, body=b, path=path)
                if not jp_ok:
                    return self.send_json(403, {"error": jp_err or "forbidden"})
            places_res = _places_service().route(method, path, b, qs)
            if places_res is not None:
                return self.send_json(*places_res)
            movies_res = _movies_service().route(method, path, b, qs)
            if movies_res is not None:
                return self.send_json(*movies_res)
            activities_res = _activities_service().route(method, path, b, qs)
            if activities_res is not None:
                return self.send_json(*activities_res)
            trips_res = _trips_service().route(method, path, b, qs)
            if trips_res is not None:
                return self.send_json(*trips_res)
            if method == "PATCH":
                m = re.fullmatch(r"/api/schedules/([A-Za-z0-9_-]{1,64})", path)
                if m:
                    try:
                        sched = _scheduler().update_schedule(m.group(1), b)
                        return self.send_json(200, {"ok": True, "schedule": sched})
                    except scheduler_mod.ScheduleError as e:
                        return self.send_json(e.status, {"error": e.message})
        if method == "DELETE":
            chat_message = re.fullmatch(r"/api/chat/messages/([A-Za-z0-9_-]+)", path)
            if chat_message:
                return self.send_json(*_request_chat_manager().handle_delete_message(chat_message.group(1)))
            places_res = _places_service().route("DELETE", path, None, qs)
            if places_res is not None:
                return self.send_json(*places_res)
            movies_res = _movies_service().route("DELETE", path, None, qs)
            if movies_res is not None:
                return self.send_json(*movies_res)
            activities_res = _activities_service().route("DELETE", path, None, qs)
            if activities_res is not None:
                return self.send_json(*activities_res)
            trips_res = _trips_service().route("DELETE", path, None, qs)
            if trips_res is not None:
                return self.send_json(*trips_res)
            if path == "/api/chat/watch-thread":
                try:
                    b = self.body(64 * 1024)
                except ValueError as e:
                    return self.send_json(400, {"error": str(e)})
                return self.send_json(*_chat_manager().handle_unwatch_thread(b, qs=qs))
            m = re.fullmatch(r"/api/auth/invites/([A-Za-z0-9_-]{1,64})", path)
            if m:
                if not principal.is_admin:
                    return self.send_json(403, {"error": "Forbidden: admin only"})
                return self.send_json(*_auth_users().revoke_invite(m.group(1)))
            m = re.fullmatch(r"/api/schedules/([A-Za-z0-9_-]{1,64})", path)
            if m:
                try:
                    return self.send_json(200, _scheduler().delete_schedule(m.group(1)))
                except scheduler_mod.ScheduleError as e:
                    return self.send_json(e.status, {"error": e.message})
            m = re.fullmatch(r"/api/watch/transcode/([A-Za-z0-9_-]{1,80})", path)
            if m:
                return self.send_json(*_watch_service().transcoder_delete_job(m.group(1)))
        return self.send_json(404, {"error": "not found"})

    def send_file_ranged(self, abs_path, ctype, size, etag, extra=(), cache_control="no-store"):
        """Stream a file from disk with ETag/304 and single-range `206 Partial Content` support.

        Reads in 256 KB chunks so large chat videos never sit in memory, and treats client
        disconnects (ExoPlayer aborts the old request on every seek) as normal.
        """
        inm = self.headers.get("If-None-Match") or ""
        if inm and _etag_matches(inm, etag):
            self.send_response(304)
            self.send_header("ETag", etag)
            self.send_header("Cache-Control", cache_control)
            self.send_header("X-Content-Type-Options", "nosniff")
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        rng_header = self.headers.get("Range")
        if_range = (self.headers.get("If-Range") or "").strip()
        if rng_header and if_range and if_range != etag and if_range != f"W/{etag}":
            rng_header = None  # validator mismatch: send the whole representation
        rng = chat_mod._chat_video.parse_byte_range(rng_header, size)
        if rng == "unsatisfiable":
            self.send_response(416)
            self.send_header("Content-Range", f"bytes */{size}")
            self.send_header("Accept-Ranges", "bytes")
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        if rng is None:
            start, end, status = 0, size - 1, 200
        else:
            start, end = rng
            status = 206
        length = max(0, end - start + 1)
        try:
            f = open(abs_path, "rb")
        except OSError:
            return self.send_json(404, {"error": "attachment not found"})
        with f:
            self.send_response(status)
            self.send_header("Content-Type", ctype)
            self.send_header("Content-Length", str(length))
            self.send_header("Accept-Ranges", "bytes")
            if status == 206:
                self.send_header("Content-Range", f"bytes {start}-{end}/{size}")
            self.send_header("ETag", etag)
            self.send_header("Cache-Control", cache_control)
            for k, v in extra:
                self.send_header(k, v)
            self.end_headers()
            if self.command == "HEAD" or length <= 0:
                return
            try:
                f.seek(start)
                remaining = length
                while remaining > 0:
                    chunk = f.read(min(256 * 1024, remaining))
                    if not chunk:
                        break
                    self.wfile.write(chunk)
                    remaining -= len(chunk)
            except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError, TimeoutError, OSError):
                self.close_connection = True
                return
            if remaining > 0:
                # File shrank mid-stream; the declared length can't be honoured on this socket.
                self.close_connection = True

    def send_bytes(self, data, ctype, extra=(), cache_control="no-store"):
        self.send_response(200)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", cache_control)
        for k, v in extra: self.send_header(k, v)
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(data)

    def send_job_pdf(self, job_id, resume_id, qs=None):
        """GET /pc/api/jobs/<id>/pdf[?profile=]: tailored PDF, realpath-confined to that profile's resumes dir."""
        code, res = _jobs_service().pdf_file(job_id, resume_id, qs)
        if code != 200:
            return self.send_json(code, res)
        pdf_path, filename = res
        try:
            with open(pdf_path, "rb") as f:
                data = f.read(jobs_mod.MAX_PDF_BYTES + 1)
        except OSError:
            return self.send_json(500, {"error": "failed to read tailored PDF"})
        if len(data) > jobs_mod.MAX_PDF_BYTES:
            return self.send_json(413, {"error": "PDF too large"})
        safe_name = re.sub(r"[^A-Za-z0-9._-]", "_", filename)[:120] or "resume.pdf"
        return self.send_bytes(
            data,
            "application/pdf",
            extra=(
                ("Content-Disposition", f'inline; filename="{safe_name}"'),
                ("X-Content-Type-Options", "nosniff"),
            ),
            cache_control="private, no-store",
        )

    def send_watch_web(self, raw_path, query="", head_only=False):
        """Serve the built Watch + Projector Remote SPA from web/dist/ with SPA fallback."""
        if _has_path_traversal(raw_path):
            return self.send_json(400, {"error": "invalid watch web path"})

        if raw_path == "/pc/watch":
            loc = "/pc/watch/" + (f"?{query}" if query else "")
            self.send_response(301)
            self.send_header("Location", loc)
            self.send_header("Cache-Control", "no-cache")
            self.send_header("Content-Length", "0")
            self.end_headers()
            return

        dist_root = _watch_web_dist_dir()
        rel_raw = raw_path[len("/pc/watch/"):]
        rel = urllib.parse.unquote(rel_raw).lstrip("/")
        if "\\" in rel or "\x00" in rel or any(seg == ".." for seg in rel.split("/")):
            return self.send_json(400, {"error": "invalid watch web path"})

        index_path = os.path.realpath(os.path.join(dist_root, "index.html"))
        target_path = None
        cache_control = "no-cache"

        if not rel or rel == "index.html":
            target_path = index_path
            cache_control = "no-cache"
        else:
            cand = os.path.realpath(os.path.join(dist_root, rel))
            try:
                within = os.path.commonpath([cand, dist_root]) == dist_root
            except ValueError:
                within = False
            if not within:
                return self.send_json(403, {"error": "forbidden watch web path"})

            if os.path.isfile(cand):
                target_path = cand
                if rel.startswith("assets/"):
                    cache_control = "public, max-age=31536000, immutable"
                else:
                    cache_control = "public, max-age=3600"
            else:
                ext = os.path.splitext(rel)[1].lower()
                if rel.startswith("assets/") or ext in _WATCH_WEB_STATIC_EXTS:
                    return self.send_json(404, {"error": "watch web asset not found"})
                # Client-side SPA route fallback
                target_path = index_path
                cache_control = "no-cache"

        try:
            within_final = os.path.commonpath([target_path, dist_root]) == dist_root
        except ValueError:
            within_final = False
        if not within_final or not os.path.isfile(target_path):
            return self.send_json(503, {"error": "Watch web app is not built yet"})

        try:
            with open(target_path, "rb") as f:
                data = f.read()
        except OSError:
            return self.send_json(500, {"error": "failed to read watch web asset"})
        if target_path == index_path:
            data = inject_link_preview(data, _link_preview_key(rel, self.headers), _public_origin(self.headers))

        ctype = _watch_web_mime_type(target_path)
        compressible = any(ctype.startswith(p) for p in _WATCH_WEB_COMPRESSIBLE_PREFIXES)
        use_gzip = (
            compressible
            and len(data) >= 512
            and _accepts_gzip(self.headers.get("Accept-Encoding") or "")
        )
        if use_gzip:
            data = gzip.compress(data, compresslevel=5)

        self.send_response(200)
        self.send_header("Content-Type", ctype)
        self.send_header("Cache-Control", cache_control)
        self.send_header("X-Content-Type-Options", "nosniff")
        if use_gzip:
            self.send_header("Content-Encoding", "gzip")
            self.send_header("Vary", "Accept-Encoding")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        if not head_only:
            self.wfile.write(data)

    def apex_sync(self):
        """Accept raw SQLite DB snapshot upload from the Apex fitness app."""
        raw_cl = self.headers.get("Content-Length")
        if raw_cl is None:
            return self.send_json(400, {"error": "missing Content-Length"})
        try:
            n = int(raw_cl)
        except ValueError:
            return self.send_json(400, {"error": "invalid Content-Length"})
        if n < 0:
            return self.send_json(400, {"error": "invalid Content-Length"})
        if n > APEX_MAX_UPLOAD_BYTES:
            if n <= 256 * 1024:
                self.rfile.read(n)
            else:
                self.close_connection = True
            return self.send_json(413, {"error": "payload too large"})
        client_time = (self.headers.get("X-Apex-Client-Time") or "").strip() or None
        app_version = (self.headers.get("X-Apex-App-Version") or "").strip() or None
        content_encoding = self.headers.get("Content-Encoding")
        code, payload, drained = APEX_SYNC.ingest_stream(
            self.rfile,
            n,
            client_time=client_time,
            app_version=app_version,
            content_encoding=content_encoding,
        )
        if not drained:
            self.close_connection = True
        return self.send_json(code, payload)

    def hook(self, source):
        """Webhook ingest for Radarr/Sonarr/Seerr/Jellyfin. Needs the shared secret on top of the usual local check."""
        if not hook_authorized(self.headers, hook_secret()):
            n = int(self.headers.get("Content-Length") or 0)
            if 0 < n <= 1024 * 1024: self.rfile.read(n)
            return self.send_json(401, {"error": "bad or missing webhook secret"})
        try: p = self.body(1024 * 1024)
        except ValueError as e: return self.send_json(400, {"error": str(e)})
        if source == "jellyfin":
            return self.send_json(*_handle_jellyfin_hook(p))
        n = map_hook(source, p)
        if source in ("radarr", "sonarr") and p.get("eventType") == "Grab":
            # the torrent hash -> the movie/show title for the live progress notification, then wake the phone
            if n and n.get("name"): DOWNLOADS.remember(str(p.get("downloadId") or ""), n["name"])
            if DOWNLOADS_PUBLISHER is not None:
                DOWNLOADS_PUBLISHER.notify_activity(arm_seconds=90.0)
            if STALLED_CLEANER is not None:
                STALLED_CLEANER.on_grab()
            NOTIFY.live_kick(source)
            space_check(source, p)
        if source in ("radarr", "sonarr") and p.get("eventType") == "Download":
            if DOWNLOADS_PUBLISHER is not None:
                DOWNLOADS_PUBLISHER.notify_activity(arm_seconds=30.0)
            if STALLED_CLEANER is not None:
                STALLED_CLEANER.on_download()
            if SEEDING_MGR is not None:
                SEEDING_MGR.notify_event()
            if AUTO_SUBSYNC is not None:
                AUTO_SUBSYNC.enqueue_from_arr_webhook(source, p)
            return self.send_json(200, {"ok": True, "ignored": True})
        if not n: return self.send_json(200, {"ok": True, "ignored": True})
        img = NOTIFY.fetch_poster(n["image_url"]) if n.get("image_url") else None
        return self.send_json(*NOTIFY.send(n["category"], n["title"], n["body"], img, n.get("link")))

    def send_ota_file(self, filename, refresh=False):
        ctype = ota_content_type(filename)
        if not ctype:
            return self.send_json(404, {"error": f"no OTA resource {filename}"})
        if filename in OTA_MANIFEST_FILES:
            code, payload = OTA_PROXY.fetch_manifest(filename, refresh=refresh)
            if code != 200:
                return self.send_json(code, payload)
            return self.send_bytes(payload, ctype)
        code, resp_or_err = OTA_PROXY.open_stream(filename)
        if code != 200:
            return self.send_json(code, resp_or_err)
        try:
            with resp_or_err as resp:
                clen = resp.headers.get("Content-Length") if hasattr(resp, "headers") and resp.headers else None
                self.send_response(200)
                self.send_header("Content-Type", ctype)
                if clen and str(clen).isdigit():
                    self.send_header("Content-Length", str(clen))
                if filename == "apk/pc-control.apk":
                    self.send_header("Content-Disposition", 'attachment; filename="pc-control.apk"')
                self.send_header("Cache-Control", "no-store")
                self.end_headers()
                while True:
                    chunk = resp.read(256 * 1024)
                    if not chunk:
                        break
                    self.wfile.write(chunk)
        except (BrokenPipeError, ConnectionResetError):
            pass

    def send_watch_apk(self, refresh=False):
        rel = RELEASE_CATALOG.get_latest("watch", refresh=refresh, blocking=True)
        if not rel or not rel.get("apk_url"):
            return self.send_json(404, {"error": "no Watch APK release found"})
        try:
            resp = OTA_PROXY._open(rel["apk_url"], 30)
        except urllib.error.HTTPError as e:
            code = 404 if e.code == 404 else 502
            return self.send_json(code, {"error": f"upstream GitHub returned HTTP {e.code} for {WATCH_APK_ASSET_NAME}"})
        except (OSError, ValueError) as e:
            return self.send_json(502, {"error": clip(f"upstream GitHub fetch failed for {WATCH_APK_ASSET_NAME}: {type(e).__name__}: {e}", 240)})
        try:
            with resp:
                clen = resp.headers.get("Content-Length") if hasattr(resp, "headers") and resp.headers else None
                self.send_response(200)
                self.send_header("Content-Type", "application/vnd.android.package-archive")
                if clen and str(clen).isdigit():
                    self.send_header("Content-Length", str(clen))
                self.send_header("Content-Disposition", f'attachment; filename="{WATCH_APK_ASSET_NAME}"')
                self.send_header("Cache-Control", "no-store")
                self.end_headers()
                while True:
                    chunk = resp.read(256 * 1024)
                    if not chunk:
                        break
                    self.wfile.write(chunk)
        except (BrokenPipeError, ConnectionResetError):
            pass

    def send_apk(self):
        p = os.path.join(DATA_DIR, "app.apk")
        if not os.path.exists(p): return self.send_json(404, {"error": "no APK built yet"})
        meta = apk_info() or {}
        size = os.path.getsize(p)
        self.send_response(200)
        self.send_header("Content-Type", "application/vnd.android.package-archive")
        self.send_header("Content-Length", str(size))
        self.send_header("Content-Disposition",
                         f'attachment; filename="pc-control-{meta.get("versionName", "latest")}.apk"')
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        with open(p, "rb") as f:
            while chunk := f.read(256 * 1024): self.wfile.write(chunk)

    def _enable_sse_nodelay(self):
        sock = getattr(self, "connection", None)
        if sock is not None:
            try:
                sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            except OSError:
                pass

    def sse(self):
        q = HUB.subscribe()
        try:
            self._enable_sse_nodelay()
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream")
            self.send_header("Cache-Control", "no-store")
            self.send_header("X-Accel-Buffering", "no")
            self.send_header("Connection", "keep-alive")
            self.end_headers()
            self.close_connection = True
            pending = []
            st = rootd_state()["state"]
            if st == "ok":
                try: pending = [r for r in rootd_call({"op": "list"}, 5).get("requests", [])
                                if r["status"] in ("pending", "running")]
                except OSError: st = "down"
            self.write_event("hello", {"rootd": st, "pending": pending, "ota_trigger": OTA_TRIGGER.get(), "browser_handoffs": _browser_handoff().list_active_cached(), "ts": int(time.time())})
            self.wfile.write(b"retry: 3000\n\n"); self.wfile.flush()
            while True:
                try:
                    msg = q.get(timeout=SSE_KEEPALIVE_SEC)
                except queue.Empty:
                    self.wfile.write(b": keepalive\n\n")
                    self.wfile.flush()
                    continue
                if msg is None: break
                self.write_event(*msg)
        except (BrokenPipeError, ConnectionResetError, OSError):
            pass
        finally:
            HUB.unsubscribe(q)

    def sse_stream(self, qs, principal=None):
        """Unified multiplexed SSE endpoint: GET /pc/api/stream?topics=services,downloads,space_jobs,..."""
        _ensure_event_bus_wired()
        raw_topics = qs.get("topics") or []
        topics = event_bus_mod.parse_topics(raw_topics)
        want_procs = (qs.get("procs") or ["0"])[0].strip().lower() in ("1", "true", "yes")
        if want_procs and "vitals" in topics and "vitals_procs" not in topics:
            topics = ["vitals_procs" if t == "vitals" else t for t in topics]
        if not topics:
            return self.send_json(400, {"error": "at least one valid topic is required"})

        if principal is not None and not principal.is_admin:
            topics = auth_users_mod.filter_sse_topics_for_principal(principal, topics)
            if not topics:
                return self.send_json(403, {"error": "Forbidden: requested SSE topics are not permitted"})

        qparams = {k: (v[0] if isinstance(v, list) and v else v) for k, v in qs.items()}
        sub_id, q, resolved = EVENT_BUS.subscribe(topics, query_params=qparams)
        try:
            self._enable_sse_nodelay()
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream")
            self.send_header("Cache-Control", "no-store")
            self.send_header("X-Accel-Buffering", "no")
            self.send_header("Connection", "keep-alive")
            self.end_headers()
            self.close_connection = True
            self.write_event("connected", {"topics": resolved, "ts": int(time.time())})
            self.wfile.write(b"retry: 3000\n\n")
            self.wfile.flush()
            for ev_name, ev_data in EVENT_BUS.collect_initial_snapshots(resolved, query_params=qparams):
                self.write_event(ev_name, ev_data)
            while True:
                try:
                    msg = q.get(timeout=SSE_KEEPALIVE_SEC)
                except queue.Empty:
                    self.wfile.write(b": keepalive\n\n")
                    self.wfile.flush()
                    continue
                if msg is None:
                    break
                ev_name, ev_data = msg
                if (
                    principal is not None
                    and not principal.is_admin
                    and ev_name == "jobs"
                    and isinstance(ev_data, dict)
                    and ev_data.get("profile")
                    and str(ev_data.get("profile")).strip().lower() != principal.job_profile.strip().lower()
                ):
                    continue
                self.write_event(ev_name, ev_data)
        except (BrokenPipeError, ConnectionResetError, OSError):
            pass
        finally:
            EVENT_BUS.unsubscribe(sub_id)

    def sse_space_jobs(self):
        mgr = _gdrive_offload_manager()
        q = mgr.subscribe()
        try:
            self._enable_sse_nodelay()
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream")
            self.send_header("Cache-Control", "no-store")
            self.send_header("X-Accel-Buffering", "no")
            self.send_header("Connection", "keep-alive")
            self.end_headers()
            self.close_connection = True
            self.write_event("snapshot", {"jobs": mgr.snapshot_jobs(), "ts": int(time.time())})
            self.wfile.write(b"retry: 3000\n\n")
            self.wfile.flush()
            while True:
                try:
                    msg = q.get(timeout=SSE_KEEPALIVE_SEC)
                except queue.Empty:
                    self.wfile.write(b": keepalive\n\n")
                    self.wfile.flush()
                    continue
                if msg is None:
                    break
                self.write_event(*msg)
        except (BrokenPipeError, ConnectionResetError, OSError):
            pass
        finally:
            mgr.unsubscribe(q)

    def send_logbook_photo(self, svc, entry_id, photo_id, qs):
        """GET /pc/api/(places|activities)/<id>/photos/<photo_id>[?thumb=1]: re-encoded WebP, private + immutable per id."""
        thumb = str((qs.get("thumb") or [""])[0]).strip().lower() in ("1", "true", "yes")
        code, res = svc.photo_file(entry_id, photo_id, thumb=thumb)
        if code != 200:
            return self.send_json(code, res)
        data, ctype, etag = res
        cache = "private, max-age=86400"
        if _etag_matches(self.headers.get("If-None-Match") or "", etag):
            self.send_response(304)
            self.send_header("ETag", etag)
            self.send_header("Cache-Control", cache)
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        return self.send_bytes(data, ctype, extra=[("ETag", etag), ("X-Content-Type-Options", "nosniff")],
                               cache_control=cache)

    def logbook_photo_upload(self, svc, entry_id):
        """POST /pc/api/(places|activities)/<id>/photos as multipart/form-data (1..10 `file` parts + `caption`)."""
        ctype = self.headers.get("Content-Type") or ""
        raw_cl = self.headers.get("Content-Length")
        try:
            n = int(raw_cl) if raw_cl is not None else -1
        except ValueError:
            n = -1
        if n < 0:
            return self.send_json(411, {"error": "Content-Length is required"})
        if n > places_mod.MAX_UPLOAD_BODY:
            self.close_connection = True
            return self.send_json(413, {"error": "upload is too large (10 photos, 15 MB each)"})
        body = self.rfile.read(n) if n else b""
        if len(body) != n:
            self.close_connection = True
            return self.send_json(400, {"error": "upload was cut short"})
        try:
            parts = places_mod.parse_multipart(ctype, body)
            del body
            return self.send_json(*svc.upload_photos(entry_id, parts))
        except places_mod.PlacesError as e:
            return self.send_json(e.status, {"error": e.message})
        except sqlite3.Error as e:
            return self.send_json(500, {"error": f"photo database error: {type(e).__name__}"})

    def send_ticket_file(self, trip_id, ticket_id):
        """GET /pc/api/trips/<id>/tickets/<ticket>/file: the attached PDF or image, private and sandboxed."""
        code, res = _trips_service().ticket_file(trip_id, ticket_id)
        if code != 200:
            return self.send_json(code, res)
        data, ctype, name, etag = res
        cache = "private, max-age=86400"
        if _etag_matches(self.headers.get("If-None-Match") or "", etag):
            self.send_response(304)
            self.send_header("ETag", etag)
            self.send_header("Cache-Control", cache)
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        return self.send_bytes(data, ctype, extra=[
            ("ETag", etag), ("X-Content-Type-Options", "nosniff"),
            ("Content-Disposition", trips_mod.content_disposition(name)),
            ("Content-Security-Policy", "sandbox; default-src 'none'; img-src 'self' data:; style-src 'unsafe-inline'"),
        ], cache_control=cache)

    def _read_ticket_body(self):
        """The request body of a ticket attachment upload (15 MB at most), or None after sending the error."""
        raw_cl = self.headers.get("Content-Length")
        try:
            n = int(raw_cl) if raw_cl is not None else -1
        except ValueError:
            n = -1
        if n < 0:
            self.send_json(411, {"error": "Content-Length is required"})
            return None
        if n > trips_mod.MAX_FILE_UPLOAD_BODY:
            self.close_connection = True
            self.send_json(413, {"error": "attachment is too large (15 MB at most)"})
            return None
        body = self.rfile.read(n) if n else b""
        if len(body) != n:
            self.close_connection = True
            self.send_json(400, {"error": "upload was cut short"})
            return None
        return body

    def ticket_file_upload(self, trip_id, ticket_id):
        """POST /pc/api/trips/<id>/tickets/<ticket>/file as multipart/form-data (one `file` part, PDF or image)."""
        body = self._read_ticket_body()
        if body is None:
            return
        try:
            parts = places_mod.parse_multipart(self.headers.get("Content-Type") or "", body)
        except places_mod.PlacesError as e:
            return self.send_json(e.status, {"error": e.message})
        del body
        return self.send_json(*_trips_service().upload_ticket_file(trip_id, ticket_id, parts))

    def ticket_parse_upload(self):
        """POST /pc/api/trips/parse-ticket: a PDF or image (multipart `file` part, or the raw body) → ticket fields."""
        body = self._read_ticket_body()
        if body is None:
            return
        ctype = self.headers.get("Content-Type") or ""
        if ctype.split(";", 1)[0].strip().lower() == "multipart/form-data":
            try:
                parts = places_mod.parse_multipart(ctype, body)
            except places_mod.PlacesError as e:
                return self.send_json(e.status, {"error": e.message})
        else:
            name = (self.headers.get("X-Filename") or "").strip()[:200] or None
            parts = [places_mod.UploadPart("file", name, ctype, body)]
        del body
        return self.send_json(*_trips_service().parse_ticket(parts))

    def chat_upload_binary(self, qs):
        """Accept raw binary attachment upload without base64/JSON wrapping overhead."""
        raw_cl = self.headers.get("Content-Length")
        if raw_cl is None:
            return self.send_json(400, {"error": "missing Content-Length"})
        try:
            n = int(raw_cl)
        except ValueError:
            return self.send_json(400, {"error": "invalid Content-Length"})
        if n <= 0:
            return self.send_json(400, {"error": "attachment is empty"})
        if n > chat_mod.MAX_ATTACHMENT_BYTES:
            return self.send_json(413, {"error": "attachment exceeds 15 MB limit"})
        data = self.rfile.read(n)
        raw_name = (
            self.headers.get("X-Filename")
            or (qs.get("name") or [""])[0]
            or "attachment"
        )
        try:
            name = urllib.parse.unquote(raw_name)
        except Exception:
            name = raw_name
        raw_mime = (
            self.headers.get("X-Mime-Type")
            or (qs.get("mime_type") or [""])[0]
            or (self.headers.get("Content-Type") or "").split(";", 1)[0].strip()
        )
        return self.send_json(*_request_chat_manager().handle_upload_binary(data, name=name, mime_type=raw_mime))

    def _format_sse_frame(self, event, data, event_id=None, mgr=None):
        if mgr is not None and event_id is not None and hasattr(mgr, "encode_sse_frame"):
            return mgr.encode_sse_frame(event_id, event, data)
        prefix = f"id: {event_id}\n" if event_id is not None else ""
        return f"{prefix}event: {event}\ndata: {json.dumps(data, ensure_ascii=False, separators=(',', ':'))}\n\n".encode("utf-8", errors="replace")

    def sse_chat(self):
        mgr = _request_chat_manager()
        u = urllib.parse.urlsplit(self.path)
        qs = urllib.parse.parse_qs(u.query)
        raw_last_id = (
            self.headers.get("Last-Event-ID")
            or (qs.get("last_event_id") or [""])[0]
            or ""
        ).strip()
        last_event_id = None
        if raw_last_id:
            try:
                last_event_id = int(raw_last_id)
            except ValueError:
                last_event_id = None
        raw_server_id = (
            self.headers.get("X-Chat-Server-ID")
            or (qs.get("server_id") or [""])[0]
            or ""
        ).strip() or None
        if hasattr(mgr, "subscribe_with_replay"):
            if raw_server_id is not None and chat_mod._callback_accepts_kwarg(mgr.subscribe_with_replay, "server_id"):
                q, replay, replay_gap, current_seq = mgr.subscribe_with_replay(last_event_id, server_id=raw_server_id)
            else:
                q, replay, replay_gap, current_seq = mgr.subscribe_with_replay(last_event_id)
        else:
            q = mgr.subscribe()
            replay, replay_gap, current_seq = [], False, None
        try:
            self._enable_sse_nodelay()
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream")
            self.send_header("Cache-Control", "no-store")
            self.send_header("X-Accel-Buffering", "no")
            self.send_header("Connection", "keep-alive")
            self.end_headers()
            self.close_connection = True
            snap = mgr.snapshot_state()
            snap["last_event_id"] = current_seq
            snap["replay_gap"] = replay_gap
            init_buf = bytearray()
            init_buf.extend(self._format_sse_frame("snapshot", snap, event_id=current_seq))
            init_buf.extend(b"retry: 2000\n\n")
            for ev_id, ev_name, ev_data in replay:
                init_buf.extend(self._format_sse_frame(ev_name, ev_data, event_id=ev_id, mgr=mgr))
            self.wfile.write(init_buf)
            self.wfile.flush()
            while True:
                try:
                    msg = q.get(timeout=SSE_KEEPALIVE_SEC)
                except queue.Empty:
                    self.wfile.write(b": keepalive\n\n")
                    self.wfile.flush()
                    continue
                if msg is None:
                    break
                batch = bytearray()
                stop_after = False
                while True:
                    if len(msg) == 3:
                        ev_id, ev_name, ev_data = msg
                        batch.extend(self._format_sse_frame(ev_name, ev_data, event_id=ev_id, mgr=mgr))
                    else:
                        batch.extend(self._format_sse_frame(msg[0], msg[1]))
                    try:
                        nxt = q.get_nowait()
                    except queue.Empty:
                        break
                    if nxt is None:
                        stop_after = True
                        break
                    msg = nxt
                self.wfile.write(batch)
                self.wfile.flush()
                if stop_after:
                    break
        except (BrokenPipeError, ConnectionResetError, OSError):
            pass
        finally:
            mgr.unsubscribe(q)

    def sse_tv_session(self, qs):
        session_id = (qs.get("sessionId") or [None])[0]
        device_name = (qs.get("deviceName") or [None])[0]
        hub = _tv_session_hub()
        q = hub.subscribe(session_id=session_id, device_name=device_name)
        try:
            self._enable_sse_nodelay()
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream")
            self.send_header("Cache-Control", "no-store")
            self.send_header("X-Accel-Buffering", "no")
            self.send_header("Connection", "keep-alive")
            self.end_headers()
            self.close_connection = True
            try:
                key = _jellyfin_api_key()
                sessions = _jellyfin_get_sessions(key, timeout=8)
                initial_session = _jellyfin_build_tv_session_payload(
                    sessions,
                    device_name=device_name,
                    session_id=session_id,
                )
                initial_devices = _jellyfin_build_devices_payload(sessions)["devices"]
                self.write_event("session", {"session": initial_session, "devices": initial_devices})
            except Exception as e:
                self.write_event("error", {"error": clip(f"Jellyfin TV session lookup failed: {e}", 240)})
            if PROJECTOR_REMOTE is not None:
                try:
                    code_pr, pr_payload = PROJECTOR_REMOTE.get_status()
                    if code_pr == 200 and isinstance(pr_payload, dict):
                        self.write_event("projector_remote", pr_payload)
                except Exception:
                    pass
            self.wfile.write(b"retry: 3000\n\n")
            self.wfile.flush()
            while True:
                try:
                    msg = q.get(timeout=SSE_KEEPALIVE_SEC)
                except queue.Empty:
                    self.wfile.write(b": keepalive\n\n")
                    self.wfile.flush()
                    continue
                if msg is None:
                    break
                self.write_event(*msg)
        except (BrokenPipeError, ConnectionResetError, OSError):
            pass
        finally:
            hub.unsubscribe(q)

    def write_event(self, event, data, event_id=None):
        prefix = f"id: {event_id}\n" if event_id is not None else ""
        self.wfile.write(f"{prefix}event: {event}\ndata: {json.dumps(data, ensure_ascii=False, separators=(',', ':'))}\n\n".encode("utf-8", errors="replace"))
        self.wfile.flush()

    def do_GET(self):
        try: self.route("GET")
        except Exception as e: self.fail(e)

    def do_HEAD(self):
        try: self.route("HEAD")
        except Exception as e: self.fail(e)

    def do_POST(self):
        try: self.route("POST")
        except Exception as e: self.fail(e)

    def do_PUT(self):
        try: self.route("PUT")
        except Exception as e: self.fail(e)

    def do_PATCH(self):
        try: self.route("PATCH")
        except Exception as e: self.fail(e)

    def do_DELETE(self):
        try: self.route("DELETE")
        except Exception as e: self.fail(e)

    def fail(self, e):
        clean_path = self.path.split("?", 1)[0].rstrip("/")
        if clean_path in (
            "/pc/api/keyring/unlock",
            "/pc/api/auth/login",
            "/pc/api/auth/invite/redeem",
            "/pc/api/auth/change-password",
            "/pc/api/sms/ingest",
        ) or re.fullmatch(r"/pc/api/browser-handoff/[^/]+/input", clean_path):
            print(f"pc-api error on {self.command} {clean_path}: {type(e).__name__}", file=sys.stderr)
        else:
            print(f"pc-api error on {self.command} {self.path}: {type(e).__name__}: {e}", file=sys.stderr)
        try: self.send_json(500, {"error": f"internal: {type(e).__name__}"})
        except Exception: pass


class Server(ThreadingHTTPServer):
    daemon_threads = True
    request_queue_size = 64


def _ensure_event_bus_wired():
    """Wire all ref-counted EventBus topic hooks once (safe for both main() and tests)."""
    global _EVENT_BUS_HOOKS_INSTALLED, DOWNLOADS_PUBLISHER, SYNCPLAY_PUBLISHER, VITALS_BRIDGE
    if _EVENT_BUS_HOOKS_INSTALLED:
        return
    _EVENT_BUS_HOOKS_INSTALLED = True

    if DOWNLOADS_PUBLISHER is None:
        DOWNLOADS_PUBLISHER = event_bus_mod.DownloadsEventPublisher(
            EVENT_BUS,
            get_downloads_client=lambda: DOWNLOADS,
            build_all_payload=lambda: downloads_all(DOWNLOADS) if DOWNLOADS is not None else {
                "qbt": "down", "torrents": [], "total": {}, "ts": int(time.time()),
            },
            is_live_enabled=lambda: bool(NOTIFY.wants("live")["app"]) if NOTIFY is not None else True,
            on_torrents_delta=lambda snap: SEEDING_MGR.on_torrents_delta(snap) if SEEDING_MGR is not None else None,
            on_background_milestone=lambda info: NOTIFY.send_downloads_milestone(info) if NOTIFY is not None else None,
        )

    if SYNCPLAY_PUBLISHER is None:
        SYNCPLAY_PUBLISHER = event_bus_mod.SyncPlayPublisher(
            EVENT_BUS,
            fetch_groups=lambda: _watch_service().syncplay_groups(),
        )

    if VITALS_BRIDGE is None:
        VITALS_BRIDGE = event_bus_mod.VitalsSseBridge(
            EVENT_BUS,
            vitals_api_url=PROXY_UPSTREAMS["vitals"],
        )

    def _services_snapshot(_qs):
        report = health_report()
        units = ((report.get("services") or {}).get("units") or []) if isinstance(report, dict) else []
        return [("health", report), ("services", {"services": units, "ts": int(time.time())})]

    def _space_jobs_snapshot(_qs):
        mgr = _gdrive_offload_manager()
        return ("space_jobs", {"jobs": mgr.snapshot_jobs(), "ts": int(time.time())})

    def _projector_snapshot(_qs):
        ctrl = _projector_remote_controller()
        _, payload = ctrl.get_status()
        return ("projector", payload)

    def _tv_snapshot(qs):
        sid = qs.get("sessionId") or None
        dev = qs.get("deviceName") or None
        key = _jellyfin_api_key()
        sessions = _jellyfin_get_sessions(key, timeout=8)
        sess = _jellyfin_build_tv_session_payload(sessions, device_name=dev, session_id=sid)
        devs = _jellyfin_build_devices_payload(sessions)["devices"]
        return ("tv_session", {"session": sess, "devices": devs})

    def _usage_snapshot(_qs):
        code, payload = AGENT_USAGE.get(force_refresh=False, wait_budget=0.0)
        return ("usage", payload) if code == 200 and isinstance(payload, dict) else None

    def _mcp_snapshot(_qs):
        return ("mcp_servers", MCP_SERVERS.list())

    def _agent_snapshot(_qs):
        return ("agent", AGENT.status())

    def _root_snapshot(_qs):
        pending = []
        st = rootd_state()["state"]
        if st == "ok":
            try:
                pending = [r for r in rootd_call({"op": "list"}, 5).get("requests", [])
                           if r["status"] in ("pending", "running")]
            except OSError:
                st = "down"
        return ("hello", {"rootd": st, "pending": pending, "ota_trigger": OTA_TRIGGER.get(), "ts": int(time.time())})

    EVENT_BUS.register_topic_hooks("services", snapshot_fn=_services_snapshot)
    EVENT_BUS.register_topic_hooks(
        "downloads",
        on_first=DOWNLOADS_PUBLISHER.on_first_subscriber,
        on_last=DOWNLOADS_PUBLISHER.on_last_subscriber,
        snapshot_fn=lambda _qs: DOWNLOADS_PUBLISHER.snapshot_for_client(),
    )
    EVENT_BUS.register_topic_hooks("space_jobs", snapshot_fn=_space_jobs_snapshot)
    EVENT_BUS.register_topic_hooks("projector", snapshot_fn=_projector_snapshot)
    EVENT_BUS.register_topic_hooks("jobs", snapshot_fn=lambda qs: _jobs_service().sse_snapshot(qs))

    _tv_bus_dummy = {"q": None}

    def _tv_on_first():
        if _tv_bus_dummy["q"] is None:
            _tv_bus_dummy["q"] = _tv_session_hub().subscribe()

    def _tv_on_last():
        q = _tv_bus_dummy.pop("q", None)
        _tv_bus_dummy["q"] = None
        if q is not None and _TV_SESSION_HUB is not None:
            _TV_SESSION_HUB.unsubscribe(q)

    EVENT_BUS.register_topic_hooks("tv_session", on_first=_tv_on_first, on_last=_tv_on_last, snapshot_fn=_tv_snapshot)
    EVENT_BUS.register_topic_hooks(
        "syncplay",
        on_first=SYNCPLAY_PUBLISHER.on_first_subscriber,
        on_last=SYNCPLAY_PUBLISHER.on_last_subscriber,
        snapshot_fn=lambda _qs: SYNCPLAY_PUBLISHER.snapshot_for_client(),
    )
    EVENT_BUS.register_topic_hooks("usage", snapshot_fn=_usage_snapshot)
    EVENT_BUS.register_topic_hooks("mcp_servers", snapshot_fn=_mcp_snapshot)
    EVENT_BUS.register_topic_hooks("agent", snapshot_fn=_agent_snapshot)
    EVENT_BUS.register_topic_hooks(
        "vitals",
        on_first=VITALS_BRIDGE.on_subscriber_change,
        on_last=VITALS_BRIDGE.on_subscriber_change,
    )
    EVENT_BUS.register_topic_hooks(
        "vitals_procs",
        on_first=VITALS_BRIDGE.on_subscriber_change,
        on_last=VITALS_BRIDGE.on_subscriber_change,
    )
    EVENT_BUS.register_topic_hooks("root", snapshot_fn=_root_snapshot)

    # Wire push producers into EVENT_BUS
    MCP_SERVERS.on_change = lambda payload: EVENT_BUS.publish("mcp_servers", "mcp_servers", payload)
    try:
        _gdrive_offload_manager().add_jobs_listener(
            lambda payload: EVENT_BUS.publish("space_jobs", "space_jobs", payload)
        )
    except Exception:
        pass


def main():
    global HUB, PUSH, NOTIFY, DOWNLOADS, WATCHER, VPN, USAGE_ALERTS, T3_OAUTH_WATCHER, KEYRING, CHAT, ECHO, PRESENCE, SCENES
    global AUTO_SUBSYNC, SEEDING_MGR, STALLED_CLEANER
    PUSH = Push()
    PRESENCE = _presence_engine().start()
    ECHO = _echo_bridge()
    NOTIFY = Notify(PUSH, echo=ECHO)
    SCENES = _scene_runner()
    CHAT = chat_mod.ChatManager(
        notify=NOTIFY,
        watch_t3_events=True,
        jobs_fn=_jobs_service,
        browser_handoffs_fn=lambda: _browser_handoff().list_active_cached(),
    )
    DOWNLOADS = Downloads()
    VPN = VpnManager(NOTIFY, qbt=DOWNLOADS, on_change=lambda: _schedule_services_bus_publish(0.1)).start()
    USAGE_ALERTS = UsageAlertWatcher(NOTIFY, AGENT_USAGE, AGENT_SETTINGS)
    AGENT_USAGE.on_update = USAGE_ALERTS.evaluate
    USAGE_ALERTS.start()
    T3_OAUTH_WATCHER = T3OAuthExpiryWatcher(NOTIFY).start()
    KEYRING = KeyringManager(NOTIFY)
    AUTO_SUBSYNC = media_lifecycle_mod.WebhookAutoSubsync(
        resolve_item_path_fn=_jellyfin_resolve_item_path,
    )
    SEEDING_MGR = media_lifecycle_mod.SeedingLifecycleManager(
        qbt_fn=DOWNLOADS.qbt,
    ).start()
    STALLED_CLEANER = media_lifecycle_mod.ArrStalledCleaner().start()
    _ensure_event_bus_wired()
    hook_secret()
    local_token()
    apex_sync_token()
    _auth_users().ensure_initialized()
    HUB = Hub()
    WATCHER = ServiceWatcher(NOTIFY).start()
    _scheduler().start()
    KEYRING.notify_if_locked_on_startup()
    _projector_remote_controller()
    if os.environ.get("PCAPI_EXPENSES_POLLER", "1") != "0":
        try:
            _expenses_service().start()
        except Exception as e:  # a broken expenses DB must never stop pc-api
            print(f"expenses poller not started: {type(e).__name__}: {e}", file=sys.stderr)
    _move_outings_to_activities()
    _ensure_trips_schema()
    srv = Server(("127.0.0.1", PORT), H)

    def _on_shutdown_signal(_signum, _frame):
        def _do_shutdown():
            # Nudge accept() right after srv.shutdown() sets the shutdown flag so
            # poll_interval=30.0 never delays shutdown (connecting after srv.shutdown()
            # returns is too late because srv.shutdown() blocks until select() wakes).
            def _nudge():
                time.sleep(0.01)
                try:
                    with socket.create_connection(("127.0.0.1", PORT), timeout=0.5):
                        pass
                except OSError:
                    pass
            threading.Thread(target=_nudge, name="pcapi-shutdown-nudge", daemon=True).start()
            srv.shutdown()
        threading.Thread(target=_do_shutdown, name="pcapi-shutdown", daemon=True).start()

    for _sig in (signal.SIGTERM, signal.SIGINT):
        try:
            signal.signal(_sig, _on_shutdown_signal)
        except (ValueError, OSError):
            pass

    RELEASE_CATALOG.auto_refresh = True
    print(f"pc-api on 127.0.0.1:{PORT}, allowed tailnet logins: {sorted(ALLOWED_LOGINS) or 'NONE'}, "
          f"FCM {'configured' if PUSH.configured() else 'NOT configured'}, {len(PUSH.tokens)} push token(s)", flush=True)
    allowed_logins_stop = threading.Event()
    _start_allowed_logins_retry(allowed_logins_stop)
    try:
        srv.serve_forever(poll_interval=30.0)
    finally:
        allowed_logins_stop.set()
        EVENT_BUS.close_all()
        if VITALS_BRIDGE is not None:
            VITALS_BRIDGE.stop(timeout=2.0)
        if DOWNLOADS_PUBLISHER is not None:
            DOWNLOADS_PUBLISHER.stop(timeout=2.0)
        if SYNCPLAY_PUBLISHER is not None:
            SYNCPLAY_PUBLISHER.stop(timeout=2.0)
        if AUTO_SUBSYNC is not None:
            AUTO_SUBSYNC.stop(timeout=2.0)
        if SEEDING_MGR is not None:
            SEEDING_MGR.stop(timeout=2.0)
        if STALLED_CLEANER is not None:
            STALLED_CLEANER.stop(timeout=2.0)
        if EXPENSES is not None:
            EXPENSES.stop(timeout=2.0)
        if WATCHER is not None:
            WATCHER.shutdown()
        if VPN is not None:
            VPN.shutdown()
        if USAGE_ALERTS is not None:
            USAGE_ALERTS.stop_watcher()
        if T3_OAUTH_WATCHER is not None:
            T3_OAUTH_WATCHER.stop_watcher()
        hub = _TV_SESSION_HUB
        if hub is not None:
            hub.stop(timeout=2.0)
        if PROJECTOR_REMOTE is not None:
            PROJECTOR_REMOTE.stop(timeout=2.0)
        if SCHEDULER is not None:
            SCHEDULER.stop(timeout=2.0)
        if PRESENCE is not None:
            PRESENCE.stop(timeout=2.0)
        if ECHO is not None:
            ECHO.stop(timeout=2.0)
        srv.server_close()


if __name__ == "__main__":
    main()
