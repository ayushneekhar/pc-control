import React, { useCallback, useEffect, useMemo, useState } from 'react';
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

  const loadHome = useCallback(async (forceRefresh = false) => {
    setHomeLoading(true);
    setHomeError(null);
    try {
      const res = await api.getWatchHome(forceRefresh);
      setHome(res);
      setHeroIdx(0);
    } catch (err) {
      setHomeError(err instanceof Error ? err.message : 'Failed to load Watch home');
    } finally {
      setHomeLoading(false);
    }
  }, []);

  useEffect(() => {
    void loadHome(false);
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
      setLibLoading(true);
      try {
        const res = await api.getWatchDiscover({
          category: 'library',
          mediaType: libType === 'all' ? null : libType,
          sort: libSort,
          page,
        });
        setLibData((prev) =>
          append && prev
            ? { ...res, items: [...prev.items, ...res.items] }
            : res,
        );
        setLibPage(page);
      } catch (err) {
        onNotify(err instanceof Error ? err.message : 'Failed to load library');
      } finally {
        setLibLoading(false);
      }
    },
    [libType, libSort, onNotify],
  );

  useEffect(() => {
    if (subView === 'library') {
      void loadLibrary(1, false);
    }
  }, [subView, loadLibrary]);

  // Load My List
  useEffect(() => {
    if (subView !== 'watchlist') return;
    setWatchlistLoading(true);
    void api
      .getWatchDiscover({ category: 'watchlist' })
      .then((res) => setWatchlistItems(res.items || []))
      .catch(() => setWatchlistItems([]))
      .finally(() => setWatchlistLoading(false));
  }, [subView]);

  const heroItems = useMemo(() => {
    if (!home) return [];
    if (home.heroItems && home.heroItems.length > 0) return home.heroItems;
    return home.hero ? [home.hero] : [];
  }, [home]);

  const activeHero = heroItems[heroIdx % Math.max(1, heroItems.length)] || null;

  const heroLocal = useMemo(
    () => (activeHero ? space.findLocalForItem(activeHero.id, activeHero.mediaType) : []),
    [space, activeHero],
  );
  const heroDrive = useMemo(
    () => (activeHero ? space.findDriveForItem(activeHero.id, activeHero.mediaType) : []),
    [space, activeHero],
  );
  const heroActiveJob = useMemo(
    () => space.findActiveJobForCandidates(heroLocal, heroDrive),
    [space, heroLocal, heroDrive],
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
    <div>
      {/* Header */}
      <div className="page-header">
        <div>
          <div className="status-line tabular">
            <span className={`dot ${projector.isProjectorOn ? 'dot-ok' : 'dot-faint'}`} />
            <span>
              {projector.projectorName} · {projector.isProjectorOn ? 'On' : 'Standby'}
              {home?.libraryCount ? ` · ${home.libraryCount} in library` : ''}
            </span>
          </div>
          <h1 className="page-title">Watch</h1>
        </div>

        <div className="row-wrap">
          <div className="segmented">
            <button
              type="button"
              className={`segmented-btn ${subView === 'home' ? 'active' : ''}`}
              onClick={() => {
                setSubView('home');
                setSearchQuery('');
              }}
            >
              Home
            </button>
            <button
              type="button"
              className={`segmented-btn ${subView === 'library' ? 'active' : ''}`}
              onClick={() => {
                setSubView('library');
                setSearchQuery('');
              }}
            >
              Library
            </button>
            <button
              type="button"
              className={`segmented-btn ${subView === 'watchlist' ? 'active' : ''}`}
              onClick={() => {
                setSubView('watchlist');
                setSearchQuery('');
              }}
            >
              My List
            </button>
          </div>

          <button
            type="button"
            className="btn btn-subtle btn-sm"
            disabled={surpriseBusy}
            onClick={() => void handleSurpriseMe()}
            title="Pick a random unwatched movie from library"
          >
            <Shuffle size={15} />
            <span>Surprise</span>
          </button>

          <button
            type="button"
            className="btn-icon"
            style={{ width: 36, height: 36 }}
            onClick={() => void loadHome(true)}
            title="Refresh"
            aria-label="Refresh Watch home"
          >
            <RefreshCw size={15} />
          </button>
        </div>
      </div>

      {/* Instant Search Bar */}
      <div className="input-wrap" style={{ marginBottom: 18 }}>
        <Search size={16} className="input-icon" />
        <input
          type="search"
          className="input input-with-icon"
          placeholder="Search movies, TV shows, or library…"
          value={searchQuery}
          onChange={(e) => setSearchQuery(e.target.value)}
        />
        {searchQuery && (
          <button
            type="button"
            className="btn-ghost"
            style={{ position: 'absolute', right: 8, width: 30, height: 30, borderRadius: 8, display: 'flex', alignItems: 'center', justifyContent: 'center' }}
            onClick={() => setSearchQuery('')}
            aria-label="Clear search"
          >
            <X size={15} />
          </button>
        )}
      </div>

      {/* Instant Search Results View */}
      {isSearchingNow ? (
        <div className="col" style={{ gap: 14 }}>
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
        <div className="col" style={{ gap: 14 }}>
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
        <div className="col" style={{ gap: 14 }}>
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
        <div>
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
              {/* Hero Banner */}
              {activeHero && (
                <section aria-label="Featured title">
                  <div className="hero-card">
                    <div className="hero-media">
                      <AuthImage
                        src={activeHero.backdrop || activeHero.poster}
                        alt={activeHero.title}
                        fallback={<div className="poster-fallback">{activeHero.title}</div>}
                      />
                      {heroItems.length > 1 && (
                        <div
                          style={{
                            position: 'absolute',
                            bottom: 10,
                            right: 10,
                            display: 'flex',
                            gap: 6,
                          }}
                        >
                          <button
                            type="button"
                            className="btn-icon"
                            style={{ width: 32, height: 32, background: 'rgba(0,0,0,0.78)' }}
                            onClick={() =>
                              setHeroIdx((i) => (i - 1 + heroItems.length) % heroItems.length)
                            }
                            aria-label="Previous featured item"
                          >
                            <ChevronLeft size={16} />
                          </button>
                          <button
                            type="button"
                            className="btn-icon"
                            style={{ width: 32, height: 32, background: 'rgba(0,0,0,0.78)' }}
                            onClick={() => setHeroIdx((i) => (i + 1) % heroItems.length)}
                            aria-label="Next featured item"
                          >
                            <ChevronRight size={16} />
                          </button>
                        </div>
                      )}
                    </div>

                    <div className="hero-body">
                      <div>
                        <div className="row-wrap" style={{ gap: 6, marginBottom: 8 }}>
                          <span className="pill">
                            {activeHero.mediaType === 'tv' ? 'TV Series' : 'Movie'}
                          </span>
                          {(() => {
                            const p = statusPillMeta(activeHero.status);
                            if (!p) return null;
                            return (
                              <span
                                className={`pill ${
                                  p.tone === 'ok'
                                    ? 'pill-ok'
                                    : p.tone === 'warn'
                                      ? 'pill-warn'
                                      : p.tone === 'bad'
                                        ? 'pill-bad'
                                        : ''
                                }`}
                              >
                                <span
                                  className={`dot ${
                                    p.tone === 'ok'
                                      ? 'dot-ok'
                                      : p.tone === 'warn'
                                        ? 'dot-warn'
                                        : p.tone === 'bad'
                                          ? 'dot-bad'
                                          : 'dot-faint'
                                  }`}
                                />
                                {p.label}
                              </span>
                            );
                          })()}
                          {activeHero.resumeEpisodeLabel && (
                            <span className="pill tabular">{activeHero.resumeEpisodeLabel}</span>
                          )}
                          {heroActiveJob && (
                            <span className="pill pill-warn tabular">
                              {heroActiveJob.op === 'restore' ? 'Restoring' : 'Offloading'}{' '}
                              {Math.round(heroActiveJob.pct || 0)}%
                            </span>
                          )}
                        </div>

                        <h2 className="hero-title">{activeHero.title}</h2>

                        <div className="hero-meta tabular">
                          {activeHero.year && <span>{activeHero.year}</span>}
                          {formatVote(activeHero.voteAverage) && (
                            <span className="row" style={{ gap: 4, color: 'var(--text)' }}>
                              · <Star size={12} fill="currentColor" />{' '}
                              {formatVote(activeHero.voteAverage)}
                            </span>
                          )}
                          {activeHero.genres && activeHero.genres.length > 0 && (
                            <span>· {activeHero.genres.slice(0, 3).join(', ')}</span>
                          )}
                        </div>

                        {activeHero.overview && (
                          <p className="hero-overview">{activeHero.overview}</p>
                        )}
                      </div>

                      <div>
                        <div className="hero-actions">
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
                                className="btn btn-subtle"
                                onClick={() =>
                                  onPlayHere({
                                    jellyfinItemId:
                                      activeHero.resumeJellyfinItemId ||
                                      activeHero.jellyfinItemId,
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
                                <span>Play Here</span>
                              </button>
                            </>
                          )}

                          {/* 1-click Offload / Restore right on Hero */}
                          {!heroActiveJob && heroDrive.length > 0 && (
                            <button
                              type="button"
                              className="btn btn-warn btn-sm"
                              style={{ height: 44 }}
                              disabled={space.busyAction}
                              onClick={() =>
                                void space.restoreRelPaths(heroDrive.map((d) => d.rel_path))
                              }
                            >
                              <CloudDownload size={15} />
                              <span>Restore</span>
                            </button>
                          )}
                          {!heroActiveJob && heroLocal.length > 0 && (
                            <button
                              type="button"
                              className="btn btn-subtle btn-sm"
                              style={{ height: 44 }}
                              disabled={space.busyAction}
                              onClick={() => void space.offloadItems(heroLocal)}
                              title={`Offload ${formatBytes(heroLocal.reduce((s, c) => s + c.size_bytes, 0))} to Google Drive`}
                            >
                              <CloudUpload size={15} />
                              <span>Offload</span>
                            </button>
                          )}

                          <button
                            type="button"
                            className="btn btn-subtle"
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
                            className="btn-icon"
                            style={{ width: 44, height: 44 }}
                            onClick={() => void handleToggleHeroWatchlist(activeHero)}
                            title={activeHero.inWatchlist ? 'Remove from My List' : 'Add to My List'}
                            aria-label="Toggle My List"
                          >
                            <Bookmark
                              size={16}
                              fill={activeHero.inWatchlist ? 'var(--accent)' : 'none'}
                              color={activeHero.inWatchlist ? 'var(--accent)' : 'currentColor'}
                            />
                          </button>
                        </div>

                        {heroItems.length > 1 && (
                          <div className="hero-dots">
                            {heroItems.map((h, i) => (
                              <button
                                key={`${h.mediaType}-${h.id}`}
                                type="button"
                                className={`hero-dot ${i === heroIdx ? 'active' : ''}`}
                                onClick={() => setHeroIdx(i)}
                                aria-label={`Slide ${i + 1}`}
                              />
                            ))}
                          </div>
                        )}
                      </div>
                    </div>
                  </div>
                </section>
              )}

              {/* Continue Watching */}
              {continueWatching.length > 0 && (
                <section>
                  <div className="section-header">
                    <h2 className="section-label">Continue watching</h2>
                    <span className="fs-12 text-faint tabular">{continueWatching.length}</span>
                  </div>
                  <div className="scroll-row">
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
                  </div>
                </section>
              )}

              {/* Next Up */}
              {nextUp.length > 0 && (
                <section>
                  <div className="section-header">
                    <h2 className="section-label">Next up</h2>
                    <span className="fs-12 text-faint tabular">{nextUp.length}</span>
                  </div>
                  <div className="scroll-row">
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
                  </div>
                </section>
              )}

              {/* Active Downloads */}
              {(home?.downloads?.length || 0) > 0 && (
                <section>
                  <div className="section-header">
                    <h2 className="section-label">Downloading now</h2>
                    <span className="fs-12 text-faint tabular">{home!.downloads!.length}</span>
                  </div>
                  <div className="list-card">
                    {home!.downloads!.map((dl, idx) => (
                      <div key={`${dl.tmdbId}-${idx}`} className="list-row">
                        <div className="col grow" style={{ gap: 5 }}>
                          <div className="row-between">
                            <span className="fw-500 truncate">
                              {dl.title}
                              {dl.episodeLabel ? ` · ${dl.episodeLabel}` : ''}
                            </span>
                            <span className="fs-12 text-accent tabular">
                              {Math.round(dl.percent || 0)}%
                              {dl.eta ? ` · ${dl.eta}` : ''}
                            </span>
                          </div>
                          <div className="progress-track">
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

              {/* Recently Added */}
              {(home?.recentlyAdded?.length || 0) > 0 && (
                <section>
                  <div className="section-header">
                    <h2 className="section-label">Recently added</h2>
                    <button
                      type="button"
                      className="btn btn-ghost btn-xs"
                      onClick={() => setSubView('library')}
                    >
                      Browse all
                    </button>
                  </div>
                  <div className="scroll-row">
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
                  </div>
                </section>
              )}

              {/* Curated Home Rails */}
              {(home?.rails || []).map((rail) =>
                rail.items.length > 0 ? (
                  <section key={rail.id}>
                    <div className="section-header">
                      <h2 className="section-label">{rail.title}</h2>
                    </div>
                    <div className="scroll-row">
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
                    </div>
                  </section>
                ) : null,
              )}
            </>
          )}
        </div>
      )}
    </div>
  );
};
