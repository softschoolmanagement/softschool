package com.softschool.backend.controller;

import com.softschool.backend.service.SubjectSets;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.softschool.backend.model.SchoolSettings;
import com.softschool.backend.model.Student;
import com.softschool.backend.repository.SchoolRepository;
import com.softschool.backend.repository.SchoolSettingsRepository;
import com.softschool.backend.repository.StudentRepository;
import com.softschool.backend.service.PlanEnforcementService;
import com.softschool.backend.service.SocialLinks;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * REST controller backing the Settings page (settings.html / settings.js).
 * Every route is scoped to a single school via {schoolId} in the path
 * (School.schoolId, e.g. "SS_77_12") — settings are no longer a single
 * global row.
 *
 *   GET   /api/settings/{schoolId}         -> load everything (School Info tab wires all fields at once)
 *   PUT   /api/settings/{schoolId}         -> "Save All" button (school info + classes + late fee + pay variables)
 *   PUT   /api/settings/{schoolId}/timing  -> "Save" button (Attendance Setting tab: auto-save times + daily absent notice, saved separately)
 *   PUT   /api/settings/{schoolId}/language-> admin portal language ("en" | "ur"), saved on its own so the
 *                                             Settings page can apply it the moment it is picked
 *   PUT   /api/settings/{schoolId}/portals -> Settings > Portals (Accountant, Receptionist ...): the pages
 *                                             and features each portal may use, saved on its own
 *   GET   /api/settings/{schoolId}/classes -> just the class fee structure grid
 *   POST  /api/settings/{schoolId}/reset   -> "Reset" button (restores defaults for that school)
 *
 * NOTE: settings.js on the frontend needs to be updated to include the
 * logged-in school's schoolId in these URLs (it's already available from
 * the login/registration flow — see School.schoolId in School.java).
 */
@RestController
@RequestMapping("/api/settings")
public class SchoolSettingsController {

    // ── New Admission field configuration (validation limits) ──
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int  MAX_ADMISSION_CONFIG_CHARS = 200_000;
    private static final int  MAX_CUSTOM_FIELDS   = 50;
    private static final int  MAX_CATEGORIES      = 15;
    private static final java.util.regex.Pattern CATEGORY_ID = java.util.regex.Pattern.compile("^cat_[a-z0-9_]{1,40}$");
    private static final int  MAX_DROPDOWN_OPTIONS = 50;
    private static final int  MAX_LABEL_LEN  = 60;
    private static final Pattern CUSTOM_KEY = Pattern.compile("^custom_[a-z0-9_]{1,50}$");
    private static final Pattern OPTIONAL_KEYS = Pattern.compile("^[A-Za-z0-9_,]{0,1000}$");
    private static final Set<String> FIELD_TYPES = Set.of(
            "string", "char", "text", "number", "decimal", "boolean", "date", "email", "phone", "dropdown");
    // Keys of the built-in New Admission fields (same list as ADMISSION_FIELD_GROUPS in settings.js).
    private static final Set<String> BUILTIN_ADMISSION_KEYS = Set.of(
            "admissionDate", "studentClass", "section",
            "fullName", "gender", "dob", "studentBform", "orphanStatus",
            "guardianName", "guardianRole", "guardianCnic",
            "phone1", "phone2", "permanentAddress", "mailingAddress",
            // Fee fields: a school can rename them or hide the ones it does not charge.
            "standardFee", "admissionFee", "transportFee", "arrears",
            "tuitionDiscount", "transportDiscount", "siblingDiscount", "netPayable");

    // ── Portals (Settings > Portals): same limits as settings.js and local-api.js ──
    private static final int MAX_PORTAL_CONFIG_CHARS = 100_000;
    private static final int MAX_PORTALS            = 50;
    private static final int MAX_PORTAL_NAME_LEN    = 40;
    private static final int MAX_PORTAL_PAGES       = 30;
    private static final int MAX_PORTAL_FEATURES    = 40;
    private static final Pattern PORTAL_ID  = Pattern.compile("^prt_[a-z0-9]{4,40}$");
    private static final Pattern PORTAL_KEY = Pattern.compile("^[a-z][A-Za-z0-9]{0,39}$");

    private final SchoolSettingsRepository repository;
    private final StudentRepository studentRepository;
    private final PlanEnforcementService planEnforcementService;
    private final SchoolRepository schoolRepository;

    @Autowired
    public SchoolSettingsController(
            SchoolSettingsRepository repository,
            StudentRepository studentRepository,
            PlanEnforcementService planEnforcementService,
            SchoolRepository schoolRepository) {
        this.schoolRepository = schoolRepository;
        this.repository = repository;
        this.studentRepository = studentRepository;
        this.planEnforcementService = planEnforcementService;
    }

    /** GET /api/settings/{schoolId} — returns that school's settings row, creating defaults if none exist yet. */
    @GetMapping("/{schoolId}")
    public ResponseEntity<SchoolSettings> getSettings(@PathVariable String schoolId) {
        SchoolSettings settings = repository.findBySchoolId(schoolId)
                .orElseGet(() -> {
                    SchoolSettings fresh = new SchoolSettings();
                    fresh.setSchoolId(schoolId);
                    return repository.save(fresh);
                });
        return ResponseEntity.ok(settings);
    }

    /**
     * PUT /api/settings/{schoolId} — "Save All": school info, class fee structure
     * (+ sections), late fee rules and global pay variables, for this school.
     */
    /** Whether the admin has set a default teacher password (the password itself is never returned). */
    @GetMapping("/{schoolId}/teacher-password")
    public ResponseEntity<?> teacherPasswordStatus(@PathVariable String schoolId) {
        boolean set = repository.findBySchoolId(schoolId)
                .map(s -> s.getTeacherPasswordHash() != null && !s.getTeacherPasswordHash().isEmpty())
                .orElse(false);
        return ResponseEntity.ok(Collections.singletonMap("set", set));
    }

    /** Admin sets / changes the default password that teachers use to sign in to the Teacher Portal. */
    @PutMapping("/{schoolId}/teacher-password")
    public ResponseEntity<?> setTeacherPassword(@PathVariable String schoolId,
                                                @RequestBody Map<String, String> body) {
        planEnforcementService.requireFeature(schoolId, PlanEnforcementService.FEATURE_SETTINGS);
        String password = body == null ? null : body.get("password");
        if (password == null || password.length() < 6) {
            return ResponseEntity.badRequest()
                    .body(Collections.singletonMap("error", "Password must be at least 6 characters."));
        }
        SchoolSettings settings = repository.findBySchoolId(schoolId).orElseGet(() -> {
            SchoolSettings fresh = new SchoolSettings();
            fresh.setSchoolId(schoolId);
            return fresh;
        });
        settings.setTeacherPasswordHash(com.softschool.backend.security.PasswordHashUtil.hash(password));
        repository.save(settings);
        return ResponseEntity.ok(Collections.singletonMap("message", "Default teacher password saved."));
    }

    @Transactional
    @PutMapping("/{schoolId}")
    public ResponseEntity<SchoolSettings> saveAll(@PathVariable String schoolId, @RequestBody SchoolSettings incoming) {
        // "Admin Settings" is itself a lockable feature in access-control.js —
        // previously only the nav link was hidden client-side (Security
        // Audit #2).
        planEnforcementService.requireFeature(schoolId, PlanEnforcementService.FEATURE_SETTINGS);
        SchoolSettings settings = repository.findBySchoolId(schoolId).orElseGet(SchoolSettings::new);
        settings.setSchoolId(schoolId);

        /*
         * Class fees are the standard fee profile for every student in that
         * class. Keep the old values before replacing the settings collection
         * so a fee edit can be applied to existing student rows as part of the
         * same transaction.
         *
         * This intentionally does not touch generated voucher records. Finance
         * stores a voucher snapshot for each generated month; the finance page
         * uses that snapshot for an already-generated month and reads the
         * student's new standardFee when the next month is generated.
         */
        Map<String, Double> previousFees = classFeeMap(settings.getClasses());
        List<SchoolSettings.ClassFee> incomingClasses =
                incoming.getClasses() == null
                        ? Collections.emptyList()
                        : incoming.getClasses();

        // School info
        // School name is optional in Settings. If it is left blank, keep the
        // name already stored, else fall back to the name the super admin gave
        // the school, so documents never print an empty heading.
        String incomingName = incoming.getSchoolName() == null ? "" : incoming.getSchoolName().trim();
        if (incomingName.isEmpty()) {
            String existing = settings.getSchoolName();
            if (existing != null && !existing.isBlank()) {
                incomingName = existing;
            } else {
                incomingName = schoolRepository.findBySchoolId(schoolId)
                        .map(com.softschool.backend.model.School::getName).orElse(null);
            }
        }
        settings.setSchoolName(incomingName);
        settings.setSchoolAddress(incoming.getSchoolAddress());
        settings.setSchoolPhone(incoming.getSchoolPhone());
        settings.setSchoolPhoneAlt(incoming.getSchoolPhoneAlt());
        settings.setSchoolEmail(incoming.getSchoolEmail());
        settings.setSchoolWebsite(incoming.getSchoolWebsite());
        settings.setSchoolPrincipal(incoming.getSchoolPrincipal());
        settings.setSchoolRegNo(incoming.getSchoolRegNo());

        // Social media links: only written when the request carries them (an older app build
        // cannot blank them out). "" clears a link.
        try {
            if (incoming.getSocialFacebook() != null)  settings.setSocialFacebook(SocialLinks.clean(incoming.getSocialFacebook(), SocialLinks.FACEBOOK));
            if (incoming.getSocialInstagram() != null) settings.setSocialInstagram(SocialLinks.clean(incoming.getSocialInstagram(), SocialLinks.INSTAGRAM));
            if (incoming.getSocialYoutube() != null)   settings.setSocialYoutube(SocialLinks.clean(incoming.getSocialYoutube(), SocialLinks.YOUTUBE));
            if (incoming.getSocialTiktok() != null)    settings.setSocialTiktok(SocialLinks.clean(incoming.getSocialTiktok(), SocialLinks.TIKTOK));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().build();
        }

        // Late fee
        settings.setLateFeeEnabled(incoming.getLateFeeEnabled());
        settings.setLateFeeDeadlineDay(incoming.getLateFeeDeadlineDay());
        settings.setLateFeeType(incoming.getLateFeeType());
        settings.setLateFeeAmount(incoming.getLateFeeAmount());
        settings.setLateFeeGrace(incoming.getLateFeeGrace());
        if (incoming.getLateFeeRepeatEnabled() != null) settings.setLateFeeRepeatEnabled(incoming.getLateFeeRepeatEnabled());
        if (incoming.getLateFeeIntervalDays() != null && incoming.getLateFeeIntervalDays() > 0) settings.setLateFeeIntervalDays(incoming.getLateFeeIntervalDays());
        if (incoming.getBillingCutoffDay() != null && incoming.getBillingCutoffDay() >= 0 && incoming.getBillingCutoffDay() <= 31) settings.setBillingCutoffDay(incoming.getBillingCutoffDay());

        // Voucher printing: only written when the request carries them (an older client
        // cannot blank them out). Copies 1-4; pages 1..copies.
        if (incoming.getVoucherCopies() != null && incoming.getVoucherCopies() >= 1 && incoming.getVoucherCopies() <= 4) {
            settings.setVoucherCopies(incoming.getVoucherCopies());
        }
        if (incoming.getVoucherPages() != null && incoming.getVoucherPages() >= 1) {
            int copies = settings.getVoucherCopies() != null ? settings.getVoucherCopies() : 2;
            settings.setVoucherPages(Math.min(incoming.getVoucherPages(), copies));
        }
        // Sibling payments: only written when the request carries it.
        if (incoming.getSiblingCombinedPay() != null) settings.setSiblingCombinedPay(incoming.getSiblingCombinedPay());

        // Copy names and the student details shown on the voucher (JSON, checked below).
        if (incoming.getVoucherCopyNames() != null && !incoming.getVoucherCopyNames().isBlank()) {
            try {
                settings.setVoucherCopyNames(validateVoucherCopyNames(incoming.getVoucherCopyNames()));
            } catch (IllegalArgumentException e) {
                return ResponseEntity.badRequest().build();
            }
        }
        if (incoming.getVoucherStudentFields() != null && !incoming.getVoucherStudentFields().isBlank()) {
            try {
                settings.setVoucherStudentFields(validateVoucherStudentFields(incoming.getVoucherStudentFields()));
            } catch (IllegalArgumentException e) {
                return ResponseEntity.badRequest().build();
            }
        }

        if (incoming.getVoucherTwoPerPage() != null) settings.setVoucherTwoPerPage(incoming.getVoucherTwoPerPage());

        // Voucher paper: only written when the request carries it.
        if (incoming.getVoucherPaper() != null) {
            if (!VOUCHER_PAPERS.contains(incoming.getVoucherPaper())) return ResponseEntity.badRequest().build();
            settings.setVoucherPaper(incoming.getVoucherPaper());
        }
        // Receipt paper: same rule and same choices.
        if (incoming.getReceiptPaperStudent() != null) {
            if (!VOUCHER_PAPERS.contains(incoming.getReceiptPaperStudent())) return ResponseEntity.badRequest().build();
            settings.setReceiptPaperStudent(incoming.getReceiptPaperStudent());
        }
        if (incoming.getReceiptPaperStaff() != null) {
            if (!VOUCHER_PAPERS.contains(incoming.getReceiptPaperStaff())) return ResponseEntity.badRequest().build();
            settings.setReceiptPaperStaff(incoming.getReceiptPaperStaff());
        }

        // Voucher print order: only written when the request carries it.
        if (incoming.getVoucherSortBy() != null) {
            String sortBy = incoming.getVoucherSortBy().trim();
            if (!VOUCHER_SORT_KEY.matcher(sortBy).matches()) return ResponseEntity.badRequest().build();
            settings.setVoucherSortBy(sortBy);
        }
        if (incoming.getVoucherSortClassWise() != null) settings.setVoucherSortClassWise(incoming.getVoucherSortClassWise());

        // Payment QR code on vouchers: only written when the request carries it. "" removes the image.
        if (incoming.getVoucherQrImage() != null) {
            String qr = incoming.getVoucherQrImage().trim();
            if (!isVoucherQrImage(qr)) return ResponseEntity.badRequest().build();
            settings.setVoucherQrImage(qr);
        }
        if (incoming.getVoucherQrEnabled() != null) settings.setVoucherQrEnabled(incoming.getVoucherQrEnabled());

        // New Admission form: mandatory switches + field edits.
        // Only written when the request carries them, so an older client (or a replayed
        // offline row) that does not know about these columns cannot blank them out.
        if (incoming.getAdmissionOptionalFields() != null) {
            String optional = incoming.getAdmissionOptionalFields().trim();
            if (!OPTIONAL_KEYS.matcher(optional).matches()) {
                return ResponseEntity.badRequest().build();
            }
            settings.setAdmissionOptionalFields(optional);
        }
        if (incoming.getAdmissionFieldConfig() != null && !incoming.getAdmissionFieldConfig().isBlank()) {
            try {
                settings.setAdmissionFieldConfig(validateAdmissionFieldConfig(incoming.getAdmissionFieldConfig()));
            } catch (IllegalArgumentException e) {
                return ResponseEntity.badRequest().build();
            }
        }

        // Portals: only written when the request carries them. The Settings page saves
        // portals through /portals; this path is for the hybrid (offline) upload, which
        // sends the whole settings row, including portals made while offline.
        if (incoming.getPortalConfig() != null && !incoming.getPortalConfig().isBlank()) {
            try {
                settings.setPortalConfig(validatePortalConfig(incoming.getPortalConfig()));
            } catch (IllegalArgumentException e) {
                return ResponseEntity.badRequest().build();
            }
        }

        // Subject sets: only written when the request carries them.
        if (incoming.getSubjectSetConfig() != null && !incoming.getSubjectSetConfig().isBlank()) {
            try {
                settings.setSubjectSetConfig(SubjectSets.clean(incoming.getSubjectSetConfig()));
            } catch (IllegalArgumentException e) {
                return ResponseEntity.badRequest().build();
            }
        }

        // Admin portal language.
        // Only written when the request actually carries a supported value: an older
        // app build, or the hybrid upload replaying a row saved before this column
        // existed, sends no language, and must not quietly reset an Urdu portal to
        // English. The Settings page sends it on every save, so the normal path does
        // set it here.
        if (incoming.isLanguageProvided()) {
            settings.setLanguage(incoming.getLanguage());
        }

        // Pay variables
        settings.setPayPenaltyType(incoming.getPayPenaltyType());
        settings.setPayPenaltyValue(incoming.getPayPenaltyValue());
        settings.setPayBonus(incoming.getPayBonus());

        // A client that does not send subjectSet must not wipe it: null keeps the
        // class's current set, "" removes it.
        Map<String, String> previousSets = new HashMap<>();
        for (SchoolSettings.ClassFee old : settings.getClasses()) {
            if (old != null && old.getSubjectSet() != null) previousSets.put(normalize(old.getClassName()), old.getSubjectSet());
        }
        for (SchoolSettings.ClassFee row : incomingClasses) {
            if (row == null) continue;
            if (row.getSubjectSet() == null) row.setSubjectSet(previousSets.get(normalize(row.getClassName())));
            else if (row.getSubjectSet().isBlank()) row.setSubjectSet(null);
        }

        // Classes (replace entire list, mirrors frontend's saveAll() rebuild)
        settings.setClasses(incomingClasses);

        syncExistingStudentFees(schoolId, previousFees, incomingClasses);

        return ResponseEntity.ok(repository.save(settings));
    }

    /**
     * Applies changed standard fees to all existing student records in the
     * matching class. Discounts and other financial fields are preserved, but
     * netPayable is recalculated because it is the student's first-month
     * payable amount:
     *
     * standard fee + admission fee + transport fee + arrears
     * - tuition discount - transport discount - sibling discount
     *
     * Matching is case-insensitive and whitespace-tolerant so a harmless
     * capitalization difference in Settings cannot leave students stale.
     */
    private void syncExistingStudentFees(
            String schoolId,
            Map<String, Double> previousFees,
            List<SchoolSettings.ClassFee> incomingClasses) {
        Map<String, Double> changedFees = new HashMap<>();

        for (SchoolSettings.ClassFee classFee : incomingClasses) {
            if (classFee == null || isBlank(classFee.getClassName())) {
                continue;
            }

            String classKey = normalize(classFee.getClassName());
            double newFee = safeAmount(classFee.getFee());
            Double oldFee = previousFees.get(classKey);

            // A newly-added class can still have existing imported students,
            // so it is treated as a fee change from the implicit zero value.
            if (oldFee == null || Double.compare(oldFee, newFee) != 0) {
                changedFees.put(classKey, newFee);
            }
        }

        if (changedFees.isEmpty()) {
            return;
        }

        List<Student> students = studentRepository.findBySchoolId(schoolId);
        boolean changed = false;

        for (Student student : students) {
            if (student == null || isBlank(student.getStudentClass())) {
                continue;
            }

            Double newFee = changedFees.get(normalize(student.getStudentClass()));
            if (newFee == null
                    || (student.getStandardFee() != null
                        && Double.compare(student.getStandardFee(), newFee) == 0)) {
                continue;
            }

            student.setStandardFee(newFee);
            student.setNetPayable(calculateFirstMonthNetPayable(student, newFee));
            changed = true;
        }

        if (changed) {
            studentRepository.saveAll(students);
        }
    }

    private Map<String, Double> classFeeMap(List<SchoolSettings.ClassFee> classes) {
        Map<String, Double> fees = new HashMap<>();
        if (classes == null) {
            return fees;
        }

        for (SchoolSettings.ClassFee classFee : classes) {
            if (classFee != null && !isBlank(classFee.getClassName())) {
                fees.put(normalize(classFee.getClassName()), safeAmount(classFee.getFee()));
            }
        }
        return fees;
    }

    private double calculateFirstMonthNetPayable(Student student, double standardFee) {
        return Math.max(
                0,
                standardFee
                        + safeAmount(student.getAdmissionFee())
                        + safeAmount(student.getTransportFee())
                        + Math.max(0D, safeAmount(student.getArrears()))
                        - safeAmount(student.getTuitionDiscount())
                        - safeAmount(student.getTransportDiscount())
                        - safeAmount(student.getSiblingDiscount()));
    }

    private double safeAmount(Double value) {
        return value == null ? 0D : value;
    }

    private String normalize(String value) {
        return value == null ? "" : value.trim().toLowerCase();
    }

    private boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }

    /** PUT /api/settings/{schoolId}/timing — "Save Timings" on the Attendance Timing tab. */
    @PutMapping("/{schoolId}/timing")
    public ResponseEntity<SchoolSettings> saveTiming(@PathVariable String schoolId, @RequestBody SchoolSettings incoming) {
        planEnforcementService.requireFeature(schoolId, PlanEnforcementService.FEATURE_SETTINGS);
        SchoolSettings settings = repository.findBySchoolId(schoolId).orElseGet(SchoolSettings::new);
        settings.setSchoolId(schoolId);

        // Auto attendance locked by the super admin: the saved times are kept but cannot be changed.
        if (!planEnforcementService.isLocked(schoolId, PlanEnforcementService.FEATURE_AUTO_ATTENDANCE)) {
            settings.setAutosave1Hour(incoming.getAutosave1Hour());
            settings.setAutosave1Minute(incoming.getAutosave1Minute());
            settings.setAutosave1Meridiem(incoming.getAutosave1Meridiem());
            settings.setAutosave1Enabled(incoming.getAutosave1Enabled());

            settings.setAutosave2Hour(incoming.getAutosave2Hour());
            settings.setAutosave2Minute(incoming.getAutosave2Minute());
            settings.setAutosave2Meridiem(incoming.getAutosave2Meridiem());
            settings.setAutosave2Enabled(incoming.getAutosave2Enabled());
        }

        // "Attendance Setting" tab: daily absent notice to parents
        settings.setDailyAbsentNotify(incoming.getDailyAbsentNotify());

        return ResponseEntity.ok(repository.save(settings));
    }

    /**
     * PUT /api/settings/{schoolId}/language — the admin portal's language.
     *
     * Its own route rather than part of "Save All" for two reasons: the Settings page
     * applies the language the moment it is picked, so it must not also push whatever
     * half-edited values are sitting in the other tabs; and a save this small should
     * not be able to fail because an unrelated field is invalid.
     *
     * Body: { "language": "en" } or { "language": "ur" }
     *
     * Deliberately NOT behind requireFeature(FEATURE_SETTINGS): reading the portal in
     * your own language is not a paid feature, and a school whose plan has settings
     * locked still has to be able to use the app. Add the check here if you would
     * rather it followed the rest of the Settings page.
     */
    @PutMapping("/{schoolId}/language")
    public ResponseEntity<?> saveLanguage(@PathVariable String schoolId,
                                          @RequestBody Map<String, String> body) {
        String language = body == null ? null : body.get("language");
        if (!SchoolSettings.isSupportedLanguage(language)) {
            return ResponseEntity.badRequest()
                    .body(Collections.singletonMap("error", "Language must be \"en\" or \"ur\"."));
        }
        SchoolSettings settings = repository.findBySchoolId(schoolId).orElseGet(() -> {
            SchoolSettings fresh = new SchoolSettings();
            fresh.setSchoolId(schoolId);
            return fresh;
        });
        settings.setSchoolId(schoolId);
        settings.setLanguage(language);
        return ResponseEntity.ok(repository.save(settings));
    }

    /**
     * PUT /api/settings/{schoolId}/portals — Settings > Portals.
     *
     * Body: { "config": "{\"version\":1,\"portals\":[ ... ]}" } — the whole list of portals,
     * so creating, editing and deleting a portal are all the same save. Its own route so
     * saving a portal never pushes half-edited values from the other tabs.
     * Returns the full settings row, like /timing.
     */
    @PutMapping("/{schoolId}/portals")
    public ResponseEntity<?> savePortals(@PathVariable String schoolId,
                                         @RequestBody Map<String, String> body) {
        planEnforcementService.requireFeature(schoolId, PlanEnforcementService.FEATURE_SETTINGS);
        String raw = body == null ? null : body.get("config");
        if (raw == null || raw.isBlank()) {
            return ResponseEntity.badRequest()
                    .body(Collections.singletonMap("error", "config is required."));
        }
        String clean;
        try {
            clean = validatePortalConfig(raw);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Collections.singletonMap("error", e.getMessage()));
        }
        SchoolSettings settings = repository.findBySchoolId(schoolId).orElseGet(() -> {
            SchoolSettings fresh = new SchoolSettings();
            fresh.setSchoolId(schoolId);
            return fresh;
        });
        settings.setSchoolId(schoolId);
        settings.setPortalConfig(clean);
        return ResponseEntity.ok(repository.save(settings));
    }

    /**
     * Checks the portal JSON and returns it re-serialized with only the known fields.
     * Page and feature keys are checked by shape, not against a fixed list, so a newer
     * frontend can offer a new page without a server release. Throws
     * IllegalArgumentException with a readable message when it is wrong.
     */
    private String validatePortalConfig(String raw) {
        if (raw.length() > MAX_PORTAL_CONFIG_CHARS) {
            throw new IllegalArgumentException("Portal configuration is too large.");
        }
        JsonNode root;
        try {
            root = JSON.readTree(raw);
        } catch (Exception e) {
            throw new IllegalArgumentException("Portal configuration is not valid JSON.");
        }
        if (root == null || !root.isObject() || !root.path("portals").isArray()) {
            throw new IllegalArgumentException("Portal configuration must be an object with a portals list.");
        }
        JsonNode portals = root.get("portals");
        if (portals.size() > MAX_PORTALS) {
            throw new IllegalArgumentException("At most " + MAX_PORTALS + " portals are allowed.");
        }
        com.fasterxml.jackson.databind.node.ObjectNode out = JSON.createObjectNode();
        out.put("version", 1);
        com.fasterxml.jackson.databind.node.ArrayNode outList = out.putArray("portals");
        java.util.HashSet<String> ids = new java.util.HashSet<>();
        java.util.HashSet<String> names = new java.util.HashSet<>();
        for (JsonNode p : portals) {
            if (!p.isObject()) throw new IllegalArgumentException("Invalid portal.");
            String id = p.path("id").asText("");
            if (!PORTAL_ID.matcher(id).matches() || !ids.add(id)) {
                throw new IllegalArgumentException("Invalid or duplicate portal id.");
            }
            String name = p.path("name").asText("").replaceAll("\\s+", " ").trim();
            if (name.isEmpty() || name.length() > MAX_PORTAL_NAME_LEN) {
                throw new IllegalArgumentException("Portal name must be 1-" + MAX_PORTAL_NAME_LEN + " characters.");
            }
            if (!names.add(name.toLowerCase())) {
                throw new IllegalArgumentException("Two portals have the same name.");
            }
            JsonNode pages = p.get("pages");
            if (pages == null || !pages.isObject() || pages.size() < 1 || pages.size() > MAX_PORTAL_PAGES) {
                throw new IllegalArgumentException("A portal needs 1-" + MAX_PORTAL_PAGES + " pages.");
            }
            com.fasterxml.jackson.databind.node.ObjectNode item = outList.addObject();
            item.put("id", id);
            item.put("name", name);
            com.fasterxml.jackson.databind.node.ObjectNode outPages = item.putObject("pages");
            Iterator<Map.Entry<String, JsonNode>> it = pages.fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> e = it.next();
                JsonNode features = e.getValue();
                if (!PORTAL_KEY.matcher(e.getKey()).matches() || features == null || !features.isArray()
                        || features.size() < 1 || features.size() > MAX_PORTAL_FEATURES) {
                    throw new IllegalArgumentException("Each page needs 1-" + MAX_PORTAL_FEATURES + " features.");
                }
                java.util.LinkedHashSet<String> unique = new java.util.LinkedHashSet<>();
                for (JsonNode f : features) {
                    if (!f.isTextual() || !PORTAL_KEY.matcher(f.asText()).matches()) {
                        throw new IllegalArgumentException("Invalid feature key.");
                    }
                    unique.add(f.asText());
                }
                com.fasterxml.jackson.databind.node.ArrayNode outFeatures = outPages.putArray(e.getKey());
                unique.forEach(outFeatures::add);
            }
            for (String stamp : new String[] { "createdAt", "updatedAt" }) {
                JsonNode v = p.get(stamp);
                if (v != null && v.isTextual() && v.asText().length() <= 40) item.put(stamp, v.asText());
            }
        }
        try {
            return JSON.writeValueAsString(out);
        } catch (Exception e) {
            throw new IllegalArgumentException("Portal configuration could not be saved.");
        }
    }

    /**
     * PUT /api/settings/{schoolId}/admission-fields — the New Admission form's field edits
     * (renamed/retyped built-in fields, custom fields incl. dropdown options, deleted fields).
     *
     * Its own route so the Settings page can store an edit the moment it is applied,
     * without pushing half-edited values from other tabs (same idea as /language).
     *
     * Body: { "config": "<JSON text, see SchoolSettings.admissionFieldConfig>",
     *         "optionalFields": "<comma list of built-in keys switched to optional>" }
     * "optionalFields" is optional; when present it is stored together with the config in
     * the same save, so the Student Management "Edit Admission Form" editor never leaves
     * the field list and the mandatory switches out of step.
     * Returns the full settings row, like /timing.
     */
    @PutMapping("/{schoolId}/admission-fields")
    public ResponseEntity<?> saveAdmissionFields(@PathVariable String schoolId,
                                                 @RequestBody Map<String, String> body) {
        planEnforcementService.requireFeature(schoolId, PlanEnforcementService.FEATURE_SETTINGS);
        String raw = body == null ? null : body.get("config");
        if (raw == null || raw.isBlank()) {
            return ResponseEntity.badRequest()
                    .body(Collections.singletonMap("error", "config is required."));
        }
        String clean;
        try {
            clean = validateAdmissionFieldConfig(raw);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Collections.singletonMap("error", e.getMessage()));
        }
        SchoolSettings settings = repository.findBySchoolId(schoolId).orElseGet(() -> {
            SchoolSettings fresh = new SchoolSettings();
            fresh.setSchoolId(schoolId);
            return fresh;
        });
        String optionalRaw = body.get("optionalFields");
        if (optionalRaw != null) {
            String optional = optionalRaw.trim();
            if (!OPTIONAL_KEYS.matcher(optional).matches()) {
                return ResponseEntity.badRequest()
                        .body(Collections.singletonMap("error", "optionalFields is not a valid key list."));
            }
            settings.setAdmissionOptionalFields(optional);
        }
        settings.setSchoolId(schoolId);
        settings.setAdmissionFieldConfig(clean);
        return ResponseEntity.ok(repository.save(settings));
    }

    /**
     * Checks the shape and limits of the admission-field JSON and returns it re-serialized
     * compactly. Throws IllegalArgumentException with a readable message when it is wrong.
     * The frontend validates the same rules; this is the guard against a hand-made request.
     */
    // A built-in Student field name, or one of the school's own admission-form fields (custom_…).
    private static final Pattern VOUCHER_FIELD_KEY = Pattern.compile("^([A-Za-z][A-Za-z0-9]{0,39}|custom_[a-z0-9_]{1,50})$");

    private static final List<String> VOUCHER_PAPERS = List.of("a4", "thermal80", "thermal58");
    private static final Pattern VOUCHER_SORT_KEY = Pattern.compile("^(random|regNo|rollNo|custom_[a-z0-9_]{1,50})$");

    // The Settings page shrinks the picture to about 10-60 KB before sending it.
    private static final int VOUCHER_QR_MAX_CHARS = 400_000;

    /** "" (no image) or a small PNG/JPEG data URI holding nothing but base64: it is printed into an img tag. */
    static boolean isVoucherQrImage(String v) {
        if (v.isEmpty()) return true;
        if (v.length() > VOUCHER_QR_MAX_CHARS) return false;
        String data;
        if (v.startsWith("data:image/png;base64,")) data = v.substring("data:image/png;base64,".length());
        else if (v.startsWith("data:image/jpeg;base64,")) data = v.substring("data:image/jpeg;base64,".length());
        else return false;
        try {
            return java.util.Base64.getDecoder().decode(data).length > 0;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /** ["Student Copy", ...] — 1 to 4 names, each 1-40 characters. Returns it re-serialised. */
    private String validateVoucherCopyNames(String raw) {
        try {
            JsonNode node = JSON.readTree(raw);
            if (node == null || !node.isArray() || node.size() < 1 || node.size() > 4) throw new IllegalArgumentException("copy names");
            for (JsonNode n : node) {
                if (!n.isTextual()) throw new IllegalArgumentException("copy name");
                String v = n.asText().trim();
                if (v.isEmpty() || v.length() > 40) throw new IllegalArgumentException("copy name length");
            }
            return JSON.writeValueAsString(node);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("copy names json");
        }
    }

    /** [{"key":"regNo","label":"Student ID"}, ...] — up to 16 entries; key is a field name,
     *  label 1-40 characters. Returns it re-serialised. */
    private String validateVoucherStudentFields(String raw) {
        try {
            JsonNode node = JSON.readTree(raw);
            if (node == null || !node.isArray() || node.size() > 16) throw new IllegalArgumentException("student fields");
            for (JsonNode n : node) {
                if (!n.isObject() || !n.path("key").isTextual() || !n.path("label").isTextual()) throw new IllegalArgumentException("student field");
                if (!VOUCHER_FIELD_KEY.matcher(n.path("key").asText()).matches()) throw new IllegalArgumentException("student field key");
                String label = n.path("label").asText().trim();
                if (label.isEmpty() || label.length() > 40) throw new IllegalArgumentException("student field label");
            }
            return JSON.writeValueAsString(node);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("student fields json");
        }
    }

    private String validateAdmissionFieldConfig(String raw) {
        if (raw.length() > MAX_ADMISSION_CONFIG_CHARS) {
            throw new IllegalArgumentException("Admission field configuration is too large.");
        }
        JsonNode root;
        try {
            root = JSON.readTree(raw);
        } catch (Exception e) {
            throw new IllegalArgumentException("Admission field configuration is not valid JSON.");
        }
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("Admission field configuration must be a JSON object.");
        }

        JsonNode overrides = root.get("overrides");
        if (overrides != null && !overrides.isNull()) {
            if (!overrides.isObject()) throw new IllegalArgumentException("overrides must be an object.");
            Iterator<Map.Entry<String, JsonNode>> it = overrides.fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> e = it.next();
                if (!BUILTIN_ADMISSION_KEYS.contains(e.getKey())) {
                    throw new IllegalArgumentException("Unknown field key: " + e.getKey());
                }
                checkFieldNode(e.getValue(), false);
            }
        }

        JsonNode custom = root.get("custom");
        if (custom != null && !custom.isNull()) {
            if (!custom.isArray()) throw new IllegalArgumentException("custom must be an array.");
            if (custom.size() > MAX_CUSTOM_FIELDS) {
                throw new IllegalArgumentException("At most " + MAX_CUSTOM_FIELDS + " custom fields are allowed.");
            }
            java.util.HashSet<String> seen = new java.util.HashSet<>();
            for (JsonNode f : custom) {
                String key = f.path("key").asText("");
                if (!CUSTOM_KEY.matcher(key).matches() || !seen.add(key)) {
                    throw new IllegalArgumentException("Invalid or duplicate custom field key.");
                }
                checkFieldNode(f, true);
            }
        }

        JsonNode categories = root.get("categories");
        if (categories != null && !categories.isNull()) {
            if (!categories.isArray()) throw new IllegalArgumentException("categories must be an array.");
            if (categories.size() > MAX_CATEGORIES) {
                throw new IllegalArgumentException("At most " + MAX_CATEGORIES + " categories are allowed.");
            }
            java.util.HashSet<String> seenCat = new java.util.HashSet<>();
            for (JsonNode c : categories) {
                String id = c.path("id").asText("");
                String title = c.path("title").asText("");
                if (!CATEGORY_ID.matcher(id).matches() || !seenCat.add(id)
                        || title.isBlank() || title.length() > 40) {
                    throw new IllegalArgumentException("Invalid category (name 1-40 characters, unique).");
                }
            }
        }

        JsonNode feeModes = root.get("feeModes");
        if (feeModes != null && !feeModes.isNull()) {
            if (!feeModes.isObject()) throw new IllegalArgumentException("feeModes must be an object.");
            Iterator<Map.Entry<String, JsonNode>> fm = feeModes.fields();
            while (fm.hasNext()) {
                Map.Entry<String, JsonNode> e = fm.next();
                boolean knownKey = "standardFee".equals(e.getKey()) || "netPayable".equals(e.getKey());
                boolean knownMode = e.getValue().isTextual()
                        && ("auto".equals(e.getValue().asText()) || "manual".equals(e.getValue().asText()));
                if (!knownKey || !knownMode) throw new IllegalArgumentException("Invalid fee field mode.");
            }
        }

        // Registration number / roll number: generated by the software ("auto", the
        // default when missing) or typed by whoever fills the admission form ("manual").
        // Chosen separately for each, in Edit Admission Form -> "Registration & Roll Numbers".
        JsonNode idModes = root.get("idModes");
        if (idModes != null && !idModes.isNull()) {
            if (!idModes.isObject()) throw new IllegalArgumentException("idModes must be an object.");
            Iterator<Map.Entry<String, JsonNode>> im = idModes.fields();
            while (im.hasNext()) {
                Map.Entry<String, JsonNode> e = im.next();
                boolean knownKey = "regNo".equals(e.getKey()) || "rollNo".equals(e.getKey());
                boolean knownMode = e.getValue().isTextual()
                        && ("auto".equals(e.getValue().asText()) || "manual".equals(e.getValue().asText()));
                if (!knownKey || !knownMode) throw new IllegalArgumentException("Invalid registration / roll number mode.");
            }
        }

        // Roll number auto increment (pre-fill: last added student's roll number + 1).
        // The roll number is always a whole number; this only applies when it is typed by hand.
        JsonNode rollAutoInc = root.get("rollAutoIncrement");
        if (rollAutoInc != null && !rollAutoInc.isNull() && !rollAutoInc.isBoolean()) {
            throw new IllegalArgumentException("rollAutoIncrement must be true or false.");
        }

        // "How to detect siblings": built-in keys (SiblingLinkService.MATCH_BUILTINS) or custom_* keys.
        JsonNode siblingMatch = root.get("siblingMatch");
        if (siblingMatch != null && !siblingMatch.isNull()) {
            if (!siblingMatch.isArray()) throw new IllegalArgumentException("siblingMatch must be an array.");
            if (siblingMatch.size() > com.softschool.backend.service.SiblingLinkService.MAX_MATCH_FIELDS) {
                throw new IllegalArgumentException("At most "
                        + com.softschool.backend.service.SiblingLinkService.MAX_MATCH_FIELDS
                        + " fields can be used to detect siblings.");
            }
            for (JsonNode k : siblingMatch) {
                String key = k.isTextual() ? k.asText() : "";
                if (!com.softschool.backend.service.SiblingLinkService.MATCH_BUILTINS.contains(key)
                        && !CUSTOM_KEY.matcher(key).matches()) {
                    throw new IllegalArgumentException("Unknown sibling detection field: " + key);
                }
            }
        }

        JsonNode deleted = root.get("deleted");
        if (deleted != null && !deleted.isNull()) {
            if (!deleted.isArray()) throw new IllegalArgumentException("deleted must be an array.");
            for (JsonNode k : deleted) {
                if (!k.isTextual() || !BUILTIN_ADMISSION_KEYS.contains(k.asText())) {
                    throw new IllegalArgumentException("Unknown deleted field key.");
                }
            }
        }

        try {
            return JSON.writeValueAsString(root);
        } catch (Exception e) {
            throw new IllegalArgumentException("Could not store the admission field configuration.");
        }
    }

    /** One override or custom field: label, type and the per-type config. */
    private void checkFieldNode(JsonNode f, boolean labelRequired) {
        if (f == null || !f.isObject()) throw new IllegalArgumentException("A field entry must be an object.");

        String label = f.path("label").asText("");
        if ((labelRequired && label.isBlank()) || label.length() > MAX_LABEL_LEN) {
            throw new IllegalArgumentException("Field name must be 1-" + MAX_LABEL_LEN + " characters.");
        }
        String type = f.path("type").asText("");
        if (!type.isEmpty() && !FIELD_TYPES.contains(type)) {
            throw new IllegalArgumentException("Unknown field type: " + type);
        }

        JsonNode cfg = f.get("config");
        if (cfg == null || cfg.isNull()) {
            if ("dropdown".equals(type) && labelRequired) {
                throw new IllegalArgumentException("A dropdown needs options.");
            }
            return;
        }
        if (!cfg.isObject()) throw new IllegalArgumentException("config must be an object.");

        JsonNode options = cfg.get("options");
        if (options != null && !options.isNull()) {
            if (!options.isArray() || options.size() > MAX_DROPDOWN_OPTIONS) {
                throw new IllegalArgumentException("A dropdown can have at most " + MAX_DROPDOWN_OPTIONS + " options.");
            }
            for (JsonNode o : options) {
                if (!o.isTextual() || o.asText().isBlank() || o.asText().length() > MAX_LABEL_LEN) {
                    throw new IllegalArgumentException("Each dropdown option must be 1-" + MAX_LABEL_LEN + " characters.");
                }
            }
        }
        if ("dropdown".equals(type) && (options == null || !options.isArray() || options.size() < 2)) {
            throw new IllegalArgumentException("A dropdown needs at least 2 options.");
        }

        JsonNode min = cfg.get("min"), max = cfg.get("max");
        if ((min != null && !min.isNull() && !min.isNumber()) || (max != null && !max.isNull() && !max.isNumber())) {
            throw new IllegalArgumentException("min and max must be numbers.");
        }
        if (min != null && max != null && min.isNumber() && max.isNumber() && min.asDouble() > max.asDouble()) {
            throw new IllegalArgumentException("min cannot be greater than max.");
        }
        // Auto increment: only for MANDATORY whole-number ("number") fields.
        // (Built-in fields keep their mandatory switch in admissionOptionalFields, which the
        // admission form also checks before pre-filling.)
        JsonNode autoInc = cfg.get("autoIncrement");
        if (autoInc != null && !autoInc.isNull()) {
            if (!autoInc.isBoolean()) throw new IllegalArgumentException("autoIncrement must be true or false.");
            if (autoInc.asBoolean()) {
                if (!"number".equals(type)) {
                    throw new IllegalArgumentException("Auto increment is only available for whole-number fields.");
                }
                if (labelRequired && !f.path("required").asBoolean(false)) {
                    throw new IllegalArgumentException("Auto increment is only available for mandatory fields.");
                }
            }
        }
        JsonNode maxLen = cfg.get("maxLength");
        if (maxLen != null && !maxLen.isNull() && (!maxLen.isInt() || maxLen.asInt() < 1 || maxLen.asInt() > 5000)) {
            throw new IllegalArgumentException("maxLength must be a whole number from 1 to 5000.");
        }
    }

    /** GET /api/settings/{schoolId}/classes — just the class fee structure grid, if you need it standalone. */
    @GetMapping("/{schoolId}/classes")
    public ResponseEntity<List<SchoolSettings.ClassFee>> getClasses(@PathVariable String schoolId) {
        SchoolSettings settings = repository.findBySchoolId(schoolId).orElseGet(SchoolSettings::new);
        return ResponseEntity.ok(settings.getClasses());
    }

    /** The school's common subjects and subject sets. */
    @GetMapping("/{schoolId}/subject-sets")
    public ResponseEntity<String> getSubjectSets(@PathVariable String schoolId) {
        String stored = repository.findBySchoolId(schoolId).map(SchoolSettings::getSubjectSetConfig).orElse(null);
        return ResponseEntity.ok().contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .body(SubjectSets.orDefault(stored));
    }

    /** Saves all sets at once. Classes whose set was deleted become unassigned. */
    @Transactional
    @PutMapping("/{schoolId}/subject-sets")
    public ResponseEntity<?> saveSubjectSets(@PathVariable String schoolId, @RequestBody String body) {
        planEnforcementService.requireFeature(schoolId, PlanEnforcementService.FEATURE_SETTINGS);
        String clean;
        try {
            clean = SubjectSets.clean(body);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Collections.singletonMap("error", e.getMessage()));
        }
        SchoolSettings settings = repository.findBySchoolId(schoolId).orElseGet(SchoolSettings::new);
        settings.setSchoolId(schoolId);
        settings.setSubjectSetConfig(clean);
        for (SchoolSettings.ClassFee row : settings.getClasses()) {
            if (row.getSubjectSet() != null && SubjectSets.setName(clean, row.getSubjectSet()) == null) row.setSubjectSet(null);
        }
        repository.save(settings);
        return ResponseEntity.ok().contentType(org.springframework.http.MediaType.APPLICATION_JSON).body(clean);
    }

    /** Body: {"className":"Class 5","setId":"set_ab12"}. A blank setId removes the set. */
    @Transactional
    @PutMapping("/{schoolId}/class-subject-set")
    public ResponseEntity<?> assignSubjectSet(@PathVariable String schoolId, @RequestBody Map<String, String> body) {
        planEnforcementService.requireFeature(schoolId, PlanEnforcementService.FEATURE_SETTINGS);
        SchoolSettings settings = repository.findBySchoolId(schoolId).orElse(null);
        SchoolSettings.ClassFee row = settings == null ? null : findClass(settings, body.get("className"));
        if (row == null) {
            return ResponseEntity.badRequest().body(Collections.singletonMap("error", "Save the class first."));
        }
        String setId = body.get("setId");
        if (isBlank(setId)) {
            row.setSubjectSet(null);
        } else if (SubjectSets.setName(settings.getSubjectSetConfig(), setId) == null) {
            return ResponseEntity.badRequest().body(Collections.singletonMap("error", "That subject set no longer exists."));
        } else {
            row.setSubjectSet(setId);
        }
        repository.save(settings);
        return ResponseEntity.ok(Collections.singletonMap("message", "Saved."));
    }

    /**
     * Subjects to offer for a class ("Class 5" or "Class 5 - A"): the common subjects
     * plus those of its set. Every subject dropdown should read from here.
     */
    @GetMapping("/{schoolId}/class-subjects")
    public ResponseEntity<Map<String, Object>> classSubjects(@PathVariable String schoolId,
                                                             @RequestParam String className) {
        SchoolSettings settings = repository.findBySchoolId(schoolId).orElseGet(SchoolSettings::new);
        SchoolSettings.ClassFee row = findClass(settings, className);
        String config = settings.getSubjectSetConfig();
        String setId = row == null ? null : row.getSubjectSet();
        String setName = SubjectSets.setName(config, setId);
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("className", className);
        out.put("setId", setName == null ? null : setId);
        out.put("setName", setName);
        out.put("subjects", SubjectSets.subjectsFor(config, setId));
        return ResponseEntity.ok(out);
    }

    /** Exact name first, then without a trailing " - Section". */
    private SchoolSettings.ClassFee findClass(SchoolSettings settings, String label) {
        if (isBlank(label)) return null;
        int dash = label.lastIndexOf(" - ");
        String[] wanted = dash < 0 ? new String[] { label } : new String[] { label, label.substring(0, dash) };
        for (String name : wanted) {
            for (SchoolSettings.ClassFee row : settings.getClasses()) {
                if (row != null && normalize(row.getClassName()).equals(normalize(name))) return row;
            }
        }
        return null;
    }

    /** POST /api/settings/{schoolId}/reset — "Reset" button: wipes this school's row back to entity defaults. */
    @PostMapping("/{schoolId}/reset")
    public ResponseEntity<SchoolSettings> reset(@PathVariable String schoolId) {
        planEnforcementService.requireFeature(schoolId, PlanEnforcementService.FEATURE_SETTINGS);
        // Portals are not "settings defaults" (they are the roles the school made), so a
        // reset keeps them, the same way the offline app does.
        String keptPortals = repository.findBySchoolId(schoolId).map(SchoolSettings::getPortalConfig).orElse(null);
        String keptSets = repository.findBySchoolId(schoolId).map(SchoolSettings::getSubjectSetConfig).orElse(null);
        repository.deleteBySchoolId(schoolId);
        SchoolSettings fresh = new SchoolSettings();
        fresh.setSchoolId(schoolId);
        fresh.setPortalConfig(keptPortals);
        fresh.setSubjectSetConfig(keptSets);
        return ResponseEntity.ok(repository.save(fresh));
    }
}