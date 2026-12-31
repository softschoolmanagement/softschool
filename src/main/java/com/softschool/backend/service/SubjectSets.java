package com.softschool.backend.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.*;

/** Common subjects and named subject sets (SchoolSettings.subjectSetConfig). */
public final class SubjectSets {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final List<String> DEFAULT_COMMON =
            List.of("English", "Urdu", "Mathematics", "Islamiat", "Pakistan Studies");

    private SubjectSets() {}

    public static String orDefault(String config) {
        if (config != null && !config.isBlank()) return config;
        ObjectNode root = MAPPER.createObjectNode().put("version", 1);
        DEFAULT_COMMON.forEach(root.putArray("commonSubjects")::add);
        root.putArray("sets");
        return root.toString();
    }

    private static JsonNode read(String config) {
        try {
            return MAPPER.readTree(orDefault(config));
        } catch (Exception e) {
            throw new IllegalArgumentException("Subject sets are invalid.");
        }
    }

    /** Validates and returns the config with only the known fields. */
    public static String clean(String raw) {
        if (raw == null || raw.length() > 20000) throw new IllegalArgumentException("Subject sets are missing or too large.");
        JsonNode in = read(raw);
        if (!in.path("commonSubjects").isArray() || !in.path("sets").isArray() || in.path("sets").size() > 40)
            throw new IllegalArgumentException("Subject sets are invalid.");
        ObjectNode out = MAPPER.createObjectNode().put("version", 1);
        subjects(in.path("commonSubjects"), out.putArray("commonSubjects"));
        ArrayNode sets = out.putArray("sets");
        Set<String> ids = new HashSet<>(), names = new HashSet<>();
        for (JsonNode s : in.path("sets")) {
            String id = s.path("id").asText("").trim(), name = s.path("name").asText("").trim();
            if (!id.matches("[A-Za-z0-9_-]{1,40}") || !ids.add(id)) throw new IllegalArgumentException("Invalid set id.");
            if (name.isEmpty() || name.length() > 60) throw new IllegalArgumentException("Every set needs a name (up to 60 characters).");
            if (!names.add(name.toLowerCase())) throw new IllegalArgumentException("Two sets are named \"" + name + "\".");
            ObjectNode set = sets.addObject().put("id", id).put("name", name);
            subjects(s.path("subjects"), set.putArray("subjects"));
        }
        return out.toString();
    }

    private static void subjects(JsonNode in, ArrayNode out) {
        Set<String> seen = new HashSet<>();
        for (JsonNode n : in) {
            String v = n.asText("").trim();
            if (v.length() > 80) throw new IllegalArgumentException("A subject name is too long.");
            if (!v.isEmpty() && seen.add(v.toLowerCase())) out.add(v);
        }
    }

    private static JsonNode find(String config, String setId) {
        if (setId == null) return null;
        for (JsonNode s : read(config).path("sets")) if (setId.equals(s.path("id").asText())) return s;
        return null;
    }

    /** Null when there is no such set. */
    public static String setName(String config, String setId) {
        JsonNode s = find(config, setId);
        return s == null ? null : s.path("name").asText();
    }

    /** Common subjects first, then the set's own, without repeats. */
    public static List<String> subjectsFor(String config, String setId) {
        Map<String, String> out = new LinkedHashMap<>();
        read(config).path("commonSubjects").forEach(n -> out.putIfAbsent(n.asText().toLowerCase(), n.asText()));
        JsonNode s = find(config, setId);
        if (s != null) s.path("subjects").forEach(n -> out.putIfAbsent(n.asText().toLowerCase(), n.asText()));
        return new ArrayList<>(out.values());
    }
}
