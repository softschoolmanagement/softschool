package com.softschool.backend.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.softschool.backend.model.SchoolSettings;
import com.softschool.backend.model.Staff;
import com.softschool.backend.repository.SchoolSettingsRepository;
import com.softschool.backend.repository.StaffRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Staff portal accounts (Settings > Portals + Staff Management > Portal Access).
 *
 * A portal user signs in with their own username and password (SchoolAuthController
 * #portalLogin) and gets a normal school session whose username is
 *     "portal:<staffId>:<fingerprint>"
 * The fingerprint is taken from the account's current username and password hash, so
 * changing either one (or removing the portal) ends every session that was opened with
 * the old details - the session tokens themselves never expire.
 *
 * What the person may use = the portal's pages and features (SchoolSettings.portalConfig)
 * plus this person's own extra features, minus the ones taken away (Staff.portalAccess).
 */
@Service
public class PortalAccessService {

    public static final String PREFIX = "portal:";

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long CACHE_MILLIS = 15_000;

    @Autowired
    private StaffRepository staffRepository;

    @Autowired
    private SchoolSettingsRepository schoolSettingsRepository;

    @Autowired
    private PlanEnforcementService planEnforcementService;

    /** The signed-in portal user, as the pages and the request guard see them. */
    public static final class PortalUser {
        public String staffId;
        public String staffName;
        public String portalId;
        public String roleName;
        /** page -> features this person may use */
        public Map<String, List<String>> access = new LinkedHashMap<>();
        /** page -> feature -> names of the portals that include it (for "accessible to ...") */
        public Map<String, Map<String, List<String>>> whoHas = new LinkedHashMap<>();
        public String schoolName;
        public boolean hasPage(String page) {
            List<String> f = access.get(page);
            return f != null && !f.isEmpty();
        }
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("staffId", staffId);
            m.put("staffName", staffName);
            m.put("portalId", portalId);
            m.put("roleName", roleName);
            m.put("access", access);
            m.put("whoHas", whoHas);
            m.put("schoolName", schoolName);
            return m;
        }
    }

    private static final class Cached {
        final PortalUser user; final long at;
        Cached(PortalUser user, long at) { this.user = user; this.at = at; }
    }
    private final ConcurrentHashMap<String, Cached> cache = new ConcurrentHashMap<>();

    public static boolean isPortalUsername(String username) {
        return username != null && username.startsWith(PREFIX);
    }

    /** "portal:<staffId>:<fingerprint>" for a fresh session. */
    public static String sessionUsername(Staff staff) {
        return PREFIX + staff.getStaffId() + ":" + fingerprint(staff);
    }

    /** Short, one-way tag of the account's sign-in details (never the hash itself). */
    public static String fingerprint(Staff staff) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest((String.valueOf(staff.getPortalUsername()).toLowerCase() + "|"
                    + String.valueOf(staff.getPortalPasswordHash())).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; i++) sb.append(String.format("%02x", d[i]));
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * The portal user behind a session username, or null when the account no longer
     * exists, was archived, lost its portal, or its username/password changed since
     * the session was opened. Cached for a few seconds (the guard calls this on every request).
     */
    public PortalUser fromSession(String schoolId, String sessionUsername) {
        if (!isPortalUsername(sessionUsername)) return null;
        String rest = sessionUsername.substring(PREFIX.length());
        int colon = rest.lastIndexOf(':');
        if (colon <= 0) return null;
        String staffId = rest.substring(0, colon);
        String fp = rest.substring(colon + 1);

        String key = schoolId + "|" + sessionUsername;
        long now = System.currentTimeMillis();
        Cached c = cache.get(key);
        if (c != null && now - c.at < CACHE_MILLIS) return c.user;

        PortalUser user = null;
        Staff staff = staffRepository.findByStaffIdAndSchoolId(staffId, schoolId).orElse(null);
        if (staff != null && staff.getPortalUsername() != null && fp.equals(fingerprint(staff))) {
            user = resolve(staff);
        }
        cache.put(key, new Cached(user, now));
        return user;
    }

    /** Works out a staff member's portal access, or null when they have no usable portal. */
    public PortalUser resolve(Staff staff) {
        if (staff == null || staff.getPortalId() == null || Boolean.TRUE.equals(staff.getArchived())) return null;
        if (staff.getPortalPasswordHash() == null || staff.getPortalPasswordHash().isEmpty()) return null;
        // Portals add-on switched off by the super admin: nobody can sign in, and open sessions end.
        if (planEnforcementService.isLocked(staff.getSchoolId(), PlanEnforcementService.FEATURE_PORTALS)) return null;
        SchoolSettings settings = schoolSettingsRepository.findBySchoolId(staff.getSchoolId()).orElse(null);
        if (settings == null || settings.getPortalConfig() == null) return null;

        JsonNode portals;
        try {
            portals = JSON.readTree(settings.getPortalConfig()).path("portals");
        } catch (Exception e) {
            return null;
        }
        JsonNode mine = null;
        PortalUser u = new PortalUser();
        for (JsonNode p : portals) {
            String name = p.path("name").asText("");
            if (staff.getPortalId().equals(p.path("id").asText())) mine = p;
            // who has what: every portal of the school, by name
            Iterator<Map.Entry<String, JsonNode>> pages = p.path("pages").fields();
            while (pages.hasNext()) {
                Map.Entry<String, JsonNode> e = pages.next();
                Map<String, List<String>> byFeature = u.whoHas.computeIfAbsent(e.getKey(), k -> new LinkedHashMap<>());
                for (JsonNode f : e.getValue()) {
                    List<String> names = byFeature.computeIfAbsent(f.asText(), k -> new ArrayList<>());
                    if (!names.contains(name)) names.add(name);
                }
            }
        }
        if (mine == null) return null;

        // portal features + this person's own extras - this person's removals
        Map<String, Set<String>> eff = new LinkedHashMap<>();
        Iterator<Map.Entry<String, JsonNode>> it = mine.path("pages").fields();
        while (it.hasNext()) {
            Map.Entry<String, JsonNode> e = it.next();
            Set<String> set = eff.computeIfAbsent(e.getKey(), k -> new LinkedHashSet<>());
            for (JsonNode f : e.getValue()) set.add(f.asText());
        }
        JsonNode personal = null;
        try {
            if (staff.getPortalAccess() != null) personal = JSON.readTree(staff.getPortalAccess());
        } catch (Exception e) {
            personal = null;
        }
        if (personal != null) {
            Iterator<Map.Entry<String, JsonNode>> add = personal.path("add").fields();
            while (add.hasNext()) {
                Map.Entry<String, JsonNode> e = add.next();
                Set<String> set = eff.computeIfAbsent(e.getKey(), k -> new LinkedHashSet<>());
                for (JsonNode f : e.getValue()) set.add(f.asText());
            }
            Iterator<Map.Entry<String, JsonNode>> rem = personal.path("remove").fields();
            while (rem.hasNext()) {
                Map.Entry<String, JsonNode> e = rem.next();
                Set<String> set = eff.get(e.getKey());
                if (set == null) continue;
                for (JsonNode f : e.getValue()) set.remove(f.asText());
            }
        }
        for (Map.Entry<String, Set<String>> e : eff.entrySet()) {
            if (!e.getValue().isEmpty()) u.access.put(e.getKey(), new ArrayList<>(e.getValue()));
        }
        // The Portals section of Settings is admin-only, whatever the data says.
        List<String> settingsFeatures = u.access.get("settings");
        if (settingsFeatures != null) settingsFeatures.remove("portals");

        u.staffId = staff.getStaffId();
        u.staffName = staff.getName();
        u.portalId = staff.getPortalId();
        u.roleName = mine.path("name").asText("");
        String sn = settings.getSchoolName();
        u.schoolName = sn != null && !sn.isBlank() ? sn : null;
        return u;
    }
}
