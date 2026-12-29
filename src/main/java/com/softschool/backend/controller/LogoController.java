package com.softschool.backend.controller;

import com.softschool.backend.service.FileStorageService;
import com.softschool.backend.service.SchoolLogos;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** School logo images. Public (an img tag sends no token); file names are unguessable. */
@RestController
public class LogoController {

    @GetMapping(SchoolLogos.URL_PREFIX + "{name:.+}")
    public void logo(@PathVariable String name, HttpServletResponse res) throws IOException {
        Path file = SchoolLogos.find(name);
        if (file == null) {
            res.setStatus(HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        byte[] bytes = Files.readAllBytes(file);
        res.setContentType(FileStorageService.detectMediaType(bytes));
        res.setContentLength(bytes.length);
        // A changed logo gets a new file name, so the browser may keep this one for a year.
        res.setHeader("Cache-Control", "public, max-age=31536000, immutable");
        res.getOutputStream().write(bytes);
    }
}
