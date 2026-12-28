# pc-control

A native Android app (Kotlin + Jetpack Compose) for managing Ayush's always-on Ubuntu laptop
(`ayushlive-hp-pavilion`) over Tailscale, paired with the Python `pc-api` / `rootd` server stack.

Everything runs directly over the tailnet, with one exception: **notification text** travels through
Firebase Cloud Messaging (FCM) so the phone receives alerts without maintaining an always-on
background socket. FCM payloads carry only a title, short body, and identifier — a root request
sends *"Root approval needed"* and the reason, never the command. Approving always happens inside
the app with a hardware-backed biometric signature over the tailnet.

---

## App Overview (v2.0.0 — Native Kotlin + Jetpack Compose)

- **Home**: live server glance with a WebRTC Cat cams hero, attention banners (failed/inactive
  units, low disk space, stalled torrents, Radarr/Sonarr manual imports), active transfers &
  downloads, Jellyfin shortcut, and live `tailscale serve` routes. Routes can be customized or
  hidden live via `~/.config/pc-control/routes.json` (no restart or rebuild needed).
- **System**:
  - **Vitals**: live CPU per-core bars and load, 5-minute history graphs (CPU, memory, CPU temp,
    GPU, network RX/TX), memory & swap, thermal sensors, GPU telemetry, disk usage & I/O, battery,
    and a filterable/sortable process table (`/vitals/api`).
  - **Services**: systemd user units with status indicators, log inspection, and restart controls.
- **Chat**: mobile client for T3 Code and laptop coding agents — streaming turns with monospace
  activity steps, model & provider picker, mid-turn stop (`POST /pc/api/chat/stop`), queued-message
  steering, markdown rendering with JetBrains Mono inline code, image attachments & viewer, and
  inline replies directly from Android notifications.
- **Cams**:
  - **Live**: low-latency native WebRTC (`org.jitsi:webrtc`) directly to `go2rtc` over UDP
    (`:8555`) with hardware MediaCodec decode, independent audio & Talk backchannel (hold or latch),
    pinch-to-zoom, fullscreen landscape, snapshots to `Pictures/PC Control`, PTZ pan/tilt, and Cat
    alerts toggle. Includes a crash guard / safe mode marker and automatic backoff reconnect.
  - **Replay**: 24-hour continuous VOD HLS playlists from `camrec` rendered via native AndroidX
    Media3 ExoPlayer with synchronized multi-cam wall clock, 24h overview + zoomable scrub ribbon,
    cat-sighting markers, 1×/4×/16× playback, and full-res frame capture.
  - **Detections**: recent cat detection snapshots gallery.
  - **Music**: `cam-music` YouTube playback controller, including Android **Share → PC Control**
    (`ACTION_SEND`) support.
- **Seerr, Space & Downloads**: native media discovery & request management (Seerr), storage
  cleanup & Google Drive offload (`Space`), and live qBittorrent / Radarr / Sonarr transfer views.
- **Root**: biometric root-approval inbox showing the exact resolved command, reason, timeout, and
  script snapshot hash, with **Approve (biometric)** and **Deny** actions plus execution history.
- **Settings**: root-approval device enrollment, **Notifications** router (per-category App
  switches), push registration status & test buttons, **Agent Usage** & **AgentView** rules,
  connection configuration, and **App updates** (GitHub Releases primary with automatic Tailnet
  mirror fallback, SHA-256 verification, and in-app APK installer).

---

## Notification Router & FCM

`pc-api` routes every unsolicited alert to the **App (FCM)** with per-category and
master switches stored in `~/.local/share/pc-control/notify-settings.json`.

| Category | Sent by | App |
|---|---|---|
| Cat alerts (big picture in app) | `catdetect` | off |
| Download started | Radarr/Sonarr webhook (On Grab) | off |
| Available to watch | Seerr webhook (media available) | off |
| Download problems | Seerr / Radarr / Sonarr / import-watch | on |
| Qwen downloads finished | qBittorrent hook `notify_done.py` | off |
| Backups & system alerts | `config-backup`, `kernel-fix-watch`, `rec-digest` | on |
| Service down | `pc-api` unit watcher | on |
| Root approvals | `rootd` via `pc-api` | on |
| Command results | `rootd` via `pc-api` | on |
| Other messages | `/pc/api/notify` | on |
| Expenses | `server/expenses` poller (new orders to split, collector logged out / parser broken) | on |
| Live download progress | Radarr/Sonarr Grab webhook, Qwen downloads | on |

- **FCM**: data-only, high-priority messages sent via FCM HTTP v1 using
  `~/.config/pc-control/fcm-service-account.json` (never committed). Images (cat alerts, posters)
  are fetched directly over the tailnet (`/pc/api/notify/image/<id>`).
- **Live download progress**: while qBittorrent downloads are active, a short-lived `dataSync`
  foreground service (`LiveDownloadsService.kt`) polls `GET /pc/api/downloads` and posts a promoted
  Android 16 `ProgressStyle` Live Update (status bar chip / Samsung One UI Now Bar), falling back to
  a standard ongoing progress notification on older Android versions.
- **Local scripts**: call `~/remote-pc/lib/pcnotify.py` or `POST /pc/api/notify` with the local
  bearer token in `~/.config/pc-control/local-token`. Radarr/Sonarr/Seerr webhooks authenticate via
  `~/.config/pc-control/hook-secret`.

---

## Expenses & grocery splits (`server/expenses/`)

Deterministic pipeline, no LLM anywhere: collectors -> pure parsers -> `~/.local/state/pc-control/expenses.db`
-> pro-rata split -> Splitwise REST + Cashew App Links. The app's **Expenses** screen (Home -> All routes, or
`pccontrol://expenses` from a push) reviews each pending expense.

| Source | How it is read | Poll |
| --- | --- | --- |
| Bank / card SMS | phone-synced `~/.local/state/pc-control/sms.db` (PNB A/c + CC 3807, HSBC 4167, ICICI 7001, SBI 1803, YES 4309); credits, bill payments, MF/Groww debits, reminders, reversals, OTPs ignored | instantly on `/pc/api/sms/ingest`, plus 5 min |
| Bank / card alerts | Gmail API (`a.neekhar01@gmail.com`, google-workspace-mcp refresh token, read-only) | 5 min |
| Swiggy Instamart | Gmail itemized "order was successfully delivered" emails | 5 min |
| Amazon Now | `wacli` (Amazon Now WhatsApp chat) -> one helium-pilot visit per delivered order | 5 min |
| Blinkit | helium-pilot: `/account/orders` cards -> order page text | 6 h + on a Blinkit card alert |
| Zepto | helium-pilot: captured `/api/v2/order/` + `ORDER_DETAILS` JSON | 6 h + on a Zepto card alert |

- Helium collectors run in their own tab, then close it and put the browser to sleep (unless another client is using it).
- Amazon Now, Blinkit, Zepto and Instamart bank alerts wait up to 30 minutes for an itemized receipt. After a
  final poll, an unmatched charge gets one fallback notification. A late receipt replaces a pending charge silently
  and leaves confirmed or ignored charges closed.
- Card alerts merge into the matching grocery order (amount +-Rs 1, 6 h window) and set the wallet from the card's last 4.
  SMS and email alerts for the same charge collapse into one (exact amount, same card / wallet, +-15 min).
- Categories: learned rules > built-in grocery rules > Cashew history > Cashew associated titles (seeded once from
  `~/.config/pc-control/cashew-seed.db`) > keyword guess (merchant, title, items, time of day for meals; falls back to
  `Miscellaneous`). Guesses are prefilled and marked `category_source: keyword|fallback`, and are learned only once
  changed by hand. Per-item split defaults (`shared_3` / `self` / custom) are learned on confirm.
- A push for a single expense carries `expense_id`, which gives the notification a **Log** button: it confirms as
  self-only (no Splitwise) with the remembered or guessed category. Cashew has no server API, and Android does not let
  a background receiver open another app, so the notification then turns into "Tap to add to Cashew" (App Link).
- Fees, discounts and refunds are spread pro rata by item subtotal. Cashback is informational. Largest-remainder
  rounding keeps shares equal to the amount paid less refunds. `ExpenseSplitMath.kt` ports the same algorithm for the live summary bar.
- Collector health (`ok` / `auth_expired` / `parse_error` / `needs_config` / `error`) is in `GET /pc/api/expenses/pending`;
  a transition to an error status sends one push in the Expenses category.
- Splitwise: by default calls `/api/v3.0/get_group` + `create_expense` inside the logged-in
  secure.splitwise.com session in helium-pilot (same-origin fetch with session cookies + CSRF token, no API key or
  Pro needed). A logged-out session reports `auth_expired` and pushes once; the login is re-checked every 12 h and on
  a manual Sync. An `api_key` in `~/.config/pc-control/splitwise.json` (0600) overrides the session.
- Optional tuning: `~/.config/pc-control/expenses.json` (`lookback_days`, `fast_poll_seconds`, `browser_poll_hours`,
  `browser_poll_window`, `trigger_cooldown_seconds`).

---

## Security Model (`rootd`)

The AI agent on the laptop runs as `ayushlive` without sudo.

> A root command runs only after Ayush approves **that exact command** with his fingerprint on his
> phone. There is no password anywhere in the flow, and nothing on the laptop can approve or enroll
> by itself.

1. **`rootd`** (`/usr/local/lib/rootd/rootd.py`, root-owned) listens on `/run/rootd/rootd.sock` and
   accepts connections only from `ayushlive` and `root`, verified via `SO_PEERCRED`.
2. Submitting `{argv, reason, timeout}` via `rootctl` assigns a random id, random nonce, and 180 s
   expiry, resolves `argv[0]` against a fixed root `PATH`, and rejects invisible/confusable
   characters (control chars except tab/newline, bidi overrides, zero-width chars, lone surrogates).
3. The phone holds an **Android Keystore EC P-256 key** (`BiometricSigner.kt`, StrongBox when
   available) requiring strong biometric authentication via `BiometricPrompt` for every signature;
   enrolling a new fingerprint on the phone invalidates the key.
4. `BiometricSigner.kt` / `RootPayload.kt` constructs and signs the `rootd-v2` payload directly from
   the exact command and metadata displayed in `BiometricPrompt`:
   `rootd-v2\napprove\n<id>\n<nonce>\n<expires>\n<timeout>\n<sha256(reason)>\n<snap_sha256>\n<sha256(canonical_argv)>`.
   `rootd` recomputes the payload from its stored request; any mismatch fails verification.
5. Approvals are single-use. Pending requests are capped at 5, `argv` at 8 KB, and submissions are
   rate-limited. User-writable executables/scripts are snapshotted to `/var/lib/rootd/snap/<id>`
   (`0700`), hashed into `snap_sha256`, executed from the snapshot, and deleted afterward. Commands
   run with a clean environment, cwd `/`, stdin `/dev/null`, process-group timeout kill, and
   audit logging (`/var/log/rootd/audit.jsonl`).
6. **Enrollment requires root**: the app generates its keypair and submits the public key as
   *pending*; Ayush runs `sudo rootd-admin enroll` and enters the 16-character fingerprint computed
   on the phone.

### Threat-model notes

- **App updates are trusted code**: install APK updates only from trusted releases signed with your
  release keystore.
- **The repo is user-writable**: review `git log -p server/` before running `sudo server/install-rootd.sh`.
- **Snapshotted scripts can still read sibling files**: only the script file itself is frozen and
  hashed.
- **FCM carries notification text**: avoid placing secrets in `--reason` or `/pc/api/notify` bodies.

---

## Install

### 1. Laptop user services (no sudo)

```sh
~/code/pc-control/server/install-user.sh
```

Installs `rootctl` to `~/.local/bin`, enables the `pc-api` user unit (`127.0.0.1:1990`), and sets up
`tailscale serve --bg --set-path /pc http://127.0.0.1:1990/pc`.

### 2. Android app

Download and install `pc-control.apk` from
[GitHub Releases](https://github.com/ayushneekhar/pc-control/releases/latest).
Subsequent releases are detected automatically in **Settings → App updates** via `version.json`
(with SHA-256 verification and automatic Tailnet mirror fallback at `/pc/api/ota/apk/*`).

Open the app, grant notifications permission, and verify **Settings → Push notifications** reports
**Registered with the laptop**.

### 3. Root daemon (once, with sudo)

```sh
sudo ~/code/pc-control/server/install-rootd.sh
```

Installs `rootd` and prompts for phone enrollment (in the app: **Settings → Root approvals → Set up**).

Admin commands:

```sh
sudo rootd-admin enroll           # enroll a phone using the code displayed in the app
sudo rootd-admin devices          # list enrolled phones
sudo rootd-admin revoke <code>    # revoke a device
sudo rootd-admin status           # daemon + pending requests
sudo ~/code/pc-control/server/uninstall-rootd.sh [--purge]
```

---

## Using `rootctl`

```sh
rootctl run --reason "install ffmpeg for camrec" -- apt-get install -y ffmpeg
```

Exit codes: command exit code on approval, **126** denied, **125** expired (180 s), **124** timed
out, **3** `rootd` unavailable.

```sh
rootctl submit --reason "..." -- cmd args   # submit and print request id
rootctl wait <id>                           # wait for decision + output
rootctl list | history | cancel <id> | status
```

---

## Development & Releases

### Server tests (Python)

```sh
python3 -I -m unittest discover -s server/tests -v
```

Covers `rootd` canonicalization & protocol hardening, end-to-end `rootd` + `pc-api` + `rootctl`
flows (`fakephone.py`), Chat/T3 adapters, Space manager, Google Drive offload, AgentView, Bazarr
triggers, cat detection snapshots, and WireGuard watchdogs.

### Android builds & GitHub Releases (GitHub Actions)

All Android unit tests and signed release APK builds (one
`./gradlew :app:testReleaseUnitTest :app:assembleRelease` invocation), and GitHub Releases are executed in GitHub Actions via
[`.github/workflows/release.yml`](.github/workflows/release.yml):

- **CI on push to `main`**: runs automatically whenever `android/**` or the workflow changes,
  executing unit tests, building the signed release APK, and uploading `pc-control-release-apk` as a
  workflow artifact.
- **Publishing a release**:
  1. Bump `versionCode` and `versionName` in `android/app/build.gradle.kts` and push to `main`.
  2. Trigger the **Android Build & Release** workflow (`workflow_dispatch`) with
     `publish_release=true` and optional release `notes`:
     ```sh
     gh workflow run release.yml --ref main -f publish_release=true -f notes="Release summary"
     ```
  3. The workflow verifies the tag `v<versionName>` doesn't exist, restores the release keystore and
     `google-services.json` from repository secrets (`PCC_KEYSTORE_BASE64`, `PCC_KEY_ALIAS`,
     `PCC_STORE_PASSWORD`, `PCC_KEY_PASSWORD`, `GOOGLE_SERVICES_JSON`), runs tests + release build,
     computes SHA-256 + size, and publishes `v<versionName>` with `pc-control.apk` and
     `version.json` attached.
- **R8**: builds skip minification by default to keep CI fast. Add `-f minify=true` to the
  `gh workflow run` command (`-Ppcc.minify=true` in Gradle) for a smaller, R8-optimized milestone
  release. Both kinds are signed with the same key and upgrade each other in place.
- **Icons**: `material-icons-extended` is deliberately not a dependency. `android/icons/` holds
  unmodified upstream sources of only the icons in use. After importing a new Material icon, run
  `python3 android/icons/sync-icons.py`.

---

## Repository Layout

- [`android/`](android/) — Native Kotlin + Jetpack Compose Android application (`minSdk 30`,
  `targetSdk 35`, `arm64-v8a`), Gradle Kotlin DSL, and JVM unit tests (`android/app/src/test/`).
- [`server/`](server/) — Python `pc-api`, `rootd`, `rootctl`, systemd units, install scripts, and
  unittest suite (`server/tests/`).
- [`docs/`](docs/) — Architecture specification and design notes.
- [`.github/workflows/release.yml`](.github/workflows/release.yml) — Unified Android CI and GitHub
  Release pipeline.
