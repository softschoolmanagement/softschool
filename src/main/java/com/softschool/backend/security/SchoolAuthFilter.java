package com.softschool.backend.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;

/**
 * Authentication and tenant-boundary filter for all school operational APIs.
 *
 * This intentionally runs before controllers: a request cannot reach a
 * student/staff/finance/attendance/biometric/settings handler without a
 * server-issued school session. Any schoolId in a query, path, or JSON body
 * must match the school embedded in that signed session.
 *
 * Runs after CorsHeaderFilter so a rejection here (401/403) still reaches
 * the browser as that real status code instead of being masked as a CORS
 * failure.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public class SchoolAuthFilter extends OncePerRequestFilter {
    private static final long MAX_INSPECTED_BODY_BYTES = 16L * 1024L * 1024L;
    private static final Set<String> PROTECTED_PREFIXES = Set.of(
            "/api/students", "/api/staff", "/api/finance", "/api/attendance",
            "/api/biometric", "/api/settings", "/api/exams", "/api/whatsapp",
            "/api/backup", "/api/timetable",
            // Academic sessions were reachable without a login (only the schoolId in the URL was trusted).
            "/api/sessions");

    @Autowired
    private SchoolSessionService sessionService;

    @Autowired
    private TeacherAccessGuard teacherAccessGuard;

    @Autowired
    private PortalAccessGuard portalAccessGuard;

    @Autowired
    private com.softschool.backend.repository.SchoolRepository schoolRepository;

    // school -> [blocked(1/0), offlineOnly(1/0), checkedAtMillis]; refreshed every 15 s so a block takes effect almost at once
    private final java.util.concurrent.ConcurrentHashMap<String, long[]> schoolState = new java.util.concurrent.ConcurrentHashMap<>();

    private long[] stateOf(String schoolId) {
        long[] st = schoolState.get(schoolId);
        long now = System.currentTimeMillis();
        if (st != null && now - st[2] < 15000) return st;
        long blocked = 0, offlineOnly = 0;
        try {
            com.softschool.backend.model.School sc = schoolRepository.findBySchoolId(schoolId).orElse(null);
            if (sc != null) {
                blocked = "blocked".equalsIgnoreCase(sc.getStatus()) ? 1 : 0;
                offlineOnly = (Boolean.TRUE.equals(sc.getOfflineApp()) && !Boolean.TRUE.equals(sc.getDatabaseSupported())) ? 1 : 0;
            }
        } catch (Exception e) { return st != null ? st : new long[]{0, 0, now}; }   // database trouble: do not lock anybody out
        st = new long[]{blocked, offlineOnly, now};
        schoolState.put(schoolId, st);
        return st;
    }

    private static boolean fromApp(HttpServletRequest r) {
        String o = r.getHeader("Origin");
        if (o == null || o.isEmpty()) o = r.getHeader("Referer");
        if (o == null || o.isEmpty()) return true;                     // no browser headers (agents, same-site GET): not treated as the website
        o = o.trim().toLowerCase();
        return o.startsWith("https://localhost") || o.startsWith("http://localhost") || o.startsWith("capacitor://localhost") || o.startsWith("ionic://localhost");
    }

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        if (!isProtectedPath(request.getRequestURI()) || "OPTIONS".equalsIgnoreCase(request.getMethod())) {
            filterChain.doFilter(request, response);
            return;
        }

        // MEDIA TOKEN — <img src> tags cannot send the Authorization header, so
        // GET /api/students/{regNo}/photo|bform also accepts a short-lived,
        // school-bound ?mt= token (see SchoolSessionService#issueMediaToken).
        // Anything else, or a request without ?mt=, goes through the normal
        // Bearer check below exactly as before.
        if ("GET".equalsIgnoreCase(request.getMethod()) && isMediaPath(request.getRequestURI())) {
            String mediaToken = request.getParameter("mt");
            if (mediaToken != null && !mediaToken.isBlank()) {
                String mediaSchoolId = sessionService.verifyMediaToken(mediaToken.trim());
                if (mediaSchoolId == null) {
                    writeError(response, HttpServletResponse.SC_UNAUTHORIZED,
                            "Media link expired. Please refresh the page.");
                    return;
                }
                String requested = request.getParameter("schoolId");
                if (requested != null && !mediaSchoolId.equals(requested.trim())) {
                    writeError(response, HttpServletResponse.SC_FORBIDDEN,
                            "This file belongs to a different school.");
                    return;
                }
                request.setAttribute(SchoolSessionService.SCHOOL_ID_ATTRIBUTE, mediaSchoolId);
                filterChain.doFilter(request, response);
                return;
            }
        }

        String authorization = request.getHeader("Authorization");
        String token = authorization != null && authorization.startsWith("Bearer ")
                ? authorization.substring("Bearer ".length()).trim() : null;
        SchoolSessionService.Principal principal = sessionService.verifyToken(token);
        if (principal == null) {
            writeError(response, HttpServletResponse.SC_UNAUTHORIZED,
                    "Missing or expired school session. Please log in again.");
            return;
        }

        String schoolId = principal.getSchoolId();
        long[] schoolFlags = stateOf(schoolId);
        if (schoolFlags[0] == 1) {                                     // blocked by the super admin: every open session is cut off
            writeError(response, HttpServletResponse.SC_FORBIDDEN, "blocked");
            return;
        }
        if (schoolFlags[1] == 1 && !fromApp(request)) {                // offline-only school: the website is not allowed
            writeError(response, HttpServletResponse.SC_FORBIDDEN, "offline_only");
            return;
        }
        String requestedSchoolId = request.getParameter("schoolId");
        if (requestedSchoolId != null && !schoolId.equals(requestedSchoolId.trim())) {
            writeError(response, HttpServletResponse.SC_FORBIDDEN,
                    "The requested school does not match the authenticated school.");
            return;
        }

        if (isSettingsPath(request.getRequestURI())) {
            String pathSchoolId = settingsPathSchoolId(request.getRequestURI());
            if (pathSchoolId != null && !schoolId.equals(pathSchoolId)) {
                writeError(response, HttpServletResponse.SC_FORBIDDEN,
                        "The requested school does not match the authenticated school.");
                return;
            }
        }

        // Teacher sessions are restricted to a tiny allow-list (see TeacherAccessGuard).
        boolean teacher = TeacherAccessGuard.isTeacher(principal);
        if (teacher && !hasJsonBody(request)) {
            String denied = teacherAccessGuard.violation(principal, request.getMethod(), request.getRequestURI(), null);
            if (denied != null) {
                writeError(response, HttpServletResponse.SC_FORBIDDEN, denied);
                return;
            }
        }

        // Staff portal sessions (Accountant, Receptionist ...): see PortalAccessGuard.
        if (PortalAccessGuard.isPortal(principal)) {
            String denied = portalAccessGuard.violation(principal, request.getMethod(), request.getRequestURI());
            if (denied != null) {
                writeError(response, "portal_session_ended".equals(denied)
                        ? HttpServletResponse.SC_UNAUTHORIZED : HttpServletResponse.SC_FORBIDDEN, denied);
                return;
            }
        }

        HttpServletRequest downstreamRequest = request;
        if (hasJsonBody(request)) {
            if (request.getContentLengthLong() > MAX_INSPECTED_BODY_BYTES) {
                writeError(response, HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE,
                        "Request body is too large.");
                return;
            }
            CachedBodyHttpServletRequest cached = new CachedBodyHttpServletRequest(request);
            if (!bodySchoolIdsMatch(cached.getCachedBody(), schoolId)) {
                writeError(response, HttpServletResponse.SC_FORBIDDEN,
                        "The request body does not match the authenticated school.");
                return;
            }
            if (teacher) {
                String denied = teacherAccessGuard.violation(principal, request.getMethod(), request.getRequestURI(),
                        new String(cached.getCachedBody(), StandardCharsets.UTF_8));
                if (denied != null) {
                    writeError(response, HttpServletResponse.SC_FORBIDDEN, denied);
                    return;
                }
            }
            downstreamRequest = cached;
        }

        downstreamRequest.setAttribute(SchoolSessionService.SCHOOL_ID_ATTRIBUTE, schoolId);
        filterChain.doFilter(downstreamRequest, response);
    }

    private static final java.util.regex.Pattern MEDIA_PATH =
            java.util.regex.Pattern.compile("^/api/students/[^/]+/(photo|bform)$");

    private boolean isMediaPath(String uri) {
        return uri != null && MEDIA_PATH.matcher(uri).matches();
    }

    private boolean isProtectedPath(String uri) {
        if (uri == null) return false;
        for (String prefix : PROTECTED_PREFIXES) {
            if (uri.equals(prefix) || uri.startsWith(prefix + "/")) return true;
        }
        return false;
    }

    private boolean isSettingsPath(String uri) {
        return uri != null && (uri.equals("/api/settings") || uri.startsWith("/api/settings/"));
    }

    private String settingsPathSchoolId(String uri) {
        if (!isSettingsPath(uri)) return null;
        String remainder = uri.substring("/api/settings/".length());
        int slash = remainder.indexOf('/');
        return slash >= 0 ? remainder.substring(0, slash) : remainder;
    }

    private boolean hasJsonBody(HttpServletRequest request) {
        String method = request.getMethod();
        String contentType = request.getContentType();
        return ("POST".equalsIgnoreCase(method) || "PUT".equalsIgnoreCase(method)
                || "PATCH".equalsIgnoreCase(method))
                && contentType != null && contentType.toLowerCase().contains("application/json");
    }

    private boolean bodySchoolIdsMatch(byte[] body, String authenticatedSchoolId) {
        if (body == null || body.length == 0) return true;
        try {
            JsonNode root = objectMapper.readTree(new String(body, StandardCharsets.UTF_8));
            return bodySchoolIdsMatch(root, authenticatedSchoolId);
        } catch (IOException ex) {
            // Let Spring's normal JSON validation produce the client error.
            return true;
        }
    }

    private boolean bodySchoolIdsMatch(JsonNode node, String authenticatedSchoolId) {
        if (node == null) return true;
        if (node.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                if ("schoolId".equalsIgnoreCase(field.getKey()) && !field.getValue().isNull()) {
                    if (!field.getValue().isTextual()
                            || !authenticatedSchoolId.equals(field.getValue().asText().trim())) return false;
                }
                if (!bodySchoolIdsMatch(field.getValue(), authenticatedSchoolId)) return false;
            }
        } else if (node.isArray()) {
            for (JsonNode child : node) {
                if (!bodySchoolIdsMatch(child, authenticatedSchoolId)) return false;
            }
        }
        return true;
    }

    private void writeError(HttpServletResponse response, int status, String message) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        response.getWriter().write("{\"error\":\"" + message + "\"}");
    }
}
