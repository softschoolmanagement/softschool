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
import jakarta.servlet.http.HttpServletRequest;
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
 * Content: details (with contact numbers that each have an ID, and facilities), faculty
 * (management and teaching), gallery (pictures and
 * video links), news, the news popup, and the hero section.
 *
 * Admin routes — under /api/settings/** so SchoolAuthFilter already requires a
 * school session whose school matches {schoolId}, and PortalAccessGuard only lets
 * staff portals that have the Settings page change anything:
 *
 *   GET  /api/settings/{schoolId}/website          -> { content, updatedAt }
 *   PUT  /api/settings/{schoolId}/website          -> body = the content object; saved after cleaning
 *   POST /api/settings/{schoolId}/website/images   -> multipart "file"; returns { file } (the stored name)
 *   POST /api/settings/{schoolId}/website/files    -> multipart "file" (PDF, max 25 MB); returns { file, size }
 *
 * Public routes — for the school's own public website (no sign-in):
 *
 *   GET  /api/public/website/{schoolId}                  -> needs the school's public key and website URL (else 401 / 403):
 *                                                           { content, updatedAt }, without switched-off
 *                                                           items and hidden sections (see publicView)
 *   GET  /api/public/website/{schoolId}/images/{file}    -> the picture bytes
 *   GET  /api/public/website/{schoolId}/files/{file}     -> a Downloads PDF (opens in the browser)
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
    static final int MAX_FACILITIES     = 30;
    static final int MAX_MGMT_FACULTY   = 30;
    static final int MAX_TEACH_FACULTY  = 200;
    static final int MAX_SECTION_PICS   = 2;       // pictures per text section (about us, why us, ...)
    static final int MAX_SLIDES         = 20;      // home page slider
    static final int MAX_LEADERS        = 20;      // leadership messages
    static final int MAX_DOWNLOADS      = 50;      // PDFs
    static final int MAX_FAQS           = 100;
    static final int MAX_ACHIEVEMENTS   = 200;
    static final int MAX_EVENTS         = 200;
    /** Event status changes by the date in Pakistan, like the rest of the app (WhatsAppService). */
    static final java.time.ZoneId SCHOOL_ZONE = java.time.ZoneId.of("Asia/Karachi");
    static final int MAX_MESSAGE        = 5_000;   // leadership message / FAQ answer
    static final long MAX_DISK_BYTES    = 500L * 1024 * 1024;   // all website files of one school
    static final int MAX_DESCRIPTION    = 2_000;   // facility / faculty description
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
    private static final Pattern TIME    = Pattern.compile("^([01]\\d|2[0-3]):[0-5]\\d$");
    private static final Set<String> EVENT_STATUS = Set.of("upcoming", "completed");
    private static final Set<String> HEADING_LEVELS = Set.of("h1", "h2", "h3", "h4", "h5", "h6");
    private static final Set<String> POPUP_TYPES = Set.of("text", "image", "video");
    /** Text sections of Details that can each have up to 2 pictures: { key, label }. */
    private static final String[][] SECTIONS = {
        {"aboutUs", "About Us"}, {"whyUs", "Why Us"}, {"history", "School History"},
        {"vision", "School Vision"}, {"mission", "School Mission"},
    };

    private final SchoolWebsiteRepository repository;
    private final SchoolRepository schoolRepository;
    private final FileStorageService files;
    private final PlanEnforcementService plans;
    private final WebsiteApiController apiKeys;     // checks the public key on the public routes

    public SchoolWebsiteController(SchoolWebsiteRepository repository,
                                   SchoolRepository schoolRepository,
                                   FileStorageService files,
                                   PlanEnforcementService plans,
                                   WebsiteApiController apiKeys) {
        this.repository = repository;
        this.schoolRepository = schoolRepository;
        this.files = files;
        this.plans = plans;
        this.apiKeys = apiKeys;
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

    /** Downloads: one PDF (max 25 MB). Returns { file, size }. */
    @PostMapping(value = "/api/settings/{schoolId}/website/files", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public synchronized ResponseEntity<?> uploadPdf(@PathVariable String schoolId,
                                                    @RequestParam("file") MultipartFile file) {
        plans.requireFeature(schoolId, PlanEnforcementService.FEATURE_SETTINGS);
        try {
            if (countPictures(schoolId) >= MAX_FILES_ON_DISK) {
                return bad("Too many website files. Remove some first.");
            }
            if (file != null && diskBytes(schoolId) + file.getSize() > MAX_DISK_BYTES) {
                // Files picked but never saved: clear those older than an hour, then re-check.
                Set<String> used = repository.findBySchoolId(schoolId)
                        .map(r -> referencedPictures(parse(r.getContent()))).orElse(Collections.emptySet());
                deleteUnusedPictures(schoolId, used, 60L * 60 * 1000);
                if (diskBytes(schoolId) + file.getSize() > MAX_DISK_BYTES) {
                    return bad("The website files have reached " + (MAX_DISK_BYTES / (1024 * 1024)) + " MB. Remove some downloads first.");
                }
            }
            String name = files.storeWebsitePdf(file, schoolId);
            long size = 0;
            Path p = files.websitePdf(schoolId, name);
            if (p != null) size = Files.size(p);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("file", name);
            m.put("size", size);
            return ResponseEntity.ok(m);
        } catch (IllegalArgumentException e) {
            return bad(e.getMessage().replace("Unsupported or invalid file type.", "Only PDF files can be uploaded here."));
        } catch (IOException e) {
            log.error("Website PDF upload failed for {}", schoolId, e);
            return ResponseEntity.status(500).body(Collections.singletonMap("error", "Could not save the PDF on the server."));
        }
    }

    // ═════════════════════════ PUBLIC ═════════════════════════

    /** All Website Management content (needs the school's public key, see WebsiteApiController). */
    @GetMapping("/api/public/website/{schoolId}")
    public ResponseEntity<?> publicContent(@PathVariable String schoolId, HttpServletRequest req) {
        ResponseEntity<?> no = apiKeys.guard(schoolId, req);
        if (no != null) return no;
        SchoolWebsite row = repository.findBySchoolId(schoolId).orElse(null);
        Map<String, Object> m = view(row);              // nothing saved yet: the empty structure
        m.put("content", publicView((JsonNode) m.get("content")));
        return ResponseEntity.ok(m);
    }

    /**
     * One section or component (needs the public key). Hidden items / sections are already left out.
     * Names: see PUBLIC_SECTIONS; an unknown name answers 404 with the list of names.
     */
    @GetMapping("/api/public/website/{schoolId}/sections/{section}")
    public ResponseEntity<?> publicSection(@PathVariable String schoolId, @PathVariable String section, HttpServletRequest req) {
        ResponseEntity<?> no = apiKeys.guard(schoolId, req);
        if (no != null) return no;
        if (!PUBLIC_SECTIONS.containsKey(section)) {
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("error", "Unknown section: " + section);
            err.put("sections", new ArrayList<>(PUBLIC_SECTIONS.keySet()));
            return ResponseEntity.status(404).body(err);
        }
        JsonNode c = publicView((JsonNode) view(repository.findBySchoolId(schoolId).orElse(null)).get("content"));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("section", section);
        if (section.equals("photos")) m.put("data", photos(schoolId, c));
        else if (section.equals("videos")) m.put("data", videos(c));
        else m.put("data", PUBLIC_SECTIONS.get(section).apply(c));
        return ResponseEntity.ok(m);
    }

    /** Address of this server for full picture links, e.g. https://thesoftschool.com (app.public-base-url). */
    @org.springframework.beans.factory.annotation.Value("${app.public-base-url:https://thesoftschool.com}")
    String publicBaseUrl = "https://thesoftschool.com";

    String pictureUrl(String schoolId, String file) {
        String base = publicBaseUrl == null || publicBaseUrl.isBlank() ? "https://thesoftschool.com" : publicBaseUrl.replaceAll("/+$", "");
        return base + "/api/public/website/" + java.net.URLEncoder.encode(schoolId, java.nio.charset.StandardCharsets.UTF_8).replace("+", "%20")
                + "/images/" + java.net.URLEncoder.encode(file, java.nio.charset.StandardCharsets.UTF_8).replace("+", "%20");
    }

    /** Gallery pictures, in order, each with a ready-to-use full link. */
    ArrayNode photos(String schoolId, JsonNode c) {
        ArrayNode out = JSON.createArrayNode();
        for (JsonNode g : c.path("gallery")) {
            String img = g.path("image").asText("");
            if ("video".equals(g.path("type").asText("")) || img.isEmpty()) continue;
            ObjectNode o = out.addObject();
            o.put("image", img);
            o.put("url", pictureUrl(schoolId, img));
            o.put("caption", g.path("caption").asText(""));
        }
        return out;
    }

    /** Gallery video links, in order, with an embed link (YouTube / Vimeo) and a YouTube thumbnail. */
    static ArrayNode videos(JsonNode c) {
        ArrayNode out = JSON.createArrayNode();
        for (JsonNode g : c.path("gallery")) {
            String link = g.path("video").asText("");
            if (!"video".equals(g.path("type").asText("")) || link.isEmpty()) continue;
            ObjectNode o = out.addObject();
            o.put("video", link);
            String yt = youtubeId(link), vm = vimeoId(link);
            o.put("embedUrl", yt != null ? "https://www.youtube.com/embed/" + yt : vm != null ? "https://player.vimeo.com/video/" + vm : "");
            o.put("thumbnail", yt != null ? "https://img.youtube.com/vi/" + yt + "/hqdefault.jpg" : "");
            o.put("caption", g.path("caption").asText(""));
        }
        return out;
    }

    private static final Pattern YT = Pattern.compile(
            "^https?://(?:www\\.|m\\.)?(?:youtube\\.com/(?:watch\\?(?:.*&)?v=|shorts/|embed/|live/)|youtu\\.be/)([A-Za-z0-9_-]{11})(?:[?&#/].*)?$");
    private static final Pattern VIMEO = Pattern.compile("^https?://(?:www\\.|player\\.)?vimeo\\.com/(?:video/)?(\\d{4,12})(?:[?#/].*)?$");

    static String youtubeId(String url) {
        java.util.regex.Matcher m = YT.matcher(url.trim());
        return m.matches() ? m.group(1) : null;
    }

    static String vimeoId(String url) {
        java.util.regex.Matcher m = VIMEO.matcher(url.trim());
        return m.matches() ? m.group(1) : null;
    }

    /** Section name in the API address -> what it returns (from the public content). */
    static final Map<String, java.util.function.Function<JsonNode, JsonNode>> PUBLIC_SECTIONS = new LinkedHashMap<>();
    static {
        java.util.function.BiFunction<String, String, java.util.function.Function<JsonNode, JsonNode>> textWithPics =
            (key, name) -> c -> {
                ObjectNode o = JSON.createObjectNode();
                o.put("title", name);
                o.set("text", c.path("details").path(key));
                o.set("pictures", c.path("details").path("pictures").path(key));
                return o;
            };
        PUBLIC_SECTIONS.put("about-us", textWithPics.apply("aboutUs", "About Us"));
        PUBLIC_SECTIONS.put("why-us", textWithPics.apply("whyUs", "Why Us"));
        PUBLIC_SECTIONS.put("history", textWithPics.apply("history", "School History"));
        PUBLIC_SECTIONS.put("vision", textWithPics.apply("vision", "School Vision"));
        PUBLIC_SECTIONS.put("mission", textWithPics.apply("mission", "School Mission"));
        PUBLIC_SECTIONS.put("leadership-messages", c -> c.path("details").path("leaders"));
        PUBLIC_SECTIONS.put("founders", c -> {
            ObjectNode o = JSON.createObjectNode();
            o.set("foundedYear", c.path("details").path("foundedYear"));
            o.set("founders", c.path("details").path("founders"));
            return o;
        });
        PUBLIC_SECTIONS.put("facilities", c -> c.path("details").path("facilities"));
        PUBLIC_SECTIONS.put("downloads", c -> c.path("details").path("downloads"));
        PUBLIC_SECTIONS.put("contact", c -> {
            ObjectNode o = JSON.createObjectNode();
            o.set("phones", c.path("details").path("phones"));
            o.set("address", c.path("details").path("address"));
            return o;
        });
        PUBLIC_SECTIONS.put("management-faculty", c -> c.path("faculty").path("management"));
        PUBLIC_SECTIONS.put("teaching-faculty", c -> c.path("faculty").path("teaching"));
        PUBLIC_SECTIONS.put("gallery", c -> c.path("gallery"));
        PUBLIC_SECTIONS.put("photos", c -> c.path("gallery"));   // built in publicSection(): pictures with full links
        PUBLIC_SECTIONS.put("videos", c -> c.path("gallery"));   // built in publicSection(): videos with embed links
        PUBLIC_SECTIONS.put("news", c -> c.path("news"));
        PUBLIC_SECTIONS.put("news-popup", c -> c.path("newsPopup"));
        PUBLIC_SECTIONS.put("hero", c -> c.path("components").path("hero"));
        PUBLIC_SECTIONS.put("slider", c -> c.path("components").path("slider"));
        PUBLIC_SECTIONS.put("faqs", c -> c.path("components").path("faqs"));
        PUBLIC_SECTIONS.put("achievements", c -> c.path("components").path("achievements"));
        PUBLIC_SECTIONS.put("events", c -> c.path("components").path("events"));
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

    /** A Downloads PDF, opened in the browser (inline) under its original name when known. */
    @GetMapping("/api/public/website/{schoolId}/files/{file:.+}")
    public ResponseEntity<byte[]> publicPdf(@PathVariable String schoolId, @PathVariable String file,
                                            HttpServletResponse response) {
        Path p = files.websitePdf(schoolId, file);
        if (p == null) return ResponseEntity.notFound().build();
        try {
            byte[] bytes = Files.readAllBytes(p);
            if (!"application/pdf".equals(FileStorageService.detectMediaType(bytes))) return ResponseEntity.notFound().build();
            String name = repository.findBySchoolId(schoolId).map(r -> {
                for (JsonNode dl : parse(r.getContent()).path("details").path("downloads")) {
                    if (file.equals(dl.path("file").asText())) return dl.path("fileName").asText("");
                }
                return "";
            }).orElse("");
            if (name.isEmpty()) name = "download.pdf";
            String ascii = name.replaceAll("[^A-Za-z0-9 ._()\\-]", "_");
            String encoded = java.net.URLEncoder.encode(name, java.nio.charset.StandardCharsets.UTF_8).replace("+", "%20");
            response.setHeader("Content-Disposition", "inline; filename=\"" + ascii + "\"; filename*=UTF-8''" + encoded);
            response.setHeader("Cache-Control", "public, max-age=2592000, immutable");
            response.setHeader("X-Content-Type-Options", "nosniff");
            return ResponseEntity.ok().contentType(MediaType.parseMediaType("application/pdf")).body(bytes);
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
        details.put("vision", text(d.get("vision"), MAX_LONG_TEXT, "School Vision"));
        details.put("mission", text(d.get("mission"), MAX_LONG_TEXT, "School Mission"));

        // Up to 2 pictures for each text section. Missing / foreign files are dropped.
        JsonNode dp = obj(d.get("pictures"));
        ObjectNode pics = details.putObject("pictures");
        for (String[] sec : SECTIONS) {
            ArrayNode a = pics.putArray(sec[0]);
            for (JsonNode n : list(dp.get(sec[0]), MAX_SECTION_PICS, sec[1] + " pictures")) {
                String img = picture(schoolId, n);
                if (!img.isEmpty()) a.add(img);
            }
        }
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
            o.put("enabled", enabled(po));
            o.put("id", id);
            o.put("number", v);
        }
        for (String v : legacyNumbers) {
            int id = 1;
            while (phoneIds.contains(id)) id++;
            phoneIds.add(id);
            ObjectNode o = phones.addObject();
            o.put("enabled", true);
            o.put("id", id);
            o.put("number", v);
        }

        ArrayNode founders = details.putArray("founders");
        for (JsonNode f : list(d.get("founders"), MAX_FOUNDERS, "founders")) {
            JsonNode fo = obj(f);
            ObjectNode o = founders.addObject();
            o.put("enabled", enabled(fo));
            o.put("name", text(fo.get("name"), MAX_NAME, "Founder name"));
            o.put("role", text(fo.get("role"), MAX_NAME, "Founder title"));
            o.put("photo", picture(schoolId, fo.get("photo")));
        }

        // Facilities the school provides: title, optional picture, description.
        ArrayNode facilities = details.putArray("facilities");
        for (JsonNode f : list(d.get("facilities"), MAX_FACILITIES, "facilities")) {
            JsonNode fo = obj(f);
            String title = text(fo.get("title"), MAX_SHORT_TEXT, "Facility title");
            String desc = text(fo.get("description"), MAX_DESCRIPTION, "Facility description");
            String img = picture(schoolId, fo.get("image"));
            if (title.isEmpty() && desc.isEmpty() && img.isEmpty()) continue;   // an untouched new card
            ObjectNode o = facilities.addObject();
            o.put("enabled", enabled(fo));
            o.put("title", title);
            o.put("image", img);
            o.put("description", desc);
        }

        // Leadership messages: picture, name, designation, message (e.g. the Principal's message).
        ArrayNode leaders = details.putArray("leaders");
        for (JsonNode l : list(d.get("leaders"), MAX_LEADERS, "leadership messages")) {
            JsonNode lo = obj(l);
            String name = text(lo.get("name"), MAX_NAME, "Leader name");
            String designation = text(lo.get("designation"), MAX_NAME, "Designation");
            String message = text(lo.get("message"), MAX_MESSAGE, "Message");
            String photo = picture(schoolId, lo.get("photo"));
            if (name.isEmpty() && designation.isEmpty() && message.isEmpty() && photo.isEmpty()) continue;
            ObjectNode o = leaders.addObject();
            o.put("enabled", enabled(lo));
            o.put("name", name);
            o.put("designation", designation);
            o.put("message", message);
            o.put("photo", photo);
        }

        // Downloads: PDFs with a title and an optional description. A download is its file:
        // without a stored PDF it is dropped. The size comes from the file on disk.
        ArrayNode downloads = details.putArray("downloads");
        Set<String> seenPdfs = new HashSet<>();
        for (JsonNode dl : list(d.get("downloads"), MAX_DOWNLOADS, "downloads")) {
            JsonNode dlo = obj(dl);
            String file = dlo.path("file").asText("").trim();
            Path pdf = files.websitePdf(schoolId, file);
            if (pdf == null || !seenPdfs.add(file)) continue;
            ObjectNode o = downloads.addObject();
            o.put("enabled", enabled(dlo));
            o.put("title", text(dlo.get("title"), MAX_SHORT_TEXT, "Download title"));
            o.put("description", text(dlo.get("description"), MAX_DESCRIPTION, "Download description"));
            o.put("file", file);
            o.put("fileName", safeFileName(text(dlo.get("fileName"), MAX_SHORT_TEXT, "File name")));
            long size = 0;
            try { size = Files.size(pdf); } catch (IOException ignored) { /* shown as unknown */ }
            o.put("size", size);
        }

        // Faculty: management (principal, directors, ...) and teaching staff.
        // Picture optional for both; teaching staff also have a qualification.
        JsonNode fac = obj(in.get("faculty"));
        ObjectNode faculty = out.putObject("faculty");
        faculty.set("management", people(schoolId, fac.get("management"), MAX_MGMT_FACULTY, "management faculty", false));
        faculty.set("teaching", people(schoolId, fac.get("teaching"), MAX_TEACH_FACULTY, "teaching faculty", true));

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
                o.put("enabled", enabled(go));
                o.put("type", "video");
                o.put("video", link);
            } else if ("image".equals(type)) {
                String img = picture(schoolId, go.get("image"));
                if (img.isEmpty()) continue;                  // a picture item is its picture
                o = gallery.addObject();
                o.put("enabled", enabled(go));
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
            o.put("enabled", enabled(no));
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
        JsonNode comps = obj(in.get("components"));
        ObjectNode compsOut = out.putObject("components");
        JsonNode h = obj(comps.get("hero"));
        ObjectNode hero = compsOut.putObject("hero");
        hero.put("image", picture(schoolId, h.get("image")));
        ArrayNode headings = hero.putArray("headings");
        for (JsonNode hd : list(h.get("headings"), MAX_HERO_HEADINGS, "hero headings")) {
            JsonNode ho = obj(hd);
            String level = ho.path("level").asText("h1").toLowerCase(Locale.ROOT);
            if (!HEADING_LEVELS.contains(level)) throw new IllegalArgumentException("Heading level must be H1 to H6.");
            ObjectNode o = headings.addObject();
            o.put("enabled", enabled(ho));
            o.put("text", text(ho.get("text"), MAX_SHORT_TEXT, "Heading"));
            o.put("level", level);
        }
        hero.put("paragraph", text(h.get("paragraph"), MAX_PARAGRAPH, "Hero paragraph"));

        // Components › Slider: pictures shown one after another on the home page.
        // A slide may use a picture that is also in the gallery (same file); it stays on disk
        // as long as either one still uses it.
        ArrayNode slider = compsOut.putArray("slider");
        Set<String> seenSlides = new HashSet<>();
        for (JsonNode sl : list(comps.get("slider"), MAX_SLIDES, "slider pictures")) {
            String img = picture(schoolId, obj(sl).get("image"));
            if (img.isEmpty() || !seenSlides.add(img)) continue;
            slider.addObject().put("image", img).put("enabled", enabled(obj(sl)));
        }

        // Components › FAQs: question + answer.
        ArrayNode faqs = compsOut.putArray("faqs");
        for (JsonNode f : list(comps.get("faqs"), MAX_FAQS, "FAQs")) {
            JsonNode fo = obj(f);
            String q = text(fo.get("question"), MAX_SHORT_TEXT * 2, "Question");
            String a = text(fo.get("answer"), MAX_MESSAGE, "Answer");
            if (q.isEmpty() && a.isEmpty()) continue;
            ObjectNode o = faqs.addObject();
            o.put("enabled", enabled(fo));
            o.put("question", q);
            o.put("answer", a);
        }

        // Components › Achievements: every field optional.
        ArrayNode achievements = compsOut.putArray("achievements");
        for (JsonNode ac : list(comps.get("achievements"), MAX_ACHIEVEMENTS, "achievements")) {
            JsonNode ao = obj(ac);
            String title = text(ao.get("title"), MAX_SHORT_TEXT, "Achievement title");
            String category = text(ao.get("category"), MAX_NAME, "Category");
            String year = achievementYear(ao.get("year"));
            String awardedBy = text(ao.get("awardedBy"), MAX_SHORT_TEXT, "Awarded by");
            String recipient = text(ao.get("recipient"), MAX_SHORT_TEXT, "Recipient");
            String desc = text(ao.get("description"), MAX_DESCRIPTION, "Achievement description");
            String img = picture(schoolId, ao.get("image"));
            if (title.isEmpty() && category.isEmpty() && year.isEmpty() && awardedBy.isEmpty()
                    && recipient.isEmpty() && desc.isEmpty() && img.isEmpty()) continue;
            ObjectNode o = achievements.addObject();
            o.put("enabled", enabled(ao));
            o.put("title", title);
            o.put("category", category);
            o.put("year", year);
            o.put("awardedBy", awardedBy);
            o.put("recipient", recipient);
            o.put("description", desc);
            o.put("image", img);
        }

        // Components › Events: only the title is required; an event without a title is not stored
        // (the page keeps it on screen with a hint). Status: upcoming / completed, see eventStatus().
        ArrayNode events = compsOut.putArray("events");
        for (JsonNode ev : list(comps.get("events"), MAX_EVENTS, "events")) {
            JsonNode eo = obj(ev);
            String title = text(eo.get("title"), MAX_SHORT_TEXT, "Event title");
            if (title.isEmpty()) continue;
            String status = eo.path("status").asText("upcoming");
            if (!EVENT_STATUS.contains(status)) throw new IllegalArgumentException("Event status must be Upcoming or Completed.");
            ObjectNode o = events.addObject();
            o.put("enabled", enabled(eo));
            o.put("title", title);
            o.put("category", text(eo.get("category"), MAX_NAME, "Event category"));
            o.put("date", date(eo.get("date")));
            o.put("time", eventTime(eo.get("time")));
            o.put("location", text(eo.get("location"), MAX_SHORT_TEXT, "Event location"));
            o.put("description", text(eo.get("description"), MAX_DESCRIPTION, "Event description"));
            o.put("image", picture(schoolId, eo.get("image")));
            o.put("status", status);
            // true only when the admin chose "Upcoming" for an event whose date has already passed
            o.put("keepUpcoming", "upcoming".equals(status) && eo.path("keepUpcoming").asBoolean(false));
        }
        applyEventStatus(out);

        // Whole sections can be hidden from the website (Settings shows a "Show on website" switch).
        JsonNode vin = obj(in.get("visibility"));
        ObjectNode vis = out.putObject("visibility");
        for (String k : SECTION_KEYS) vis.put(k, vin.path(k).asBoolean(true));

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

    /** One faculty list: name, title, (qualification), description, optional photo. */
    private ArrayNode people(String schoolId, JsonNode arr, int max, String what, boolean withQualification) {
        ArrayNode out = JSON.createArrayNode();
        for (JsonNode p : list(arr, max, what)) {
            JsonNode po = obj(p);
            String name = text(po.get("name"), MAX_NAME, "Name");
            String title = text(po.get("title"), MAX_NAME, "Title");
            String qual = withQualification ? text(po.get("qualification"), MAX_SHORT_TEXT, "Qualification") : "";
            String desc = text(po.get("description"), MAX_DESCRIPTION, "Description");
            String photo = picture(schoolId, po.get("photo"));
            if (name.isEmpty() && title.isEmpty() && qual.isEmpty() && desc.isEmpty() && photo.isEmpty()) continue;
            ObjectNode o = out.addObject();
            o.put("enabled", enabled(po));
            o.put("name", name);
            o.put("title", title);
            if (withQualification) o.put("qualification", qual);
            o.put("description", desc);
            o.put("photo", photo);
        }
        return out;
    }

    /** An item is shown on the website unless it was switched off ("enabled": false). */
    private static boolean enabled(JsonNode item) {
        return item == null || !item.has("enabled") || item.path("enabled").asBoolean(true);
    }

    /** Sections that can be hidden as a whole; see publicView(). */
    static final String[] SECTION_KEYS = {
        "aboutUs", "whyUs", "history", "vision", "mission", "leaders", "founders", "facilities",
        "downloads", "contact", "management", "teaching", "gallery", "news", "hero", "slider",
        "faqs", "achievements", "events",
    };

    /**
     * What the public website gets: the saved content without anything the admin switched off —
     * items with "enabled": false are removed from every list, and hidden sections are emptied.
     * Settings itself (GET /api/settings/...) always gets everything.
     */
    static JsonNode publicView(JsonNode content) {
        JsonNode c = content.deepCopy();
        dropDisabled(c);
        JsonNode vis = c.path("visibility");
        ObjectNode d = c.path("details") instanceof ObjectNode ? (ObjectNode) c.path("details") : null;
        ObjectNode comps = c.path("components") instanceof ObjectNode ? (ObjectNode) c.path("components") : null;
        ObjectNode fac = c.path("faculty") instanceof ObjectNode ? (ObjectNode) c.path("faculty") : null;
        ObjectNode root = (ObjectNode) c;
        for (String k : SECTION_KEYS) {
            if (vis.path(k).asBoolean(true)) continue;
            switch (k) {
                case "aboutUs": case "whyUs": case "history": case "vision": case "mission":
                    if (d != null) {
                        d.put(k, "");
                        if (d.path("pictures") instanceof ObjectNode) ((ObjectNode) d.path("pictures")).putArray(k);
                    }
                    break;
                case "leaders": case "founders": case "facilities": case "downloads":
                    if (d != null) d.putArray(k);
                    break;
                case "contact":
                    if (d != null) { d.putArray("phones"); d.put("address", ""); }
                    break;
                case "management": case "teaching":
                    if (fac != null) fac.putArray(k);
                    break;
                case "gallery": case "news":
                    root.putArray(k);
                    break;
                case "hero":
                    if (comps != null) {
                        ObjectNode h = comps.putObject("hero");
                        h.put("image", ""); h.putArray("headings"); h.put("paragraph", "");
                    }
                    break;
                default:   // slider, faqs, achievements, events
                    if (comps != null) comps.putArray(k);
            }
        }
        return c;
    }

    /** Removes list items marked "enabled": false, at any depth. */
    private static void dropDisabled(JsonNode n) {
        if (n.isArray()) {
            ArrayNode a = (ArrayNode) n;
            for (int i = a.size() - 1; i >= 0; i--) {
                JsonNode x = a.get(i);
                if (x.isObject() && x.has("enabled") && !x.path("enabled").asBoolean(true)) a.remove(i);
                else dropDisabled(x);
            }
        } else if (n.isObject()) {
            n.forEach(SchoolWebsiteController::dropDisabled);
        }
    }

    private static String eventTime(JsonNode n) {
        String s = text(n, 5, "Event time");
        if (s.isEmpty()) return "";
        if (!TIME.matcher(s).matches()) throw new IllegalArgumentException("Event time must look like 09:30 or 14:00.");
        return s;
    }

    /**
     * Upcoming events whose date has passed become Completed: the day after the event, in
     * Pakistan time. An event the admin deliberately set back to Upcoming after its date
     * (keepUpcoming) is left alone. Runs on every save and every read, so the public website
     * shows the right status even when nobody opens Settings.
     */
    static void applyEventStatus(JsonNode content) {
        JsonNode events = content.path("components").path("events");
        if (!events.isArray()) return;
        String today = java.time.LocalDate.now(SCHOOL_ZONE).toString();
        for (JsonNode ev : events) {
            if (!(ev instanceof ObjectNode)) continue;
            ObjectNode o = (ObjectNode) ev;
            String d = o.path("date").asText("");
            if ("upcoming".equals(o.path("status").asText()) && !d.isEmpty() && d.compareTo(today) < 0
                    && !o.path("keepUpcoming").asBoolean(false)) {
                o.put("status", "completed");
            }
        }
    }

    private static String achievementYear(JsonNode n) {
        String s = text(n, 4, "Achievement year");
        if (s.isEmpty()) return "";
        int y;
        try { y = Integer.parseInt(s); } catch (NumberFormatException e) { throw new IllegalArgumentException("Achievement year must be a year, e.g. 2024."); }
        int max = Year.now().getValue() + 1;
        if (y < 1800 || y > max) throw new IllegalArgumentException("Achievement year must be between 1800 and " + max + ".");
        return String.valueOf(y);
    }

    /** The PDF's original name, kept only for showing / downloading: letters, digits, space, . _ - ( ). */
    static String safeFileName(String s) {
        String clean = s.replaceAll("[^\\p{L}\\p{N} ._()\\-]", "").trim();
        if (clean.isEmpty()) return "";
        if (!clean.toLowerCase(Locale.ROOT).endsWith(".pdf")) clean = clean + ".pdf";
        return clean.length() > 120 ? clean.substring(0, 116) + ".pdf" : clean;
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
        JsonNode content = row == null ? emptyContent() : parse(row.getContent());
        applyEventStatus(content);
        m.put("content", content);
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
        d.put("vision", ""); d.put("mission", "");
        ObjectNode pics = d.putObject("pictures");
        for (String[] sec : SECTIONS) pics.putArray(sec[0]);
        d.put("address", ""); d.put("foundedYear", "");
        d.putArray("phones"); d.putArray("founders"); d.putArray("facilities");
        d.putArray("leaders"); d.putArray("downloads");
        ObjectNode fac = o.putObject("faculty");
        fac.putArray("management"); fac.putArray("teaching");
        o.putArray("gallery");
        o.putArray("news");
        ObjectNode popup = o.putObject("newsPopup");
        popup.put("enabled", false); popup.put("type", "text");
        popup.put("heading", ""); popup.put("text", ""); popup.put("image", ""); popup.put("video", "");
        ObjectNode comps = o.putObject("components");
        ObjectNode hero = comps.putObject("hero");
        hero.put("image", ""); hero.putArray("headings"); hero.put("paragraph", "");
        comps.putArray("slider"); comps.putArray("faqs"); comps.putArray("achievements"); comps.putArray("events");
        ObjectNode vis = o.putObject("visibility");
        for (String k : SECTION_KEYS) vis.put(k, true);
        return o;
    }

    private static Set<String> referencedPictures(JsonNode c) {
        Set<String> s = new HashSet<>();
        JsonNode d = c.path("details");
        d.path("founders").forEach(f -> s.add(f.path("photo").asText("")));
        d.path("facilities").forEach(f -> s.add(f.path("image").asText("")));
        c.path("faculty").path("management").forEach(f -> s.add(f.path("photo").asText("")));
        c.path("faculty").path("teaching").forEach(f -> s.add(f.path("photo").asText("")));
        c.path("gallery").forEach(g -> s.add(g.path("image").asText("")));
        c.path("news").forEach(n -> s.add(n.path("image").asText("")));
        s.add(c.path("components").path("hero").path("image").asText(""));
        c.path("components").path("slider").forEach(x -> s.add(x.path("image").asText("")));
        c.path("components").path("achievements").forEach(x -> s.add(x.path("image").asText("")));
        c.path("components").path("events").forEach(x -> s.add(x.path("image").asText("")));
        d.path("leaders").forEach(x -> s.add(x.path("photo").asText("")));
        d.path("downloads").forEach(x -> s.add(x.path("file").asText("")));
        d.path("pictures").forEach(arr -> arr.forEach(x -> s.add(x.asText(""))));
        s.add(c.path("newsPopup").path("image").asText(""));
        s.remove("");
        return s;
    }

    private long diskBytes(String schoolId) throws IOException {
        Path dir = files.websiteDir(schoolId);
        if (!Files.isDirectory(dir)) return 0;
        long total = 0;
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir)) {
            for (Path p : ds) {
                try { total += Files.size(p); } catch (IOException ignored) { /* skip */ }
            }
        }
        return total;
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
