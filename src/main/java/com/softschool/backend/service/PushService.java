package com.softschool.backend.service;

import com.google.auth.oauth2.GoogleCredentials;
import com.google.firebase.FirebaseApp;
import com.google.firebase.FirebaseOptions;
import com.google.firebase.messaging.AndroidConfig;
import com.google.firebase.messaging.AndroidNotification;
import com.google.firebase.messaging.BatchResponse;
import com.google.firebase.messaging.FirebaseMessaging;
import com.google.firebase.messaging.FirebaseMessagingException;
import com.google.firebase.messaging.MessagingErrorCode;
import com.google.firebase.messaging.Notification;
import com.google.firebase.messaging.SendResponse;
import com.softschool.backend.model.Announcement;
import com.softschool.backend.model.DeviceToken;
import com.softschool.backend.model.Message;
import com.softschool.backend.repository.DeviceTokenRepository;
import com.softschool.backend.repository.PushRecipientRepository;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.io.ByteArrayInputStream;
import java.io.FileInputStream;
import java.io.InputStream;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Sends Firebase Cloud Messaging (FCM) push notifications to the Android app when an announcement or a
 * chat message arrives.
 *
 * Rules that keep it safe for the rest of the system:
 *  - FAILS CLOSED / QUIET: with no Firebase credentials configured, every method returns immediately and the
 *    app behaves exactly as before. A push problem can never make saving a message or announcement fail.
 *  - SENDS ONLY AFTER COMMIT: the message controllers are @Transactional, so the notification is queued
 *    for "after commit" - nobody is notified about a message that was rolled back.
 *  - NEVER ON THE REQUEST THREAD: recipient lookup and the FCM call run on a small background pool.
 *  - TENANT SAFE: every lookup is scoped by schoolId; a school can only reach its own devices.
 *  - NOTIFICATION messages (not data-only): Android shows them itself even when the app is closed.
 */
@Service
public class PushService {

    private static final Logger log = LoggerFactory.getLogger(PushService.class);

    public static final String ROLE_ADMIN = DeviceToken.ROLE_ADMIN;
    public static final String ROLE_TEACHER = DeviceToken.ROLE_TEACHER;
    public static final String ROLE_PARENT = DeviceToken.ROLE_PARENT;

    private static final int FCM_BATCH = 500;     // FCM sendEach limit
    private static final int DB_IN_CHUNK = 500;   // keep SQL "in (...)" lists reasonable
    private static final int MAX_BODY = 140;

    @Value("${push.enabled:true}")
    private boolean enabled;
    @Value("${firebase.credentials-file:}")
    private String credentialsFile;
    @Value("${firebase.credentials-base64:}")
    private String credentialsBase64;
    /** false = lock-screen shows "New message" instead of the message text. */
    @Value("${push.include-body:true}")
    private boolean includeBody;
    /** Must match the channel id created in the app (push.js). */
    @Value("${push.android-channel-id:school_alerts}")
    private String channelId;

    @Autowired private DeviceTokenRepository tokens;
    @Autowired private PushRecipientRepository recipients;

    private volatile boolean ready = false;
    private ExecutorService pool;

    @PostConstruct
    void init() {
        if (!enabled) {
            log.info("Push notifications are OFF (push.enabled=false).");
            return;
        }
        GoogleCredentials creds = loadCredentials();
        if (creds == null) {
            log.warn("Push notifications are OFF: set FIREBASE_CREDENTIALS_FILE or FIREBASE_CREDENTIALS_BASE64 to enable them.");
            return;
        }
        try {
            if (FirebaseApp.getApps().isEmpty()) {
                FirebaseApp.initializeApp(FirebaseOptions.builder().setCredentials(creds).build());
            }
            pool = new ThreadPoolExecutor(1, 2, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(500),
                    r -> {
                        Thread t = new Thread(r, "push-sender");
                        t.setDaemon(true);
                        return t;
                    },
                    (r, ex) -> log.warn("Push queue is full - one notification was dropped."));
            ready = true;
            log.info("Push notifications are ON (Firebase Cloud Messaging).");
        } catch (Exception e) {
            log.error("Firebase could not start - push stays OFF ({}).", e.getClass().getSimpleName());
        }
    }

    @PreDestroy
    void shutdown() {
        if (pool != null) pool.shutdown();
    }

    public boolean isReady() {
        return ready;
    }

    private GoogleCredentials loadCredentials() {
        try {
            if (credentialsBase64 != null && !credentialsBase64.isBlank()) {
                byte[] json = Base64.getMimeDecoder().decode(credentialsBase64.trim());
                return GoogleCredentials.fromStream(new ByteArrayInputStream(json));
            }
            if (credentialsFile != null && !credentialsFile.isBlank()) {
                try (InputStream in = new FileInputStream(credentialsFile.trim())) {
                    return GoogleCredentials.fromStream(in);
                }
            }
        } catch (Exception e) {
            // Never print the exception message: it could echo part of the key file.
            log.error("Could not read the Firebase credentials ({}).", e.getClass().getSimpleName());
        }
        return null;
    }

    // ═════════════════════════ ENTRY POINTS (called from the controllers) ═════════════════════════

    /** A new announcement was saved (admin post, or teacher send). */
    public void onAnnouncement(Announcement a) {
        if (!ready || a == null) return;
        final String school = nz(a.getSchoolId());
        final String audience = nz(a.getAudience());
        final String senderId = nz(a.getSenderId());
        final String target = nz(a.getTargetStaffId());
        final String cls = nz(a.getClassName());
        final boolean urgent = "urgent".equalsIgnoreCase(a.getPriority());

        final String title = (urgent ? "URGENT: " : "") + clip(a.getTitle(), 80);
        final String body = includeBody ? clip(a.getBody(), MAX_BODY) : "Tap to read the announcement.";
        final Map<String, String> data = new HashMap<>();
        data.put("type", "announcement");
        data.put("id", String.valueOf(a.getId()));
        data.put("audience", audience);
        data.put("priority", urgent ? "urgent" : "normal");
        data.put("schoolId", school);
        if (!cls.isEmpty()) data.put("className", cls);

        afterCommit(() -> {
            Set<String> to = new LinkedHashSet<>();
            if (Announcement.AUD_TEACHERS.equals(audience)) {
                to.addAll(tokens.tokensForRoleExcept(school, ROLE_TEACHER, senderId.isEmpty() ? "-" : senderId));
            } else if (Announcement.AUD_TEACHER.equals(audience)) {
                to.addAll(tokensForUsers(school, ROLE_TEACHER, List.of(target)));
            } else if (Announcement.AUD_ADMIN.equals(audience)) {
                to.addAll(tokens.tokensForRole(school, ROLE_ADMIN));
            } else if (Announcement.AUD_CLASS.equals(audience)) {
                to.addAll(parentTokensForClass(school, cls));
            }
            send(to, title, body, data);
        });
    }

    /** One new chat message was saved (admin / teacher / parent). */
    public void onMessage(Message m) {
        if (!ready || m == null) return;
        final String school = nz(m.getSchoolId());
        final String channel = nz(m.getChannel());
        final String from = nz(m.getSenderType());
        final String staffId = nz(m.getStaffId());
        final String regNo = nz(m.getStudentRegNo());
        final String cls = nz(m.getClassName());

        final String title = messageTitle(m);
        final String body = messageBody(m.getBody());
        final Map<String, String> data = messageData(m, false);

        afterCommit(() -> send(messageTargets(school, from, channel, staffId, regNo, cls), title, body, data));
    }

    /**
     * An admin broadcast ("message all teachers" / "message these parents"). One chat row is stored per
     * recipient, but they all carry the same text - so send ONE notification per device, not one per row.
     */
    public void onBroadcast(List<Message> msgs) {
        if (!ready || msgs == null || msgs.isEmpty()) return;
        final Message first = msgs.get(0);
        final String school = nz(first.getSchoolId());
        final String channel = nz(first.getChannel());
        final String title = messageTitle(first);
        final String body = messageBody(first.getBody());
        final Map<String, String> data = messageData(first, true);

        final Set<String> staffIds = new LinkedHashSet<>();
        final Set<String> regNos = new LinkedHashSet<>();
        for (Message m : msgs) {
            if (!nz(m.getStaffId()).isEmpty()) staffIds.add(nz(m.getStaffId()));
            if (!nz(m.getStudentRegNo()).isEmpty()) regNos.add(nz(m.getStudentRegNo()));
        }

        afterCommit(() -> {
            Set<String> to = new LinkedHashSet<>();
            if (Message.CH_PARENT_ADMIN.equals(channel)) {
                to.addAll(parentTokensForStudents(school, regNos));
            } else if (Message.CH_ADMIN.equals(channel)) {
                to.addAll(tokensForUsers(school, ROLE_TEACHER, staffIds));
            }
            send(to, title, body, data);
        });
    }

    // ═════════════════════════ WHO GETS A CHAT MESSAGE ═════════════════════════

    private Set<String> messageTargets(String school, String from, String channel,
                                       String staffId, String regNo, String cls) {
        Set<String> out = new LinkedHashSet<>();
        if (Message.FROM_PARENT.equals(from)) {
            if (Message.CH_PARENT_TEACHER.equals(channel) && !staffId.isEmpty()) {
                out.addAll(tokensForUsers(school, ROLE_TEACHER, List.of(staffId)));
            } else if (Message.CH_PARENT_ADMIN.equals(channel)) {
                out.addAll(tokens.tokensForRole(school, ROLE_ADMIN));
            }
        } else if (Message.FROM_TEACHER.equals(from)) {
            if (Message.CH_ADMIN.equals(channel)) {
                out.addAll(tokens.tokensForRole(school, ROLE_ADMIN));
            } else if (Message.CH_CLASS.equals(channel)) {
                out.addAll(parentTokensForClass(school, cls));
            } else if (Message.CH_PARENT_TEACHER.equals(channel) && !regNo.isEmpty()) {
                out.addAll(parentTokensForStudents(school, List.of(regNo)));
            }
        } else if (Message.FROM_ADMIN.equals(from)) {
            if (Message.CH_ADMIN.equals(channel) && !staffId.isEmpty()) {
                out.addAll(tokensForUsers(school, ROLE_TEACHER, List.of(staffId)));
            } else if (Message.CH_PARENT_ADMIN.equals(channel) && !regNo.isEmpty()) {
                out.addAll(parentTokensForStudents(school, List.of(regNo)));
            }
        }
        return out;
    }

    private String messageTitle(Message m) {
        String name = clip(m.getSenderName(), 60);
        if (Message.FROM_PARENT.equals(nz(m.getSenderType()))) {
            String who = name.isEmpty() ? "Parent" : name;
            String student = clip(m.getStudentName(), 50);
            return student.isEmpty() ? who : who + " (" + student + ")";
        }
        if (Message.FROM_ADMIN.equals(nz(m.getSenderType()))) return name.isEmpty() ? "Admin" : name;
        return name.isEmpty() ? "New message" : name;
    }

    private String messageBody(String text) {
        return includeBody ? clip(text, MAX_BODY) : "You have a new message.";
    }

    private Map<String, String> messageData(Message m, boolean broadcast) {
        Map<String, String> d = new HashMap<>();
        d.put("type", "message");
        d.put("channel", nz(m.getChannel()));
        d.put("schoolId", nz(m.getSchoolId()));
        if (!broadcast && m.getId() != null) d.put("id", String.valueOf(m.getId()));
        if (broadcast) d.put("broadcast", "1");
        if (!nz(m.getStaffId()).isEmpty()) d.put("staffId", nz(m.getStaffId()));
        if (!broadcast && !nz(m.getStudentRegNo()).isEmpty()) d.put("regNo", nz(m.getStudentRegNo()));
        if (!nz(m.getClassName()).isEmpty()) d.put("className", nz(m.getClassName()));
        return d;
    }

    // ═════════════════════════ PARENT LOOKUP ═════════════════════════

    /**
     * Parents of a class. Same matching rule as the parent portal (ParentUtil.classMatches): "Class 5 - A"
     * matches only that section, plain "Class 5" matches every section of Class 5.
     */
    private Set<String> parentTokensForClass(String school, String className) {
        if (className == null || className.isBlank()) return new LinkedHashSet<>();
        String wanted = className.trim();
        Set<String> phones = new LinkedHashSet<>();
        Set<String> regNos = new LinkedHashSet<>();
        for (Object[] r : recipients.activeContacts(school)) {
            String cls = str(r[2]);
            String sec = str(r[3]);
            String label = sec.isEmpty() ? cls : cls + " - " + sec;
            if (wanted.equalsIgnoreCase(label) || (!cls.isEmpty() && wanted.equalsIgnoreCase(cls))) {
                addPhone(phones, r[0]);
                addPhone(phones, r[1]);
                if (!str(r[4]).isEmpty()) regNos.add(str(r[4]));
            }
        }
        return parentTokens(school, phones, regNos);
    }

    private Set<String> parentTokensForStudents(String school, Collection<String> regNos) {
        Set<String> phones = new LinkedHashSet<>();
        Set<String> found = new LinkedHashSet<>();
        List<String> wanted = new ArrayList<>(regNos);
        for (int i = 0; i < wanted.size(); i += DB_IN_CHUNK) {
            List<String> chunk = wanted.subList(i, Math.min(wanted.size(), i + DB_IN_CHUNK));
            for (Object[] r : recipients.activeContactsByRegNo(school, chunk)) {
                addPhone(phones, r[0]);
                addPhone(phones, r[1]);
                if (!str(r[4]).isEmpty()) found.add(str(r[4]));
            }
        }
        return parentTokens(school, phones, found);
    }

    /** phones from the student records + parents who linked these children at sign-up -> their devices. */
    private Set<String> parentTokens(String school, Set<String> phones, Collection<String> regNos) {
        List<String> reg = new ArrayList<>(regNos);
        for (int i = 0; i < reg.size(); i += DB_IN_CHUNK) {
            List<String> chunk = reg.subList(i, Math.min(reg.size(), i + DB_IN_CHUNK));
            for (String p : recipients.linkedPhones(school, chunk)) addPhone(phones, p);
        }
        return new LinkedHashSet<>(tokensForUsers(school, ROLE_PARENT, phones));
    }

    private void addPhone(Set<String> into, Object raw) {
        String t = ParentUtil.tail10(raw == null ? null : raw.toString());
        if (t != null) into.add(t);
    }

    private List<String> tokensForUsers(String school, String role, Collection<String> keys) {
        List<String> out = new ArrayList<>();
        if (keys == null || keys.isEmpty()) return out;
        List<String> all = new ArrayList<>(keys);
        for (int i = 0; i < all.size(); i += DB_IN_CHUNK) {
            out.addAll(tokens.tokensForUsers(school, role, all.subList(i, Math.min(all.size(), i + DB_IN_CHUNK))));
        }
        return out;
    }

    // ═════════════════════════ SENDING ═════════════════════════

    private void send(Collection<String> to, String title, String body, Map<String, String> data) {
        if (to == null || to.isEmpty()) return;
        List<String> all = new ArrayList<>(new LinkedHashSet<>(to));
        List<String> dead = new ArrayList<>();
        for (int i = 0; i < all.size(); i += FCM_BATCH) {
            List<String> chunk = all.subList(i, Math.min(all.size(), i + FCM_BATCH));
            List<com.google.firebase.messaging.Message> batch = new ArrayList<>(chunk.size());
            for (String t : chunk) {
                batch.add(com.google.firebase.messaging.Message.builder()
                        .setToken(t)
                        .setNotification(Notification.builder().setTitle(title).setBody(body).build())
                        .setAndroidConfig(AndroidConfig.builder()
                                .setPriority(AndroidConfig.Priority.HIGH)
                                .setTtl(24L * 60 * 60 * 1000)
                                .setNotification(AndroidNotification.builder().setChannelId(channelId).build())
                                .build())
                        .putAllData(data)
                        .build());
            }
            try {
                BatchResponse br = FirebaseMessaging.getInstance().sendEach(batch);
                List<SendResponse> rs = br.getResponses();
                for (int k = 0; k < rs.size(); k++) {
                    SendResponse sr = rs.get(k);
                    if (sr.isSuccessful()) continue;
                    FirebaseMessagingException ex = sr.getException();
                    // Only UNREGISTERED means "this phone no longer has the app". Other errors
                    // (quota, payload, temporary outage) must not delete a valid device.
                    if (ex != null && ex.getMessagingErrorCode() == MessagingErrorCode.UNREGISTERED) {
                        dead.add(chunk.get(k));
                    }
                }
            } catch (Exception e) {
                log.warn("FCM send failed ({}).", e.getClass().getSimpleName());
            }
        }
        if (!dead.isEmpty()) {
            try {
                tokens.deleteByTokens(dead);
            } catch (Exception e) {
                log.warn("Could not remove dead push tokens ({}).", e.getClass().getSimpleName());
            }
        }
    }

    /** Runs {@code r} on the background pool - after the surrounding transaction commits, if there is one. */
    private void afterCommit(Runnable r) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    submit(r);
                }
            });
        } else {
            submit(r);
        }
    }

    private void submit(Runnable r) {
        try {
            pool.execute(() -> {
                try {
                    r.run();
                } catch (Exception e) {
                    log.warn("Push job failed ({}).", e.getClass().getSimpleName());
                }
            });
        } catch (RuntimeException e) {
            log.warn("Push job could not be queued ({}).", e.getClass().getSimpleName());
        }
    }

    /** Phones that have not opened the app for 90 days are forgotten (03:30 every night). */
    @Scheduled(cron = "0 30 3 * * *")
    public void purgeStaleTokens() {
        try {
            int n = tokens.deleteStale(Instant.now().minus(90, ChronoUnit.DAYS));
            if (n > 0) log.info("Removed {} stale push token(s).", n);
        } catch (Exception e) {
            log.warn("Stale push token cleanup failed ({}).", e.getClass().getSimpleName());
        }
    }

    // ═════════════════════════ small helpers ═════════════════════════

    private static String nz(String s) {
        return s == null ? "" : s.trim();
    }

    private static String str(Object o) {
        return o == null ? "" : o.toString().trim();
    }

    static String clip(String s, int max) {
        if (s == null) return "";
        String t = s.replaceAll("\\s+", " ").trim();
        if (t.length() <= max) return t;
        return t.substring(0, Math.max(0, max - 3)).trim() + "...";
    }
}
