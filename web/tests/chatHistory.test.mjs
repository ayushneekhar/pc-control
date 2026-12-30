import assert from 'node:assert/strict';
import { test } from 'node:test';
import { api } from '../node_modules/.cache/web-test/lib/api.js';
import { emptyHistory, mergeHistory, removeMessage } from '../node_modules/.cache/web-test/lib/chatHistory.js';

const user = { id: 'u1', role: 'user', created_at: 1, text: 'first' };
const assistant = { id: 'a1', role: 'assistant', created_at: 2, reply_to: user.id };
const quote = { id: 'u2', role: 'user', created_at: 3, reply_to: { id: assistant.id, text: 'quoted' } };
const page = { messages: [user, assistant, quote], has_more: true };

test('local deletion and empty delta scrub both reply shapes and reject stale pages', () => {
  let history = removeMessage(mergeHistory(emptyHistory, page), user.id);
  assert.deepEqual(history.messages.map((m) => m.id), ['u2', 'a1']);
  assert.equal(history.messages[1].reply_to, undefined);
  history = mergeHistory(history, { messages: [], after_found: true, deleted_ids: ['a1'], has_more: false });
  assert.equal(history.hasMore, true);
  history = mergeHistory(history, page);
  assert.deepEqual(history.messages.map((m) => m.id), ['u2']);
  assert.equal(history.messages[0].reply_to, undefined);
});

test('deleting a cursor refreshes the tail without dropping older pages', () => {
  let history = mergeHistory(emptyHistory, page);
  history = mergeHistory(history, { messages: [assistant], after_found: false, deleted_ids: ['u2'], has_more: true });
  assert.deepEqual(history.messages.map((m) => m.id), ['a1', 'u1']);
  history = mergeHistory(history, { messages: [], deleted_ids: ['u1', 'a1'], has_more: false });
  assert.deepEqual(history.messages, []);
});

test('chat uses authenticated DELETE and paginated history requests', async (t) => {
  globalThis.window = { setTimeout, clearTimeout };
  globalThis.localStorage = { getItem: () => 'test-token' };
  t.after(() => { delete globalThis.window; delete globalThis.localStorage; });
  const calls = [];
  t.mock.method(globalThis, 'fetch', async (path, init) => {
    calls.push([init.method, path, init.credentials, init.headers.Authorization]);
    return Response.json(init.method === 'DELETE' ? { id: 'a1', deleted: true } : page);
  });
  await api.chatMessages({ after: 'u1' });
  await api.deleteChatMessage('a1');
  assert.deepEqual(calls, [
    ['GET', '/pc/api/chat/messages?limit=50&compact=1&after=u1', 'include', 'Bearer test-token'],
    ['DELETE', '/pc/api/chat/messages/a1', 'include', 'Bearer test-token'],
  ]);
});
