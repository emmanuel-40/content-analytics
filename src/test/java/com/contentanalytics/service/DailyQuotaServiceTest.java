package com.contentanalytics.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("DailyQuotaService")
class DailyQuotaServiceTest {

    @Mock private RateLimitingService rateLimitingService;

    @InjectMocks private DailyQuotaService dailyQuotaService;

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(dailyQuotaService, "emailPerUser", 3);
        ReflectionTestUtils.setField(dailyQuotaService, "emailGlobal", 15);
        ReflectionTestUtils.setField(dailyQuotaService, "paymentPerUser", 2);
        ReflectionTestUtils.setField(dailyQuotaService, "paymentGlobal", 20);
        ReflectionTestUtils.setField(dailyQuotaService, "documentPerUser", 5);
        ReflectionTestUtils.setField(dailyQuotaService, "documentGlobal", 50);
    }

    @Test
    @DisplayName("configured limits are passed to the atomic daily check")
    void configuredLimitsAreUsed() {
        UUID userId = UUID.randomUUID();
        when(rateLimitingService.checkDaily(anyString(), anyString(), anyInt(), anyInt()))
                .thenReturn(RateLimitingService.DailyQuotaResult.permit());

        dailyQuotaService.checkEmail("Student@Example.com");
        dailyQuotaService.checkPayment(userId);
        dailyQuotaService.checkDocument(userId);

        verify(rateLimitingService).checkDaily(DailyQuotaService.EMAIL, "student@example.com", 3, 15);
        verify(rateLimitingService).checkDaily(DailyQuotaService.PAYMENT, userId.toString(), 2, 20);
        verify(rateLimitingService).checkDaily(DailyQuotaService.DOCUMENT, userId.toString(), 5, 50);
    }

    @Test
    @DisplayName("429 response carries a friendly limit message and Retry-After")
    void denyResponseIsFriendly() {
        var denied = RateLimitingService.DailyQuotaResult.denied("user", 7200);

        org.springframework.http.ResponseEntity<Map<String, String>> response =
                dailyQuotaService.denyResponse(DailyQuotaService.DOCUMENT, denied);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(response.getHeaders().getFirst("Retry-After")).isEqualTo("7200");
        assertThat(response.getBody()).containsKey("message");
        assertThat(response.getBody().get("message"))
                .contains("5 document analyses")
                .contains("about 2 hours");
    }

    @Test
    @DisplayName("global limits produce a capacity message rather than blaming the user")
    void globalLimitMessage() {
        var denied = RateLimitingService.DailyQuotaResult.denied("global", 3600);

        String payment = dailyQuotaService.message(DailyQuotaService.PAYMENT, denied);
        String email = dailyQuotaService.message(DailyQuotaService.EMAIL, denied);

        assertThat(payment).contains("Our daily payment capacity is full").contains("about 1 hour");
        assertThat(email).contains("Our daily email allowance is full");
    }
}
