// Pure text helpers for the trip sheet, kept in step with Android's TripsModels.kt (stayTicket, itinerary, code).
import type { Ticket, TicketType, Trip } from '../types/trips';

/** What prefixes a ticket's confirmation (Android: TicketType.code). */
const CODE: Record<TicketType, string> = { train: 'PNR', flight: 'PNR', stay: 'CONF.', bus: 'PNR', activity: 'REF.', other: 'REF.' };

const squash = (s: string | null | undefined) => (s || '').toLowerCase().replace(/[^\p{L}\p{N}]/gu, '');

/** "PNR 1013750283", "CONF. HM4X2", or '' without a code. */
export function ticketCode(t: Pick<Ticket, 'type' | 'confirmation'>): string {
  const code = t.confirmation?.trim();
  if (!code) return '';
  return `${CODE[t.type] || 'REF.'} ${code}`;
}

/**
 * The stay ticket that already holds the trip's stay, so the sheet doesn't print the same booking twice. Matches on
 * the confirmation code, or on the stay's name appearing in the ticket's title (or the other way round).
 */
export function stayTicket(trip: Pick<Trip, 'stay_name' | 'stay_confirmation' | 'tickets'>): Ticket | null {
  const name = squash(trip.stay_name);
  const conf = squash(trip.stay_confirmation);
  if (!name && !conf) return null;
  return (
    trip.tickets.find((t) => {
      if (t.type !== 'stay') return false;
      const title = squash(t.title);
      return (conf !== '' && conf === squash(t.confirmation)) || (name.length >= 3 && title !== '' && (title.includes(name) || name.includes(title)));
    }) || null
  );
}

export interface ItineraryLine {
  /** "Thu Feb 25:", "Day 2 –", set in bold. */
  day: string | null;
  text: string;
}

const MONTH = '(?:jan(?:uary)?|feb(?:ruary)?|mar(?:ch)?|apr(?:il)?|may|june?|july?|aug(?:ust)?|sep(?:t|tember)?|oct(?:ober)?|nov(?:ember)?|dec(?:ember)?)\\.?';
const MONTH_DAY = `(?:\\d{1,2}(?:st|nd|rd|th)?\\s+${MONTH}|${MONTH}\\s+\\d{1,2}(?:st|nd|rd|th)?)`;
const WEEKDAY = '(?:mon(?:day)?|tue(?:s|sday)?|wed(?:nesday)?|thu(?:r|rs|rsday)?|fri(?:day)?|sat(?:urday)?|sun(?:day)?)\\.?,?';
const DAY_PREFIX = new RegExp(`^((?:day\\s*\\d{1,2}|${WEEKDAY}(?:\\s+${MONTH_DAY})?|${MONTH_DAY})(?:\\s*:|\\s+[–—-](?=\\s)))\\s*(.*)$`, 'i');

/** Splits an itinerary into paragraphs at blank lines, and each line into its day prefix (if any) and the rest. */
export function itinerary(notes: string | null | undefined): ItineraryLine[][] {
  return (notes || '')
    .replace(/\r\n/g, '\n')
    .split(/\n\s*\n/)
    .map((block) =>
      block
        .split('\n')
        .map((l) => l.trim())
        .filter(Boolean)
        .map((line) => {
          const m = DAY_PREFIX.exec(line);
          return m ? { day: m[1], text: m[2] } : { day: null, text: line };
        }),
    )
    .filter((b) => b.length > 0);
}
