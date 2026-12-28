// URL <-> Places mapping. Dependency-free so App.tsx can import it without the lazy Places page.
//
// Accepted shapes (all serve the same SPA shell):
//   /places, /pc/places, /pc/watch/places
//   /places/{id}, /pc/places/{id}, /pc/watch/places/{id}   → opens that place's detail drawer

const PLACES_RE = /^((?:\/pc(?:\/watch)?)?\/places)(?:\/(\d{1,12}))?\/?$/;
const FALLBACK_BASE = '/pc/watch/places';

export function isPlacesPath(pathname: string): boolean {
  return PLACES_RE.test(pathname);
}

export function placesBasePath(pathname: string): string {
  const m = PLACES_RE.exec(pathname);
  return m ? m[1] : FALLBACK_BASE;
}

export function placeIdFromPath(pathname: string): number | null {
  const m = PLACES_RE.exec(pathname);
  if (!m?.[2]) return null;
  const id = Number(m[2]);
  return Number.isFinite(id) && id > 0 ? id : null;
}

export function placesUrl(pathname: string, id: number | null): string {
  const base = placesBasePath(pathname);
  return id ? `${base}/${id}` : base;
}
