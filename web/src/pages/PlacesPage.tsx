import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  Ban,
  CalendarDays,
  Check,
  ChevronDown,
  Heart,
  Instagram,
  Link2,
  Meh,
  Navigation,
  Plus,
  Search,
  Star,
  ThumbsUp,
  Trash2,
  X,
} from 'lucide-react';
import { ApiError } from '../lib/api';
import { AuthImage } from '../components/AuthImage';
import {
  hostLabel,
  looksLikeLink,
  placeAverage,
  placesApi,
  shortVisitDate,
  todayIso,
} from '../lib/placesApi';
import { isPlacesPath, placeIdFromPath, placesUrl } from '../lib/placesRoute';
import type { WhoAmIResponse } from '../types/api';
import {
  CATEGORIES,
  PEOPLE,
  VERDICTS,
  type ItemVerdict,
  type PersonId,
  type Place,
  type PlaceCategory,
  type PlaceInput,
  type PlaceItem,
  type PlaceSort,
  type PlaceStatus,
  type ResolveUrlResponse,
} from '../types/places';
import '../styles/places.css';

type StatusTab = PlaceStatus | 'all';
type PersonFilter = PersonId | 'all';

const personName = (id: PersonId) => (id === 'amrita' ? 'Amrita' : 'Ayush');
const partnerOf = (id: PersonId): PersonId => (id === 'ayush' ? 'amrita' : 'ayush');
const ratingKey = (id: PersonId): 'rating_ayush' | 'rating_amrita' => (id === 'amrita' ? 'rating_amrita' : 'rating_ayush');
const errText = (e: unknown, fallback: string) => (e instanceof Error && e.message ? e.message : fallback);

function meFromWhoami(w: WhoAmIResponse | null): PersonId {
  const id = String(w?.user_id || w?.username || '').toLowerCase();
  return id === 'amrita' ? 'amrita' : 'ayush';
}

function withRating(p: Place, who: PersonId, value: number | null): Place {
  const next = { ...p, [ratingKey(who)]: value } as Place;
  next.rating_avg =
    next.rating_ayush != null && next.rating_amrita != null ? (next.rating_ayush + next.rating_amrita) / 2 : null;
  return next;
}

const VERDICT_RANK: Record<string, number> = { loved: 0, good: 1, none: 2, meh: 3, skip: 4 };

function topItems(items: PlaceItem[], n: number): PlaceItem[] {
  return [...items]
    .sort((a, b) => VERDICT_RANK[a.verdict || 'none'] - VERDICT_RANK[b.verdict || 'none'] || a.position - b.position)
    .slice(0, n);
}

function matchesSearch(p: Place, q: string): boolean {
  if (!q) return true;
  const hay = [p.name, p.area, p.city, p.notes, p.category_label, ...p.items.map((i) => i.name)]
    .filter(Boolean)
    .join(' ')
    .toLowerCase();
  return hay.includes(q);
}

function sortPlaces(list: Place[], sort: PlaceSort): Place[] {
  const out = [...list];
  switch (sort) {
    case 'name':
      return out.sort((a, b) => a.name.localeCompare(b.name, undefined, { sensitivity: 'base' }));
    case 'rating':
      return out.sort((a, b) => (placeAverage(b) ?? -1) - (placeAverage(a) ?? -1) || b.updated_at - a.updated_at);
    case 'visited':
      return out.sort(
        (a, b) => (b.visited_at || '').localeCompare(a.visited_at || '') || b.updated_at - a.updated_at,
      );
    default:
      return out.sort((a, b) => b.created_at - a.created_at || b.id - a.id);
  }
}

// ---------------------------------------------------------------- small pieces

function PersonBadge({ who, prefix }: { who: PersonId; prefix?: string }) {
  return (
    <span className={`person-badge person-${who}`} title={`Added by ${personName(who)}`}>
      <span className="person-badge-dot" aria-hidden />
      {prefix ? `${prefix} ${personName(who)}` : personName(who)}
    </span>
  );
}

function StarRow({
  value,
  onChange,
  size = 18,
  label,
}: {
  value: number | null;
  onChange?: (v: number | null) => void;
  size?: number;
  label: string;
}) {
  const [hover, setHover] = useState<number | null>(null);
  const shown = hover ?? value ?? 0;
  if (!onChange) {
    return (
      <span className="star-row star-row-static" aria-label={value ? `${label}: ${value} of 5` : `${label}: not rated`}>
        {[1, 2, 3, 4, 5].map((n) => (
          <Star key={n} size={size} className={n <= (value ?? 0) ? 'star on' : 'star'} fill={n <= (value ?? 0) ? 'currentColor' : 'none'} />
        ))}
      </span>
    );
  }
  return (
    <span className="star-row" role="radiogroup" aria-label={label} onMouseLeave={() => setHover(null)}>
      {[1, 2, 3, 4, 5].map((n) => (
        <button
          key={n}
          type="button"
          role="radio"
          aria-checked={value === n}
          aria-label={value === n ? `Clear ${label}` : `${n} star${n > 1 ? 's' : ''}`}
          className="star-btn"
          onMouseEnter={() => setHover(n)}
          onClick={(e) => {
            e.stopPropagation();
            setHover(null);
            onChange(value === n ? null : n);
          }}
        >
          <Star size={size} className={n <= shown ? 'star on' : 'star'} fill={n <= shown ? 'currentColor' : 'none'} />
        </button>
      ))}
    </span>
  );
}

function VerdictIcon({ verdict, size = 13 }: { verdict: ItemVerdict | null; size?: number }) {
  switch (verdict) {
    case 'loved':
      return <Heart size={size} fill="currentColor" />;
    case 'good':
      return <ThumbsUp size={size} />;
    case 'meh':
      return <Meh size={size} />;
    case 'skip':
      return <Ban size={size} />;
    default:
      return null;
  }
}

function Thumb({ place, className }: { place: Place; className: string }) {
  const src = place.thumbnail || place.thumbnail_url;
  if (!src) return null;
  return <AuthImage src={src} alt="" className={className} referrerPolicy="no-referrer" fallback={null} />;
}

/** Text input that keeps its own value while focused and commits on blur / Enter. */
function InlineField({
  value,
  onCommit,
  placeholder,
  multiline,
  className,
  type = 'text',
  ariaLabel,
  list,
}: {
  value: string | null;
  onCommit: (v: string) => void;
  placeholder?: string;
  multiline?: boolean;
  className?: string;
  type?: string;
  ariaLabel: string;
  list?: string;
}) {
  const [local, setLocal] = useState(value || '');
  const focused = useRef(false);
  useEffect(() => {
    if (!focused.current) setLocal(value || '');
  }, [value]);
  const commit = () => {
    focused.current = false;
    if (local.trim() !== (value || '').trim()) onCommit(local.trim());
  };
  const common = {
    value: local,
    placeholder,
    'aria-label': ariaLabel,
    className: `input ${className || ''}`,
    onFocus: () => {
      focused.current = true;
    },
    onBlur: commit,
  };
  if (multiline) {
    return (
      <textarea
        {...common}
        rows={3}
        onChange={(e) => setLocal(e.target.value)}
        onKeyDown={(e) => {
          if (e.key === 'Escape') (e.target as HTMLTextAreaElement).blur();
        }}
      />
    );
  }
  return (
    <input
      {...common}
      type={type}
      list={list}
      onChange={(e) => setLocal(e.target.value)}
      onKeyDown={(e) => {
        if (e.key === 'Enter') (e.target as HTMLInputElement).blur();
      }}
    />
  );
}

// ---------------------------------------------------------------- quick add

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

function QuickAdd({
  me,
  isAdmin,
  areas,
  onCreated,
  onNotify,
}: {
  me: PersonId;
  isAdmin: boolean;
  areas: string[];
  onCreated: (p: Place) => void;
  onNotify: (msg: string) => void;
}) {
  const [text, setText] = useState('');
  const [resolving, setResolving] = useState(false);
  const [draft, setDraft] = useState<Draft | null>(null);
  const [more, setMore] = useState(false);
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const resolveReq = useRef<AbortController | null>(null);
  const nameRef = useRef<HTMLInputElement | null>(null);

  useEffect(() => () => resolveReq.current?.abort(), []);

  const [draftKey, setDraftKey] = useState(0);
  const openDraft = (d: Draft) => {
    setDraft(d);
    setMore(false);
    setDraftKey((k) => k + 1);
  };
  // Focus the name field whenever a fresh draft opens without a name.
  useEffect(() => {
    if (draftKey && !nameRef.current?.value) nameRef.current?.focus();
  }, [draftKey]);

  const patchDraft = (p: Partial<Draft>) => setDraft((d) => (d ? { ...d, ...p } : d));

  const resolve = useCallback(
    async (raw: string) => {
      resolveReq.current?.abort();
      const req = new AbortController();
      resolveReq.current = req;
      setResolving(true);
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
        const url = firstUrl(raw);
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
          setResolving(false);
        }
      }
    },
    [me],
  );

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
    setResolving(false);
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

  return (
    <section className="places-quick card" aria-label="Add a place">
      <form
        className="places-quick-bar"
        onSubmit={(e) => {
          e.preventDefault();
          start(text);
        }}
      >
        <Link2 size={17} className="places-quick-icon" aria-hidden />
        <input
          className="places-quick-input"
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
          placeholder="Paste a Reel or Maps link, or type a place"
          aria-label="Paste a Reel or Maps link, or type a place name"
          enterKeyHint="go"
          autoComplete="off"
        />
        {resolving ? (
          <span className="spinner places-quick-spinner" aria-label="Looking up link" />
        ) : text.trim() && !draft ? (
          <button type="submit" className="btn btn-primary btn-sm">
            {looksLikeLink(text) ? 'Look up' : 'Add'}
          </button>
        ) : null}
        {(draft || text) && !resolving && (
          <button type="button" className="btn-icon places-quick-clear" onClick={cancel} aria-label="Clear">
            <X size={16} />
          </button>
        )}
      </form>
      {error && !draft && <div className="places-quick-error">{error}</div>}

      {draft && (
        <div className="places-draft">
          {(thumb || draft.sourceLabel) && (
            <div className="places-draft-preview">
              {thumb && <img src={thumb} alt="" className="places-draft-thumb" referrerPolicy="no-referrer" onError={() => patchDraft({ thumbnail_url: '' })} />}
              <div className="grow">
                {draft.sourceLabel && (
                  <div className="places-draft-source">
                    {draft.source === 'instagram' ? <Instagram size={13} /> : draft.source === 'google_maps' ? <Navigation size={13} /> : <Link2 size={13} />}
                    <span className="truncate">{draft.sourceLabel}</span>
                  </div>
                )}
                {draft.previewText && <p className="places-draft-caption">{draft.previewText}</p>}
                {draft.warnings.map((w) => (
                  <p key={w} className="places-draft-warning">{w}</p>
                ))}
              </div>
            </div>
          )}

          <input
            ref={nameRef}
            className="input places-draft-name"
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

          <div className="places-draft-row">
            <div className="segmented places-status-seg" role="group" aria-label="Status">
              {(['want_to_go', 'visited'] as PlaceStatus[]).map((s) => (
                <button
                  key={s}
                  type="button"
                  className={`segmented-btn ${draft.status === s ? 'active' : ''}`}
                  aria-pressed={draft.status === s}
                  onClick={() => patchDraft({ status: s })}
                >
                  {s === 'visited' ? 'Visited' : 'Want to go'}
                </button>
              ))}
            </div>
            {draft.status === 'visited' && (
              <StarRow value={draft.rating} onChange={(v) => patchDraft({ rating: v })} label="Your rating" size={20} />
            )}
          </div>

          <div className="places-cat-chips" role="group" aria-label="Category">
            {CATEGORIES.map((c) => (
              <button
                key={c.id}
                type="button"
                className={`chip chip-sm ${draft.category === c.id ? 'active' : ''}`}
                aria-pressed={draft.category === c.id}
                onClick={() => patchDraft({ category: c.id })}
              >
                {c.label}
              </button>
            ))}
          </div>

          <div className="places-draft-grid">
            <input
              className="input"
              value={draft.area}
              onChange={(e) => patchDraft({ area: e.target.value })}
              placeholder="Area (Koramangala, HSR…)"
              aria-label="Area"
              list="places-area-options"
              maxLength={80}
            />
            <input
              className="input"
              value={draft.notes}
              onChange={(e) => patchDraft({ notes: e.target.value })}
              placeholder="Note (optional)"
              aria-label="Note"
              maxLength={4000}
            />
          </div>

          {more && (
            <div className="places-draft-more">
              <input
                className="input"
                value={draft.city}
                onChange={(e) => patchDraft({ city: e.target.value })}
                placeholder="City"
                aria-label="City"
                maxLength={80}
              />
              <input
                className="input"
                value={draft.maps_url}
                onChange={(e) => patchDraft({ maps_url: e.target.value })}
                placeholder="Google Maps link"
                aria-label="Google Maps link"
                inputMode="url"
              />
              <input
                className="input"
                value={draft.instagram_url}
                onChange={(e) => patchDraft({ instagram_url: e.target.value })}
                placeholder="Instagram Reel link"
                aria-label="Instagram link"
                inputMode="url"
              />
              {isAdmin && (
                <div className="places-draft-row">
                  <span className="fs-13 text-dim">Added by</span>
                  <div className="segmented" role="group" aria-label="Added by">
                    {PEOPLE.map((p) => (
                      <button
                        key={p.id}
                        type="button"
                        className={`segmented-btn ${draft.added_by === p.id ? 'active' : ''}`}
                        aria-pressed={draft.added_by === p.id}
                        onClick={() => patchDraft({ added_by: p.id })}
                      >
                        {p.name}
                      </button>
                    ))}
                  </div>
                </div>
              )}
            </div>
          )}

          {error && <div className="places-quick-error">{error}</div>}

          <div className="places-draft-actions">
            <button type="button" className="btn btn-ghost btn-sm" onClick={() => setMore((m) => !m)} aria-expanded={more}>
              <ChevronDown size={15} style={{ transform: more ? 'rotate(180deg)' : undefined }} />
              {more ? 'Less' : 'Links & more'}
            </button>
            <span className="grow" />
            <button type="button" className="btn btn-subtle btn-sm" onClick={cancel}>
              Cancel
            </button>
            <button type="button" className="btn btn-primary btn-sm" onClick={() => void save()} disabled={saving}>
              {saving ? <span className="spinner" /> : <Plus size={16} />}
              {draft.status === 'visited' ? 'Save as visited' : 'Save'}
            </button>
          </div>
        </div>
      )}
      <datalist id="places-area-options">
        {areas.map((a) => (
          <option key={a} value={a} />
        ))}
      </datalist>
    </section>
  );
}

// ---------------------------------------------------------------- card

function PlaceCard({
  place,
  me,
  onOpen,
  onRate,
  onToggleStatus,
}: {
  place: Place;
  me: PersonId;
  onOpen: (p: Place) => void;
  onRate: (p: Place, v: number | null) => void;
  onToggleStatus: (p: Place) => void;
}) {
  const partner = partnerOf(me);
  const mine = place[ratingKey(me)];
  const theirs = place[ratingKey(partner)];
  const items = topItems(place.items, 3);
  const extra = place.items.length - items.length;
  const visited = place.status === 'visited';
  const where = [place.area, place.city && place.city !== 'Bengaluru' ? place.city : null].filter(Boolean).join(', ');

  return (
    <article className={`place-card ${visited ? 'is-visited' : ''}`}>
      {(place.thumbnail || place.thumbnail_url) && (
        <button type="button" className="place-card-media" onClick={() => onOpen(place)} aria-label={`Open ${place.name}`}>
          <Thumb place={place} className="place-card-img" />
        </button>
      )}
      <div className="place-card-body">
        <div className="place-card-head">
          <button type="button" className="place-card-title" onClick={() => onOpen(place)}>
            {place.name}
          </button>
          <PersonBadge who={place.added_by} />
        </div>
        <div className="place-card-meta">
          <span>{place.category_label}</span>
          {where && <span>{where}</span>}
          {visited && place.visited_at && <span>Visited {shortVisitDate(place.visited_at)}</span>}
        </div>

        <div className="place-card-ratings">
          <StarRow value={mine} onChange={(v) => onRate(place, v)} label="Your rating" />
          <span className="place-partner">
            {theirs != null ? (
              <>
                {personName(partner)} <Star size={12} fill="currentColor" className="star on" /> {theirs}
              </>
            ) : (
              <span className="text-faint">{personName(partner)} hasn’t rated</span>
            )}
          </span>
          {place.rating_avg != null && <span className="place-avg">{place.rating_avg.toFixed(1)} avg</span>}
        </div>

        {items.length > 0 && (
          <div className="place-card-items">
            {items.map((it) => (
              <span key={it.id} className={`item-chip verdict-${it.verdict || 'none'}`}>
                <VerdictIcon verdict={it.verdict} size={12} />
                <span className="truncate">{it.name}</span>
              </span>
            ))}
            {extra > 0 && <span className="item-chip item-chip-more">+{extra}</span>}
          </div>
        )}

        {place.notes && !items.length && <p className="place-card-notes">{place.notes}</p>}

        <div className="place-card-actions">
          {place.maps_url && (
            <a className="btn btn-subtle btn-xs" href={place.maps_url} target="_blank" rel="noopener noreferrer">
              <Navigation size={14} /> Maps
            </a>
          )}
          {place.instagram_url && (
            <a className="btn btn-subtle btn-xs" href={place.instagram_url} target="_blank" rel="noopener noreferrer">
              <Instagram size={14} /> Reel
            </a>
          )}
          <span className="grow" />
          <button
            type="button"
            className={`btn btn-xs ${visited ? 'btn-ghost' : 'btn-visit'}`}
            onClick={() => onToggleStatus(place)}
          >
            {visited ? 'Move to Want to go' : (<><Check size={14} /> Mark visited</>)}
          </button>
        </div>
      </div>
    </article>
  );
}

// ---------------------------------------------------------------- detail drawer

function ItemsLogger({
  place,
  onPlace,
  onNotify,
}: {
  place: Place;
  onPlace: (p: Place) => void;
  onNotify: (msg: string) => void;
}) {
  const [name, setName] = useState('');
  const [busy, setBusy] = useState(false);

  const add = async () => {
    const n = name.trim();
    if (!n || busy) return;
    setBusy(true);
    try {
      const res = await placesApi.addItem(place.id, { name: n });
      onPlace(res.place);
      setName('');
    } catch (e) {
      onNotify(errText(e, 'Could not add item'));
    } finally {
      setBusy(false);
    }
  };

  const setVerdict = async (it: PlaceItem, v: ItemVerdict) => {
    const next = it.verdict === v ? null : v;
    onPlace({ ...place, items: place.items.map((x) => (x.id === it.id ? { ...x, verdict: next } : x)) });
    try {
      const res = await placesApi.updateItem(place.id, it.id, { verdict: next });
      onPlace(res.place);
    } catch (e) {
      onPlace(place);
      onNotify(errText(e, 'Could not update item'));
    }
  };

  const remove = async (it: PlaceItem) => {
    onPlace({ ...place, items: place.items.filter((x) => x.id !== it.id) });
    try {
      const res = await placesApi.removeItem(place.id, it.id);
      onPlace(res.place);
    } catch (e) {
      onPlace(place);
      onNotify(errText(e, 'Could not remove item'));
    }
  };

  const rename = async (it: PlaceItem, value: string) => {
    if (!value) return;
    try {
      const res = await placesApi.updateItem(place.id, it.id, { name: value });
      onPlace(res.place);
    } catch (e) {
      onNotify(errText(e, 'Could not rename item'));
    }
  };

  const saveNote = async (it: PlaceItem, value: string) => {
    try {
      const res = await placesApi.updateItem(place.id, it.id, { note: value || null });
      onPlace(res.place);
    } catch (e) {
      onNotify(errText(e, 'Could not save note'));
    }
  };

  return (
    <div className="items-logger">
      <form
        className="items-add"
        onSubmit={(e) => {
          e.preventDefault();
          void add();
        }}
      >
        <input
          className="input"
          value={name}
          onChange={(e) => setName(e.target.value)}
          placeholder="Add a dish or drink"
          aria-label="Add a dish or drink"
          maxLength={120}
          enterKeyHint="done"
        />
        <button type="submit" className="btn btn-subtle btn-sm" disabled={!name.trim() || busy} aria-label="Add item">
          <Plus size={16} />
        </button>
      </form>
      {place.items.length === 0 ? (
        <p className="fs-13 text-faint items-empty">Nothing logged yet. Add what you ordered and tap a verdict.</p>
      ) : (
        <ul className="items-list">
          {place.items.map((it) => (
            <li key={it.id} className="items-row">
              <div className="items-row-main">
                <InlineField
                  value={it.name}
                  onCommit={(v) => void rename(it, v)}
                  ariaLabel={`Rename ${it.name}`}
                  className="items-name-input"
                />
                <button type="button" className="btn-ghost items-del" onClick={() => void remove(it)} aria-label={`Remove ${it.name}`}>
                  <X size={15} />
                </button>
              </div>
              <div className="items-row-sub">
                <div className="verdicts" role="group" aria-label={`Verdict for ${it.name}`}>
                  {VERDICTS.map((v) => (
                    <button
                      key={v.id}
                      type="button"
                      className={`verdict-btn verdict-${v.id} ${it.verdict === v.id ? 'active' : ''}`}
                      aria-pressed={it.verdict === v.id}
                      onClick={() => void setVerdict(it, v.id)}
                    >
                      <VerdictIcon verdict={v.id} size={13} />
                      {v.label}
                    </button>
                  ))}
                </div>
                <span className={`items-by person-text-${it.added_by}`}>{it.added_by_name}</span>
              </div>
              <InlineField
                value={it.note}
                onCommit={(v) => void saveNote(it, v)}
                placeholder="Note"
                ariaLabel={`Note for ${it.name}`}
                className="items-note-input"
              />
            </li>
          ))}
        </ul>
      )}
    </div>
  );
}

function PlaceDrawer({
  place,
  me,
  isAdmin,
  onClose,
  onPlace,
  onDeleted,
  onRate,
  onNotify,
}: {
  place: Place;
  me: PersonId;
  isAdmin: boolean;
  onClose: () => void;
  onPlace: (p: Place) => void;
  onDeleted: (id: number) => void;
  onRate: (p: Place, v: number | null) => void;
  onNotify: (msg: string) => void;
}) {
  const [saving, setSaving] = useState(false);
  const [confirmDelete, setConfirmDelete] = useState(false);
  const panelRef = useRef<HTMLElement | null>(null);

  useEffect(() => {
    const prev = document.body.style.overflow;
    document.body.style.overflow = 'hidden';
    panelRef.current?.focus();
    return () => {
      document.body.style.overflow = prev;
    };
  }, []);

  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if (e.key !== 'Escape') return;
      const el = document.activeElement as HTMLElement | null;
      if (el && (el.tagName === 'INPUT' || el.tagName === 'TEXTAREA')) {
        el.blur();
        return;
      }
      onClose();
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [onClose]);

  useEffect(() => setConfirmDelete(false), [place.id]);

  const patch = async (body: PlaceInput) => {
    setSaving(true);
    try {
      const res = await placesApi.update(place.id, body);
      onPlace(res.place);
    } catch (e) {
      onNotify(errText(e, 'Could not save'));
    } finally {
      setSaving(false);
    }
  };

  const remove = async () => {
    if (!confirmDelete) {
      setConfirmDelete(true);
      return;
    }
    try {
      await placesApi.remove(place.id);
      onDeleted(place.id);
      onNotify(`Deleted ${place.name}`);
    } catch (e) {
      onNotify(errText(e, 'Could not delete'));
    }
  };

  const visited = place.status === 'visited';
  const hasThumb = Boolean(place.thumbnail || place.thumbnail_url);

  return (
    <div className="places-drawer-backdrop" onClick={onClose}>
      <aside
        ref={panelRef}
        className="places-drawer"
        role="dialog"
        aria-modal="true"
        aria-label={place.name}
        tabIndex={-1}
        onClick={(e) => e.stopPropagation()}
      >
        <div className="places-drawer-head">
          <div className="status-line">
            <span className={`dot ${saving ? 'dot-warn' : 'dot-ok'}`} />
            <span>{saving ? 'Saving…' : 'Saved'}</span>
          </div>
          <button type="button" className="btn-icon" onClick={onClose} aria-label="Close">
            <X size={18} />
          </button>
        </div>

        <div className="places-drawer-scroll">
          {hasThumb && <Thumb place={place} className="places-drawer-hero" />}

          <InlineField
            value={place.name}
            onCommit={(v) => v && void patch({ name: v })}
            ariaLabel="Place name"
            className="places-drawer-name"
          />
          <div className="places-drawer-byline">
            <PersonBadge who={place.added_by} prefix="Added by" />
            <span className="fs-12 text-faint">
              {new Date(place.created_at * 1000).toLocaleDateString(undefined, { day: 'numeric', month: 'short', year: 'numeric' })}
            </span>
          </div>

          <div className="places-drawer-row">
            <div className="segmented places-status-seg" role="group" aria-label="Status">
              {(['want_to_go', 'visited'] as PlaceStatus[]).map((s) => (
                <button
                  key={s}
                  type="button"
                  className={`segmented-btn ${place.status === s ? 'active' : ''}`}
                  aria-pressed={place.status === s}
                  onClick={() => place.status !== s && void patch({ status: s })}
                >
                  {s === 'visited' ? 'Visited' : 'Want to go'}
                </button>
              ))}
            </div>
            {visited && (
              <label className="places-date">
                <CalendarDays size={15} aria-hidden />
                <input
                  type="date"
                  className="input"
                  value={place.visited_at || ''}
                  max={todayIso()}
                  onChange={(e) => void patch({ visited_at: e.target.value || null })}
                  aria-label="Visited on"
                />
              </label>
            )}
          </div>

          <h3 className="places-section-label">Ratings</h3>
          <div className="places-ratings card">
            {PEOPLE.map((p) => (
              <div key={p.id} className="places-rating-row">
                <span className={`places-rating-name person-text-${p.id}`}>{p.id === me ? `${p.name} (you)` : p.name}</span>
                <StarRow
                  value={place[ratingKey(p.id)]}
                  onChange={p.id === me ? (v) => onRate(place, v) : undefined}
                  label={`${p.name}'s rating`}
                  size={22}
                />
              </div>
            ))}
            {place.rating_avg != null && (
              <div className="places-rating-avg">
                <Star size={14} fill="currentColor" className="star on" />
                <span>{place.rating_avg.toFixed(1)}</span>
                <span className="text-faint">together</span>
              </div>
            )}
          </div>

          <h3 className="places-section-label">Items we had</h3>
          <ItemsLogger place={place} onPlace={onPlace} onNotify={onNotify} />

          <h3 className="places-section-label">Details</h3>
          <div className="places-cat-chips" role="group" aria-label="Category">
            {CATEGORIES.map((c) => (
              <button
                key={c.id}
                type="button"
                className={`chip chip-sm ${place.category === c.id ? 'active' : ''}`}
                aria-pressed={place.category === c.id}
                onClick={() => place.category !== c.id && void patch({ category: c.id })}
              >
                {c.label}
              </button>
            ))}
          </div>
          <div className="places-draft-grid">
            <InlineField
              value={place.area}
              onCommit={(v) => void patch({ area: v || null })}
              placeholder="Area"
              ariaLabel="Area"
              list="places-area-options"
            />
            <InlineField value={place.city} onCommit={(v) => void patch({ city: v || null })} placeholder="City" ariaLabel="City" />
          </div>

          <h3 className="places-section-label">Notes</h3>
          <InlineField
            value={place.notes}
            onCommit={(v) => void patch({ notes: v || null })}
            placeholder="What to order, who recommended it, best time to go…"
            ariaLabel="Notes"
            multiline
            className="places-notes"
          />

          <h3 className="places-section-label">Links</h3>
          <div className="places-links">
            <div className="places-link-row">
              <Navigation size={16} className="text-faint" aria-hidden />
              <InlineField
                value={place.maps_url}
                onCommit={(v) => void patch({ maps_url: v || null })}
                placeholder="Google Maps link"
                ariaLabel="Google Maps link"
                type="url"
              />
              {place.maps_url && (
                <a className="btn btn-subtle btn-sm" href={place.maps_url} target="_blank" rel="noopener noreferrer">
                  Open
                </a>
              )}
            </div>
            <div className="places-link-row">
              <Instagram size={16} className="text-faint" aria-hidden />
              <InlineField
                value={place.instagram_url}
                onCommit={(v) => void patch({ instagram_url: v || null })}
                placeholder="Instagram Reel link"
                ariaLabel="Instagram link"
                type="url"
              />
              {place.instagram_url && (
                <a className="btn btn-subtle btn-sm" href={place.instagram_url} target="_blank" rel="noopener noreferrer">
                  Watch
                </a>
              )}
            </div>
          </div>

          {isAdmin && (
            <div className="places-drawer-row">
              <span className="fs-13 text-dim">Added by</span>
              <div className="segmented" role="group" aria-label="Added by">
                {PEOPLE.map((p) => (
                  <button
                    key={p.id}
                    type="button"
                    className={`segmented-btn ${place.added_by === p.id ? 'active' : ''}`}
                    aria-pressed={place.added_by === p.id}
                    onClick={() => place.added_by !== p.id && void patch({ added_by: p.id })}
                  >
                    {p.name}
                  </button>
                ))}
              </div>
            </div>
          )}

          <div className="places-drawer-danger">
            <button type="button" className="btn btn-danger btn-sm" onClick={() => void remove()} onBlur={() => setConfirmDelete(false)}>
              <Trash2 size={15} />
              {confirmDelete ? 'Tap again to delete' : 'Delete place'}
            </button>
          </div>
        </div>
      </aside>
    </div>
  );
}

// ---------------------------------------------------------------- page

export default function PlacesPage({
  whoami,
  isAdmin,
  onNotify,
}: {
  whoami: WhoAmIResponse | null;
  isAdmin: boolean;
  onNotify: (msg: string) => void;
}) {
  const me = meFromWhoami(whoami);
  const [places, setPlaces] = useState<Place[]>([]);
  const [areas, setAreas] = useState<string[]>([]);
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [statusTab, setStatusTab] = useState<StatusTab>('want_to_go');
  const [person, setPerson] = useState<PersonFilter>('all');
  const [category, setCategory] = useState<PlaceCategory | 'all'>('all');
  const [area, setArea] = useState('');
  const [query, setQuery] = useState('');
  const [sort, setSort] = useState<PlaceSort>('recent');
  const [openId, setOpenId] = useState<number | null>(() => placeIdFromPath(window.location.pathname));
  const lastLoad = useRef(0);
  const loadReq = useRef<AbortController | null>(null);

  const load = useCallback(async (silent = false) => {
    loadReq.current?.abort();
    const req = new AbortController();
    loadReq.current = req;
    if (!silent) setLoading(true);
    try {
      const res = await placesApi.list(req.signal);
      if (req.signal.aborted) return;
      setPlaces(res.places);
      setAreas(res.meta.areas);
      setLoadError(null);
      lastLoad.current = Date.now();
    } catch (e) {
      if (req.signal.aborted) return;
      if (!silent) setLoadError(errText(e, 'Could not load places'));
    } finally {
      if (loadReq.current === req) {
        loadReq.current = null;
        setLoading(false);
      }
    }
  }, []);

  useEffect(() => {
    void load();
    // Pick up the partner's additions when coming back to the tab.
    const refresh = () => {
      if (document.visibilityState === 'visible' && Date.now() - lastLoad.current > 15_000) void load(true);
    };
    window.addEventListener('focus', refresh);
    document.addEventListener('visibilitychange', refresh);
    return () => {
      loadReq.current?.abort();
      window.removeEventListener('focus', refresh);
      document.removeEventListener('visibilitychange', refresh);
    };
  }, [load]);

  useEffect(() => {
    const onPop = () => {
      if (isPlacesPath(window.location.pathname)) setOpenId(placeIdFromPath(window.location.pathname));
    };
    window.addEventListener('popstate', onPop);
    return () => window.removeEventListener('popstate', onPop);
  }, []);

  const upsert = useCallback((p: Place) => {
    setPlaces((list) => {
      const i = list.findIndex((x) => x.id === p.id);
      if (i < 0) return [p, ...list];
      const next = list.slice();
      next[i] = p;
      return next;
    });
    if (p.area) setAreas((a) => (a.some((x) => x.toLowerCase() === p.area!.toLowerCase()) ? a : [...a, p.area!]));
  }, []);

  const openPlace = useCallback((p: Place | null) => {
    const id = p ? p.id : null;
    setOpenId(id);
    const { pathname } = window.location;
    const target = placesUrl(pathname, id);
    if (pathname !== target) window.history.pushState({ tab: 'places' }, '', target);
  }, []);

  const closeDrawer = useCallback(() => openPlace(null), [openPlace]);

  // Deep link to a place that isn't in the list (or the list isn't loaded yet).
  useEffect(() => {
    if (openId == null || loading || places.some((p) => p.id === openId)) return;
    let cancelled = false;
    placesApi
      .get(openId)
      .then((r) => !cancelled && upsert(r.place))
      .catch(() => {
        if (cancelled) return;
        onNotify('That place no longer exists');
        openPlace(null);
      });
    return () => {
      cancelled = true;
    };
  }, [openId, loading, places, upsert, onNotify, openPlace]);

  const rate = useCallback(
    async (p: Place, v: number | null) => {
      upsert(withRating(p, me, v));
      try {
        const res = await placesApi.rate(p.id, v);
        upsert(res.place);
      } catch (e) {
        upsert(p);
        onNotify(errText(e, 'Could not save rating'));
      }
    },
    [me, upsert, onNotify],
  );

  const toggleStatus = useCallback(
    async (p: Place) => {
      const next: PlaceStatus = p.status === 'visited' ? 'want_to_go' : 'visited';
      upsert({ ...p, status: next, visited_at: next === 'visited' ? todayIso() : null });
      try {
        const res = await placesApi.update(p.id, { status: next });
        upsert(res.place);
        onNotify(next === 'visited' ? `Marked ${p.name} as visited` : `Moved ${p.name} to Want to go`);
      } catch (e) {
        upsert(p);
        onNotify(errText(e, 'Could not update'));
      }
    },
    [upsert, onNotify],
  );

  const q = query.trim().toLowerCase();
  const areaKey = area.toLowerCase();
  const match = useCallback(
    (p: Place, skip?: 'status' | 'person' | 'category') =>
      (skip === 'status' || statusTab === 'all' || p.status === statusTab) &&
      (skip === 'person' || person === 'all' || p.added_by === person) &&
      (skip === 'category' || category === 'all' || p.category === category) &&
      (!areaKey || (p.area || '').toLowerCase() === areaKey) &&
      matchesSearch(p, q),
    [statusTab, person, category, areaKey, q],
  );

  const visible = useMemo(() => sortPlaces(places.filter((p) => match(p)), sort), [places, match, sort]);
  const counts = useMemo(() => {
    const byStatus = places.filter((p) => match(p, 'status'));
    const byPerson = places.filter((p) => match(p, 'person'));
    const byCat = places.filter((p) => match(p, 'category'));
    const cat: Record<string, number> = {};
    for (const p of byCat) cat[p.category] = (cat[p.category] || 0) + 1;
    return {
      all: byStatus.length,
      want_to_go: byStatus.filter((p) => p.status === 'want_to_go').length,
      visited: byStatus.filter((p) => p.status === 'visited').length,
      ayush: byPerson.filter((p) => p.added_by === 'ayush').length,
      amrita: byPerson.filter((p) => p.added_by === 'amrita').length,
      everyone: byPerson.length,
      cat,
    };
  }, [places, match]);
  const usedCategories = useMemo(() => {
    const used = new Set(places.map((p) => p.category));
    return CATEGORIES.filter((c) => used.has(c.id));
  }, [places]);

  const openPlaceObj = openId != null ? places.find((p) => p.id === openId) || null : null;
  const filtersActive = person !== 'all' || category !== 'all' || Boolean(area) || Boolean(q);
  const total = places.length;
  const mineCount = places.filter((p) => p.added_by === me).length;

  return (
    <div className="places-page">
      <div className="page-header">
        <div>
          <div className="status-line tabular">
            <span className={`dot ${loadError ? 'dot-bad' : loading ? 'dot-faint' : 'dot-ok'}`} />
            <span>
              {loadError
                ? 'Offline'
                : loading && !total
                  ? 'Loading…'
                  : `${total} place${total === 1 ? '' : 's'} · ${mineCount} added by you`}
            </span>
          </div>
          <h1 className="page-title">Places</h1>
        </div>
      </div>

      <QuickAdd
        me={me}
        isAdmin={isAdmin}
        areas={areas}
        onNotify={onNotify}
        onCreated={(p) => {
          upsert(p);
          if (statusTab !== 'all' && statusTab !== p.status) setStatusTab(p.status);
        }}
      />

      <div className="places-toolbar">
        <div className="segmented places-tabs" role="tablist" aria-label="Status">
          {([
            ['want_to_go', 'Want to go', counts.want_to_go],
            ['visited', 'Visited', counts.visited],
            ['all', 'All', counts.all],
          ] as [StatusTab, string, number][]).map(([id, label, n]) => (
            <button
              key={id}
              type="button"
              role="tab"
              aria-selected={statusTab === id}
              className={`segmented-btn ${statusTab === id ? 'active' : ''}`}
              onClick={() => {
                setStatusTab(id);
                if (id === 'visited' && sort === 'recent') setSort('visited');
                if (id !== 'visited' && sort === 'visited') setSort('recent');
              }}
            >
              {label}
              <span className="places-tab-count">{n}</span>
            </button>
          ))}
        </div>
        <div className="places-toolbar-right">
          <div className="input-wrap places-search">
            <Search size={15} className="input-icon" />
            <input
              className="input input-with-icon"
              value={query}
              onChange={(e) => setQuery(e.target.value)}
              placeholder="Search places, dishes, notes"
              aria-label="Search places"
              type="search"
            />
          </div>
          <select className="input places-sort" value={sort} onChange={(e) => setSort(e.target.value as PlaceSort)} aria-label="Sort">
            <option value="recent">Newest</option>
            <option value="rating">Top rated</option>
            <option value="visited">Last visited</option>
            <option value="name">A–Z</option>
          </select>
        </div>
      </div>

      <div className="chip-row places-filters" role="group" aria-label="Filters">
        <button type="button" className={`chip ${person === 'all' ? 'active' : ''}`} onClick={() => setPerson('all')}>
          Everyone
        </button>
        {PEOPLE.map((p) => (
          <button
            key={p.id}
            type="button"
            className={`chip person-chip person-chip-${p.id} ${person === p.id ? 'active' : ''}`}
            aria-pressed={person === p.id}
            onClick={() => setPerson(person === p.id ? 'all' : p.id)}
          >
            <span className="person-badge-dot" aria-hidden />
            {p.name}
            <span className="chip-count">{counts[p.id]}</span>
          </button>
        ))}
        {usedCategories.length > 1 && <span className="places-filter-sep" aria-hidden />}
        {usedCategories.length > 1 &&
          usedCategories.map((c) => (
            <button
              key={c.id}
              type="button"
              className={`chip ${category === c.id ? 'active' : ''}`}
              aria-pressed={category === c.id}
              onClick={() => setCategory(category === c.id ? 'all' : c.id)}
            >
              {c.label}
              <span className="chip-count">{counts.cat[c.id] || 0}</span>
            </button>
          ))}
        {areas.length > 0 && (
          <select
            className={`chip places-area-select ${area ? 'active' : ''}`}
            value={area}
            onChange={(e) => setArea(e.target.value)}
            aria-label="Area"
          >
            <option value="">All areas</option>
            {areas.map((a) => (
              <option key={a} value={a}>
                {a}
              </option>
            ))}
          </select>
        )}
      </div>

      {loadError && !total ? (
        <div className="banner banner-bad" role="alert">
          {loadError}
          <button type="button" className="btn btn-subtle btn-sm" onClick={() => void load()}>
            Retry
          </button>
        </div>
      ) : loading && !total ? (
        <div className="places-grid" aria-busy="true">
          {[0, 1, 2].map((i) => (
            <div key={i} className="place-card place-card-skeleton" />
          ))}
        </div>
      ) : visible.length === 0 ? (
        <div className="places-empty card card-pad">
          {total === 0 ? (
            <>
              <h2>Your list is empty</h2>
              <p className="text-dim">Paste an Instagram Reel or a Google Maps link above, or just type a name.</p>
            </>
          ) : (
            <>
              <h2>{statusTab === 'visited' ? 'Nothing visited here yet' : statusTab === 'want_to_go' ? 'Nothing on the list here' : 'No matches'}</h2>
              {filtersActive && (
                <button
                  type="button"
                  className="btn btn-subtle btn-sm"
                  onClick={() => {
                    setPerson('all');
                    setCategory('all');
                    setArea('');
                    setQuery('');
                  }}
                >
                  Clear filters
                </button>
              )}
            </>
          )}
        </div>
      ) : (
        <div className="places-grid">
          {visible.map((p) => (
            <PlaceCard key={p.id} place={p} me={me} onOpen={openPlace} onRate={rate} onToggleStatus={toggleStatus} />
          ))}
        </div>
      )}

      {openPlaceObj && (
        <PlaceDrawer
          key={openPlaceObj.id}
          place={openPlaceObj}
          me={me}
          isAdmin={isAdmin}
          onClose={closeDrawer}
          onPlace={upsert}
          onRate={rate}
          onNotify={onNotify}
          onDeleted={(id) => {
            setPlaces((list) => list.filter((x) => x.id !== id));
            openPlace(null);
          }}
        />
      )}
    </div>
  );
}
