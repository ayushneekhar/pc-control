import type { TicketType } from '../../types/trips';

// These SVGs also supply Android's VectorDrawables via android/icons/sync-stamps.py.
const drawings: Record<TicketType, string> = {
  train: new URL('./stamps/train.svg', import.meta.url).href,
  flight: new URL('./stamps/flight.svg', import.meta.url).href,
  stay: new URL('./stamps/stay.svg', import.meta.url).href,
  bus: new URL('./stamps/bus.svg', import.meta.url).href,
  activity: new URL('./stamps/activity.svg', import.meta.url).href,
  other: new URL('./stamps/other.svg', import.meta.url).href,
};
const paper = new URL('./stamps/paper.svg', import.meta.url).href;

export function TravelGlyph({ type, size = 22, className = '' }: { type: TicketType; size?: number; className?: string }) {
  return <img className={`tft-glyph is-${type} ${className}`} src={drawings[type] || drawings.other} style={{ width: size, height: size }} alt="" draggable={false} />;
}

/** The same ticket always sits at the same angle (Android: stampTilt). */
export const stampTilt = (id: number) => Math.abs(id % 5) - 2;

export function TravelStamp({ type, tilt = 0, size = 48 }: { type: TicketType; tilt?: number; size?: number }) {
  return (
    <span
      className="tft-travel-stamp"
      style={{ width: size, height: size, backgroundImage: `url("${paper}")`, transform: `rotate(${tilt}deg)` }}
      aria-hidden
    >
      <TravelGlyph type={type} size={size * 100 / 120} />
    </span>
  );
}
