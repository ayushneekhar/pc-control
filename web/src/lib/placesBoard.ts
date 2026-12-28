// Pure helpers for the "Table for Two" board. No React / DOM imports so `npm test` can run them under node.

export type Verdict = 'loved' | 'good' | 'meh' | 'skip';
export type Who = 'ayush' | 'amrita';

/** Stable `-max..+max` degrees from a place id, so a card keeps its tilt across renders and reloads. */
export function seededTilt(id: number, max = 2.5): number {
  let h = Math.imul((id | 0) ^ 0x9e3779b9, 0x85ebca6b);
  h ^= h >>> 13;
  h = Math.imul(h, 0xc2b2ae35);
  h ^= h >>> 16;
  const unit = (h >>> 0) / 0xffffffff; // 0..1
  return Math.round((unit * 2 - 1) * max * 100) / 100;
}

/** Second, independent seed in 0..1 (tape vs pin, tape angle). */
export function seededUnit(id: number, salt = 1): number {
  let h = Math.imul((id | 0) + salt * 0x27d4eb2d, 0x165667b1);
  h ^= h >>> 15;
  h = Math.imul(h, 0x2c1b3c6d);
  h ^= h >>> 12;
  return (h >>> 0) / 0xffffffff;
}

const VERDICT_CYCLE: (Verdict | null)[] = [null, 'loved', 'good', 'meh', 'skip'];

/** One tap on a receipt row: none → loved → good → meh → skip → none. */
export function nextVerdict(v: Verdict | null): Verdict | null {
  const i = VERDICT_CYCLE.indexOf(v);
  return VERDICT_CYCLE[(i + 1) % VERDICT_CYCLE.length];
}

export const VERDICT_GLYPH: Record<Verdict, { glyph: string; label: string }> = {
  loved: { glyph: '♥', label: 'LOVED' },
  good: { glyph: '✓', label: 'GOOD' },
  meh: { glyph: '〰', label: 'MEH' },
  skip: { glyph: '✕', label: 'SKIP' },
};

export const MAX_PHOTO_BYTES = 15 * 1024 * 1024;
export const MAX_FILES_PER_REQUEST = 10;
/** Cloudflare caps a request body at 100 MB; stay well under it. */
export const MAX_BATCH_BYTES = 40 * 1024 * 1024;

/** Split files into upload requests of <= 10 files and <= 40 MB (a single big file gets its own request). */
export function planUploadBatches<T extends { size: number }>(
  files: T[],
  maxFiles = MAX_FILES_PER_REQUEST,
  maxBytes = MAX_BATCH_BYTES,
): T[][] {
  const out: T[][] = [];
  let cur: T[] = [];
  let bytes = 0;
  for (const f of files) {
    if (cur.length && (cur.length >= maxFiles || bytes + f.size > maxBytes)) {
      out.push(cur);
      cur = [];
      bytes = 0;
    }
    cur.push(f);
    bytes += f.size;
  }
  if (cur.length) out.push(cur);
  return out;
}

/** Group by neighbourhood (case-insensitive), biggest group first, places without an area last. */
export function groupByArea<T extends { area: string | null }>(list: T[], noAreaLabel = 'Somewhere else'): { area: string; items: T[] }[] {
  const groups = new Map<string, { area: string; items: T[] }>();
  const loose: T[] = [];
  for (const p of list) {
    const a = (p.area || '').trim();
    if (!a) {
      loose.push(p);
      continue;
    }
    const k = a.toLowerCase();
    const g = groups.get(k);
    if (g) g.items.push(p);
    else groups.set(k, { area: a, items: [p] });
  }
  const sorted = [...groups.values()].sort((x, y) => y.items.length - x.items.length || x.area.localeCompare(y.area));
  if (loose.length) sorted.push({ area: noAreaLabel, items: loose });
  return sorted;
}

/** Fisher–Yates with an injectable 0..1 random source. */
export function shuffled<T>(list: T[], rand: () => number = Math.random): T[] {
  const out = list.slice();
  for (let i = out.length - 1; i > 0; i--) {
    const j = Math.floor(rand() * (i + 1));
    [out[i], out[j]] = [out[j], out[i]];
  }
  return out;
}

const MONTHS = ['JAN', 'FEB', 'MAR', 'APR', 'MAY', 'JUN', 'JUL', 'AUG', 'SEP', 'OCT', 'NOV', 'DEC'];

/** `2025-12-28` → `28 DEC` (adds `'25` when not this year). */
export function stampDate(iso: string | null | undefined, thisYear = new Date().getFullYear()): string {
  const m = /^(\d{4})-(\d{2})-(\d{2})$/.exec(iso || '');
  if (!m) return '';
  const y = Number(m[1]);
  const base = `${Number(m[3])} ${MONTHS[Number(m[2]) - 1] || ''}`.trim();
  return y === thisYear ? base : `${base} '${String(y).slice(2)}`;
}

export type RatingState =
  | { kind: 'none' }
  | { kind: 'waiting'; on: Who }
  | { kind: 'both'; avg: number };

export function ratingState(a: number | null, b: number | null): RatingState {
  if (a != null && b != null) return { kind: 'both', avg: Math.round(((a + b) / 2) * 10) / 10 };
  if (a != null) return { kind: 'waiting', on: 'amrita' };
  if (b != null) return { kind: 'waiting', on: 'ayush' };
  return { kind: 'none' };
}

/** Pinned first, then the chosen order (stable). */
export function pinnedFirst<T extends { pinned?: boolean }>(list: T[]): T[] {
  return list
    .map((p, i) => ({ p, i }))
    .sort((x, y) => Number(Boolean(y.p.pinned)) - Number(Boolean(x.p.pinned)) || x.i - y.i)
    .map((x) => x.p);
}
