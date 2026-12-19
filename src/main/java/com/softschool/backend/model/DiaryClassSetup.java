package com.softschool.backend.model;

import jakarta.persistence.*;
import lombok.Data;

/**
 * Diary page setup for one class of one school: the subject names shown on the class card and the
 * WhatsApp group the class diary is posted to. (The diary TEXT itself is not stored here, it is typed
 * fresh each day and only sent.)
 */
@Entity
@Data
@Table(name = "diary_class_setup",
        uniqueConstraints = @UniqueConstraint(name = "uk_diary_setup_school_class", columnNames = {"schoolId", "className"}))
public class DiaryClassSetup {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 64)
    private String schoolId;

    @Column(nullable = false, length = 64)
    private String className;

    /** https://chat.whatsapp.com/XXXX, or empty when no group is attached yet. */
    @Column(length = 160)
    private String groupLink;

    /** JSON array of subject names, e.g. ["English","Urdu"]. */
    @Column(length = 2000)
    private String subjectsJson;

    private int sortOrder;
}
