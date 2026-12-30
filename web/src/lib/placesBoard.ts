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

// ---------------------------------------------------------------- infinite canvas

export interface BoardPoint {
  x: number;
  y: number;
}

export interface BoardRect extends BoardPoint {
  w: number;
  h: number;
}

/** Camera: screen = world * z + (x, y). */
export interface BoardCamera extends BoardPoint {
  z: number;
}

/** Places are tickets or polaroids; trips are boarding passes, with a cover photo (`pass`) or without (`stub`). */
export type BoardCardKind = 'ticket' | 'polaroid' | 'pass' | 'stub';

export interface BoardLayoutCard {
  id: number;
  kind: BoardCardKind;
  /** Saved `board_x` / `board_y` (top-left corner), or null for auto-layout. */
  saved: BoardPoint | null;
}

/** Server-side bound for `board_x` / `board_y` (see docs/PLACES_API.md). */
export const BOARD_LIMIT = 50_000;
export const ZOOM_MIN = 0.4;
export const ZOOM_MAX = 1.8;

/** Estimated on-canvas card sizes (CSS pins the widths; heights measured at the default note length). */
export const BOARD_CARD: Record<BoardCardKind, { w: number; h: number }> = {
  ticket: { w: 340, h: 180 },
  polaroid: { w: 256, h: 410 },
  pass: { w: 320, h: 350 },
  stub: { w: 320, h: 260 },
};

/**
 * One lattice per kind: tickets fan out to the left of the origin, polaroids to the right, so each tab is a tight
 * cluster and "All" reads as "want to go | visited". Cells leave room for the gap, the jitter and the tape.
 */
export const BOARD_CELL: Record<BoardCardKind, { w: number; h: number; side: -1 | 1 }> = {
  ticket: { w: 384, h: 236, side: -1 },
  polaroid: { w: 316, h: 462, side: 1 },
  // Mirrors Lattice.Boarding / Lattice.Stub in the Android app.
  pass: { w: 364, h: 402, side: 1 },
  stub: { w: 364, h: 312, side: -1 },
};

/** Gap between the two clusters at the origin. */
const CLUSTER_GAP = 24;
const JITTER_X = 10;
const JITTER_Y = 8;

export function clampZoom(z: number): number {
  if (!Number.isFinite(z)) return 1;
  return Math.min(ZOOM_MAX, Math.max(ZOOM_MIN, z));
}

/** Rounded, in-range coordinate for a PATCH. */
export function clampBoard(v: number): number {
  if (!Number.isFinite(v)) return 0;
  return Math.round(Math.min(BOARD_LIMIT, Math.max(-BOARD_LIMIT, v)));
}

/**
 * Cell centres for one kind on a brick (staggered) lattice in its half of the board, nearest the middle first and
 * swept by angle so it grows like a spiral. A longer list always starts with the shorter one.
 */
export function spiralSlots(count: number, kind: BoardCardKind = 'ticket'): BoardPoint[] {
  if (count <= 0) return [];
  const cell = BOARD_CELL[kind];
  const x0 = cell.w / 2 + CLUSTER_GAP; // first column's centre distance from the origin
  let k = Math.ceil(Math.sqrt(count * 2)) + 1;
  for (;;) {
    const cells: (BoardPoint & { d: number; a: number })[] = [];
    for (let r = -k; r <= k; r++) {
      const shift = (Math.abs(r) % 2) * (cell.w / 2);
      for (let c = 0; c <= k + 1; c++) {
        const off = c * cell.w + shift; // distance from the first column
        const y = r * cell.h;
        // Landscape-ish half-disc: rows cost a bit more than columns.
        const d = Math.round(Math.hypot(off, y * 1.25));
        const a = (Math.atan2(y, off) + 2 * Math.PI) % (2 * Math.PI);
        cells.push({ x: cell.side * (x0 + off), y, d, a });
      }
    }
    cells.sort((p, q) => p.d - q.d || p.a - q.a);
    const maxD = Math.min(k * cell.w, k * cell.h * 1.25);
    const inside = cells.filter((cl) => cl.d <= maxD);
    if (inside.length >= count) return inside.slice(0, count).map(({ x, y }) => ({ x, y }));
    k *= 2;
  }
}

export function rectsOverlap(a: BoardRect, b: BoardRect, gap = 0): boolean {
  return a.x < b.x + b.w + gap && b.x < a.x + a.w + gap && a.y < b.y + b.h + gap && b.y < a.y + a.h + gap;
}

function slotRect(slot: BoardPoint, card: BoardLayoutCard): BoardRect {
  const size = BOARD_CARD[card.kind];
  const jx = (seededUnit(card.id, 11) * 2 - 1) * JITTER_X;
  const jy = (seededUnit(card.id, 13) * 2 - 1) * JITTER_Y;
  return { x: Math.round(slot.x - size.w / 2 + jx), y: Math.round(slot.y - size.h / 2 + jy), w: size.w, h: size.h };
}

/**
 * Where every card sits (top-left). Saved cards keep their spot. The rest take the spiral cell matching their rank by id
 * among cards of the same kind, saved ones included, so saving, moving or filtering a card never shifts the others and a
 * new place lands on the outside. An auto card whose cell is covered by a saved card moves to the first free cell past
 * the end of its spiral. Stamping a ticket as visited moves it to the polaroid side, and unsaved cards with a higher
 * id shift by one cell to close / make the gap.
 */
export function boardLayout(cards: BoardLayoutCard[]): Map<number, BoardPoint & { auto: boolean }> {
  const out = new Map<number, BoardPoint & { auto: boolean }>();
  const sorted = cards.slice().sort((a, b) => a.id - b.id);
  const saved: BoardRect[] = [];
  for (const c of sorted) {
    if (!c.saved) continue;
    out.set(c.id, { x: c.saved.x, y: c.saved.y, auto: false });
    saved.push({ ...c.saved, ...BOARD_CARD[c.kind] });
  }
  const taken: BoardRect[] = saved.slice();
  for (const kind of ['ticket', 'polaroid', 'pass', 'stub'] as BoardCardKind[]) {
    const group = sorted.filter((c) => c.kind === kind);
    let slots = spiralSlots(group.length, kind);
    const bumped: BoardLayoutCard[] = [];
    group.forEach((c, i) => {
      if (c.saved) return;
      const r = slotRect(slots[i], c);
      if (saved.some((s) => rectsOverlap(r, s, 16))) {
        bumped.push(c);
        return;
      }
      out.set(c.id, { x: r.x, y: r.y, auto: true });
      taken.push(r);
    });
    let next = group.length;
    for (const c of bumped) {
      for (;;) {
        if (next >= slots.length) slots = spiralSlots(Math.max(slots.length * 2, 8), kind);
        const r = slotRect(slots[next++], c);
        if (!taken.some((s) => rectsOverlap(r, s, 16))) {
          out.set(c.id, { x: r.x, y: r.y, auto: true });
          taken.push(r);
          break;
        }
      }
    }
  }
  return out;
}

export function boundsOf(rects: BoardRect[]): BoardRect | null {
  if (!rects.length) return null;
  let x0 = Infinity;
  let y0 = Infinity;
  let x1 = -Infinity;
  let y1 = -Infinity;
  for (const r of rects) {
    x0 = Math.min(x0, r.x);
    y0 = Math.min(y0, r.y);
    x1 = Math.max(x1, r.x + r.w);
    y1 = Math.max(y1, r.y + r.h);
  }
  return { x: x0, y: y0, w: x1 - x0, h: y1 - y0 };
}

/** Camera that centres and frames every rect inside a `viewW` × `viewH` viewport (never zooms in past `maxZoom`). */
export function fitCamera(rects: BoardRect[], viewW: number, viewH: number, pad = 56, maxZoom = 1): BoardCamera {
  const b = boundsOf(rects);
  if (!b || viewW <= 0 || viewH <= 0) return { x: viewW / 2, y: viewH / 2, z: 1 };
  const z = clampZoom(Math.min((viewW - pad * 2) / Math.max(b.w, 1), (viewH - pad * 2) / Math.max(b.h, 1), maxZoom));
  return { x: viewW / 2 - (b.x + b.w / 2) * z, y: viewH / 2 - (b.y + b.h / 2) * z, z };
}

/** Zoom by `factor` keeping the world point under screen point (px, py) fixed. */
export function zoomAt(cam: BoardCamera, factor: number, px: number, py: number): BoardCamera {
  const z = clampZoom(cam.z * factor);
  const k = z / cam.z;
  return { x: px - (px - cam.x) * k, y: py - (py - cam.y) * k, z };
}

export function screenToWorld(cam: BoardCamera, sx: number, sy: number): BoardPoint {
  return { x: (sx - cam.x) / cam.z, y: (sy - cam.y) / cam.z };
}
