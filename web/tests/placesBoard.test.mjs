// Run with npm test.
import assert from 'node:assert/strict';
import { test } from 'node:test';
import {
  BOARD_CARD,
  BOARD_LIMIT,
  boardLayout,
  boundsOf,
  clampBoard,
  clampZoom,
  fitCamera,
  groupByArea,
  rectsOverlap,
  screenToWorld,
  spiralSlots,
  zoomAt,
  nextVerdict,
  pinnedFirst,
  planUploadBatches,
  ratingState,
  seededTilt,
  shuffled,
  stampDate,
} from '../node_modules/.cache/web-test/lib/placesBoard.js';

test('seeded tilt is stable and within ±2.5deg', () => {
  const seen = new Set();
  for (let id = 1; id < 500; id++) {
    const t = seededTilt(id);
    assert.equal(t, seededTilt(id));
    assert.ok(t >= -2.5 && t <= 2.5, `${id}: ${t}`);
    seen.add(Math.sign(t));
  }
  assert.ok(seen.has(1) && seen.has(-1), 'tilts go both ways');
});

test('verdict cycles none → loved → good → meh → skip → none', () => {
  const seq = [null];
  for (let i = 0; i < 5; i++) seq.push(nextVerdict(seq[seq.length - 1]));
  assert.deepEqual(seq, [null, 'loved', 'good', 'meh', 'skip', null]);
});

test('upload batches respect file count and byte caps', () => {
  const MB = 1024 * 1024;
  const files = Array.from({ length: 23 }, (_, i) => ({ i, size: MB }));
  assert.deepEqual(planUploadBatches(files).map((b) => b.length), [10, 10, 3]);
  const big = [{ size: 14 * MB }, { size: 14 * MB }, { size: 14 * MB }, { size: 1 * MB }];
  assert.deepEqual(planUploadBatches(big).map((b) => b.length), [2, 2]);
  assert.deepEqual(planUploadBatches([]), []);
  assert.deepEqual(planUploadBatches([{ size: 90 * MB }]).map((b) => b.length), [1]);
});

test('group by neighbourhood: largest first, no-area last, case-insensitive', () => {
  const g = groupByArea([
    { id: 1, area: 'HSR' },
    { id: 2, area: 'Indiranagar' },
    { id: 3, area: null },
    { id: 4, area: 'indiranagar' },
    { id: 5, area: ' ' },
  ]);
  assert.deepEqual(g.map((x) => [x.area, x.items.map((p) => p.id)]), [
    ['Indiranagar', [2, 4]],
    ['HSR', [1]],
    ['Somewhere else', [3, 5]],
  ]);
});

test('shuffle is a permutation', () => {
  let seed = 7;
  const rand = () => ((seed = (seed * 16807) % 2147483647) / 2147483647);
  const src = [1, 2, 3, 4, 5, 6, 7, 8];
  const out = shuffled(src, rand);
  assert.notDeepEqual(out, src);
  assert.deepEqual([...out].sort((a, b) => a - b), src);
  assert.deepEqual(src, [1, 2, 3, 4, 5, 6, 7, 8], 'input untouched');
});

test('stamp dates and rating states', () => {
  assert.equal(stampDate('2025-12-28', 2025), '28 DEC');
  assert.equal(stampDate('2024-01-05', 2025), "5 JAN '24");
  assert.equal(stampDate(null), '');
  assert.deepEqual(ratingState(null, null), { kind: 'none' });
  assert.deepEqual(ratingState(4, null), { kind: 'waiting', on: 'amrita' });
  assert.deepEqual(ratingState(null, 3), { kind: 'waiting', on: 'ayush' });
  assert.deepEqual(ratingState(5, 4), { kind: 'both', avg: 4.5 });
});

test('pinned places float to the top, order otherwise kept', () => {
  const out = pinnedFirst([{ id: 1 }, { id: 2, pinned: true }, { id: 3 }, { id: 4, pinned: true }]);
  assert.deepEqual(out.map((p) => p.id), [2, 4, 1, 3]);
});

// ---------------------------------------------------------------- infinite canvas

const rectOf = (pos, kind) => ({ x: pos.x, y: pos.y, ...BOARD_CARD[kind] });

test('spiral slots hug the middle, keep their order as the board grows, and keep kinds apart', () => {
  for (const kind of ['ticket', 'polaroid']) {
    const small = spiralSlots(12, kind);
    const big = spiralSlots(200, kind);
    assert.deepEqual(big.slice(0, 12), small);
    assert.equal(new Set(big.map((p) => `${p.x},${p.y}`)).size, 200);
    assert.equal(small[0].y, 0);
    for (const p of big) assert.ok(kind === 'ticket' ? p.x < 0 : p.x > 0, `${kind} ${p.x}`);
  }
});

test('auto layout never overlaps and leaves saved cards where they are', () => {
  const cards = [];
  for (let id = 1; id <= 60; id++) cards.push({ id, kind: id % 3 ? 'ticket' : 'polaroid', saved: null });
  cards[4].saved = { x: 0, y: 0 }; // right on top of the first auto cell
  cards[9].saved = { x: -900, y: 420 };
  const layout = boardLayout(cards);
  assert.equal(layout.size, 60);
  assert.deepEqual(layout.get(5), { x: 0, y: 0, auto: false });
  assert.deepEqual(layout.get(10), { x: -900, y: 420, auto: false });
  const rects = cards.map((c) => ({ id: c.id, r: rectOf(layout.get(c.id), c.kind) }));
  for (let i = 0; i < rects.length; i++)
    for (let j = i + 1; j < rects.length; j++)
      assert.ok(!rectsOverlap(rects[i].r, rects[j].r), `${rects[i].id} overlaps ${rects[j].id}`);
});

test('saving one card or adding a place does not move the others', () => {
  const cards = [];
  for (let id = 1; id <= 20; id++) cards.push({ id, kind: id % 4 ? 'ticket' : 'polaroid', saved: null });
  const before = boardLayout(cards);
  const after = boardLayout(cards.map((c) => (c.id === 7 ? { ...c, saved: { x: 5000, y: 5000 } } : c)));
  for (const c of cards) {
    if (c.id === 7) continue;
    assert.deepEqual(after.get(c.id), before.get(c.id), `card ${c.id}`);
  }
  // Stamping a ticket moves it to the polaroid side; only cards with a higher id close up / make room.
  const stamped = boardLayout(cards.map((c) => (c.id === 13 ? { ...c, kind: 'polaroid' } : c)));
  for (const c of cards) if (c.id < 13) assert.deepEqual(stamped.get(c.id), before.get(c.id), `card ${c.id}`);
  // A new place lands on the outside; nobody else moves.
  const grown = boardLayout([...cards, { id: 99, kind: 'ticket', saved: null }]);
  for (const c of cards) assert.deepEqual(grown.get(c.id), before.get(c.id));
});

test('a card bumped by a saved one is the only one that moves', () => {
  const cards = [];
  for (let id = 1; id <= 10; id++) cards.push({ id, kind: 'ticket', saved: null });
  const before = boardLayout(cards);
  const target = before.get(4);
  const after = boardLayout(cards.map((c) => (c.id === 9 ? { ...c, saved: { x: target.x, y: target.y } } : c)));
  assert.notDeepEqual(after.get(4), before.get(4));
  for (const id of [1, 2, 3, 5, 6, 7, 8, 10]) assert.deepEqual(after.get(id), before.get(id));
  assert.ok(!rectsOverlap(rectOf(after.get(4), 'ticket'), rectOf(after.get(9), 'ticket')));
});

test('fit camera frames all cards and respects zoom limits', () => {
  const rects = [{ x: -100, y: -50, w: 200, h: 100 }, { x: 900, y: 600, w: 340, h: 214 }];
  const cam = fitCamera(rects, 1200, 800);
  const b = boundsOf(rects);
  const tl = { x: b.x * cam.z + cam.x, y: b.y * cam.z + cam.y };
  const br = { x: (b.x + b.w) * cam.z + cam.x, y: (b.y + b.h) * cam.z + cam.y };
  assert.ok(tl.x >= 55.9 && tl.y >= 55.9 && br.x <= 1144.1 && br.y <= 744.1, JSON.stringify({ tl, br, cam }));
  assert.ok(Math.abs((tl.x + br.x) / 2 - 600) < 0.01 && Math.abs((tl.y + br.y) / 2 - 400) < 0.01);
  assert.equal(fitCamera([{ x: 0, y: 0, w: 10, h: 10 }], 1200, 800).z, 1, 'never zooms in past 100%');
  assert.equal(fitCamera([{ x: 0, y: 0, w: 90000, h: 10 }], 1200, 800).z, 0.4);
  assert.deepEqual(fitCamera([], 1000, 600), { x: 500, y: 300, z: 1 });
});

test('zooming keeps the point under the cursor fixed and clamps 0.4x..1.8x', () => {
  const cam = { x: 120, y: -40, z: 1 };
  const before = screenToWorld(cam, 300, 200);
  const next = zoomAt(cam, 1.5, 300, 200);
  const after = screenToWorld(next, 300, 200);
  assert.ok(Math.abs(before.x - after.x) < 1e-9 && Math.abs(before.y - after.y) < 1e-9);
  assert.equal(zoomAt(cam, 10, 0, 0).z, 1.8);
  assert.equal(zoomAt(cam, 0.01, 0, 0).z, 0.4);
  assert.equal(clampZoom(Number.NaN), 1);
});

test('board coordinates are rounded and clamped to the API range', () => {
  assert.equal(clampBoard(12.6), 13);
  assert.equal(clampBoard(BOARD_LIMIT + 10), BOARD_LIMIT);
  assert.equal(clampBoard(-BOARD_LIMIT - 10), -BOARD_LIMIT);
  assert.equal(clampBoard(Number.POSITIVE_INFINITY), 0);
});
