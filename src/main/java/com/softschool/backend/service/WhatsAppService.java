package com.softschool.backend.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.softschool.backend.model.Attendance;
import com.softschool.backend.model.Finance;
import com.softschool.backend.model.School;
import com.softschool.backend.model.SchoolSettings;
import com.softschool.backend.model.Student;
import com.softschool.backend.model.WhatsAppConfig;
import com.softschool.backend.model.WhatsAppLog;
import com.softschool.backend.repository.AttendanceRepository;
import com.softschool.backend.repository.FinanceRepository;
import com.softschool.backend.repository.SchoolRepository;
import com.softschool.backend.repository.SchoolSettingsRepository;
import com.softschool.backend.repository.StudentRepository;
import com.softschool.backend.repository.WhatsAppConfigRepository;
import com.softschool.backend.repository.WhatsAppLogRepository;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.client.RestClient;

import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Talks to the Baileys gateway (whatsapp-service/). Every school links ITS OWN WhatsApp number, so a
 * school's parents always hear from that school's number. All sending is fire-and-forget on a
 * background thread: a WhatsApp problem must never make saving attendance or a fee payment fail.
 */
@Service
public class WhatsAppService {
    private static final Logger log = LoggerFactory.getLogger(WhatsAppService.class);
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("EEE, d MMM yyyy", Locale.ENGLISH);

    @Value("${whatsapp.service-url:http://127.0.0.1:3001}") private String serviceUrl;
    @Value("${whatsapp.api-key:}") private String apiKey;
    @Value("${whatsapp.default-country-code:92}") private String countryCode;
    // How long an absent alert / fee-voucher alert waits for the child's brothers and sisters, so a parent gets ONE message.
    @Value("${whatsapp.sibling-absent-wait-minutes:15}") private int siblingAbsentWaitMin;        // quiet time after the last sibling was marked absent
    @Value("${whatsapp.sibling-absent-max-wait-minutes:60}") private int siblingAbsentMaxWaitMin; // never wait longer than this in total
    @Value("${whatsapp.sibling-voucher-wait-seconds:120}") private int siblingVoucherWaitSec;
    @Value("${whatsapp.sibling-voucher-max-wait-seconds:900}") private int siblingVoucherMaxWaitSec;
    @Value("${whatsapp.sibling-payment-wait-seconds:120}") private int siblingPaymentWaitSec;         // quiet time after the last sibling's fee was paid
    @Value("${whatsapp.sibling-payment-max-wait-seconds:600}") private int siblingPaymentMaxWaitSec;

    @Autowired private WhatsAppConfigRepository configRepo;
    @Autowired private WhatsAppLogRepository logRepo;
    @Autowired private StudentRepository studentRepository;
    @Autowired private SchoolSettingsRepository settingsRepository;
    @Autowired private FinanceRepository financeRepository;
    @Autowired private AttendanceRepository attendanceRepository;
    @Autowired private PlanEnforcementService planEnforcement;
    @Autowired private SchoolRepository schoolRepository;
    private final ObjectMapper objectMapper = new ObjectMapper();

    /**
     * One background worker PER SCHOOL. Before, a single shared pool of 2 threads served every school, so one
     * school's slow step (waiting for its fee ledger, a slow or hung gateway call for its number) made the
     * other schools' absent / voucher messages wait behind it. Now each school's jobs run one after another
     * on that school's own thread, and a school that is stuck or busy never delays another school.
     * Idle workers shut down by themselves after a minute, so thousands of schools cost nothing.
     */
    private final Map<String, ExecutorService> schoolPools = new ConcurrentHashMap<>();

    private ExecutorService poolFor(String schoolId) {
        return schoolPools.computeIfAbsent(schoolId, id -> {
            ThreadPoolExecutor ex = new ThreadPoolExecutor(1, 1, 60L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), r -> {
                Thread t = new Thread(r, "whatsapp-notify-" + id);
                t.setDaemon(true);
                return t;
            });
            ex.allowCoreThreadTimeOut(true);
            return ex;
        });
    }

    /** Runs a job on this school's own worker (same order as submitted, never blocked by another school). */
    private void submitFor(String schoolId, Runnable job) {
        poolFor(schoolId == null ? "_none" : schoolId).submit(job);
    }

    private volatile RestClient client;

    private RestClient http() {
        if (client == null) {
            SimpleClientHttpRequestFactory f = new SimpleClientHttpRequestFactory();
            f.setConnectTimeout(3000);
            f.setReadTimeout(30000);
            client = RestClient.builder().requestFactory(f).baseUrl(serviceUrl)
                    .defaultHeader("x-api-key", apiKey).build();
        }
        return client;
    }

    public boolean isConfigured() { return apiKey != null && !apiKey.isBlank(); }

    /**
     * True when the super admin banned WhatsApp for this school (directly or via its plan).
     * Every outgoing path below checks this, so a ban stops automatic alerts, fee reminders,
     * broadcasts and manual sends alike - not just the Settings screen.
     */
    public boolean isBanned(String schoolId) { return planEnforcement.isWhatsAppBanned(schoolId); }

    /** Unlinks the school's WhatsApp number in the background (used when a ban is switched on). Never throws. */
    public void disconnectQuietly(String schoolId) {
        if (!isConfigured() || schoolId == null) return;
        submitFor(schoolId, () -> {
            try { logout(schoolId); }
            catch (Exception ignored) { /* nothing was linked, or the gateway is down */ }
            try { logoutSecond(schoolId); }
            catch (Exception ignored) { /* no second number, or the gateway is down */ }
        });
    }

    // ─────────────── DUAL WHATSAPP (two numbers for large schools) ───────────────
    /** Schools with MORE than this many active students may link a second WhatsApp number automatically. */
    public static final int DUAL_STUDENT_THRESHOLD = 500;
    /** The gateway keeps a school's second number under this suffix (see whatsapp-service/server.js). */
    private static final String SECOND = "__w2";

    private static String secondId(String schoolId) { return schoolId + SECOND; }

    /**
     * True only when the super admin switched on "Dual WhatsApp" for this school (School.whatsappDual).
     * The Settings screen shows the second number only then; the student count no longer matters.
     */
    public boolean isDualAllowed(String schoolId) {
        if (schoolId == null || schoolId.isBlank()) return false;
        School sc = schoolRepository.findBySchoolId(schoolId).orElse(null);
        if (sc == null) return false;
        // Dual WhatsApp is shown to a school ONLY when the super admin enabled it (and WhatsApp automation is on).
        return Boolean.TRUE.equals(sc.getWhatsappDual()) && !Boolean.FALSE.equals(sc.getWhatsappAutomation());
    }

    /** Status of the school's second number (same shape as status()). Never throws. */
    @SuppressWarnings("unchecked")
    public Map<String, Object> statusSecond(String schoolId) {
        if (!isConfigured()) return Map.of("state", "not_configured", "connected", false, "slot", 2);
        try {
            return http().get().uri("/sessions/{id}/status", secondId(schoolId)).retrieve().body(Map.class);
        } catch (Exception e) {
            return Map.of("state", "service_down", "connected", false, "slot", 2);
        }
    }

    /** Starts linking the second number (QR, or the 8-character code when a phone number is given). */
    @SuppressWarnings("unchecked")
    public Map<String, Object> connectSecond(String schoolId, String phone) {
        Map<String, Object> body = new HashMap<>();
        if (phone != null && !phone.isBlank()) { body.put("phone", phone); body.put("country", countryCode); }
        return http().post().uri("/sessions/{id}/connect", secondId(schoolId))
                .contentType(MediaType.APPLICATION_JSON).body(body).retrieve().body(Map.class);
    }

    public void logoutSecond(String schoolId) {
        http().post().uri("/sessions/{id}/logout", secondId(schoolId)).retrieve().toBodilessEntity();
    }

    /** Super admin changed the "Dual WhatsApp" switch / the plan: unlink the second number if the school may no longer have one. */
    public void dualSettingChanged(String schoolId) {
        if (!isConfigured() || schoolId == null || isDualAllowed(schoolId)) return;
        submitFor(schoolId, () -> {
            try { logoutSecond(schoolId); }
            catch (Exception ignored) { /* nothing was linked, or the gateway is down */ }
        });
    }

    /**
     * What the Settings screen needs about the second number: {allowed:false} for a normal school, or
     * {allowed:true, threshold:500, second:{...gateway status...}}.
     */
    public Map<String, Object> dualInfo(String schoolId) {
        Map<String, Object> out = new HashMap<>();
        boolean allowed = isDualAllowed(schoolId);
        out.put("allowed", allowed);
        if (allowed) {
            out.put("threshold", DUAL_STUDENT_THRESHOLD);
            out.put("second", statusSecond(schoolId));
        }
        return out;
    }

    // ─────────────── config ───────────────
    public WhatsAppConfig config(String schoolId) {
        return configRepo.findBySchoolId(schoolId).orElseGet(() -> {
            WhatsAppConfig c = new WhatsAppConfig();
            c.setSchoolId(schoolId);
            return configRepo.save(c);
        });
    }

    // ─────────────── session control (used by the Settings tab) ───────────────
    @SuppressWarnings("unchecked")
    public Map<String, Object> status(String schoolId) {
        if (isBanned(schoolId)) return Map.of("state", "banned", "connected", false, "banned", true);
        if (!isConfigured()) return Map.of("state", "not_configured", "connected", false);
        try {
            return http().get().uri("/sessions/{id}/status", schoolId).retrieve().body(Map.class);
        } catch (Exception e) {
            return Map.of("state", "service_down", "connected", false);
        }
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> connect(String schoolId, String phone) {
        Map<String, Object> body = new HashMap<>();
        if (phone != null && !phone.isBlank()) { body.put("phone", phone); body.put("country", countryCode); }
        return http().post().uri("/sessions/{id}/connect", schoolId)
                .contentType(MediaType.APPLICATION_JSON).body(body).retrieve().body(Map.class);
    }

    public void logout(String schoolId) {
        http().post().uri("/sessions/{id}/logout", schoolId).retrieve().toBodilessEntity();
    }

    /** Tells the gateway this school's own daily limit right away (it is also sent along with every batch). */
    public void pushLimit(String schoolId, Integer dailyLimit) {
        if (!isConfigured()) return;
        try {
            Map<String, Object> body = new HashMap<>();
            body.put("dailyLimit", dailyLimit == null ? 0 : dailyLimit);
            http().put().uri("/sessions/{id}/limits", schoolId).contentType(MediaType.APPLICATION_JSON)
                    .body(body).retrieve().toBodilessEntity();
            // the same limit applies to each of the school's numbers (a no-op when there is no second number)
            if (isDualAllowed(schoolId)) {
                http().put().uri("/sessions/{id}/limits", secondId(schoolId)).contentType(MediaType.APPLICATION_JSON)
                        .body(body).retrieve().toBodilessEntity();
            }
        } catch (Exception e) { log.warn("WhatsApp limit not pushed for {}: {}", schoolId, e.getMessage()); }
    }

    /**
     * Hands messages to the gateway. The gateway decides how they go out: ONE message is sent immediately
     * (when nothing is waiting and nothing was sent a moment ago); 2+ messages in one request, or messages
     * right behind each other, wait in the queue and are delivered slowly (limits, rests between batches).
     * "true" means accepted, not necessarily delivered yet. False when WhatsApp is not connected or the queue is full.
     */
    /**
     * Hands messages to the gateway and returns its per-message results (same order as the input), or null when
     * the gateway could not be reached / refused the whole request (not connected, bad key, queue full).
     * Each result looks like {to, accepted, reason?}. HTTP 200 does NOT mean every message was accepted:
     * the gateway refuses single messages (duplicate, recipient_cap, number not on WhatsApp ...) inside a 200.
     */
    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> sendRaw(String schoolId, List<Map<String, String>> messages) {
        return sendRaw(schoolId, messages, false);
    }

    /** bulk = true tells the gateway to always queue (never send instantly), so the message is paced like the rest of a big run. */
    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> sendRaw(String schoolId, List<Map<String, String>> messages, boolean bulk) {
        if (!isConfigured() || messages.isEmpty()) return null;
        if (isBanned(schoolId)) return null;          // banned by the super admin: nothing leaves, whatever called us
        try {
            Map<String, Object> body = new HashMap<>();
            body.put("messages", messages);
            body.put("country", countryCode);
            if (bulk) body.put("bulk", true);
            WhatsAppConfig cfg = configRepo.findBySchoolId(schoolId).orElse(null);
            if (cfg != null && cfg.getDailyLimit() != null) body.put("dailyLimit", cfg.getDailyLimit());
            Map<String, Object> res = http().post().uri("/sessions/{id}/send", schoolId)
                    .contentType(MediaType.APPLICATION_JSON).body(body).retrieve().body(Map.class);
            Object r = res == null ? null : res.get("results");
            return r instanceof List<?> ? (List<Map<String, Object>>) r : null;
        } catch (Exception e) {
            log.warn("WhatsApp send skipped for {}: {}", schoolId, e.getMessage());
            return null;
        }
    }

    /**
     * Posts one message to a WhatsApp GROUP (class diary) through the school's linked number: the diary picture
     * (base64 JPEG/PNG, with a short caption) or, when there is no picture, plain text.
     * Returns {status, ok, ...gateway fields}. Never throws: an unreachable gateway comes back as status 502.
     * The gateway answers 4xx for expected problems (not in the group, bad link, duplicate, daily cap),
     * and its {code, error} is passed on unchanged so the Diary page can show it.
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> sendToClassGroup(String schoolId, String groupLink, String text, String image, String caption, boolean join) {
        Map<String, Object> out = new HashMap<>();
        if (!isConfigured() || isBanned(schoolId)) {
            out.put("status", 503); out.put("ok", false); out.put("error", "WhatsApp service is not available."); return out;
        }
        try {
            Map<String, Object> body = new HashMap<>();
            body.put("groupLink", groupLink); body.put("text", text == null ? "" : text); if (join) body.put("join", true);
            if (image != null && !image.isBlank()) { body.put("image", image); body.put("caption", caption == null ? "" : caption); }
            ResponseEntity<Map> res = http().post().uri("/sessions/{id}/send-group", schoolId)
                    .contentType(MediaType.APPLICATION_JSON).body(body)
                    .retrieve().onStatus(HttpStatusCode::isError, (rq, rs) -> { /* handled below */ })
                    .toEntity(Map.class);
            if (res.getBody() != null) out.putAll((Map<String, Object>) res.getBody());
            out.put("status", res.getStatusCode().value());
            out.putIfAbsent("ok", res.getStatusCode().is2xxSuccessful());
        } catch (Exception e) {
            log.warn("WhatsApp group send failed for {}: {}", schoolId, e.getMessage());
            out.put("status", 502); out.put("ok", false); out.put("code", "unreachable");
            out.put("error", "WhatsApp service is unreachable.");
        }
        return out;
    }

    private static boolean accepted(Map<String, Object> r) { return r != null && Boolean.TRUE.equals(r.get("accepted")); }

    /** True when the gateway accepted at least one message (sent now, or waiting in its queue). */
    public boolean send(String schoolId, List<Map<String, String>> messages) {
        List<Map<String, Object>> r = sendRaw(schoolId, messages);
        return r != null && r.stream().anyMatch(WhatsAppService::accepted);
    }

    /** A message that was handed to the gateway and must be logged (dedupe) once the gateway accepted it. */
    private record Pending(String key, String kind, String regNo, String phone, List<Pending> also) {
        Pending(String key, String kind, String regNo, String phone) { this(key, kind, regNo, phone, List.of()); }
    }

    /**
     * Sends many messages as ONE bulk request per 500 (so the gateway queues them and paces them), and logs
     * each message as sent only after the gateway accepted its chunk. msgs and pend are index-aligned.
     */
    /** What the gateway did with a bulk request: accepted / refused counts, whether it was reachable, first refusal reason. */
    private record BatchResult(int accepted, int refused, boolean gatewayOk, String reason) { }

    private BatchResult sendBatch(String schoolId, List<Map<String, String>> msgs, List<Pending> pend) {
        int ok = 0, bad = 0;
        String reason = null;
        for (int i = 0; i < msgs.size(); i += 500) {
            int end = Math.min(msgs.size(), i + 500);
            List<Map<String, Object>> res = sendRaw(schoolId, new ArrayList<>(msgs.subList(i, end)), true);
            if (res == null) return new BatchResult(ok, bad, false, reason);   // not connected / bad key / queue full: nothing logged, retried next time
            for (int k = i; k < end && (k - i) < res.size(); k++) {
                Map<String, Object> r = res.get(k - i);
                Pending p = pend.get(k);
                if (accepted(r)) {
                    record(schoolId, p.key(), p.kind(), p.regNo(), p.phone());
                    // one message told the parent about several children: every child is logged as told
                    for (Pending x : p.also()) record(schoolId, x.key(), x.kind(), x.regNo(), x.phone());
                    ok++;
                }
                else {
                    bad++;
                    if (reason == null && r != null) reason = String.valueOf(r.get("reason"));
                    log.info("WhatsApp refused {} for {} ({}): {}", p.kind(), p.regNo(), p.phone(), r == null ? "no result" : r.get("reason"));
                }
            }
        }
        return new BatchResult(ok, bad, true, reason);
    }

    // ─────────────── automatic notifications ───────────────

    /** Called after attendance is saved. One message per absent student per day, ever. */
    public void notifyAbsent(String schoolId, Collection<Attendance> saved) {
        if (!isConfigured() || schoolId == null || saved == null || saved.isEmpty()) return;
        if (isBanned(schoolId)) return;
        List<Attendance> copy = new ArrayList<>(saved);
        submitFor(schoolId, () -> {
            try {
                WhatsAppConfig cfg = configRepo.findBySchoolId(schoolId).orElse(null);
                if (cfg == null || !cfg.wantsAbsent()) return;
                LocalDate today = LocalDate.now(ZoneId.of("Asia/Karachi"));
                String school = schoolName(schoolId);
                List<Map<String, String>> msgs = new ArrayList<>();
                List<Pending> pend = new ArrayList<>();
                int absent = 0, notToday = 0, logged = 0, noNumber = 0, held = 0;
                Set<String> heldGroups = new LinkedHashSet<>();
                for (Attendance a : copy) {
                    if (a == null || a.getMemberId() == null || a.getDate() == null) continue;
                    if (!"STUDENT".equalsIgnoreCase(a.getMemberType())) continue;
                    if (!"absent".equals(ParentUtil.normalizeAttendance(a.getStatus()))) continue;
                    if (!a.getDate().equals(today)) { notToday++; continue; }
                    absent++;
                    String key = "abs:" + today + ":" + a.getMemberId();
                    if (logRepo.existsBySchoolIdAndDedupeKey(schoolId, key)) { logged++; continue; }
                    Student st = studentRepository.findByRegNoAndSchoolId(a.getMemberId(), schoolId).orElse(null);
                    String phone = phoneOf(st);
                    if (phone == null) { noNumber++; continue; }
                    // A child with brothers / sisters at the school: wait a little for the siblings' attendance, so the
                    // parent gets ONE message for everyone absent today. No siblings: sent right away, exactly as before.
                    List<Kid> sibs = siblingsOf(schoolId, st.getRegNo());
                    if (sibs.size() > 1) {
                        heldGroups.add(holdForSiblings("abs", schoolId, today.toString(), phone, sibs, st.getRegNo(), null, null, null,
                                siblingAbsentWaitMin * 60_000L, siblingAbsentMaxWaitMin * 60_000L));
                        held++;
                        continue;
                    }
                    String text = render(cfg.getAbsentTemplate(), WhatsAppConfig.DEFAULT_ABSENT, st, school,
                            Map.of("date", today.format(DAY)));
                    msgs.add(Map.of("to", phone, "text", text));
                    pend.add(new Pending(key, "ABSENT", st.getRegNo(), phone));
                }
                log.info("WhatsApp absent alerts for {}: absent today={}, to send={}, waiting for siblings={}, already sent earlier={}, no valid WhatsApp number={}, marked for another date={} (today is {})",
                        schoolId, absent, msgs.size(), held, logged, noNumber, notToday, today);
                // every absent child of this save is registered now: a family whose children all have attendance marked is complete
                for (String gk : heldGroups) if (familyAttendanceComplete(gk)) flushGroup(gk);
                // one absent student = one request (sent immediately); a whole class = one bulk request (queued, paced)
                if (!msgs.isEmpty()) sendBatch(schoolId, msgs, pend);
            } catch (Exception e) { log.warn("notifyAbsent failed: {}", e.getMessage()); }
        });
    }

    /**
     * Called when a fee voucher is generated. One message per student per month, ever (re-generating or
     * editing the voucher never re-sends). Runs in the background so it can never fail voucher generation.
     * - A student whose fee is kept at 0 has nothing to pay: no message.
     * - A student with brothers / sisters: the alert waits a moment for the siblings' vouchers, then the parent gets
     *   ONE message listing every child's fee (see sendVoucherGroup). No siblings: one message, exactly as before.
     */
    public void notifyVoucher(String schoolId, String regNo, String monthKey, double total, double remaining) {
        if (!isConfigured() || schoolId == null || regNo == null) return;
        if (isBanned(schoolId)) return;
        submitFor(schoolId, () -> {
            try {
                WhatsAppConfig cfg = configRepo.findBySchoolId(schoolId).orElse(null);
                if (cfg == null || !cfg.wantsVoucher()) return;
                String key = "vch:" + regNo + ":" + monthKey;
                if (logRepo.existsBySchoolIdAndDedupeKey(schoolId, key)) return;
                Student st = studentRepository.findByRegNoAndSchoolId(regNo, schoolId).orElse(null);
                String phone = phoneOf(st);
                if (phone == null) return;
                if (total <= 0.01) {        // fee kept at 0: no voucher alert (and no reminder later)
                    log.info("WhatsApp voucher for {} skipped: fee is 0", regNo);
                    return;
                }
                List<Kid> sibs = siblingsOf(schoolId, regNo);
                if (sibs.size() > 1) {
                    // siblings whose voucher is still to come (not yet told, fee not 0): the message goes out once all of them are in,
                    // or after a short quiet time / the longest wait, whichever comes first
                    Set<String> mustHave = new HashSet<>();
                    for (Kid k : sibs) {
                        if (!k.regNo().equals(regNo)
                                && (logRepo.existsBySchoolIdAndDedupeKey(schoolId, "vch:" + k.regNo() + ":" + monthKey)
                                    || hasZeroFeeLedger(schoolId, k.regNo(), monthKey))) continue;
                        mustHave.add(k.regNo());
                    }
                    holdForSiblings("vch", schoolId, monthKey, phone, sibs, regNo, new double[]{total, remaining}, null, mustHave,
                            siblingVoucherWaitSec * 1000L, siblingVoucherMaxWaitSec * 1000L);
                    return;
                }
                sendVoucherAlone(cfg, schoolId, st, monthKey, total, remaining, phone, key);
            } catch (Exception e) { log.warn("notifyVoucher failed: {}", e.getMessage()); }
        });
    }

    /** One child, one voucher message (the original behaviour, unchanged). */
    private void sendVoucherAlone(WhatsAppConfig cfg, String schoolId, Student st, String monthKey,
                                  double total, double remaining, String phone, String key) {
        waitForLedger(schoolId, st.getRegNo(), monthKey);
        String text = voucherText(cfg, schoolId, st, monthKey, total, remaining);
        // fee generation sends one voucher per student: always go through the school's own paced queue (8-16 s random gaps)
        List<Map<String, Object>> res = sendRaw(schoolId, List.of(Map.of("to", phone, "text", text)), true);
        if (res != null && !res.isEmpty() && accepted(res.get(0))) {
            record(schoolId, key, "VOUCHER", st.getRegNo(), phone);
        } else {
            log.info("WhatsApp voucher for {} not accepted: {}", st.getRegNo(), res == null || res.isEmpty() ? "gateway unavailable" : res.get(0).get("reason"));
        }
    }

    private String voucherText(WhatsAppConfig cfg, String schoolId, Student st, String monthKey, double total, double remaining) {
        Map<String, String> extra = new HashMap<>(Map.of(
                "amount", money(total), "balance", money(remaining),
                "month", monthLabel(monthKey), "duedate", dueDate(schoolId, monthKey).format(DAY)));
        extra.putAll(feeCodes(schoolId, st, monthKey, total, remaining));
        return render(cfg.getVoucherTemplate(), WhatsAppConfig.DEFAULT_VOUCHER, st, schoolName(schoolId), extra);
    }

    /** The waiting time is over (or every sibling's voucher is in): ONE message for all the children, a parent's single alert. */
    private void sendVoucherGroup(PendingGroup g) {
        String schoolId = g.schoolId, monthKey = g.when;
        WhatsAppConfig cfg = configRepo.findBySchoolId(schoolId).orElse(null);
        if (cfg == null || !cfg.wantsVoucher() || isBanned(schoolId)) return;
        List<Student> kids = new ArrayList<>();
        Map<String, double[]> fee = new HashMap<>();
        for (String reg : g.regNos) {
            if (logRepo.existsBySchoolIdAndDedupeKey(schoolId, "vch:" + reg + ":" + monthKey)) continue;   // this child was already told
            Student st = studentRepository.findByRegNoAndSchoolId(reg, schoolId).orElse(null);
            if (st == null) continue;
            waitForLedger(schoolId, reg, monthKey);
            Finance f = financeRepository.findByRegNoAndMonthKeyAndRecordTypeAndSchoolId(
                    reg, monthKey, Finance.TYPE_STUDENT_FEE, schoolId).orElse(null);
            double[] told = g.fees.get(reg);
            double net = f != null ? nz(f.getNetPayable()) : (told == null ? 0.0 : told[0]);
            double rem = f != null ? remainingOf(f) : (told == null ? 0.0 : told[1]);
            if (net <= 0.01) continue;                       // fee kept at 0: this child is left out
            kids.add(st);
            fee.put(reg, new double[]{net, rem});
        }
        if (kids.isEmpty()) return;
        sortKids(kids);
        String phone = g.phone;
        String text;
        if (kids.size() == 1) {                              // the other children had nothing to pay (or were already told)
            Student st = kids.get(0);
            double[] v = fee.get(st.getRegNo());
            text = voucherText(cfg, schoolId, st, monthKey, v[0], v[1]);
        } else {
            double sumNet = 0, sumRem = 0;
            for (Student k : kids) { sumNet += fee.get(k.getRegNo())[0]; sumRem += fee.get(k.getRegNo())[1]; }
            Map<String, String> extra = new HashMap<>();
            extra.put("amount", money(sumNet)); extra.put("balance", money(sumRem));
            extra.put("month", monthLabel(monthKey)); extra.put("duedate", dueDate(schoolId, monthKey).format(DAY));
            extra.put("feeMonth", monthLabel(monthKey)); extra.put("dueDate", dueDate(schoolId, monthKey).format(DAY));
            text = renderFamily(cfg.getVoucherFamilyTemplate(), WhatsAppConfig.DEFAULT_VOUCHER_FAMILY, schoolName(schoolId), kids, extra,
                    k -> "• " + childLabel(k) + ": Total Rs. " + money(fee.get(k.getRegNo())[0]) + ", Payable Rs. " + money(fee.get(k.getRegNo())[1]));
        }
        List<Pending> all = new ArrayList<>();
        for (Student k : kids) all.add(new Pending("vch:" + k.getRegNo() + ":" + monthKey, "VOUCHER", k.getRegNo(), phone));
        sendBatch(schoolId, List.of(Map.of("to", phone, "text", text)),
                List.of(new Pending(all.get(0).key(), "VOUCHER", all.get(0).regNo(), phone, all.subList(1, all.size()))));
    }

    // ─────────────── fee paid ───────────────
    /**
     * One fee payment. what = what the parent sees as paid: the fee month, or a custom fee's name. paid = all the money
     * received, advance = the part of it kept for coming months, balance = still to pay on that bill (null = not known).
     * key = set for custom fees only: such a fee is reported once, ever. A monthly fee can be paid in parts, each is reported.
     */
    private record Payment(String regNo, String monthKey, String what, double paid, double advance, Double balance,
                           LocalDate date, String key) { }

    public boolean wantsPayment(String schoolId) {
        return isConfigured() && schoolId != null && !isBanned(schoolId)
                && configRepo.findBySchoolId(schoolId).map(WhatsAppConfig::wantsPayment).orElse(false);
    }

    /** A payment on a student's monthly bill and / or an advance. paymentDate = yyyy-MM-dd, or blank for today. */
    public void notifyPayment(String schoolId, String regNo, String monthKey, double paid, double advance,
                              Double balance, String paymentDate) {
        String what = paid > 0.01 ? monthLabel(monthKey) : "the coming months";
        payment(schoolId, new Payment(regNo, monthKey, what, paid + advance, advance, balance, payDay(paymentDate), null));
    }

    /** A record of the Custom Fee page was marked as paid. */
    public void notifyCustomFeePaid(String schoolId, String regNo, String feeId, String feeName, double amount) {
        payment(schoolId, new Payment(regNo, null, notBlank(feeName) ? feeName.trim() : "custom fee", amount, 0, 0.0,
                payDay(null), "cpay:" + feeId + ":" + regNo));
    }

    private static LocalDate payDay(String iso) {
        LocalDate today = LocalDate.now(PK);
        try {
            LocalDate d = LocalDate.parse(iso.trim());
            return d.isAfter(today) ? today : d;
        } catch (Exception e) { return today; }
    }

    /**
     * Runs in the background, and only after the payment is really saved: a payment that is rolled back is never reported.
     * No brothers / sisters: sent right away. Otherwise it waits a moment for the siblings' payments, so a parent who pays
     * for several children gets ONE message (see sendPaymentGroup).
     */
    private void payment(String schoolId, Payment p) {
        if (!isConfigured() || schoolId == null || p.regNo() == null || p.paid() <= 0.01) return;
        Runnable job = () -> submitFor(schoolId, () -> {
            try {
                if (!wantsPayment(schoolId)) return;
                if (p.key() != null && logRepo.existsBySchoolIdAndDedupeKey(schoolId, p.key())) return;
                String phone = phoneOf(studentRepository.findByRegNoAndSchoolId(p.regNo(), schoolId).orElse(null));
                if (phone == null) { log.info("WhatsApp fee paid for {} skipped: no valid WhatsApp number", p.regNo()); return; }
                List<Kid> sibs = siblingsOf(schoolId, p.regNo());
                if (sibs.size() > 1) {
                    holdForSiblings("pay", schoolId, LocalDate.now(PK).toString(), phone, sibs, p.regNo(), null, p, null,
                            siblingPaymentWaitSec * 1000L, siblingPaymentMaxWaitSec * 1000L);
                } else {
                    sendPayments(schoolId, phone, List.of(p));
                }
            } catch (Exception e) { log.warn("notifyPayment failed: {}", e.getMessage()); }
        });
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { job.run(); }
            });
        } else job.run();
    }

    private void sendPaymentGroup(PendingGroup g) { sendPayments(g.schoolId, g.phone, g.payments); }

    /** One message for all these payments: of one child, or of several children of one family. */
    private void sendPayments(String schoolId, String phone, List<Payment> payments) {
        WhatsAppConfig cfg = configRepo.findBySchoolId(schoolId).orElse(null);
        if (cfg == null || !cfg.wantsPayment() || isBanned(schoolId)) return;    // switched off while it was waiting
        Map<String, List<Payment>> byKid = new LinkedHashMap<>();
        for (Payment p : payments) byKid.computeIfAbsent(p.regNo(), k -> new ArrayList<>()).add(p);
        List<Student> kids = new ArrayList<>();
        for (String reg : byKid.keySet()) studentRepository.findByRegNoAndSchoolId(reg, schoolId).ifPresent(kids::add);
        if (kids.isEmpty()) return;
        sortKids(kids);
        List<Payment> all = new ArrayList<>();
        for (Student k : kids) all.addAll(byKid.get(k.getRegNo()));

        LocalDate date = all.get(all.size() - 1).date();
        Map<String, String> extra = new HashMap<>();
        if (kids.size() == 1) {
            String monthKey = all.get(all.size() - 1).monthKey();
            if (monthKey != null && monthKey.matches("\\d{4}-\\d{2}")) extra.putAll(feeCodes(schoolId, kids.get(0), monthKey, null, null));
        }
        Double balance = 0.0;
        for (Student k : kids) {
            Double b = balanceOf(byKid.get(k.getRegNo()));
            balance = b == null || balance == null ? null : (Double) (balance + b);
        }
        double paid = paidOf(all), advance = all.stream().mapToDouble(Payment::advance).sum();
        extra.put("paid", money(paid));
        extra.put("amount", money(paid));
        extra.put("advance", money(advance));
        extra.put("balance", balance == null ? "" : money(balance));
        extra.put("month", whatOf(all));
        extra.put("date", date.format(DAY));
        extra.put("status", paymentStatus(balance, paid, advance));

        String school = schoolName(schoolId), text;
        if (kids.size() == 1) {
            text = render(cfg.getPaymentTemplate(), WhatsAppConfig.DEFAULT_PAYMENT, kids.get(0), school, extra);
        } else {
            boolean sameFee = all.stream().map(Payment::what).distinct().count() == 1;
            text = renderFamily(cfg.getPaymentFamilyTemplate(), WhatsAppConfig.DEFAULT_PAYMENT_FAMILY, school, kids, extra, k -> {
                List<Payment> own = byKid.get(k.getRegNo());
                Double b = balanceOf(own);
                return "• " + childLabel(k) + (sameFee ? "" : ", " + whatOf(own)) + ": Rs. " + money(paidOf(own)) + " received"
                        + (b != null && b > 0.5 ? ", Rs. " + money(b) + " remaining" : "");
            });
        }
        // not bulk: a single receipt goes out at once when the school's number is free, else it waits in the paced queue
        List<Map<String, Object>> res = sendRaw(schoolId, List.of(Map.of("to", phone, "text", text)));
        if (res == null || res.isEmpty() || !accepted(res.get(0))) {
            log.info("WhatsApp fee paid for {} not accepted: {}", byKid.keySet(), res == null || res.isEmpty() ? "gateway unavailable" : res.get(0).get("reason"));
            return;
        }
        for (Payment p : all) record(schoolId, p.key() != null ? p.key() : "pay:" + UUID.randomUUID(), "PAYMENT", p.regNo(), phone);
    }

    private static double paidOf(List<Payment> l) { return l.stream().mapToDouble(Payment::paid).sum(); }

    /** "December 2026", or "November 2026, Exam Fee" when several things were paid. */
    private static String whatOf(List<Payment> l) {
        return l.stream().map(Payment::what).distinct().collect(java.util.stream.Collectors.joining(", "));
    }

    /** What a child still owes after these payments. An unpaid month is carried into the next one as arrears, so only
     *  the newest month counts; adding the months up would count the same money twice. null = not known. */
    private static Double balanceOf(List<Payment> own) {
        Payment newest = null;
        for (Payment p : own) {
            if (p.monthKey() == null) continue;                                  // custom fee: marked as paid in full
            if (newest == null || p.monthKey().compareTo(newest.monthKey()) >= 0) newest = p;
        }
        return newest == null ? (Double) 0.0 : newest.balance();
    }

    private static String paymentStatus(Double balance, double paid, double advance) {
        List<String> out = new ArrayList<>();
        if (balance != null && balance > 0.5) out.add("Remaining balance: Rs. " + money(balance) + ".");
        else if (balance != null && paid - advance > 0.01) out.add("The fee is fully paid.");
        if (advance > 0.01) out.add("Rs. " + money(advance) + " is saved as advance fees.");
        return String.join(" ", out);
    }

    /** The one message for the children of one family who were marked absent today (or only one, then the normal single alert). */
    private void sendAbsentGroup(PendingGroup g) {
        String schoolId = g.schoolId;
        WhatsAppConfig cfg = configRepo.findBySchoolId(schoolId).orElse(null);
        if (cfg == null || !cfg.wantsAbsent() || isBanned(schoolId)) return;
        LocalDate date = LocalDate.parse(g.when);
        List<Student> kids = new ArrayList<>();
        for (String reg : g.regNos) {
            if (logRepo.existsBySchoolIdAndDedupeKey(schoolId, "abs:" + date + ":" + reg)) continue;
            // the teacher may have corrected the mark while we waited: only children who are STILL absent are told
            Attendance a = attendanceRepository.findByMemberIdAndDateAndSchoolId(reg, date, schoolId).orElse(null);
            if (a == null || !"absent".equals(ParentUtil.normalizeAttendance(a.getStatus()))) continue;
            Student st = studentRepository.findByRegNoAndSchoolId(reg, schoolId).orElse(null);
            if (st != null) kids.add(st);
        }
        if (kids.isEmpty()) return;
        sortKids(kids);
        String phone = g.phone, school = schoolName(schoolId);
        Map<String, String> extra = Map.of("date", date.format(DAY));
        String text = kids.size() == 1
                ? render(cfg.getAbsentTemplate(), WhatsAppConfig.DEFAULT_ABSENT, kids.get(0), school, extra)   // only one is absent: the usual alert
                : renderFamily(cfg.getAbsentFamilyTemplate(), WhatsAppConfig.DEFAULT_ABSENT_FAMILY, school, kids, extra,
                        k -> "• " + childLabel(k));
        List<Pending> all = new ArrayList<>();
        for (Student k : kids) all.add(new Pending("abs:" + date + ":" + k.getRegNo(), "ABSENT", k.getRegNo(), phone));
        sendBatch(schoolId, List.of(Map.of("to", phone, "text", text)),
                List.of(new Pending(all.get(0).key(), "ABSENT", all.get(0).regNo(), phone, all.subList(1, all.size()))));
    }

    /**
     * Daily check (10:00 Pakistan time). For every school that switched "Fee Reminder" on: if today is one of
     * the days the school chose (N days before / on / N days after the due date), message ONLY the parents whose
     * generated voucher still has a pending balance. Paid students are skipped; no one gets the same reminder twice.
     */
    @Scheduled(cron = "0 0 10 * * *", zone = "Asia/Karachi")
    public void sendFeeReminders() {
        if (!isConfigured()) return;
        for (WhatsAppConfig cfg : configRepo.findAll()) {
            if (cfg == null || !cfg.wantsReminder()) continue;
            if (isBanned(cfg.getSchoolId())) continue;
            submitFor(cfg.getSchoolId(), () -> {
                try { remindSchool(cfg); }
                catch (Exception e) { log.warn("fee reminder failed for {}: {}", cfg.getSchoolId(), e.getMessage()); }
            });
        }
    }

    /** "1,3,7" -> {1,3,7}. Ignores junk, keeps 1..30 only. */
    private static Set<Integer> parseDays(String csv) {
        Set<Integer> out = new TreeSet<>();
        if (csv == null) return out;
        for (String p : csv.split(",")) {
            try { int d = Integer.parseInt(p.trim()); if (d >= 1 && d <= 30) out.add(d); }
            catch (NumberFormatException ignored) { }
        }
        return out;
    }

    /**
     * Decides, for today, which fee months need a reminder, using the school's own schedule:
     * N days BEFORE the due date, ON the due date, and/or N days AFTER it. The previous / current / next
     * month are all checked because "3 days before" can fall in the month before the due date and
     * "10 days after" in the month after it.
     * A school that switched reminders on but never picked a schedule keeps the old behaviour
     * (one reminder per month once the deadline + grace days have passed).
     */
    private void remindSchool(WhatsAppConfig cfg) throws Exception {
        String schoolId = cfg.getSchoolId();
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Karachi"));
        Set<Integer> before = parseDays(cfg.getReminderBeforeDays());
        Set<Integer> after = parseDays(cfg.getReminderAfterDays());
        boolean onDue = Boolean.TRUE.equals(cfg.getReminderOnDue());

        if (before.isEmpty() && after.isEmpty() && !onDue) {           // legacy: no schedule chosen
            String monthKey = YearMonth.from(today).toString();
            SchoolSettings ss = settingsRepository.findBySchoolId(schoolId).orElse(null);
            int grace = ss == null || ss.getLateFeeGrace() == null ? 0 : ss.getLateFeeGrace();
            if (!today.isAfter(dueDate(schoolId, monthKey).plusDays(grace))) return;
            remindMonth(cfg, monthKey, "");
            return;
        }
        for (int shift = -1; shift <= 1; shift++) {
            String monthKey = YearMonth.from(today).plusMonths(shift).toString();
            long offset = ChronoUnit.DAYS.between(dueDate(schoolId, monthKey), today); // <0 before, 0 due day, >0 after
            boolean hit = offset == 0 ? onDue : offset < 0 ? before.contains((int) -offset) : after.contains((int) offset);
            if (hit) remindMonth(cfg, monthKey, ":" + offset);
        }
    }

    /** Sends the reminder for one fee month to every parent whose voucher still has a balance. */
    private void remindMonth(WhatsAppConfig cfg, String monthKey, String keySuffix) throws Exception {
        String schoolId = cfg.getSchoolId();
        String school = schoolName(schoolId);
        String dueText = dueDate(schoolId, monthKey).format(DAY);
        Set<String> regNos = new LinkedHashSet<>();
        for (Finance v : financeRepository.findByMonthKeyAndRecordTypeAndSchoolId(monthKey, Finance.TYPE_VOUCHER, schoolId)) {
            if (v.getPayloadJson() == null) continue;
            JsonNode n = objectMapper.readTree(v.getPayloadJson());
            if (n.hasNonNull("studentId")) regNos.add(n.get("studentId").asText());
        }
        // children who still owe (fee 0 and fully paid children are left out), grouped by family
        record Owing(String regNo, Student st, String phone, double remaining, String key) { }
        Map<String, List<Owing>> groups = new LinkedHashMap<>();
        for (String regNo : regNos) {
            Finance master = financeRepository.findByRegNoAndMonthKeyAndRecordTypeAndSchoolId(
                    regNo, monthKey, Finance.TYPE_STUDENT_FEE, schoolId).orElse(null);
            if (master == null) continue;
            double net = master.getNetPayable() == null ? 0.0 : master.getNetPayable();
            double paid = master.getPaidAmount() == null ? 0.0 : master.getPaidAmount();
            double remaining = master.getRemainingBalance() == null ? Math.max(0.0, net - paid) : master.getRemainingBalance();
            if (net <= 0.01) continue;                                         // fee kept at 0: no reminder
            if (remaining <= 0.01) continue;                                   // already paid: no reminder
            String key = "rem:" + regNo + ":" + monthKey + keySuffix;          // once per student, per month, per reminder day
            if (logRepo.existsBySchoolIdAndDedupeKey(schoolId, key)) continue;
            Student st = studentRepository.findByRegNoAndSchoolId(regNo, schoolId).orElse(null);
            if (st == null || (st.getStatus() != null && !"active".equalsIgnoreCase(st.getStatus()))) continue;
            String phone = phoneOf(st);
            if (phone == null) continue;
            List<Kid> sibs = siblingsOf(schoolId, regNo);
            String group = sibs.size() > 1 ? "fam|" + phone + "|" + minReg(sibs) : "solo|" + regNo;
            groups.computeIfAbsent(group, x -> new ArrayList<>()).add(new Owing(regNo, st, phone, remaining, key));
        }
        List<Map<String, String>> msgs = new ArrayList<>();
        List<Pending> pend = new ArrayList<>();
        for (List<Owing> fam : groups.values()) {
            Owing first = fam.get(0);
            Map<String, String> extra = new HashMap<>();
            extra.put("month", monthLabel(monthKey)); extra.put("duedate", dueText);
            String text;
            if (fam.size() == 1) {                                             // one child owes: the usual reminder
                extra.put("balance", money(first.remaining()));
                extra.putAll(feeCodes(schoolId, first.st(), monthKey, null, first.remaining()));
                text = render(cfg.getReminderTemplate(), WhatsAppConfig.DEFAULT_REMINDER, first.st(), school, extra);
            } else {                                                           // ONE reminder for all the children who owe
                fam.sort((x, y) -> {
                    int c = CLASS_ORDER.compare(x.st().getStudentClass() == null ? "" : x.st().getStudentClass().trim(),
                                                y.st().getStudentClass() == null ? "" : y.st().getStudentClass().trim());
                    return c != 0 ? c : String.CASE_INSENSITIVE_ORDER.compare(
                            x.st().getFullName() == null ? "" : x.st().getFullName(), y.st().getFullName() == null ? "" : y.st().getFullName());
                });
                Map<String, Double> rem = new HashMap<>();
                double total = 0;
                List<Student> kids = new ArrayList<>();
                for (Owing o : fam) { kids.add(o.st()); rem.put(o.regNo(), o.remaining()); total += o.remaining(); }
                extra.put("balance", money(total));
                extra.put("feeMonth", monthLabel(monthKey)); extra.put("dueDate", dueText);
                text = renderFamily(cfg.getReminderFamilyTemplate(), WhatsAppConfig.DEFAULT_REMINDER_FAMILY, school, kids, extra,
                        k -> "• " + childLabel(k) + ": Rs. " + money(rem.get(k.getRegNo())) + " pending");
            }
            first = fam.get(0);
            List<Pending> also = new ArrayList<>();
            for (int i = 1; i < fam.size(); i++) also.add(new Pending(fam.get(i).key(), "REMINDER", fam.get(i).regNo(), fam.get(i).phone()));
            msgs.add(Map.of("to", first.phone(), "text", text));
            pend.add(new Pending(first.key(), "REMINDER", first.regNo(), first.phone(), also));
        }
        if (!msgs.isEmpty()) sendBatch(schoolId, msgs, pend);   // all reminders of this month = one bulk request
    }

    private LocalDate dueDate(String schoolId, String monthKey) {
        SchoolSettings ss = settingsRepository.findBySchoolId(schoolId).orElse(null);
        int day = ss == null || ss.getLateFeeDeadlineDay() == null ? 10 : ss.getLateFeeDeadlineDay();
        YearMonth ym = YearMonth.parse(monthKey);
        return ym.atDay(Math.min(Math.max(day, 1), ym.lengthOfMonth()));
    }

    private static String monthLabel(String monthKey) {
        try { return YearMonth.parse(monthKey).format(DateTimeFormatter.ofPattern("MMMM yyyy", Locale.ENGLISH)); }
        catch (Exception e) { return monthKey == null ? "" : monthKey; }
    }

    // ─────────────── "Send to parents" popup (whatsapp-send.js) ───────────────
    public static final int MAX_PER_SEND = 100;
    private static final ZoneId PK = ZoneId.of("Asia/Karachi");
    private static final Comparator<String> CLASS_ORDER = Comparator.<String>comparingInt(c -> c.matches("\\d{1,9}") ? 0 : 1)
            .thenComparingLong(c -> c.matches("\\d{1,9}") ? Long.parseLong(c) : 0L)
            .thenComparing(String.CASE_INSENSITIVE_ORDER);

    private static String str(Object o) { return o == null ? "" : String.valueOf(o).trim(); }

    private static double remainingOf(Finance f) {
        double net = nz(f.getNetPayable()), paid = nz(f.getPaidAmount());
        return f.getRemainingBalance() == null ? Math.max(0.0, net - paid) : f.getRemainingBalance();
    }

    /** Class list, and (for a chosen class) its sections and students with their parent number, for the popup. */
    public Map<String, Object> recipients(String schoolId, String className, String section, String monthKey) {
        Set<String> classes = new LinkedHashSet<>();
        Set<String> sections = new LinkedHashSet<>();
        List<Map<String, Object>> rows = new ArrayList<>();
        boolean wantFee = notBlank(monthKey);
        for (Student st : studentRepository.findBySchoolId(schoolId)) {
            if (st.getStatus() != null && !"active".equalsIgnoreCase(st.getStatus())) continue;
            String cls = st.getStudentClass() == null ? "" : st.getStudentClass().trim();
            if (!cls.isEmpty()) classes.add(cls);
            if (!notBlank(className) || !className.trim().equalsIgnoreCase(cls)) continue;
            String sec = st.getSection() == null ? "" : st.getSection().trim();
            if (!sec.isEmpty()) sections.add(sec);
            if (notBlank(section) && !section.trim().equalsIgnoreCase(sec)) continue;
            // WhatsApp number only (phone2). A blank, wrong or placeholder number shows as "no number" and can't be selected.
            String shown = digits(st.getPhone2()) != null ? st.getPhone2().trim() : null;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("regNo", st.getRegNo());
            row.put("name", st.getFullName() == null ? "" : st.getFullName());
            row.put("className", cls);
            row.put("section", sec);
            row.put("phone", shown);
            row.put("hasPhone", shown != null);
            Double bal = null;
            if (wantFee) {
                Finance f = financeRepository.findByRegNoAndMonthKeyAndRecordTypeAndSchoolId(
                        st.getRegNo(), monthKey, Finance.TYPE_STUDENT_FEE, schoolId).orElse(null);
                if (f != null) bal = remainingOf(f);
            }
            row.put("balance", bal);
            rows.add(row);
        }
        rows.sort(Comparator.comparing(r -> String.valueOf(r.get("name")), String.CASE_INSENSITIVE_ORDER));
        List<String> classList = new ArrayList<>(classes);
        classList.sort(CLASS_ORDER);
        List<String> sectionList = new ArrayList<>(sections);
        sectionList.sort(String.CASE_INSENSITIVE_ORDER);
        Map<String, Object> out = new HashMap<>();
        out.put("classes", classList);
        out.put("sections", sectionList);
        out.put("students", rows);
        out.put("maxPerSend", MAX_PER_SEND);
        return out;
    }

    /**
     * kind = fee | attendance. in = {regNos:[...], className, section, monthKey, onlyUnpaid, days}.
     * The gateway queues and paces everything; nothing here can bypass its limits.
     */
    public Map<String, Object> sendToParents(String schoolId, String kind, Map<String, Object> in) {
        LocalDate today = LocalDate.now(PK);
        String school = schoolName(schoolId);
        WhatsAppConfig cfg = config(schoolId);
        Set<String> regNos = new LinkedHashSet<>();
        if (in.get("regNos") instanceof List<?> l) for (Object o : l) if (o != null) regNos.add(String.valueOf(o));
        String monthKey = notBlank(str(in.get("monthKey"))) ? str(in.get("monthKey")) : YearMonth.now(PK).toString();
        boolean onlyUnpaid = Boolean.TRUE.equals(in.get("onlyUnpaid"));
        int days = in.get("days") instanceof Number n ? Math.max(1, Math.min(n.intValue(), 90)) : 30;

        int noPhone = 0, invalidNumber = 0, already = 0, noRecords = 0, noVoucher = 0, alreadyPaid = 0;
        List<Map<String, String>> msgs = new ArrayList<>();
        List<Pending> pend = new ArrayList<>();
        for (String regNo : regNos) {
            Student st = studentRepository.findByRegNoAndSchoolId(regNo, schoolId).orElse(null);
            if (st == null) continue;
            String phone = phoneOf(st);   // WhatsApp number (phone2) only
            if (phone == null) {
                // skipped, never messaged: either no WhatsApp number at all, or a wrong / placeholder one
                if (notBlank(st.getPhone2())) invalidNumber++; else noPhone++;
                continue;
            }
            String key, label, body;
            if ("fee".equals(kind)) {
                Finance f = financeRepository.findByRegNoAndMonthKeyAndRecordTypeAndSchoolId(
                        regNo, monthKey, Finance.TYPE_STUDENT_FEE, schoolId).orElse(null);
                if (f == null) { noVoucher++; continue; }
                double net = nz(f.getNetPayable()), remaining = remainingOf(f);
                if (onlyUnpaid && remaining <= 0.01) { alreadyPaid++; continue; }
                Map<String, String> extra = new HashMap<>(Map.of(
                        "amount", money(net), "balance", money(remaining),
                        "month", monthLabel(monthKey), "duedate", dueDate(schoolId, monthKey).format(DAY)));
                extra.putAll(feeCodes(schoolId, st, monthKey, net, remaining));
                key = "mfee:" + regNo + ":" + monthKey + ":" + today;
                label = "FEE";
                body = render(cfg.getVoucherTemplate(), WhatsAppConfig.DEFAULT_VOUCHER, st, school, extra);
            } else if ("attendance".equals(kind)) {
                LocalDate from = today.minusDays(days - 1L);
                int pr = 0, ab = 0, lv = 0;
                for (Attendance r : attendanceRepository.findByMemberIdAndSchoolIdOrderByDateDesc(regNo, schoolId)) {
                    if (r.getDate() == null || r.getDate().isBefore(from) || r.getDate().isAfter(today)) continue;
                    if (r.getMemberType() != null && !"STUDENT".equalsIgnoreCase(r.getMemberType())) continue;
                    String v = ParentUtil.normalizeAttendance(r.getStatus());
                    if ("present".equals(v)) pr++; else if ("absent".equals(v)) ab++; else if ("leave".equals(v)) lv++;
                }
                if (pr + ab + lv == 0) { noRecords++; continue; }
                long pct = Math.round(100.0 * pr / (pr + ab + lv));
                key = "matt:" + regNo + ":" + days + ":" + today;
                label = "ATTENDANCE";
                body = "Assalam o Alaikum. Attendance report from " + school + ": " + (st.getFullName() == null ? "" : st.getFullName())
                        + " (Class " + (st.getStudentClass() == null ? "" : st.getStudentClass()) + (notBlank(st.getSection()) ? "-" + st.getSection() : "")
                        + ") for the last " + days + " days. Present: " + pr + ", Absent: " + ab + (lv > 0 ? ", Leave: " + lv : "")
                        + ". Attendance: " + pct + "%.";
            } else {
                continue;   // only fee and attendance sends exist (the controller rejects anything else)
            }
            if (logRepo.existsBySchoolIdAndDedupeKey(schoolId, key)) { already++; continue; }
            msgs.add(Map.of("to", phone, "text", body));
            pend.add(new Pending(key, label, regNo, phone));
        }
        BatchResult res = msgs.isEmpty() ? new BatchResult(0, 0, true, null) : sendBatch(schoolId, msgs, pend);

        Map<String, Object> skipped = new HashMap<>();
        skipped.put("noRecords", noRecords); skipped.put("noVoucher", noVoucher); skipped.put("alreadyPaid", alreadyPaid);
        Map<String, Object> out = new HashMap<>();
        out.put("queued", res.accepted());
        out.put("refused", res.refused());
        out.put("gatewayOk", res.gatewayOk());
        if (res.reason() != null) out.put("reason", res.reason());
        out.put("noPhone", noPhone);
        out.put("invalidNumber", invalidNumber);
        out.put("alreadySent", already);
        out.put("skipped", skipped);
        out.put("etaMinutes", Math.max(1, (int) Math.ceil(res.accepted() * 15 / 60.0)));
        out.put("quietNow", false);
        return out;
    }

    // ─────────────── families (brothers / sisters) ───────────────
    /*
     * Children are of one family when they share a sibling group (Student.siblingGroupId, set by "Mark as Sibling" or
     * the automatic father-CNIC link) OR the same guardian name (the same rule the Family Voucher print uses), AND the
     * same WhatsApp number, because the message goes to that number. Only active students count.
     */
    private record Kid(String regNo, String name, String cls, String section, String guardianKey, String groupId,
                       String phone, boolean active) { }

    private record FamilyIndex(long builtAt, Map<String, Kid> byReg, Map<String, List<Kid>> byGuardian, Map<String, List<Kid>> byGroup) { }

    private final Map<String, FamilyIndex> familyCache = new ConcurrentHashMap<>();
    private static final long FAMILY_CACHE_MS = 30_000;   // a whole-school voucher run asks hundreds of times: one query per 30 s

    private static String guardianKey(String g) {
        if (g == null) return null;
        String n = g.trim().toLowerCase(Locale.ROOT);
        return n.isEmpty() || n.equals("-") || n.equals("n/a") || n.equals("na") ? null : n;
    }

    private FamilyIndex familyIndex(String schoolId, boolean fresh) {
        FamilyIndex fi = familyCache.get(schoolId);
        if (!fresh && fi != null && System.currentTimeMillis() - fi.builtAt() < FAMILY_CACHE_MS) return fi;
        Map<String, Kid> byReg = new HashMap<>();
        Map<String, List<Kid>> byGuardian = new HashMap<>(), byGroup = new HashMap<>();
        for (Object[] r : studentRepository.findFamilyRowsBySchoolId(schoolId)) {
            if (r[0] == null) continue;
            String status = r[7] == null ? null : String.valueOf(r[7]);
            boolean active = status == null || "active".equalsIgnoreCase(status);
            String group = r[5] == null || String.valueOf(r[5]).isBlank() ? null : String.valueOf(r[5]).trim();
            Kid k = new Kid(String.valueOf(r[0]), r[1] == null ? "" : String.valueOf(r[1]), r[2] == null ? "" : String.valueOf(r[2]),
                    r[3] == null ? "" : String.valueOf(r[3]), guardianKey(r[4] == null ? null : String.valueOf(r[4])), group,
                    r[6] == null ? null : digits(String.valueOf(r[6])), active);
            byReg.put(k.regNo(), k);
            if (k.guardianKey() != null) byGuardian.computeIfAbsent(k.guardianKey(), x -> new ArrayList<>()).add(k);
            if (k.groupId() != null) byGroup.computeIfAbsent(k.groupId(), x -> new ArrayList<>()).add(k);
        }
        fi = new FamilyIndex(System.currentTimeMillis(), byReg, byGuardian, byGroup);
        familyCache.put(schoolId, fi);
        return fi;
    }

    /** The child plus the brothers / sisters who share the same WhatsApp number (just the child when there are none). */
    private List<Kid> siblingsOf(String schoolId, String regNo) {
        FamilyIndex fi = familyIndex(schoolId, false);
        Kid me = fi.byReg().get(regNo);
        if (me == null) { fi = familyIndex(schoolId, true); me = fi.byReg().get(regNo); }   // added a moment ago
        if (me == null) return List.of();
        if (!me.active() || me.phone() == null) return List.of(me);
        Map<String, Kid> out = new LinkedHashMap<>();
        out.put(me.regNo(), me);
        List<Kid> pool = new ArrayList<>();
        if (me.groupId() != null) pool.addAll(fi.byGroup().getOrDefault(me.groupId(), List.of()));
        if (me.guardianKey() != null) pool.addAll(fi.byGuardian().getOrDefault(me.guardianKey(), List.of()));
        for (Kid k : pool) if (k.active() && me.phone().equals(k.phone())) out.putIfAbsent(k.regNo(), k);
        List<Kid> l = new ArrayList<>(out.values());
        l.sort((a, b) -> {
            int c = CLASS_ORDER.compare(a.cls() == null ? "" : a.cls().trim(), b.cls() == null ? "" : b.cls().trim());
            return c != 0 ? c : String.CASE_INSENSITIVE_ORDER.compare(a.name(), b.name());
        });
        return l;
    }

    private static String minReg(List<Kid> l) {
        String m = "";
        for (Kid k : l) if (m.isEmpty() || k.regNo().compareTo(m) < 0) m = k.regNo();
        return m;
    }

    private boolean hasZeroFeeLedger(String schoolId, String regNo, String monthKey) {
        Finance f = financeRepository.findByRegNoAndMonthKeyAndRecordTypeAndSchoolId(
                regNo, monthKey, Finance.TYPE_STUDENT_FEE, schoolId).orElse(null);
        return f != null && nz(f.getNetPayable()) <= 0.01;
    }

    // ─────────────── waiting for siblings (absent alerts, fee vouchers, fee payments) ───────────────
    /** Children of one family whose message is waiting so the parent gets ONE message. Held in memory for minutes only. */
    private static final class PendingGroup {
        final String schoolId, kind, when, phone;     // kind: abs | vch | pay ; when: date (abs, pay) or fee month (vch)
        final long firstAt = System.currentTimeMillis();
        final Set<String> regNos = new LinkedHashSet<>();   // children whose message is waiting
        final Set<String> family = new LinkedHashSet<>();   // every child of the family
        final Map<String, double[]> fees = new HashMap<>(); // vch: regNo -> {total, remaining} as reported at generation
        final List<Payment> payments = new ArrayList<>();   // pay: every payment that is waiting
        ScheduledFuture<?> timer;
        PendingGroup(String schoolId, String kind, String when, String phone) {
            this.schoolId = schoolId; this.kind = kind; this.when = when; this.phone = phone;
        }
    }

    private final Map<String, PendingGroup> pendingGroups = new HashMap<>();   // guarded by itself
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "whatsapp-family-wait");
        t.setDaemon(true);
        return t;
    });

    /**
     * Puts a child's alert on hold with the rest of the family. It goes out as one message when the family is complete
     * (mustHave all in), after idleMs without news, or after maxMs in total. Returns the group key.
     */
    private String holdForSiblings(String kind, String schoolId, String when, String phone, List<Kid> sibs, String regNo,
                                   double[] fee, Payment payment, Set<String> mustHave, long idleMs, long maxMs) {
        String key = schoolId + "|" + kind + "|" + when + "|" + phone + "|" + minReg(sibs);
        boolean flushNow;
        synchronized (pendingGroups) {
            PendingGroup g = pendingGroups.computeIfAbsent(key, k -> new PendingGroup(schoolId, kind, when, phone));
            g.regNos.add(regNo);
            for (Kid k : sibs) g.family.add(k.regNo());
            if (fee != null) g.fees.put(regNo, fee);
            if (payment != null) g.payments.add(payment);
            long age = System.currentTimeMillis() - g.firstAt;
            flushNow = age >= maxMs || (mustHave != null && g.regNos.containsAll(mustHave));
            if (g.timer != null) g.timer.cancel(false);
            g.timer = flushNow ? null
                    : scheduler.schedule(() -> flushGroup(key), Math.max(1000L, Math.min(idleMs, maxMs - age)), TimeUnit.MILLISECONDS);
        }
        if (flushNow) flushGroup(key);
        return key;
    }

    /** Absent only: true when every child of the family has today's attendance marked (so no sibling can still turn up absent). */
    private boolean familyAttendanceComplete(String key) {
        PendingGroup g;
        synchronized (pendingGroups) { g = pendingGroups.get(key); }
        if (g == null) return false;
        LocalDate date = LocalDate.parse(g.when);
        for (String reg : new ArrayList<>(g.family)) {
            if (g.regNos.contains(reg)) continue;
            if (attendanceRepository.findByMemberIdAndDateAndSchoolId(reg, date, g.schoolId).isEmpty()) return false;
        }
        return true;
    }

    private void flushGroup(String key) {
        PendingGroup g;
        synchronized (pendingGroups) {
            g = pendingGroups.remove(key);
            if (g != null && g.timer != null) g.timer.cancel(false);
        }
        if (g == null) return;
        final PendingGroup grp = g;
        submitFor(grp.schoolId, () -> sendGroup(grp));
    }

    private void sendGroup(PendingGroup g) {
        try {
            if ("abs".equals(g.kind)) sendAbsentGroup(g);
            else if ("pay".equals(g.kind)) sendPaymentGroup(g);
            else sendVoucherGroup(g);
        } catch (Exception e) { log.warn("WhatsApp family message failed for {}: {}", g.schoolId, e.getMessage()); }
    }

    /** Server stopping: send what is still waiting now (with the siblings known so far) instead of losing it. */
    @PreDestroy
    void flushWaitingOnShutdown() {
        List<PendingGroup> left;
        synchronized (pendingGroups) { left = new ArrayList<>(pendingGroups.values()); pendingGroups.clear(); }
        scheduler.shutdownNow();
        for (PendingGroup g : left) sendGroup(g);
    }

    private static String childLabel(Student st) {
        String cls = (st.getStudentClass() == null ? "" : st.getStudentClass()) + (notBlank(st.getSection()) ? "-" + st.getSection() : "");
        return (st.getFullName() == null ? "" : st.getFullName()) + " (Class " + cls + ")";
    }

    private static void sortKids(List<Student> kids) {
        kids.sort((a, b) -> {
            int c = CLASS_ORDER.compare(a.getStudentClass() == null ? "" : a.getStudentClass().trim(),
                                        b.getStudentClass() == null ? "" : b.getStudentClass().trim());
            return c != 0 ? c : String.CASE_INSENSITIVE_ORDER.compare(
                    a.getFullName() == null ? "" : a.getFullName(), b.getFullName() == null ? "" : b.getFullName());
        });
    }

    /**
     * One message for several children. Placeholders: {school} {count} {children} (one line per child, built by lineOf)
     * {student} (names) {date} plus whatever `extra` brings ({amount} {balance} {month} {duedate}); the %[stName]% /
     * %[grdName]% / %[feeMonth]% / %[dueDate]% codes work too. Same Urdu-safe / formatting pipeline as render().
     */
    private String renderFamily(String tpl, String fallback, String school, List<Student> kids, Map<String, String> extra,
                                java.util.function.Function<Student, String> lineOf) {
        String t = normalizeTemplate(notBlank(tpl) ? tpl : fallback);
        StringBuilder lines = new StringBuilder(), names = new StringBuilder(), classes = new StringBuilder(), regs = new StringBuilder();
        String guardian = "";
        for (Student k : kids) {
            if (lines.length() > 0) { lines.append('\n'); names.append(", "); classes.append(", "); regs.append(", "); }
            lines.append(lineOf.apply(k));
            names.append(k.getFullName() == null ? "" : k.getFullName());
            classes.append((k.getStudentClass() == null ? "" : k.getStudentClass()) + (notBlank(k.getSection()) ? "-" + k.getSection() : ""));
            regs.append(k.getRegNo() == null ? "" : k.getRegNo());
            if (guardian.isEmpty() && notBlank(k.getGuardianName())) guardian = k.getGuardianName();
        }
        Map<String, String> v = new HashMap<>(extra);
        v.put("school", school);
        v.put("count", String.valueOf(kids.size()));
        v.put("children", lines.toString());
        v.put("student", names.toString());
        v.put("class", classes.toString());
        v.put("regno", regs.toString());
        v.putIfAbsent("date", LocalDate.now(ZoneId.of("Asia/Karachi")).format(DAY));
        v.put("stName", names.toString()); v.put("stClass", classes.toString()); v.put("grdName", guardian); v.put("regNo", regs.toString());
        if (guardian.isEmpty()) for (Student k : kids) { guardian = guardianOf(k); if (!guardian.isEmpty()) break; }
        v.put("grdName", guardian);
        v.put("guardian", guardian);
        String schPhone = kids.isEmpty() ? "" : schoolPhone(kids.get(0).getSchoolId());
        v.put("phone", schPhone);
        v.put("schPhone", schPhone);
        aliasFeeValues(v);
        return tidyClassWord(applyFormatting(applyNewLines(fillCodes(fillPlaceholders(t, v), v))));
    }

    // ─────────────── helpers ───────────────
    private void record(String schoolId, String key, String kind, String regNo, String phone) {
        try {
            WhatsAppLog l = new WhatsAppLog();
            l.setSchoolId(schoolId); l.setDedupeKey(key); l.setKind(kind); l.setRegNo(regNo); l.setPhone(phone);
            logRepo.save(l);
        } catch (Exception ignored) { /* duplicate key = already recorded */ }
    }

    /**
     * The number every WhatsApp message goes to: the student's WhatsApp number (stored in phone2) and
     * nothing else. The primary phone (phone1) is never messaged, not even as a fallback. If the
     * WhatsApp number is empty, wrong or a placeholder (11111, 0300-0000000, 03001234567 ...) the
     * student is skipped and no message is sent.
     */
    private String phoneOf(Student st) {
        return st == null ? null : digits(st.getPhone2());
    }

    /**
     * Local 03xx.. numbers become international (92 + ...). Returns null for anything that is not a
     * real, plausible phone number: empty, too short/long, or a placeholder / default value.
     */
    String digits(String raw) {
        if (raw == null) return null;
        String d = raw.replaceAll("[^0-9]", "");
        if (d.isEmpty()) return null;
        if (d.startsWith("00")) d = d.substring(2);
        else if (d.startsWith("0")) d = countryCode + d.substring(1);
        else if (!d.startsWith(countryCode) && d.length() <= 10) d = countryCode + d;
        if (d.length() < 10 || d.length() > 15) return null;
        return looksFake(d) ? null : d;
    }

    /**
     * True for numbers nobody really owns: "11111", 0300-0000000, 03111111111, 03001234567,
     * 03009876543 ... Also, for Pakistan (92), anything that is not a mobile number (3XX XXXXXXX),
     * because WhatsApp cannot be registered on a landline.
     */
    boolean looksFake(String intl) {
        String n = intl.startsWith(countryCode) ? intl.substring(countryCode.length()) : intl;
        // Pakistan: national part must be a 10-digit mobile starting with 3
        if ("92".equals(countryCode) && intl.startsWith("92") && !n.matches("3\\d{9}")) return true;
        // only one or two different digits in the whole number (0000000000, 3111111111, 3030303030)
        if (n.chars().distinct().count() <= 2) return true;
        String tail = n.length() > 7 ? n.substring(n.length() - 7) : n;
        // last 7 digits all the same (0300-1111111)
        if (tail.chars().distinct().count() == 1) return true;
        // last 7 digits are a straight run up or down (0300-1234567, 0300-7654321)
        return "01234567890123456789".contains(tail) || "98765432109876543210".contains(tail);
    }

    private String render(String tpl, String fallback, Student st, String school, Map<String, String> extra) {
        String t = normalizeTemplate(notBlank(tpl) ? tpl : fallback);
        Map<String, String> v = new HashMap<>(extra);
        v.put("student", st.getFullName() == null ? "" : st.getFullName());
        v.put("class", (st.getStudentClass() == null ? "" : st.getStudentClass())
                + (notBlank(st.getSection()) ? "-" + st.getSection() : ""));
        v.put("regno", st.getRegNo() == null ? "" : st.getRegNo());
        v.put("school", school);
        v.putIfAbsent("date", LocalDate.now(ZoneId.of("Asia/Karachi")).format(DAY));
        // %[code]% student codes: work in EVERY message (absent, fee voucher, fee reminder, message to parents)
        v.put("stName", st.getFullName() == null ? "" : st.getFullName());
        v.put("stClass", st.getStudentClass() == null ? "" : st.getStudentClass());
        v.put("stSection", st.getSection() == null ? "" : st.getSection());
        v.put("grdName", st.getGuardianName() == null ? "" : st.getGuardianName());
        v.put("regNo", st.getRegNo() == null ? "" : st.getRegNo());
        // {guardian} = the student's guardian (father's name if no guardian is saved);
        // {phone} / %[schPhone]% = the SCHOOL's phone from Settings > School Info (never the parent's number)
        v.put("guardian", guardianOf(st));
        String schPhone = schoolPhone(st.getSchoolId());
        v.put("phone", schPhone);
        v.put("schPhone", schPhone);
        // The default fee templates use {tuition} {arrears} {other}; the fee ledger codes are named
        // tutionFee / arr / otherFee. Same values, so both spellings work in every template.
        aliasFeeValues(v);
        return tidyClassWord(applyFormatting(applyNewLines(fillCodes(fillPlaceholders(t, v), v))));
    }

    /** {tuition} = %[tutionFee]%, {arrears} = %[arr]%, {other} = %[otherFee]%, {total} = %[ttlFee]%, {discount} = %[ttlDisc]%, {transport} = %[transportFee]%. */
    private static void aliasFeeValues(Map<String, String> v) {
        String[][] pairs = {
                {"tuition", "tutionFee"}, {"arrears", "arr"}, {"other", "otherFee"},
                {"total", "ttlFee"}, {"discount", "ttlDisc"}, {"transport", "transportFee"}};
        for (String[] p : pairs) {
            if (!v.containsKey(p[0]) && v.get(p[1]) != null) v.put(p[0], v.get(p[1]));
        }
    }

    /** A class saved as "Class 1" inside "Class {class}" would read "Class Class 1": keep just one "Class". */
    private static final Pattern DOUBLE_CLASS = Pattern.compile("\\bClass(\\s*\\*?\\s*)Class\\b", Pattern.CASE_INSENSITIVE);
    private static String tidyClassWord(String text) {
        return text == null ? null : DOUBLE_CLASS.matcher(text).replaceAll("Class$1");
    }

    /** The fee-ledger codes. Student codes (stName, stClass...) need no lookup, so they are not listed here. */
    private static final Pattern FEE_CODE = Pattern.compile(
            "%\\[\\s*(feeMonth|dueDate|tutionFee|arr|transportFee|ttlDisc|otherFee|fine|ttlFee|winDue|AfDue)\\s*\\]%?",
            Pattern.CASE_INSENSITIVE);

    // ─────────────── RTL / Urdu safe templates ───────────────
    /*
     * A template typed on an Urdu (right-to-left) keyboard or pasted from a phone often carries hidden
     * direction marks (LRM, RLM, ZWNJ, embeddings), Arabic look-alike symbols for * and %, full-width
     * brackets, or braces/brackets typed in mirrored order. normalizeTemplate() turns all of that back
     * into the exact ASCII tags and codes the rest of this class understands, so formatting, new lines,
     * {placeholders} and %[codes]% behave the same in Urdu as in English.
     */
    private static final String INVC = "\\u200B-\\u200F\\u202A-\\u202E\\u2060-\\u2069\\uFEFF\\u061C";
    private static final String INV = "[" + INVC + "]*";
    private static final String GAP = "[ \\t\\u00A0" + INVC + "]*";
    private static final String SPC = "[\\s\\u00A0\\u202F" + INVC + "]*";
    private static final String STAR = "[*\\u066D\\uFF0A]";
    private static final String PCT = "[%\\u066A\\uFF05]";
    private static final String BRACE = "[{}\\uFF5B\\uFF5D]";
    private static final String SQUARE = "[\\[\\]\\uFF3B\\uFF3D]";
    private static final String SLASH = "[/\\\\\\uFF0F]";

    private static final Pattern NL_TAG_LOOSE = Pattern.compile(
            GAP + STAR + INV + BRACE + INV + "n" + INV + "l" + INV + BRACE + INV + STAR + GAP,
            Pattern.CASE_INSENSITIVE);
    private static final Pattern FMT_TAG_LOOSE = Pattern.compile(
            STAR + INV + BRACE + INV + "(" + SLASH + ")?" + INV + "([bis])" + INV + BRACE + INV + STAR,
            Pattern.CASE_INSENSITIVE);
    private static final Pattern CODE_LOOSE = Pattern.compile(
            PCT + INV + SQUARE + SPC + "([A-Za-z]+)" + SPC + SQUARE + INV + "(" + PCT + ")?");
    private static final Pattern PLACEHOLDER_LOOSE = Pattern.compile(
            BRACE + INV + "([A-Za-z]+)" + INV + BRACE);

    private static boolean isInvisible(char c) {
        return (c >= 0x200B && c <= 0x200F) || (c >= 0x202A && c <= 0x202E)
                || (c >= 0x2060 && c <= 0x2069) || c == 0xFEFF || c == 0x061C;
    }

    /** Rewrites the loose (Urdu keyboard) forms of *{nL}*, *{b}*...*{/b}* and %[code]% into the exact ASCII forms. */
    static String normalizeTemplate(String text) {
        if (text == null || text.isEmpty()) return text;
        String t = NL_TAG_LOOSE.matcher(text).replaceAll(Matcher.quoteReplacement("*{nL}*"));
        Matcher f = FMT_TAG_LOOSE.matcher(t);
        StringBuilder sb = new StringBuilder();
        while (f.find()) {
            String slash = f.group(1) == null ? "" : "/";
            String letter = f.group(2).toLowerCase(Locale.ROOT);
            f.appendReplacement(sb, Matcher.quoteReplacement("*{" + slash + letter + "}*"));
        }
        f.appendTail(sb);
        t = sb.toString();
        Matcher c = CODE_LOOSE.matcher(t);
        sb = new StringBuilder();
        while (c.find()) {
            c.appendReplacement(sb, Matcher.quoteReplacement("%[" + c.group(1) + "]" + (c.group(2) != null ? "%" : "")));
        }
        c.appendTail(sb);
        return sb.toString();
    }

    /** One-pass {student} {class} {school} ... replacement; names are case-insensitive, unknown ones stay as typed. */
    private static String fillPlaceholders(String text, Map<String, String> values) {
        if (text == null || text.isEmpty()) return text;
        Map<String, String> byKey = new HashMap<>();
        for (Map.Entry<String, String> e : values.entrySet()) byKey.put(e.getKey().toLowerCase(Locale.ROOT), e.getValue());
        Matcher m = PLACEHOLDER_LOOSE.matcher(text);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            String val = byKey.get(m.group(1).toLowerCase(Locale.ROOT));
            m.appendReplacement(out, Matcher.quoteReplacement(val == null ? m.group() : val));
        }
        m.appendTail(out);
        return out.toString();
    }

    // ─────────────── new line tag: Fee Month *{nL}* Due Date  ->  two lines ───────────────
    /**
     * Opt-in: only the exact code *{nL}* (any letter case) is touched. A message without it is sent exactly
     * as written. Spaces around the tag are dropped so lines start/end clean.
     */
    private static final Pattern NEWLINE = Pattern.compile("[ \\t]*\\*\\{nl\\}\\*[ \\t]*", Pattern.CASE_INSENSITIVE);

    /** Replaces every *{nL}* with a real line break. Runs before applyFormatting so styles wrap per line. */
    static String applyNewLines(String text) {
        text = normalizeTemplate(text);
        if (text == null || text.indexOf('{') < 0) return text;
        return NEWLINE.matcher(text).replaceAll("\n");
    }

    // ─────────────── text formatting tags: *{b}*bold*{/b}*  *{i}*italic*{/i}*  *{s}*strike*{/s}* ───────────────
    /**
     * Opt-in: nothing happens unless the school writes the full, exact pair *{b}*text*{/b}* (same for i, s).
     * Plain text, a lone tag, or a bare {b} is left exactly as typed.
     */
    private static final Pattern FMT = Pattern.compile(
            "\\*\\{(b|i|s)\\}\\*(.*?)\\*\\{/\\1\\}\\*", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    /**
     * Turns the tags into WhatsApp formatting: b = *bold*, i = _italic_, s = ~strike~.
     * WhatsApp only formats when the marker touches the text, so spaces just inside a tag
     * ("*{b}*Fee Month *{/b}*") are moved outside the marker, and each line is wrapped on its own
     * because WhatsApp formatting cannot span a line break.
     */
    static String applyFormatting(String text) {
        text = normalizeTemplate(text);
        if (text == null || text.indexOf('{') < 0) return text;
        Matcher m = FMT.matcher(text);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            char t = Character.toLowerCase(m.group(1).charAt(0));
            String mark = t == 'b' ? "*" : t == 'i' ? "_" : "~";
            String[] lines = m.group(2).split("\n", -1);
            StringBuilder r = new StringBuilder();
            for (int i = 0; i < lines.length; i++) {
                if (i > 0) r.append('\n');
                String line = lines[i];
                String core = line.strip();
                int a = 0, b = core.length();
                while (a < b && isInvisible(core.charAt(a))) a++;
                while (b > a && isInvisible(core.charAt(b - 1))) b--;
                core = core.substring(a, b).strip();
                if (core.isEmpty()) { r.append(line); continue; }
                int lead = line.length() - line.stripLeading().length();
                int trail = line.length() - line.stripTrailing().length();
                r.append(line, 0, lead).append(mark).append(core).append(mark).append(line.substring(line.length() - trail));
            }
            m.appendReplacement(out, Matcher.quoteReplacement(r.toString()));
        }
        m.appendTail(out);
        return out.toString();
    }

    // ─────────────── %[code]% placeholders (Settings > WhatsApp > "Codes" button) ───────────────
    /** %[stName]%  (the closing % is optional so a typo like %[fine] still works). Names are case-insensitive. */
    private static final Pattern CODE = Pattern.compile("%\\[\\s*([A-Za-z]+)\\s*\\]%?");

    /** Maps each %[code]% to its value; a code we do not know is left in the text untouched. */
    static String fillCodes(String text, Map<String, String> values) {
        if (text == null || text.indexOf("%[") < 0) return text;
        Map<String, String> byCode = new HashMap<>();
        for (Map.Entry<String, String> e : values.entrySet()) byCode.put(e.getKey().toLowerCase(Locale.ROOT), e.getValue());
        Matcher m = CODE.matcher(text);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            String val = byCode.get(m.group(1).toLowerCase(Locale.ROOT));
            m.appendReplacement(out, Matcher.quoteReplacement(val == null ? m.group() : val));
        }
        m.appendTail(out);
        return out.toString();
    }

    /**
     * Values for the fee codes, read from the student's saved fee ledger row for that month:
     * (student codes stName stClass stSection grdName regNo are added by render() for every message)
     * stName feeMonth dueDate tutionFee arr transportFee ttlDisc otherFee fine ttlFee winDue AfDue.
     *  - arr      = unpaid balance carried over from the previous month (never more than the row's "other charges")
     *  - otherFee = the rest of the row's "other charges" (custom fee rows)
     *  - ttlFee   = the voucher total (tuition + transport + other + fine - discount)
     *  - winDue   = what is still payable on or before the due date
     *  - AfDue    = winDue + the late fee set in Settings > Late Fee (same as winDue when late fee is off)
     */
    private Map<String, String> feeCodes(String schoolId, Student st, String monthKey,
                                         Double fallbackTotal, Double fallbackRemaining) {
        Map<String, String> c = new HashMap<>();
        // These three never depend on the ledger, so they always work (before, a missing ledger row left
        // even %[stName]% unreplaced in the message).
        c.put("stName", st.getFullName() == null ? "" : st.getFullName());
        c.put("feeMonth", monthLabel(monthKey));
        c.put("dueDate", dueDate(schoolId, monthKey).format(DAY));
        Finance f = financeRepository.findByRegNoAndMonthKeyAndRecordTypeAndSchoolId(
                st.getRegNo(), monthKey, Finance.TYPE_STUDENT_FEE, schoolId).orElse(null);
        if (f == null) {
            // No fee row for this month (yet): amounts that are unknown show 0 instead of a raw %[code]%.
            double rem = fallbackRemaining == null ? 0.0 : fallbackRemaining;
            for (String k : new String[]{"tutionFee", "arr", "transportFee", "ttlDisc", "otherFee", "fine"}) c.put(k, "0");
            c.put("ttlFee", money(fallbackTotal == null ? rem : fallbackTotal));
            c.put("winDue", money(rem));
            c.put("AfDue", money(rem + lateFeeFor(schoolId, 0.0)));
            return c;
        }
        double tuition = nz(f.getBaseTuitionFee());
        double other = nz(f.getOtherCharges());
        double arrears = Math.min(other, previousBalance(schoolId, st, monthKey));
        double fine = Math.max(nz(f.getTotalFineCharged()), nz(f.getFineAmount()));
        double payable = nz(f.getRemainingBalance());

        double late = lateFeeFor(schoolId, tuition);
        c.put("tutionFee", money(tuition));
        c.put("arr", money(arrears));
        c.put("transportFee", money(nz(f.getTransportFee())));
        c.put("ttlDisc", money(nz(f.getTotalDiscountApplied())));
        c.put("otherFee", money(Math.max(0.0, other - arrears)));
        c.put("fine", money(fine));
        c.put("ttlFee", money(nz(f.getNetPayable())));
        c.put("winDue", money(payable));
        c.put("AfDue", money(payable + late));
        return c;
    }

    /** Late fee from Settings > Late Fee (fixed amount, or percent of tuition); 0 when late fee is off. */
    private double lateFeeFor(String schoolId, double tuition) {
        SchoolSettings ss = settingsRepository.findBySchoolId(schoolId).orElse(null);
        if (ss == null || Boolean.FALSE.equals(ss.getLateFeeEnabled()) || ss.getLateFeeAmount() == null) return 0.0;
        return "percent".equalsIgnoreCase(ss.getLateFeeType())
                ? tuition * ss.getLateFeeAmount() / 100.0 : ss.getLateFeeAmount();
    }

    /**
     * The voucher message is sent from a background thread the moment the voucher is generated, so the
     * student's fee row may not be committed yet. Wait briefly (max ~4 s) so the codes get the real values.
     */
    private void waitForLedger(String schoolId, String regNo, String monthKey) {
        for (int i = 0; i < 8; i++) {
            if (financeRepository.findByRegNoAndMonthKeyAndRecordTypeAndSchoolId(
                    regNo, monthKey, Finance.TYPE_STUDENT_FEE, schoolId).isPresent()) return;
            try { Thread.sleep(500); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
        }
    }

    /** Unpaid balance of the latest earlier month, or the student's opening arrears if there is none. */
    private double previousBalance(String schoolId, Student st, String monthKey) {
        Finance latest = null;
        for (Finance r : financeRepository.findBySchoolIdAndRegNo(schoolId, st.getRegNo())) {
            if (!Finance.TYPE_STUDENT_FEE.equals(r.getRecordType()) || r.getMonthKey() == null
                    || r.getMonthKey().compareTo(monthKey) >= 0) continue;
            if (latest == null || r.getMonthKey().compareTo(latest.getMonthKey()) > 0) latest = r;
        }
        return latest != null ? nz(latest.getRemainingBalance()) : nz(st.getArrears());
    }

    private static double nz(Double d) { return d == null ? 0.0 : d; }

    private String schoolName(String schoolId) {
        return settingsRepository.findBySchoolId(schoolId).map(SchoolSettings::getSchoolName)
                .filter(s -> s != null && !s.isBlank()).orElse("the school");
    }

    /** Guardian name for {guardian}: the saved guardian, else the father's name, else empty. */
    private static String guardianOf(Student st) {
        if (st == null) return "";
        if (notBlank(st.getGuardianName())) return st.getGuardianName().trim();
        return notBlank(st.getFatherFullName()) ? st.getFatherFullName().trim() : "";
    }

    /**
     * The SCHOOL's contact phone (Settings > School Info) for {phone}: the main number, else the alternate one.
     * Empty when the school has not saved either. This is never the student's or guardian's number.
     */
    private String schoolPhone(String schoolId) {
        if (schoolId == null) return "";
        return settingsRepository.findBySchoolId(schoolId).map(ss -> {
            if (notBlank(ss.getSchoolPhone())) return ss.getSchoolPhone().trim();
            return notBlank(ss.getSchoolPhoneAlt()) ? ss.getSchoolPhoneAlt().trim() : "";
        }).orElse("");
    }

    private static String money(double d) { return d == Math.floor(d) ? String.valueOf((long) d) : String.format("%.2f", d); }
    private static boolean notBlank(String s) { return s != null && !s.isBlank(); }
}
