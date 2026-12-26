import React, { useEffect, useMemo, useRef, useState } from 'react';
import {
  ArrowLeft,
  ChevronDown,
  ChevronLeft,
  ChevronRight,
  ChevronUp,
  Delete,
  FastForward,
  Film,
  Home,
  Keyboard,
  Link2,
  Menu,
  Pause,
  Play,
  Power,
  RefreshCw,
  RotateCcw,
  RotateCw,
  Send,
  Settings,
  SkipBack,
  SkipForward,
  Square,
  Subtitles,
  Tv,
  Unlink,
  Volume1,
  Volume2,
  VolumeX,
} from 'lucide-react';
import {
  formatEndsAt,
  formatTimeSec,
  ticksToMs,
  tvPrimaryTitle,
  tvSecondarySubtitle,
} from '../lib/format';
import { usePlaybackPosition, type ProjectorState } from '../hooks/useProjector';
import { AuthImage } from '../components/AuthImage';
import { SubtitleSyncPanel } from '../components/SubtitleSyncPanel';
import type { DetailTarget } from '../components/ItemDetailModal';

interface RemotePageProps {
  projector: ProjectorState;
  onOpenDetail: (target: DetailTarget) => void;
  onNotify: (msg: string) => void;
}

const SPEED_OPTIONS = [0.5, 0.75, 1, 1.25, 1.5, 1.75, 2];

const QUICK_APPS = [
  { id: 'jellyfin', label: 'Jellyfin', pkgs: ['com.neekhar.jellyfinprojectortv', 'org.jellyfin.androidtv'] },
  { id: 'youtube', label: 'YouTube', pkgs: ['com.google.android.youtube.tv'] },
  { id: 'netflix', label: 'Netflix', pkgs: ['com.netflix.ninja'] },
  { id: 'prime', label: 'Prime Video', pkgs: ['com.amazon.amazonvideo.livingroom'] },
  { id: 'settings', label: 'Settings', pkgs: ['com.android.tv.settings'] },
];

export const RemotePage: React.FC<RemotePageProps> = ({
  projector,
  onOpenDetail,
  onNotify,
}) => {
  const {
    session,
    devices,
    remoteStatus,
    projectorName,
    isProjectorOn,
    powerBusy,
    pairingBusy,
    lastError,
  } = projector;

  const displayedPositionMs = usePlaybackPosition(projector);
  const [inputMode, setInputMode] = useState<'dpad' | 'trackpad'>('dpad');
  const [keyboardOpen, setKeyboardOpen] = useState(false);
  const [tvText, setTvText] = useState('');
  const [sendingText, setSendingText] = useState(false);
  const [pinInput, setPinInput] = useState('');
  const [launchingApp, setLaunchingApp] = useState<string | null>(null);
  const [subSyncOpen, setSubSyncOpen] = useState(true);

  // Local offset state for smooth debounced TV subtitle nudging
  const [localSubOffsetMs, setLocalSubOffsetMs] = useState(0);
  const [offsetApplying, setOffsetApplying] = useState(false);
  const offsetDebounceRef = useRef<number>(0);

  // Keep latest session values accessible inside debounced callbacks
  const nowPlayingItemId = session?.nowPlaying?.itemId || '';
  const activeSubtitleStreamIndex = session?.subtitleStreamIndex ?? null;
  const latestTvSubRef = useRef({
    itemId: nowPlayingItemId,
    subtitleStreamIndex: activeSubtitleStreamIndex,
    setTvSubtitleOffset: projector.setTvSubtitleOffset,
    onNotify,
  });
  latestTvSubRef.current = {
    itemId: nowPlayingItemId,
    subtitleStreamIndex: activeSubtitleStreamIndex,
    setTvSubtitleOffset: projector.setTvSubtitleOffset,
    onNotify,
  };

  // Clear pending debounced TV offset request on item/track change and on unmount
  useEffect(() => {
    if (offsetDebounceRef.current) {
      window.clearTimeout(offsetDebounceRef.current);
      offsetDebounceRef.current = 0;
    }
    return () => {
      if (offsetDebounceRef.current) {
        window.clearTimeout(offsetDebounceRef.current);
        offsetDebounceRef.current = 0;
      }
    };
  }, [nowPlayingItemId, activeSubtitleStreamIndex]);

  // Sync local offset from server session when item, track, or server offset changes
  useEffect(() => {
    setLocalSubOffsetMs(Math.round((session?.subtitleOffsetSeconds || 0) * 1000));
  }, [nowPlayingItemId, activeSubtitleStreamIndex, session?.subtitleOffsetSeconds]);

  // Auto-expand TV keyboard when projector IME becomes active
  const prevImeRef = useRef(false);
  useEffect(() => {
    const active = Boolean(remoteStatus?.imeActive);
    if (active && !prevImeRef.current) {
      setKeyboardOpen(true);
    }
    prevImeRef.current = active;
  }, [remoteStatus?.imeActive]);

  // Physical keyboard shortcuts on desktop (when not focused in an input/textarea/select)
  useEffect(() => {
    const onKeyDown = (e: KeyboardEvent) => {
      const target = e.target as HTMLElement | null;
      const tag = target?.tagName;
      if (tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT' || target?.isContentEditable) {
        return;
      }
      if (e.metaKey || e.ctrlKey || e.altKey) return;

      switch (e.key) {
        case 'ArrowUp':
          e.preventDefault();
          void projector.sendRemoteKey('DPAD_UP');
          break;
        case 'ArrowDown':
          e.preventDefault();
          void projector.sendRemoteKey('DPAD_DOWN');
          break;
        case 'ArrowLeft':
          e.preventDefault();
          void projector.sendRemoteKey('DPAD_LEFT');
          break;
        case 'ArrowRight':
          e.preventDefault();
          void projector.sendRemoteKey('DPAD_RIGHT');
          break;
        case 'Enter':
          e.preventDefault();
          void projector.sendRemoteKey('DPAD_CENTER');
          break;
        case 'Backspace':
        case 'Escape':
          e.preventDefault();
          void projector.sendRemoteKey('BACK');
          break;
        case ' ':
          e.preventDefault();
          if (session?.connected && session.isPlaying) {
            void projector.sendTvCommand({ command: 'PlayPause' });
          } else {
            void projector.sendRemoteKey('MEDIA_PLAY_PAUSE');
          }
          break;
        case 'h':
        case 'H':
          e.preventDefault();
          void projector.sendRemoteKey('HOME');
          break;
        case 'm':
        case 'M':
          e.preventDefault();
          void projector.sendRemoteKey('VOLUME_MUTE');
          break;
        case '+':
        case '=':
          e.preventDefault();
          void projector.sendRemoteKey('VOLUME_UP');
          break;
        case '-':
          e.preventDefault();
          void projector.sendRemoteKey('VOLUME_DOWN');
          break;
        default:
          break;
      }
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [projector, session?.connected, session?.isPlaying]);

  // Trackpad pointer swipe handling
  const swipeStartRef = useRef<{ x: number; y: number } | null>(null);
  const handleTrackpadDown = (e: React.PointerEvent) => {
    swipeStartRef.current = { x: e.clientX, y: e.clientY };
  };
  const handleTrackpadUp = (e: React.PointerEvent) => {
    const start = swipeStartRef.current;
    swipeStartRef.current = null;
    if (!start) return;
    const dx = e.clientX - start.x;
    const dy = e.clientY - start.y;
    const dist = Math.hypot(dx, dy);
    if (dist < 18) {
      void projector.sendRemoteKey('DPAD_CENTER');
      return;
    }
    if (Math.abs(dx) > Math.abs(dy)) {
      void projector.sendRemoteKey(dx > 0 ? 'DPAD_RIGHT' : 'DPAD_LEFT');
    } else {
      void projector.sendRemoteKey(dy > 0 ? 'DPAD_DOWN' : 'DPAD_UP');
    }
  };

  const handleApplyTvSubtitleOffsetMs = (nextMs: number) => {
    setLocalSubOffsetMs(nextMs);
    if (!latestTvSubRef.current.itemId) return;
    if (offsetDebounceRef.current) window.clearTimeout(offsetDebounceRef.current);
    offsetDebounceRef.current = window.setTimeout(async () => {
      offsetDebounceRef.current = 0;
      const { itemId, subtitleStreamIndex, setTvSubtitleOffset, onNotify: notify } =
        latestTvSubRef.current;
      if (!itemId) return;
      setOffsetApplying(true);
      try {
        const clampedSec = Math.max(-60, Math.min(60, Math.round(nextMs / 100) / 10));
        await setTvSubtitleOffset(itemId, subtitleStreamIndex, clampedSec);
      } catch (err) {
        notify(err instanceof Error ? err.message : 'Subtitle offset failed');
      } finally {
        setOffsetApplying(false);
      }
    }, 280);
  };

  const handleSendTvText = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!tvText) return;
    setSendingText(true);
    try {
      const ok = await projector.sendRemoteText(tvText);
      if (ok) {
        setTvText('');
        onNotify('Sent text to projector');
      }
    } finally {
      setSendingText(false);
    }
  };

  const handleLaunchApp = async (appId: string) => {
    setLaunchingApp(appId);
    try {
      await projector.launchApp(appId);
      onNotify(`Launching ${appId} on ${projectorName}`);
    } finally {
      setLaunchingApp(null);
    }
  };

  const np = session?.connected && session.isPlaying ? session.nowPlaying : null;
  const posSec = displayedPositionMs / 1000;
  const durSec = session?.durationSeconds || 0;
  const endsAt = np ? formatEndsAt(posSec, durSec, session?.playbackRate || 1) : null;

  const activeSubTrack = useMemo(() => {
    if (!session || session.subtitleStreamIndex == null || session.subtitleStreamIndex < 0) return null;
    return session.subtitleTracks.find((t) => t.index === session.subtitleStreamIndex) || null;
  }, [session]);

  const activeSegment = useMemo(() => {
    const segs = session?.segments || [];
    if (!np || segs.length === 0) return null;
    return (
      segs.find((s) => {
        const st = ticksToMs(s.startTicks);
        const en = ticksToMs(s.endTicks);
        return en > st && displayedPositionMs >= st && displayedPositionMs < en;
      }) || null
    );
  }, [session?.segments, np, displayedPositionMs]);

  const paired = Boolean(remoteStatus?.paired);
  const remoteConnected = Boolean(remoteStatus?.connected);
  const pairingActive = Boolean(remoteStatus?.pairingActive);
  const activePkg = (remoteStatus?.currentApp || '').toLowerCase();

  return (
    <div>
      {/* Header */}
      <div className="page-header">
        <div>
          <div className="status-line">
            <span
              className={`dot ${
                isProjectorOn ? 'dot-ok' : remoteStatus?.adbFallbackAvailable ? 'dot-warn' : 'dot-faint'
              }`}
            />
            <span>
              {projectorName} · {isProjectorOn ? 'On' : projector.power?.state || 'Standby'}
              {paired
                ? remoteConnected
                  ? ' · Remote connected'
                  : ' · Remote paired'
                : ' · Unpaired'}
              {remoteStatus?.currentAppLabel ? ` · ${remoteStatus.currentAppLabel}` : ''}
            </span>
          </div>
          <h1 className="page-title">Projector Remote</h1>
        </div>

        <div className="row-wrap">
          {devices.length > 1 && (
            <select
              className="input"
              style={{ width: 'auto', height: 36, padding: '0 10px', fontSize: 13 }}
              value={projector.selectedSessionId || session?.sessionId || ''}
              onChange={(e) => {
                const found = devices.find((d) => d.sessionId === e.target.value) || null;
                projector.selectDevice(found);
              }}
              aria-label="Target Jellyfin device"
            >
              {devices.map((d) => (
                <option key={d.sessionId} value={d.sessionId}>
                  {d.deviceName}
                  {d.isPlaying ? ' (Playing)' : ''}
                </option>
              ))}
            </select>
          )}

          <button
            type="button"
            className={`btn btn-sm ${isProjectorOn ? 'btn-subtle' : 'btn-primary'}`}
            disabled={powerBusy}
            onClick={() => void projector.togglePower('toggle')}
          >
            {powerBusy ? (
              <span className="spinner" style={{ width: 14, height: 14 }} />
            ) : (
              <Power size={15} />
            )}
            <span>{isProjectorOn ? 'Sleep' : 'Wake'}</span>
          </button>

          <button
            type="button"
            className="btn-icon"
            style={{ width: 36, height: 36 }}
            onClick={() => void projector.refreshNow()}
            title="Refresh projector state"
            aria-label="Refresh projector state"
          >
            <RefreshCw size={15} />
          </button>
        </div>
      </div>

      {lastError && (
        <div className="banner banner-warn">
          <span>{lastError}</span>
          <button type="button" className="btn btn-ghost btn-xs" onClick={projector.clearError}>
            Dismiss
          </button>
        </div>
      )}

      {/* In-App PIN Pairing Card (shown when unpaired or pairing is active) */}
      {(!paired || pairingActive) && (
        <div className="card card-pad col" style={{ marginBottom: 18, gap: 12 }}>
          <div className="row-between">
            <div className="row">
              <Link2 size={16} className="text-accent" />
              <span className="fw-500">Pair Android TV Remote v2</span>
            </div>
            <span className="pill pill-warn">
              {pairingActive ? 'Waiting for TV PIN' : 'Not paired'}
            </span>
          </div>
          <p className="text-dim fs-13" style={{ margin: 0 }}>
            Pair directly with {projectorName} for instant ~10ms D-Pad, keyboard, and volume control over TLS (ADB fallback remains available).
          </p>

          {!pairingActive ? (
            <div className="row">
              <button
                type="button"
                className="btn btn-primary btn-sm"
                disabled={pairingBusy}
                onClick={() => void projector.startPairing()}
              >
                {pairingBusy ? (
                  <span className="spinner" style={{ borderTopColor: '#000' }} />
                ) : (
                  <Link2 size={15} />
                )}
                <span>Start Pairing (Show PIN on Projector)</span>
              </button>
            </div>
          ) : (
            <form
              className="row-wrap"
              onSubmit={async (e) => {
                e.preventDefault();
                if (!pinInput.trim()) return;
                const ok = await projector.finishPairing(pinInput);
                if (ok) {
                  setPinInput('');
                  onNotify(`Paired with ${projectorName}`);
                }
              }}
            >
              <input
                type="text"
                className="input mono"
                style={{ maxWidth: 200, textTransform: 'uppercase', letterSpacing: 2 }}
                placeholder="Enter TV PIN"
                maxLength={8}
                value={pinInput}
                onChange={(e) => setPinInput(e.target.value.replace(/[^a-zA-Z0-9]/g, '').toUpperCase())}
                autoFocus
              />
              <button
                type="submit"
                className="btn btn-primary btn-sm"
                disabled={pairingBusy || !pinInput.trim()}
              >
                {pairingBusy ? <span className="spinner" style={{ borderTopColor: '#000' }} /> : null}
                <span>Confirm PIN</span>
              </button>
            </form>
          )}
        </div>
      )}

      <div className="remote-grid">
        {/* LEFT COLUMN: Now Playing + Track Switchers + Projector Subtitle Sync */}
        <div className="col" style={{ gap: 16 }}>
          <span className="section-label">Now playing on {projectorName}</span>

          {np && session ? (
            <div className="card card-pad col" style={{ gap: 14 }}>
              {/* Media Info Header */}
              <div className="row" style={{ alignItems: 'flex-start', gap: 14 }}>
                <div
                  style={{
                    width: 72,
                    aspectRatio: '2 / 3',
                    borderRadius: 10,
                    overflow: 'hidden',
                    background: 'var(--surface-raised)',
                    flexShrink: 0,
                  }}
                >
                  <AuthImage
                    src={np.posterUrl || np.backdropUrl}
                    alt={tvPrimaryTitle(np)}
                    style={{ width: '100%', height: '100%', objectFit: 'cover', display: 'block' }}
                    fallback={
                      <div className="poster-fallback">
                        <Film size={20} />
                      </div>
                    }
                  />
                </div>

                <div className="col grow" style={{ gap: 4 }}>
                  <div className="row-between" style={{ alignItems: 'flex-start' }}>
                    <button
                      type="button"
                      style={{ textAlign: 'left', minWidth: 0 }}
                      onClick={() => {
                        if (np.tmdbId && np.tmdbId > 0) {
                          onOpenDetail({
                            id: np.tmdbId,
                            mediaType: np.type.toLowerCase() === 'episode' ? 'tv' : 'movie',
                            seedTitle: tvPrimaryTitle(np),
                            seedPoster: np.posterUrl,
                            seedBackdrop: np.backdropUrl,
                          });
                        }
                      }}
                    >
                      <div className="fw-600 fs-15">{tvPrimaryTitle(np)}</div>
                      {tvSecondarySubtitle(np) && (
                        <div className="text-dim fs-13">{tvSecondarySubtitle(np)}</div>
                      )}
                    </button>
                    <span className={`pill ${session.isPaused ? 'pill-warn' : 'pill-ok'}`}>
                      {session.isPaused ? 'Paused' : 'Playing'}
                    </span>
                  </div>

                  <div className="row-wrap fs-12 text-faint tabular" style={{ marginTop: 4 }}>
                    {endsAt && <span>{endsAt}</span>}
                    {session.playbackRate && session.playbackRate !== 1 && (
                      <span>· {session.playbackRate}x</span>
                    )}
                    {session.client && <span>· {session.client}</span>}
                  </div>

                  {activeSegment && (
                    <div style={{ marginTop: 6 }}>
                      <button
                        type="button"
                        className="btn btn-primary btn-xs"
                        onClick={() =>
                          void projector.sendTvCommand({
                            command: 'Seek',
                            seekPositionTicks: activeSegment.endTicks,
                          })
                        }
                      >
                        <FastForward size={13} />
                        <span>Skip {activeSegment.type}</span>
                      </button>
                    </div>
                  )}
                </div>
              </div>

              {/* Seek Slider */}
              {durSec > 0 && (
                <div className="col" style={{ gap: 4 }}>
                  <input
                    type="range"
                    min={0}
                    max={durSec}
                    step={1}
                    value={Math.min(posSec, durSec)}
                    disabled={!session.canSeek}
                    onChange={(e) =>
                      void projector.sendTvCommand({
                        command: 'Seek',
                        positionSeconds: Number(e.target.value),
                      })
                    }
                    aria-label="Projector seek position"
                  />
                  <div className="row-between fs-12 text-dim tabular">
                    <span>{formatTimeSec(posSec)}</span>
                    <span>-{formatTimeSec(Math.max(0, durSec - posSec))}</span>
                  </div>
                </div>
              )}

              {/* Transport Controls */}
              <div className="row-wrap" style={{ justifyContent: 'center', gap: 8 }}>
                <button
                  type="button"
                  className="btn-icon"
                  onClick={() => void projector.sendTvCommand({ command: 'PreviousTrack' })}
                  title="Previous"
                >
                  <SkipBack size={16} />
                </button>
                <button
                  type="button"
                  className="btn btn-subtle btn-xs tabular"
                  style={{ height: 40 }}
                  onClick={() =>
                    void projector.sendTvCommand({ command: 'SeekRelative', deltaSeconds: -30 })
                  }
                >
                  -30s
                </button>
                <button
                  type="button"
                  className="btn btn-subtle btn-xs tabular"
                  style={{ height: 40 }}
                  onClick={() =>
                    void projector.sendTvCommand({ command: 'SeekRelative', deltaSeconds: -10 })
                  }
                >
                  <RotateCcw size={14} /> 10s
                </button>
                <button
                  type="button"
                  className="btn btn-primary"
                  style={{ width: 54, height: 44, padding: 0 }}
                  onClick={() => void projector.sendTvCommand({ command: 'PlayPause' })}
                  aria-label={session.isPaused ? 'Play' : 'Pause'}
                >
                  {session.isPaused ? <Play size={20} fill="#000" /> : <Pause size={20} fill="#000" />}
                </button>
                <button
                  type="button"
                  className="btn btn-subtle btn-xs tabular"
                  style={{ height: 40 }}
                  onClick={() =>
                    void projector.sendTvCommand({ command: 'SeekRelative', deltaSeconds: 10 })
                  }
                >
                  10s <RotateCw size={14} />
                </button>
                <button
                  type="button"
                  className="btn btn-subtle btn-xs tabular"
                  style={{ height: 40 }}
                  onClick={() =>
                    void projector.sendTvCommand({ command: 'SeekRelative', deltaSeconds: 30 })
                  }
                >
                  +30s
                </button>
                <button
                  type="button"
                  className="btn-icon"
                  onClick={() => void projector.sendTvCommand({ command: 'NextTrack' })}
                  title="Next"
                >
                  <SkipForward size={16} />
                </button>
                <button
                  type="button"
                  className="btn-icon"
                  onClick={() => void projector.sendTvCommand({ command: 'Stop' })}
                  title="Stop playback"
                >
                  <Square size={15} />
                </button>
              </div>

              {/* Audio & Subtitle Track Selectors + Speed */}
              <div
                style={{
                  display: 'grid',
                  gridTemplateColumns: 'repeat(auto-fit, minmax(180px, 1fr))',
                  gap: 10,
                  paddingTop: 8,
                  borderTop: '1px solid var(--hairline)',
                }}
              >
                <label className="col" style={{ gap: 5 }}>
                  <span className="fs-12 text-dim">Audio track</span>
                  <select
                    className="input"
                    style={{ height: 38, padding: '0 10px', fontSize: 13 }}
                    value={session.audioStreamIndex ?? ''}
                    onChange={(e) => {
                      const idx = Number(e.target.value);
                      if (Number.isFinite(idx)) {
                        void projector.sendTvCommand({ command: 'SetAudioStreamIndex', index: idx });
                      }
                    }}
                  >
                    {session.audioTracks.map((a) => (
                      <option key={a.index} value={a.index}>
                        {a.displayTitle || a.language || `Audio ${a.index}`}
                      </option>
                    ))}
                  </select>
                </label>

                <label className="col" style={{ gap: 5 }}>
                  <span className="fs-12 text-dim">Subtitle track</span>
                  <select
                    className="input"
                    style={{ height: 38, padding: '0 10px', fontSize: 13 }}
                    value={session.subtitleStreamIndex ?? -1}
                    onChange={(e) => {
                      const idx = Number(e.target.value);
                      if (Number.isFinite(idx)) {
                        void projector.sendTvCommand({
                          command: 'SetSubtitleStreamIndex',
                          index: idx,
                          reload: idx >= 0,
                        });
                      }
                    }}
                  >
                    <option value={-1}>Off</option>
                    {session.subtitleTracks.map((s) => (
                      <option key={s.index} value={s.index}>
                        {s.displayTitle || s.language || `Track ${s.index}`}
                        {s.isExternal ? ' (External)' : ''}
                      </option>
                    ))}
                  </select>
                </label>

                <label className="col" style={{ gap: 5 }}>
                  <span className="fs-12 text-dim">Speed</span>
                  <select
                    className="input tabular"
                    style={{ height: 38, padding: '0 10px', fontSize: 13 }}
                    value={session.playbackRate || 1}
                    onChange={(e) => {
                      const rate = Number(e.target.value);
                      if (Number.isFinite(rate)) {
                        void projector.sendTvCommand({
                          command: 'SetPlaybackRate',
                          playbackRate: rate,
                        });
                      }
                    }}
                  >
                    {SPEED_OPTIONS.map((sp) => (
                      <option key={sp} value={sp}>
                        {sp}x
                      </option>
                    ))}
                  </select>
                </label>
              </div>
            </div>
          ) : (
            <div className="card card-pad col" style={{ gap: 12 }}>
              <div className="row">
                <Tv size={20} className="text-dim" />
                <div>
                  <div className="fw-500">Nothing playing on {projectorName}</div>
                  <div className="fs-12 text-faint">
                    {session?.connected
                      ? `Jellyfin TV is connected (${session.deviceName}) and ready for playback.`
                      : 'Launch Jellyfin TV or pick a movie from the Watch tab to start automatically.'}
                  </div>
                </div>
              </div>
              <div className="row-wrap">
                <button
                  type="button"
                  className="btn btn-primary btn-sm"
                  disabled={launchingApp === 'jellyfin'}
                  onClick={() => void handleLaunchApp('jellyfin')}
                >
                  <Film size={15} />
                  <span>Launch Jellyfin TV</span>
                </button>
                {!isProjectorOn && (
                  <button
                    type="button"
                    className="btn btn-subtle btn-sm"
                    disabled={powerBusy}
                    onClick={() => void projector.togglePower('on')}
                  >
                    <Power size={15} />
                    <span>Wake {projectorName}</span>
                  </button>
                )}
              </div>
            </div>
          )}

          {/* Full Projector Subtitle Sync Panel */}
          {np && session && (
            <div className="col" style={{ gap: 8 }}>
              <div className="row-between">
                <span className="section-label">Projector subtitle sync</span>
                <button
                  type="button"
                  className="btn btn-ghost btn-xs"
                  onClick={() => setSubSyncOpen((o) => !o)}
                >
                  <Subtitles size={13} />
                  <span>{subSyncOpen ? 'Hide' : 'Show'}</span>
                </button>
              </div>
              {subSyncOpen && (
                <SubtitleSyncPanel
                  mode="tv"
                  itemId={np.itemId}
                  sessionId={session.sessionId}
                  deviceName={session.deviceName}
                  activeSubtitleIndex={
                    session.subtitleStreamIndex != null && session.subtitleStreamIndex >= 0
                      ? session.subtitleStreamIndex
                      : null
                  }
                  activeTrackIsExternal={Boolean(activeSubTrack?.isExternal)}
                  offsetMs={localSubOffsetMs}
                  offsetApplying={offsetApplying}
                  playingFileName={np.fileName}
                  getCurrentPositionMs={() => displayedPositionMs}
                  onChangeOffsetMs={handleApplyTvSubtitleOffsetMs}
                  onAfterFileMutation={({ message }) => {
                    setLocalSubOffsetMs(0);
                    onNotify(message);
                    void projector.refreshNow();
                  }}
                  onDownloadedSubtitle={() => {
                    // Server already pushes SetSubtitleStreamIndex(Reload=true, Version=...) to active TV sessions
                    onNotify('Downloaded subtitle & sent to projector');
                    void projector.refreshNow();
                  }}
                />
              )}
            </div>
          )}
        </div>

        {/* RIGHT COLUMN: D-Pad / Trackpad + Hardware + Keyboard + Quick Apps */}
        <div className="col" style={{ gap: 14 }}>
          <div className="row-between">
            <span className="section-label">Remote control</span>
            <div className="segmented">
              <button
                type="button"
                className={`segmented-btn ${inputMode === 'dpad' ? 'active' : ''}`}
                style={{ height: 30, padding: '0 12px', fontSize: 12 }}
                onClick={() => setInputMode('dpad')}
              >
                D-Pad
              </button>
              <button
                type="button"
                className={`segmented-btn ${inputMode === 'trackpad' ? 'active' : ''}`}
                style={{ height: 30, padding: '0 12px', fontSize: 12 }}
                onClick={() => setInputMode('trackpad')}
              >
                Trackpad
              </button>
            </div>
          </div>

          <div className="card card-pad col" style={{ gap: 14 }}>
            {/* D-Pad or Trackpad */}
            {inputMode === 'dpad' ? (
              <div className="dpad-shell" role="group" aria-label="D-Pad navigation">
                <div />
                <button
                  type="button"
                  className="dpad-btn"
                  onClick={() => void projector.sendRemoteKey('DPAD_UP')}
                  aria-label="Up"
                >
                  <ChevronUp size={26} />
                </button>
                <div />

                <button
                  type="button"
                  className="dpad-btn"
                  onClick={() => void projector.sendRemoteKey('DPAD_LEFT')}
                  aria-label="Left"
                >
                  <ChevronLeft size={26} />
                </button>
                <button
                  type="button"
                  className="dpad-ok"
                  onClick={() => void projector.sendRemoteKey('DPAD_CENTER')}
                  aria-label="OK"
                >
                  OK
                </button>
                <button
                  type="button"
                  className="dpad-btn"
                  onClick={() => void projector.sendRemoteKey('DPAD_RIGHT')}
                  aria-label="Right"
                >
                  <ChevronRight size={26} />
                </button>

                <div />
                <button
                  type="button"
                  className="dpad-btn"
                  onClick={() => void projector.sendRemoteKey('DPAD_DOWN')}
                  aria-label="Down"
                >
                  <ChevronDown size={26} />
                </button>
                <div />
              </div>
            ) : (
              <div
                className="trackpad-surface"
                onPointerDown={handleTrackpadDown}
                onPointerUp={handleTrackpadUp}
                role="button"
                tabIndex={0}
                aria-label="Swipe trackpad"
              >
                <span className="fw-500">Swipe to navigate</span>
                <span className="fs-12 text-faint">Tap anywhere for OK</span>
              </div>
            )}

            {/* Hardware Navigation Row */}
            <div className="hw-row">
              <button
                type="button"
                className="btn btn-subtle btn-sm"
                onClick={() => void projector.sendRemoteKey('BACK')}
                title="Back (Esc / Backspace)"
              >
                <ArrowLeft size={16} />
                <span>Back</span>
              </button>
              <button
                type="button"
                className="btn btn-subtle btn-sm"
                onClick={() => void projector.sendRemoteKey('HOME')}
                title="Home (H)"
              >
                <Home size={16} />
                <span>Home</span>
              </button>
              <button
                type="button"
                className="btn btn-subtle btn-sm"
                onClick={() => void projector.sendRemoteKey('MENU')}
                title="Menu"
              >
                <Menu size={16} />
                <span>Menu</span>
              </button>
              <button
                type="button"
                className={`btn btn-sm ${keyboardOpen ? 'btn-primary' : 'btn-subtle'}`}
                onClick={() => setKeyboardOpen((o) => !o)}
                title="TV Keyboard"
              >
                <Keyboard size={16} />
                <span>Keys</span>
              </button>
            </div>

            {/* Volume Row */}
            <div className="vol-row">
              <button
                type="button"
                className="btn btn-subtle btn-sm"
                onClick={() => void projector.sendRemoteKey('VOLUME_DOWN')}
                title="Volume Down (-)"
              >
                <Volume1 size={16} />
                <span>Vol −</span>
              </button>
              <button
                type="button"
                className={`btn btn-sm ${remoteStatus?.muted ? 'btn-warn' : 'btn-subtle'}`}
                onClick={() => void projector.sendRemoteKey('VOLUME_MUTE')}
                title="Mute (M)"
              >
                <VolumeX size={16} />
                <span>{remoteStatus?.muted ? 'Muted' : 'Mute'}</span>
              </button>
              <button
                type="button"
                className="btn btn-subtle btn-sm"
                onClick={() => void projector.sendRemoteKey('VOLUME_UP')}
                title="Volume Up (+)"
              >
                <Volume2 size={16} />
                <span>Vol +</span>
              </button>
            </div>

            {/* Expandable TV Keyboard Input */}
            {keyboardOpen && (
              <form
                onSubmit={handleSendTvText}
                className="col"
                style={{
                  gap: 8,
                  paddingTop: 10,
                  borderTop: '1px solid var(--hairline)',
                }}
              >
                <div className="row-between">
                  <span className="fs-12 text-dim">
                    TV keyboard {remoteStatus?.imeActive ? '· Input field active on TV' : ''}
                  </span>
                  <div className="row" style={{ gap: 4 }}>
                    <button
                      type="button"
                      className="btn btn-subtle btn-xs"
                      onClick={() => void projector.sendRemoteKey('DEL')}
                      title="Send Backspace to TV"
                    >
                      <Delete size={13} />
                      <span>Del</span>
                    </button>
                    <button
                      type="button"
                      className="btn btn-subtle btn-xs"
                      onClick={() => void projector.sendRemoteKey('ENTER')}
                      title="Send Enter to TV"
                    >
                      <span>Enter</span>
                    </button>
                  </div>
                </div>
                <div className="row" style={{ gap: 6 }}>
                  <input
                    type="text"
                    className="input grow"
                    placeholder={remoteStatus?.imeHint || 'Type into TV search box…'}
                    value={tvText}
                    onChange={(e) => setTvText(e.target.value)}
                    disabled={sendingText}
                  />
                  <button
                    type="submit"
                    className="btn btn-primary"
                    disabled={sendingText || !tvText}
                    aria-label="Send text to projector"
                  >
                    {sendingText ? (
                      <span className="spinner" style={{ borderTopColor: '#000' }} />
                    ) : (
                      <Send size={16} />
                    )}
                  </button>
                </div>
              </form>
            )}
          </div>

          {/* Quick Launch Apps */}
          <div className="col" style={{ gap: 8 }}>
            <span className="section-label">
              Quick launch
              {remoteStatus?.currentAppLabel ? ` · Now in ${remoteStatus.currentAppLabel}` : ''}
            </span>
            <div className="row-wrap">
              {QUICK_APPS.map((app) => {
                const isActive = app.pkgs.some((p) => p === activePkg);
                return (
                  <button
                    key={app.id}
                    type="button"
                    className={`btn btn-sm ${isActive ? 'btn-primary' : 'btn-subtle'}`}
                    disabled={launchingApp !== null}
                    onClick={() => void handleLaunchApp(app.id)}
                  >
                    {launchingApp === app.id ? (
                      <span className="spinner" style={{ width: 13, height: 13 }} />
                    ) : app.id === 'settings' ? (
                      <Settings size={14} />
                    ) : (
                      <Tv size={14} />
                    )}
                    <span>{app.label}</span>
                  </button>
                );
              })}
            </div>
          </div>

          {/* Desktop Keyboard Shortcut Hint + Unpair */}
          <div className="card card-pad row-between" style={{ flexWrap: 'wrap', gap: 10 }}>
            <div className="fs-12 text-faint">
              Keyboard: <span className="text-dim">Arrows</span> D-Pad ·{' '}
              <span className="text-dim">Enter</span> OK ·{' '}
              <span className="text-dim">Esc/Bksp</span> Back ·{' '}
              <span className="text-dim">Space</span> Play/Pause ·{' '}
              <span className="text-dim">H</span> Home ·{' '}
              <span className="text-dim">+ / − / M</span> Vol
            </div>
            {paired && (
              <button
                type="button"
                className="btn btn-ghost btn-xs text-faint"
                disabled={pairingBusy}
                onClick={() => void projector.unpair()}
                title="Unpair Android TV Remote certificate"
              >
                <Unlink size={13} />
                <span>Unpair</span>
              </button>
            )}
          </div>
        </div>
      </div>
    </div>
  );
};
