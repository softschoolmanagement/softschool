import assert from 'node:assert/strict';
import { SendGuard } from './safety.js';
const MIN = 60000, DAY = 86400000;
let t = Date.UTC(2026, 10, 18, 7, 0, 0);           // 12:00 Karachi (UTC+5), inside the window
const clock = { now: () => t, rand: (a) => a };
const mk = (o = {}, s = {}) => new SendGuard({ tz: 'Asia/Karachi', ...o }, s, clock);

// no time-of-day restriction any more: 22:00 and 03:00 Karachi are fine
{ const g = mk(); t = Date.UTC(2026, 10, 18, 17, 0, 0); assert.equal(g.check().ok, true);
  t = Date.UTC(2026, 10, 17, 22, 0, 0); assert.equal(g.check().ok, true);
  t = Date.UTC(2026, 10, 18, 7, 0, 0); assert.equal(g.check().ok, true); }

// no hourly limit: a burst of messages is only slowed by the batch rests, never by an hourly cap
{ const g = mk({ batchSize: 100000 }); t = Date.UTC(2026, 10, 18, 7, 0, 0);
  for (let i = 0; i < 120; i++) { assert.equal(g.check().ok, true); g.recordSent('9230000' + String(i).padStart(5, '0'), 'x' + i); t += 1000; } }

// no school limit set => the 400 per day ceiling applies (per WhatsApp number)
{ const g = mk({ batchSize: 100000 }); t = Date.UTC(2026, 10, 18, 7, 0, 0);
  assert.equal(g.effectiveDaily(), 400);
  for (let i = 0; i < 399; i++) g.recordSent('9231000' + String(i).padStart(5, '0'), 'y' + i);
  assert.equal(g.check().ok, true);
  g.recordSent('923100099999', 'last');
  assert.equal(g.check().reason, 'daily_limit'); assert.equal(g.snapshot().dailyLimit, 400); }

// the school's own daily limit is enforced and resets next local day; it can never be set above 400
{ const g = mk({ batchSize: 1000 }); g.setUserLimit(3); t = Date.UTC(2026, 10, 18, 5, 0, 0);
  for (let i = 0; i < 3; i++) { g.recordSent('9231111111' + i, 'm' + i); t += 1000; }
  assert.equal(g.check().reason, 'daily_limit'); t += DAY; assert.equal(g.check().ok, true);
  g.setUserLimit(150); assert.equal(g.effectiveDaily(), 150);
  g.setUserLimit(5000); assert.equal(g.effectiveDaily(), 400);     // clamped to the ceiling
  g.setUserLimit(0); assert.equal(g.effectiveDaily(), 400);        // cleared = the ceiling itself
  const free = mk({ maxDaily: 0 }); free.setUserLimit(5000); assert.equal(free.effectiveDaily(), 5000); // ceiling switched off by the operator
  free.setUserLimit(0); assert.equal(free.effectiveDaily(), null); }

// over the limit nothing is refused: the wait ends exactly at the daily reset (never later than 10 minutes between checks)
{ const g = mk({ batchSize: 1000 }); g.setUserLimit(2); t = Date.UTC(2026, 10, 18, 18, 0, 0);   // 23:00 Karachi
  g.recordSent('923400000001', 'a'); g.recordSent('923400000002', 'b');
  let c = g.check(); assert.equal(c.reason, 'daily_limit'); assert.equal(c.waitMs, 10 * MIN);   // 60 min to midnight -> poll every 10 min
  t = Date.UTC(2026, 10, 18, 18, 55, 0);                                                          // 23:55 Karachi
  c = g.check(); assert.equal(c.reason, 'daily_limit'); assert.equal(c.waitMs, 5 * MIN + 1000);  // exactly until 00:00:01
  t = Date.UTC(2026, 10, 18, 19, 0, 1);                                                           // 00:00:01 Karachi next day
  assert.equal(g.check().ok, true); assert.equal(g.snapshot().sentToday, 0); }

// batch cool-down pause
{ const g = mk({ batchSize: 10, batchPauseMin: 3 * MIN, batchPauseMax: 3 * MIN, }); t = Date.UTC(2026, 10, 18, 7, 0, 0);
  let n = 0; while (g.check().ok && n < 50) { g.recordSent('923222222' + String(n).padStart(3, '0'), 'a' + n); n++; t += 1000; }
  assert.ok(n >= 7 && n <= 13, 'batch size ~10, got ' + n); const c = g.check(); assert.equal(c.reason, 'cooldown'); assert.ok(c.waitMs <= 3 * MIN);
  t += 3 * MIN + 1; assert.equal(g.check().ok, true); }

// per-recipient cap and duplicate guard
{ const g = mk({ perRecipientDaily: 2 }); assert.equal(g.canSendTo('92300', 'hi').ok, true); g.recordSent('92300', 'hi');
  assert.equal(g.canSendTo('92300', 'hi').reason, 'duplicate'); assert.equal(g.canSendTo('92300', 'other').ok, true);
  g.recordSent('92300', 'other'); assert.equal(g.canSendTo('92300', 'third').reason, 'recipient_cap'); }

// default: 4 messages per parent number per day, then recipient_cap; counter resets next day
{ t = Date.UTC(2026, 10, 18, 7, 0, 0); const g = mk(); for (let i = 0; i < 4; i++) { assert.equal(g.canSendTo('92309', 'm' + i).ok, true); g.recordSent('92309', 'm' + i); }
  assert.equal(g.canSendTo('92309', 'm5').reason, 'recipient_cap'); t += DAY; assert.equal(g.canSendTo('92309', 'm5').ok, true); }

// no warm-up: a freshly created guard is not throttled
{ t = Date.UTC(2026, 10, 18, 7, 0, 0); const g = mk(); assert.equal(g.effectiveDaily(), 400); assert.equal(g.snapshot().warmupDay, undefined); }

// failure circuit breaker
{ t = Date.UTC(2026, 10, 18, 7, 0, 0); const g = mk({ failLimit: 3, failPause: 15 * MIN }); for (let i = 0; i < 3; i++) g.recordFailure();
  assert.equal(g.check().reason, 'errors'); t += 15 * MIN + 1; assert.equal(g.check().ok, true); }

// state survives a JSON round trip (restart)
{ const g = mk(); g.recordSent('92301', 'z'); const g2 = mk({}, JSON.parse(JSON.stringify(g))); assert.equal(g2.canSendTo('92301', 'z').reason, 'duplicate'); assert.equal(g2.snapshot().sentToday, 1); }
// dual WhatsApp: a parent counts messages from BOTH numbers (no double daily cap, no same text twice after switching number)
{ t = Date.UTC(2026, 10, 18, 7, 0, 0); const a = mk({ perRecipientDaily: 3 }), b = mk({ perRecipientDaily: 3 });
  a.recordSent('92350', 'one'); a.recordSent('92350', 'two');
  assert.equal(b.canSendTo('92350', 'one', a).reason, 'duplicate');            // same text already went out from number 1
  assert.equal(b.canSendTo('92350', 'three', a).ok, true);
  b.recordSent('92350', 'three');
  assert.equal(b.canSendTo('92350', 'four', a).reason, 'recipient_cap');       // 2 + 1 = 3 today across both numbers
  assert.equal(b.canSendTo('92350', 'four').ok, true);                         // (a single number alone is unaffected)
  assert.equal(b.canSendTo('92351', 'one', a).ok, true); }
console.log('ALL GUARD TESTS PASSED');
