// SoftSchool WhatsApp gateway — one Baileys session PER SCHOOL (keyed by schoolId, e.g. "SS_77_5").
// Only the Spring Boot backend talks to this service (shared API key, bind to localhost).
//
// Ban protection (see safety.js): every school number has its own queue that drains slowly and
// "like a person" — random gaps, typing time, rests between batches, the school's own daily limit,
// a per-parent daily limit, a duplicate-text guard, and a pause after repeated errors.
// A single message is sent immediately. Bulk requests (2+ messages) and messages that follow another one
// within a short time ("in a row") wait in the queue (saved to disk, so a restart does not lose them) and
// are delivered a little late instead. There is no time-of-day restriction.
//
// DUAL WHATSAPP (large schools): a school may link a SECOND number. Its session id is "<schoolId>__w2".
// Both numbers share ONE queue per school. WhatsApp 1 sends until its daily limit (max 400) is reached, then
// WhatsApp 2 carries on. When both are at their limit nothing is refused: the rest waits in the queue and
// goes out after the daily reset (WhatsApp 1 first again). A school with one number behaves exactly as before.
import fs from 'node:fs';
import path from 'node:path';
import express from 'express';
import pino from 'pino';
import QRCode from 'qrcode';
import makeWASocket, {
  useMultiFileAuthState,
  DisconnectReason,
  fetchLatestBaileysVersion,
  Browsers,
} from '@whiskeysockets/baileys';
import { SendGuard } from './safety.js';
import crypto from 'node:crypto';
import { parseInviteCode, Recent, DailyCounter, Spacer, decodeImage } from './groups.js';

const MIN = 60_000;
const num = (v, d) => (v !== undefined && v !== '' && Number.isFinite(+v) ? +v : d);

const cfg = {
  port: num(process.env.PORT, 3001),
  host: process.env.HOST || '127.0.0.1',
  apiKey: process.env.API_KEY || '',
  sessionsDir: path.resolve(process.env.SESSIONS_DIR || './sessions'),
  cc: String(process.env.DEFAULT_COUNTRY_CODE || '92').replace(/\D/g, ''),
  minDelay: num(process.env.MIN_DELAY_MS, 8000),    // gap between two messages from one number (random 8-16 s)
  maxDelay: num(process.env.MAX_DELAY_MS, 16000),
  bulkFrom: num(process.env.BULK_FROM, 10),          // this many waiting messages = "bulk": extra human-like randomness kicks in
  maxQueue: num(process.env.MAX_QUEUE, 5000),        // per school; beyond this new messages are refused (429)
  rowGapMs: num(process.env.DIRECT_ROW_GAP_MS, 30_000), // a single message within this time of the previous send counts as "in a row" -> queued
  maxAgeMs: num(process.env.MAX_QUEUE_AGE_HOURS, 72) * 60 * MIN, // a message still waiting after this is dropped (too stale to be useful)
  maxPerRequest: num(process.env.MAX_PER_REQUEST, 500),
  groupMaxText: num(process.env.GROUP_MAX_TEXT_LENGTH, 6000), // class diaries are longer than a parent message
  groupMaxImage: num(process.env.GROUP_MAX_IMAGE_MB, 4) * 1024 * 1024, // the diary picture (JPEG/PNG)
  groupDaily: num(process.env.GROUP_DAILY_MAX, 60),            // group posts per school per day (0 = no cap)
  groupGapMs: num(process.env.GROUP_GAP_MS, 4000),             // minimum pause between two group posts of one school
  groupDupMs: num(process.env.GROUP_DUP_MINUTES, 10) * MIN,    // same text to the same group inside this window = refused
  maxText: num(process.env.MAX_TEXT_LENGTH, 1500),   // very long messages look like spam
  apiPerMinute: num(process.env.API_RATE_PER_MIN, 1500), // generous: generating vouchers for a whole school makes one call per student
  guard: {
    batchSize: num(process.env.BATCH_SIZE, 15),
    batchPauseMin: num(process.env.BATCH_PAUSE_MIN_MS, 3 * MIN),
    batchPauseMax: num(process.env.BATCH_PAUSE_MAX_MS, 7 * MIN),
    perRecipientDaily: num(process.env.PER_RECIPIENT_DAILY, 4),
    tz: process.env.SEND_TZ || 'Asia/Karachi',
    maxDaily: num(process.env.MAX_DAILY_LIMIT, 400),   // hard ceiling per WhatsApp number per day (0 = no ceiling)
  },
};
if (!cfg.apiKey || cfg.apiKey === 'change-me') {
  console.error('FATAL: set a strong API_KEY in .env');
  process.exit(1);
}
if (cfg.maxDelay < cfg.minDelay) cfg.maxDelay = cfg.minDelay;
fs.mkdirSync(cfg.sessionsDir, { recursive: true });
const log = pino({ level: process.env.LOG_LEVEL || 'info' });

/** schoolId -> Session   (a school's second number is stored as "<schoolId>__w2") */
const sessions = new Map();
const SEC = '__w2';
const baseId = (id) => (id.endsWith(SEC) ? id.slice(0, -SEC.length) : id);
const safeId = (id) => String(id || '').replace(/[^A-Za-z0-9_-]/g, '');
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const rand = (a, b) => a + Math.floor(Math.random() * (b - a + 1));

/** "0300-1234567" | "+92 300 1234567" | "923001234567" -> "923001234567" (or null) */
function normalizePhone(raw, country = cfg.cc, strict = false) {
  let d = String(raw || '').replace(/[^\d]/g, '');
  if (!d) return null;
  if (d.startsWith('00')) d = d.slice(2);
  else if (d.startsWith('0')) d = country + d.slice(1);
  else if (!d.startsWith(country) && d.length <= 10) d = country + d;
  if (d.length < 10 || d.length > 15) return null;
  return strict && looksFakeNumber(d, country) ? null : d;
}

/** Numbers nobody really owns: 11111, 0300-0000000, 03111111111, 03001234567 ... and non-mobile Pakistani numbers. */
function looksFakeNumber(d, country = cfg.cc) {
  const n = d.startsWith(country) ? d.slice(country.length) : d;
  if (country === '92' && d.startsWith('92') && !/^3\d{9}$/.test(n)) return true; // PK mobile = 3XX XXXXXXX
  if (new Set(n).size <= 2) return true;                                        // 0000000000, 3111111111
  const tail = n.slice(-7);
  if (new Set(tail).size === 1) return true;                                    // 0300-1111111
  return '01234567890123456789'.includes(tail) || '98765432109876543210'.includes(tail); // 0300-1234567
}

// Look up the current WhatsApp Web version at most once an hour, with a timeout. Doing it on every
// reconnect made each retry slow (and a hung request left the session stuck on "connecting").
let waVersion = null;
let waVersionAt = 0;
async function getWaVersion() {
  if (waVersion && Date.now() - waVersionAt < 3600_000) return waVersion;
  try {
    const r = await Promise.race([
      fetchLatestBaileysVersion(),
      new Promise((_, rej) => setTimeout(() => rej(new Error('version lookup timeout')), 5000)),
    ]);
    waVersion = r.version; waVersionAt = Date.now();
  } catch { /* keep the previous one, or let Baileys use its bundled default */ }
  return waVersion || undefined;
}

function readJson(file, fallback) {
  try { return JSON.parse(fs.readFileSync(file, 'utf8')); } catch { return fallback; }
}

class Session {
  constructor(schoolId) {
    this.schoolId = schoolId;
    this.dir = path.join(cfg.sessionsDir, schoolId);
    this.sock = null;
    this.state = 'disconnected'; // disconnected | connecting | qr | pairing | connected
    this.qr = null;
    this.pairingCode = null;
    this.pairPhone = null;
    this.me = null;
    this.working = false;
    this.stopping = false;
    this.retries = 0;
    this.starting = false;   // true while start() is building a socket (blocks overlapping starts)
    this.retryTimer = null;  // pending auto-reconnect
    this.wakeTimer = null;   // pending "try sending again" after a rest / limit
    this.saveTimer = null;
    this.freshLink = false;  // true when this start() is a brand-new link (QR/pairing), not a restore
    this.waCache = new Map(); // number -> { jid, exists, at }   (avoid re-checking the same number)
    this.waitReason = null;
    this.lastSendAt = 0;      // when the last message (direct or queued) went out
    this.directBusy = false;  // true while a single immediate send is in progress
    this.guard = new SendGuard(cfg.guard, readJson(path.join(this.dir, 'guard.json'), {}));
    const q = readJson(path.join(this.dir, 'queue.json'), []);
    this.queue = Array.isArray(q) ? q : [];
    // ── dual WhatsApp ──
    this.isSecondary = schoolId.endsWith(SEC); // true for the school's second number
    this.peer = null;       // the school's other number (set by pairUp); the two share one queue array
    this.linked = false;    // has credentials (a linked number), even while it is briefly reconnecting
    this.downAt = 0;        // when this number last went offline (0 = online)
    this.inflight = null;   // message this number has taken from the shared queue and is sending right now
  }

  // ───────── persistence (queue + counters survive a restart) ─────────
  persistSoon() {
    if (this.saveTimer) return;
    this.saveTimer = setTimeout(() => { this.saveTimer = null; this.persist(); }, 1000);
  }
  /** With two numbers the shared queue is saved in the first number's folder (or the second's when the first has none). */
  queueOwner() {
    if (!this.peer) return this;
    const pri = this.isSecondary ? this.peer : this;
    const sec = this.isSecondary ? this : this.peer;
    return fs.existsSync(pri.dir) ? pri : sec;
  }
  persist() {
    try {
      // a folder wiped by logout is never recreated here
      if (fs.existsSync(this.dir)) fs.writeFileSync(path.join(this.dir, 'guard.json'), JSON.stringify(this.guard));
      const o = this.queueOwner();
      if (fs.existsSync(o.dir)) fs.writeFileSync(path.join(o.dir, 'queue.json'), JSON.stringify(this.queue));
    } catch (e) { log.warn({ school: this.schoolId, e: e.message }, 'could not save queue'); }
  }

  /** The queue is only emptied when this number is the school's only linked one; the other number keeps the waiting messages. */
  dropQueueIfAlone() { if (!this.peer || !this.peer.canQueue()) this.queue.length = 0; }

  /** Parent-level rules (duplicate text, per-parent daily cap) count messages from both numbers. */
  ruleFor(to, text) { return this.guard.canSendTo(to, text, this.peer ? this.peer.guard : null); }

  /**
   * Second number only: may it send right now? Only while the first number cannot: its daily limit is reached,
   * or it is not linked / has been offline for 2+ minutes. (A rest between batches or a short reconnect just waits.)
   */
  mayWork() {
    const p = this.peer;
    if (!p) return true;
    if (p.state === 'connected') { const c = p.guard.check(); return !c.ok && c.reason === 'daily_limit'; }
    if (!p.linked) return true;
    return p.downAt > 0 && Date.now() - p.downAt > 120_000;
  }

  /** Detach and close the current socket so a stale one can never fire events or fight the new one. */
  killSocket() {
    const old = this.sock;
    this.sock = null;
    if (!old) return;
    try { old.ev.removeAllListeners('connection.update'); } catch { /* noop */ }
    try { old.ev.removeAllListeners('creds.update'); } catch { /* noop */ }
    try { old.end(undefined); } catch { /* noop */ }
  }

  scheduleReconnect(wait) {
    clearTimeout(this.retryTimer);
    this.retryTimer = setTimeout(() => this.start().catch((e) => {
      log.error({ school: this.schoolId, e: e.message }, 'reconnect failed');
      this.scheduleReconnect(Math.min(30000, 2000 * ++this.retries));
    }), wait);
  }

  async start() {
    // Never run two starts at once, and drop any pending auto-reconnect: two live sockets on the same
    // credentials make WhatsApp kick one of them ("connection replaced") and they then fight forever,
    // which is exactly the "connects, disconnects, connects again after a few seconds" symptom.
    if (this.starting) return;
    this.starting = true;
    try {
      clearTimeout(this.retryTimer);
      this.stopping = false;
      this.killSocket();
      fs.mkdirSync(this.dir, { recursive: true });
      let { state, saveCreds } = await useMultiFileAuthState(this.dir);
      // A link-code attempt that was never finished leaves `me` + `pairingCode` in creds.json but
      // registered=false. On the next start Baileys would then try to LOG IN with those half-made
      // credentials, WhatsApp answers 401, and no new code (or QR) is ever produced. Start clean instead.
      // (A QR link has `me` but no `pairingCode`, so a real link is never wiped here.)
      if (!state.creds.registered && state.creds.pairingCode) {
        log.info({ school: this.schoolId }, 'discarding unfinished link-code attempt');
        fs.rmSync(this.dir, { recursive: true, force: true });
        fs.mkdirSync(this.dir, { recursive: true });
        ({ state, saveCreds } = await useMultiFileAuthState(this.dir));
      }
      // QR-linked sessions never get registered=true (only the link-code flow sets it), so a session
      // also counts as linked when it holds a real account identity.
      const hasIdentity = !!state.creds.registered || !!state.creds.me?.id;
      this.freshLink = !hasIdentity;
      this.linked = hasIdentity;
      if (this.linked && !this.downAt) this.downAt = Date.now();
      const version = await getWaVersion();
      this.state = 'connecting';
      const sock = makeWASocket({
        version,
        auth: state,
        logger: pino({ level: 'silent' }),
        browser: Browsers.ubuntu('Chrome'),   // WhatsApp only accepts link codes from a known browser name
        printQRInTerminal: false,
        markOnlineOnConnect: false,
        syncFullHistory: false,
        keepAliveIntervalMs: 20000,   // regular pings keep NAT/proxy/WhatsApp from dropping an idle link
        connectTimeoutMs: 60000,
        retryRequestDelayMs: 250,
      });
      this.sock = sock;
      sock.ev.on('creds.update', saveCreds);
      this.bind(sock);
    } finally { this.starting = false; }
  }

  bind(sock) {
    sock.ev.on('connection.update', async (u) => {
      if (this.sock !== sock) return; // event from a socket that has already been replaced
      const { connection, lastDisconnect, qr } = u;
      if (qr) {
        if (this.pairPhone && !sock.authState.creds.registered) {
          // WhatsApp re-sends the QR every ~20 s. requestPairingCode() makes a NEW random code each time
          // it is called, which invalidated the code the user was still typing. Ask exactly once per socket.
          if (!sock.__pairingRequested) {
            sock.__pairingRequested = true;
            try {
              const code = await sock.requestPairingCode(this.pairPhone);
              if (this.sock === sock) { this.pairingCode = code; this.state = 'pairing'; }
              log.info({ school: this.schoolId }, 'link code issued');
            } catch (e) {
              sock.__pairingRequested = false;   // allow a retry on the next qr event
              log.warn({ school: this.schoolId, e: e.message }, 'pairing code failed');
            }
          }
        } else {
          this.qr = await QRCode.toDataURL(qr, { margin: 1, width: 300 });
          this.state = 'qr';
        }
      }
      if (connection === 'open') {
        this.state = 'connected';
        this.qr = null; this.pairingCode = null; this.pairPhone = null; this.retries = 0;
        this.me = (sock.user?.id || '').split(':')[0].split('@')[0] || null;
        this.freshLink = false;
        this.linked = true; this.downAt = 0;
        log.info({ school: this.schoolId, me: this.me }, 'WhatsApp connected');
        this.pump();
        if (!this.isSecondary && this.peer) this.peer.pump();   // first number is back: let the second one re-check whether it may still send
      }
      if (connection === 'close') {
        const code = lastDisconnect?.error?.output?.statusCode;
        this.qr = null; this.pairingCode = null;
        if (!this.downAt) this.downAt = Date.now();
        if (this.stopping) { this.state = 'disconnected'; return; }
        if (code === DisconnectReason.loggedOut) {
          // School removed the linked device from their phone -> wipe creds, they must re-link.
          log.warn({ school: this.schoolId }, 'logged out from phone');
          this.state = 'disconnected'; this.me = null; this.linked = false;
          this.dropQueueIfAlone();
          clearTimeout(this.wakeTimer);
          fs.rmSync(this.dir, { recursive: true, force: true });
          this.guard = new SendGuard(cfg.guard, {});
          if (this.peer) { if (this.queue.length) this.persistSoon(); this.peer.pump(); }   // the other number takes over what is waiting
          return;
        }
        this.state = 'connecting';
        let wait;
        if (code === DisconnectReason.restartRequired) {
          wait = 500; // normal right after scanning the QR: WhatsApp asks for one clean restart
        } else if (code === DisconnectReason.connectionReplaced) {
          // Another process is using the SAME linked session (e.g. this service running twice, or a
          // copy of the sessions folder on another machine). Retrying fast just starts a tug-of-war.
          wait = 60000;
          log.warn({ school: this.schoolId }, 'connection replaced: is another copy of this service using the same sessions folder?');
        } else {
          wait = Math.min(30000, 2000 * ++this.retries) + rand(0, 1000);
        }
        log.info({ school: this.schoolId, code, wait }, 'reconnecting');
        this.killSocket();
        this.scheduleReconnect(wait);
      }
    });
  }

  view() {
    const g = this.guard.snapshot();
    const busy = this.queue.length > 0;
    return {
      schoolId: this.schoolId,
      slot: this.isSecondary ? 2 : 1,
      // A number that is already linked and only briefly reconnecting is reported as "reconnecting",
      // so the Settings page keeps showing it as linked instead of flipping back to the QR screen.
      state: this.state === 'connecting' && this.me ? 'reconnecting' : this.state,
      connected: this.state === 'connected',
      number: this.me,
      qr: this.qr,
      pairingCode: this.pairingCode,
      queued: this.queue.length,
      etaMinutes: this.guard.etaMinutes(this.queue.length, cfg.minDelay, cfg.maxDelay),
      waiting: busy ? (g.pausedReason || this.waitReason) : null, // why the queue is idle: cooldown | daily_limit | errors | ...
      ...g,
    };
  }

  /** Linked numbers keep accepting messages during a short reconnect; they go out once it is back. */
  canQueue() { return this.state === 'connected' || (this.state === 'connecting' && !!this.me); }

  /** Adds messages to this school's queue. Nothing is sent from here: pump() drains it at a safe pace. */
  enqueue(items, country) {
    const queuedKeys = new Set(this.queue.map((m) => m.to + '\n' + m.text));
    for (const f of [this.inflight, this.peer && this.peer.inflight]) if (f) queuedKeys.add(f.to + '\n' + f.text);
    // A big batch (fee vouchers for a whole class, absent alerts ...) is NOT sent in roll-number order:
    // a strictly ordered run to one class looks like a script. Shuffle it, but give every result back in
    // the caller's original order (the backend matches results by index).
    const order = items.map((_, i) => i);
    if (items.length >= cfg.bulkFrom) {
      for (let i = order.length - 1; i > 0; i--) { const j = rand(0, i); [order[i], order[j]] = [order[j], order[i]]; }
    }
    const results = new Array(items.length);
    for (const idx of order) {
      const it = items[idx];
      const to = normalizePhone(it?.to, country, true);
      if (!to) { results[idx] = { to: it?.to, accepted: false, reason: 'invalid number' }; continue; }
      const text = String(it?.text ?? '').trim().slice(0, cfg.maxText);
      if (!text) { results[idx] = { to, accepted: false, reason: 'empty message' }; continue; }
      const key = to + '\n' + text;
      if (queuedKeys.has(key)) { results[idx] = { to, accepted: false, reason: 'duplicate already queued' }; continue; }
      queuedKeys.add(key);
      this.queue.push({ to, text, at: Date.now() });
      results[idx] = { to, accepted: true };
    }
    this.persistSoon();
    this.pump();
    return results;
  }

  /** True when this request may skip the queue: exactly one message, nothing waiting, not "in a row", guard happy. */
  canSendDirect(items, bulk = false) {
    if (bulk || items.length !== 1) return false;
    if (this.state !== 'connected' || !this.sock) return false;
    if (this.queue.length || this.working || this.directBusy) return false;
    if (Date.now() - this.lastSendAt < cfg.rowGapMs) return false;   // sent something a moment ago => in a row
    return this.guard.check().ok;
  }

  /**
   * Entry point for /send. Single message -> delivered right now (still typing-delay + the daily / per-parent limits).
   * Bulk / in a row / guard says wait -> goes to the queue and is delivered at a safe pace.
   */
  async submit(items, country, bulk = false) {
    if (!this.canSendDirect(items, bulk)) return { mode: 'queue', results: this.enqueue(items, country) };

    const it = items[0];
    const to = normalizePhone(it?.to, country, true);
    if (!to) return { mode: 'direct', results: [{ to: it?.to, accepted: false, reason: 'invalid number' }] };
    const text = String(it?.text ?? '').trim().slice(0, cfg.maxText);
    if (!text) return { mode: 'direct', results: [{ to, accepted: false, reason: 'empty message' }] };
    // per-parent daily cap / duplicate text: same protection as the queue gives
    const rule = this.ruleFor(to, text);
    if (!rule.ok) return { mode: 'direct', results: [{ to, accepted: false, reason: rule.reason }] };

    this.directBusy = true;
    this.lastSendAt = Date.now(); // claim the slot so a second request right behind this one is queued
    try {
      const jid = await this.resolve(to);
      if (!jid) return { mode: 'direct', results: [{ to, accepted: false, reason: 'number not on WhatsApp' }] };
      await this.sock.sendPresenceUpdate('composing', jid);
      await sleep(Math.min(3000, Math.max(800, text.length * 20)) + rand(200, 800));
      await this.sock.sendMessage(jid, { text });
      try { await this.sock.sendPresenceUpdate('paused', jid); } catch { /* noop */ }
      this.guard.recordSent(to, text);
      this.lastSendAt = Date.now();
      this.persistSoon();
      return { mode: 'direct', results: [{ to, accepted: true, sent: true }] };
    } catch (e) {
      log.warn({ school: this.schoolId, e: e.message }, 'direct send failed');
      if (this.state !== 'connected') return { mode: 'queue', results: this.enqueue(items, country) }; // link dropped: retry after reconnect
      this.guard.recordFailure();
      this.persistSoon();
      return { mode: 'direct', results: [{ to, accepted: false, reason: 'send failed' }] };
    } finally {
      this.directBusy = false;
      if (this.queue.length) this.pump();
    }
  }

  /** Re-checks the limits later (rest, daily limit ...) and carries on by itself. */
  wakeIn(ms, reason) {
    this.waitReason = reason;
    clearTimeout(this.wakeTimer);
    this.wakeTimer = setTimeout(() => { this.wakeTimer = null; this.pump(); }, Math.max(1000, ms));
    log.info({ school: this.schoolId, reason, minutes: Math.round(ms / 6000) / 10, queued: this.queue.length }, 'queue waiting');
  }

  /** One drain loop per school. Sends at most one message at a time, always asking the guard first. */
  async pump() {
    if (this.working || this.state !== 'connected') return;
    if (this.directBusy) { this.wakeIn(2000, 'busy'); return; } // a single immediate send is in progress
    this.working = true;
    try {
      while (this.queue.length && this.state === 'connected') {
        // second number: only while the first one cannot send (daily limit reached / offline)
        if (this.isSecondary && !this.mayWork()) { this.wakeIn(60_000, 'standby'); break; }
        const c = this.guard.check();
        if (!c.ok) {
          // first number is full for today: the second number carries on with the shared queue
          if (!this.isSecondary && this.peer && c.reason === 'daily_limit') this.peer.pump();
          this.wakeIn(c.waitMs, c.reason); break;
        }
        this.waitReason = null;

        const m = this.queue[0];
        if (m.at && Date.now() - m.at > cfg.maxAgeMs) {
          log.info({ school: this.schoolId, to: m.to }, 'message dropped: waited too long in the queue');
          this.queue.shift(); this.persistSoon();
          continue;
        }
        const rule = this.ruleFor(m.to, m.text);
        if (!rule.ok) {
          log.info({ school: this.schoolId, to: m.to, reason: rule.reason }, 'message skipped to protect the number');
          this.queue.shift(); this.persistSoon();
          continue;
        }
        // Two numbers draw from ONE queue: take the message out now so the other number can never send it too.
        // (One number keeps the old behaviour: the message stays in the queue until it is really sent.)
        const claimed = !!this.peer;
        if (claimed) { this.queue.shift(); this.inflight = m; }

        // keep a natural gap after the previous message, even if that one was a direct send
        const since = Date.now() - this.lastSendAt;
        if (since < cfg.minDelay) await sleep(cfg.minDelay - since + rand(0, 2000));

        let sent = false;
        try {
          const jid = await this.resolve(m.to);
          if (jid) {
            // Look human: "typing…" for a time that grows with the message length, then send.
            await this.sock.sendPresenceUpdate('composing', jid);
            await sleep(Math.min(6000, Math.max(1200, m.text.length * 35)) + rand(300, 1500));
            await this.sock.sendMessage(jid, { text: m.text });
            try { await this.sock.sendPresenceUpdate('paused', jid); } catch { /* noop */ }
            this.guard.recordSent(m.to, m.text);
            this.lastSendAt = Date.now();
            sent = true;
          } else {
            log.info({ to: m.to }, 'number is not on WhatsApp, skipped');
          }
          if (!claimed) this.queue.shift();
          this.inflight = null;
        } catch (e) {
          log.warn({ e: e.message }, 'send failed');
          if (this.state !== 'connected') {            // link dropped mid-send: keep the message, retry after reconnect
            if (claimed) this.queue.unshift(m);
            this.inflight = null;
            this.persistSoon();
            if (this.peer) this.peer.pump();           // ...or let the other number send it meanwhile
            break;
          }
          if (!claimed) this.queue.shift(); // do not loop forever on a bad message
          this.inflight = null;
          this.guard.recordFailure();
        }
        this.persistSoon();
        if (!this.queue.length) break;
        // Random gap between messages: always 8-16 s (MIN/MAX_DELAY_MS). For a big queue (fee vouchers for a
        // whole school, 10+ waiting) the pattern is made less regular still, because a steady rhythm is what
        // automation detection looks for: sometimes a quick follow-up, sometimes a longer think, and an
        // occasional "got distracted" pause. Every school has its own loop, so none of this slows another school.
        let gap = rand(cfg.minDelay, cfg.maxDelay);
        if (sent && this.queue.length >= cfg.bulkFrom) {
          const r = Math.random();
          if (r < 0.15) gap = cfg.minDelay + rand(0, 2000);                       // quick follow-up
          else if (r < 0.30) gap = cfg.maxDelay - rand(0, 2000);                  // slower one
          if (Math.random() < 0.08) gap += rand(15_000, 45_000);                  // distracted for a moment
        } else if (sent && Math.random() < 0.1) gap += rand(20_000, 60_000);
        await sleep(gap);
      }
    } finally { this.working = false; }
  }

  /** number -> WhatsApp jid (or null when the number has no WhatsApp). Cached to avoid repeated lookups. */
  async resolve(to) {
    const hit = this.waCache.get(to);
    if (hit && Date.now() - hit.at < 7 * 24 * 3600_000) return hit.exists ? hit.jid : null;
    const [res] = (await this.sock.onWhatsApp(to)) || [];
    this.waCache.set(to, { jid: res?.jid, exists: !!res?.exists, at: Date.now() });
    return res?.exists ? res.jid : null;
  }

  async logout() {
    this.stopping = true;
    clearTimeout(this.retryTimer);
    clearTimeout(this.wakeTimer);
    clearTimeout(this.saveTimer); this.saveTimer = null;
    this.dropQueueIfAlone();
    try { await this.sock?.logout(); } catch { /* already closed */ }
    this.killSocket();
    fs.rmSync(this.dir, { recursive: true, force: true });
    this.guard = new SendGuard(cfg.guard, {});
    this.state = 'disconnected'; this.me = null; this.qr = null; this.pairingCode = null;
    this.linked = false; this.downAt = 0;
    if (this.peer) { if (this.queue.length) this.persist(); this.peer.pump(); }   // the other number keeps / takes over the waiting messages
  }
}

function getSession(schoolId, create = false) {
  const id = safeId(schoolId);
  if (!id) return null;
  if (!sessions.has(id) && create) {
    sessions.set(id, new Session(id));
    pairUp(baseId(id));
  }
  return sessions.get(id) || null;
}

/** Joins a school's two numbers so they share ONE queue. Does nothing for a school with a single number. */
function pairUp(base) {
  const sec = sessions.get(base + SEC);
  if (!sec) return;
  let pri = sessions.get(base);
  if (!pri) { pri = new Session(base); sessions.set(base, pri); }
  if (pri.peer === sec) return;
  const seen = new Set(pri.queue.map((m) => m.to + '\n' + m.text));
  for (const m of sec.queue) if (!seen.has(m.to + '\n' + m.text)) pri.queue.push(m);   // anything saved by the second number earlier
  sec.queue = pri.queue;                                                                // from now on: one shared array
  pri.peer = sec; sec.peer = pri;
  if (fs.existsSync(pri.dir)) fs.rmSync(path.join(sec.dir, 'queue.json'), { force: true }); // stale copy would resend after a restart
  pri.persistSoon();
}

/** Which of a school's numbers takes a new /send request: WhatsApp 1, until its daily limit is reached; then WhatsApp 2. */
function pickFront(schoolId) {
  const base = baseId(safeId(schoolId));
  const p = sessions.get(base) || null;
  const s = sessions.get(base + SEC) || null;
  const pOk = !!p && p.canQueue(), sOk = !!s && s.canQueue();
  if (!pOk && !sOk) return null;
  if (!sOk) return p;
  if (!pOk) return s;
  if (p.state === 'connected') { const c = p.guard.check(); return !c.ok && c.reason === 'daily_limit' ? s : p; }
  return s.mayWork() ? s : p;   // number 1 is only reconnecting: number 2 serves once number 1 has been offline for 2+ minutes
}

// ───────────────────────────── HTTP API ─────────────────────────────
const app = express();
app.disable('x-powered-by');
// the group route carries a picture: allow a bigger body there only, and check the key BEFORE reading it
app.use('/sessions/:schoolId/send-group', (req, res, next) => {
  if (req.get('x-api-key') !== cfg.apiKey) return res.status(401).json({ error: 'unauthorized' });
  next();
}, express.json({ limit: '8mb' }));
app.use(express.json({ limit: '1mb' }));
app.use((req, res, next) => {
  if (req.get('x-api-key') !== cfg.apiKey) return res.status(401).json({ error: 'unauthorized' });
  next();
});

// Coarse request-rate guard: a runaway client or loop on the backend cannot flood the gateway.
let hits = 0;
setInterval(() => { hits = 0; }, MIN).unref();
app.use((_req, res, next) => {
  if (++hits > cfg.apiPerMinute) return res.status(429).set('Retry-After', '30').json({ error: 'too many requests, slow down' });
  next();
});

app.get('/health', (_q, res) => res.json({ ok: true, sessions: sessions.size }));

// Start linking. body: { phone?: "923001234567" }  -> phone given = pairing-code mode, else QR mode
app.post('/sessions/:schoolId/connect', async (req, res) => {
  const s = getSession(req.params.schoolId, true);
  if (!s) return res.status(400).json({ error: 'bad schoolId' });
  if (s.state === 'connected') return res.json(s.view());
  const wantsCode = !!req.body?.phone;
  s.pairPhone = wantsCode ? normalizePhone(req.body.phone, req.body.country) : null;
  if (wantsCode && !s.pairPhone) return res.status(400).json({ error: 'invalid phone number' });
  s.qr = null; s.pairingCode = null;
  if (!s.linked) {   // never touch a session that already holds a linked account
    s.killSocket();
    try { fs.rmSync(s.dir, { recursive: true, force: true }); } catch { /* noop */ }
  }
  // start() itself closes any previous socket and ignores its late events, so no manual teardown here.
  try { await s.start(); } catch (e) { return res.status(500).json({ error: e.message }); }
  res.json(s.view());
});

app.get('/sessions/:schoolId/status', (req, res) => {
  const s = getSession(req.params.schoolId);
  res.json(s ? s.view() : { schoolId: safeId(req.params.schoolId), state: 'disconnected', connected: false });
});

app.post('/sessions/:schoolId/logout', async (req, res) => {
  const s = getSession(req.params.schoolId);
  if (s) await s.logout();
  res.json({ ok: true });
});

// The school's own daily sending limit from Settings. 0 / null = no daily limit.
// body: { dailyLimit: 150 }   (null / 0 = no daily limit)
app.put('/sessions/:schoolId/limits', (req, res) => {
  const second = safeId(req.params.schoolId).endsWith(SEC);
  const s = getSession(req.params.schoolId, !second);   // never create a second number just to set a limit
  if (!s && second) return res.json({ schoolId: safeId(req.params.schoolId), state: 'disconnected', connected: false });   // no second number linked: nothing to limit
  if (!s) return res.status(400).json({ error: 'bad schoolId' });
  s.guard.setUserLimit(req.body?.dailyLimit);
  s.persistSoon();
  res.json(s.view());
});

// body: { messages: [{ to, text }], country?, dailyLimit? }   (single send = one item)
// A single message (nothing waiting, not right behind another one) is sent immediately.
// Bulk requests (2+ messages), `bulk: true`, or messages in a row are QUEUED and delivered at a safe pace.
app.post('/sessions/:schoolId/send', async (req, res) => {
  const s = pickFront(req.params.schoolId);   // WhatsApp 1, or WhatsApp 2 once number 1 has reached its daily limit
  if (!s || !s.canQueue()) return res.status(409).json({ error: 'whatsapp not connected' });
  const items = Array.isArray(req.body?.messages) ? req.body.messages : [];
  if (!items.length || items.length > cfg.maxPerRequest) {
    return res.status(400).json({ error: `1..${cfg.maxPerRequest} messages required per request` });
  }
  if (req.body?.dailyLimit !== undefined) {
    s.guard.setUserLimit(req.body.dailyLimit);
    if (s.peer) s.peer.guard.setUserLimit(req.body.dailyLimit);   // the same limit applies to each of the school's numbers
  }
  const bulk = req.body?.bulk === true;
  if (!s.canSendDirect(items, bulk) && s.queue.length + items.length > cfg.maxQueue) {
    return res.status(429).set('Retry-After', '600').json({
      error: 'queue is full for this number, try again later', queued: s.queue.length, maxQueue: cfg.maxQueue,
    });
  }
  const { mode, results } = await s.submit(items, req.body?.country, bulk);
  res.json({ mode, via: s.isSecondary ? 2 : 1, results, queued: s.queue.length, etaMinutes: s.guard.etaMinutes(s.queue.length, cfg.minDelay, cfg.maxDelay) });
});

// ───────────────────── group posts (class diary -> class WhatsApp group) ─────────────────────
// Separate from /send: that one is built around parent phone numbers (queue, 4 per parent per day).
// A group post goes out right away (one at a time, a few seconds apart) with its own daily cap.
const groupRecent = new Recent(cfg.groupDupMs);
const groupDaily = new DailyCounter(cfg.groupDaily, cfg.guard.tz);
const groupSpacer = new Spacer(cfg.groupGapMs);
const groupCache = new Map();   // invite code -> { jid, name }

app.post('/sessions/:schoolId/send-group', async (req, res) => {
  const base = baseId(safeId(req.params.schoolId));
  const s = pickFront(base);
  if (!s || s.state !== 'connected' || !s.sock) return res.status(409).json({ ok: false, code: 'not_connected', error: 'whatsapp not connected' });

  const code = parseInviteCode(req.body?.groupLink);
  if (!code) return res.status(400).json({ ok: false, code: 'bad_link', error: 'not a WhatsApp group invite link' });
  const text = String(req.body?.text ?? '').trim();
  const hasImage = req.body?.image !== undefined && req.body?.image !== null && req.body?.image !== '';
  const img = hasImage ? decodeImage(req.body.image, cfg.groupMaxImage) : null;
  if (hasImage && !img) return res.status(400).json({ ok: false, code: 'bad_image', error: `the picture must be a JPEG or PNG of at most ${Math.round(cfg.groupMaxImage / 1048576)} MB` });
  if (!img && !text) return res.status(400).json({ ok: false, code: 'empty', error: 'nothing to send' });
  if (text.length > cfg.groupMaxText) return res.status(400).json({ ok: false, code: 'too_long', error: `message is too long (max ${cfg.groupMaxText} characters)` });
  const caption = String(req.body?.caption ?? '').trim().slice(0, 1000);
  if (!groupDaily.canSend(base)) return res.status(429).json({ ok: false, code: 'daily_cap', error: `daily group-post limit reached (${cfg.groupDaily})` });

  try {
    const out = await groupSpacer.run(base, async () => {
      // 1. invite link -> group id (cached; works without being a member)
      let g = groupCache.get(code);
      if (!g) {
        const info = await s.sock.groupGetInviteInfo(code);
        g = { jid: info.id, name: info.subject || '' };
        groupCache.set(code, g);
      }
      // 2. same text to the same group a moment ago (double click, retry loop)
      const dupKey = g.jid + '\n' + (img ? 'img:' + crypto.createHash('sha1').update(img.buf).digest('hex') : text);
      if (groupRecent.has(dupKey)) return { status: 409, body: { ok: false, code: 'duplicate', error: 'this exact message was just sent to this group' } };

      // 3. the linked number must already be in the group (joining is only done when the caller asks for it)
      let member = true;
      try { await s.sock.groupMetadata(g.jid); } catch { member = false; }
      if (!member) {
        if (req.body?.join !== true) {
          return { status: 403, body: { ok: false, code: 'not_member', error: "the school's WhatsApp number is not in this group. Join the group from that phone, then try again", group: g.name } };
        }
        await s.sock.groupAcceptInvite(code);
      }

      // 4. send
      await s.sock.sendPresenceUpdate('composing', g.jid);
      await sleep(rand(1200, 2500));
      await s.sock.sendMessage(g.jid, img ? { image: img.buf, mimetype: img.mime, caption } : { text });
      try { await s.sock.sendPresenceUpdate('paused', g.jid); } catch { /* noop */ }
      groupRecent.add(dupKey); groupDaily.hit(base); s.lastSendAt = Date.now();
      log.info({ school: base, group: g.name }, 'group post sent');
      return { status: 200, body: { ok: true, group: g.name, usedToday: groupDaily.used(base), dailyMax: cfg.groupDaily } };
    });
    res.status(out.status).json(out.body);
  } catch (e) {
    const msg = String(e?.message || e);
    log.warn({ school: base, e: msg }, 'group post failed');
    if (/item-not-found|gone|not-authorized|forbidden|bad-request|invalid/i.test(msg)) {
      groupCache.delete(code);
      return res.status(404).json({ ok: false, code: 'bad_group', error: 'this group link is invalid, revoked or expired' });
    }
    res.status(502).json({ ok: false, code: 'send_failed', error: 'WhatsApp rejected the send, try again shortly' });
  }
});

// A stray rejection inside Baileys must never kill the whole process: a crash drops EVERY school's
// WhatsApp at once and, under pm2/systemd, shows up as everything disconnecting and reconnecting.
process.on('unhandledRejection', (e) => log.error({ e: e?.message || String(e) }, 'unhandledRejection'));
process.on('uncaughtException', (e) => log.error({ e: e?.message || String(e) }, 'uncaughtException'));

// Save every queue on a clean shutdown so waiting messages are still there after a restart.
for (const sig of ['SIGINT', 'SIGTERM']) {
  process.on(sig, () => { for (const s of sessions.values()) s.persist(); process.exit(0); });
}

// Restore every previously linked school on boot (no QR needed again); their saved queue resumes by itself.
for (const dir of fs.readdirSync(cfg.sessionsDir)) {
  if (!fs.existsSync(path.join(cfg.sessionsDir, dir, 'creds.json'))) continue;
  getSession(dir, true).start().catch((e) => log.error(e, 'restore failed'));
}

app.listen(cfg.port, cfg.host, () => log.info(`WhatsApp service on ${cfg.host}:${cfg.port}`));
