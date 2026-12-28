// Board cards: "Want to go" reservation tickets and "Visited" taped polaroids.
import { useRef, useState } from 'react';
import { Camera, Instagram, MapPin, Navigation, Pin } from 'lucide-react';
import { AuthImage } from '../AuthImage';
import { seededTilt, seededUnit, stampDate } from '../../lib/placesBoard';
import { todayIso } from '../../lib/placesApi';
import type { PersonId, Place } from '../../types/places';
import { Ink, Pushpin, RatingBlock, cssVars, personName } from './ink';

export interface UploadState {
  fraction: number;
  previews: string[];
}

export function whereLine(p: Pick<Place, 'area' | 'city'>): string {
  return [p.area, p.city && p.city !== 'Bengaluru' ? p.city : null].filter(Boolean).join(', ');
}

export function prefersReducedMotion(): boolean {
  return typeof window !== 'undefined' && Boolean(window.matchMedia?.('(prefers-reduced-motion: reduce)').matches);
}

export function imageFiles(list: FileList | null | undefined): File[] {
  return Array.from(list || []).filter((f) => !f.type || f.type.startsWith('image/') || /\.(heic|heif)$/i.test(f.name));
}


// ---------------------------------------------------------------- want to go

export function TicketCard({
  place,
  onOpen,
  onWent,
}: {
  place: Place;
  onOpen: (p: Place) => void;
  onWent: (p: Place) => Promise<boolean>;
}) {
  const [stamped, setStamped] = useState(false);
  const tilt = seededTilt(place.id);
  const useTape = seededUnit(place.id) > 0.55;
  const who = place.added_by;
  const where = whereLine(place);

  const went = () => {
    if (stamped) return;
    setStamped(true);
    window.setTimeout(
      () => {
        void onWent(place).then((ok) => {
          if (!ok) setStamped(false);
        });
      },
      prefersReducedMotion() ? 0 : 760,
    );
  };

  return (
    <article
      className={`tft-card tft-ticket-wrap ${stamped ? 'is-stamped' : ''}`}
      style={cssVars({ '--tilt': `${tilt}deg`, '--washi-tilt': `${(seededUnit(place.id, 3) * 14 - 7).toFixed(1)}deg` })}
      data-who={who}
    >
      {useTape ? <span className={`tft-washi tft-washi-${who}`} aria-hidden /> : <Pushpin className={`tft-fastener tft-color-${who}`} />}
      {place.pinned && <span className="tft-pinned-flag">pinned</span>}
      <div className="tft-ticket">
        <div className="tft-ticket-main">
          <div className="tft-ticket-kicker">
            ADMIT TWO · {place.category_label.toUpperCase()}
          </div>
          <h3 className="tft-ticket-title">
            <button type="button" className="tft-ticket-name" onClick={() => onOpen(place)}>
              {place.name}
            </button>
          </h3>
          {where && (
            <div className="tft-ticket-where">
              <MapPin size={12} aria-hidden /> {where}
            </div>
          )}
          {place.notes && (
            <p className="tft-ticket-note">
              <Ink who={who}>{place.notes}</Ink>
            </p>
          )}
          <Ink who={who} className="tft-saved-by">
            saved by {personName(who)}
          </Ink>
        </div>
        <div className="tft-ticket-stub">
          {place.cover_thumb_url ? (
            <button type="button" className="tft-stub-photo" onClick={() => onOpen(place)} aria-label={`Open ${place.name}`}>
              <AuthImage src={place.cover_thumb_url} alt="" referrerPolicy="no-referrer" fallback={<span className="tft-stub-no">No.{String(place.id).padStart(4, '0')}</span>} />
            </button>
          ) : (
            <span className="tft-stub-no" aria-hidden>
              No.<b>{String(place.id).padStart(4, '0')}</b>
            </span>
          )}
          <button type="button" className="tft-went-btn" onClick={went} disabled={stamped}>
            We went!
          </button>
          <div className="tft-stub-links">
            {place.maps_url && (
              <a href={place.maps_url} target="_blank" rel="noopener noreferrer" aria-label="Open in Google Maps" title="Google Maps">
                <Navigation size={15} />
              </a>
            )}
            {place.instagram_url && (
              <a href={place.instagram_url} target="_blank" rel="noopener noreferrer" aria-label="Watch the Reel" title="Instagram Reel">
                <Instagram size={15} />
              </a>
            )}
          </div>
        </div>
      </div>
      {stamped && (
        <span className="tft-stamp tft-stamp-went" aria-live="polite">
          VISITED · {stampDate(todayIso())}
        </span>
      )}
    </article>
  );
}

/** Shimmering ticket stub while a pasted link is being read. */
export function PendingStub({ label }: { label: string }) {
  return (
    <div className="tft-card tft-ticket-wrap tft-pending" aria-busy="true" aria-label="Reading the link">
      <div className="tft-ticket">
        <div className="tft-ticket-main">
          <div className="tft-ticket-kicker">READING THE LINK…</div>
          <div className="tft-shimmer tft-shimmer-title" />
          <div className="tft-shimmer tft-shimmer-line" />
          <div className="tft-pending-host">{label}</div>
        </div>
        <div className="tft-ticket-stub">
          <div className="tft-shimmer tft-shimmer-block" />
        </div>
      </div>
    </div>
  );
}

// ---------------------------------------------------------------- visited

export function PolaroidCard({
  place,
  me,
  upload,
  onOpen,
  onRate,
  onPin,
  onUpload,
}: {
  place: Place;
  me: PersonId;
  upload?: UploadState;
  onOpen: (p: Place) => void;
  onRate: (p: Place, v: number | null) => void;
  onPin: (p: Place) => void;
  onUpload: (p: Place, files: File[]) => void;
}) {
  const [dragging, setDragging] = useState(false);
  const fileRef = useRef<HTMLInputElement | null>(null);
  const tilt = seededTilt(place.id);
  const bestItem = place.items.find((i) => i.verdict === 'loved') || null;
  const preview = upload?.previews[0];

  return (
    <article
      className={`tft-card tft-polaroid-wrap ${dragging ? 'is-drop' : ''}`}
      style={cssVars({ '--tilt': `${tilt}deg`, '--tape-l': `${(seededUnit(place.id, 5) * 16 - 38).toFixed(1)}deg`, '--tape-r': `${(seededUnit(place.id, 9) * 16 + 30).toFixed(1)}deg` })}
      onDragOver={(e) => {
        if (!e.dataTransfer.types.includes('Files')) return;
        e.preventDefault();
        setDragging(true);
      }}
      onDragLeave={() => setDragging(false)}
      onDrop={(e) => {
        e.preventDefault();
        setDragging(false);
        const files = imageFiles(e.dataTransfer.files);
        if (files.length) onUpload(place, files);
      }}
    >
      <span className="tft-tape tft-tape-l" aria-hidden />
      <span className="tft-tape tft-tape-r" aria-hidden />
      <div className="tft-polaroid">
        <div className="tft-polaroid-frame">
          {preview ? (
            <img className="tft-developing-img" src={preview} alt="" />
          ) : place.cover_thumb_url ? (
            <button type="button" className="tft-polaroid-photo" onClick={() => onOpen(place)} aria-label={`Open ${place.name}`}>
              <AuthImage
                src={place.cover_thumb_url}
                alt=""
                referrerPolicy="no-referrer"
                fallback={
                  <span className="tft-polaroid-blank">
                    <Camera size={22} /> photo unavailable
                  </span>
                }
              />
            </button>
          ) : (
            <button type="button" className="tft-polaroid-empty" onClick={() => fileRef.current?.click()}>
              <Camera size={26} strokeWidth={1.6} aria-hidden />
              <span>Add photos</span>
              <small>or drop them here</small>
            </button>
          )}
          <input
            ref={fileRef}
            type="file"
            accept="image/*,.heic,.heif"
            multiple
            hidden
            onChange={(e) => {
              const files = imageFiles(e.target.files);
              e.target.value = '';
              if (files.length) onUpload(place, files);
            }}
          />
          {upload && (
            <div className="tft-developing" style={cssVars({ '--p': upload.fraction })}>
              <span>developing… {Math.round(upload.fraction * 100)}%</span>
            </div>
          )}
          {place.photo_count > 1 && <span className="tft-photo-count">{place.photo_count} photos</span>}
          {place.visited_at && (
            <span className="tft-stamp tft-stamp-date" aria-label={`Visited ${place.visited_at}`}>
              VISITED · {stampDate(place.visited_at)}
            </span>
          )}
        </div>
        <button
          type="button"
          className={`tft-pin-btn ${place.pinned ? 'is-on' : ''}`}
          aria-pressed={place.pinned}
          aria-label={place.pinned ? 'Unpin' : 'Pin to the top'}
          title={place.pinned ? 'Pinned to the top' : 'Pin to the top'}
          onClick={() => onPin(place)}
        >
          <Pin size={15} fill={place.pinned ? 'currentColor' : 'none'} />
        </button>
        <div className="tft-polaroid-caption">
          <button type="button" className="tft-polaroid-name" onClick={() => onOpen(place)}>
            {place.name}
          </button>
          <div className="tft-polaroid-meta">
            {[place.area, place.category_label].filter(Boolean).join(' · ')}
          </div>
          {bestItem && (
            <Ink who={bestItem.added_by} className="tft-best-dish">
              ♥ {bestItem.name}
            </Ink>
          )}
          <RatingBlock place={place} me={me} onRate={onRate} compact />
        </div>
      </div>
    </article>
  );
}

export function CardSkeleton({ i }: { i: number }) {
  return <div className="tft-card tft-skeleton" style={cssVars({ '--tilt': `${seededTilt(i + 1)}deg` })} />;
}
