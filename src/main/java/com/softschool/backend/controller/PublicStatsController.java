package com.softschool.backend.controller;

import com.softschool.backend.repository.SchoolRepository;
import com.softschool.backend.repository.StudentRepository;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** Public totals for the home page. Two numbers only, no school or student details. */
@RestController
public class PublicStatsController {

    private final SchoolRepository schools;
    private final StudentRepository students;
    private Map<String, Long> cached;
    private long cachedAt;

    public PublicStatsController(SchoolRepository schools, StudentRepository students) {
        this.schools = schools;
        this.students = students;
    }

    // Counted at most once a minute, however many visitors there are.
    @GetMapping("/api/public/stats")
    public synchronized Map<String, Long> stats() {
        if (cached == null || System.currentTimeMillis() - cachedAt > 60_000) {
            cached = Map.of("schools", schools.count(), "students", students.countAllActive());
            cachedAt = System.currentTimeMillis();
        }
        return cached;
    }
}
