package com.softschool.backend.controller;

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
import com.softschool.backend.repository.SchoolRepository;
import com.softschool.backend.repository.SchoolSettingsRepository;
import com.softschool.backend.repository.StaffRepository;
import com.softschool.backend.repository.StudentRepository;
import com.softschool.backend.repository.TeacherTestRepository;
import com.softschool.backend.repository.WhatsAppConfigRepository;
import com.softschool.backend.security.SchoolSessionService;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Pageable;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * FULL SCHOOL BACKUP  —  GET /api/backup
 *
 * Returns every record of the signed-in school as one JSON document, for
 * Settings > Backup > Export Backup (saved to Google Drive or to the device
 * by the frontend):
 *
 *   school      basic school details (name, city, contact …; no passwords)
 *   students    every student, every status (active, dropped, graduated)
 *   staff       every staff member (passwords are never included) + dropped-staff records
 *   attendance  every attendance record (students and staff)
 *   finance     every finance row of every type (fee ledgers, fines, salaries,
 *               advances, expenses, custom fees, bonuses, vouchers …)
 *   exams       papers, paper results, results, remarks, date sheet, grading scale,
 *               class timetables and teacher tests
 *   settings    the school's settings row + WhatsApp automation settings
 *   sessions    academic sessions
 *   announcements, diary
 *
 * Security: /api/backup is in SchoolAuthFilter's protected list, so the request
 * needs the school's own session token and the school always comes from that
 * token — never from the URL. Teacher tokens are refused by TeacherAccessGuard
 * (it is not on their allow-list). Fields marked @JsonIgnore on the entities
 * (password hashes) are never written.
 *
 * Student photos and B-Form files are referenced by their stored path, not copied
 * into the backup.
 */
@RestController
@RequestMapping("/api/backup")
public class BackupController {

    public static final int FORMAT = 2;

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
    @Autowired private AcademicSessionRepository academicSessionRepository;
    @Autowired private AnnouncementRepository announcementRepository;
    @Autowired private DiaryEntryRepository diaryEntryRepository;

    @GetMapping
    @Transactional(readOnly = true)
    public ResponseEntity<?> export(HttpServletRequest request) {
        Object attr = request.getAttribute(SchoolSessionService.SCHOOL_ID_ATTRIBUTE);
        String schoolId = attr == null ? null : String.valueOf(attr).trim();
        if (schoolId == null || schoolId.isEmpty()) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Collections.singletonMap("error", "Please log in again."));
        }

        Map<String, Object> school = new LinkedHashMap<>();
        schoolRepository.findBySchoolId(schoolId).ifPresent(s -> {
            school.put("schoolId", s.getSchoolId());
            school.put("name", s.getName());
            school.put("prefix", s.getPrefix());
            school.put("city", s.getCity());
            school.put("contact", s.getContact());
            school.put("schoolType", s.getSchoolType());
        });

        List<?> students = studentRepository.findBySchoolId(schoolId);
        List<?> staff = staffRepository.findBySchoolId(schoolId);
        List<?> attendance = attendanceRepository.findBySchoolId(schoolId);
        List<?> finance = financeRepository.findBySchoolId(schoolId);
        List<?> sessions = academicSessionRepository.findBySchoolIdOrderByStartMonthAsc(schoolId);

        Map<String, Object> exams = new LinkedHashMap<>();
        exams.put("papers", examPaperRepository.findBySchoolIdOrderByCreatedAtDescIdDesc(schoolId));
        exams.put("paperResults", examPaperResultRepository.findBySchoolId(schoolId));
        exams.put("results", examResultRepository.findBySchoolId(schoolId));
        exams.put("remarks", examRemarkRepository.findBySchoolId(schoolId));
        exams.put("dateSheet", examDateSheetRepository.findBySchoolIdOrderByExamDateAscStartTimeAscIdAsc(schoolId));
        exams.put("grading", examGradingRepository.findBySchoolId(schoolId).orElse(null));
        exams.put("timetables", classTimetableRepository.findBySchoolId(schoolId));
        exams.put("teacherTests", teacherTestRepository.findBySchoolIdOrderByUpdatedAtDesc(schoolId));

        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("school", schoolSettingsRepository.findBySchoolId(schoolId).orElse(null));
        settings.put("whatsapp", whatsAppConfigRepository.findBySchoolId(schoolId).orElse(null));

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

        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("students", size(students));
        counts.put("staff", size(staff));
        counts.put("attendance", size(attendance));
        counts.put("finance", size(finance));
        counts.put("examResults", size((Collection<?>) exams.get("results")));
        counts.put("sessions", size(sessions));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("app", "softschool-backup");
        body.put("format", FORMAT);
        body.put("source", "server");
        body.put("schoolId", schoolId);
        body.put("createdAt", Instant.now().toString());
        body.put("counts", counts);
        body.put("data", data);

        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    private static int size(Collection<?> c) {
        return c == null ? 0 : c.size();
    }
}
