package com.softschool.backend.security;

import com.softschool.backend.service.PortalAccessService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Limits what a staff PORTAL session (Accountant, Receptionist ...) can do through the
 * protected /api routes (see SchoolAuthFilter). Called for every request whose session
 * username starts with "portal:".
 *
 *  - The account must still be valid (same username and password, portal not removed,
 *    staff not archived) - otherwise every request is refused.
 *  - Portal management is admin-only: Settings > Portals and the staff portal-account
 *    routes are always refused.
 *  - Reading (GET) is allowed: pages read each other's data (Fees & Finance lists students,
 *    the dashboard reads finance ...).
 *  - Changing data (POST / PUT / DELETE) needs one of the pages that legitimately write to
 *    that part of the API.
 *
 * Feature-level limits (for example "Record fee payments" but not "Waive late fines" inside
 * Fees & Finance) are applied on the pages themselves by portal-guard.js.
 */
@Component
public class PortalAccessGuard {

    @Autowired
    private PortalAccessService portalAccessService;

    private static final Pattern ADMIN_ONLY = Pattern.compile(
            "^/api/settings/[^/]+/portals$|^/api/staff/portal-username-available$|^/api/staff/[^/]+/portal-account$");

    /** API prefix -> pages whose screens change data there. */
    private static final Map<String, List<String>> WRITERS = new LinkedHashMap<>();
    static {
        WRITERS.put("/api/students",   List.of("students", "finance", "settings"));
        WRITERS.put("/api/staff",      List.of("staff", "finance", "settings"));
        WRITERS.put("/api/attendance", List.of("attendance", "settings"));
        WRITERS.put("/api/biometric",  List.of("attendance"));
        WRITERS.put("/api/finance",    List.of("finance"));
        WRITERS.put("/api/timetable",  List.of("settings"));
        WRITERS.put("/api/exams",      List.of("examination"));
        WRITERS.put("/api/settings",   List.of("settings"));
        WRITERS.put("/api/sessions",   List.of("settings"));
        WRITERS.put("/api/backup",     List.of("settings"));
        WRITERS.put("/api/whatsapp",   List.of("settings", "attendance", "announcements", "examination"));
    }

    public static boolean isPortal(SchoolSessionService.Principal p) {
        return p != null && PortalAccessService.isPortalUsername(p.getUsername());
    }

    /** Returns null when the request is allowed, otherwise the reason it is refused. */
    public String violation(SchoolSessionService.Principal p, String method, String uri) {
        PortalAccessService.PortalUser user = portalAccessService.fromSession(p.getSchoolId(), p.getUsername());
        if (user == null) {
            return "portal_session_ended";
        }
        if (uri == null) return "Not allowed for your portal.";
        if (ADMIN_ONLY.matcher(uri).matches()) {
            return "Only the school admin can manage portals.";
        }
        if ("GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method) || "OPTIONS".equalsIgnoreCase(method)) {
            return null;
        }
        for (Map.Entry<String, List<String>> e : WRITERS.entrySet()) {
            String prefix = e.getKey();
            if (uri.equals(prefix) || uri.startsWith(prefix + "/")) {
                for (String page : e.getValue()) {
                    if (user.hasPage(page)) return null;
                }
                return "Your portal (" + user.roleName + ") cannot change this.";
            }
        }
        return null;
    }
}
