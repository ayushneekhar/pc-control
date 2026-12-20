import React from 'react';
import { Check, Film, Play, Star, Tv } from 'lucide-react';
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
      {actionButton && <div className="poster-action">{actionButton}</div>}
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

/**
 * 16:9 still card for Continue watching / Next up. The thumbnail opens details; Play here and
 * Cast to TV stay one click away as hover overlays (always visible on touch screens).
 */
export const ContinueCard: React.FC<ContinueCardProps> = ({
  item,
  projectorName,
  busyProjector,
  onPlayProjector,
  onPlayHere,
  onOpenDetail,
}) => {
  const pct = Math.min(100, Math.max(0, item.progressPct || 0));
  const timeLeft =
    !item.isNextUp && item.remainingMinutes != null && item.remainingMinutes > 0
      ? `${item.remainingMinutes}m left`
      : null;
  const chip = [item.episodeLabel, item.isNextUp ? 'Next up' : timeLeft].filter(Boolean).join(' · ');
  const subtitle = item.episodeTitle || (item.year ? String(item.year) : null);

  return (
    <div className={`still-card ${busyProjector ? 'is-busy' : ''}`}>
      <div className="still-thumb">
        <button
          type="button"
          className="still-hit"
          onClick={onOpenDetail}
          aria-label={`${item.title} details`}
        >
          <AuthImage
            src={item.backdrop || item.poster}
            alt=""
            fallback={
              <div className="poster-fallback">
                <Film size={22} />
              </div>
            }
          />
        </button>

        {chip && <span className="still-chip tabular">{chip}</span>}

        <button
          type="button"
          className="still-play"
          onClick={onPlayHere}
          title="Play here"
          aria-label={`Play ${item.title} here`}
        >
          <Play size={18} fill="currentColor" />
        </button>

        <button
          type="button"
          className="still-cast"
          onClick={onPlayProjector}
          disabled={busyProjector}
          title={`${item.isNextUp ? 'Play' : 'Resume'} on ${projectorName}`}
          aria-label={`${item.isNextUp ? 'Play' : 'Resume'} ${item.title} on ${projectorName}`}
        >
          {busyProjector ? <span className="spinner" style={{ width: 13, height: 13 }} /> : <Tv size={15} />}
        </button>

        {!item.isNextUp && pct > 0 && (
          <div className="still-progress" aria-hidden="true">
            <div className="still-progress-fill" style={{ width: `${pct}%` }} />
          </div>
        )}
      </div>

      <button type="button" className="still-meta" onClick={onOpenDetail}>
        <span className="still-title" title={item.title}>
          {item.title}
        </span>
        {subtitle && <span className="still-sub tabular">{subtitle}</span>}
      </button>
    </div>
  );
};

export const PlayIconSmall: React.FC = () => <Play size={14} fill="currentColor" />;
