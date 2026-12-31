import assert from 'node:assert/strict';
import { test } from 'node:test';
import { api } from '../node_modules/.cache/web-test/lib/api.js';
import {
  emptyHistory, mergeHistory, reactionsAfterToggle, removeMessage, withReactions,
} from '../node_modules/.cache/web-test/lib/chatHistory.js';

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

test('reactions toggle, sync from deltas older than the cursor and keep local picks over polls', () => {
  assert.deepEqual(reactionsAfterToggle(undefined, '❤️'), ['❤️']);
  assert.deepEqual(reactionsAfterToggle(['❤️', '🔥'], '❤️'), ['🔥']);
  let history = mergeHistory(emptyHistory, page);
  history = mergeHistory(history, { messages: [], after_found: true, message_reactions: { u1: ['🔥'], gone: ['🙏'] }, has_more: false });
  assert.deepEqual(history.messages.find((m) => m.id === 'u1').reactions, ['🔥']);
  assert.equal(history.messages.length, 3);
  const pending = new Map([['u1', ['🔥', '😂']]]);
  history = withReactions(mergeHistory(history, { messages: [user], has_more: true }), pending);
  assert.deepEqual(history.messages.find((m) => m.id === 'u1').reactions, ['🔥', '😂']);
  assert.equal(withReactions(history, new Map()), history);
});

test('chat uses authenticated DELETE and paginated history requests', async (t) => {
  globalThis.window = { setTimeout, clearTimeout };
  globalThis.localStorage = { getItem: () => 'test-token' };
  t.after(() => { delete globalThis.window; delete globalThis.localStorage; });
  const calls = [];
  t.mock.method(globalThis, 'fetch', async (path, init) => {
    calls.push([init.method, path, init.credentials, init.headers.Authorization, init.body]);
    if (init.method === 'POST') return Response.json({ id: 'a1', reactions: ['🔥'], changed: true });
    return Response.json(init.method === 'DELETE' ? { id: 'a1', deleted: true } : page);
  });
  await api.chatMessages({ after: 'u1' });
  await api.deleteChatMessage('a1');
  const reacted = await api.reactToChatMessage('a1', '🔥', true);
  assert.deepEqual(reacted.reactions, ['🔥']);
  assert.deepEqual(calls, [
    ['GET', '/pc/api/chat/messages?limit=50&compact=1&after=u1', 'include', 'Bearer test-token', undefined],
    ['DELETE', '/pc/api/chat/messages/a1', 'include', 'Bearer test-token', undefined],
    ['POST', '/pc/api/chat/messages/a1/reaction', 'include', 'Bearer test-token', '{"emoji":"🔥","active":true}'],
  ]);
});
