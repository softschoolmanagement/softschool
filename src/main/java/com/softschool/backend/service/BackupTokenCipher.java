package com.softschool.backend.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Encrypts the Google refresh tokens of the daily backup before they are saved (AES-256-GCM).
 *
 * Key: BACKUP_TOKEN_SECRET. If that is not set, SCHOOL_SESSION_SECRET is used instead.
 * Changing the secret makes the saved tokens unreadable: schools then simply turn the daily
 * backup on again.
 */
@Component
public class BackupTokenCipher {

    private static final String PREFIX = "v1:";
    private static final SecureRandom RANDOM = new SecureRandom();

    @Value("${backup.token-secret:}")
    private String tokenSecret;

    @Value("${school.session-secret:}")
    private String sessionSecret;

    public boolean isConfigured() {
        return !secret().isEmpty();
    }

    public String encrypt(String plain) {
        try {
            byte[] iv = new byte[12];
            RANDOM.nextBytes(iv);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, key(), new GCMParameterSpec(128, iv));
            byte[] ct = c.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            byte[] out = new byte[iv.length + ct.length];
            System.arraycopy(iv, 0, out, 0, iv.length);
            System.arraycopy(ct, 0, out, iv.length, ct.length);
            return PREFIX + Base64.getEncoder().encodeToString(out);
        } catch (Exception e) {
            throw new IllegalStateException("Could not encrypt the Google token", e);
        }
    }

    /** The plain token, or null if it cannot be read (missing, or the secret was changed). */
    public String decrypt(String stored) {
        if (stored == null || !stored.startsWith(PREFIX)) return null;
        try {
            byte[] all = Base64.getDecoder().decode(stored.substring(PREFIX.length()));
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, all, 0, 12));
            return new String(c.doFinal(all, 12, all.length - 12), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
    }

    private SecretKeySpec key() throws Exception {
        String s = secret();
        if (s.isEmpty()) throw new IllegalStateException("BACKUP_TOKEN_SECRET (or SCHOOL_SESSION_SECRET) is not set");
        byte[] k = MessageDigest.getInstance("SHA-256")
                .digest(("softschool-daily-backup:" + s).getBytes(StandardCharsets.UTF_8));
        return new SecretKeySpec(k, "AES");
    }

    private String secret() {
        if (tokenSecret != null && !tokenSecret.isBlank()) return tokenSecret.trim();
        return sessionSecret == null ? "" : sessionSecret.trim();
    }
}
