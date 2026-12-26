package com.softschool.backend.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.softschool.backend.repository.AcademicSessionRepository;
import com.softschool.backend.repository.AnnouncementRepository;
import com.softschool.backend.repository.AttendanceRepository;
import com.softschool.backend.repository.ClassTimetableRepository;
import com.softschool.backend.repository.DiaryEntryRepository;
import com.softschool.backend.repository.DropoutStaffRecordRepository;
import com.softschool.backend.repository.ExamDateSheetRepository;
import com.softschool.backend.repository.ExamGradingRepository;
import com.softschool.backend.repository.ExamPaperRepository;
import com.softschool.backend.repository.ExamPaperResultRepository;
import com.softschool.backend.repository.ExamRemarkRepository;
import com.softschool.backend.repository.ExamResultRepository;
import com.softschool.backend.repository.FinanceRepository;
import com.softschool.backend.repository.MessageRepository;
import com.softschool.backend.repository.ParentAccountRepository;
import com.softschool.backend.repository.ParentLinkedChildRepository;
import com.softschool.backend.repository.ParentPortalConfigRepository;
import com.softschool.backend.repository.ParentReadMarkRepository;
import com.softschool.backend.repository.ParentSubmissionRepository;
import com.softschool.backend.repository.SchoolPaymentRepository;
import com.softschool.backend.repository.SchoolRepository;
import com.softschool.backend.repository.SchoolSettingsRepository;
import com.softschool.backend.repository.StaffRepository;
import com.softschool.backend.repository.StudentRepository;
import com.softschool.backend.repository.TeacherFeedbackRepository;
import com.softschool.backend.repository.TeacherTestRepository;
import com.softschool.backend.repository.WhatsAppConfigRepository;
import com.softschool.backend.repository.WhatsAppLogRepository;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Builds the FULL backup of one school: every record the school owns, as one JSON-ready map.
 * Used by Settings > Backup > Export Backup (BackupController) and by the daily automatic
 * Google Drive backup (DailyBackupService), so both always contain exactly the same data.
 *
 *   school          the school's full profile (name, logo, city, contact, plan, limits, dates …)
 *   students        every student with every field, every status (active, dropped, graduated)
 *   staff           every staff member with every field  + dropoutStaff (removed staff)
 *   attendance      every attendance record (students and staff)
 *   finance         every finance row of every type (fee ledgers, fines, salaries, advances,
 *                   expenses, custom fees, bonuses, vouchers …)
 *   exams           papers, paper results, results, remarks, date sheet, grading scale,
 *                   class timetables, teacher tests
 *   settings        school settings, WhatsApp settings, parent-portal settings
 *   sessions        academic sessions
 *   announcements, diary, messages (staff / parent chats), parentSubmissions,
 *   parentAccounts, parentLinkedChildren, parentReadMarks, teacherFeedback,
 *   whatsappLog, subscriptionPayment
 *
 * NEVER included: any password, password hash, login code, remember-me token.
 * Fields marked @JsonIgnore on the entities are dropped by Jackson; the few secret fields
 * that are not @JsonIgnore'd are removed by name below.
 * Student photos and B-Form scans are stored as files; the backup keeps their stored path.
 */
@Service
public class BackupService {

    public static final int FORMAT = 2;

    private static final TypeReference<LinkedHashMap<String, Object>> MAP = new TypeReference<>() {};

    @Autowired private ObjectMapper objectMapper;
    @Autowired private SchoolRepository schoolRepository;
    @Autowired private StudentRepository studentRepository;
    @Autowired private StaffRepository staffRepository;
    @Autowired private DropoutStaffRecordRepository dropoutStaffRecordRepository;
    @Autowired private AttendanceRepository attendanceRepository;
    @Autowired private FinanceRepository financeRepository;
    @Autowired private ExamPaperRepository examPaperRepository;
    @Autowired private ExamPaperResultRepository examPaperResultRepository;
    @Autowired private ExamResultRepository examResultRepository;
    @Autowired private ExamRemarkRepository examRemarkRepository;
    @Autowired private ExamDateSheetRepository examDateSheetRepository;
    @Autowired private ExamGradingRepository examGradingRepository;
    @Autowired private ClassTimetableRepository classTimetableRepository;
    @Autowired private TeacherTestRepository teacherTestRepository;
    @Autowired private SchoolSettingsRepository schoolSettingsRepository;
    @Autowired private WhatsAppConfigRepository whatsAppConfigRepository;
    @Autowired private ParentPortalConfigRepository parentPortalConfigRepository;
    @Autowired private AcademicSessionRepository academicSessionRepository;
    @Autowired private AnnouncementRepository announcementRepository;
    @Autowired private DiaryEntryRepository diaryEntryRepository;
    @Autowired private MessageRepository messageRepository;
    @Autowired private ParentSubmissionRepository parentSubmissionRepository;
    @Autowired private ParentAccountRepository parentAccountRepository;
    @Autowired private ParentLinkedChildRepository parentLinkedChildRepository;
    @Autowired private ParentReadMarkRepository parentReadMarkRepository;
    @Autowired private TeacherFeedbackRepository teacherFeedbackRepository;
    @Autowired private WhatsAppLogRepository whatsAppLogRepository;
    @Autowired private SchoolPaymentRepository schoolPaymentRepository;

    /** Every record of the school, ready to be written as JSON. Read-only: never changes anything. */
    @Transactional(readOnly = true)
    public Map<String, Object> buildBackup(String schoolId, String source) {
        Map<String, Object> school = schoolRepository.findBySchoolId(schoolId)
                .map(s -> withoutFields(s, "password", "loginPasswordHash", "rememberTokenHash",
                        "rememberTokenExpiry", "securityCodeExpiry", "securityCodeActive"))
                .orElseGet(LinkedHashMap::new);

        List<?> students = studentRepository.findBySchoolId(schoolId);
        List<?> staff = staffRepository.findBySchoolId(schoolId);
        List<?> attendance = attendanceRepository.findBySchoolId(schoolId);
        List<?> finance = financeRepository.findBySchoolId(schoolId);
        List<?> sessions = academicSessionRepository.findBySchoolIdOrderByStartMonthAsc(schoolId);
        List<?> examResults = examResultRepository.findBySchoolId(schoolId);

        Map<String, Object> exams = new LinkedHashMap<>();
        exams.put("papers", examPaperRepository.findBySchoolIdOrderByCreatedAtDescIdDesc(schoolId));
        exams.put("paperResults", examPaperResultRepository.findBySchoolId(schoolId));
        exams.put("results", examResults);
        exams.put("remarks", examRemarkRepository.findBySchoolId(schoolId));
        exams.put("dateSheet", examDateSheetRepository.findBySchoolIdOrderByExamDateAscStartTimeAscIdAsc(schoolId));
        exams.put("grading", examGradingRepository.findBySchoolId(schoolId).orElse(null));
        exams.put("timetables", classTimetableRepository.findBySchoolId(schoolId));
        exams.put("teacherTests", teacherTestRepository.findBySchoolIdOrderByUpdatedAtDesc(schoolId));

        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("school", schoolSettingsRepository.findBySchoolId(schoolId).orElse(null));
        settings.put("whatsapp", whatsAppConfigRepository.findBySchoolId(schoolId).orElse(null));
        settings.put("parentPortal", parentPortalConfigRepository.findBySchoolId(schoolId).orElse(null));

        List<Map<String, Object>> parentAccounts = new ArrayList<>();
        parentAccountRepository.findBySchoolId(schoolId)
                .forEach(p -> parentAccounts.add(withoutFields(p, "passwordHash")));

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("school", school);
        data.put("students", students);
        data.put("staff", staff);
        data.put("dropoutStaff", dropoutStaffRecordRepository.findBySchoolIdOrderByDeletedAtDesc(schoolId));
        data.put("attendance", attendance);
        data.put("finance", finance);
        data.put("exams", exams);
        data.put("settings", settings);
        data.put("sessions", sessions);
        data.put("announcements", announcementRepository.findBySchoolIdOrderByCreatedAtDesc(schoolId, Pageable.unpaged()));
        data.put("diary", diaryEntryRepository.findBySchoolIdOrderByCreatedAtDesc(schoolId, Pageable.unpaged()));
        data.put("messages", messageRepository.findBySchoolIdOrderByCreatedAtDesc(schoolId, Pageable.unpaged()));
        data.put("parentSubmissions", parentSubmissionRepository.findBySchoolIdOrderByCreatedAtDesc(schoolId, Pageable.unpaged()));
        data.put("parentAccounts", parentAccounts);
        data.put("parentLinkedChildren", parentLinkedChildRepository.findBySchoolId(schoolId));
        data.put("parentReadMarks", parentReadMarkRepository.findBySchoolId(schoolId));
        data.put("teacherFeedback", teacherFeedbackRepository.findBySchoolId(schoolId));
        data.put("whatsappLog", whatsAppLogRepository.findBySchoolId(schoolId));
        data.put("subscriptionPayment", schoolPaymentRepository.findBySchoolId(schoolId).orElse(null));

        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("students", size(students));
        counts.put("staff", size(staff));
        counts.put("attendance", size(attendance));
        counts.put("finance", size(finance));
        counts.put("examResults", size(examResults));
        counts.put("sessions", size(sessions));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("app", "softschool-backup");
        body.put("format", FORMAT);
        body.put("source", source);
        body.put("schoolId", schoolId);
        body.put("createdAt", Instant.now().toString());
        body.put("counts", counts);
        body.put("data", data);
        return body;
    }

    /** The entity as a map (same JSON the API gives), minus the named secret fields. */
    private Map<String, Object> withoutFields(Object entity, String... secretFields) {
        Map<String, Object> m = objectMapper.convertValue(entity, MAP);
        for (String f : secretFields) m.remove(f);
        return m;
    }

    private static int size(Collection<?> c) {
        return c == null ? 0 : c.size();
    }
}
