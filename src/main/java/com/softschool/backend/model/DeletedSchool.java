package com.softschool.backend.model;

import jakarta.persistence.*;
import lombok.Data;
import java.time.Instant;

/** What is kept after a school is deleted: name, logo and plan only. No student or staff data. */
@Entity
@Data
@Table(name = "deleted_schools")
public class DeletedSchool {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    private String name;
    @Lob
    @Column(columnDefinition = "LONGTEXT")
    private String logo;
    private String planId;
    private Instant deletedAt;
}
