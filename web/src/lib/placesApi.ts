import { apiFetchJson } from './api';
import type {
  ItemVerdict,
  Place,
  PlaceInput,
  PlaceItem,
  PlacesListResponse,
  ResolveUrlResponse,
} from '../types/places';

type PlaceRes = { ok: boolean; place: Place };
type ItemRes = { ok: boolean; item: PlaceItem; place: Place };

export const placesApi = {
  list: (signal?: AbortSignal) => apiFetchJson<PlacesListResponse>('/pc/api/places?sort=recent', { signal }),

  get: (id: number, signal?: AbortSignal) => apiFetchJson<{ place: Place }>(`/pc/api/places/${id}`, { signal }),

  create: (body: PlaceInput) =>
    apiFetchJson<PlaceRes>('/pc/api/places', { method: 'POST', body, timeoutMs: 20_000 }),

  update: (id: number, body: PlaceInput) =>
    apiFetchJson<PlaceRes>(`/pc/api/places/${id}`, { method: 'PATCH', body, timeoutMs: 20_000 }),

  remove: (id: number) => apiFetchJson<{ ok: boolean; deleted: number }>(`/pc/api/places/${id}`, { method: 'DELETE' }),

  rate: (id: number, rating: number | null) =>
    apiFetchJson<PlaceRes & { who: string; rating: number | null }>(`/pc/api/places/${id}/rate`, {
      method: 'POST',
      body: { rating },
    }),

  addItem: (id: number, body: { name: string; verdict?: ItemVerdict | null; note?: string | null }) =>
    apiFetchJson<ItemRes>(`/pc/api/places/${id}/items`, { method: 'POST', body }),

  updateItem: (id: number, itemId: number, body: { name?: string; verdict?: ItemVerdict | null; note?: string | null }) =>
    apiFetchJson<ItemRes>(`/pc/api/places/${id}/items/${itemId}`, { method: 'PATCH', body }),

  removeItem: (id: number, itemId: number) =>
    apiFetchJson<{ ok: boolean; place: Place }>(`/pc/api/places/${id}/items/${itemId}`, { method: 'DELETE' }),

  resolveUrl: (text: string, signal?: AbortSignal) =>
    apiFetchJson<ResolveUrlResponse>('/pc/api/places/resolve-url', {
      method: 'POST',
      body: { url: text },
      signal,
      timeoutMs: 15_000,
    }),
};

/** True when pasted text contains something the resolver can work with. */
export function looksLikeLink(text: string): boolean {
  return /https?:\/\/\S+/i.test(text) || /(?:^|\s)(?:www\.)?(?:maps\.app\.goo\.gl|goo\.gl\/maps|instagram\.com|instagr\.am|google\.[a-z.]+\/maps)\//i.test(text);
}

export function placeAverage(p: Pick<Place, 'rating_ayush' | 'rating_amrita'>): number | null {
  const vals = [p.rating_ayush, p.rating_amrita].filter((v): v is number => v != null);
  if (!vals.length) return null;
  return vals.reduce((a, b) => a + b, 0) / vals.length;
}

export function todayIso(): string {
  const d = new Date();
  const m = String(d.getMonth() + 1).padStart(2, '0');
  const day = String(d.getDate()).padStart(2, '0');
  return `${d.getFullYear()}-${m}-${day}`;
}

/** `2026-01-15` → `15 Jan` (adds the year when it isn't this year). */
export function shortVisitDate(iso: string | null | undefined): string {
  if (!iso) return '';
  const m = /^(\d{4})-(\d{2})-(\d{2})$/.exec(iso);
  if (!m) return iso;
  const d = new Date(Number(m[1]), Number(m[2]) - 1, Number(m[3]));
  const sameYear = d.getFullYear() === new Date().getFullYear();
  return d.toLocaleDateString(undefined, sameYear ? { day: 'numeric', month: 'short' } : { day: 'numeric', month: 'short', year: 'numeric' });
}

export function hostLabel(url: string | null | undefined): string {
  if (!url) return '';
  try {
    return new URL(url).hostname.replace(/^www\./, '');
  } catch {
    return url;
  }
}
