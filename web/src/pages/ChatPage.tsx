import { useEffect, useRef, useState } from 'react';
import { Paperclip, Trash2 } from 'lucide-react';
import { api, ApiError } from '../lib/api';
import { emptyHistory, mergeHistory, removeMessage } from '../lib/chatHistory';
import '../styles/chat.css';

const timestamp = new Intl.DateTimeFormat(undefined, { dateStyle: 'medium', timeStyle: 'short' });

export default function ChatPage({ active, onNotify }: { active: boolean; onNotify: (text: string) => void }) {
  const [history, setHistory] = useState(emptyHistory);
  const [loaded, setLoaded] = useState(false);
  const [error, setError] = useState('');
  const [older, setOlder] = useState(false);
  const [confirmId, setConfirmId] = useState<string | null>(null);
  const [deleting, setDeleting] = useState(false);
  const newest = useRef<string>();
  newest.current = history.messages[0]?.id;

  useEffect(() => {
    if (!active) return;
    const controller = new AbortController();
    let timer: number;
    async function poll() {
      try {
        const after = newest.current;
        const page = await api.chatMessages(after ? { after } : {}, controller.signal);
        if (controller.signal.aborted) return;
        setHistory((current) => mergeHistory(current, page));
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
      setHistory((current) => mergeHistory(current, page));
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
        return (
          <article className="card chat-message" key={message.id}>
            <header className="row">
              <span className={user ? 'chat-self' : ''}>{user ? 'You' : 'Assistant'}</span>
              <span className="grow text-dim fs-12">
                {message.created_at ? timestamp.format(message.created_at * 1000) : null}{message.queued && ' · Queued'}
              </span>
              {!confirming && message.status !== 'pending' && message.status !== 'streaming' && (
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
