import React, { useMemo, useState } from 'react';
import {
  Cloud,
  CloudDownload,
  CloudUpload,
  Film,
  HardDrive,
  RefreshCw,
  Search,
  Trash2,
  X,
} from 'lucide-react';
import {
  formatBytes,
  formatEtaSec,
  formatSpeedBps,
  isJobActive,
  resolveSpacePosterUrl,
} from '../lib/format';
import type { SpaceState } from '../hooks/useSpace';
import type { DriveItem, SpaceCandidate } from '../types/api';
import { AuthImage } from '../components/AuthImage';
import type { DetailTarget } from '../components/ItemDetailModal';

interface SpacePageProps {
  space: SpaceState;
  onOpenDetail: (target: DetailTarget) => void;
}

export const SpacePage: React.FC<SpacePageProps> = ({ space, onOpenDetail }) => {
  const [sourceTab, setSourceTab] = useState<'local' | 'drive'>('local');
  const [watchedOnly, setWatchedOnly] = useState(false);
  const [kindFilter, setKindFilter] = useState<'all' | 'movie' | 'season'>('all');
  const [query, setQuery] = useState('');
  const [confirmDelete, setConfirmDelete] = useState<
    | { kind: 'local'; item: SpaceCandidate }
    | { kind: 'drive'; item: DriveItem }
    | null
  >(null);

  const hdd = space.localSpace?.hdd;
  const drive = space.drive;
  const quota = drive?.quota;

  const hddUsedPct =
    hdd?.total_bytes && hdd?.used_bytes
      ? Math.min(100, Math.round((hdd.used_bytes / hdd.total_bytes) * 100))
      : 0;
  const hddLow =
    hdd?.free_bytes != null && hdd?.threshold_bytes != null && hdd.free_bytes < hdd.threshold_bytes;

  const driveUsedPct =
    quota?.total_bytes && quota?.used_bytes
      ? Math.min(100, Math.round((quota.used_bytes / quota.total_bytes) * 100))
      : 0;

  const activeJobs = useMemo(
    () => space.jobs.filter((j) => isJobActive(j.status)),
    [space.jobs],
  );
  const recentFinishedJobs = useMemo(
    () =>
      space.jobs
        .filter((j) => !isJobActive(j.status))
        .slice(0, 5),
    [space.jobs],
  );

  const activeLocalIds = useMemo(
    () => new Set(activeJobs.map((j) => j.item_id).filter(Boolean)),
    [activeJobs],
  );
  const activeRelPaths = useMemo(
    () => new Set(activeJobs.map((j) => j.rel_path).filter(Boolean)),
    [activeJobs],
  );

  const localItems = useMemo(() => {
    const q = query.trim().toLowerCase();
    return (space.localSpace?.candidates || [])
      .filter((c) => {
        if (watchedOnly && !(c.watched ?? (c.watched_count || 0) > 0)) return false;
        if (kindFilter !== 'all' && c.kind !== kindFilter) return false;
        if (q && !`${c.title} ${c.subtitle || ''}`.toLowerCase().includes(q)) return false;
        return true;
      })
      .sort((a, b) => (b.size_bytes || 0) - (a.size_bytes || 0));
  }, [space.localSpace?.candidates, watchedOnly, kindFilter, query]);

  const driveItems = useMemo(() => {
    const q = query.trim().toLowerCase();
    return (drive?.items || [])
      .filter((d) => {
        if (kindFilter !== 'all' && d.kind !== kindFilter) return false;
        if (q && !`${d.title} ${d.subtitle || ''} ${d.rel_path}`.toLowerCase().includes(q)) {
          return false;
        }
        return true;
      })
      .sort((a, b) => (b.size_bytes || 0) - (a.size_bytes || 0));
  }, [drive?.items, kindFilter, query]);

  const totalDriveArchiveBytes = useMemo(
    () => (drive?.items || []).reduce((acc, it) => acc + (it.size_bytes || 0), 0),
    [drive?.items],
  );

  return (
    <div>
      {/* Header */}
      <div className="page-header">
        <div>
          <div className="status-line tabular">
            <span className={`dot ${!hdd ? 'dot-faint' : hdd.mounted ? (hddLow ? 'dot-warn' : 'dot-ok') : 'dot-bad'}`} />
            <span>
              Local HDD {!hdd ? (space.loading ? 'checking' : 'unavailable') : hdd.mounted ? 'mounted' : 'unmounted'} · GDrive{' '}
              {!drive ? (space.loading ? 'checking' : 'unavailable') : drive.mounted ? 'mounted' : drive.configured ? 'ready' : 'not configured'}
              {activeJobs.length > 0 ? ` · ${activeJobs.length} transfer active` : ''}
            </span>
          </div>
          <h1 className="page-title">Space</h1>
        </div>

        <button
          type="button"
          className="btn btn-subtle btn-sm"
          disabled={space.loading}
          onClick={() => void space.refresh(true)}
        >
          <RefreshCw size={15} />
          <span>Refresh</span>
        </button>
      </div>

      {space.error && <div className="banner banner-bad">{space.error}</div>}

      {/* Storage Summary Cards: Local HDD vs Google Drive */}
      <div
        style={{
          display: 'grid',
          gridTemplateColumns: 'repeat(auto-fit, minmax(min(100%, 300px), 1fr))',
          gap: 14,
          marginBottom: 20,
        }}
      >
        {/* Local HDD */}
        <div className="card card-pad col" style={{ gap: 12 }}>
          <div className="row-between">
            <div className="row">
              <HardDrive size={18} className="text-dim" />
              <span className="fw-500">Local HDD</span>
            </div>
            <span className={`pill tabular ${hddLow ? 'pill-warn' : 'pill-ok'}`}>
              {formatBytes(hdd?.free_bytes)} free
            </span>
          </div>

          <div className="progress-track">
            <div
              className={`progress-fill ${hddLow ? 'warn' : ''}`}
              style={{ width: `${hddUsedPct}%` }}
            />
          </div>

          <div className="stat-strip" style={{ border: 'none', background: 'var(--bg)' }}>
            <div className="stat-cell" style={{ padding: '10px 12px' }}>
              <div className="stat-label">Used</div>
              <div className="stat-value" style={{ fontSize: 16 }}>
                {formatBytes(hdd?.used_bytes)}
              </div>
            </div>
            <div className="stat-cell" style={{ padding: '10px 12px' }}>
              <div className="stat-label">Total</div>
              <div className="stat-value" style={{ fontSize: 16 }}>
                {formatBytes(hdd?.total_bytes)}
              </div>
            </div>
            <div className="stat-cell" style={{ padding: '10px 12px' }}>
              <div className="stat-label">Pending DL</div>
              <div className="stat-value" style={{ fontSize: 16 }}>
                {formatBytes(hdd?.pending_bytes)}
              </div>
            </div>
          </div>
        </div>

        {/* Google Drive Archive */}
        <div className="card card-pad col" style={{ gap: 12 }}>
          <div className="row-between">
            <div className="row">
              <Cloud size={18} className="text-dim" />
              <span className="fw-500">Google Drive Archive</span>
            </div>
            <span className="pill tabular">
              {drive?.items?.length ?? 0} archived · {formatBytes(totalDriveArchiveBytes)}
            </span>
          </div>

          <div className="progress-track">
            <div
              className={`progress-fill ${driveUsedPct > 88 ? 'warn' : 'neutral'}`}
              style={{ width: `${driveUsedPct}%` }}
            />
          </div>

          <div className="stat-strip" style={{ border: 'none', background: 'var(--bg)' }}>
            <div className="stat-cell" style={{ padding: '10px 12px' }}>
              <div className="stat-label">Used</div>
              <div className="stat-value" style={{ fontSize: 16 }}>
                {formatBytes(quota?.used_bytes)}
              </div>
            </div>
            <div className="stat-cell" style={{ padding: '10px 12px' }}>
              <div className="stat-label">Total</div>
              <div className="stat-value" style={{ fontSize: 16 }}>
                {formatBytes(quota?.total_bytes)}
              </div>
            </div>
            <div className="stat-cell" style={{ padding: '10px 12px' }}>
              <div className="stat-label">Free</div>
              <div className="stat-value" style={{ fontSize: 16 }}>
                {formatBytes(quota?.free_bytes)}
              </div>
            </div>
          </div>
        </div>
      </div>

      {/* Live Transfer Jobs (SSE) */}
      {(activeJobs.length > 0 || recentFinishedJobs.length > 0) && (
        <section style={{ marginBottom: 20 }}>
          <div className="section-header" style={{ marginTop: 0 }}>
            <h2 className="section-label">Transfers</h2>
            <span className="fs-12 text-faint tabular">
              {activeJobs.length} active
            </span>
          </div>

          <div className="list-card">
            {[...activeJobs, ...recentFinishedJobs].map((job) => {
              const active = isJobActive(job.status);
              return (
                <div key={job.id} className="list-row" style={{ flexDirection: 'column', alignItems: 'stretch', gap: 6 }}>
                  <div className="row-between">
                    <div className="row grow" style={{ minWidth: 0 }}>
                      {job.op === 'restore' ? (
                        <CloudDownload size={16} className="text-accent" />
                      ) : (
                        <CloudUpload size={16} className="text-accent" />
                      )}
                      <div className="grow" style={{ minWidth: 0 }}>
                        <div className="fw-500 truncate">
                          {job.title || job.rel_path}
                          {job.subtitle ? ` · ${job.subtitle}` : ''}
                        </div>
                        <div className="fs-12 text-faint tabular">
                          {job.op === 'restore' ? 'Restore' : 'Offload'} · {job.status}
                          {active && job.speed_bps > 0 ? ` · ${formatSpeedBps(job.speed_bps)}` : ''}
                          {active && job.eta_s ? ` · ETA ${formatEtaSec(job.eta_s)}` : ''}
                          {job.error ? ` · ${job.error}` : ''}
                        </div>
                      </div>
                    </div>

                    <div className="row" style={{ gap: 8, flexShrink: 0 }}>
                      <span
                        className={`pill tabular ${
                          job.status === 'done' || job.status === 'completed'
                            ? 'pill-ok'
                            : job.status === 'failed' || job.status === 'error'
                              ? 'pill-bad'
                              : active
                                ? 'pill-warn'
                                : ''
                        }`}
                      >
                        {active ? `${Math.round(job.pct || 0)}%` : job.status}
                      </span>
                      {active && job.status !== 'cleaning' && (
                        <button
                          type="button"
                          className="btn btn-danger btn-xs"
                          onClick={() => void space.cancelJob(job.id)}
                        >
                          Cancel
                        </button>
                      )}
                    </div>
                  </div>
                  {active && (
                    <div className="progress-track">
                      <div
                        className="progress-fill"
                        style={{ width: `${Math.min(100, Math.max(2, job.pct || 0))}%` }}
                      />
                    </div>
                  )}
                </div>
              );
            })}
          </div>
        </section>
      )}

      {/* Filter Toolbar */}
      <div className="row-between" style={{ flexWrap: 'wrap', gap: 10, marginBottom: 12 }}>
        <div className="segmented">
          <button
            type="button"
            className={`segmented-btn tabular ${sourceTab === 'local' ? 'active' : ''}`}
            onClick={() => setSourceTab('local')}
          >
            Local HDD ({space.localSpace?.candidates?.length ?? 0})
          </button>
          <button
            type="button"
            className={`segmented-btn tabular ${sourceTab === 'drive' ? 'active' : ''}`}
            onClick={() => setSourceTab('drive')}
          >
            Google Drive ({drive?.items?.length ?? 0})
          </button>
        </div>

        <div className="row-wrap">
          {sourceTab === 'local' && (
            <button
              type="button"
              className={`chip ${watchedOnly ? 'active' : ''}`}
              onClick={() => setWatchedOnly((v) => !v)}
            >
              Watched only
            </button>
          )}
          <div className="segmented">
            {(
              [
                ['all', 'All'],
                ['movie', 'Movies'],
                ['season', 'TV Seasons'],
              ] as const
            ).map(([k, label]) => (
              <button
                key={k}
                type="button"
                className={`segmented-btn ${kindFilter === k ? 'active' : ''}`}
                style={{ height: 30, padding: '0 10px', fontSize: 12 }}
                onClick={() => setKindFilter(k)}
              >
                {label}
              </button>
            ))}
          </div>
        </div>
      </div>

      {/* Filter Search Input */}
      <div className="input-wrap" style={{ marginBottom: 14 }}>
        <Search size={16} className="input-icon" />
        <input
          type="search"
          className="input input-with-icon"
          placeholder={`Filter ${sourceTab === 'local' ? 'Local HDD' : 'Google Drive'} titles…`}
          value={query}
          onChange={(e) => setQuery(e.target.value)}
        />
        {query && (
          <button
            type="button"
            className="btn-ghost"
            style={{ position: 'absolute', right: 8, width: 30, height: 30, borderRadius: 8, display: 'flex', alignItems: 'center', justifyContent: 'center' }}
            onClick={() => setQuery('')}
            aria-label="Clear filter"
          >
            <X size={15} />
          </button>
        )}
      </div>

      {/* Media List */}
      {!(sourceTab === 'local' ? space.localSpace : space.drive) ? (
        !space.loading ? (
          <div className="card card-pad text-dim" role="status">Storage information unavailable. Try refreshing.</div>
        ) : (
          <div className="row text-dim" style={{ padding: 28, justifyContent: 'center' }}>
            <span className="spinner" />
            <span>Scanning media storage…</span>
          </div>
        )
      ) : sourceTab === 'local' ? (
        localItems.length === 0 ? (
          <div className="card card-pad text-dim">No local items match the current filter.</div>
        ) : (
          <div className="list-card">
            {localItems.map((c) => {
              const locked =
                activeLocalIds.has(c.id) || (c.rel_path ? activeRelPaths.has(c.rel_path) : false);
              const poster = resolveSpacePosterUrl(c.poster, c.poster_url, c.poster_path);
              const isWatched = c.watched ?? (c.watched_count || 0) > 0;
              return (
                <div key={c.id} className="list-row" style={{ flexWrap: 'wrap', gap: 12 }}>
                  <button
                    type="button"
                    className="row grow"
                    style={{ textAlign: 'left', minWidth: 200 }}
                    onClick={() => {
                      if (c.tmdb_id && c.tmdb_id > 0) {
                        onOpenDetail({
                          id: c.tmdb_id,
                          mediaType: c.kind === 'season' ? 'tv' : 'movie',
                          seedTitle: c.title,
                          seedPoster: poster,
                        });
                      }
                    }}
                  >
                    <div
                      style={{
                        width: 38,
                        height: 54,
                        borderRadius: 6,
                        overflow: 'hidden',
                        background: 'var(--surface-raised)',
                        flexShrink: 0,
                      }}
                    >
                      <AuthImage
                        src={poster}
                        alt={c.title}
                        style={{ width: '100%', height: '100%', objectFit: 'cover', display: 'block' }}
                        fallback={
                          <div className="poster-fallback">
                            <Film size={15} />
                          </div>
                        }
                      />
                    </div>
                    <div className="col grow" style={{ gap: 2 }}>
                      <div className="fw-500 truncate">{c.title}</div>
                      <div className="fs-12 text-faint tabular">
                        {[
                          c.subtitle || (c.season_number != null ? `Season ${c.season_number}` : null),
                          c.year,
                          c.episode_count ? `${c.episode_count} eps` : null,
                        ]
                          .filter(Boolean)
                          .join(' · ')}
                      </div>
                    </div>
                  </button>

                  <div className="row" style={{ gap: 8, flexShrink: 0 }}>
                    <span className={`pill ${isWatched ? 'pill-ok' : 'pill-warn'}`}>
                      {isWatched ? 'Watched' : 'Unwatched'}
                    </span>
                    <span className="fw-500 tabular" style={{ minWidth: 66, textAlign: 'right' }}>
                      {formatBytes(c.size_bytes)}
                    </span>
                    <button
                      type="button"
                      className="btn btn-primary btn-xs"
                      disabled={locked || space.busyAction || drive?.configured === false}
                      onClick={() => void space.offloadItems([c])}
                      title="Move to Google Drive Archive"
                    >
                      <CloudUpload size={13} />
                      <span>{locked ? 'Transferring' : 'Offload'}</span>
                    </button>
                    <button
                      type="button"
                      className="btn btn-danger btn-xs"
                      disabled={locked || space.busyAction}
                      onClick={() => setConfirmDelete({ kind: 'local', item: c })}
                      title="Permanently delete from Local HDD"
                      aria-label={`Delete ${c.title}`}
                    >
                      <Trash2 size={13} />
                    </button>
                  </div>
                </div>
              );
            })}
          </div>
        )
      ) : driveItems.length === 0 ? (
        <div className="card card-pad text-dim">
          No archived items on Google Drive match the current filter.
        </div>
      ) : (
        <div className="list-card">
          {driveItems.map((d) => {
            const locked = activeRelPaths.has(d.rel_path);
            const poster = resolveSpacePosterUrl(d.poster, d.poster_url, d.poster_path);
            return (
              <div key={d.id || d.rel_path} className="list-row" style={{ flexWrap: 'wrap', gap: 12 }}>
                <button
                  type="button"
                  className="row grow"
                  style={{ textAlign: 'left', minWidth: 200 }}
                  onClick={() => {
                    if (d.tmdb_id && d.tmdb_id > 0) {
                      onOpenDetail({
                        id: d.tmdb_id,
                        mediaType: d.kind === 'season' ? 'tv' : 'movie',
                        seedTitle: d.title,
                        seedPoster: poster,
                      });
                    }
                  }}
                >
                  <div
                    style={{
                      width: 38,
                      height: 54,
                      borderRadius: 6,
                      overflow: 'hidden',
                      background: 'var(--surface-raised)',
                      flexShrink: 0,
                    }}
                  >
                    <AuthImage
                      src={poster}
                      alt={d.title}
                      style={{ width: '100%', height: '100%', objectFit: 'cover', display: 'block' }}
                      fallback={
                        <div className="poster-fallback">
                          <Cloud size={15} />
                        </div>
                      }
                    />
                  </div>
                  <div className="col grow" style={{ gap: 2 }}>
                    <div className="fw-500 truncate">{d.title}</div>
                    <div className="fs-12 text-faint tabular">
                      {[
                        d.subtitle || (d.season_number != null ? `Season ${d.season_number}` : null),
                        d.year,
                        d.episode_count ? `${d.episode_count} eps` : null,
                      ]
                        .filter(Boolean)
                        .join(' · ')}
                    </div>
                  </div>
                </button>

                <div className="row" style={{ gap: 8, flexShrink: 0 }}>
                  <span className="fw-500 tabular" style={{ minWidth: 66, textAlign: 'right' }}>
                    {formatBytes(d.size_bytes)}
                  </span>
                  <button
                    type="button"
                    className="btn btn-primary btn-xs"
                    disabled={locked || space.busyAction}
                    onClick={() => void space.restoreRelPaths([d.rel_path])}
                    title="Restore to Local HDD"
                  >
                    <CloudDownload size={13} />
                    <span>{locked ? 'Transferring' : 'Restore'}</span>
                  </button>
                  <button
                    type="button"
                    className="btn btn-danger btn-xs"
                    disabled={locked || space.busyAction}
                    onClick={() => setConfirmDelete({ kind: 'drive', item: d })}
                    title="Permanently delete from Google Drive"
                    aria-label={`Delete ${d.title} from Drive`}
                  >
                    <Trash2 size={13} />
                  </button>
                </div>
              </div>
            );
          })}
        </div>
      )}

      {/* Permanent Delete Confirmation Modal */}
      {confirmDelete && (
        <div className="modal-backdrop" onClick={() => setConfirmDelete(null)}>
          <div className="auth-card" style={{ maxWidth: 420 }} onClick={(e) => e.stopPropagation()}>
            <div className="fw-600 fs-15">
              {confirmDelete.kind === 'local'
                ? 'Delete from Local HDD?'
                : 'Delete from Google Drive?'}
            </div>
            <p className="text-dim fs-13" style={{ margin: 0 }}>
              Permanently remove <strong>{confirmDelete.item.title}</strong> (
              {formatBytes(confirmDelete.item.size_bytes)})? This cannot be undone.
            </p>
            <div className="row" style={{ justifyContent: 'flex-end' }}>
              <button
                type="button"
                className="btn btn-subtle btn-sm"
                onClick={() => setConfirmDelete(null)}
              >
                Cancel
              </button>
              <button
                type="button"
                className="btn btn-danger btn-sm"
                disabled={space.busyAction}
                onClick={async () => {
                  const target = confirmDelete;
                  setConfirmDelete(null);
                  if (target.kind === 'local') {
                    await space.freeItems([target.item]);
                  } else {
                    await space.deleteDriveRelPaths([target.item.rel_path]);
                  }
                }}
              >
                Delete permanently
              </button>
            </div>
          </div>
        </div>
      )}
    </div>
  );
};
