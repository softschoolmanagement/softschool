package com.softschool.backend.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.time.Instant;
import java.time.LocalDate;
import lombok.Data;

/**
 * One row per school that uses the DAILY automatic backup to Google Drive
 * (Settings > Backup > Daily backup). Managed by DailyBackupService.
 *
 * slotMinute is the school's own backup time (minutes after midnight, backup.zone time zone).
 * It is picked by the server so that schools are spread across the day instead of all
 * backing up at the same moment.
 *
 * The Google refresh token lets the server upload while nobody is logged in. It is stored
 * encrypted (AES-GCM) and is never sent to the browser.
 */
@Entity
@Table(name = "school_backup_schedule",
       uniqueConstraints = @UniqueConstraint(name = "uk_backup_schedule_school", columnNames = {"schoolId"}),
       indexes = @Index(name = "ix_backup_schedule_enabled", columnList = "enabled"))
@Data
public class SchoolBackupSchedule {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 100)
    private String schoolId;

    /** Daily backup switched on by the school. */
    @Column(nullable = false)
    private boolean enabled;

    /** The school's backup time: minutes after midnight (0 - 1439). */
    private Integer slotMinute;

    /** Google account the backups go to. */
    @Column(length = 320)
    private String googleEmail;

    /** Encrypted Google refresh token. Never serialized. */
    @JsonIgnore
    @Column(columnDefinition = "TEXT")
    private String refreshTokenEnc;

    /** Cached id of the "SoftSchool Backups" folder in the school's Drive. */
    @Column(length = 200)
    private String driveFolderId;

    /** Day of the last attempt (backup.zone date) and how many attempts were made that day. */
    private LocalDate lastAttemptDate;
    private Integer attemptsToday;

    /** After a failure, the earliest time the next try may start. */
    private Instant nextRetryAt;

    /** queued | running | ok | failed | disconnected */
    @Column(length = 20)
    private String lastStatus;

    @Column(length = 500)
    private String lastMessage;

    private Instant lastRunAt;
    private Instant lastSuccessAt;

    @Column(length = 255)
    private String lastFileName;

    private Instant createdAt = Instant.now();
    private Instant updatedAt = Instant.now();
}
