package com.softschool.backend.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.softschool.backend.dto.StaffSummaryDTO;
import com.softschool.backend.model.Attendance;
import com.softschool.backend.model.DropoutStaffRecord;
import com.softschool.backend.model.Finance;
import com.softschool.backend.model.SchoolSettings;
import com.softschool.backend.model.Staff;
import com.softschool.backend.repository.AttendanceRepository;
import com.softschool.backend.repository.DropoutStaffRecordRepository;
import com.softschool.backend.repository.FinanceRepository;
import com.softschool.backend.repository.SchoolSettingsRepository;
import com.softschool.backend.repository.StaffRepository;
import com.softschool.backend.service.DataCacheService;
import com.softschool.backend.service.DataCacheService.Dep;
import com.softschool.backend.service.PlanEnforcementService;
import com.softschool.backend.service.StudentCacheService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Every endpoint here is scoped by schoolId (School.schoolId, e.g. "SS_77_1")
 * so each school only ever sees and modifies its own staff — see
 * Staff.schoolId / the (schoolId, staffId) unique constraint on the entity.
 * The frontend (manage-staff.js) always sends the logged-in school's ID,
 * taken from the real session set up at login.
 */
@RestController
@RequestMapping("/api/staff")
public class StaffController {

    @Autowired
    private StaffRepository staffRepository;

    @Autowired
    private PlanEnforcementService planEnforcementService;

    @Autowired
    private com.softschool.backend.service.TeacherPasswordService teacherPasswordService;

    @Autowired
    private FinanceRepository financeRepository;

    @Autowired
    private DropoutStaffRecordRepository dropoutStaffRecordRepository;

    @Autowired
    private AttendanceRepository attendanceRepository;

    @Autowired
    private SchoolSettingsRepository schoolSettingsRepository;

    @Autowired
    private DataCacheService dataCache;

    @Autowired
    private StudentCacheService studentCache;

    @Autowired
    private com.softschool.backend.repository.SchoolRepository schoolRepository;

    private final ObjectMapper objectMapper = new ObjectMapper();

    // ── Portal accounts (Staff Management > Portal Access) ──
    // Same limits as manage-staff.js. Usernames: 4-30 letters, digits, dot, dash, underscore.
    private static final java.util.regex.Pattern PORTAL_USERNAME = java.util.regex.Pattern.compile("^[A-Za-z0-9._-]{4,30}$");
    private static final java.util.regex.Pattern PORTAL_KEY = java.util.regex.Pattern.compile("^[a-z][A-Za-z0-9]{0,39}$");
    private static final int PORTAL_PASSWORD_MIN = 8;
    private static final int PORTAL_PASSWORD_MAX = 128;

    @PostMapping
    public ResponseEntity<?> save(@RequestBody Staff staff) {
        if (isBlank(staff.getSchoolId())) {
            return badRequest("schoolId is required.");
        }
        if (isBlank(staff.getStaffId())) {
            return badRequest("staffId is required.");
        }

        // A teacher's subject must always come with the class it is taught in.
        String assignmentError = com.softschool.backend.service.SubjectAssignments.validate(staff.getSubjectAssignments());
        if (assignmentError != null) {
            return badRequest(assignmentError);
        }

        // Handle Update logic: if staffId exists FOR THIS SCHOOL, reuse the
        // internal primary key so this is an update, not a duplicate insert —
        // scoped by schoolId too, so School A can never overwrite School B's
        // staff member just because they happen to share a staffId (e.g. same
        // prefix producing "PSC_S_1" for both).
        // Reactivating an archived staff member puts them back on the active
        // roster, so it must respect staffLimit exactly like a new hire does.
        boolean[] reactivating = { false };
        boolean isNew = staffRepository.findByStaffIdAndSchoolId(staff.getStaffId(), staff.getSchoolId())
                .map(existing -> {
                    staff.setId(existing.getId());
                    staff.setPasswordHash(existing.getPasswordHash()); // not part of the JSON; keep it
                    // The portal account is only changed through /{staffId}/portal-account,
                    // so an ordinary save (or a stale copy from the offline app) keeps it.
                    staff.setPortalId(existing.getPortalId());
                    staff.setPortalAccess(existing.getPortalAccess());
                    staff.setPortalUsername(existing.getPortalUsername());
                    staff.setPortalPasswordHash(existing.getPortalPasswordHash());
                    reactivating[0] = Boolean.TRUE.equals(existing.getArchived())
                            && !Boolean.TRUE.equals(staff.getArchived());
                    return false;
                })
                .orElse(true);

        if (isNew) {
            // A new staff row never brings a portal account with it: see /{staffId}/portal-account.
            staff.setPortalId(null);
            staff.setPortalAccess(null);
            staff.setPortalUsername(null);
            staff.setPortalPasswordHash(null);
        }

        // New hires count against staffLimit + the "staff" feature lock;
        // edits to an existing staff row don't change headcount, so they
        // only need the feature-lock check (Security Audit #2).
        if (isNew || reactivating[0]) {
            planEnforcementService.requireCapacityForNewStaff(staff.getSchoolId());
        } else {
            planEnforcementService.requireFeature(staff.getSchoolId(), PlanEnforcementService.FEATURE_STAFF);
        }

        Staff saved = staffRepository.save(staff);
        return ResponseEntity.ok(saved);
    }

    /**
     * Teacher changes her OWN portal password — allowed exactly once.
     * Body: { staffId, currentPassword, newPassword }. The teacher session
     * token may only call this for its own staffId (see TeacherAccessGuard).
     */
    @PostMapping("/change-password")
    public ResponseEntity<?> changeOwnPassword(@RequestParam String schoolId,
                                               @RequestBody Map<String, String> body) {
        String staffId = body == null ? null : body.get("staffId");
        String current = body == null ? null : body.get("currentPassword");
        String next = body == null ? null : body.get("newPassword");
        if (isBlank(staffId) || isBlank(current) || isBlank(next)) {
            return badRequest("Current and new password are required.");
        }
        if (next.length() < 6) {
            return badRequest("New password must be at least 6 characters.");
        }
        Staff staff = staffRepository.findByStaffIdAndSchoolId(staffId, schoolId).orElse(null);
        if (staff == null || !"Teaching".equalsIgnoreCase(staff.getType())) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Collections.singletonMap("error", "Teacher not found."));
        }
        if (teacherPasswordService.hasChanged(staff)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Collections.singletonMap("error",
                    "You have already changed your password once. Ask your admin to reset it."));
        }
        // 400 (not 401) on purpose: the portal treats 401 as "session expired".
        if (!teacherPasswordService.verify(staff, current)) {
            return badRequest("Current password is incorrect.");
        }
        if (next.equals(current)) {
            return badRequest("New password must be different from the current one.");
        }
        staff.setPasswordHash(com.softschool.backend.security.PasswordHashUtil.hash(next));
        staffRepository.save(staff);
        return ResponseEntity.ok(Collections.singletonMap("message", "Password changed."));
    }

    /**
     * Admin (Settings page) puts a teacher back on the school's default
     * password, which also gives her one more password change.
     * Teacher session tokens cannot reach this route (TeacherAccessGuard).
     */
    @PostMapping("/{staffId}/reset-password")
    public ResponseEntity<?> resetTeacherPassword(@PathVariable String staffId,
                                                  @RequestParam String schoolId) {
        return staffRepository.findByStaffIdAndSchoolId(staffId, schoolId)
                .<ResponseEntity<?>>map(staff -> {
                    staff.setPasswordHash(null);
                    staffRepository.save(staff);
                    return ResponseEntity.ok(Collections.singletonMap("message",
                            "Password reset. The teacher can now sign in with the default password."));
                })
                .orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND)
                        .body(Collections.singletonMap("error", "Teacher ID not found.")));
    }

    // ═══════════════════════════════════════════════════════════════════
    //  PORTAL ACCOUNTS  (Staff Management > Add / Edit > Portal Access)
    //
    //   GET    /api/staff/portal-username-available?schoolId=&username=[&staffId=]
    //            -> { "available": true }  or  { "available": false, "reason": "taken" | "invalid" }
    //   PUT    /api/staff/{staffId}/portal-account?schoolId=
    //            body { "portalId": "prt_..", "access": "{\"add\":{..},\"remove\":{..}}",
    //                   "username": "ali.accounts", "password": "..." (optional when one is already set) }
    //   DELETE /api/staff/{staffId}/portal-account?schoolId=   -> takes the portal away
    //
    // A username is "taken" when ANY school already uses it, either as a staff portal
    // username or as a school's own login username - so one sign-in name always means
    // exactly one account. Teacher sessions cannot reach these routes (TeacherAccessGuard).
    // Passwords are only ever compared with their own account's hash; there is no
    // "password already used" check, because answering it would reveal another
    // account's password.
    // ═══════════════════════════════════════════════════════════════════

    /** Is this sign-in name free? Used while the admin types, before saving. */
    @GetMapping("/portal-username-available")
    public ResponseEntity<?> portalUsernameAvailable(@RequestParam String schoolId,
                                                     @RequestParam String username,
                                                     @RequestParam(required = false) String staffId) {
        String name = username == null ? "" : username.trim();
        Map<String, Object> out = new HashMap<>();
        if (!PORTAL_USERNAME.matcher(name).matches()) {
            out.put("available", false);
            out.put("reason", "invalid");
            return ResponseEntity.ok(out);
        }
        boolean taken = portalUsernameTaken(name, schoolId, staffId);
        out.put("available", !taken);
        if (taken) out.put("reason", "taken");
        return ResponseEntity.ok(out);
    }

    private boolean portalUsernameTaken(String username, String schoolId, String staffId) {
        if (schoolRepository.existsByUsernameIgnoreCase(username)) return true;
        Staff owner = staffRepository.findByPortalUsernameIgnoreCase(username).orElse(null);
        if (owner == null) return false;
        // The name belongs to the very staff member being edited: not "taken".
        boolean self = schoolId != null && schoolId.equals(owner.getSchoolId())
                && staffId != null && staffId.equalsIgnoreCase(owner.getStaffId());
        return !self;
    }

    /** Gives a staff member a portal (or changes it): portal, own changes, username, password. */
    @PutMapping("/{staffId}/portal-account")
    @Transactional
    public ResponseEntity<?> savePortalAccount(@PathVariable String staffId,
                                               @RequestParam String schoolId,
                                               @RequestBody Map<String, Object> body) {
        if (isBlank(schoolId)) return badRequest("schoolId query parameter is required.");
        planEnforcementService.requireFeature(schoolId, PlanEnforcementService.FEATURE_STAFF);
        Staff staff = staffRepository.findByStaffIdAndSchoolId(staffId, schoolId).orElse(null);
        if (staff == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(errorBody("staff_not_found"));
        }

        String portalId = str(body, "portalId");
        if (isBlank(portalId) || !schoolHasPortal(schoolId, portalId.trim())) {
            return badRequest("portal_not_found");
        }

        String access;
        try {
            access = cleanPortalAccess(body == null ? null : body.get("access"));
        } catch (IllegalArgumentException e) {
            return badRequest("bad_access");
        }

        String username = str(body, "username");
        username = username == null ? "" : username.trim();
        if (!PORTAL_USERNAME.matcher(username).matches()) {
            return badRequest("bad_username");
        }
        if (portalUsernameTaken(username, schoolId, staffId)) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(errorBody("username_taken"));
        }

        String password = str(body, "password");
        boolean hasPassword = staff.getPortalPasswordHash() != null && !staff.getPortalPasswordHash().isEmpty();
        if (password != null && !password.isEmpty()) {
            if (password.length() < PORTAL_PASSWORD_MIN || password.length() > PORTAL_PASSWORD_MAX) {
                return badRequest("bad_password");
            }
            staff.setPortalPasswordHash(com.softschool.backend.security.PasswordHashUtil.hash(password));
        } else if (!hasPassword) {
            return badRequest("password_required");
        }

        staff.setPortalId(portalId.trim());
        staff.setPortalAccess(access);
        staff.setPortalUsername(username);
        try {
            staffRepository.saveAndFlush(staff);
        } catch (org.springframework.dao.DataIntegrityViolationException e) {
            // Another admin took the same name a moment ago (unique index on portalUsername).
            return ResponseEntity.status(HttpStatus.CONFLICT).body(errorBody("username_taken"));
        }
        return ResponseEntity.ok(portalAccountView(staff));
    }

    /** Takes the portal away from this staff member (username and password are cleared too). */
    @DeleteMapping("/{staffId}/portal-account")
    @Transactional
    public ResponseEntity<?> deletePortalAccount(@PathVariable String staffId, @RequestParam String schoolId) {
        if (isBlank(schoolId)) return badRequest("schoolId query parameter is required.");
        planEnforcementService.requireFeature(schoolId, PlanEnforcementService.FEATURE_STAFF);
        Staff staff = staffRepository.findByStaffIdAndSchoolId(staffId, schoolId).orElse(null);
        if (staff == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(errorBody("staff_not_found"));
        }
        staff.setPortalId(null);
        staff.setPortalAccess(null);
        staff.setPortalUsername(null);
        staff.setPortalPasswordHash(null);
        staffRepository.save(staff);
        return ResponseEntity.ok(portalAccountView(staff));
    }

    private Map<String, Object> portalAccountView(Staff s) {
        Map<String, Object> out = new HashMap<>();
        out.put("staffId", s.getStaffId());
        out.put("portalId", s.getPortalId());
        out.put("portalAccess", s.getPortalAccess());
        out.put("portalUsername", s.getPortalUsername());
        out.put("portalHasPassword", s.isPortalHasPassword());
        return out;
    }

    private static String str(Map<String, Object> body, String key) {
        Object v = body == null ? null : body.get(key);
        return v == null ? null : String.valueOf(v);
    }

    /** Is there a portal with this id in the school's Settings > Portals? */
    private boolean schoolHasPortal(String schoolId, String portalId) {
        String raw = schoolSettingsRepository.findBySchoolId(schoolId)
                .map(SchoolSettings::getPortalConfig).orElse(null);
        if (raw == null || raw.isBlank()) return false;
        try {
            for (JsonNode p : objectMapper.readTree(raw).path("portals")) {
                if (portalId.equals(p.path("id").asText())) return true;
            }
        } catch (Exception e) {
            return false;
        }
        return false;
    }

    /** { "add": {page:[features]}, "remove": {page:[features]} } -> compact JSON, or throws. */
    private String cleanPortalAccess(Object raw) {
        if (raw == null) return "{\"add\":{},\"remove\":{}}";
        JsonNode root;
        try {
            root = raw instanceof String ? objectMapper.readTree((String) raw) : objectMapper.valueToTree(raw);
        } catch (Exception e) {
            throw new IllegalArgumentException("access json");
        }
        if (root == null || !root.isObject()) throw new IllegalArgumentException("access shape");
        com.fasterxml.jackson.databind.node.ObjectNode out = objectMapper.createObjectNode();
        for (String part : new String[] { "add", "remove" }) {
            com.fasterxml.jackson.databind.node.ObjectNode outPart = out.putObject(part);
            JsonNode pages = root.get(part);
            if (pages == null || pages.isNull()) continue;
            if (!pages.isObject() || pages.size() > 30) throw new IllegalArgumentException("access pages");
            java.util.Iterator<Map.Entry<String, JsonNode>> it = pages.fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> e = it.next();
                if (!PORTAL_KEY.matcher(e.getKey()).matches() || !e.getValue().isArray() || e.getValue().size() > 40) {
                    throw new IllegalArgumentException("access page");
                }
                java.util.LinkedHashSet<String> features = new java.util.LinkedHashSet<>();
                for (JsonNode f : e.getValue()) {
                    if (!f.isTextual() || !PORTAL_KEY.matcher(f.asText()).matches()) throw new IllegalArgumentException("access feature");
                    features.add(f.asText());
                }
                if (features.isEmpty()) continue;
                com.fasterxml.jackson.databind.node.ArrayNode arr = outPart.putArray(e.getKey());
                features.forEach(arr::add);
            }
        }
        try {
            return objectMapper.writeValueAsString(out);
        } catch (Exception e) {
            throw new IllegalArgumentException("access write");
        }
    }

    @GetMapping
    public ResponseEntity<?> getAll(@RequestParam(required = false) String schoolId) {
        if (isBlank(schoolId)) {
            return badRequest("schoolId query parameter is required.");
        }
        List<Staff> staffList = staffRepository.findBySchoolId(schoolId);
        applyAbsenceFines(staffList, schoolId);
        return ResponseEntity.ok(staffList);
    }

    /**
     * PERFORMANCE FIX — both the main dashboard's Staff attendance card
     * (same main.js code path as StudentController#getStudentsSummary
     * above) AND the Attendance page's staff roster cards (attendance.js's
     * loadRealStaff()) used to call plain GET /api/staff, which drags
     * every staff member's base64 photo/agreementData/classAssignments/
     * inchargeAssignments LONGTEXT blob along with it, even though neither
     * caller ever reads those fields — main.js only needs staffId + salary
     * (to derive headcount + absence fines), and attendance.js only needs
     * staffId/type/name/role/subjects/job (to render the Teaching /
     * Non-Teaching roster cards).
     *
     * This lightweight endpoint (see StaffSummaryDTO / the JPQL projection
     * in StaffRepository) selects only those columns at the SQL level.
     * The derived `fines` / `absentDaysThisMonth` figures are then filled
     * in the same way as the full-entity endpoint above, just onto the
     * lighter DTO — see applyAbsenceFinesToSummary. Full staff records
     * (with photos) are still served as before by GET /api/staff, for
     * Manage Staff.
     */
    @GetMapping("/summary")
    public ResponseEntity<?> getSummary(
            @RequestParam(required = false) String schoolId,
            @RequestHeader(value = "Accept-Encoding", required = false) String acceptEncoding) {
        if (isBlank(schoolId)) {
            return badRequest("schoolId query parameter is required.");
        }
        // PERFORMANCE FIX - the dashboard (and the setup check) call this on every load, and each call used to
        // read a whole month of attendance rows to work out absence fines. The result only changes when staff,
        // attendance or the Leave Penalty setting change (all three bump the cache version), and the month is
        // part of the key so fines roll over on the 1st. Same cache + gzip path as the other heavy reads.
        final String monthKey = java.time.YearMonth.now().toString();
        return studentCache.toResponse(
                dataCache.getJson(schoolId, "staff-summary|" + monthKey, () -> {
                    List<StaffSummaryDTO> summaryList = staffRepository.findSummaryBySchoolId(schoolId);
                    applyAbsenceFinesToSummary(summaryList, schoolId);
                    return summaryList;
                }, Dep.STAFF, Dep.ATTENDANCE, Dep.SETTINGS),
                acceptEncoding);
    }

    /**
     * BUGFIX — "staff absent fine set from Settings never updates in
     * Salaries or the Dashboard": nothing ever actually computed it. The
     * Leave Penalty pay variable (Settings > Global Pay Variables ->
     * SchoolSettings.payPenaltyType/payPenaltyValue, saved by
     * SchoolSettingsController#saveAll) was always persisted correctly, and
     * `Staff.fines` was always the field manage-finance.js's salary
     * pages/panel and main.js's dashboard read (as `t.fines` /
     * `member.fines`) — but the two were never wired together. The
     * frontend's old client-side calculator (settings.js#computeAbsenceFine)
     * was intentionally disabled the moment attendance moved server-side
     * (see attendance.js#applyAbsenceFines: "Absence fines application
     * handled by backend."), yet no backend replacement was ever written,
     * so `fines` just silently stayed 0 forever, no matter what Leave
     * Penalty was configured or how many days someone was actually marked
     * absent.
     *
     * This fills `fines` (and the new `absentDaysThisMonth`, so the UI can
     * show its work) in live, on every staff fetch, straight from real
     * Attendance rows for the CURRENT calendar month and the school's Leave
     * Penalty setting — "% per day" of that staff member's salary, or a
     * flat Rs/day. Deliberately never persisted back to the DB: it's a
     * derived, always-fresh "right now" figure, the same way
     * main.js/_dashboardStaffFineTotals and manage-finance.js's
     * getEffectiveSalaryDuePreview() already treat absence fines — a value
     * that's only ever meaningful for the current month, not a historical
     * fact to store.
     */
    private void applyAbsenceFines(List<Staff> staffList, String schoolId) {
        if (staffList.isEmpty()) return;
        AbsenceFineContext ctx = buildAbsenceFineContext(schoolId);
        for (Staff staff : staffList) {
            int absentDays = ctx.absentDaysByStaffId.getOrDefault(staff.getStaffId(), 0);
            staff.setAbsentDaysThisMonth(absentDays);
            staff.setFines(computeFine(ctx, staff.getSalary(), absentDays));
        }
    }

    /**
     * Same absence-fine derivation as applyAbsenceFines above, applied onto
     * the lightweight StaffSummaryDTO used by the dashboard's Staff card
     * (GET /api/staff/summary) instead of the full Staff entity — kept as a
     * separate method (rather than a generic one) because Staff and
     * StaffSummaryDTO don't share a common setter interface.
     */
    private void applyAbsenceFinesToSummary(List<StaffSummaryDTO> staffList, String schoolId) {
        if (staffList.isEmpty()) return;
        AbsenceFineContext ctx = buildAbsenceFineContext(schoolId);
        for (StaffSummaryDTO staff : staffList) {
            int absentDays = ctx.absentDaysByStaffId.getOrDefault(staff.getStaffId(), 0);
            staff.setAbsentDaysThisMonth(absentDays);
            staff.setFines(computeFine(ctx, staff.getSalary(), absentDays));
        }
    }

    /**
     * Everything about absence fines that's the SAME for every staff member
     * in a school this month (which staffIds were marked absent on which
     * days, and what the school's Leave Penalty rule currently is) — computed
     * once per request and reused for however many staff rows need it,
     * instead of re-querying attendance/settings per row.
     */
    private AbsenceFineContext buildAbsenceFineContext(String schoolId) {
        LocalDate today = LocalDate.now();
        LocalDate monthStart = today.withDayOfMonth(1);
        LocalDate monthEnd = today.withDayOfMonth(today.lengthOfMonth());

        List<Attendance> monthRows = attendanceRepository.findByMemberTypeAndSchoolIdAndDateBetween(
                "STAFF", schoolId, monthStart, monthEnd);

        Map<String, Integer> absentDaysByStaffId = new HashMap<>();
        for (Attendance row : monthRows) {
            if ("absent".equalsIgnoreCase(row.getStatus())) {
                absentDaysByStaffId.merge(row.getMemberId(), 1, Integer::sum);
            }
        }

        SchoolSettings settings = schoolSettingsRepository.findBySchoolId(schoolId).orElse(null);
        String penaltyType = (settings != null && settings.getPayPenaltyType() != null)
                ? settings.getPayPenaltyType()
                : "percent";
        double penaltyValue = (settings != null && settings.getPayPenaltyValue() != null)
                ? settings.getPayPenaltyValue()
                : 3.0;

        AbsenceFineContext ctx = new AbsenceFineContext();
        ctx.absentDaysByStaffId = absentDaysByStaffId;
        ctx.penaltyType = penaltyType;
        ctx.penaltyValue = penaltyValue;
        return ctx;
    }

    private double computeFine(AbsenceFineContext ctx, double salary, int absentDays) {
        if (absentDays <= 0) return 0;
        double fine = "percent".equalsIgnoreCase(ctx.penaltyType)
                ? (salary * (ctx.penaltyValue / 100.0)) * absentDays
                : ctx.penaltyValue * absentDays;
        return Math.round(fine);
    }

    private static class AbsenceFineContext {
        Map<String, Integer> absentDaysByStaffId;
        String penaltyType;
        double penaltyValue;
    }

    @DeleteMapping("/{staffId}")
    @Transactional
    public ResponseEntity<?> delete(@PathVariable String staffId, @RequestParam String schoolId) {
        if (isBlank(schoolId)) {
            return badRequest("schoolId query parameter is required.");
        }
        return staffRepository.findByStaffIdAndSchoolId(staffId, schoolId)
                .map(existing -> {
                    // BUGFIX — "deleted staff's paid salary/fines/advance
                    // stop showing up anywhere on the dashboard": every
                    // Finance row for this staffId is about to be wiped
                    // below (see the next comment for why), so capture a
                    // permanent snapshot of what was actually paid to this
                    // staff member FIRST — before any of that history is
                    // gone — and archive it as a DropoutStaffRecord. The
                    // dashboard's "Dropout Staff Paid Salary" card (GET
                    // /api/finance/dropout-staff) reads these archives back,
                    // so money paid to now-deleted staff keeps counting
                    // toward Net Expenses forever after, instead of
                    // disappearing the moment the staff row is removed.
                    archiveDropoutStaffSnapshot(existing, staffId, schoolId);

                    staffRepository.deleteById(existing.getId());

                    // BUGFIX — "delete a staff member, add a new one, and the
                    // new hire's salary shows Paid" / "add another after that
                    // and it flips to Pending":
                    //
                    // manage-staff.js's generateStaffId() always reuses the
                    // lowest free numeric suffix (e.g. delete staff #3, the
                    // next hire becomes #3 again), but this endpoint used to
                    // only delete the Staff row — every Finance row (SALARY,
                    // ADVANCE, and staff bonus/fine entries) stayed behind,
                    // still keyed by that same staffId. So the next hire who
                    // got id #3 reused would immediately "inherit" whatever
                    // salary/advance/bonus/fine history the deleted staff #3
                    // had (e.g. an already-Paid salary row for the current
                    // month), while the hire after that got a fresh, never
                    // reused id and correctly showed Pending. Wiping every
                    // finance record tied to this staffId here means a
                    // reused id always starts with a clean slate.
                    financeRepository.deleteByStaffIdAndSchoolId(staffId, schoolId);
                    purgeStaffFromBulkFinanceLists(staffId, schoolId);

                    return ResponseEntity.ok().build();
                })
                .orElse(ResponseEntity.status(HttpStatus.NOT_FOUND).build());
    }

    /**
     * Sums up everything this staff member was ever actually paid — every
     * SALARY row's amountPaid (all months), every still-outstanding ADVANCE
     * (paymentStatus != "Settled" — a settled advance is already folded
     * into a SALARY row's amountPaid, so counting it here too would double
     * it, mirroring how the live dashboard treats advances in main.js's
     * _dashboardAdvanceTotal), and every STAFF_BONUS entry on file for
     * them — plus their STAFF_FINE total, kept for record-keeping only
     * (a fine is a deduction, not a payout, so it's never added into
     * `total`). Only archives a record when there's actually something to
     * remember, so deleting a staff member with zero finance history never
     * clutters the dropout-staff list with a $0 row.
     */
    private void archiveDropoutStaffSnapshot(com.softschool.backend.model.Staff staff, String staffId, String schoolId) {
        double paidSalaryTotal = financeRepository
                .findByStaffIdAndRecordTypeAndSchoolIdOrderByCreatedAtDesc(staffId, Finance.TYPE_SALARY, schoolId)
                .stream()
                .mapToDouble(row -> {
                    if (row.getAmountPaid() != null) return row.getAmountPaid();
                    double netPaid = row.getNetPaid() != null ? row.getNetPaid() : 0.0;
                    double advanceDeducted = row.getAdvanceDeducted() != null ? row.getAdvanceDeducted() : 0.0;
                    return netPaid + advanceDeducted;
                })
                .sum();

        double advancePaidTotal = financeRepository
                .findByStaffIdAndRecordTypeAndSchoolIdOrderByCreatedAtDesc(staffId, Finance.TYPE_ADVANCE, schoolId)
                .stream()
                .filter(row -> !"Settled".equalsIgnoreCase(row.getPaymentStatus()))
                .mapToDouble(row -> row.getAmount() != null ? row.getAmount() : 0.0)
                .sum();

        double bonusPaidTotal = sumBulkFinanceAmountForStaff(Finance.TYPE_STAFF_BONUS, staffId, schoolId);
        double finesTotal = sumBulkFinanceAmountForStaff(Finance.TYPE_STAFF_FINE, staffId, schoolId);

        double total = paidSalaryTotal + advancePaidTotal + bonusPaidTotal;
        if (total <= 0.0 && finesTotal <= 0.0) {
            return;
        }

        DropoutStaffRecord record = new DropoutStaffRecord();
        record.setSchoolId(schoolId);
        record.setStaffId(staffId);
        record.setStaffName(staff.getName());
        record.setPaidSalaryTotal(paidSalaryTotal);
        record.setAdvancePaidTotal(advancePaidTotal);
        record.setBonusPaidTotal(bonusPaidTotal);
        record.setFinesTotal(finesTotal);
        record.setTotal(total);
        dropoutStaffRecordRepository.save(record);
    }

    /**
     * Sums the "amount" field embedded in payloadJson for every row of a
     * bulk-list recordType (STAFF_BONUS / STAFF_FINE) that belongs to this
     * staff member — same lookup rowBelongsToStaff() below already does for
     * purging, reused here to total them up before they're gone.
     */
    private double sumBulkFinanceAmountForStaff(String recordType, String staffId, String schoolId) {
        return financeRepository.findByRecordTypeAndSchoolIdOrderByCreatedAtAsc(recordType, schoolId)
                .stream()
                .filter(row -> rowBelongsToStaff(row, staffId))
                .mapToDouble(row -> {
                    try {
                        JsonNode node = objectMapper.readTree(row.getPayloadJson());
                        return node.hasNonNull("amount") ? node.get("amount").asDouble() : 0.0;
                    } catch (Exception e) {
                        return 0.0;
                    }
                })
                .sum();
    }

    /**
     * STAFF_BONUS / STAFF_FINE / STAFF_ADVANCE_BULK rows (see Finance.java)
     * don't carry a real staffId column — each row's staffId lives inside
     * its payloadJson blob instead (as "staffId", falling back to "id").
     * financeRepository.deleteByStaffIdAndSchoolId() can't reach those, so
     * walk each bucket here and drop any row whose embedded staffId/id
     * matches the staff member that was just deleted — otherwise a reused
     * staffId could still surface a dead staff member's old bonus/fine
     * entries once it's assigned to a new hire.
     */
    private void purgeStaffFromBulkFinanceLists(String staffId, String schoolId) {
        List<String> bulkTypes = List.of(
                Finance.TYPE_STAFF_BONUS,
                Finance.TYPE_STAFF_FINE,
                Finance.TYPE_STAFF_ADVANCE_BULK
        );
        for (String recordType : bulkTypes) {
            List<Finance> rows = financeRepository.findByRecordTypeAndSchoolIdOrderByCreatedAtAsc(recordType, schoolId);
            for (Finance row : rows) {
                if (rowBelongsToStaff(row, staffId)) {
                    financeRepository.delete(row);
                }
            }
        }
    }

    private boolean rowBelongsToStaff(Finance row, String staffId) {
        String payload = row.getPayloadJson();
        if (isBlank(payload)) return false;
        try {
            JsonNode node = objectMapper.readTree(payload);
            String embeddedStaffId = node.hasNonNull("staffId") ? node.get("staffId").asText()
                    : node.hasNonNull("id") ? node.get("id").asText() : null;
            return staffId.equals(embeddedStaffId);
        } catch (Exception e) {
            return false;
        }
    }

    private boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    private ResponseEntity<?> badRequest(String message) {
        return ResponseEntity.badRequest().body(errorBody(message));
    }

    private Map<String, String> errorBody(String message) {
        return Collections.singletonMap("error", message);
    }
}
