package com.softschool.backend.repository;

import com.softschool.backend.model.SchoolPayment;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;

@Repository
public interface SchoolPaymentRepository extends JpaRepository<SchoolPayment, Long> {

    Optional<SchoolPayment> findBySchoolId(String schoolId);

    @Transactional
    void deleteBySchoolId(String schoolId);
}
