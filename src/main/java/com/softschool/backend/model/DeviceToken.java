package com.softschool.backend.model;

import jakarta.persistence.*;
import lombok.Data;

import java.time.Instant;

/**
 * One phone (one app install) registered to receive push notifications.
 *
 * role / userKey say WHO the phone belongs to:
 *   ADMIN    userKey = "admin"            every admin device of the school
 *   TEACHER  userKey = staffId            e.g. "T-12"
 *   PARENT   userKey = last 10 digits of the parent's phone number (same key as ParentAccount.phone)
 *
 * The FCM token is unique: if the same phone is later used by someone else (logout / login as another
 * user) the row is simply re-assigned, so a phone never receives two people's notifications.
 *
 * Created automatically by Hibernate (ddl-auto=update).
 */
@Entity
@Data
@Table(name = "device_token",
       uniqueConstraints = @UniqueConstraint(name = "uk_device_token", columnNames = {"token"}),
       indexes = {
           @Index(name = "idx_device_user", columnList = "schoolId,role,userKey"),
           @Index(name = "idx_device_seen", columnList = "lastSeenAt")
       })
public class DeviceToken {

    public static final String ROLE_ADMIN = "ADMIN";
    public static final String ROLE_TEACHER = "TEACHER";
    public static final String ROLE_PARENT = "PARENT";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private String schoolId;

    @Column(nullable = false, length = 10)
    private String role;

    @Column(nullable = false, length = 64)
    private String userKey;

    @Column(nullable = false, length = 512)
    private String token;

    @Column(length = 16)
    private String platform;

    @Column(nullable = false, updatable = false)
    private Instant createdAt = Instant.now();

    /** Refreshed every time the app registers (each app start / login). Stale rows are purged. */
    private Instant lastSeenAt = Instant.now();
}
