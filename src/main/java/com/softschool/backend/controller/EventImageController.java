package com.softschool.backend.controller;

import com.softschool.backend.model.EventImage;
import com.softschool.backend.repository.EventImageRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * The "event image" shown to every user after the splash screen (website + Android app).
 *   GET    /api/app/event         public - { active, id }   (active=false when no image is set)
 *   GET    /api/app/event/image   public - the picture itself (original quality, no re-compression)
 *   GET    /api/admin/app-event   super admin - same as the public status
 *   PUT    /api/admin/app-event   super admin - { image: "data:image/...;base64,..." }
 *   DELETE /api/admin/app-event   super admin - removes it; nobody sees it afterwards
 * Stored in the database (table event_image), like the payment screenshots: nothing depends on folder
 * permissions, and a redeploy cannot lose the picture. The current picture is also kept in memory,
 * because every visitor asks for it.
 */
@RestController
public class EventImageController {

    private static final Logger log = LoggerFactory.getLogger(EventImageController.class);
    private static final int MAX_BYTES = 6 * 1024 * 1024;
    private final EventImageRepository repository;
    private volatile EventImage cached;     // only used while its version is still the one in the database

    public EventImageController(EventImageRepository repository) {
        this.repository = repository;
    }

    private Map<String, Object> meta() {
        List<String> versions = repository.findVersions();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("active", !versions.isEmpty());
        if (!versions.isEmpty()) m.put("id", versions.get(0));
        return m;
    }

    @GetMapping("/api/app/event")
    public Map<String, Object> status() { return meta(); }

    @GetMapping("/api/admin/app-event")
    public Map<String, Object> adminStatus() { return meta(); }

    @GetMapping("/api/app/event/image")
    public ResponseEntity<byte[]> image() {
        List<String> versions = repository.findVersions();
        if (versions.isEmpty()) return ResponseEntity.notFound().build();
        EventImage img = cached;
        if (img == null || !versions.get(0).equals(img.getImageVersion())) {
            img = repository.findById(EventImage.ONLY_ID).orElse(null);
            if (img == null) return ResponseEntity.notFound().build();
            cached = img;
        }
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(img.getMimeType()))
                .cacheControl(CacheControl.maxAge(1, TimeUnit.HOURS).cachePublic())
                .body(img.getImageData());
    }

    @PutMapping("/api/admin/app-event")
    public synchronized ResponseEntity<?> upload(@RequestBody Map<String, Object> body) {
        String data = body.get("image") == null ? "" : String.valueOf(body.get("image"));
        int comma = data.indexOf(',');
        if (!data.startsWith("data:image/") || comma < 0) return bad("Please choose an image file.");
        String mime = data.substring(5, data.indexOf(';') > 0 ? data.indexOf(';') : comma).toLowerCase();
        if (!mime.equals("image/jpeg") && !mime.equals("image/png") && !mime.equals("image/webp")) return bad("Use a JPG, PNG or WebP image.");
        byte[] bytes;
        try { bytes = Base64.getDecoder().decode(data.substring(comma + 1)); } catch (Exception e) { return bad("The image could not be read."); }
        if (bytes.length == 0 || bytes.length > MAX_BYTES) return bad("The image must be smaller than 6 MB.");
        try {
            EventImage row = new EventImage();
            row.setImageVersion(String.valueOf(System.currentTimeMillis()));
            row.setMimeType(mime);
            row.setImageData(bytes);
            repository.save(row);
            return ResponseEntity.ok(meta());
        } catch (Exception e) {
            log.error("Could not save the event image", e);
            return ResponseEntity.status(500).body(java.util.Collections.singletonMap("error", "Could not save the image on the server."));
        }
    }

    @DeleteMapping("/api/admin/app-event")
    public synchronized ResponseEntity<?> remove() {
        try {
            repository.deleteAll();
            cached = null;
            return ResponseEntity.ok(meta());
        } catch (Exception e) {
            log.error("Could not remove the event image", e);
            return ResponseEntity.status(500).body(java.util.Collections.singletonMap("error", "Could not remove the image."));
        }
    }

    private ResponseEntity<?> bad(String msg) { return ResponseEntity.badRequest().body(java.util.Collections.singletonMap("error", msg)); }
}
