package com.softschool.backend.service;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.Base64;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * School logos as files in {app.upload.dir}/logos. The database holds only "logos/{uuid}.{ext}".
 *
 * School apps, portals, offline mode and backups still receive a data: URI (see {@link #inline}),
 * so nothing changes for them. The super admin list receives a short URL (see {@link #url}).
 * Values that are not a file path (old data: URIs, SVG etc.) are passed through untouched.
 */
@Component
public class SchoolLogos {

    public static final String URL_PREFIX = "/api/public/logos/";
    private static final Pattern NAME = Pattern.compile(
            "^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.(jpg|png|gif|webp)$");
    private static final Logger log = LoggerFactory.getLogger(SchoolLogos.class);

    private static volatile Path dir;

    @Value("${app.upload.dir:uploads}")
    private String uploadDir;

    @PostConstruct
    public void init() {
        use(Paths.get(uploadDir));
    }

    static void use(Path uploadRoot) {
        try {
            Path d = uploadRoot.toAbsolutePath().normalize().resolve("logos");
            Files.createDirectories(d);
            dir = d;
        } catch (IOException e) {
            throw new UncheckedIOException("Could not create the logos folder", e);
        }
    }

    public static boolean isFile(String stored) {
        return stored != null && stored.startsWith("logos/") && NAME.matcher(stored.substring(6)).matches();
    }

    /** The logo file with this name, or null. */
    public static Path find(String name) {
        if (dir == null || name == null || !NAME.matcher(name).matches()) return null;
        Path p = dir.resolve(name);
        return Files.isRegularFile(p) ? p : null;
    }

    /** data: URI of a PNG/JPEG/GIF/WebP -> writes the file and returns its path. Anything else is returned as is. */
    public static String store(String value) {
        if (dir == null || value == null || !value.startsWith("data:image/")) return value;
        byte[] bytes = decode(value);
        if (bytes == null) return value;
        String ext = FileStorageService.detectExtension(bytes, Math.min(bytes.length, 16));
        if (ext == null || ext.equals(".pdf")) return value;
        String name = UUID.randomUUID() + ext;
        try {
            Path part = dir.resolve(name + ".part");
            Files.write(part, bytes);
            Files.move(part, dir.resolve(name), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not save the school logo", e);
        }
        return "logos/" + name;
    }

    /** New value for School.logo after an update request. */
    public static String accept(String current, String incoming) {
        if (incoming == null) return current;                  // not changed
        if (incoming.isEmpty()) return "";                     // removed
        if (incoming.contains(URL_PREFIX)) return current;     // our own URL sent back: keep the logo
        return store(incoming);
    }

    /** What school-facing clients get: the same kind of data: URI as before. */
    public static String inline(String stored) {
        if (!isFile(stored)) return stored;
        Path p = find(stored.substring(6));
        try {
            if (p != null) {
                byte[] bytes = Files.readAllBytes(p);
                return "data:" + FileStorageService.detectMediaType(bytes) + ";base64,"
                        + Base64.getEncoder().encodeToString(bytes);
            }
        } catch (IOException e) {
            log.warn("Could not read logo file {}", stored, e);
        }
        log.warn("Logo file is missing: {}", stored);
        return "";
    }

    /** What the super admin list gets: a short URL the browser can cache. */
    public static String url(String stored) {
        return isFile(stored) ? URL_PREFIX + stored.substring(6) : stored;
    }

    public static byte[] decode(String dataUri) {
        int mark = dataUri.indexOf(";base64,");
        if (mark < 0) return null;
        try {
            return Base64.getMimeDecoder().decode(dataUri.substring(mark + 8));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
