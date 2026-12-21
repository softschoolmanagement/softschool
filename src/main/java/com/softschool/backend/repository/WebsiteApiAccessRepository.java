package com.softschool.backend.repository;

import com.softschool.backend.model.WebsiteApiAccess;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Optional;

/** One website API access (with its key) per school. */
@Repository
public interface WebsiteApiAccessRepository extends JpaRepository<WebsiteApiAccess, Long> {

    Optional<WebsiteApiAccess> findBySchoolId(String schoolId);

    // Used by SuperAdminController#deleteSchool.
    void deleteBySchoolId(String schoolId);
}
