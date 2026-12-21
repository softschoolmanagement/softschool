package com.softschool.backend.service;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.*;

/**
 * Checks for the weekly class timetable. Payload:
 *   {"periods":[{"num":1,"time":"8:30 - 9:15"}],
 *    "days":{"Monday":[{"subject":"Maths","teacher":"Ali","teacherId":"T1","room":"3"}, "English", null]}}
 * A cell's position in its day is the period number. Clashes are matched by that position, not by clock time.
 */
public final class TimetableRules {

    public static final List<String> DAYS =
            List.of("Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday");
    public static final int MAX_PERIODS = 16;

    private TimetableRules() {}

    /** Null when the payload is fine, otherwise what is wrong with it. */
    public static String validate(JsonNode body) {
        if (body == null || !body.isObject() || !body.path("days").isObject()) return "The timetable needs a \"days\" object.";
        JsonNode periods = body.path("periods");
        if (!periods.isMissingNode() && (!periods.isArray() || periods.size() > MAX_PERIODS))
            return "\"periods\" must be a list of at most " + MAX_PERIODS + ".";
        Iterator<Map.Entry<String, JsonNode>> it = body.get("days").fields();
        while (it.hasNext()) {
            Map.Entry<String, JsonNode> day = it.next();
            if (!DAYS.contains(day.getKey())) return "Unknown day: " + day.getKey();
            if (!day.getValue().isArray() || day.getValue().size() > MAX_PERIODS)
                return day.getKey() + " must be a list of at most " + MAX_PERIODS + " periods.";
            for (JsonNode c : day.getValue())
                if (!c.isNull() && !c.isTextual() && !c.isObject()) return "Invalid period on " + day.getKey() + ".";
        }
        return null;
    }

    /** Teachers already booked in another class in the same day and period. */
    public static List<String> clashes(JsonNode wanted, Map<String, JsonNode> otherClasses) {
        List<String> out = new ArrayList<>();
        for (String day : DAYS) {
            JsonNode cells = wanted.path("days").path(day);
            for (int i = 0; i < cells.size(); i++) {
                JsonNode c = cells.get(i);
                String id = text(c, "teacherId"), name = text(c, "teacher");
                if (id.isEmpty() && name.isEmpty()) continue;
                for (Map.Entry<String, JsonNode> other : otherClasses.entrySet()) {
                    if (sameTeacher(other.getValue().path("days").path(day).path(i), id, name))
                        out.add((name.isEmpty() ? id : name) + " already teaches " + other.getKey()
                                + " on " + day + ", period " + (i + 1) + ".");
                }
            }
        }
        return out;
    }

    /** One teacher's week: [{day, period, time, className, subject, room}]. */
    public static List<Map<String, Object>> teacherWeek(String staffId, String name, Map<String, JsonNode> classes) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (String day : DAYS) {
            for (int i = 0; i < MAX_PERIODS; i++) {
                for (Map.Entry<String, JsonNode> e : classes.entrySet()) {
                    JsonNode c = e.getValue().path("days").path(day).path(i);
                    if (!sameTeacher(c, staffId, name)) continue;
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("day", day);
                    row.put("period", i + 1);
                    row.put("time", text(e.getValue().path("periods").path(i), "time"));
                    row.put("className", e.getKey());
                    row.put("subject", text(c, "subject"));
                    row.put("room", text(c, "room"));
                    out.add(row);
                }
            }
        }
        return out;
    }

    /** IDs decide when both sides have one (two teachers can share a name); otherwise the name. */
    private static boolean sameTeacher(JsonNode cell, String id, String name) {
        String otherId = text(cell, "teacherId");
        if (!id.isEmpty() && !otherId.isEmpty()) return id.equalsIgnoreCase(otherId);
        return !name.isEmpty() && name.equalsIgnoreCase(text(cell, "teacher"));
    }

    private static String text(JsonNode n, String field) {
        return n == null ? "" : n.path(field).asText("").trim();
    }
}
