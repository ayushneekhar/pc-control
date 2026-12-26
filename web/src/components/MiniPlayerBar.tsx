import React from 'react';
import { Pause, Play, RotateCcw, RotateCw, Tv } from 'lucide-react';
import { formatTimeSec, tvPrimaryTitle, tvSecondarySubtitle } from '../lib/format';
import { usePlaybackPosition, type ProjectorState } from '../hooks/useProjector';
import { AuthImage } from './AuthImage';

interface MiniPlayerBarProps {
  projector: ProjectorState;
  onOpenRemote: () => void;
}

export const MiniPlayerBar: React.FC<MiniPlayerBarProps> = ({ projector, onOpenRemote }) => {
  const displayedPositionMs = usePlaybackPosition(projector);
  const { session, sendTvCommand } = projector;
  if (!session?.connected || !session.isPlaying || !session.nowPlaying) {
    return null;
  }

  const np = session.nowPlaying;
  const posSec = displayedPositionMs / 1000;
  const durSec = session.durationSeconds || 0;
  const pct = durSec > 0 ? Math.min(100, Math.max(0, (posSec / durSec) * 100)) : 0;
  const title = tvPrimaryTitle(np);
  const sub = tvSecondarySubtitle(np);

  return (
    <div className="mini-bar" role="region" aria-label="Projector now playing">
      <div className="mini-bar-row">
        <button
          type="button"
          className="mini-bar-poster"
          onClick={onOpenRemote}
          title="Open Projector Remote"
        >
          <AuthImage
            src={np.posterUrl || np.backdropUrl}
            alt={title}
            fallback={
              <div className="poster-fallback">
                <Tv size={16} />
              </div>
            }
          />
        </button>

        <button type="button" className="mini-bar-meta" onClick={onOpenRemote}>
          <div className="mini-bar-title">
            <span className="dot dot-ok" style={{ marginRight: 6 }} />
            {title}
          </div>
          <div className="mini-bar-sub tabular">
            {projector.projectorName}
            {sub ? ` · ${sub}` : ''}
            {durSec > 0 ? ` · ${formatTimeSec(posSec)} / ${formatTimeSec(durSec)}` : ''}
          </div>
        </button>

        <div className="mini-bar-controls">
          <button
            type="button"
            className="btn-icon"
            style={{ width: 36, height: 36 }}
            onClick={() => void sendTvCommand({ command: 'SeekRelative', deltaSeconds: -10 })}
            title="Back 10 seconds"
            aria-label="Back 10 seconds"
          >
            <RotateCcw size={16} />
          </button>
          <button
            type="button"
            className="btn btn-primary btn-xs"
            style={{ width: 38, height: 36, padding: 0 }}
            onClick={() => void sendTvCommand({ command: 'PlayPause' })}
            title={session.isPaused ? 'Resume' : 'Pause'}
            aria-label={session.isPaused ? 'Resume' : 'Pause'}
          >
            {session.isPaused ? <Play size={16} fill="#000" /> : <Pause size={16} fill="#000" />}
          </button>
          <button
            type="button"
            className="btn-icon"
            style={{ width: 36, height: 36 }}
            onClick={() => void sendTvCommand({ command: 'SeekRelative', deltaSeconds: 10 })}
            title="Forward 10 seconds"
            aria-label="Forward 10 seconds"
          >
            <RotateCw size={16} />
          </button>
        </div>
      </div>

      {durSec > 0 && (
        <div className="progress-track">
          <div className="progress-fill" style={{ width: `${pct}%` }} />
        </div>
      )}
    </div>
  );
};
