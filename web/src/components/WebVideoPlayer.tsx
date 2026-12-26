import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import Hls from 'hls.js';
import {
  ArrowLeft,
  FastForward,
  Gauge,
  ListVideo,
  Maximize,
  Minimize,
  Pause,
  Play,
  RotateCcw,
  RotateCw,
  Settings2,
  SkipForward,
  Subtitles,
  Tv,
  Users,
  Volume2,
  VolumeX,
  X,
} from 'lucide-react';
import { api, ApiError, apiFetchText, authHeaders } from '../lib/api';
import {
  formatOffsetMs,
  formatTimeSec,
  msToTicks,
  ticksToMs,
} from '../lib/format';
import { findActiveCues, parseVttOrSrt, type ParsedCue } from '../lib/vtt';
import type {
  SyncPlayOpenGroup,
  WatchMediaSegment,
  WatchPlaybackInfoResponse,
  WatchQualityOption,
  WatchSubtitleTrack,
} from '../types/api';
import { SubtitleSyncPanel } from './SubtitleSyncPanel';

export interface WebPlayerTarget {
  jellyfinItemId?: string | null;
  tmdbId?: number | null;
  mediaType?: string | null;
  season?: number | null;
  episode?: number | null;
  title?: string;
  startPositionTicks?: number | null;
  mediaSourceId?: string | null;
}

export interface WebPlaybackStopSnapshot {
  jellyfinItemId: string;
  tmdbId?: number | null;
  mediaType?: string | null;
  positionTicks: number;
  runtimeTicks: number;
  completed: boolean;
  syncPromise: Promise<unknown>;
}

interface WebVideoPlayerProps {
  target: WebPlayerTarget;
  projectorName: string;
  onClose: (stopSnapshot?: WebPlaybackStopSnapshot) => void;
  onPlayNext: (nextTarget: WebPlayerTarget) => void;
  onHandoffToProjector: (req: {
    jellyfinItemId: string;
    mediaType: 'movie' | 'episode';
    title: string;
    startPositionTicks: number;
    syncPlayGroupId?: string;
  }) => Promise<void>;
}

type DrawerTab = 'none' | 'subtitles' | 'tracks' | 'chapters' | 'syncplay';

const SPEED_OPTIONS = [0.75, 1, 1.25, 1.5, 2];
const SUB_SIZES: Record<'S' | 'M' | 'L' | 'XL', number> = {
  S: 16,
  M: 21,
  L: 27,
  XL: 34,
};
const SUB_BG_OPTIONS: { id: string; label: string; bg: string }[] = [
  { id: 'off', label: 'Off', bg: 'transparent' },
  { id: 'light', label: 'Light', bg: 'rgba(0,0,0,0.45)' },
  { id: 'med', label: 'Med', bg: 'rgba(0,0,0,0.72)' },
  { id: 'solid', label: 'Solid', bg: 'rgba(0,0,0,0.92)' },
];

function segmentLabel(type: string, hasNext: boolean): string {
  switch (type.toLowerCase()) {
    case 'intro':
      return 'Skip Intro';
    case 'recap':
      return 'Skip Recap';
    case 'outro':
      return hasNext ? 'Next Episode' : 'Skip Credits';
    case 'preview':
      return 'Skip Preview';
    default:
      return 'Skip';
  }
}

export const WebVideoPlayer: React.FC<WebVideoPlayerProps> = ({
  target,
  projectorName,
  onClose,
  onPlayNext,
  onHandoffToProjector,
}) => {
  const containerRef = useRef<HTMLDivElement | null>(null);
  const videoRef = useRef<HTMLVideoElement | null>(null);
  const hlsRef = useRef<Hls | null>(null);

  const [info, setInfo] = useState<WatchPlaybackInfoResponse | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [tailscaleBlocked, setTailscaleBlocked] = useState(false);

  // Stream & tracks
  const [qualityId, setQualityId] = useState<string>('1080p');
  const [audioIndex, setAudioIndex] = useState<number | null>(null);
  const [subtitleTracks, setSubtitleTracks] = useState<WatchSubtitleTrack[]>([]);
  const [selectedSubIdx, setSelectedSubIdx] = useState<number>(-1); // -1 = Off
  const [subOffsetMs, setSubOffsetMs] = useState<number>(0);
  const [subCacheRev, setSubCacheRev] = useState<number>(0);
  const [parsedCues, setParsedCues] = useState<ParsedCue[]>([]);
  const [subLoading, setSubLoading] = useState(false);
  const [subError, setSubError] = useState<string | null>(null);
  const [subSize, setSubSize] = useState<'S' | 'M' | 'L' | 'XL'>('M');
  const [subBgId, setSubBgId] = useState<string>('med');

  // Playback state
  const [playing, setPlaying] = useState(false);
  const [buffering, setBuffering] = useState(false);
  const [currentTimeSec, setCurrentTimeSec] = useState(0);
  const [durationSec, setDurationSec] = useState(0);
  const [volume, setVolume] = useState(1);
  const [muted, setMuted] = useState(false);
  const [speed, setSpeed] = useState(1);
  const [isFullscreen, setIsFullscreen] = useState(false);
  const [controlsVisible, setControlsVisible] = useState(true);
  const [drawer, setDrawer] = useState<DrawerTab>('none');
  const [statusBanner, setStatusBanner] = useState<string | null>(null);

  // SyncPlay groups & sticky auto-rejoin state
  const [syncGroups, setSyncGroups] = useState<SyncPlayOpenGroup[]>([]);
  const [syncLoading, setSyncLoading] = useState(false);
  const [syncStatus, setSyncStatus] = useState<string | null>(null);
  const [syncJoinedGroup, setSyncJoinedGroup] = useState<SyncPlayOpenGroup | null>(null);
  const [syncConnState, setSyncConnState] = useState<'disconnected' | 'connecting' | 'connected' | 'reconnecting'>('disconnected');
  const [handoffBusy, setHandoffBusy] = useState(false);

  const resumeSeekRef = useRef<number | null>(null);
  const hideControlsTimerRef = useRef<number>(0);
  const playbackRequest = useRef<AbortController | null>(null);
  const lastProgressReportRef = useRef<number>(0);
  const stopReportedRef = useRef<{ itemId: string; completed: boolean } | null>(null);
  const syncIntentionalLeaveRef = useRef<boolean>(true);
  const stickySyncGroupRef = useRef<SyncPlayOpenGroup | null>(null);
  const syncSessionRef = useRef<{ jellyfinUrl: string; accessToken: string; deviceId: string } | null>(null);
  const syncWsRef = useRef<WebSocket | null>(null);
  const syncRejoinTimerRef = useRef<number>(0);
  const syncBackoffMsRef = useRef<number>(1000);
  const syncSilentRejoinRef = useRef<boolean>(false);
  const syncDeviceIdRef = useRef<string>(`pc-watch-web-${Math.random().toString(36).slice(2, 8)}`);

  const flashBanner = useCallback((msg: string) => {
    setStatusBanner(msg);
  }, []);

  useEffect(() => {
    if (!statusBanner) return;
    const timer = window.setTimeout(() => setStatusBanner(null), 3500);
    return () => window.clearTimeout(timer);
  }, [statusBanner]);

  useEffect(() => () => window.clearTimeout(hideControlsTimerRef.current), []);

  const bumpControls = useCallback(() => {
    setControlsVisible(true);
    if (hideControlsTimerRef.current) window.clearTimeout(hideControlsTimerRef.current);
    hideControlsTimerRef.current = window.setTimeout(() => {
      if (drawer === 'none' && videoRef.current && !videoRef.current.paused) {
        setControlsVisible(false);
      }
    }, 3800);
  }, [drawer]);

  // 1. Fetch playback-info
  const loadPlaybackInfo = useCallback(
    async (opts?: { audioStreamIndex?: number | null; preserveTimeSec?: number | null }) => {
      playbackRequest.current?.abort();
      const request = new AbortController();
      playbackRequest.current = request;
      setLoading(true);
      setError(null);
      setTailscaleBlocked(false);
      try {
        const res = await api.getPlaybackInfo({
          jellyfinItemId: target.jellyfinItemId || undefined,
          tmdbId: target.tmdbId || undefined,
          mediaType: target.mediaType || undefined,
          season: target.season ?? undefined,
          episode: target.episode ?? undefined,
          audioStreamIndex: opts?.audioStreamIndex ?? undefined,
          mediaSourceId: target.mediaSourceId || undefined,
        }, request.signal);
        if (request.signal.aborted) return;
        setInfo(res);
        setSubtitleTracks(res.subtitleTracks || []);

        // Default to HLS 1080p for rock-solid browser playback (browsers struggle with MKV/AC3 direct streams)
        const preferredHls =
          res.qualityOptions.find((q) => q.isHls && q.id === '1080p') ||
          res.qualityOptions.find((q) => q.isHls) ||
          res.qualityOptions[0];
        if (preferredHls) {
          setQualityId((prev) =>
            opts?.audioStreamIndex != null ? prev : preferredHls.id,
          );
        }

        if (opts?.audioStreamIndex != null) {
          setAudioIndex(opts.audioStreamIndex);
        } else {
          const defAudio =
            res.audioTracks.find((a) => a.isDefault) || res.audioTracks[0] || null;
          setAudioIndex(defAudio ? defAudio.index : null);
        }

        // Only auto-pick default subtitle on initial load
        if (opts?.audioStreamIndex == null) {
          const defSub =
            res.subtitleTracks.find((s) => s.isDefault) ||
            res.subtitleTracks.find((s) => s.isExternal) ||
            null;
          setSelectedSubIdx(defSub ? defSub.index : -1);
          setSubOffsetMs(Math.round((res.subtitleOffsetSeconds || 0) * 1000));
        }

        if (opts?.preserveTimeSec != null && opts.preserveTimeSec > 0) {
          resumeSeekRef.current = opts.preserveTimeSec;
        } else {
          const startTicks = target.startPositionTicks ?? res.resumePositionTicks ?? 0;
          const startSec = ticksToMs(startTicks) / 1000;
          resumeSeekRef.current = startSec > 5 ? startSec : 0;
        }

        const dur = ticksToMs(res.runtimeTicks) / 1000;
        if (dur > 0) setDurationSec(dur);
      } catch (err) {
        if (request.signal.aborted) return;
        if (err instanceof ApiError && err.tailscaleRequired) {
          setTailscaleBlocked(true);
          setError(err.message);
        } else {
          setError(err instanceof Error ? err.message : 'Failed to load stream');
        }
      } finally {
        if (!request.signal.aborted) setLoading(false);
      }
    },
    [target],
  );

  useEffect(() => {
    void loadPlaybackInfo();
    return () => playbackRequest.current?.abort();
  }, [loadPlaybackInfo]);

  const activeQuality: WatchQualityOption | null = useMemo(() => {
    if (!info) return null;
    return (
      info.qualityOptions.find((q) => q.id === qualityId) ||
      info.qualityOptions.find((q) => q.isHls) ||
      info.qualityOptions[0] ||
      null
    );
  }, [info, qualityId]);

  // 2. Attach HLS / Direct stream to <video>
  useEffect(() => {
    const video = videoRef.current;
    if (!video || !activeQuality || !info || error) return;

    if (hlsRef.current) {
      hlsRef.current.destroy();
      hlsRef.current = null;
    }

    const streamUrl = activeQuality.streamUrl;
    const seekTarget = resumeSeekRef.current;

    const onLoadedMeta = () => {
      if (seekTarget != null && seekTarget > 0 && Number.isFinite(seekTarget)) {
        try {
          video.currentTime = seekTarget;
        } catch {
          // ignore if not seekable yet
        }
        resumeSeekRef.current = null;
      }
      const effectiveTimeSec = Number.isFinite(video.currentTime) ? video.currentTime : (seekTarget || 0);
      setCurrentTimeSec(effectiveTimeSec);
      if (Number.isFinite(video.duration) && video.duration > 0) {
        setDurationSec(video.duration);
      }
      video.playbackRate = speed;
      void video.play().catch(() => {
        // Autoplay might require click on some browsers
      });
    };

    video.addEventListener('loadedmetadata', onLoadedMeta, { once: true });

    if (activeQuality.isHls && Hls.isSupported()) {
      const hls = new Hls({
        enableWorker: true,
        lowLatencyMode: false,
        xhrSetup: (xhr) => {
          const hdrs = authHeaders();
          Object.entries(hdrs).forEach(([k, v]) => xhr.setRequestHeader(k, v));
        },
      });
      hlsRef.current = hls;
      hls.loadSource(streamUrl);
      hls.attachMedia(video);
      let recoveries = 0;
      hls.on(Hls.Events.ERROR, (_ev, data) => {
        if (data.fatal) {
          if (++recoveries > 3) {
            setError('The stream was interrupted. Check your connection and try again.');
          } else if (data.type === Hls.ErrorTypes.NETWORK_ERROR) {
            hls.startLoad();
          } else if (data.type === Hls.ErrorTypes.MEDIA_ERROR) {
            hls.recoverMediaError();
          } else {
            setError('Playback error — try switching quality.');
          }
        }
      });
    } else if (activeQuality.isHls && video.canPlayType('application/vnd.apple.mpegurl')) {
      video.src = streamUrl;
    } else {
      video.src = streamUrl;
    }

    return () => {
      video.removeEventListener('loadedmetadata', onLoadedMeta);
      if (hlsRef.current) {
        hlsRef.current.destroy();
        hlsRef.current = null;
      }
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [activeQuality?.streamUrl, activeQuality?.isHls, info?.playSessionId, error]);

  // 3. ZERO-RELOAD WebVTT subtitle loader (NEVER touches <video> or HLS!)
  const activeSubTrack = useMemo(
    () => subtitleTracks.find((t) => t.index === selectedSubIdx) || null,
    [subtitleTracks, selectedSubIdx],
  );

  useEffect(() => {
    setParsedCues([]);
    setSubError(null);
    if (!activeSubTrack || !activeSubTrack.deliveryUrl) {
      setSubLoading(false);
      return;
    }
    const controller = new AbortController();
    setSubLoading(true);
    const sep = activeSubTrack.deliveryUrl.includes('?') ? '&' : '?';
    const url =
      subCacheRev > 0
        ? `${activeSubTrack.deliveryUrl}${sep}v=${subCacheRev}`
        : activeSubTrack.deliveryUrl;

    void apiFetchText(url, controller.signal)
      .then((text) => {
        if (!controller.signal.aborted) {
          setParsedCues(parseVttOrSrt(text));
          setSubError(null);
        }
      })
      .catch((err) => {
        if (!controller.signal.aborted) {
          setParsedCues([]);
          const msg = err instanceof Error ? err.message : 'Failed to load subtitle track';
          setSubError(msg);
          flashBanner(`Subtitle load failed: ${msg}`);
        }
      })
      .finally(() => {
        if (!controller.signal.aborted) setSubLoading(false);
      });

    return () => controller.abort();
  }, [activeSubTrack?.deliveryUrl, subCacheRev, flashBanner]);

  // Keep frame-accurate subtitles without re-rendering the player on every frame.
  const [activeCues, setActiveCues] = useState<ParsedCue[]>([]);
  useEffect(() => {
    const video = videoRef.current;
    if (!video || selectedSubIdx < 0 || !parsedCues.length) {
      setActiveCues([]);
      return;
    }
    let previous: ParsedCue[] | undefined;
    let frame = 0;
    const update = () => {
      const next = findActiveCues(parsedCues, Math.round(video.currentTime * 1000), subOffsetMs);
      if (!previous || previous.length !== next.length || next.some((cue, i) => cue !== previous?.[i])) {
        previous = next;
        setActiveCues(next);
      }
    };
    const tick = () => {
      update();
      frame = window.requestAnimationFrame(tick);
    };
    update();
    video.addEventListener('seeked', update);
    if (playing && !buffering) frame = window.requestAnimationFrame(tick);
    return () => {
      video.removeEventListener('seeked', update);
      window.cancelAnimationFrame(frame);
    };
  }, [playing, buffering, selectedSubIdx, parsedCues, subOffsetMs, error, info?.playSessionId]);

  // 4. Progress reporting back to Jellyfin via /pc/api/watch/progress
  const sendProgress = useCallback(
    (
      event: 'start' | 'progress' | 'stop',
      opts?: { completed?: boolean; positionTicks?: number },
    ): WebPlaybackStopSnapshot | undefined => {
      const v = videoRef.current;
      if (!info) return undefined;
      const completed = Boolean(opts?.completed);
      const rtTicks = info.runtimeTicks || msToTicks(((v?.duration && Number.isFinite(v.duration) ? v.duration : durationSec) || 0) * 1000);
      const rawPosTicks = opts?.positionTicks ?? msToTicks((v?.currentTime ?? currentTimeSec) * 1000);
      const posTicks = completed && rtTicks > 0 ? rtTicks : rawPosTicks;

      if (event === 'stop') {
        const prev = stopReportedRef.current;
        if (prev && prev.itemId === info.jellyfinItemId && prev.completed && !completed) {
          return undefined;
        }
        if (prev && prev.itemId === info.jellyfinItemId && prev.completed === completed) {
          return undefined;
        }
        stopReportedRef.current = { itemId: info.jellyfinItemId, completed };
      }

      const syncPromise = api
        .reportProgress({
          jellyfinItemId: info.jellyfinItemId,
          mediaSourceId: info.mediaSourceId,
          playSessionId: info.playSessionId,
          positionTicks: posTicks,
          runtimeTicks: rtTicks,
          event,
          completed: event === 'stop' ? completed : undefined,
          isPaused: completed ? false : Boolean(v?.paused),
        })
        .catch(() => {});

      if (event === 'stop') {
        return {
          jellyfinItemId: info.jellyfinItemId,
          tmdbId: target.tmdbId,
          mediaType: info.mediaType || target.mediaType,
          positionTicks: completed ? 0 : posTicks,
          runtimeTicks: rtTicks,
          completed,
          syncPromise,
        };
      }
      return undefined;
    },
    [info, durationSec, currentTimeSec, target.tmdbId, target.mediaType],
  );

  // Time updates change sendProgress's fallback position, not the session lifetime.
  const progressRef = useRef(sendProgress);
  useEffect(() => {
    progressRef.current = sendProgress;
  }, [sendProgress]);

  useEffect(() => {
    stopReportedRef.current = null;
    lastProgressReportRef.current = 0;
    if (!info) return;
    return () => {
      progressRef.current('stop');
    };
  }, [info?.jellyfinItemId, info?.playSessionId]);

  // 5. Playback helpers
  const togglePlay = useCallback(() => {
    const v = videoRef.current;
    if (!v) return;
    bumpControls();
    if (v.paused) {
      void v.play().catch(() => {});
    } else {
      v.pause();
    }
  }, [bumpControls]);

  const seekBy = useCallback(
    (deltaSec: number) => {
      const v = videoRef.current;
      if (!v) return;
      bumpControls();
      const maxDur = Number.isFinite(v.duration) && v.duration > 0 ? v.duration : durationSec;
      const next = Math.max(0, Math.min(maxDur || Infinity, v.currentTime + deltaSec));
      v.currentTime = next;
      setCurrentTimeSec(next);
    },
    [bumpControls, durationSec],
  );

  const seekTo = useCallback(
    (sec: number) => {
      const v = videoRef.current;
      if (!v) return;
      const clamped = Math.max(0, sec);
      v.currentTime = clamped;
      setCurrentTimeSec(clamped);
    },
    [],
  );

  const toggleFullscreen = useCallback(() => {
    const el = containerRef.current;
    if (!el) return;
    if (!document.fullscreenElement) {
      void el.requestFullscreen?.().catch(() => {});
    } else {
      void document.exitFullscreen?.().catch(() => {});
    }
  }, []);

  useEffect(() => {
    const onFsChange = () => setIsFullscreen(Boolean(document.fullscreenElement));
    document.addEventListener('fullscreenchange', onFsChange);
    return () => document.removeEventListener('fullscreenchange', onFsChange);
  }, []);

  // Sticky SyncPlay WebSocket + silent auto-rejoin (only intentional Leave Room exits)
  const buildSyncAuthHeader = useCallback((sess: { accessToken: string; deviceId: string }) => {
    return `MediaBrowser Client="PC Control Web", Device="Watch Web", DeviceId="${sess.deviceId}", Version="1.0.0", Token="${sess.accessToken}"`;
  }, []);

  const leaveSyncPlayRoom = useCallback(async (showToastMsg = true) => {
    syncIntentionalLeaveRef.current = true;
    const prevGroup = stickySyncGroupRef.current;
    stickySyncGroupRef.current = null;
    syncSilentRejoinRef.current = false;
    if (syncRejoinTimerRef.current) {
      window.clearTimeout(syncRejoinTimerRef.current);
      syncRejoinTimerRef.current = 0;
    }
    const ws = syncWsRef.current;
    syncWsRef.current = null;
    if (ws) {
      try {
        ws.close(1000, 'user left');
      } catch {
        // ignore
      }
    }
    setSyncJoinedGroup(null);
    setSyncConnState('disconnected');
    setSyncStatus(null);
    const sess = syncSessionRef.current;
    if (prevGroup && sess) {
      void fetch(`${sess.jellyfinUrl.replace(/\/$/, '')}/SyncPlay/Leave`, {
        method: 'POST',
        headers: { Authorization: buildSyncAuthHeader(sess) },
      }).catch(() => {});
    }
    if (showToastMsg && prevGroup) {
      flashBanner('Left SyncPlay room');
    }
  }, [buildSyncAuthHeader, flashBanner]);

  const handleClosePlayer = useCallback(
    (opts?: { completed?: boolean }) => {
      const snap = sendProgress('stop', opts);
      void leaveSyncPlayRoom(false);
      onClose(snap);
    },
    [sendProgress, leaveSyncPlayRoom, onClose],
  );

  const connectAndJoinStickySyncPlay = useCallback(
    async (group: SyncPlayOpenGroup, silentRejoin: boolean) => {
      if (syncIntentionalLeaveRef.current || stickySyncGroupRef.current?.groupId !== group.groupId) {
        return;
      }
      window.clearTimeout(syncRejoinTimerRef.current);
      syncRejoinTimerRef.current = 0;
      syncSilentRejoinRef.current = silentRejoin;
      setSyncConnState(silentRejoin ? 'reconnecting' : 'connecting');

      const scheduleRetry = () => {
        if (syncIntentionalLeaveRef.current || !stickySyncGroupRef.current) return;
        setSyncConnState('reconnecting');
        if (syncRejoinTimerRef.current) window.clearTimeout(syncRejoinTimerRef.current);
        if (!navigator.onLine) return; // The online listener will reconnect.
        const waitMs = syncBackoffMsRef.current;
        syncBackoffMsRef.current = Math.min(15_000, waitMs * 2);
        syncRejoinTimerRef.current = window.setTimeout(() => {
          const targetGroup = stickySyncGroupRef.current;
          if (navigator.onLine && !syncIntentionalLeaveRef.current && targetGroup) {
            void connectAndJoinStickySyncPlay(targetGroup, true);
          }
        }, waitMs);
      };

      try {
        const boot = await api.bootstrapSyncPlaySession(
          syncDeviceIdRef.current,
          'Watch Web',
          silentRejoin,
        );
        if (syncIntentionalLeaveRef.current || stickySyncGroupRef.current?.groupId !== group.groupId) {
          return;
        }
        const sess = {
          jellyfinUrl: boot.jellyfinUrl.replace(/\/$/, ''),
          accessToken: boot.accessToken,
          deviceId: boot.deviceId,
        };
        syncSessionRef.current = sess;
        const auth = buildSyncAuthHeader(sess);

        // Ensure WebSocket is open
        if (!syncWsRef.current || syncWsRef.current.readyState > WebSocket.OPEN) {
          const wsBase = sess.jellyfinUrl.replace(/^https:\/\//i, 'wss://').replace(/^http:\/\//i, 'ws://');
          const wsUrl = `${wsBase}/socket?api_key=${encodeURIComponent(sess.accessToken)}&deviceId=${encodeURIComponent(sess.deviceId)}`;
          const ws = new WebSocket(wsUrl);
          syncWsRef.current = ws;

          ws.onmessage = (ev) => {
            if (syncWsRef.current !== ws) return;
            try {
              const msg = JSON.parse(String(ev.data)) as Record<string, unknown>;
              const mType = String(msg.MessageType || '');
              if (mType === 'SyncPlayGroupUpdate') {
                const data = (msg.Data || {}) as Record<string, unknown>;
                const uType = String(data.Type || '');
                if ((uType === 'GroupLeft' || uType === 'NotInGroup') && !syncIntentionalLeaveRef.current && stickySyncGroupRef.current) {
                  scheduleRetry();
                } else if (uType === 'GroupDoesNotExist' && !syncIntentionalLeaveRef.current) {
                  void leaveSyncPlayRoom(false);
                  flashBanner('SyncPlay room ended');
                } else if (uType === 'PlayQueue') {
                  const pq = (data.Data || {}) as Record<string, unknown>;
                  const playlist = Array.isArray(pq.Playlist) ? pq.Playlist as Record<string, unknown>[] : [];
                  const idx = Number(pq.PlayingItemIndex ?? 0);
                  const cur = playlist[idx] || playlist[0];
                  const plId = cur ? String(cur.PlaylistItemId || '') : '';
                  const isPlaying = Boolean(pq.IsPlaying);
                  const startTicks = Number(pq.StartPositionTicks || 0);
                  let liveMs = ticksToMs(startTicks);
                  if (isPlaying && typeof pq.LastUpdate === 'string') {
                    const parsed = Date.parse(pq.LastUpdate);
                    if (Number.isFinite(parsed) && Date.now() > parsed) {
                      liveMs += Date.now() - parsed;
                    }
                  }
                  const v = videoRef.current;
                  if (v) {
                    const liveSec = liveMs / 1000;
                    if (isPlaying) {
                      // Smooth local catch-up seek BEFORE sending Ready (no room-wide Pause/Buffering!)
                      if (Math.abs(v.currentTime - liveSec) > 0.35) {
                        seekTo(liveSec);
                      }
                      if (v.paused) {
                        void v.play().catch(() => {});
                      }
                    } else {
                      v.pause();
                      if (Math.abs(v.currentTime - liveSec) > 0.35) {
                        seekTo(liveSec);
                      }
                    }
                  }
                  if (plId) {
                    const readyPosTicks = msToTicks((videoRef.current?.currentTime ?? liveMs / 1000) * 1000);
                    void fetch(`${sess.jellyfinUrl}/SyncPlay/Ready`, {
                      method: 'POST',
                      headers: { 'Content-Type': 'application/json', Authorization: auth },
                      body: JSON.stringify({
                        When: new Date().toISOString(),
                        PositionTicks: readyPosTicks,
                        IsPlaying: isPlaying,
                        PlaylistItemId: plId,
                      }),
                    }).catch(() => {});
                  }
                  syncSilentRejoinRef.current = false;
                }
              } else if (mType === 'SyncPlayCommand') {
                const cmd = (msg.Data || {}) as Record<string, unknown>;
                const action = String(cmd.Command || '');
                const posTicks = typeof cmd.PositionTicks === 'number' ? cmd.PositionTicks : null;
                const v = videoRef.current;
                if (!v) return;
                if (action === 'Unpause') {
                  let targetSec = posTicks != null ? ticksToMs(posTicks) / 1000 : v.currentTime;
                  if (typeof cmd.When === 'string') {
                    const whenMs = Date.parse(cmd.When);
                    if (Number.isFinite(whenMs) && Date.now() > whenMs) {
                      targetSec += (Date.now() - whenMs) / 1000;
                    }
                  }
                  if (Math.abs(v.currentTime - targetSec) > 0.35) seekTo(targetSec);
                  if (v.paused) void v.play().catch(() => {});
                } else if (action === 'Pause' || action === 'Stop') {
                  v.pause();
                  if (posTicks != null && Math.abs(v.currentTime - ticksToMs(posTicks) / 1000) > 0.35) {
                    seekTo(ticksToMs(posTicks) / 1000);
                  }
                } else if (action === 'Seek' && posTicks != null) {
                  seekTo(ticksToMs(posTicks) / 1000);
                }
              }
            } catch {
              // ignore malformed frames
            }
          };

          ws.onclose = () => {
            if (syncWsRef.current !== ws) return;
            syncWsRef.current = null;
            if (!syncIntentionalLeaveRef.current && stickySyncGroupRef.current) {
              scheduleRetry();
            }
          };
          ws.onerror = () => {
            try {
              ws.close();
            } catch {
              // ignore
            }
          };
        }

        const res = await fetch(`${sess.jellyfinUrl}/SyncPlay/Join`, {
          method: 'POST',
          headers: { 'Content-Type': 'application/json', Authorization: auth },
          body: JSON.stringify({ GroupId: group.groupId }),
        });
        if (syncIntentionalLeaveRef.current || stickySyncGroupRef.current?.groupId !== group.groupId) return;
        if (res.status === 404) {
          void leaveSyncPlayRoom(false);
          flashBanner('SyncPlay room ended');
          return;
        }
        if (!res.ok) throw new Error(`Jellyfin returned HTTP ${res.status}`);

        syncBackoffMsRef.current = 1000;
        setSyncConnState('connected');
        setSyncStatus(`Joined "${group.groupName}"`);
        if (!silentRejoin) {
          if (group.nowPlayingPositionTicks && group.nowPlayingPositionTicks > 0) {
            seekTo(ticksToMs(group.nowPlayingPositionTicks) / 1000);
          }
          flashBanner(`Joined SyncPlay room "${group.groupName}"`);
        }
      } catch (err) {
        if (!syncIntentionalLeaveRef.current && stickySyncGroupRef.current?.groupId === group.groupId) {
          setSyncStatus(
            err instanceof Error
              ? `Reconnecting to "${group.groupName}"… (${err.message})`
              : `Reconnecting to "${group.groupName}"…`,
          );
          scheduleRetry();
        }
      }
    },
    [buildSyncAuthHeader, flashBanner, leaveSyncPlayRoom, seekTo],
  );

  // Wake up sticky SyncPlay auto-rejoin immediately when browser connectivity returns
  useEffect(() => {
    const onOnline = () => {
      if (!syncIntentionalLeaveRef.current && stickySyncGroupRef.current) {
        syncBackoffMsRef.current = 1000;
        void connectAndJoinStickySyncPlay(stickySyncGroupRef.current, true);
      }
    };
    window.addEventListener('online', onOnline);
    return () => {
      window.removeEventListener('online', onOnline);
      void leaveSyncPlayRoom(false);
    };
  }, [connectAndJoinStickySyncPlay, leaveSyncPlayRoom]);

  // Keyboard shortcuts
  useEffect(() => {
    const onKeyDown = (e: KeyboardEvent) => {
      const tag = (e.target as HTMLElement | null)?.tagName;
      if (tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT') return;
      if (e.key === 'Escape') {
        if (drawer !== 'none') setDrawer('none');
        else handleClosePlayer();
        return;
      }
      if (e.key === ' ' || e.key.toLowerCase() === 'k') {
        e.preventDefault();
        togglePlay();
      } else if (e.key === 'ArrowLeft' || e.key.toLowerCase() === 'j') {
        e.preventDefault();
        seekBy(-10);
      } else if (e.key === 'ArrowRight' || e.key.toLowerCase() === 'l') {
        e.preventDefault();
        seekBy(10);
      } else if (e.key.toLowerCase() === 'm') {
        e.preventDefault();
        if (videoRef.current) {
          const next = !videoRef.current.muted;
          videoRef.current.muted = next;
          setMuted(next);
        }
      } else if (e.key.toLowerCase() === 'f') {
        e.preventDefault();
        toggleFullscreen();
      } else if (e.key.toLowerCase() === 'c') {
        e.preventDefault();
        setDrawer((d) => (d === 'subtitles' ? 'none' : 'subtitles'));
      }
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [drawer, handleClosePlayer, togglePlay, seekBy, toggleFullscreen]);

  // Load SyncPlay rooms when SyncPlay drawer opens
  const loadSyncGroups = useCallback(async () => {
    setSyncLoading(true);
    try {
      const res = await api.getSyncPlayGroups();
      setSyncGroups(res.groups || []);
    } catch {
      setSyncGroups([]);
    } finally {
      setSyncLoading(false);
    }
  }, []);

  useEffect(() => {
    if (drawer === 'syncplay') {
      void loadSyncGroups();
    }
  }, [drawer, loadSyncGroups]);

  const handleJoinSyncPlayGroup = async (group: SyncPlayOpenGroup) => {
    if (!info) return;
    syncIntentionalLeaveRef.current = false;
    stickySyncGroupRef.current = group;
    syncBackoffMsRef.current = 1000;
    setSyncJoinedGroup(group);
    setSyncStatus('Joining SyncPlay room…');
    await connectAndJoinStickySyncPlay(group, false);
  };

  // Active media segment (Skip Intro / Recap / Outro)
  const activeSegment: WatchMediaSegment | null = useMemo(() => {
    const segs = info?.segments || [];
    if (segs.length === 0) return null;
    const posMs = currentTimeSec * 1000;
    return (
      segs.find((s) => {
        const st = ticksToMs(s.startTicks);
        const en = ticksToMs(s.endTicks);
        return en > st && posMs >= st && posMs < en;
      }) || null
    );
  }, [info?.segments, currentTimeSec]);

  const handleSkipSegment = () => {
    if (!activeSegment) return;
    if (activeSegment.type.toLowerCase() === 'outro' && info?.nextEpisode) {
      onPlayNext({
        jellyfinItemId: info.nextEpisode.jellyfinItemId,
        mediaType: 'episode',
        title: info.nextEpisode.title,
      });
      return;
    }
    seekTo(ticksToMs(activeSegment.endTicks) / 1000);
  };

  const handleSwitchQuality = (nextId: string) => {
    if (nextId === qualityId) return;
    const curSec = videoRef.current?.currentTime || currentTimeSec;
    resumeSeekRef.current = curSec;
    setQualityId(nextId);
  };

  const handleSwitchAudio = (nextIdx: number) => {
    if (nextIdx === audioIndex) return;
    const curSec = videoRef.current?.currentTime || currentTimeSec;
    void loadPlaybackInfo({ audioStreamIndex: nextIdx, preserveTimeSec: curSec });
  };

  const handleHandoff = async (syncPlayGroupId?: string) => {
    const jfId = info?.jellyfinItemId || target.jellyfinItemId;
    if (!jfId) return;
    setHandoffBusy(true);
    try {
      const posTicks = msToTicks((videoRef.current?.currentTime || currentTimeSec) * 1000);
      await onHandoffToProjector({
        jellyfinItemId: jfId,
        mediaType: (info?.mediaType || target.mediaType) === 'episode' ? 'episode' : 'movie',
        title: info?.title || target.title || 'Media',
        startPositionTicks: posTicks,
        syncPlayGroupId,
      });
      handleClosePlayer();
    } catch (err) {
      flashBanner(err instanceof Error ? err.message : 'Projector handoff failed');
    } finally {
      setHandoffBusy(false);
    }
  };

  const subBgStyle = SUB_BG_OPTIONS.find((b) => b.id === subBgId)?.bg || 'rgba(0,0,0,0.72)';

  return (
    <div
      ref={containerRef}
      className="player-overlay"
      onMouseMove={bumpControls}
      onTouchStart={bumpControls}
    >
      <div className="player-stage">
        {loading && !info ? (
          <div className="col" style={{ alignItems: 'center', gap: 12 }}>
            <span className="spinner" style={{ width: 28, height: 28 }} />
            <span className="text-dim">Preparing stream…</span>
          </div>
        ) : error ? (
          <div className="auth-card" style={{ maxWidth: 440, textAlign: 'left' }}>
            <div className="status-line">
              <span className="dot dot-warn" />
              <span>{tailscaleBlocked ? 'Tailscale required for browser playback' : 'Playback unavailable'}</span>
            </div>
            <div className="fw-600 fs-15">{error}</div>
            <p className="text-dim fs-13" style={{ margin: 0 }}>
              {tailscaleBlocked
                ? `Video streams are restricted to Tailscale for bandwidth privacy. You can still control and play this title directly on ${projectorName}.`
                : 'Try switching quality or playing on the projector instead.'}
            </p>
            <div className="row-wrap">
              {!tailscaleBlocked && (
                <button
                  type="button"
                  className="btn btn-subtle btn-sm"
                  disabled={loading}
                  onClick={() => void loadPlaybackInfo({ preserveTimeSec: currentTimeSec })}
                >
                  Retry
                </button>
              )}
              {(target.jellyfinItemId || target.tmdbId) && (
                <button
                  type="button"
                  className="btn btn-primary btn-sm"
                  disabled={handoffBusy}
                  onClick={() => void handleHandoff()}
                >
                  <Tv size={15} />
                  <span>Play on {projectorName}</span>
                </button>
              )}
              <button type="button" className="btn btn-subtle btn-sm" onClick={() => handleClosePlayer()}>
                Close
              </button>
            </div>
          </div>
        ) : (
          <>
            <video
              ref={videoRef}
              className="player-video"
              playsInline
              onClick={togglePlay}
              onPlay={() => {
                setPlaying(true);
                setBuffering(false);
                sendProgress('start');
              }}
              onPause={() => {
                setPlaying(false);
                sendProgress('progress');
              }}
              onWaiting={() => setBuffering(true)}
              onPlaying={() => setBuffering(false)}
              onSeeked={(e) => {
                const v = e.currentTarget;
                setCurrentTimeSec(v.currentTime);
              }}
              onTimeUpdate={(e) => {
                const v = e.currentTarget;
                setCurrentTimeSec(v.currentTime);
                if (Number.isFinite(v.duration) && v.duration > 0) {
                  setDurationSec(v.duration);
                }
                const now = Date.now();
                if (now - lastProgressReportRef.current > 10_000) {
                  lastProgressReportRef.current = now;
                  sendProgress('progress');
                }
              }}
              onEnded={() => {
                setPlaying(false);
                if (info?.nextEpisode) {
                  sendProgress('stop', { completed: true });
                  onPlayNext({
                    jellyfinItemId: info.nextEpisode.jellyfinItemId,
                    mediaType: 'episode',
                    title: info.nextEpisode.title,
                  });
                } else {
                  handleClosePlayer({ completed: true });
                }
              }}
              onError={() => {
                // Automatic fallback from Original (Direct) to 1080p HLS if browser rejects MKV/codec
                if (activeQuality && !activeQuality.isHls && info) {
                  const hlsOpt = info.qualityOptions.find((q) => q.isHls);
                  if (hlsOpt) {
                    flashBanner('Direct play unsupported in browser — switched to HLS');
                    setQualityId(hlsOpt.id);
                    return;
                  }
                }
                setError('Browser could not decode this stream.');
              }}
            />

            {buffering && (
              <div
                style={{
                  position: 'absolute',
                  inset: 0,
                  display: 'flex',
                  alignItems: 'center',
                  justifyContent: 'center',
                  pointerEvents: 'none',
                }}
              >
                <span className="spinner" style={{ width: 34, height: 34 }} />
              </div>
            )}

            {/* ZERO-RELOAD WebVTT Subtitle Overlay */}
            {activeCues.length > 0 && (
              <div className={`subtitle-overlay ${controlsVisible ? '' : 'controls-hidden'}`}>
                {activeCues.map((cue) =>
                  cue.lines.map((line, idx) => (
                    <span
                      key={`${cue.index}-${idx}`}
                      className="subtitle-line"
                      style={{
                        fontSize: `${SUB_SIZES[subSize]}px`,
                        backgroundColor: subBgStyle,
                      }}
                    >
                      {line}
                    </span>
                  )),
                )}
              </div>
            )}

            {/* Skip Intro / Recap / Next Episode floating pill */}
            {activeSegment && (
              <button
                type="button"
                className="btn btn-primary btn-sm skip-segment-btn"
                onClick={handleSkipSegment}
              >
                <FastForward size={15} />
                <span>{segmentLabel(activeSegment.type, Boolean(info?.nextEpisode))}</span>
              </button>
            )}

            {/* Subtle non-blocking SyncPlay Reconnecting indicator (visible even when HUD is hidden) */}
            {syncJoinedGroup && syncConnState === 'reconnecting' && (
              <div
                className="pill"
                style={{
                  position: 'absolute',
                  top: 16,
                  right: 16,
                  zIndex: 29,
                  background: 'rgba(20, 20, 20, 0.88)',
                  border: '1px solid rgba(255, 193, 7, 0.5)',
                  color: 'var(--warn)',
                  pointerEvents: 'none',
                }}
              >
                <span className="dot dot-warn" />
                <span>Reconnecting…</span>
              </div>
            )}

            {statusBanner && (
              <div
                className="pill pill-ok"
                style={{
                  position: 'absolute',
                  top: 66,
                  left: '50%',
                  transform: 'translateX(-50%)',
                  zIndex: 28,
                  background: '#141414',
                  border: '1px solid var(--accent)',
                  height: 30,
                  padding: '0 12px',
                }}
              >
                {statusBanner}
              </div>
            )}
          </>
        )}

        {/* Top Bar */}
        {(controlsVisible || Boolean(error) || drawer !== 'none') && (
          <div className="player-topbar">
            <div className="row grow" style={{ minWidth: 0 }}>
              <button
                type="button"
                className="btn-icon"
                style={{ width: 36, height: 36 }}
                onClick={() => handleClosePlayer()}
                aria-label="Close player"
              >
                <ArrowLeft size={18} />
              </button>
              <div className="grow" style={{ minWidth: 0 }}>
                <div className="fw-600 truncate">{info?.title || target.title || 'Playing'}</div>
                {info?.subtitle && (
                  <div className="fs-12 text-dim truncate">{info.subtitle}</div>
                )}
              </div>
            </div>

            {info && (
              <div className="row" style={{ gap: 6 }}>
                {subOffsetMs !== 0 && selectedSubIdx >= 0 && (
                  <button
                    type="button"
                    className="pill pill-ok tabular"
                    onClick={() => setDrawer((d) => (d === 'subtitles' ? 'none' : 'subtitles'))}
                    title="Subtitle offset active"
                  >
                    Sub {formatOffsetMs(subOffsetMs)}
                  </button>
                )}
                <button
                  type="button"
                  className="btn btn-subtle btn-xs"
                  disabled={handoffBusy}
                  onClick={() => void handleHandoff()}
                  title={`Hand off playback to ${projectorName}`}
                >
                  <Tv size={14} />
                  <span>Send to TV</span>
                </button>
              </div>
            )}
          </div>
        )}

        {/* Slide-over Player Drawer (Subtitles & Sync / Tracks & Quality / Chapters / SyncPlay) */}
        {info && drawer !== 'none' && (
          <div className="player-drawer" onClick={(e) => e.stopPropagation()}>
            <div className="row-between">
              <div className="segmented">
                <button
                  type="button"
                  className={`segmented-btn ${drawer === 'subtitles' ? 'active' : ''}`}
                  style={{ height: 30, padding: '0 10px', fontSize: 12 }}
                  onClick={() => setDrawer('subtitles')}
                >
                  Subtitles
                </button>
                <button
                  type="button"
                  className={`segmented-btn ${drawer === 'tracks' ? 'active' : ''}`}
                  style={{ height: 30, padding: '0 10px', fontSize: 12 }}
                  onClick={() => setDrawer('tracks')}
                >
                  Audio & Quality
                </button>
                {(info.chapters?.length || 0) > 0 && (
                  <button
                    type="button"
                    className={`segmented-btn ${drawer === 'chapters' ? 'active' : ''}`}
                    style={{ height: 30, padding: '0 10px', fontSize: 12 }}
                    onClick={() => setDrawer('chapters')}
                  >
                    Chapters
                  </button>
                )}
                <button
                  type="button"
                  className={`segmented-btn ${drawer === 'syncplay' ? 'active' : ''}`}
                  style={{ height: 30, padding: '0 10px', fontSize: 12 }}
                  onClick={() => setDrawer('syncplay')}
                >
                  SyncPlay
                </button>
              </div>
              <button
                type="button"
                className="btn-icon"
                style={{ width: 32, height: 32 }}
                onClick={() => setDrawer('none')}
                aria-label="Close drawer"
              >
                <X size={16} />
              </button>
            </div>

            {drawer === 'subtitles' && (
              <div className="col" style={{ gap: 12 }}>
                {/* Track selector (zero reload!) */}
                <div className="col" style={{ gap: 6 }}>
                  <div className="row-between">
                    <span className="section-label">Subtitle track (zero reload)</span>
                    {subLoading && <span className="spinner" style={{ width: 13, height: 13 }} />}
                  </div>
                  {subError && (
                    <div className="banner banner-bad" style={{ marginBottom: 0 }}>
                      <span>Subtitle failed to load: {subError}</span>
                    </div>
                  )}
                  <div className="list-card">
                    <button
                      type="button"
                      className="list-row"
                      style={{ width: '100%', minHeight: 42, padding: '8px 12px', justifyContent: 'space-between' }}
                      onClick={() => {
                        setSelectedSubIdx(-1);
                        setSubOffsetMs(0);
                      }}
                    >
                      <span className={selectedSubIdx < 0 ? 'text-accent fw-500' : ''}>Off</span>
                      {selectedSubIdx < 0 && <span className="dot dot-ok" />}
                    </button>
                    {subtitleTracks.map((tr) => {
                      const active = tr.index === selectedSubIdx;
                      return (
                        <button
                          key={tr.index}
                          type="button"
                          className="list-row"
                          style={{ width: '100%', minHeight: 44, padding: '8px 12px', justifyContent: 'space-between' }}
                          onClick={() => {
                            setSelectedSubIdx(tr.index);
                            setSubOffsetMs(0);
                            flashBanner(`Subtitles: ${tr.displayTitle || tr.language}`);
                          }}
                        >
                          <div className="col" style={{ gap: 2, textAlign: 'left', minWidth: 0 }}>
                            <span className={`truncate ${active ? 'text-accent fw-500' : ''}`}>
                              {tr.displayTitle || tr.language || `Track ${tr.index}`}
                            </span>
                            <span className="fs-12 text-faint">
                              {tr.isExternal ? 'External' : 'Embedded'}
                              {tr.codec ? ` · ${tr.codec.toUpperCase()}` : ''}
                            </span>
                          </div>
                          {active && <span className="dot dot-ok" />}
                        </button>
                      );
                    })}
                  </div>
                </div>

                {/* Subtitle Style */}
                <div className="row-between" style={{ gap: 8 }}>
                  <div className="row" style={{ gap: 4 }}>
                    <span className="fs-12 text-dim">Size</span>
                    {(['S', 'M', 'L', 'XL'] as const).map((sz) => (
                      <button
                        key={sz}
                        type="button"
                        className={`chip ${subSize === sz ? 'active' : ''}`}
                        style={{ height: 26, padding: '0 8px', fontSize: 11.5 }}
                        onClick={() => setSubSize(sz)}
                      >
                        {sz}
                      </button>
                    ))}
                  </div>
                  <div className="row" style={{ gap: 4 }}>
                    <span className="fs-12 text-dim">BG</span>
                    {SUB_BG_OPTIONS.map((bg) => (
                      <button
                        key={bg.id}
                        type="button"
                        className={`chip ${subBgId === bg.id ? 'active' : ''}`}
                        style={{ height: 26, padding: '0 8px', fontSize: 11.5 }}
                        onClick={() => setSubBgId(bg.id)}
                      >
                        {bg.label}
                      </button>
                    ))}
                  </div>
                </div>

                {/* Full Subtitle Sync Panel (Auto-Sync, Heard-it-now, Nudges, Save .srt, Undo .orig, Download) */}
                <SubtitleSyncPanel
                  mode="web"
                  itemId={info.jellyfinItemId}
                  mediaSourceId={info.mediaSourceId}
                  activeSubtitleIndex={selectedSubIdx >= 0 ? selectedSubIdx : null}
                  activeTrackIsExternal={Boolean(activeSubTrack?.isExternal)}
                  offsetMs={subOffsetMs}
                  getCurrentPositionMs={() => Math.round((videoRef.current?.currentTime || 0) * 1000)}
                  onChangeOffsetMs={(nextMs) => setSubOffsetMs(nextMs)}
                  onAfterFileMutation={({ subtitleIndex, watchTracks, message }) => {
                    if (watchTracks && watchTracks.length > 0) {
                      setSubtitleTracks(watchTracks);
                    }
                    if (subtitleIndex != null && subtitleIndex >= 0) {
                      setSelectedSubIdx(subtitleIndex);
                    }
                    setSubOffsetMs(0);
                    setSubCacheRev((r) => r + 1);
                    flashBanner(message);
                  }}
                  onDownloadedSubtitle={({ addedTrackIndex, subtitleTracks: nextTracks }) => {
                    if (nextTracks.length > 0) setSubtitleTracks(nextTracks);
                    if (addedTrackIndex != null && addedTrackIndex >= 0) {
                      setSelectedSubIdx(addedTrackIndex);
                    }
                    setSubOffsetMs(0);
                    setSubCacheRev((r) => r + 1);
                    flashBanner('Downloaded & activated subtitle');
                  }}
                />
              </div>
            )}

            {drawer === 'tracks' && (
              <div className="col" style={{ gap: 14 }}>
                <div className="col" style={{ gap: 6 }}>
                  <span className="section-label">Video quality</span>
                  <div className="list-card">
                    {info.qualityOptions.map((q) => {
                      const active = q.id === activeQuality?.id;
                      return (
                        <button
                          key={q.id}
                          type="button"
                          className="list-row"
                          style={{ width: '100%', minHeight: 42, padding: '8px 12px', justifyContent: 'space-between' }}
                          onClick={() => handleSwitchQuality(q.id)}
                        >
                          <span className={active ? 'text-accent fw-500' : ''}>{q.label}</span>
                          {active && <span className="dot dot-ok" />}
                        </button>
                      );
                    })}
                  </div>
                </div>

                {info.audioTracks.length > 0 && (
                  <div className="col" style={{ gap: 6 }}>
                    <span className="section-label">Audio track</span>
                    <div className="list-card">
                      {info.audioTracks.map((a) => {
                        const active = a.index === audioIndex;
                        return (
                          <button
                            key={a.index}
                            type="button"
                            className="list-row"
                            style={{ width: '100%', minHeight: 42, padding: '8px 12px', justifyContent: 'space-between' }}
                            onClick={() => handleSwitchAudio(a.index)}
                          >
                            <div className="col" style={{ gap: 2, textAlign: 'left', minWidth: 0 }}>
                              <span className={`truncate ${active ? 'text-accent fw-500' : ''}`}>
                                {a.displayTitle || a.language || `Audio ${a.index}`}
                              </span>
                              <span className="fs-12 text-faint">
                                {[a.codec?.toUpperCase(), a.channels ? `${a.channels}ch` : null]
                                  .filter(Boolean)
                                  .join(' · ')}
                              </span>
                            </div>
                            {active && <span className="dot dot-ok" />}
                          </button>
                        );
                      })}
                    </div>
                  </div>
                )}

                <div className="col" style={{ gap: 6 }}>
                  <span className="section-label">Playback speed</span>
                  <div className="row-wrap">
                    {SPEED_OPTIONS.map((sp) => (
                      <button
                        key={sp}
                        type="button"
                        className={`chip tabular ${speed === sp ? 'active' : ''}`}
                        onClick={() => {
                          setSpeed(sp);
                          if (videoRef.current) videoRef.current.playbackRate = sp;
                        }}
                      >
                        {sp}x
                      </button>
                    ))}
                  </div>
                </div>
              </div>
            )}

            {drawer === 'chapters' && (
              <div className="col" style={{ gap: 6 }}>
                <span className="section-label">Chapters</span>
                <div className="list-card">
                  {(info.chapters || []).map((ch, idx) => {
                    const sec = ticksToMs(ch.startPositionTicks) / 1000;
                    return (
                      <button
                        key={`${ch.name}-${idx}`}
                        type="button"
                        className="list-row"
                        style={{ width: '100%', minHeight: 44, padding: '8px 12px', justifyContent: 'space-between' }}
                        onClick={() => {
                          seekTo(sec);
                          setDrawer('none');
                        }}
                      >
                        <span className="truncate">{ch.name}</span>
                        <span className="fs-12 text-dim tabular">{formatTimeSec(sec)}</span>
                      </button>
                    );
                  })}
                </div>
              </div>
            )}

            {drawer === 'syncplay' && (
              <div className="col" style={{ gap: 10 }}>
                <div className="row-between">
                  <span className="section-label">Jellyfin SyncPlay rooms</span>
                  <button
                    type="button"
                    className="btn btn-ghost btn-xs"
                    onClick={() => void loadSyncGroups()}
                    disabled={syncLoading}
                  >
                    Refresh
                  </button>
                </div>
                {syncJoinedGroup && (
                  <div className="card card-pad col" style={{ gap: 8 }}>
                    <div className="row-between">
                      <div>
                        <div className="fw-500">{syncJoinedGroup.groupName}</div>
                        <div className="fs-12 text-dim">
                          {syncConnState === 'reconnecting'
                            ? 'Connection dropped — automatically rejoining…'
                            : syncConnState === 'connecting'
                            ? 'Connecting…'
                            : 'Connected & synced'}
                        </div>
                      </div>
                      <span className={`pill ${syncConnState === 'reconnecting' ? 'pill-warn' : 'pill-ok'}`}>
                        {syncConnState === 'reconnecting' ? 'Reconnecting…' : 'Synced'}
                      </span>
                    </div>
                    <button
                      type="button"
                      className="btn btn-subtle btn-xs"
                      onClick={() => void leaveSyncPlayRoom(true)}
                    >
                      Leave Room
                    </button>
                  </div>
                )}
                {syncStatus && !syncJoinedGroup && (
                  <div className="banner banner-ok" style={{ marginBottom: 0 }}>
                    <span>{syncStatus}</span>
                  </div>
                )}
                {syncLoading ? (
                  <div className="row text-dim fs-13">
                    <span className="spinner" />
                    <span>Checking active SyncPlay groups…</span>
                  </div>
                ) : syncGroups.length === 0 ? (
                  <div className="card card-pad text-dim fs-13">
                    No open SyncPlay groups right now. Start a group in Jellyfin or tap below to hand off playback to {projectorName}.
                  </div>
                ) : (
                  <div className="list-card">
                    {syncGroups.map((g) => (
                      <div key={g.groupId} className="list-row" style={{ flexDirection: 'column', alignItems: 'stretch', gap: 8 }}>
                        <div className="row-between">
                          <div>
                            <div className="fw-500">{g.groupName}</div>
                            <div className="fs-12 text-dim">
                              {g.state} · {g.participants.join(', ') || 'No participants'}
                            </div>
                          </div>
                          <span className="pill pill-ok">{g.state}</span>
                        </div>
                        {g.nowPlayingTitle && (
                          <div className="fs-12 text-faint">
                            Playing: {g.nowPlayingTitle}
                            {g.nowPlayingEpisodeLabel ? ` · ${g.nowPlayingEpisodeLabel}` : ''}
                          </div>
                        )}
                        <div className="row-wrap">
                          <button
                            type="button"
                            className="btn btn-primary btn-xs"
                            onClick={() => void handleJoinSyncPlayGroup(g)}
                          >
                            Join Here
                          </button>
                          <button
                            type="button"
                            className="btn btn-subtle btn-xs"
                            disabled={handoffBusy}
                            onClick={() => void handleHandoff(g.groupId)}
                          >
                            Join on {projectorName}
                          </button>
                        </div>
                      </div>
                    ))}
                  </div>
                )}
              </div>
            )}
          </div>
        )}

        {/* Bottom Controls Bar */}
        {info && (controlsVisible || drawer !== 'none') && (
          <div className="player-controls">
            {/* Seek slider */}
            <div className="row" style={{ gap: 10 }}>
              <span className="fs-12 tabular text-dim" style={{ minWidth: 52 }}>
                {formatTimeSec(currentTimeSec)}
              </span>
              <input
                type="range"
                min={0}
                max={Math.max(1, durationSec)}
                step={0.5}
                value={Math.min(currentTimeSec, durationSec || currentTimeSec)}
                onChange={(e) => seekTo(Number(e.target.value))}
                style={{ flex: 1 }}
                aria-label="Seek position"
              />
              <span className="fs-12 tabular text-dim" style={{ minWidth: 52, textAlign: 'right' }}>
                {formatTimeSec(durationSec)}
              </span>
            </div>

            <div className="row-between" style={{ flexWrap: 'wrap', gap: 8 }}>
              {/* Left transport controls */}
              <div className="row" style={{ gap: 6 }}>
                <button
                  type="button"
                  className="btn btn-primary btn-sm"
                  style={{ width: 42, padding: 0 }}
                  onClick={togglePlay}
                  aria-label={playing ? 'Pause' : 'Play'}
                >
                  {playing ? <Pause size={18} fill="#000" /> : <Play size={18} fill="#000" />}
                </button>
                <button
                  type="button"
                  className="btn-icon"
                  style={{ width: 36, height: 36 }}
                  onClick={() => seekBy(-10)}
                  title="Back 10s"
                >
                  <RotateCcw size={16} />
                </button>
                <button
                  type="button"
                  className="btn-icon"
                  style={{ width: 36, height: 36 }}
                  onClick={() => seekBy(10)}
                  title="Forward 10s"
                >
                  <RotateCw size={16} />
                </button>

                {info.nextEpisode && (
                  <button
                    type="button"
                    className="btn btn-subtle btn-xs"
                    onClick={() =>
                      onPlayNext({
                        jellyfinItemId: info.nextEpisode!.jellyfinItemId,
                        mediaType: 'episode',
                        title: info.nextEpisode!.title,
                      })
                    }
                  >
                    <SkipForward size={14} />
                    <span>Next Ep</span>
                  </button>
                )}

                <div className="row" style={{ gap: 6, marginLeft: 4 }}>
                  <button
                    type="button"
                    className="btn-icon"
                    style={{ width: 34, height: 34 }}
                    onClick={() => {
                      if (!videoRef.current) return;
                      const next = !muted;
                      videoRef.current.muted = next;
                      setMuted(next);
                    }}
                    aria-label={muted ? 'Unmute' : 'Mute'}
                  >
                    {muted || volume === 0 ? <VolumeX size={16} /> : <Volume2 size={16} />}
                  </button>
                  <input
                    type="range"
                    min={0}
                    max={1}
                    step={0.05}
                    value={muted ? 0 : volume}
                    onChange={(e) => {
                      const val = Number(e.target.value);
                      setVolume(val);
                      if (videoRef.current) {
                        videoRef.current.volume = val;
                        videoRef.current.muted = val === 0;
                        setMuted(val === 0);
                      }
                    }}
                    style={{ width: 76 }}
                    aria-label="Volume"
                  />
                </div>
              </div>

              {/* Right tool buttons */}
              <div className="row" style={{ gap: 6 }}>
                <button
                  type="button"
                  className={`btn btn-xs ${drawer === 'subtitles' ? 'btn-primary' : 'btn-subtle'}`}
                  onClick={() => setDrawer((d) => (d === 'subtitles' ? 'none' : 'subtitles'))}
                >
                  <Subtitles size={14} />
                  <span>Subtitles & Sync</span>
                </button>
                <button
                  type="button"
                  className={`btn btn-xs ${drawer === 'tracks' ? 'btn-primary' : 'btn-subtle'}`}
                  onClick={() => setDrawer((d) => (d === 'tracks' ? 'none' : 'tracks'))}
                >
                  <Settings2 size={14} />
                  <span className="tabular">{activeQuality?.id || 'Quality'}</span>
                </button>
                {(info.chapters?.length || 0) > 0 && (
                  <button
                    type="button"
                    className={`btn btn-xs ${drawer === 'chapters' ? 'btn-primary' : 'btn-subtle'}`}
                    onClick={() => setDrawer((d) => (d === 'chapters' ? 'none' : 'chapters'))}
                    aria-label="Chapters"
                  >
                    <ListVideo size={14} />
                  </button>
                )}
                <button
                  type="button"
                  className={`btn btn-xs ${drawer === 'syncplay' ? 'btn-primary' : 'btn-subtle'}`}
                  onClick={() => setDrawer((d) => (d === 'syncplay' ? 'none' : 'syncplay'))}
                  title="SyncPlay rooms"
                >
                  <Users size={14} />
                </button>
                <button
                  type="button"
                  className="btn btn-subtle btn-xs tabular"
                  onClick={() => {
                    const idx = SPEED_OPTIONS.indexOf(speed);
                    const next = SPEED_OPTIONS[(idx + 1) % SPEED_OPTIONS.length];
                    setSpeed(next);
                    if (videoRef.current) videoRef.current.playbackRate = next;
                  }}
                  title="Cycle playback speed"
                >
                  <Gauge size={13} />
                  <span>{speed}x</span>
                </button>
                <button
                  type="button"
                  className="btn-icon"
                  style={{ width: 34, height: 34 }}
                  onClick={toggleFullscreen}
                  aria-label="Toggle fullscreen"
                >
                  {isFullscreen ? <Minimize size={16} /> : <Maximize size={16} />}
                </button>
              </div>
            </div>
          </div>
        )}
      </div>
    </div>
  );
};
