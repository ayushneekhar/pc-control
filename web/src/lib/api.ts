import type { ChatPageData } from './chatHistory';
import type {
  AuthLoginResponse,
  DriveStatusResponse,
  InviteInfoResponse,
  PlayOnTvRequest,
  PlayOnTvResponse,
  ProjectorPowerResponse,
  ProjectorRemoteStatusResponse,
  SeerrCreateRequestResponse,
  SeerrItem,
  SeerrRequestsResponse,
  SeerrSearchResponse,
  SpaceCandidate,
  SpaceJobEnqueueResponse,
  SpaceResponse,
  SyncPlayGroupsResponse,
  SyncPlaySessionBootstrapResponse,
  TvCommandRequest,
  TvDevicesResponse,
  TvSessionResponse,
  TvSubtitleOffsetResponse,
  WatchDiscoverResponse,
  WatchEpisodesResponse,
  WatchHomeResponse,
  WatchPlaybackInfoResponse,
  WatchSubtitleAutoSyncResponse,
  WatchSubtitleCuesResponse,
  WatchSubtitleDownloadResponse,
  WatchSubtitleRestoreResponse,
  WatchSubtitleSearchResponse,
  WatchSubtitleShiftResponse,
  WatchSurpriseResponse,
  WatchWatchlistResponse,
  WhoAmIResponse,
} from '../types/api';

const TOKEN_STORAGE_KEY = 'pc_watch_api_token';

export class ApiError extends Error {
  status: number;
  tailscaleRequired: boolean;
  authRequired: boolean;
  body?: unknown;

  constructor(
    message: string,
    status: number,
    opts?: { tailscaleRequired?: boolean; authRequired?: boolean; body?: unknown },
  ) {
    super(message);
    this.name = 'ApiError';
    this.status = status;
    this.tailscaleRequired = Boolean(opts?.tailscaleRequired);
    this.authRequired = Boolean(opts?.authRequired);
    this.body = opts?.body;
  }
}

type AuthListener = () => void;
const authListeners = new Set<AuthListener>();

export function subscribeAuthRequired(fn: AuthListener): () => void {
  authListeners.add(fn);
  return () => authListeners.delete(fn);
}

function notifyAuthRequired(): void {
  authListeners.forEach((fn) => fn());
}

export function getStoredToken(): string {
  try {
    return (localStorage.getItem(TOKEN_STORAGE_KEY) || '').trim();
  } catch {
    return '';
  }
}

export function setStoredToken(token: string): void {
  const clean = token.trim();
  try {
    if (clean) {
      localStorage.setItem(TOKEN_STORAGE_KEY, clean);
    } else {
      localStorage.removeItem(TOKEN_STORAGE_KEY);
    }
  } catch {
    // Ignore storage failures in restricted browsing modes
  }
}

export function authHeaders(extra?: Record<string, string>): Record<string, string> {
  const headers: Record<string, string> = { ...(extra || {}) };
  const token = getStoredToken();
  if (token) {
    headers['Authorization'] = `Bearer ${token}`;
  }
  return headers;
}

export async function apiFetchJson<T>(
  path: string,
  options?: {
    method?: 'GET' | 'POST' | 'PATCH' | 'DELETE';
    body?: unknown;
    signal?: AbortSignal;
    suppressAuthEvent?: boolean;
    timeoutMs?: number;
  },
): Promise<T> {
  const method = options?.method || 'GET';
  const headers = authHeaders(
    options?.body !== undefined ? { 'Content-Type': 'application/json' } : undefined,
  );

  const controller = new AbortController();
  const timeoutMs = options?.timeoutMs ?? 25_000;
  const timer = timeoutMs > 0 ? window.setTimeout(() => controller.abort(), timeoutMs) : 0;

  const abort = () => controller.abort();
  if (options?.signal) {
    if (options.signal.aborted) {
      controller.abort();
    } else {
      options.signal.addEventListener('abort', abort, { once: true });
    }
  }

  try {
    const res = await fetch(path, {
      method,
      headers,
      body: options?.body !== undefined ? JSON.stringify(options.body) : undefined,
      signal: controller.signal,
      credentials: 'include',
    });

    const text = await res.text();
    if (controller.signal.aborted) throw new ApiError('Request timed out or cancelled', 0);
    let parsed: Record<string, unknown> | null = null;
    if (text) {
      try {
        parsed = JSON.parse(text) as Record<string, unknown>;
      } catch {
        parsed = null;
      }
    }

    if (!res.ok) {
      const tailscaleRequired = Boolean(parsed && parsed.tailscaleRequired);
      const errMsg =
        (parsed && typeof parsed.error === 'string' && parsed.error) ||
        `HTTP ${res.status} ${res.statusText}`;
      const isRbacForbidden =
        res.status === 403 && errMsg.toLowerCase().startsWith('forbidden');
      const authRequired =
        res.status === 401 || (res.status === 403 && !tailscaleRequired && !isRbacForbidden);
      if (authRequired && !options?.suppressAuthEvent) {
        notifyAuthRequired();
      }
      throw new ApiError(errMsg, res.status, {
        tailscaleRequired,
        authRequired,
        body: parsed,
      });
    }

    return (parsed ?? {}) as T;
  } catch (err) {
    if (err instanceof ApiError) throw err;
    if (err instanceof DOMException && err.name === 'AbortError') {
      throw new ApiError('Request timed out or cancelled', 0);
    }
    throw new ApiError(err instanceof Error ? err.message : 'Network error', 0);
  } finally {
    options?.signal?.removeEventListener('abort', abort);
    if (timer) window.clearTimeout(timer);
  }
}

export async function apiFetchText(path: string, signal?: AbortSignal): Promise<string> {
  const res = await fetch(path, {
    method: 'GET',
    headers: authHeaders(),
    signal,
    credentials: 'include',
  });
  if (!res.ok) {
    throw new ApiError(`HTTP ${res.status}`, res.status, {
      authRequired: res.status === 401 || res.status === 403,
    });
  }
  return res.text();
}

/**
 * Fetch-based SSE client that supports `Authorization: Bearer <token>` headers
 * (unlike native EventSource) while working identically on Tailscale & Cloudflare.
 */
export function connectSse(
  url: string,
  handlers: {
    onEvent: (event: string, data: string) => void;
    onOpen?: () => void;
    onError?: (err: unknown) => void;
  },
): () => void {
  let stopped = false;
  let controller: AbortController | null = null;
  let retryDelay = 1500;
  let retryTimer = 0;

  const start = async () => {
    if (stopped) return;
    controller = new AbortController();
    try {
      const res = await fetch(url, {
        method: 'GET',
        headers: authHeaders({ Accept: 'text/event-stream' }),
        signal: controller.signal,
        credentials: 'include',
        cache: 'no-store',
      });
      if (stopped) return;
      if (!res.ok || !res.body) {
        if (res.status === 401) {
          notifyAuthRequired();
          return;
        }
        if (res.status === 403) {
          // Don't kick logged-in members out on topic RBAC 403; only stop retrying this stream
          return;
        }
        throw new Error(`SSE HTTP ${res.status}`);
      }
      handlers.onOpen?.();

      const reader = res.body.getReader();
      const decoder = new TextDecoder('utf-8');
      let buffer = '';
      let currentEvent = 'message';
      let dataLines: string[] = [];

      const dispatch = () => {
        if (dataLines.length > 0) {
          retryDelay = 1500;
          handlers.onEvent(currentEvent || 'message', dataLines.join('\n'));
        }
        currentEvent = 'message';
        dataLines = [];
      };

      while (!stopped) {
        const { done, value } = await reader.read();
        if (stopped) return;
        if (done) throw new Error('Live updates disconnected');
        buffer += decoder.decode(value, { stream: true });
        let idx = buffer.indexOf('\n');
        while (!stopped && idx !== -1) {
          const line = buffer.slice(0, idx).replace(/\r$/, '');
          buffer = buffer.slice(idx + 1);
          if (line === '') {
            dispatch();
          } else if (line.startsWith(':')) {
            // SSE comment/keepalive
          } else if (line.startsWith('event:')) {
            currentEvent = line.slice(6).trim();
          } else if (line.startsWith('data:')) {
            dataLines.push(line.slice(5).trimStart());
          }
          idx = buffer.indexOf('\n');
        }
      }
    } catch (err) {
      if (!stopped) {
        controller.abort();
        handlers.onError?.(err);
      }
    }

    if (!stopped) {
      retryTimer = window.setTimeout(() => {
        retryDelay = Math.min(retryDelay * 1.6, 15_000);
        void start();
      }, retryDelay);
    }
  };

  void start();

  return () => {
    stopped = true;
    if (retryTimer) window.clearTimeout(retryTimer);
    controller?.abort();
  };
}

// ---------------------------------------------------------------- Endpoint Wrappers

export const api = {
  chatMessages: (cursor: { before?: string; after?: string }, signal?: AbortSignal) => {
    const query = new URLSearchParams({ limit: '50', compact: '1', ...cursor });
    return apiFetchJson<ChatPageData>(`/pc/api/chat/messages?${query}`, { signal });
  },

  deleteChatMessage: (id: string) =>
    apiFetchJson<{ id: string; deleted: boolean }>(`/pc/api/chat/messages/${encodeURIComponent(id)}`, {
      method: 'DELETE',
    }),

  reactToChatMessage: (id: string, emoji: string, active: boolean) =>
    apiFetchJson<{ id: string; reactions: string[]; changed: boolean }>(
      `/pc/api/chat/messages/${encodeURIComponent(id)}/reaction`,
      { method: 'POST', body: { emoji, active } },
    ),

  whoami: (suppressAuthEvent = false, signal?: AbortSignal) =>
    apiFetchJson<WhoAmIResponse>('/pc/api/whoami', {
      suppressAuthEvent,
      signal,
      timeoutMs: 8000,
    }),

  login: (username: string, password: string, deviceLabel?: string) =>
    apiFetchJson<AuthLoginResponse>('/pc/api/auth/login', {
      method: 'POST',
      body: {
        username: username.trim(),
        password,
        device_label: deviceLabel || 'Web Browser',
      },
      suppressAuthEvent: true,
      timeoutMs: 12_000,
    }),

  logout: () =>
    apiFetchJson<{ ok: boolean }>('/pc/api/auth/logout', {
      method: 'POST',
      body: {},
      suppressAuthEvent: true,
      timeoutMs: 8000,
    }),

  getInviteInfo: (code: string) =>
    apiFetchJson<InviteInfoResponse>(
      `/pc/api/auth/invite/info?code=${encodeURIComponent(code.trim())}`,
      { suppressAuthEvent: true, timeoutMs: 8000 },
    ),

  redeemInvite: (code: string, password: string, deviceLabel?: string) =>
    apiFetchJson<AuthLoginResponse>('/pc/api/auth/invite/redeem', {
      method: 'POST',
      body: {
        code: code.trim(),
        password,
        device_label: deviceLabel || 'Web Browser',
      },
      suppressAuthEvent: true,
      timeoutMs: 12_000,
    }),

  changePassword: (currentPassword: string, newPassword: string) =>
    apiFetchJson<{ ok: boolean }>('/pc/api/auth/change-password', {
      method: 'POST',
      body: { current_password: currentPassword, new_password: newPassword },
      suppressAuthEvent: true,
      timeoutMs: 12_000,
    }),

  // Watch & Library
  getWatchHome: (refresh = false, signal?: AbortSignal) =>
    apiFetchJson<WatchHomeResponse>(`/pc/api/watch/home${refresh ? '?refresh=1' : ''}`, { signal }),

  getWatchDiscover: (params: {
    category: string;
    mediaType?: string | null;
    genreId?: number | null;
    networkId?: number | null;
    page?: number;
    sort?: string | null;
  }, signal?: AbortSignal) => {
    const qs = new URLSearchParams();
    qs.set('category', params.category);
    if (params.mediaType) qs.set('mediaType', params.mediaType);
    if (params.genreId && params.genreId > 0) qs.set('genreId', String(params.genreId));
    if (params.networkId && params.networkId > 0) qs.set('networkId', String(params.networkId));
    if (params.page && params.page > 1) qs.set('page', String(params.page));
    if (params.sort) qs.set('sort', params.sort);
    return apiFetchJson<WatchDiscoverResponse>(`/pc/api/watch/discover?${qs.toString()}`, { signal });
  },

  getSurprise: () => apiFetchJson<WatchSurpriseResponse>('/pc/api/watch/surprise'),

  toggleWatchlist: (body: {
    id: number;
    mediaType: string;
    action?: 'toggle' | 'add' | 'remove';
    title?: string;
    year?: number | null;
    poster?: string | null;
    backdrop?: string | null;
    overview?: string;
    voteAverage?: number | null;
  }) =>
    apiFetchJson<WatchWatchlistResponse>('/pc/api/watch/watchlist', {
      method: 'POST',
      body: { action: 'toggle', ...body },
    }),

  getEpisodes: (tmdbId: number, season: number) =>
    apiFetchJson<WatchEpisodesResponse>(
      `/pc/api/watch/episodes?tmdbId=${encodeURIComponent(tmdbId)}&season=${encodeURIComponent(season)}`,
    ),

  setWatched: (jellyfinItemId: string, played: boolean) =>
    apiFetchJson<{ ok: boolean; jellyfinItemId: string; played: boolean }>('/pc/api/watch/watched', {
      method: 'POST',
      body: { jellyfinItemId, played },
    }),

  // Seerr Discover & Requests
  searchSeerr: (query: string, signal?: AbortSignal) =>
    apiFetchJson<SeerrSearchResponse>(
      `/pc/api/seerr/search?q=${encodeURIComponent(query.trim())}`,
      { signal },
    ),

  getSeerrDetails: (mediaType: string, id: number, refresh = false) => {
    const t = mediaType === 'tv' ? 'tv' : 'movie';
    return apiFetchJson<SeerrItem>(
      `/pc/api/seerr/details?type=${t}&id=${encodeURIComponent(id)}${refresh ? '&refresh=1' : ''}`,
    );
  },

  getSeerrRequests: (filter = 'all', take = 50) => {
    const qs = new URLSearchParams();
    if (filter && filter !== 'all') qs.set('filter', filter);
    if (take !== 50) qs.set('take', String(take));
    const suffix = qs.toString() ? `?${qs.toString()}` : '';
    return apiFetchJson<SeerrRequestsResponse>(`/pc/api/seerr/requests${suffix}`);
  },

  requestMovie: (mediaId: number) =>
    apiFetchJson<SeerrCreateRequestResponse>('/pc/api/seerr/request', {
      method: 'POST',
      body: { mediaType: 'movie', mediaId },
    }),

  requestTv: (mediaId: number, seasons: number[] | 'all' = 'all') =>
    apiFetchJson<SeerrCreateRequestResponse>('/pc/api/seerr/request', {
      method: 'POST',
      body: { mediaType: 'tv', mediaId, seasons },
    }),

  // Web Player Playback & SyncPlay
  getPlaybackInfo: (body: {
    jellyfinItemId?: string | null;
    tmdbId?: number | null;
    mediaType?: string | null;
    season?: number | null;
    episode?: number | null;
    maxBitrate?: number | null;
    audioStreamIndex?: number | null;
    mediaSourceId?: string | null;
  }, signal?: AbortSignal) =>
    apiFetchJson<WatchPlaybackInfoResponse>('/pc/api/watch/playback-info', {
      signal,
      method: 'POST',
      body,
      timeoutMs: 20_000,
    }),

  reportProgress: (body: {
    jellyfinItemId: string;
    mediaSourceId: string;
    playSessionId: string;
    positionTicks: number;
    runtimeTicks: number;
    event: 'start' | 'progress' | 'stop';
    completed?: boolean;
    isPaused: boolean;
  }) =>
    apiFetchJson<Record<string, unknown>>('/pc/api/watch/progress', {
      method: 'POST',
      body,
      timeoutMs: 8000,
    }),

  getSyncPlayGroups: () =>
    apiFetchJson<SyncPlayGroupsResponse>('/pc/api/watch/syncplay/groups', { timeoutMs: 10_000 }),

  bootstrapSyncPlaySession: (deviceId: string, deviceName: string, forceRefresh = false) =>
    apiFetchJson<SyncPlaySessionBootstrapResponse>('/pc/api/watch/syncplay/session', {
      method: 'POST',
      body: { deviceId, deviceName, forceRefresh },
      timeoutMs: 15_000,
    }),

  // Subtitles (Search, Download, Cues, Auto-Sync, Shift, Restore)
  searchSubtitles: (jellyfinItemId: string, language = 'eng') =>
    apiFetchJson<WatchSubtitleSearchResponse>(
      `/pc/api/watch/subtitles/search?jellyfinItemId=${encodeURIComponent(jellyfinItemId)}&language=${encodeURIComponent(language)}`,
      { timeoutMs: 20_000 },
    ),

  downloadSubtitle: (jellyfinItemId: string, subtitleId: string) =>
    apiFetchJson<WatchSubtitleDownloadResponse>('/pc/api/watch/subtitles/download', {
      method: 'POST',
      body: { jellyfinItemId, subtitleId },
      timeoutMs: 25_000,
    }),

  getSubtitleCues: (params: {
    itemId: string;
    subtitleIndex: number;
    positionMs: number;
    windowMs?: number;
    mediaSourceId?: string | null;
  }) => {
    const qs = new URLSearchParams({
      itemId: params.itemId,
      subtitleIndex: String(params.subtitleIndex),
      positionMs: String(Math.max(0, Math.round(params.positionMs))),
      windowMs: String(params.windowMs ?? 20_000),
    });
    if (params.mediaSourceId) qs.set('mediaSourceId', params.mediaSourceId);
    return apiFetchJson<WatchSubtitleCuesResponse>(`/pc/api/watch/subtitles/cues?${qs.toString()}`, {
      timeoutMs: 15_000,
    });
  },

  autoSyncSubtitle: (body: {
    itemId: string;
    subtitleIndex: number;
    mediaSourceId?: string | null;
    reloadTv?: boolean;
    sessionId?: string | null;
    deviceName?: string | null;
  }) =>
    apiFetchJson<WatchSubtitleAutoSyncResponse>('/pc/api/watch/subtitles/auto-sync', {
      method: 'POST',
      body,
      timeoutMs: 300_000,
    }),

  shiftSubtitleFile: (body: {
    itemId: string;
    subtitleIndex: number;
    offsetMs: number;
    mediaSourceId?: string | null;
    reloadTv?: boolean;
    sessionId?: string | null;
    deviceName?: string | null;
  }) =>
    apiFetchJson<WatchSubtitleShiftResponse>('/pc/api/watch/subtitles/shift', {
      method: 'POST',
      body,
      timeoutMs: 30_000,
    }),

  restoreSubtitleFile: (body: {
    itemId: string;
    subtitleIndex: number;
    mediaSourceId?: string | null;
    reloadTv?: boolean;
    sessionId?: string | null;
    deviceName?: string | null;
  }) =>
    apiFetchJson<WatchSubtitleRestoreResponse>('/pc/api/watch/subtitles/restore', {
      method: 'POST',
      body,
      timeoutMs: 30_000,
    }),

  // Projector & Jellyfin TV Remote
  playOnTv: (body: PlayOnTvRequest) =>
    apiFetchJson<PlayOnTvResponse>('/pc/api/jellyfin/play-on-tv', {
      method: 'POST',
      body,
      timeoutMs: body.autoWake ? 40_000 : 15_000,
    }),

  getTvDevices: () => apiFetchJson<TvDevicesResponse>('/pc/api/jellyfin/tv/devices', { timeoutMs: 8000 }),

  getTvSession: (sessionId?: string | null, deviceName?: string | null) => {
    const qs = new URLSearchParams();
    if (sessionId) qs.set('sessionId', sessionId);
    if (deviceName) qs.set('deviceName', deviceName);
    const suffix = qs.toString() ? `?${qs.toString()}` : '';
    return apiFetchJson<TvSessionResponse>(`/pc/api/jellyfin/tv/session${suffix}`, { timeoutMs: 8000 });
  },

  sendTvCommand: (body: TvCommandRequest) =>
    apiFetchJson<{ ok: boolean; error?: string }>('/pc/api/jellyfin/tv/command', {
      method: 'POST',
      body,
      timeoutMs: 10_000,
    }),

  setTvSubtitleOffset: (body: {
    itemId: string;
    sessionId?: string | null;
    deviceName?: string | null;
    subtitleStreamIndex?: number | null;
    offsetSeconds: number;
  }) =>
    apiFetchJson<TvSubtitleOffsetResponse>('/pc/api/jellyfin/tv/subtitle-offset', {
      method: 'POST',
      body,
      timeoutMs: 20_000,
    }),

  getProjectorPower: (refresh = false, signal?: AbortSignal) =>
    apiFetchJson<ProjectorPowerResponse>(`/pc/api/tv/projector/power${refresh ? '?refresh=1' : ''}`, {
      signal,
      timeoutMs: 8000,
    }),

  setProjectorPower: (action: 'on' | 'off' | 'toggle') =>
    apiFetchJson<ProjectorPowerResponse>('/pc/api/tv/projector/power', {
      method: 'POST',
      body: { action },
      timeoutMs: 25_000,
    }),

  getProjectorRemoteStatus: (signal?: AbortSignal) =>
    apiFetchJson<ProjectorRemoteStatusResponse>('/pc/api/projector/remote/status', { signal, timeoutMs: 6000 }),

  startProjectorPairing: () =>
    apiFetchJson<{ ok: boolean; pairingActive?: boolean; message?: string; error?: string }>(
      '/pc/api/projector/remote/pair/start',
      { method: 'POST', body: {}, timeoutMs: 15_000 },
    ),

  finishProjectorPairing: (code: string) =>
    apiFetchJson<ProjectorRemoteStatusResponse>('/pc/api/projector/remote/pair/finish', {
      method: 'POST',
      body: { code },
      timeoutMs: 18_000,
    }),

  unpairProjector: () =>
    apiFetchJson<ProjectorRemoteStatusResponse>('/pc/api/projector/remote/unpair', {
      method: 'POST',
      body: {},
      timeoutMs: 10_000,
    }),

  sendProjectorKey: (key: string, direction: 'SHORT' | 'START_LONG' | 'END_LONG' = 'SHORT') =>
    apiFetchJson<{ ok: boolean; error?: string }>('/pc/api/projector/remote/key', {
      method: 'POST',
      body: { key, direction },
      timeoutMs: 5000,
    }),

  sendProjectorText: (text: string) =>
    apiFetchJson<{ ok: boolean; error?: string }>('/pc/api/projector/remote/text', {
      method: 'POST',
      body: { text },
      timeoutMs: 8000,
    }),

  launchProjectorApp: (app: string) =>
    apiFetchJson<{ ok: boolean; app?: string; label?: string; error?: string }>(
      '/pc/api/projector/remote/launch',
      { method: 'POST', body: { app }, timeoutMs: 10_000 },
    ),

  // Space (Local HDD + Google Drive)
  getSpace: (scope: 'watched' | 'all' = 'all', signal?: AbortSignal) =>
    apiFetchJson<SpaceResponse>(`/pc/api/space?scope=${scope}`, { signal, timeoutMs: 30_000 }),

  getSpaceDrive: (refresh = false, signal?: AbortSignal) =>
    apiFetchJson<DriveStatusResponse>(`/pc/api/space/drive${refresh ? '?refresh=1' : ''}`, {
      signal,
      timeoutMs: 20_000,
    }),

  offloadSpaceItems: (items: SpaceCandidate[]) =>
    apiFetchJson<SpaceJobEnqueueResponse>('/pc/api/space/offload', {
      method: 'POST',
      body: {
        items: items.map((c) => ({
          id: c.id,
          kind: c.kind,
          radarr_id: c.radarr_id ?? undefined,
          series_id: c.series_id ?? undefined,
          season_number: c.season_number ?? undefined,
        })),
      },
      timeoutMs: 30_000,
    }),

  restoreDriveItems: (relPaths: string[]) =>
    apiFetchJson<SpaceJobEnqueueResponse>('/pc/api/space/restore', {
      method: 'POST',
      body: { items: relPaths.map((rel_path) => ({ rel_path })) },
      timeoutMs: 30_000,
    }),

  freeSpaceItems: (items: SpaceCandidate[]) =>
    apiFetchJson<{ ok: boolean; freed_bytes: number; warnings?: string[]; error?: string }>(
      '/pc/api/space/free',
      {
        method: 'POST',
        body: {
          items: items.map((c) => ({
            id: c.id,
            kind: c.kind,
            radarr_id: c.radarr_id ?? undefined,
            series_id: c.series_id ?? undefined,
            season_number: c.season_number ?? undefined,
          })),
        },
        timeoutMs: 120_000,
      },
    ),

  deleteDriveItems: (relPaths: string[]) =>
    apiFetchJson<{ ok: boolean; error?: string }>('/pc/api/space/drive/delete', {
      method: 'POST',
      body: { items: relPaths.map((rel_path) => ({ rel_path })) },
      timeoutMs: 120_000,
    }),

  cancelSpaceJob: (jobId: string) =>
    apiFetchJson<{ ok: boolean }>(`/pc/api/space/jobs/${encodeURIComponent(jobId)}/cancel`, {
      method: 'POST',
      body: {},
      timeoutMs: 15_000,
    }),
};
