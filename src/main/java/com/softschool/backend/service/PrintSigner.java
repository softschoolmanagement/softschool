package com.softschool.backend.service;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;
import java.util.regex.Pattern;

/**
 * Signs print requests for QZ Tray, the program that prints on a school's computer without the
 * browser's print window (PRINTING_SETUP.md). QZ Tray only stays quiet when the request is signed by a
 * certificate that was added to it. The private key never leaves the server.
 *
 * What is signed is always the SHA-256 of a request (64 hex characters); anything else is refused, so
 * this key cannot be used to sign other text. No Spring here, so it can be tested on its own.
 */
public final class PrintSigner {

    private static final Pattern SHA256_HEX = Pattern.compile("^[0-9a-f]{64}$");

    private final String certificatePem;
    private final PrivateKey privateKey;

    public PrintSigner(Path certificateFile, Path privateKeyFile) throws Exception {
        String certificate = Files.readString(certificateFile, StandardCharsets.UTF_8).trim();
        X509Certificate parsed = (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(certificate.getBytes(StandardCharsets.UTF_8)));
        String pem = Files.readString(privateKeyFile, StandardCharsets.UTF_8);
        if (!pem.contains("-----BEGIN PRIVATE KEY-----")) {
            throw new IllegalArgumentException("the private key must be an unencrypted PKCS#8 file (BEGIN PRIVATE KEY)");
        }
        String body = pem.replaceAll("-----[A-Z ]+-----", "").replaceAll("\\s", "");
        this.privateKey = KeyFactory.getInstance("RSA")
                .generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(body)));
        this.certificatePem = certificate;

        // A key that belongs to another certificate would only fail later, on every school's computer.
        String probe = "0".repeat(64);
        Signature check = Signature.getInstance("SHA512withRSA");
        check.initVerify(parsed.getPublicKey());
        check.update(probe.getBytes(StandardCharsets.UTF_8));
        if (!check.verify(Base64.getDecoder().decode(sign(probe)))) {
            throw new IllegalArgumentException("the private key does not belong to the certificate");
        }
    }

    public String certificatePem() {
        return certificatePem;
    }

    public static boolean isSignable(String data) {
        return data != null && SHA256_HEX.matcher(data).matches();
    }

    public String sign(String sha256Hex) throws Exception {
        if (!isSignable(sha256Hex)) throw new IllegalArgumentException("not a SHA-256 value");
        Signature signature = Signature.getInstance("SHA512withRSA");
        signature.initSign(privateKey);
        signature.update(sha256Hex.getBytes(StandardCharsets.UTF_8));
        return Base64.getEncoder().encodeToString(signature.sign());
    }
}
