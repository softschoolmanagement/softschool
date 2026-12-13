package com.softschool.backend.repository;

import com.softschool.backend.model.ExamRemark;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

public interface ExamRemarkRepository extends JpaRepository<ExamRemark, Long> {
    @Transactional
    void deleteBySchoolId(String schoolId);
    List<ExamRemark> findBySchoolId(String schoolId);
    Optional<ExamRemark> findBySchoolIdAndStudentRegAndSheetKey(String schoolId, String studentReg, String sheetKey);
}
