import { useEffect, useRef, useState, type PointerEvent as ReactPointerEvent } from 'react';
import { Paperclip, SmilePlus, Trash2 } from 'lucide-react';
import { api, ApiError } from '../lib/api';
import {
  emptyHistory, mergeHistory, QUICK_REACTIONS, reactionsAfterToggle, removeMessage, withReactions,
} from '../lib/chatHistory';
import '../styles/chat.css';

const timestamp = new Intl.DateTimeFormat(undefined, { dateStyle: 'medium', timeStyle: 'short' });

export default function ChatPage({ active, onNotify }: { active: boolean; onNotify: (text: string) => void }) {
  const [history, setHistory] = useState(emptyHistory);
  const [loaded, setLoaded] = useState(false);
  const [error, setError] = useState('');
  const [older, setOlder] = useState(false);
  const [confirmId, setConfirmId] = useState<string | null>(null);
  const [deleting, setDeleting] = useState(false);
  const [reactingId, setReactingId] = useState<string | null>(null);
  // Reactions sent but not yet confirmed, kept over polls so the pills never flicker back.
  const pendingReactions = useRef(new Map<string, string[]>());
  const reactionOps = useRef(new Map<string, number>());
  const pressTimer = useRef<number>();
  const newest = useRef<string>();
  newest.current = history.messages[0]?.id;

  useEffect(() => {
    if (!reactingId) return;
    const away = (e: PointerEvent) => {
      if (!(e.target as Element | null)?.closest?.('.chat-reaction-bar')) setReactingId(null);
    };
    const escape = (e: KeyboardEvent) => { if (e.key === 'Escape') setReactingId(null); };
    document.addEventListener('pointerdown', away);
    document.addEventListener('keydown', escape);
    return () => {
      document.removeEventListener('pointerdown', away);
      document.removeEventListener('keydown', escape);
    };
  }, [reactingId]);

  useEffect(() => {
    if (!active) return;
    const controller = new AbortController();
    let timer: number;
    async function poll() {
      try {
        const after = newest.current;
        const page = await api.chatMessages(after ? { after } : {}, controller.signal);
        if (controller.signal.aborted) return;
        setHistory((current) => withReactions(mergeHistory(current, page), pendingReactions.current));
        setError('');
        setLoaded(true);
      } catch (err) {
        if (!controller.signal.aborted) setError(err instanceof Error ? err.message : 'Could not load chat');
      } finally {
        if (!controller.signal.aborted) timer = window.setTimeout(poll, 5000);
      }
    }
    void poll();
    return () => {
      controller.abort();
      window.clearTimeout(timer);
    };
  }, [active]);

  async function loadOlder() {
    const before = history.messages.at(-1)?.id;
    if (!before) return;
    setOlder(true);
    try {
      const page = await api.chatMessages({ before });
      setHistory((current) => withReactions(mergeHistory(current, page), pendingReactions.current));
    } catch (err) {
      onNotify(err instanceof Error ? err.message : 'Could not load older messages');
    } finally {
      setOlder(false);
    }
  }

  async function deleteMessage(id: string) {
    setDeleting(true);
    try {
      const result = await api.deleteChatMessage(id);
      if (!result.deleted || result.id !== id) throw new Error('Could not delete message');
      setHistory((current) => removeMessage(current, id));
    } catch (err) {
      if (err instanceof ApiError && err.status === 404 && err.message === 'message not found') {
        setHistory((current) => removeMessage(current, id));
      } else {
        onNotify(err instanceof Error ? err.message : 'Could not delete message');
      }
    } finally {
      setConfirmId(null);
      setDeleting(false);
    }
  }

  async function toggleReaction(id: string, emoji: string) {
    setReactingId(null);
    const message = history.messages.find((m) => m.id === id);
    if (!message) return;
    const before = pendingReactions.current.get(id) ?? message.reactions ?? [];
    const next = reactionsAfterToggle(before, emoji);
    const op = (reactionOps.current.get(id) ?? 0) + 1;
    reactionOps.current.set(id, op);
    pendingReactions.current.set(id, next);
    setHistory((current) => withReactions(current, pendingReactions.current));
    let settled: string[] | undefined;
    try {
      settled = (await api.reactToChatMessage(id, emoji, next.includes(emoji))).reactions;
    } catch (err) {
      if (reactionOps.current.get(id) === op) settled = message.reactions ?? [];
      onNotify(err instanceof Error ? err.message : 'Could not save reaction');
    }
    // Only the latest tap for a message settles it; older replies would undo a newer choice.
    if (reactionOps.current.get(id) !== op || !settled) return;
    pendingReactions.current.delete(id);
    reactionOps.current.delete(id);
    setHistory((current) => withReactions(current, new Map([[id, settled]])));
  }

  function startPress(e: ReactPointerEvent, id: string) {
    if (e.pointerType !== 'touch') return;
    window.clearTimeout(pressTimer.current);
    pressTimer.current = window.setTimeout(() => setReactingId(id), 450);
  }

  function cancelPress() {
    window.clearTimeout(pressTimer.current);
  }

  return (
    <section className="chat-history" aria-labelledby="chat-title">
      <header>
        <div className="status-line">Newest first</div>
        <h1 className="page-title" id="chat-title">Chat history</h1>
      </header>
      {error && <div role="alert" className="banner banner-warn">{error} · Retrying…</div>}
      {!loaded && !error && <div role="status" className="text-dim">Loading messages…</div>}
      {loaded && !history.messages.length && <p className="text-dim">No messages yet.</p>}
      {history.messages.map((message) => {
        if (message.role === 'system') return <div className="section-label" key={message.id}>{message.text}</div>;
        const user = message.role === 'user';
        const confirming = confirmId === message.id;
        const settled = message.status !== 'pending' && message.status !== 'streaming';
        const reactions = message.reactions ?? [];
        return (
          <article
            className={`card chat-message${reactions.length ? ' has-reactions' : ''}${user ? ' is-user' : ''}`}
            key={message.id}
            onPointerDown={settled ? (e) => startPress(e, message.id) : undefined}
            onPointerUp={cancelPress} onPointerMove={cancelPress} onPointerCancel={cancelPress}
          >
            <header className="row">
              <span className={user ? 'chat-self' : ''}>{user ? 'You' : 'Assistant'}</span>
              <span className="grow text-dim fs-12">
                {message.created_at ? timestamp.format(message.created_at * 1000) : null}{message.queued && ' · Queued'}
              </span>
              {settled && (
                <button className="btn btn-ghost chat-react-trigger" aria-label="React to message"
                  aria-expanded={reactingId === message.id}
                  onClick={() => setReactingId(reactingId === message.id ? null : message.id)}>
                  <SmilePlus size={17} />
                </button>
              )}
              {!confirming && settled && (
                <button className="btn btn-ghost chat-delete" aria-label={user ? 'Delete your message' : 'Delete assistant message'}
                  disabled={deleting} onClick={() => setConfirmId(message.id)}>
                  <Trash2 size={17} />
                </button>
              )}
            </header>
            {typeof message.reply_to === 'object' && message.reply_to?.text && <blockquote>{message.reply_to.text}</blockquote>}
            <div className="chat-body">{message.text || message.error ||
              (!message.attachments?.length && !message.job_attachments?.length && 'No text')}</div>
            {message.attachments?.map((file) => (
              <div className="chat-file" key={file.id}><Paperclip size={14} />{file.name}</div>
            ))}
            {message.job_attachments?.map((job, i) => (
              <div className="chat-file" key={i}>{job.title} · {job.company}</div>
            ))}
            {reactingId === message.id && (
              <div className="chat-reaction-bar" role="toolbar" aria-label="Reactions">
                {QUICK_REACTIONS.map((emoji) => (
                  <button key={emoji} aria-pressed={reactions.includes(emoji)} aria-label={`React ${emoji}`}
                    onClick={() => void toggleReaction(message.id, emoji)}>{emoji}</button>
                ))}
              </div>
            )}
            {reactions.length > 0 && (
              <button className="chat-reactions" aria-label={`Reactions: ${reactions.join(' ')}. Change reaction`}
                onClick={() => settled && setReactingId(message.id)}>
                {reactions.map((emoji) => <span key={emoji}>{emoji}</span>)}
              </button>
            )}
            {confirming && (
              <div className="chat-confirm" role="group" aria-label="Confirm deletion">
                <span className="grow">Delete this message and its unshared files?</span>
                <button className="btn btn-subtle btn-sm" disabled={deleting} onClick={() => setConfirmId(null)}>Cancel</button>
                <button className="btn btn-danger btn-sm" disabled={deleting} onClick={() => void deleteMessage(message.id)}>
                  {deleting ? 'Deleting…' : 'Delete'}
                </button>
              </div>
            )}
          </article>
        );
      })}
      {history.hasMore && history.messages.length > 0 && (
        <button className="btn btn-subtle" disabled={older || !active} onClick={() => void loadOlder()}>
          {older ? 'Loading…' : 'Load older messages'}
        </button>
      )}
    </section>
  );
}
