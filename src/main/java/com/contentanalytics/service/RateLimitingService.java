package com.contentanalytics.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.List;

/**
 * Redis-backed fixed-window rate limiter.
 *
 * The increment and the first-window expiry are applied in ONE Lua script.
 * The old INCR-then-EXPIRE pair had two failure modes: a crash between the two
 * calls left a key with no TTL, and two instances could both believe they were
 * the "first" caller. Rejected requests decrement the counter again so an
 * attacker cannot inflate it without bound.
 *
 * Redis failures fall back to in-process counters (per running instance) so
 * limits are still enforced during Redis outages without failing open. Counters
 * reset on restart and are not shared across instances. Business-level protections
 * (DB locks, webhook HMAC, unique indexes) remain the real safety boundary.
 */
@Service
@Slf4j
public class RateLimitingService {

    private static final String RATE_LIMIT_PREFIX = "ratelimit:";

    private static final DefaultRedisScript<Long> CHECK_SCRIPT = new DefaultRedisScript<>("""
            local current = redis.call('INCR', KEYS[1])
            if current == 1 then
              redis.call('EXPIRE', KEYS[1], ARGV[2])
            end
            if current > tonumber(ARGV[1]) then
              -- Do not let rejected requests grow the counter forever.
              redis.call('DECR', KEYS[1])
            end
            return current
            """, Long.class);

    /**
     * Atomically consumes one unit from BOTH the per-user and the global daily bucket.
     * Returns 0 when allowed, 1 when the user bucket is full, 2 when the global bucket
     * is full. Neither counter is incremented when either limit has been reached, so a
     * rejected request cannot inflate the other bucket.
     */
    private static final DefaultRedisScript<Long> DAILY_QUOTA_SCRIPT = new DefaultRedisScript<>("""
            local userCount = tonumber(redis.call('GET', KEYS[1]) or '0')
            local globalCount = tonumber(redis.call('GET', KEYS[2]) or '0')
            local userMax = tonumber(ARGV[1])
            local globalMax = tonumber(ARGV[2])
            local ttl = tonumber(ARGV[3])
            if userMax > 0 and userCount >= userMax then
              return 1
            end
            if globalMax > 0 and globalCount >= globalMax then
              return 2
            end
            if userMax > 0 and redis.call('INCR', KEYS[1]) == 1 then
              redis.call('EXPIRE', KEYS[1], ttl)
            end
            if globalMax > 0 and redis.call('INCR', KEYS[2]) == 1 then
              redis.call('EXPIRE', KEYS[2], ttl)
            end
            return 0
            """, Long.class);

    private final StringRedisTemplate redis;
    private final java.util.concurrent.ConcurrentHashMap<String, long[]> localCounters = new java.util.concurrent.ConcurrentHashMap<>();

    public RateLimitingService(StringRedisTemplate redis) {
        this.redis = redis;
    }

    private synchronized long[] localConsume(String key, int maxRequests, long windowSeconds) {
        long now = Instant.now().getEpochSecond();
        long[] entry = localCounters.get(key); // [count, expiresAtEpochSec]
        if (entry == null || entry[1] <= now) {
            entry = new long[]{1L, now + Math.max(1L, windowSeconds)};
            localCounters.put(key, entry);
            return new long[]{1L, 1L, Math.max(0L, maxRequests - 1L), Math.max(1L, windowSeconds)};
        }
        if (entry[0] >= maxRequests) {
            long retryAfter = Math.max(1L, entry[1] - now);
            return new long[]{0L, entry[0], 0L, retryAfter};
        }
        entry[0] = entry[0] + 1L;
        long remaining = Math.max(0L, (long) maxRequests - entry[0]);
        return new long[]{1L, entry[0], remaining, 0L};
    }

    /** Outcome of one rate-limit check. */
    public record RateLimitResult(boolean allowed, long remaining, long retryAfterSeconds) {
    }

    /**
     * Outcome of one daily quota check. {@code exceededScope} is {@code "user"},
     * {@code "global"}, or {@code null} when allowed.
     */
    public record DailyQuotaResult(boolean allowed, String exceededScope, long retryAfterSeconds) {
        public static DailyQuotaResult permit() {
            return new DailyQuotaResult(true, null, 0L);
        }

        public static DailyQuotaResult denied(String exceededScope, long retryAfterSeconds) {
            return new DailyQuotaResult(false, exceededScope, Math.max(1L, retryAfterSeconds));
        }
    }

    /**
     * Atomically consume one token from the bucket and report the outcome.
     */
    public RateLimitResult check(String key, int maxRequests, int windowSeconds) {
        String redisKey = RATE_LIMIT_PREFIX + key;
        try {
            Long current = redis.execute(CHECK_SCRIPT, List.of(redisKey),
                    String.valueOf(maxRequests), String.valueOf(windowSeconds));
            long used = current == null ? 0L : current;
            boolean allowed = used <= maxRequests;
            long remaining = Math.max(0L, (long) maxRequests - used);
            long retryAfter = allowed ? 0L : Math.max(1L, getRemainingTtl(key));
            if (!allowed) {
                log.debug("Rate limit exceeded for key {}", key);
            }
            return new RateLimitResult(allowed, remaining, retryAfter);
        } catch (RuntimeException e) {
            log.warn("Rate-limit store unavailable for key {} - using in-process fallback: {}", key, e.getMessage());
            long[] local = localConsume("window:" + key, maxRequests, windowSeconds);
            boolean allowed = local[0] == 1L;
            return new RateLimitResult(allowed, local[2], local[3]);
        }
    }

    /**
     * Checks whether a request is allowed under the rate limit and, if so,
     * increments the counter atomically.
     */
    public boolean isAllowed(String key, int maxRequests, int windowSeconds) {
        return check(key, maxRequests, windowSeconds).allowed();
    }

    /** Returns the remaining TTL (seconds) for a rate-limit bucket, or -1 if none. */
    public long getRemainingTtl(String key) {
        String redisKey = RATE_LIMIT_PREFIX + key;
        try {
            Long ttl = redis.getExpire(redisKey);
            return ttl != null ? ttl : -1L;
        } catch (RuntimeException e) {
            log.warn("Could not read rate-limit TTL for key {}: {}", key, e.getMessage());
            return -1L;
        }
    }

    /**
     * Atomically consumes one unit from the per-user and global daily buckets.
     * Both buckets expire at midnight UTC, so the reset is predictable.
     */
    public DailyQuotaResult checkDaily(String feature, String userKey, int userMax, int globalMax) {
        String userRedisKey = dailyKey(feature, "user:" + userKey);
        String globalRedisKey = dailyKey(feature, "global");
        long ttl = secondsUntilUtcMidnight();
        try {
            Long outcome = redis.execute(DAILY_QUOTA_SCRIPT,
                    List.of(userRedisKey, globalRedisKey),
                    String.valueOf(Math.max(0, userMax)),
                    String.valueOf(Math.max(0, globalMax)),
                    String.valueOf(ttl));
            long code = outcome == null ? 0L : outcome;
            if (code == 1L) {
                return DailyQuotaResult.denied("user", ttl);
            }
            if (code == 2L) {
                return DailyQuotaResult.denied("global", ttl);
            }
            return DailyQuotaResult.permit();
        } catch (RuntimeException e) {
            log.warn("Daily quota store unavailable for {} - using in-process fallback: {}", feature, e.getMessage());
            long fallbackTtl = secondsUntilUtcMidnight();
            if (userMax > 0) {
                long[] u = localConsume("daily:" + feature + ":user:" + userKey, userMax, fallbackTtl);
                if (u[0] == 0L) return DailyQuotaResult.denied("user", fallbackTtl);
            }
            if (globalMax > 0) {
                long[] g = localConsume("daily:" + feature + ":global", globalMax, fallbackTtl);
                if (g[0] == 0L) return DailyQuotaResult.denied("global", fallbackTtl);
            }
            return DailyQuotaResult.permit();
        }
    }

    /**
     * Read-only version of {@link #checkDaily} used to show a friendly 429 before doing
     * work, without consuming a quota unit twice (e.g. when an email is deduplicated).
     */
    public DailyQuotaResult peekDaily(String feature, String userKey, int userMax, int globalMax) {
        long ttl = secondsUntilUtcMidnight();
        try {
            long userCount = readCount(dailyKey(feature, "user:" + userKey));
            long globalCount = readCount(dailyKey(feature, "global"));
            if (userMax > 0 && userCount >= userMax) {
                return DailyQuotaResult.denied("user", ttl);
            }
            if (globalMax > 0 && globalCount >= globalMax) {
                return DailyQuotaResult.denied("global", ttl);
            }
            return DailyQuotaResult.permit();
        } catch (RuntimeException e) {
            log.warn("Daily quota peek unavailable for {} - allowing peek (fallback): {}", feature, e.getMessage());
            return DailyQuotaResult.permit();
        }
    }

    private long readCount(String redisKey) {
        String value = redis.opsForValue().get(redisKey);
        return value == null ? 0L : Long.parseLong(value);
    }

    private String dailyKey(String feature, String scope) {
        return RATE_LIMIT_PREFIX + "daily:" + feature + ":" + scope;
    }

    /** Seconds remaining until the next UTC midnight (minimum 1). */
    private long secondsUntilUtcMidnight() {
        long nextMidnight = ZonedDateTime.now(ZoneOffset.UTC).toLocalDate()
                .plusDays(1).atStartOfDay(ZoneOffset.UTC).toEpochSecond();
        return Math.max(1L, nextMidnight - Instant.now().getEpochSecond());
    }
}
