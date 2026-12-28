import { ApiError, apiFetchJson, authHeaders } from './api';
import { MAX_PHOTO_BYTES, planUploadBatches } from './placesBoard';
import type {
  ItemVerdict,
  OrderAgainResponse,
  PhotoPatch,
  Place,
  PlaceInput,
  PlaceItem,
  PlacePhoto,
  PlacesListResponse,
  ResolveUrlResponse,
} from '../types/places';

type PlaceRes = { ok: boolean; place: Place };
type PhotoRes = { ok: boolean; photo: PlacePhoto; place: Place };
type UploadRes = { ok: boolean; photos: PlacePhoto[]; place: Place };

/** One multipart request with upload progress (fetch can't report upload progress). */
function postPhotos(
  placeId: number,
  files: File[],
  fields: { caption?: string; item_id?: number | null },
  onProgress: (loaded: number) => void,
  signal?: AbortSignal,
): Promise<UploadRes> {
  return new Promise((resolve, reject) => {
    const form = new FormData();
    for (const f of files) form.append('file', f, f.name || 'photo.jpg');
    if (fields.caption) form.append('caption', fields.caption);
    if (fields.item_id != null) form.append('item_id', String(fields.item_id));
    const xhr = new XMLHttpRequest();
    xhr.open('POST', `/pc/api/places/${placeId}/photos`);
    xhr.withCredentials = true;
    xhr.timeout = 180_000;
    for (const [k, v] of Object.entries(authHeaders())) xhr.setRequestHeader(k, v);
    xhr.upload.onprogress = (e) => onProgress(e.loaded);
    const fail = (msg: string, status = 0) => reject(new ApiError(msg, status));
    xhr.onload = () => {
      let body: Record<string, unknown> | null = null;
      try {
        body = xhr.responseText ? (JSON.parse(xhr.responseText) as Record<string, unknown>) : null;
      } catch {
        body = null;
      }
      if (xhr.status >= 200 && xhr.status < 300 && body) {
        resolve(body as unknown as UploadRes);
        return;
      }
      const err = body && typeof body.error === 'string' ? body.error : '';
      if (xhr.status === 413) fail(err || 'That upload is too big. Try fewer photos at once.', 413);
      else fail(err || `Upload failed (HTTP ${xhr.status})`, xhr.status);
    };
    xhr.onerror = () => fail('Network error while uploading');
    xhr.ontimeout = () => fail('Upload timed out');
    xhr.onabort = () => fail('Upload cancelled');
    if (signal) {
      if (signal.aborted) {
        fail('Upload cancelled');
        return;
      }
      signal.addEventListener('abort', () => xhr.abort(), { once: true });
    }
    xhr.send(form);
  });
}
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

  setPinned: (id: number, pinned: boolean) =>
    apiFetchJson<PlaceRes>(`/pc/api/places/${id}`, { method: 'PATCH', body: { pinned } }),

  /** Save (or with nulls, reset) a card's spot on the canvas. */
  moveOnBoard: (id: number, x: number | null, y: number | null) =>
    apiFetchJson<PlaceRes>(`/pc/api/places/${id}`, { method: 'PATCH', body: { board_x: x, board_y: y } }),

  /**
   * Uploads in requests of <= 10 files / 40 MB (Cloudflare caps bodies at 100 MB). Files over 15 MB are skipped
   * and reported in `skipped`. Resolves with the place after the last batch.
   */
  uploadPhotos: async (
    placeId: number,
    files: File[],
    opts: {
      caption?: string;
      item_id?: number | null;
      onProgress?: (fraction: number) => void;
      signal?: AbortSignal;
    } = {},
  ): Promise<{ place: Place | null; photos: PlacePhoto[]; skipped: string[] }> => {
    const ok = files.filter((f) => f.size > 0 && f.size <= MAX_PHOTO_BYTES);
    const skipped = files.filter((f) => !ok.includes(f)).map((f) => f.name || 'photo');
    const total = ok.reduce((n, f) => n + f.size, 0) || 1;
    let done = 0;
    let place: Place | null = null;
    const photos: PlacePhoto[] = [];
    for (const batch of planUploadBatches(ok)) {
      const size = batch.reduce((n, f) => n + f.size, 0);
      const res = await postPhotos(
        placeId,
        batch,
        { caption: opts.caption, item_id: opts.item_id },
        (loaded) => opts.onProgress?.(Math.min(0.99, (done + Math.min(loaded, size)) / total)),
        opts.signal,
      );
      done += size;
      place = res.place;
      photos.push(...res.photos);
      opts.onProgress?.(Math.min(1, done / total));
    }
    return { place, photos, skipped };
  },

  updatePhoto: (placeId: number, photoId: number, body: PhotoPatch) =>
    apiFetchJson<PhotoRes>(`/pc/api/places/${placeId}/photos/${photoId}`, { method: 'PATCH', body }),

  removePhoto: (placeId: number, photoId: number) =>
    apiFetchJson<{ ok: boolean; deleted: number; place: Place }>(`/pc/api/places/${placeId}/photos/${photoId}`, {
      method: 'DELETE',
    }),

  orderAgain: (signal?: AbortSignal) => apiFetchJson<OrderAgainResponse>('/pc/api/places/order-again', { signal }),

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
