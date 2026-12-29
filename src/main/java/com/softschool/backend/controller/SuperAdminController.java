package com.softschool.backend.controller;

import com.softschool.backend.model.Plan;
import com.softschool.backend.model.School;
import com.softschool.backend.model.SchoolPayment;
import com.softschool.backend.repository.AttendanceRepository;
import com.softschool.backend.repository.DropoutStaffRecordRepository;
import com.softschool.backend.repository.ExamDateSheetRepository;
import com.softschool.backend.repository.ExamGradingRepository;
import com.softschool.backend.repository.ExamRemarkRepository;
import com.softschool.backend.repository.ExamPaperRepository;
import com.softschool.backend.repository.ExamPaperResultRepository;
import com.softschool.backend.repository.FinanceRepository;
import com.softschool.backend.repository.PlanRepository;
import com.softschool.backend.repository.SchoolRepository;
import com.softschool.backend.repository.SchoolSettingsRepository;
import com.softschool.backend.repository.StaffRepository;
import com.softschool.backend.repository.StudentRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.security.SecureRandom;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/api/admin")
public class SuperAdminController {

    // Registration prefix can be up to 5 letters (was 4).
    private static final int MAX_PREFIX_LEN = 5;

    @Autowired
    private SchoolRepository schoolRepository;

    @Autowired
    private StudentRepository studentRepository;

    // Cleared school-wide after the registration-prefix cascade below, because
    // that rename changes regNos (the cache's photo/B-Form keys).
    @Autowired
    private com.softschool.backend.service.StudentCacheService studentCache;

    @Autowired
    private FinanceRepository financeRepository;

    @Autowired
    private SchoolSettingsRepository schoolSettingsRepository;

    @Autowired
    private AttendanceRepository attendanceRepository;

    @Autowired
    private StaffRepository staffRepository;

    @Autowired
    private DropoutStaffRecordRepository dropoutStaffRecordRepository;

    @Autowired
    private ExamPaperRepository examPaperRepository;

    @Autowired
    private ExamPaperResultRepository examResultRepository;

    @Autowired
    private ExamDateSheetRepository examDateSheetRepository;

    @Autowired
    private ExamGradingRepository examGradingRepository;

    @Autowired
    private ExamRemarkRepository examRemarkRepository;

    @Autowired
    private com.softschool.backend.repository.TeacherFeedbackRepository teacherFeedbackRepository;

    // WhatsApp is a normal lockable feature ("whatsapp"). When it becomes locked for a school,
    // that school's linked WhatsApp number is unlinked right away.
    @Autowired
    private com.softschool.backend.service.PlanEnforcementService planEnforcementService;

    @Autowired
    private com.softschool.backend.service.WhatsAppService whatsAppService;

    private static final String SCHOOL_ID_PREFIX = "SS_77";
    private static final String SECURITY_CODE_LETTERS = "abcdefghijklmnopqrstuvwxyz";
    private static final String SECURITY_CODE_DIGITS = "0123456789";
    private static final String SECURITY_CODE_CHARS = SECURITY_CODE_LETTERS + SECURITY_CODE_DIGITS;
    private static final int SECURITY_CODE_LENGTH = 7;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Object CREATION_LOCK = new Object();

    // Returns every school along with its LIVE student/staff counts (not just
    // the limits) so the super admin panel can show "used / limit" and raise
    // a near-limit alert when either usage crosses 90%. Counts are computed
    // fresh from student/staff tables rather than cached anywhere, since
    // students and staff can be added/removed from each school's own portal
    // at any time.
    // Student usage counts ONLY active students (status null/'active').
    // Archived students (status 'graduated' / 'dropped') are excluded so they
    // don't eat into the plan's studentLimit — they have their own
    // archiveStudentLimit.
    @GetMapping("/schools")
    public List<SchoolWithUsage> getAllSchools(
            @RequestParam(value = "logos", required = false) String logos) {
        List<School> all = schoolRepository.findAll();
        // ?logos=url: short image links instead of the image data (not saved: no transaction here).
        if ("url".equals(logos)) all.forEach(s -> s.setLogo(com.softschool.backend.service.SchoolLogos.url(s.getLogo())));
        return all.stream()
                .map(school -> new SchoolWithUsage(
                        school,
                        studentRepository.countActiveBySchoolId(school.getSchoolId()),
                        staffRepository.countBySchoolId(school.getSchoolId())))
                .collect(Collectors.toList());
    }

    // Wraps a School with its live usage counts. @JsonUnwrapped flattens
    // School's own fields (name, schoolId, studentLimit, staffLimit, etc.)
    // into the same JSON object as studentCount/staffCount, so the frontend
    // keeps reading s.studentLimit etc. exactly as before and just gets two
    // new fields alongside them.
    public static class SchoolWithUsage {
        @com.fasterxml.jackson.annotation.JsonUnwrapped
        public School school;
        public long studentCount;
        public long staffCount;
        // true only when the super admin switched Dual WhatsApp on for this school (and automation is on).
        public boolean whatsappDualAllowed;

        public SchoolWithUsage(School school, long studentCount, long staffCount) {
            this.school = school;
            this.studentCount = studentCount;
            this.staffCount = staffCount;
            this.whatsappDualAllowed = Boolean.TRUE.equals(school.getWhatsappDual())
                    && !Boolean.FALSE.equals(school.getWhatsappAutomation());
        }
    }

    @Autowired
    private com.softschool.backend.repository.DeletedSchoolRepository deletedSchoolRepository;

    @GetMapping("/deleted-schools")
    public List<com.softschool.backend.model.DeletedSchool> deletedSchools() {
        List<com.softschool.backend.model.DeletedSchool> list = deletedSchoolRepository.findAll();
        list.forEach(d -> d.setLogo(com.softschool.backend.service.SchoolLogos.url(d.getLogo())));
        java.util.Collections.reverse(list);   // newest first
        return list;
    }

    // Which schools have a WhatsApp number linked right now. Separate from /schools because it asks the
    // WhatsApp service. Values: linked | not_linked | unknown. Schools without the add-on are left out.
    @GetMapping("/whatsapp-status")
    public java.util.Map<String, String> whatsappStatus() {
        java.util.Map<String, String> out = new java.util.concurrent.ConcurrentHashMap<>();
        schoolRepository.findAll().parallelStream()
                .filter(s -> Boolean.TRUE.equals(s.getWhatsappAutomation()))
                .forEach(s -> {
                    String id = s.getSchoolId();
                    java.util.Map<String, Object> st = whatsAppService.status(id);
                    if (st == null) return;
                    boolean linked = Boolean.TRUE.equals(st.get("connected"));
                    if (!linked && Boolean.TRUE.equals(s.getWhatsappDual())) {
                        linked = Boolean.TRUE.equals(whatsAppService.statusSecond(id).get("connected"));
                    }
                    String state = String.valueOf(st.get("state"));
                    out.put(id, linked ? "linked"
                            : state.equals("service_down") || state.equals("not_configured") ? "unknown" : "not_linked");
                });
        return out;
    }

    @GetMapping("/schools/next-id")
    public NextIdResponse previewNextSchoolId() {
        return new NextIdResponse(buildSchoolId(nextSchoolIdSuffix()));
    }

    @PostMapping("/schools")
    public ResponseEntity<?> createSchool(@RequestBody CreateSchoolRequest req) {
        try {
            if (req.getName() == null || req.getName().trim().isEmpty()) {
                return ResponseEntity.badRequest().body(errorBody("School name is required."));
            }

            String cleanName = req.getName().trim();
            String cleanPrefix = req.getPrefix() == null ? null :
                    req.getPrefix().trim().toUpperCase(Locale.ROOT).replaceAll("[^A-Z]", "");
            
            if (cleanPrefix != null && cleanPrefix.length() > MAX_PREFIX_LEN) cleanPrefix = cleanPrefix.substring(0, MAX_PREFIX_LEN);

            School school = new School();
            school.setName(cleanName);
            school.setPrefix(cleanPrefix);
            school.setPlanId(req.getPlanId() != null ? req.getPlanId().trim() : "default");
            school.setStudentLimit(req.getStudentLimit());
            school.setStaffLimit(req.getStaffLimit());
            school.setLogo(com.softschool.backend.service.SchoolLogos.accept("", req.getLogo()));
            applyDeploymentFields(school, req);
            
            // Handle locks safely
            if (req.getLocks() != null && !req.getLocks().isEmpty()) {
                school.setLocks(String.join(",", req.getLocks()));
            }

            LocalDate today = LocalDate.now();
            school.setRegisteredAt(today);
            school.setExpiryDate(today.plusYears(1));
            school.setStatus("active");
            school.setPaymentStatus("pending");   // until a payment screenshot is uploaded

            String plainPassword;

            synchronized (CREATION_LOCK) {
                school.setSchoolId(buildSchoolId(nextSchoolIdSuffix()));
                plainPassword = generateSecurityCode();
                school.setPassword(com.softschool.backend.security.PasswordHashUtil.hash(plainPassword));
                school.setSecurityCodeExpiry(java.time.Instant.now());

                try {
                    schoolRepository.save(school);
                } catch (DataIntegrityViolationException e) {
                    school.setSchoolId(buildSchoolId(nextSchoolIdSuffix()));
                    schoolRepository.save(school);
                }
            }

            return ResponseEntity.status(HttpStatus.CREATED).body(
                    new SchoolCredentialsResponse(school, plainPassword));

        } catch (Exception e) {
            // Full detail goes to the server log only - never to the client.
            org.slf4j.LoggerFactory.getLogger(SuperAdminController.class)
                    .error("School creation failed", e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(errorBody("Could not create the school. Check the server log."));
        }
    }

    // --- UPDATED REQUEST CLASSES WITH GETTERS/SETTERS (Jackson needs these) ---

    public static class CreateSchoolRequest {
        private String name;
        private String prefix;
        private String planId;
        private Integer studentLimit;
        private Integer staffLimit;
        private List<String> locks;
        private String logo;

        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
        public String getPrefix() { return prefix; }
        public void setPrefix(String prefix) { this.prefix = prefix; }
        public String getPlanId() { return planId; }
        public void setPlanId(String planId) { this.planId = planId; }
        public Integer getStudentLimit() { return studentLimit; }
        public void setStudentLimit(Integer studentLimit) { this.studentLimit = studentLimit; }
        public Integer getStaffLimit() { return staffLimit; }
        public void setStaffLimit(Integer staffLimit) { this.staffLimit = staffLimit; }
        public List<String> getLocks() { return locks; }
        public void setLocks(List<String> locks) { this.locks = locks; }
        public String getLogo() { return logo; }
        public void setLogo(String logo) { this.logo = logo; }

        // ── city / offline-app / database / WhatsApp automation / prices ──
        private String city;
        private Boolean offlineApp;
        private Boolean databaseSupported;
        private Boolean whatsappAutomation;
        private Boolean whatsappDual;   // super admin: allow a SECOND WhatsApp number for this school (any size)
        private Long price;
        private Long offlinePrice;
        private Long databasePrice;
        private Long whatsappPrice;
        // contact number + per-student rates typed in the Add/Manage School screen
        private String contact;
        private Long offlineRate;
        private Long whatsappRate;
        private Long whatsappDualRate;

        // per-student plan pricing + flat Dual WhatsApp price (see School.planRate)
        private Double planRate;
        private Double planDiscountPct;
        private Long whatsappDualPrice;

        // paid add-ons: the only switches for WhatsApp, Portals and Website Management
        private Boolean whatsappEnabled;
        private Boolean portalsEnabled;
        private Boolean websiteEnabled;
        private Long portalsPrice;
        private Long websitePrice;

        public Boolean getWhatsappEnabled() { return whatsappEnabled; }
        public void setWhatsappEnabled(Boolean v) { this.whatsappEnabled = v; }
        public Boolean getPortalsEnabled() { return portalsEnabled; }
        public void setPortalsEnabled(Boolean v) { this.portalsEnabled = v; }
        public Boolean getWebsiteEnabled() { return websiteEnabled; }
        public void setWebsiteEnabled(Boolean v) { this.websiteEnabled = v; }
        public Long getPortalsPrice() { return portalsPrice; }
        public void setPortalsPrice(Long v) { this.portalsPrice = v; }
        public Long getWebsitePrice() { return websitePrice; }
        public void setWebsitePrice(Long v) { this.websitePrice = v; }

        public Double getPlanRate() { return planRate; }
        public void setPlanRate(Double v) { this.planRate = v; }
        public Double getPlanDiscountPct() { return planDiscountPct; }
        public void setPlanDiscountPct(Double v) { this.planDiscountPct = v; }
        public Long getWhatsappDualPrice() { return whatsappDualPrice; }
        public void setWhatsappDualPrice(Long v) { this.whatsappDualPrice = v; }

        public String getContact() { return contact; }
        public void setContact(String contact) { this.contact = contact; }
        public Long getOfflineRate() { return offlineRate; }
        public void setOfflineRate(Long v) { this.offlineRate = v; }
        public Long getWhatsappRate() { return whatsappRate; }
        public void setWhatsappRate(Long v) { this.whatsappRate = v; }
        public Long getWhatsappDualRate() { return whatsappDualRate; }
        public void setWhatsappDualRate(Long v) { this.whatsappDualRate = v; }
        // school category ("online" | "offline" | "hybrid") and the two optional discounts
        private String schoolType;
        private String firstYearDiscountType;
        private Double firstYearDiscountValue;
        private String permanentDiscountType;
        private Double permanentDiscountValue;

        public String getSchoolType() { return schoolType; }
        public void setSchoolType(String schoolType) { this.schoolType = schoolType; }
        public String getFirstYearDiscountType() { return firstYearDiscountType; }
        public void setFirstYearDiscountType(String v) { this.firstYearDiscountType = v; }
        public Double getFirstYearDiscountValue() { return firstYearDiscountValue; }
        public void setFirstYearDiscountValue(Double v) { this.firstYearDiscountValue = v; }
        public String getPermanentDiscountType() { return permanentDiscountType; }
        public void setPermanentDiscountType(String v) { this.permanentDiscountType = v; }
        public Double getPermanentDiscountValue() { return permanentDiscountValue; }
        public void setPermanentDiscountValue(Double v) { this.permanentDiscountValue = v; }

        public String getCity() { return city; }
        public void setCity(String city) { this.city = city; }
        public Boolean getOfflineApp() { return offlineApp; }
        public void setOfflineApp(Boolean offlineApp) { this.offlineApp = offlineApp; }
        public Boolean getDatabaseSupported() { return databaseSupported; }
        public void setDatabaseSupported(Boolean databaseSupported) { this.databaseSupported = databaseSupported; }
        public Boolean getWhatsappAutomation() { return whatsappAutomation; }
        public void setWhatsappAutomation(Boolean whatsappAutomation) { this.whatsappAutomation = whatsappAutomation; }
        public Boolean getWhatsappDual() { return whatsappDual; }
        public void setWhatsappDual(Boolean whatsappDual) { this.whatsappDual = whatsappDual; }
        public Long getPrice() { return price; }
        public void setPrice(Long price) { this.price = price; }
        public Long getOfflinePrice() { return offlinePrice; }
        public void setOfflinePrice(Long offlinePrice) { this.offlinePrice = offlinePrice; }
        public Long getDatabasePrice() { return databasePrice; }
        public void setDatabasePrice(Long databasePrice) { this.databasePrice = databasePrice; }
        public Long getWhatsappPrice() { return whatsappPrice; }
        public void setWhatsappPrice(Long whatsappPrice) { this.whatsappPrice = whatsappPrice; }
    }

    // Copies city / deployment / price fields from the request onto the school.
    // Fields missing from the request (null) are left untouched, so older
    // frontends that don't send them can't wipe existing values.
    // Rules: an offline school can't have WhatsApp automation; an online school
    // can't have the database add-on. Prices are clamped to >= 0.
    private void applyDeploymentFields(School school, CreateSchoolRequest req) {
        if (req.getCity() != null) {
            String c = req.getCity().trim();
            if (c.length() > 80) c = c.substring(0, 80);
            school.setCity(c.isEmpty() ? null : c);
        }
        if (req.getContact() != null) {
            String c = req.getContact().trim().replaceAll("[^0-9+()\\-\\s]", "");
            if (c.length() > 40) c = c.substring(0, 40);
            school.setContact(c.isEmpty() ? null : c);
        }
        if (req.getOfflineRate() != null) school.setOfflineRate(Math.max(0L, req.getOfflineRate()));
        if (req.getWhatsappRate() != null) school.setWhatsappRate(Math.max(0L, req.getWhatsappRate()));
        if (req.getWhatsappDualRate() != null) school.setWhatsappDualRate(Math.max(0L, req.getWhatsappDualRate()));
        // School category. The explicit schoolType wins; older frontends that only send offlineApp still work.
        String type = normalizeSchoolType(req.getSchoolType());
        if (type != null) {
            school.setSchoolType(type);
            school.setOfflineApp(!"online".equals(type));   // offline + hybrid both run the offline app
        } else if (req.getOfflineApp() != null) {
            school.setOfflineApp(req.getOfflineApp());
            school.setSchoolType(req.getOfflineApp() ? "offline" : "online");
        }
        if (req.getDatabaseSupported() != null && type == null) school.setDatabaseSupported(req.getDatabaseSupported());
        if (req.getWhatsappAutomation() != null) school.setWhatsappAutomation(req.getWhatsappAutomation());
        if (req.getWhatsappDual() != null) school.setWhatsappDual(req.getWhatsappDual());
        if (req.getPrice() != null) school.setPrice(Math.max(0L, req.getPrice()));
        if (req.getOfflinePrice() != null) school.setOfflinePrice(Math.max(0L, req.getOfflinePrice()));
        if (req.getDatabasePrice() != null) school.setDatabasePrice(Math.max(0L, req.getDatabasePrice()));
        if (req.getWhatsappPrice() != null) school.setWhatsappPrice(Math.max(0L, req.getWhatsappPrice()));

        // Discounts: "percent" (0-100) or "amount" (Rs). Missing fields are left untouched.
        if (req.getFirstYearDiscountType() != null || req.getFirstYearDiscountValue() != null) {
            school.setFirstYearDiscountType(normalizeDiscountType(req.getFirstYearDiscountType()));
            school.setFirstYearDiscountValue(clampDiscount(school.getFirstYearDiscountType(), req.getFirstYearDiscountValue()));
        }
        if (req.getPermanentDiscountType() != null || req.getPermanentDiscountValue() != null) {
            school.setPermanentDiscountType(normalizeDiscountType(req.getPermanentDiscountType()));
            school.setPermanentDiscountValue(clampDiscount(school.getPermanentDiscountType(), req.getPermanentDiscountValue()));
        }

        // Category rules: online = no database add-on / offline price; offline = no WhatsApp automation;
        // hybrid = both sides allowed, nothing is cleared.
        // Older rows have no schoolType: offlineApp + databaseSupported was the old way of saying "hybrid".
        // (Reading those as "offline" switched old hybrid schools to offline-only, which locks them out of
        // the website - see SchoolAuthFilter "offline_only".)
        String effective = school.getSchoolType() != null ? school.getSchoolType()
                : legacyType(school);
        if (school.getSchoolType() == null) school.setSchoolType(effective);
        // Database support is automatic: ON for hybrid schools, OFF for offline and online ones.
        school.setDatabaseSupported("hybrid".equals(effective));
        if ("offline".equals(effective)) {
            school.setWhatsappDual(false);
            school.setWhatsappAutomation(false);
            school.setWhatsappPrice(0L);
            school.setWhatsappRate(0L);
            school.setWhatsappDualRate(0L);
        } else if ("online".equals(effective)) {
            school.setDatabasePrice(0L);
            school.setOfflinePrice(0L);
            school.setOfflineRate(0L);
        }
        if (!Boolean.TRUE.equals(school.getDatabaseSupported())) school.setDatabasePrice(0L);
        if (!Boolean.TRUE.equals(school.getWhatsappDual())) school.setWhatsappDualRate(0L);
        if (!Boolean.TRUE.equals(school.getWhatsappAutomation())) {
            school.setWhatsappPrice(0L);
            school.setWhatsappRate(0L);
            school.setWhatsappDualRate(0L);
            school.setWhatsappDual(false);   // the second WhatsApp number only makes sense with automation on
        }

        // ── per-student plan price + flat Dual WhatsApp price ──
        if (req.getWhatsappDualPrice() != null) school.setWhatsappDualPrice(Math.max(0L, req.getWhatsappDualPrice()));
        if (!Boolean.TRUE.equals(school.getWhatsappDual())) school.setWhatsappDualPrice(0L);

        // ── Portals + Website Management add-ons (flat yearly prices) and the WhatsApp switch ──
        if (req.getWhatsappEnabled() != null) school.setWhatsappEnabled(req.getWhatsappEnabled());
        if (req.getPortalsEnabled() != null) school.setPortalsEnabled(req.getPortalsEnabled());
        if (req.getWebsiteEnabled() != null) school.setWebsiteEnabled(req.getWebsiteEnabled());
        if (req.getPortalsPrice() != null) school.setPortalsPrice(Math.max(0L, req.getPortalsPrice()));
        if (req.getWebsitePrice() != null) school.setWebsitePrice(Math.max(0L, req.getWebsitePrice()));
        if (Boolean.FALSE.equals(school.getPortalsEnabled())) school.setPortalsPrice(0L);
        if (Boolean.FALSE.equals(school.getWebsiteEnabled())) school.setWebsitePrice(0L);
        if (req.getPlanRate() != null) {
            double rate = clampMoney(req.getPlanRate());
            double disc = req.getPlanDiscountPct() == null ? 0 : Math.min(100, clampMoney(req.getPlanDiscountPct()));
            school.setPlanRate(rate);
            school.setPlanDiscountPct(disc);
        }
        recalcPlanPrice(school);
    }

    /** planPrice = rate per student x (1 - discount%) x student limit. Older schools (no rate) are left alone. */
    private static void recalcPlanPrice(School school) {
        if (school.getPlanRate() == null) return;
        double disc = school.getPlanDiscountPct() == null ? 0 : school.getPlanDiscountPct();
        int students = school.getStudentLimit() == null ? 0 : Math.max(0, school.getStudentLimit());
        school.setPlanPrice(Math.round(school.getPlanRate() * (1 - disc / 100.0) * students));
    }

    private static double clampMoney(Double v) {
        if (v == null || v.isNaN() || v.isInfinite() || v < 0) return 0;
        return Math.min(v, 10_000_000d);
    }

    /** online / offline / hybrid for rows saved before schoolType existed. */
    private static String legacyType(School school) {
        if (!Boolean.TRUE.equals(school.getOfflineApp())) return "online";
        return Boolean.TRUE.equals(school.getDatabaseSupported()) ? "hybrid" : "offline";
    }

    private static String normalizeSchoolType(String t) {
        if (t == null) return null;
        String v = t.trim().toLowerCase();
        return (v.equals("online") || v.equals("offline") || v.equals("hybrid")) ? v : null;
    }

    private static String normalizeDiscountType(String t) {
        return "amount".equalsIgnoreCase(t == null ? "" : t.trim()) ? "amount" : "percent";
    }

    private static Double clampDiscount(String type, Double value) {
        double v = (value == null || value.isNaN() || value < 0) ? 0 : value;
        if ("percent".equals(type)) v = Math.min(v, 100);
        else v = Math.min(v, 100_000_000d);
        return v;
    }

    // ... (Keep other helper methods like buildSchoolId, nextSchoolIdSuffix, etc. exactly as they were)
    
    private int nextSchoolIdSuffix() {
        Integer max = schoolRepository.findMaxSchoolIdSuffix(SCHOOL_ID_PREFIX);
        return (max == null ? 0 : max) + 1;
    }

    private String buildSchoolId(int suffix) {
        return SCHOOL_ID_PREFIX + "_" + suffix;
    }

    // Generates a 7-char code that ALWAYS contains at least one lowercase
    // letter and at least one digit (the login page's registration form
    // requires both — see CODE_RE in index.js). A purely random pick from
    // the combined alphabet can land on an all-letters code roughly 1 in 10
    // times, which would then fail that validation, so we guarantee the mix
    // explicitly instead of leaving it to chance.
    private String generateSecurityCode() {
        char[] code = new char[SECURITY_CODE_LENGTH];

        // 1. Force at least one letter and one digit, at two distinct positions.
        int letterPos = RANDOM.nextInt(SECURITY_CODE_LENGTH);
        int digitPos;
        do {
            digitPos = RANDOM.nextInt(SECURITY_CODE_LENGTH);
        } while (digitPos == letterPos);

        code[letterPos] = SECURITY_CODE_LETTERS.charAt(RANDOM.nextInt(SECURITY_CODE_LETTERS.length()));
        code[digitPos] = SECURITY_CODE_DIGITS.charAt(RANDOM.nextInt(SECURITY_CODE_DIGITS.length()));

        // 2. Fill the remaining positions from the full alphabet (letters + digits).
        for (int i = 0; i < SECURITY_CODE_LENGTH; i++) {
            if (i == letterPos || i == digitPos) continue;
            code[i] = SECURITY_CODE_CHARS.charAt(RANDOM.nextInt(SECURITY_CODE_CHARS.length()));
        }

        return new String(code);
    }

    private java.util.Map<String, String> errorBody(String message) {
        return java.util.Collections.singletonMap("error", message);
    }

    public static class NextIdResponse {
        public String schoolId;
        public NextIdResponse(String schoolId) { this.schoolId = schoolId; }
    }

    public static class SchoolCredentialsResponse {
        public Long id;
        public String schoolId;
        public String name;
        public String password;
        public SchoolCredentialsResponse(School school, String plainPassword) {
            this.id = school.getId();
            this.schoolId = school.getSchoolId();
            this.name = school.getName();
            this.password = plainPassword;
        }
    }

    @Autowired
private PlanRepository planRepository; // 1. Add this injection

// 2. Add these Endpoints:

@GetMapping("/plans")
public List<Plan> getAllPlans() {
    return planRepository.findAll();
}

@PostMapping("/plans")
public ResponseEntity<?> createPlan(@RequestBody Plan plan) {
    if (plan.getId() == null || plan.getId().trim().isEmpty()) {
        return ResponseEntity.badRequest().body(errorBody("Plan ID is required."));
    }
    if (planRepository.existsById(plan.getId())) {
        return ResponseEntity.badRequest().body(errorBody("A plan with this ID already exists."));
    }
    Plan saved = planRepository.save(plan);
    return ResponseEntity.status(HttpStatus.CREATED).body(saved);
}

@DeleteMapping("/plans/{id}")
public ResponseEntity<?> deletePlan(@PathVariable String id) {
    planRepository.deleteById(id);
    return ResponseEntity.noContent().build();
}

@PutMapping("/plans/{id}")
public ResponseEntity<?> updatePlan(@PathVariable String id, @RequestBody Plan plan) {
    return planRepository.findById(id).map(existing -> {
        // WhatsApp is not a plan feature any more. A school saved before its own switch existed keeps exactly
        // the WhatsApp access it has now. Must run BEFORE the plan's old locks are overwritten below.
        List<School> schoolsOnPlan = schoolRepository.findByPlanId(id);
        for (School school : schoolsOnPlan) {
            if (school.getWhatsappEnabled() == null) {
                school.setWhatsappEnabled(!planEnforcementService.isWhatsAppBanned(school));
            }
        }

        existing.setLabel(plan.getLabel());
        // Plans have no fixed price any more (schools are priced per student). Only overwrite it when a
        // price is actually sent, so older schools that still rely on their plan's price keep it.
        if (plan.getPrice() != null) existing.setPrice(plan.getPrice());
        existing.setStudentLimit(plan.getStudentLimit());
        existing.setStaffLimit(plan.getStaffLimit());
        existing.setLocks(plan.getLocks());
        Plan saved = planRepository.save(existing);

        // Cascade: every school currently on this plan automatically picks up
        // the plan's new student limit, staff limit, and locked
        // features, overriding any per-school customization they had before.
        for (School school : schoolsOnPlan) {
            school.setStudentLimit(saved.getStudentLimit());
            school.setStaffLimit(saved.getStaffLimit());
            school.setLocks(saved.getLocks());
            recalcPlanPrice(school);   // per-student price follows the new student limit
        }
        schoolRepository.saveAll(schoolsOnPlan);

        return ResponseEntity.ok(saved);
    }).orElse(ResponseEntity.notFound().build());
}

// Makes a NEW one-time security code for a school (e.g. it forgot its password, or lost the code).
// The code has no time limit and works once; any earlier code stops working immediately.
// The plain code is returned only here, once - only its hash is stored.
@PostMapping("/schools/{id}/security-code")
public ResponseEntity<?> regenerateSecurityCode(@PathVariable Long id) {
    return schoolRepository.findById(id).map(school -> {
        String plain = generateSecurityCode();
        school.setPassword(com.softschool.backend.security.PasswordHashUtil.hash(plain));
        school.setSecurityCodeExpiry(java.time.Instant.now());
        schoolRepository.save(school);
        return ResponseEntity.ok((Object) new SchoolCredentialsResponse(school, plain));
    }).orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND).body((Object) errorBody("School not found.")));
}

// 1. Update School Details
    @Transactional
    @PutMapping("/schools/{id}")
    public ResponseEntity<?> updateSchool(@PathVariable Long id, @RequestBody CreateSchoolRequest req) {
        return schoolRepository.findById(id).map(school -> {
            // Captured BEFORE overwriting, so we can tell below whether the
            // Registration prefix actually changed and — if so — cascade that
            // change onto every student/staff record this school already has.
            String oldPrefix = school.getPrefix();
            String newPrefix = req.getPrefix();
            if (newPrefix != null) {
                newPrefix = newPrefix.trim().toUpperCase(Locale.ROOT).replaceAll("[^A-Z]", "");
                if (newPrefix.length() > MAX_PREFIX_LEN) newPrefix = newPrefix.substring(0, MAX_PREFIX_LEN);
            }
            boolean wasWhatsAppLocked = planEnforcementService.isWhatsAppBanned(school);

            school.setName(req.getName());
            school.setPrefix(newPrefix);
            school.setPlanId(req.getPlanId());
            school.setStudentLimit(req.getStudentLimit());
            school.setStaffLimit(req.getStaffLimit());
            applyDeploymentFields(school, req);

            // IMPORTANT: only touch the logo if the request actually included one.
            // The frontend omits "logo" from the JSON entirely when the user
            // didn't change it on the Manage School screen, so req.getLogo()
            // comes back null on every unrelated save (rename, plan change,
            // renew, block/unblock). Unconditionally calling setLogo(null)
            // here is what was wiping out the school's logo over time.
            // An explicit removal sends an empty string "", which is still
            // != null, so removal still works correctly.
            if (req.getLogo() != null) {
                school.setLogo(com.softschool.backend.service.SchoolLogos.accept(school.getLogo(), req.getLogo()));
            }

            if (req.getLocks() != null) {
                // An explicit "nothing locked" must not fall back to the plan's locks.
                school.setLocks(req.getLocks().isEmpty()
                        ? com.softschool.backend.service.PlanEnforcementService.NO_LOCKS
                        : String.join(",", req.getLocks()));
            }
            
            schoolRepository.save(school);

            if (!wasWhatsAppLocked && planEnforcementService.isWhatsAppBanned(school)) {
                whatsAppService.disconnectQuietly(school.getSchoolId());
            }
            // "Dual WhatsApp" switched off: unlink its second number
            whatsAppService.dualSettingChanged(school.getSchoolId());

            // ── PREFIX CHANGE CASCADE ────────────────────────────────────
            // Previously, changing a school's Registration prefix here only
            // updated the School row. The frontend's regNo/staffId generator
            // (manage-students.js#generateNextRegistrationNumber and
            // access-control.js#nextStaffId) always scans for the CURRENT
            // prefix only, so every already-admitted student/staff member —
            // still carrying the OLD prefix — became invisible to that scan
            // and the very next admission restarted the sequence at 1 under
            // the new prefix, instead of continuing on from the last one.
            //
            // Fix: when the prefix actually changes, re-stamp every existing
            // student's regNo and every existing staff member's staffId for
            // THIS school with the new prefix, keeping each record's original
            // sequence number intact (e.g. "PSC_7" -> "NEW_7"). After that,
            // the frontend's existing "scan for the highest number already
            // used with the current prefix" logic naturally continues the
            // count from the highest renamed number — no frontend changes,
            // and no other existing functionality touched.
            if (newPrefix != null && !newPrefix.trim().isEmpty() && !newPrefix.trim().equalsIgnoreCase(oldPrefix)) {
                cascadePrefixChange(school.getSchoolId(), newPrefix.trim().toUpperCase(Locale.ROOT));
            }

            return ResponseEntity.ok(school);
        }).orElse(ResponseEntity.notFound().build());
    }

    // CURRENT regNo shape: "..._<YY>_<digits>" (e.g. "PSC_26_7") — the
    // frontend now bakes the 2-digit admission year into every regNo. This
    // captures the "YY_digits" tail so a rename only swaps the prefix text
    // and keeps both the year AND the sequence number intact.
    private static final java.util.regex.Pattern REG_NO_YEAR_SEQUENCE =
            java.util.regex.Pattern.compile("^.*?_(\\d{2}_\\d+)$");

    // LEGACY regNo shape from before the year segment existed: plain
    // "..._<digits>" (e.g. "PSC_7"). Kept so schools with older records
    // (registered before this feature) still rename cleanly instead of
    // being skipped.
    private static final java.util.regex.Pattern REG_NO_SEQUENCE =
            java.util.regex.Pattern.compile("^.*?_(\\d+)$");

    // CURRENT staffId shape: "..._<YY>_S_<digits>" (e.g. "PSC_26_S_3").
    private static final java.util.regex.Pattern STAFF_ID_YEAR_SEQUENCE =
            java.util.regex.Pattern.compile("^.*?_(\\d{2}_S_\\d+)$", java.util.regex.Pattern.CASE_INSENSITIVE);

    // LEGACY staffId shape: "..._S_<digits>" (e.g. "PSC_S_3").
    private static final java.util.regex.Pattern STAFF_ID_SEQUENCE =
            java.util.regex.Pattern.compile("^.*?_S_(\\d+)$", java.util.regex.Pattern.CASE_INSENSITIVE);

    /**
     * Re-stamps every existing student regNo / staff staffId for a school
     * with {@code newPrefix}, preserving each record's original sequence
     * number, and follows each rename through to every OTHER table that
     * stores that regNo/staffId as a plain string (Finance fee
     * ledgers/fines/salaries/advances, Attendance history) so nothing gets
     * silently orphaned. Records that don't match the expected
     * "..._<digits>" (or "..._S_<digits>") shape are left untouched rather
     * than guessed at.
     */
    private void cascadePrefixChange(String schoolId, String newPrefix) {
        List<com.softschool.backend.model.Student> students = studentRepository.findBySchoolId(schoolId);
        for (com.softschool.backend.model.Student s : students) {
            String oldRegNo = s.getRegNo();
            if (oldRegNo == null) continue;

            String newRegNo = null;
            java.util.regex.Matcher ym = REG_NO_YEAR_SEQUENCE.matcher(oldRegNo);
            if (ym.matches()) {
                newRegNo = newPrefix + "_" + ym.group(1); // preserves "YY_N"
            } else {
                java.util.regex.Matcher lm = REG_NO_SEQUENCE.matcher(oldRegNo);
                if (lm.matches()) {
                    newRegNo = newPrefix + "_" + lm.group(1); // legacy "N" only
                }
            }
            if (newRegNo == null || newRegNo.equals(oldRegNo)) continue;

            s.setRegNo(newRegNo);

            // Follow the rename into finance (fee ledgers/fines) and
            // attendance history so a renamed student's records stay
            // attached to them instead of pointing at a regNo that no
            // longer exists.
            List<com.softschool.backend.model.Finance> financeRows =
                    financeRepository.findBySchoolIdAndRegNo(schoolId, oldRegNo);
            for (com.softschool.backend.model.Finance f : financeRows) {
                f.setRegNo(newRegNo);
            }
            financeRepository.saveAll(financeRows);

            List<com.softschool.backend.model.Attendance> attendanceRows =
                    attendanceRepository.findByMemberIdAndSchoolIdOrderByDateDesc(oldRegNo, schoolId);
            for (com.softschool.backend.model.Attendance a : attendanceRows) {
                a.setMemberId(newRegNo);
            }
            attendanceRepository.saveAll(attendanceRows);
        }
        studentRepository.saveAll(students);
        studentCache.evictSchool(schoolId);

        List<com.softschool.backend.model.Staff> staffMembers = staffRepository.findBySchoolId(schoolId);
        for (com.softschool.backend.model.Staff st : staffMembers) {
            String oldStaffId = st.getStaffId();
            if (oldStaffId == null) continue;

            String newStaffId = null;
            java.util.regex.Matcher ym = STAFF_ID_YEAR_SEQUENCE.matcher(oldStaffId);
            if (ym.matches()) {
                newStaffId = newPrefix + "_" + ym.group(1); // preserves "YY_S_N"
            } else {
                java.util.regex.Matcher lm = STAFF_ID_SEQUENCE.matcher(oldStaffId);
                if (lm.matches()) {
                    newStaffId = newPrefix + "_S_" + lm.group(1); // legacy "S_N" only
                }
            }
            if (newStaffId == null || newStaffId.equals(oldStaffId)) continue;

            st.setStaffId(newStaffId);

            List<com.softschool.backend.model.Finance> financeRows =
                    financeRepository.findBySchoolIdAndStaffId(schoolId, oldStaffId);
            for (com.softschool.backend.model.Finance f : financeRows) {
                f.setStaffId(newStaffId);
            }
            financeRepository.saveAll(financeRows);

            List<com.softschool.backend.model.Attendance> attendanceRows =
                    attendanceRepository.findByMemberIdAndSchoolIdOrderByDateDesc(oldStaffId, schoolId);
            for (com.softschool.backend.model.Attendance a : attendanceRows) {
                a.setMemberId(newStaffId);
            }
            attendanceRepository.saveAll(attendanceRows);
        }
        staffRepository.saveAll(staffMembers);
    }

    // 2. Change Status (Block/Unblock)
    @PutMapping("/schools/{id}/status")
    public ResponseEntity<?> setStatus(@PathVariable Long id, @RequestBody java.util.Map<String, String> statusMap) {
        // Only the two real values are accepted. Anything else (missing body, typo, null) used to be
        // written straight into the row; now it is refused and the school keeps its current status.
        String wanted = statusMap == null || statusMap.get("status") == null ? "" : statusMap.get("status").trim().toLowerCase(Locale.ROOT);
        if (!wanted.equals("active") && !wanted.equals("blocked")) {
            return ResponseEntity.badRequest().body(errorBody("Status must be \"active\" or \"blocked\"."));
        }
        return schoolRepository.findById(id).map(school -> {
            school.setStatus(wanted);
            schoolRepository.save(school);
            org.slf4j.LoggerFactory.getLogger(SuperAdminController.class)
                    .info("School {} status set to {} by super admin", school.getSchoolId(), wanted);
            return ResponseEntity.ok((Object) school);
        }).orElse(ResponseEntity.notFound().build());
    }

    // ── PAYMENT SCREENSHOT ──────────────────────────────────────────
    // A school is "pending" until a payment screenshot is uploaded here, then "paid".
    @Autowired
    private com.softschool.backend.repository.SchoolPaymentRepository schoolPaymentRepository;

    @Autowired
    private com.softschool.backend.repository.SchoolWebsiteRepository schoolWebsiteRepository;

    @Autowired
    private SchoolWebsiteController schoolWebsiteController;

    @Autowired
    private com.softschool.backend.repository.WebsiteApiAccessRepository websiteApiAccessRepository;

    private static final int MAX_PAYMENT_IMAGE_CHARS = 4 * 1024 * 1024;   // ~3 MB image as base64
    private static final java.util.regex.Pattern PAYMENT_IMAGE =
            java.util.regex.Pattern.compile("^data:image/(png|jpe?g|webp);base64,[A-Za-z0-9+/=]+$");

    @PutMapping("/schools/{id}/payment")
    public ResponseEntity<?> uploadPayment(@PathVariable Long id, @RequestBody java.util.Map<String, String> body) {
        String image = body == null ? null : body.get("image");
        if (image == null || image.isEmpty()) return ResponseEntity.badRequest().body(errorBody("Choose a screenshot to upload."));
        if (image.length() > MAX_PAYMENT_IMAGE_CHARS) return ResponseEntity.badRequest().body(errorBody("The screenshot is too large."));
        if (!PAYMENT_IMAGE.matcher(image).matches()) return ResponseEntity.badRequest().body(errorBody("Only PNG, JPG or WebP images are allowed."));
        return schoolRepository.findById(id).map(school -> {
            SchoolPayment row = schoolPaymentRepository.findBySchoolId(school.getSchoolId()).orElseGet(SchoolPayment::new);
            row.setSchoolId(school.getSchoolId());
            row.setImage(image);
            row.setUploadedAt(java.time.Instant.now());
            schoolPaymentRepository.save(row);
            school.setPaymentStatus("paid");
            school.setPaymentUploadedAt(row.getUploadedAt());
            schoolRepository.save(school);
            return ResponseEntity.ok((Object) java.util.Map.of("paymentStatus", "paid", "paymentUploadedAt", row.getUploadedAt().toString()));
        }).orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND).body((Object) errorBody("School not found.")));
    }

    @GetMapping("/schools/{id}/payment")
    public ResponseEntity<?> getPayment(@PathVariable Long id) {
        return schoolRepository.findById(id)
                .flatMap(school -> schoolPaymentRepository.findBySchoolId(school.getSchoolId()))
                .map(row -> ResponseEntity.ok((Object) java.util.Map.of(
                        "image", row.getImage(),
                        "uploadedAt", row.getUploadedAt() == null ? "" : row.getUploadedAt().toString())))
                .orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND).body((Object) errorBody("No payment screenshot yet.")));
    }

    @DeleteMapping("/schools/{id}/payment")
    public ResponseEntity<?> deletePayment(@PathVariable Long id) {
        return schoolRepository.findById(id).map(school -> {
            schoolPaymentRepository.deleteBySchoolId(school.getSchoolId());
            school.setPaymentStatus("pending");
            school.setPaymentUploadedAt(null);
            schoolRepository.save(school);
            return ResponseEntity.noContent().build();
        }).orElse(ResponseEntity.notFound().build());
    }

    // 3. Renew School (Add 1 Year)
    @PutMapping("/schools/{id}/renew")
    public ResponseEntity<?> renewSchool(@PathVariable Long id) {
        return schoolRepository.findById(id).map(school -> {
            LocalDate currentExpiry = school.getExpiryDate();
            // If already expired, renew from today. If not, add to existing date.
            LocalDate startDate = (currentExpiry.isBefore(LocalDate.now())) ? LocalDate.now() : currentExpiry;
            school.setExpiryDate(startDate.plusYears(1));
            schoolRepository.save(school);
            return ResponseEntity.ok(school);
        }).orElse(ResponseEntity.notFound().build());
    }

    // 4. Delete School
    // Permanent delete = wipes the school's own students, all its finance
    // records (fee ledgers, fines, salaries, advances), its settings row
    // (class fees, late fee rules, pay variables, attendance timing), its
    // attendance history, its staff (teaching + non-teaching), AND its
    // archived dropout-staff records (lifetime salary/bonus/fine totals for
    // staff who were deleted while this school existed — see
    // DropoutStaffRecord's class docs). Without clearing this table too, a
    // deleted school's schoolId can be reissued to a brand-new school (see
    // createSchool below), and that new school would instantly "inherit"
    // the old school's dropout-staff salary/fine totals into its own
    // dashboard, because DropoutStaffRecord rows are looked up purely by
    // schoolId with no link back to the (now-deleted) School row itself.
    // This is deliberately different from block/unblock (setStatus above),
    // which only flips School.status and never touches students, staff,
    // finance, settings, attendance, or dropout-staff data — a blocked
    // school's records are kept intact in case it's unblocked later.
    @Transactional
    @DeleteMapping("/schools/{id}")
    public ResponseEntity<?> deleteSchool(@PathVariable Long id) {
        return schoolRepository.findById(id).map(school -> {
            studentRepository.deleteBySchoolId(school.getSchoolId());
            staffRepository.deleteBySchoolId(school.getSchoolId());
            financeRepository.deleteBySchoolId(school.getSchoolId());
            schoolSettingsRepository.deleteBySchoolId(school.getSchoolId());
            attendanceRepository.deleteBySchoolId(school.getSchoolId());
            dropoutStaffRecordRepository.deleteBySchoolId(school.getSchoolId());
            examResultRepository.deleteBySchoolId(school.getSchoolId());
            examPaperRepository.deleteBySchoolId(school.getSchoolId());
            examDateSheetRepository.deleteBySchoolId(school.getSchoolId());
            examGradingRepository.deleteBySchoolId(school.getSchoolId());
            examRemarkRepository.deleteBySchoolId(school.getSchoolId());
            teacherFeedbackRepository.deleteBySchoolId(school.getSchoolId());
            schoolPaymentRepository.deleteBySchoolId(school.getSchoolId());
            // Settings > Website Management: content row + its picture folder.
            schoolWebsiteRepository.deleteBySchoolId(school.getSchoolId());
            schoolWebsiteController.deleteAllPictures(school.getSchoolId());
            websiteApiAccessRepository.deleteBySchoolId(school.getSchoolId());
            com.softschool.backend.model.DeletedSchool gone = new com.softschool.backend.model.DeletedSchool();
            gone.setName(school.getName());
            gone.setLogo(school.getLogo());
            gone.setPlanId(school.getPlanId());
            gone.setDeletedAt(java.time.Instant.now());
            deletedSchoolRepository.save(gone);
            schoolRepository.delete(school);
            return ResponseEntity.noContent().build();
        }).orElse(ResponseEntity.notFound().build());
    }
}
