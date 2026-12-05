package com.softschool.backend.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.softschool.backend.model.DeviceToken;
import com.softschool.backend.repository.DeviceTokenRepository;
import com.softschool.backend.security.SchoolSessionService;
import com.softschool.backend.security.TeacherAccessGuard;
import com.softschool.backend.service.ParentContext;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The Android app tells the server "this phone belongs to this logged-in user" so the server knows where
 * to send push notifications (see PushService).
 *
 *   POST /api/push/register           admin + teacher sessions     { "token": "...", "platform": "android" }
 *   POST /api/push/unregister         admin + teacher sessions     { "token": "..." }
 *   POST /api/parent/push/register    parent sessions              { "token": "...", "platform": "android" }
 *   POST /api/parent/push/unregister  parent sessions              { "token": "..." }
 *
 * Parents have their own paths because ParentAccessFilter keeps every parent token inside /api/parent/**.
 * The school and the user ALWAYS come from the signed session, never from the request body.
 */
@RestController
public class PushController {

    /** FCM registration tokens are URL-safe characters plus ':'; real ones are ~150-200 chars. */
    private static final Pattern TOKEN = Pattern.compile("^[A-Za-z0-9_:\\-.]{20,512}$");

    @Autowired private SchoolSessionService sessionService;
    @Autowired private ParentContext parentContext;
    @Autowired private DeviceTokenRepository tokens;

    // ───────────── admin + teacher ─────────────

    @PostMapping("/api/push/register")
    public ResponseEntity<?> registerStaff(@RequestBody JsonNode body, HttpServletRequest req) {
        Who w = staffWho(req);
        if (w == null) return error(HttpStatus.UNAUTHORIZED, "Please log in again.");
        String token = token(body);
        if (token == null) return error(HttpStatus.BAD_REQUEST, "Invalid push token.");
        upsert(w.schoolId, w.role, w.userKey, token, platform(body));
        return ResponseEntity.ok(Map.of("ok", true));
    }

    @PostMapping("/api/push/unregister")
    public ResponseEntity<?> unregisterStaff(@RequestBody JsonNode body, HttpServletRequest req) {
        Who w = staffWho(req);
        if (w == null) return error(HttpStatus.UNAUTHORIZED, "Please log in again.");
        String token = token(body);
        if (token != null) deleteIfOwner(w, token);
        return ResponseEntity.ok(Map.of("ok", true));
    }

    // ───────────── parents ─────────────

    @PostMapping("/api/parent/push/register")
    public ResponseEntity<?> registerParent(@RequestBody JsonNode body, HttpServletRequest req) {
        Who w = parentWho(req);
        if (w == null) return error(HttpStatus.UNAUTHORIZED, "Please log in again.");
        String token = token(body);
        if (token == null) return error(HttpStatus.BAD_REQUEST, "Invalid push token.");
        upsert(w.schoolId, w.role, w.userKey, token, platform(body));
        return ResponseEntity.ok(Map.of("ok", true));
    }

    @PostMapping("/api/parent/push/unregister")
    public ResponseEntity<?> unregisterParent(@RequestBody JsonNode body, HttpServletRequest req) {
        Who w = parentWho(req);
        if (w == null) return error(HttpStatus.UNAUTHORIZED, "Please log in again.");
        String token = token(body);
        if (token != null) deleteIfOwner(w, token);
        return ResponseEntity.ok(Map.of("ok", true));
    }

    // ───────────── internals ─────────────

    private static final class Who {
        final String schoolId, role, userKey;
        Who(String schoolId, String role, String userKey) {
            this.schoolId = schoolId;
            this.role = role;
            this.userKey = userKey;
        }
    }

    private Who staffWho(HttpServletRequest req) {
        String h = req.getHeader("Authorization");
        String t = h != null && h.startsWith("Bearer ") ? h.substring(7).trim() : null;
        SchoolSessionService.Principal p = sessionService.verifyToken(t);
        if (p == null || p.getSchoolId() == null || p.getSchoolId().isBlank()) return null;
        if (ParentContext.isParent(p)) return null;                       // parents use /api/parent/push/*
        if (TeacherAccessGuard.isTeacher(p)) {
            String staffId = p.getUsername().substring(TeacherAccessGuard.PREFIX.length());
            return staffId.isBlank() ? null : new Who(p.getSchoolId(), DeviceToken.ROLE_TEACHER, staffId);
        }
        return new Who(p.getSchoolId(), DeviceToken.ROLE_ADMIN, "admin");  // same rule as the other controllers
    }

    private Who parentWho(HttpServletRequest req) {
        ParentContext.Ctx ctx = parentContext.resolve(req);
        if (ctx == null || ctx.schoolId == null || ctx.phone == null || ctx.phone.isBlank()) return null;
        return new Who(ctx.schoolId, DeviceToken.ROLE_PARENT, ctx.phone);
    }

    /** One row per token. If the phone was used by someone else before, it now belongs to this user. */
    private void upsert(String schoolId, String role, String userKey, String token, String platform) {
        try {
            save(tokens.findByToken(token).orElseGet(DeviceToken::new), schoolId, role, userKey, token, platform);
        } catch (DataIntegrityViolationException race) {
            // two registrations of the same token at once: the other one won, so just update that row
            tokens.findByToken(token).ifPresent(d -> save(d, schoolId, role, userKey, token, platform));
        }
    }

    private void save(DeviceToken d, String schoolId, String role, String userKey, String token, String platform) {
        d.setSchoolId(schoolId);
        d.setRole(role);
        d.setUserKey(userKey);
        d.setToken(token);
        d.setPlatform(platform);
        d.setLastSeenAt(Instant.now());
        tokens.save(d);
    }

    /** A user can only remove their own phone. */
    private void deleteIfOwner(Who w, String token) {
        tokens.findByToken(token)
                .filter(d -> w.schoolId.equals(d.getSchoolId()) && w.role.equals(d.getRole()) && w.userKey.equals(d.getUserKey()))
                .ifPresent(tokens::delete);
    }

    private String token(JsonNode body) {
        String t = body == null ? "" : body.path("token").asText("").trim();
        return TOKEN.matcher(t).matches() ? t : null;
    }

    private String platform(JsonNode body) {
        String p = body == null ? "" : body.path("platform").asText("android").trim().toLowerCase();
        return p.isEmpty() ? "android" : (p.length() > 16 ? p.substring(0, 16) : p);
    }

    private ResponseEntity<?> error(HttpStatus s, String msg) {
        return ResponseEntity.status(s).body(Map.of("error", msg));
    }
}
