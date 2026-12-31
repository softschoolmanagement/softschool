# WhatsApp parent automation (Baileys)

```
Browser (sms1 Settings → WhatsApp)  →  Spring Boot (sms2)  →  whatsapp-service (Node + Baileys)  →  WhatsApp
```
Each school links **its own number** (one Baileys session per `schoolId`). Parents see messages from that school's number.

## A. One-time server setup (you, the software owner)

1. Run the gateway on the same VPS as the backend (Node 20+):
   ```bash
   cd whatsapp-service
   cp .env.example .env        # set API_KEY (openssl rand -base64 32)
   npm install
   npm install -g pm2 && pm2 start server.js --name wa-gateway && pm2 save && pm2 startup
   ```
   (or `docker build -t wa-gateway . && docker run -d -p 127.0.0.1:3001:3001 -v wa_sessions:/app/sessions --env-file .env wa-gateway`)
2. In the backend `.env` set `WHATSAPP_API_KEY=<same key>` (and `WHATSAPP_SERVICE_URL` if not on the same machine), restart Spring Boot. Tables `whatsapp_config` / `whatsapp_log` are created automatically.
3. Keep port 3001 **private** (localhost / firewall). Only Spring Boot should reach it.
4. **Back up `whatsapp-service/sessions/`** — it holds every school's login. Lose it and every school must re-scan.
5. Deploy the updated frontend (`settings.html`, `settings.js`, `shared-data.js`, `whatsapp-settings.js`).

## B. What a school must do (5 minutes)

1. Get a **dedicated number** (a spare SIM) with WhatsApp or WhatsApp Business installed on a phone. Don't use the principal's personal number.
2. Log in → **Settings → WhatsApp** → **Show QR code**.
3. On that phone: WhatsApp → **Linked devices → Link a device** → scan. (No camera access? Enter the number, click *Get link code*, then on the phone choose *Link with phone number instead* and type the code.)
4. Status turns **Connected**. Tick **Turn automation ON**, choose *Absent Alert*, *Fee Voucher*, *Fee Paid* and/or *Fee Reminder*, edit the message text, **Save**, then **Send test** to your own number.
5. Make sure each student has the parent's **WhatsApp Number** filled in (Students → WhatsApp Number, e.g. `03XX-XXXXXXX` or `+92 3XX XXXXXXX`). Messages go to this number only, never to the primary phone. Empty, wrong or placeholder numbers (like `11111`, `0300-0000000`, `0300-1234567`) are skipped automatically.
6. Keep that phone charged and online (opens WhatsApp at least once every ~2 weeks, or WhatsApp unlinks it).

After that: marking a student **absent** (by teacher, admin or biometric save) messages the parent once per day; recording a fee payment (*Fee Paid* switch, on by default) tells the parent what was received and what remains, in ONE message when several brothers / sisters are paid within 2 minutes of each other; *Send a message to parents now* broadcasts announcements/fee reminders to a class or everyone.

## C. Rules that keep the number safe
- Baileys is **unofficial** — WhatsApp can ban numbers that look like spam. Use a dedicated number, let it live a few days on WhatsApp first, ask parents to save the number, and only send useful messages.
- The gateway already spaces messages 8–16 s apart (random, per school queue), caps 400 per day **per WhatsApp number** (a school can set a lower limit in Settings, never a higher one), and skips numbers not on WhatsApp. Messages over the limit are never refused: they wait in the queue and go out automatically after the daily reset (midnight, `SEND_TZ`).
- If you need guaranteed delivery at scale, the official WhatsApp Business Cloud API is the only fully safe route.

## D. Two WhatsApp numbers (large schools)
A school with **more than 500 active students** sees **Settings → WhatsApp → Second WhatsApp Number** automatically. The super admin can switch it on for any other school too: **Manage school → App type & pricing → "Two WhatsApp numbers (dual sending)"** (schools in the list that can use two numbers carry a green **x2** badge).

- The school links the second number exactly like the first one (QR code or link code).
- Both numbers share **one queue**. **Number 1 sends until it reaches its daily limit (max 400), then number 2 carries on.** If both are at their limit the rest waits in the queue and number 1 starts again after the daily reset. Nothing is refused, nothing is lost.
- A short rest between batches or a brief reconnect of number 1 does *not* move traffic to number 2; if number 1 is offline for 2+ minutes, or unlinked, number 2 sends.
- A parent counts messages from both numbers (at most 4 a day, and the same text is never sent twice), so switching numbers never doubles what one parent receives.
- The gateway keeps the second number under the session id `<schoolId>__w2` (its own folder in `sessions/` — back it up too). The backend only lets schools that are allowed to use two numbers link it.
- If the super admin switches the option off for a school with 500 students or fewer, its second number is unlinked.

## E. One message per family (siblings)
Children count as one family when they share a **sibling group** (Mark as Sibling / the automatic father-CNIC link) **or the same guardian name**, **and the same WhatsApp number** (the message goes to that number; only active students).

| Message | What the parent gets |
|---|---|
| **Absent alert** | A child with siblings waits a little. When the siblings' attendance is marked (or after `whatsapp.sibling-absent-wait-minutes`, default 15, quiet time; never more than 60) the parent gets **one** message with everyone absent today and how many. If only one child is absent the normal single alert is sent, as before. A mark corrected to *present* while waiting sends nothing. |
| **Fee voucher** | One message listing every child's total and payable, plus the family total. It goes out as soon as all the siblings' vouchers are generated (or `whatsapp.sibling-voucher-wait-seconds`, default 120, after the last one). |
| **Fee reminder** | One reminder per family, listing only children who still owe, with the family total. |

- A student whose **fee is 0** gets no voucher message and no reminder, and is left out of the family message.
- The wording of the three family messages is editable in Settings (**Parents with more than one child**); placeholders: `{children}` `{count}` `{student}` `{school}` and `{date}` / `{amount}` `{balance}` `{month}` `{duedate}`.
- Waiting messages are held in memory for a few minutes; on a normal restart they are sent straight away with the siblings known so far.
- The manual **Send to parents** popup is unchanged (one message per selected student).

## F. Tests
`cd whatsapp-service && node safety.test.mjs` (limits / rules) and `node test/dual.test.mjs` (two-number switching, queue and reset, using a fake WhatsApp socket — no real numbers needed).

