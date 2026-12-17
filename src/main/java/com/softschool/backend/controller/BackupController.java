package com.softschool.backend.controller;

import com.softschool.backend.security.SchoolSessionService;
import com.softschool.backend.service.BackupService;
import com.softschool.backend.service.DailyBackupService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Collections;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * BACKUP  (Settings > Backup)
 *
 *   GET  /api/backup                    the full backup of the school as JSON (Export Backup:
 *                                       Google Drive or Local). Content: see BackupService.
 *   GET  /api/backup/daily              daily automatic backup: on/off, the school's backup time,
 *                                       Google account, last and next backup
 *   POST /api/backup/daily/connect      turn it on   body: { "code": "<Google one-time code>", "redirectUri": "postmessage" }
 *   POST /api/backup/daily/disable      turn it off
 *   POST /api/backup/daily/run          back up now (goes into the same queue)
 *
 * Security: /api/backup is in SchoolAuthFilter's protected list, so every call needs the
 * school's own session token and the school always comes from that token, never from the URL.
 * Teacher tokens are refused by TeacherAccessGuard (not on their allow-list).
 */
@RestController
@RequestMapping("/api/backup")
public class BackupController {

    private static final Logger log = LoggerFactory.getLogger(BackupController.class);

    @Autowired private BackupService backupService;
    @Autowired private DailyBackupService dailyBackupService;

    @GetMapping
    public ResponseEntity<?> export(HttpServletRequest request) {
        String schoolId = schoolId(request);
        if (schoolId == null) return loginAgain();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(backupService.buildBackup(schoolId, "server"));
    }

    @GetMapping("/daily")
    public ResponseEntity<?> dailyStatus(HttpServletRequest request) {
        String schoolId = schoolId(request);
        if (schoolId == null) return loginAgain();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(dailyBackupService.status(schoolId));
    }

    @PostMapping("/daily/connect")
    public ResponseEntity<?> dailyConnect(HttpServletRequest request, @RequestBody(required = false) Map<String, Object> body) {
        String schoolId = schoolId(request);
        if (schoolId == null) return loginAgain();
        String code = body == null || body.get("code") == null ? null : String.valueOf(body.get("code"));
        String redirectUri = body == null || body.get("redirectUri") == null ? "postmessage" : String.valueOf(body.get("redirectUri"));
        return handle(() -> dailyBackupService.connect(schoolId, code, redirectUri));
    }

    @PostMapping("/daily/disable")
    public ResponseEntity<?> dailyDisable(HttpServletRequest request) {
        String schoolId = schoolId(request);
        if (schoolId == null) return loginAgain();
        return handle(() -> dailyBackupService.disable(schoolId));
    }

    @PostMapping("/daily/run")
    public ResponseEntity<?> dailyRunNow(HttpServletRequest request) {
        String schoolId = schoolId(request);
        if (schoolId == null) return loginAgain();
        return handle(() -> dailyBackupService.runNow(schoolId));
    }

    // ───────────── helpers ─────────────

    private interface Action {
        Map<String, Object> run() throws Exception;
    }

    private ResponseEntity<?> handle(Action action) {
        try {
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(action.run());
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Collections.singletonMap("error", e.getMessage()));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Collections.singletonMap("error", e.getMessage()));
        } catch (Exception e) {
            log.warn("Daily backup request failed", e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Collections.singletonMap("error", "Something went wrong. Please try again."));
        }
    }

    private static String schoolId(HttpServletRequest request) {
        Object attr = request.getAttribute(SchoolSessionService.SCHOOL_ID_ATTRIBUTE);
        String id = attr == null ? null : String.valueOf(attr).trim();
        return id == null || id.isEmpty() ? null : id;
    }

    private static ResponseEntity<?> loginAgain() {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Collections.singletonMap("error", "Please log in again."));
    }
}
