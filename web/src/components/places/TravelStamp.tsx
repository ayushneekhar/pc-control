import type { TicketType } from '../../types/trips';

// Shared with Android via android/icons/sync-stamps.py.
const drawings: Record<TicketType, string> = {
  train: new URL('./stamps/train.webp', import.meta.url).href,
  flight: new URL('./stamps/flight.webp', import.meta.url).href,
  stay: new URL('./stamps/stay.webp', import.meta.url).href,
  bus: new URL('./stamps/bus.webp', import.meta.url).href,
  activity: new URL('./stamps/activity.webp', import.meta.url).href,
  other: new URL('./stamps/other.webp', import.meta.url).href,
};

export function TravelStamp({ type, size = 48 }: { type: TicketType; size?: number }) {
  return (
    <img
      className="tft-travel-stamp"
      src={drawings[type] || drawings.other}
      width={size}
      height={size}
      alt=""
      draggable={false}
    />
  );
}
