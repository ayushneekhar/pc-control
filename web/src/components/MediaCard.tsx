import React from 'react';
import { Check, Film, MonitorPlay, Play, Star, Tv } from 'lucide-react';
import { formatVote, statusPillMeta } from '../lib/format';
import type { SeerrStatus, WatchContinueItem } from '../types/api';
import { AuthImage } from './AuthImage';

interface PosterCardProps {
  title: string;
  year?: number | null;
  mediaType?: string;
  poster?: string | null;
  voteAverage?: number | null;
  status?: SeerrStatus;
  played?: boolean;
  onClick: () => void;
  actionButton?: React.ReactNode;
}

export const PosterCard: React.FC<PosterCardProps> = ({
  title,
  year,
  mediaType,
  poster,
  voteAverage,
  status,
  played,
  onClick,
  actionButton,
}) => {
  const pill = status ? statusPillMeta(status) : null;
  const rating = formatVote(voteAverage);

  return (
    <div className="poster-card">
      <button
        type="button"
        onClick={onClick}
        style={{ textAlign: 'left', display: 'flex', flexDirection: 'column', flex: 1 }}
      >
        <div className="poster-thumb">
          <AuthImage
            src={poster}
            alt={title}
            fallback={
              <div className="poster-fallback">
                <Film size={24} />
              </div>
            }
          />
          {pill && (
            <span
              className={`pill poster-badge-tl ${
                pill.tone === 'ok'
                  ? 'pill-ok'
                  : pill.tone === 'warn'
                    ? 'pill-warn'
                    : pill.tone === 'bad'
                      ? 'pill-bad'
                      : ''
              }`}
              style={{ background: 'rgba(0,0,0,0.82)' }}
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
          {played && (
            <span
              className="pill poster-badge-tr"
              style={{ background: 'rgba(0,0,0,0.82)', color: 'var(--accent)', padding: '0 6px' }}
              title="Watched"
            >
              <Check size={12} />
            </span>
          )}
        </div>
        <div className="poster-info">
          <div className="poster-title" title={title}>
            {title}
          </div>
          <div className="poster-sub tabular">
            <span>
              {year || '—'}
              {mediaType === 'tv' ? ' · TV' : ''}
            </span>
            {rating && (
              <span className="row" style={{ gap: 3, color: 'var(--text-dim)' }}>
                <Star size={11} fill="currentColor" />
                {rating}
              </span>
            )}
          </div>
        </div>
      </button>
      {actionButton && <div style={{ padding: '0 8px 8px' }}>{actionButton}</div>}
    </div>
  );
};

interface ContinueCardProps {
  item: WatchContinueItem;
  projectorName: string;
  busyProjector?: boolean;
  onPlayProjector: () => void;
  onPlayHere: () => void;
  onOpenDetail: () => void;
}

export const ContinueCard: React.FC<ContinueCardProps> = ({
  item,
  projectorName,
  busyProjector,
  onPlayProjector,
  onPlayHere,
  onOpenDetail,
}) => {
  const pct = Math.min(100, Math.max(0, item.progressPct || 0));

  return (
    <div className="continue-card">
      <button type="button" className="continue-thumb" onClick={onOpenDetail}>
        <AuthImage
          src={item.backdrop || item.poster}
          alt={item.title}
          fallback={
            <div className="poster-fallback">
              <Film size={24} />
            </div>
          }
        />
        {(item.episodeLabel || item.remainingMinutes != null) && (
          <span className="continue-chip tabular">
            {item.episodeLabel ? item.episodeLabel : ''}
            {item.episodeLabel && item.remainingMinutes != null ? ' · ' : ''}
            {item.remainingMinutes != null && !item.isNextUp ? `${item.remainingMinutes}m left` : ''}
            {item.isNextUp ? 'Next up' : ''}
          </span>
        )}
      </button>

      <div className="continue-body">
        <button type="button" style={{ textAlign: 'left' }} onClick={onOpenDetail}>
          <div className="fw-500 truncate" title={item.title}>
            {item.title}
          </div>
          {item.episodeTitle && (
            <div className="text-faint fs-12 truncate">{item.episodeTitle}</div>
          )}
        </button>

        {!item.isNextUp && pct > 0 && (
          <div className="progress-track">
            <div className="progress-fill" style={{ width: `${pct}%` }} />
          </div>
        )}

        <div className="row" style={{ gap: 6 }}>
          <button
            type="button"
            className="btn btn-primary btn-xs grow"
            onClick={onPlayProjector}
            disabled={busyProjector}
            title={`Play on ${projectorName}`}
          >
            {busyProjector ? (
              <span className="spinner" style={{ width: 13, height: 13, borderTopColor: '#000' }} />
            ) : (
              <Tv size={14} />
            )}
            <span className="truncate">
              {item.isNextUp ? 'Play TV' : 'Resume TV'}
            </span>
          </button>
          <button
            type="button"
            className="btn btn-subtle btn-xs"
            onClick={onPlayHere}
            title="Play in browser"
            aria-label="Play in browser"
          >
            <MonitorPlay size={14} />
          </button>
        </div>
      </div>
    </div>
  );
};

export const PlayIconSmall: React.FC = () => <Play size={14} fill="currentColor" />;
