package io.github.simmonsep.smartlink.config;

import io.github.bucket4j.distributed.proxy.ProxyManager;
import io.github.bucket4j.redis.lettuce.cas.LettuceBasedProxyManager;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.SocketOptions;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;

/**
 * Bucket4j keeps its own Lettuce client because the proxy manager needs a raw connection.
 *
 * <p>Both beans are lazy on purpose: building the proxy manager opens a connection, and the application
 * must start (and serve) even when Redis is down. The first rate-limited request pays the connection cost
 * once. Command and connect timeouts are pinned to 300 ms because the Lettuce defaults made every
 * rate-limited request wait 60 seconds during a Redis outage.</p>
 */
@Configuration
public class RateLimitConfig {

    private static final Duration REDIS_TIMEOUT = Duration.ofMillis(300);

    @Bean(destroyMethod = "shutdown")
    @Lazy
    public RedisClient rateLimitRedisClient(
        @Value("${spring.data.redis.host}") String host,
        @Value("${spring.data.redis.port}") int port
    ) {
        RedisURI uri = RedisURI.Builder.redis(host, port)
            .withTimeout(REDIS_TIMEOUT)
            .build();
        RedisClient client = RedisClient.create(uri);
        client.setOptions(ClientOptions.builder()
            .autoReconnect(true)
            .socketOptions(SocketOptions.builder()
                .connectTimeout(REDIS_TIMEOUT)
                .build())
            .build());
        return client;
    }

    @Bean
    @Lazy
    public ProxyManager<byte[]> bucketProxyManager(RedisClient rateLimitRedisClient) {
        return LettuceBasedProxyManager.builderFor(rateLimitRedisClient).build();
    }
}
