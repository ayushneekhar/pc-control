// Run with npm test.
import assert from 'node:assert/strict';
import { getEventListeners } from 'node:events';
import { test } from 'node:test';
import { setImmediate } from 'node:timers/promises';
import { apiFetchJson, connectSse, subscribeAuthRequired } from '../node_modules/.cache/web-test/lib/api.js';

function setup(t, fetch) {
  t.mock.method(globalThis, 'fetch', fetch);
  const timers = new Map();
  let nextId = 0;
  globalThis.window = {
    setTimeout(callback, delay) {
      timers.set(++nextId, { callback, delay });
      return nextId;
    },
    clearTimeout: (id) => timers.delete(id),
  };
  t.after(() => { delete globalThis.window; });
  return timers;
}

test('clean EOF marks the stream disconnected and disposal cancels the retry', async (t) => {
  const timers = setup(t, async () => new Response('event: jobs\r\ndata: one\r\ndata: two\r\n\r\n'));
  const events = [];
  const stop = connectSse('/events', {
    onOpen: () => events.push('open'),
    onEvent: (event, data) => events.push([event, data]),
    onError: () => events.push('disconnected'),
  });
  await setImmediate();
  assert.deepEqual(events, ['open', ['jobs', 'one\ntwo'], 'disconnected']);
  assert.equal(timers.size, 1);
  stop();
  assert.equal(timers.size, 0);
});

test('empty streams back off until the first delivered event', async (t) => {
  const bodies = ['', ': ping\n\n', 'data: live\n\n'];
  const timers = setup(t, async () => new Response(bodies.shift()));
  const stop = connectSse('/events', { onEvent() {} });
  for (const delay of [1500, 2400, 1500]) {
    await setImmediate();
    assert.equal(timers.size, 1);
    const [timer] = timers.values();
    assert.equal(timer.delay, delay);
    if (bodies.length) {
      timers.clear();
      timer.callback();
    }
  }
  stop();
});

test('a late 401 from a disposed stream cannot expire a new session', async (t) => {
  let complete;
  const timers = setup(t, () => new Promise(resolve => { complete = resolve; }));
  const expired = t.mock.fn();
  t.after(subscribeAuthRequired(expired));
  const stop = connectSse('/events', { onEvent() {} });
  stop();
  complete(new Response(null, { status: 401 }));
  await setImmediate();
  assert.equal(expired.mock.callCount(), 0);
  assert.equal(timers.size, 0);
});

test('disposing during event delivery skips buffered events and aborts the request', async (t) => {
  let signal;
  const timers = setup(t, async (_, options) => {
    signal = options.signal;
    return new Response('data: first\n\ndata: second\n\n');
  });
  const seen = [];
  const stop = connectSse('/events', {
    onEvent: (_, value) => { seen.push(value); stop(); },
  });
  await setImmediate();
  assert.deepEqual(seen, ['first']);
  assert.ok(signal.aborted);
  assert.equal(timers.size, 0);
});

test('completed requests release shared abort listeners and timeout handles', async (t) => {
  const timers = setup(t, async () => Response.json({ ok: true }));
  const { signal } = new AbortController();
  for (let i = 0; i < 3; i++) {
    assert.deepEqual(await apiFetchJson('/snapshot', { signal }), { ok: true });
    assert.equal(getEventListeners(signal, 'abort').length, 0);
    assert.equal(timers.size, 0);
  }
});

test('a cancelled JSON response cannot report a stale authentication failure', async (t) => {
  let complete;
  const body = new Promise(resolve => { complete = resolve; });
  const timers = setup(t, async () => ({ ok: false, status: 401, text: () => body }));
  const expired = t.mock.fn();
  t.after(subscribeAuthRequired(expired));
  const request = new AbortController();
  const pending = apiFetchJson('/snapshot', { signal: request.signal });
  await setImmediate();
  request.abort();
  complete('{}');
  await assert.rejects(pending, { status: 0 });
  assert.equal(expired.mock.callCount(), 0);
  assert.equal(timers.size, 0);
});
