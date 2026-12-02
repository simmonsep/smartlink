package io.github.simmonsep.smartlink.ratelimit;

import io.github.simmonsep.smartlink.cache.DbFallbackBudget;
import io.github.simmonsep.smartlink.config.RateLimitProperties;
import io.github.simmonsep.smartlink.exception.DependencyUnavailableException;
import io.github.simmonsep.smartlink.observability.LinkMetrics;
import io.github.bucket4j.Bandwidth;
import io.github.bucket4j.ConsumptionProbe;
import io.github.bucket4j.distributed.BucketProxy;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Per-tier rate limiting.
 *
 * <p>The create branch is a fixed window counter evaluated in one Lua script
 * ({@link FixedWindowRateLimiter}); login and redirect keep the upstream token bucket. When the
 * limiter store is unavailable the request is rejected with {@code 503} rather than being either
 * silently allowed (fail-open) or reported as a client error.</p>
 */
@Component
public class RateLimitFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(RateLimitFilter.class);

    private final BucketResolver bucketResolver;
    private final FixedWindowRateLimiter fixedWindowRateLimiter;
    private final RateLimitProperties properties;
    private final LinkMetrics linkMetrics;
    private final ClientIpResolver clientIpResolver;
    private final DbFallbackBudget fallbackBudget;
    private final MeterRegistry meterRegistry;
    /**
     * How the redirect tier is limited. {@code bucket4j} keeps the smoothing token bucket; {@code
     * fixed-window} uses the atomic Lua counter that the creation tier already uses.
     *
     * <p>The measured reason this switch exists: Bucket4j's Lettuce integration only offers a
     * compare-and-swap proxy, so every redirect reads, recomputes and writes the same shared bucket key.
     * Under concurrency the CAS conflicts turn into retries - a thread dump at 150 concurrent requests
     * showed 197 of 202 request threads parked inside
     * {@code LettuceBasedProxyManager.getFutureValue} - and the extra Redis round trips cap the redirect
     * path. The fixed window does the same quota check in one atomic round trip.</p>
     */
    private final boolean redirectUsesFixedWindow;

    public RateLimitFilter(
        BucketResolver bucketResolver,
        FixedWindowRateLimiter fixedWindowRateLimiter,
        RateLimitProperties properties,
        LinkMetrics linkMetrics,
        ClientIpResolver clientIpResolver,
        DbFallbackBudget fallbackBudget,
        MeterRegistry meterRegistry,
        @org.springframework.beans.factory.annotation.Value("${app.rate-limit.redirect-strategy:bucket4j}")
        String redirectStrategy
    ) {
        this.bucketResolver = bucketResolver;
        this.fixedWindowRateLimiter = fixedWindowRateLimiter;
        this.properties = properties;
        this.linkMetrics = linkMetrics;
        this.clientIpResolver = clientIpResolver;
        this.fallbackBudget = fallbackBudget;
        this.meterRegistry = meterRegistry;
        this.redirectUsesFixedWindow = "fixed-window".equalsIgnoreCase(redirectStrategy);
        log.info("redirect rate-limit strategy: {}",
            this.redirectUsesFixedWindow ? "fixed-window (atomic Lua)" : "bucket4j (compare-and-swap)");
    }

    @Override
    protected void doFilterInternal(
        HttpServletRequest request,
        HttpServletResponse response,
        FilterChain filterChain
    ) throws ServletException, IOException {
        String path = request.getRequestURI();
        String method = request.getMethod();
        boolean redirectTier = "GET".equals(method) && isRedirectPath(path);

        try {
            if ("POST".equals(method) && "/api/v1/urls".equals(path)) {
                if (!applyCreateLimit(request, response)) {
                    return;
                }
            } else if ("POST".equals(method) && "/api/v1/auth/login".equals(path)) {
                if (!applyBucket("login:ip:" + clientIp(request), "login", properties.getLogin())) {
                    reject(response, tierRetryAfter(request, "login", properties.getLogin()));
                    return;
                }
            } else if (redirectTier) {
                if (redirectUsesFixedWindow) {
                    FixedWindowRateLimiter.Decision decision = fixedWindowRateLimiter.acquire(
                        "redirect:ip:" + clientIp(request),
                        properties.getRedirect().getCapacity(),
                        properties.getRedirect().getPeriod().toMillis());
                    if (!decision.allowed()) {
                        meterRegistry.counter("urlshortener.ratelimit.rejected", "tier", "redirect").increment();
                        reject(response, decision.retryAfterSeconds());
                        return;
                    }
                } else if (!applyBucket("redirect:ip:" + clientIp(request), "redirect", properties.getRedirect())) {
                    reject(response, tierRetryAfter(request, "redirect", properties.getRedirect()));
                    return;
                }
            }
        } catch (DependencyUnavailableException ex) {
            log.warn("rate limiter unavailable on {} {}: {}", method, path, ex.getMessage());
            // Redirects may proceed while the shared database fallback budget lasts; creation and login
            // must not silently exceed their quota, so they fail with 503 immediately.
            if (redirectTier && fallbackBudget.tryAcquire()) {
                filterChain.doFilter(request, response);
                return;
            }
            rejectUnavailable(response);
            return;
        }

        filterChain.doFilter(request, response);
    }

    private boolean applyCreateLimit(HttpServletRequest request, HttpServletResponse response) throws IOException {
        Long userId = currentUserId();
        String subject;
        long limit;
        long windowMillis;
        String tierName;

        if (userId != null) {
            subject = "create:user:" + userId;
            limit = properties.getAuthenticatedCreate().getCapacity();
            windowMillis = properties.getAuthenticatedCreate().getPeriod().toMillis();
            tierName = "create-authenticated";
        } else {
            subject = "create:ip:" + clientIp(request);
            limit = properties.getAnonymousCreate().getCapacity();
            windowMillis = properties.getAnonymousCreate().getPeriod().toMillis();
            tierName = "create-anonymous";
        }

        FixedWindowRateLimiter.Decision decision = fixedWindowRateLimiter.acquire(subject, limit, windowMillis);
        if (decision.allowed()) {
            linkMetrics.createRateLimit("allowed");
            return true;
        }
        linkMetrics.createRateLimit("rejected");
        meterRegistry.counter("urlshortener.ratelimit.rejected", "tier", tierName).increment();
        reject(response, decision.retryAfterSeconds());
        return false;
    }

    private boolean applyBucket(String key, String tierName, RateLimitProperties.Tier tier) {
        Bandwidth bandwidth = Bandwidth.simple(tier.getCapacity(), tier.getPeriod());
        ConsumptionProbe probe;
        try {
            BucketProxy bucket = bucketResolver.resolve(key, bandwidth);
            probe = bucket.tryConsumeAndReturnRemaining(1);
        } catch (RuntimeException ex) {
            // Bucket4j surfaces driver failures (Lettuce timeouts, connection refused) directly; they
            // are dependency failures, not client errors, so they must reach the 503 path.
            throw new DependencyUnavailableException("rate limit store unavailable", ex);
        }
        if (probe.isConsumed()) {
            return true;
        }
        meterRegistry.counter("urlshortener.ratelimit.rejected", "tier", tierName).increment();
        return false;
    }

    /**
     * Bucket4j does not expose the wait time once the probe failed, so the tier period is used as the
     * upper bound. This is documented behaviour, not an exact refill estimate.
     */
    private long tierRetryAfter(HttpServletRequest request, String tierName, RateLimitProperties.Tier tier) {
        return Math.max(1, tier.getPeriod().toSeconds());
    }

    private void reject(HttpServletResponse response, long retryAfterSeconds) throws IOException {
        response.setStatus(429);
        response.setHeader("Retry-After", String.valueOf(retryAfterSeconds));
        response.setContentType("application/json");
        response.getWriter().write(
            "{\"error\":\"Too Many Requests\",\"retryAfterSeconds\":" + retryAfterSeconds + "}"
        );
    }

    private void rejectUnavailable(HttpServletResponse response) throws IOException {
        response.setStatus(503);
        response.setContentType("application/json");
        response.getWriter().write(
            "{\"error\":\"Service Unavailable\",\"message\":\"rate limit store unavailable\"}"
        );
    }

    private Long currentUserId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.getPrincipal() instanceof Long userId) {
            return userId;
        }
        return null;
    }

    private boolean isRedirectPath(String path) {
        return path.matches("/[a-zA-Z0-9_-]+");
    }

    private String clientIp(HttpServletRequest request) {
        return clientIpResolver.resolve(request);
    }
}
