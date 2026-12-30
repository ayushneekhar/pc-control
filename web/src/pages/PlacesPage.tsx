// "Table for Two": Ayush & Amrita's shared places logbook as a warm paper scrapbook board.
// The whole theme is scoped under `.places-board-root`; the rest of PC Control keeps its dark ops look.
import { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react';
import { ChevronDown, ChevronUp, Heart, Map as MapIcon, Moon, Plane, Search, Sun } from 'lucide-react';
import { placeAverage, placesApi } from '../lib/placesApi';
import { BOARD_CARD, boardLayout, groupByArea, pinnedFirst } from '../lib/placesBoard';
import { isPlacesPath, placeIdFromPath, placesUrl } from '../lib/placesRoute';
import type { WhoAmIResponse } from '../types/api';
import { PEOPLE, type LovedDish, type PersonId, type Place, type PlaceSort } from '../types/places';
import { BoardCanvas, ViewToggle, type BoardView } from '../components/places/Canvas';
import { CardSkeleton, PolaroidCard, TicketCard, prefersReducedMotion, type UploadState } from '../components/places/Cards';
import { BoardDefs, CoffeeCups, errText, meFromWhoami, useBoardFonts, withRating } from '../components/places/ink';
import { OrderAgain } from '../components/places/OrderAgain';
import { TripsBoard } from '../components/places/Trips';
import { tripsApi } from '../lib/tripsApi';
import { QuickAdd } from '../components/places/QuickAdd';
import { PlaceSpread } from '../components/places/Spread';
import '../styles/places.css';

type BoardTab = 'want_to_go' | 'visited' | 'all' | 'order_again' | 'trips';

const placeSize = (p: Place) => BOARD_CARD[p.status === 'visited' ? 'polaroid' : 'ticket'];
type PersonFilter = PersonId | 'all';

const GROUP_KEY = 'tft-group-by-area';
const VIEW_KEY = 'tft-board-view';
const THEME_KEY = 'tft-theme';
const COLLAPSE_KEY = 'tft-header-collapsed';

function readPref(key: string): string | null {
  try {
    return localStorage.getItem(key);
  } catch {
    return null;
  }
}

function writePref(key: string, value: string): void {
  try {
    localStorage.setItem(key, value);
  } catch {
    /* private mode */
  }
}

function matchesSearch(p: Place, q: string): boolean {
  if (!q) return true;
  const hay = [p.name, p.area, p.city, p.notes, p.category_label, ...p.items.map((i) => i.name), ...p.photos.map((ph) => ph.caption)]
    .filter(Boolean)
    .join(' ')
    .toLowerCase();
  return hay.includes(q);
}

function sortPlaces(list: Place[], sort: PlaceSort): Place[] {
  const out = [...list];
  switch (sort) {
    case 'name':
      out.sort((a, b) => a.name.localeCompare(b.name, undefined, { sensitivity: 'base' }));
      break;
    case 'rating':
      out.sort((a, b) => (placeAverage(b) ?? -1) - (placeAverage(a) ?? -1) || b.updated_at - a.updated_at);
      break;
    case 'visited':
      out.sort((a, b) => (b.visited_at || '').localeCompare(a.visited_at || '') || b.updated_at - a.updated_at);
      break;
    default:
      out.sort((a, b) => b.created_at - a.created_at || b.id - a.id);
  }
  return pinnedFirst(out);
}

export default function PlacesPage({
  whoami,
  isAdmin,
  onNotify,
}: {
  whoami: WhoAmIResponse | null;
  isAdmin: boolean;
  onNotify: (msg: string) => void;
}) {
  useBoardFonts();
  const me = meFromWhoami(whoami);
  const [places, setPlaces] = useState<Place[]>([]);
  const [areas, setAreas] = useState<string[]>([]);
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [tab, setTab] = useState<BoardTab>('want_to_go');
  const [person, setPerson] = useState<PersonFilter>('all');
  const [query, setQuery] = useState('');
  const [sort, setSort] = useState<PlaceSort>('recent');
  const [grouped, setGrouped] = useState<boolean>(() => {
    try {
      return localStorage.getItem(GROUP_KEY) === '1';
    } catch {
      return false;
    }
  });
  const [openId, setOpenId] = useState<number | null>(() => placeIdFromPath(window.location.pathname));
  const [uploads, setUploads] = useState<Record<number, UploadState>>({});
  const uploading = useRef(new Set<number>());
  const [dishes, setDishes] = useState<LovedDish[]>([]);
  const [dishesLoading, setDishesLoading] = useState(false);
  const [dishesError, setDishesError] = useState<string | null>(null);
  const [dishVersion, setDishVersion] = useState(0);
  const lastLoad = useRef(0);
  const loadReq = useRef<AbortController | null>(null);
  const [view, setView] = useState<BoardView>(() => (readPref(VIEW_KEY) === 'grid' ? 'grid' : 'canvas'));
  const [dark, setDark] = useState(() => readPref(THEME_KEY) === 'dark');
  const [collapsed, setCollapsed] = useState(() => readPref(COLLAPSE_KEY) === '1');
  const [captureBusy, setCaptureBusy] = useState(false);
  const [focusId, setFocusId] = useState<number | null>(null);
  const moveSeq = useRef(new Map<number, number>());
  const rootRef = useRef<HTMLDivElement | null>(null);
  const tabsRef = useRef<HTMLElement | null>(null);
  const [tripCount, setTripCount] = useState<number | null>(null);
  const trips = tab === 'trips';

  useEffect(() => writePref(GROUP_KEY, grouped ? '1' : '0'), [grouped]);
  useEffect(() => writePref(VIEW_KEY, view), [view]);
  useEffect(() => writePref(THEME_KEY, dark ? 'dark' : 'light'), [dark]);
  useEffect(() => writePref(COLLAPSE_KEY, collapsed ? '1' : '0'), [collapsed]);

  const isCanvas = view === 'canvas' && tab !== 'order_again';
  const headerHidden = collapsed && !captureBusy;

  // The canvas fills the viewport below whatever sits above the board (account bar, offline banner).
  useLayoutEffect(() => {
    const root = rootRef.current;
    if (!root || !isCanvas) return;
    const measure = () => {
      const top = Math.max(0, Math.round(root.getBoundingClientRect().top + window.scrollY));
      if (root.style.getPropertyValue('--tft-top') !== `${top}px`) root.style.setProperty('--tft-top', `${top}px`);
    };
    window.scrollTo(0, 0);
    measure();
    const ro = typeof ResizeObserver !== 'undefined' && root.parentElement ? new ResizeObserver(measure) : null;
    if (ro && root.parentElement) ro.observe(root.parentElement);
    window.addEventListener('resize', measure);
    return () => {
      ro?.disconnect();
      window.removeEventListener('resize', measure);
    };
  }, [isCanvas]);

  const load = useCallback(async (silent = false) => {
    loadReq.current?.abort();
    const req = new AbortController();
    loadReq.current = req;
    if (!silent) setLoading(true);
    try {
      const res = await placesApi.list(req.signal);
      if (req.signal.aborted) return;
      setPlaces(res.places);
      setAreas(res.meta.areas);
      setLoadError(null);
      setDishVersion((v) => v + 1);
      lastLoad.current = Date.now();
    } catch (e) {
      if (req.signal.aborted) return;
      if (!silent) setLoadError(errText(e, 'Could not load places'));
    } finally {
      if (loadReq.current === req) {
        loadReq.current = null;
        setLoading(false);
      }
    }
  }, []);

  useEffect(() => {
    void load();
    // Pick up the partner's additions when coming back to the tab.
    const refresh = () => {
      if (document.visibilityState === 'visible' && Date.now() - lastLoad.current > 15_000) void load(true);
    };
    window.addEventListener('focus', refresh);
    document.addEventListener('visibilitychange', refresh);
    return () => {
      loadReq.current?.abort();
      window.removeEventListener('focus', refresh);
      document.removeEventListener('visibilitychange', refresh);
    };
  }, [load]);

  // The Trips tab shows its count before it is first opened.
  useEffect(() => {
    const req = new AbortController();
    tripsApi
      .list(req.signal)
      .then((r) => setTripCount(r.trips.length))
      .catch(() => undefined);
    return () => req.abort();
  }, []);

  // Keep the open folder tab in view when the strip is wider than the screen.
  useEffect(() => {
    const on = tabsRef.current?.querySelector<HTMLElement>('.tft-tab.is-on');
    on?.scrollIntoView?.({ block: 'nearest', inline: 'nearest', behavior: prefersReducedMotion() ? 'auto' : 'smooth' });
  }, [tab]);

  useEffect(() => {
    const onPop = () => {
      if (isPlacesPath(window.location.pathname)) setOpenId(placeIdFromPath(window.location.pathname));
    };
    window.addEventListener('popstate', onPop);
    return () => window.removeEventListener('popstate', onPop);
  }, []);

  const upsert = useCallback((p: Place) => {
    setPlaces((list) => {
      const i = list.findIndex((x) => x.id === p.id);
      if (i < 0) return [p, ...list];
      const next = list.slice();
      next[i] = p;
      return next;
    });
    setDishVersion((v) => v + 1);
    if (p.area) setAreas((a) => (a.some((x) => x.toLowerCase() === p.area!.toLowerCase()) ? a : [...a, p.area!]));
  }, []);

  const openPlace = useCallback((p: Place | number | null) => {
    const id = p == null ? null : typeof p === 'number' ? p : p.id;
    setOpenId(id);
    const { pathname } = window.location;
    const target = placesUrl(pathname, id);
    if (pathname !== target) window.history.pushState({ tab: 'places' }, '', target);
  }, []);

  const closeSpread = useCallback(() => openPlace(null), [openPlace]);

  // Deep link to a place that isn't in the list (or the list isn't loaded yet).
  useEffect(() => {
    if (openId == null || loading || places.some((p) => p.id === openId)) return;
    let cancelled = false;
    placesApi
      .get(openId)
      .then((r) => !cancelled && upsert(r.place))
      .catch(() => {
        if (cancelled) return;
        onNotify('That place no longer exists');
        openPlace(null);
      });
    return () => {
      cancelled = true;
    };
  }, [openId, loading, places, upsert, onNotify, openPlace]);

  // Order Again is served by the API (the same contract the Android app uses); refresh it when receipts change.
  useEffect(() => {
    if (tab !== 'order_again') return;
    const req = new AbortController();
    const t = window.setTimeout(() => {
      setDishesLoading(true);
      placesApi
        .orderAgain(req.signal)
        .then((r) => {
          setDishes(r.items);
          setDishesError(null);
        })
        .catch((e) => {
          if (!req.signal.aborted) setDishesError(errText(e, 'Could not load the loved dishes'));
        })
        .finally(() => {
          if (!req.signal.aborted) setDishesLoading(false);
        });
    }, 250);
    return () => {
      window.clearTimeout(t);
      req.abort();
    };
  }, [tab, dishVersion]);

  const rate = useCallback(
    async (p: Place, v: number | null) => {
      upsert(withRating(p, me, v));
      try {
        const res = await placesApi.rate(p.id, v);
        upsert(res.place);
      } catch (e) {
        upsert(p);
        onNotify(errText(e, 'Could not save rating'));
      }
    },
    [me, upsert, onNotify],
  );

  const markVisited = useCallback(
    async (p: Place): Promise<boolean> => {
      try {
        const res = await placesApi.update(p.id, { status: 'visited' });
        upsert(res.place);
        onNotify(`Stamped! ${p.name} moved to Visited`);
        return true;
      } catch (e) {
        onNotify(errText(e, 'Could not update'));
        return false;
      }
    },
    [upsert, onNotify],
  );

  const togglePin = useCallback(
    async (p: Place) => {
      upsert({ ...p, pinned: !p.pinned });
      try {
        const res = await placesApi.setPinned(p.id, !p.pinned);
        upsert(res.place);
      } catch (e) {
        upsert(p);
        onNotify(errText(e, 'Could not pin'));
      }
    },
    [upsert, onNotify],
  );

  // Drop on the canvas: move now, save in the background; only the newest move per card may land.
  const moveCard = useCallback(
    async (p: Place, x: number, y: number) => {
      const seq = (moveSeq.current.get(p.id) || 0) + 1;
      moveSeq.current.set(p.id, seq);
      const replace = (next: Place) => setPlaces((list) => list.map((q) => (q.id === next.id ? next : q)));
      const before = { board_x: p.board_x, board_y: p.board_y };
      setPlaces((list) => list.map((q) => (q.id === p.id ? { ...q, board_x: x, board_y: y } : q)));
      try {
        const res = await placesApi.moveOnBoard(p.id, x, y);
        if (moveSeq.current.get(p.id) === seq) replace(res.place);
      } catch (e) {
        if (moveSeq.current.get(p.id) !== seq) return;
        setPlaces((list) => list.map((q) => (q.id === p.id ? { ...q, ...before } : q)));
        onNotify(errText(e, 'Could not save where that card goes'));
      }
    },
    [onNotify],
  );

  const uploadPhotos = useCallback(
    async (p: Place, files: File[]) => {
      if (!files.length) return;
      if (uploading.current.has(p.id)) {
        onNotify('Still developing the last batch…');
        return;
      }
      uploading.current.add(p.id);
      const previews = files.slice(0, 12).map((f) => URL.createObjectURL(f));
      setUploads((u) => ({ ...u, [p.id]: { fraction: 0, previews } }));
      try {
        const res = await placesApi.uploadPhotos(p.id, files, {
          onProgress: (fraction) =>
            setUploads((u) => (u[p.id] ? { ...u, [p.id]: { ...u[p.id], fraction } } : u)),
        });
        if (res.place) upsert(res.place);
        const n = res.photos.length;
        const skipped = res.skipped.length ? ` (${res.skipped.length} over 15 MB skipped)` : '';
        onNotify(n ? `Added ${n} photo${n === 1 ? '' : 's'} to ${p.name}${skipped}` : `Nothing uploaded${skipped}`);
      } catch (e) {
        onNotify(errText(e, 'Could not upload the photos'));
        placesApi.get(p.id).then((r) => upsert(r.place)).catch(() => undefined);
      } finally {
        for (const src of previews) URL.revokeObjectURL(src);
        uploading.current.delete(p.id);
        setUploads((u) => {
          const next = { ...u };
          delete next[p.id];
          return next;
        });
      }
    },
    [upsert, onNotify],
  );

  const q = query.trim().toLowerCase();
  const visible = useMemo(() => {
    const status = tab === 'all' || tab === 'order_again' ? null : tab;
    return sortPlaces(
      places.filter((p) => (!status || p.status === status) && (person === 'all' || p.added_by === person) && matchesSearch(p, q)),
      sort,
    );
  }, [places, tab, person, q, sort]);

  // Canvas spots for every place (not just the visible ones) so filtering never shuffles the board.
  const layout = useMemo(
    () =>
      boardLayout(
        places.map((p) => ({
          id: p.id,
          kind: p.status === 'visited' ? ('polaroid' as const) : ('ticket' as const),
          saved: p.board_x != null && p.board_y != null ? { x: p.board_x, y: p.board_y } : null,
        })),
      ),
    [places],
  );
  const clearFocus = useCallback(() => setFocusId(null), []);

  const visibleDishes = useMemo(
    () =>
      dishes.filter(
        (d) =>
          (person === 'all' || d.loved_by === person) &&
          (!q || [d.name, d.place_name, d.area, d.note].filter(Boolean).join(' ').toLowerCase().includes(q)),
      ),
    [dishes, person, q],
  );

  const counts = useMemo(() => {
    const scoped = places.filter((p) => (person === 'all' || p.added_by === person) && matchesSearch(p, q));
    let loved = 0;
    for (const p of places) for (const i of p.items) if (i.verdict === 'loved') loved++;
    return {
      want_to_go: scoped.filter((p) => p.status === 'want_to_go').length,
      visited: scoped.filter((p) => p.status === 'visited').length,
      all: scoped.length,
      loved,
      ayush: places.filter((p) => p.added_by === 'ayush').length,
      amrita: places.filter((p) => p.added_by === 'amrita').length,
    };
  }, [places, person, q]);

  const openPlaceObj = openId != null ? places.find((p) => p.id === openId) || null : null;
  const total = places.length;
  const filtersActive = person !== 'all' || Boolean(q);

  const renderCard = (p: Place) =>
    p.status === 'visited' ? (
      <PolaroidCard key={p.id} place={p} me={me} upload={uploads[p.id]} onOpen={openPlace} onRate={rate} onPin={togglePin} onUpload={uploadPhotos} />
    ) : (
      <TicketCard key={p.id} place={p} onOpen={openPlace} onWent={markVisited} />
    );

  const tabs: [BoardTab, string, number | null][] = [
    ['want_to_go', 'Want to go', counts.want_to_go],
    ['visited', 'Visited', counts.visited],
    ['all', 'All', counts.all],
    ['order_again', 'Order Again', counts.loved],
    ['trips', 'Trips', tripCount],
  ];

  const changeTab = (id: BoardTab) => {
    setTab(id);
    if (id === 'visited' && sort === 'recent') setSort('visited');
    if (id !== 'visited' && sort === 'visited') setSort('recent');
  };

  const clearFilters = () => {
    setPerson('all');
    setQuery('');
  };

  // Error / loading / nothing-to-show, shared by the grid and the canvas (where it floats over the paper).
  const boardMessage =
    loadError && !total ? (
      <div className="tft-empty" role="alert">
        <p>{loadError}</p>
        <button type="button" className="tft-btn tft-btn-ink" onClick={() => void load()}>
          Try again
        </button>
      </div>
    ) : loading && !total ? null : visible.length === 0 ? (
      <div className="tft-empty">
        {total === 0 ? (
          <>
            <p className="tft-empty-title">An empty table, for now</p>
            <p>Paste an Instagram Reel or a Google Maps link anywhere on this page, or just write a name above.</p>
          </>
        ) : (
          <>
            <p className="tft-empty-title">
              {tab === 'visited' ? 'No polaroids here yet' : tab === 'want_to_go' ? 'No tickets here' : 'No matches'}
            </p>
            {tab === 'visited' && !filtersActive && <p>Tap “We went!” on a ticket once you’ve been.</p>}
            {filtersActive && (
              <button type="button" className="tft-btn tft-btn-quiet" onClick={clearFilters}>
                Clear filters
              </button>
            )}
          </>
        )}
      </div>
    ) : null;

  const skeletons = (
    <div className="tft-grid" aria-busy="true">
      {[0, 1, 2, 3].map((i) => (
        <CardSkeleton key={i} i={i} />
      ))}
    </div>
  );

  const themeButton = (
    <button
      type="button"
      className="tft-icon-btn tft-theme-btn"
      onClick={() => setDark((d) => !d)}
      aria-pressed={dark}
      aria-label={dark ? 'Switch to light paper' : 'Switch to dark paper'}
      title={dark ? 'Light paper' : 'Dark paper'}
    >
      {dark ? <Sun size={17} /> : <Moon size={17} />}
    </button>
  );

  const sub = loadError
    ? 'offline · showing what we had'
    : loading && !total
      ? 'opening the logbook…'
      : `${counts.ayush + counts.amrita} places · ${places.filter((p) => p.status === 'visited').length} visited · ${counts.loved} dishes loved`;

  let content: React.ReactNode;
  if (trips) {
    content = (
      <TripsBoard me={me} isAdmin={isAdmin} person={person} query={query} onNotify={onNotify} onCount={setTripCount} view={view} onView={setView} />
    );
  } else if (tab === 'order_again') {
    content = (
      <OrderAgain
        dishes={visibleDishes}
        loading={dishesLoading}
        error={dishesError}
        grouped={grouped}
        onOpen={(id) => openPlace(id)}
        onRetry={() => setDishVersion((v) => v + 1)}
      />
    );
  } else if (isCanvas) {
    content = (
      <BoardCanvas
        places={visible}
        layout={layout}
        sizeOf={placeSize}
        renderCard={renderCard}
        onMove={moveCard}
        onOpen={openPlace}
        onView={setView}
        paused={openPlaceObj != null}
        fitKey={`${tab}|${person}|${q}`}
        focusId={focusId}
        onFocused={clearFocus}
        overlay={boardMessage || (loading && !total ? skeletons : null)}
      />
    );
  } else if (boardMessage) {
    content = boardMessage;
  } else if (loading && !total) {
    content = skeletons;
  } else if (grouped) {
    content = groupByArea(visible).map((g) => (
      <section key={g.area} className="tft-group" aria-label={g.area}>
        <h2 className="tft-group-label">
          {g.area} <span>{g.items.length}</span>
        </h2>
        <div className="tft-grid">{g.items.map(renderCard)}</div>
      </section>
    ));
  } else {
    content = <div className="tft-grid">{visible.map(renderCard)}</div>;
  }

  return (
    <div
      ref={rootRef}
      className={`places-board-root ${dark ? 'is-dark' : ''} ${isCanvas ? 'is-canvas' : ''} ${tab === 'order_again' ? 'is-dotted' : ''}`}
    >
      <BoardDefs />
      <div className="tft-board">
        <div className="tft-chrome">
          <div className="tft-chrome-top" hidden={headerHidden}>
            <header className="tft-masthead">
              <div className="tft-masthead-brand">
                <div className="tft-masthead-names" aria-label="Ayush and Amrita">
                  <span className="tft-ink tft-ink-ayush">Ayush</span>
                  <span className="tft-amp">&amp;</span>
                  <span className="tft-ink tft-ink-amrita">Amrita</span>
                </div>
                <h1 className="tft-title">
                  Table for Two <CoffeeCups size={34} />
                </h1>
              </div>
              <p className="tft-masthead-sub">{sub}</p>
              <span className="tft-grow" />
              <div className="tft-masthead-tools">
                {themeButton}
                <button
                  type="button"
                  className="tft-icon-btn"
                  onClick={() => setCollapsed(true)}
                  aria-label="Collapse the header"
                  title="Collapse the header"
                  aria-expanded
                >
                  <ChevronUp size={18} />
                </button>
              </div>
            </header>

            {!trips && <QuickAdd
              me={me}
              isAdmin={isAdmin}
              areas={areas}
              pasteAnywhere={openPlaceObj == null}
              onNotify={onNotify}
              onBusyChange={setCaptureBusy}
              onCreated={(p) => {
                upsert(p);
                if (tab !== 'all' && tab !== p.status) setTab(p.status);
                if (view === 'canvas') setFocusId(p.id);
              }}
            />}
          </div>

          <nav ref={tabsRef} className="tft-tabs" role="tablist" aria-label="Board">
            {tabs.map(([id, label, n]) => (
              <button
                key={id}
                type="button"
                role="tab"
                aria-selected={tab === id}
                className={`tft-tab tft-tab-${id} ${tab === id ? 'is-on' : ''}`}
                onClick={() => changeTab(id)}
              >
                {id === 'order_again' && <Heart size={13} fill="currentColor" aria-hidden className="tft-tab-heart" />}
                {id === 'trips' && <Plane size={13} aria-hidden className="tft-tab-glyph" />}
                <span className="tft-tab-label">{label}</span>
                {n != null && <span className="tft-tab-count">{n}</span>}
              </button>
            ))}
          </nav>

          <div className="tft-toolbar">
            <div className="tft-pills" role="group" aria-label="Whose">
              <button type="button" className={`tft-pill ${person === 'all' ? 'is-on' : ''}`} aria-pressed={person === 'all'} onClick={() => setPerson('all')}>
                Both
              </button>
              {PEOPLE.map((p) => (
                <button
                  key={p.id}
                  type="button"
                  className={`tft-pill tft-pill-${p.id} ${person === p.id ? 'is-on' : ''}`}
                  aria-pressed={person === p.id}
                  onClick={() => setPerson(person === p.id ? 'all' : p.id)}
                >
                  <span className={`tft-ink tft-ink-${p.id}`}>{p.name}</span>
                </button>
              ))}
            </div>
            <label className="tft-search">
              <Search size={15} aria-hidden />
              <input value={query} onChange={(e) => setQuery(e.target.value)} placeholder={trips ? 'search trips, tickets, notes' : 'search places, dishes, notes'} aria-label="Search" type="search" />
            </label>
            <span className="tft-grow" />
            {!isCanvas && !trips && (
              <button type="button" className={`tft-pill tft-pill-toggle ${grouped ? 'is-on' : ''}`} aria-pressed={grouped} onClick={() => setGrouped((g) => !g)} title="Group by neighbourhood">
                <MapIcon size={14} /> Neighbourhood
              </button>
            )}
            {!isCanvas && tab !== 'order_again' && !trips && (
              <select className="tft-sort" value={sort} onChange={(e) => setSort(e.target.value as PlaceSort)} aria-label="Sort">
                <option value="recent">Newest</option>
                <option value="rating">Top rated</option>
                <option value="visited">Last visited</option>
                <option value="name">A–Z</option>
              </select>
            )}
            {headerHidden && (
              <div className="tft-toolbar-tools">
                {themeButton}
                <button type="button" className="tft-icon-btn" onClick={() => setCollapsed(false)} aria-label="Show the header" title="Show the header" aria-expanded={false}>
                  <ChevronDown size={18} />
                </button>
              </div>
            )}
          </div>
        </div>

        {content}
      </div>

      {!isCanvas && tab !== 'order_again' && <ViewToggle view="grid" onView={setView} className="tft-view-float" />}

      {openPlaceObj && (
        <PlaceSpread
          key={openPlaceObj.id}
          place={openPlaceObj}
          me={me}
          isAdmin={isAdmin}
          upload={uploads[openPlaceObj.id]}
          onClose={closeSpread}
          onPlace={upsert}
          onRate={rate}
          onPin={togglePin}
          onUpload={uploadPhotos}
          onNotify={onNotify}
          onDeleted={(id) => {
            setPlaces((list) => list.filter((x) => x.id !== id));
            setDishVersion((v) => v + 1);
            openPlace(null);
          }}
        />
      )}
    </div>
  );
}
