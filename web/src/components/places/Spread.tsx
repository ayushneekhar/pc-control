// Detail spread: a two-page scrapbook (stacked on phones).
// Left: cover photo, swipeable filmstrip, uploader, per-photo cover / dish tag / caption / delete, lightbox.
// Right: torn thermal receipt of what we had, ratings, handwritten notes, links and housekeeping.
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  CalendarDays,
  Camera,
  ChevronLeft,
  ChevronRight,
  ImagePlus,
  Instagram,
  Maximize2,
  Navigation,
  Pin,
  Star,
  Tag,
  Trash2,
  X,
} from 'lucide-react';
import { AuthImage } from '../AuthImage';
import { placesApi, todayIso } from '../../lib/placesApi';
import { VERDICT_GLYPH, nextVerdict, stampDate } from '../../lib/placesBoard';
import {
  CATEGORIES,
  PEOPLE,
  type PersonId,
  type Place,
  type PlaceInput,
  type PlaceItem,
  type PlacePhoto,
  type PlaceStatus,
} from '../../types/places';
import { imageFiles, type UploadState } from './Cards';
import { InlineField, Ink, RatingBlock, errText, personName } from './ink';

// ---------------------------------------------------------------- lightbox

function Lightbox({
  photos,
  index,
  onIndex,
  onClose,
}: {
  photos: PlacePhoto[];
  index: number;
  onIndex: (i: number) => void;
  onClose: () => void;
}) {
  const photo = photos[index];
  const touchX = useRef<number | null>(null);
  const go = useCallback(
    (d: number) => {
      if (photos.length < 2) return;
      onIndex((index + d + photos.length) % photos.length);
    },
    [index, onIndex, photos.length],
  );
  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'ArrowLeft') go(-1);
      else if (e.key === 'ArrowRight') go(1);
      else return;
      e.preventDefault();
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [go]);
  if (!photo) return null;
  return (
    <div
      className="tft-lightbox"
      role="dialog"
      aria-modal="true"
      aria-label="Photo"
      onClick={onClose}
      onTouchStart={(e) => {
        touchX.current = e.touches[0]?.clientX ?? null;
      }}
      onTouchEnd={(e) => {
        const start = touchX.current;
        touchX.current = null;
        const end = e.changedTouches[0]?.clientX;
        if (start == null || end == null || Math.abs(end - start) < 40) return;
        go(end < start ? 1 : -1);
      }}
    >
      <button type="button" className="tft-lightbox-close" onClick={onClose} aria-label="Close photo">
        <X size={22} />
      </button>
      {photos.length > 1 && (
        <>
          <button type="button" className="tft-lightbox-nav is-prev" onClick={(e) => { e.stopPropagation(); go(-1); }} aria-label="Previous photo">
            <ChevronLeft size={28} />
          </button>
          <button type="button" className="tft-lightbox-nav is-next" onClick={(e) => { e.stopPropagation(); go(1); }} aria-label="Next photo">
            <ChevronRight size={28} />
          </button>
        </>
      )}
      <figure className="tft-lightbox-fig" onClick={(e) => e.stopPropagation()}>
        <AuthImage key={photo.id} src={photo.url} alt={photo.caption || ''} className="tft-lightbox-img" fallback={<div className="tft-lightbox-missing">Photo unavailable</div>} />
        <figcaption>
          {photo.caption && <Ink who={photo.uploaded_by}>{photo.caption}</Ink>}
          <span className="tft-lightbox-meta">
            {photo.item_name && <span className="tft-dish-tag">♥ {photo.item_name}</span>}
            <span>
              by {photo.uploaded_by_name}
              {photo.taken_at ? ` · ${new Date(photo.taken_at * 1000).toLocaleDateString(undefined, { day: 'numeric', month: 'short', year: 'numeric' })}` : ''}
            </span>
            {photos.length > 1 && <span>{index + 1} / {photos.length}</span>}
          </span>
        </figcaption>
      </figure>
    </div>
  );
}

// ---------------------------------------------------------------- photos page

function PhotoPage({
  place,
  upload,
  onUpload,
  onPlace,
  onNotify,
  onLightbox,
}: {
  place: Place;
  upload?: UploadState;
  onUpload: (files: File[]) => void;
  onPlace: (p: Place) => void;
  onNotify: (msg: string) => void;
  onLightbox: (photoId: number) => void;
}) {
  const photos = place.photos;
  const [selectedId, setSelectedId] = useState<number | null>(place.cover_photo_id ?? photos[0]?.id ?? null);
  const [dragging, setDragging] = useState(false);
  const [confirmDelete, setConfirmDelete] = useState(false);
  const fileRef = useRef<HTMLInputElement | null>(null);
  const selected = photos.find((p) => p.id === selectedId) || photos.find((p) => p.is_cover) || photos[0] || null;

  useEffect(() => setConfirmDelete(false), [selected?.id]);
  // New uploads: jump to the newest one so it can be captioned / tagged right away.
  const lastCount = useRef(photos.length);
  useEffect(() => {
    if (photos.length > lastCount.current) setSelectedId(photos[photos.length - 1].id);
    lastCount.current = photos.length;
  }, [photos]);

  const patchPhoto = async (ph: PlacePhoto, body: Parameters<typeof placesApi.updatePhoto>[2], optimistic?: Partial<PlacePhoto>) => {
    if (optimistic) {
      const next = photos.map((x) => (x.id === ph.id ? { ...x, ...optimistic } : body.is_cover ? { ...x, is_cover: false } : x));
      onPlace({ ...place, photos: next });
    }
    try {
      const res = await placesApi.updatePhoto(place.id, ph.id, body);
      onPlace(res.place);
    } catch (e) {
      onPlace(place);
      onNotify(errText(e, 'Could not update the photo'));
    }
  };

  const remove = async (ph: PlacePhoto) => {
    if (!confirmDelete) {
      setConfirmDelete(true);
      return;
    }
    setConfirmDelete(false);
    const idx = photos.findIndex((x) => x.id === ph.id);
    setSelectedId(photos[idx + 1]?.id ?? photos[idx - 1]?.id ?? null);
    try {
      const res = await placesApi.removePhoto(place.id, ph.id);
      onPlace(res.place);
    } catch (e) {
      onNotify(errText(e, 'Could not delete the photo'));
    }
  };

  const pick = () => fileRef.current?.click();

  return (
    <section
      className={`tft-page tft-page-photos ${dragging ? 'is-drop' : ''}`}
      aria-label="Photos"
      onDragOver={(e) => {
        if (!e.dataTransfer.types.includes('Files')) return;
        e.preventDefault();
        setDragging(true);
      }}
      onDragLeave={(e) => {
        if (!e.currentTarget.contains(e.relatedTarget as Node | null)) setDragging(false);
      }}
      onDrop={(e) => {
        e.preventDefault();
        setDragging(false);
        const files = imageFiles(e.dataTransfer.files);
        if (files.length) onUpload(files);
      }}
    >
      <input
        ref={fileRef}
        type="file"
        accept="image/*,.heic,.heif"
        multiple
        hidden
        onChange={(e) => {
          const files = imageFiles(e.target.files);
          e.target.value = '';
          if (files.length) onUpload(files);
        }}
      />

      {selected ? (
        <figure className="tft-feature">
          <button type="button" className="tft-feature-photo" onClick={() => onLightbox(selected.id)} aria-label="Open photo full screen">
            <AuthImage key={selected.id} src={selected.url} alt={selected.caption || ''} fallback={<span className="tft-polaroid-blank"><Camera size={24} /> photo unavailable</span>} />
            <span className="tft-feature-zoom" aria-hidden>
              <Maximize2 size={15} />
            </span>
          </button>
          <span className={`tft-uploader tft-uploader-${selected.uploaded_by}`} title={`Added by ${selected.uploaded_by_name}`}>
            {selected.uploaded_by_name}
          </span>
          {selected.is_cover && <span className="tft-cover-sticker">★ cover</span>}
          {selected.item_name && <span className="tft-dish-tag tft-feature-dish">♥ {selected.item_name}</span>}
          <figcaption>
            <InlineField
              key={selected.id}
              value={selected.caption}
              onCommit={(v) => void patchPhoto(selected, { caption: v || null }, { caption: v || null })}
              placeholder="write a caption…"
              ariaLabel="Photo caption"
              maxLength={300}
              className={`tft-field-hand tft-ink-${selected.uploaded_by} tft-caption-field`}
            />
          </figcaption>
        </figure>
      ) : (
        <button type="button" className="tft-feature tft-feature-empty" onClick={pick}>
          {place.cover_url && place.cover_source === 'thumbnail' && (
            <AuthImage src={place.cover_url} alt="" referrerPolicy="no-referrer" className="tft-feature-ghost" fallback={null} />
          )}
          <span className="tft-feature-empty-ink">
            <ImagePlus size={30} strokeWidth={1.5} aria-hidden />
            <b>Add photos</b>
            <small>tap to pick or drop up to 10 at a time</small>
            {place.cover_source === 'thumbnail' && <small>(your own photos replace the Reel thumbnail)</small>}
          </span>
        </button>
      )}

      {selected && (
        <div className="tft-photo-tools">
          <button
            type="button"
            className={`tft-btn tft-btn-quiet ${selected.is_cover ? 'is-on' : ''}`}
            aria-pressed={selected.is_cover}
            onClick={() => !selected.is_cover && void patchPhoto(selected, { is_cover: true }, { is_cover: true })}
            title="Use as the cover on the board"
          >
            <Star size={15} fill={selected.is_cover ? 'currentColor' : 'none'} /> {selected.is_cover ? 'Cover' : 'Make cover'}
          </button>
          <label className="tft-tag-select">
            <Tag size={14} aria-hidden />
            <select
              value={selected.item_id ?? ''}
              onChange={(e) => {
                const v = e.target.value ? Number(e.target.value) : null;
                const name = place.items.find((i) => i.id === v)?.name ?? null;
                void patchPhoto(selected, { item_id: v }, { item_id: v, item_name: name });
              }}
              aria-label="Tag a dish from the receipt"
              disabled={!place.items.length}
            >
              <option value="">{place.items.length ? 'Tag a dish…' : 'Log a dish to tag it'}</option>
              {place.items.map((it) => (
                <option key={it.id} value={it.id}>
                  {it.name}
                </option>
              ))}
            </select>
          </label>
          <span className="tft-grow" />
          <button type="button" className={`tft-btn tft-btn-quiet tft-btn-danger ${confirmDelete ? 'is-armed' : ''}`} onClick={() => void remove(selected)} onBlur={() => setConfirmDelete(false)}>
            <Trash2 size={15} /> {confirmDelete ? 'Tap again' : 'Delete'}
          </button>
        </div>
      )}

      <div className="tft-filmstrip" role="list" aria-label="All photos">
        {photos.map((ph) => (
          <button
            key={ph.id}
            type="button"
            role="listitem"
            className={`tft-film-frame ${selected?.id === ph.id ? 'is-on' : ''}`}
            onClick={() => setSelectedId(ph.id)}
            onDoubleClick={() => onLightbox(ph.id)}
            aria-label={`Photo by ${ph.uploaded_by_name}${ph.item_name ? `, ${ph.item_name}` : ''}${ph.is_cover ? ', cover' : ''}`}
          >
            <AuthImage src={ph.thumb_url} alt="" fallback={<span className="tft-film-missing" />} />
            <span className={`tft-film-dot tft-bg-${ph.uploaded_by}`} aria-hidden />
            {ph.is_cover && <span className="tft-film-star" aria-hidden>★</span>}
          </button>
        ))}
        {upload?.previews.map((src) => (
          <span key={src} className="tft-film-frame is-developing" role="listitem" aria-label="Uploading">
            <img src={src} alt="" />
          </span>
        ))}
        <button type="button" role="listitem" className="tft-film-frame tft-film-add" onClick={pick} aria-label="Add photos">
          <ImagePlus size={20} />
          <span>Add</span>
        </button>
      </div>
      {upload && (
        <div className="tft-upload-bar" role="progressbar" aria-valuemin={0} aria-valuemax={100} aria-valuenow={Math.round(upload.fraction * 100)}>
          <span style={{ width: `${Math.round(upload.fraction * 100)}%` }} />
          <em>developing {upload.previews.length} photo{upload.previews.length === 1 ? '' : 's'}… {Math.round(upload.fraction * 100)}%</em>
        </div>
      )}
    </section>
  );
}

// ---------------------------------------------------------------- receipt

function Receipt({
  place,
  me,
  onPlace,
  onRate,
  onNotify,
  onLightbox,
}: {
  place: Place;
  me: PersonId;
  onPlace: (p: Place) => void;
  onRate: (p: Place, v: number | null) => void;
  onNotify: (msg: string) => void;
  onLightbox: (photoId: number) => void;
}) {
  const [name, setName] = useState('');
  const [busy, setBusy] = useState(false);
  const photoFor = useMemo(() => {
    const m = new Map<number, PlacePhoto>();
    for (const ph of place.photos) if (ph.item_id != null && (!m.has(ph.item_id) || ph.is_cover)) m.set(ph.item_id, ph);
    return m;
  }, [place.photos]);

  const add = async () => {
    const n = name.trim();
    if (!n || busy) return;
    setBusy(true);
    try {
      const res = await placesApi.addItem(place.id, { name: n });
      onPlace(res.place);
      setName('');
    } catch (e) {
      onNotify(errText(e, 'Could not add the dish'));
    } finally {
      setBusy(false);
    }
  };

  const update = async (it: PlaceItem, body: { name?: string; verdict?: PlaceItem['verdict']; note?: string | null }) => {
    onPlace({ ...place, items: place.items.map((x) => (x.id === it.id ? { ...x, ...body } : x)) });
    try {
      const res = await placesApi.updateItem(place.id, it.id, body);
      onPlace(res.place);
    } catch (e) {
      onPlace(place);
      onNotify(errText(e, 'Could not update the dish'));
    }
  };

  const remove = async (it: PlaceItem) => {
    onPlace({ ...place, items: place.items.filter((x) => x.id !== it.id) });
    try {
      const res = await placesApi.removeItem(place.id, it.id);
      onPlace(res.place);
    } catch (e) {
      onPlace(place);
      onNotify(errText(e, 'Could not remove the dish'));
    }
  };

  const loved = place.items.filter((i) => i.verdict === 'loved').length;
  const when = place.visited_at
    ? stampDate(place.visited_at)
    : new Date(place.created_at * 1000).toLocaleDateString(undefined, { day: 'numeric', month: 'short' }).toUpperCase();

  return (
    <div className="tft-receipt-wrap">
    <div className="tft-receipt" aria-label="What we had">
      <div className="tft-receipt-head">
        <div className="tft-receipt-brand">* TABLE FOR TWO *</div>
        <div className="tft-receipt-place">{place.name.toUpperCase()}</div>
        <div>{[place.area, place.city].filter(Boolean).join(', ').toUpperCase()}</div>
        <div className="tft-receipt-meta">
          <span>{place.status === 'visited' ? 'VISITED' : 'SAVED'} {when}</span>
          <span>TBL 02 · CVR 2</span>
        </div>
        <div className="tft-receipt-rule" aria-hidden />
        <div className="tft-receipt-title">WHAT WE HAD</div>
      </div>

      {place.items.length === 0 ? (
        <p className="tft-receipt-empty">— nothing rung up yet —<br />add what you ordered below, then tap the glyph to rate it</p>
      ) : (
        <ul className="tft-receipt-items">
          {place.items.map((it) => {
            const g = it.verdict ? VERDICT_GLYPH[it.verdict] : null;
            const ph = photoFor.get(it.id);
            return (
              <li key={it.id} className={`tft-receipt-row verdict-${it.verdict || 'none'}`}>
                <button
                  type="button"
                  className="tft-verdict"
                  onClick={() => void update(it, { verdict: nextVerdict(it.verdict) })}
                  aria-label={`Verdict for ${it.name}: ${g ? g.label.toLowerCase() : 'none'}. Tap to change.`}
                  title="Tap to cycle: loved → good → meh → skip"
                >
                  <span className="tft-verdict-glyph">{g ? g.glyph : '○'}</span>
                  <span className="tft-verdict-label">{g ? g.label : 'RATE'}</span>
                </button>
                <div className="tft-receipt-line">
                  <InlineField value={it.name} onCommit={(v) => v && void update(it, { name: v })} ariaLabel={`Rename ${it.name}`} className="tft-receipt-name" maxLength={120} />
                  <span className="tft-receipt-dots" aria-hidden />
                  {ph && (
                    <button type="button" className="tft-receipt-thumb" onClick={() => onLightbox(ph.id)} aria-label={`Photo of ${it.name}`}>
                      <AuthImage src={ph.thumb_url} alt="" fallback={null} />
                    </button>
                  )}
                  <button type="button" className="tft-receipt-del" onClick={() => void remove(it)} aria-label={`Remove ${it.name}`}>
                    <X size={13} />
                  </button>
                </div>
                <div className="tft-receipt-sub">
                  <Ink who={it.added_by} className="tft-receipt-by">{it.added_by === me ? 'me' : personName(it.added_by)}</Ink>
                  <InlineField value={it.note} onCommit={(v) => void update(it, { note: v || null })} placeholder="+ note" ariaLabel={`Note for ${it.name}`} className="tft-receipt-note" maxLength={500} />
                </div>
              </li>
            );
          })}
        </ul>
      )}

      <form
        className="tft-receipt-add"
        onSubmit={(e) => {
          e.preventDefault();
          void add();
        }}
      >
        <span aria-hidden>+</span>
        <input
          className="tft-field"
          value={name}
          onChange={(e) => setName(e.target.value)}
          placeholder="ADD A DISH ⏎"
          aria-label="Add a dish or drink"
          maxLength={120}
          enterKeyHint="done"
        />
      </form>

      <div className="tft-receipt-rule" aria-hidden />
      <div className="tft-receipt-total">
        <span>ITEMS {String(place.items.length).padStart(2, '0')}</span>
        <span>♥ LOVED {String(loved).padStart(2, '0')}</span>
      </div>
      <RatingBlock place={place} me={me} onRate={onRate} />
      <div className="tft-barcode" aria-hidden />
      <div className="tft-receipt-foot">THANK YOU · COME AGAIN</div>
    </div>
    </div>
  );
}

// ---------------------------------------------------------------- spread

export function PlaceSpread({
  place,
  me,
  isAdmin,
  upload,
  onClose,
  onPlace,
  onDeleted,
  onRate,
  onPin,
  onUpload,
  onNotify,
}: {
  place: Place;
  me: PersonId;
  isAdmin: boolean;
  upload?: UploadState;
  onClose: () => void;
  onPlace: (p: Place) => void;
  onDeleted: (id: number) => void;
  onRate: (p: Place, v: number | null) => void;
  onPin: (p: Place) => void;
  onUpload: (p: Place, files: File[]) => void;
  onNotify: (msg: string) => void;
}) {
  const [saving, setSaving] = useState(false);
  const [confirmDelete, setConfirmDelete] = useState(false);
  const [lightbox, setLightbox] = useState<number | null>(null);
  const panelRef = useRef<HTMLDivElement | null>(null);

  useEffect(() => {
    const prev = document.body.style.overflow;
    document.body.style.overflow = 'hidden';
    panelRef.current?.focus();
    return () => {
      document.body.style.overflow = prev;
    };
  }, []);

  const lightboxOpen = lightbox != null;
  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if (e.key !== 'Escape') return;
      if (lightboxOpen) {
        setLightbox(null);
        return;
      }
      const el = document.activeElement as HTMLElement | null;
      if (el && (el.tagName === 'INPUT' || el.tagName === 'TEXTAREA' || el.tagName === 'SELECT')) {
        el.blur();
        return;
      }
      onClose();
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [onClose, lightboxOpen]);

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
  const lbIndex = lightbox != null ? place.photos.findIndex((p) => p.id === lightbox) : -1;

  return (
    <div className="tft-spread-backdrop" onClick={onClose}>
      <div
        ref={panelRef}
        className="tft-spread"
        role="dialog"
        aria-modal="true"
        aria-label={place.name}
        tabIndex={-1}
        onClick={(e) => e.stopPropagation()}
      >
        <header className="tft-spread-head">
          <div className="tft-spread-titles">
            <InlineField value={place.name} onCommit={(v) => v && void patch({ name: v })} ariaLabel="Place name" className="tft-spread-name" maxLength={120} />
            <div className="tft-spread-byline">
              <Ink who={place.added_by}>saved by {personName(place.added_by)}</Ink>
              <span>
                · {new Date(place.created_at * 1000).toLocaleDateString(undefined, { day: 'numeric', month: 'short', year: 'numeric' })}
              </span>
              <span className={`tft-save-dot ${saving ? 'is-busy' : ''}`}>{saving ? 'saving…' : 'saved'}</span>
            </div>
          </div>
          <button
            type="button"
            className={`tft-icon-btn tft-pin-toggle ${place.pinned ? 'is-on' : ''}`}
            aria-pressed={place.pinned}
            aria-label={place.pinned ? 'Unpin' : 'Pin to the top'}
            title={place.pinned ? 'Pinned to the top' : 'Pin to the top'}
            onClick={() => onPin(place)}
          >
            <Pin size={18} fill={place.pinned ? 'currentColor' : 'none'} />
          </button>
          <button type="button" className="tft-icon-btn" onClick={onClose} aria-label="Close">
            <X size={20} />
          </button>
        </header>

        <div className="tft-spread-pages">
          <PhotoPage
            place={place}
            upload={upload}
            onUpload={(files) => onUpload(place, files)}
            onPlace={onPlace}
            onNotify={onNotify}
            onLightbox={setLightbox}
          />
          <div className="tft-gutter" aria-hidden />
          <section className="tft-page tft-page-receipt" aria-label="Details">
            <Receipt place={place} me={me} onPlace={onPlace} onRate={(p, v) => onRate(p, v)} onNotify={onNotify} onLightbox={setLightbox} />

            <div className="tft-notes-card">
              <h3 className="tft-label">Notes</h3>
              <InlineField
                value={place.notes}
                onCommit={(v) => void patch({ notes: v || null })}
                placeholder="what to order, who told us about it, best time to go…"
                ariaLabel="Notes"
                multiline
                rows={4}
                className={`tft-field-hand tft-ink-${place.added_by} tft-notes-field`}
              />
            </div>

            <div className="tft-details">
              <div className="tft-detail-row">
                <div className="tft-seg" role="group" aria-label="Status">
                  {(['want_to_go', 'visited'] as PlaceStatus[]).map((s) => (
                    <button key={s} type="button" className={place.status === s ? 'is-on' : ''} aria-pressed={place.status === s} onClick={() => place.status !== s && void patch({ status: s })}>
                      {s === 'visited' ? 'Visited' : 'Want to go'}
                    </button>
                  ))}
                </div>
                {visited && (
                  <label className="tft-date">
                    <CalendarDays size={15} aria-hidden />
                    <input type="date" className="tft-field" value={place.visited_at || ''} max={todayIso()} onChange={(e) => void patch({ visited_at: e.target.value || null })} aria-label="Visited on" />
                  </label>
                )}
              </div>

              <div className="tft-chips" role="group" aria-label="Category">
                {CATEGORIES.map((c) => (
                  <button key={c.id} type="button" className={`tft-chip ${place.category === c.id ? 'is-on' : ''}`} aria-pressed={place.category === c.id} onClick={() => place.category !== c.id && void patch({ category: c.id })}>
                    {c.label}
                  </button>
                ))}
              </div>

              <div className="tft-draft-grid">
                <InlineField value={place.area} onCommit={(v) => void patch({ area: v || null })} placeholder="Neighbourhood" ariaLabel="Area" list="tft-area-options" maxLength={80} />
                <InlineField value={place.city} onCommit={(v) => void patch({ city: v || null })} placeholder="City" ariaLabel="City" maxLength={80} />
              </div>

              <div className="tft-luggage">
                <Navigation size={15} aria-hidden />
                <InlineField value={place.maps_url} onCommit={(v) => void patch({ maps_url: v || null })} placeholder="Google Maps link" ariaLabel="Google Maps link" type="url" />
                {place.maps_url && (
                  <a className="tft-btn tft-btn-quiet" href={place.maps_url} target="_blank" rel="noopener noreferrer">
                    Open
                  </a>
                )}
              </div>
              <div className="tft-luggage">
                <Instagram size={15} aria-hidden />
                <InlineField value={place.instagram_url} onCommit={(v) => void patch({ instagram_url: v || null })} placeholder="Instagram Reel link" ariaLabel="Instagram link" type="url" />
                {place.instagram_url && (
                  <a className="tft-btn tft-btn-quiet" href={place.instagram_url} target="_blank" rel="noopener noreferrer">
                    Watch
                  </a>
                )}
              </div>

              {isAdmin && (
                <div className="tft-detail-row">
                  <span className="tft-label">Saved by</span>
                  <div className="tft-seg" role="group" aria-label="Saved by">
                    {PEOPLE.map((p) => (
                      <button key={p.id} type="button" className={place.added_by === p.id ? 'is-on' : ''} aria-pressed={place.added_by === p.id} onClick={() => place.added_by !== p.id && void patch({ added_by: p.id })}>
                        {p.name}
                      </button>
                    ))}
                  </div>
                </div>
              )}

              <div className="tft-detail-row tft-danger-row">
                <button type="button" className={`tft-btn tft-btn-quiet tft-btn-danger ${confirmDelete ? 'is-armed' : ''}`} onClick={() => void remove()} onBlur={() => setConfirmDelete(false)}>
                  <Trash2 size={15} />
                  {confirmDelete ? 'Tap again to delete' : 'Delete place'}
                </button>
              </div>
            </div>
          </section>
        </div>
      </div>
      {lbIndex >= 0 && (
        <div onClick={(e) => e.stopPropagation()}>
          <Lightbox photos={place.photos} index={lbIndex} onIndex={(i) => setLightbox(place.photos[i]?.id ?? null)} onClose={() => setLightbox(null)} />
        </div>
      )}
    </div>
  );
}
