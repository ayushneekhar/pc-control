import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  Bookmark,
  ChevronLeft,
  ChevronRight,
  CloudDownload,
  CloudUpload,
  Info,
  MonitorPlay,
  RefreshCw,
  Search,
  Shuffle,
  Star,
  Tv,
  X,
} from 'lucide-react';
import { api } from '../lib/api';
import {
  formatBytes,
  formatVote,
  RESUME_THRESHOLD_TICKS,
  statusPillMeta,
} from '../lib/format';
import type { ProjectorState } from '../hooks/useProjector';
import type { SpaceState } from '../hooks/useSpace';
import type {
  SeerrItem,
  WatchDiscoverResponse,
  WatchHomeResponse,
  WatchItem,
} from '../types/api';
import { AuthImage } from '../components/AuthImage';
import { ContinueCard, PosterCard } from '../components/MediaCard';
import { Rail } from '../components/Rail';
import type { DetailTarget } from '../components/ItemDetailModal';
import type { WebPlayerTarget } from '../components/WebVideoPlayer';

interface WatchPageProps {
  projector: ProjectorState;
  space: SpaceState;
  onOpenDetail: (target: DetailTarget) => void;
  onPlayHere: (target: WebPlayerTarget) => void;
  onNotify: (msg: string) => void;
}

type WatchSubView = 'home' | 'library' | 'watchlist';

export const WatchPage: React.FC<WatchPageProps> = ({
  projector,
  space,
  onOpenDetail,
  onPlayHere,
  onNotify,
}) => {
  const [subView, setSubView] = useState<WatchSubView>('home');
  const [home, setHome] = useState<WatchHomeResponse | null>(null);
  const [homeLoading, setHomeLoading] = useState(true);
  const [homeError, setHomeError] = useState<string | null>(null);
  const [heroIdx, setHeroIdx] = useState(0);

  // Instant search
  const [searchQuery, setSearchQuery] = useState('');
  const [searchFilter, setSearchFilter] = useState<'all' | 'movie' | 'tv'>('all');
  const [searchResults, setSearchResults] = useState<SeerrItem[]>([]);
  const [searching, setSearching] = useState(false);

  // Library browse state
  const [libType, setLibType] = useState<'all' | 'movie' | 'tv'>('all');
  const [libSort, setLibSort] = useState<'recent' | 'title' | 'rating'>('recent');
  const [libData, setLibData] = useState<WatchDiscoverResponse | null>(null);
  const [libLoading, setLibLoading] = useState(false);
  const [libPage, setLibPage] = useState(1);

  // My List state
  const [watchlistItems, setWatchlistItems] = useState<WatchItem[]>([]);
  const [watchlistLoading, setWatchlistLoading] = useState(false);

  // Action busy states
  const [busyTvKey, setBusyTvKey] = useState<string | null>(null);
  const [surpriseBusy, setSurpriseBusy] = useState(false);

  const homeRequest = useRef<AbortController | null>(null);
  const libraryRequest = useRef<AbortController | null>(null);

  const loadHome = useCallback(async (forceRefresh = false) => {
    homeRequest.current?.abort();
    const request = new AbortController();
    homeRequest.current = request;
    setHomeLoading(true);
    setHomeError(null);
    try {
      const res = await api.getWatchHome(forceRefresh, request.signal);
      if (request.signal.aborted) return;
      setHome(res);
      setHeroIdx(0);
    } catch (err) {
      if (request.signal.aborted) return;
      setHomeError(err instanceof Error ? err.message : 'Failed to load Watch home');
    } finally {
      if (!request.signal.aborted) setHomeLoading(false);
    }
  }, []);

  useEffect(() => {
    void loadHome(false);
    return () => homeRequest.current?.abort();
  }, [loadHome]);

  // Debounced instant search
  useEffect(() => {
    const q = searchQuery.trim();
    if (!q) {
      setSearchResults([]);
      setSearching(false);
      return;
    }
    const controller = new AbortController();
    setSearching(true);
    const timer = window.setTimeout(() => {
      void api
        .searchSeerr(q, controller.signal)
        .then((res) => {
          if (!controller.signal.aborted) {
            setSearchResults((res.results || []).filter((r) => r.mediaType === 'movie' || r.mediaType === 'tv'));
          }
        })
        .catch(() => {
          if (!controller.signal.aborted) setSearchResults([]);
        })
        .finally(() => {
          if (!controller.signal.aborted) setSearching(false);
        });
    }, 260);
    return () => {
      window.clearTimeout(timer);
      controller.abort();
    };
  }, [searchQuery]);

  // Load library browse
  const loadLibrary = useCallback(
    async (page = 1, append = false) => {
      libraryRequest.current?.abort();
      const request = new AbortController();
      libraryRequest.current = request;
      setLibLoading(true);
      try {
        const res = await api.getWatchDiscover({
          category: 'library',
          mediaType: libType === 'all' ? null : libType,
          sort: libSort,
          page,
        }, request.signal);
        if (request.signal.aborted) return;
        setLibData((prev) =>
          append && prev
            ? { ...res, items: [...prev.items, ...res.items] }
            : res,
        );
        setLibPage(page);
      } catch (err) {
        if (!request.signal.aborted) onNotify(err instanceof Error ? err.message : 'Failed to load library');
      } finally {
        if (!request.signal.aborted) setLibLoading(false);
      }
    },
    [libType, libSort, onNotify],
  );

  useEffect(() => {
    if (subView === 'library') {
      void loadLibrary(1, false);
      return () => libraryRequest.current?.abort();
    }
  }, [subView, loadLibrary]);

  // Load My List
  useEffect(() => {
    if (subView !== 'watchlist') return;
    const request = new AbortController();
    setWatchlistLoading(true);
    void api
      .getWatchDiscover({ category: 'watchlist' }, request.signal)
      .then((res) => {
        if (!request.signal.aborted) setWatchlistItems(res.items || []);
      })
      .catch(() => {
        if (!request.signal.aborted) onNotify('Unable to refresh My List');
      })
      .finally(() => {
        if (!request.signal.aborted) setWatchlistLoading(false);
      });
    return () => request.abort();
  }, [subView, onNotify]);

  const heroItems = useMemo(() => {
    if (!home) return [];
    if (home.heroItems && home.heroItems.length > 0) return home.heroItems;
    return home.hero ? [home.hero] : [];
  }, [home]);

  const activeHero = heroItems[heroIdx % Math.max(1, heroItems.length)] || null;

  const heroLocal = useMemo(
    () => (activeHero ? space.findLocalForItem(activeHero.id, activeHero.mediaType) : []),
    [space.findLocalForItem, activeHero],
  );
  const heroDrive = useMemo(
    () => (activeHero ? space.findDriveForItem(activeHero.id, activeHero.mediaType) : []),
    [space.findDriveForItem, activeHero],
  );
  const heroActiveJob = useMemo(
    () => space.findActiveJobForCandidates(heroLocal, heroDrive),
    [space.findActiveJobForCandidates, heroLocal, heroDrive],
  );

  const continueWatching = useMemo(
    () => (home?.continueWatching || []).filter((c) => !c.isNextUp),
    [home?.continueWatching],
  );
  const nextUp = useMemo(
    () => (home?.continueWatching || []).filter((c) => c.isNextUp),
    [home?.continueWatching],
  );

  const handlePlayHeroProjector = async (hero: WatchItem) => {
    const key = `hero:${hero.id}`;
    setBusyTvKey(key);
    try {
      const jfId = hero.resumeJellyfinItemId || hero.jellyfinItemId || undefined;
      const resumeTicks = (hero.positionTicks || 0) > RESUME_THRESHOLD_TICKS ? hero.positionTicks : undefined;
      const res = await projector.playOnProjector({
        jellyfinItemId: jfId,
        tmdbId: hero.id,
        mediaType: hero.resumeJellyfinItemId && hero.mediaType === 'tv' ? 'episode' : hero.mediaType === 'tv' ? 'tv' : 'movie',
        title: hero.title,
        startPositionTicks: resumeTicks,
      });
      onNotify(
        res.wokeProjector
          ? `Woke ${projector.projectorName} & playing ${hero.title}`
          : `Playing ${hero.title} on ${res.device || projector.projectorName}`,
      );
    } catch (err) {
      onNotify(err instanceof Error ? err.message : 'Failed to start on projector');
    } finally {
      setBusyTvKey(null);
    }
  };

  const handlePlayContinueProjector = async (item: NonNullable<WatchHomeResponse['continueWatching']>[number]) => {
    const key = `cw:${item.jellyfinItemId}`;
    setBusyTvKey(key);
    try {
      const resumeTicks = !item.isNextUp && item.positionTicks > RESUME_THRESHOLD_TICKS ? item.positionTicks : undefined;
      const res = await projector.playOnProjector({
        jellyfinItemId: item.jellyfinItemId,
        tmdbId: item.id,
        mediaType: item.mediaType === 'tv' ? 'episode' : 'movie',
        title: item.title,
        startPositionTicks: resumeTicks,
      });
      onNotify(`Playing ${item.title} on ${res.device || projector.projectorName}`);
    } catch (err) {
      onNotify(err instanceof Error ? err.message : 'Play on projector failed');
    } finally {
      setBusyTvKey(null);
    }
  };

  const handleSurpriseMe = async () => {
    setSurpriseBusy(true);
    try {
      const res = await api.getSurprise();
      if (res.item) {
        onOpenDetail({
          id: res.item.id,
          mediaType: res.item.mediaType === 'tv' ? 'tv' : 'movie',
          seedTitle: res.item.title,
          seedPoster: res.item.poster,
          seedBackdrop: res.item.backdrop,
        });
      } else {
        onNotify('No unwatched movies available');
      }
    } catch (err) {
      onNotify(err instanceof Error ? err.message : 'Surprise lookup failed');
    } finally {
      setSurpriseBusy(false);
    }
  };

  const handleToggleHeroWatchlist = async (hero: WatchItem) => {
    try {
      const res = await api.toggleWatchlist({
        id: hero.id,
        mediaType: hero.mediaType,
        action: 'toggle',
        title: hero.title,
        year: hero.year,
        poster: hero.poster,
        backdrop: hero.backdrop,
      });
      setHome((prev) =>
        prev
          ? {
              ...prev,
              heroItems: (prev.heroItems || []).map((h) =>
                h.id === hero.id && h.mediaType === hero.mediaType
                  ? { ...h, inWatchlist: res.inWatchlist }
                  : h,
              ),
              hero:
                prev.hero && prev.hero.id === hero.id
                  ? { ...prev.hero, inWatchlist: res.inWatchlist }
                  : prev.hero,
            }
          : prev,
      );
      onNotify(res.inWatchlist ? 'Added to My List' : 'Removed from My List');
    } catch (err) {
      onNotify(err instanceof Error ? err.message : 'Watchlist update failed');
    }
  };

  const filteredSearch = useMemo(() => {
    if (searchFilter === 'all') return searchResults;
    return searchResults.filter((r) => r.mediaType === searchFilter);
  }, [searchResults, searchFilter]);

  const isSearchingNow = searchQuery.trim().length > 0;

  return (
    <div className="watch-page">
      {/* Top bar */}
      <header className="watch-topbar">
        <div className="watch-heading">
          <div className="status-line tabular">
            <span className={`dot ${projector.isProjectorOn ? 'dot-ok' : 'dot-faint'}`} />
            <span className="truncate">
              {projector.projectorName} · {projector.isProjectorOn ? 'On' : 'Standby'}
              {home?.libraryCount ? ` · ${home.libraryCount} in library` : ''}
            </span>
          </div>
          <h1 className="page-title">Watch</h1>
        </div>

        <div className="watch-search input-wrap">
          <Search size={16} className="input-icon" />
          <input
            type="search"
            className="input input-with-icon"
            placeholder="Search movies and shows"
            value={searchQuery}
            onChange={(e) => setSearchQuery(e.target.value)}
            aria-label="Search movies and shows"
          />
          {searchQuery && (
            <button
              type="button"
              className="watch-search-clear"
              onClick={() => setSearchQuery('')}
              aria-label="Clear search"
            >
              <X size={15} />
            </button>
          )}
        </div>

        <div className="watch-controls">
          <div className="segmented watch-tabs" role="tablist" aria-label="Watch sections">
            {(
              [
                ['home', 'Home'],
                ['library', 'Library'],
                ['watchlist', 'My List'],
              ] as const
            ).map(([v, label]) => (
              <button
                key={v}
                type="button"
                role="tab"
                aria-selected={subView === v && !isSearchingNow}
                className={`segmented-btn ${subView === v && !isSearchingNow ? 'active' : ''}`}
                onClick={() => {
                  setSubView(v);
                  setSearchQuery('');
                }}
              >
                {label}
              </button>
            ))}
          </div>

          <button
            type="button"
            className="btn btn-subtle btn-sm watch-surprise"
            disabled={surpriseBusy}
            onClick={() => void handleSurpriseMe()}
            title="Pick a random unwatched movie from library"
          >
            {surpriseBusy ? <span className="spinner" style={{ width: 14, height: 14 }} /> : <Shuffle size={15} />}
            <span>Surprise</span>
          </button>

          <button
            type="button"
            className="btn-icon watch-refresh"
            onClick={() => void loadHome(true)}
            disabled={homeLoading}
            title="Refresh"
            aria-label="Refresh Watch home"
          >
            <RefreshCw size={15} className={homeLoading && home ? 'spin' : ''} />
          </button>
        </div>
      </header>

      {/* Instant Search Results View */}
      {isSearchingNow ? (
        <div className="col watch-body" style={{ gap: 14 }}>
          <div className="row-between">
            <span className="section-label tabular">
              {searching ? 'Searching…' : `${filteredSearch.length} results for "${searchQuery.trim()}"`}
            </span>
            <div className="segmented">
              {(['all', 'movie', 'tv'] as const).map((f) => (
                <button
                  key={f}
                  type="button"
                  className={`segmented-btn ${searchFilter === f ? 'active' : ''}`}
                  style={{ height: 30, padding: '0 10px', fontSize: 12 }}
                  onClick={() => setSearchFilter(f)}
                >
                  {f === 'all' ? 'All' : f === 'movie' ? 'Movies' : 'TV'}
                </button>
              ))}
            </div>
          </div>

          {searching ? (
            <div className="row text-dim" style={{ padding: 24 }}>
              <span className="spinner" />
              <span>Searching catalog…</span>
            </div>
          ) : filteredSearch.length === 0 ? (
            <div className="card card-pad text-dim">No matching movies or TV shows found.</div>
          ) : (
            <div className="poster-grid">
              {filteredSearch.map((it) => (
                <PosterCard
                  key={`${it.mediaType}-${it.id}`}
                  title={it.title}
                  year={it.year}
                  mediaType={it.mediaType}
                  poster={it.poster}
                  voteAverage={it.voteAverage}
                  status={it.status}
                  played={it.played}
                  onClick={() =>
                    onOpenDetail({
                      id: it.id,
                      mediaType: it.mediaType === 'tv' ? 'tv' : 'movie',
                      seedTitle: it.title,
                      seedPoster: it.poster,
                      seedBackdrop: it.backdrop,
                    })
                  }
                />
              ))}
            </div>
          )}
        </div>
      ) : subView === 'library' ? (
        /* Library Browse View */
        <div className="col watch-body watch-library" style={{ gap: 14 }}>
          <div className="row-between" style={{ flexWrap: 'wrap' }}>
            <div className="segmented">
              {(['all', 'movie', 'tv'] as const).map((t) => (
                <button
                  key={t}
                  type="button"
                  className={`segmented-btn ${libType === t ? 'active' : ''}`}
                  onClick={() => setLibType(t)}
                >
                  {t === 'all' ? 'All' : t === 'movie' ? 'Movies' : 'TV Shows'}
                </button>
              ))}
            </div>
            <div className="segmented">
              {(
                [
                  ['recent', 'Recent'],
                  ['title', 'Title'],
                  ['rating', 'Top rated'],
                ] as const
              ).map(([s, label]) => (
                <button
                  key={s}
                  type="button"
                  className={`segmented-btn ${libSort === s ? 'active' : ''}`}
                  onClick={() => setLibSort(s)}
                >
                  {label}
                </button>
              ))}
            </div>
          </div>

          {libLoading && !libData ? (
            <div className="row text-dim" style={{ padding: 24 }}>
              <span className="spinner" />
              <span>Loading library…</span>
            </div>
          ) : (
            <>
              <div className="section-label tabular">
                {libData?.totalResults ?? 0} titles in Jellyfin library
              </div>
              <div className="poster-grid">
                {(libData?.items || []).map((it) => (
                  <PosterCard
                    key={`${it.mediaType}-${it.id}-${it.jellyfinItemId || ''}`}
                    title={it.title}
                    year={it.year}
                    mediaType={it.mediaType}
                    poster={it.poster}
                    voteAverage={it.voteAverage}
                    status={it.status}
                    played={it.played}
                    onClick={() =>
                      onOpenDetail({
                        id: it.id,
                        mediaType: it.mediaType === 'tv' ? 'tv' : 'movie',
                        seedTitle: it.title,
                        seedPoster: it.poster,
                        seedBackdrop: it.backdrop,
                      })
                    }
                  />
                ))}
              </div>
              {libData && libPage < libData.totalPages && (
                <div style={{ display: 'flex', justifyContent: 'center', marginTop: 12 }}>
                  <button
                    type="button"
                    className="btn btn-subtle"
                    disabled={libLoading}
                    onClick={() => void loadLibrary(libPage + 1, true)}
                  >
                    {libLoading ? <span className="spinner" /> : null}
                    <span>Load more</span>
                  </button>
                </div>
              )}
            </>
          )}
        </div>
      ) : subView === 'watchlist' ? (
        /* My List View */
        <div className="col watch-body" style={{ gap: 14 }}>
          <div className="section-label tabular">My List · {watchlistItems.length} saved</div>
          {watchlistLoading ? (
            <div className="row text-dim" style={{ padding: 24 }}>
              <span className="spinner" />
              <span>Loading My List…</span>
            </div>
          ) : watchlistItems.length === 0 ? (
            <div className="card card-pad text-dim">
              Your list is empty. Tap My List on any movie or TV show to save it here.
            </div>
          ) : (
            <div className="poster-grid">
              {watchlistItems.map((it) => (
                <PosterCard
                  key={`${it.mediaType}-${it.id}`}
                  title={it.title}
                  year={it.year}
                  mediaType={it.mediaType}
                  poster={it.poster}
                  voteAverage={it.voteAverage}
                  status={it.status}
                  played={it.played}
                  onClick={() =>
                    onOpenDetail({
                      id: it.id,
                      mediaType: it.mediaType === 'tv' ? 'tv' : 'movie',
                      seedTitle: it.title,
                      seedPoster: it.poster,
                      seedBackdrop: it.backdrop,
                    })
                  }
                />
              ))}
            </div>
          )}
        </div>
      ) : (
        /* Watch Home View */
        <div className="watch-home">
          {homeError && (
            <div className="banner banner-bad">
              <span>{homeError}</span>
              <button type="button" className="btn btn-subtle btn-xs" onClick={() => void loadHome(true)}>
                Retry
              </button>
            </div>
          )}

          {homeLoading && !home ? (
            <div className="row text-dim" style={{ padding: 36, justifyContent: 'center' }}>
              <span className="spinner" />
              <span>Loading Watch home…</span>
            </div>
          ) : (
            <>
              {/* Cinematic hero */}
              {activeHero && (
                <section className="watch-hero" aria-label="Featured title" aria-roledescription="carousel">
                  <div className="watch-hero-media" key={`${activeHero.mediaType}-${activeHero.id}`}>
                    <AuthImage
                      loading="eager"
                      src={activeHero.backdrop || activeHero.poster}
                      alt=""
                      fallback={<div className="watch-hero-fallback" />}
                    />
                  </div>
                  <div className="watch-hero-scrim" aria-hidden="true" />

                  <div className="watch-hero-content">
                    {activeHero.logoUrl ? (
                      <h2 className="watch-hero-logo">
                        <AuthImage
                          src={activeHero.logoUrl}
                          alt={activeHero.title}
                          fallback={<span className="watch-hero-title">{activeHero.title}</span>}
                        />
                      </h2>
                    ) : (
                      <h2 className="watch-hero-title">{activeHero.title}</h2>
                    )}

                    <div className="watch-hero-meta tabular">
                      <span>{activeHero.mediaType === 'tv' ? 'Series' : 'Movie'}</span>
                      {activeHero.year && <span>{activeHero.year}</span>}
                      {formatVote(activeHero.voteAverage) && (
                        <span className="row" style={{ gap: 4 }}>
                          <Star size={12} fill="currentColor" />
                          {formatVote(activeHero.voteAverage)}
                        </span>
                      )}
                      {activeHero.genres && activeHero.genres.length > 0 && (
                        <span>{activeHero.genres.slice(0, 3).join(', ')}</span>
                      )}
                      {activeHero.resumeEpisodeLabel && <span>{activeHero.resumeEpisodeLabel}</span>}
                      {(() => {
                        const p = statusPillMeta(activeHero.status);
                        if (!p || activeHero.status === 'available') return null;
                        return (
                          <span className="row" style={{ gap: 6 }}>
                            <span
                              className={`dot ${
                                p.tone === 'warn' ? 'dot-warn' : p.tone === 'bad' ? 'dot-bad' : p.tone === 'ok' ? 'dot-ok' : 'dot-faint'
                              }`}
                            />
                            {p.label}
                          </span>
                        );
                      })()}
                      {heroActiveJob && (
                        <span className="text-warn">
                          {heroActiveJob.op === 'restore' ? 'Restoring' : 'Offloading'}{' '}
                          {Math.round(heroActiveJob.pct || 0)}%
                        </span>
                      )}
                    </div>

                    {activeHero.overview && <p className="watch-hero-overview">{activeHero.overview}</p>}

                    <div className="watch-hero-actions">
                      {(activeHero.status === 'available' || activeHero.status === 'partial') && (
                        <>
                          <button
                            type="button"
                            className="btn btn-primary"
                            disabled={busyTvKey === `hero:${activeHero.id}`}
                            onClick={() => void handlePlayHeroProjector(activeHero)}
                          >
                            {busyTvKey === `hero:${activeHero.id}` ? (
                              <span className="spinner" style={{ borderTopColor: '#000' }} />
                            ) : (
                              <Tv size={16} />
                            )}
                            <span>
                              {(activeHero.positionTicks || 0) > RESUME_THRESHOLD_TICKS
                                ? `Resume on ${projector.projectorName}`
                                : `Play on ${projector.projectorName}`}
                            </span>
                          </button>

                          <button
                            type="button"
                            className="btn btn-glass"
                            onClick={() =>
                              onPlayHere({
                                jellyfinItemId: activeHero.resumeJellyfinItemId || activeHero.jellyfinItemId,
                                tmdbId: activeHero.id,
                                mediaType:
                                  activeHero.resumeJellyfinItemId && activeHero.mediaType === 'tv'
                                    ? 'episode'
                                    : activeHero.mediaType,
                                title: activeHero.title,
                                startPositionTicks: activeHero.positionTicks,
                              })
                            }
                          >
                            <MonitorPlay size={16} />
                            <span>Play here</span>
                          </button>
                        </>
                      )}

                      <button
                        type="button"
                        className="btn btn-glass"
                        onClick={() =>
                          onOpenDetail({
                            id: activeHero.id,
                            mediaType: activeHero.mediaType === 'tv' ? 'tv' : 'movie',
                            seedTitle: activeHero.title,
                            seedPoster: activeHero.poster,
                            seedBackdrop: activeHero.backdrop,
                          })
                        }
                      >
                        <Info size={16} />
                        <span>Details</span>
                      </button>

                      <button
                        type="button"
                        className="btn btn-glass btn-glass-icon"
                        onClick={() => void handleToggleHeroWatchlist(activeHero)}
                        title={activeHero.inWatchlist ? 'Remove from My List' : 'Add to My List'}
                        aria-label={activeHero.inWatchlist ? 'Remove from My List' : 'Add to My List'}
                        aria-pressed={Boolean(activeHero.inWatchlist)}
                      >
                        <Bookmark size={16} fill={activeHero.inWatchlist ? 'currentColor' : 'none'} />
                      </button>

                      {/* 1-click Offload / Restore */}
                      {!heroActiveJob && heroDrive.length > 0 && (
                        <button
                          type="button"
                          className="btn btn-glass btn-glass-icon"
                          disabled={space.busyAction}
                          onClick={() => void space.restoreRelPaths(heroDrive.map((d) => d.rel_path))}
                          title="Restore from Google Drive"
                          aria-label="Restore from Google Drive"
                        >
                          <CloudDownload size={16} className="text-warn" />
                        </button>
                      )}
                      {!heroActiveJob && heroLocal.length > 0 && (
                        <button
                          type="button"
                          className="btn btn-glass btn-glass-icon"
                          disabled={space.busyAction}
                          onClick={() => void space.offloadItems(heroLocal)}
                          title={`Offload ${formatBytes(heroLocal.reduce((s, c) => s + c.size_bytes, 0))} to Google Drive`}
                          aria-label="Offload to Google Drive"
                        >
                          <CloudUpload size={16} />
                        </button>
                      )}
                    </div>
                  </div>

                  {heroItems.length > 1 && (
                    <div className="watch-hero-carousel">
                      <div className="watch-hero-dots tabular" aria-label="Featured titles">
                        {heroItems.map((h, i) => (
                          <button
                            key={`${h.mediaType}-${h.id}`}
                            type="button"
                            className={`watch-hero-dot ${i === heroIdx ? 'active' : ''}`}
                            onClick={() => setHeroIdx(i)}
                            aria-label={`Show ${h.title}`}
                            aria-current={i === heroIdx}
                          />
                        ))}
                      </div>
                      <button
                        type="button"
                        className="watch-hero-arrow"
                        onClick={() => setHeroIdx((i) => (i - 1 + heroItems.length) % heroItems.length)}
                        aria-label="Previous featured title"
                      >
                        <ChevronLeft size={18} />
                      </button>
                      <button
                        type="button"
                        className="watch-hero-arrow"
                        onClick={() => setHeroIdx((i) => (i + 1) % heroItems.length)}
                        aria-label="Next featured title"
                      >
                        <ChevronRight size={18} />
                      </button>
                    </div>
                  )}
                </section>
              )}

              {continueWatching.length > 0 && (
                <Rail title="Continue watching" variant="still" meta={continueWatching.length}>
                  {continueWatching.map((cw) => (
                    <ContinueCard
                      key={cw.jellyfinItemId}
                      item={cw}
                      projectorName={projector.projectorName}
                      busyProjector={busyTvKey === `cw:${cw.jellyfinItemId}`}
                      onPlayProjector={() => void handlePlayContinueProjector(cw)}
                      onPlayHere={() =>
                        onPlayHere({
                          jellyfinItemId: cw.jellyfinItemId,
                          tmdbId: cw.id,
                          mediaType: cw.mediaType === 'tv' ? 'episode' : 'movie',
                          title: cw.title,
                          startPositionTicks: cw.positionTicks,
                        })
                      }
                      onOpenDetail={() =>
                        onOpenDetail({
                          id: cw.id,
                          mediaType: cw.mediaType === 'tv' ? 'tv' : 'movie',
                          seedTitle: cw.title,
                          seedPoster: cw.poster,
                          seedBackdrop: cw.backdrop,
                        })
                      }
                    />
                  ))}
                </Rail>
              )}

              {nextUp.length > 0 && (
                <Rail title="Next up" variant="still" meta={nextUp.length}>
                  {nextUp.map((nu) => (
                    <ContinueCard
                      key={nu.jellyfinItemId}
                      item={nu}
                      projectorName={projector.projectorName}
                      busyProjector={busyTvKey === `cw:${nu.jellyfinItemId}`}
                      onPlayProjector={() => void handlePlayContinueProjector(nu)}
                      onPlayHere={() =>
                        onPlayHere({
                          jellyfinItemId: nu.jellyfinItemId,
                          tmdbId: nu.id,
                          mediaType: 'episode',
                          title: nu.title,
                          startPositionTicks: 0,
                        })
                      }
                      onOpenDetail={() =>
                        onOpenDetail({
                          id: nu.id,
                          mediaType: 'tv',
                          seedTitle: nu.title,
                          seedPoster: nu.poster,
                          seedBackdrop: nu.backdrop,
                        })
                      }
                    />
                  ))}
                </Rail>
              )}

              {/* Active Downloads */}
              {(home?.downloads?.length || 0) > 0 && (
                <section className="watch-section">
                  <div className="rail-header">
                    <h2 className="rail-title">Downloading now</h2>
                    <span className="rail-meta tabular">{home!.downloads!.length}</span>
                  </div>
                  <div className="list-card">
                    {home!.downloads!.map((dl, idx) => (
                      <div key={`${dl.tmdbId}-${idx}`} className="list-row">
                        <div className="col grow" style={{ gap: 6 }}>
                          <div className="row-between">
                            <span className="fw-500 truncate">
                              {dl.title}
                              {dl.episodeLabel ? ` · ${dl.episodeLabel}` : ''}
                            </span>
                            <span className="fs-12 text-dim tabular">
                              {Math.round(dl.percent || 0)}%
                              {dl.eta ? ` · ${dl.eta}` : ''}
                            </span>
                          </div>
                          <div className="progress-track" style={{ height: 3 }}>
                            <div
                              className="progress-fill"
                              style={{ width: `${Math.min(100, Math.max(2, dl.percent || 0))}%` }}
                            />
                          </div>
                        </div>
                      </div>
                    ))}
                  </div>
                </section>
              )}

              {(home?.recentlyAdded?.length || 0) > 0 && (
                <Rail
                  title="Recently added"
                  variant="poster"
                  action={
                    <button type="button" className="rail-link" onClick={() => setSubView('library')}>
                      Browse all
                      <ChevronRight size={14} />
                    </button>
                  }
                >
                  {home!.recentlyAdded!.map((it) => (
                    <PosterCard
                      key={`${it.mediaType}-${it.id}-${it.jellyfinItemId || ''}`}
                      title={it.title}
                      year={it.year}
                      mediaType={it.mediaType}
                      poster={it.poster}
                      voteAverage={it.voteAverage}
                      status={it.status}
                      played={it.played}
                      onClick={() =>
                        onOpenDetail({
                          id: it.id,
                          mediaType: it.mediaType === 'tv' ? 'tv' : 'movie',
                          seedTitle: it.title,
                          seedPoster: it.poster,
                          seedBackdrop: it.backdrop,
                        })
                      }
                    />
                  ))}
                </Rail>
              )}

              {/* Curated Home Rails */}
              {(home?.rails || []).map((rail) =>
                rail.items.length > 0 ? (
                  <Rail key={rail.id} title={rail.title} variant="poster">
                    {rail.items.map((it) => (
                      <PosterCard
                        key={`${rail.id}-${it.mediaType}-${it.id}`}
                        title={it.title}
                        year={it.year}
                        mediaType={it.mediaType}
                        poster={it.poster}
                        voteAverage={it.voteAverage}
                        status={it.status}
                        played={it.played}
                        onClick={() =>
                          onOpenDetail({
                            id: it.id,
                            mediaType: it.mediaType === 'tv' ? 'tv' : 'movie',
                            seedTitle: it.title,
                            seedPoster: it.poster,
                            seedBackdrop: it.backdrop,
                          })
                        }
                      />
                    ))}
                  </Rail>
                ) : null,
              )}
            </>
          )}
        </div>
      )}
    </div>
  );
};
