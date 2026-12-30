// "Away Together": the Trips chapter of Table for Two. Boarding-pass cards on the board; each trip opens into a
// sheet with its dates, stay, itinerary, photos, ratings, comments and a wallet of tickets & bookings.
import { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react';
import { Eye, EyeOff, ImagePlus, MoreVertical, Paperclip, Pin, Plus, Star, Trash2, Upload, X } from 'lucide-react';
import { AuthImage } from '../AuthImage';
import { BOARD_CARD, boardLayout, seededTilt } from '../../lib/placesBoard';
import { BoardCanvas, type BoardView } from './Canvas';
import { MAX_TICKET_FILE_BYTES, openTicketFile, rupees, ticketWhen, tripDates, tripsApi } from '../../lib/tripsApi';
import type { PersonId } from '../../types/places';
import {
  TICKET_TYPES,
  TRIP_STATUSES,
  type Ticket,
  type TicketInput,
  type Trip,
  type TripInput,
  type TripStatus,
} from '../../types/trips';
import { imageFiles } from './Cards';
import { TravelGlyph, TravelStamp, stampTilt } from './TravelStamp';
import { itinerary, stayTicket, ticketCode } from '../../lib/tripsText';
import { HeartRating, InlineField, Ink, WaxSeal, cssVars, errText, personName, ratingKey } from './ink';

type StatusFilter = TripStatus | 'all';

/** Passes with a cover photo are taller, so they get their own side of the canvas (Android: Lattice.Boarding / Stub). */
const tripKind = (t: Trip) => (t.photos.length > 0 ? ('pass' as const) : ('stub' as const));
const tripSize = (t: Trip) => BOARD_CARD[tripKind(t)];

function matches(t: Trip, q: string): boolean {
  if (!q) return true;
  const hay = [t.title, t.destination, t.notes, t.stay_name, ...t.tickets.map((k) => `${k.title} ${k.notes || ''}`), ...t.comments.map((c) => c.body)]
    .filter(Boolean)
    .join(' ')
    .toLowerCase();
  return hay.includes(q);
}

function sortTrips(list: Trip[]): Trip[] {
  // Pinned first, then the soonest dated trip, then undated ones newest first.
  return [...list].sort(
    (a, b) =>
      Number(b.pinned) - Number(a.pinned) ||
      Number(a.status === 'completed') - Number(b.status === 'completed') ||
      (a.start_date && b.start_date ? (a.status === 'completed' ? b.start_date.localeCompare(a.start_date) : a.start_date.localeCompare(b.start_date)) : 0) ||
      Number(!a.start_date) - Number(!b.start_date) ||
      b.created_at - a.created_at,
  );
}

// ---------------------------------------------------------------- card

function TripCard({ trip, onOpen }: { trip: Trip; onOpen: (t: Trip) => void }) {
  const dates = tripDates(trip.start_date, trip.end_date);
  return (
    <article
      className={`tft-trip-card is-${trip.status} ${trip.hidden_from_partner ? 'is-hidden' : ''}`}
      style={cssVars({ '--tilt': `${seededTilt(trip.id, 1.4)}deg` })}
    >
      <button type="button" className="tft-trip-hit" onClick={() => onOpen(trip)} aria-label={`Open ${trip.title}`} />
      <div className="tft-trip-cover">
        {trip.cover_thumb_url ? (
          <AuthImage src={trip.cover_thumb_url} alt="" loading="lazy" className="tft-trip-cover-img" fallback={<span className="tft-trip-cover-blank"><TravelStamp type="flight" tilt={stampTilt(trip.id)} /></span>} />
        ) : (
          <span className="tft-trip-cover-blank" aria-hidden>
            <TravelStamp type="flight" tilt={stampTilt(trip.id)} />
          </span>
        )}
        <span className={`tft-trip-stamp is-${trip.status}`}>{trip.status_label}</span>
        {trip.pinned && <Pin size={15} className="tft-trip-pin" fill="currentColor" aria-label="Pinned" />}
      </div>
      <div className="tft-trip-body">
        <p className="tft-trip-kicker">
          <span>BOARDING PASS</span>
          <span>No. {String(trip.id).padStart(4, '0')}</span>
        </p>
        <h3 className="tft-trip-title">{trip.title}</h3>
        {trip.destination && <p className="tft-trip-dest">{trip.destination}</p>}
        <div className="tft-trip-facts">
          {dates && <span className="tft-trip-dates">{dates}</span>}
          {trip.ticket_count > 0 && (
            <span>
              <Paperclip size={12} aria-hidden /> {trip.ticket_count} ticket{trip.ticket_count === 1 ? '' : 's'}
            </span>
          )}
          {trip.hidden_from_partner && (
            <span className="tft-trip-secret">
              <EyeOff size={12} aria-hidden /> Surprise
            </span>
          )}
        </div>
        <p className="tft-trip-by">
          <Ink who={trip.added_by}>from {personName(trip.added_by)}</Ink>
          {trip.rating_avg != null && <span className="tft-trip-score">♥ {trip.rating_avg.toFixed(1)}</span>}
        </p>
      </div>
    </article>
  );
}

// ---------------------------------------------------------------- quick add

function AddTrip({ isAdmin, onCreated, onNotify }: { isAdmin: boolean; onCreated: (t: Trip) => void; onNotify: (m: string) => void }) {
  const [title, setTitle] = useState('');
  const [start, setStart] = useState('');
  const [end, setEnd] = useState('');
  const [hidden, setHidden] = useState(false);
  const [busy, setBusy] = useState(false);
  const submit = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!title.trim() || busy) return;
    setBusy(true);
    try {
      const body: TripInput = { title: title.trim(), start_date: start || null, end_date: end || null };
      if (start) body.status = 'upcoming';
      if (isAdmin && hidden) body.hidden_from_partner = true;
      const res = await tripsApi.create(body);
      onCreated(res.trip);
      setTitle('');
      setStart('');
      setEnd('');
      setHidden(false);
    } catch (err) {
      onNotify(errText(err, 'Could not save the trip'));
    } finally {
      setBusy(false);
    }
  };
  return (
    <form className="tft-trip-add" onSubmit={submit}>
      <input
        className="tft-field tft-trip-add-title"
        value={title}
        onChange={(e) => setTitle(e.target.value)}
        placeholder="Where to next? e.g. Udaipur"
        aria-label="Trip destination"
        maxLength={160}
      />
      <label className="tft-trip-add-date">
        <span>From</span>
        <input type="date" className="tft-field" value={start} onChange={(e) => setStart(e.target.value)} aria-label="Start date" />
      </label>
      <label className="tft-trip-add-date">
        <span>To</span>
        <input type="date" className="tft-field" value={end} min={start || undefined} onChange={(e) => setEnd(e.target.value)} aria-label="End date" />
      </label>
      {isAdmin && (
        <button
          type="button"
          className={`tft-pill tft-pill-toggle ${hidden ? 'is-on' : ''}`}
          aria-pressed={hidden}
          onClick={() => setHidden((h) => !h)}
          title="Hide this trip from Amrita until you flip it"
        >
          <EyeOff size={14} /> Surprise
        </button>
      )}
      <button type="submit" className="tft-btn tft-btn-ink" disabled={!title.trim() || busy}>
        <Plus size={15} /> {busy ? 'Saving…' : 'Add trip'}
      </button>
    </form>
  );
}

// ---------------------------------------------------------------- tickets

const BLANK_TICKET: TicketInput = { type: 'train', title: '', confirmation: '', starts_at: '', price: null, notes: '' };
const TICKET_ACCEPT = 'application/pdf,image/jpeg,image/png,image/webp';

/** A parsed field wins on a new ticket; on an existing one it only fills a blank, so nothing typed is lost. */
function fill<T>(current: T | null | undefined, found: T | undefined, overwrite: boolean): T | null | undefined {
  if (found == null || found === '') return current;
  return overwrite || current == null || current === '' ? found : current;
}

function TicketForm({
  initial,
  editing,
  hasFile,
  busy,
  onSave,
  onCancel,
}: {
  initial: TicketInput;
  editing: boolean;
  hasFile: boolean;
  busy: boolean;
  onSave: (t: TicketInput, file: File | null) => void;
  onCancel: () => void;
}) {
  const [f, setF] = useState<TicketInput>(initial);
  const [file, setFile] = useState<File | null>(null);
  const [price, setPrice] = useState(initial.price != null ? String(initial.price) : '');
  const [reading, setReading] = useState(false);
  const [hint, setHint] = useState<string | null>(null);
  const readSeq = useRef(0);
  const set = (patch: TicketInput) => setF((x) => ({ ...x, ...patch }));
  const [day, time] = (f.starts_at || '').split('T');
  const setWhen = (d: string, t: string) => set({ starts_at: d ? (t ? `${d}T${t}` : d) : '' });

  // Picking a file stages it for the save and has the server read it to fill in the form.
  const pick = async (picked: File | null) => {
    const seq = ++readSeq.current;
    setFile(picked);
    setHint(null);
    if (!picked) {
      setReading(false);
      return;
    }
    if (picked.size > MAX_TICKET_FILE_BYTES) {
      setFile(null);
      setHint('Attachments can be at most 15 MB.');
      return;
    }
    setReading(true);
    try {
      const { fields: got, matched } = await tripsApi.parseTicket(picked);
      if (seq !== readSeq.current) return;
      const overwrite = !editing;
      setF((x) => ({
        ...x,
        type: got.type && overwrite ? got.type : x.type,
        title: fill(x.title, got.title, overwrite) ?? '',
        confirmation: fill(x.confirmation, got.confirmation, overwrite),
        starts_at: fill(x.starts_at, got.starts_at, overwrite),
        notes: fill(x.notes, got.notes, overwrite),
      }));
      if (got.price != null) setPrice((p) => (overwrite || !p.trim() ? String(got.price) : p));
      setHint(matched ? 'Filled in from the ticket. Check it, then save.' : 'Couldn’t pick out the details. Fill them in; the file is attached when you save.');
    } catch (e) {
      if (seq !== readSeq.current) return;
      setHint(`${errText(e, 'Couldn’t read it')}. The file is still attached when you save.`);
    } finally {
      if (seq === readSeq.current) setReading(false);
    }
  };

  const submit = (e: React.FormEvent) => {
    e.preventDefault();
    if (!f.title?.trim() || reading) return;
    const n = price.trim() ? Number(price.replace(/[₹,\s]/g, '')) : null;
    onSave(
      {
        type: f.type,
        title: f.title.trim(),
        confirmation: f.confirmation?.trim() || null,
        starts_at: f.starts_at || null,
        price: n != null && Number.isFinite(n) ? n : null,
        notes: f.notes?.trim() || null,
      },
      file,
    );
  };
  return (
    <form className="tft-ticket-form" onSubmit={submit}>
      <div className={`tft-ticket-upload ${file ? 'has-file' : ''}`}>
        {file ? (
          <div className="tft-ticket-upload-file">
            <Paperclip size={15} aria-hidden />
            <span className="tft-ticket-upload-name">{file.name}</span>
            <label className="tft-btn tft-btn-quiet">
              Change
              <input type="file" accept={TICKET_ACCEPT} disabled={busy || reading} onChange={(e) => { const p = e.target.files?.[0] || null; e.target.value = ''; if (p) void pick(p); }} />
            </label>
            <button type="button" className="tft-icon-btn" onClick={() => void pick(null)} disabled={busy} aria-label="Remove the file">
              <X size={15} />
            </button>
          </div>
        ) : (
          <label className="tft-btn tft-btn-ink tft-ticket-upload-btn">
            <Upload size={15} aria-hidden /> Upload ticket (PDF / image) to auto-fill
            <input type="file" accept={TICKET_ACCEPT} disabled={busy} onChange={(e) => { const p = e.target.files?.[0] || null; e.target.value = ''; if (p) void pick(p); }} />
          </label>
        )}
        <p className="tft-ticket-upload-hint" aria-live="polite">
          {reading
            ? 'Reading the ticket…'
            : hint || (hasFile ? 'Picking a file replaces the attachment when you save.' : 'We’ll read the PNR, date and price, and attach the file when you save.')}
        </p>
      </div>
      <div className="tft-ticket-types" role="radiogroup" aria-label="Type">
        {TICKET_TYPES.map((t) => (
          <button key={t.id} type="button" role="radio" aria-checked={f.type === t.id} className={`tft-pill tft-kind-pill is-${t.id} ${f.type === t.id ? 'is-on' : ''}`} onClick={() => set({ type: t.id })}>
            <TravelGlyph type={t.id} size={18} /> {t.label}
          </button>
        ))}
      </div>
      <input className="tft-field" value={f.title || ''} onChange={(e) => set({ title: e.target.value })} placeholder="Title, e.g. 12965 Udaipur Express" aria-label="Ticket title" maxLength={160} required />
      <div className="tft-ticket-form-row">
        <input className="tft-field" value={f.confirmation || ''} onChange={(e) => set({ confirmation: e.target.value })} placeholder="PNR / confirmation" aria-label="PNR or confirmation code" maxLength={80} />
        <input className="tft-field" type="date" value={day || ''} onChange={(e) => setWhen(e.target.value, time || '')} aria-label="Date" />
        <input className="tft-field" type="time" value={time || ''} disabled={!day} onChange={(e) => setWhen(day || '', e.target.value)} aria-label="Time" />
        <input className="tft-field" inputMode="decimal" value={price} onChange={(e) => setPrice(e.target.value)} placeholder="₹ price" aria-label="Price" />
      </div>
      <textarea className="tft-field tft-ticket-notes-field" rows={3} value={f.notes || ''} onChange={(e) => set({ notes: e.target.value })} placeholder="Seats, coach, check-in time…" aria-label="Ticket notes" />
      <div className="tft-ticket-form-actions">
        <button type="button" className="tft-btn tft-btn-quiet" onClick={onCancel} disabled={busy}>
          Cancel
        </button>
        <button type="submit" className="tft-btn tft-btn-ink" disabled={busy || reading || !f.title?.trim()}>
          {busy ? 'Saving…' : reading ? 'Reading the ticket…' : file ? 'Save ticket & file' : 'Save ticket'}
        </button>
      </div>
    </form>
  );
}

/** Ticket notes in soft sans: two lines until opened. "More" appears only when they actually run over. */
function StubNotes({ text }: { text: string }) {
  const [open, setOpen] = useState(false);
  const [clipped, setClipped] = useState(false);
  const ref = useRef<HTMLParagraphElement | null>(null);
  useLayoutEffect(() => {
    const el = ref.current;
    if (!el || open) return;
    const measure = () => setClipped(el.scrollHeight > el.clientHeight + 1);
    measure();
    const ro = new ResizeObserver(measure);
    ro.observe(el);
    return () => ro.disconnect();
  }, [text, open]);
  return (
    <div className="tft-stub-notes-wrap">
      <p ref={ref} className={`tft-stub-notes ${open ? 'is-open' : ''}`}>
        {text}
      </p>
      {(clipped || open) && (
        <button type="button" className="tft-stub-more" onClick={() => setOpen(!open)} aria-expanded={open}>
          {open ? 'Less' : 'More'}
        </button>
      )}
    </div>
  );
}

/**
 * One ticket, laid out like a boarding-pass stub: a stamp for its kind with the date and price, the full title, two
 * lines of notes, and below a perforation the PNR with the file (or the stay's booking) one tap away. Attaching lives
 * in the ⋮ menu, so a ticket without a file stays clean (Android: TicketStub).
 */
function TicketRow({
  ticket,
  busy,
  booking,
  onEdit,
  onAttach,
  onDetach,
  onDelete,
  onOpenFile,
}: {
  ticket: Ticket;
  busy: boolean;
  /** The trip's booking link, when this is the stay ticket that holds it. */
  booking?: string | null;
  onEdit: () => void;
  onAttach: (f: File) => void;
  onDetach: () => void;
  onDelete: () => void;
  onOpenFile: () => void;
}) {
  const [menu, setMenu] = useState(false);
  const [confirming, setConfirming] = useState(false);
  const fileRef = useRef<HTMLInputElement | null>(null);
  const menuRef = useRef<HTMLDivElement | null>(null);
  const when = ticketWhen(ticket.starts_at);
  const price = rupees(ticket.price);
  const code = ticketCode(ticket);
  useEffect(() => {
    if (!menu) return;
    const away = (e: MouseEvent) => {
      if (!menuRef.current?.contains(e.target as Node)) {
        setMenu(false);
        setConfirming(false);
      }
    };
    document.addEventListener('mousedown', away);
    return () => document.removeEventListener('mousedown', away);
  }, [menu]);
  const close = () => {
    setMenu(false);
    setConfirming(false);
  };
  return (
    <li
      className={`tft-stub is-${ticket.type}`}
      onClick={(e) => {
        if (!busy && !(e.target as HTMLElement).closest('button, a, input, .tft-sheet-menu')) onEdit();
      }}
    >
      <div className="tft-stub-head">
        <TravelStamp type={ticket.type} tilt={stampTilt(ticket.id)} />
        <div className="tft-stub-kind">
          <span className="tft-stub-type">{ticket.type_label}</span>
          {when && <span className="tft-stub-when">{when}</span>}
        </div>
        {price && <span className="tft-stub-price">{price}</span>}
        <div className="tft-menu-wrap" ref={menuRef}>
          <button type="button" className="tft-icon-btn tft-stub-dots" onClick={() => setMenu(!menu)} disabled={busy} aria-haspopup="menu" aria-expanded={menu} aria-label={`More for ${ticket.title}`}>
            <MoreVertical size={17} />
          </button>
          {menu && (
            <div className="tft-sheet-menu" role="menu">
              <button type="button" role="menuitem" onClick={() => { close(); onEdit(); }}>
                Edit
              </button>
              <button type="button" role="menuitem" disabled={busy} onClick={() => { close(); fileRef.current?.click(); }}>
                <Paperclip size={15} aria-hidden /> {ticket.file ? 'Replace attachment' : 'Attach a PDF or image'}
              </button>
              {ticket.file && (
                <button type="button" role="menuitem" disabled={busy} onClick={() => { close(); onDetach(); }}>
                  <X size={15} aria-hidden /> Remove attachment
                </button>
              )}
              <button type="button" role="menuitem" className="is-danger" disabled={busy} onClick={() => (confirming ? (close(), onDelete()) : setConfirming(true))}>
                <Trash2 size={15} aria-hidden /> {confirming ? 'Tap again to delete' : 'Delete ticket'}
              </button>
            </div>
          )}
        </div>
      </div>
      <button type="button" className="tft-stub-title" onClick={onEdit} disabled={busy} aria-label={`Edit ${ticket.title}`}>
        {ticket.title}
      </button>
      {ticket.notes && <StubNotes text={ticket.notes} />}
      {(code || ticket.file || booking) && (
        <div className="tft-stub-foot">
          <span className="tft-stub-code">{code}</span>
          {booking && (
            <a className="tft-pill" href={booking} target="_blank" rel="noopener noreferrer">
              Booking ↗
            </a>
          )}
          {ticket.file && (
            <button type="button" className="tft-pill tft-pill-ink" onClick={onOpenFile} title={ticket.file.name}>
              {ticket.file.mime === 'application/pdf' ? 'PDF' : 'Image'} ↗
            </button>
          )}
        </div>
      )}
      <input
        ref={fileRef}
        type="file"
        hidden
        accept="application/pdf,image/jpeg,image/png,image/webp"
        onChange={(e) => {
          const picked = e.target.files?.[0];
          e.target.value = '';
          if (picked) onAttach(picked);
        }}
      />
    </li>
  );
}

/** The day-by-day plan on a warm inset page: soft ink, generous leading, days in bold. Click it to edit. */
function Itinerary({ value, busy, onCommit }: { value: string | null; busy: boolean; onCommit: (v: string) => void }) {
  const [editing, setEditing] = useState(false);
  const [draft, setDraft] = useState(value || '');
  const blocks = useMemo(() => itinerary(value), [value]);
  useEffect(() => {
    if (!editing) setDraft(value || '');
  }, [value, editing]);
  const done = () => {
    setEditing(false);
    if (draft.trim() !== (value || '').trim()) onCommit(draft.trim());
  };
  if (editing || blocks.length === 0) {
    return (
      <textarea
        className="tft-field tft-trip-notes"
        value={draft}
        rows={Math.max(6, Math.min(18, draft.split('\n').length + 1))}
        autoFocus={editing}
        disabled={busy}
        placeholder={'Thu Feb 25: Reach Udupi, Krishna temple\nFri Feb 26: St Mary’s Island…'}
        aria-label="Itinerary and notes"
        onFocus={() => setEditing(true)}
        onChange={(e) => setDraft(e.target.value)}
        onBlur={done}
        onKeyDown={(e) => {
          if (e.key === 'Escape') (e.target as HTMLTextAreaElement).blur();
        }}
      />
    );
  }
  return (
    <button type="button" className="tft-itinerary" onClick={() => setEditing(true)} disabled={busy} aria-label="Edit the itinerary">
      {blocks.map((lines, i) => (
        <p key={i}>
          {lines.map((l, j) => (
            <span key={j} className="tft-itinerary-line">
              {l.day && <strong>{l.day}</strong>}
              {l.day && l.text ? ' ' : ''}
              {l.text}
            </span>
          ))}
        </p>
      ))}
    </button>
  );
}

// ---------------------------------------------------------------- sheet

function TripSheet({
  trip,
  me,
  isAdmin,
  onTrip,
  onClose,
  onDeleted,
  onNotify,
}: {
  trip: Trip;
  me: PersonId;
  isAdmin: boolean;
  onTrip: (t: Trip) => void;
  onClose: () => void;
  onDeleted: (id: number) => void;
  onNotify: (m: string) => void;
}) {
  const [busy, setBusy] = useState(false);
  // `key` stays put when a new ticket gets its id, so a failed upload can be retried without picking the file again.
  const [ticketForm, setTicketForm] = useState<{ id: number | null; initial: TicketInput; key: string } | null>(null);
  const [comment, setComment] = useState('');
  const [confirmDelete, setConfirmDelete] = useState(false);
  const [progress, setProgress] = useState<string | null>(null);
  const [lightbox, setLightbox] = useState<string | null>(null);
  const [menuOpen, setMenuOpen] = useState(false);
  const photoRef = useRef<HTMLInputElement | null>(null);
  const menuRef = useRef<HTMLDivElement | null>(null);

  useEffect(() => {
    const prev = document.body.style.overflow;
    document.body.style.overflow = 'hidden';
    return () => {
      document.body.style.overflow = prev;
    };
  }, []);
  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if (e.key !== 'Escape') return;
      if (lightbox) setLightbox(null);
      else if (menuOpen) setMenuOpen(false);
      else onClose();
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [onClose, lightbox, menuOpen]);
  useEffect(() => {
    if (!menuOpen) return;
    const away = (e: PointerEvent) => {
      if (!menuRef.current?.contains(e.target as Node)) setMenuOpen(false);
    };
    document.addEventListener('pointerdown', away);
    return () => document.removeEventListener('pointerdown', away);
  }, [menuOpen]);

  const run = async (work: () => Promise<Trip | null | undefined>, fail: string) => {
    setBusy(true);
    try {
      const next = await work();
      if (next) onTrip(next);
      return true;
    } catch (e) {
      onNotify(errText(e, fail));
      return false;
    } finally {
      setBusy(false);
      setProgress(null);
    }
  };
  const patch = (body: TripInput) => run(async () => (await tripsApi.update(trip.id, body)).trip, 'Could not save');

  const saveTicket = async (body: TicketInput, file: File | null) => {
    if (file && file.size > MAX_TICKET_FILE_BYTES) {
      onNotify('Attachments can be at most 15 MB');
      return;
    }
    const id = ticketForm?.id ?? null;
    const ok = await run(async () => {
      const res = id == null ? await tripsApi.addTicket(trip.id, body) : await tripsApi.updateTicket(trip.id, id, body);
      onTrip(res.trip);
      const ticketId = res.ticket?.id;
      // The ticket exists now: a retry after a failed upload must edit it, not add a second one.
      if (id == null && ticketId != null) setTicketForm((tf) => (tf ? { ...tf, id: ticketId } : tf));
      if (file && ticketId != null) {
        setProgress('Uploading…');
        return (await tripsApi.attach(trip.id, ticketId, file, (f) => setProgress(`Uploading · ${Math.round(f * 100)}%`))).trip;
      }
      return res.trip;
    }, 'Could not save the ticket');
    if (ok) setTicketForm(null);
  };

  const attach = (t: Ticket, file: File) => {
    if (file.size > MAX_TICKET_FILE_BYTES) {
      onNotify('Attachments can be at most 15 MB');
      return;
    }
    setProgress('Uploading…');
    void run(async () => (await tripsApi.attach(trip.id, t.id, file, (f) => setProgress(`Uploading · ${Math.round(f * 100)}%`))).trip, 'Could not attach that file');
  };

  const uploadPhotos = (files: File[]) => {
    if (!files.length) return;
    setProgress('Uploading photos…');
    void run(async () => {
      let latest: Trip | null = null;
      for (let i = 0; i < files.length; i += 10) {
        latest = (await tripsApi.uploadPhotos(trip.id, files.slice(i, i + 10), (f) => setProgress(`Uploading photos · ${Math.round(f * 100)}%`))).trip;
      }
      return latest;
    }, 'Could not upload the photos');
  };

  const remove = async () => {
    if (!confirmDelete) {
      setConfirmDelete(true);
      return;
    }
    const ok = await run(async () => {
      await tripsApi.remove(trip.id);
      return null;
    }, 'Could not delete');
    if (ok) {
      onDeleted(trip.id);
      onNotify(`Deleted ${trip.title}`);
    }
  };

  const sendComment = async (e: React.FormEvent) => {
    e.preventDefault();
    const body = comment.trim();
    if (!body) return;
    if (await run(async () => (await tripsApi.comment(trip.id, body)).trip, 'Could not post that')) setComment('');
  };

  const avg = trip.rating_avg;
  const booked = useMemo(() => stayTicket(trip), [trip]);
  return (
    <div className="tft-spread-backdrop" onClick={onClose}>
      <div className="tft-spread tft-trip-sheet" role="dialog" aria-modal="true" aria-label={trip.title} tabIndex={-1} onClick={(e) => e.stopPropagation()}>
        <header className="tft-spread-head">
          <div className="tft-spread-titles">
            <InlineField value={trip.title} onCommit={(v) => v && void patch({ title: v })} ariaLabel="Trip title" className="tft-spread-name" maxLength={160} />
            <div className="tft-spread-byline">
              <Ink who={trip.added_by}>planned by {personName(trip.added_by)}</Ink>
              {isAdmin && trip.hidden_from_partner && (
                <span className="tft-trip-hidden-chip" title="Amrita can’t see this trip. Show it from the ⋮ menu.">
                  <EyeOff size={11} aria-hidden /> Hidden
                </span>
              )}
              <span className={`tft-save-dot ${busy ? 'is-busy' : ''}`}>{progress || (busy ? 'saving…' : 'saved')}</span>
            </div>
          </div>
          <button
            type="button"
            className={`tft-icon-btn tft-pin-toggle ${trip.pinned ? 'is-on' : ''}`}
            aria-pressed={trip.pinned}
            aria-label={trip.pinned ? 'Unpin' : 'Pin to the top'}
            onClick={() => void patch({ pinned: !trip.pinned })}
          >
            <Pin size={18} fill={trip.pinned ? 'currentColor' : 'none'} />
          </button>
          {isAdmin && (
            <div className="tft-menu-wrap" ref={menuRef}>
              <button
                type="button"
                className="tft-icon-btn"
                aria-label="More for this trip"
                aria-haspopup="menu"
                aria-expanded={menuOpen}
                onClick={() => setMenuOpen((o) => !o)}
              >
                <MoreVertical size={18} />
              </button>
              {menuOpen && (
                <div className="tft-sheet-menu" role="menu">
                  <button
                    type="button"
                    role="menuitem"
                    disabled={busy}
                    onClick={() => {
                      setMenuOpen(false);
                      void patch({ hidden_from_partner: !trip.hidden_from_partner });
                    }}
                  >
                    {trip.hidden_from_partner ? <Eye size={15} aria-hidden /> : <EyeOff size={15} aria-hidden />}
                    {trip.hidden_from_partner ? 'Show to Amrita' : 'Hide from Amrita (Surprise)'}
                  </button>
                  {trip.board_x != null && (
                    <button
                      type="button"
                      role="menuitem"
                      disabled={busy}
                      onClick={() => {
                        setMenuOpen(false);
                        void run(async () => (await tripsApi.moveOnBoard(trip.id, null, null)).trip, 'Could not reset its spot');
                      }}
                    >
                      Reset board position
                    </button>
                  )}
                </div>
              )}
            </div>
          )}
          <button type="button" className="tft-icon-btn" onClick={onClose} aria-label="Close">
            <X size={20} />
          </button>
        </header>

        <div className="tft-trip-sheet-body">
          <section className="tft-trip-section" aria-label="Details">
            <div className="tft-seg" role="group" aria-label="Status">
              {TRIP_STATUSES.map((s) => (
                <button key={s.id} type="button" className={trip.status === s.id ? 'is-on' : ''} aria-pressed={trip.status === s.id} disabled={busy} onClick={() => trip.status !== s.id && void patch({ status: s.id })}>
                  {s.label}
                </button>
              ))}
            </div>
            <div className="tft-trip-grid">
              <label>
                <span className="tft-label">Destination</span>
                <InlineField value={trip.destination} onCommit={(v) => void patch({ destination: v || null })} ariaLabel="Destination" placeholder="City, region" maxLength={120} />
              </label>
              <label>
                <span className="tft-label">From</span>
                <input type="date" className="tft-field" value={trip.start_date || ''} disabled={busy} onChange={(e) => void patch({ start_date: e.target.value || null })} aria-label="Start date" />
              </label>
              <label>
                <span className="tft-label">To</span>
                <input type="date" className="tft-field" value={trip.end_date || ''} min={trip.start_date || undefined} disabled={busy} onChange={(e) => void patch({ end_date: e.target.value || null })} aria-label="End date" />
              </label>
            </div>
          </section>

          {booked ? (
            <details className="tft-trip-section tft-trip-stay-fold">
              <summary>
                <TravelGlyph type="stay" size={18} />
                <span>Stay details are on the booking below</span>
              </summary>
              <div className="tft-trip-grid">
                <InlineField value={trip.stay_name} onCommit={(v) => void patch({ stay_name: v || null })} ariaLabel="Stay name" placeholder="Hotel / homestay" maxLength={160} />
                <InlineField value={trip.stay_confirmation} onCommit={(v) => void patch({ stay_confirmation: v || null })} ariaLabel="Stay confirmation code" placeholder="Confirmation code" maxLength={80} />
                <InlineField value={trip.stay_url} onCommit={(v) => void patch({ stay_url: v || null })} ariaLabel="Stay link" placeholder="Booking link" type="url" />
              </div>
            </details>
          ) : (
          <section className="tft-trip-section" aria-label="Stay">
            <h3 className="tft-label">Stay</h3>
            <div className="tft-trip-grid">
              <InlineField value={trip.stay_name} onCommit={(v) => void patch({ stay_name: v || null })} ariaLabel="Stay name" placeholder="Hotel / homestay" maxLength={160} />
              <InlineField value={trip.stay_confirmation} onCommit={(v) => void patch({ stay_confirmation: v || null })} ariaLabel="Stay confirmation code" placeholder="Confirmation code" maxLength={80} />
              <InlineField value={trip.stay_url} onCommit={(v) => void patch({ stay_url: v || null })} ariaLabel="Stay link" placeholder="Booking link" type="url" />
            </div>
            {trip.stay_url && (
              <a className="tft-btn tft-btn-quiet tft-trip-stay-link" href={trip.stay_url} target="_blank" rel="noopener noreferrer">
                Open booking ↗
              </a>
            )}
          </section>
          )}

          <section className="tft-trip-section tft-wallet" aria-label="Tickets and bookings">
            <div className="tft-trip-section-head">
              <h3 className="tft-label">Tickets &amp; bookings</h3>
              {trip.tickets_total > 0 && <span className="tft-wallet-total">{rupees(trip.tickets_total)} in all</span>}
              <span className="tft-grow" />
              {!ticketForm && (
                <button type="button" className="tft-btn tft-btn-quiet" onClick={() => setTicketForm({ id: null, initial: BLANK_TICKET, key: `new-${Date.now()}` })} disabled={busy}>
                  <Plus size={14} /> Add ticket
                </button>
              )}
            </div>
            {ticketForm && (
              <TicketForm
                key={ticketForm.key}
                initial={ticketForm.initial}
                editing={ticketForm.id != null}
                hasFile={ticketForm.id != null && Boolean(trip.tickets.find((t) => t.id === ticketForm.id)?.file)}
                busy={busy}
                onSave={(t, f) => void saveTicket(t, f)}
                onCancel={() => setTicketForm(null)}
              />
            )}
            {trip.tickets.length > 0 ? (
              <ul className="tft-wallet-list">
                {trip.tickets.map((t) => (
                  <TicketRow
                    key={t.id}
                    ticket={t}
                    busy={busy}
                    booking={booked?.id === t.id ? trip.stay_url : null}
                    onEdit={() =>
                      setTicketForm({
                        id: t.id,
                        key: `ticket-${t.id}`,
                        initial: { type: t.type, title: t.title, confirmation: t.confirmation, starts_at: t.starts_at, price: t.price, notes: t.notes },
                      })
                    }
                    onAttach={(f) => attach(t, f)}
                    onDetach={() => void run(async () => (await tripsApi.detach(trip.id, t.id)).trip, 'Could not remove the attachment')}
                    onDelete={() => void run(async () => (await tripsApi.removeTicket(trip.id, t.id)).trip, 'Could not delete the ticket')}
                    onOpenFile={() => t.file && openTicketFile(t.file.url, t.file.name).catch((e) => onNotify(errText(e, 'Could not open that file')))}
                  />
                ))}
              </ul>
            ) : (
              !ticketForm && <p className="tft-trip-empty">No tickets yet. Add one and upload its PDF: the details fill themselves in.</p>
            )}
          </section>

          <section className="tft-trip-section" aria-label="Itinerary">
            <h3 className="tft-label">Itinerary &amp; notes</h3>
            <Itinerary value={trip.notes} busy={busy} onCommit={(v) => void patch({ notes: v || null })} />
          </section>

          <section className="tft-trip-section" aria-label="Photos">
            <div className="tft-trip-section-head">
              <h3 className="tft-label">Photos</h3>
              <span className="tft-grow" />
              <button type="button" className="tft-btn tft-btn-quiet" onClick={() => photoRef.current?.click()} disabled={busy}>
                <ImagePlus size={14} /> Add photos
              </button>
              <input
                ref={photoRef}
                type="file"
                accept="image/*"
                multiple
                hidden
                onChange={(e) => {
                  const files = imageFiles(e.target.files);
                  e.target.value = '';
                  uploadPhotos(files);
                }}
              />
            </div>
            {trip.photos.length > 0 ? (
              <div className="tft-trip-photos">
                {trip.photos.map((ph) => (
                  <figure key={ph.id} className={`tft-trip-photo ${ph.is_cover ? 'is-cover' : ''}`}>
                    <button type="button" className="tft-trip-photo-open" onClick={() => setLightbox(ph.url)} aria-label="View photo">
                      <AuthImage src={ph.thumb_url} alt={ph.caption || ''} loading="lazy" />
                    </button>
                    <div className="tft-trip-photo-tools">
                      <button type="button" className="tft-icon-btn" aria-pressed={ph.is_cover} disabled={busy || ph.is_cover} onClick={() => void run(async () => (await tripsApi.setCover(trip.id, ph.id)).trip, 'Could not set the cover')} aria-label="Use as cover" title="Use as cover">
                        <Star size={14} fill={ph.is_cover ? 'currentColor' : 'none'} />
                      </button>
                      <button type="button" className="tft-icon-btn" disabled={busy} onClick={() => void run(async () => (await tripsApi.removePhoto(trip.id, ph.id)).trip, 'Could not delete the photo')} aria-label="Delete photo" title="Delete photo">
                        <Trash2 size={14} />
                      </button>
                    </div>
                  </figure>
                ))}
              </div>
            ) : (
              <p className="tft-trip-empty">Add a cover shot or the photos from the trip.</p>
            )}
          </section>

          <section className="tft-trip-section" aria-label="Ratings">
            <h3 className="tft-label">How was it?</h3>
            <div className="tft-ratings">
              <div className="tft-rating-rows">
                {(['ayush', 'amrita'] as PersonId[]).map((who) => (
                  <div key={who} className="tft-rating-row">
                    <Ink who={who} className="tft-rating-name">
                      {who === me ? `${personName(who)} (you)` : personName(who)}
                    </Ink>
                    <HeartRating who={who} value={trip[ratingKey(who)]} onChange={who === me ? (v) => void patch({ rating: v ?? 0 }) : undefined} size={18} />
                  </div>
                ))}
              </div>
              {avg != null && <WaxSeal avg={avg} size={60} />}
            </div>
          </section>

          <section className="tft-trip-section" aria-label="Comments">
            <h3 className="tft-label">Notes to each other</h3>
            {trip.comments.length > 0 && (
              <ul className="tft-trip-comments">
                {trip.comments.map((c) => (
                  <li key={c.id}>
                    <Ink who={c.added_by}>{c.body}</Ink>
                    <span className="tft-trip-comment-by">— {c.added_by_name}</span>
                    {(c.added_by === me || isAdmin) && (
                      <button type="button" className="tft-icon-btn" disabled={busy} onClick={() => void run(async () => (await tripsApi.removeComment(trip.id, c.id)).trip, 'Could not delete that')} aria-label="Delete comment">
                        <X size={13} />
                      </button>
                    )}
                  </li>
                ))}
              </ul>
            )}
            <form className="tft-trip-comment-form" onSubmit={sendComment}>
              <input className="tft-field" value={comment} onChange={(e) => setComment(e.target.value)} placeholder="Write a note…" aria-label="Write a comment" maxLength={1000} />
              <button type="submit" className="tft-btn tft-btn-ink" disabled={busy || !comment.trim()}>
                Post
              </button>
            </form>
          </section>

          <div className="tft-trip-danger">
            <button type="button" className={`tft-btn ${confirmDelete ? 'tft-btn-danger' : 'tft-btn-quiet'}`} onClick={() => void remove()} onBlur={() => setConfirmDelete(false)} disabled={busy}>
              <Trash2 size={14} /> {confirmDelete ? 'Tap again to delete the trip, tickets and photos' : 'Delete trip'}
            </button>
          </div>
        </div>
      </div>
      {lightbox && (
        <div className="tft-lightbox" role="dialog" aria-modal="true" aria-label="Photo" onClick={(e) => { e.stopPropagation(); setLightbox(null); }}>
          <button type="button" className="tft-lightbox-close" onClick={() => setLightbox(null)} aria-label="Close photo">
            <X size={22} />
          </button>
          <figure className="tft-lightbox-fig" onClick={(e) => e.stopPropagation()}>
            <AuthImage src={lightbox} alt="" className="tft-lightbox-img" fallback={<div className="tft-lightbox-missing">Photo unavailable</div>} />
          </figure>
        </div>
      )}
    </div>
  );
}

// ---------------------------------------------------------------- board

export function TripsBoard({
  me,
  isAdmin,
  person,
  query,
  onNotify,
  onCount,
  view,
  onView,
}: {
  me: PersonId;
  isAdmin: boolean;
  person: PersonId | 'all';
  query: string;
  onNotify: (m: string) => void;
  onCount?: (n: number) => void;
  view: BoardView;
  onView: (v: BoardView) => void;
}) {
  const [trips, setTrips] = useState<Trip[]>([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [status, setStatus] = useState<StatusFilter>('all');
  const [openId, setOpenId] = useState<number | null>(null);
  const [focusId, setFocusId] = useState<number | null>(null);
  const req = useRef<AbortController | null>(null);
  const moveSeq = useRef(new Map<number, number>());
  const canvas = view === 'canvas';

  const load = useCallback(async (silent = false) => {
    req.current?.abort();
    const ctl = new AbortController();
    req.current = ctl;
    if (!silent) setLoading(true);
    try {
      const res = await tripsApi.list(ctl.signal);
      if (ctl.signal.aborted) return;
      setTrips(res.trips);
      setError(null);
    } catch (e) {
      if (!ctl.signal.aborted && !silent) setError(errText(e, 'Could not load trips'));
    } finally {
      if (req.current === ctl) {
        req.current = null;
        setLoading(false);
      }
    }
  }, []);

  useEffect(() => {
    void load();
    const refresh = () => document.visibilityState === 'visible' && void load(true);
    document.addEventListener('visibilitychange', refresh);
    return () => {
      req.current?.abort();
      document.removeEventListener('visibilitychange', refresh);
    };
  }, [load]);

  useEffect(() => onCount?.(trips.length), [trips.length, onCount]);

  const upsert = useCallback((t: Trip) => {
    setTrips((list) => {
      const i = list.findIndex((x) => x.id === t.id);
      if (i < 0) return [t, ...list];
      const next = list.slice();
      next[i] = t;
      return next;
    });
  }, []);

  const q = query.trim().toLowerCase();
  const scoped = useMemo(() => trips.filter((t) => (person === 'all' || t.added_by === person) && matches(t, q)), [trips, person, q]);
  const visible = useMemo(() => sortTrips(scoped.filter((t) => status === 'all' || t.status === status)), [scoped, status]);
  const open = openId != null ? trips.find((t) => t.id === openId) || null : null;
  const close = useCallback(() => setOpenId(null), []);
  const clearFocus = useCallback(() => setFocusId(null), []);

  // Canvas spots for every trip (not just the visible ones) so filtering never shuffles the board.
  const layout = useMemo(
    () =>
      boardLayout(
        trips.map((t) => ({
          id: t.id,
          kind: tripKind(t),
          saved: t.board_x != null && t.board_y != null ? { x: t.board_x, y: t.board_y } : null,
        })),
      ),
    [trips],
  );

  // Drop on the canvas: move now, save in the background; only the newest move per card may land.
  const moveTrip = useCallback(
    async (t: Trip, x: number, y: number) => {
      const seq = (moveSeq.current.get(t.id) || 0) + 1;
      moveSeq.current.set(t.id, seq);
      const before = { board_x: t.board_x, board_y: t.board_y };
      setTrips((list) => list.map((q) => (q.id === t.id ? { ...q, board_x: x, board_y: y } : q)));
      try {
        const res = await tripsApi.moveOnBoard(t.id, x, y);
        if (moveSeq.current.get(t.id) === seq) upsert(res.trip);
      } catch (e) {
        if (moveSeq.current.get(t.id) !== seq) return;
        setTrips((list) => list.map((q) => (q.id === t.id ? { ...q, ...before } : q)));
        onNotify(errText(e, 'Could not save where that card goes'));
      }
    },
    [upsert, onNotify],
  );

  const message =
    error && !trips.length ? (
      <div className="tft-empty" role="alert">
        <p>{error}</p>
        <button type="button" className="tft-btn tft-btn-ink" onClick={() => void load()}>
          Try again
        </button>
      </div>
    ) : loading && !trips.length ? (
      <p className="tft-trip-empty">Unfolding the map…</p>
    ) : visible.length === 0 ? (
      <div className="tft-empty">
        <p className="tft-empty-title">{trips.length ? 'No trips match' : 'Nowhere booked yet'}</p>
        {!trips.length && <p>Add a destination above, then keep the tickets, stay and plans together on its card.</p>}
      </div>
    ) : null;

  return (
    <div className={`tft-trips ${canvas ? 'is-canvas-view' : ''}`}>
      <div className="tft-trips-head">
        <AddTrip
          isAdmin={isAdmin}
          onNotify={onNotify}
          onCreated={(t) => {
            upsert(t);
            setStatus('all');
            setOpenId(t.id);
            if (canvas) setFocusId(t.id);
            onNotify(t.hidden_from_partner ? `${t.title} saved as a surprise` : `${t.title} is on the board`);
          }}
        />
        <div className="tft-pills tft-trip-filter" role="group" aria-label="Trip status">
          {(['all', ...TRIP_STATUSES.map((s) => s.id)] as StatusFilter[]).map((s) => {
            const n = s === 'all' ? scoped.length : scoped.filter((t) => t.status === s).length;
            return (
              <button key={s} type="button" className={`tft-pill ${status === s ? 'is-on' : ''}`} aria-pressed={status === s} onClick={() => setStatus(s)}>
                {s === 'all' ? 'All' : TRIP_STATUSES.find((x) => x.id === s)?.label} <span className="tft-pill-count">{n}</span>
              </button>
            );
          })}
        </div>
      </div>
      {canvas ? (
        <BoardCanvas
          places={visible}
          layout={layout}
          sizeOf={tripSize}
          cameraKey="tft-trips-camera"
          renderCard={(t) => <TripCard trip={t} onOpen={(x) => setOpenId(x.id)} />}
          onMove={(t, x, y) => void moveTrip(t, x, y)}
          onOpen={(t) => setOpenId(t.id)}
          onView={onView}
          paused={open != null}
          fitKey={`${status}|${person}|${q}`}
          focusId={focusId}
          onFocused={clearFocus}
          overlay={message}
        />
      ) : (
        message || (
          <div className="tft-trip-grid-board">
            {visible.map((t) => (
              <TripCard key={t.id} trip={t} onOpen={(x) => setOpenId(x.id)} />
            ))}
          </div>
        )
      )}
      {open && (
        <TripSheet
          key={open.id}
          trip={open}
          me={me}
          isAdmin={isAdmin}
          onTrip={upsert}
          onClose={close}
          onNotify={onNotify}
          onDeleted={(id) => {
            setTrips((list) => list.filter((x) => x.id !== id));
            setOpenId(null);
          }}
        />
      )}
    </div>
  );
}
