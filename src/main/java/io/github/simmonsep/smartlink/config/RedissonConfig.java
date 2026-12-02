package io.github.simmonsep.smartlink.config;

import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Redisson is used only for the bloom filter and the per-short-code lock. The cache hot path keeps
 * using Spring Data Redis (Lettuce) so that both clients have independent failure domains.
 *
 * <p>Timeouts are deliberately short: a redirect must never wait for a Redis retry loop. If Redis is
 * unreachable the caller falls back to the bounded database budget instead of blocking.</p>
 */
@Configuration
public class RedissonConfig {

    @Bean(destroyMethod = "shutdown")
    public RedissonClient redissonClient(
        @Value("${spring.data.redis.host}") String host,
        @Value("${spring.data.redis.port}") int port,
        @Value("${spring.data.redis.password:}") String password,
        @Value("${spring.data.redis.database:0}") int database
    ) {
        Config config = new Config();
        // Lazy connect: the application must start even when Redis is down (the redirect path then
        // degrades to the bounded database fallback instead of failing the whole context).
        config.setLazyInitialization(true);
        config.useSingleServer()
            .setAddress("redis://" + host + ":" + port)
            .setDatabase(database)
            .setConnectionMinimumIdleSize(4)
            .setConnectionPoolSize(16)
            .setTimeout(500)
            .setConnectTimeout(500)
            .setRetryAttempts(1)
            .setRetryInterval(200);
        if (password != null && !password.isBlank()) {
            config.useSingleServer().setPassword(password);
        }
        return Redisson.create(config);
    }
}
