package io.github.simmonsep.smartlink.ratelimit;

import io.github.bucket4j.Bandwidth;
import io.github.bucket4j.BucketConfiguration;
import io.github.bucket4j.distributed.BucketProxy;
import io.github.bucket4j.distributed.proxy.ProxyManager;
import java.nio.charset.StandardCharsets;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * Resolves the Bucket4j proxy for a rate-limit key.
 *
 * <p>The proxy manager is obtained lazily: creating it opens a Redis connection, and the application must
 * be able to start while Redis is unavailable. The first rate-limited request performs the lookup once and
 * caches the resolved manager.</p>
 */
@Component
public class BucketResolver {

    private static final String KEY_PREFIX = "urlshortener:ratelimit:";

    private final ObjectProvider<ProxyManager<byte[]>> proxyManagerProvider;
    private volatile ProxyManager<byte[]> proxyManager;

    public BucketResolver(ObjectProvider<ProxyManager<byte[]>> proxyManagerProvider) {
        this.proxyManagerProvider = proxyManagerProvider;
    }

    public BucketProxy resolve(String key, Bandwidth bandwidth) {
        byte[] keyBytes = (KEY_PREFIX + key).getBytes(StandardCharsets.UTF_8);
        BucketConfiguration configuration = BucketConfiguration.builder().addLimit(bandwidth).build();
        return manager().getProxy(keyBytes, () -> configuration);
    }

    private ProxyManager<byte[]> manager() {
        ProxyManager<byte[]> current = proxyManager;
        if (current == null) {
            synchronized (this) {
                current = proxyManager;
                if (current == null) {
                    current = proxyManagerProvider.getObject();
                    proxyManager = current;
                }
            }
        }
        return current;
    }
}
