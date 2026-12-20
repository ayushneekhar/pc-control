import React, { useCallback, useEffect, useRef, useState } from 'react';
import { ChevronLeft, ChevronRight } from 'lucide-react';

interface RailProps {
  title: string;
  /** 'still' = 16:9 cards (Continue watching / Next up), 'poster' = 2:3 posters. */
  variant: 'still' | 'poster';
  meta?: React.ReactNode;
  action?: React.ReactNode;
  children: React.ReactNode;
}

/**
 * Horizontal rail with a hidden native scrollbar and edge scroll buttons that appear on hover
 * only when there is more content in that direction.
 */
export const Rail: React.FC<RailProps> = ({ title, variant, meta, action, children }) => {
  const trackRef = useRef<HTMLDivElement>(null);
  const [canLeft, setCanLeft] = useState(false);
  const [canRight, setCanRight] = useState(false);

  const update = useCallback(() => {
    const el = trackRef.current;
    if (!el) return;
    setCanLeft(el.scrollLeft > 4);
    setCanRight(el.scrollLeft + el.clientWidth < el.scrollWidth - 4);
  }, []);

  useEffect(() => {
    const el = trackRef.current;
    if (!el) return;
    update();
    el.addEventListener('scroll', update, { passive: true });
    const ro = new ResizeObserver(update);
    ro.observe(el);
    return () => {
      el.removeEventListener('scroll', update);
      ro.disconnect();
    };
  }, [update, children]);

  const page = (dir: -1 | 1) => {
    const el = trackRef.current;
    if (!el) return;
    el.scrollBy({ left: dir * el.clientWidth * 0.85, behavior: 'smooth' });
  };

  return (
    <section className={`rail rail-${variant}`} aria-label={title}>
      <div className="rail-header">
        <h2 className="rail-title">{title}</h2>
        {meta != null && <span className="rail-meta tabular">{meta}</span>}
        {action && <div className="rail-action">{action}</div>}
      </div>
      <div className="rail-viewport">
        <div className="rail-track" ref={trackRef}>
          {children}
        </div>
        <button
          type="button"
          className={`rail-nav rail-nav-prev ${canLeft ? 'is-on' : ''}`}
          onClick={() => page(-1)}
          tabIndex={canLeft ? 0 : -1}
          aria-hidden={!canLeft}
          aria-label={`Scroll ${title} left`}
        >
          <ChevronLeft size={20} />
        </button>
        <button
          type="button"
          className={`rail-nav rail-nav-next ${canRight ? 'is-on' : ''}`}
          onClick={() => page(1)}
          tabIndex={canRight ? 0 : -1}
          aria-hidden={!canRight}
          aria-label={`Scroll ${title} right`}
        >
          <ChevronRight size={20} />
        </button>
      </div>
    </section>
  );
};
