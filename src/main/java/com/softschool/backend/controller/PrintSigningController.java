package com.softschool.backend.controller;

import com.softschool.backend.service.PrintSigner;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.nio.file.Paths;
import java.util.Map;

/**
 * Printing straight to a chosen printer (Settings > Receipt Printing, direct-print.js).
 *   GET  /api/finance/print-certificate  { configured, certificate }
 *   POST /api/finance/print-sign         { data } -> { signature }
 * Under /api/finance on purpose: SchoolAuthFilter and the finance permissions already protect it.
 * Without the two files (PRINTING_SETUP.md) printing still works, but QZ Tray asks "Allow" every time.
 */
@RestController
public class PrintSigningController {

    private static final Logger log = LoggerFactory.getLogger(PrintSigningController.class);
    private final PrintSigner signer;

    public PrintSigningController(@Value("${printing.certificate-file:}") String certificateFile,
                                  @Value("${printing.private-key-file:}") String privateKeyFile) {
        PrintSigner ready = null;
        if (!certificateFile.isBlank() && !privateKeyFile.isBlank()) {
            try {
                ready = new PrintSigner(Paths.get(certificateFile.trim()), Paths.get(privateKeyFile.trim()));
            } catch (Exception e) {       // never stop the server because of printing
                log.error("Printing certificate not used: {}", e.getMessage());
            }
        }
        this.signer = ready;
    }

    @GetMapping("/api/finance/print-certificate")
    public Map<String, Object> certificate() {
        return signer == null ? Map.of("configured", false)
                : Map.of("configured", true, "certificate", signer.certificatePem());
    }

    @PostMapping("/api/finance/print-sign")
    public ResponseEntity<?> sign(@RequestBody Map<String, Object> body) {
        if (signer == null) return ResponseEntity.status(404).body(Map.of("error", "Printing certificate is not set up."));
        String data = body.get("data") == null ? null : String.valueOf(body.get("data"));
        if (!PrintSigner.isSignable(data)) return ResponseEntity.badRequest().body(Map.of("error", "data must be a SHA-256 value."));
        try {
            return ResponseEntity.ok(Map.of("signature", signer.sign(data)));
        } catch (Exception e) {
            log.error("Could not sign a print request", e);
            return ResponseEntity.status(500).body(Map.of("error", "Could not sign the print request."));
        }
    }
}
