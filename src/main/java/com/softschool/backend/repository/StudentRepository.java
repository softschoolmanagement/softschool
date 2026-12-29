package com.softschool.backend.repository;


import com.softschool.backend.dto.StudentListDTO;
import com.softschool.backend.dto.StudentSummaryDTO;
import com.softschool.backend.dto.StudentSyncDTO;
import com.softschool.backend.model.Student;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.data.repository.query.Param;
import java.util.List;
import java.util.Optional;

public interface StudentRepository extends JpaRepository<Student, Long> {
    Optional<Student> findByRegNo(String regNo);
    List<Student> findByStatus(String status);

    // ── school-scoped lookups (each school only ever sees its own data) ──
    List<Student> findBySchoolId(String schoolId);
    List<Student> findBySchoolIdAndStatus(String schoolId, String status);
    Optional<Student> findByRegNoAndSchoolId(String regNo, String schoolId);

    // PERFORMANCE FIX (slow Student dashboard card AND slow Attendance page
    // roster cards) — see StudentSummaryDTO for why this exists: a JPQL
    // constructor expression that selects only the plain columns both
    // main.js's dashboard and attendance.js's roster cards actually read,
    // so the photo/certData/otherFeesData LONGTEXT columns are never read
    // or sent over the wire just to compute a headcount, an attendance
    // percentage, or render a student's name/class/section/guardian.
    @Query("select new com.softschool.backend.dto.StudentSummaryDTO(" +
            "s.regNo, s.status, s.admissionDate, s.admissionFee, " +
            "s.fullName, s.studentClass, s.section, s.guardianName) " +
            "from Student s where s.schoolId = :schoolId")
    List<StudentSummaryDTO> findSummaryBySchoolId(@Param("schoolId") String schoolId);

    // PERFORMANCE FIX (Manage Students' 6s and Manage Finance's 10s
    // background live-sync polls) — see StudentSyncDTO for the full
    // rationale. Selects every field either page's sync loop actually
    // reads EXCEPT photo/certData/hasSiblings, so those three LONGTEXT
    // blobs are never re-read from disk or re-sent over the wire on a
    // routine background poll. The frontend calls plain findBySchoolId
    // (below) once on initial page load to get photo/certData/
    // hasSiblings, then calls this for every poll after that.
    @Query("select new com.softschool.backend.dto.StudentSyncDTO(" +
            "s.regNo, s.status, s.fullName, s.studentClass, s.section, s.guardianName, " +
            "s.admissionDate, s.standardFee, s.admissionFee, s.tuitionDiscount, " +
            "s.transportDiscount, s.siblingDiscount, s.transportMode, s.transportType, " +
            "s.transportFee, s.netPayable, s.otherFeesData, s.isLifetime, s.discountExpiry, " +
            "s.arrears, s.voucherCustomFees, s.voucherCustomFeesMonth, s.voucherBulkDiscount, " +
            "s.voucherNote, s.siblingGroupId, s.isSibling, s.siblingOf) " +
            "from Student s where s.schoolId = :schoolId")
    List<StudentSyncDTO> findSyncBySchoolId(@Param("schoolId") String schoolId);

    // PERFORMANCE FIX (Manage Students' 1-2 minute FIRST load) — see
    // StudentListDTO for the full rationale. Selects every column that
    // page renders EXCEPT photo and certData, so the two genuinely heavy
    // base64 LONGTEXT columns are never read off disk for the roster
    // fetch. `hasPhoto` is derived in SQL from whether photo is
    // null/empty, which does NOT materialise the column's value — the
    // frontend uses it to decide whether to point an <img> at
    // GET /api/students/{regNo}/photo or go straight to its generated
    // initials avatar.
    @Query("select new com.softschool.backend.dto.StudentListDTO(" +
            "s.id, s.regNo, s.fullName, s.rollNo, s.studentClass, s.section, " +
            "s.admissionDate, s.gender, s.dob, s.age, s.studentBform, s.medicalIssues, " +
            "s.orphanStatus, s.previousSchool, s.previousClass, s.admissionClass, s.guardianName, " +
            "s.guardianRole, s.guardianCnic, s.fatherFullName, s.fatherCnic, " +
            "s.phone1, s.phone2, s.permanentAddress, " +
            "s.mailingAddress, s.standardFee, s.admissionFee, s.tuitionDiscount, " +
            "s.transportDiscount, s.siblingDiscount, s.transportMode, s.transportType, " +
            "s.transportFee, s.netPayable, s.otherFeesData, s.isLifetime, s.discountExpiry, " +
            "s.status, s.graduatedDate, s.graduatedYear, s.graduatedClass, s.graduatedSection, " +
            "s.siblingGroupId, s.isSibling, s.siblingOf, s.hasSiblings, s.droppedDate, " +
            "s.arrears, s.voucherCustomFees, s.voucherCustomFeesMonth, s.voucherBulkDiscount, " +
            "s.voucherNote, s.customFields, " +
             "case when s.photo is not null and length(s.photo) > 0 then true else false end, " +
             // New uploads are short managed paths.  Do not select legacy
             // base64 data into the list response; the photo endpoint serves
             // those rows lazily just like it did before this optimization.
             "case when s.photo like 'photos/%' then s.photo else null end) " +
            "from Student s where s.schoolId = :schoolId")
    List<StudentListDTO> findListBySchoolId(@Param("schoolId") String schoolId);

    // ── ONE-TIME base64 → file migration (MediaMigrationRunner) ──────────
    // Only ids are selected here (never the LONGTEXT itself). `schoolPattern`
    // is "%" for every school, or one schoolId (the runner re-checks equality).
    @Query("select s.id from Student s where s.photo is not null " +
           "and s.photo not like 'photos/%' and length(s.photo) > 0 " +
           "and s.schoolId like :schoolPattern order by s.id")
    List<Long> findLegacyPhotoIds(@Param("schoolPattern") String schoolPattern);

    @Query("select s.id from Student s where s.certData is not null " +
           "and s.certData not like 'bforms/%' and length(s.certData) > 0 " +
           "and s.schoolId like :schoolPattern order by s.id")
    List<Long> findLegacyCertIds(@Param("schoolPattern") String schoolPattern);

    // The `length(...) = :len` guard makes each swap compare-and-set: if the
    // photo was edited while the migration ran, 0 rows match and nothing is lost.
    @Modifying
    @Transactional
    @Query("update Student s set s.photo = :path where s.id = :id and length(s.photo) = :len")
    int replaceLegacyPhoto(@Param("id") Long id, @Param("path") String path, @Param("len") int len);

    @Modifying
    @Transactional
    @Query("update Student s set s.certData = :path where s.id = :id and length(s.certData) = :len")
    int replaceLegacyCert(@Param("id") Long id, @Param("path") String path, @Param("len") int len);

    // Used ONLY when a school is permanently deleted by the super admin —
    // wipes every student row belonging to that schoolId. Deliberately NOT
    // called from the block/unblock endpoint; blocking only flips
    // School.status and must never touch this table.
    long deleteBySchoolId(String schoolId);

    // Live enrolled-student count for a school, used by the super admin
    // panel to show "X / studentLimit" usage and trigger the near-limit alert.
    long countBySchoolId(String schoolId);

    // Active students of all present schools (home page counter).
    @Query("select count(s) from Student s where (s.status is null or s.status = 'active') " +
           "and s.schoolId in (select sc.schoolId from School sc)")
    long countAllActive();

    // Live ACTIVE-student count for a school (status null or 'active').
    // Archived students (status 'graduated' / 'dropped') are excluded so they
    // do not count against the plan's studentLimit. Used by the super admin
    // panel's "X / studentLimit" usage display.
    @Query("select count(s) from Student s " +
            "where s.schoolId = :schoolId " +
            "and (s.status is null or s.status = 'active')")
    long countActiveBySchoolId(@Param("schoolId") String schoolId);

    // ── Auto-sibling linking (SiblingLinkService) ────────────────────────
    // Active students of a school whose father CNIC equals :cnicDigits once
    // dashes/spaces are stripped (CNICs are stored as typed, e.g. 12345-1234567-1).
    @Query("select s from Student s where s.schoolId = :schoolId and s.id <> :id " +
           "and (s.status is null or lower(s.status) = 'active') " +
           "and s.fatherCnic is not null " +
           "and replace(replace(s.fatherCnic, '-', ''), ' ', '') = :cnicDigits")
    List<Student> findActiveByFatherCnicDigits(@Param("schoolId") String schoolId,
                                               @Param("id") Long id,
                                               @Param("cnicDigits") String cnicDigits);

    // Every column a school may choose in "How to detect siblings", for the OTHER active
    // students of the school — no photo / certificate blobs. Order of columns:
    // id, fatherFullName, fatherCnic, guardianName, guardianCnic, phone1, phone2,
    // permanentAddress, mailingAddress, customFields.
    @Query("select s.id, s.fatherFullName, s.fatherCnic, s.guardianName, s.guardianCnic, " +
           "s.phone1, s.phone2, s.permanentAddress, s.mailingAddress, s.customFields " +
           "from Student s where s.schoolId = :schoolId and s.id <> :id " +
           "and (s.status is null or lower(s.status) = 'active')")
    List<Object[]> findActiveSiblingMatchColumns(@Param("schoolId") String schoolId, @Param("id") Long id);

    List<Student> findBySchoolIdAndSiblingGroupId(String schoolId, String siblingGroupId);

    @Query("select s.siblingGroupId from Student s where s.schoolId = :schoolId and s.siblingGroupId is not null")
    List<String> findSiblingGroupIdsBySchoolId(@Param("schoolId") String schoolId);

    // ── WhatsApp: who is a sibling of whom ───────────────────────────────
    // Only the plain columns needed to group children of one family (no photo / certificate / fee blobs),
    // so WhatsAppService can build its short-lived family index for a whole school cheaply.
    // Columns: regNo, fullName, studentClass, section, guardianName, siblingGroupId, phone2, status.
    @Query("select s.regNo, s.fullName, s.studentClass, s.section, s.guardianName, s.siblingGroupId, s.phone2, s.status " +
           "from Student s where s.schoolId = :schoolId")
    List<Object[]> findFamilyRowsBySchoolId(@Param("schoolId") String schoolId);
}