package com.softschool.backend.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.*;
import lombok.Data;
import lombok.ToString;

/**
 * Settings > Website Management > "Get API": a school's API access for its own website.
 * One row per school, created the moment the school submits the form (no approval step).
 *
 * How the keys work:
 *   passwordHash - the strong API password the school set, stored ONLY as a salted
 *                  PBKDF2 hash (PasswordHashUtil). The plain password is never stored.
 *   secretKey    - 256 random bits made by the server. Never sent to the browser or shown.
 *   public key   - NOT stored. It is HMAC-SHA256(secretKey, schoolId + passwordHash), so it
 *                  is only correct while BOTH the saved password and the secret key match.
 *                  The school's website sends it with the school ID on every API call and the
 *                  server recomputes it to check. Changing the password or making a new
 *                  secret key gives a new public key; the old one stops working at once.
 *
 * The API stays OFF (403) until websiteUrl is filled in, and while the school has disabled it.
 * Every change on the Settings side needs the API password. A forgotten password is replaced
 * with a one-time code that only the Super Admin portal can make.
 * The public key only opens the read-only website API (WebsiteApiController): the Website
 * Management content, total students / staff, classes with their fees and the school email.
 */
@Entity
@Data
@Table(name = "website_api_access",
       uniqueConstraints = { @UniqueConstraint(columnNames = {"schoolId"}) })
public class WebsiteApiAccess {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 64)
    private String schoolId;

    /** "pbkdf2$<iterations>$<salt>$<hash>" of the school's API password. */
    @JsonIgnore
    @ToString.Exclude
    @Column(nullable = false, length = 200)
    private String passwordHash;

    /** Base64 of 32 random bytes. Never leaves the server. */
    @JsonIgnore
    @ToString.Exclude
    @Column(nullable = false, length = 64)
    private String secretKey;

    /** Optional when the key is made, but the API answers 403 until it is added. */
    @Column(length = 300)
    private String websiteUrl;

    /** "custom" (HTML, CSS, JS), "wordpress" or "other". */
    @Column(length = 20)
    private String platform;

    /** The platform's name when platform is "other" (optional). */
    @Column(length = 100)
    private String platformOther;

    /** The school turned its API off ("Disable API"): every public address answers 403 until it is turned on again. */
    private Boolean disabled;

    /**
     * One-time code made in the Super Admin portal so the school can set a new API password
     * ("Forgot password?"). Only its hash is stored; it works once and only until resetCodeExpiresAt.
     */
    @JsonIgnore
    @ToString.Exclude
    @Column(length = 200)
    private String resetCodeHash;
    private Long resetCodeExpiresAt;

    /** Wrong API-password (or reset-code) tries in a row (Settings side); 5 locks it for 15 minutes. */
    private Integer failedTries;
    private Long lockedUntil;

    /** Epoch milliseconds. keyCreatedAt = when the current public key started (new password or secret). */
    private Long createdAt;
    private Long updatedAt;
    private Long keyCreatedAt;
}
