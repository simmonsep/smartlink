package io.github.simmonsep.smartlink.ratelimit;

import jakarta.servlet.http.HttpServletRequest;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Resolves the client address used for per-IP rate limits.
 *
 * <p>The forwarding header is only honoured when the deployment explicitly declares which proxies may
 * set it: {@code app.trusted-proxies}. With an empty list the connection source is used, so a client
 * cannot forge {@code X-Forwarded-For} to escape its own quota. When proxies are configured the header
 * is walked from right to left and the first address that is not one of the trusted hops wins - the
 * same rule an ingress or a load balancer applies.</p>
 */
@Component
public class ClientIpResolver {

    private static final Logger log = LoggerFactory.getLogger(ClientIpResolver.class);

    private final List<Cidr> trustedProxies;

    public ClientIpResolver(@Value("${app.trusted-proxies:}") String trustedProxies) {
        this.trustedProxies = parse(trustedProxies);
        if (!this.trustedProxies.isEmpty()) {
            log.info("forwarded addresses are honoured from {} trusted proxy range(s)", this.trustedProxies.size());
        }
    }

    public String resolve(HttpServletRequest request) {
        String remote = request.getRemoteAddr();
        if (trustedProxies.isEmpty()) {
            return remote;
        }
        String forwardedFor = request.getHeader("X-Forwarded-For");
        if (forwardedFor == null || forwardedFor.isBlank()) {
            return remote;
        }
        String[] hops = forwardedFor.split(",");
        for (int i = hops.length - 1; i >= 0; i--) {
            String candidate = hops[i].trim();
            if (candidate.isEmpty()) {
                continue;
            }
            if (!isTrusted(candidate)) {
                return candidate;
            }
        }
        // Every hop is a trusted proxy: the connection source is the only address we can vouch for.
        return remote;
    }

    public boolean trustsForwardedAddresses() {
        return !trustedProxies.isEmpty();
    }

    private boolean isTrusted(String address) {
        for (Cidr cidr : trustedProxies) {
            if (cidr.contains(address)) {
                return true;
            }
        }
        return false;
    }

    private static List<Cidr> parse(String configured) {
        List<Cidr> parsed = new ArrayList<>();
        if (configured == null || configured.isBlank()) {
            return parsed;
        }
        for (String entry : configured.split(",")) {
            String value = entry.trim();
            if (value.isEmpty()) {
                continue;
            }
            try {
                parsed.add(Cidr.parse(value));
            } catch (IllegalArgumentException ex) {
                log.warn("ignoring invalid trusted proxy entry '{}'", value);
            }
        }
        return parsed;
    }

    /** A single address or a CIDR block. */
    record Cidr(byte[] network, int prefixLength) {

        static Cidr parse(String value) {
            int slash = value.indexOf('/');
            String addressPart = slash < 0 ? value : value.substring(0, slash);
            int prefix = slash < 0 ? -1 : Integer.parseInt(value.substring(slash + 1));
            try {
                byte[] bytes = InetAddress.getByName(addressPart).getAddress();
                if (prefix < 0) {
                    prefix = bytes.length * 8;
                }
                if (prefix < 0 || prefix > bytes.length * 8) {
                    throw new IllegalArgumentException("invalid prefix length: " + value);
                }
                return new Cidr(bytes, prefix);
            } catch (UnknownHostException ex) {
                throw new IllegalArgumentException("unknown address: " + value, ex);
            }
        }

        boolean contains(String address) {
            try {
                byte[] bytes = InetAddress.getByName(address).getAddress();
                if (bytes.length != network.length) {
                    return false;
                }
                int fullBytes = prefixLength / 8;
                for (int i = 0; i < fullBytes; i++) {
                    if (bytes[i] != network[i]) {
                        return false;
                    }
                }
                int remainingBits = prefixLength % 8;
                if (remainingBits == 0) {
                    return true;
                }
                int mask = (0xFF << (8 - remainingBits)) & 0xFF;
                return (bytes[fullBytes] & mask) == (network[fullBytes] & mask);
            } catch (UnknownHostException ex) {
                return false;
            }
        }
    }
}
