package com.softschool.backend.repository;

import com.softschool.backend.model.WhatsAppLog;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface WhatsAppLogRepository extends JpaRepository<WhatsAppLog, Long> {
    boolean existsBySchoolIdAndDedupeKey(String schoolId, String dedupeKey);

    /** BACKUP: every row of the school (BackupService). */
    List<WhatsAppLog> findBySchoolId(String schoolId);
}
