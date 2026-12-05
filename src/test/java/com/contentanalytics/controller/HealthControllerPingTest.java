package com.contentanalytics.controller;

import com.contentanalytics.service.HealthCheckService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class HealthControllerPingTest {

    @Mock
    private HealthCheckService healthCheckService;

    @InjectMocks
    private HealthController healthController;

    @Test
    void pingIsOkWhenDatabaseAndRedisAnswer() {
        when(healthCheckService.pingDatabase()).thenReturn(true);
        when(healthCheckService.pingRedis()).thenReturn(true);

        ResponseEntity<Map<String, Object>> response = healthController.ping();

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody())
                .containsEntry("status", "UP")
                .containsEntry("database", "UP")
                .containsEntry("redis", "UP");
    }

    @Test
    void pingIsUnavailableWhenRedisIsDown() {
        when(healthCheckService.pingDatabase()).thenReturn(true);
        when(healthCheckService.pingRedis()).thenReturn(false);

        ResponseEntity<Map<String, Object>> response = healthController.ping();

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(response.getBody())
                .containsEntry("status", "DEGRADED")
                .containsEntry("database", "UP")
                .containsEntry("redis", "DOWN");
    }
}
