// Shared bits for the "Table for Two" board: people, handwriting, ratings, doodles and stickers.
import { useEffect, useRef, useState, type CSSProperties, type ReactNode } from 'react';
import { Heart } from 'lucide-react';
import type { WhoAmIResponse } from '../../types/api';
import type { PersonId, Place } from '../../types/places';
import { ratingState } from '../../lib/placesBoard';

export const personName = (id: PersonId) => (id === 'amrita' ? 'Amrita' : 'Ayush');
export const partnerOf = (id: PersonId): PersonId => (id === 'ayush' ? 'amrita' : 'ayush');
export const ratingKey = (id: PersonId): 'rating_ayush' | 'rating_amrita' =>
  id === 'amrita' ? 'rating_amrita' : 'rating_ayush';
export const errText = (e: unknown, fallback: string) => (e instanceof Error && e.message ? e.message : fallback);

export function meFromWhoami(w: WhoAmIResponse | null): PersonId {
  const id = String(w?.user_id || w?.username || '').toLowerCase();
  return id === 'amrita' ? 'amrita' : 'ayush';
}

export function withRating(p: Place, who: PersonId, value: number | null): Place {
  const next = { ...p, [ratingKey(who)]: value } as Place;
  next.rating_avg =
    next.rating_ayush != null && next.rating_amrita != null ? (next.rating_ayush + next.rating_amrita) / 2 : null;
  return next;
}

/** Inline `--var` styles without fighting React's CSSProperties type. */
export function cssVars(vars: Record<string, string | number>): CSSProperties {
  return vars as unknown as CSSProperties;
}

const FONT_HREF =
  'https://fonts.googleapis.com/css2?family=Caveat:wght@500;700&family=Courier+Prime:wght@400;700' +
  '&family=DM+Sans:opsz,wght@9..40,400;9..40,500;9..40,700' +
  '&family=Fraunces:ital,opsz,wght@0,9..144,400;0,9..144,600;0,9..144,800;1,9..144,500' +
  '&family=Gochi+Hand&display=swap';

/** Loads the board's Google Fonts once, only when the Places page is opened. CSS keeps local fallbacks. */
export function useBoardFonts(): void {
  useEffect(() => {
    if (document.getElementById('tft-fonts')) return;
    for (const href of ['https://fonts.googleapis.com', 'https://fonts.gstatic.com']) {
      const pre = document.createElement('link');
      pre.rel = 'preconnect';
      pre.href = href;
      if (href.includes('gstatic')) pre.crossOrigin = 'anonymous';
      document.head.appendChild(pre);
    }
    const link = document.createElement('link');
    link.id = 'tft-fonts';
    link.rel = 'stylesheet';
    link.href = FONT_HREF;
    document.head.appendChild(link);
  }, []);
}

/** Handwritten text in a person's ink (Caveat for Ayush, Gochi Hand for Amrita). */
export function Ink({ who, children, className }: { who: PersonId; children: ReactNode; className?: string }) {
  return <span className={`tft-ink tft-ink-${who} ${className || ''}`}>{children}</span>;
}

/** Text input that keeps its own value while focused and commits on blur / Enter. */
export function InlineField({
  value,
  onCommit,
  placeholder,
  multiline,
  className,
  type = 'text',
  ariaLabel,
  list,
  maxLength,
  rows = 3,
}: {
  value: string | null;
  onCommit: (v: string) => void;
  placeholder?: string;
  multiline?: boolean;
  className?: string;
  type?: string;
  ariaLabel: string;
  list?: string;
  maxLength?: number;
  rows?: number;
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
    maxLength,
    'aria-label': ariaLabel,
    className: `tft-field ${className || ''}`,
    onFocus: () => {
      focused.current = true;
    },
    onBlur: commit,
  };
  if (multiline) {
    return (
      <textarea
        {...common}
        rows={rows}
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

/** Five hearts in a person's ink. Interactive only for the signed-in person's own rating. */
export function HeartRating({
  who,
  value,
  onChange,
  size = 16,
}: {
  who: PersonId;
  value: number | null;
  onChange?: (v: number | null) => void;
  size?: number;
}) {
  const [hover, setHover] = useState<number | null>(null);
  const shown = hover ?? value ?? 0;
  const label = `${personName(who)}'s rating`;
  if (!onChange) {
    return (
      <span className={`tft-hearts tft-hearts-${who}`} aria-label={value ? `${label}: ${value} of 5` : `${label}: not yet`}>
        {[1, 2, 3, 4, 5].map((n) => (
          <Heart key={n} size={size} className={n <= (value ?? 0) ? 'on' : ''} fill={n <= (value ?? 0) ? 'currentColor' : 'none'} />
        ))}
      </span>
    );
  }
  return (
    <span className={`tft-hearts tft-hearts-${who} is-live`} role="radiogroup" aria-label={label} onMouseLeave={() => setHover(null)}>
      {[1, 2, 3, 4, 5].map((n) => (
        <button
          key={n}
          type="button"
          role="radio"
          aria-checked={value === n}
          aria-label={value === n ? `Clear your rating` : `${n} heart${n > 1 ? 's' : ''}`}
          className="tft-heart-btn"
          onMouseEnter={() => setHover(n)}
          onClick={(e) => {
            e.stopPropagation();
            setHover(null);
            onChange(value === n ? null : n);
          }}
        >
          <Heart size={size} className={n <= shown ? 'on' : ''} fill={n <= shown ? 'currentColor' : 'none'} />
        </button>
      ))}
    </span>
  );
}

function sealPath(n = 15, cx = 32, cy = 32, r = 25.5, bulge = 31): string {
  let d = '';
  for (let i = 0; i < n; i++) {
    const a0 = (i / n) * Math.PI * 2;
    const a1 = ((i + 0.5) / n) * Math.PI * 2;
    const a2 = ((i + 1) / n) * Math.PI * 2;
    const wob = 1 + ((i * 37) % 7) / 60;
    const p0 = `${(cx + r * Math.cos(a0)).toFixed(2)},${(cy + r * Math.sin(a0)).toFixed(2)}`;
    const c = `${(cx + bulge * wob * Math.cos(a1)).toFixed(2)},${(cy + bulge * wob * Math.sin(a1)).toFixed(2)}`;
    const p2 = `${(cx + r * Math.cos(a2)).toFixed(2)},${(cy + r * Math.sin(a2)).toFixed(2)}`;
    d += `${i === 0 ? `M${p0}` : ''} Q${c} ${p2}`;
  }
  return `${d} Z`;
}
const SEAL_D = sealPath();

/** Wax-seal sticker with the shared average, shown once both of us have rated. */
export function WaxSeal({ avg, size = 64 }: { avg: number; size?: number }) {
  return (
    <span className="tft-seal" style={{ width: size, height: size }} role="img" aria-label={`Together: ${avg.toFixed(1)} of 5`}>
      <svg viewBox="0 0 64 64" width={size} height={size} aria-hidden>
        <path d={SEAL_D} fill="url(#tft-wax)" />
        <circle cx="32" cy="32" r="19" fill="none" stroke="#8A5A0C" strokeOpacity=".55" strokeWidth="1.4" />
        <circle cx="32" cy="32" r="21.5" fill="none" stroke="#FCE3A8" strokeOpacity=".35" strokeWidth=".8" />
      </svg>
      <span className="tft-seal-num">{avg.toFixed(1)}</span>
      <span className="tft-seal-cap">together</span>
    </span>
  );
}

export function StickyNote({ children, tilt = -4 }: { children: ReactNode; tilt?: number }) {
  return (
    <span className="tft-sticky" style={cssVars({ '--sticky-tilt': `${tilt}deg` })}>
      {children}
    </span>
  );
}

/** Both ratings side by side + the waiting note or wax seal. */
export function RatingBlock({
  place,
  me,
  onRate,
  compact,
}: {
  place: Place;
  me: PersonId;
  onRate: (p: Place, v: number | null) => void;
  compact?: boolean;
}) {
  const st = ratingState(place.rating_ayush, place.rating_amrita);
  const rater = st.kind === 'waiting' ? partnerOf(st.on) : null;
  return (
    <div className={`tft-ratings ${compact ? 'is-compact' : ''}`}>
      <div className="tft-rating-rows">
        {(['ayush', 'amrita'] as PersonId[]).map((who) => (
          <div key={who} className="tft-rating-row">
            <Ink who={who} className="tft-rating-name">
              {who === me && !compact ? `${personName(who)} (you)` : personName(who)}
            </Ink>
            <HeartRating
              who={who}
              value={place[ratingKey(who)]}
              onChange={who === me ? (v) => onRate(place, v) : undefined}
              size={compact ? 15 : 18}
            />
          </div>
        ))}
      </div>
      {st.kind === 'both' && <WaxSeal avg={st.avg} size={compact ? 54 : 66} />}
      {st.kind === 'waiting' && rater && (
        <StickyNote tilt={rater === 'ayush' ? -5 : 4}>
          <Ink who={rater}>waiting on {personName(st.on)}</Ink>
        </StickyNote>
      )}
    </div>
  );
}

/** Two mismatched coffee cups, hand-drawn: a tall glass (Ayush) and a round mug (Amrita). */
export function CoffeeCups({ size = 54 }: { size?: number }) {
  return (
    <svg className="tft-cups" viewBox="0 0 84 60" width={size * 1.4} height={size} aria-hidden fill="none" strokeLinecap="round" strokeLinejoin="round">
      {/* steam */}
      <path d="M22 14c-3-4 3-6 0-10" stroke="#6E5E52" strokeWidth="1.6" opacity=".7" />
      <path d="M58 22c-3-3 2-5 -.5-9" stroke="#6E5E52" strokeWidth="1.6" opacity=".7" />
      {/* tall glass, slightly wonky */}
      <path d="M12.5 19.5 L15 54.5 Q23 56.5 30.8 54.2 L33 19" stroke="#3F6A4A" strokeWidth="2.2" />
      <path d="M12 19.2 Q22.5 21.8 33.4 18.8" stroke="#3F6A4A" strokeWidth="2.2" />
      <path d="M14.2 33 Q22.6 35 31.9 32.6" stroke="#3F6A4A" strokeWidth="1.4" opacity=".65" />
      <path d="M15.5 39 l2 -1.5 M19.5 42 l2 -1.5 M25 40 l2 -1.5" stroke="#3F6A4A" strokeWidth="1.2" opacity=".55" />
      {/* round mug */}
      <path d="M44 31.5 Q44.5 53 57.5 53.4 Q70.5 53 71 31" stroke="#C45B3E" strokeWidth="2.2" />
      <path d="M43.6 31.2 Q57.5 33.4 71.4 30.6" stroke="#C45B3E" strokeWidth="2.2" />
      <path d="M71 36 q8.5 -.5 7.4 6.8 q-1.2 5.6 -8.4 4.4" stroke="#C45B3E" strokeWidth="2.1" />
      <path d="M53 42.5 q2.2 -2.6 4.4 0 q2.2 -2.6 4.4 0 q-2.2 4.2 -4.4 5.4 q-2.2 -1.2 -4.4 -5.4z" fill="#D84B35" stroke="none" opacity=".85" />
      {/* saucer line */}
      <path d="M40 56.5 Q57.5 59 76 56" stroke="#6E5E52" strokeWidth="1.5" opacity=".6" />
    </svg>
  );
}

/** Round pushpin in a person's colour (uses currentColor). */
export function Pushpin({ className }: { className?: string }) {
  return (
    <svg className={`tft-pushpin ${className || ''}`} viewBox="0 0 28 34" width="26" height="32" aria-hidden>
      <ellipse cx="15.5" cy="31" rx="5" ry="1.6" fill="#2A2420" opacity=".18" />
      <path d="M14 18 L15.4 30.5" stroke="#8C8279" strokeWidth="1.6" strokeLinecap="round" />
      <circle cx="14" cy="11" r="9" fill="currentColor" />
      <circle cx="14" cy="11" r="9" fill="url(#tft-pin-shade)" />
      <ellipse cx="11" cy="7.6" rx="3.2" ry="2.2" fill="#fff" opacity=".45" />
    </svg>
  );
}

/** Gradients shared by every seal / pin on the board. Rendered once, never `display: none`. */
export function BoardDefs() {
  return (
    <svg className="tft-defs" width="0" height="0" aria-hidden focusable="false">
      <defs>
        <radialGradient id="tft-wax" cx="38%" cy="32%" r="75%">
          <stop offset="0%" stopColor="#F0BF5A" />
          <stop offset="55%" stopColor="#D99B26" />
          <stop offset="100%" stopColor="#A66E12" />
        </radialGradient>
        <radialGradient id="tft-pin-shade" cx="35%" cy="30%" r="80%">
          <stop offset="0%" stopColor="#fff" stopOpacity=".12" />
          <stop offset="100%" stopColor="#000" stopOpacity=".28" />
        </radialGradient>
      </defs>
    </svg>
  );
}
