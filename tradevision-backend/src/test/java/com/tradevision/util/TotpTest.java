package com.tradevision.util;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TotpTest {

    // RFC 6238 appendix B: SHA1 key "12345678901234567890", 8-digit codes.
    private static final byte[] RFC_KEY = "12345678901234567890".getBytes(StandardCharsets.US_ASCII);
    // The same key in base32, as an authenticator app's QR secret would hold it.
    private static final String RFC_KEY_BASE32 = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ";

    @Test
    void matchesTheRfc6238TestVectors() {
        assertThat(Totp.code(RFC_KEY, 59L / 30, 8)).isEqualTo("94287082");
        assertThat(Totp.code(RFC_KEY, 1111111109L / 30, 8)).isEqualTo("07081804");
        assertThat(Totp.code(RFC_KEY, 1234567890L / 30, 8)).isEqualTo("89005924");
        assertThat(Totp.code(RFC_KEY, 20000000000L / 30, 8)).isEqualTo("65353130");
    }

    @Test
    void sixDigitCodesFromABase32Secret() {
        assertThat(Totp.at(RFC_KEY_BASE32, 59)).isEqualTo("287082");
        assertThat(Totp.at(RFC_KEY_BASE32, 1111111109)).isEqualTo("081804");
        // Spaces, lower case and padding, as people paste them, give the same code.
        assertThat(Totp.at("gezd gnbv gy3t qojq gezd gnbv gy3t qojq==", 59)).isEqualTo("287082");
    }

    @Test
    void rejectsSomethingThatIsNotABase32Secret() {
        assertThat(Totp.isValidSecret(RFC_KEY_BASE32)).isTrue();
        assertThat(Totp.isValidSecret("not-a-secret-1")).isFalse();
        assertThat(Totp.isValidSecret("ABC")).isFalse();
        assertThat(Totp.isValidSecret("")).isFalse();
        assertThatThrownBy(() -> Totp.at("0189", 0)).isInstanceOf(IllegalArgumentException.class);
    }
}
