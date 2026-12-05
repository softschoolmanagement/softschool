package com.softschool.backend.model;

import jakarta.persistence.*;
import java.time.Instant;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Payment screenshot the super admin uploaded for a school (one per school, replaced on re-upload).
 * Kept out of the School row on purpose: GET /api/admin/schools returns every school, and a large
 * base64 image per row would make that list slow. The list only carries School.paymentStatus.
 */
@Entity
@Table(name = "school_payments")
@Data
@NoArgsConstructor
public class SchoolPayment {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    // Public school ID (SS_77_12), same key every other per-school table uses.
    @Column(name = "school_id", unique = true, nullable = false)
    private String schoolId;

    // data:image/...;base64,... (compressed in the browser before upload)
    @Lob
    @Column(name = "image", columnDefinition = "LONGTEXT")
    private String image;

    @Column(name = "uploaded_at")
    private Instant uploadedAt;
}
