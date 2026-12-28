// "Order Again": every ♥ LOVED dish across all our places, as shuffleable menu cards.
import { useMemo, useState } from 'react';
import { Dices, Navigation, UtensilsCrossed } from 'lucide-react';
import { AuthImage } from '../AuthImage';
import { groupByArea, seededTilt, shuffled, stampDate } from '../../lib/placesBoard';
import type { LovedDish } from '../../types/places';
import { Ink, cssVars, personName } from './ink';
import { prefersReducedMotion } from './Cards';

function DishCard({ dish, pick, onOpen }: { dish: LovedDish; pick: boolean; onOpen: (placeId: number) => void }) {
  return (
    <article
      className={`tft-card tft-menu-card ${pick ? 'is-pick' : ''}`}
      style={cssVars({ '--tilt': `${seededTilt(dish.item_id * 7 + dish.place_id, 1.6)}deg` })}
    >
      {pick && <span className="tft-pick-ribbon">tonight?</span>}
      <button type="button" className="tft-menu-photo" onClick={() => onOpen(dish.place_id)} aria-label={`Open ${dish.place_name}`}>
        {dish.photo_thumb_url ? (
          <AuthImage
            src={dish.photo_thumb_url}
            alt=""
            referrerPolicy="no-referrer"
            fallback={
              <span className="tft-menu-nophoto">
                <UtensilsCrossed size={26} strokeWidth={1.4} />
              </span>
            }
          />
        ) : (
          <span className="tft-menu-nophoto">
            <UtensilsCrossed size={26} strokeWidth={1.4} />
          </span>
        )}
        {dish.photo_source === 'cover' && <span className="tft-menu-photo-note">at {dish.place_name}</span>}
      </button>
      <div className="tft-menu-body">
        <div className="tft-menu-kicker">♥ LOVED · {dish.category_label.toUpperCase()}</div>
        <h3 className="tft-menu-dish">{dish.name}</h3>
        {dish.note && <p className="tft-menu-note">“{dish.note}”</p>}
        <div className="tft-menu-where">
          <button type="button" className="tft-menu-place" onClick={() => onOpen(dish.place_id)}>
            {dish.place_name}
          </button>
          {dish.area && <span> · {dish.area}</span>}
        </div>
        <div className="tft-menu-foot">
          <Ink who={dish.loved_by}>loved by {personName(dish.loved_by)}</Ink>
          {dish.visited_at && <span className="tft-menu-date">{stampDate(dish.visited_at)}</span>}
          {dish.maps_url && (
            <a className="tft-icon-btn tft-menu-maps" href={dish.maps_url} target="_blank" rel="noopener noreferrer" aria-label={`${dish.place_name} on Google Maps`}>
              <Navigation size={15} />
            </a>
          )}
        </div>
      </div>
    </article>
  );
}

export function OrderAgain({
  dishes,
  loading,
  error,
  grouped,
  onOpen,
  onRetry,
}: {
  dishes: LovedDish[];
  loading: boolean;
  error: string | null;
  grouped: boolean;
  onOpen: (placeId: number) => void;
  onRetry: () => void;
}) {
  const [order, setOrder] = useState<string[] | null>(null);
  const [shaking, setShaking] = useState(false);

  const list = useMemo(() => {
    if (!order) return dishes;
    const byKey = new Map(dishes.map((d) => [d.key, d]));
    const out = order.map((k) => byKey.get(k)).filter((d): d is LovedDish => Boolean(d));
    // Dishes loved since the last shuffle go at the end.
    for (const d of dishes) if (!order.includes(d.key)) out.push(d);
    return out;
  }, [dishes, order]);

  const shuffle = () => {
    setOrder(shuffled(dishes.map((d) => d.key)));
    if (!prefersReducedMotion()) {
      setShaking(true);
      window.setTimeout(() => setShaking(false), 520);
    }
  };

  const pickKey = order ? list[0]?.key : null;
  const pick = pickKey ? list[0] : null;

  if (error && !dishes.length) {
    return (
      <div className="tft-empty">
        <p>{error}</p>
        <button type="button" className="tft-btn tft-btn-ink" onClick={onRetry}>
          Try again
        </button>
      </div>
    );
  }

  return (
    <section className="tft-order-again" aria-label="Order again">
      <div className="tft-order-head">
        <div>
          <h2 className="tft-order-title">What should we eat?</h2>
          <p className="tft-order-sub">
            {dishes.length
              ? `${dishes.length} dish${dishes.length === 1 ? '' : 'es'} we loved, from ${new Set(dishes.map((d) => d.place_id)).size} place${new Set(dishes.map((d) => d.place_id)).size === 1 ? '' : 's'}`
              : loading
                ? 'Reading the receipts…'
                : 'Nothing here yet'}
          </p>
        </div>
        <button type="button" className="tft-btn tft-btn-stamp" onClick={shuffle} disabled={dishes.length < 2}>
          <Dices size={18} /> Shuffle
        </button>
      </div>

      {pick && (
        <p className="tft-order-verdict">
          <Ink who={pick.loved_by}>
            how about the <b>{pick.name}</b> at {pick.place_name}?
          </Ink>
        </p>
      )}

      {!dishes.length && !loading ? (
        <div className="tft-empty">
          <p className="tft-empty-title">No hearts on the receipts yet</p>
          <p>Open a visited place and tap a dish’s glyph until it says ♥ LOVED. It’ll show up here.</p>
        </div>
      ) : grouped && !order ? (
        groupByArea(list).map((g) => (
          <div key={g.area} className="tft-group">
            <h3 className="tft-group-label">
              {g.area} <span>{g.items.length}</span>
            </h3>
            <div className={`tft-menu-grid ${shaking ? 'is-shuffling' : ''}`}>
              {g.items.map((d) => (
                <DishCard key={d.key} dish={d} pick={false} onOpen={onOpen} />
              ))}
            </div>
          </div>
        ))
      ) : (
        <div className={`tft-menu-grid ${shaking ? 'is-shuffling' : ''}`}>
          {list.map((d) => (
            <DishCard key={d.key} dish={d} pick={d.key === pickKey} onOpen={onOpen} />
          ))}
        </div>
      )}
    </section>
  );
}
