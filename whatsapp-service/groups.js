// Helpers for posting to WhatsApp GROUPS (class diaries). Kept free of Baileys so they can be unit-tested.

/** "https://chat.whatsapp.com/AbCd...?x=1" -> "AbCd..."; null when it is not a group invite link. */
export function parseInviteCode(link) {
  const m = /^(?:https?:\/\/)?chat\.whatsapp\.com\/(?:invite\/)?([A-Za-z0-9_-]{16,32})\/?(?:[?#].*)?$/.exec(String(link || '').trim());
  return m ? m[1] : null;
}

/** Remembers (key) for ttlMs. has() is true while still inside the window. Used to stop double-clicks / double sends. */
export class Recent {
  constructor(ttlMs, clock = Date) { this.ttl = ttlMs; this.clock = clock; this.map = new Map(); }
  has(key) { this.#sweep(); return this.map.has(key); }
  add(key) { this.#sweep(); this.map.set(key, this.clock.now()); }
  #sweep() {
    const now = this.clock.now();
    for (const [k, t] of this.map) if (now - t >= this.ttl) this.map.delete(k);
  }
}

/** Counts group posts per school per calendar day (in tz). */
export class DailyCounter {
  constructor(max, tz = 'Asia/Karachi', clock = Date) { this.max = max; this.tz = tz; this.clock = clock; this.counts = new Map(); }
  #day() { return new Intl.DateTimeFormat('en-CA', { timeZone: this.tz }).format(new Date(this.clock.now())); }
  used(id) { const e = this.counts.get(id); return e && e.day === this.#day() ? e.n : 0; }
  canSend(id) { return this.max <= 0 || this.used(id) < this.max; }
  hit(id) { const day = this.#day(), e = this.counts.get(id); this.counts.set(id, e && e.day === day ? { day, n: e.n + 1 } : { day, n: 1 }); }
}

/** Runs async jobs one after another with at least gapMs between the END of one and the START of the next, per key. */
export class Spacer {
  constructor(gapMs, sleep = (ms) => new Promise((r) => setTimeout(r, ms)), clock = Date) {
    this.gap = gapMs; this.sleep = sleep; this.clock = clock; this.tail = new Map(); this.last = new Map();
  }
  run(key, job) {
    const prev = this.tail.get(key) || Promise.resolve();
    const next = prev.catch(() => {}).then(async () => {
      const last = this.last.get(key);
      const wait = last === undefined ? 0 : last + this.gap - this.clock.now();
      if (wait > 0) await this.sleep(wait);
      try { return await job(); } finally { this.last.set(key, this.clock.now()); }
    });
    this.tail.set(key, next);
    return next;
  }
}

/**
 * Accepts a base64 string (optionally a data: URL) holding a JPEG or PNG.
 * Returns { buf, mime } or null when it is empty, too big, or not really a JPEG/PNG (checked by file signature).
 */
export function decodeImage(b64, maxBytes) {
  if (typeof b64 !== 'string' || !b64) return null;
  const raw = b64.replace(/^data:[^,]*;base64,/, '').replace(/\s+/g, '');
  if (!/^[A-Za-z0-9+/]+={0,2}$/.test(raw) || raw.length * 0.75 > maxBytes * 1.01) return null;
  const buf = Buffer.from(raw, 'base64');
  if (!buf.length || buf.length > maxBytes) return null;
  if (buf[0] === 0xff && buf[1] === 0xd8 && buf[2] === 0xff) return { buf, mime: 'image/jpeg' };
  if (buf.length > 8 && buf.subarray(0, 8).equals(Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]))) return { buf, mime: 'image/png' };
  return null;
}
