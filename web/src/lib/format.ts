import type { SeerrStatus, TvNowPlaying, WatchRemoteSubtitle } from '../types/api';

export const TICKS_PER_MS = 10_000;
export const TICKS_PER_SEC = 10_000_000;
export const RESUME_THRESHOLD_TICKS = 30 * TICKS_PER_SEC;

export function ticksToMs(ticks?: number | null): number {
  if (!ticks || ticks <= 0) return 0;
  return Math.floor(ticks / TICKS_PER_MS);
}

export function msToTicks(ms: number): number {
  if (!Number.isFinite(ms) || ms <= 0) return 0;
  return Math.round(ms * TICKS_PER_MS);
}

export function formatTimeSec(totalSeconds: number): string {
  const safe = Math.max(0, Math.floor(Number.isFinite(totalSeconds) ? totalSeconds : 0));
  const h = Math.floor(safe / 3600);
  const m = Math.floor((safe % 3600) / 60);
  const s = safe % 60;
  const pad = (n: number) => String(n).padStart(2, '0');
  return h > 0 ? `${h}:${pad(m)}:${pad(s)}` : `${pad(m)}:${pad(s)}`;
}

export function formatTimeMs(ms: number): string {
  return formatTimeSec(ms / 1000);
}

export function formatRuntimeMin(minutes?: number | null): string {
  if (!minutes || minutes <= 0) return '';
  const h = Math.floor(minutes / 60);
  const m = minutes % 60;
  if (h > 0 && m > 0) return `${h}h ${m}m`;
  if (h > 0) return `${h}h`;
  return `${m}m`;
}

export function formatEndsAt(positionSec: number, durationSec: number, rate = 1): string | null {
  if (!durationSec || durationSec <= 0) return null;
  const remaining = Math.max(0, durationSec - Math.max(0, positionSec));
  const safeRate = Number.isFinite(rate) && rate > 0 ? rate : 1;
  const target = new Date(Date.now() + (remaining / safeRate) * 1000);
  const str = target.toLocaleTimeString([], { hour: 'numeric', minute: '2-digit' });
  return `Ends at ${str}`;
}

export function formatBytes(bytes?: number | null): string {
  if (bytes == null || !Number.isFinite(bytes) || bytes < 0) return '—';
  if (bytes === 0) return '0 B';
  const units = ['B', 'KB', 'MB', 'GB', 'TB'];
  let val = bytes;
  let u = 0;
  while (val >= 1024 && u < units.length - 1) {
    val /= 1024;
    u += 1;
  }
  const decimals = u >= 3 ? 1 : u === 2 ? 0 : 0;
  return `${val.toFixed(decimals)} ${units[u]}`;
}

export function formatSpeedBps(bps?: number | null): string {
  if (!bps || bps <= 0) return '';
  const mb = bps / (1024 * 1024);
  if (mb >= 1) return `${mb.toFixed(1)} MB/s`;
  return `${Math.max(1, Math.round(bps / 1024))} KB/s`;
}

export function formatEtaSec(eta?: number | null): string {
  if (eta == null || !Number.isFinite(eta) || eta <= 0) return '';
  const s = Math.round(eta);
  if (s < 60) return `${s}s`;
  const m = Math.floor(s / 60);
  if (m < 60) return `${m}m ${s % 60}s`;
  const h = Math.floor(m / 60);
  return `${h}h ${m % 60}m`;
}

export function formatOffsetMs(offsetMs: number): string {
  const rounded = Math.round(offsetMs);
  if (rounded === 0) return '0.0s';
  const sign = rounded > 0 ? '+' : '-';
  const absMs = Math.abs(rounded);
  const secs = absMs / 1000;
  return absMs % 100 === 0 ? `${sign}${secs.toFixed(1)}s` : `${sign}${secs.toFixed(2)}s`;
}

export function formatOffsetDetailed(offsetMs: number): string {
  const rounded = Math.round(offsetMs);
  if (rounded === 0) return '0.0s (0 ms)';
  const sign = rounded > 0 ? '+' : '-';
  const absMs = Math.abs(rounded);
  return `${sign}${(absMs / 1000).toFixed(2)}s (${sign}${absMs} ms)`;
}

export function formatVote(vote?: number | null): string | null {
  if (vote == null || !Number.isFinite(vote) || vote <= 0) return null;
  return vote.toFixed(1);
}

export function tvPrimaryTitle(np: TvNowPlaying): string {
  if (np.type.toLowerCase() === 'episode' && np.seriesName) {
    return np.seriesName;
  }
  return np.name || 'Now playing';
}

export function tvSecondarySubtitle(np: TvNowPlaying): string | null {
  if (np.type.toLowerCase() === 'episode') {
    const parts: string[] = [];
    if (np.seasonNumber != null) parts.push(`S${String(np.seasonNumber).padStart(2, '0')}`);
    if (np.episodeNumber != null) parts.push(`E${String(np.episodeNumber).padStart(2, '0')}`);
    const code = parts.join(' · ');
    if (code && np.name && np.seriesName) return `${code} — ${np.name}`;
    return code || np.name || (np.year ? String(np.year) : null);
  }
  return np.year ? String(np.year) : null;
}

export function statusPillMeta(
  status: SeerrStatus,
): { label: string; tone: 'ok' | 'warn' | 'bad' | 'neutral' } | null {
  switch (status) {
    case 'available':
      return { label: 'Available', tone: 'ok' };
    case 'partial':
      return { label: 'Partial', tone: 'warn' };
    case 'grabbing':
      return { label: 'Downloading', tone: 'warn' };
    case 'requested':
      return { label: 'Requested', tone: 'neutral' };
    case 'pending':
      return { label: 'Pending', tone: 'warn' };
    case 'declined':
      return { label: 'Declined', tone: 'bad' };
    case 'failed':
      return { label: 'Failed', tone: 'bad' };
    case 'deleted':
      return { label: 'Deleted', tone: 'neutral' };
    case 'blocklisted':
      return { label: 'Blocklisted', tone: 'bad' };
    default:
      return null;
  }
}

export function resolveSpacePosterUrl(
  poster?: string | null,
  posterUrl?: string | null,
  posterPath?: string | null,
): string | null {
  const raw = (poster || posterUrl || posterPath || '').trim();
  if (!raw) return null;
  if (raw.startsWith('http://') || raw.startsWith('https://') || raw.startsWith('/pc/')) {
    return raw;
  }
  if (raw.startsWith('/')) {
    return `https://image.tmdb.org/t/p/w342${raw}`;
  }
  return raw;
}

export function rankRemoteSubtitles(
  results: WatchRemoteSubtitle[],
  playingFileName?: string | null,
): WatchRemoteSubtitle[] {
  if (results.length <= 1) return results;
  const stem = (playingFileName || '')
    .split(/[/\\]/)
    .pop()
    ?.replace(/\.(mkv|mp4|m4v|avi|mov|ts|webm|srt|vtt|ass)$/i, '')
    .toLowerCase() || '';

  const scoreOf = (s: WatchRemoteSubtitle): number => {
    let sc = 0;
    if (s.isHashMatch) sc += 6;
    const subStem = (s.name || '').replace(/\.(srt|vtt|ass|ssa)$/i, '').toLowerCase();
    if (stem && subStem && stem === subStem) sc += 8;
    if (stem) {
      for (const token of ['2160p', '1080p', '720p', 'remux', 'bluray', 'web-dl', 'webrip']) {
        if (stem.includes(token) && subStem.includes(token)) sc += 2;
      }
    }
    return sc;
  };

  return [...results].sort((a, b) => {
    const diff = scoreOf(b) - scoreOf(a);
    if (diff !== 0) return diff;
    const rDiff = (b.communityRating ?? 0) - (a.communityRating ?? 0);
    if (rDiff !== 0) return rDiff;
    return (b.downloadCount ?? 0) - (a.downloadCount ?? 0);
  });
}

export const ACTIVE_TRANSFER_STATUSES = new Set([
  'queued',
  'copying',
  'verifying',
  'cleaning',
  'running',
  'starting',
]);

export function isJobActive(status: string): boolean {
  return ACTIVE_TRANSFER_STATUSES.has((status || '').toLowerCase());
}
