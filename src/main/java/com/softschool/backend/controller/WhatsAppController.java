package com.softschool.backend.controller;

import com.softschool.backend.exception.WhatsAppBannedException;
import com.softschool.backend.model.WhatsAppConfig;
import com.softschool.backend.repository.WhatsAppConfigRepository;
import com.softschool.backend.security.SchoolSessionService;
import com.softschool.backend.service.DiaryGroupService;
import com.softschool.backend.service.WhatsAppService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * Settings > WhatsApp tab. Admin-only: SchoolAuthFilter protects /api/whatsapp and the teacher guard
 * denies teacher sessions by default. The school is ALWAYS taken from the signed session, never from
 * the request, so one school can never link, read or message through another school's number.
 */
@RestController
@RequestMapping("/api/whatsapp")
public class WhatsAppController {

    /** Highest daily limit a school can set, per WhatsApp number (the gateway enforces the same ceiling). */
    public static final int MAX_DAILY_LIMIT = 400;
    /** Longest class diary one group post may hold (the gateway enforces the same ceiling). */
    public static final int MAX_GROUP_TEXT = 6000;
    /** Largest diary picture accepted, as base64 characters (about 4 MB of image). */
    public static final int MAX_GROUP_IMAGE_B64 = 5_600_000;

    @Autowired private WhatsAppService wa;
    @Autowired private WhatsAppConfigRepository configRepo;
    @Autowired private DiaryGroupService diaryGroups;

    private static String school(HttpServletRequest r) {
        return (String) r.getAttribute(SchoolSessionService.SCHOOL_ID_ATTRIBUTE);
    }

    /**
     * Super-admin ban (school-specific or whole plan). Called first in every endpoint except status
     * (which reports the ban so the UI can hide the tab) and logout (so a school can still unlink).
     * Throws WhatsAppBannedException -> HTTP 403 {"error": "...", "code": "whatsapp_banned"}.
     */
    private void requireNotBanned(HttpServletRequest r) {
        String id = school(r);
        if (wa.isBanned(id)) throw new WhatsAppBannedException(id);
    }

    @GetMapping("/status")
    public Map<String, Object> status(HttpServletRequest r) {
        String id = school(r);
        if (wa.isBanned(id)) return Map.of("state", "banned", "connected", false, "banned", true);
        Map<String, Object> out = new java.util.HashMap<>(wa.status(id));
        out.put("config", wa.config(id));
        // fields the "Send to parents" popup shows
        Object lim = out.get("dailyLimit"), sent = out.get("sentToday"), queued = out.get("queued");
        // second WhatsApp number (only when the super admin enabled Dual WhatsApp)
        Map<String, Object> dual = wa.dualInfo(id);
        out.put("dual", dual);
        if (lim instanceof Number l && sent instanceof Number s) {
            int q = queued instanceof Number n ? n.intValue() : 0;
            int cap = l.intValue(), used = s.intValue();
            if (dual.get("second") instanceof Map<?, ?> sec && Boolean.TRUE.equals(sec.get("connected"))
                    && sec.get("dailyLimit") instanceof Number l2 && sec.get("sentToday") instanceof Number s2) {
                cap += l2.intValue(); used += s2.intValue();     // both numbers' limits count
            }
            out.put("dailyCap", cap);
            out.put("remainingToday", Math.max(0, cap - used - q));
        }
        out.put("quietNow", false);
        out.put("maxPerSend", WhatsAppService.MAX_PER_SEND);
        return out;
    }

    /** body: {} for QR mode, or {"phone":"03001234567"} for the 8-character pairing-code mode. */
    @PostMapping("/connect")
    public ResponseEntity<?> connect(HttpServletRequest r, @RequestBody(required = false) Map<String, String> body) {
        requireNotBanned(r);
        if (!wa.isConfigured()) return ResponseEntity.status(503).body(Map.of("error", "WhatsApp service is not configured on the server."));
        try {
            return ResponseEntity.ok(wa.connect(school(r), body == null ? null : body.get("phone")));
        } catch (Exception e) {
            return ResponseEntity.status(502).body(Map.of("error", "WhatsApp service is unreachable."));
        }
    }

    @PostMapping("/logout")
    public ResponseEntity<?> logout(HttpServletRequest r) {
        try { wa.logout(school(r)); } catch (Exception ignored) { /* nothing linked */ }
        return ResponseEntity.ok(Map.of("ok", true));
    }

    // ── second WhatsApp number ("slot 2"): only for schools where the super admin enabled Dual WhatsApp ──

    /** Same body as /connect: {} for QR mode, or {"phone":"03001234567"} for the pairing-code mode. */
    @PostMapping("/slot2/connect")
    public ResponseEntity<?> connectSecond(HttpServletRequest r, @RequestBody(required = false) Map<String, String> body) {
        requireNotBanned(r);
        if (!wa.isConfigured()) return ResponseEntity.status(503).body(Map.of("error", "WhatsApp service is not configured on the server."));
        if (!wa.isDualAllowed(school(r)))
            return ResponseEntity.status(403).body(Map.of("error", "Dual WhatsApp is not enabled for this school. Ask the administrator to enable it.", "code", "dual_not_allowed"));
        try {
            return ResponseEntity.ok(wa.connectSecond(school(r), body == null ? null : body.get("phone")));
        } catch (Exception e) {
            return ResponseEntity.status(502).body(Map.of("error", "WhatsApp service is unreachable."));
        }
    }

    /** Always allowed (even after the school lost the second number) so it can still be unlinked. */
    @PostMapping("/slot2/logout")
    public ResponseEntity<?> logoutSecond(HttpServletRequest r) {
        try { wa.logoutSecond(school(r)); } catch (Exception ignored) { /* nothing linked */ }
        return ResponseEntity.ok(Map.of("ok", true));
    }

    @PutMapping("/config")
    public WhatsAppConfig saveConfig(HttpServletRequest r, @RequestBody Map<String, Object> in) {
        requireNotBanned(r);
        WhatsAppConfig c = wa.config(school(r));
        if (in.containsKey("enabled")) c.setEnabled(Boolean.TRUE.equals(in.get("enabled")));
        if (in.containsKey("notifyAbsent")) c.setNotifyAbsent(Boolean.TRUE.equals(in.get("notifyAbsent")));
        if (in.get("dailyLimit") instanceof Number n) {
            int v = n.intValue();
            // never more than 400 messages a day per WhatsApp number; messages over the limit wait in the queue, they are not refused
            c.setDailyLimit(v <= 0 ? null : Math.max(10, Math.min(v, MAX_DAILY_LIMIT)));
            wa.pushLimit(school(r), c.getDailyLimit());
        }
        if (in.containsKey("notifyVoucher")) c.setNotifyVoucher(Boolean.TRUE.equals(in.get("notifyVoucher")));
        if (in.containsKey("notifyPayment")) c.setNotifyPayment(Boolean.TRUE.equals(in.get("notifyPayment")));
        if (in.containsKey("notifyReminder")) c.setNotifyReminder(Boolean.TRUE.equals(in.get("notifyReminder")));
        if (in.get("reminderBeforeDays") instanceof String d) c.setReminderBeforeDays(cleanDays(d));
        if (in.get("reminderAfterDays") instanceof String d) c.setReminderAfterDays(cleanDays(d));
        if (in.containsKey("reminderOnDue")) c.setReminderOnDue(Boolean.TRUE.equals(in.get("reminderOnDue")));
        if (in.get("absentTemplate") instanceof String s) c.setAbsentTemplate(clip(s));
        if (in.get("voucherTemplate") instanceof String s) c.setVoucherTemplate(clip(s));
        if (in.get("reminderTemplate") instanceof String s) c.setReminderTemplate(clip(s));
        if (in.get("paymentTemplate") instanceof String s) c.setPaymentTemplate(clip(s));
        if (in.get("paymentFamilyTemplate") instanceof String s) c.setPaymentFamilyTemplate(clip(s));
        if (in.get("absentFamilyTemplate") instanceof String s) c.setAbsentFamilyTemplate(clip(s));
        if (in.get("voucherFamilyTemplate") instanceof String s) c.setVoucherFamilyTemplate(clip(s));
        if (in.get("reminderFamilyTemplate") instanceof String s) c.setReminderFamilyTemplate(clip(s));
        return configRepo.save(c);
    }

    @PostMapping("/test")
    public ResponseEntity<?> test(HttpServletRequest r, @RequestBody Map<String, String> in) {
        requireNotBanned(r);
        String phone = in.get("phone");
        if (phone == null || phone.isBlank()) return ResponseEntity.badRequest().body(Map.of("error", "phone is required"));
        String text = in.getOrDefault("text", "").isBlank()
                ? "Test message from your school management system. WhatsApp automation is working."
                : clip(in.get("text"));
        // Unique suffix: the gateway refuses the same text to the same number twice in 24 h ("duplicate").
        if (in.getOrDefault("text", "").isBlank()) text += " [" + java.time.LocalTime.now().withNano(0) + "]";
        List<Map<String, Object>> res = wa.sendRaw(school(r), List.of(Map.of("to", phone, "text", text)));
        if (res == null) return ResponseEntity.status(409).body(Map.of("error", "WhatsApp is not connected or the gateway is unreachable."));
        Map<String, Object> first = res.isEmpty() ? Map.of() : res.get(0);
        if (!Boolean.TRUE.equals(first.get("accepted"))) {
            return ResponseEntity.status(422).body(Map.of("error", "Not sent: " + friendly(String.valueOf(first.get("reason")))));
        }
        return ResponseEntity.ok(Map.of("ok", true, "sent", Boolean.TRUE.equals(first.get("sent"))));
    }

    // ───────────────────────── Diary page: class cards -> class WhatsApp groups ─────────────────────────

    /** Saved subjects + group link of every class: [{className, groupLink, subjects:[..]}]. */
    @GetMapping("/diary/classes")
    public Map<String, Object> diaryClasses(HttpServletRequest r) {
        return Map.of("classes", diaryGroups.load(school(r)));
    }

    /** body: {classes:[{className, groupLink, subjects:[..]}]} replaces the school's whole Diary setup. */
    @PutMapping("/diary/classes")
    public ResponseEntity<?> saveDiaryClasses(HttpServletRequest r, @RequestBody Map<String, Object> in) {
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> list = in.get("classes") instanceof List<?> l ? (List<Map<String, Object>>) l : null;
        String err;
        try { err = diaryGroups.replace(school(r), list); }
        catch (ClassCastException e) { err = "classes must be a list of objects"; }
        if (err != null) return ResponseEntity.badRequest().body(Map.of("error", err));
        return ResponseEntity.ok(Map.of("ok", true));
    }

    /**
     * Posts a class diary to that class's WhatsApp group.
     * body: {image?, caption?, text?, groupLink?, className?}
     *   image   = the diary picture, base64 (JPEG or PNG, data: URL allowed)   -> sent as a picture with `caption`
     *   text    = plain text, used when there is no picture
     * When groupLink is missing the saved link of className is used.
     * The school is always the one in the signed session, so a school can only post through its own number.
     * (A literal path: Spring picks it before /send/{kind}.)
     */
    @PostMapping("/send/group")
    public ResponseEntity<?> sendToGroup(HttpServletRequest r, @RequestBody Map<String, Object> in) {
        requireNotBanned(r);
        if (!wa.isConfigured()) return ResponseEntity.status(503).body(Map.of("error", "WhatsApp service is not configured on the server."));
        String id = school(r);
        if (!wa.config(id).isOn()) return ResponseEntity.status(409).body(Map.of("error", "Turn WhatsApp automation on first.", "code", "automation_off"));

        String text = in.get("text") instanceof String t ? t.trim() : "";
        String image = in.get("image") instanceof String i ? i.trim() : "";
        String caption = in.get("caption") instanceof String c0 ? c0.trim() : "";
        if (text.isEmpty() && image.isEmpty()) return ResponseEntity.badRequest().body(Map.of("error", "The diary is empty.", "code", "empty"));
        if (text.length() > MAX_GROUP_TEXT)
            return ResponseEntity.badRequest().body(Map.of("error", "The diary is too long (max " + MAX_GROUP_TEXT + " characters).", "code", "too_long"));
        if (image.length() > MAX_GROUP_IMAGE_B64)
            return ResponseEntity.badRequest().body(Map.of("error", "The diary picture is too big.", "code", "bad_image"));
        if (caption.length() > 1000) caption = caption.substring(0, 1000);

        String link = in.get("groupLink") instanceof String l ? l.trim() : "";
        if (link.isEmpty() && in.get("className") instanceof String c) {
            String saved = diaryGroups.linkOf(id, c.trim());
            if (saved != null) link = saved;
        }
        if (link.isEmpty()) return ResponseEntity.badRequest().body(Map.of("error", "No WhatsApp group is linked to this class.", "code", "no_link"));
        if (!DiaryGroupService.validLink(link))
            return ResponseEntity.badRequest().body(Map.of("error", "That is not a WhatsApp group invite link.", "code", "bad_link"));

        Map<String, Object> res = wa.sendToClassGroup(id, link, text, image, caption, Boolean.TRUE.equals(in.get("join")));
        int status = res.get("status") instanceof Number n ? n.intValue() : 502;
        res.remove("status");
        if (status >= 200 && status < 300) return ResponseEntity.ok(res);
        // pass the gateway's own message through ("not in this group", "link revoked", "daily limit", ...)
        Object msg = res.get("error");
        res.put("error", msg instanceof String ? msg : "Could not send to the group.");
        return ResponseEntity.status(status == 429 ? 429 : (status >= 400 && status < 500 ? status : 502)).body(res);
    }

    private static String friendly(String reason) {
        return switch (reason) {
            case "duplicate" -> "the same text was already sent to this number in the last 24 hours.";
            case "recipient_cap" -> "this parent number already received the maximum of 4 messages today.";
            case "number not on WhatsApp" -> "this number is not on WhatsApp.";
            case "invalid number" -> "the phone number is not valid.";
            case "send failed" -> "WhatsApp rejected the send, try again shortly.";
            default -> reason;
        };
    }

    /** Popup data: classes, then (for a chosen class) sections and students with parent numbers and fee balance. */
    @GetMapping("/recipients")
    public Map<String, Object> recipients(HttpServletRequest r,
                                          @RequestParam(required = false) String className,
                                          @RequestParam(required = false) String section,
                                          @RequestParam(required = false) String monthKey) {
        requireNotBanned(r);
        return wa.recipients(school(r), className, section, monthKey);
    }

    /** kind = fee | attendance. body: {regNos:[...], className, section, monthKey, onlyUnpaid, days} */
    @PostMapping("/send/{kind}")
    public ResponseEntity<?> sendToParents(HttpServletRequest r, @PathVariable String kind,
                                           @RequestBody Map<String, Object> in) {
        requireNotBanned(r);
        if (!List.of("fee", "attendance").contains(kind))
            return ResponseEntity.badRequest().body(Map.of("error", "Unknown message type."));
        if (!wa.isConfigured()) return ResponseEntity.status(503).body(Map.of("error", "WhatsApp service is not configured on the server."));
        String id = school(r);
        if (!wa.config(id).isOn()) return ResponseEntity.status(409).body(Map.of("error", "Turn WhatsApp automation on first."));
        if (!(in.get("regNos") instanceof List<?> ids) || ids.isEmpty())
            return ResponseEntity.badRequest().body(Map.of("error", "Choose at least one parent."));
        if (ids.size() > WhatsAppService.MAX_PER_SEND)
            return ResponseEntity.badRequest().body(Map.of("error", "Only " + WhatsAppService.MAX_PER_SEND + " parents can be messaged at one time."));
        Map<String, Object> out = wa.sendToParents(id, kind, in);
        if (Boolean.FALSE.equals(out.get("gatewayOk")) && ((Number) out.get("queued")).intValue() == 0)
            return ResponseEntity.status(409).body(Map.of("error", "WhatsApp is not connected or the service is unreachable. Nothing was sent."));
        return ResponseEntity.ok(out);
    }

    /** "3, 1,1,x,99" -> "1,3": keeps only whole days 1..30, sorted, no duplicates. */
    private static String cleanDays(String csv) {
        java.util.TreeSet<Integer> days = new java.util.TreeSet<>();
        for (String p : csv.split(",")) {
            try { int d = Integer.parseInt(p.trim()); if (d >= 1 && d <= 30) days.add(d); }
            catch (NumberFormatException ignored) { }
        }
        return days.stream().map(String::valueOf).collect(java.util.stream.Collectors.joining(","));
    }

    private static String clip(String s) { return s.length() > 1000 ? s.substring(0, 1000) : s; }
}
