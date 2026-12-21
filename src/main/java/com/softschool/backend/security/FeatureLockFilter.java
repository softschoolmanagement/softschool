package com.softschool.backend.security;

import com.softschool.backend.service.PlanEnforcementService;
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
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Refuses the routes of a feature the super admin has locked for the school: Diary, Timetable,
 * Portals and Website Management. These routes are spread over many controllers (admin, teacher,
 * parent and public website), so they are checked here once.
 *
 * The school comes from the signed session, or from the address for the public website routes.
 * A request without a valid session is passed on: its controller answers 401 as before.
 *
 * (Portal sign-in and open portal sessions are ended by PortalAccessService#resolve.)
 * Runs after CorsHeaderFilter and SchoolAuthFilter.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 25)
public class FeatureLockFilter extends OncePerRequestFilter {

    private static final long CACHE_MILLIS = 15_000;   // a change by the super admin applies within 15 s

    private static final Pattern DIARY = Pattern.compile(
            "^/api/diary(/.*)?$|^/api/parent/children/[^/]+/diary(/.*)?$|^/api/whatsapp/(diary/.*|send/group/?)$");
    private static final Pattern TIMETABLE = Pattern.compile(
            "^/api/timetable(/.*)?$|^/api/parent/children/[^/]+/timetable/?$|^/api/parent-admin/timetable(/.*)?$");
    private static final Pattern WEBSITE = Pattern.compile("^/api/settings/[^/]+/website(/.*)?$");
    private static final Pattern PUBLIC_WEBSITE = Pattern.compile("^/api/public/website/([^/]+)(/.*)?$");
    private static final Pattern PORTALS = Pattern.compile(
            "^/api/settings/[^/]+/portals/?$|^/api/staff/portal-username-available/?$|^/api/staff/[^/]+/portal-account/?$");

    @Autowired
    private SchoolSessionService sessionService;

    @Autowired
    private PlanEnforcementService planEnforcementService;

    private record Cached(boolean locked, long at) { }
    private final ConcurrentHashMap<String, Cached> cache = new ConcurrentHashMap<>();

    /** The feature a route belongs to, or null when the route is not lockable here. */
    static String featureOf(String method, String path) {
        if (path == null || !path.startsWith("/api/")) return null;
        if (DIARY.matcher(path).matches()) return PlanEnforcementService.FEATURE_DIARY;
        if (TIMETABLE.matcher(path).matches()) return PlanEnforcementService.FEATURE_TIMETABLE;
        if (WEBSITE.matcher(path).matches() || PUBLIC_WEBSITE.matcher(path).matches()) {
            return PlanEnforcementService.FEATURE_WEBSITE;
        }
        // Taking a portal away from a staff member stays possible while Portals is locked.
        if (PORTALS.matcher(path).matches() && !"DELETE".equalsIgnoreCase(method)) {
            return PlanEnforcementService.FEATURE_PORTALS;
        }
        return null;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = pathOf(request);
        String feature = "OPTIONS".equalsIgnoreCase(request.getMethod()) ? null : featureOf(request.getMethod(), path);
        String schoolId = feature == null ? null : schoolOf(request, path);
        if (schoolId != null && isLocked(schoolId, feature)) {
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            response.setContentType("application/json");
            response.setCharacterEncoding("UTF-8");
            response.getWriter().write("{\"error\":\"This feature is not available for your school.\","
                    + "\"code\":\"feature_locked\",\"featureKey\":\"" + feature + "\"}");
            return;
        }
        chain.doFilter(request, response);
    }

    /** Decoded path, so an encoded address (%64iary) is matched the same way as the controllers match it. */
    private static String pathOf(HttpServletRequest request) {
        String p = request.getServletPath();
        if (request.getPathInfo() != null) p = (p == null ? "" : p) + request.getPathInfo();
        return p == null || p.isEmpty() ? request.getRequestURI() : p;
    }

    private String schoolOf(HttpServletRequest request, String path) {
        Matcher m = PUBLIC_WEBSITE.matcher(path);
        if (m.matches()) return m.group(1);
        String h = request.getHeader("Authorization");
        SchoolSessionService.Principal p = sessionService.verifyToken(
                h != null && h.startsWith("Bearer ") ? h.substring("Bearer ".length()).trim() : null);
        return p == null ? null : p.getSchoolId();
    }

    private boolean isLocked(String schoolId, String feature) {
        long now = System.currentTimeMillis();
        if (cache.size() > 10_000) cache.clear();      // public addresses can carry any school id
        String key = feature + "|" + schoolId;
        Cached c = cache.get(key);
        if (c != null && now - c.at() < CACHE_MILLIS) return c.locked();
        boolean locked;
        try {
            locked = planEnforcementService.isLocked(schoolId, feature);
        } catch (RuntimeException e) {                 // database trouble: keep the last answer, never lock anybody out
            return c != null && c.locked();
        }
        cache.put(key, new Cached(locked, now));
        return locked;
    }
}
