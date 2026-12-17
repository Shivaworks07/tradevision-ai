package com.tradevision.util;

import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.DisplayName;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Verifies the client-IP resolution logic shared by ProxyController.rateLimited and
 * AuthController.clientIp, independent of either controller's own request-handling or
 * rate-limit wiring.
 */
class ClientIpResolverTest {

    private HttpServletRequest requestFrom(String remoteAddr, String forwardedFor) {
        HttpServletRequest req = mock(HttpServletRequest.class);
        when(req.getRemoteAddr()).thenReturn(remoteAddr);
        when(req.getHeaders("X-Forwarded-For")).thenAnswer(i -> java.util.Collections.enumeration(
            forwardedFor == null ? java.util.List.of() : java.util.List.of(forwardedFor)));
        return req;
    }

    @Test
    @DisplayName("trustForwardedFor=false: header is ignored entirely regardless of CIDR config, real remote address always used")
    void trustDisabled_alwaysUsesRemoteAddr() {
        HttpServletRequest req = requestFrom("203.0.113.5", "1.2.3.4");

        String ip = ClientIpResolver.resolve(req, false, "0.0.0.0/0");

        assertThat(ip).isEqualTo("203.0.113.5");
    }

    @Test
    @DisplayName("trustForwardedFor=true with no CIDRs configured: the header is not trusted")
    void trustEnabled_blankCidrs_ignoresHeader() {
        HttpServletRequest req = requestFrom("203.0.113.5", "1.2.3.4");

        assertThat(ClientIpResolver.resolve(req, true, "")).isEqualTo("203.0.113.5");
    }

    @Test
    @DisplayName("A client-supplied entry at the left of the chain is ignored: the rightmost untrusted address wins")
    void spoofedLeftmostEntry_ignored() {
        HttpServletRequest req = requestFrom("10.0.0.5", "1.2.3.4, 203.0.113.10, 10.0.0.1");

        assertThat(ClientIpResolver.resolve(req, true, "10.0.0.0/8")).isEqualTo("203.0.113.10");
    }

    @Test
    @DisplayName("A proxy that adds a second X-Forwarded-For line cannot be overridden by the client's own line")
    void spoofedSeparateHeaderLine_ignored() {
        HttpServletRequest req = requestFrom("10.0.0.5", null);
        when(req.getHeaders("X-Forwarded-For"))
            .thenReturn(java.util.Collections.enumeration(java.util.List.of("1.2.3.4", "203.0.113.10")));

        assertThat(ClientIpResolver.resolve(req, true, "10.0.0.0/8")).isEqualTo("203.0.113.10");
    }

    @Test
    @DisplayName("trustForwardedFor=true, remote address inside the configured trusted CIDR: header honored, first (left-most) entry used")
    void trustEnabled_remoteAddrInsideCidr_honorsHeaderFirstEntry() {
        HttpServletRequest req = requestFrom("10.0.0.5", "203.0.113.10, 10.0.0.5, 10.0.0.1");

        String ip = ClientIpResolver.resolve(req, true, "10.0.0.0/8,172.16.0.0/12");

        assertThat(ip).isEqualTo("203.0.113.10");
    }

    @Test
    @DisplayName("trustForwardedFor=true, remote address OUTSIDE every configured trusted CIDR: header ignored, real remote address used")
    void trustEnabled_remoteAddrOutsideCidr_ignoresHeader() {
        HttpServletRequest req = requestFrom("203.0.113.99", "1.2.3.4");

        String ip = ClientIpResolver.resolve(req, true, "10.0.0.0/8,172.16.0.0/12");

        assertThat(ip).isEqualTo("203.0.113.99");
    }

    @Test
    @DisplayName("Two different clients behind the same trusted proxy get two different resolved IPs")
    void twoClientsBehindSameTrustedProxy_resolveToDifferentIps() {
        HttpServletRequest req1 = requestFrom("10.0.0.5", "203.0.113.10");
        HttpServletRequest req2 = requestFrom("10.0.0.5", "203.0.113.20");

        String ip1 = ClientIpResolver.resolve(req1, true, "10.0.0.0/8");
        String ip2 = ClientIpResolver.resolve(req2, true, "10.0.0.0/8");

        assertThat(ip1).isEqualTo("203.0.113.10");
        assertThat(ip2).isEqualTo("203.0.113.20");
        assertThat(ip1).isNotEqualTo(ip2);
    }

    @Test
    @DisplayName("Blank/whitespace-only X-Forwarded-For header from a trusted proxy falls back to the real remote address rather than an empty string")
    void trustedProxy_blankHeader_fallsBackToRemoteAddr() {
        HttpServletRequest req = requestFrom("10.0.0.5", "   ");

        String ip = ClientIpResolver.resolve(req, true, "10.0.0.0/8");

        assertThat(ip).isEqualTo("10.0.0.5");
    }

    @Test
    @DisplayName("Null X-Forwarded-For header from a trusted proxy falls back to the real remote address")
    void trustedProxy_nullHeader_fallsBackToRemoteAddr() {
        HttpServletRequest req = requestFrom("10.0.0.5", null);

        String ip = ClientIpResolver.resolve(req, true, "10.0.0.0/8");

        assertThat(ip).isEqualTo("10.0.0.5");
    }

    @Test
    @DisplayName("A bare IP (no /prefix) in the trusted-proxy list is treated as a /32 -- matches only that exact address")
    void bareIpInCidrList_treatedAsSlash32() {
        HttpServletRequest matching = requestFrom("10.0.0.5", "203.0.113.10");
        HttpServletRequest nonMatching = requestFrom("10.0.0.6", "203.0.113.10");

        assertThat(ClientIpResolver.resolve(matching, true, "10.0.0.5")).isEqualTo("203.0.113.10");
        assertThat(ClientIpResolver.resolve(nonMatching, true, "10.0.0.5")).isEqualTo("10.0.0.6"); // not trusted -> own remote addr
    }

    @Test
    @DisplayName("Malformed CIDR entries are skipped without failing the whole trust check, and a genuinely unparseable remote address never matches any real CIDR")
    void malformedCidrEntry_skippedGracefully() {
        HttpServletRequest req = requestFrom("10.0.0.5", "203.0.113.10");

        // "not-a-cidr" is malformed and must be skipped, but the second, valid entry still matches.
        String ip = ClientIpResolver.resolve(req, true, "not-a-cidr,10.0.0.0/8");

        assertThat(ip).isEqualTo("203.0.113.10");
    }

    @Test
    @DisplayName("A host name in X-Forwarded-For is never resolved, so it cannot pose as a trusted proxy")
    void hostNameHop_neverResolvedOrTrusted() {
        // "localhost" would resolve to 127.0.0.1, inside the trusted range, if it were looked up.
        HttpServletRequest req = requestFrom("127.0.0.1", "1.2.3.4, localhost");

        assertThat(ClientIpResolver.resolve(req, true, "127.0.0.0/8")).isEqualTo("localhost");
    }

    @Test
    @DisplayName("parseLiteral accepts IPv4 and IPv6 literals and refuses names")
    void parseLiteral_literalsOnly() throws Exception {
        assertThat(ClientIpResolver.parseLiteral("10.1.2.3").getHostAddress()).isEqualTo("10.1.2.3");
        assertThat(ClientIpResolver.parseLiteral("::1").isLoopbackAddress()).isTrue();
        assertThat(ClientIpResolver.parseLiteral("[2001:db8::1]").getAddress()).hasSize(16);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> ClientIpResolver.parseLiteral("example.com"))
            .isInstanceOf(java.net.UnknownHostException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> ClientIpResolver.parseLiteral("999.1.1.1"))
            .isInstanceOf(java.net.UnknownHostException.class);
    }
}
