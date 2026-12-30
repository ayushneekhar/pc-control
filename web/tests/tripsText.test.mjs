// Run with npm test. Mirrors TripsModelsTest on Android.
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { itinerary, stayTicket, ticketCode } from '../node_modules/.cache/web-test/lib/tripsText.js';

const ticket = (id, type, title, confirmation = null) => ({ id, type, title, confirmation });

test('a stay ticket for the same booking replaces the stay block', () => {
  const train = ticket(1, 'train', 'Matsyagandha Express', '1013750283');
  const stay = ticket(2, 'stay', 'Sea Breeze Homestay, Malpe');
  const base = { stay_name: null, stay_confirmation: null, tickets: [train, stay] };
  assert.equal(stayTicket(base), null);
  assert.equal(stayTicket({ ...base, stay_name: 'Sea Breeze Homestay' }), stay);
  const coded = { ...stay, confirmation: 'HM4X2' };
  assert.equal(stayTicket({ ...base, stay_confirmation: 'hm-4x2', tickets: [train, coded] }), coded);
  assert.equal(stayTicket({ ...base, stay_name: 'Taj Gateway' }), null);
  assert.equal(stayTicket({ ...base, stay_confirmation: '1013750283' }), null);
  assert.equal(ticketCode(train), 'PNR 1013750283');
  assert.equal(ticketCode(coded), 'CONF. HM4X2');
  assert.equal(ticketCode(stay), '');
});

test('itinerary splits paragraphs and picks out the days', () => {
  const blocks = itinerary("Thu Feb 25: Reach Udupi, Krishna temple\nEvening at Malpe\n\n\nDay 2 – St Mary's Island\r\n\nSunset: Kapu beach");
  assert.equal(blocks.length, 3);
  assert.deepEqual(blocks[0], [
    { day: 'Thu Feb 25:', text: 'Reach Udupi, Krishna temple' },
    { day: null, text: 'Evening at Malpe' },
  ]);
  assert.deepEqual(blocks[1][0], { day: 'Day 2 –', text: "St Mary's Island" });
  assert.deepEqual(blocks[2][0], { day: null, text: 'Sunset: Kapu beach' });
  assert.deepEqual(itinerary('25 February: Home')[0][0], { day: '25 February:', text: 'Home' });
  assert.deepEqual(itinerary('  \n '), []);
});
