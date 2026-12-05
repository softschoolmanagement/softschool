package com.softschool.backend.repository;

import com.softschool.backend.model.Student;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;

/**
 * Finds WHO should be notified, without loading whole Student rows (which can carry photo data).
 *
 * Each Object[] row is: [0] phone1, [1] phone2, [2] studentClass, [3] section, [4] regNo.
 * "Active" uses the same rule as ParentChildRepository (null status counts as active).
 */
public interface PushRecipientRepository extends Repository<Student, Long> {

    String ACTIVE = "(s.status is null or lower(s.status) = 'active')";

    @Query("select s.phone1, s.phone2, s.studentClass, s.section, s.regNo from Student s " +
           "where s.schoolId = :schoolId and " + ACTIVE)
    List<Object[]> activeContacts(@Param("schoolId") String schoolId);

    @Query("select s.phone1, s.phone2, s.studentClass, s.section, s.regNo from Student s " +
           "where s.schoolId = :schoolId and s.regNo in :regNos and " + ACTIVE)
    List<Object[]> activeContactsByRegNo(@Param("schoolId") String schoolId,
                                         @Param("regNos") Collection<String> regNos);

    /** Parents who linked these children to their account at sign-up (siblings on a different phone number). */
    @Query("select l.phone from ParentLinkedChild l where l.schoolId = :schoolId and l.regNo in :regNos")
    List<String> linkedPhones(@Param("schoolId") String schoolId, @Param("regNos") Collection<String> regNos);
}
