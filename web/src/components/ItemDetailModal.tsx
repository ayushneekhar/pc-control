import React, { useCallback, useEffect, useMemo, useState } from 'react';
import {
  Bookmark,
  Check,
  CloudDownload,
  CloudUpload,
  Eye,
  EyeOff,
  Film,
  HardDrive,
  MonitorPlay,
  Plus,
  Star,
  Tv,
  Users,
  X,
} from 'lucide-react';
import { api } from '../lib/api';
import {
  formatBytes,
  formatEtaSec,
  formatRuntimeMin,
  formatSpeedBps,
  formatVote,
  RESUME_THRESHOLD_TICKS,
  statusPillMeta,
} from '../lib/format';
import type { ProjectorState } from '../hooks/useProjector';
import type { SpaceState } from '../hooks/useSpace';
import type {
  SeerrItem,
  SyncPlayOpenGroup,
  WatchEpisode,
  WatchEpisodesResponse,
} from '../types/api';
import { AuthImage } from './AuthImage';
import { PosterCard } from './MediaCard';
import type { WebPlaybackStopSnapshot, WebPlayerTarget } from './WebVideoPlayer';

export interface DetailTarget {
  id: number;
  mediaType: 'movie' | 'tv';
  seedTitle?: string;
  seedPoster?: string | null;
  seedBackdrop?: string | null;
}

interface ItemDetailModalProps {
  target: DetailTarget;
  projector: ProjectorState;
  space: SpaceState;
  canSpace?: boolean;
  latestStopSnapshot?: WebPlaybackStopSnapshot | null;
  onClose: () => void;
  onNavigateItem: (next: DetailTarget) => void;
  onPlayHere: (playerTarget: WebPlayerTarget) => void;
  onNotify: (msg: string) => void;
}

export const ItemDetailModal: React.FC<ItemDetailModalProps> = ({
  target,
  projector,
  space,
  canSpace = true,
  latestStopSnapshot = null,
  onClose,
  onNavigateItem,
  onPlayHere,
  onNotify,
}) => {
  const [item, setItem] = useState<SeerrItem | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);

  // TV Episodes state
  const [selectedSeason, setSelectedSeason] = useState<number>(1);
  const [episodesData, setEpisodesData] = useState<WatchEpisodesResponse | null>(null);
  const [episodesLoading, setEpisodesLoading] = useState(false);

  // Multi-version MediaSource selection
  const [selectedMediaSourceId, setSelectedMediaSourceId] = useState<string | null>(null);

  // Request TV season checkboxes
  const [selectedReqSeasons, setSelectedReqSeasons] = useState<number[]>([]);
  const [reqBusy, setReqBusy] = useState(false);
  const [playTvBusy, setPlayTvBusy] = useState<string | null>(null);
  const [watchlistBusy, setWatchlistBusy] = useState(false);
  const [watchedBusy, setWatchedBusy] = useState(false);
  const [syncGroups, setSyncGroups] = useState<SyncPlayOpenGroup[]>([]);

  const loadDetails = useCallback(
    async (refresh = false) => {
      setLoading(true);
      setError(null);
      try {
        const res = await api.getSeerrDetails(target.mediaType, target.id, refresh);
        setItem(res);
        if (res.mediaSources && res.mediaSources.length > 0) {
          setSelectedMediaSourceId(res.mediaSources[0].id);
        } else {
          setSelectedMediaSourceId(null);
        }
        if (res.mediaType === 'tv' && res.seasons && res.seasons.length > 0) {
          const regular = res.seasons.filter((s) => s.seasonNumber > 0);
          const defaultSeason =
            res.resumeSeasonNumber ||
            regular.find((s) => s.status === 'available' || s.status === 'partial')?.seasonNumber ||
            regular[0]?.seasonNumber ||
            res.seasons[0].seasonNumber;
          setSelectedSeason(defaultSeason);
          setSelectedReqSeasons(
            regular
              .filter((s) => s.status !== 'available' && s.status !== 'requested' && s.status !== 'pending')
              .map((s) => s.seasonNumber),
          );
        }
      } catch (err) {
        setError(err instanceof Error ? err.message : 'Failed to load details');
      } finally {
        setLoading(false);
      }
    },
    [target.id, target.mediaType],
  );

  useEffect(() => {
    let cancelled = false;
    const syncAndLoad = async () => {
      if (latestStopSnapshot) {
        // Optimistically reflect exact stop/completion state immediately, then await stop POST before reload
        const normStopId = latestStopSnapshot.jellyfinItemId.replace(/-/g, '').toLowerCase();
        setItem((prev) => {
          if (!prev) return prev;
          const prevJf = (prev.jellyfinItemId || '').replace(/-/g, '').toLowerCase();
          const prevResJf = (prev.resumeJellyfinItemId || '').replace(/-/g, '').toLowerCase();
          const matches =
            (normStopId && (prevJf === normStopId || prevResJf === normStopId)) ||
            (latestStopSnapshot.tmdbId != null && latestStopSnapshot.tmdbId === prev.id);
          if (!matches) return prev;
          return {
            ...prev,
            played: prev.mediaType === 'movie' ? latestStopSnapshot.completed : prev.played,
            resumePositionTicks: latestStopSnapshot.completed ? 0 : latestStopSnapshot.positionTicks,
          };
        });
        await latestStopSnapshot.syncPromise.catch(() => {});
        if (!cancelled) {
          await loadDetails(true);
        }
        return;
      }
      if (!cancelled) {
        await loadDetails(false);
      }
    };
    void syncAndLoad();
    void api
      .getSyncPlayGroups()
      .then((r) => {
        if (!cancelled) setSyncGroups(r.groups || []);
      })
      .catch(() => {
        if (!cancelled) setSyncGroups([]);
      });
    return () => {
      cancelled = true;
    };
  }, [loadDetails, latestStopSnapshot]);

  useEffect(() => {
    if (target.mediaType !== 'tv' || !item || selectedSeason < 0) return;
    let cancelled = false;
    setEpisodesLoading(true);
    void api
      .getEpisodes(target.id, selectedSeason)
      .then((res) => {
        if (!cancelled) setEpisodesData(res);
      })
      .catch(() => {
        if (!cancelled) setEpisodesData(null);
      })
      .finally(() => {
        if (!cancelled) setEpisodesLoading(false);
      });
    return () => {
      cancelled = true;
    };
  }, [target.id, target.mediaType, item?.id, selectedSeason]);

  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') onClose();
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [onClose]);

  // Storage matching (Local HDD vs Google Drive Archive — admin only)
  const localCandidates = useMemo(
    () => (canSpace ? space.findLocalForItem(target.id, target.mediaType) : []),
    [canSpace, space.findLocalForItem, target.id, target.mediaType],
  );
  const driveItems = useMemo(
    () => (canSpace ? space.findDriveForItem(target.id, target.mediaType) : []),
    [canSpace, space.findDriveForItem, target.id, target.mediaType],
  );
  const archiveRelPaths = useMemo(() => {
    if (!canSpace) return [];
    const fromDetail = (item?.gdriveArchive?.items || []).map((i) => i.relPath).filter(Boolean);
    const fromSpace = driveItems.map((d) => d.rel_path).filter(Boolean);
    return Array.from(new Set([...fromDetail, ...fromSpace]));
  }, [canSpace, item?.gdriveArchive?.items, driveItems]);

  const activeTransferJob = useMemo(
    () =>
      canSpace
        ? space.findActiveJobForCandidates(localCandidates, driveItems) ||
          item?.gdriveArchive?.activeJobs?.[0] ||
          null
        : null,
    [canSpace, space.findActiveJobForCandidates, localCandidates, driveItems, item?.gdriveArchive?.activeJobs],
  );

  const isArchived = Boolean(canSpace && (item?.gdriveArchive?.archived || archiveRelPaths.length > 0));
  const isAvailable = item?.status === 'available' || item?.status === 'partial';
  const resumeTicks = item?.resumePositionTicks || 0;
  const hasResume = resumeTicks > RESUME_THRESHOLD_TICKS;
  const playJfId = item?.resumeJellyfinItemId || item?.jellyfinItemId || undefined;

  const handlePlayPrimaryProjector = async (syncGroupId?: string) => {
    if (!item) return;
    setPlayTvBusy('main');
    try {
      const res = await projector.playOnProjector({
        jellyfinItemId: playJfId,
        tmdbId: item.id,
        mediaType: item.resumeJellyfinItemId && item.mediaType === 'tv' ? 'episode' : item.mediaType === 'tv' ? 'tv' : 'movie',
        title: item.title,
        startPositionTicks: hasResume ? resumeTicks : undefined,
        syncPlayGroupId: syncGroupId,
      });
      onNotify(
        res.wokeProjector
          ? `Woke ${projector.projectorName} & playing ${item.title}`
          : `Playing ${item.title} on ${res.device || projector.projectorName}`,
      );
    } catch (err) {
      onNotify(err instanceof Error ? err.message : 'Play on projector failed');
    } finally {
      setPlayTvBusy(null);
    }
  };

  const handlePlayEpisodeProjector = async (ep: WatchEpisode) => {
    if (!item || !ep.jellyfinItemId) return;
    const key = `ep:${ep.jellyfinItemId}`;
    setPlayTvBusy(key);
    try {
      const epResume = (ep.positionTicks || 0) > RESUME_THRESHOLD_TICKS ? ep.positionTicks : undefined;
      const res = await projector.playOnProjector({
        jellyfinItemId: ep.jellyfinItemId,
        tmdbId: item.id,
        mediaType: 'episode',
        title: `${item.title} S${ep.seasonNumber}E${ep.episodeNumber}`,
        startPositionTicks: epResume,
      });
      onNotify(`Playing S${ep.seasonNumber}E${ep.episodeNumber} on ${res.device || projector.projectorName}`);
    } catch (err) {
      onNotify(err instanceof Error ? err.message : 'Play episode failed');
    } finally {
      setPlayTvBusy(null);
    }
  };

  const handleRequest = async (allSeasons = false) => {
    if (!item) return;
    setReqBusy(true);
    try {
      const res =
        item.mediaType === 'tv'
          ? await api.requestTv(
              item.id,
              allSeasons || selectedReqSeasons.length === 0 ? 'all' : selectedReqSeasons,
            )
          : await api.requestMovie(item.id);
      if (!res.ok) {
        onNotify(res.error || 'Request failed');
      } else {
        onNotify(`Requested ${item.title}`);
        await loadDetails(true);
      }
    } catch (err) {
      onNotify(err instanceof Error ? err.message : 'Request failed');
    } finally {
      setReqBusy(false);
    }
  };

  const handleToggleWatchlist = async () => {
    if (!item) return;
    setWatchlistBusy(true);
    try {
      const res = await api.toggleWatchlist({
        id: item.id,
        mediaType: item.mediaType,
        action: 'toggle',
        title: item.title,
        year: item.year,
        poster: item.poster,
        backdrop: item.backdrop,
        overview: item.overview,
        voteAverage: item.voteAverage,
      });
      setItem((prev) => (prev ? { ...prev, inWatchlist: res.inWatchlist } : prev));
      onNotify(res.inWatchlist ? 'Added to My List' : 'Removed from My List');
    } catch (err) {
      onNotify(err instanceof Error ? err.message : 'Watchlist update failed');
    } finally {
      setWatchlistBusy(false);
    }
  };

  const handleToggleWatched = async () => {
    if (!item?.jellyfinItemId) return;
    setWatchedBusy(true);
    try {
      const res = await api.setWatched(item.jellyfinItemId, !item.played);
      setItem((prev) => (prev ? { ...prev, played: res.played } : prev));
      onNotify(res.played ? 'Marked as watched' : 'Marked as unwatched');
    } catch (err) {
      onNotify(err instanceof Error ? err.message : 'Failed to update watched state');
    } finally {
      setWatchedBusy(false);
    }
  };

  const pill = item ? statusPillMeta(item.status) : null;
  const rating = formatVote(item?.voteAverage);

  return (
    <div className="modal-backdrop" onClick={onClose}>
      <div className="modal-sheet" onClick={(e) => e.stopPropagation()}>
        <div className="modal-close-bar">
          <span className="fw-500 truncate">
            {item?.title || target.seedTitle || 'Details'}
          </span>
          <button
            type="button"
            className="btn-icon"
            style={{ width: 34, height: 34 }}
            onClick={onClose}
            aria-label="Close details"
          >
            <X size={17} />
          </button>
        </div>

        {loading && !item ? (
          <div className="row" style={{ padding: 36, justifyContent: 'center' }}>
            <span className="spinner" />
            <span className="text-dim">Loading details…</span>
          </div>
        ) : error && !item ? (
          <div className="card-pad">
            <div className="banner banner-bad">{error}</div>
          </div>
        ) : item ? (
          <div>
            {/* Backdrop */}
            {(item.backdrop || target.seedBackdrop) && (
              <div style={{ aspectRatio: '21 / 9', maxHeight: 280, width: '100%', overflow: 'hidden', background: '#0A0A0A' }}>
                <AuthImage
                  src={item.backdrop || target.seedBackdrop}
                  alt={item.title}
                  style={{ width: '100%', height: '100%', objectFit: 'cover', display: 'block' }}
                />
              </div>
            )}

            <div className="card-pad col" style={{ gap: 16 }}>
              {/* Top poster + metadata */}
              <div className="row" style={{ alignItems: 'flex-start', gap: 16 }}>
                <div
                  style={{
                    width: 108,
                    aspectRatio: '2 / 3',
                    borderRadius: 12,
                    overflow: 'hidden',
                    background: 'var(--surface-raised)',
                    flexShrink: 0,
                    border: '1px solid var(--border-subtle)',
                  }}
                >
                  <AuthImage
                    src={item.poster || target.seedPoster}
                    alt={item.title}
                    style={{ width: '100%', height: '100%', objectFit: 'cover', display: 'block' }}
                    fallback={
                      <div className="poster-fallback">
                        <Film size={24} />
                      </div>
                    }
                  />
                </div>

                <div className="col grow" style={{ gap: 8 }}>
                  <div>
                    <h2 style={{ margin: 0, fontSize: 22, fontWeight: 600, letterSpacing: -0.3 }}>
                      {item.title}
                    </h2>
                    {item.tagline && (
                      <div className="text-dim fs-13" style={{ marginTop: 2 }}>
                        {item.tagline}
                      </div>
                    )}
                  </div>

                  <div className="row-wrap fs-13 text-dim tabular" style={{ gap: 8 }}>
                    {item.year && <span>{item.year}</span>}
                    {item.runtime ? <span>· {formatRuntimeMin(item.runtime)}</span> : null}
                    {item.certification && <span>· {item.certification}</span>}
                    {rating && (
                      <span className="row" style={{ gap: 4, color: 'var(--text)' }}>
                        · <Star size={12} fill="currentColor" /> {rating}
                      </span>
                    )}
                    {item.ratings?.imdb?.score ? (
                      <span>· IMDb {item.ratings.imdb.score.toFixed(1)}</span>
                    ) : null}
                    {item.ratings?.rt?.criticsScore != null ? (
                      <span>· RT {item.ratings.rt.criticsScore}%</span>
                    ) : null}
                  </div>

                  {/* Status + Quality + Storage badges */}
                  <div className="row-wrap" style={{ gap: 6 }}>
                    <span className="pill">{item.mediaType === 'tv' ? 'TV Series' : 'Movie'}</span>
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
                        <span
                          className={`dot ${
                            pill.tone === 'ok'
                              ? 'dot-ok'
                              : pill.tone === 'warn'
                                ? 'dot-warn'
                                : pill.tone === 'bad'
                                  ? 'dot-bad'
                                  : 'dot-faint'
                          }`}
                        />
                        {pill.label}
                      </span>
                    )}
                    {item.mediaBadges?.resolution && (
                      <span className="pill tabular">{item.mediaBadges.resolution}</span>
                    )}
                    {item.mediaBadges?.hdr && <span className="pill">{item.mediaBadges.hdr}</span>}
                    {item.mediaBadges?.sizeLabel && (
                      <span className="pill tabular">{item.mediaBadges.sizeLabel}</span>
                    )}
                    {isArchived && (
                      <span className="pill pill-warn tabular">
                        Archived on GDrive
                        {item.gdriveArchive?.totalSizeBytes
                          ? ` (${formatBytes(item.gdriveArchive.totalSizeBytes)})`
                          : ''}
                      </span>
                    )}
                  </div>
                </div>
              </div>

              {/* Active Transfer Progress Bar if offloading/restoring */}
              {activeTransferJob && (
                <div className="card card-pad col" style={{ gap: 6 }}>
                  <div className="row-between fs-13">
                    <span className="fw-500">
                      {activeTransferJob.op === 'restore' ? 'Restoring to Local HDD' : 'Offloading to Google Drive'} · {activeTransferJob.status}
                    </span>
                    <span className="tabular text-accent">
                      {Math.round(activeTransferJob.pct || 0)}%
                    </span>
                  </div>
                  <div className="progress-track">
                    <div
                      className="progress-fill"
                      style={{ width: `${Math.min(100, Math.max(2, activeTransferJob.pct || 0))}%` }}
                    />
                  </div>
                  <div className="row-between fs-12 text-faint tabular">
                    <span>
                      {formatBytes(activeTransferJob.bytes_done)} / {formatBytes(activeTransferJob.bytes_total || activeTransferJob.size_bytes)}
                    </span>
                    <span>
                      {[formatSpeedBps(activeTransferJob.speed_bps), formatEtaSec(activeTransferJob.eta_s)]
                        .filter(Boolean)
                        .join(' · ')}
                    </span>
                  </div>
                </div>
              )}

              {/* Primary CTA Row */}
              <div className="row-wrap">
                {isAvailable && (
                  <>
                    <button
                      type="button"
                      className="btn btn-primary"
                      disabled={playTvBusy !== null}
                      onClick={() => void handlePlayPrimaryProjector()}
                    >
                      {playTvBusy === 'main' ? (
                        <span className="spinner" style={{ borderTopColor: '#000' }} />
                      ) : (
                        <Tv size={16} />
                      )}
                      <span>
                        {hasResume
                          ? `Resume on ${projector.projectorName}`
                          : `Play on ${projector.projectorName}`}
                        {item.resumeEpisodeLabel ? ` (${item.resumeEpisodeLabel})` : ''}
                      </span>
                    </button>

                    <button
                      type="button"
                      className="btn btn-subtle"
                      onClick={() =>
                        onPlayHere({
                          jellyfinItemId: playJfId,
                          tmdbId: item.id,
                          mediaType: item.resumeJellyfinItemId && item.mediaType === 'tv' ? 'episode' : item.mediaType,
                          season: item.resumeSeasonNumber ?? undefined,
                          episode: item.resumeEpisodeNumber ?? undefined,
                          title: item.title,
                          startPositionTicks: hasResume ? resumeTicks : undefined,
                          mediaSourceId: selectedMediaSourceId,
                        })
                      }
                    >
                      <MonitorPlay size={16} />
                      <span>Play Here</span>
                    </button>
                  </>
                )}

                {/* 1-click Offload / Restore */}
                {!activeTransferJob && isArchived && archiveRelPaths.length > 0 && (
                  <button
                    type="button"
                    className="btn btn-warn"
                    disabled={space.busyAction}
                    onClick={() => void space.restoreRelPaths(archiveRelPaths)}
                  >
                    <CloudDownload size={16} />
                    <span>Restore to Local</span>
                  </button>
                )}

                {!activeTransferJob && localCandidates.length > 0 && (
                  <button
                    type="button"
                    className="btn btn-subtle"
                    disabled={space.busyAction}
                    onClick={() => void space.offloadItems(localCandidates)}
                  >
                    <CloudUpload size={16} />
                    <span>
                      Offload to GDrive ({formatBytes(localCandidates.reduce((s, c) => s + (c.size_bytes || 0), 0))})
                    </span>
                  </button>
                )}

                {/* Request Movie button when not available */}
                {!isAvailable && item.mediaType === 'movie' && item.status !== 'requested' && item.status !== 'pending' && (
                  <button
                    type="button"
                    className="btn btn-primary"
                    disabled={reqBusy}
                    onClick={() => void handleRequest(false)}
                  >
                    {reqBusy ? <span className="spinner" style={{ borderTopColor: '#000' }} /> : <Plus size={16} />}
                    <span>Request Movie</span>
                  </button>
                )}

                {/* Request TV All Seasons button when not fully available */}
                {item.mediaType === 'tv' && item.status !== 'available' && (
                  <button
                    type="button"
                    className={`btn ${isAvailable ? 'btn-subtle' : 'btn-primary'}`}
                    disabled={reqBusy}
                    onClick={() => void handleRequest(selectedReqSeasons.length === 0)}
                  >
                    {reqBusy ? <span className="spinner" /> : <Plus size={16} />}
                    <span>
                      {selectedReqSeasons.length > 0
                        ? `Request ${selectedReqSeasons.length} season${selectedReqSeasons.length > 1 ? 's' : ''}`
                        : 'Request All Seasons'}
                    </span>
                  </button>
                )}

                {/* Watchlist & Watched buttons */}
                <button
                  type="button"
                  className="btn btn-subtle"
                  disabled={watchlistBusy}
                  onClick={() => void handleToggleWatchlist()}
                >
                  <Bookmark size={15} fill={item.inWatchlist ? 'currentColor' : 'none'} />
                  <span>{item.inWatchlist ? 'In My List' : 'My List'}</span>
                </button>

                {item.jellyfinItemId && (
                  <button
                    type="button"
                    className="btn btn-subtle"
                    disabled={watchedBusy}
                    onClick={() => void handleToggleWatched()}
                  >
                    {item.played ? <EyeOff size={15} /> : <Eye size={15} />}
                    <span>{item.played ? 'Mark Unwatched' : 'Mark Watched'}</span>
                  </button>
                )}
              </div>

              {/* Multi-version selector */}
              {item.mediaSources && item.mediaSources.length > 1 && (
                <div className="col" style={{ gap: 6 }}>
                  <span className="section-label">Version</span>
                  <div className="chip-row">
                    {item.mediaSources.map((ms) => (
                      <button
                        key={ms.id}
                        type="button"
                        className={`chip ${selectedMediaSourceId === ms.id ? 'active' : ''}`}
                        onClick={() => setSelectedMediaSourceId(ms.id)}
                      >
                        <HardDrive size={12} style={{ marginRight: 5 }} />
                        {ms.label || ms.name || ms.container || 'Source'}
                        {ms.sizeLabel ? ` · ${ms.sizeLabel}` : ''}
                      </button>
                    ))}
                  </div>
                </div>
              )}

              {/* Active SyncPlay groups banner */}
              {isAvailable && syncGroups.length > 0 && (
                <div className="card card-pad row-between" style={{ flexWrap: 'wrap' }}>
                  <div className="row">
                    <Users size={16} className="text-accent" />
                    <div className="fs-13">
                      <span className="fw-500">SyncPlay open:</span>{' '}
                      <span className="text-dim">{syncGroups[0].groupName}</span>
                    </div>
                  </div>
                  <button
                    type="button"
                    className="btn btn-subtle btn-xs"
                    disabled={playTvBusy !== null}
                    onClick={() => void handlePlayPrimaryProjector(syncGroups[0].groupId)}
                  >
                    Play in SyncPlay on TV
                  </button>
                </div>
              )}

              {/* Overview & Genres */}
              {item.overview && (
                <p style={{ margin: 0, color: 'var(--text-dim)', fontSize: 14, lineHeight: 1.55 }}>
                  {item.overview}
                </p>
              )}

              {item.genres && item.genres.length > 0 && (
                <div className="row-wrap" style={{ gap: 6 }}>
                  {item.genres.map((g) => (
                    <span key={g} className="pill">
                      {g}
                    </span>
                  ))}
                </div>
              )}

              {/* TV Seasons & Episodes */}
              {item.mediaType === 'tv' && item.seasons && item.seasons.length > 0 && (
                <div className="col" style={{ gap: 10 }}>
                  <div className="row-between">
                    <span className="section-label">Seasons & episodes</span>
                    {episodesData && (
                      <span className="fs-12 text-faint tabular">
                        {episodesData.availableCount} / {episodesData.totalCount} available
                      </span>
                    )}
                  </div>

                  {/* Season pills */}
                  <div className="chip-row">
                    {item.seasons
                      .filter((s) => s.seasonNumber > 0)
                      .map((s) => {
                        const isSel = selectedSeason === s.seasonNumber;
                        const checkedForReq = selectedReqSeasons.includes(s.seasonNumber);
                        return (
                          <div key={s.seasonNumber} className="row" style={{ gap: 4, flexShrink: 0 }}>
                            <button
                              type="button"
                              className={`chip tabular ${isSel ? 'active' : ''}`}
                              onClick={() => setSelectedSeason(s.seasonNumber)}
                            >
                              Season {s.seasonNumber}
                              {s.status === 'available' ? ' · ✓' : ''}
                            </button>
                            {s.status !== 'available' && (
                              <button
                                type="button"
                                className={`chip ${checkedForReq ? 'active' : ''}`}
                                style={{ padding: '0 8px' }}
                                title="Toggle season for Seerr request"
                                onClick={() =>
                                  setSelectedReqSeasons((prev) =>
                                    prev.includes(s.seasonNumber)
                                      ? prev.filter((n) => n !== s.seasonNumber)
                                      : [...prev, s.seasonNumber].sort((a, b) => a - b),
                                  )
                                }
                              >
                                {checkedForReq ? <Check size={12} /> : <Plus size={12} />}
                              </button>
                            )}
                          </div>
                        );
                      })}
                  </div>

                  {/* Episodes list */}
                  {episodesLoading ? (
                    <div className="row text-dim fs-13" style={{ padding: 12 }}>
                      <span className="spinner" />
                      <span>Loading Season {selectedSeason} episodes…</span>
                    </div>
                  ) : episodesData && episodesData.episodes.length > 0 ? (
                    <div className="list-card">
                      {episodesData.episodes.map((ep) => {
                        const epKey = `ep:${ep.jellyfinItemId}`;
                        const epPct = Math.min(100, Math.max(0, ep.progressPct || 0));
                        return (
                          <div
                            key={`${ep.seasonNumber}-${ep.episodeNumber}`}
                            className="list-row"
                            style={{ alignItems: 'flex-start', gap: 12 }}
                          >
                            <div
                              style={{
                                width: 112,
                                aspectRatio: '16 / 9',
                                borderRadius: 8,
                                overflow: 'hidden',
                                background: 'var(--surface-raised)',
                                flexShrink: 0,
                              }}
                            >
                              <AuthImage
                                src={ep.still}
                                alt={ep.name}
                                style={{ width: '100%', height: '100%', objectFit: 'cover', display: 'block' }}
                                fallback={
                                  <div className="poster-fallback tabular">E{ep.episodeNumber}</div>
                                }
                              />
                            </div>

                            <div className="col grow" style={{ gap: 4 }}>
                              <div className="row-between">
                                <div className="fw-500 fs-13 truncate">
                                  <span className="tabular text-dim" style={{ marginRight: 6 }}>
                                    E{String(ep.episodeNumber).padStart(2, '0')}
                                  </span>
                                  {ep.name || `Episode ${ep.episodeNumber}`}
                                </div>
                                <div className="row" style={{ gap: 6, flexShrink: 0 }}>
                                  {ep.runtimeMinutes ? (
                                    <span className="fs-12 text-faint tabular">
                                      {ep.runtimeMinutes}m
                                    </span>
                                  ) : null}
                                  {ep.played && <Check size={14} className="text-accent" />}
                                </div>
                              </div>

                              {ep.overview && (
                                <div
                                  className="fs-12 text-faint"
                                  style={{
                                    display: '-webkit-box',
                                    WebkitLineClamp: 2,
                                    WebkitBoxOrient: 'vertical',
                                    overflow: 'hidden',
                                  }}
                                >
                                  {ep.overview}
                                </div>
                              )}

                              {epPct > 0 && !ep.played && (
                                <div className="progress-track" style={{ maxWidth: 220 }}>
                                  <div className="progress-fill" style={{ width: `${epPct}%` }} />
                                </div>
                              )}

                              {ep.available && ep.jellyfinItemId ? (
                                <div className="row-wrap" style={{ marginTop: 4 }}>
                                  <button
                                    type="button"
                                    className="btn btn-primary btn-xs"
                                    disabled={playTvBusy !== null}
                                    onClick={() => void handlePlayEpisodeProjector(ep)}
                                  >
                                    {playTvBusy === epKey ? (
                                      <span className="spinner" style={{ width: 12, height: 12, borderTopColor: '#000' }} />
                                    ) : (
                                      <Tv size={13} />
                                    )}
                                    <span>Play TV</span>
                                  </button>
                                  <button
                                    type="button"
                                    className="btn btn-subtle btn-xs"
                                    onClick={() =>
                                      onPlayHere({
                                        jellyfinItemId: ep.jellyfinItemId,
                                        tmdbId: item.id,
                                        mediaType: 'episode',
                                        season: ep.seasonNumber,
                                        episode: ep.episodeNumber,
                                        title: `${item.title} · S${ep.seasonNumber}E${ep.episodeNumber}`,
                                        startPositionTicks: ep.positionTicks,
                                      })
                                    }
                                  >
                                    <MonitorPlay size={13} />
                                    <span>Play Here</span>
                                  </button>
                                </div>
                              ) : (
                                <span className="fs-12 text-faint">Not downloaded</span>
                              )}
                            </div>
                          </div>
                        );
                      })}
                    </div>
                  ) : null}
                </div>
              )}

              {/* Cast */}
              {item.cast && item.cast.length > 0 && (
                <div className="col" style={{ gap: 8 }}>
                  <span className="section-label">Cast</span>
                  <div className="scroll-row">
                    {item.cast.slice(0, 12).map((c) => (
                      <div
                        key={c.id}
                        className="card"
                        style={{ width: 112, flexShrink: 0, padding: 10 }}
                      >
                        <div className="fw-500 fs-12 truncate">{c.name}</div>
                        <div className="fs-12 text-faint truncate">{c.character}</div>
                      </div>
                    ))}
                  </div>
                </div>
              )}

              {/* Recommendations */}
              {item.recommendations && item.recommendations.length > 0 && (
                <div className="col" style={{ gap: 8 }}>
                  <span className="section-label">More like this</span>
                  <div className="scroll-row">
                    {item.recommendations.slice(0, 12).map((rec) => (
                      <PosterCard
                        key={`${rec.mediaType}-${rec.id}`}
                        title={rec.title}
                        year={rec.year}
                        mediaType={rec.mediaType}
                        poster={rec.poster}
                        voteAverage={rec.voteAverage}
                        status={rec.status}
                        onClick={() =>
                          onNavigateItem({
                            id: rec.id,
                            mediaType: rec.mediaType === 'tv' ? 'tv' : 'movie',
                            seedTitle: rec.title,
                            seedPoster: rec.poster,
                            seedBackdrop: rec.backdrop,
                          })
                        }
                      />
                    ))}
                  </div>
                </div>
              )}
            </div>
          </div>
        ) : null}
      </div>
    </div>
  );
};
