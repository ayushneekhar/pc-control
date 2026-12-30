export interface ChatMessage {
  id: string;
  role: 'user' | 'assistant' | 'system';
  created_at: number;
  text?: string;
  error?: string;
  status?: string;
  queued?: boolean;
  reply_to?: string | { id: string; text: string };
  attachments?: { id: string; name: string }[];
  job_attachments?: { company: string; title: string }[];
}

export interface ChatPageData {
  messages: ChatMessage[];
  deleted_ids?: string[];
  has_more: boolean;
  after_found?: boolean;
}

export interface ChatHistory {
  messages: ChatMessage[];
  deleted: Set<string>;
  hasMore: boolean;
}

export const emptyHistory: ChatHistory = { messages: [], deleted: new Set(), hasMore: false };

// Keep tombstones for the lifetime of the tab. An older page or poll can finish after DELETE.
export function mergeHistory(current: ChatHistory, page: ChatPageData): ChatHistory {
  const deleted = new Set([...current.deleted, ...(page.deleted_ids ?? [])]);
  const byId = new Map(current.messages.map((message) => [message.id, message]));
  for (const message of page.messages) byId.set(message.id, message);
  for (const id of deleted) byId.delete(id);
  const messages = [...byId.values()].map((message) => {
    const ref = message.reply_to;
    const id = typeof ref === 'string' ? ref : ref?.id;
    return id && deleted.has(id) ? { ...message, reply_to: undefined } : message;
  });
  messages.sort((a, b) => b.created_at - a.created_at);
  // A delta's has_more describes its cursor, not the oldest page already loaded.
  const hasMore = page.after_found !== undefined && current.messages.length
    ? current.hasMore || (!page.after_found && page.has_more)
    : page.has_more;
  return { messages, deleted, hasMore };
}

export function removeMessage(current: ChatHistory, id: string): ChatHistory {
  return mergeHistory(current, { messages: [], deleted_ids: [id], has_more: current.hasMore });
}
