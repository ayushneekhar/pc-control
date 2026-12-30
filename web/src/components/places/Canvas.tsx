// Infinite dotted canvas for the board tabs: pan, zoom, drag cards, Fit all. Camera updates go straight to the DOM
// (one transform + a few CSS vars per frame) so panning never re-renders the cards.
import { useCallback, useEffect, useLayoutEffect, useRef, type ReactNode } from 'react';
import { LayoutGrid, Maximize, Minus, Plus, Shapes } from 'lucide-react';
import {
  clampBoard,
  fitCamera,
  rectsOverlap,
  zoomAt,
  type BoardCamera,
  type BoardPoint,
  type BoardRect,
} from '../../lib/placesBoard';
import { prefersReducedMotion } from './Cards';

export type BoardView = 'canvas' | 'grid';

const CAMERA_KEY = 'tft-canvas-camera';
const DRAG_THRESHOLD = 6;
/** On touch, a card must be held this long before it lifts; a quicker swipe pans the canvas instead. */
const TOUCH_HOLD_MS = 220;
const DOT = 24;
/** Card controls that are one-tap actions: they never start a drag or a pan. */
const ACTION_SELECTOR =
  '.tft-went-btn, .tft-stub-links, .tft-pin-btn, .tft-heart-btn, input, select, textarea, label, [data-no-drag]';

type Gesture =
  | { kind: 'pan'; id: number; lastX: number; lastY: number }
  | { kind: 'pinch'; startDist: number; startMid: BoardPoint; startCam: BoardCamera }
  | {
      kind: 'card';
      id: number;
      placeId: number;
      node: HTMLElement;
      startX: number;
      startY: number;
      origin: BoardPoint;
      t0: number;
      touch: boolean;
      armed: boolean;
      active: boolean;
      timer: number;
    };

function isEditable(el: EventTarget | null): boolean {
  return Boolean((el as HTMLElement | null)?.closest?.('input, textarea, select, [contenteditable=""], [contenteditable="true"]'));
}

function readCamera(key: string): { cx: number; cy: number; z: number } | null {
  try {
    const v = JSON.parse(localStorage.getItem(key) || 'null');
    if (v && [v.cx, v.cy, v.z].every((n) => typeof n === 'number' && Number.isFinite(n))) return v;
  } catch {
    /* ignore */
  }
  return null;
}

export function ViewToggle({ view, onView, className = '' }: { view: BoardView; onView: (v: BoardView) => void; className?: string }) {
  return (
    <div className={`tft-view-toggle ${className}`} role="group" aria-label="Board view">
      <button type="button" className={view === 'canvas' ? 'is-on' : ''} aria-pressed={view === 'canvas'} onClick={() => onView('canvas')}>
        <Shapes size={14} aria-hidden /> Canvas
      </button>
      <button type="button" className={view === 'grid' ? 'is-on' : ''} aria-pressed={view === 'grid'} onClick={() => onView('grid')}>
        <LayoutGrid size={14} aria-hidden /> Grid
      </button>
    </div>
  );
}

/** Anything the canvas can hold: its id is the key for the layout and the drag. */
export type CanvasCard = { id: number; board_x?: number | null };

export function BoardCanvas<T extends CanvasCard>({
  places,
  layout,
  sizeOf,
  cameraKey = CAMERA_KEY,
  renderCard,
  onMove,
  onOpen,
  onView,
  paused,
  fitKey,
  focusId,
  onFocused,
  overlay,
}: {
  /** Cards to show (already filtered). */
  places: T[];
  /** Top-left of every card, from `boardLayout` over all of them. */
  layout: Map<number, BoardPoint>;
  /** A card's estimated size before it is measured. */
  sizeOf: (p: T) => { w: number; h: number };
  /** Where this board's camera is remembered, so each board keeps its own view. */
  cameraKey?: string;
  renderCard: (p: T) => ReactNode;
  onMove: (p: T, x: number, y: number) => void;
  onOpen: (p: T) => void;
  onView: (v: BoardView) => void;
  /** Detail spread open: no keyboard shortcuts. */
  paused: boolean;
  /** Changes with the tab / filters; if nothing is in view afterwards, the camera frames what is. */
  fitKey: string;
  focusId: number | null;
  onFocused: () => void;
  overlay?: ReactNode;
}) {
  const viewportRef = useRef<HTMLDivElement | null>(null);
  const worldRef = useRef<HTMLDivElement | null>(null);
  const zoomLabelRef = useRef<HTMLButtonElement | null>(null);
  const cam = useRef<BoardCamera>({ x: 0, y: 0, z: 1 });
  const placed = useRef(false);
  const frame = useRef(0);
  const anim = useRef(0);
  const movingTimer = useRef(0);
  const saveTimer = useRef(0);
  const gesture = useRef<Gesture | null>(null);
  const pointers = useRef(new Map<number, BoardPoint>());
  const suppressClickUntil = useRef(0);
  const lastPointerType = useRef('mouse');
  const zTop = useRef(10);
  const latest = useRef({ places, layout, sizeOf, onMove, onOpen });
  latest.current = { places, layout, sizeOf, onMove, onOpen };

  const size = () => {
    const el = viewportRef.current;
    return { w: el?.clientWidth || 0, h: el?.clientHeight || 0 };
  };

  const apply = useCallback(() => {
    frame.current = 0;
    const vp = viewportRef.current;
    const world = worldRef.current;
    if (!vp || !world) return;
    const { x, y, z } = cam.current;
    world.style.transform = `translate3d(${x}px, ${y}px, 0) scale(${z})`;
    const s = DOT * z;
    vp.style.setProperty('--dot-s', `${s}px`);
    vp.style.setProperty('--dot-r', `${Math.max(0.75, 1.25 * Math.sqrt(z))}px`);
    vp.style.setProperty('--dot-x', `${x}px`);
    vp.style.setProperty('--dot-y', `${y}px`);
    if (zoomLabelRef.current) zoomLabelRef.current.textContent = `${Math.round(z * 100)}%`;
  }, []);

  const persist = useCallback(() => {
    window.clearTimeout(saveTimer.current);
    saveTimer.current = window.setTimeout(() => {
      const { w, h } = size();
      const { x, y, z } = cam.current;
      if (!w || !h) return;
      try {
        localStorage.setItem(cameraKey, JSON.stringify({ cx: (w / 2 - x) / z, cy: (h / 2 - y) / z, z }));
      } catch {
        /* private mode */
      }
    }, 300);
  }, [cameraKey]);

  /** Set the camera; `moving` promotes the world to its own layer only while it moves (crisp text at rest). */
  const setCam = useCallback(
    (next: BoardCamera, moving = true) => {
      cam.current = next;
      if (moving) {
        viewportRef.current?.classList.add('is-moving');
        window.clearTimeout(movingTimer.current);
        movingTimer.current = window.setTimeout(() => viewportRef.current?.classList.remove('is-moving'), 160);
      }
      if (!frame.current) frame.current = requestAnimationFrame(apply);
      persist();
    },
    [apply, persist],
  );

  const stopAnim = () => {
    if (anim.current) cancelAnimationFrame(anim.current);
    anim.current = 0;
  };

  const animateTo = useCallback(
    (target: BoardCamera) => {
      stopAnim();
      const from = { ...cam.current };
      if (prefersReducedMotion()) {
        setCam(target);
        return;
      }
      const t0 = performance.now();
      const ms = 320;
      const step = (now: number) => {
        const t = Math.min(1, (now - t0) / ms);
        const e = 1 - Math.pow(1 - t, 3);
        // Interpolate zoom geometrically so it feels even in both directions.
        const z = from.z * Math.pow(target.z / from.z, e);
        setCam({ x: from.x + (target.x - from.x) * e, y: from.y + (target.y - from.y) * e, z });
        anim.current = t < 1 ? requestAnimationFrame(step) : 0;
      };
      anim.current = requestAnimationFrame(step);
    },
    [setCam],
  );

  /** On-canvas rects of the visible cards, measured when rendered (else the size estimate). */
  const visibleRects = useCallback((): (BoardRect & { id: number })[] => {
    const { places: list, layout: lay, sizeOf: estimate } = latest.current;
    const world = worldRef.current;
    const out: (BoardRect & { id: number })[] = [];
    for (const p of list) {
      const pos = lay.get(p.id);
      if (!pos) continue;
      const node = world?.querySelector<HTMLElement>(`[data-node-id="${p.id}"]`);
      const est = estimate(p);
      out.push({ id: p.id, x: pos.x, y: pos.y, w: node?.offsetWidth || est.w, h: node?.offsetHeight || est.h });
    }
    return out;
  }, []);

  const fitAll = useCallback(
    (animate = true) => {
      const { w, h } = size();
      if (!w || !h) return;
      const target = fitCamera(visibleRects(), w, h, w < 600 ? 28 : 64, 1);
      if (animate) animateTo(target);
      else setCam(target, false);
    },
    [animateTo, setCam, visibleRects],
  );

  const zoomBy = useCallback(
    (factor: number) => {
      const { w, h } = size();
      animateTo(zoomAt(cam.current, factor, w / 2, h / 2));
    },
    [animateTo],
  );

  const resetZoom = useCallback(() => {
    const { w, h } = size();
    animateTo(zoomAt(cam.current, 1 / cam.current.z, w / 2, h / 2));
  }, [animateTo]);

  // First placement: restore the last camera, else frame every card once they're loaded.
  useLayoutEffect(() => {
    if (placed.current) return;
    const { w, h } = size();
    if (!w || !h) return;
    const saved = readCamera(cameraKey);
    if (saved) {
      cam.current = { x: w / 2 - saved.cx * saved.z, y: h / 2 - saved.cy * saved.z, z: saved.z };
      placed.current = true;
    } else if (places.length) {
      cam.current = fitCamera(visibleRects(), w, h, w < 600 ? 28 : 64, 1);
      placed.current = true;
    } else {
      cam.current = { x: w / 2, y: h / 2, z: 1 };
    }
    apply();
  }, [places.length, apply, visibleRects, cameraKey]);

  // Tab / filter change: if none of the cards are on screen any more, frame the ones that are left.
  const lastFitKey = useRef(fitKey);
  useEffect(() => {
    if (lastFitKey.current === fitKey) return;
    lastFitKey.current = fitKey;
    const { w, h } = size();
    const { x, y, z } = cam.current;
    const view: BoardRect = { x: -x / z, y: -y / z, w: w / z, h: h / z };
    const rects = visibleRects();
    if (rects.length && !rects.some((r) => rectsOverlap(r, view))) fitAll(true);
  }, [fitKey, fitAll, visibleRects]);

  // A just-added card: bring it to the middle of the screen.
  useEffect(() => {
    if (focusId == null) return;
    const r = visibleRects().find((x) => x.id === focusId);
    if (!r) return;
    const { w, h } = size();
    const z = Math.max(cam.current.z, 0.8);
    animateTo({ x: w / 2 - (r.x + r.w / 2) * z, y: h / 2 - (r.y + r.h / 2) * z, z });
    onFocused();
  }, [focusId, places, animateTo, onFocused, visibleRects]);

  // Wheel / trackpad: scroll pans, pinch (ctrl+wheel) and Safari gestures zoom toward the cursor.
  useEffect(() => {
    const vp = viewportRef.current;
    if (!vp) return;
    const onWheel = (e: WheelEvent) => {
      e.preventDefault();
      stopAnim();
      const unit = e.deltaMode === 1 ? 16 : e.deltaMode === 2 ? vp.clientHeight : 1;
      const dx = e.deltaX * unit;
      const dy = e.deltaY * unit;
      const box = vp.getBoundingClientRect();
      if (e.ctrlKey || e.metaKey) {
        const d = Math.max(-30, Math.min(30, dy)); // one mouse-wheel notch ≈ ×1.3; trackpad pinch sends small deltas
        setCam(zoomAt(cam.current, Math.exp(-d * 0.0085), e.clientX - box.left, e.clientY - box.top));
      } else {
        const c = cam.current;
        setCam({ ...c, x: c.x - dx, y: c.y - dy });
      }
    };
    let gestureZ = 1;
    const onGestureStart = (e: Event) => {
      e.preventDefault();
      gestureZ = cam.current.z;
    };
    const onGestureChange = (e: Event) => {
      e.preventDefault();
      const g = e as Event & { scale: number; clientX: number; clientY: number };
      const box = vp.getBoundingClientRect();
      setCam(zoomAt(cam.current, (gestureZ * g.scale) / cam.current.z, g.clientX - box.left, g.clientY - box.top));
    };
    vp.addEventListener('wheel', onWheel, { passive: false });
    vp.addEventListener('gesturestart', onGestureStart);
    vp.addEventListener('gesturechange', onGestureChange);
    return () => {
      vp.removeEventListener('wheel', onWheel);
      vp.removeEventListener('gesturestart', onGestureStart);
      vp.removeEventListener('gesturechange', onGestureChange);
    };
  }, [setCam]);

  // Keyboard: + / - zoom, 0 resets to 100 %.
  useEffect(() => {
    if (paused) return;
    const onKey = (e: KeyboardEvent) => {
      if (e.ctrlKey || e.metaKey || e.altKey || isEditable(e.target)) return;
      if (e.key === '+' || e.key === '=') zoomBy(1.25);
      else if (e.key === '-' || e.key === '_') zoomBy(1 / 1.25);
      else if (e.key === '0') resetZoom();
      else return;
      e.preventDefault();
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [paused, zoomBy, resetZoom]);

  useEffect(
    () => () => {
      stopAnim();
      cancelAnimationFrame(frame.current);
      window.clearTimeout(movingTimer.current);
      window.clearTimeout(saveTimer.current);
      const g = gesture.current;
      if (g?.kind === 'card') window.clearTimeout(g.timer);
    },
    [],
  );

  // ------------------------------------------------------------ pointers

  const startPan = (id: number, x: number, y: number) => {
    gesture.current = { kind: 'pan', id, lastX: x, lastY: y };
    try {
      viewportRef.current?.setPointerCapture(id);
    } catch {
      /* pointer already gone */
    }
    viewportRef.current?.classList.add('is-panning');
  };

  const endCardLift = (g: Extract<Gesture, { kind: 'card' }>) => {
    window.clearTimeout(g.timer);
    g.node.classList.remove('is-dragging', 'is-armed');
  };

  const onPointerDown = (e: React.PointerEvent<HTMLDivElement>) => {
    lastPointerType.current = e.pointerType;
    suppressClickUntil.current = 0; // a new press: the last drag's click (if any) has already been swallowed
    if (e.pointerType === 'mouse' && e.button !== 0 && e.button !== 1) return;
    const target = e.target as HTMLElement;
    if (target.closest('[data-canvas-ui]')) return;
    stopAnim();
    pointers.current.set(e.pointerId, { x: e.clientX, y: e.clientY });

    if (pointers.current.size === 2) {
      const g = gesture.current;
      if (g?.kind === 'card' && g.active) return; // keep dragging; ignore the second finger
      if (g?.kind === 'card') endCardLift(g);
      const [a, b] = [...pointers.current.values()];
      const box = viewportRef.current!.getBoundingClientRect();
      gesture.current = {
        kind: 'pinch',
        startDist: Math.max(1, Math.hypot(a.x - b.x, a.y - b.y)),
        startMid: { x: (a.x + b.x) / 2 - box.left, y: (a.y + b.y) / 2 - box.top },
        startCam: { ...cam.current },
      };
      return;
    }
    if (pointers.current.size > 2) return;

    const node = target.closest<HTMLElement>('[data-node-id]');
    if (node && e.button === 0) {
      if (target.closest(ACTION_SELECTOR)) {
        gesture.current = null;
        return;
      }
      const placeId = Number(node.dataset.nodeId);
      const pos = latest.current.layout.get(placeId);
      if (!pos) return;
      const touch = e.pointerType === 'touch';
      const g: Extract<Gesture, { kind: 'card' }> = {
        kind: 'card',
        id: e.pointerId,
        placeId,
        node,
        startX: e.clientX,
        startY: e.clientY,
        origin: { ...pos },
        t0: performance.now(),
        touch,
        armed: !touch,
        active: false,
        timer: 0,
      };
      if (touch) {
        g.timer = window.setTimeout(() => {
          if (gesture.current !== g) return;
          g.armed = true;
          node.classList.add('is-armed');
          navigator.vibrate?.(8);
        }, TOUCH_HOLD_MS);
      }
      gesture.current = g;
      return;
    }
    startPan(e.pointerId, e.clientX, e.clientY);
  };

  const onPointerMove = (e: React.PointerEvent<HTMLDivElement>) => {
    const pts = pointers.current;
    if (!pts.has(e.pointerId)) return;
    pts.set(e.pointerId, { x: e.clientX, y: e.clientY });
    const g = gesture.current;
    if (!g) return;

    if (g.kind === 'pinch') {
      if (pts.size < 2) return;
      const [a, b] = [...pts.values()];
      const box = viewportRef.current!.getBoundingClientRect();
      const mid = { x: (a.x + b.x) / 2 - box.left, y: (a.y + b.y) / 2 - box.top };
      const scaled = zoomAt(g.startCam, Math.hypot(a.x - b.x, a.y - b.y) / g.startDist, g.startMid.x, g.startMid.y);
      setCam({ ...scaled, x: scaled.x + mid.x - g.startMid.x, y: scaled.y + mid.y - g.startMid.y });
      return;
    }

    if (g.kind === 'pan') {
      if (g.id !== e.pointerId) return;
      const c = cam.current;
      setCam({ ...c, x: c.x + e.clientX - g.lastX, y: c.y + e.clientY - g.lastY });
      g.lastX = e.clientX;
      g.lastY = e.clientY;
      return;
    }

    if (g.id !== e.pointerId) return;
    const dx = e.clientX - g.startX;
    const dy = e.clientY - g.startY;
    if (!g.active) {
      if (Math.hypot(dx, dy) < DRAG_THRESHOLD) return;
      if (!g.armed) {
        // Quick touch swipe over a card pans the canvas.
        endCardLift(g);
        startPan(e.pointerId, g.startX, g.startY);
        onPointerMove(e);
        return;
      }
      g.active = true;
      window.clearTimeout(g.timer);
      try {
        viewportRef.current?.setPointerCapture(e.pointerId);
      } catch {
        /* ignore */
      }
      g.node.classList.remove('is-armed');
      g.node.classList.add('is-dragging');
      g.node.style.zIndex = String(++zTop.current);
    }
    const z = cam.current.z;
    g.node.style.transform = `translate3d(${g.origin.x + dx / z}px, ${g.origin.y + dy / z}px, 0)`;
  };

  const onPointerEnd = (e: React.PointerEvent<HTMLDivElement>) => {
    const pts = pointers.current;
    if (!pts.delete(e.pointerId)) return;
    const g = gesture.current;
    viewportRef.current?.classList.remove('is-panning');
    if (!g) return;
    if (g.kind === 'pinch') {
      if (pts.size < 2) gesture.current = null;
      return;
    }
    if (g.id !== e.pointerId) return;
    gesture.current = null;
    if (g.kind !== 'card') return;
    endCardLift(g);
    if (!g.active) return;
    suppressClickUntil.current = performance.now() + 400;
    if (e.type === 'pointercancel') {
      g.node.style.transform = `translate3d(${g.origin.x}px, ${g.origin.y}px, 0)`;
      return;
    }
    const z = cam.current.z;
    const x = clampBoard(g.origin.x + (e.clientX - g.startX) / z);
    const y = clampBoard(g.origin.y + (e.clientY - g.startY) / z);
    g.node.style.transform = `translate3d(${x}px, ${y}px, 0)`;
    const place = latest.current.places.find((p) => p.id === g.placeId);
    if (place && (x !== Math.round(g.origin.x) || y !== Math.round(g.origin.y) || place.board_x == null)) {
      latest.current.onMove(place, x, y);
    }
  };

  const onClickCapture = (e: React.MouseEvent) => {
    if (performance.now() < suppressClickUntil.current) {
      e.preventDefault();
      e.stopPropagation();
      suppressClickUntil.current = 0;
    }
  };

  // Tab focus onto an off-screen card: glide to it (and undo the browser's scroll of the clipped viewport).
  const onFocusCapture = (e: React.FocusEvent) => {
    const node = (e.target as HTMLElement).closest<HTMLElement>('[data-node-id]');
    const vp = viewportRef.current;
    if (!node || !vp) return;
    vp.scrollTop = 0;
    vp.scrollLeft = 0;
    const pos = latest.current.layout.get(Number(node.dataset.nodeId));
    if (!pos) return;
    const { x, y, z } = cam.current;
    const { w, h } = size();
    const r = { x: pos.x * z + x, y: pos.y * z + y, w: node.offsetWidth * z, h: node.offsetHeight * z };
    if (r.x >= 0 && r.y >= 0 && r.x + r.w <= w && r.y + r.h <= h) return;
    animateTo({ x: w / 2 - (pos.x + node.offsetWidth / 2) * z, y: h / 2 - (pos.y + node.offsetHeight / 2) * z, z });
  };

  return (
    <div
      ref={viewportRef}
      className="tft-canvas"
      onPointerDown={onPointerDown}
      onPointerMove={onPointerMove}
      onPointerUp={onPointerEnd}
      onPointerCancel={onPointerEnd}
      onClickCapture={onClickCapture}
      onFocusCapture={onFocusCapture}
      onScroll={(e) => {
        e.currentTarget.scrollTop = 0;
        e.currentTarget.scrollLeft = 0;
      }}
      onDragStart={(e) => e.preventDefault()}
      onContextMenu={(e) => {
        if (lastPointerType.current === 'touch' && (e.target as HTMLElement).closest('[data-node-id]')) e.preventDefault();
      }}
      aria-label="Board canvas. Drag the background to pan, drag a card to move it."
      role="region"
    >
      <div ref={worldRef} className="tft-canvas-world">
        {places.map((p) => {
          const pos = layout.get(p.id);
          if (!pos) return null;
          return (
            <div
              key={p.id}
              className="tft-node"
              data-node-id={p.id}
              style={{ transform: `translate3d(${pos.x}px, ${pos.y}px, 0)` }}
              onClick={(e) => {
                if ((e.target as HTMLElement).closest('button, a, input, label, select, textarea')) return;
                latest.current.onOpen(p);
              }}
            >
              {renderCard(p)}
            </div>
          );
        })}
      </div>

      {overlay && (
        <div className="tft-canvas-overlay" data-canvas-ui>
          {overlay}
        </div>
      )}

      <div className="tft-canvas-hud" data-canvas-ui>
        <div className="tft-hud-zoom" role="group" aria-label="Zoom">
          <button type="button" onClick={() => zoomBy(1 / 1.25)} aria-label="Zoom out" title="Zoom out (−)">
            <Minus size={16} />
          </button>
          <button type="button" ref={zoomLabelRef} className="tft-hud-pct" onClick={resetZoom} title="Reset to 100% (0)" aria-label="Reset zoom">
            100%
          </button>
          <button type="button" onClick={() => zoomBy(1.25)} aria-label="Zoom in" title="Zoom in (+)">
            <Plus size={16} />
          </button>
        </div>
        <button type="button" className="tft-hud-fit" onClick={() => fitAll(true)} title="Frame every card">
          <Maximize size={14} aria-hidden /> Fit all
        </button>
        <ViewToggle view="canvas" onView={onView} />
      </div>
    </div>
  );
}
