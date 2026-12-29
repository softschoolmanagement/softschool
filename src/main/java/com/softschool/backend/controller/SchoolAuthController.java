package com.softschool.backend.controller;

import com.softschool.backend.model.School;
import jakarta.servlet.http.HttpServletRequest;
import com.softschool.backend.model.Staff;
import com.softschool.backend.repository.StaffRepository;
import com.softschool.backend.service.TeacherPasswordService;
import com.softschool.backend.repository.SchoolRepository;
import com.softschool.backend.repository.SchoolSettingsRepository;
import com.softschool.backend.model.SchoolSettings;
import com.softschool.backend.security.PasswordHashUtil;
import com.softschool.backend.service.LoginAttemptService;
import com.softschool.backend.service.PlanEnforcementService;
import com.softschool.backend.service.PortalAccessService;
import com.softschool.backend.security.SchoolSessionService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.io.UnsupportedEncodingException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.Collections;
// import java.util.Locale;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Public-facing auth endpoints used by the school login page (index.html).
 *
 * Kept separate from SuperAdminController / "/api/admin/**" on purpose:
 * this is reachable by anyone with a School ID + security code, while
 * /api/admin/** is only ever called from the (unlinked, URL-hidden) super
 * admin portal.
 *
 * Flow:
 *  1. Super admin creates a school in the super admin portal -> the school
 *     gets a School ID + a permanent 7-character security code
 *     (School.schoolId / School.password).
 *  2. The school registers ONCE here with that School ID + security code,
 *     and picks its own username + password
 *     (School.username / School.loginPasswordHash).
 *  3. From then on, the school logs in from anywhere with username + password.
 */
@RestController
@RequestMapping("/api/school")
public class SchoolAuthController {

    @Autowired
    private SchoolRepository schoolRepository;

    @Autowired
    private SchoolSettingsRepository schoolSettingsRepository;

    @Autowired
    private SchoolSessionService schoolSessionService;

    @Autowired
    private LoginAttemptService loginAttemptService;

    @Autowired
    private StaffRepository staffRepository;

    @Autowired
    private PortalAccessService portalAccessService;

    @Autowired
    private TeacherPasswordService teacherPasswordService;

    @Autowired
    private PlanEnforcementService planEnforcementService;

    /** Builds the browser-safe school record, including whether WhatsApp is banned (school or plan level). */
    private SchoolPublicView viewOf(School school) {
        SchoolPublicView v = new SchoolPublicView(school);
        v.whatsappBanned = planEnforcementService.isWhatsAppBanned(school);
        v.offlineApp = Boolean.TRUE.equals(school.getOfflineApp());
        v.databaseSupported = Boolean.TRUE.equals(school.getDatabaseSupported());
        return v;
    }

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int REMEMBER_TOKEN_DAYS = 30;

    @PostMapping("/register")
    public ResponseEntity<?> register(@RequestBody RegisterRequest req) {
        String schoolId = trim(req.getSchoolId());
        String code = trim(req.getCode());
        String username = trim(req.getUsername());
        String password = req.getPassword();

        if (schoolId == null || schoolId.isEmpty()) {
            return badRequest("Please enter the School ID given to you.");
        }
        if (code == null || code.isEmpty()) {
            return badRequest("Please enter your 7-character security code.");
        }
        if (username == null || username.length() < 4) {
            return badRequest("Username must be at least 4 characters.");
        }
        if (username.contains(" ")) {
            return badRequest("Username cannot contain spaces.");
        }
        if (password == null || password.length() < 6) {
            return badRequest("Password must be at least 6 characters.");
        }

        Optional<School> found = schoolRepository.findBySchoolId(schoolId);
        if (!found.isPresent()) {
            return badRequest("School ID or security code is not valid.");
        }
        School school = found.get();

        if (!codeValid(school, code)) {
            return badRequest("School ID or security code is not valid, or the code was already used. Ask Soft School for a new one.");
        }
        if (school.getUsername() != null && !school.getUsername().isEmpty()) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(errorBody("This School ID is already registered. Please login instead."));
        }
        if (schoolRepository.existsByUsernameIgnoreCase(username)
                || staffRepository.existsByPortalUsernameIgnoreCase(username)) {   // staff portal sign-in names count too
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(errorBody("That username is already taken. Try another one."));
        }

        school.setUsername(username);
        school.setLoginPasswordHash(hashPassword(password));
        consumeCode(school);   // one-time code: used up now
        School saved = schoolRepository.save(school);

        return ResponseEntity.status(HttpStatus.CREATED).body(viewOf(saved));
    }

    /**
     * "Forgot password" flow for schools that already registered.
     * Re-proves ownership the same way /register does — School ID +
     * the permanent security code from the super admin — then, instead of
     * creating a NEW username, requires the school's EXISTING username to
     * be typed in (so a leaked/guessed schoolId+code pair alone can't be
     * used to take over an already-registered school's account) and
     * simply overwrites loginPasswordHash. Nothing else about the school
     * (username, remember-me token, etc.) changes.
     */
    @PostMapping("/reset-password")
    public ResponseEntity<?> resetPassword(@RequestBody ResetPasswordRequest req) {
        String schoolId = trim(req.getSchoolId());
        String code = trim(req.getCode());
        String username = trim(req.getUsername());
        String newPassword = req.getNewPassword();

        if (schoolId == null || schoolId.isEmpty()) {
            return badRequest("Please enter the School ID given to you.");
        }
        if (code == null || code.isEmpty()) {
            return badRequest("Please enter your 7-character security code.");
        }
        if (username == null || username.isEmpty()) {
            return badRequest("Please enter your username.");
        }
        if (newPassword == null || newPassword.length() < 6) {
            return badRequest("New password must be at least 6 characters.");
        }

        Optional<School> found = schoolRepository.findBySchoolId(schoolId);
        if (!found.isPresent()) {
            return badRequest("School ID or security code is not valid.");
        }
        School school = found.get();

        if (!codeValid(school, code)) {
            return badRequest("School ID or security code is not valid, or the code was already used. Ask Soft School for a new one.");
        }
        if (school.getUsername() == null || school.getUsername().isEmpty()) {
            return badRequest("This School ID has not registered a username yet. Please register first.");
        }
        if (!school.getUsername().equalsIgnoreCase(username)) {
            return badRequest("That username does not match this School ID.");
        }

        school.setLoginPasswordHash(hashPassword(newPassword));
        // A password reset invalidates any outstanding "Remember Me" token
        // for this school, on every browser, so a lost/leaked token can't
        // keep working after the password has been changed.
        school.setRememberTokenHash(null);
        school.setRememberTokenExpiry(null);
        consumeCode(school);   // one-time code: used up now
        schoolRepository.save(school);

        return ResponseEntity.ok(Collections.singletonMap("message", "Password reset successful. Please login with your new password."));
    }

    @PostMapping("/login")
    public ResponseEntity<?> login(@RequestBody LoginRequest req) {
        String username = trim(req.getUsername());
        String password = req.getPassword();

        if (username == null || username.isEmpty() || password == null || password.isEmpty()) {
            return badRequest("Please enter your username and password.");
        }

        // Checked BEFORE touching credentials at all: while locked out, not
        // even the correct password gets through, and we don't want a
        // successful guess to reset a lockout that's still in effect.
        LoginAttemptService.LockStatus lockStatus = loginAttemptService.checkLocked(username);
        if (lockStatus.locked) {
            return tooManyAttempts(lockStatus.retryAfterSeconds);
        }

        Optional<School> found = schoolRepository.findByUsernameIgnoreCase(username);
        if (!found.isPresent() || found.get().getLoginPasswordHash() == null
                || !verifyPassword(password, found.get().getLoginPasswordHash())) {
            return handleFailedLogin(username);
        }

        School school = found.get();
        if ("blocked".equalsIgnoreCase(school.getStatus())) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(errorBody("blocked"));
        }
        if (school.getExpiryDate() != null && school.getExpiryDate().isBefore(LocalDate.now())) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(errorBody("expired"));
        }

        // Correct credentials, account in good standing - clear any failure history.
        loginAttemptService.recordSuccess(username);

        // Transparently upgrade an old single-round SHA-256 hash to PBKDF2 now
        // that we hold the verified plaintext. (Saved by the save() below.)
        if (PasswordHashUtil.needsRehash(school.getLoginPasswordHash())) {
            school.setLoginPasswordHash(PasswordHashUtil.hash(password));
        }

        recordSignIn(school);

        String rememberToken = null;
        if (req.isRemember()) {
            rememberToken = issueRememberToken(school);
        }
        School saved = schoolRepository.save(school);

        SchoolPublicView view = viewOf(saved);
        view.rememberToken = rememberToken; // null unless "Remember Me" was checked
        view.sessionToken = schoolSessionService.issueToken(saved.getSchoolId(), saved.getUsername());
        return ResponseEntity.ok(view);
    }

    /**
     * TEACHER PORTAL login (teacher-portal.html via index.html).
     * Body: { staffId, password }. Returns { token, schoolId, staff }.
     * The token is a normal school-scoped session whose username is
     * "teacher:<staffId>", which SchoolAuthFilter/TeacherAccessGuard restrict to
     * student list + attendance for the teacher's own incharge class.
     * Unknown ID and wrong password give the same 401, and failures share the
     * same 5-attempt lockout as school logins.
     */
    @PostMapping("/teacher-login")
    public ResponseEntity<?> teacherLogin(@RequestBody Map<String, String> req) {
        String staffId = trim(req == null ? null : req.get("staffId"));
        String password = req == null ? null : req.get("password");
        if (staffId == null || staffId.isEmpty() || password == null || password.isEmpty()) {
            return badRequest("Please enter your Teacher ID and password.");
        }

        String lockKey = "teacher:" + staffId.toLowerCase();
        LoginAttemptService.LockStatus lockStatus = loginAttemptService.checkLocked(lockKey);
        if (lockStatus.locked) {
            return tooManyAttempts(lockStatus.retryAfterSeconds);
        }

        for (Staff staff : staffRepository.findByStaffIdIgnoreCase(staffId)) {
            // Default password (set by the admin in Settings) until the teacher changes her own.
            if (!"Teaching".equalsIgnoreCase(staff.getType())
                    || !teacherPasswordService.verify(staff, password)) {
                continue;
            }
            School school = schoolRepository.findBySchoolId(staff.getSchoolId()).orElse(null);
            if (school == null) continue;
            if ("blocked".equalsIgnoreCase(school.getStatus())) {
                return ResponseEntity.status(HttpStatus.FORBIDDEN).body(errorBody("This school account is blocked."));
            }
            if (school.getExpiryDate() != null && school.getExpiryDate().isBefore(LocalDate.now())) {
                return ResponseEntity.status(HttpStatus.FORBIDDEN).body(errorBody("This school's subscription has expired."));
            }

            loginAttemptService.recordSuccess(lockKey);
            boolean passwordChanged = teacherPasswordService.hasChanged(staff);
            staff.setAgreementData(null); // large and not needed by the portal
            Map<String, Object> out = new HashMap<>();
            out.put("token", schoolSessionService.issueToken(staff.getSchoolId(), "teacher:" + staff.getStaffId()));
            out.put("schoolId", staff.getSchoolId());
            out.put("staff", staff);
            out.put("passwordChanged", passwordChanged);
            // School identity for the portal header and the back of the teacher ID card.
            SchoolSettings ss = schoolSettingsRepository.findBySchoolId(staff.getSchoolId()).orElse(null);
            Map<String, Object> sc = new HashMap<>();
            String settingsName = ss == null ? null : ss.getSchoolName();
            sc.put("name", settingsName != null && !settingsName.isBlank() ? settingsName : school.getName());
            sc.put("logo", com.softschool.backend.service.SchoolLogos.inline(school.getLogo()));
            sc.put("prefix", school.getPrefix());
            sc.put("address", ss == null ? null : ss.getSchoolAddress());
            sc.put("phone", ss == null ? null : ss.getSchoolPhone());
            // hybrid school: the teacher portal keeps a copy on the phone and uploads later when the internet is back
            sc.put("hybrid", Boolean.TRUE.equals(school.getOfflineApp()) && Boolean.TRUE.equals(school.getDatabaseSupported()));
            out.put("school", sc);
            return ResponseEntity.ok(out);
        }
        return handleFailedLogin(lockKey);
    }

    /**
     * STAFF PORTAL login (index.html > Portal tab).
     * Body: { username, password } - the username and password the admin set in
     * Staff Management > Portal Access. Returns the same school view as /login (so every
     * admin page works unchanged) plus "portal": { staffId, staffName, roleName, access,
     * whoHas, schoolName }. The session is limited by PortalAccessGuard.
     * Unknown username and wrong password give the same 401, with the same 5-attempt lockout.
     */
    @PostMapping("/portal-login")
    public ResponseEntity<?> portalLogin(@RequestBody Map<String, String> req) {
        String username = trim(req == null ? null : req.get("username"));
        String password = req == null ? null : req.get("password");
        if (username == null || username.isEmpty() || password == null || password.isEmpty()) {
            return badRequest("Please enter your username and password.");
        }
        String lockKey = "portal:" + username.toLowerCase();
        LoginAttemptService.LockStatus lockStatus = loginAttemptService.checkLocked(lockKey);
        if (lockStatus.locked) {
            return tooManyAttempts(lockStatus.retryAfterSeconds);
        }

        Staff staff = staffRepository.findByPortalUsernameIgnoreCase(username).orElse(null);
        if (staff == null || staff.getPortalPasswordHash() == null
                || !PasswordHashUtil.verify(password, staff.getPortalPasswordHash())) {
            return handleFailedLogin(lockKey);
        }
        School school = schoolRepository.findBySchoolId(staff.getSchoolId()).orElse(null);
        if (school == null) {
            return handleFailedLogin(lockKey);
        }
        if ("blocked".equalsIgnoreCase(school.getStatus())) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(errorBody("blocked"));
        }
        if (school.getExpiryDate() != null && school.getExpiryDate().isBefore(LocalDate.now())) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(errorBody("expired"));
        }
        PortalAccessService.PortalUser user = portalAccessService.resolve(staff);
        if (user == null) {
            // Correct password, but the account is archived or its portal was removed.
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(errorBody("portal_inactive"));
        }
        loginAttemptService.recordSuccess(lockKey);
        if (PasswordHashUtil.needsRehash(staff.getPortalPasswordHash())) {
            staff.setPortalPasswordHash(PasswordHashUtil.hash(password));
            staffRepository.save(staff);
        }

        SchoolPublicView view = viewOf(school);
        view.sessionToken = schoolSessionService.issueToken(school.getSchoolId(), PortalAccessService.sessionUsername(staff));
        view.portal = user.toMap();
        return ResponseEntity.ok(view);
    }

    /**
     * GET /api/school/portal-me (Authorization: Bearer <portal session>) - the portal
     * user's current role and access. Every admin page asks on load (portal-guard.js),
     * so a change the admin makes applies on the next page the person opens.
     * 401 = the session no longer counts (portal removed, archived, username or password changed).
     */
    @GetMapping("/portal-me")
    public ResponseEntity<?> portalMe(@RequestHeader(value = "Authorization", required = false) String authorization) {
        String token = authorization != null && authorization.startsWith("Bearer ")
                ? authorization.substring("Bearer ".length()).trim() : null;
        SchoolSessionService.Principal p = schoolSessionService.verifyToken(token);
        if (p == null || !PortalAccessService.isPortalUsername(p.getUsername())) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(errorBody("not_a_portal_session"));
        }
        PortalAccessService.PortalUser user = portalAccessService.fromSession(p.getSchoolId(), p.getUsername());
        if (user == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(errorBody("portal_session_ended"));
        }
        School school = schoolRepository.findBySchoolId(p.getSchoolId()).orElse(null);
        if (school == null || "blocked".equalsIgnoreCase(school.getStatus())) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(errorBody("portal_session_ended"));
        }
        return ResponseEntity.ok(user.toMap());
    }

    /**
     * FEATURE — login attempt warnings + account lockout:
     *  - Attempts 1-2: plain invalid-credentials message.
     *  - Attempts 3-4: same, plus "you have made N attempts, M left".
     *  - Attempt 5: locks the account for LoginAttemptService.LOCKOUT_MINUTES
     *    and returns 429 instead of 401 so the frontend can tell the two
     *    cases apart.
     */
    private ResponseEntity<?> handleFailedLogin(String username) {
        LoginAttemptService.FailureResult result = loginAttemptService.recordFailure(username);
        if (result.justLocked) {
            return tooManyAttempts(result.retryAfterSeconds);
        }

        String message = "Invalid username or password.";
        if (result.attemptCount >= 3) {
            message += " You have made " + result.attemptCount + " login attempt"
                    + (result.attemptCount == 1 ? "" : "s") + ". "
                    + result.attemptsLeft + " attempt" + (result.attemptsLeft == 1 ? "" : "s")
                    + " left before your account is locked.";
        }

        Map<String, Object> body = new HashMap<>();
        body.put("error", message);
        body.put("attemptCount", result.attemptCount);
        body.put("attemptsLeft", result.attemptsLeft);
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(body);
    }

    private ResponseEntity<?> tooManyAttempts(long retryAfterSeconds) {
        long minutesLeft = Math.max(1, (retryAfterSeconds + 59) / 60);
        Map<String, Object> body = new HashMap<>();
        body.put("error", "You have reached the maximum login attempts (" + LoginAttemptService.MAX_ATTEMPTS
                + "). Try again after " + minutesLeft + " minute" + (minutesLeft == 1 ? "" : "s") + ".");
        body.put("locked", true);
        body.put("retryAfterSeconds", retryAfterSeconds);
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).body(body);
    }

    /**
     * Silent auto-login used by index.html on page load: trades a
     * previously-issued "Remember Me" token for a fresh session, without
     * the user typing a username/password again. The token is rotated
     * (a new one issued and returned) on every successful use.
     */
    @PostMapping("/login-token")
    public ResponseEntity<?> loginWithToken(@RequestBody TokenLoginRequest req) {
        String username = trim(req.getUsername());
        String token = req.getToken();

        if (username == null || username.isEmpty() || token == null || token.isEmpty()) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(errorBody("Invalid session."));
        }

        Optional<School> found = schoolRepository.findByUsernameIgnoreCase(username);
        if (!found.isPresent()) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(errorBody("Invalid session."));
        }

        School school = found.get();
        boolean tokenOk = school.getRememberTokenHash() != null
                && school.getRememberTokenExpiry() != null
                && school.getRememberTokenExpiry().isAfter(Instant.now())
                && verifyPassword(token, school.getRememberTokenHash());

        if (!tokenOk) {
            // Do NOT wipe the stored token here: two app screens can ask at the same moment, and a failed
            // attempt must not sign out a phone whose token is fine.
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(errorBody("Invalid session."));
        }
        if ("blocked".equalsIgnoreCase(school.getStatus())) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(errorBody("blocked"));
        }
        if (school.getExpiryDate() != null && school.getExpiryDate().isBefore(LocalDate.now())) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(errorBody("expired"));
        }

        // Keep the SAME token and just extend its life (30 days from every use). Changing it each time made the
        // phone sign out when two requests used the old one together, or the app closed before saving the new one.
        String newToken = token;
        // Auto sign-in runs on page loads, so it only counts after a 30-minute gap.
        if (school.getLastLoginAt() == null
                || school.getLastLoginAt().isBefore(Instant.now().minus(30, ChronoUnit.MINUTES))) {
            recordSignIn(school);
        }
        school.setRememberTokenExpiry(Instant.now().plus(REMEMBER_TOKEN_DAYS, ChronoUnit.DAYS));
        School saved = schoolRepository.save(school);

        SchoolPublicView view = viewOf(saved);
        view.rememberToken = newToken;
        view.sessionToken = schoolSessionService.issueToken(saved.getSchoolId(), saved.getUsername());
        return ResponseEntity.ok(view);
    }

    /** Called when the school explicitly logs out, so the "Remember Me" token stops working on this (and every) browser. */
    @PostMapping("/logout")
    public ResponseEntity<?> logout(@RequestBody LogoutRequest req) {
        String username = trim(req.getUsername());
        if (username != null && !username.isEmpty()) {
            schoolRepository.findByUsernameIgnoreCase(username).ifPresent(school -> {
                school.setRememberTokenHash(null);
                school.setRememberTokenExpiry(null);
                schoolRepository.save(school);
            });
        }
        return ResponseEntity.ok().build();
    }

    @GetMapping("/status")
    public ResponseEntity<?> status(@RequestParam String username, HttpServletRequest request) {
        // Needs a valid login and only ever answers about the caller's OWN school.
        // It used to be public, which let anyone look up any school's internal schoolId.
        String authorization = request.getHeader("Authorization");
        String token = authorization != null && authorization.startsWith("Bearer ")
                ? authorization.substring("Bearer ".length()).trim() : null;
        SchoolSessionService.Principal principal = schoolSessionService.verifyToken(token);
        if (principal == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(errorBody("Missing or expired school session. Please log in again."));
        }
        String uname = trim(username);
        if (uname == null || uname.isEmpty()) {
            return badRequest("Username is required.");
        }
        Optional<School> found = schoolRepository.findBySchoolId(principal.getSchoolId());
        if (!found.isPresent() || !uname.equalsIgnoreCase(found.get().getUsername())) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(errorBody("not_found"));
        }
        return ResponseEntity.ok(viewOf(found.get()));
    }

    // ── helpers ──────────────────────────────────────────────

    private String trim(String s) {
        return s == null ? null : s.trim();
    }

    private ResponseEntity<?> badRequest(String message) {
        return ResponseEntity.badRequest().body(errorBody(message));
    }

    private Map<String, String> errorBody(String message) {
        return Collections.singletonMap("error", message);
    }

    /** The security code is ONE-TIME with no time limit: it works until it is used or replaced. */
    private boolean codeValid(School school, String supplied) {
        if (school == null || supplied == null) return false;
        if (school.getPassword() == null || school.getSecurityCodeExpiry() == null) return false;
        return PasswordHashUtil.verify(supplied.toLowerCase(java.util.Locale.ROOT), school.getPassword());
    }

    private void recordSignIn(School school) {
        school.setLoginCount(school.getLoginCount() == null ? 1 : school.getLoginCount() + 1);
        school.setLastLoginAt(Instant.now());
    }

    /** Burns the code so it can never be used a second time. */
    private void consumeCode(School school) {
        school.setPassword(null);
        school.setSecurityCodeExpiry(null);
    }

    private String hashPassword(String password) {
        return PasswordHashUtil.hash(password);
    }

    private boolean verifyPassword(String password, String stored) {
        return PasswordHashUtil.verify(password, stored);
    }

    /**
     * Mints a new random "Remember Me" token for a school, stores its
     * salted hash + a {@value #REMEMBER_TOKEN_DAYS}-day expiry on the
     * entity (caller is responsible for saving it), and returns the PLAIN
     * token so it can be sent to the browser this one time only.
     */
    private String issueRememberToken(School school) {
        byte[] tokenBytes = new byte[32];
        RANDOM.nextBytes(tokenBytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(tokenBytes);
        // 256-bit random token: a fast salted SHA-256 is enough (PBKDF2 here cost an extra ~0.5s per login
        // and per auto-login). Tokens already stored with PBKDF2 still verify and get replaced on first use.
        school.setRememberTokenHash(PasswordHashUtil.hashToken(token));
        school.setRememberTokenExpiry(Instant.now().plus(REMEMBER_TOKEN_DAYS, ChronoUnit.DAYS));
        return token;
    }

    // ── request/response classes ────────────────────────────

    public static class RegisterRequest {
        private String schoolId;
        private String code;
        private String username;
        private String password;
        public String getSchoolId() { return schoolId; }
        public void setSchoolId(String schoolId) { this.schoolId = schoolId; }
        public String getCode() { return code; }
        public void setCode(String code) { this.code = code; }
        public String getUsername() { return username; }
        public void setUsername(String username) { this.username = username; }
        public String getPassword() { return password; }
        public void setPassword(String password) { this.password = password; }
    }

    public static class ResetPasswordRequest {
        private String schoolId;
        private String code;
        private String username;
        private String newPassword;
        public String getSchoolId() { return schoolId; }
        public void setSchoolId(String schoolId) { this.schoolId = schoolId; }
        public String getCode() { return code; }
        public void setCode(String code) { this.code = code; }
        public String getUsername() { return username; }
        public void setUsername(String username) { this.username = username; }
        public String getNewPassword() { return newPassword; }
        public void setNewPassword(String newPassword) { this.newPassword = newPassword; }
    }

    public static class LoginRequest {
        private String username;
        private String password;
        private boolean remember;
        public String getUsername() { return username; }
        public void setUsername(String username) { this.username = username; }
        public String getPassword() { return password; }
        public void setPassword(String password) { this.password = password; }
        public boolean isRemember() { return remember; }
        public void setRemember(boolean remember) { this.remember = remember; }
    }

    public static class TokenLoginRequest {
        private String username;
        private String token;
        public String getUsername() { return username; }
        public void setUsername(String username) { this.username = username; }
        public String getToken() { return token; }
        public void setToken(String token) { this.token = token; }
    }

    public static class LogoutRequest {
        private String username;
        public String getUsername() { return username; }
        public void setUsername(String username) { this.username = username; }
    }

    /** Never expose the security code or the login password hash to the browser. */
    public static class SchoolPublicView {
        public Long id;
        public String schoolId;
        public String name;
        public String username;
        public String prefix;
        public String logo;
        public String planId;
        public Integer studentLimit;
        public Integer staffLimit;
        public Integer archiveStudentLimit;
        public String locks;
        /** Effective WhatsApp ban: this school's own flag OR its plan's. The UI hides the feature when true. */
        public boolean whatsappBanned;
        /** true = this school runs in OFFLINE mode on the phone (set by the super admin). */
        public boolean offlineApp;
        /** Offline schools only: true = records are also synced to the online database when internet returns. */
        public boolean databaseSupported;
        public String status;
        public String registeredAt;
        public String expiryDate;

        /**
         * Only ever non-null in the single response right after a new
         * "Remember Me" token is issued (login or login-token). Never
         * read back from storage — the plain token isn't stored anywhere.
         */
        public String rememberToken;
        public String sessionToken;
        /** Staff portal sign-in only (/portal-login): who signed in, their role and access. null for the school admin. */
        public Map<String, Object> portal;

        public SchoolPublicView(School s) {
            this.id = s.getId();
            this.schoolId = s.getSchoolId();
            this.name = s.getName();
            this.username = s.getUsername();
            this.prefix = s.getPrefix();
            this.logo = com.softschool.backend.service.SchoolLogos.inline(s.getLogo());
            this.planId = s.getPlanId();
            this.studentLimit = s.getStudentLimit();
            this.staffLimit = s.getStaffLimit();
            // this.archiveStudentLimit = s.getArchiveStudentLimit();
            this.locks = s.getLocks();
            this.status = s.getStatus();
            this.registeredAt = s.getRegisteredAt() != null ? s.getRegisteredAt().toString() : null;
            this.expiryDate = s.getExpiryDate() != null ? s.getExpiryDate().toString() : null;
        }
    }
}