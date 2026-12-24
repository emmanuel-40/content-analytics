package com.contentanalytics.interceptor;

import com.contentanalytics.service.RateLimitingService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("General per-IP request throttle")
class RateLimitingInterceptorTest {

    @Mock private RateLimitingService rateLimitingService;

    private RateLimitingInterceptor interceptor;

    @BeforeEach
    void setUp() {
        interceptor = new RateLimitingInterceptor(rateLimitingService);
        ReflectionTestUtils.setField(interceptor, "rateLimitingEnabled", true);
        ReflectionTestUtils.setField(interceptor, "loginMaxRequests", 5);
        ReflectionTestUtils.setField(interceptor, "loginWindowSeconds", 900);
        ReflectionTestUtils.setField(interceptor, "registerMaxRequests", 3);
        ReflectionTestUtils.setField(interceptor, "registerWindowSeconds", 900);
        ReflectionTestUtils.setField(interceptor, "generalMaxRequests", 30);
        ReflectionTestUtils.setField(interceptor, "generalWindowSeconds", 60);
    }

    private MockHttpServletRequest request(String method, String path) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, path);
        request.setRemoteAddr("203.0.113.10");
        return request;
    }

    @Test
    @DisplayName("button-mashing beyond the general limit returns a friendly 429")
    void generalLimitBlocksRapidRequests() throws Exception {
        when(rateLimitingService.check(anyString(), anyInt(), anyInt()))
                .thenReturn(new RateLimitingService.RateLimitResult(false, 0, 40));

        MockHttpServletResponse response = new MockHttpServletResponse();
        boolean allowed = interceptor.preHandle(request("POST", "/api/documents/upload"), response, new Object());

        assertThat(allowed).isFalse();
        assertThat(response.getStatus()).isEqualTo(429);
        assertThat(response.getHeader("Retry-After")).isEqualTo("40");
        assertThat(response.getContentAsString()).contains("Please slow down");
        verify(rateLimitingService).check("general:203.0.113.10", 30, 60);
    }

    @Test
    @DisplayName("health probes and payment webhooks are never throttled")
    void criticalPathsAreExempt() {
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertThat(interceptor.preHandle(request("GET", "/api/health/ping"), response, new Object())).isTrue();
        assertThat(interceptor.preHandle(request("POST", "/api/payments/webhook"), response, new Object())).isTrue();
        assertThat(interceptor.preHandle(request("OPTIONS", "/api/documents/upload"), response, new Object())).isTrue();

        verify(rateLimitingService, never()).check(anyString(), anyInt(), anyInt());
    }

    @Test
    @DisplayName("spoofed X-Forwarded-For cannot escape the per-IP bucket")
    void spoofedForwardedForIsIgnored() throws Exception {
        MockHttpServletRequest request = request("POST", "/api/documents/upload");
        request.addHeader("X-Forwarded-For", "198.51.100.99, 203.0.113.10");
        when(rateLimitingService.check(anyString(), anyInt(), anyInt()))
                .thenReturn(new RateLimitingService.RateLimitResult(true, 29, 0));

        interceptor.preHandle(request, new MockHttpServletResponse(), new Object());

        verify(rateLimitingService).check("general:203.0.113.10", 30, 60);
    }
}
