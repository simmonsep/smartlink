package io.github.simmonsep.smartlink.ratelimit;

import io.github.simmonsep.smartlink.exception.DependencyUnavailableException;
import java.util.List;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

/**
 * Fixed window counter executed atomically in Redis (single Lua script: INCR + PEXPIRE + PTTL).
 *
 * <p>Why not the token bucket used by the other tiers: the creation endpoint needs a hard, easily
 * explained quota ("N creations per window per subject") and an atomic "first hit sets the TTL"
 * guarantee. The window boundary is computed from the epoch clock and embedded in the key, so a
 * subject cannot get a free burst by racing the TTL. Bucket level decisions elsewhere (login,
 * redirect) stay on Bucket4j, which smooths bursts instead of resetting them at the boundary; that
 * difference is documented in {@code docs/architecture.md}.</p>
 */
@Component
public class FixedWindowRateLimiter {

    private static final String SCRIPT = """
        local current = redis.call('INCR', KEYS[1])
        if current == 1 then
          redis.call('PEXPIRE', KEYS[1], ARGV[1])
        end
        local ttl = redis.call('PTTL', KEYS[1])
        if ttl < 0 then
          redis.call('PEXPIRE', KEYS[1], ARGV[1])
          ttl = tonumber(ARGV[1])
        end
        return {current, ttl}
        """;

    private static final String KEY_PREFIX = "urlshortener:ratelimit:fixed-window:";

    private final StringRedisTemplate redisTemplate;
    private final DefaultRedisScript<List> script;

    public FixedWindowRateLimiter(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
        this.script = new DefaultRedisScript<>();
        this.script.setScriptText(SCRIPT);
        this.script.setResultType(List.class);
    }

    /**
     * @param subject stable subject of the quota, e.g. {@code create:ip:1.2.3.4}
     * @param limit   allowed requests per window
     * @param window  window length in milliseconds
     * @throws DependencyUnavailableException when the limiter store cannot answer (caller returns 503)
     */
    public Decision acquire(String subject, long limit, long window) {
        long now = System.currentTimeMillis();
        long windowStart = now / window * window;
        String key = KEY_PREFIX + subject + ':' + windowStart;

        List<?> result;
        try {
            result = redisTemplate.execute(script, List.of(key), Long.toString(window));
        } catch (RuntimeException ex) {
            throw new DependencyUnavailableException(
                "rate limit store unavailable: " + rootCause(ex).getClass().getSimpleName()
                    + " - " + rootCause(ex).getMessage(), ex);
        }
        if (result == null || result.isEmpty()) {
            throw new DependencyUnavailableException("rate limit store returned no result");
        }

        long count = ((Number) result.get(0)).longValue();
        long ttlMillis = result.size() > 1 ? ((Number) result.get(1)).longValue() : window;
        long retryAfterSeconds = Math.max(1, (ttlMillis + 999) / 1000);
        return new Decision(count <= limit, count, limit, retryAfterSeconds);
    }

    private static Throwable rootCause(Throwable throwable) {
        Throwable current = throwable;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        return current;
    }

    public record Decision(boolean allowed, long count, long limit, long retryAfterSeconds) {
    }
}
