package com.softschool.backend.repository;

import com.softschool.backend.model.DiaryClassSetup;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface DiaryClassSetupRepository extends JpaRepository<DiaryClassSetup, Long> {
    List<DiaryClassSetup> findBySchoolIdOrderBySortOrderAsc(String schoolId);
    void deleteBySchoolId(String schoolId);
}
