# PC Control `/pc/api/activities/*` contract (the Activities page of the scrapbook)

The third sibling of [Places](PLACES_API.md) and [Movies](MOVIES_API.md): same auth, member access
(`/api/activities*`), error shape, attribution, per-person rating, comment, photo, pin and board-position rules. Only
the differences are listed here.

Storage: `~/.local/share/pc-control/activities.db` (chmod 600, WAL; `PCAPI_ACTIVITIES_DB` overrides), tables
`activities`, `activity_photos`, `activity_comments`, `activity_migrations`. Photos live beside it in
`activities_photos/` (`PCAPI_ACTIVITIES_PHOTOS_DIR` overrides).

## Activity object
```
{ id, title, status: "idea"|"done", kind: "out"|"home"|"class"|"trip", kind_label,
  effort: "easy"|"planning"|"big", duration: "short"|"half_day"|"full_day"|null (short = up to 2 h),
  setting: "indoor"|"outdoor"|"either", budget: "free"|"low"|"mid"|"high"|null,
  venue, area, maps_url, link_url, notes, done_at ("YYYY-MM-DD"|null), rating_ayush, rating_amrita (1..5|null),
  rating_avg (both rated, else null), do_again (true|false|null), pinned, board_x, board_y, added_by, added_by_name,
  created_at, updated_at (epoch seconds), photos: [Photo], photo_count, comments: [Comment],
  cover_photo_id, cover_url, cover_thumb_url }
```
`Photo` is the Places photo object with `activity_id` instead of `place_id` and no dish (`item_id`, `item_name`).

## Endpoints
- `GET /pc/api/activities?status=&kind=&effort=&duration=&setting=&budget=&added_by=&q=&sort=recent|rating|done|title` →
  `{ activities: [Activity], meta: { kinds, efforts, durations, settings, budgets: [{id,label,count}], people, counts } }`.
  Pinned entries come first in every sort. `q` also searches comments and captions.
- `POST /pc/api/activities` (any writable field; only `title` is required) → 201 `{ ok, activity }`. Defaults: `idea`,
  `out`, `easy`, `either`.
- `GET /pc/api/activities/<id>` → `{ activity }`; `DELETE` → `{ ok, deleted }`.
- `PATCH /pc/api/activities/<id>` → `{ ok, activity }`. `rating` is always the caller's own. Becoming `done` stamps today
  unless a date is sent; going back to `idea` clears `done_at` and `do_again`.
- `POST /pc/api/activities/<id>/comments` `{ body }`; `DELETE …/comments/<comment_id>` (the author or an admin).
- `POST /pc/api/activities/<id>/photos` (multipart, as in Places); `GET|PATCH|DELETE …/photos/<photo_id>`.
- `POST /pc/api/activities/resolve` `{ url }` or `{ text }` →
  `{ ok, source: "google_maps"|"instagram"|"web"|"text", url, fetched, suggestion: {writable fields}, preview, warnings }`.
  Links are fetched under the same [safety rules](PLACES_API.md#resolver-safety) as Places. Nothing is saved.

## `GET /pc/api/scrapbook/summary` (both people)
```
{ places: {wanted, done}, movies: {wanted, done}, activities: {wanted, done},
  latest: { board: "places"|"movies"|"activities", id, title, subtitle, thumb_url, by, by_name, at (epoch seconds),
            date ("YYYY-MM-DD"|null), comment: {body, by_name}|null } | null }
```
`latest` is the most recently finished entry on any board: the newest date, then the newest edit. `by` is who added it.

## The move out of Places
On its first start with this version, pc-api moves every place filed under `activity` or `trip`, plus the four known
outings by name, into Activities with their ratings, dates, photos and comments. It runs once (`PRAGMA user_version`),
and an interrupted move is finished on the next start without duplicates.
