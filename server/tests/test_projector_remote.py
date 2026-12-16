"""Unit tests for server/projector_remote.py (mocking AndroidTVRemote and ADB)."""

from __future__ import annotations

import os
import stat
import subprocess
import sys
import time
from pathlib import Path
from types import SimpleNamespace

import pytest

SERVER_DIR = Path(__file__).resolve().parents[1]
if str(SERVER_DIR) not in sys.path:
    sys.path.insert(0, str(SERVER_DIR))

import pcapi  # noqa: E402
import projector_remote as pr  # noqa: E402


class FakeRemoteProtocol:
    """Minimal stand-in for androidtvremote2.remote.RemoteProtocol."""

    def __init__(self) -> None:
        self.received_raw: list[bytes] = []

    def _handle_message(self, raw_msg: bytes) -> None:
        self.received_raw.append(raw_msg)


class FakeAndroidTVRemote:
    """In-memory mock of androidtvremote2.AndroidTVRemote."""

    instances: list["FakeAndroidTVRemote"] = []
    next_pair_start_error: Exception | None = None
    next_pair_finish_error: Exception | None = None
    next_connect_error: Exception | None = None
    expected_code: str = "A1B2C3"

    def __init__(
        self,
        *,
        client_name: str,
        certfile: str,
        keyfile: str,
        host: str,
        api_port: int = 6466,
        pair_port: int = 6467,
        loop=None,
        enable_ime: bool = True,
        enable_voice: bool = False,
    ) -> None:
        self.client_name = client_name
        self.certfile = certfile
        self.keyfile = keyfile
        self.host = host
        self.api_port = api_port
        self.pair_port = pair_port
        self.loop = loop
        self.enable_ime = enable_ime
        self.enable_voice = enable_voice

        self.is_on = True
        self.current_app = "com.neekhar.jellyfinprojectortv"
        self.volume_info = {"level": 8, "max": 15, "muted": False}

        self.avail_cbs = []
        self.on_cbs = []
        self.app_cbs = []
        self.vol_cbs = []

        self.keys_sent: list[tuple[str, str]] = []
        self.texts_sent: list[str] = []
        self.apps_launched: list[str] = []
        self.disconnected = False
        self.connected = False
        self.keep_reconnecting_called = False
        self.invalid_auth_cb = None
        self._remote_message_protocol: FakeRemoteProtocol | None = None

        FakeAndroidTVRemote.instances.append(self)

    def add_is_available_updated_callback(self, cb):
        self.avail_cbs.append(cb)

    def add_is_on_updated_callback(self, cb):
        self.on_cbs.append(cb)

    def add_current_app_updated_callback(self, cb):
        self.app_cbs.append(cb)

    def add_volume_info_updated_callback(self, cb):
        self.vol_cbs.append(cb)

    async def async_generate_cert_if_missing(self) -> bool:
        if os.path.isfile(self.certfile) and os.path.isfile(self.keyfile):
            return False
        Path(self.certfile).write_text("FAKE-CERT\n", encoding="utf-8")
        Path(self.keyfile).write_text("FAKE-KEY\n", encoding="utf-8")
        return True

    async def async_start_pairing(self) -> None:
        if FakeAndroidTVRemote.next_pair_start_error is not None:
            err = FakeAndroidTVRemote.next_pair_start_error
            FakeAndroidTVRemote.next_pair_start_error = None
            raise err

    async def async_finish_pairing(self, code: str) -> None:
        if FakeAndroidTVRemote.next_pair_finish_error is not None:
            err = FakeAndroidTVRemote.next_pair_finish_error
            FakeAndroidTVRemote.next_pair_finish_error = None
            raise err
        if code != FakeAndroidTVRemote.expected_code:
            raise pr.InvalidAuth("Wrong PIN")

    async def async_connect(self) -> None:
        if FakeAndroidTVRemote.next_connect_error is not None:
            err = FakeAndroidTVRemote.next_connect_error
            FakeAndroidTVRemote.next_connect_error = None
            raise err
        self.connected = True
        self._remote_message_protocol = FakeRemoteProtocol()

    def keep_reconnecting(self, invalid_auth_callback=None) -> None:
        self.keep_reconnecting_called = True
        self.invalid_auth_cb = invalid_auth_callback

    def disconnect(self) -> None:
        self.disconnected = True
        self.connected = False

    def send_key_command(self, key_code, direction="SHORT") -> None:
        if not self.connected:
            raise pr.ConnectionClosed("disconnected")
        self.keys_sent.append((str(key_code), str(direction)))

    def send_text(self, text: str) -> None:
        if not self.connected:
            raise pr.ConnectionClosed("disconnected")
        self.texts_sent.append(text)

    def send_launch_app_command(self, app_link_or_app_id: str) -> None:
        if not self.connected:
            raise pr.ConnectionClosed("disconnected")
        self.apps_launched.append(app_link_or_app_id)


class FakeProjectorController:
    def __init__(self, ip: str = "192.168.0.16", adb_ok: bool = True) -> None:
        self.ip = ip
        self.adb_ok = adb_ok
        self.adb_cmds: list[list[str]] = []
        self.launched_packages: list[str] = []
        self.jellyfin_launched = False

    def _settings(self):
        return {
            "name": "Lumio Arc 7",
            "ip": self.ip,
            "adb_port": 5555,
            "adb_path": "",
            "jellyfin_package": "com.neekhar.jellyfinprojectortv",
        }

    def resolve_ip(self, settings=None, persist=True):
        return self.ip

    def _adb_connect(self, target, adb_path=""):
        return (True, f"connected to {target}") if self.adb_ok else (False, "connection refused")

    def _adb_shell(self, target, shell_args, adb_path="", timeout=None):
        self.adb_cmds.append(list(shell_args))
        return SimpleNamespace(returncode=0, stdout="", stderr="")

    def _try_launch_package(self, target, pkg, adb_path=""):
        if not self.adb_ok:
            return False, "adb failed"
        self.launched_packages.append(pkg)
        return True, ""

    def launch_jellyfin(self, ip=None):
        if not self.adb_ok:
            return False, "adb failed"
        self.jellyfin_launched = True
        return True, "com.neekhar.jellyfinprojectortv"


@pytest.fixture(autouse=True)
def _reset_fake_remote():
    FakeAndroidTVRemote.instances.clear()
    FakeAndroidTVRemote.next_pair_start_error = None
    FakeAndroidTVRemote.next_pair_finish_error = None
    FakeAndroidTVRemote.next_connect_error = None
    FakeAndroidTVRemote.expected_code = "A1B2C3"
    yield


def _make_controller(tmp_path, *, adb_ok: bool = True):
    proj = FakeProjectorController(ip="192.168.0.16", adb_ok=adb_ok)
    ctrl = pr.ProjectorRemoteController(
        projector_controller=proj,
        cert_dir=str(tmp_path / "projector-remote"),
        remote_factory=FakeAndroidTVRemote,
        reconnect_min_delay=0.05,
        reconnect_max_delay=0.2,
        auto_start=True,
    )
    return ctrl, proj


def test_key_and_direction_normalization():
    assert pr.normalize_key("dpad_up") == "DPAD_UP"
    assert pr.normalize_key("KEYCODE_DPAD_CENTER") == "DPAD_CENTER"
    assert pr.normalize_key("ok") == "DPAD_CENTER"
    assert pr.normalize_key("mute") == "VOLUME_MUTE"
    assert pr.normalize_key("play_pause") == "MEDIA_PLAY_PAUSE"
    assert pr.normalize_key("not_a_real_key") is None

    assert pr.normalize_direction(None) == "SHORT"
    assert pr.normalize_direction("short") == "SHORT"
    assert pr.normalize_direction("START_LONG") == "START_LONG"
    assert pr.normalize_direction("END_LONG") == "END_LONG"
    assert pr.normalize_direction("BOGUS") is None


def test_pairing_lifecycle_and_cert_permissions(tmp_path):
    ctrl, _proj = _make_controller(tmp_path)
    try:
        code, st = ctrl.get_status()
        assert code == 200
        assert st["paired"] is False
        assert st["connected"] is False
        assert st["pairingActive"] is False
        assert st["ip"] == "192.168.0.16"

        # Start pairing
        code, res = ctrl.handle_pair_start()
        assert code == 200
        assert res["ok"] is True
        assert res["pairingActive"] is True
        assert os.path.isfile(ctrl.cert_file)
        assert os.path.isfile(ctrl.key_file)
        assert stat.S_IMODE(os.stat(ctrl.cert_file).st_mode) == 0o600
        assert stat.S_IMODE(os.stat(ctrl.key_file).st_mode) == 0o600
        # Not yet marked paired until finish succeeds!
        _, mid_st = ctrl.get_status()
        assert mid_st["paired"] is False
        assert mid_st["pairingActive"] is True

        # Wrong PIN -> 400 and remains unpaired
        code, bad = ctrl.handle_pair_finish({"code": "000000"})
        assert code == 400
        assert bad["ok"] is False
        assert bad["paired"] is False

        # Re-start and finish with correct PIN
        code, _ = ctrl.handle_pair_start()
        assert code == 200
        code, ok_st = ctrl.handle_pair_finish({"code": "a1b2c3"})
        assert code == 200
        assert ok_st["ok"] is True
        assert ok_st["paired"] is True
        assert ok_st["connected"] is True
        assert ok_st["pairingActive"] is False
        assert ok_st["currentApp"] == "com.neekhar.jellyfinprojectortv"
        assert ok_st["currentAppLabel"] == "Jellyfin"
        assert ok_st["volume"] == 8
        assert ok_st["maxVolume"] == 15
        assert ok_st["muted"] is False
        assert ok_st["isOn"] is True

        # Callbacks update status dynamically
        active = FakeAndroidTVRemote.instances[-1]
        for cb in active.app_cbs:
            cb("com.google.android.youtube.tv")
        for cb in active.vol_cbs:
            cb({"level": 12, "max": 15, "muted": True})
        _, live_st = ctrl.get_status()
        assert live_st["currentApp"] == "com.google.android.youtube.tv"
        assert live_st["currentAppLabel"] == "YouTube"
        assert live_st["volume"] == 12
        assert live_st["muted"] is True

        # Unpair removes cert/key/meta and resets state
        code, un_st = ctrl.handle_unpair()
        assert code == 200
        assert un_st["paired"] is False
        assert un_st["connected"] is False
        assert not os.path.exists(ctrl.cert_file)
        assert not os.path.exists(ctrl.key_file)
        assert not os.path.exists(ctrl.paired_meta_file)
    finally:
        ctrl.stop()


def test_paired_key_text_and_launch_commands(tmp_path):
    ctrl, proj = _make_controller(tmp_path)
    try:
        assert ctrl.handle_pair_start()[0] == 200
        assert ctrl.handle_pair_finish({"code": "A1B2C3"})[0] == 200
        active = FakeAndroidTVRemote.instances[-1]

        # Key press + long press
        code, res = ctrl.handle_key({"key": "DPAD_UP", "direction": "SHORT"})
        assert code == 200
        assert res["transport"] == "androidtvremote2"
        code, res = ctrl.handle_key({"key": "VOLUME_UP", "direction": "START_LONG"})
        assert code == 200
        code, res = ctrl.handle_key({"key": "VOLUME_UP", "direction": "END_LONG"})
        assert code == 200
        assert active.keys_sent == [
            ("DPAD_UP", "SHORT"),
            ("VOLUME_UP", "START_LONG"),
            ("VOLUME_UP", "END_LONG"),
        ]

        # Text input
        code, res = ctrl.handle_text({"text": "interstellar"})
        assert code == 200
        assert res["transport"] == "androidtvremote2"
        assert active.texts_sent == ["interstellar"]

        # Package-name app launches use ADB first (androidtvremote2 ignores non-URL package names)
        code, res = ctrl.handle_launch({"app": "youtube"})
        assert code == 200
        assert res["transport"] == "adb"
        assert res["app"] == "com.google.android.youtube.tv"
        assert "com.google.android.youtube.tv" in proj.launched_packages

        code, res = ctrl.handle_launch({"app": "jellyfin"})
        assert code == 200
        assert res["transport"] == "adb"
        assert res["app"] == "com.neekhar.jellyfinprojectortv"
        assert proj.jellyfin_launched is True

        # URL deep-link launches go directly through androidtvremote2
        code, res = ctrl.handle_launch({"app": "https://www.youtube.com/watch?v=dQw4w9WgXcQ"})
        assert code == 200
        assert res["transport"] == "androidtvremote2"
        assert active.apps_launched == ["https://www.youtube.com/watch?v=dQw4w9WgXcQ"]

        # When ADB is unavailable, known apps fall back to androidtvremote2 with their deep-link URL
        proj.adb_ok = False
        code, res = ctrl.handle_launch({"app": "youtube"})
        assert code == 200
        assert res["transport"] == "androidtvremote2"
        assert res["deepLink"] == "https://www.youtube.com"
        assert active.apps_launched[-1] == "https://www.youtube.com"

        # Package with no known deep-link returns 503 when ADB is unavailable
        code, res = ctrl.handle_launch({"app": "jellyfin"})
        assert code == 503
        assert res["ok"] is False
    finally:
        ctrl.stop()


def test_unpaired_falls_back_to_adb(tmp_path):
    ctrl, proj = _make_controller(tmp_path, adb_ok=True)
    try:
        # Unpaired -> key falls back to ADB
        code, res = ctrl.handle_key({"key": "DPAD_RIGHT", "direction": "SHORT"})
        assert code == 200
        assert res["transport"] == "adb"
        assert proj.adb_cmds[-1] == ["input", "keyevent", "KEYCODE_DPAD_RIGHT"]

        # END_LONG is a no-op on ADB so it doesn't double fire
        prev_count = len(proj.adb_cmds)
        code, res = ctrl.handle_key({"key": "DPAD_RIGHT", "direction": "END_LONG"})
        assert code == 200
        assert res["transport"] == "adb"
        assert len(proj.adb_cmds) == prev_count

        # Text falls back to ADB
        code, res = ctrl.handle_text({"text": "hello world"})
        assert code == 200
        assert res["transport"] == "adb"
        assert "hello%sworld" in proj.adb_cmds[-1][0]

        # Launch jellyfin falls back to ADB
        code, res = ctrl.handle_launch({"app": "jellyfin"})
        assert code == 200
        assert res["transport"] == "adb"
        assert proj.jellyfin_launched is True

        # Launch youtube falls back to ADB
        code, res = ctrl.handle_launch({"app": "youtube"})
        assert code == 200
        assert res["transport"] == "adb"
        assert "com.google.android.youtube.tv" in proj.launched_packages
    finally:
        ctrl.stop()


def test_unpaired_and_adb_down_returns_503(tmp_path):
    ctrl, _proj = _make_controller(tmp_path, adb_ok=False)
    try:
        code, res = ctrl.handle_key({"key": "DPAD_UP"})
        assert code == 503
        assert res["ok"] is False

        code, res = ctrl.handle_text({"text": "abc"})
        assert code == 503

        code, res = ctrl.handle_launch({"app": "youtube"})
        assert code == 503
    finally:
        ctrl.stop()


def test_validation_errors(tmp_path):
    ctrl, _proj = _make_controller(tmp_path)
    try:
        assert ctrl.handle_key({"key": "BAD_KEY"})[0] == 400
        assert ctrl.handle_key({"key": "DPAD_UP", "direction": "SIDEWAYS"})[0] == 400
        assert ctrl.handle_text({"text": ""})[0] == 400
        assert ctrl.handle_launch({"app": ""})[0] == 400
        assert ctrl.handle_launch({"app": "bad app; rm -rf"})[0] == 400
        assert ctrl.handle_pair_finish({"code": ""})[0] == 400
        assert ctrl.handle_pair_finish({"code": "123456"})[0] == 409  # no active session
    finally:
        ctrl.stop()


def test_pcapi_routes_dispatch_to_projector_remote(tmp_path, monkeypatch):
    ctrl, _proj = _make_controller(tmp_path)
    monkeypatch.setattr(pcapi, "PROJECTOR_REMOTE", ctrl)
    try:
        code, st = pcapi.route_round4_get("/api/projector/remote/status", {})
        assert code == 200
        assert st["paired"] is False

        code, res = pcapi.route_round4_post("/api/projector/remote/pair/start", {})
        assert code == 200
        assert res["pairingActive"] is True

        code, res = pcapi.route_round4_post("/api/projector/remote/pair/finish", {"code": "A1B2C3"})
        assert code == 200
        assert res["paired"] is True
        assert res["connected"] is True

        code, res = pcapi.route_round4_post("/api/projector/remote/key", {"key": "BACK"})
        assert code == 200
        assert res["transport"] == "androidtvremote2"

        code, res = pcapi.route_round4_post("/api/projector/remote/text", {"text": "dune"})
        assert code == 200

        code, res = pcapi.route_round4_post("/api/projector/remote/launch", {"app": "settings"})
        assert code == 200

        code, res = pcapi.route_round4_post("/api/projector/remote/unpair", {})
        assert code == 200
        assert res["paired"] is False
    finally:
        ctrl.stop()


def test_ime_show_request_toggles_ime_active(tmp_path):
    assert pr.RemoteMessage is not None, "androidtvremote2 RemoteMessage must be importable in test env"
    ctrl, _proj = _make_controller(tmp_path)
    try:
        assert ctrl.handle_pair_start()[0] == 200
        code, st = ctrl.handle_pair_finish({"code": "A1B2C3"})
        assert code == 200
        assert st["imeActive"] is False
        assert st["imeText"] is None
        assert st["imeHint"] is None
        assert st["imeCounter"] is None

        # Pause the background reconnect supervisor while we synchronously drive
        # active.avail_cbs to simulate androidtvremote2's in-place reconnect; otherwise
        # cb(False) wakes the supervisor and races _disconnect_active_remote() against step 8.
        async def _pause_supervisor():
            if ctrl._supervisor_task is not None:
                ctrl._supervisor_task.cancel()
                try:
                    await ctrl._supervisor_task
                except BaseException:
                    pass
                ctrl._supervisor_task = None

        ctrl._run_coro(_pause_supervisor())

        active = FakeAndroidTVRemote.instances[-1]
        proto = active._remote_message_protocol
        assert proto is not None

        def _send_ime_show(value: str = "", label: str = "", counter_field: int = 1, with_status: bool = True) -> None:
            msg = pr.RemoteMessage()
            if with_status:
                msg.remote_ime_show_request.remote_text_field_status.counter_field = counter_field
                msg.remote_ime_show_request.remote_text_field_status.value = value
                msg.remote_ime_show_request.remote_text_field_status.label = label
            else:
                msg.remote_ime_show_request.SetInParent()
            proto._handle_message(msg.SerializeToString())

        # 1. Opening an empty search box with hint sets imeActive=True
        _send_ime_show(value="", label="Search YouTube", counter_field=7, with_status=True)
        _, st = ctrl.get_status()
        assert st["imeActive"] is True
        assert st["imeText"] is None
        assert st["imeHint"] == "Search YouTube"
        assert st["imeCounter"] == 7
        assert len(proto.received_raw) == 1

        # 2. Updating with text captures imeText
        _send_ime_show(value="dune", label="Search", counter_field=8, with_status=True)
        _, st = ctrl.get_status()
        assert st["imeActive"] is True
        assert st["imeText"] == "dune"
        assert st["imeHint"] == "Search"
        assert st["imeCounter"] == 8

        # 3. Empty remote_ime_show_request (no text_field_status) closes IME
        _send_ime_show(with_status=False)
        _, st = ctrl.get_status()
        assert st["imeActive"] is False
        assert st["imeText"] is None
        assert st["imeHint"] is None

        # 4. DPAD_CENTER before text entry keeps imeActive=True; after text entry closes IME
        _send_ime_show(value="", label="Search", counter_field=9, with_status=True)
        assert ctrl.handle_key({"key": "DPAD_CENTER"})[0] == 200
        assert ctrl.get_status()[1]["imeActive"] is True
        assert ctrl.handle_text({"text": "interstellar"})[0] == 200
        assert ctrl.get_status()[1]["imeActive"] is True
        assert ctrl.handle_key({"key": "DPAD_CENTER"})[0] == 200
        assert ctrl.get_status()[1]["imeActive"] is False

        # 5. BACK and HOME close IME
        _send_ime_show(value="", label="Search", counter_field=10, with_status=True)
        assert ctrl.handle_key({"key": "BACK"})[0] == 200
        assert ctrl.get_status()[1]["imeActive"] is False

        _send_ime_show(value="", label="Search", counter_field=11, with_status=True)
        assert ctrl.handle_key({"key": "HOME"})[0] == 200
        assert ctrl.get_status()[1]["imeActive"] is False

        # 6. App change resets imeActive
        _send_ime_show(value="", label="Search", counter_field=12, with_status=True)
        for cb in active.app_cbs:
            cb("com.google.android.youtube.tv")
        assert ctrl.get_status()[1]["imeActive"] is False

        # 7. Sleep (is_on=False) and disconnect (available=False) reset imeActive
        _send_ime_show(value="", label="Search", counter_field=13, with_status=True)
        for cb in active.on_cbs:
            cb(False)
        assert ctrl.get_status()[1]["imeActive"] is False

        _send_ime_show(value="", label="Search", counter_field=14, with_status=True)
        for cb in active.avail_cbs:
            cb(False)
        assert ctrl.get_status()[1]["imeActive"] is False

        # 8. Reconnect with a fresh RemoteProtocol re-attaches the IME hook
        new_proto = FakeRemoteProtocol()
        active._remote_message_protocol = new_proto
        for cb in active.avail_cbs:
            cb(True)
        msg = pr.RemoteMessage()
        msg.remote_ime_show_request.remote_text_field_status.counter_field = 15
        msg.remote_ime_show_request.remote_text_field_status.label = "Search Movies"
        new_proto._handle_message(msg.SerializeToString())
        _, st = ctrl.get_status()
        assert st["imeActive"] is True
        assert st["imeHint"] == "Search Movies"
    finally:
        ctrl.stop()
