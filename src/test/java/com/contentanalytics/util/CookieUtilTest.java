package com.contentanalytics.util;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class CookieUtilTest {

    private CookieUtil cookieUtil;

    @BeforeEach
    void setUp() {
        cookieUtil = new CookieUtil();
        ReflectionTestUtils.setField(cookieUtil, "contextPath", "");
    }

    @Test
    void localHttpKeepsLaxAndStrictCookiesWithoutSecure() {
        ReflectionTestUtils.setField(cookieUtil, "allowedOrigins", "http://localhost:5173");
        MockHttpServletResponse response = new MockHttpServletResponse();

        cookieUtil.setAccessTokenCookie(response, "a", 60);
        cookieUtil.setRefreshTokenCookie(response, "r", 60);
        cookieUtil.setCsrfTokenCookie(response, "c");

        List<String> cookies = response.getHeaders("Set-Cookie");
        assertThat(cookies).anyMatch(c -> c.startsWith("accessToken=") && c.contains("SameSite=Lax"));
        assertThat(cookies).anyMatch(c -> c.startsWith("refreshToken=") && c.contains("SameSite=Strict"));
        assertThat(cookies).anyMatch(c -> c.startsWith("XSRF-TOKEN=") && c.contains("SameSite=Strict"));
        assertThat(cookies).noneMatch(c -> c.contains("Secure"));
    }

    @Test
    void httpsOriginsSwitchEveryCookieToNoneAndSecure() {
        ReflectionTestUtils.setField(cookieUtil, "allowedOrigins", "https://content-analytics.vercel.app");
        MockHttpServletResponse response = new MockHttpServletResponse();

        cookieUtil.setAccessTokenCookie(response, "a", 60);
        cookieUtil.setRefreshTokenCookie(response, "r", 60);
        cookieUtil.setCsrfTokenCookie(response, "c");

        List<String> cookies = response.getHeaders("Set-Cookie");
        assertThat(cookies).hasSize(3);
        for (String cookie : cookies) {
            assertThat(cookie).contains("SameSite=None").contains("Secure");
        }
    }

    @Test
    void clearingCookiesUsesTheSameSameSitePolicy() {
        ReflectionTestUtils.setField(cookieUtil, "allowedOrigins", "https://content-analytics.vercel.app");
        MockHttpServletResponse response = new MockHttpServletResponse();

        cookieUtil.clearAccessTokenCookie(response);
        cookieUtil.clearRefreshTokenCookie(response);

        assertThat(response.getHeaders("Set-Cookie"))
                .allSatisfy(cookie -> assertThat(cookie)
                        .contains("Max-Age=0")
                        .contains("SameSite=None")
                        .contains("Secure"));
    }
}
