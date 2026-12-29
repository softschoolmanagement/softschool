package com.softschool.backend.repository;

import com.softschool.backend.model.DeletedSchool;
import org.springframework.data.jpa.repository.JpaRepository;

public interface DeletedSchoolRepository extends JpaRepository<DeletedSchool, Long> {
}
