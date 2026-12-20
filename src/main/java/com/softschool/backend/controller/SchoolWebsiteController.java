package com.softschool.backend.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.softschool.backend.model.SchoolWebsite;
import com.softschool.backend.repository.SchoolRepository;
import com.softschool.backend.repository.SchoolWebsiteRepository;
import com.softschool.backend.service.FileStorageService;
import com.softschool.backend.service.PlanEnforcementService;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.Year;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Settings > Website Management (settings.html / settings.js → "WEBSITE MANAGEMENT").
 * Content: details (with contact numbers that each have an ID), gallery (pictures and
 * video links), news, the news popup, and the hero section.
 *
 * Admin routes — under /api/settings/** so SchoolAuthFilter already requires a
 * school session whose school matches {schoolId}, and PortalAccessGuard only lets
 * staff portals that have the Settings page change anything:
 *
 *   GET  /api/settings/{schoolId}/website          -> { content, updatedAt }
 *   PUT  /api/settings/{schoolId}/website          -> body = the content object; saved after cleaning
 *   POST /api/settings/{schoolId}/website/images   -> multipart "file"; returns { file } (the stored name)
 *
 * Public routes — for the school's own public website (no sign-in):
 *
 *   GET  /api/public/website/{schoolId}                  -> { content, updatedAt }
 *   GET  /api/public/website/{schoolId}/images/{file}    -> the picture bytes
 *
 * Only text and picture file names are ever stored. Every field is length-limited,
 * HTML is never interpreted (the pages must render it as text), and a picture name
 * is kept only if that exact file exists in this school's own folder.
 */
@RestController
public class SchoolWebsiteController {

    private static final Logger log = LoggerFactory.getLogger(SchoolWebsiteController.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    // ── limits (same numbers as WEBSITE_LIMITS in settings.js) ──
    static final int MAX_BODY_CHARS     = 400_000;
    static final int MAX_LONG_TEXT      = 5_000;   // about us, why us, history, news text
    static final int MAX_PARAGRAPH      = 2_000;   // hero paragraph
    static final int MAX_ADDRESS        = 500;
    static final int MAX_SHORT_TEXT     = 200;     // titles, captions, headings
    static final int MAX_NAME           = 100;
    static final int MAX_PHONES         = 5;
    static final int MAX_PHONE_LEN      = 30;
    static final int MAX_FOUNDERS       = 10;
    static final int MAX_GALLERY        = 200;     // pictures + videos together
    static final int MAX_VIDEO_URL      = 500;
    static final int MAX_PHONE_ID       = 99;
    static final int MAX_NEWS           = 100;
    static final int MAX_HERO_HEADINGS  = 3;
    static final int MAX_FILES_ON_DISK  = 600;     // upload refused above this, after clean-up
    static final long ORPHAN_AGE_MS     = 24L * 60 * 60 * 1000;

    private static final Pattern PHONE   = Pattern.compile("^[0-9+()\\-\\s]{1,30}$");
    private static final Pattern NEWS_ID = Pattern.compile("^n_[a-z0-9]{4,40}$");
    private static final Pattern DATE    = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}$");
    private static final Set<String> HEADING_LEVELS = Set.of("h1", "h2", "h3", "h4", "h5", "h6");
    private static final Set<String> POPUP_TYPES = Set.of("text", "image", "video");

    private final SchoolWebsiteRepository repository;
    private final SchoolRepository schoolRepository;
    private final FileStorageService files;
    private final PlanEnforcementService plans;

    public SchoolWebsiteController(SchoolWebsiteRepository repository,
                                   SchoolRepository schoolRepository,
                                   FileStorageService files,
                                   PlanEnforcementService plans) {
        this.repository = repository;
        this.schoolRepository = schoolRepository;
        this.files = files;
        this.plans = plans;
    }

    // ═════════════════════════ ADMIN ═════════════════════════

    @GetMapping("/api/settings/{schoolId}/website")
    public ResponseEntity<?> get(@PathVariable String schoolId) {
        return ResponseEntity.ok(view(repository.findBySchoolId(schoolId).orElse(null)));
    }

    @PutMapping(value = "/api/settings/{schoolId}/website", consumes = MediaType.APPLICATION_JSON_VALUE)
    public synchronized ResponseEntity<?> save(@PathVariable String schoolId, @RequestBody String body) {
        plans.requireFeature(schoolId, PlanEnforcementService.FEATURE_SETTINGS);
        if (body == null || body.length() > MAX_BODY_CHARS) return bad("The website content is too large.");
        JsonNode in;
        try { in = JSON.readTree(body); } catch (IOException e) { return bad("The website content could not be read."); }
        if (in == null || !in.isObject()) return bad("The website content must be an object.");

        ObjectNode clean;
        try {
            clean = sanitize(schoolId, in);
        } catch (IllegalArgumentException e) {
            return bad(e.getMessage());
        }

        SchoolWebsite row = repository.findBySchoolId(schoolId).orElseGet(() -> {
            SchoolWebsite w = new SchoolWebsite();
            w.setSchoolId(schoolId);
            return w;
        });
        row.setContent(clean.toString());
        row.setUpdatedAt(System.currentTimeMillis());
        repository.save(row);

        deleteUnusedPictures(schoolId, referencedPictures(clean), ORPHAN_AGE_MS);
        return ResponseEntity.ok(view(row));
    }

    @PostMapping(value = "/api/settings/{schoolId}/website/images", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public synchronized ResponseEntity<?> upload(@PathVariable String schoolId,
                                                 @RequestParam("file") MultipartFile file) {
        plans.requireFeature(schoolId, PlanEnforcementService.FEATURE_SETTINGS);
        try {
            if (countPictures(schoolId) >= MAX_FILES_ON_DISK) {
                // Pictures picked but never saved: clear those older than an hour, then re-check.
                Set<String> used = repository.findBySchoolId(schoolId)
                        .map(r -> referencedPictures(parse(r.getContent()))).orElse(Collections.emptySet());
                deleteUnusedPictures(schoolId, used, 60L * 60 * 1000);
                if (countPictures(schoolId) >= MAX_FILES_ON_DISK) {
                    return bad("Too many website pictures. Remove some pictures first.");
                }
            }
            String name = files.storeWebsiteImage(file, schoolId);
            return ResponseEntity.ok(Collections.singletonMap("file", name));
        } catch (IllegalArgumentException e) {
            return bad(e.getMessage());
        } catch (IOException e) {
            log.error("Website picture upload failed for {}", schoolId, e);
            return ResponseEntity.status(500).body(Collections.singletonMap("error", "Could not save the picture on the server."));
        }
    }

    // ═════════════════════════ PUBLIC ═════════════════════════

    @GetMapping("/api/public/website/{schoolId}")
    public ResponseEntity<?> publicContent(@PathVariable String schoolId) {
        if (!schoolRepository.existsBySchoolId(schoolId)) return ResponseEntity.notFound().build();
        return repository.findBySchoolId(schoolId)
                .<ResponseEntity<?>>map(r -> ResponseEntity.ok(view(r)))
                .orElse(ResponseEntity.notFound().build());
    }

    @GetMapping("/api/public/website/{schoolId}/images/{file:.+}")
    public ResponseEntity<byte[]> publicImage(@PathVariable String schoolId, @PathVariable String file,
                                              HttpServletResponse response) {
        Path p = files.websiteImage(schoolId, file);
        if (p == null) return ResponseEntity.notFound().build();
        try {
            byte[] bytes = Files.readAllBytes(p);
            String mime = FileStorageService.detectMediaType(bytes);
            if (mime == null || mime.equals("application/pdf")) return ResponseEntity.notFound().build();
            // File names are random and never reused, so the picture can be cached for a long time.
            // Set directly (not via ResponseEntity) to replace SecurityHeadersFilter's "no-store".
            response.setHeader("Cache-Control", "public, max-age=2592000, immutable");
            return ResponseEntity.ok().contentType(MediaType.parseMediaType(mime)).body(bytes);
        } catch (IOException e) {
            return ResponseEntity.notFound().build();
        }
    }

    // ═════════════════════════ CLEANING ═════════════════════════

    /** Builds a fresh content object holding only known fields, each checked and trimmed. */
    ObjectNode sanitize(String schoolId, JsonNode in) {
        ObjectNode out = JSON.createObjectNode();
        out.put("version", 1);

        // Details
        JsonNode d = obj(in.get("details"));
        ObjectNode details = out.putObject("details");
        details.put("aboutUs", text(d.get("aboutUs"), MAX_LONG_TEXT, "About Us"));
        details.put("whyUs", text(d.get("whyUs"), MAX_LONG_TEXT, "Why Us"));
        details.put("history", text(d.get("history"), MAX_LONG_TEXT, "School History"));
        details.put("address", text(d.get("address"), MAX_ADDRESS, "Address"));
        details.put("foundedYear", foundedYear(d.get("foundedYear")));

        // Each number has an ID the admin types (1, 2, ...). Numbers saved before IDs existed
        // were plain strings: they get the next free ID so nothing is lost.
        ArrayNode phones = details.putArray("phones");
        Set<Integer> phoneIds = new HashSet<>();
        List<String> legacyNumbers = new ArrayList<>();
        for (JsonNode ph : list(d.get("phones"), MAX_PHONES, "contact numbers")) {
            if (ph != null && ph.isTextual()) {
                String v = phoneNumber(ph);
                if (!v.isEmpty()) legacyNumbers.add(v);
                continue;
            }
            JsonNode po = obj(ph);
            String v = phoneNumber(po.get("number"));
            if (v.isEmpty()) continue;
            int id = phoneId(po.get("id"));
            if (!phoneIds.add(id)) throw new IllegalArgumentException("Two contact numbers have the same ID (" + id + "). Each ID must be different.");
            ObjectNode o = phones.addObject();
            o.put("id", id);
            o.put("number", v);
        }
        for (String v : legacyNumbers) {
            int id = 1;
            while (phoneIds.contains(id)) id++;
            phoneIds.add(id);
            ObjectNode o = phones.addObject();
            o.put("id", id);
            o.put("number", v);
        }

        ArrayNode founders = details.putArray("founders");
        for (JsonNode f : list(d.get("founders"), MAX_FOUNDERS, "founders")) {
            JsonNode fo = obj(f);
            ObjectNode o = founders.addObject();
            o.put("name", text(fo.get("name"), MAX_NAME, "Founder name"));
            o.put("role", text(fo.get("role"), MAX_NAME, "Founder title"));
            o.put("photo", picture(schoolId, fo.get("photo")));
        }

        // Gallery: pictures ({type:"image", image}) and videos ({type:"video", video: link})
        ArrayNode gallery = out.putArray("gallery");
        for (JsonNode g : list(in.get("gallery"), MAX_GALLERY, "gallery items")) {
            JsonNode go = obj(g);
            String type = go.path("type").asText("image");
            ObjectNode o;
            if ("video".equals(type)) {
                String link = videoLink(go.get("video"), "Gallery video link");
                if (link.isEmpty()) continue;                 // a video item is its link
                o = gallery.addObject();
                o.put("type", "video");
                o.put("video", link);
            } else if ("image".equals(type)) {
                String img = picture(schoolId, go.get("image"));
                if (img.isEmpty()) continue;                  // a picture item is its picture
                o = gallery.addObject();
                o.put("type", "image");
                o.put("image", img);
            } else {
                throw new IllegalArgumentException("Invalid gallery item.");
            }
            o.put("caption", text(go.get("caption"), MAX_SHORT_TEXT, "Caption"));
        }

        // News
        ArrayNode news = out.putArray("news");
        Set<String> ids = new HashSet<>();
        for (JsonNode n : list(in.get("news"), MAX_NEWS, "news items")) {
            JsonNode no = obj(n);
            String id = no.path("id").asText("");
            if (!NEWS_ID.matcher(id).matches() || !ids.add(id)) throw new IllegalArgumentException("Invalid news item.");
            ObjectNode o = news.addObject();
            o.put("id", id);
            o.put("title", text(no.get("title"), MAX_SHORT_TEXT, "News title"));
            o.put("date", date(no.get("date")));
            o.put("body", text(no.get("body"), MAX_LONG_TEXT, "News text"));
            o.put("image", picture(schoolId, no.get("image")));
        }

        // News popup: shown to visitors when the website opens, if turned on.
        // One kind at a time: text (heading + text), one picture, or a video link.
        // The fields of the other kinds are kept, so switching back does not lose them.
        JsonNode pp = obj(in.get("newsPopup"));
        ObjectNode popup = out.putObject("newsPopup");
        String ptype = pp.path("type").asText("text");
        if (!POPUP_TYPES.contains(ptype)) throw new IllegalArgumentException("Invalid popup type.");
        popup.put("enabled", pp.path("enabled").asBoolean(false));
        popup.put("type", ptype);
        popup.put("heading", text(pp.get("heading"), MAX_SHORT_TEXT, "Popup heading"));
        popup.put("text", text(pp.get("text"), MAX_PARAGRAPH, "Popup text"));
        popup.put("image", picture(schoolId, pp.get("image")));
        popup.put("video", videoLink(pp.get("video"), "Popup video link"));

        // Components › Hero section
        JsonNode h = obj(obj(in.get("components")).get("hero"));
        ObjectNode hero = out.putObject("components").putObject("hero");
        hero.put("image", picture(schoolId, h.get("image")));
        ArrayNode headings = hero.putArray("headings");
        for (JsonNode hd : list(h.get("headings"), MAX_HERO_HEADINGS, "hero headings")) {
            JsonNode ho = obj(hd);
            String level = ho.path("level").asText("h1").toLowerCase(Locale.ROOT);
            if (!HEADING_LEVELS.contains(level)) throw new IllegalArgumentException("Heading level must be H1 to H6.");
            ObjectNode o = headings.addObject();
            o.put("text", text(ho.get("text"), MAX_SHORT_TEXT, "Heading"));
            o.put("level", level);
        }
        hero.put("paragraph", text(h.get("paragraph"), MAX_PARAGRAPH, "Hero paragraph"));

        return out;
    }

    private static JsonNode obj(JsonNode n) {
        return n != null && n.isObject() ? n : JSON.createObjectNode();
    }

    private static List<JsonNode> list(JsonNode n, int max, String what) {
        if (n == null || n.isNull()) return Collections.emptyList();
        if (!n.isArray()) throw new IllegalArgumentException("Invalid " + what + ".");
        if (n.size() > max) throw new IllegalArgumentException("At most " + max + " " + what + " are allowed.");
        List<JsonNode> out = new ArrayList<>();
        n.forEach(out::add);
        return out;
    }

    private static String text(JsonNode n, int max, String label) {
        if (n == null || n.isNull()) return "";
        if (!n.isTextual() && !n.isNumber()) throw new IllegalArgumentException(label + " must be text.");
        // Normalise line breaks and drop control characters other than tab / new line.
        String s = n.asText().replace("\r\n", "\n").replace('\r', '\n')
                .replaceAll("[\\p{Cc}&&[^\\n\\t]]", "").trim();
        if (s.length() > max) throw new IllegalArgumentException(label + " is too long (max " + max + " characters).");
        return s;
    }

    private static String foundedYear(JsonNode n) {
        String s = text(n, 4, "Founded year");
        if (s.isEmpty()) return "";
        int y;
        try { y = Integer.parseInt(s); } catch (NumberFormatException e) { throw new IllegalArgumentException("Founded year must be a year, e.g. 1995."); }
        if (y < 1800 || y > Year.now().getValue()) {
            throw new IllegalArgumentException("Founded year must be between 1800 and " + Year.now().getValue() + ".");
        }
        return String.valueOf(y);
    }

    private static String date(JsonNode n) {
        String s = text(n, 10, "News date");
        if (s.isEmpty()) return "";
        if (!DATE.matcher(s).matches()) throw new IllegalArgumentException("Invalid news date.");
        try { LocalDate.parse(s); } catch (Exception e) { throw new IllegalArgumentException("Invalid news date."); }
        return s;
    }

    private static String phoneNumber(JsonNode n) {
        String v = text(n, MAX_PHONE_LEN, "Contact number");
        if (!v.isEmpty() && !PHONE.matcher(v).matches()) {
            throw new IllegalArgumentException("A contact number may only use digits, spaces, +, - and brackets.");
        }
        return v;
    }

    private static int phoneId(JsonNode n) {
        String s = n == null || n.isNull() ? "" : n.asText("").trim();
        if (s.isEmpty()) throw new IllegalArgumentException("Every contact number needs an ID (for example 1 or 2).");
        int id;
        try { id = Integer.parseInt(s); } catch (NumberFormatException e) { throw new IllegalArgumentException("A contact number ID must be a whole number, e.g. 1."); }
        if (id < 1 || id > MAX_PHONE_ID) throw new IllegalArgumentException("A contact number ID must be between 1 and " + MAX_PHONE_ID + ".");
        return id;
    }

    /**
     * A video link: a web address (http/https) with a host, e.g. a YouTube, Vimeo or Facebook link.
     * Only the link is stored; videos are never uploaded to this server.
     */
    static String videoLink(JsonNode n, String label) {
        String s = text(n, MAX_VIDEO_URL, label);
        if (s.isEmpty()) return "";
        boolean ok;
        try {
            java.net.URI u = new java.net.URI(s);
            String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
            ok = (scheme.equals("https") || scheme.equals("http")) && u.getHost() != null && !u.getHost().isBlank();
        } catch (Exception e) {
            ok = false;
        }
        if (!ok) throw new IllegalArgumentException(label + " must be a full web address, e.g. https://www.youtube.com/watch?v=...");
        return s;
    }

    /** A picture name is kept only if it is one of ours and the file is in this school's folder. */
    private String picture(String schoolId, JsonNode n) {
        if (n == null || !n.isTextual()) return "";
        String name = n.asText().trim();
        if (name.isEmpty()) return "";
        return files.websiteImage(schoolId, name) != null ? name : "";
    }

    // ═════════════════════════ HELPERS ═════════════════════════

    private Map<String, Object> view(SchoolWebsite row) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("content", row == null ? emptyContent() : parse(row.getContent()));
        m.put("updatedAt", row == null ? null : row.getUpdatedAt());
        return m;
    }

    private static JsonNode parse(String s) {
        if (s == null || s.isBlank()) return emptyContent();
        try {
            JsonNode n = JSON.readTree(s);
            return n != null && n.isObject() ? n : emptyContent();
        } catch (IOException e) {
            return emptyContent();
        }
    }

    private static ObjectNode emptyContent() {
        ObjectNode o = JSON.createObjectNode();
        o.put("version", 1);
        ObjectNode d = o.putObject("details");
        d.put("aboutUs", ""); d.put("whyUs", ""); d.put("history", "");
        d.put("address", ""); d.put("foundedYear", "");
        d.putArray("phones"); d.putArray("founders");
        o.putArray("gallery");
        o.putArray("news");
        ObjectNode popup = o.putObject("newsPopup");
        popup.put("enabled", false); popup.put("type", "text");
        popup.put("heading", ""); popup.put("text", ""); popup.put("image", ""); popup.put("video", "");
        ObjectNode hero = o.putObject("components").putObject("hero");
        hero.put("image", ""); hero.putArray("headings"); hero.put("paragraph", "");
        return o;
    }

    private static Set<String> referencedPictures(JsonNode c) {
        Set<String> s = new HashSet<>();
        JsonNode d = c.path("details");
        d.path("founders").forEach(f -> s.add(f.path("photo").asText("")));
        c.path("gallery").forEach(g -> s.add(g.path("image").asText("")));
        c.path("news").forEach(n -> s.add(n.path("image").asText("")));
        s.add(c.path("components").path("hero").path("image").asText(""));
        s.add(c.path("newsPopup").path("image").asText(""));
        s.remove("");
        return s;
    }

    private int countPictures(String schoolId) throws IOException {
        Path dir = files.websiteDir(schoolId);
        if (!Files.isDirectory(dir)) return 0;
        int n = 0;
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir)) {
            for (Path ignored : ds) n++;
        }
        return n;
    }

    /**
     * Deletes pictures no longer used by the saved content. A picture younger than
     * {@code minAgeMs} is kept: it may have just been uploaded and not saved yet.
     */
    private void deleteUnusedPictures(String schoolId, Set<String> used, long minAgeMs) {
        try {
            Path dir = files.websiteDir(schoolId);
            if (!Files.isDirectory(dir)) return;
            long cutoff = System.currentTimeMillis() - minAgeMs;
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir)) {
                for (Path p : ds) {
                    String name = p.getFileName().toString();
                    if (used.contains(name)) continue;
                    try {
                        if (Files.getLastModifiedTime(p).toMillis() < cutoff) Files.deleteIfExists(p);
                    } catch (IOException ignored) { /* try again on the next save */ }
                }
            }
        } catch (Exception e) {
            log.warn("Could not clean up unused website pictures for {}: {}", schoolId, e.getMessage());
        }
    }

    /** Removes the school's whole picture folder (used when a school is deleted). */
    public void deleteAllPictures(String schoolId) {
        try {
            Path dir = files.websiteDir(schoolId);
            if (!Files.isDirectory(dir)) return;
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir)) {
                for (Path p : ds) Files.deleteIfExists(p);
            }
            Files.deleteIfExists(dir);
        } catch (Exception e) {
            log.warn("Could not delete website pictures for {}: {}", schoolId, e.getMessage());
        }
    }

    private static ResponseEntity<?> bad(String msg) {
        return ResponseEntity.badRequest().body(Collections.singletonMap("error", msg));
    }
}
