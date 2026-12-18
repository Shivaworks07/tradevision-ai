package com.tradevision.util;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.util.Locale;

/**
 * Time-based one-time passwords (RFC 6238: HMAC-SHA1, 30-second steps, 6 digits), the codes an
 * authenticator app shows. Angel One's SmartAPI login takes one, so the stock bot can sign in
 * each morning without a person typing the code.
 */
public final class Totp {

    private static final String BASE32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";

    private Totp() {}

    /** The code for the current 30-second window. */
    public static String now(String base32Secret) {
        return at(base32Secret, System.currentTimeMillis() / 1000);
    }

    /** The code for the 30-second window containing {@code epochSeconds}. */
    public static String at(String base32Secret, long epochSeconds) {
        return code(decodeBase32(base32Secret), epochSeconds / 30, 6);
    }

    static String code(byte[] key, long counter, int digits) {
        try {
            Mac mac = Mac.getInstance("HmacSHA1");
            mac.init(new SecretKeySpec(key, "HmacSHA1"));
            byte[] hash = mac.doFinal(ByteBuffer.allocate(8).putLong(counter).array());
            int offset = hash[hash.length - 1] & 0x0f;
            int binary = ((hash[offset] & 0x7f) << 24) | ((hash[offset + 1] & 0xff) << 16)
                | ((hash[offset + 2] & 0xff) << 8) | (hash[offset + 3] & 0xff);
            int mod = (int) Math.pow(10, digits);
            return String.format("%0" + digits + "d", binary % mod);
        } catch (Exception e) {
            throw new IllegalStateException("Could not compute the one-time code", e);
        }
    }

    /** True when the text is a usable base32 secret (letters A-Z and digits 2-7, spaces and '=' ignored). */
    public static boolean isValidSecret(String secret) {
        try {
            return decodeBase32(secret).length >= 10;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    static byte[] decodeBase32(String secret) {
        if (secret == null) throw new IllegalArgumentException("Missing secret");
        String s = secret.replace(" ", "").replace("=", "").toUpperCase(Locale.ROOT);
        if (s.isEmpty()) throw new IllegalArgumentException("Missing secret");
        ByteBuffer out = ByteBuffer.allocate(s.length() * 5 / 8);
        int buffer = 0, bits = 0;
        for (char c : s.toCharArray()) {
            int v = BASE32.indexOf(c);
            if (v < 0) throw new IllegalArgumentException("Not a base32 secret");
            buffer = (buffer << 5) | v;
            bits += 5;
            if (bits >= 8) {
                out.put((byte) ((buffer >> (bits - 8)) & 0xff));
                bits -= 8;
            }
        }
        byte[] result = new byte[out.position()];
        out.flip();
        out.get(result);
        return result;
    }
}
