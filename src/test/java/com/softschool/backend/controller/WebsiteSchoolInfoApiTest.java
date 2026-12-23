package com.softschool.backend.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.softschool.backend.model.SchoolSettings;
import com.softschool.backend.model.WebsiteApiAccess;
import com.softschool.backend.repository.*;
import com.softschool.backend.service.PlanEnforcementService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Contact details and social media: saved in Settings, read by the school's website with its public key. */
class WebsiteSchoolInfoApiTest {

    private static final String BASE = "/api/public/website/SS_1";
    private final SchoolSettings settings = new SchoolSettings();
    private MockMvc mvc;
    private String key;

    @BeforeEach
    void setUp() {
        settings.setSchoolId("SS_1");
        settings.setSchoolAddress("Main Road, Attock");
        settings.setSchoolPhone("057 2700548");
        settings.setSchoolPhoneAlt("0300-1234567");
        settings.setSchoolEmail("info@school.pk");
        settings.setSchoolRegNo("EMIS-9");
        settings.setSocialFacebook("https://facebook.com/old");

        WebsiteApiAccess a = new WebsiteApiAccess();
        a.setSchoolId("SS_1");
        a.setPasswordHash("hash");
        a.setSecretKey(WebsiteApiController.newSecret());
        a.setWebsiteUrl("https://school.pk");
        key = WebsiteApiController.publicKeyOf(a);

        WebsiteApiAccessRepository access = mock(WebsiteApiAccessRepository.class);
        SchoolRepository schools = mock(SchoolRepository.class);
        SchoolSettingsRepository repo = mock(SchoolSettingsRepository.class);
        when(access.findBySchoolId("SS_1")).thenReturn(Optional.of(a));
        when(schools.existsBySchoolId("SS_1")).thenReturn(true);
        when(repo.findBySchoolId("SS_1")).thenReturn(Optional.of(settings));
        when(repo.save(any())).thenAnswer(i -> i.getArgument(0));
        PlanEnforcementService plans = mock(PlanEnforcementService.class);
        StudentRepository students = mock(StudentRepository.class);
        mvc = MockMvcBuilders.standaloneSetup(
                new WebsiteApiController(access, schools, repo, students, mock(StaffRepository.class), plans, mock(ExamResultRepository.class)),
                new SchoolSettingsController(repo, students, plans, schools)).build();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "/contact-phone|{\"phone\":\"057 2700548\"}",
            "/whatsapp-number|{\"whatsappNumber\":\"0300-1234567\"}",
            "/address|{\"address\":\"Main Road, Attock\"}",
            "/registration-number|{\"registrationNumber\":\"EMIS-9\"}",
            "/principal|{\"principalName\":\"\"}",
            "/website-address|{\"website\":\"\"}",
            "/social-media|{\"facebook\":\"https://facebook.com/old\",\"instagram\":\"\",\"youtube\":\"\",\"tiktok\":\"\"}"})
    void eachDetail(String path, String json) throws Exception {
        mvc.perform(get(BASE + path).header("X-Public-Key", key).accept(MediaType.APPLICATION_JSON)).andExpect(status().isOk()).andExpect(content().json(json, org.springframework.test.json.JsonCompareMode.STRICT));
    }

    @Test
    void allInOne() throws Exception {
        mvc.perform(get(BASE + "/school-info").header("X-Public-Key", key).accept(MediaType.APPLICATION_JSON)).andExpect(status().isOk())
                .andExpect(jsonPath("$.whatsappNumber").value("0300-1234567"))
                .andExpect(jsonPath("$.email").value("info@school.pk"))
                .andExpect(jsonPath("$.socialMedia.facebook").value("https://facebook.com/old"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/school-info", "/social-media", "/contact-phone", "/whatsapp-number", "/address",
            "/website-address", "/principal", "/registration-number"})
    void needsThePublicKey(String path) throws Exception {
        mvc.perform(get(BASE + path)).andExpect(status().isUnauthorized());
    }

    @Test
    void savingSocialLinks() throws Exception {
        save(Map.of("schoolPhone", "1234567")).andExpect(status().isOk());          // older app: not sent -> kept
        assertEquals("https://facebook.com/old", settings.getSocialFacebook());
        save(Map.of("socialFacebook", "", "socialTiktok", "tiktok.com/@school")).andExpect(status().isOk());
        assertEquals("", settings.getSocialFacebook());
        assertEquals("https://tiktok.com/@school", settings.getSocialTiktok());
        save(Map.of("socialTiktok", "javascript:alert(1)")).andExpect(status().isBadRequest());
        assertEquals("https://tiktok.com/@school", settings.getSocialTiktok());
    }

    private org.springframework.test.web.servlet.ResultActions save(Map<String, String> body) throws Exception {
        return mvc.perform(put("/api/settings/SS_1").contentType(MediaType.APPLICATION_JSON)
                .content(new ObjectMapper().writeValueAsString(body)));
    }
}
