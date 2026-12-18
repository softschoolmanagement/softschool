package com.softschool.backend.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import jakarta.persistence.*;
import lombok.Data;

/**
 * A staff record (Teaching or Non-Teaching). Every row belongs to exactly
 * one school (schoolId) — see StaffController, which scopes every
 * read/write by it, the same way StudentController scopes Student rows.
 *
 * ID SYSTEM — mirrors Student.java:
 *   id      -> auto-generated internal primary key (Long), never shown in
 *              the UI.
 *   staffId -> the public-facing ID the frontend generates and displays
 *              (e.g. "PSC_S_1", from access-control.js's nextStaffId()).
 *              Only unique WITHIN a school (see the unique constraint
 *              below) — two different schools can both mint "PSC_S_1" if
 *              they share a prefix, so uniqueness is enforced on
 *              (schoolId, staffId) instead of globally.
 *
 * @JsonIgnoreProperties(ignoreUnknown = true) so any stray/derived fields
 * the frontend still sends (e.g. "fatherName", a display-only alias for
 * guardianName) don't cause a 400 on save.
 */
@Entity
@EntityListeners(com.softschool.backend.service.DataCacheInvalidationListener.class)
@Table(name = "staff",
       uniqueConstraints = @UniqueConstraint(columnNames = {"schoolId", "staffId"}),
       indexes = @Index(name = "idx_staff_school_type", columnList = "schoolId,type"))
@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class Staff {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    // Which school this staff member belongs to (School.schoolId, e.g. "SS_77_1").
    @Column(nullable = false)
    private String schoolId;

    // Public-facing staff ID shown in the UI (e.g. "PSC_S_1").
    private String staffId;

    /** Teacher-portal password (salted hash). Never serialized to or accepted from JSON. */
    @JsonIgnore
    @Column(length = 255)
    private String passwordHash;

    // "Teaching" or "Non-Teaching" — drives which fields below apply and
    // which directory bucket this row belongs to on the frontend.
    private String type;

    private String name;

    // Legacy fields kept for backward compatibility with any older records;
    // the current frontend doesn't populate these directly.
    private String category;
    private String role;

    // Optional free-text role for Teaching staff (e.g. "Head of Science").
    // Deliberately separate from the legacy `role` field above, which the
    // frontend treats as a Non-Teaching marker.
    private String teacherRole;

    private double salary;
    private String phone;
    private String gender;
    private String cnic;
    private String address;

    // Guardian info
    private String guardianType;
    private String guardianName;

    // Teaching-only
    private String qualification;
    private String classes;
    private String subjects;
    private String joined;
    private String incharge;
    private String assignedClass;
    private String assignedSection;
    private Boolean isClassIncharge;

    // JSON-stringified arrays (frontend already serializes these before sending)
    @Lob
    @Column(columnDefinition = "TEXT")
    private String classAssignments;

    @Lob
    @Column(columnDefinition = "TEXT")
    private String inchargeAssignments;

    // JSON array of { subject, cls, section }: which subject this teacher teaches in which class.
    // `subjects`, `classes` and `classAssignments` above are derived from it by the frontend.
    // Null on records saved before this field existed (treated as "every subject in every class").
    @Lob
    @Column(columnDefinition = "TEXT")
    private String subjectAssignments;

    // Non-Teaching-only
    private String job;
    private String startTime;
    private String endTime;

    // Security deposit
    private double securityTotal;
    private double securityCollected;
    private double securityMonthly;

    // ARCHIVE CENTER — a staff member is "deactivated" (moved to the Archive
    // Center) when archived = true; leavingDate is the "yyyy-MM-dd" date they
    // left. Both are sent/read as-is by manage-staff.js. Rows saved before
    // this feature existed have archived = NULL, which counts as active.
    private Boolean archived;
    private String leavingDate;

    private double fines;

    // FEATURE — absence-fine wiring: derived, read-only, "right now" figure
    // (never persisted — see StaffController#applyAbsenceFines, which fills
    // this in every time staff are fetched). Lets manage-finance.js's salary
    // pages and main.js's dashboard show the same absent-day count the fine
    // above was actually calculated from, instead of just a lump number.
    @Transient
    private Integer absentDaysThisMonth;

    // Photo (Base64), stored the same way Student.photo is
    @Lob
    @Column(columnDefinition = "LONGTEXT")
    private String photo;

    // Staff agreement file, packed as a JSON string: {"name":..,"type":..,"data":..}
    // (frontend's toApiStaffPayload()/fromApiStaffRecord() handle packing/unpacking)
    @Lob
    @Column(columnDefinition = "LONGTEXT")
    private String agreementData;

    // ── Portal account (Staff Management > Add / Edit > Portal Access) ──
    // Which of the school's portals (Settings > Portals, SchoolSettings.portalConfig)
    // this person signs in to, with their own username and password.
    // Only written through StaffController's /{staffId}/portal-account routes:
    // the normal staff save keeps whatever is stored here (see StaffController#save).

    // Id of a portal in SchoolSettings.portalConfig, e.g. "prt_k3j9x2ab". null = no portal.
    @Column(length = 64)
    private String portalId;

    // This person's own changes on top of the portal, as JSON text:
    //   { "add":    { "<page>": ["<feature>", ...] },   features the portal does not have
    //     "remove": { "<page>": ["<feature>", ...] } }  features of the portal taken away
    // Stored as changes (not as a full copy) so a later edit to the portal still reaches
    // this person, while their own extra / removed features stay as set.
    @Column(columnDefinition = "TEXT")
    private String portalAccess;

    // Sign-in name. Unique across ALL schools (and never the same as a school's own
    // login username) - checked in StaffController; the unique index is the backstop
    // when two admins pick the same name at the same moment.
    @Column(length = 40, unique = true)
    private String portalUsername;

    // Salted hash (PasswordHashUtil). The password itself is never stored or sent back.
    @JsonIgnore
    @Column(length = 255)
    private String portalPasswordHash;

    /** Sent to the admin page instead of the hash: whether a password has been set. */
    @Transient
    @com.fasterxml.jackson.annotation.JsonProperty(value = "portalHasPassword", access = com.fasterxml.jackson.annotation.JsonProperty.Access.READ_ONLY)
    public boolean isPortalHasPassword() {
        return portalPasswordHash != null && !portalPasswordHash.isEmpty();
    }
}