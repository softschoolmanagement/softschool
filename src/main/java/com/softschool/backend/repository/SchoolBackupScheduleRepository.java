package com.softschool.backend.repository;

import com.softschool.backend.model.SchoolBackupSchedule;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface SchoolBackupScheduleRepository extends JpaRepository<SchoolBackupSchedule, Long> {

    Optional<SchoolBackupSchedule> findBySchoolId(String schoolId);

    /** Every school with the daily backup switched on (the scheduler checks these each minute). */
    List<SchoolBackupSchedule> findByEnabledTrue();
}
