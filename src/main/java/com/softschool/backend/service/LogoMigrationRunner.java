package com.softschool.backend.service;

import com.softschool.backend.model.School;
import com.softschool.backend.repository.SchoolRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;

/**
 * One-time move of base64 school logos into files.
 * LOGO_MIGRATION_MODE = off (default) | dry-run (changes nothing) | run
 *
 * Before a row is changed, an UPDATE restoring its old value is written to
 * {upload dir}/logo-migration/rollback-{time}.sql. Each file is read back and compared before the
 * row is updated. Safe to run again: rows already moved are skipped.
 */
@Component
public class LogoMigrationRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(LogoMigrationRunner.class);

    @Autowired private SchoolRepository schools;
    @Autowired private SchoolLogos schoolLogos;   // makes sure the folder is ready first

    @Value("${app.logo-migration.mode:off}")
    private String mode;

    @Value("${app.upload.dir:uploads}")
    private String uploadDir;

    @Override
    public void run(ApplicationArguments args) throws IOException {
        boolean write = "run".equalsIgnoreCase(mode.trim());
        if (!write && !"dry-run".equalsIgnoreCase(mode.trim())) return;

        Path rollback = null;
        if (write) {
            Path folder = Files.createDirectories(Paths.get(uploadDir, "logo-migration"));
            rollback = folder.resolve("rollback-" + System.currentTimeMillis() + ".sql");
        }

        int moved = 0, skipped = 0, failed = 0;
        for (School school : schools.findAll()) {
            String old = school.getLogo();
            if (old == null || old.isEmpty() || SchoolLogos.isFile(old)) continue;
            byte[] bytes = old.startsWith("data:image/") ? SchoolLogos.decode(old) : null;
            String ext = bytes == null ? null
                    : FileStorageService.detectExtension(bytes, Math.min(bytes.length, 16));
            if (ext == null || ext.equals(".pdf")) {
                skipped++;
                log.warn("Logo migration: {} left unchanged (not a PNG/JPEG/GIF/WebP data URI)", school.getSchoolId());
                continue;
            }
            if (!write) {
                moved++;
                continue;
            }
            try {
                String path = SchoolLogos.store(old);
                if (!Arrays.equals(bytes, Files.readAllBytes(SchoolLogos.find(path.substring(6))))) {
                    throw new IOException("file does not match the original");
                }
                Files.writeString(rollback,
                        "UPDATE schools SET logo='" + old.replace("'", "''") + "' WHERE id=" + school.getId() + ";\n",
                        StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                school.setLogo(path);
                schools.save(school);
                moved++;
            } catch (Exception e) {
                failed++;
                log.error("Logo migration: {} failed and was left unchanged", school.getSchoolId(), e);
            }
        }
        log.info("Logo migration ({}): {} {}, {} skipped, {} failed{}", mode, moved,
                write ? "moved" : "would be moved", skipped, failed,
                rollback == null ? "" : ". Rollback file: " + rollback.toAbsolutePath());
    }
}
