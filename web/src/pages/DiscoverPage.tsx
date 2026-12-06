import React, { useCallback, useEffect, useMemo, useState } from 'react';
import { Check, Plus, RefreshCw, Search, X } from 'lucide-react';
import { api } from '../lib/api';
import { statusPillMeta } from '../lib/format';
import type {
  SeerrItem,
  SeerrRequestItem,
  WatchDiscoverResponse,
  WatchItem,
} from '../types/api';
import { AuthImage } from '../components/AuthImage';
import { PosterCard } from '../components/MediaCard';
import type { DetailTarget } from '../components/ItemDetailModal';

interface DiscoverPageProps {
  onOpenDetail: (target: DetailTarget) => void;
  onNotify: (msg: string) => void;
}

type DiscoverTab = 'all' | 'movies' | 'tv' | 'requests';
const REQUEST_FILTERS = ['all', 'pending', 'processing', 'available', 'partial', 'failed'] as const;

export const DiscoverPage: React.FC<DiscoverPageProps> = ({ onOpenDetail, onNotify }) => {
  const [tab, setTab] = useState<DiscoverTab>('all');
  const [genreId, setGenreId] = useState<number | null>(null);
  const [sort, setSort] = useState<'popular' | 'rating' | 'recent'>('popular');
  const [discoverData, setDiscoverData] = useState<WatchDiscoverResponse | null>(null);
  const [discoverLoading, setDiscoverLoading] = useState(false);
  const [discoverError, setDiscoverError] = useState<string | null>(null);
  const [page, setPage] = useState(1);

  // Instant search
  const [query, setQuery] = useState('');
  const [searchResults, setSearchResults] = useState<SeerrItem[]>([]);
  const [searching, setSearching] = useState(false);

  // Requests sub-tab
  const [reqFilter, setReqFilter] = useState<string>('all');
  const [requests, setRequests] = useState<SeerrRequestItem[]>([]);
  const [reqCounts, setReqCounts] = useState<Record<string, number> | null>(null);
  const [reqLoading, setReqLoading] = useState(false);

  // 1-click Request busy id
  const [busyReqKey, setBusyReqKey] = useState<string | null>(null);

  const loadDiscover = useCallback(
    async (nextPage = 1, append = false) => {
      if (tab === 'requests') return;
      setDiscoverLoading(true);
      setDiscoverError(null);
      try {
        const res = await api.getWatchDiscover({
          category: tab,
          genreId: tab === 'all' ? null : genreId,
          sort: tab === 'all' ? null : sort,
          page: nextPage,
        });
        setDiscoverData((prev) =>
          append && prev
            ? { ...res, items: [...prev.items, ...res.items] }
            : res,
        );
        setPage(nextPage);
      } catch (err) {
        setDiscoverError(err instanceof Error ? err.message : 'Failed to load Discover');
      } finally {
        setDiscoverLoading(false);
      }
    },
    [tab, genreId, sort],
  );

  const loadRequests = useCallback(async () => {
    setReqLoading(true);
    try {
      const res = await api.getSeerrRequests(reqFilter, 60);
      setRequests(res.requests || []);
      if (res.counts) setReqCounts(res.counts);
    } catch (err) {
      onNotify(err instanceof Error ? err.message : 'Failed to load Seerr requests');
    } finally {
      setReqLoading(false);
    }
  }, [reqFilter, onNotify]);

  useEffect(() => {
    if (tab === 'requests') {
      void loadRequests();
    } else {
      void loadDiscover(1, false);
    }
  }, [tab, loadDiscover, loadRequests]);

  // Search Seerr
  useEffect(() => {
    const q = query.trim();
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
    }, 250);
    return () => {
      window.clearTimeout(timer);
      controller.abort();
    };
  }, [query]);

  const handleQuickRequest = async (item: { id: number; mediaType: string; title: string }) => {
    const key = `${item.mediaType}:${item.id}`;
    setBusyReqKey(key);
    try {
      const res =
        item.mediaType === 'tv'
          ? await api.requestTv(item.id, 'all')
          : await api.requestMovie(item.id);
      if (!res.ok) {
        onNotify(res.error || 'Request failed');
        return;
      }
      onNotify(`Requested ${item.title}`);
      // Optimistically mark as requested
      const mark = <T extends { id: number; mediaType: string; status: WatchItem['status'] }>(
        list: T[],
      ) =>
        list.map((x) =>
          x.id === item.id && x.mediaType === item.mediaType
            ? { ...x, status: 'requested' as const }
            : x,
        );
      setDiscoverData((prev) => (prev ? { ...prev, items: mark(prev.items) } : prev));
      setSearchResults((prev) => mark(prev));
    } catch (err) {
      onNotify(err instanceof Error ? err.message : 'Request failed');
    } finally {
      setBusyReqKey(null);
    }
  };

  const renderQuickAction = (it: { id: number; mediaType: string; title: string; status: WatchItem['status'] }) => {
    const key = `${it.mediaType}:${it.id}`;
    if (it.status === 'available') {
      return (
        <button
          type="button"
          className="btn btn-subtle btn-xs"
          style={{ width: '100%' }}
          onClick={() =>
            onOpenDetail({
              id: it.id,
              mediaType: it.mediaType === 'tv' ? 'tv' : 'movie',
              seedTitle: it.title,
            })
          }
        >
          <Check size={13} className="text-accent" />
          <span>In Library</span>
        </button>
      );
    }
    if (it.status === 'requested' || it.status === 'pending' || it.status === 'grabbing') {
      return (
        <div className="btn btn-subtle btn-xs" style={{ width: '100%', opacity: 0.75, cursor: 'default' }}>
          <span>{it.status === 'grabbing' ? 'Downloading' : 'Requested'}</span>
        </div>
      );
    }
    return (
      <button
        type="button"
        className="btn btn-primary btn-xs"
        style={{ width: '100%' }}
        disabled={busyReqKey === key}
        onClick={(e) => {
          e.stopPropagation();
          void handleQuickRequest(it);
        }}
      >
        {busyReqKey === key ? (
          <span className="spinner" style={{ width: 12, height: 12, borderTopColor: '#000' }} />
        ) : (
          <Plus size={13} />
        )}
        <span>{it.mediaType === 'tv' ? 'Request All' : 'Request'}</span>
      </button>
    );
  };

  const isSearching = query.trim().length > 0;
  const genres = useMemo(() => discoverData?.genres || [], [discoverData?.genres]);

  return (
    <div>
      <div className="page-header">
        <div>
          <div className="status-line">
            <span className="dot dot-ok" />
            <span>Seerr · Request movies & TV shows</span>
          </div>
          <h1 className="page-title">Discover</h1>
        </div>

        <div className="row-wrap">
          <div className="segmented">
            {(
              [
                ['all', 'Trending'],
                ['movies', 'Movies'],
                ['tv', 'TV'],
                ['requests', 'Requests'],
              ] as const
            ).map(([t, label]) => (
              <button
                key={t}
                type="button"
                className={`segmented-btn ${tab === t ? 'active' : ''}`}
                onClick={() => {
                  setTab(t);
                  setGenreId(null);
                  setQuery('');
                }}
              >
                {label}
              </button>
            ))}
          </div>
          <button
            type="button"
            className="btn-icon"
            style={{ width: 36, height: 36 }}
            onClick={() => (tab === 'requests' ? void loadRequests() : void loadDiscover(1, false))}
            aria-label="Refresh Discover"
          >
            <RefreshCw size={15} />
          </button>
        </div>
      </div>

      {/* Search Bar */}
      <div className="input-wrap" style={{ marginBottom: 16 }}>
        <Search size={16} className="input-icon" />
        <input
          type="search"
          className="input input-with-icon"
          placeholder="Search TMDB / Seerr to request…"
          value={query}
          onChange={(e) => setQuery(e.target.value)}
        />
        {query && (
          <button
            type="button"
            className="btn-ghost"
            style={{ position: 'absolute', right: 8, width: 30, height: 30, borderRadius: 8, display: 'flex', alignItems: 'center', justifyContent: 'center' }}
            onClick={() => setQuery('')}
            aria-label="Clear search"
          >
            <X size={15} />
          </button>
        )}
      </div>

      {isSearching ? (
        <div className="col" style={{ gap: 12 }}>
          <span className="section-label tabular">
            {searching ? 'Searching…' : `${searchResults.length} results`}
          </span>
          {searching ? (
            <div className="row text-dim" style={{ padding: 24 }}>
              <span className="spinner" />
              <span>Searching Seerr…</span>
            </div>
          ) : searchResults.length === 0 ? (
            <div className="card card-pad text-dim">No matches found.</div>
          ) : (
            <div className="poster-grid">
              {searchResults.map((it) => (
                <PosterCard
                  key={`${it.mediaType}-${it.id}`}
                  title={it.title}
                  year={it.year}
                  mediaType={it.mediaType}
                  poster={it.poster}
                  voteAverage={it.voteAverage}
                  status={it.status}
                  onClick={() =>
                    onOpenDetail({
                      id: it.id,
                      mediaType: it.mediaType === 'tv' ? 'tv' : 'movie',
                      seedTitle: it.title,
                      seedPoster: it.poster,
                      seedBackdrop: it.backdrop,
                    })
                  }
                  actionButton={renderQuickAction(it)}
                />
              ))}
            </div>
          )}
        </div>
      ) : tab === 'requests' ? (
        /* Seerr Requests List */
        <div className="col" style={{ gap: 12 }}>
          <div className="chip-row">
            {REQUEST_FILTERS.map((f) => {
              const count = reqCounts?.[f];
              return (
                <button
                  key={f}
                  type="button"
                  className={`chip tabular ${reqFilter === f ? 'active' : ''}`}
                  onClick={() => setReqFilter(f)}
                >
                  {f.charAt(0).toUpperCase() + f.slice(1)}
                  {count != null ? ` (${count})` : ''}
                </button>
              );
            })}
          </div>

          {reqLoading ? (
            <div className="row text-dim" style={{ padding: 24 }}>
              <span className="spinner" />
              <span>Loading requests…</span>
            </div>
          ) : requests.length === 0 ? (
            <div className="card card-pad text-dim">No requests in this filter.</div>
          ) : (
            <div className="list-card">
              {requests.map((r) => {
                const pill = statusPillMeta(r.status);
                return (
                  <button
                    key={r.id}
                    type="button"
                    className="list-row"
                    style={{ width: '100%', textAlign: 'left' }}
                    onClick={() =>
                      onOpenDetail({
                        id: r.tmdbId,
                        mediaType: r.mediaType === 'tv' ? 'tv' : 'movie',
                        seedTitle: r.title,
                        seedPoster: r.poster,
                      })
                    }
                  >
                    <div
                      style={{
                        width: 40,
                        height: 60,
                        borderRadius: 8,
                        overflow: 'hidden',
                        background: 'var(--surface-raised)',
                        flexShrink: 0,
                      }}
                    >
                      <AuthImage
                        src={r.poster}
                        alt={r.title}
                        style={{ width: '100%', height: '100%', objectFit: 'cover', display: 'block' }}
                      />
                    </div>
                    <div className="col grow" style={{ gap: 2 }}>
                      <div className="fw-500 truncate">{r.title}</div>
                      <div className="fs-12 text-faint tabular">
                        {[
                          r.year,
                          r.mediaType === 'tv' ? 'TV' : 'Movie',
                          r.seasons && r.seasons.length > 0 ? `S${r.seasons.join(', S')}` : null,
                          r.requestedBy ? `by ${r.requestedBy}` : null,
                        ]
                          .filter(Boolean)
                          .join(' · ')}
                      </div>
                    </div>
                    {pill && (
                      <span
                        className={`pill ${
                          pill.tone === 'ok'
                            ? 'pill-ok'
                            : pill.tone === 'warn'
                              ? 'pill-warn'
                              : pill.tone === 'bad'
                                ? 'pill-bad'
                                : ''
                        }`}
                      >
                        {pill.label}
                      </span>
                    )}
                  </button>
                );
              })}
            </div>
          )}
        </div>
      ) : (
        /* Trending / Movies / TV Grid */
        <div className="col" style={{ gap: 14 }}>
          {tab !== 'all' && (
            <div className="row-between" style={{ flexWrap: 'wrap', gap: 10 }}>
              {genres.length > 0 ? (
                <div className="chip-row" style={{ flex: 1 }}>
                  <button
                    type="button"
                    className={`chip ${genreId === null ? 'active' : ''}`}
                    onClick={() => setGenreId(null)}
                  >
                    All genres
                  </button>
                  {genres.map((g) => (
                    <button
                      key={g.id}
                      type="button"
                      className={`chip ${genreId === g.id ? 'active' : ''}`}
                      onClick={() => setGenreId(g.id)}
                    >
                      {g.name}
                    </button>
                  ))}
                </div>
              ) : (
                <div />
              )}

              <div className="segmented">
                {(
                  [
                    ['popular', 'Popular'],
                    ['rating', 'Top rated'],
                    ['recent', 'Recent'],
                  ] as const
                ).map(([s, label]) => (
                  <button
                    key={s}
                    type="button"
                    className={`segmented-btn ${sort === s ? 'active' : ''}`}
                    style={{ height: 30, padding: '0 10px', fontSize: 12 }}
                    onClick={() => setSort(s)}
                  >
                    {label}
                  </button>
                ))}
              </div>
            </div>
          )}

          {discoverError && <div className="banner banner-bad">{discoverError}</div>}

          {discoverLoading && !discoverData ? (
            <div className="row text-dim" style={{ padding: 28, justifyContent: 'center' }}>
              <span className="spinner" />
              <span>Loading {tab === 'all' ? 'trending' : tab}…</span>
            </div>
          ) : (
            <>
              <div className="poster-grid">
                {(discoverData?.items || []).map((it) => (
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
                    actionButton={renderQuickAction(it)}
                  />
                ))}
              </div>

              {discoverData && page < discoverData.totalPages && (
                <div style={{ display: 'flex', justifyContent: 'center', marginTop: 10 }}>
                  <button
                    type="button"
                    className="btn btn-subtle"
                    disabled={discoverLoading}
                    onClick={() => void loadDiscover(page + 1, true)}
                  >
                    {discoverLoading ? <span className="spinner" /> : null}
                    <span>Load more</span>
                  </button>
                </div>
              )}
            </>
          )}
        </div>
      )}
    </div>
  );
};
