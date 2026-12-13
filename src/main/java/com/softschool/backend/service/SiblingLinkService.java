package com.softschool.backend.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.softschool.backend.model.SchoolSettings;
import com.softschool.backend.model.Student;
import com.softschool.backend.repository.SchoolSettingsRepository;
import com.softschool.backend.repository.StudentRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Automatically links students as siblings when their family details match
 * (within the same school).
 *
 * WHICH fields are compared is chosen per school in the admission form editor
 * ("How to detect siblings"), stored as admissionFieldConfig.siblingMatch:
 * a list of built-in keys (see MATCH_BUILTINS) and/or custom_* keys whose
 * values live in Student.customFields. Every selected field must be filled
 * in on both students and equal. When the setting is missing or holds no
 * usable key, the original rule applies: Father Full Name + Father CNIC.
 * The frontend (manage-students.js getSiblingMatchFields) uses the same rule.
 *
 * Called by StudentController after an edit that changed any selected field.
 * It writes the same four columns the manual "Mark as Sibling" flow in
 * manage-students.js writes, so the UI, the parent portal and the fee
 * screens treat auto-linked students exactly like manually linked ones:
 *
 *   siblingGroupId  shared family code, e.g. "004"
 *   isSibling       true
 *   siblingOf       display text, e.g. "Sibling of Ali and Ahmed"
 *   hasSiblings     JSON [{name, regNo}, ...] of the OTHER family members
 *
 * Only ACTIVE students are matched/linked (status null or "active"), so
 * "promoted" history rows (same child, new session) and dropped/graduated
 * students never create false sibling links.
 *
 * It does NOT touch fees: siblingDiscount is left exactly as the school set it.
 */
@Service
public class SiblingLinkService {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int CNIC_DIGITS = 13;

    @Autowired
    private StudentRepository studentRepository;

    @Autowired
    private SchoolSettingsRepository schoolSettingsRepository;

    /** Built-in fields a school may pick, in the column order of findActiveSiblingMatchColumns. */
    public static final List<String> MATCH_BUILTINS = Collections.unmodifiableList(Arrays.asList(
            "fatherFullName", "fatherCnic", "guardianName", "guardianCnic",
            "phone1", "phone2", "permanentAddress", "mailingAddress"));
    public static final List<String> DEFAULT_MATCH = Collections.unmodifiableList(Arrays.asList(
            "fatherFullName", "fatherCnic"));
    public static final int MAX_MATCH_FIELDS = 10;
    private static final java.util.regex.Pattern CUSTOM_KEY =
            java.util.regex.Pattern.compile("^custom_[a-z0-9_]{1,50}$");

    // ── Which fields this school uses ──────────────────────────────────────

    /**
     * The school's sibling-detection keys. Custom keys are kept only while the custom
     * field still exists; built-ins the school deleted from the form are dropped.
     * Falls back to DEFAULT_MATCH.
     */
    public List<String> matchFieldsForSchool(String schoolId) {
        if (schoolId == null) return DEFAULT_MATCH;
        try {
            SchoolSettings ss = schoolSettingsRepository.findBySchoolId(schoolId).orElse(null);
            String raw = ss == null ? null : ss.getAdmissionFieldConfig();
            if (raw == null || raw.isBlank()) return DEFAULT_MATCH;
            JsonNode root = MAPPER.readTree(raw);
            JsonNode list = root.path("siblingMatch");
            if (!list.isArray() || list.size() == 0) return DEFAULT_MATCH;

            Set<String> customKeys = new LinkedHashSet<>();
            for (JsonNode f : root.path("custom")) customKeys.add(f.path("key").asText(""));
            Set<String> deleted = new LinkedHashSet<>();
            for (JsonNode d : root.path("deleted")) deleted.add(d.asText(""));

            List<String> out = new ArrayList<>();
            for (JsonNode k : list) {
                String key = k.asText("");
                if (out.contains(key) || out.size() >= MAX_MATCH_FIELDS) continue;
                if (MATCH_BUILTINS.contains(key) && !deleted.contains(key)) out.add(key);
                else if (CUSTOM_KEY.matcher(key).matches() && customKeys.contains(key)) out.add(key);
            }
            return out.isEmpty() ? DEFAULT_MATCH : out;
        } catch (Exception e) {
            return DEFAULT_MATCH;
        }
    }

    // ── Field values ───────────────────────────────────────────────────────

    private static String kindOf(String key) {
        if (key.endsWith("Cnic")) return "cnic";
        if (key.startsWith("phone")) return "phone";
        return "text";
    }

    /** Value of one field normalised for comparison; null when blank / unusable. */
    public static String normalizeValue(String key, String value) {
        if (value == null) return null;
        switch (kindOf(key)) {
            case "cnic": {
                String d = value.replaceAll("\\D", "");
                return (d.isEmpty() || d.matches("0+")) ? null : d;
            }
            case "phone": {
                String d = value.replaceAll("\\D", "");
                if (d.length() < 7) return null;
                return d.length() > 10 ? d.substring(d.length() - 10) : d;   // 0300…, +92300… are the same
            }
            default: {
                String n = value.toLowerCase(Locale.ROOT)
                        .replaceAll("[^\\p{L}\\p{N}\\s]", " ")
                        .replaceAll("\\s+", " ")
                        .trim();
                return n.isEmpty() ? null : n;
            }
        }
    }

    private static String customValue(String customJson, String key) {
        if (customJson == null || customJson.isBlank()) return null;
        try {
            JsonNode v = MAPPER.readTree(customJson).get(key);
            return v == null || v.isNull() ? null : v.asText();
        } catch (Exception e) {
            return null;
        }
    }

    private static String builtinValue(Student s, String key) {
        switch (key) {
            case "fatherFullName":   return s.getFatherFullName();
            case "fatherCnic":       return s.getFatherCnic();
            case "guardianName":     return s.getGuardianName();
            case "guardianCnic":     return s.getGuardianCnic();
            case "phone1":           return s.getPhone1();
            case "phone2":           return s.getPhone2();
            case "permanentAddress": return s.getPermanentAddress();
            case "mailingAddress":   return s.getMailingAddress();
            default:                 return null;
        }
    }

    /**
     * Family key of a student for the given fields: the normalised values joined,
     * or null when ANY selected field is blank (a blank never matches).
     */
    public static String matchSignature(Student s, List<String> fields) {
        if (s == null) return null;
        StringBuilder sb = new StringBuilder();
        for (String key : fields) {
            String raw = key.startsWith("custom_") ? customValue(s.getCustomFields(), key) : builtinValue(s, key);
            String v = normalizeValue(key, raw);
            if (v == null) return null;
            sb.append(v).append('\u0001');
        }
        return sb.toString();
    }

    /** Same as matchSignature, read from a findActiveSiblingMatchColumns row. */
    private static String matchSignature(Object[] row, List<String> fields) {
        StringBuilder sb = new StringBuilder();
        for (String key : fields) {
            String raw;
            if (key.startsWith("custom_")) {
                raw = customValue((String) row[9], key);
            } else {
                int idx = MATCH_BUILTINS.indexOf(key);
                raw = idx < 0 ? null : (String) row[idx + 1];
            }
            String v = normalizeValue(key, raw);
            if (v == null) return null;
            sb.append(v).append('\u0001');
        }
        return sb.toString();
    }

    /** Per-field normalised values (null entries allowed) — used to see whether an edit changed them. */
    public static List<String> matchValues(Student s, List<String> fields) {
        List<String> out = new ArrayList<>();
        for (String key : fields) {
            String raw = key.startsWith("custom_") ? customValue(s.getCustomFields(), key) : builtinValue(s, key);
            out.add(normalizeValue(key, raw));
        }
        return out;
    }

    /** CNIC reduced to digits only; null unless it is a full 13-digit CNIC. */
    public static String normalizeCnic(String cnic) {
        if (cnic == null) return null;
        String digits = cnic.replaceAll("\\D", "");
        return digits.length() == CNIC_DIGITS ? digits : null;
    }

    /** Case/space/punctuation-insensitive name; null if blank or a single character. */
    public static String normalizeName(String name) {
        if (name == null) return null;
        String n = name.toLowerCase(Locale.ROOT)
                .replaceAll("[^\\p{L}\\p{N}\\s]", " ")
                .replaceAll("\\s+", " ")
                .trim();
        return n.length() >= 2 ? n : null;
    }

    private static boolean isActive(Student s) {
        return s.getStatus() == null || "active".equalsIgnoreCase(s.getStatus().trim());
    }

    /**
     * Links the given student with every other active student of the same
     * school whose sibling-detection fields (matchFieldsForSchool) all match. Returns the
     * (possibly updated) student; if nothing matches, it is returned unchanged.
     */
    @Transactional
    public synchronized Student linkByFatherDetails(Long studentId) {
        Student me = studentRepository.findById(studentId).orElse(null);
        if (me == null || !isActive(me) || me.getSchoolId() == null) return me;

        List<String> fields = matchFieldsForSchool(me.getSchoolId());
        String mine = matchSignature(me, fields);
        if (mine == null) return me;

        List<Long> matchIds = new ArrayList<>();
        for (Object[] row : studentRepository.findActiveSiblingMatchColumns(me.getSchoolId(), me.getId())) {
            if (mine.equals(matchSignature(row, fields))) matchIds.add((Long) row[0]);
        }
        if (matchIds.isEmpty()) return me;
        List<Student> matches = studentRepository.findAllById(matchIds);

        // Everyone who ends up in the family: me, the matches, and anyone
        // already sharing a group with either (so two half-built groups merge
        // into one instead of leaving the family split).
        Map<Long, Student> family = new LinkedHashMap<>();
        family.put(me.getId(), me);
        for (Student m : matches) family.put(m.getId(), m);

        Set<String> existingGroups = new LinkedHashSet<>();
        for (Student s : new ArrayList<>(family.values())) {
            if (s.getSiblingGroupId() != null && !s.getSiblingGroupId().trim().isEmpty()) {
                existingGroups.add(s.getSiblingGroupId().trim());
            }
        }
        for (String gid : existingGroups) {
            for (Student s : studentRepository.findBySchoolIdAndSiblingGroupId(me.getSchoolId(), gid)) {
                if (isActive(s)) family.putIfAbsent(s.getId(), s);
            }
        }
        if (family.size() < 2) return me;

        String groupId = pickGroupId(me.getSchoolId(), existingGroups);

        List<Student> toSave = new ArrayList<>();
        for (Student member : family.values()) {
            List<Student> others = new ArrayList<>();
            for (Student o : family.values()) if (!o.getId().equals(member.getId())) others.add(o);

            String siblingOf = "Sibling of " + joinNames(others);
            String hasSiblings = toJson(others);

            boolean changed = !groupId.equals(member.getSiblingGroupId())
                    || !Boolean.TRUE.equals(member.getIsSibling())
                    || !Objects.equals(siblingOf, member.getSiblingOf())
                    || !Objects.equals(hasSiblings, member.getHasSiblings());
            if (changed) {
                member.setSiblingGroupId(groupId);
                member.setIsSibling(true);
                member.setSiblingOf(siblingOf);
                member.setHasSiblings(hasSiblings);
                toSave.add(member);
            }
        }
        if (!toSave.isEmpty()) studentRepository.saveAll(toSave);
        return me;
    }

    /**
     * Called after an edit changed any of the school's sibling-detection fields.
     *
     * If the student was in a sibling group (oldGroupId, read BEFORE the edit
     * was applied) and their father details no longer match ANY other active
     * member of that group, they are taken out of the family:
     *   - their own sibling columns are cleared (siblingGroupId, isSibling,
     *     siblingOf, hasSiblings);
     *   - the remaining members are rebuilt without them; if only one member
     *     is left, that member is cleared too (one person is not a family).
     *
     * If the new father details still match someone in the group, nothing
     * changes. Fees (siblingDiscount) are never touched. Call
     * linkByFatherDetails() afterwards so the student can join a different
     * family if the new father details match one.
     */
    @Transactional
    public synchronized Student unlinkIfFatherChanged(Long studentId, String oldGroupId) {
        Student me = studentRepository.findById(studentId).orElse(null);
        if (me == null || me.getSchoolId() == null || !isActive(me)) return me;
        String gid = oldGroupId == null ? "" : oldGroupId.trim();
        if (gid.isEmpty()) return me;

        List<Student> others = new ArrayList<>();
        for (Student s : studentRepository.findBySchoolIdAndSiblingGroupId(me.getSchoolId(), gid)) {
            if (!s.getId().equals(me.getId()) && isActive(s)) others.add(s);
        }

        List<String> fields = matchFieldsForSchool(me.getSchoolId());
        String mine = matchSignature(me, fields);
        if (mine != null) {
            for (Student o : others) {
                if (mine.equals(matchSignature(o, fields))) {
                    return me; // still matches someone in the family
                }
            }
        }

        List<Student> toSave = new ArrayList<>();
        clearSiblingFields(me);
        toSave.add(me);

        if (others.size() == 1) {
            Student last = others.get(0);
            clearSiblingFields(last);
            toSave.add(last);
        } else {
            for (Student member : others) {
                List<Student> rest = new ArrayList<>();
                for (Student o : others) if (!o.getId().equals(member.getId())) rest.add(o);
                member.setSiblingOf(joinNames(rest));
                member.setHasSiblings(toJson(rest));
                toSave.add(member);
            }
        }
        studentRepository.saveAll(toSave);
        return me;
    }

    private static void clearSiblingFields(Student s) {
        s.setSiblingGroupId(null);
        s.setIsSibling(false);
        s.setSiblingOf(null);
        s.setHasSiblings(null);
    }

    /** Lowest existing numeric group among the family, else the next free "00X" code for the school. */
    private String pickGroupId(String schoolId, Set<String> existingGroups) {
        Long lowest = null;
        String lowestRaw = null;
        for (String g : existingGroups) {
            Long n = numeric(g);
            if (n != null && (lowest == null || n < lowest)) { lowest = n; lowestRaw = g; }
        }
        if (lowestRaw != null) return lowestRaw;
        if (!existingGroups.isEmpty()) return existingGroups.iterator().next(); // non-numeric code: keep it

        long max = 0;
        for (String g : studentRepository.findSiblingGroupIdsBySchoolId(schoolId)) {
            Long n = numeric(g);
            if (n != null && n > max) max = n;
        }
        return String.format("%03d", max + 1);
    }

    private static Long numeric(String g) {
        if (g == null || !g.trim().matches("\\d{1,9}")) return null;
        return Long.parseLong(g.trim());
    }

    /** "Ali", "Ali and Ahmed", "Ali, Ahmed and Sara". */
    private static String joinNames(List<Student> others) {
        List<String> names = new ArrayList<>();
        for (Student o : others) names.add(o.getFullName() == null ? o.getRegNo() : o.getFullName());
        if (names.size() == 1) return names.get(0);
        return String.join(", ", names.subList(0, names.size() - 1)) + " and " + names.get(names.size() - 1);
    }

    private static String toJson(List<Student> others) {
        List<Map<String, String>> list = new ArrayList<>();
        for (Student o : others) {
            Map<String, String> m = new LinkedHashMap<>();
            m.put("name", o.getFullName());
            m.put("regNo", o.getRegNo());
            list.add(m);
        }
        try {
            return MAPPER.writeValueAsString(list);
        } catch (JsonProcessingException e) {
            return "[]";
        }
    }
}
