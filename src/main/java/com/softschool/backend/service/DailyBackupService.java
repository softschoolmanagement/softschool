package com.softschool.backend.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.softschool.backend.model.School;
import com.softschool.backend.model.SchoolBackupSchedule;
import com.softschool.backend.repository.SchoolBackupScheduleRepository;
import com.softschool.backend.repository.SchoolRepository;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * DAILY AUTOMATIC BACKUP TO GOOGLE DRIVE (Settings > Backup > Daily backup).
 *
 * 1. A school turns it on and signs in to Google. The server keeps a long-lived Google
 *    permission (refresh token, encrypted) so it can upload while nobody is logged in.
 * 2. The school gets its OWN backup time. Times are handed out so schools are spread over the
 *    day: the day is split into slots (15 minutes by default) and a new school always gets the
 *    slot with the fewest schools, night slots first (22:00 - 06:00), then evening, then day.
 *    Inside its slot each school also gets its own minute, so even schools sharing a slot do
 *    not start together.
 * 3. Every minute the scheduler puts the schools whose time has come into a queue. A small pool
 *    of low-priority worker threads (backup.parallel, default 3) works through the queue, so only
 *    a few schools are backed up at the same time and the rest wait their turn.
 * 4. A backup only READS the data, on its own threads, so people using the software at that
 *    moment are not stopped or slowed down.
 * 5. Each backup is a new file in the school's "SoftSchool Backups" Drive folder. The newest
 *    backup.keep daily files (default 30) are kept; older daily files go to Drive's trash.
 *    Backups the school saved by hand are never touched.
 * 6. If a backup fails it is tried again 30 minutes later, up to 3 times a day. If Google access
 *    was removed, the school is asked to turn the daily backup on again.
 *
 * Offline-only schools keep their data on the phone, not on the server, so they cannot use it.
 * Runs on one server instance (the queue lives in memory).
 */
@Service
public class DailyBackupService {

    private static final Logger log = LoggerFactory.getLogger(DailyBackupService.class);

    public static final String FOLDER_NAME = "SoftSchool Backups";
    public static final String DAILY_MARKER = "-daily.softschool-backup";
    private static final int MAX_ATTEMPTS_PER_DAY = 3;
    private static final Duration RETRY_AFTER = Duration.ofMinutes(30);

    @Value("${backup.zone:Asia/Karachi}")
    private String zoneName;

    @Value("${backup.parallel:3}")
    private int parallel;

    @Value("${backup.keep:30}")
    private int keep;

    @Value("${backup.slot-minutes:15}")
    private int slotMinutes;

    @Autowired private SchoolBackupScheduleRepository scheduleRepository;
    @Autowired private SchoolRepository schoolRepository;
    @Autowired private BackupService backupService;
    @Autowired private GoogleDriveClient google;
    @Autowired private BackupTokenCipher cipher;
    @Autowired private ObjectMapper objectMapper;

    private ThreadPoolExecutor workers;
    private final Set<String> inQueue = ConcurrentHashMap.newKeySet();

    @PostConstruct
    void start() {
        int n = Math.max(1, Math.min(parallel, 10));
        AtomicInteger count = new AtomicInteger();
        workers = new ThreadPoolExecutor(n, n, 60, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), r -> {
            Thread t = new Thread(r, "daily-backup-" + count.incrementAndGet());
            t.setDaemon(true);
            t.setPriority(Thread.MIN_PRIORITY);   // users' requests always come first
            return t;
        });
        workers.allowCoreThreadTimeOut(true);
    }

    @PreDestroy
    void stop() {
        workers.shutdownNow();
    }

    private ZoneId zone() {
        try {
            return ZoneId.of(zoneName);
        } catch (Exception e) {
            return ZoneId.of("Asia/Karachi");
        }
    }

    private int slotSize() {
        int s = slotMinutes;
        return (s >= 5 && s <= 120 && 1440 % s == 0) ? s : 15;
    }

    // ═════════════ status / turn on / turn off ═════════════

    public Map<String, Object> status(String schoolId) {
        SchoolBackupSchedule s = scheduleRepository.findBySchoolId(schoolId).orElse(null);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("supported", !isOfflineOnly(schoolId));
        m.put("configured", google.isConfigured() && cipher.isConfigured());
        m.put("timeZone", zone().getId());
        m.put("keep", keep);
        m.put("enabled", s != null && s.isEnabled());
        if (s != null) {
            m.put("googleEmail", s.getGoogleEmail());
            m.put("time", s.getSlotMinute() == null ? null : String.format("%02d:%02d", s.getSlotMinute() / 60, s.getSlotMinute() % 60));
            m.put("lastStatus", s.getLastStatus());
            m.put("lastMessage", s.getLastMessage());
            m.put("lastRunAt", s.getLastRunAt());
            m.put("lastSuccessAt", s.getLastSuccessAt());
            m.put("lastFileName", s.getLastFileName());
            m.put("nextRunAt", s.isEnabled() ? nextRun(s, ZonedDateTime.now(zone())) : null);
        }
        return m;
    }

    /** Turns the daily backup on with the one-time Google code from the browser / app. */
    public Map<String, Object> connect(String schoolId, String code, String redirectUri) throws Exception {
        if (isOfflineOnly(schoolId)) throw new IllegalArgumentException("Daily backup is not available for offline-only schools: their data is kept on the phone.");
        if (!google.isConfigured() || !cipher.isConfigured()) throw new IllegalStateException("Daily backup is not set up on the server yet (Google client secret missing).");
        if (code == null || code.isBlank()) throw new IllegalArgumentException("Google sign-in did not finish. Please try again.");

        GoogleDriveClient.Tokens t;
        try {
            t = google.exchangeCode(code, redirectUri);
        } catch (GoogleDriveClient.GoogleException e) {
            // Website pop-ups use "postmessage"; if the browser sent its own origin and Google
            // wants "postmessage" (or the other way round), the code is still valid: try once more.
            if ("redirect_uri_mismatch".equals(e.reason) && !"postmessage".equals(redirectUri)) {
                t = google.exchangeCode(code, "postmessage");
            } else {
                throw new IllegalArgumentException("Google sign-in could not be completed. Please try again.");
            }
        }
        if (t.scope != null && !t.scope.contains(GoogleDriveClient.DRIVE_SCOPE)) {
            throw new IllegalArgumentException("Please allow access to Google Drive (tick the Google Drive box on Google's screen).");
        }
        if (t.refreshToken == null || t.refreshToken.isBlank()) {
            // Google gives the long-lived permission only once per grant.
            google.revoke(t.accessToken);
            throw new IllegalArgumentException("Google did not give permission for automatic backups. Please press \"Turn on\" again and allow access.");
        }
        String email = t.accessToken == null ? null : google.fetchEmail(t.accessToken);

        SchoolBackupSchedule s = scheduleRepository.findBySchoolId(schoolId).orElseGet(() -> {
            SchoolBackupSchedule n = new SchoolBackupSchedule();
            n.setSchoolId(schoolId);
            return n;
        });
        if (s.getSlotMinute() == null) s.setSlotMinute(pickSlot(schoolId));
        s.setEnabled(true);
        s.setGoogleEmail(email);
        s.setRefreshTokenEnc(cipher.encrypt(t.refreshToken));
        s.setDriveFolderId(null);              // a different Google account may have been chosen
        s.setLastStatus(null);
        s.setLastMessage(null);
        s.setNextRetryAt(null);
        s.setAttemptsToday(0);
        s.setLastAttemptDate(null);
        s.setUpdatedAt(Instant.now());
        scheduleRepository.save(s);
        return status(schoolId);
    }

    /** Turns the daily backup off, forgets the Google permission and frees the school's time slot. */
    public Map<String, Object> disable(String schoolId) {
        scheduleRepository.findBySchoolId(schoolId).ifPresent(s -> {
            String token = cipher.decrypt(s.getRefreshTokenEnc());
            s.setEnabled(false);
            s.setRefreshTokenEnc(null);
            s.setSlotMinute(null);
            s.setNextRetryAt(null);
            s.setUpdatedAt(Instant.now());
            scheduleRepository.save(s);
            google.revoke(token);
        });
        return status(schoolId);
    }

    /** "Back up now": puts the school in the queue straight away (at most every 10 minutes). */
    public Map<String, Object> runNow(String schoolId) {
        SchoolBackupSchedule s = scheduleRepository.findBySchoolId(schoolId)
                .filter(SchoolBackupSchedule::isEnabled)
                .orElseThrow(() -> new IllegalArgumentException("Turn on the daily backup first."));
        if (s.getLastRunAt() != null && s.getLastRunAt().isAfter(Instant.now().minus(Duration.ofMinutes(10)))
                && !"failed".equals(s.getLastStatus()) && !"disconnected".equals(s.getLastStatus())) {
            throw new IllegalArgumentException("A backup was made a few minutes ago. Please wait a little before trying again.");
        }
        enqueue(schoolId);
        return status(schoolId);
    }

    // ═════════════ choosing each school's time ═════════════

    /**
     * The slot with the fewest schools; among equal ones, quiet hours first.
     * Inside the slot the school gets its own minute (from its id), so schools sharing a slot
     * still start at different minutes.
     */
    synchronized int pickSlot(String schoolId) {
        int size = slotSize();
        int slots = 1440 / size;
        int[] used = new int[slots];
        for (SchoolBackupSchedule o : scheduleRepository.findByEnabledTrue()) {
            if (o.getSlotMinute() != null && !schoolId.equals(o.getSchoolId())) used[(o.getSlotMinute() / size) % slots]++;
        }
        int best = -1;
        for (int slot : preferredOrder(size)) {
            if (best < 0 || used[slot] < used[best]) best = slot;
        }
        int offset = Math.floorMod(schoolId.hashCode(), size);
        return best * size + offset;
    }

    /** Night (22:00-06:00) first, then evening (18:00-22:00), then early morning, then school hours. */
    private static List<Integer> preferredOrder(int size) {
        int[][] ranges = { {22 * 60, 24 * 60}, {0, 6 * 60}, {18 * 60, 22 * 60}, {6 * 60, 8 * 60}, {14 * 60, 18 * 60}, {8 * 60, 14 * 60} };
        List<Integer> order = new ArrayList<>();
        for (int[] r : ranges) {
            for (int m = r[0]; m < r[1]; m += size) order.add(m / size);
        }
        return order;
    }

    // ═════════════ the scheduler and the queue ═════════════

    /** Every minute: put the schools whose backup time has come into the queue. */
    @Scheduled(fixedDelay = 60_000L, initialDelay = 90_000L)
    public void tick() {
        ZonedDateTime now = ZonedDateTime.now(zone());
        for (SchoolBackupSchedule s : scheduleRepository.findByEnabledTrue()) {
            try {
                if (isDue(s, now)) enqueue(s.getSchoolId());
            } catch (Exception e) {
                log.warn("Daily backup: could not queue school {}: {}", s.getSchoolId(), e.getMessage());
            }
        }
    }

    private boolean isDue(SchoolBackupSchedule s, ZonedDateTime now) {
        if (s.getSlotMinute() == null || s.getRefreshTokenEnc() == null) return false;
        if ("disconnected".equals(s.getLastStatus())) return false;              // waits for the school to reconnect
        if (inQueue.contains(s.getSchoolId())) return false;
        int minuteNow = now.getHour() * 60 + now.getMinute();
        if (minuteNow < s.getSlotMinute()) return false;                         // its time has not come yet today
        LocalDate today = now.toLocalDate();
        if (!today.equals(s.getLastAttemptDate())) return true;                  // not tried yet today (also catches up after a restart)
        if ("ok".equals(s.getLastStatus())) return false;                        // done for today
        int attempts = s.getAttemptsToday() == null ? 0 : s.getAttemptsToday();
        if (attempts >= MAX_ATTEMPTS_PER_DAY) return false;
        return s.getNextRetryAt() == null || !Instant.now().isBefore(s.getNextRetryAt());
    }

    private void enqueue(String schoolId) {
        if (!inQueue.add(schoolId)) return;                                      // already waiting or running
        update(schoolId, s -> s.setLastStatus("queued"));
        try {
            workers.execute(() -> {
                try {
                    runBackup(schoolId);
                } finally {
                    inQueue.remove(schoolId);
                }
            });
        } catch (RuntimeException e) {
            inQueue.remove(schoolId);
            throw e;
        }
    }

    // ═════════════ one backup ═════════════

    private void runBackup(String schoolId) {
        ZonedDateTime now = ZonedDateTime.now(zone());
        LocalDate today = now.toLocalDate();
        SchoolBackupSchedule s = scheduleRepository.findBySchoolId(schoolId).orElse(null);
        if (s == null || !s.isEnabled()) return;
        String refreshToken = cipher.decrypt(s.getRefreshTokenEnc());

        update(schoolId, x -> {
            int attempts = today.equals(x.getLastAttemptDate()) && x.getAttemptsToday() != null ? x.getAttemptsToday() : 0;
            x.setLastAttemptDate(today);
            x.setAttemptsToday(attempts + 1);
            x.setLastStatus("running");
            x.setLastRunAt(Instant.now());
        });

        if (refreshToken == null) {
            finish(schoolId, "disconnected", "Google access could not be read. Please turn on the daily backup again.", null, null);
            return;
        }

        Path tmp = null;
        try {
            String access = google.refreshAccessToken(refreshToken);
            String folderId = google.ensureFolder(access, s.getDriveFolderId(), FOLDER_NAME);

            Map<String, Object> backup = backupService.buildBackup(schoolId, "daily");
            Object counts = backup.get("counts");
            tmp = Files.createTempFile("softschool-backup-", ".json");
            objectMapper.writeValue(tmp.toFile(), backup);
            backup = null;   // let the memory go before the upload

            String name = schoolId + "-" + now.format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmm")) + DAILY_MARKER + ".json";
            google.upload(access, folderId, name, tmp);
            try {
                google.trimOldBackups(access, folderId, DAILY_MARKER, keep);
            } catch (Exception e) {
                log.info("Daily backup: clean-up of old files failed for {}: {}", schoolId, e.getMessage());
            }
            finish(schoolId, "ok", summary(counts), name, folderId);
            log.info("Daily backup done for {} ({})", schoolId, name);
        } catch (GoogleDriveClient.GoogleException e) {
            boolean gone = "invalid_grant".equals(e.reason) || "unauthorized_client".equals(e.reason);
            finish(schoolId, gone || e.needsReconnect ? "disconnected" : "failed", e.getMessage(), null, null);
            log.warn("Daily backup failed for {}: {} ({})", schoolId, e.getMessage(), e.reason);
        } catch (Exception e) {
            finish(schoolId, "failed", "The backup could not be made. It will be tried again.", null, null);
            log.warn("Daily backup failed for {}", schoolId, e);
        } finally {
            if (tmp != null) {
                try { Files.deleteIfExists(tmp); } catch (Exception ignored) { /* temp dir is cleaned anyway */ }
            }
        }
    }

    private void finish(String schoolId, String status, String message, String fileName, String folderId) {
        update(schoolId, x -> {
            x.setLastStatus(status);
            x.setLastMessage(message == null ? null : message.substring(0, Math.min(message.length(), 500)));
            if ("ok".equals(status)) {
                x.setLastSuccessAt(Instant.now());
                x.setLastFileName(fileName);
                x.setNextRetryAt(null);
                if (folderId != null) x.setDriveFolderId(folderId);
            } else if ("failed".equals(status)) {
                x.setNextRetryAt(Instant.now().plus(RETRY_AFTER));
            }
        });
    }

    /** Re-reads the row before every change, so a school turning the backup on/off at the same moment is never overwritten. */
    private void update(String schoolId, Consumer<SchoolBackupSchedule> change) {
        scheduleRepository.findBySchoolId(schoolId).ifPresent(x -> {
            change.accept(x);
            x.setUpdatedAt(Instant.now());
            scheduleRepository.save(x);
        });
    }

    /** When the next backup will start (shown on the Backup page). */
    private Instant nextRun(SchoolBackupSchedule s, ZonedDateTime now) {
        if (s.getSlotMinute() == null || "disconnected".equals(s.getLastStatus())) return null;
        ZonedDateTime todayAt = now.toLocalDate().atStartOfDay(zone()).plusMinutes(s.getSlotMinute());
        boolean triedToday = now.toLocalDate().equals(s.getLastAttemptDate());
        if (!triedToday) {
            return todayAt.isAfter(now) ? todayAt.toInstant() : now.plusMinutes(1).toInstant();   // due now: starts within a minute
        }
        int attempts = s.getAttemptsToday() == null ? 0 : s.getAttemptsToday();
        boolean retryPending = "failed".equals(s.getLastStatus()) && attempts < MAX_ATTEMPTS_PER_DAY;
        if (retryPending && s.getNextRetryAt() != null) return s.getNextRetryAt();
        if ("queued".equals(s.getLastStatus()) || "running".equals(s.getLastStatus())) return now.toInstant();
        return todayAt.plusDays(1).toInstant();
    }

    private String summary(Object counts) {
        if (!(counts instanceof Map<?, ?> c)) return null;
        return c.get("students") + " students, " + c.get("staff") + " staff";
    }

    private boolean isOfflineOnly(String schoolId) {
        School school = schoolRepository.findBySchoolId(schoolId).orElse(null);
        return school != null && Boolean.TRUE.equals(school.getOfflineApp()) && !Boolean.TRUE.equals(school.getDatabaseSupported());
    }
}
