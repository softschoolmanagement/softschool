package com.softschool.backend.repository;

import com.softschool.backend.model.SchoolWebsite;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Optional;

/** One SchoolWebsite row per school, looked up by School.schoolId. */
@Repository
public interface SchoolWebsiteRepository extends JpaRepository<SchoolWebsite, Long> {

    Optional<SchoolWebsite> findBySchoolId(String schoolId);

    // Used by SuperAdminController#deleteSchool.
    void deleteBySchoolId(String schoolId);
}
