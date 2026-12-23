package com.softschool.backend.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

class SocialLinksTest {

    @Test
    void emptyIsAllowedAndHttpsIsAdded() {
        assertEquals("", SocialLinks.clean(null, SocialLinks.TIKTOK));
        assertEquals("", SocialLinks.clean("  ", SocialLinks.TIKTOK));
        assertEquals("https://www.tiktok.com/@school", SocialLinks.clean(" www.tiktok.com/@school ", SocialLinks.TIKTOK));
        assertEquals("https://m.facebook.com/profile.php?id=1", SocialLinks.clean("https://m.facebook.com/profile.php?id=1", SocialLinks.FACEBOOK));
        assertEquals("https://youtu.be/abc", SocialLinks.clean("youtu.be/abc", SocialLinks.YOUTUBE));
    }

    @ParameterizedTest
    @ValueSource(strings = {"javascript:alert(1)", "javascript://facebook.com/%0aalert(1)", "https://evil.com/facebook.com",
            "https://facebook.com@evil.com/x", "https://notfacebook.com/x", "https://facebook.com.evil.com/x",
            "facebook.com", "@myschool", "https://facebook.com/a b", "https://facebook.com/\"><script>"})
    void wrongLinksAreRefused(String link) {
        assertThrows(IllegalArgumentException.class, () -> SocialLinks.clean(link, SocialLinks.FACEBOOK));
    }
}
