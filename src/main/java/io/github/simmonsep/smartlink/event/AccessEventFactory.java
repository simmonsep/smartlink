package io.github.simmonsep.smartlink.event;

import io.github.simmonsep.smartlink.util.IpHashUtil;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Builds the event that will be published for a redirect. The client IP is hashed with the configured
 * pepper, so the raw address never leaves the request thread and never reaches the broker.
 */
@Component
public class AccessEventFactory {

    private final String ipHashPepper;

    public AccessEventFactory(@Value("${app.ip-hash-pepper}") String ipHashPepper) {
        this.ipHashPepper = ipHashPepper;
    }

    public AccessEvent create(Long urlId, String referrer, String userAgent, String ipAddress) {
        return AccessEvent.of(urlId, Instant.now(), referrer, userAgent,
            IpHashUtil.hash(ipAddress, ipHashPepper));
    }
}
