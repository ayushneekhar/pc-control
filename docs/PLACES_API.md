# PC Control `/pc/api/places/*` contract (shared Places Logbook)

Same auth as every other `/pc/api` route. Both `ayush` (admin) and `amrita` (member) can read and write every
place; the member RBAC allowlist covers `GET/HEAD/POST/PATCH/DELETE /api/places*`. Errors are
`{ "error": "message" }` with 400 (validation), 403 (`Forbidden: ...`), 404, 405 or 409.

Storage: `~/.local/state/pc-control/places.db` (chmod 600, WAL, foreign keys; `PCAPI_PLACES_DB` overrides).
Cached thumbnails live next to it in `places-thumbs/`. Uploaded photos live in `places_photos/` next to the DB
(`~/.local/state/pc-control/places_photos/`, dir 0700, files 0600; `PCAPI_PLACES_PHOTOS_DIR` overrides).
Schema changes are applied idempotently on startup (`places.pinned` column, `place_photos` table).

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
  created_at, updated_at (epoch seconds), items: [Item],
  pinned: bool, photos: [Photo] (ordered by position, id), photo_count, cover_photo_id (int|null),
  cover_url, cover_thumb_url (what to show as the picture: our cover photo, else the cached thumbnail, else
  thumbnail_url, else null), cover_source: "photo"|"thumbnail"|null, best_dish (first loved item's name|null) }
Item = { id, name, verdict: "loved"|"good"|"meh"|"skip"|null, note, added_by, added_by_name, position, created_at, updated_at }
Photo = { id, place_id, url ("/pc/api/places/<id>/photos/<photo_id>"), thumb_url (url + "?thumb=1"),
  uploaded_by: "ayush"|"amrita", uploaded_by_name, caption (str|null), item_id (dish tag, int|null),
  item_name (str|null), is_cover: bool, position, width, height (of the stored full image),
  taken_at (epoch seconds from EXIF DateTimeOriginal|null), created_at }
```
A place with photos always has exactly one `is_cover` photo. User photos take precedence over the scraped
Instagram / Maps thumbnail for `cover_url`; the scraped `thumbnail` is still returned.
Categories: `cafe restaurant bar dessert street_food activity trip other` (default `other`).

## Endpoints
- `GET /pc/api/places?status=&added_by=&category=&area=&q=&sort=recent|rating|visited|name` →
  `{ places: [Place], meta: { areas: [str], cities: [str], categories: [{id,label,count}], people: [{id,name}],
  counts: { all, want_to_go, visited, ayush, amrita, total, pinned, photos } } }`.
  `all`/omitted disables a filter. `q` searches name, area, city, notes, category and item names. Counts are facet
  counts: status counts ignore `status`, person counts ignore `added_by`, category counts ignore `category`.
  Pinned places come first in every sort; `q` also matches photo captions.
- `POST /pc/api/places` `{ name, status?, category?, area?, city?, maps_url?, instagram_url?, thumbnail_url?, notes?,
  lat?, lng?, visited_at?, pinned?, added_by? (admin), rating? (my rating), rating_ayush?, rating_amrita?, items?: [str | {name, verdict?, note?}] }`
  → 201 `{ ok, place }`.
- `GET /pc/api/places/<id>` → `{ place }`.
- `PATCH /pc/api/places/<id>` (any writable field above; unknown / read-only keys are ignored) → `{ ok, place }`.
  Becoming `visited` stamps `visited_at` = today unless one is sent; `want_to_go` clears it.
  Instagram links are cleaned to `https://www.instagram.com/{reel|p|tv}/<code>/`.
- `DELETE /pc/api/places/<id>` → `{ ok, deleted }` (items and photos cascade; cached thumbnail and photo files removed).
- `POST /pc/api/places/<id>/rate` `{ rating: 1..5|null, who?: "ayush"|"amrita" (admin only for the partner) }`
  → `{ ok, who, rating, place }`.
- `POST /pc/api/places/<id>/items` `{ name, verdict?, note? }` → 201 `{ ok, item, place }`.
- `PATCH /pc/api/places/<id>/items/<item_id>` `{ name?, verdict?, note? }` → `{ ok, item, place }`.
- `DELETE /pc/api/places/<id>/items/<item_id>` → `{ ok, deleted, place }` (photos tagged with it are untagged).
- `GET /pc/api/places/<id>/thumbnail` → image bytes (`private, max-age=604800`), 404 when none cached.
- `POST /pc/api/places/resolve-url` `{ url }` (a URL or raw share text containing one) →
  ```
  { ok, source: "google_maps"|"instagram"|"web", url, resolved_url, fetched: bool,
    suggestion: { name?, area?, city, category?, maps_url?, instagram_url?, thumbnail_url?, lat?, lng?, notes? },
    preview: { title?, description?, image?, site_name?, handle?, author? }, warnings: [str] }
  ```
  400 only when no link is found or it points at a private / non-http(s) address. A blocked, rate-limited or
  failed fetch still returns 200 with the cleaned link and whatever the URL and share text gave (`fetched: false`).

## Photos
- `POST /pc/api/places/<id>/photos`, `Content-Type: multipart/form-data`, `Content-Length` required.
  Parts: 1..10 files (field name `file`; any part with a `filename` counts), optional text fields `caption`
  (<= 300 chars) and `item_id` (a dish at this place; applied to every file in the request). Each file <= 15 MB,
  whole body <= 151 MB (Cloudflare caps a request at 100 MB, so clients should send a few files per request).
  Accepted: JPEG, PNG, WebP, and HEIC when the server has `pillow-heif` (otherwise 415 with a message).
  The server reads `DateTimeOriginal` (+ `OffsetTimeOriginal`) into `taken_at`, applies the EXIF orientation,
  strips all EXIF / XMP / GPS, stores a <= 1920 px WebP and a 600 px WebP thumbnail. The upload is
  all-or-nothing: one bad file fails the request (`"<filename>: <reason>"`) and nothing is stored.
  The first photo on a place with no cover becomes the cover.
  → 201 `{ ok, photos: [Photo], place }`. Errors: 400 (no file, >10 files, bad `item_id`, unreadable image),
  404 (place), 409 (more than 200 photos on a place), 411, 413 (file or body too big), 415 (not an image / JSON body).
- `GET /pc/api/places/<id>/photos` → `{ photos: [Photo] }`.
- `GET /pc/api/places/<id>/photos/<photo_id>[?thumb=1]` → `image/webp` bytes with `ETag`,
  `Cache-Control: private, max-age=86400`, `X-Content-Type-Options: nosniff`; `If-None-Match` → 304.
  Same auth as the rest of `/pc/api` (bearer token clients fetch it with the `Authorization` header).
  A photo id is never reused, so its bytes never change.
- `PATCH /pc/api/places/<id>/photos/<photo_id>` `{ caption?: str|null, item_id?: int|null, is_cover?: bool,
  position?: 0..100000 }` → `{ ok, photo, place }`. `is_cover: true` clears the flag on the other photos;
  `is_cover: false` on the cover hands it to the next photo by position (a lone photo stays the cover).
- `DELETE /pc/api/places/<id>/photos/<photo_id>` → `{ ok, deleted, place }`. Removes the files; if it was the
  cover, the next photo by position becomes the cover.
- Both people may upload, edit and delete any photo; `uploaded_by` is always the signed-in person.

## Order again
- `GET /pc/api/places/order-again` → `{ count, items: [Loved] }`, every item with `verdict = "loved"` across all
  places, newest `visited_at` first, then item order:
  ```
  Loved = { key ("<place_id>:<item_id>"), item_id, name, note, loved_by, loved_by_name (who logged the dish),
    item: Item, place_id, place_name, area, city, category, category_label, status, visited_at, maps_url,
    instagram_url, rating_ayush, rating_amrita, rating_avg,
    photo_id (int|null), photo_url, photo_thumb_url, photo_source: "dish"|"cover"|"thumbnail"|null }
  ```
  The photo is one tagged with that dish (the cover if it is tagged, else the first by position), else the
  place's cover photo, else the scraped thumbnail, else null.

## Resolver safety
http(s) only, no credentials in URLs, DNS resolved up front and every address must be public (loopback, private,
link-local, CGNAT/tailnet, reserved and `.local`/`.internal`/`.ts.net` hosts refused), connection pinned to the vetted
IP with TLS checked against the real hostname, redirects re-validated per hop (max 5), 4 s per hop, 9 s overall,
HTML capped at 512 KB, thumbnails at 3 MB and must be a real JPEG/PNG/WebP/GIF.

## Web routes
`/places`, `/pc/places`, `/pc/watch/places` and `/<base>/<id>` (opens the detail spread) serve the SPA shell.
