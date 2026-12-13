import React, { useCallback, useEffect, useRef, useState } from 'react';
import {
  Download,
  Ear,
  RefreshCw,
  RotateCcw,
  Save,
  Search,
  Sparkles,
  Subtitles,
} from 'lucide-react';
import { api } from '../lib/api';
import {
  formatOffsetDetailed,
  formatTimeMs,
  rankRemoteSubtitles,
} from '../lib/format';
import type {
  TvSubtitleTrack,
  WatchRemoteSubtitle,
  WatchSubtitleCue,
  WatchSubtitleTrack,
} from '../types/api';

const NUDGE_STEPS_MS = [-5000, -500, -100, 0, 100, 500, 5000] as const;

const SUBTITLE_LANGS = [
  { code: 'eng', label: 'English' },
  { code: 'hin', label: 'Hindi' },
  { code: 'spa', label: 'Spanish' },
  { code: 'jpn', label: 'Japanese' },
  { code: 'fre', label: 'French' },
];

export interface SubtitleSyncPanelProps {
  mode: 'web' | 'tv';
  itemId: string;
  mediaSourceId?: string | null;
  sessionId?: string | null;
  deviceName?: string | null;
  activeSubtitleIndex: number | null; // null or <0 means Off
  activeTrackIsExternal: boolean;
  offsetMs: number;
  offsetApplying?: boolean;
  playingFileName?: string | null;
  getCurrentPositionMs: () => number;
  onChangeOffsetMs: (nextOffsetMs: number) => void;
  onAfterFileMutation: (info: {
    subtitleIndex?: number;
    watchTracks?: WatchSubtitleTrack[];
    tvTracks?: TvSubtitleTrack[];
    message: string;
  }) => void;
  onDownloadedSubtitle?: (res: {
    addedTrackIndex?: number | null;
    subtitleTracks: WatchSubtitleTrack[];
  }) => void;
}

export const SubtitleSyncPanel: React.FC<SubtitleSyncPanelProps> = ({
  mode,
  itemId,
  mediaSourceId,
  sessionId,
  deviceName,
  activeSubtitleIndex,
  activeTrackIsExternal,
  offsetMs,
  offsetApplying = false,
  playingFileName,
  getCurrentPositionMs,
  onChangeOffsetMs,
  onAfterFileMutation,
  onDownloadedSubtitle,
}) => {
  const [cues, setCues] = useState<WatchSubtitleCue[]>([]);
  const [cuesLoading, setCuesLoading] = useState(false);
  const [cuesError, setCuesError] = useState<string | null>(null);
  const [canAutoSync, setCanAutoSync] = useState(activeTrackIsExternal);
  const [canShiftFile, setCanShiftFile] = useState(activeTrackIsExternal);
  const [hasBackup, setHasBackup] = useState(false);

  const reloadCuesTimerRef = useRef<number>(0);
  const cuesReqGenRef = useRef<number>(0);
  const latestPropsRef = useRef({
    itemId,
    activeSubtitleIndex,
    offsetMs,
    mediaSourceId,
    getCurrentPositionMs,
  });
  latestPropsRef.current = {
    itemId,
    activeSubtitleIndex,
    offsetMs,
    mediaSourceId,
    getCurrentPositionMs,
  };

  const [autoSyncBusy, setAutoSyncBusy] = useState(false);
  const [saveBusy, setSaveBusy] = useState(false);
  const [restoreBusy, setRestoreBusy] = useState(false);
  const [statusMsg, setStatusMsg] = useState<string | null>(null);
  const [actionError, setActionError] = useState<string | null>(null);

  // Online subtitle search drawer inside sync panel
  const [searchOpen, setSearchOpen] = useState(false);
  const [searchLang, setSearchLang] = useState('eng');
  const [searchLoading, setSearchLoading] = useState(false);
  const [searchResults, setSearchResults] = useState<WatchRemoteSubtitle[]>([]);
  const [downloadingSubId, setDownloadingSubId] = useState<string | null>(null);

  const hasActiveSub = activeSubtitleIndex != null && activeSubtitleIndex >= 0;

  useEffect(() => {
    if (reloadCuesTimerRef.current) {
      window.clearTimeout(reloadCuesTimerRef.current);
      reloadCuesTimerRef.current = 0;
    }
    cuesReqGenRef.current += 1;
    setCanAutoSync(activeTrackIsExternal);
    setCanShiftFile(activeTrackIsExternal);
    setHasBackup(false);
    setCues([]);
    setCuesError(null);
    setStatusMsg(null);
    setActionError(null);
  }, [itemId, activeSubtitleIndex, activeTrackIsExternal]);

  useEffect(() => {
    return () => {
      if (reloadCuesTimerRef.current) {
        window.clearTimeout(reloadCuesTimerRef.current);
        reloadCuesTimerRef.current = 0;
      }
      cuesReqGenRef.current += 1;
    };
  }, []);

  const loadCues = useCallback(
    async (override?: { subtitleIndex?: number | null; offsetMs?: number }) => {
      const latest = latestPropsRef.current;
      const effItemId = latest.itemId;
      const effSubIdx =
        override?.subtitleIndex !== undefined ? override.subtitleIndex : latest.activeSubtitleIndex;
      const effOffsetMs = override?.offsetMs !== undefined ? override.offsetMs : latest.offsetMs;
      if (!effItemId || effSubIdx == null || effSubIdx < 0) return;
      const reqGen = ++cuesReqGenRef.current;
      setCuesLoading(true);
      setCuesError(null);
      try {
        const posMs = Math.max(0, Math.round(latest.getCurrentPositionMs() - effOffsetMs));
        const res = await api.getSubtitleCues({
          itemId: effItemId,
          subtitleIndex: effSubIdx,
          positionMs: posMs,
          windowMs: 25_000,
          mediaSourceId: latest.mediaSourceId,
        });
        if (reqGen !== cuesReqGenRef.current) return;
        if (!res.ok) {
          setCuesError(res.error || 'Could not load cues');
        } else {
          setCues(res.cues || []);
          const shiftAllowed = res.canShiftFile !== undefined ? Boolean(res.canShiftFile) : Boolean(res.canWrite);
          const autoAllowed = res.canAutoSync !== undefined ? Boolean(res.canAutoSync) : Boolean(res.canWrite);
          setCanShiftFile(shiftAllowed);
          setCanAutoSync(autoAllowed);
          setHasBackup(Boolean(res.hasBackup));
        }
      } catch (err) {
        if (reqGen !== cuesReqGenRef.current) return;
        setCuesError(err instanceof Error ? err.message : 'Failed to load cues');
      } finally {
        if (reqGen === cuesReqGenRef.current) {
          setCuesLoading(false);
        }
      }
    },
    [],
  );

  const schedulePostMutationCueReload = useCallback(
    (nextSubIdx?: number | null) => {
      if (reloadCuesTimerRef.current) {
        window.clearTimeout(reloadCuesTimerRef.current);
      }
      const targetIdx =
        nextSubIdx != null && nextSubIdx >= 0 ? nextSubIdx : latestPropsRef.current.activeSubtitleIndex;
      reloadCuesTimerRef.current = window.setTimeout(() => {
        reloadCuesTimerRef.current = 0;
        void loadCues({ subtitleIndex: targetIdx, offsetMs: 0 });
      }, 600);
    },
    [loadCues],
  );

  useEffect(() => {
    if (hasActiveSub) {
      void loadCues();
    }
    // Load cues once when track/item opens
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [itemId, activeSubtitleIndex]);

  const handleHeardItNow = (cue: WatchSubtitleCue) => {
    const nowMs = getCurrentPositionMs();
    const rawOffset = Math.round(nowMs - cue.startMs);
    const clamped = Math.max(-300_000, Math.min(300_000, rawOffset));
    setActionError(null);
    setStatusMsg(`Synced to "${cue.text.slice(0, 42)}${cue.text.length > 42 ? '…' : ''}" (${formatOffsetDetailed(clamped)})`);
    onChangeOffsetMs(clamped);
  };

  const handleNudge = (deltaMs: number) => {
    setActionError(null);
    if (deltaMs === 0) {
      onChangeOffsetMs(0);
      return;
    }
    const next = Math.max(-300_000, Math.min(300_000, Math.round(offsetMs + deltaMs)));
    onChangeOffsetMs(next);
  };

  const handleAutoSync = async () => {
    if (!itemId || activeSubtitleIndex == null || activeSubtitleIndex < 0) return;
    setAutoSyncBusy(true);
    setActionError(null);
    setStatusMsg(null);
    try {
      const res = await api.autoSyncSubtitle({
        itemId,
        subtitleIndex: activeSubtitleIndex,
        mediaSourceId: mediaSourceId || undefined,
        reloadTv: mode === 'tv',
        sessionId: mode === 'tv' ? sessionId : undefined,
        deviceName: mode === 'tv' ? deviceName : undefined,
      });
      if (!res.ok) {
        setActionError(res.error || 'Auto-sync failed');
        return;
      }
      setHasBackup(Boolean(res.hasBackup));
      const scaleNote =
        res.framerateScale && Math.abs(res.framerateScale - 1) > 0.0005
          ? ` · fps ×${res.framerateScale.toFixed(4)}`
          : '';
      const msg = `Auto-synced ${formatOffsetDetailed(res.offsetMs)}${scaleNote}${res.tvReloaded ? ' · TV reloaded' : ''}`;
      setStatusMsg(msg);
      onAfterFileMutation({
        subtitleIndex: res.subtitleIndex,
        watchTracks: res.subtitleTracks,
        tvTracks: res.tvSubtitleTracks,
        message: msg,
      });
      schedulePostMutationCueReload(res.subtitleIndex);
    } catch (err) {
      setActionError(err instanceof Error ? err.message : 'Auto-sync failed');
    } finally {
      setAutoSyncBusy(false);
    }
  };

  const handleSaveToSrt = async () => {
    if (!itemId || activeSubtitleIndex == null || activeSubtitleIndex < 0 || offsetMs === 0) return;
    setSaveBusy(true);
    setActionError(null);
    setStatusMsg(null);
    try {
      const res = await api.shiftSubtitleFile({
        itemId,
        subtitleIndex: activeSubtitleIndex,
        offsetMs: Math.round(offsetMs),
        mediaSourceId: mediaSourceId || undefined,
        reloadTv: mode === 'tv',
        sessionId: mode === 'tv' ? sessionId : undefined,
        deviceName: mode === 'tv' ? deviceName : undefined,
      });
      if (!res.ok) {
        setActionError(res.error || 'Failed to save offset to .srt');
        return;
      }
      setHasBackup(Boolean(res.hasBackup));
      const msg = `Saved ${formatOffsetDetailed(res.offsetMs)} to .srt (${res.cuesShifted} cues)`;
      setStatusMsg(msg);
      onAfterFileMutation({
        subtitleIndex: res.subtitleIndex,
        watchTracks: res.subtitleTracks,
        tvTracks: res.tvSubtitleTracks,
        message: msg,
      });
      schedulePostMutationCueReload(res.subtitleIndex);
    } catch (err) {
      setActionError(err instanceof Error ? err.message : 'Save failed');
    } finally {
      setSaveBusy(false);
    }
  };

  const handleRestoreBackup = async () => {
    if (!itemId || activeSubtitleIndex == null || activeSubtitleIndex < 0) return;
    setRestoreBusy(true);
    setActionError(null);
    setStatusMsg(null);
    try {
      const res = await api.restoreSubtitleFile({
        itemId,
        subtitleIndex: activeSubtitleIndex,
        mediaSourceId: mediaSourceId || undefined,
        reloadTv: mode === 'tv',
        sessionId: mode === 'tv' ? sessionId : undefined,
        deviceName: mode === 'tv' ? deviceName : undefined,
      });
      if (!res.ok) {
        setActionError(res.error || 'Restore failed');
        return;
      }
      setHasBackup(Boolean(res.hasBackup));
      const msg = 'Restored original subtitle (.orig backup)';
      setStatusMsg(msg);
      onAfterFileMutation({
        subtitleIndex: res.subtitleIndex,
        watchTracks: res.subtitleTracks,
        tvTracks: res.tvSubtitleTracks,
        message: msg,
      });
      schedulePostMutationCueReload(res.subtitleIndex);
    } catch (err) {
      setActionError(err instanceof Error ? err.message : 'Restore failed');
    } finally {
      setRestoreBusy(false);
    }
  };

  const runSubSearch = async (lang = searchLang) => {
    if (!itemId) return;
    setSearchLoading(true);
    setActionError(null);
    try {
      const res = await api.searchSubtitles(itemId, lang);
      const ranked = rankRemoteSubtitles(res.results || [], res.mediaFileName || playingFileName);
      setSearchResults(ranked);
    } catch (err) {
      setActionError(err instanceof Error ? err.message : 'Subtitle search failed');
    } finally {
      setSearchLoading(false);
    }
  };

  const handleDownloadRemoteSub = async (subId: string) => {
    setDownloadingSubId(subId);
    setActionError(null);
    try {
      const res = await api.downloadSubtitle(itemId, subId);
      if (!res.ok) {
        setActionError('Failed to download subtitle');
        return;
      }
      setStatusMsg('Downloaded external subtitle');
      setSearchOpen(false);
      onDownloadedSubtitle?.({
        addedTrackIndex: res.addedTrackIndex,
        subtitleTracks: res.subtitleTracks || [],
      });
    } catch (err) {
      setActionError(err instanceof Error ? err.message : 'Download failed');
    } finally {
      setDownloadingSubId(null);
    }
  };

  const anyBusy = autoSyncBusy || saveBusy || restoreBusy;

  return (
    <div className="subsync-box">
      <div className="row-between">
        <div className="row">
          <Subtitles size={16} className="text-accent" />
          <span className="fw-500">Subtitle sync</span>
        </div>
        <div className="row">
          <span className={`pill tabular ${offsetMs !== 0 ? 'pill-ok' : ''}`}>
            {offsetApplying ? 'Applying…' : formatOffsetDetailed(offsetMs)}
          </span>
          <button
            type="button"
            className="btn btn-subtle btn-xs"
            onClick={() => {
              const next = !searchOpen;
              setSearchOpen(next);
              if (next && searchResults.length === 0) void runSubSearch(searchLang);
            }}
          >
            <Search size={13} />
            <span>Download subs</span>
          </button>
        </div>
      </div>

      {actionError && (
        <div className="banner banner-bad" style={{ marginBottom: 0 }}>
          <span>{actionError}</span>
        </div>
      )}

      {statusMsg && (
        <div className="banner banner-ok" style={{ marginBottom: 0 }}>
          <span>{statusMsg}</span>
        </div>
      )}

      {searchOpen && (
        <div className="col" style={{ padding: 10, borderRadius: 12, background: 'var(--bg)', border: '1px solid var(--hairline)' }}>
          <div className="row-between">
            <span className="fs-13 fw-500">Search online subtitles</span>
            <div className="row">
              {SUBTITLE_LANGS.map((l) => (
                <button
                  key={l.code}
                  type="button"
                  className={`chip ${searchLang === l.code ? 'active' : ''}`}
                  style={{ height: 26, padding: '0 9px', fontSize: 11.5 }}
                  onClick={() => {
                    setSearchLang(l.code);
                    void runSubSearch(l.code);
                  }}
                >
                  {l.label}
                </button>
              ))}
            </div>
          </div>
          {searchLoading ? (
            <div className="row text-dim fs-13" style={{ padding: 8 }}>
              <span className="spinner" />
              <span>Searching subtitle providers…</span>
            </div>
          ) : searchResults.length === 0 ? (
            <div className="text-faint fs-12" style={{ padding: 6 }}>
              No results found for this language.
            </div>
          ) : (
            <div className="cue-list" style={{ maxHeight: 190 }}>
              {searchResults.slice(0, 12).map((sub, i) => (
                <div key={sub.id} className="cue-item" style={{ alignItems: 'center' }}>
                  <div className="grow" style={{ minWidth: 0 }}>
                    <div className="fs-13 truncate" title={sub.name}>
                      {i === 0 ? <span className="text-accent">Best · </span> : null}
                      {sub.name}
                    </div>
                    <div className="fs-12 text-faint tabular">
                      {[
                        sub.format?.toUpperCase(),
                        sub.providerName,
                        sub.isHashMatch ? 'Hash match' : null,
                        sub.downloadCount != null ? `${sub.downloadCount} dl` : null,
                      ]
                        .filter(Boolean)
                        .join(' · ')}
                    </div>
                  </div>
                  <button
                    type="button"
                    className="btn btn-subtle btn-xs"
                    disabled={downloadingSubId !== null}
                    onClick={() => void handleDownloadRemoteSub(sub.id)}
                  >
                    {downloadingSubId === sub.id ? (
                      <span className="spinner" style={{ width: 13, height: 13 }} />
                    ) : (
                      <Download size={13} />
                    )}
                    <span>Get</span>
                  </button>
                </div>
              ))}
            </div>
          )}
        </div>
      )}

      {!hasActiveSub ? (
        <div className="text-dim fs-13">
          Select a subtitle track first to use Auto-Sync, 1-tap dialogue sync, or timing nudges.
        </div>
      ) : (
        <>
          {/* Primary Auto-Sync + Save + Undo actions */}
          <div className="row-wrap">
            <button
              type="button"
              className="btn btn-primary btn-sm"
              disabled={anyBusy || !canAutoSync}
              onClick={() => void handleAutoSync()}
              title={
                canAutoSync
                  ? 'Align external subtitle with audio track via ffsubsync'
                  : 'Requires a local external .srt/.vtt/.ass file (download online subs first)'
              }
            >
              {autoSyncBusy ? (
                <span className="spinner" style={{ borderTopColor: '#000' }} />
              ) : (
                <Sparkles size={15} />
              )}
              <span>{autoSyncBusy ? 'Auto-syncing audio…' : 'Auto-Sync with Audio'}</span>
            </button>

            <button
              type="button"
              className="btn btn-subtle btn-sm"
              disabled={anyBusy || !canShiftFile || offsetMs === 0}
              onClick={() => void handleSaveToSrt()}
              title={
                canShiftFile
                  ? 'Permanently write current offset into the external .srt/.vtt file (creates .orig backup)'
                  : 'Save to file requires a local external .srt or .vtt subtitle'
              }
            >
              {saveBusy ? <span className="spinner" /> : <Save size={15} />}
              <span>Save to .srt</span>
            </button>

            {hasBackup && (
              <button
                type="button"
                className="btn btn-warn btn-sm"
                disabled={anyBusy}
                onClick={() => void handleRestoreBackup()}
                title="Restore original subtitle from .orig backup"
              >
                {restoreBusy ? <span className="spinner" /> : <RotateCcw size={15} />}
                <span>Undo (.orig)</span>
              </button>
            )}
          </div>

          {!canAutoSync && (
            <div className="fs-12 text-faint">
              Embedded or read-only subtitle: live timing nudges & 1-tap sync work right away. Download an external subtitle to run Auto-Sync or Save to .srt.
            </div>
          )}
          {canAutoSync && !canShiftFile && (
            <div className="fs-12 text-faint">
              ASS/SSA subtitle: Auto-Sync works directly, while Save to .srt requires an .srt or .vtt file.
            </div>
          )}

          {/* Coarse / Fine Nudges */}
          <div>
            <div className="row-between" style={{ marginBottom: 6 }}>
              <span className="fs-12 text-dim">Timing nudge (subtitles earlier ← / later →)</span>
              <span className="fs-12 text-faint tabular">
                {mode === 'web' ? 'Instant · zero reload' : 'Live TV offset'}
              </span>
            </div>
            <div className="nudge-grid">
              {NUDGE_STEPS_MS.map((step) => {
                const label =
                  step === 0
                    ? 'Reset'
                    : step > 0
                      ? `+${step / 1000}s`
                      : `${step / 1000}s`;
                return (
                  <button
                    key={step}
                    type="button"
                    className="nudge-btn"
                    disabled={anyBusy || (step === 0 && offsetMs === 0)}
                    onClick={() => handleNudge(step)}
                    style={
                      step === 0
                        ? { color: offsetMs !== 0 ? 'var(--accent)' : 'var(--text-faint)' }
                        : undefined
                    }
                  >
                    {label}
                  </button>
                );
              })}
            </div>
          </div>

          {/* 1-Tap "Heard it now" Dialogue Cue Picker */}
          <div className="col" style={{ gap: 6 }}>
            <div className="row-between">
              <div className="row" style={{ gap: 6 }}>
                <Ear size={14} className="text-accent" />
                <span className="fs-12 fw-500">Heard it now — tap the line just spoken</span>
              </div>
              <button
                type="button"
                className="btn btn-ghost btn-xs"
                disabled={cuesLoading}
                onClick={() => void loadCues()}
              >
                <RefreshCw size={12} />
                <span>Refresh</span>
              </button>
            </div>

            {cuesLoading ? (
              <div className="row text-dim fs-12" style={{ padding: '6px 2px' }}>
                <span className="spinner" style={{ width: 14, height: 14 }} />
                <span>Loading nearby dialogue lines…</span>
              </div>
            ) : cuesError ? (
              <div className="fs-12 text-warn">{cuesError}</div>
            ) : cues.length === 0 ? (
              <div className="fs-12 text-faint">
                No dialogue cues found near current playback position. Tap Refresh when dialogue is nearby.
              </div>
            ) : (
              <div className="cue-list">
                {cues.map((cue) => (
                  <button
                    key={`${cue.index}-${cue.startMs}`}
                    type="button"
                    className="cue-item"
                    onClick={() => handleHeardItNow(cue)}
                  >
                    <span className="cue-time">{formatTimeMs(cue.startMs)}</span>
                    <span className="cue-text">{cue.text}</span>
                  </button>
                ))}
              </div>
            )}
          </div>
        </>
      )}
    </div>
  );
};
