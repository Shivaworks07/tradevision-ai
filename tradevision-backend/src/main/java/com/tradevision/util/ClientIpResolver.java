package com.tradevision.util;

import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigInteger;
import java.net.InetAddress;
import java.net.UnknownHostException;

/**
 * Resolves the real client IP to use as a rate-limit key, for use behind a reverse proxy or load
 * balancer where every request's TCP peer would otherwise be the proxy itself (collapsing every
 * user onto one shared rate-limit bucket). app.proxy.trust-forwarded-for alone would be
 * all-or-nothing: trusting X-Forwarded-For from any source would let a request that reaches this
 * application directly (bypassing the proxy) forge the header and get a fresh rate-limit bucket
 * on every request, defeating the limiter entirely.
 *
 * X-Forwarded-For is therefore only honored when both (a) app.proxy.trust-forwarded-for is true,
 * and (b) the request's real TCP peer (HttpServletRequest.getRemoteAddr(), the actual socket
 * source address, never spoofable via a header) is itself inside one of the configured
 * trusted-proxy CIDR ranges. A request whose remote address is not a trusted proxy always uses
 * its own real remote address as the rate-limit key, regardless of any X-Forwarded-For header it
 * sends.
 *
 * If trusted-proxy-cidrs is blank, X-Forwarded-For is never trusted. CIDR matching is
 * IPv4 only ("a.b.c.d/n", or a bare address treated as /32); an unparseable or IPv6 remote
 * address is never treated as trusted, so a mismatch fails closed, not open.
 */
public final class ClientIpResolver {

    private static final Logger log = LoggerFactory.getLogger(ClientIpResolver.class);

    private ClientIpResolver() {}

    /**
     * Resolves the client IP to use as a rate-limit key: the rightmost X-Forwarded-For address
     * that is not a trusted proxy, or the real remote address when the header cannot be trusted.
     */
    public static String resolve(HttpServletRequest req, boolean trustForwardedFor, String trustedProxyCidrsCsv) {
        String remoteAddr = req.getRemoteAddr();
        if (trustForwardedFor && isTrustedProxy(remoteAddr, trustedProxyCidrsCsv)) {
            // A proxy may extend the client's header or add its own line, so read every line.
            var lines = req.getHeaders("X-Forwarded-For");
            if (lines == null) return remoteAddr;
            String[] hops = String.join(",", java.util.Collections.list(lines)).split(",");
            // Only the entries added by trusted proxies are reliable; anything to the left of the
            // first untrusted address was written by the client.
            String client = remoteAddr;
            for (int i = hops.length - 1; i >= 0; i--) {
                String hop = hops[i].trim();
                if (hop.isEmpty()) continue;
                client = hop;
                if (!isTrustedProxy(hop, trustedProxyCidrsCsv)) break;
            }
            return client;
        }
        return remoteAddr;
    }

    private static boolean isTrustedProxy(String remoteAddr, String trustedProxyCidrsCsv) {
        if (trustedProxyCidrsCsv == null || trustedProxyCidrsCsv.isBlank()) {
            return false;
        }
        for (String cidr : trustedProxyCidrsCsv.split(",")) {
            cidr = cidr.trim();
            if (cidr.isEmpty()) continue;
            try {
                if (matchesCidr(cidr, remoteAddr)) return true;
            } catch (Exception e) {
                log.warn("Could not evaluate trusted-proxy CIDR entry '{}' against remote address '{}' ({}) -- skipping this entry "
                    + "rather than failing the whole trust check.", cidr, remoteAddr, e.getMessage());
            }
        }
        return false;
    }

    private static final java.util.regex.Pattern IPV4_LITERAL =
        java.util.regex.Pattern.compile("^(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)(\\.(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)){3}$");
    private static final java.util.regex.Pattern IPV6_LITERAL = java.util.regex.Pattern.compile("^[0-9A-Fa-f:.]+$");

    /**
     * Parses an IP address literal without ever resolving a name. X-Forwarded-For values come
     * from the client, and InetAddress.getByName on a host name performs a DNS lookup: a forged
     * header could then make this server resolve attacker-chosen names on every request, and a
     * name that resolves into a trusted range would be taken for a trusted proxy.
     */
    static InetAddress parseLiteral(String value) throws UnknownHostException {
        String v = value == null ? "" : value.trim();
        if (v.startsWith("[") && v.endsWith("]")) v = v.substring(1, v.length() - 1);
        boolean ipv4 = IPV4_LITERAL.matcher(v).matches();
        boolean ipv6 = v.indexOf(':') >= 0 && IPV6_LITERAL.matcher(v).matches();
        if (!ipv4 && !ipv6) throw new UnknownHostException("Not an IP address literal: " + v);
        return InetAddress.getByName(v); // a literal: parsed, never looked up
    }

    private static boolean matchesCidr(String cidr, String remoteAddr) throws UnknownHostException {
        String[] parts = cidr.split("/", 2);
        InetAddress network = parseLiteral(parts[0]);
        InetAddress candidate = parseLiteral(remoteAddr);
        byte[] networkBytes = network.getAddress();
        byte[] candidateBytes = candidate.getAddress();
        if (networkBytes.length != candidateBytes.length) return false; // one IPv4, one IPv6 -- never a match
        int prefixLength = parts.length == 2 ? Integer.parseInt(parts[1]) : networkBytes.length * 8;
        BigInteger networkInt = new BigInteger(1, networkBytes);
        BigInteger candidateInt = new BigInteger(1, candidateBytes);
        int totalBits = networkBytes.length * 8;
        if (prefixLength <= 0) return true; // 0.0.0.0/0 -- matches everything, an explicit (if unusual) operator choice
        BigInteger mask = BigInteger.valueOf(-1).shiftLeft(totalBits - prefixLength)
            .and(BigInteger.ONE.shiftLeft(totalBits).subtract(BigInteger.ONE));
        return networkInt.and(mask).equals(candidateInt.and(mask));
    }
}
