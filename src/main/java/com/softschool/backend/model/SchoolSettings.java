package com.softschool.backend.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.*;
import java.util.ArrayList;
import java.util.List;

/**
 * "Settings" entity — now ONE ROW PER SCHOOL (schoolId), not a single
 * global row. It mirrors everything the Settings page (settings.html /
 * settings.js) reads and saves for a given school:
 *   - School & contact details
 *   - Class fee structure (+ sections)
 *   - Late fee rules
 *   - Global pay variables (leave penalty / bonus)
 *   - Attendance auto-save timings
 *
 * Deleted automatically (via SchoolSettingsRepository.deleteBySchoolId)
 * whenever the parent School is permanently deleted in SuperAdminController.
 * Blocking/unblocking a school does NOT touch this table.
 */
@Entity
@EntityListeners(com.softschool.backend.service.DataCacheInvalidationListener.class)
@Table(name = "school_settings")
public class SchoolSettings {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    // Links this settings row to School.schoolId (e.g. "SS_77_12").
    // Unique + immutable once created — a school has exactly one settings row.
    @Column(name = "school_id", unique = true, nullable = false, updatable = false)
    private String schoolId;

    // ── School Info ─────────────────────────────
    private String schoolName;

    @Column(length = 1000)
    private String schoolAddress;

    private String schoolPhone;
    private String schoolPhoneAlt;
    private String schoolEmail;
    private String schoolWebsite;
    private String schoolPrincipal;
    private String schoolRegNo;

    // Social media pages (all optional), saved as full https:// links — see SocialLinks.
    // Given to the school's website by WebsiteApiController.
    @Column(length = 300)
    private String socialFacebook;
    @Column(length = 300)
    private String socialInstagram;
    @Column(length = 300)
    private String socialYoutube;
    @Column(length = 300)
    private String socialTiktok;

    // ── Late Fee ─────────────────────────────────
    private Boolean lateFeeEnabled = true;
    private Integer lateFeeDeadlineDay = 10;
    private String  lateFeeType = "fixed";   // "fixed" | "percent"
    private Double  lateFeeAmount = 200.0;
    private Integer lateFeeGrace = 0;
    // Repeating fine: add lateFeeAmount again every lateFeeIntervalDays after the first fine
    private Boolean lateFeeRepeatEnabled = false;
    private Integer lateFeeIntervalDays = 1;
    // Billing-month cutoff day. Vouchers generated on/after this day of the month belong to
    // NEXT month; "Move to Next Month" is only allowed from this day (or when the fee month is
    // behind the calendar). 0 = rule switched off.
    private Integer billingCutoffDay = 25;

    // ── Voucher printing ─────────────────────────
    // voucherCopies: labelled copies printed for each voucher, 1-4
    //   (1 Student / 2 + School / 3 + Bank / 4 + Office).
    // voucherPages: A4 pages those copies are shared out over, 1..voucherCopies.
    // NULL on rows created before these columns existed = 2 copies on 1 page (the old layout).
    private Integer voucherCopies = 2;
    private Integer voucherPages = 1;
    // JSON array of the copy names, in print order, e.g. ["Student Copy","School Copy","Bank Copy","Office Copy"].
    // null = the default names.
    @Column(length = 400)
    private String voucherCopyNames;
    // JSON array of the student details printed on the voucher, in order:
    // [{"key":"regNo","label":"Student ID"}, ...]. key = a Student field. null = the default four.
    @Column(columnDefinition = "TEXT")
    private String voucherStudentFields;
    // Two students on one A4 page when a class, a section or the whole school is printed.
    // Only used while voucherCopies is 2; never for Family Vouchers. null on old rows = off.
    private Boolean voucherTwoPerPage = false;
    // Paper the vouchers are printed on: "a4", or a thermal receipt roll, "thermal80" / "thermal58" (mm).
    // null on old rows = a4.
    @Column(length = 12)
    private String voucherPaper = "a4";
    // Paper of the student fee receipt and of the staff salary slip: same values as voucherPaper.
    // null = not chosen yet, which means the same paper as the vouchers.
    @Column(length = 12)
    private String receiptPaperStudent;
    @Column(length = 12)
    private String receiptPaperStaff;
    // Print order of vouchers: "random" (null = the same, no fixed order), "regNo", "rollNo", or the
    // key of one of the school's own whole-number admission fields (custom_...). Always ascending.
    @Column(length = 60)
    private String voucherSortBy = "random";
    // true/null = class after class (in the order of the Settings class list), sorted inside each class.
    private Boolean voucherSortClassWise = true;
    // The picture box on the voucher: off/null = the student's photo, on = the school's payment
    // QR code with "Scan to pay". The image is kept when it is switched off, so it can be
    // switched on again without a new upload. voucherQrImage: small base64 data URI, "" / null = none.
    private Boolean voucherQrEnabled = false;
    @Column(columnDefinition = "MEDIUMTEXT")
    private String voucherQrImage;
    // Pay Bill: one payment can cover every sibling (same siblingGroupId). Off = each child paid
    // separately. null on old rows = off.
    private Boolean siblingCombinedPay = false;

    // ── Global Pay Variables ─────────────────────
    private String  payPenaltyType = "percent"; // "percent" | "fixed"
    private Double  payPenaltyValue = 3.0;
    private Double  payBonus = 1000.0;

    // ── Attendance Auto-Save Timing (1st slot) ───
    private Integer autosave1Hour = 10;
    private Integer autosave1Minute = 0;
    private String  autosave1Meridiem = "AM";
    private Boolean autosave1Enabled = true;

    // ── Attendance Auto-Save Timing (2nd slot) ───
    private Integer autosave2Hour = 2;
    private Integer autosave2Minute = 0;
    private String  autosave2Meridiem = "PM";
    private Boolean autosave2Enabled = true;

    // ── Attendance Setting: tell parents when their child is marked absent ───
    // Off by default. When on, every time student attendance is saved for today,
    // the parent of each absent student gets one notice in the School Office chat.
    private Boolean dailyAbsentNotify = false;

    // ── New Admission form: field configuration ──
    // Comma-separated keys of the built-in fields switched OFF (optional), e.g. "phone2,mailingAddress".
    // null = never saved, which the frontend reads as "every field is mandatory".
    @Column(length = 1000)
    private String admissionOptionalFields;

    // JSON text holding the admin's edits to the admission form:
    //   { "v":1,
    //     "overrides": { "<builtInKey>": { "label":"", "type":"", "config":{...} } },
    //     "custom":    [ { "key":"custom_x", "label":"", "category":"", "type":"", "required":true, "config":{...} } ],
    //     "deleted":   [ "<builtInKey>", ... ] }
    // "config" carries the per-type settings (dropdown options, max length, min/max, noFuture).
    // Stored as plain text: the server validates the shape (see SchoolSettingsController)
    // and the frontend parses it. null = never saved.
    @Column(columnDefinition = "TEXT")
    private String admissionFieldConfig;

    // ── Portals (Settings > Portals) ─────────────
    // Staff portals such as "Accountant", each with the admin pages it may open and the
    // features it may use on each page:
    //   { "version":1,
    //     "portals": [ { "id":"prt_k3j9x2ab", "name":"Accountant",
    //                    "pages": { "finance":["view","collectFees"], "students":["view"] },
    //                    "createdAt":"...", "updatedAt":"..." } ] }
    // Stored as plain text: SchoolSettingsController validates the shape and the frontend
    // parses it. null = no portal has been made yet.
    @Column(columnDefinition = "TEXT")
    private String portalConfig;

    // ── Subject sets (Settings > Class Subjects) ─
    // {"version":1,"commonSubjects":["English",...],
    //  "sets":[{"id":"set_ab12","name":"Set 1","subjects":["Physics",...]}]}
    // null = never saved, which means the default common subjects and no sets.
    @Column(columnDefinition = "TEXT")
    private String subjectSetConfig;

    // ── Admin Portal Language ────────────────────
    // "en" (English, left-to-right) or "ur" (Urdu, right-to-left). One value per
    // school, so every admin of the school opens the portal in the same language
    // on any device. The admin app also keeps a copy in the browser's local
    // storage, but only so the right language is on screen before this row has
    // been fetched — this column stays the source of truth.
    @Column(length = 8)
    private String language = "en";

    /*
     * Did the request that produced this object actually carry a language?
     *
     * getLanguage() never returns null, so the controller cannot tell "the client
     * asked for English" apart from "the client said nothing about language" by
     * looking at the value alone. Jackson only calls a setter when the key is
     * present in the JSON, so the setter is where that distinction lives.
     *
     * It matters during the rollout: an older app build, and the hybrid upload
     * replaying a settings row that was saved on a phone before this column
     * existed, both PUT the whole row with no language in it. Without this flag
     * such a save would quietly put an Urdu portal back into English.
     *
     * Not a column and never serialized: it describes one request, not the school.
     */
    @Transient
    @JsonIgnore
    private boolean languageProvided = false;

    // ── Class Fee Structure ──────────────────────
    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(name = "school_settings_classes", joinColumns = @JoinColumn(name = "settings_id"))
    private List<ClassFee> classes = new ArrayList<>();

    /** Default password for teacher-portal logins (salted hash). Never serialized to JSON. */
    @JsonIgnore
    @Column(length = 255)
    private String teacherPasswordHash;

    public SchoolSettings() {
    }

    @JsonIgnore
    public String getTeacherPasswordHash() { return teacherPasswordHash; }

    @JsonIgnore
    public void setTeacherPasswordHash(String teacherPasswordHash) { this.teacherPasswordHash = teacherPasswordHash; }

    /** Embeddable row for one class in the fee structure grid. */
    @Embeddable
    public static class ClassFee {

        private String className;
        private Double fee;
        private Double fund;

        /** Sections stored as a comma-separated list, e.g. "A,B,Rose" */
        private String sections;

        /** Id of the subject set given to this class; null = none. */
        private String subjectSet;

        public ClassFee() {
        }

        public ClassFee(String className, Double fee, Double fund, String sections) {
            this.className = className;
            this.fee = fee;
            this.fund = fund;
            this.sections = sections;
        }

        public String getClassName() {
            return className;
        }

        public void setClassName(String className) {
            this.className = className;
        }

        public Double getFee() {
            return fee;
        }

        public void setFee(Double fee) {
            this.fee = fee;
        }

        public Double getFund() {
            return fund;
        }

        public void setFund(Double fund) {
            this.fund = fund;
        }

        public String getSections() {
            return sections;
        }

        public void setSections(String sections) {
            this.sections = sections;
        }

        public String getSubjectSet() {
            return subjectSet;
        }

        public void setSubjectSet(String subjectSet) {
            this.subjectSet = subjectSet;
        }
    }

    // ── Getters & Setters ────────────────────────

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getSchoolId() {
        return schoolId;
    }

    public void setSchoolId(String schoolId) {
        this.schoolId = schoolId;
    }

    public String getSchoolName() {
        return schoolName;
    }

    public void setSchoolName(String schoolName) {
        this.schoolName = schoolName;
    }

    public String getSchoolAddress() {
        return schoolAddress;
    }

    public void setSchoolAddress(String schoolAddress) {
        this.schoolAddress = schoolAddress;
    }

    public String getSchoolPhone() {
        return schoolPhone;
    }

    public void setSchoolPhone(String schoolPhone) {
        this.schoolPhone = schoolPhone;
    }

    public String getSchoolPhoneAlt() {
        return schoolPhoneAlt;
    }

    public void setSchoolPhoneAlt(String schoolPhoneAlt) {
        this.schoolPhoneAlt = schoolPhoneAlt;
    }

    public String getSchoolEmail() {
        return schoolEmail;
    }

    public void setSchoolEmail(String schoolEmail) {
        this.schoolEmail = schoolEmail;
    }

    public String getSchoolWebsite() {
        return schoolWebsite;
    }

    public void setSchoolWebsite(String schoolWebsite) {
        this.schoolWebsite = schoolWebsite;
    }

    public String getSchoolPrincipal() {
        return schoolPrincipal;
    }

    public void setSchoolPrincipal(String schoolPrincipal) {
        this.schoolPrincipal = schoolPrincipal;
    }

    public String getSchoolRegNo() {
        return schoolRegNo;
    }

    public void setSchoolRegNo(String schoolRegNo) {
        this.schoolRegNo = schoolRegNo;
    }

    public String getSocialFacebook() {
        return socialFacebook;
    }

    public void setSocialFacebook(String socialFacebook) {
        this.socialFacebook = socialFacebook;
    }

    public String getSocialInstagram() {
        return socialInstagram;
    }

    public void setSocialInstagram(String socialInstagram) {
        this.socialInstagram = socialInstagram;
    }

    public String getSocialYoutube() {
        return socialYoutube;
    }

    public void setSocialYoutube(String socialYoutube) {
        this.socialYoutube = socialYoutube;
    }

    public String getSocialTiktok() {
        return socialTiktok;
    }

    public void setSocialTiktok(String socialTiktok) {
        this.socialTiktok = socialTiktok;
    }

    public Boolean getLateFeeEnabled() {
        return lateFeeEnabled;
    }

    public void setLateFeeEnabled(Boolean lateFeeEnabled) {
        this.lateFeeEnabled = lateFeeEnabled;
    }

    public Integer getLateFeeDeadlineDay() {
        return lateFeeDeadlineDay;
    }

    public void setLateFeeDeadlineDay(Integer lateFeeDeadlineDay) {
        this.lateFeeDeadlineDay = lateFeeDeadlineDay;
    }

    public String getLateFeeType() {
        return lateFeeType;
    }

    public void setLateFeeType(String lateFeeType) {
        this.lateFeeType = lateFeeType;
    }

    public Double getLateFeeAmount() {
        return lateFeeAmount;
    }

    public void setLateFeeAmount(Double lateFeeAmount) {
        this.lateFeeAmount = lateFeeAmount;
    }

    public Boolean getLateFeeRepeatEnabled() {
        return lateFeeRepeatEnabled;
    }

    public void setLateFeeRepeatEnabled(Boolean lateFeeRepeatEnabled) {
        this.lateFeeRepeatEnabled = lateFeeRepeatEnabled;
    }

    public Integer getLateFeeIntervalDays() {
        return lateFeeIntervalDays;
    }

    public void setLateFeeIntervalDays(Integer lateFeeIntervalDays) {
        this.lateFeeIntervalDays = lateFeeIntervalDays;
    }

    public Integer getBillingCutoffDay() {
        return billingCutoffDay;
    }

    public void setBillingCutoffDay(Integer billingCutoffDay) {
        this.billingCutoffDay = billingCutoffDay;
    }

    public Integer getVoucherCopies() {
        return voucherCopies;
    }

    public void setVoucherCopies(Integer voucherCopies) {
        this.voucherCopies = voucherCopies;
    }

    public Integer getVoucherPages() {
        return voucherPages;
    }

    public void setVoucherPages(Integer voucherPages) {
        this.voucherPages = voucherPages;
    }

    public String getVoucherCopyNames() {
        return voucherCopyNames;
    }

    public void setVoucherCopyNames(String voucherCopyNames) {
        this.voucherCopyNames = voucherCopyNames;
    }

    public String getVoucherStudentFields() {
        return voucherStudentFields;
    }

    public void setVoucherStudentFields(String voucherStudentFields) {
        this.voucherStudentFields = voucherStudentFields;
    }

    public Boolean getVoucherTwoPerPage() {
        return voucherTwoPerPage;
    }

    public void setVoucherTwoPerPage(Boolean voucherTwoPerPage) {
        this.voucherTwoPerPage = voucherTwoPerPage;
    }

    public String getVoucherPaper() {
        return voucherPaper;
    }

    public void setVoucherPaper(String voucherPaper) {
        this.voucherPaper = voucherPaper;
    }

    public String getReceiptPaperStudent() {
        return receiptPaperStudent;
    }

    public void setReceiptPaperStudent(String receiptPaperStudent) {
        this.receiptPaperStudent = receiptPaperStudent;
    }

    public String getReceiptPaperStaff() {
        return receiptPaperStaff;
    }

    public void setReceiptPaperStaff(String receiptPaperStaff) {
        this.receiptPaperStaff = receiptPaperStaff;
    }

    public String getVoucherSortBy() {
        return voucherSortBy;
    }

    public void setVoucherSortBy(String voucherSortBy) {
        this.voucherSortBy = voucherSortBy;
    }

    public Boolean getVoucherSortClassWise() {
        return voucherSortClassWise;
    }

    public void setVoucherSortClassWise(Boolean voucherSortClassWise) {
        this.voucherSortClassWise = voucherSortClassWise;
    }

    public Boolean getVoucherQrEnabled() {
        return voucherQrEnabled;
    }

    public void setVoucherQrEnabled(Boolean voucherQrEnabled) {
        this.voucherQrEnabled = voucherQrEnabled;
    }

    public String getVoucherQrImage() {
        return voucherQrImage;
    }

    public void setVoucherQrImage(String voucherQrImage) {
        this.voucherQrImage = voucherQrImage;
    }

    public Boolean getSiblingCombinedPay() {
        return siblingCombinedPay;
    }

    public void setSiblingCombinedPay(Boolean siblingCombinedPay) {
        this.siblingCombinedPay = siblingCombinedPay;
    }

    public Integer getLateFeeGrace() {
        return lateFeeGrace;
    }

    public void setLateFeeGrace(Integer lateFeeGrace) {
        this.lateFeeGrace = lateFeeGrace;
    }

    public String getPayPenaltyType() {
        return payPenaltyType;
    }

    public void setPayPenaltyType(String payPenaltyType) {
        this.payPenaltyType = payPenaltyType;
    }

    public Double getPayPenaltyValue() {
        return payPenaltyValue;
    }

    public void setPayPenaltyValue(Double payPenaltyValue) {
        this.payPenaltyValue = payPenaltyValue;
    }

    public Double getPayBonus() {
        return payBonus;
    }

    public void setPayBonus(Double payBonus) {
        this.payBonus = payBonus;
    }

    public Integer getAutosave1Hour() {
        return autosave1Hour;
    }

    public void setAutosave1Hour(Integer autosave1Hour) {
        this.autosave1Hour = autosave1Hour;
    }

    public Integer getAutosave1Minute() {
        return autosave1Minute;
    }

    public void setAutosave1Minute(Integer autosave1Minute) {
        this.autosave1Minute = autosave1Minute;
    }

    public String getAutosave1Meridiem() {
        return autosave1Meridiem;
    }

    public void setAutosave1Meridiem(String autosave1Meridiem) {
        this.autosave1Meridiem = autosave1Meridiem;
    }

    public Boolean getAutosave1Enabled() {
        return autosave1Enabled;
    }

    public void setAutosave1Enabled(Boolean autosave1Enabled) {
        this.autosave1Enabled = autosave1Enabled;
    }

    public Integer getAutosave2Hour() {
        return autosave2Hour;
    }

    public void setAutosave2Hour(Integer autosave2Hour) {
        this.autosave2Hour = autosave2Hour;
    }

    public Integer getAutosave2Minute() {
        return autosave2Minute;
    }

    public void setAutosave2Minute(Integer autosave2Minute) {
        this.autosave2Minute = autosave2Minute;
    }

    public String getAutosave2Meridiem() {
        return autosave2Meridiem;
    }

    public void setAutosave2Meridiem(String autosave2Meridiem) {
        this.autosave2Meridiem = autosave2Meridiem;
    }

    public Boolean getAutosave2Enabled() {
        return autosave2Enabled;
    }

    public void setAutosave2Enabled(Boolean autosave2Enabled) {
        this.autosave2Enabled = autosave2Enabled;
    }


    public Boolean getDailyAbsentNotify() {
        return dailyAbsentNotify != null && dailyAbsentNotify;   // rows created before this column existed read as "off"
    }

    public void setDailyAbsentNotify(Boolean dailyAbsentNotify) {
        this.dailyAbsentNotify = dailyAbsentNotify != null && dailyAbsentNotify;
    }

    public String getAdmissionOptionalFields() {
        return admissionOptionalFields;
    }

    public void setAdmissionOptionalFields(String admissionOptionalFields) {
        this.admissionOptionalFields = admissionOptionalFields;
    }

    public String getAdmissionFieldConfig() {
        return admissionFieldConfig;
    }

    public void setAdmissionFieldConfig(String admissionFieldConfig) {
        this.admissionFieldConfig = admissionFieldConfig;
    }

    public String getPortalConfig() {
        return portalConfig;
    }

    public void setPortalConfig(String portalConfig) {
        this.portalConfig = portalConfig;
    }

    /** Never null: rows created before this column existed read as English. */
    public String getLanguage() {
        return (language == null || language.isBlank()) ? "en" : language;
    }

    /**
     * Anything that is not a language the portal ships is stored as English.
     * A supported value also records that the caller really did supply one
     * (see languageProvided).
     */
    public void setLanguage(String language) {
        if (isSupportedLanguage(language)) {
            this.language = language.trim().toLowerCase();
            this.languageProvided = true;
        } else {
            // Unsupported, blank or null: keep the column valid, and treat it as
            // "nothing was asked for" so a whole-row save does not overwrite the
            // language the school already chose.
            this.language = "en";
        }
    }

    /** True when the request this object was built from carried a usable language. */
    @JsonIgnore
    @Transient
    public boolean isLanguageProvided() {
        return languageProvided;
    }

    /** The languages the admin portal ships with. Add a code here when a new one is added. */
    public static boolean isSupportedLanguage(String code) {
        if (code == null) return false;
        String c = code.trim().toLowerCase();
        return c.equals("en") || c.equals("ur");
    }
    public String getSubjectSetConfig() {
        return subjectSetConfig;
    }

    public void setSubjectSetConfig(String subjectSetConfig) {
        this.subjectSetConfig = subjectSetConfig;
    }

    public List<ClassFee> getClasses() {
        return classes;
    }

    public void setClasses(List<ClassFee> classes) {
        this.classes = classes;
    }
}