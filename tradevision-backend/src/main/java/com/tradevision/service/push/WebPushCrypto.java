package com.tradevision.service.push;

import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.*;
import java.util.Arrays;
import java.util.Base64;

/**
 * The Web Push message encryption and sender authentication, with only the JDK's own crypto:
 * <ul>
 *   <li>RFC 8291 + RFC 8188 ("aes128gcm"): the payload is encrypted to the browser's P-256 key
 *       with a fresh key pair per message, ECDH, HKDF-SHA256 and AES-128-GCM.</li>
 *   <li>RFC 8292 (VAPID): each request carries an ES256-signed token naming the push service's
 *       origin, so the push service knows it comes from this server's key.</li>
 * </ul>
 */
public final class WebPushCrypto {

    private WebPushCrypto() {}

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder B64URL = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder B64URL_DEC = Base64.getUrlDecoder();
    /** The record size written in the header. One record holds the whole message (well under 4 KB). */
    private static final int RECORD_SIZE = 4096;
    /** The most plaintext one record carries: record size less the GCM tag and the padding delimiter. */
    public static final int MAX_PLAINTEXT = RECORD_SIZE - 16 - 1;

    public static String b64url(byte[] b) { return B64URL.encodeToString(b); }

    /** Base64url (with or without padding) or standard base64, as browsers hand keys over. */
    public static byte[] fromB64(String s) {
        String t = s.trim().replace('+', '-').replace('/', '_').replace("=", "");
        return B64URL_DEC.decode(t);
    }

    public static KeyPair newKeyPair() {
        try {
            KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
            g.initialize(new ECGenParameterSpec("secp256r1"), RANDOM);
            return g.generateKeyPair();
        } catch (GeneralSecurityException e) { throw new IllegalStateException(e); }
    }

    private static volatile ECParameterSpec p256;

    private static ECParameterSpec p256() {
        if (p256 == null) p256 = ((ECPublicKey) newKeyPair().getPublic()).getParams();
        return p256;
    }

    /** A P-256 public key as the 65-byte uncompressed point (0x04 || X || Y). */
    public static byte[] rawPublicKey(ECPublicKey key) {
        byte[] x = fixed32(key.getW().getAffineX()), y = fixed32(key.getW().getAffineY());
        byte[] out = new byte[65];
        out[0] = 0x04;
        System.arraycopy(x, 0, out, 1, 32);
        System.arraycopy(y, 0, out, 33, 32);
        return out;
    }

    public static ECPublicKey publicKeyFromRaw(byte[] raw) {
        if (raw == null || raw.length != 65 || raw[0] != 0x04) throw new IllegalArgumentException("Not an uncompressed P-256 point");
        try {
            ECPoint w = new ECPoint(new BigInteger(1, Arrays.copyOfRange(raw, 1, 33)), new BigInteger(1, Arrays.copyOfRange(raw, 33, 65)));
            return (ECPublicKey) KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(w, p256()));
        } catch (GeneralSecurityException e) { throw new IllegalArgumentException("Not a valid P-256 key", e); }
    }

    public static ECPrivateKey privateKeyFromPkcs8(byte[] der) {
        try { return (ECPrivateKey) KeyFactory.getInstance("EC").generatePrivate(new PKCS8EncodedKeySpec(der)); }
        catch (GeneralSecurityException e) { throw new IllegalStateException("Stored push key is damaged", e); }
    }

    /**
     * The aes128gcm body for one message: salt, record size, the sender's one-time public key,
     * then the encrypted payload. {@code uaPublic} and {@code authSecret} are the subscription's
     * p256dh and auth values.
     */
    public static byte[] encrypt(byte[] plaintext, byte[] uaPublic, byte[] authSecret) {
        return encrypt(plaintext, uaPublic, authSecret, newKeyPair(), randomBytes(16));
    }

    /** With a given sender key pair and salt, for tests. */
    static byte[] encrypt(byte[] plaintext, byte[] uaPublic, byte[] authSecret, KeyPair asKeys, byte[] salt) {
        if (plaintext.length > MAX_PLAINTEXT) throw new IllegalArgumentException("Push message too long");
        try {
            byte[] asPublic = rawPublicKey((ECPublicKey) asKeys.getPublic());
            byte[] ecdhSecret = ecdh(asKeys.getPrivate(), publicKeyFromRaw(uaPublic));

            byte[] keyInfo = concat("WebPush: info\0".getBytes(StandardCharsets.US_ASCII), uaPublic, asPublic);
            byte[] ikm = hkdf(authSecret, ecdhSecret, keyInfo, 32);
            byte[] cek = hkdf(salt, ikm, "Content-Encoding: aes128gcm\0".getBytes(StandardCharsets.US_ASCII), 16);
            byte[] nonce = hkdf(salt, ikm, "Content-Encoding: nonce\0".getBytes(StandardCharsets.US_ASCII), 12);

            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(cek, "AES"), new GCMParameterSpec(128, nonce));
            // 0x02: the padding delimiter of the last (and only) record.
            byte[] sealed = c.doFinal(concat(plaintext, new byte[] { 0x02 }));

            ByteBuffer header = ByteBuffer.allocate(16 + 4 + 1 + asPublic.length);
            header.put(salt).putInt(RECORD_SIZE).put((byte) asPublic.length).put(asPublic);
            return concat(header.array(), sealed);
        } catch (GeneralSecurityException e) { throw new IllegalStateException("Push encryption failed", e); }
    }

    static byte[] ecdh(PrivateKey mine, PublicKey theirs) throws GeneralSecurityException {
        KeyAgreement ka = KeyAgreement.getInstance("ECDH");
        ka.init(mine);
        ka.doPhase(theirs, true);
        return ka.generateSecret();
    }

    /**
     * The Authorization header value: "vapid t=&lt;ES256 JWT&gt;, k=&lt;public key&gt;". The token is for
     * the endpoint's origin and lasts 12 hours (RFC 8292 allows up to 24).
     */
    public static String vapidAuthorization(String endpoint, ECPrivateKey privateKey, byte[] rawPublic, String subject, long nowSec) {
        URI u = URI.create(endpoint);
        String aud = u.getScheme() + "://" + u.getHost() + (u.getPort() > 0 ? ":" + u.getPort() : "");
        String header = b64url("{\"typ\":\"JWT\",\"alg\":\"ES256\"}".getBytes(StandardCharsets.UTF_8));
        String claims = b64url(("{\"aud\":\"" + aud + "\",\"exp\":" + (nowSec + 12 * 3600) + ",\"sub\":\"" + subject + "\"}")
            .getBytes(StandardCharsets.UTF_8));
        try {
            Signature s = Signature.getInstance("SHA256withECDSAinP1363Format");
            s.initSign(privateKey);
            s.update((header + "." + claims).getBytes(StandardCharsets.US_ASCII));
            return "vapid t=" + header + "." + claims + "." + b64url(s.sign()) + ", k=" + b64url(rawPublic);
        } catch (GeneralSecurityException e) { throw new IllegalStateException("VAPID signing failed", e); }
    }

    /** HKDF-SHA256 extract-and-expand, for at most 32 bytes of output (one block). */
    static byte[] hkdf(byte[] salt, byte[] ikm, byte[] info, int length) throws GeneralSecurityException {
        byte[] prk = hmac(salt, ikm);
        return Arrays.copyOf(hmac(prk, concat(info, new byte[] { 0x01 })), length);
    }

    private static byte[] hmac(byte[] key, byte[] data) throws GeneralSecurityException {
        Mac m = Mac.getInstance("HmacSHA256");
        m.init(new SecretKeySpec(key, "HmacSHA256"));
        return m.doFinal(data);
    }

    private static byte[] fixed32(BigInteger v) {
        byte[] b = v.toByteArray();
        if (b.length == 32) return b;
        byte[] out = new byte[32];
        if (b.length > 32) System.arraycopy(b, b.length - 32, out, 0, 32);
        else System.arraycopy(b, 0, out, 32 - b.length, b.length);
        return out;
    }

    static byte[] randomBytes(int n) { byte[] b = new byte[n]; RANDOM.nextBytes(b); return b; }

    static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) out.writeBytes(p);
        return out.toByteArray();
    }
}
