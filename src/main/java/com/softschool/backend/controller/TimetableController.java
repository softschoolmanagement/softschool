package com.softschool.backend.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.softschool.backend.model.ClassTimetable;
import com.softschool.backend.model.Staff;
import com.softschool.backend.repository.ClassTimetableRepository;
import com.softschool.backend.repository.StaffRepository;
import com.softschool.backend.security.SchoolSessionService;
import com.softschool.backend.security.TeacherAccessGuard;
import com.softschool.backend.service.TimetableRules;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.*;

/**
 * Weekly class timetables. SchoolAuthFilter protects /api/timetable and sets the school from the session.
 *
 *   GET    /api/timetable                     every class of the school
 *   GET    /api/timetable/class?name=         one class
 *   PUT    /api/timetable/class?name=&force=  save; 409 on a teacher clash unless force=true
 *   DELETE /api/timetable/class?name=
 *   GET    /api/timetable/mine                the signed-in teacher's own week
 */
@RestController
@RequestMapping("/api/timetable")
public class TimetableController {

    private static final int MAX_CHARS = 100_000;

    @Autowired private ClassTimetableRepository repository;
    @Autowired private StaffRepository staffRepository;
    @Autowired private SchoolSessionService sessionService;

    private final ObjectMapper mapper = new ObjectMapper();

    @GetMapping
    public ResponseEntity<?> all(HttpServletRequest req) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (ClassTimetable t : repository.findBySchoolId(school(req))) out.add(view(t));
        return ResponseEntity.ok(out);
    }

    @GetMapping("/class")
    public ResponseEntity<?> one(@RequestParam String name, HttpServletRequest req) {
        return repository.findBySchoolIdAndClassNameIgnoreCase(school(req), name.trim())
                .<ResponseEntity<?>>map(t -> ResponseEntity.ok(view(t)))
                .orElseGet(() -> error(HttpStatus.NOT_FOUND, "No timetable for this class yet."));
    }

    @PutMapping("/class")
    public ResponseEntity<?> save(@RequestParam String name, @RequestParam(defaultValue = "false") boolean force,
                                  @RequestBody JsonNode body, HttpServletRequest req) throws Exception {
        String schoolId = school(req), cls = name.trim();
        if (cls.isEmpty() || cls.length() > 100) return error(HttpStatus.BAD_REQUEST, "A class name of up to 100 characters is required.");
        String problem = TimetableRules.validate(body);
        if (problem != null) return error(HttpStatus.BAD_REQUEST, problem);
        String payload = mapper.writeValueAsString(body);
        if (payload.length() > MAX_CHARS) return error(HttpStatus.PAYLOAD_TOO_LARGE, "This timetable is too large.");

        if (!force) {
            Map<String, JsonNode> others = payloads(schoolId);
            others.keySet().removeIf(k -> k.equalsIgnoreCase(cls));
            List<String> clashes = TimetableRules.clashes(body, others);
            if (!clashes.isEmpty()) {
                return ResponseEntity.status(HttpStatus.CONFLICT)
                        .body(Map.of("error", "Teacher clash.", "clashes", clashes));
            }
        }

        ClassTimetable t = repository.findBySchoolIdAndClassNameIgnoreCase(schoolId, cls).orElseGet(() -> {
            ClassTimetable fresh = new ClassTimetable();
            fresh.setSchoolId(schoolId);
            fresh.setClassName(cls);
            return fresh;
        });
        t.setPayloadJson(payload);
        t.setUpdatedAt(Instant.now());
        repository.save(t);
        return ResponseEntity.ok(view(t));
    }

    @DeleteMapping("/class")
    public ResponseEntity<?> delete(@RequestParam String name, HttpServletRequest req) {
        repository.findBySchoolIdAndClassNameIgnoreCase(school(req), name.trim()).ifPresent(repository::delete);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/mine")
    public ResponseEntity<?> mine(HttpServletRequest req) {
        String auth = req.getHeader("Authorization");
        SchoolSessionService.Principal p = sessionService.verifyToken(
                auth != null && auth.startsWith("Bearer ") ? auth.substring(7).trim() : null);
        if (p == null || !TeacherAccessGuard.isTeacher(p)) return error(HttpStatus.FORBIDDEN, "Teachers only.");
        String staffId = p.getUsername().substring(TeacherAccessGuard.PREFIX.length());
        Staff staff = staffRepository.findByStaffIdAndSchoolId(staffId, p.getSchoolId()).orElse(null);
        if (staff == null) return error(HttpStatus.FORBIDDEN, "This teacher account is no longer active.");
        String name = staff.getName() == null ? "" : staff.getName().trim();
        return ResponseEntity.ok(TimetableRules.teacherWeek(staffId, name, payloads(p.getSchoolId())));
    }

    private String school(HttpServletRequest req) {
        return (String) req.getAttribute(SchoolSessionService.SCHOOL_ID_ATTRIBUTE);
    }

    private Map<String, JsonNode> payloads(String schoolId) {
        Map<String, JsonNode> out = new TreeMap<>();
        for (ClassTimetable t : repository.findBySchoolId(schoolId)) out.put(t.getClassName(), read(t));
        return out;
    }

    private JsonNode read(ClassTimetable t) {
        try { return mapper.readTree(t.getPayloadJson()); }
        catch (Exception e) { return mapper.createObjectNode(); }   // a damaged row shows as empty
    }

    private Map<String, Object> view(ClassTimetable t) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("className", t.getClassName());
        m.put("updatedAt", t.getUpdatedAt().toString());
        m.put("timetable", read(t));
        return m;
    }

    private static ResponseEntity<?> error(HttpStatus status, String message) {
        return ResponseEntity.status(status).body(Map.of("error", message));
    }
}
