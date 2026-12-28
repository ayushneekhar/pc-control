// Run with npm test.
import assert from 'node:assert/strict';
import { test } from 'node:test';
import {
  groupByArea,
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
