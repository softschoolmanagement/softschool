package com.softschool.backend.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.softschool.backend.model.School;
import com.softschool.backend.model.SchoolSettings;
import com.softschool.backend.model.ExamResult;
import com.softschool.backend.model.Student;
import com.softschool.backend.model.WebsiteApiAccess;
import com.softschool.backend.repository.ExamResultRepository;
import com.softschool.backend.repository.SchoolRepository;
import com.softschool.backend.repository.SchoolSettingsRepository;
import com.softschool.backend.repository.StaffRepository;
import com.softschool.backend.repository.StudentRepository;
import com.softschool.backend.repository.WebsiteApiAccessRepository;
import com.softschool.backend.security.PasswordHashUtil;
import com.softschool.backend.service.PlanEnforcementService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.*;

/**
 * Settings > Website Management > "Get API" — instant access, no approval.
 *
 * Keys (see WebsiteApiAccess):
 *   - the school sets a STRONG API password (saved only as a PBKDF2 hash);
 *   - the server makes a SECRET KEY for the school (saved, never shown or sent);
 *   - the school gets a PUBLIC KEY = HMAC-SHA256(secret key, schoolId + password hash).
 *     The website sends the school ID (in the address) and the public key; the server
 *     recomputes the public key from the saved password hash and secret key and compares.
 *   - The API is OFF (403) until the school adds its website URL.
 *
 * School (Settings) — under /api/settings/** so SchoolAuthFilter requires the school's own session.
 * EVERY change needs the API password (5 wrong in a row lock these for 15 minutes, 429):
 *   GET  /api/settings/{schoolId}/website/api-access            -> { schoolId, schoolName, access | null }  (no key)
 *   POST /api/settings/{schoolId}/website/api-access            -> first time: { websiteUrl?, platform, platformOther?, password }
 *                                                                  makes the secret key and returns the public key;
 *                                                                  later: { websiteUrl, platform, platformOther, password }
 *   POST .../api-access/reveal     { password }                     -> public key
 *   POST .../api-access/password   { currentPassword, newPassword } -> new public key
 *   POST .../api-access/key        { password }                     -> new secret key -> new public key
 *   POST .../api-access/status     { password, disabled: true|false } -> turn the API off (block) / on again
 *   POST .../api-access/delete     { password }                     -> removes the access, password and keys
 *   POST .../api-access/reset      { code, newPassword }  (forgot password) -> the one-time code from the
 *                                    Super Admin portal; new password AND new secret key -> new public key
 *
 * Super Admin — under /api/admin/** (AdminAuthFilter):
 *   GET  /api/admin/schools/{id}/website-api              -> does the school use the API, is a reset code active
 *   POST /api/admin/schools/{id}/website-api/reset-code   -> NEW one-time reset code (15 minutes, works once,
 *                                                             only its hash is stored; shown here once)
 *
 * Public website API — the website sends the public key as the X-Public-Key header (or ?public_key=...).
 * It opens ONLY these (read-only) and nothing else in the app:
 *   GET /api/public/website/{schoolId}                      all Website Management content   (SchoolWebsiteController)
 *   GET /api/public/website/{schoolId}/sections/{section}   one section / component, incl. photos + videos
 *   GET /api/public/website/{schoolId}/stats                { totalStudents, totalStaff }
 *   GET /api/public/website/{schoolId}/classes              classes with standard (monthly) fee and annual fee
 *   GET /api/public/website/{schoolId}/email                { email }
 *   GET /api/public/website/{schoolId}/school-info          all contact details + social media links in one answer
 *   GET /api/public/website/{schoolId}/social-media         { facebook, instagram, youtube, tiktok }
 *   GET /api/public/website/{schoolId}/contact-phone        { phone }
 *   GET /api/public/website/{schoolId}/whatsapp-number      { whatsappNumber }
 *   GET /api/public/website/{schoolId}/address              { address }
 *   GET /api/public/website/{schoolId}/website-address      { website }
 *   GET /api/public/website/{schoolId}/principal            { principalName }
 *   GET /api/public/website/{schoolId}/registration-number  { registrationNumber }
 *   GET /api/public/website/{schoolId}/result?regNo=..&name=..   one student's SENT results (name AND reg number
 *                                                                must both match; 10 wrong names per reg number per hour)
 * Answers: 404 unknown school, 401 missing / wrong public key, 403 API disabled or website URL not added yet.
 * Pictures and PDFs (/images/{file}, /files/{file}) need no key, so <img> and links work.
 * CorsHeaderFilter lets any website call /api/public/website/** (read-only, no cookies).
 */
@RestController
public class WebsiteApiController {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> PLATFORMS = Set.of("custom", "wordpress", "other");
    private static final SecureRandom RANDOM = new SecureRandom();
    static final int MAX_TRIES = 5;
    static final long LOCK_MS = 15 * 60 * 1000L;
    static final String BAD_KEY = "Missing or wrong public key. Send it as the X-Public-Key header or ?public_key=... "
            + "(Settings > Website Management > API Keys & Docs).";
    static final String DISABLED = "The school has turned its website API off "
            + "(Settings > Website Management > API Keys & Docs > Turn API on).";
    static final long RESET_CODE_MS = 15 * 60 * 1000L;
    private static final char[] CODE_CHARS = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789".toCharArray();
    static final String NO_URL = "The API is off until the school adds its website URL "
            + "(Settings > Website Management > API Keys & Docs > Add website URL).";

    private final WebsiteApiAccessRepository access;
    private final SchoolRepository schools;
    private final SchoolSettingsRepository settings;
    private final StudentRepository students;
    private final StaffRepository staff;
    private final PlanEnforcementService plans;
    private final ExamResultRepository results;

    public WebsiteApiController(WebsiteApiAccessRepository access, SchoolRepository schools,
                                SchoolSettingsRepository settings, StudentRepository students,
                                StaffRepository staff, PlanEnforcementService plans,
                                ExamResultRepository results) {
        this.access = access;
        this.schools = schools;
        this.settings = settings;
        this.students = students;
        this.staff = staff;
        this.plans = plans;
        this.results = results;
    }

    // ═════════════════════════ KEYS ═════════════════════════

    /** 32 random bytes, Base64. */
    static String newSecret() {
        byte[] b = new byte[32];
        RANDOM.nextBytes(b);
        return Base64.getEncoder().encodeToString(b);
    }

    /** The public key for the CURRENT password hash and secret key: "pk_" + Base64url(HMAC-SHA256). */
    static String publicKeyOf(WebsiteApiAccess a) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(Base64.getDecoder().decode(a.getSecretKey()), "HmacSHA256"));
            byte[] h = mac.doFinal((a.getSchoolId() + "|" + a.getPasswordHash()).getBytes(StandardCharsets.UTF_8));
            return "pk_" + Base64.getUrlEncoder().withoutPadding().encodeToString(h);
        } catch (Exception e) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", e);
        }
    }

    /** The public key a website sent: X-Public-Key header, else ?public_key=. */
    static String keyOf(HttpServletRequest req) {
        String k = req.getHeader("X-Public-Key");
        if (k == null || k.isBlank()) k = req.getParameter("public_key");
        return k == null ? "" : k.trim();
    }

    /** True when {@code key} matches the key made from the saved password hash and secret key (constant-time). */
    static boolean keyMatches(WebsiteApiAccess a, String key) {
        if (key == null || key.isEmpty() || key.length() > 80 || a.getSecretKey() == null || a.getPasswordHash() == null) return false;
        return MessageDigest.isEqual(publicKeyOf(a).getBytes(StandardCharsets.UTF_8), key.getBytes(StandardCharsets.UTF_8));
    }

    /** null when the call may go ahead, else 404 unknown school, 401 bad key, 403 website URL missing. */
    public ResponseEntity<?> guard(String schoolId, HttpServletRequest req) {
        if (!schools.existsBySchoolId(schoolId)) return ResponseEntity.notFound().build();
        WebsiteApiAccess a = access.findBySchoolId(schoolId).orElse(null);
        if (a == null || !keyMatches(a, keyOf(req))) return error(401, BAD_KEY);
        if (Boolean.TRUE.equals(a.getDisabled())) return error(403, DISABLED);
        if (a.getWebsiteUrl() == null || a.getWebsiteUrl().isBlank()) return error(403, NO_URL);
        return null;
    }

    /** null when strong enough, else what is missing. Checked again here, not only in the browser. */
    static String weakPassword(String pw, String schoolId) {
        if (pw == null || pw.length() < 10) return "The API password must be at least 10 characters.";
        if (pw.length() > 128) return "The API password can be at most 128 characters.";
        if (!pw.chars().anyMatch(Character::isUpperCase)) return "Add a capital letter (A-Z) to the API password.";
        if (!pw.chars().anyMatch(Character::isLowerCase)) return "Add a small letter (a-z) to the API password.";
        if (!pw.chars().anyMatch(Character::isDigit)) return "Add a number (0-9) to the API password.";
        if (pw.chars().allMatch(Character::isLetterOrDigit)) return "Add a symbol such as ! @ # $ % to the API password.";
        if (pw.chars().anyMatch(Character::isWhitespace)) return "The API password cannot contain spaces.";
        if (schoolId != null && !schoolId.isBlank() && pw.toLowerCase(Locale.ROOT).contains(schoolId.toLowerCase(Locale.ROOT)))
            return "The API password cannot contain the school ID.";
        return null;
    }

    // ═════════════════════════ SCHOOL (Settings) ═════════════════════════

    @GetMapping("/api/settings/{schoolId}/website/api-access")
    public ResponseEntity<?> get(@PathVariable String schoolId) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("schoolId", schoolId);
        m.put("schoolName", schools.findBySchoolId(schoolId).map(School::getName).orElse(""));
        m.put("access", access.findBySchoolId(schoolId).map(WebsiteApiController::view).orElse(null));
        return ResponseEntity.ok(m);
    }

    @PostMapping(value = "/api/settings/{schoolId}/website/api-access", consumes = MediaType.APPLICATION_JSON_VALUE)
    public synchronized ResponseEntity<?> save(@PathVariable String schoolId, @RequestBody String body) {
        plans.requireFeature(schoolId, PlanEnforcementService.FEATURE_SETTINGS);
        JsonNode in = read(body);
        if (in == null) return bad("The form could not be read.");

        String platform = in.path("platform").asText("").trim().toLowerCase(Locale.ROOT);
        if (!PLATFORMS.contains(platform)) return bad("Choose the website platform: Custom, WordPress or Other.");
        String platformOther = "other".equals(platform) ? clean(in.path("platformOther").asText(""), 100) : "";
        String url = clean(in.path("websiteUrl").asText(""), 300);
        if (!url.isEmpty() && !validUrl(url)) return bad("The website URL must be a full address, e.g. https://www.myschool.edu.pk");
        if (!schools.existsBySchoolId(schoolId)) return ResponseEntity.notFound().build();

        long now = System.currentTimeMillis();
        WebsiteApiAccess a = access.findBySchoolId(schoolId).orElse(null);
        boolean first = a == null;
        if (first) {                           // first time: password + secret key -> public key straight away
            String pw = in.path("password").asText("");
            String weak = weakPassword(pw, schoolId);
            if (weak != null) return bad(weak);
            a = new WebsiteApiAccess();
            a.setSchoolId(schoolId);
            a.setPasswordHash(PasswordHashUtil.hash(pw));
            a.setSecretKey(newSecret());
            a.setFailedTries(0);
            a.setKeyCreatedAt(now);
            a.setCreatedAt(now);
        } else {                               // editing the website URL / platform needs the API password
            ResponseEntity<?> no = checkPassword(a, in.path("password").asText(""));
            if (no != null) return no;
        }
        a.setWebsiteUrl(url);
        a.setPlatform(platform);
        a.setPlatformOther(platformOther);
        a.setUpdatedAt(now);
        access.save(a);
        return ResponseEntity.ok(first ? withKey(a) : view(a));
    }

    /** Shows the public key again after the API password is entered. */
    @PostMapping(value = "/api/settings/{schoolId}/website/api-access/reveal", consumes = MediaType.APPLICATION_JSON_VALUE)
    public synchronized ResponseEntity<?> reveal(@PathVariable String schoolId, @RequestBody String body) {
        JsonNode in = read(body);
        WebsiteApiAccess a = access.findBySchoolId(schoolId).orElse(null);
        if (a == null) return ResponseEntity.notFound().build();
        ResponseEntity<?> no = checkPassword(a, in == null ? "" : in.path("password").asText(""));
        return no != null ? no : ResponseEntity.ok(withKey(a));
    }

    /** Change the API password (needs the current one). The public key changes; the old one stops. */
    @PostMapping(value = "/api/settings/{schoolId}/website/api-access/password", consumes = MediaType.APPLICATION_JSON_VALUE)
    public synchronized ResponseEntity<?> changePassword(@PathVariable String schoolId, @RequestBody String body) {
        plans.requireFeature(schoolId, PlanEnforcementService.FEATURE_SETTINGS);
        JsonNode in = read(body);
        if (in == null) return bad("The form could not be read.");
        WebsiteApiAccess a = access.findBySchoolId(schoolId).orElse(null);
        if (a == null) return ResponseEntity.notFound().build();
        String next = in.path("newPassword").asText("");
        String weak = weakPassword(next, schoolId);
        if (weak != null) return bad(weak);
        ResponseEntity<?> no = checkPassword(a, in.path("currentPassword").asText(""));
        if (no != null) return no;
        if (PasswordHashUtil.verify(next, a.getPasswordHash())) return bad("The new API password must be different from the current one.");
        long now = System.currentTimeMillis();
        a.setPasswordHash(PasswordHashUtil.hash(next));
        a.setKeyCreatedAt(now);
        a.setUpdatedAt(now);
        access.save(a);
        return ResponseEntity.ok(withKey(a));
    }

    /** "Generate new public key": a new secret key (needs the API password). The old public key stops at once. */
    @PostMapping(value = "/api/settings/{schoolId}/website/api-access/key", consumes = MediaType.APPLICATION_JSON_VALUE)
    public synchronized ResponseEntity<?> regenerateKey(@PathVariable String schoolId, @RequestBody String body) {
        plans.requireFeature(schoolId, PlanEnforcementService.FEATURE_SETTINGS);
        JsonNode in = read(body);
        WebsiteApiAccess a = access.findBySchoolId(schoolId).orElse(null);
        if (a == null) return ResponseEntity.notFound().build();
        ResponseEntity<?> no = checkPassword(a, in == null ? "" : in.path("password").asText(""));
        if (no != null) return no;
        long now = System.currentTimeMillis();
        a.setSecretKey(newSecret());
        a.setKeyCreatedAt(now);
        a.setUpdatedAt(now);
        access.save(a);
        return ResponseEntity.ok(withKey(a));
    }

    /** "Disable API" (block) / "Turn API on" (reactivate). Needs the API password. Keys stay the same. */
    @PostMapping(value = "/api/settings/{schoolId}/website/api-access/status", consumes = MediaType.APPLICATION_JSON_VALUE)
    public synchronized ResponseEntity<?> setStatus(@PathVariable String schoolId, @RequestBody String body) {
        plans.requireFeature(schoolId, PlanEnforcementService.FEATURE_SETTINGS);
        JsonNode in = read(body);
        if (in == null || !in.path("disabled").isBoolean()) return bad("Say whether the API should be off (disabled: true) or on (disabled: false).");
        WebsiteApiAccess a = access.findBySchoolId(schoolId).orElse(null);
        if (a == null) return ResponseEntity.notFound().build();
        ResponseEntity<?> no = checkPassword(a, in.path("password").asText(""));
        if (no != null) return no;
        a.setDisabled(in.path("disabled").asBoolean());
        a.setUpdatedAt(System.currentTimeMillis());
        access.save(a);
        return ResponseEntity.ok(view(a));
    }

    /** "Delete API access": removes the password, the secret key and the details. Needs the API password. */
    @PostMapping(value = "/api/settings/{schoolId}/website/api-access/delete", consumes = MediaType.APPLICATION_JSON_VALUE)
    public synchronized ResponseEntity<?> delete(@PathVariable String schoolId, @RequestBody String body) {
        JsonNode in = read(body);
        WebsiteApiAccess a = access.findBySchoolId(schoolId).orElse(null);
        if (a == null) return ResponseEntity.notFound().build();
        ResponseEntity<?> no = checkPassword(a, in == null ? "" : in.path("password").asText(""));
        if (no != null) return no;
        access.deleteBySchoolId(schoolId);
        return ResponseEntity.ok(Collections.singletonMap("deleted", true));
    }

    /**
     * "Forgot API password": needs the one-time code made in the Super Admin portal. Sets the new password
     * and a new secret key, so the old public key stops working and the website needs the new one.
     */
    @PostMapping(value = "/api/settings/{schoolId}/website/api-access/reset", consumes = MediaType.APPLICATION_JSON_VALUE)
    public synchronized ResponseEntity<?> resetPassword(@PathVariable String schoolId, @RequestBody String body) {
        plans.requireFeature(schoolId, PlanEnforcementService.FEATURE_SETTINGS);
        JsonNode in = read(body);
        if (in == null) return bad("The form could not be read.");
        WebsiteApiAccess a = access.findBySchoolId(schoolId).orElse(null);
        if (a == null) return ResponseEntity.notFound().build();
        String next = in.path("newPassword").asText("");
        String weak = weakPassword(next, schoolId);
        if (weak != null) return bad(weak);
        long now = System.currentTimeMillis();
        if (a.getLockedUntil() != null && a.getLockedUntil() > now) return checkPassword(a, "");   // same 429 answer
        String code = in.path("code").asText("").replaceAll("[\\s-]", "").toUpperCase(Locale.ROOT);
        boolean live = a.getResetCodeHash() != null && a.getResetCodeExpiresAt() != null && a.getResetCodeExpiresAt() > now;
        if (!live || code.isEmpty() || code.length() > 20 || !PasswordHashUtil.verify(code, a.getResetCodeHash())) {
            ResponseEntity<?> wrong = countWrong(a, now);
            if (wrong != null) return wrong;
            return error(401, live ? "Wrong reset code." : "No active reset code. Ask SoftSchool for a new one-time code.");
        }
        a.setPasswordHash(PasswordHashUtil.hash(next));
        a.setSecretKey(newSecret());
        a.setResetCodeHash(null);              // works once
        a.setResetCodeExpiresAt(null);
        a.setFailedTries(0);
        a.setLockedUntil(null);
        a.setKeyCreatedAt(now);
        a.setUpdatedAt(now);
        access.save(a);
        return ResponseEntity.ok(withKey(a));
    }

    // ═════════════════════════ SUPER ADMIN ═════════════════════════

    @GetMapping("/api/admin/schools/{id}/website-api")
    public ResponseEntity<?> adminInfo(@PathVariable Long id) {
        School school = schools.findById(id).orElse(null);
        if (school == null) return error(404, "School not found.");
        WebsiteApiAccess a = access.findBySchoolId(school.getSchoolId()).orElse(null);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("hasAccess", a != null);
        if (a != null) {
            m.put("websiteUrl", a.getWebsiteUrl() == null ? "" : a.getWebsiteUrl());
            m.put("status", statusOf(a));
            m.put("createdAt", a.getCreatedAt());
            long now = System.currentTimeMillis();
            m.put("resetCodeExpiresAt", a.getResetCodeExpiresAt() != null && a.getResetCodeExpiresAt() > now && a.getResetCodeHash() != null
                    ? a.getResetCodeExpiresAt() : null);
        }
        return ResponseEntity.ok(m);
    }

    /** A new one-time API-password reset code for the school. Any earlier code stops working. */
    @PostMapping("/api/admin/schools/{id}/website-api/reset-code")
    public synchronized ResponseEntity<?> adminResetCode(@PathVariable Long id) {
        School school = schools.findById(id).orElse(null);
        if (school == null) return error(404, "School not found.");
        WebsiteApiAccess a = access.findBySchoolId(school.getSchoolId()).orElse(null);
        if (a == null) return error(404, "This school has not set up its website API yet.");
        StringBuilder code = new StringBuilder();
        for (int i = 0; i < 10; i++) code.append(CODE_CHARS[RANDOM.nextInt(CODE_CHARS.length)]);
        long expires = System.currentTimeMillis() + RESET_CODE_MS;
        a.setResetCodeHash(PasswordHashUtil.hashToken(code.toString()));   // 50 random bits: a salted SHA-256 is enough
        a.setResetCodeExpiresAt(expires);
        access.save(a);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("code", code.substring(0, 5) + "-" + code.substring(5));
        m.put("expiresAt", expires);
        return ResponseEntity.ok(m);
    }

    /** null when right; 429 while locked; 401 when wrong (5 wrong in a row lock it for 15 minutes). */
    private ResponseEntity<?> checkPassword(WebsiteApiAccess a, String pw) {
        long now = System.currentTimeMillis();
        if (a.getLockedUntil() != null && a.getLockedUntil() > now) {
            long min = Math.max(1, (a.getLockedUntil() - now + 59_999) / 60_000);
            return error(429, "Too many wrong tries. Try again in " + min + " minute" + (min == 1 ? "" : "s") + ".");
        }
        if (pw != null && !pw.isEmpty() && pw.length() <= 128 && PasswordHashUtil.verify(pw, a.getPasswordHash())) {
            if (a.getFailedTries() != null && a.getFailedTries() != 0) {
                a.setFailedTries(0);
                a.setLockedUntil(null);
                access.save(a);
            }
            return null;
        }
        ResponseEntity<?> locked = countWrong(a, now);
        return locked != null ? locked : error(401, "Wrong API password.");
    }

    /** Counts one wrong password / code; the 5th in a row locks for 15 minutes (returns the 429), else null. */
    private ResponseEntity<?> countWrong(WebsiteApiAccess a, long now) {
        int tries = (a.getFailedTries() == null ? 0 : a.getFailedTries()) + 1;
        if (tries >= MAX_TRIES) {
            a.setFailedTries(0);
            a.setLockedUntil(now + LOCK_MS);
            access.save(a);
            return error(429, "Too many wrong tries. Try again in 15 minutes.");
        }
        a.setFailedTries(tries);
        access.save(a);
        return null;
    }

    // ═════════════════════════ PUBLIC (needs the public key + website URL) ═════════════════════════

    @GetMapping("/api/public/website/{schoolId}/stats")
    public ResponseEntity<?> stats(@PathVariable String schoolId, HttpServletRequest req) {
        ResponseEntity<?> no = guard(schoolId, req);
        if (no != null) return no;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("totalStudents", students.countActiveBySchoolId(schoolId));   // active students (not graduated / dropped)
        m.put("totalStaff", staff.countBySchoolId(schoolId));               // active staff (not archived)
        return ResponseEntity.ok(m);
    }

    /** Classes from Settings > Classes & Fees: standard fee = monthly tuition, annual fee = annual fund. */
    @GetMapping("/api/public/website/{schoolId}/classes")
    public ResponseEntity<?> classes(@PathVariable String schoolId, HttpServletRequest req) {
        ResponseEntity<?> no = guard(schoolId, req);
        if (no != null) return no;
        List<Map<String, Object>> out = new ArrayList<>();
        SchoolSettings s = settings.findBySchoolId(schoolId).orElse(null);
        if (s != null && s.getClasses() != null) {
            for (SchoolSettings.ClassFee c : s.getClasses()) {
                if (c == null || c.getClassName() == null || c.getClassName().isBlank()) continue;
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("className", c.getClassName().trim());
                List<String> sections = new ArrayList<>();
                if (c.getSections() != null) {
                    for (String sec : c.getSections().split(",")) if (!sec.isBlank()) sections.add(sec.trim());
                }
                m.put("sections", sections);
                m.put("standardFee", c.getFee() == null ? 0 : c.getFee());
                m.put("annualFee", c.getFund() == null ? 0 : c.getFund());
                out.add(m);
            }
        }
        return ResponseEntity.ok(Collections.singletonMap("classes", out));
    }

    @GetMapping("/api/public/website/{schoolId}/email")
    public ResponseEntity<?> email(@PathVariable String schoolId, HttpServletRequest req) {
        ResponseEntity<?> no = guard(schoolId, req);
        if (no != null) return no;
        String email = settings.findBySchoolId(schoolId).map(SchoolSettings::getSchoolEmail).orElse(null);
        return ResponseEntity.ok(Collections.singletonMap("email", email == null ? "" : email.trim()));
    }

    // ───── contact details and social media from Settings > Info & Setting. Fields left empty there are "" here. ─────

    /** Everything in one answer: contact details and social media links. */
    @GetMapping("/api/public/website/{schoolId}/school-info")
    public ResponseEntity<?> schoolInfo(@PathVariable String schoolId, HttpServletRequest req) {
        ResponseEntity<?> no = guard(schoolId, req);
        if (no != null) return no;
        SchoolSettings s = settings.findBySchoolId(schoolId).orElseGet(SchoolSettings::new);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("address", text(s.getSchoolAddress()));
        m.put("phone", text(s.getSchoolPhone()));
        m.put("whatsappNumber", text(s.getSchoolPhoneAlt()));
        m.put("email", text(s.getSchoolEmail()));
        m.put("website", text(s.getSchoolWebsite()));
        m.put("principalName", text(s.getSchoolPrincipal()));
        m.put("registrationNumber", text(s.getSchoolRegNo()));
        m.put("socialMedia", social(s));
        return ResponseEntity.ok(m);
    }

    @GetMapping("/api/public/website/{schoolId}/social-media")
    public ResponseEntity<?> socialMedia(@PathVariable String schoolId, HttpServletRequest req) {
        ResponseEntity<?> no = guard(schoolId, req);
        if (no != null) return no;
        return ResponseEntity.ok(social(settings.findBySchoolId(schoolId).orElseGet(SchoolSettings::new)));
    }

    @GetMapping("/api/public/website/{schoolId}/contact-phone")
    public ResponseEntity<?> contactPhone(@PathVariable String schoolId, HttpServletRequest req) {
        return oneDetail(schoolId, req, "phone", SchoolSettings::getSchoolPhone);
    }

    @GetMapping("/api/public/website/{schoolId}/whatsapp-number")
    public ResponseEntity<?> whatsappNumber(@PathVariable String schoolId, HttpServletRequest req) {
        return oneDetail(schoolId, req, "whatsappNumber", SchoolSettings::getSchoolPhoneAlt);
    }

    @GetMapping("/api/public/website/{schoolId}/address")
    public ResponseEntity<?> address(@PathVariable String schoolId, HttpServletRequest req) {
        return oneDetail(schoolId, req, "address", SchoolSettings::getSchoolAddress);
    }

    @GetMapping("/api/public/website/{schoolId}/website-address")
    public ResponseEntity<?> websiteAddress(@PathVariable String schoolId, HttpServletRequest req) {
        return oneDetail(schoolId, req, "website", SchoolSettings::getSchoolWebsite);
    }

    @GetMapping("/api/public/website/{schoolId}/principal")
    public ResponseEntity<?> principal(@PathVariable String schoolId, HttpServletRequest req) {
        return oneDetail(schoolId, req, "principalName", SchoolSettings::getSchoolPrincipal);
    }

    @GetMapping("/api/public/website/{schoolId}/registration-number")
    public ResponseEntity<?> registrationNumber(@PathVariable String schoolId, HttpServletRequest req) {
        return oneDetail(schoolId, req, "registrationNumber", SchoolSettings::getSchoolRegNo);
    }

    /** One field of Settings > Info & Setting as { key: value }. */
    private ResponseEntity<?> oneDetail(String schoolId, HttpServletRequest req, String key,
                                        java.util.function.Function<SchoolSettings, String> field) {
        ResponseEntity<?> no = guard(schoolId, req);
        if (no != null) return no;
        return ResponseEntity.ok(Collections.singletonMap(key, text(settings.findBySchoolId(schoolId).map(field).orElse(""))));
    }

    private static Map<String, Object> social(SchoolSettings s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("facebook", text(s.getSocialFacebook()));
        m.put("instagram", text(s.getSocialInstagram()));
        m.put("youtube", text(s.getSocialYoutube()));
        m.put("tiktok", text(s.getSocialTiktok()));
        return m;
    }

    private static String text(String v) {
        return v == null ? "" : v.trim();
    }

    // wrong names per (school, reg number): 10 an hour, so a name cannot be guessed for a known reg number
    private final Map<String, long[]> resultMisses = new java.util.concurrent.ConcurrentHashMap<>();
    static final int RESULT_MISSES = 10;
    static final long RESULT_WINDOW_MS = 60 * 60 * 1000L;
    static final String NO_RESULT = "No result found for this name and registration number.";

    /**
     * Result lookup for the school website: ?regNo=...&name=... — the reg number and the student's full name
     * (any capital / small letters and spacing) must BOTH match. Gives only results the school has sent
     * to parents (Parent Portal > Results). The same 404 answer for an unknown reg number and a wrong name,
     * so the website cannot be used to find out which reg numbers exist.
     */
    @GetMapping("/api/public/website/{schoolId}/result")
    public ResponseEntity<?> result(@PathVariable String schoolId, HttpServletRequest req) {
        ResponseEntity<?> no = guard(schoolId, req);
        if (no != null) return no;
        String regNo = req.getParameter("regNo") == null ? "" : req.getParameter("regNo").trim();
        String name = normName(req.getParameter("name"));
        if (regNo.isEmpty() || name.isEmpty() || regNo.length() > 64 || name.length() > 120)
            return bad("Send both the student's registration number (regNo) and full name (name).");
        String missKey = schoolId + "|" + regNo.toLowerCase(Locale.ROOT);
        long now = System.currentTimeMillis();
        long[] miss = resultMisses.get(missKey);
        if (miss != null && now - miss[0] < RESULT_WINDOW_MS && miss[1] >= RESULT_MISSES)
            return error(429, "Too many wrong tries for this registration number. Try again later.");

        Student st = students.findByRegNoAndSchoolId(regNo, schoolId).orElse(null);
        if (st == null || !normName(st.getFullName()).equals(name)) {
            resultMisses.compute(missKey, (k, v) -> v == null || now - v[0] >= RESULT_WINDOW_MS ? new long[]{now, 1} : new long[]{v[0], v[1] + 1});
            if (resultMisses.size() > 50_000) resultMisses.entrySet().removeIf(e -> now - e.getValue()[0] >= RESULT_WINDOW_MS);
            return error(404, NO_RESULT);
        }
        resultMisses.remove(missKey);

        List<ExamResult> rows = new ArrayList<>(results.findBySchoolIdAndRegNoAndVisibleTrue(schoolId, st.getRegNo()));
        rows.sort(Comparator.comparing((ExamResult r) -> r.getSession() == null ? "" : r.getSession()).reversed()
                .thenComparing(r -> r.getUpdatedAt() == null ? java.time.Instant.EPOCH : r.getUpdatedAt(), Comparator.reverseOrder()));
        List<Map<String, Object>> list = new ArrayList<>();
        for (ExamResult r : rows) {
            JsonNode p;
            try { p = JSON.readTree(r.getPayloadJson()); } catch (Exception e) { continue; }
            List<Map<String, Object>> subjects = new ArrayList<>();
            double total = 0, got = 0;
            for (JsonNode sub : p.path("subjects")) {
                Map<String, Object> o = new LinkedHashMap<>();
                o.put("name", sub.path("name").asText(""));
                o.put("total", sub.path("total").asDouble(0));
                o.put("obtained", sub.path("obtained").asDouble(0));
                o.put("absent", sub.path("absent").asBoolean(false));
                total += sub.path("total").asDouble(0);
                got += sub.path("obtained").asDouble(0);
                subjects.add(o);
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("session", r.getSession());
            m.put("term", r.getTerm());
            m.put("termName", prettyTerm(r.getTerm()));
            m.put("subjects", subjects);
            m.put("totalMarks", total);
            m.put("obtainedMarks", got);
            m.put("percentage", total > 0 ? Math.round(got * 10000.0 / total) / 100.0 : 0);
            list.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, Object> who = new LinkedHashMap<>();
        who.put("name", st.getFullName() == null ? "" : st.getFullName().trim());
        who.put("regNo", st.getRegNo());
        who.put("className", st.getStudentClass() == null ? "" : st.getStudentClass().trim());
        who.put("section", st.getSection() == null ? "" : st.getSection().trim());
        out.put("student", who);
        out.put("results", list);
        return ResponseEntity.ok(out);
    }

    static String normName(String s) {
        return s == null ? "" : s.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    /** "first-term" -> "First Term" (same as the parent portal). */
    static String prettyTerm(String key) {
        if (key == null) return "";
        StringBuilder b = new StringBuilder();
        for (String w : key.replace('_', '-').split("-")) {
            if (w.isEmpty()) continue;
            if (b.length() > 0) b.append(' ');
            b.append(Character.toUpperCase(w.charAt(0))).append(w.substring(1));
        }
        return b.length() == 0 ? key : b.toString();
    }

    // ═════════════════════════ HELPERS ═════════════════════════

    /** What the Settings page sees. Never the secret key, the password hash or the public key. */
    static Map<String, Object> view(WebsiteApiAccess a) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("schoolId", a.getSchoolId());
        m.put("websiteUrl", a.getWebsiteUrl() == null ? "" : a.getWebsiteUrl());
        m.put("platform", a.getPlatform() == null ? "" : a.getPlatform());
        m.put("platformOther", a.getPlatformOther() == null ? "" : a.getPlatformOther());
        m.put("disabled", Boolean.TRUE.equals(a.getDisabled()));
        m.put("active", "on".equals(statusOf(a)));
        m.put("status", statusOf(a));
        m.put("createdAt", a.getCreatedAt());
        m.put("updatedAt", a.getUpdatedAt());
        m.put("keyCreatedAt", a.getKeyCreatedAt());
        return m;
    }

    /** "on", "disabled" (turned off by the school) or "no-url" (website URL not added yet). */
    static String statusOf(WebsiteApiAccess a) {
        if (Boolean.TRUE.equals(a.getDisabled())) return "disabled";
        if (a.getWebsiteUrl() == null || a.getWebsiteUrl().isBlank()) return "no-url";
        return "on";
    }

    /** view + the public key: only after the password was given (or just set). */
    static Map<String, Object> withKey(WebsiteApiAccess a) {
        Map<String, Object> m = view(a);
        m.put("publicKey", publicKeyOf(a));
        return m;
    }

    private static JsonNode read(String body) {
        try {
            JsonNode n = JSON.readTree(body == null || body.length() > 5000 ? "" : body);
            return n != null && n.isObject() ? n : null;
        } catch (IOException e) {
            return null;
        }
    }

    private static ResponseEntity<?> error(int status, String msg) {
        return ResponseEntity.status(status).body(Collections.singletonMap("error", msg));
    }

    /** Trims, drops control characters and limits the length. */
    static String clean(String s, int max) {
        String v = (s == null ? "" : s).replaceAll("\\p{Cc}", "").trim();
        if (v.length() > max) throw new IllegalArgumentException("Too long (max " + max + " characters).");
        return v;
    }

    static boolean validUrl(String s) {
        if (s.length() > 300 || s.chars().anyMatch(Character::isWhitespace)) return false;
        try {
            java.net.URI u = new java.net.URI(s);
            String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
            return (scheme.equals("https") || scheme.equals("http")) && u.getHost() != null && u.getHost().contains(".");
        } catch (Exception e) {
            return false;
        }
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<?> onBadInput(IllegalArgumentException e) {
        return bad(e.getMessage());
    }

    private static ResponseEntity<?> bad(String msg) {
        return ResponseEntity.badRequest().body(Collections.singletonMap("error", msg));
    }
}
