package com.softschool.backend.service;

import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Checks the social media links of Settings > Info & Setting. The school's website shows these as links,
 * so only an http(s) address on the platform's own site is accepted (never "javascript:" or another site).
 * Same rules as SOCIAL_FIELDS / socialLink() in settings.js.
 */
public final class SocialLinks {

    public static final int MAX_LEN = 300;
    public static final List<String> FACEBOOK  = List.of("facebook.com", "fb.com", "fb.me");
    public static final List<String> INSTAGRAM = List.of("instagram.com", "instagr.am");
    public static final List<String> YOUTUBE   = List.of("youtube.com", "youtu.be");
    public static final List<String> TIKTOK    = List.of("tiktok.com");

    // host, then a path: a bare "facebook.com" is not anybody's page
    private static final Pattern LINK = Pattern.compile(
            "^https?://([a-z0-9-]+(?:\\.[a-z0-9-]+)+)/[^\\s\\p{Cc}<>\"'`{}|\\\\^]+$", Pattern.CASE_INSENSITIVE);

    private SocialLinks() { }

    /** "" when empty, else the full link ("https://" is added when missing). IllegalArgumentException when wrong. */
    public static String clean(String raw, List<String> hosts) {
        String v = raw == null ? "" : raw.trim();
        if (v.isEmpty()) return "";
        if (!v.contains("://")) v = "https://" + v;
        Matcher m = LINK.matcher(v);
        if (v.length() > MAX_LEN || !m.matches()) throw new IllegalArgumentException("Not a full web address.");
        String host = m.group(1).toLowerCase(Locale.ROOT);
        if (hosts.stream().noneMatch(h -> host.equals(h) || host.endsWith("." + h))) {
            throw new IllegalArgumentException("The link must be on " + hosts.get(0) + ".");
        }
        return v;
    }
}
