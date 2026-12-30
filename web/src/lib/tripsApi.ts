import { ApiError, apiFetchJson, authHeaders } from './api';
import type { ParsedTicket, Ticket, TicketInput, Trip, TripInput, TripPhoto, TripsListResponse } from '../types/trips';

const BASE = '/pc/api/trips';

type TripRes = { ok: boolean; trip: Trip };
type TicketRes = { ok: boolean; ticket: Ticket | null; trip: Trip };

export const MAX_TICKET_FILE_BYTES = 15 * 1024 * 1024;

/** One multipart POST with upload progress (fetch can't report upload progress). */
function postForm<T>(path: string, form: FormData, onProgress?: (fraction: number) => void): Promise<T> {
  return new Promise((resolve, reject) => {
    const xhr = new XMLHttpRequest();
    xhr.open('POST', path);
    xhr.withCredentials = true;
    xhr.timeout = 180_000;
    for (const [k, v] of Object.entries(authHeaders())) xhr.setRequestHeader(k, v);
    xhr.upload.onprogress = (e) => e.lengthComputable && onProgress?.(e.loaded / e.total);
    const fail = (msg: string, status = 0) => reject(new ApiError(msg, status));
    xhr.onload = () => {
      let body: Record<string, unknown> | null = null;
      try {
        body = xhr.responseText ? (JSON.parse(xhr.responseText) as Record<string, unknown>) : null;
      } catch {
        body = null;
      }
      if (xhr.status >= 200 && xhr.status < 300 && body) {
        resolve(body as unknown as T);
        return;
      }
      const err = body && typeof body.error === 'string' ? body.error : '';
      fail(err || `Upload failed (HTTP ${xhr.status})`, xhr.status);
    };
    xhr.onerror = () => fail('Network error while uploading');
    xhr.ontimeout = () => fail('Upload timed out');
    xhr.send(form);
  });
}

export const tripsApi = {
  list: (signal?: AbortSignal) => apiFetchJson<TripsListResponse>(`${BASE}?sort=recent`, { signal }),
  get: (id: number) => apiFetchJson<{ trip: Trip }>(`${BASE}/${id}`),
  create: (body: TripInput) => apiFetchJson<TripRes>(BASE, { method: 'POST', body }),
  update: (id: number, body: TripInput) => apiFetchJson<TripRes>(`${BASE}/${id}`, { method: 'PATCH', body }),
  remove: (id: number) => apiFetchJson<{ ok: boolean; deleted: number }>(`${BASE}/${id}`, { method: 'DELETE' }),
  /** A drop on the canvas (top-left corner), or a reset with both null. */
  moveOnBoard: (id: number, x: number | null, y: number | null) =>
    apiFetchJson<TripRes>(`${BASE}/${id}`, { method: 'PATCH', body: { board_x: x, board_y: y } }),

  comment: (id: number, body: string) =>
    apiFetchJson<TripRes>(`${BASE}/${id}/comments`, { method: 'POST', body: { body } }),
  removeComment: (id: number, commentId: number) =>
    apiFetchJson<TripRes>(`${BASE}/${id}/comments/${commentId}`, { method: 'DELETE' }),

  uploadPhotos: (id: number, files: File[], onProgress?: (fraction: number) => void) => {
    const form = new FormData();
    for (const f of files) form.append('file', f, f.name || 'photo.jpg');
    return postForm<{ ok: boolean; photos: TripPhoto[]; trip: Trip }>(`${BASE}/${id}/photos`, form, onProgress);
  },
  setCover: (id: number, photoId: number) =>
    apiFetchJson<TripRes>(`${BASE}/${id}/photos/${photoId}`, { method: 'PATCH', body: { is_cover: true } }),
  removePhoto: (id: number, photoId: number) =>
    apiFetchJson<TripRes>(`${BASE}/${id}/photos/${photoId}`, { method: 'DELETE' }),

  addTicket: (id: number, body: TicketInput) =>
    apiFetchJson<TicketRes>(`${BASE}/${id}/tickets`, { method: 'POST', body }),
  updateTicket: (id: number, ticketId: number, body: TicketInput) =>
    apiFetchJson<TicketRes>(`${BASE}/${id}/tickets/${ticketId}`, { method: 'PATCH', body }),
  removeTicket: (id: number, ticketId: number) =>
    apiFetchJson<{ ok: boolean; deleted: number; trip: Trip }>(`${BASE}/${id}/tickets/${ticketId}`, { method: 'DELETE' }),
  attach: (id: number, ticketId: number, file: File, onProgress?: (fraction: number) => void) => {
    const form = new FormData();
    form.append('file', file, file.name || 'ticket');
    return postForm<TicketRes>(`${BASE}/${id}/tickets/${ticketId}/file`, form, onProgress);
  },
  /** Reads a confirmation PDF or photo into ticket fields to prefill the form. Nothing is stored. */
  parseTicket: (file: File) => {
    const form = new FormData();
    form.append('file', file, file.name || 'ticket');
    return postForm<ParsedTicket>(`${BASE}/parse-ticket`, form);
  },
  detach: (id: number, ticketId: number) =>
    apiFetchJson<TicketRes>(`${BASE}/${id}/tickets/${ticketId}/file`, { method: 'DELETE' }),
};

/**
 * Opens an attachment in a new tab. The tab is opened before the fetch so the browser doesn't treat it as a
 * popup; the file itself needs our auth header, so it arrives as a blob.
 */
export async function openTicketFile(url: string, name: string): Promise<void> {
  const tab = window.open('', '_blank');
  try {
    const res = await fetch(url, { headers: authHeaders(), credentials: 'same-origin' });
    if (!res.ok) throw new ApiError(res.status === 404 ? 'That attachment is gone' : `Could not open (HTTP ${res.status})`, res.status);
    const href = URL.createObjectURL(await res.blob());
    if (tab) {
      tab.location.href = href;
    } else {
      const a = document.createElement('a');
      a.href = href;
      a.download = name;
      a.click();
    }
    window.setTimeout(() => URL.revokeObjectURL(href), 60_000);
  } catch (e) {
    tab?.close();
    throw e;
  }
}

/** `2026-12-20` → `20 Dec`; a range in one month reads `20–24 Dec`. Adds the year when it isn't this year. */
export function tripDates(start: string | null, end: string | null, thisYear = new Date().getFullYear()): string {
  const parse = (iso: string | null) => {
    const m = /^(\d{4})-(\d{2})-(\d{2})/.exec(iso || '');
    return m ? { y: Number(m[1]), m: Number(m[2]), d: Number(m[3]) } : null;
  };
  const MONTHS = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'];
  const a = parse(start);
  const b = parse(end);
  const fmt = (x: { y: number; m: number; d: number }, year: boolean) =>
    `${x.d} ${MONTHS[x.m - 1]}${year && x.y !== thisYear ? ` ${x.y}` : ''}`;
  if (!a && !b) return '';
  if (!a || !b) return fmt((a || b)!, true);
  if (a.y === b.y && a.m === b.m) return a.d === b.d ? fmt(a, true) : `${a.d}–${fmt(b, true)}`;
  return `${fmt(a, a.y !== b.y)} – ${fmt(b, true)}`;
}

/** `2026-12-20T06:15` → `20 Dec · 06:15`. */
export function ticketWhen(iso: string | null): string {
  if (!iso) return '';
  const [day, time] = iso.split('T');
  const date = tripDates(day, null);
  return time ? `${date} · ${time}` : date;
}

/** `₹3,056.30` with paise, `₹1,250` for whole rupees. */
export function rupees(n: number | null | undefined): string {
  if (n == null || !Number.isFinite(n)) return '';
  const paise = Math.round(n * 100);
  const whole = paise % 100 === 0;
  return `₹${(paise / 100).toLocaleString('en-IN', whole ? { maximumFractionDigits: 0 } : { minimumFractionDigits: 2, maximumFractionDigits: 2 })}`;
}
