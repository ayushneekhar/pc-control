import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { api, connectSse } from '../lib/api';
import { ticksToMs } from '../lib/format';
import type {
  PlayOnTvRequest,
  PlayOnTvResponse,
  ProjectorPowerResponse,
  ProjectorRemoteStatusResponse,
  TvCommandRequest,
  TvDeviceInfo,
  TvSessionResponse,
} from '../types/api';

export interface ProjectorState {
  session: TvSessionResponse | null;
  devices: TvDeviceInfo[];
  selectedSessionId: string | null;
  selectedDeviceName: string | null;
  power: ProjectorPowerResponse | null;
  remoteStatus: ProjectorRemoteStatusResponse | null;
  sseConnected: boolean;
  displayedPositionMs: number;
  powerBusy: boolean;
  pairingBusy: boolean;
  lastError: string | null;
  projectorName: string;
  isProjectorOn: boolean;
  selectDevice: (device: TvDeviceInfo | null) => void;
  refreshNow: () => Promise<void>;
  refreshRemoteStatus: () => Promise<void>;
  playOnProjector: (req: PlayOnTvRequest) => Promise<PlayOnTvResponse>;
  sendTvCommand: (cmd: Omit<TvCommandRequest, 'sessionId' | 'deviceName'>) => Promise<void>;
  setTvSubtitleOffset: (itemId: string, subtitleStreamIndex: number | null, offsetSeconds: number) => Promise<void>;
  togglePower: (action?: 'on' | 'off' | 'toggle') => Promise<void>;
  sendRemoteKey: (key: string, direction?: 'SHORT' | 'START_LONG' | 'END_LONG') => Promise<void>;
  sendRemoteText: (text: string) => Promise<boolean>;
  launchApp: (app: string) => Promise<void>;
  startPairing: () => Promise<void>;
  finishPairing: (code: string) => Promise<boolean>;
  unpair: () => Promise<void>;
  clearError: () => void;
}

export function useProjector(enabled: boolean, remoteTabActive: boolean): ProjectorState {
  const [session, setSession] = useState<TvSessionResponse | null>(null);
  const [devices, setDevices] = useState<TvDeviceInfo[]>([]);
  const [selectedSessionId, setSelectedSessionId] = useState<string | null>(null);
  const [selectedDeviceName, setSelectedDeviceName] = useState<string | null>(null);
  const [power, setPower] = useState<ProjectorPowerResponse | null>(null);
  const [remoteStatus, setRemoteStatus] = useState<ProjectorRemoteStatusResponse | null>(null);
  const [sseConnected, setSseConnected] = useState(false);
  const [powerBusy, setPowerBusy] = useState(false);
  const [pairingBusy, setPairingBusy] = useState(false);
  const [lastError, setLastError] = useState<string | null>(null);

  // Smooth local position interpolation between server ticks
  const [displayedPositionMs, setDisplayedPositionMs] = useState(0);
  const anchorRef = useRef<{ posMs: number; atMs: number; playing: boolean; rate: number; durationMs: number }>({
    posMs: 0,
    atMs: Date.now(),
    playing: false,
    rate: 1,
    durationMs: 0,
  });

  const applySession = useCallback((next: TvSessionResponse) => {
    setSession(next);
    const posMs = ticksToMs(next.positionTicks) || Math.round((next.positionSeconds || 0) * 1000);
    const durMs = ticksToMs(next.runTimeTicks) || Math.round((next.durationSeconds || 0) * 1000);
    anchorRef.current = {
      posMs,
      atMs: Date.now(),
      playing: Boolean(next.connected && next.isPlaying && !next.isPaused),
      rate: next.playbackRate && next.playbackRate > 0 ? next.playbackRate : 1,
      durationMs: durMs,
    };
    setDisplayedPositionMs(posMs);
  }, []);

  // Local position interpolation ticker ONLY while actively playing (0 wakeups while paused/idle)
  const isActivelyPlaying = Boolean(enabled && session?.connected && session?.isPlaying && !session?.isPaused);
  useEffect(() => {
    if (!isActivelyPlaying) return;
    const id = window.setInterval(() => {
      const a = anchorRef.current;
      if (!a.playing) return;
      const elapsed = (Date.now() - a.atMs) * a.rate;
      const next = Math.max(0, a.posMs + elapsed);
      setDisplayedPositionMs(a.durationMs > 0 ? Math.min(a.durationMs, next) : next);
    }, 500);
    return () => window.clearInterval(id);
  }, [isActivelyPlaying]);

  // Live SSE for Jellyfin TV session + devices + live Android TV Remote status callbacks
  useEffect(() => {
    if (!enabled) return;
    const qs = new URLSearchParams();
    if (selectedSessionId) qs.set('sessionId', selectedSessionId);
    if (selectedDeviceName) qs.set('deviceName', selectedDeviceName);
    const suffix = qs.toString() ? `?${qs.toString()}` : '';

    const disconnect = connectSse(`/pc/api/jellyfin/tv/stream${suffix}`, {
      onOpen: () => setSseConnected(true),
      onError: () => setSseConnected(false),
      onEvent: (event, data) => {
        if (event === 'session') {
          try {
            const payload = JSON.parse(data) as {
              session?: TvSessionResponse;
              devices?: TvDeviceInfo[];
            };
            if (payload.session) applySession(payload.session);
            if (Array.isArray(payload.devices)) setDevices(payload.devices);
          } catch {
            // ignore malformed event
          }
        } else if (event === 'projector_remote') {
          try {
            const st = JSON.parse(data) as ProjectorRemoteStatusResponse;
            setRemoteStatus(st);
            if (typeof st.isOn === 'boolean') {
              setPower((prev) =>
                prev
                  ? { ...prev, state: st.isOn ? 'on' : st.connected ? 'asleep' : prev.state }
                  : {
                      ok: true,
                      state: st.isOn ? 'on' : st.connected ? 'asleep' : 'off',
                      ip: st.ip ?? null,
                      mac: null,
                      name: null,
                      adbReachable: Boolean(st.adbFallbackAvailable),
                    },
              );
            }
          } catch {
            // ignore malformed event
          }
        }
      },
    });
    return () => {
      setSseConnected(false);
      disconnect();
    };
  }, [enabled, selectedSessionId, selectedDeviceName, applySession]);

  const refreshRemoteStatus = useCallback(async () => {
    if (!enabled) return;
    try {
      const st = await api.getProjectorRemoteStatus();
      setRemoteStatus(st);
    } catch {
      // keep previous status quietly on transient failure
    }
  }, [enabled]);

  const refreshPower = useCallback(
    async (force = false) => {
      if (!enabled) return;
      try {
        const p = await api.getProjectorPower(force);
        setPower(p);
      } catch {
        // ignore transient error
      }
    },
    [enabled],
  );

  // One-shot initial fetch on enable; while SSE is connected `projector_remote` callbacks push
  // live state with 0 interval polling. Fall back to slow polling ONLY when SSE is disconnected.
  useEffect(() => {
    if (!enabled) return;
    void refreshPower(false);
    void refreshRemoteStatus();
  }, [enabled, refreshPower, refreshRemoteStatus]);

  useEffect(() => {
    if (!enabled || sseConnected) return;
    const remoteMs = remoteTabActive ? 5000 : 15000;
    const powerMs = remoteTabActive ? 15000 : 30000;
    const t1 = window.setInterval(() => void refreshRemoteStatus(), remoteMs);
    const t2 = window.setInterval(() => void refreshPower(false), powerMs);
    return () => {
      window.clearInterval(t1);
      window.clearInterval(t2);
    };
  }, [enabled, sseConnected, remoteTabActive, refreshRemoteStatus, refreshPower]);

  const refreshNow = useCallback(async () => {
    if (!enabled) return;
    try {
      const [sess, devs] = await Promise.all([
        api.getTvSession(selectedSessionId, selectedDeviceName),
        api.getTvDevices().catch(() => null),
      ]);
      applySession(sess);
      if (devs?.devices) setDevices(devs.devices);
      await Promise.all([refreshPower(true), refreshRemoteStatus()]);
    } catch (err) {
      setLastError(err instanceof Error ? err.message : 'Failed to refresh projector');
    }
  }, [enabled, selectedSessionId, selectedDeviceName, applySession, refreshPower, refreshRemoteStatus]);

  const selectDevice = useCallback((device: TvDeviceInfo | null) => {
    if (!device) {
      setSelectedSessionId(null);
      setSelectedDeviceName(null);
    } else {
      setSelectedSessionId(device.sessionId || null);
      setSelectedDeviceName(device.deviceName || null);
    }
  }, []);

  const projectorName = useMemo(() => {
    return (
      power?.name?.trim() ||
      (session?.connected && session.deviceName ? session.deviceName : '') ||
      'Lumio Arc 7'
    );
  }, [power?.name, session?.connected, session?.deviceName]);

  const isProjectorOn = useMemo(() => {
    const pState = (power?.state || '').toLowerCase();
    return pState === 'on' || remoteStatus?.isOn === true || Boolean(session?.connected);
  }, [power?.state, remoteStatus?.isOn, session?.connected]);

  const playOnProjector = useCallback(
    async (req: PlayOnTvRequest): Promise<PlayOnTvResponse> => {
      setLastError(null);
      const hasActiveTarget = Boolean(
        selectedSessionId || (session?.connected && session.sessionId),
      );
      const payload: PlayOnTvRequest = {
        ...req,
        sessionId: req.sessionId ?? (selectedSessionId || undefined),
        deviceName: req.deviceName ?? (selectedDeviceName || undefined),
        autoWake: req.autoWake ?? !hasActiveTarget,
      };
      const res = await api.playOnTv(payload);
      if (!res.ok) {
        const msg = res.error || 'Failed to start playback on projector';
        setLastError(msg);
        throw new Error(msg);
      }
      // SSE pushes session updates on playback start; only schedule fallback refresh if disconnected
      if (!sseConnected) {
        window.setTimeout(() => void refreshNow(), 1200);
      }
      return res;
    },
    [selectedSessionId, selectedDeviceName, session?.connected, session?.sessionId, sseConnected, refreshNow],
  );

  const sendTvCommand = useCallback(
    async (cmd: Omit<TvCommandRequest, 'sessionId' | 'deviceName'>) => {
      setLastError(null);
      try {
        await api.sendTvCommand({
          ...cmd,
          sessionId: selectedSessionId || session?.sessionId || undefined,
          deviceName: selectedDeviceName || session?.deviceName || undefined,
        });
        // Optimistic update for snappy UI
        if (cmd.command === 'PlayPause' && session) {
          const nextPaused = !session.isPaused;
          applySession({ ...session, isPaused: nextPaused });
        } else if (cmd.command === 'Seek' && cmd.positionSeconds != null && session) {
          const ticks = Math.round(cmd.positionSeconds * 10_000_000);
          applySession({ ...session, positionTicks: ticks, positionSeconds: cmd.positionSeconds });
        } else if (cmd.command === 'SeekRelative' && cmd.deltaSeconds != null && session) {
          const nextSec = Math.max(
            0,
            Math.min(session.durationSeconds || Infinity, displayedPositionMs / 1000 + cmd.deltaSeconds),
          );
          const ticks = Math.round(nextSec * 10_000_000);
          applySession({ ...session, positionTicks: ticks, positionSeconds: nextSec });
        } else if (cmd.command === 'SetSubtitleStreamIndex' && cmd.index != null && session) {
          setSession({ ...session, subtitleStreamIndex: cmd.index });
        } else if (cmd.command === 'SetAudioStreamIndex' && cmd.index != null && session) {
          setSession({ ...session, audioStreamIndex: cmd.index });
        }
      } catch (err) {
        setLastError(err instanceof Error ? err.message : 'TV command failed');
      }
    },
    [selectedSessionId, selectedDeviceName, session, applySession, displayedPositionMs],
  );

  const setTvSubtitleOffset = useCallback(
    async (itemId: string, subtitleStreamIndex: number | null, offsetSeconds: number) => {
      setLastError(null);
      const res = await api.setTvSubtitleOffset({
        itemId,
        sessionId: selectedSessionId || session?.sessionId || undefined,
        deviceName: selectedDeviceName || session?.deviceName || undefined,
        subtitleStreamIndex,
        offsetSeconds,
      });
      if (!res.ok) {
        const msg = res.error || 'Failed to apply subtitle offset';
        setLastError(msg);
        throw new Error(msg);
      }
      setSession((prev) =>
        prev
          ? {
              ...prev,
              subtitleOffsetSeconds: res.offsetSeconds,
              subtitleStreamIndex: res.subtitleStreamIndex ?? prev.subtitleStreamIndex,
              subtitleTracks:
                res.subtitleTracks && res.subtitleTracks.length > 0
                  ? res.subtitleTracks
                  : prev.subtitleTracks,
            }
          : prev,
      );
    },
    [selectedSessionId, selectedDeviceName, session?.sessionId, session?.deviceName],
  );

  const togglePower = useCallback(
    async (action: 'on' | 'off' | 'toggle' = 'toggle') => {
      setPowerBusy(true);
      setLastError(null);
      try {
        const res = await api.setProjectorPower(action);
        setPower(res);
        if (!res.ok && res.error) setLastError(res.error);
        if (!sseConnected) {
          window.setTimeout(() => void refreshRemoteStatus(), 1500);
        }
      } catch (err) {
        setLastError(err instanceof Error ? err.message : 'Power command failed');
      } finally {
        setPowerBusy(false);
      }
    },
    [sseConnected, refreshRemoteStatus],
  );

  const sendRemoteKey = useCallback(
    async (key: string, direction: 'SHORT' | 'START_LONG' | 'END_LONG' = 'SHORT') => {
      try {
        const res = await api.sendProjectorKey(key, direction);
        if (!res.ok && res.error) setLastError(res.error);
      } catch (err) {
        setLastError(err instanceof Error ? err.message : 'Key failed');
      }
    },
    [],
  );

  const sendRemoteText = useCallback(async (text: string): Promise<boolean> => {
    try {
      const res = await api.sendProjectorText(text);
      if (!res.ok) {
        setLastError(res.error || 'Failed to send text');
        return false;
      }
      return true;
    } catch (err) {
      setLastError(err instanceof Error ? err.message : 'Failed to send text');
      return false;
    }
  }, []);

  const launchApp = useCallback(
    async (app: string) => {
      setLastError(null);
      try {
        const res = await api.launchProjectorApp(app);
        if (!res.ok && res.error) setLastError(res.error);
        if (!sseConnected) {
          window.setTimeout(() => void refreshRemoteStatus(), 1500);
        }
      } catch (err) {
        setLastError(err instanceof Error ? err.message : 'App launch failed');
      }
    },
    [sseConnected, refreshRemoteStatus],
  );

  const startPairing = useCallback(async () => {
    setPairingBusy(true);
    setLastError(null);
    try {
      const res = await api.startProjectorPairing();
      if (!res.ok && res.error) setLastError(res.error);
      await refreshRemoteStatus();
    } catch (err) {
      setLastError(err instanceof Error ? err.message : 'Failed to start pairing');
    } finally {
      setPairingBusy(false);
    }
  }, [refreshRemoteStatus]);

  const finishPairing = useCallback(
    async (code: string): Promise<boolean> => {
      setPairingBusy(true);
      setLastError(null);
      try {
        const res = await api.finishProjectorPairing(code.trim().toUpperCase());
        setRemoteStatus(res);
        if (!res.ok && res.error) {
          setLastError(res.error);
          return false;
        }
        return Boolean(res.paired);
      } catch (err) {
        setLastError(err instanceof Error ? err.message : 'Pairing PIN rejected');
        return false;
      } finally {
        setPairingBusy(false);
      }
    },
    [],
  );

  const unpair = useCallback(async () => {
    setPairingBusy(true);
    setLastError(null);
    try {
      const res = await api.unpairProjector();
      setRemoteStatus(res);
    } catch (err) {
      setLastError(err instanceof Error ? err.message : 'Unpair failed');
    } finally {
      setPairingBusy(false);
    }
  }, []);

  return {
    session,
    devices,
    selectedSessionId,
    selectedDeviceName,
    power,
    remoteStatus,
    sseConnected,
    displayedPositionMs,
    powerBusy,
    pairingBusy,
    lastError,
    projectorName,
    isProjectorOn,
    selectDevice,
    refreshNow,
    refreshRemoteStatus,
    playOnProjector,
    sendTvCommand,
    setTvSubtitleOffset,
    togglePower,
    sendRemoteKey,
    sendRemoteText,
    launchApp,
    startPairing,
    finishPairing,
    unpair,
    clearError: () => setLastError(null),
  };
}
