package com.softschool.backend.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.softschool.backend.model.DiaryClassSetup;
import com.softschool.backend.repository.DiaryClassSetupRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;
import java.util.regex.Pattern;

/** Saves / loads the Diary page setup (subjects + WhatsApp group link per class) for a school. */
@Service
public class DiaryGroupService {

    /** Same rule the gateway and the Diary page use. */
    public static final Pattern GROUP_LINK =
            Pattern.compile("^https?://chat\\.whatsapp\\.com/(?:invite/)?[A-Za-z0-9_-]{16,32}/?(?:[?#].*)?$");
    public static final int MAX_CLASSES = 100, MAX_SUBJECTS = 30, MAX_NAME = 40;

    @Autowired private DiaryClassSetupRepository repo;
    private final ObjectMapper mapper = new ObjectMapper();

    public static boolean validLink(String link) { return link != null && GROUP_LINK.matcher(link.trim()).matches(); }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> load(String schoolId) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (DiaryClassSetup c : repo.findBySchoolIdOrderBySortOrderAsc(schoolId)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("className", c.getClassName());
            m.put("groupLink", c.getGroupLink() == null ? "" : c.getGroupLink());
            m.put("subjects", subjects(c.getSubjectsJson()));
            out.add(m);
        }
        return out;
    }

    /** The saved link of one class, or null. Used when a send request names only the class. */
    @Transactional(readOnly = true)
    public String linkOf(String schoolId, String className) {
        return repo.findBySchoolIdOrderBySortOrderAsc(schoolId).stream()
                .filter(c -> c.getClassName().equals(className)).map(DiaryClassSetup::getGroupLink)
                .filter(l -> l != null && !l.isBlank()).findFirst().orElse(null);
    }

    /**
     * Replaces the school's whole setup with the given list. Returns an error message, or null on success.
     * Nothing is written when any entry is invalid.
     */
    @Transactional
    public String replace(String schoolId, List<Map<String, Object>> in) {
        if (in == null) return "classes are required";
        if (in.size() > MAX_CLASSES) return "At most " + MAX_CLASSES + " classes.";
        List<DiaryClassSetup> rows = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        int order = 0;
        for (Map<String, Object> e : in) {
            String name = clean(e.get("className"), MAX_NAME);
            if (name.isEmpty()) return "A class has no name.";
            if (!seen.add(name.toLowerCase(Locale.ROOT))) return "Class \"" + name + "\" is listed twice.";
            String link = e.get("groupLink") instanceof String s ? s.trim() : "";
            if (!link.isEmpty() && !validLink(link)) return "The group link of " + name + " is not a WhatsApp group invite link.";
            List<String> subs = new ArrayList<>();
            if (e.get("subjects") instanceof List<?> l) {
                for (Object o : l) { String s = clean(o, MAX_NAME); if (!s.isEmpty()) subs.add(s); }
            }
            if (subs.size() > MAX_SUBJECTS) return "At most " + MAX_SUBJECTS + " subjects per class (" + name + ").";
            DiaryClassSetup r = new DiaryClassSetup();
            r.setSchoolId(schoolId); r.setClassName(name); r.setGroupLink(link); r.setSortOrder(order++);
            try { r.setSubjectsJson(mapper.writeValueAsString(subs)); } catch (Exception ex) { return "Could not read the subjects of " + name + "."; }
            rows.add(r);
        }
        repo.deleteBySchoolId(schoolId);
        repo.flush();                       // the unique key must be free before the same class names are inserted again
        repo.saveAll(rows);
        return null;
    }

    private List<String> subjects(String json) {
        if (json == null || json.isBlank()) return List.of();
        try { return mapper.readValue(json, new TypeReference<List<String>>() { }); } catch (Exception e) { return List.of(); }
    }

    private static String clean(Object o, int max) {
        if (!(o instanceof String s)) return "";
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > max ? s.substring(0, max) : s;
    }
}
