package com.tradevision.util;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.*;
import org.springframework.test.util.ReflectionTestUtils;
import static org.assertj.core.api.Assertions.*;

class JwtUtilTest {

    private JwtUtil jwt;

    @BeforeEach
    void setup() {
        jwt = new JwtUtil();
        ReflectionTestUtils.setField(jwt, "secret",         "TestSecret_256bit_Key_ForJUnit_TradeVision_2025!!");
        ReflectionTestUtils.setField(jwt, "expiration",     86400000L);
        ReflectionTestUtils.setField(jwt, "refreshExpiration", 604800000L);
    }

    @Test @DisplayName("Access token: generate and parse")
    void accessToken_generateAndParse() {
        String token = jwt.generateToken("9999999999", "user123", 1L);
        assertThat(token).isNotBlank();
        assertThat(jwt.getMobile(token)).isEqualTo("9999999999");
        assertThat(jwt.getUserId(token)).isEqualTo("user123");
        assertThat(jwt.getTokenVersion(token)).isEqualTo(1L);
        assertThat(jwt.isValid(token)).isTrue();
    }

    @Test @DisplayName("Refresh token: generate and detect type")
    void refreshToken_type() {
        String rt = jwt.generateRefreshToken("user123");
        assertThat(rt).isNotBlank();
        assertThat(jwt.isValid(rt)).isFalse(); // not usable as an access token
        assertThat(jwt.isRefreshToken(rt)).isTrue();
        assertThat(jwt.getRefreshSubject(rt)).isEqualTo("user123");
    }

    @Test @DisplayName("Access token is not a refresh token")
    void accessToken_notRefreshType() {
        String at = jwt.generateToken("9999999999", "user123", 1L);
        assertThat(jwt.isRefreshToken(at)).isFalse();
    }

    /** 64 MB of the same letter: a few dozen KB once compressed. */
    private static final String BOMB = "a".repeat(64 * 1024 * 1024);

    private static long bytesUsedBy(Runnable r) {
        var threads = (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
        long before = threads.getCurrentThreadAllocatedBytes();
        r.run();
        return threads.getCurrentThreadAllocatedBytes() - before;
    }

    /**
     * CVE-2026-142242: jjwt unpacks a small token into a huge one. An outsider's token never gets that far here: the app
     * takes signed tokens only and checks the signature first. The exceptions in owasp-suppressions.xml and
     * osv-scanner.toml rest on this test.
     */
    @Test @DisplayName("An outsider's compressed token is refused without being unpacked")
    void outsidersCompressedToken_isNeverUnpacked() {
        var theirs = Keys.hmacShaKeyFor("An_attacker_does_not_know_the_secret_of_this_app!".getBytes());
        var encryptionKey = Jwts.ENC.A256GCM.key().build();
        String encrypted = Jwts.builder().subject(BOMB).compressWith(Jwts.ZIP.DEF).encryptWith(encryptionKey, Jwts.ENC.A256GCM).compact();
        String forged = Jwts.builder().subject(BOMB).compressWith(Jwts.ZIP.DEF).signWith(theirs).compact();

        java.util.Map.of("encrypted", encrypted, "signed by someone else", forged).forEach((kind, token) -> {
            assertThat(token.length()).isLessThan(200_000);
            assertThat(bytesUsedBy(() -> {
                assertThat(jwt.isValid(token)).as(kind).isFalse();
                assertThat(jwt.isRefreshToken(token)).as(kind).isFalse();
            })).as("memory used on a token " + kind).isLessThan(16L * 1024 * 1024);
        });
    }

    @Test @DisplayName("Token hash is consistent")
    void hashToken_consistent() {
        String token = "sometoken";
        assertThat(jwt.hashToken(token)).isEqualTo(jwt.hashToken(token));
        assertThat(jwt.hashToken(token)).isNotEqualTo(jwt.hashToken("othertoken"));
    }

    @Test @DisplayName("Invalid token returns false")
    void invalidToken() {
        assertThat(jwt.isValid("bad.token.here")).isFalse();
        assertThat(jwt.isValid("")).isFalse();
    }

    @Test @DisplayName("Token version changes invalidate old behavior")
    void tokenVersion_differentVersions() {
        String v1 = jwt.generateToken("9999999999", "user123", 1L);
        String v2 = jwt.generateToken("9999999999", "user123", 2L);
        assertThat(jwt.getTokenVersion(v1)).isEqualTo(1L);
        assertThat(jwt.getTokenVersion(v2)).isEqualTo(2L);
    }

    /**
     * Verifies the startup validation of the JWT secret's format.
     */
    @Test
    @DisplayName("validateSecretAtStartup: a sufficiently long secret (the shared test fixture's own 49-byte value) passes without throwing")
    void validateSecretAtStartup_validSecret_doesNotThrow() {
        assertThatCode(() -> jwt.validateSecretAtStartup()).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("validateSecretAtStartup: a null secret refuses to start, rather than failing later at the first real login attempt")
    void validateSecretAtStartup_nullSecret_throws() {
        ReflectionTestUtils.setField(jwt, "secret", null);

        assertThatThrownBy(() -> jwt.validateSecretAtStartup())
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("is not configured");
    }

    @Test
    @DisplayName("validateSecretAtStartup: a blank secret refuses to start")
    void validateSecretAtStartup_blankSecret_throws() {
        ReflectionTestUtils.setField(jwt, "secret", "   ");

        assertThatThrownBy(() -> jwt.validateSecretAtStartup())
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("is not configured");
    }

    @Test
    @DisplayName("validateSecretAtStartup: a secret shorter than 32 bytes (the real, verified HS256 minimum per RFC 7518) refuses to start")
    void validateSecretAtStartup_tooShortSecret_throws() {
        ReflectionTestUtils.setField(jwt, "secret", "short"); // 5 bytes

        assertThatThrownBy(() -> jwt.validateSecretAtStartup())
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("32 bytes");
    }
}
