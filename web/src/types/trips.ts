import type { PersonId } from './places';

export type TripStatus = 'planned' | 'upcoming' | 'completed';
export type TicketType = 'train' | 'flight' | 'stay' | 'bus' | 'activity' | 'other';

export const TRIP_STATUSES: { id: TripStatus; label: string }[] = [
  { id: 'planned', label: 'Planned' },
  { id: 'upcoming', label: 'Upcoming' },
  { id: 'completed', label: 'Completed' },
];

export const TICKET_TYPES: { id: TicketType; label: string; glyph: string }[] = [
  { id: 'train', label: 'Train', glyph: '🚆' },
  { id: 'flight', label: 'Flight', glyph: '✈' },
  { id: 'stay', label: 'Stay', glyph: '🛏' },
  { id: 'bus', label: 'Bus', glyph: '🚌' },
  { id: 'activity', label: 'Activity', glyph: '🎟' },
  { id: 'other', label: 'Other', glyph: '✦' },
];

export interface TripPhoto {
  id: number;
  trip_id: number;
  url: string;
  thumb_url: string;
  uploaded_by: PersonId;
  uploaded_by_name: string;
  caption: string | null;
  is_cover: boolean;
  position: number;
  width: number | null;
  height: number | null;
  taken_at: number | null;
  created_at: number;
}

export interface TicketFile {
  /** `/pc/api/trips/<id>/tickets/<ticket>/file?v=…`, served only to people who can see the trip. */
  url: string;
  name: string;
  mime: string | null;
  size: number;
}

export interface Ticket {
  id: number;
  trip_id: number;
  type: TicketType;
  type_label: string;
  title: string;
  confirmation: string | null;
  /** `YYYY-MM-DD` or `YYYY-MM-DDTHH:MM`. */
  starts_at: string | null;
  price: number | null;
  notes: string | null;
  file: TicketFile | null;
  added_by: PersonId;
  added_by_name: string;
  created_at: number;
  updated_at: number;
}

export interface TripComment {
  id: number;
  body: string;
  added_by: PersonId;
  added_by_name: string;
  created_at: number;
}

export interface Trip {
  id: number;
  title: string;
  destination: string | null;
  status: TripStatus;
  status_label: string;
  start_date: string | null;
  end_date: string | null;
  stay_name: string | null;
  stay_url: string | null;
  stay_confirmation: string | null;
  notes: string | null;
  rating_ayush: number | null;
  rating_amrita: number | null;
  rating_avg: number | null;
  /** A surprise: only an admin ever receives a trip with this set. */
  hidden_from_partner: boolean;
  pinned: boolean;
  /** Saved canvas spot (top-left corner), or null for the automatic layout. */
  board_x: number | null;
  board_y: number | null;
  added_by: PersonId;
  added_by_name: string;
  created_at: number;
  updated_at: number;
  photos: TripPhoto[];
  photo_count: number;
  comments: TripComment[];
  tickets: Ticket[];
  ticket_count: number;
  tickets_total: number;
  cover_photo_id: number | null;
  cover_url: string | null;
  cover_thumb_url: string | null;
}

export interface TripInput {
  title?: string;
  destination?: string | null;
  status?: TripStatus;
  start_date?: string | null;
  end_date?: string | null;
  stay_name?: string | null;
  stay_url?: string | null;
  stay_confirmation?: string | null;
  notes?: string | null;
  rating?: number | null;
  hidden_from_partner?: boolean;
  pinned?: boolean;
  board_x?: number | null;
  board_y?: number | null;
}

export interface TicketInput {
  type?: TicketType;
  title?: string;
  confirmation?: string | null;
  starts_at?: string | null;
  price?: number | null;
  notes?: string | null;
}

/** `POST /pc/api/trips/parse-ticket`: only the fields that were found are present. */
export interface ParsedTicket {
  fields: {
    type?: TicketType;
    title?: string;
    confirmation?: string;
    starts_at?: string;
    price?: number;
    notes?: string;
  };
  matched: boolean;
}

export interface TripsListResponse {
  trips: Trip[];
  meta: { counts: Record<string, number> };
}
