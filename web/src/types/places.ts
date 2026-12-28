export type PersonId = 'ayush' | 'amrita';
export type PlaceStatus = 'want_to_go' | 'visited';
export type PlaceCategory =
  | 'cafe'
  | 'restaurant'
  | 'bar'
  | 'dessert'
  | 'street_food'
  | 'activity'
  | 'trip'
  | 'other';
export type ItemVerdict = 'loved' | 'good' | 'meh' | 'skip';
export type PlaceSort = 'recent' | 'rating' | 'visited' | 'name';

export const PEOPLE: { id: PersonId; name: string }[] = [
  { id: 'ayush', name: 'Ayush' },
  { id: 'amrita', name: 'Amrita' },
];

export const CATEGORIES: { id: PlaceCategory; label: string }[] = [
  { id: 'cafe', label: 'Cafe' },
  { id: 'restaurant', label: 'Restaurant' },
  { id: 'bar', label: 'Bar' },
  { id: 'dessert', label: 'Dessert' },
  { id: 'street_food', label: 'Street food' },
  { id: 'activity', label: 'Activity' },
  { id: 'trip', label: 'Trip' },
  { id: 'other', label: 'Other' },
];

export const VERDICTS: { id: ItemVerdict; label: string }[] = [
  { id: 'loved', label: 'Loved' },
  { id: 'good', label: 'Good' },
  { id: 'meh', label: 'Meh' },
  { id: 'skip', label: 'Skip' },
];

export interface PlaceItem {
  id: number;
  name: string;
  verdict: ItemVerdict | null;
  note: string | null;
  added_by: PersonId;
  added_by_name: string;
  position: number;
  created_at: number;
  updated_at: number;
}

export interface PlacePhoto {
  id: number;
  place_id: number;
  /** `/pc/api/places/<id>/photos/<photo_id>` (WebP, <= 1920 px). */
  url: string;
  /** `url + "?thumb=1"` (600 px). */
  thumb_url: string;
  uploaded_by: PersonId;
  uploaded_by_name: string;
  caption: string | null;
  /** Dish tag: a `PlaceItem.id` at this place. */
  item_id: number | null;
  item_name: string | null;
  is_cover: boolean;
  position: number;
  width: number | null;
  height: number | null;
  /** EXIF DateTimeOriginal, epoch seconds. */
  taken_at: number | null;
  created_at: number;
}

export interface Place {
  id: number;
  name: string;
  status: PlaceStatus;
  category: PlaceCategory;
  category_label: string;
  area: string | null;
  city: string;
  maps_url: string | null;
  instagram_url: string | null;
  /** Remote image URL as saved (may expire for Instagram CDN links). */
  thumbnail_url: string | null;
  /** Server-cached copy (`/pc/api/places/<id>/thumbnail?v=`), preferred when present. */
  thumbnail: string | null;
  notes: string | null;
  lat: number | null;
  lng: number | null;
  rating_ayush: number | null;
  rating_amrita: number | null;
  /** Only set once both people have rated. */
  rating_avg: number | null;
  added_by: PersonId;
  added_by_name: string;
  /** YYYY-MM-DD */
  visited_at: string | null;
  created_at: number;
  updated_at: number;
  items: PlaceItem[];
  pinned: boolean;
  /** Canvas position (top-left, px at 100 %), shared by both people; null = auto-layout. */
  board_x: number | null;
  board_y: number | null;
  photos: PlacePhoto[];
  photo_count: number;
  cover_photo_id: number | null;
  /** Our cover photo, else the cached scraped thumbnail, else `thumbnail_url`. */
  cover_url: string | null;
  cover_thumb_url: string | null;
  cover_source: 'photo' | 'thumbnail' | null;
  /** First loved item's name. */
  best_dish: string | null;
}

export interface PlacesMeta {
  areas: string[];
  cities: string[];
  categories: { id: PlaceCategory; label: string; count: number }[];
  people: { id: PersonId; name: string }[];
  counts: {
    all: number;
    want_to_go: number;
    visited: number;
    ayush: number;
    amrita: number;
    total: number;
    pinned?: number;
    photos?: number;
  };
}

export interface PlacesListResponse {
  places: Place[];
  meta: PlacesMeta;
}

export interface PlaceSuggestion {
  name?: string;
  area?: string;
  city?: string;
  category?: PlaceCategory;
  maps_url?: string;
  instagram_url?: string;
  thumbnail_url?: string;
  notes?: string;
  lat?: number;
  lng?: number;
}

export interface ResolveUrlResponse {
  ok: boolean;
  source: 'google_maps' | 'instagram' | 'web';
  url: string;
  resolved_url: string;
  fetched: boolean;
  suggestion: PlaceSuggestion;
  preview: {
    title?: string;
    description?: string;
    image?: string;
    site_name?: string;
    handle?: string;
    author?: string;
  };
  warnings: string[];
}

/** Writable fields for create / PATCH. */
export interface PlaceInput {
  name?: string;
  status?: PlaceStatus;
  category?: PlaceCategory;
  area?: string | null;
  city?: string | null;
  maps_url?: string | null;
  instagram_url?: string | null;
  thumbnail_url?: string | null;
  notes?: string | null;
  lat?: number | null;
  lng?: number | null;
  visited_at?: string | null;
  added_by?: PersonId;
  pinned?: boolean;
  /** Always sent together: both numbers, or both null to reset to auto-layout. */
  board_x?: number | null;
  board_y?: number | null;
  rating?: number | null;
  items?: { name: string; verdict?: ItemVerdict | null; note?: string | null }[];
}

/** One card in the "Order Again" collection (`GET /pc/api/places/order-again`). */
export interface LovedDish {
  key: string;
  item_id: number;
  name: string;
  note: string | null;
  loved_by: PersonId;
  loved_by_name: string;
  item: PlaceItem;
  place_id: number;
  place_name: string;
  area: string | null;
  city: string;
  category: PlaceCategory;
  category_label: string;
  status: PlaceStatus;
  visited_at: string | null;
  maps_url: string | null;
  instagram_url: string | null;
  rating_ayush: number | null;
  rating_amrita: number | null;
  rating_avg: number | null;
  photo_id: number | null;
  photo_url: string | null;
  photo_thumb_url: string | null;
  photo_source: 'dish' | 'cover' | 'thumbnail' | null;
}

export interface OrderAgainResponse {
  items: LovedDish[];
  count: number;
}

export interface PhotoPatch {
  caption?: string | null;
  item_id?: number | null;
  is_cover?: boolean;
  position?: number;
}
