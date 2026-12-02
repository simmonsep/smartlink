package io.github.simmonsep.smartlink.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

/**
 * The forwarding header must not be forgeable: without an explicitly configured proxy range the
 * connection source is the only address that counts.
 */
class ClientIpResolverTest {

    private HttpServletRequest request(String remoteAddr, String forwardedFor) {
        HttpServletRequest request = Mockito.mock(HttpServletRequest.class);
        Mockito.when(request.getRemoteAddr()).thenReturn(remoteAddr);
        Mockito.when(request.getHeader("X-Forwarded-For")).thenReturn(forwardedFor);
        return request;
    }

    @Test
    void withoutTrustedProxiesTheConnectionSourceWins() {
        ClientIpResolver resolver = new ClientIpResolver("");

        assertThat(resolver.resolve(request("10.1.2.3", "203.0.113.9"))).isEqualTo("10.1.2.3");
        assertThat(resolver.resolve(request("10.1.2.3", null))).isEqualTo("10.1.2.3");
        assertThat(resolver.trustsForwardedAddresses()).isFalse();
    }

    @Test
    void withATrustedProxyTheRightmostUntrustedHopIsUsed() {
        ClientIpResolver resolver = new ClientIpResolver("10.0.0.0/8");

        // chain: client -> proxy(10.0.0.5) -> edge(10.0.0.9)
        assertThat(resolver.resolve(request("10.0.0.9", "203.0.113.7, 10.0.0.5"))).isEqualTo("203.0.113.7");
        assertThat(resolver.trustsForwardedAddresses()).isTrue();
    }

    @Test
    void aChainOfOnlyTrustedHopsFallsBackToTheConnectionSource() {
        ClientIpResolver resolver = new ClientIpResolver("10.0.0.0/8, 192.168.0.0/16");

        assertThat(resolver.resolve(request("10.0.0.9", "10.0.0.4, 192.168.1.1"))).isEqualTo("10.0.0.9");
    }

    @Test
    void invalidEntriesAreIgnored() {
        ClientIpResolver resolver = new ClientIpResolver("not-an-address, 10.0.0.0/8");

        assertThat(resolver.resolve(request("10.0.0.9", "203.0.113.7"))).isEqualTo("203.0.113.7");
    }
}
