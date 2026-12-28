# PC Control `/pc/api/places/*` contract (shared Places Logbook)

Same auth as every other `/pc/api` route. Both `ayush` (admin) and `amrita` (member) can read and write every
place; the member RBAC allowlist covers `GET/HEAD/POST/PATCH/DELETE /api/places*`. Errors are
`{ "error": "message" }` with 400 (validation), 403 (`Forbidden: ...`), 404, 405 or 409.

Storage: `~/.local/state/pc-control/places.db` (chmod 600, WAL, foreign keys; `PCAPI_PLACES_DB` overrides).
Cached thumbnails live next to it in `places-thumbs/`.

## Attribution and ratings
- `added_by` is stamped from the signed-in person. Only an admin may send `added_by` for someone else
  (create or PATCH); a member doing so gets 403.
- Ratings are per person: `rating_ayush`, `rating_amrita` (1..5 or null). A member may only change their own
  column; sending the partner's *unchanged* value back in a PATCH is ignored, a changed one is 403.
- `rating_avg` is set only when both have rated.

## Place object
```
{ id, name, status: "want_to_go"|"visited", category, category_label, area, city (default "Bengaluru"),
  maps_url, instagram_url, thumbnail_url (remote, as saved), thumbnail ("/pc/api/places/<id>/thumbnail?v=…" or null),
  notes, lat, lng, rating_ayush, rating_amrita, rating_avg, added_by, added_by_name, visited_at ("YYYY-MM-DD"|null),
  created_at, updated_at (epoch seconds), items: [Item] }
Item = { id, name, verdict: "loved"|"good"|"meh"|"skip"|null, note, added_by, added_by_name, position, created_at, updated_at }
```
Categories: `cafe restaurant bar dessert street_food activity trip other` (default `other`).

## Endpoints
- `GET /pc/api/places?status=&added_by=&category=&area=&q=&sort=recent|rating|visited|name` →
  `{ places: [Place], meta: { areas: [str], cities: [str], categories: [{id,label,count}], people: [{id,name}],
  counts: { all, want_to_go, visited, ayush, amrita, total } } }`.
  `all`/omitted disables a filter. `q` searches name, area, city, notes, category and item names. Counts are facet
  counts: status counts ignore `status`, person counts ignore `added_by`, category counts ignore `category`.
- `POST /pc/api/places` `{ name, status?, category?, area?, city?, maps_url?, instagram_url?, thumbnail_url?, notes?,
  lat?, lng?, visited_at?, added_by? (admin), rating? (my rating), rating_ayush?, rating_amrita?, items?: [str | {name, verdict?, note?}] }`
  → 201 `{ ok, place }`.
- `GET /pc/api/places/<id>` → `{ place }`.
- `PATCH /pc/api/places/<id>` (any writable field above; unknown / read-only keys are ignored) → `{ ok, place }`.
  Becoming `visited` stamps `visited_at` = today unless one is sent; `want_to_go` clears it.
  Instagram links are cleaned to `https://www.instagram.com/{reel|p|tv}/<code>/`.
- `DELETE /pc/api/places/<id>` → `{ ok, deleted }` (items cascade, cached thumbnail removed).
- `POST /pc/api/places/<id>/rate` `{ rating: 1..5|null, who?: "ayush"|"amrita" (admin only for the partner) }`
  → `{ ok, who, rating, place }`.
- `POST /pc/api/places/<id>/items` `{ name, verdict?, note? }` → 201 `{ ok, item, place }`.
- `PATCH /pc/api/places/<id>/items/<item_id>` `{ name?, verdict?, note? }` → `{ ok, item, place }`.
- `DELETE /pc/api/places/<id>/items/<item_id>` → `{ ok, deleted, place }`.
- `GET /pc/api/places/<id>/thumbnail` → image bytes (`private, max-age=604800`), 404 when none cached.
- `POST /pc/api/places/resolve-url` `{ url }` (a URL or raw share text containing one) →
  ```
  { ok, source: "google_maps"|"instagram"|"web", url, resolved_url, fetched: bool,
    suggestion: { name?, area?, city, category?, maps_url?, instagram_url?, thumbnail_url?, lat?, lng?, notes? },
    preview: { title?, description?, image?, site_name?, handle?, author? }, warnings: [str] }
  ```
  400 only when no link is found or it points at a private / non-http(s) address. A blocked, rate-limited or
  failed fetch still returns 200 with the cleaned link and whatever the URL and share text gave (`fetched: false`).

## Resolver safety
http(s) only, no credentials in URLs, DNS resolved up front and every address must be public (loopback, private,
link-local, CGNAT/tailnet, reserved and `.local`/`.internal`/`.ts.net` hosts refused), connection pinned to the vetted
IP with TLS checked against the real hostname, redirects re-validated per hop (max 5), 4 s per hop, 9 s overall,
HTML capped at 512 KB, thumbnails at 3 MB and must be a real JPEG/PNG/WebP/GIF.

## Web routes
`/places`, `/pc/places`, `/pc/watch/places` and `/<base>/<id>` (opens the detail drawer) serve the SPA shell.
