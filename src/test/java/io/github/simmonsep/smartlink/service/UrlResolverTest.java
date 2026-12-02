package io.github.simmonsep.smartlink.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.github.simmonsep.smartlink.bloom.ShortCodeBloomFilter;
import io.github.simmonsep.smartlink.cache.CacheUnavailableException;
import io.github.simmonsep.smartlink.cache.DbFallbackBudget;
import io.github.simmonsep.smartlink.cache.ShortCodeLockService;
import io.github.simmonsep.smartlink.entity.Url;
import io.github.simmonsep.smartlink.exception.DependencyUnavailableException;
import io.github.simmonsep.smartlink.exception.UrlNotFoundException;
import io.github.simmonsep.smartlink.observability.LinkMetrics;
import io.github.simmonsep.smartlink.repository.UrlRepository;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;

/**
 * Covers the resolution contract required by acceptance item A03: cache hit skips the database,
 * bloom rejection skips both, lock contention degrades to a controlled read, and a Redis outage is
 * either absorbed by the budget or reported as {@code 503} — never as {@code 404}.
 */
@ExtendWith(MockitoExtension.class)
class UrlResolverTest {

    @Mock
    private UrlRepository urlRepository;
    @Mock
    private UrlCacheService urlCacheService;
    @Mock
    private ShortCodeBloomFilter bloomFilter;
    @Mock
    private ShortCodeLockService lockService;
    @Mock
    private LinkMetrics linkMetrics;

    private UrlResolver urlResolver;
    private DbFallbackBudget budget;

    @BeforeEach
    void setUp() {
        budget = new DbFallbackBudget(2);
        urlResolver = new UrlResolver(urlRepository, urlCacheService, bloomFilter, lockService, budget, linkMetrics,
            io.micrometer.observation.ObservationRegistry.NOOP, true);
    }

    private Url url(String code, boolean active, Instant expiresAt) {
        return Url.builder()
            .id(1000L).shortCode(code).longUrl("https://example.com/" + code)
            .active(active).createdAt(Instant.now()).expiresAt(expiresAt).build();
    }

    @Test
    void cacheHitDoesNotTouchDatabase() {
        UrlCacheEntry cached = UrlCacheEntry.builder()
            .id(1L).longUrl("https://example.com/cached").active(true).build();
        when(bloomFilter.mightContain("cached")).thenReturn(true);
        when(urlCacheService.get("cached")).thenReturn(Optional.of(cached));

        UrlCacheEntry entry = urlResolver.resolve("cached");

        assertThat(entry.getLongUrl()).isEqualTo("https://example.com/cached");
        verifyNoInteractions(urlRepository);
    }

    @Test
    void bloomRejectionSkipsCacheAndDatabase() {
        when(bloomFilter.mightContain("missing")).thenReturn(false);

        assertThatThrownBy(() -> urlResolver.resolve("missing"))
            .isInstanceOf(UrlNotFoundException.class);

        verifyNoInteractions(urlCacheService, urlRepository);
    }

    @Test
    void malformedCodeIsNotFoundWithoutDependencies() {
        assertThatThrownBy(() -> urlResolver.resolve("bad code!"))
            .isInstanceOf(UrlNotFoundException.class);

        verifyNoInteractions(bloomFilter, urlCacheService, urlRepository);
    }

    @Test
    void coldKeyIsLoadedUnderLockAndCached() {
        org.redisson.api.RLock lock = org.mockito.Mockito.mock(org.redisson.api.RLock.class);
        when(bloomFilter.mightContain("cold")).thenReturn(true);
        when(urlCacheService.get("cold")).thenReturn(Optional.empty());
        when(lockService.tryAcquire("cold")).thenReturn(lock);
        when(urlRepository.findByShortCode("cold")).thenReturn(Optional.of(url("cold", true, null)));

        UrlCacheEntry entry = urlResolver.resolve("cold");

        assertThat(entry.getLongUrl()).isEqualTo("https://example.com/cold");
        verify(urlCacheService).put("cold", entry);
        verify(lockService).release(lock);
    }

    @Test
    void lockTimeoutServesControlledReadWithoutFillingCache() {
        when(bloomFilter.mightContain("cold")).thenReturn(true);
        when(urlCacheService.get("cold")).thenReturn(Optional.empty());
        when(lockService.tryAcquire("cold")).thenReturn(null);
        when(urlRepository.findByShortCode("cold")).thenReturn(Optional.of(url("cold", true, null)));

        UrlCacheEntry entry = urlResolver.resolve("cold");

        assertThat(entry.getLongUrl()).isEqualTo("https://example.com/cold");
        verify(urlCacheService, never()).put(anyString(), any());
    }

    @Test
    void cacheOutageFallsBackToDatabaseWithinBudget() {
        when(bloomFilter.mightContain("k1")).thenReturn(true);
        when(urlCacheService.get("k1")).thenThrow(new CacheUnavailableException("redis down", null));
        when(urlRepository.findByShortCode("k1")).thenReturn(Optional.of(url("k1", true, null)));

        assertThat(urlResolver.resolve("k1").getLongUrl()).isEqualTo("https://example.com/k1");
        assertThat(urlResolver.resolve("k1").getLongUrl()).isEqualTo("https://example.com/k1");
    }

    @Test
    void cacheOutageBeyondBudgetReturnsServiceUnavailable() {
        when(bloomFilter.mightContain("k2")).thenReturn(true);
        when(urlCacheService.get("k2")).thenThrow(new CacheUnavailableException("redis down", null));
        when(urlRepository.findByShortCode("k2")).thenReturn(Optional.of(url("k2", true, null)));

        assertThat(urlResolver.resolve("k2")).isNotNull();
        assertThat(urlResolver.resolve("k2")).isNotNull();
        assertThatThrownBy(() -> urlResolver.resolve("k2"))
            .isInstanceOf(DependencyUnavailableException.class);
    }

    @Test
    void databaseFailureIsServiceUnavailableNotNotFound() {
        when(bloomFilter.mightContain("k3")).thenReturn(true);
        when(urlCacheService.get("k3")).thenReturn(Optional.empty());
        when(lockService.tryAcquire("k3")).thenReturn(null);
        when(urlRepository.findByShortCode("k3"))
            .thenThrow(new DataAccessResourceFailureException("db down"));

        assertThatThrownBy(() -> urlResolver.resolve("k3"))
            .isInstanceOf(DependencyUnavailableException.class)
            .isNotInstanceOf(UrlNotFoundException.class);
    }
}
