package com.softschool.backend.model;

import jakarta.persistence.*;
import java.time.Instant;
import java.time.LocalDate;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.AllArgsConstructor;
import org.hibernate.annotations.DynamicUpdate;

@Entity
// Login saves this row (remember token, hash upgrade). Without this, Hibernate re-sends EVERY column,
// including the large base64 `logo` LONGTEXT, on each login. Now only changed columns are written.
@DynamicUpdate
@Table(name = "schools")
@Data               // Automatically creates Getters, Setters, toString, equals, hashCode
@NoArgsConstructor  // Required by JPA
@AllArgsConstructor // For convenience
public class School {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    // Public-facing ID: SS_77_1, SS_77_2, etc.
    @Column(name = "school_id", unique = true, nullable = false, updatable = false)
    private String schoolId;

    private String name;

    // 2-5 letter prefix (e.g. HRK, GREEN)
    private String prefix;

    // ONE-TIME security code (activation / password-reset key), stored only as a salted hash.
    // It never expires with time and works exactly once: it is cleared as soon as the school registers
    // or resets its password with it. The super admin can make a new one any time
    // (POST /api/admin/schools/{id}/security-code), which replaces the old one.
    // NOTE: schools have no username of their own here - they register with School ID + this code.
    @com.fasterxml.jackson.annotation.JsonProperty(access = com.fasterxml.jackson.annotation.JsonProperty.Access.WRITE_ONLY)
    private String password;

    // When the current code was issued (null = no active code). The column keeps its old name.
    @Column(name = "security_code_expiry")
    private Instant securityCodeExpiry;

    /** true = an unused code is waiting. It has no time limit; using it (or making a new one) ends it. */
    @Transient
    @com.fasterxml.jackson.annotation.JsonProperty("securityCodeActive")
    public boolean isSecurityCodeActive() {
        return password != null && securityCodeExpiry != null;
    }

    // ── SIGN-IN ACTIVITY (shown in the super admin) ──
    @Column(name = "login_count")
    private Integer loginCount;
    @Column(name = "last_login_at")
    private Instant lastLoginAt;

    // ── SCHOOL SELF-SERVICE LOGIN (public login page) ──
    // A school registers ONCE (from index.html) using its School ID + the
    // permanent security code above, then picks its own username + password.
    // From then on it logs in anywhere with just username + password,
    // without needing the School ID or security code again. These are kept
    // separate from schoolId/password on purpose: schoolId + code is the
    // "activation key" issued by the super admin; username/loginPasswordHash
    // is what the school itself controls. Both are null until the school
    // completes registration.
    @Column(unique = true)
    private String username;

    // Hashed + salted login password chosen at registration time
    // (format: "base64(salt):base64(sha256Hash)"). The plain password is
    // never stored.
    @Column(name = "login_password_hash")
    private String loginPasswordHash;

    // ── "REMEMBER ME" (persistent login) ──
    // When a school checks "Remember Me" at login, the backend mints a
    // long, random one-time token, hands the PLAIN token to the browser
    // exactly once, and stores only its salted hash here (same
    // "base64(salt):base64(sha256Hash)" format as loginPasswordHash — the
    // plain token itself is never persisted). The browser keeps the plain
    // token in localStorage and trades it in on every future visit via
    // /api/school/login-token to get logged straight into main.html
    // without re-entering a username/password.
    //
    // The token is rotated (a new one issued) every time it's used, so a
    // copy that leaks from an old backup/log becomes worthless once the
    // real browser uses it again, and rememberTokenExpiry gives it a hard
    // 30-day lifetime either way.
    @Column(name = "remember_token_hash")
    private String rememberTokenHash;

    @Column(name = "remember_token_expiry")
    private Instant rememberTokenExpiry;

    // Use @Lob and LONGTEXT for MySQL to store large Base64 image strings
    @Lob
    @Column(name = "logo", columnDefinition = "LONGTEXT")
    @com.fasterxml.jackson.databind.annotation.JsonSerialize(using = com.softschool.backend.service.LogoInlineSerializer.class)
    private String logo;

    private String planId;

    private Integer studentLimit;

    // Max number of staff members (teaching + non-teaching) this school can have.
    // Falls back to the plan's staffLimit when not customized.
    private Integer staffLimit;

    // Feature keys locked for this school, e.g. "biometric,finance"
    // Use TEXT for longer lists of locks
    @Column(name = "locks", columnDefinition = "TEXT")
    private String locks;

    // Super-admin switch: when true THIS school is banned from the WhatsApp messaging feature,
    // regardless of its plan. (The plan can also ban it for all of its schools: Plan.whatsappBanned.)
    // null (never set / older rows) is treated as false.
    private Boolean whatsappBanned;

    // Super-admin switch: lets THIS school link a SECOND WhatsApp number (two senders, each with its own daily
    // limit). It is available ONLY when the super admin enables it here (no automatic size-based rule).
    // null (never set / older rows) is treated as false.
    private Boolean whatsappDual;

    private LocalDate registeredAt;
    
    private LocalDate expiryDate;

    private String status; // "active" | "blocked"

    // ── DEPLOYMENT / BILLING (set by the super admin) ──
    // City the school is in (shown under the school name in the super-admin list).
    private String city;

    // Contact number of the school (phone / WhatsApp) entered when the school is added.
    @Column(name = "contact", length = 40)
    private String contact;

    // true  = this school runs the OFFLINE desktop app
    // false/null = it uses the normal ONLINE app
    private Boolean offlineApp;

    // Offline schools only: whether the optional database add-on is included.
    private Boolean databaseSupported;

    // Online schools only: whether the WhatsApp automation add-on is included.
    private Boolean whatsappAutomation;

    // School category chosen by the super admin: "online" | "offline" | "hybrid".
    // null (older rows) is derived from offlineApp (true = offline, otherwise online).
    // "hybrid" schools use BOTH the offline desktop app (offlineApp = true) and the online features
    // such as WhatsApp automation.
    @Column(name = "school_type")
    private String schoolType;

    // Optional legacy fixed price (Rs). 0/null = no custom price: the school pays its plan price
    // minus the discounts below. Kept so schools created before discounts existed keep their price.
    private Long price;

    // ── DISCOUNTS (set by the super admin, both optional and can be combined) ──
    // Type is "percent" (value 0-100) or "amount" (value in Rs).
    // First-year discount: applies during the school's first year only.
    @Column(name = "first_year_discount_type")
    private String firstYearDiscountType;
    @Column(name = "first_year_discount_value")
    private Double firstYearDiscountValue;

    // Permanent discount: applies every year.
    @Column(name = "permanent_discount_type")
    private String permanentDiscountType;
    @Column(name = "permanent_discount_value")
    private Double permanentDiscountValue;

    // Add-on prices (Rs). Only the ones that apply to the school's deployment are used.
    private Long offlinePrice;
    private Long databasePrice;
    private Long whatsappPrice;

    // Per-student rates (Rs) the super admin typed. The matching *Price above is rate x student limit,
    // calculated by the super-admin screen; the rates are stored so editing a school shows them again.
    @Column(name = "offline_rate")
    private Long offlineRate;           // offline / hybrid app, Rs per student
    @Column(name = "whatsapp_rate")
    private Long whatsappRate;          // WhatsApp automation (first number), Rs per student
    @Column(name = "whatsapp_dual_rate")
    private Long whatsappDualRate;      // extra Rs per student when Dual WhatsApp is on

    // ── PER-STUDENT PLAN PRICING (current model) ──
    // Plans no longer carry a price. The super admin types a rate per student for the school's type
    // (online / hybrid / offline - only ONE of them is charged) plus an optional % discount on that rate:
    //   planPrice = planRate x (1 - planDiscountPct / 100) x studentLimit
    // e.g. Rs 10 per student with 40% off = Rs 6 per student x 300 students = Rs 1,800.
    // null planRate = an older school still priced with the legacy fields above.
    @Column(name = "plan_rate")
    private Double planRate;
    @Column(name = "plan_discount_pct")
    private Double planDiscountPct;
    @Column(name = "plan_price")
    private Long planPrice;

    // Flat (NOT per-student) price of the second WhatsApp number. whatsappPrice above is the WhatsApp
    // total (first number + this), so the yearly total stays planPrice + whatsappPrice.
    @Column(name = "whatsapp_dual_price")
    private Long whatsappDualPrice;

    // ── PAID ADD-ONS (switched on / off only in the add-ons area of Add School and Manage School) ──
    // These decide the "whatsapp" / "portals" / "website" locks (PlanEnforcementService#resolveLocks), so
    // editing a plan never changes them. null = a school saved before these switches existed:
    // WhatsApp follows its old "whatsapp" lock, Portals and Website Management stay open.
    @Column(name = "whatsapp_enabled")
    private Boolean whatsappEnabled;
    @Column(name = "portals_enabled")
    private Boolean portalsEnabled;      // Settings > Portals (Accountant, Receptionist ...)
    @Column(name = "website_enabled")
    private Boolean websiteEnabled;      // Settings > Website Management + the public website API

    // Flat yearly prices (Rs) of the two add-ons. 0 while the add-on is off.
    @Column(name = "portals_price")
    private Long portalsPrice;
    @Column(name = "website_price")
    private Long websitePrice;

    // ── PAYMENT PROOF ──
    // "pending" until the super admin uploads a payment screenshot, then "paid".
    // The screenshot itself lives in school_payments (SchoolPayment) so the schools list stays small.
    @Column(name = "payment_status", length = 16)
    private String paymentStatus;
    @Column(name = "payment_uploaded_at")
    private Instant paymentUploadedAt;
}