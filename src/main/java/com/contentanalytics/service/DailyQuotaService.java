package com.contentanalytics.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.UUID;

/**
 * Daily per-user and global quotas for expensive external actions:
 * Brevo emails, Paystack checkouts, and document analysis.
 *
 * All counters live in Redis and are checked with one atomic Lua script in
 * {@link RateLimitingService}, so multiple instances cannot race past the cap.
 * Buckets reset at midnight UTC. Redis outages fail open; PostgreSQL locks,
 * unique indexes, and tier credits remain the authoritative safety boundary.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class DailyQuotaService {

    public static final String EMAIL = "brevo-email";
    public static final String PAYMENT = "paystack";
    public static final String DOCUMENT = "document-analysis";

    private final RateLimitingService rateLimitingService;

    @Value("${app.quota.brevo-email.per-user:3}")
    private int emailPerUser;
    @Value("${app.quota.brevo-email.global:15}")
    private int emailGlobal;

    @Value("${app.quota.paystack.per-user:2}")
    private int paymentPerUser;
    @Value("${app.quota.paystack.global:20}")
    private int paymentGlobal;

    @Value("${app.quota.document-analysis.per-user:5}")
    private int documentPerUser;
    @Value("${app.quota.document-analysis.global:50}")
    private int documentGlobal;

    public RateLimitingService.DailyQuotaResult checkEmail(String recipient) {
        return rateLimitingService.checkDaily(EMAIL, normalize(recipient), emailPerUser, emailGlobal);
    }

    /** Does not consume a unit; used to fail early with a friendly 429. */
    public RateLimitingService.DailyQuotaResult peekEmail(String recipient) {
        return rateLimitingService.peekDaily(EMAIL, normalize(recipient), emailPerUser, emailGlobal);
    }

    public RateLimitingService.DailyQuotaResult checkPayment(UUID userId) {
        return rateLimitingService.checkDaily(PAYMENT, userId.toString(), paymentPerUser, paymentGlobal);
    }

    public RateLimitingService.DailyQuotaResult checkDocument(UUID userId) {
        return rateLimitingService.checkDaily(DOCUMENT, userId.toString(), documentPerUser, documentGlobal);
    }

    /** Friendly message suitable for both API responses and outbox failure notes. */
    public String message(String feature, RateLimitingService.DailyQuotaResult result) {
        if (result.allowed()) {
            return "";
        }
        String wait = formatWait(result.retryAfterSeconds());
        boolean userScope = "user".equals(result.exceededScope());
        String text = switch (feature) {
            case EMAIL -> userScope
                    ? "You have used your " + emailPerUser + " email allowance for today. Please try again " + wait + "."
                    : "Our daily email allowance is full. Please try again " + wait + ".";
            case PAYMENT -> userScope
                    ? "You have reached today's limit of " + paymentPerUser + " payment attempts. Please try again " + wait + "."
                    : "Our daily payment capacity is full. Please try again " + wait + ".";
            case DOCUMENT -> userScope
                    ? "You have reached today's limit of " + documentPerUser + " document analyses. Please try again " + wait + "."
                    : "Our daily document analysis capacity is full. Please try again " + wait + ".";
            default -> "Daily limit reached. Please try again " + wait + ".";
        };
        return text;
    }

    /**
     * Standard 429 response matching the existing {@code @RateLimited} aspect shape.
     * Generic so any controller can return it alongside its normal DTO type.
     */
    @SuppressWarnings("unchecked")
    public <T> ResponseEntity<T> denyResponse(
            String feature, RateLimitingService.DailyQuotaResult result) {
        String text = message(feature, result);
        log.warn("Daily quota exceeded ({}, scope={}): {}", feature, result.exceededScope(), text);
        return (ResponseEntity<T>) (ResponseEntity<?>) ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header("Retry-After", String.valueOf(result.retryAfterSeconds()))
                .body(Map.of(
                        "status", String.valueOf(HttpStatus.TOO_MANY_REQUESTS.value()),
                        "message", text,
                        "error", text));
    }

    private String normalize(String value) {
        return value == null ? "unknown" : value.trim().toLowerCase(java.util.Locale.ROOT);
    }

    private String formatWait(long seconds) {
        long hours = seconds / 3600;
        if (hours >= 1) {
            long remainderMinutes = (seconds % 3600) / 60;
            return remainderMinutes > 0
                    ? "in about " + hours + " hours " + remainderMinutes + " minutes"
                    : "in about " + hours + (hours == 1 ? " hour" : " hours");
        }
        long minutes = seconds / 60;
        if (minutes >= 1) {
            return "in about " + minutes + (minutes == 1 ? " minute" : " minutes");
        }
        return "in " + seconds + " seconds";
    }
}
