package com.softschool.backend.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.StringJoiner;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Small Google client for the DAILY backup (no extra library needed):
 * OAuth token exchange / refresh / revoke, the account's e-mail, and Google Drive
 * folder, upload and clean-up calls. Only the drive.file permission is used, so it can
 * only see and change the files SoftSchool itself created.
 *
 * Needs GOOGLE_OAUTH_CLIENT_ID and GOOGLE_OAUTH_CLIENT_SECRET (the "Web client" in
 * Google Cloud > Google Auth Platform > Clients).
 */
@Component
public class GoogleDriveClient {

    public static final String DRIVE_SCOPE = "https://www.googleapis.com/auth/drive.file";
    private static final String TOKEN_URL = "https://oauth2.googleapis.com/token";
    private static final String DRIVE = "https://www.googleapis.com/drive/v3/files";
    private static final String UPLOAD = "https://www.googleapis.com/upload/drive/v3/files";

    @Value("${google.oauth.client-id:}")
    private String clientId;

    @Value("${google.oauth.client-secret:}")
    private String clientSecret;

    @Autowired private ObjectMapper objectMapper;

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(20))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    /** A refusal from Google. needsReconnect = the school must sign in to Google again. */
    public static class GoogleException extends RuntimeException {
        public final int status;
        public final String reason;
        public final boolean needsReconnect;

        GoogleException(int status, String reason, String message, boolean needsReconnect) {
            super(message);
            this.status = status;
            this.reason = reason;
            this.needsReconnect = needsReconnect;
        }
    }

    public static class Tokens {
        public String accessToken;
        public String refreshToken;
        public String scope;
    }

    public boolean isConfigured() {
        return clientId != null && !clientId.isBlank() && clientSecret != null && !clientSecret.isBlank();
    }

    // ───────────── OAuth ─────────────

    /** Swaps the one-time code from the browser / app for tokens. */
    public Tokens exchangeCode(String code, String redirectUri) throws IOException, InterruptedException {
        Map<String, String> form = new LinkedHashMap<>();
        form.put("code", code);
        form.put("client_id", clientId);
        form.put("client_secret", clientSecret);
        form.put("redirect_uri", redirectUri == null ? "" : redirectUri);
        form.put("grant_type", "authorization_code");
        JsonNode json = postForm(TOKEN_URL, form);
        Tokens t = new Tokens();
        t.accessToken = text(json, "access_token");
        t.refreshToken = text(json, "refresh_token");
        t.scope = text(json, "scope");
        return t;
    }

    /** A fresh 1-hour access token from the stored refresh token. */
    public String refreshAccessToken(String refreshToken) throws IOException, InterruptedException {
        Map<String, String> form = new LinkedHashMap<>();
        form.put("client_id", clientId);
        form.put("client_secret", clientSecret);
        form.put("refresh_token", refreshToken);
        form.put("grant_type", "refresh_token");
        return text(postForm(TOKEN_URL, form), "access_token");
    }

    /** Ends SoftSchool's access to the account at Google. Errors are ignored. */
    public void revoke(String token) {
        if (token == null || token.isBlank()) return;
        try {
            Map<String, String> form = new LinkedHashMap<>();
            form.put("token", token);
            postForm("https://oauth2.googleapis.com/revoke", form);
        } catch (Exception ignored) {
            // already revoked or offline: nothing else to do
        }
    }

    public String fetchEmail(String accessToken) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(URI.create("https://www.googleapis.com/oauth2/v3/userinfo"))
                .timeout(Duration.ofSeconds(30))
                .header("Authorization", "Bearer " + accessToken)
                .GET().build();
        return text(send(req), "email");
    }

    // ───────────── Drive ─────────────

    /** The "SoftSchool Backups" folder: the cached one if it still exists, else found or created. */
    public String ensureFolder(String accessToken, String cachedId, String folderName) throws IOException, InterruptedException {
        if (cachedId != null && !cachedId.isBlank()) {
            try {
                JsonNode f = send(get(DRIVE + "/" + enc(cachedId) + "?fields=id,trashed", accessToken));
                if (!f.path("trashed").asBoolean(false)) return cachedId;
            } catch (GoogleException e) {
                if (e.needsReconnect) throw e;   // otherwise: folder gone, find or create below
            }
        }
        String q = "name='" + folderName.replace("'", "\\'") + "' and mimeType='application/vnd.google-apps.folder' and trashed=false";
        JsonNode list = send(get(DRIVE + "?spaces=drive&fields=files(id)&q=" + enc(q), accessToken));
        if (list.path("files").size() > 0) return list.path("files").get(0).path("id").asText();

        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("name", folderName);
        meta.put("mimeType", "application/vnd.google-apps.folder");
        HttpRequest create = HttpRequest.newBuilder(URI.create(DRIVE + "?fields=id"))
                .timeout(Duration.ofSeconds(30))
                .header("Authorization", "Bearer " + accessToken)
                .header("Content-Type", "application/json; charset=UTF-8")
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(meta)))
                .build();
        return send(create).path("id").asText();
    }

    /** Resumable upload straight from a file on disk (works for any size; nothing big kept in memory). */
    public String upload(String accessToken, String folderId, String name, Path file) throws IOException, InterruptedException {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("name", name);
        meta.put("mimeType", "application/json");
        meta.put("parents", new String[] {folderId});
        HttpRequest start = HttpRequest.newBuilder(URI.create(UPLOAD + "?uploadType=resumable&fields=id"))
                .timeout(Duration.ofSeconds(60))
                .header("Authorization", "Bearer " + accessToken)
                .header("Content-Type", "application/json; charset=UTF-8")
                .header("X-Upload-Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(meta)))
                .build();
        HttpResponse<String> started = http.send(start, HttpResponse.BodyHandlers.ofString());
        check(started);
        String location = started.headers().firstValue("Location").orElse(null);
        if (location == null) throw new GoogleException(started.statusCode(), "noUploadUrl", "Google Drive did not start the upload.", false);

        HttpRequest put = HttpRequest.newBuilder(URI.create(location))
                .timeout(Duration.ofMinutes(30))
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofFile(file))
                .build();
        return send(put).path("id").asText();
    }

    /** Keeps the newest `keep` files whose name contains `marker` in the folder; moves older ones to Drive's trash. */
    public int trimOldBackups(String accessToken, String folderId, String marker, int keep) throws IOException, InterruptedException {
        if (keep <= 0) return 0;
        String q = "'" + folderId + "' in parents and trashed=false and name contains '" + marker.replace("'", "\\'") + "'";
        JsonNode list = send(get(DRIVE + "?spaces=drive&orderBy=createdTime%20desc&pageSize=200&fields=files(id,name)&q=" + enc(q), accessToken));
        int removed = 0;
        JsonNode files = list.path("files");
        for (int i = keep; i < files.size(); i++) {
            String id = files.get(i).path("id").asText();
            Map<String, Object> patch = new LinkedHashMap<>();
            patch.put("trashed", true);   // to the trash, not deleted: the school can still get it back for 30 days
            HttpRequest req = HttpRequest.newBuilder(URI.create(DRIVE + "/" + enc(id) + "?fields=id"))
                    .timeout(Duration.ofSeconds(30))
                    .header("Authorization", "Bearer " + accessToken)
                    .header("Content-Type", "application/json; charset=UTF-8")
                    .method("PATCH", HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(patch)))
                    .build();
            send(req);
            removed++;
        }
        return removed;
    }

    // ───────────── helpers ─────────────

    private HttpRequest get(String url, String accessToken) {
        return HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(30))
                .header("Authorization", "Bearer " + accessToken)
                .GET().build();
    }

    private JsonNode postForm(String url, Map<String, String> form) throws IOException, InterruptedException {
        StringJoiner body = new StringJoiner("&");
        form.forEach((k, v) -> body.add(enc(k) + "=" + enc(v)));
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                .build();
        return send(req);
    }

    private JsonNode send(HttpRequest req) throws IOException, InterruptedException {
        HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
        check(res);
        String b = res.body();
        return (b == null || b.isBlank()) ? objectMapper.createObjectNode() : objectMapper.readTree(b);
    }

    /** Turns a Google error into a GoogleException with a plain reason. */
    private void check(HttpResponse<String> res) {
        int code = res.statusCode();
        if (code >= 200 && code < 300) return;
        String reason = "";
        String message = "";
        try {
            JsonNode j = objectMapper.readTree(res.body());
            JsonNode err = j.path("error");
            if (err.isTextual()) {                       // OAuth endpoint: {"error":"invalid_grant","error_description":"…"}
                reason = err.asText();
                message = j.path("error_description").asText("");
            } else {                                     // Drive: {"error":{"message":"…","errors":[{"reason":"…"}]}}
                message = err.path("message").asText("");
                reason = err.path("errors").path(0).path("reason").asText(err.path("status").asText(""));
            }
        } catch (Exception ignored) {
            // not JSON
        }
        boolean reconnect = code == 401 || "invalid_grant".equals(reason) || "unauthorized_client".equals(reason)
                || "insufficientPermissions".equals(reason) || "ACCESS_TOKEN_SCOPE_INSUFFICIENT".equals(reason);
        String text;
        if ("invalid_grant".equals(reason)) text = "Google access was removed or has expired. Please turn on the daily backup again.";
        else if ("accessNotConfigured".equals(reason) || "SERVICE_DISABLED".equals(reason)) text = "The Google Drive API is turned off in the Google Cloud project.";
        else if ("storageQuotaExceeded".equals(reason)) text = "The Google Drive is full.";
        else if (reconnect) text = "Google Drive permission is missing. Please turn on the daily backup again.";
        else text = "Google refused the request (" + code + (message.isEmpty() ? "" : ": " + message) + ").";
        throw new GoogleException(code, reason, text, reconnect);
    }

    private static String text(JsonNode json, String field) {
        JsonNode n = json.path(field);
        return n.isMissingNode() || n.isNull() ? null : n.asText();
    }

    private static String enc(String s) {
        return URLEncoder.encode(s == null ? "" : s, StandardCharsets.UTF_8);
    }
}
