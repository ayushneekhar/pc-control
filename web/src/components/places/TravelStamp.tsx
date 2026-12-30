// Little hand-inked travel stamps for tickets: a warm tinted drawing with a crisp ink outline on a perforated postage
// stamp. The same 24×24 drawings live in android/.../feature/places/TravelStamps.kt; keep them in step.
import type { CSSProperties } from 'react';
import type { TicketType } from '../../types/trips';

interface Drawing {
  /** Shapes filled with the stamp's colour. */
  tint: string[];
  /** Shapes filled with paper: windows, pillows, lamps. */
  light?: string[];
  /** Ink lines without a fill. */
  line?: string[];
  rotate?: number;
}

const DRAWINGS: Record<TicketType, Drawing> = {
  train: {
    tint: ['M7 3h10a3 3 0 0 1 3 3v8.5a3 3 0 0 1-3 3H7a3 3 0 0 1-3-3V6a3 3 0 0 1 3-3Z'],
    light: ['M7 6h10v4.5H7Z', 'M8.5 12.6a1.1 1.1 0 1 1 0 2.2a1.1 1.1 0 1 1 0-2.2Z', 'M15.5 12.6a1.1 1.1 0 1 1 0 2.2a1.1 1.1 0 1 1 0-2.2Z'],
    line: ['M8 17.5 6 21M16 17.5l2 3.5M4.5 21h15'],
  },
  flight: {
    tint: ['M12 2.5c.9 0 1.5.9 1.5 2V10l7 4v2l-7-2.2V18l2 1.5V21L12 20l-3.5 1v-1.5l2-1.5v-4.2L3.5 16v-2l7-4V4.5c0-1.1.6-2 1.5-2Z'],
    line: ['M12 5.2v1.6'],
    rotate: 45,
  },
  stay: {
    tint: ['M3.5 12.5h14a3 3 0 0 1 3 3V17h-17Z', 'M18.5 3a2.6 2.6 0 1 0 2.8 3.4a2.1 2.1 0 0 1-2.8-3.4Z'],
    light: ['M6.5 9h3a1.75 1.75 0 0 1 0 3.5h-3a1.75 1.75 0 0 1 0-3.5Z'],
    line: ['M3.5 6v14.5M3.5 17h17v3.5'],
  },
  bus: {
    tint: ['M6.5 3h11A2.5 2.5 0 0 1 20 5.5v11a1.5 1.5 0 0 1-1.5 1.5h-13A1.5 1.5 0 0 1 4 16.5v-11A2.5 2.5 0 0 1 6.5 3Z'],
    light: ['M6.5 7h11v4.5h-11Z', 'M8 13.5a1 1 0 1 1 0 2a1 1 0 1 1 0-2Z', 'M16 13.5a1 1 0 1 1 0 2a1 1 0 1 1 0-2Z'],
    line: ['M9.5 5h5M7 18v2.5M17 18v2.5M4 8H2.8M20 8h1.2'],
  },
  activity: {
    tint: [
      'M3.5 7.5A1.5 1.5 0 0 1 5 6h14a1.5 1.5 0 0 1 1.5 1.5v2.3a2.2 2.2 0 0 0 0 4.4v2.3A1.5 1.5 0 0 1 19 18H5a1.5 1.5 0 0 1-1.5-1.5v-2.3a2.2 2.2 0 0 0 0-4.4Z',
    ],
    light: ['M10 9.2l.85 1.75 1.9.27-1.38 1.34.33 1.9L10 13.55l-1.7.9.33-1.9-1.38-1.34 1.9-.27Z'],
    line: ['M15.5 7.5v1.4M15.5 11.3v1.4M15.5 15.1v1.4'],
    rotate: -12,
  },
  other: {
    tint: ['M12 21.5s-6.5-5.7-6.5-11.2a6.5 6.5 0 0 1 13 0c0 5.5-6.5 11.2-6.5 11.2Z'],
    light: ['M12 7.8a2.5 2.5 0 1 1 0 5a2.5 2.5 0 1 1 0-5Z'],
  },
};

/** Just the drawing. Its colour comes from `--stamp`, set per kind in places.css (`.tft-stamp-ink.is-train`, …). */
export function TravelGlyph({ type, size = 22, className = '' }: { type: TicketType; size?: number; className?: string }) {
  const d = DRAWINGS[type] || DRAWINGS.other;
  return (
    <svg
      className={`tft-glyph is-${type} ${className}`}
      width={size}
      height={size}
      viewBox="0 0 24 24"
      aria-hidden
      fill="none"
      stroke="var(--ink)"
      strokeWidth={1.5}
      strokeLinecap="round"
      strokeLinejoin="round"
    >
      <g transform={d.rotate ? `rotate(${d.rotate} 12 12)` : undefined}>
        {d.tint.map((p) => (
          <path key={p} d={p} fill="var(--stamp)" />
        ))}
        {d.light?.map((p) => (
          <path key={p} d={p} fill="var(--card)" />
        ))}
        {d.line?.map((p) => (
          <path key={p} d={p} />
        ))}
      </g>
    </svg>
  );
}

/** A gentle, stable tilt: the same ticket always sits at the same angle (Android: stampTilt). */
export const stampTilt = (id: number) => (((id * 37) % 7) - 3);

/** The drawing on a small perforated postage stamp, tipped like one stuck on by hand. */
export function TravelStamp({ type, tilt = 0, size = 44 }: { type: TicketType; tilt?: number; size?: number }) {
  const style = { '--stamp-size': `${size}px`, transform: tilt ? `rotate(${tilt}deg)` : undefined } as CSSProperties;
  return (
    <span className={`tft-stamp is-${type}`} style={style} aria-hidden>
      <TravelGlyph type={type} size={Math.round(size * 0.58)} />
    </span>
  );
}
