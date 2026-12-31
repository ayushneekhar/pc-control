"""Constants, filesystem paths, limits, regexes, and engine defaults for PC Control Chat."""

from __future__ import annotations

import os
import re

try:
    import auth_users as _auth_users_mod
except ImportError:  # pragma: no cover
    _auth_users_mod = None  # type: ignore[assignment]

try:
    import jobs as _jobs_mod
except ImportError:  # pragma: no cover
    _jobs_mod = None  # type: ignore[assignment]

HOME = os.path.expanduser("~")
CONF_DIR = os.path.join(HOME, ".config", "pc-control")
DATA_DIR = os.environ.get("PCAPI_DATA", os.path.join(HOME, ".local", "share", "pc-control"))
CHAT_TOKEN_FILE = os.environ.get("PCAPI_CHAT_TOKEN", os.path.join(CONF_DIR, "chat-token"))
CHAT_HISTORY_FILE = os.environ.get("PCAPI_CHAT_HISTORY", os.path.join(DATA_DIR, "chat-history.jsonl"))
CHAT_DELIVERY_STATE_FILE = os.environ.get(
    "PCAPI_CHAT_DELIVERY_STATE",
    os.path.join(DATA_DIR, "chat-t3-delivery.json"),
)
CHAT_THREADS_FILE = os.environ.get(
    "PCAPI_CHAT_THREADS_FILE",
    os.path.join(DATA_DIR, "chat-threads.json"),
)
CHAT_UPLOADS_DIR = os.environ.get("PCAPI_CHAT_UPLOADS", os.path.join(DATA_DIR, "chat-uploads"))
AGENT_ENGINE_FILE = os.environ.get("PCAPI_AGENT_ENGINE_FILE", os.path.join(HOME, "remote-pc", "agent-engine"))

# Legacy single-engine thread state paths (migrated automatically into CHAT_THREADS_FILE).
T3_THREAD_FILE = os.environ.get(
    "PCAPI_T3_THREAD_FILE",
    os.path.join(HOME, ".local", "state", "gemini-agent", "t3-thread.json"),
)
CLAUDE_T3_THREAD_FILE = os.environ.get(
    "PCAPI_CLAUDE_T3_THREAD_FILE",
    os.path.join(HOME, ".local", "state", "pc-control", "claude-t3-thread.json"),
)
LAST_CHANNEL_FILE = os.environ.get(
    "PCAPI_LAST_CHANNEL_FILE",
    os.path.join(HOME, ".local", "state", "gemini-agent", "last-channel.json"),
)
WAKE_PENDING_FILE = os.environ.get(
    "PCAPI_WAKE_PENDING_FILE",
    os.path.join(HOME, ".local", "state", "gemini-agent", "wake-pending.jsonl"),
)
GEMINI_SETTINGS_FILE = os.environ.get(
    "GEMINI_AGENT_SETTINGS_FILE",
    os.path.join(HOME, ".config", "gemini-agent", "settings.json"),
)
CLAUDE_SETTINGS_FILE = os.environ.get(
    "CLAUDE_AGENT_SETTINGS_FILE",
    os.path.join(HOME, ".config", "claude-agent", "settings.json"),
)
KIRO_SETTINGS_FILE = os.environ.get(
    "KIRO_AGENT_SETTINGS_FILE",
    os.path.join(HOME, ".config", "kiro-agent", "settings.json"),
)
CODEX_SETTINGS_FILE = os.environ.get(
    "CODEX_AGENT_SETTINGS_FILE",
    os.path.join(HOME, ".config", "codex-agent", "settings.json"),
)
AGENT_WORKDIR = os.environ.get("PCAPI_AGENT_WORKDIR", os.path.join(HOME, "agent"))

VALID_ENGINES = ("claude", "gemini", "kiro", "codex")
VALID_ORIGINS = ("app", "wake")
VALID_CHANNELS = ("app",)
MAX_TEXT_LEN = 32000
MAX_CLIENT_ID_LEN = 128
MAX_REPLY_SNIPPET_LEN = 240
MAX_REPLY_PROMPT_LEN = 1200
MAX_ATTACHMENT_BYTES = 15 * 1024 * 1024
MAX_ATTACHMENTS_PER_MSG = 4
MAX_JOB_ATTACHMENTS_PER_MSG = 4
MAX_ASSISTANT_ATTACHMENTS = 16
MAX_REACTIONS_PER_MSG = 12
MAX_REACTION_LEN = 16
REACTION_SYNC_LIMIT = 200
DEFAULT_LIMIT = 50
MAX_LIMIT = 200
DEFAULT_MAX_LINES = 1000
DEFAULT_MAX_BYTES = 2 * 1024 * 1024
DEFAULT_KEEP_MESSAGES = 500
DISPATCH_TIMEOUT = 900.0
MAX_REPLY_TIMEOUT_S = 3600.0  # 60 min generous outer safety cap for active multi-step turns
DEFAULT_T3_POLL_WAIT_MS = 2000
DEFAULT_ACTIVITY_POLL_INTERVAL_S = 0.25
DEFAULT_EXTERNAL_ACTIVITY_POLL_INTERVAL_S = 0.40
DEFAULT_EXTERNAL_IDLE_PROBE_INTERVAL_S = 1.50
DEFAULT_CONTINUATION_GRACE_S = 0.0
_MAX_CONTINUATION_RUNS = 10
_DELIVERED_MSG_ID_LIMIT = 500
_DELIVERED_RUN_ID_LIMIT = 200
PROGRESS_MIN_INTERVAL = 0.15
DELTA_MIN_INTERVAL = 0.04
SSE_EVENT_RING_SIZE = 128
PREWARM_COOLDOWN_S = 30.0
COMPACT_FULL_STEPS_TAIL = 10
MAX_PROGRESS_STEPS = 40
MAX_PROGRESS_STEP_LEN = 110
MAX_REASONING_TEXT_LEN = 12000
MAX_HTML_RENDER_BYTES = 512 * 1024
MAX_HTML_RENDERS_PER_MSG = 8
MAX_STEP_COMMAND_LEN = 500
MAX_STEP_OUTPUT_LEN = 1200
_ANSI_ESCAPE_RE = re.compile(r"\x1b\[[0-9;?]*[a-zA-Z]")
DEFAULT_CLAUDE_MODEL = "claude-opus-5-5"
VALID_CLAUDE_EFFORTS = frozenset(("low", "medium", "high", "xhigh", "max", "ultrathink"))
DEFAULT_KIRO_MODEL = "default"
DEFAULT_KIRO_MODE = "vibe"
VALID_KIRO_EFFORTS = frozenset(("none", "low", "medium", "high", "xhigh", "max"))
VALID_KIRO_MODES = frozenset(
    ("vibe", "spec", "quick-spec", "bug-fix", "plan", "autonomous", "semantic_reviewer")
)
KIRO_EFFORT_UNSUPPORTED_MODELS = frozenset(
    ("default", "auto", "amazon-ergo", "claude-haiku-5.5", "claude-haiku-4.5")
)
DEFAULT_CODEX_MODEL = "gpt-6.3-astra"
VALID_CODEX_EFFORTS = frozenset(("none", "minimal", "low", "medium", "high", "xhigh", "max", "ultra", "persistent"))
VALID_CODEX_SERVICE_TIERS = frozenset(("default", "priority", "fast", "flex"))
CLAUDE_T3_BOOTSTRAP = (
    "[System context: You are Ayush's PC Agent (workspace ~/agent). "
    "Read ~/agent/CLAUDE.md and ~/agent/NOTES.md for your rules and notes. "
    "Keep replies concise and clean Markdown. Your final reply is automatically "
    "routed to PC Control Chat.]"
)
KIRO_T3_BOOTSTRAP = CLAUDE_T3_BOOTSTRAP
CODEX_T3_BOOTSTRAP = CLAUDE_T3_BOOTSTRAP

_T3_TERMINAL_STATUSES = {"completed", "failed", "cancelled", "interrupted", "rolled_back", "superseded"}
_T3_IN_PROGRESS_STATUSES = {"in_progress", "running", "pending", "queued", "starting", "preparing"}
_ATT_ID_RE = re.compile(r"^[0-9a-f]{16}$")
_MIME_RE = re.compile(r"^[a-z0-9][a-z0-9.+-]*/[a-z0-9][a-z0-9.+_-]*$", re.IGNORECASE)
_IMAGE_EXTS = {".png", ".jpg", ".jpeg", ".webp", ".gif"}
_UNSAFE_SERVE_MIMES = {
    "text/html",
    "application/xhtml+xml",
    "image/svg+xml",
    "application/javascript",
    "text/javascript",
    "application/x-javascript",
}
_SEND_FILE_LINE_RE = re.compile(r"^[ \t]*SEND_FILE:[ \t]*(.+?)[ \t]*$")
_STREAM_SEND_FILE_LINE_RE = re.compile(r"^[ \t]*SEND_FILE:(?:[ \t].*)?$")
_MD_FENCE_OPEN_RE = re.compile(r"^[ \t]{0,3}(`{3,}|~{3,})")
_SERVER_ROUTE_PREFIXES = ("/pc/api/", "/api/", "/rec/")
_SNIFFED_MIME_EXTS = {
    "image/png": ".png",
    "image/jpeg": ".jpg",
    "image/gif": ".gif",
    "image/webp": ".webp",
}


# Precompiled hot-path regexes
_SENTENCE_END_RE = re.compile(r"[.!?](?:\s|$)")
_MULTI_NEWLINE_RE = re.compile(r"\n{3,}")
_FILENAME_BAD_CHARS_RE = re.compile(r"[^A-Za-z0-9._-]+")
_FILENAME_MULTI_US_RE = re.compile(r"_+")
_RUN_ORDINAL_RE = re.compile(r":ordinal:(\d+)$")
_HTTP_URL_RE = re.compile(r"^https?://\S+$")
