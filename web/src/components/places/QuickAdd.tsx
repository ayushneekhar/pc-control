// Capture: a tactile quick-add bar, plus "paste anywhere" for Google Maps / Instagram links.
import { useCallback, useEffect, useRef, useState } from 'react';
import { ChevronDown, Instagram, Link2, Navigation, Plus, X } from 'lucide-react';
import { ApiError } from '../../lib/api';
import { hostLabel, looksLikeLink, placesApi } from '../../lib/placesApi';
import {
  CATEGORIES,
  PEOPLE,
  type PersonId,
  type Place,
  type PlaceCategory,
  type PlaceInput,
  type PlaceStatus,
  type ResolveUrlResponse,
} from '../../types/places';
import { PendingStub } from './Cards';
import { HeartRating, Ink, errText, personName } from './ink';

interface Draft {
  name: string;
  status: PlaceStatus;
  category: PlaceCategory;
  area: string;
  city: string;
  notes: string;
  maps_url: string;
  instagram_url: string;
  thumbnail_url: string;
  lat: number | null;
  lng: number | null;
  added_by: PersonId;
  rating: number | null;
  source: ResolveUrlResponse['source'] | 'text';
  sourceLabel: string;
  previewText: string;
  warnings: string[];
}

function emptyDraft(me: PersonId): Draft {
  return {
    name: '',
    status: 'want_to_go',
    category: 'other',
    area: '',
    city: 'Bengaluru',
    notes: '',
    maps_url: '',
    instagram_url: '',
    thumbnail_url: '',
    lat: null,
    lng: null,
    added_by: me,
    rating: null,
    source: 'text',
    sourceLabel: '',
    previewText: '',
    warnings: [],
  };
}

function firstUrl(text: string): string {
  const m = /https?:\/\/[^\s<>"']+/i.exec(text);
  if (m) return m[0].replace(/[.,;:!?)\]]+$/, '');
  const bare = /(?:www\.)?(?:maps\.app\.goo\.gl|goo\.gl\/maps|instagram\.com|instagr\.am)\/\S+/i.exec(text);
  return bare ? `https://${bare[0]}` : '';
}

function isEditable(el: EventTarget | null): boolean {
  const t = el as HTMLElement | null;
  return Boolean(t?.closest?.('input, textarea, select, [contenteditable=""], [contenteditable="true"]'));
}

export function QuickAdd({
  me,
  isAdmin,
  areas,
  pasteAnywhere,
  onCreated,
  onNotify,
  onBusyChange,
}: {
  me: PersonId;
  isAdmin: boolean;
  areas: string[];
  /** Listen for link pastes on the whole board (off while the detail spread is open). */
  pasteAnywhere: boolean;
  onCreated: (p: Place) => void;
  onNotify: (msg: string) => void;
  /** True while a link is being read, a draft is open or an error is showing (so a collapsed header can reopen). */
  onBusyChange?: (busy: boolean) => void;
}) {
  const [text, setText] = useState('');
  const [resolving, setResolving] = useState<string | null>(null);
  const [draft, setDraft] = useState<Draft | null>(null);
  const [more, setMore] = useState(false);
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const resolveReq = useRef<AbortController | null>(null);
  const nameRef = useRef<HTMLInputElement | null>(null);
  const rootRef = useRef<HTMLElement | null>(null);
  const [draftKey, setDraftKey] = useState(0);

  useEffect(() => () => resolveReq.current?.abort(), []);

  const busy = Boolean(draft || resolving || error);
  useEffect(() => {
    onBusyChange?.(busy);
  }, [busy, onBusyChange]);

  const openDraft = (d: Draft) => {
    setDraft(d);
    setMore(false);
    setDraftKey((k) => k + 1);
  };
  useEffect(() => {
    if (draftKey && !nameRef.current?.value) nameRef.current?.focus();
  }, [draftKey]);

  const patchDraft = (p: Partial<Draft>) => setDraft((d) => (d ? { ...d, ...p } : d));

  const resolve = useCallback(
    async (raw: string) => {
      resolveReq.current?.abort();
      const req = new AbortController();
      resolveReq.current = req;
      const url = firstUrl(raw);
      setResolving(/instagram\.com|instagr\.am/i.test(url) ? 'Instagram' : /goo\.gl|google\./i.test(url) ? 'Google Maps' : hostLabel(url) || 'link');
      setDraft(null);
      setError(null);
      try {
        const res = await placesApi.resolveUrl(raw, req.signal);
        if (req.signal.aborted) return;
        const s = res.suggestion;
        const src =
          res.source === 'instagram'
            ? `Instagram${res.preview.handle ? ` · @${res.preview.handle}` : ''}`
            : res.source === 'google_maps'
              ? 'Google Maps'
              : res.preview.site_name || hostLabel(res.resolved_url);
        openDraft({
          ...emptyDraft(me),
          name: s.name || '',
          category: s.category || 'other',
          area: s.area || '',
          city: s.city || 'Bengaluru',
          notes: s.notes || '',
          maps_url: s.maps_url || '',
          instagram_url: s.instagram_url || '',
          thumbnail_url: s.thumbnail_url || '',
          lat: s.lat ?? null,
          lng: s.lng ?? null,
          source: res.source,
          sourceLabel: src,
          previewText: res.preview.description || '',
          warnings: res.warnings || [],
        });
      } catch (e) {
        if (req.signal.aborted) return;
        if (e instanceof ApiError && e.status === 400) {
          setError(e.message);
          return;
        }
        // Never block saving: keep the pasted link and let the user name it.
        const isIg = /instagram\.com|instagr\.am/i.test(url);
        openDraft({
          ...emptyDraft(me),
          maps_url: url && !isIg ? url : '',
          instagram_url: isIg ? url : '',
          source: isIg ? 'instagram' : 'google_maps',
          sourceLabel: isIg ? 'Instagram' : hostLabel(url),
          warnings: ["Couldn't look up that link. Add the name and save."],
        });
      } finally {
        if (resolveReq.current === req) {
          resolveReq.current = null;
          setResolving(null);
        }
      }
    },
    [me],
  );

  // Paste anywhere on the board: a Maps / Reel link drops a ticket stub that fills itself in.
  useEffect(() => {
    if (!pasteAnywhere) return;
    const onPaste = (e: ClipboardEvent) => {
      if (isEditable(e.target)) return;
      const pasted = e.clipboardData?.getData('text') || '';
      if (!pasted || !looksLikeLink(pasted)) return;
      e.preventDefault();
      setText(pasted.trim());
      void resolve(pasted);
      rootRef.current?.scrollIntoView({ behavior: 'smooth', block: 'nearest' });
    };
    document.addEventListener('paste', onPaste);
    return () => document.removeEventListener('paste', onPaste);
  }, [pasteAnywhere, resolve]);

  const start = (raw: string) => {
    const t = raw.trim();
    if (!t) return;
    if (looksLikeLink(t)) {
      void resolve(t);
    } else {
      setError(null);
      openDraft({ ...emptyDraft(me), name: t.slice(0, 120) });
    }
  };

  const cancel = () => {
    resolveReq.current?.abort();
    setDraft(null);
    setText('');
    setError(null);
    setResolving(null);
  };

  const save = async () => {
    if (!draft || saving) return;
    const name = draft.name.trim();
    if (!name) {
      nameRef.current?.focus();
      setError('Give the place a name first.');
      return;
    }
    setSaving(true);
    setError(null);
    const body: PlaceInput = {
      name,
      status: draft.status,
      category: draft.category,
      area: draft.area.trim() || null,
      city: draft.city.trim() || null,
      notes: draft.notes.trim() || null,
      maps_url: draft.maps_url.trim() || null,
      instagram_url: draft.instagram_url.trim() || null,
      thumbnail_url: draft.thumbnail_url || null,
      lat: draft.lat,
      lng: draft.lng,
    };
    if (isAdmin && draft.added_by !== me) body.added_by = draft.added_by;
    if (draft.status === 'visited' && draft.rating) body.rating = draft.rating;
    try {
      const res = await placesApi.create(body);
      onCreated(res.place);
      onNotify(`Saved ${res.place.name} to ${res.place.status === 'visited' ? 'Visited' : 'Want to go'}`);
      setDraft(null);
      setText('');
    } catch (e) {
      setError(errText(e, 'Could not save the place'));
    } finally {
      setSaving(false);
    }
  };

  const thumb = draft?.thumbnail_url;
  const who = draft?.added_by || me;

  return (
    <section ref={rootRef} className="tft-capture" aria-label="Add a place">
      <form
        className="tft-capture-bar"
        onSubmit={(e) => {
          e.preventDefault();
          start(text);
        }}
      >
        <Link2 size={18} className="tft-capture-icon" aria-hidden />
        <input
          className="tft-capture-input"
          value={text}
          onChange={(e) => setText(e.target.value)}
          onPaste={(e) => {
            const pasted = e.clipboardData.getData('text');
            if (pasted && looksLikeLink(pasted)) {
              e.preventDefault();
              setText(pasted.trim());
              void resolve(pasted);
            }
          }}
          placeholder="Paste a Reel or Maps link, or write a place…"
          aria-label="Paste a Reel or Maps link, or type a place name"
          enterKeyHint="go"
          autoComplete="off"
        />
        {text.trim() && !draft && !resolving && (
          <button type="submit" className="tft-btn tft-btn-ink">
            {looksLikeLink(text) ? 'Look up' : 'Add'}
          </button>
        )}
        {(draft || text || resolving) && (
          <button type="button" className="tft-icon-btn" onClick={cancel} aria-label="Clear">
            <X size={16} />
          </button>
        )}
      </form>
      {!draft && !resolving && !error && (
        <p className="tft-capture-hint">
          <Ink who={me}>tip: paste a link anywhere on the board</Ink>
        </p>
      )}
      {error && !draft && <div className="tft-error">{error}</div>}

      {resolving && (
        <div className="tft-capture-ticket">
          <PendingStub label={`from ${resolving}`} />
        </div>
      )}

      {draft && (
        <div className="tft-capture-ticket">
          <div className="tft-draft tft-ticket-wrap" data-who={who}>
            <div className="tft-ticket">
              <div className="tft-ticket-main">
                <div className="tft-ticket-kicker">
                  {draft.sourceLabel ? (
                    <>
                      {draft.source === 'instagram' ? <Instagram size={12} /> : draft.source === 'google_maps' ? <Navigation size={12} /> : <Link2 size={12} />}
                      <span className="truncate">FROM {draft.sourceLabel.toUpperCase()}</span>
                    </>
                  ) : (
                    'NEW RESERVATION'
                  )}
                </div>
                <input
                  ref={nameRef}
                  className="tft-field tft-draft-name"
                  value={draft.name}
                  onChange={(e) => patchDraft({ name: e.target.value })}
                  onKeyDown={(e) => {
                    if (e.key === 'Enter') {
                      e.preventDefault();
                      void save();
                    }
                    if (e.key === 'Escape') cancel();
                  }}
                  placeholder="Place name"
                  aria-label="Place name"
                  maxLength={120}
                />
                {draft.previewText && <p className="tft-draft-caption">{draft.previewText}</p>}
                {draft.warnings.map((w) => (
                  <p key={w} className="tft-draft-warning">
                    {w}
                  </p>
                ))}

                <div className="tft-draft-row">
                  <div className="tft-seg" role="group" aria-label="Status">
                    {(['want_to_go', 'visited'] as PlaceStatus[]).map((s) => (
                      <button
                        key={s}
                        type="button"
                        className={draft.status === s ? 'is-on' : ''}
                        aria-pressed={draft.status === s}
                        onClick={() => patchDraft({ status: s })}
                      >
                        {s === 'visited' ? 'Already went' : 'Want to go'}
                      </button>
                    ))}
                  </div>
                  {draft.status === 'visited' && (
                    <HeartRating who={me} value={draft.rating} onChange={(v) => patchDraft({ rating: v })} size={19} />
                  )}
                </div>

                <div className="tft-chips" role="group" aria-label="Category">
                  {CATEGORIES.map((c) => (
                    <button
                      key={c.id}
                      type="button"
                      className={`tft-chip ${draft.category === c.id ? 'is-on' : ''}`}
                      aria-pressed={draft.category === c.id}
                      onClick={() => patchDraft({ category: c.id })}
                    >
                      {c.label}
                    </button>
                  ))}
                </div>

                <div className="tft-draft-grid">
                  <input
                    className="tft-field"
                    value={draft.area}
                    onChange={(e) => patchDraft({ area: e.target.value })}
                    placeholder="Neighbourhood (Koramangala, HSR…)"
                    aria-label="Area"
                    list="tft-area-options"
                    maxLength={80}
                  />
                  <input
                    className={`tft-field tft-field-hand tft-ink-${who}`}
                    value={draft.notes}
                    onChange={(e) => patchDraft({ notes: e.target.value })}
                    placeholder="a note, in your handwriting"
                    aria-label="Note"
                    maxLength={4000}
                  />
                </div>

                {more && (
                  <div className="tft-draft-grid">
                    <input className="tft-field" value={draft.city} onChange={(e) => patchDraft({ city: e.target.value })} placeholder="City" aria-label="City" maxLength={80} />
                    <input className="tft-field" value={draft.maps_url} onChange={(e) => patchDraft({ maps_url: e.target.value })} placeholder="Google Maps link" aria-label="Google Maps link" inputMode="url" />
                    <input className="tft-field" value={draft.instagram_url} onChange={(e) => patchDraft({ instagram_url: e.target.value })} placeholder="Instagram Reel link" aria-label="Instagram link" inputMode="url" />
                    {isAdmin && (
                      <div className="tft-seg" role="group" aria-label="Saved by">
                        {PEOPLE.map((p) => (
                          <button
                            key={p.id}
                            type="button"
                            className={draft.added_by === p.id ? 'is-on' : ''}
                            aria-pressed={draft.added_by === p.id}
                            onClick={() => patchDraft({ added_by: p.id })}
                          >
                            {p.name}
                          </button>
                        ))}
                      </div>
                    )}
                  </div>
                )}

                {error && <div className="tft-error">{error}</div>}

                <div className="tft-draft-actions">
                  <button type="button" className="tft-btn tft-btn-quiet" onClick={() => setMore((m) => !m)} aria-expanded={more}>
                    <ChevronDown size={15} style={{ transform: more ? 'rotate(180deg)' : undefined }} />
                    {more ? 'Less' : 'Links & more'}
                  </button>
                  <span className="tft-grow" />
                  <button type="button" className="tft-btn tft-btn-quiet" onClick={cancel}>
                    Cancel
                  </button>
                  <button type="button" className="tft-btn tft-btn-ink" onClick={() => void save()} disabled={saving}>
                    {saving ? <span className="tft-spinner" /> : <Plus size={16} />}
                    {draft.status === 'visited' ? 'Save as visited' : 'Save ticket'}
                  </button>
                </div>
              </div>
              <div className="tft-ticket-stub">
                {thumb ? (
                  <img src={thumb} alt="" className="tft-draft-thumb" referrerPolicy="no-referrer" onError={() => patchDraft({ thumbnail_url: '' })} />
                ) : (
                  <span className="tft-stub-no">ADMIT<b>2</b></span>
                )}
                <Ink who={who} className="tft-saved-by">
                  saved by {personName(who)}
                </Ink>
              </div>
            </div>
          </div>
        </div>
      )}
      <datalist id="tft-area-options">
        {areas.map((a) => (
          <option key={a} value={a} />
        ))}
      </datalist>
    </section>
  );
}
