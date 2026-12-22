package com.tradevision.service.push;

import org.junit.jupiter.api.Test;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.Signature;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.util.Arrays;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WebPushCryptoTest {

    /** Decrypts an aes128gcm body the way the browser does (RFC 8291 section 3.4, receiver side). */
    private static byte[] decryptAsBrowser(byte[] body, KeyPair ua, byte[] auth) throws Exception {
        ByteBuffer b = ByteBuffer.wrap(body);
        byte[] salt = new byte[16]; b.get(salt);
        int rs = b.getInt();
        int idLen = b.get() & 0xff;
        byte[] asPublic = new byte[idLen]; b.get(asPublic);
        byte[] sealed = new byte[b.remaining()]; b.get(sealed);
        assertThat(rs).isEqualTo(4096);

        byte[] uaPublic = WebPushCrypto.rawPublicKey((ECPublicKey) ua.getPublic());
        byte[] secret = WebPushCrypto.ecdh(ua.getPrivate(), WebPushCrypto.publicKeyFromRaw(asPublic));
        byte[] info = WebPushCrypto.concat("WebPush: info\0".getBytes(StandardCharsets.US_ASCII), uaPublic, asPublic);
        byte[] ikm = WebPushCrypto.hkdf(auth, secret, info, 32);
        byte[] cek = WebPushCrypto.hkdf(salt, ikm, "Content-Encoding: aes128gcm\0".getBytes(StandardCharsets.US_ASCII), 16);
        byte[] nonce = WebPushCrypto.hkdf(salt, ikm, "Content-Encoding: nonce\0".getBytes(StandardCharsets.US_ASCII), 12);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(cek, "AES"), new GCMParameterSpec(128, nonce));
        byte[] padded = c.doFinal(sealed);
        assertThat(padded[padded.length - 1]).as("last-record delimiter").isEqualTo((byte) 0x02);
        return Arrays.copyOf(padded, padded.length - 1);
    }

    @Test
    void encrypt_givesABodyTheBrowserCanDecrypt() throws Exception {
        KeyPair ua = WebPushCrypto.newKeyPair();
        byte[] auth = WebPushCrypto.randomBytes(16);
        byte[] msg = "{\"title\":\"🔔 BTC is above $100,000\",\"body\":\"Now $100,120\"}".getBytes(StandardCharsets.UTF_8);

        byte[] body = WebPushCrypto.encrypt(msg, WebPushCrypto.rawPublicKey((ECPublicKey) ua.getPublic()), auth);

        assertThat(decryptAsBrowser(body, ua, auth)).isEqualTo(msg);
        // Header: 16 salt + 4 record size + 1 key length + 65 key, then ciphertext + 16-byte tag + delimiter.
        assertThat(body.length).isEqualTo(86 + msg.length + 1 + 16);
    }

    @Test
    void encrypt_isFreshEachTime_andAWrongAuthSecretCannotDecrypt() throws Exception {
        KeyPair ua = WebPushCrypto.newKeyPair();
        byte[] uaPub = WebPushCrypto.rawPublicKey((ECPublicKey) ua.getPublic());
        byte[] auth = WebPushCrypto.randomBytes(16);
        byte[] msg = "hello".getBytes(StandardCharsets.UTF_8);
        byte[] a = WebPushCrypto.encrypt(msg, uaPub, auth), b = WebPushCrypto.encrypt(msg, uaPub, auth);
        assertThat(a).isNotEqualTo(b);
        assertThatThrownBy(() -> decryptAsBrowser(a, ua, WebPushCrypto.randomBytes(16))).isInstanceOf(javax.crypto.AEADBadTagException.class);
    }

    @Test
    void encrypt_refusesAMessageTooLongForOneRecord() {
        KeyPair ua = WebPushCrypto.newKeyPair();
        byte[] uaPub = WebPushCrypto.rawPublicKey((ECPublicKey) ua.getPublic());
        assertThatThrownBy(() -> WebPushCrypto.encrypt(new byte[WebPushCrypto.MAX_PLAINTEXT + 1], uaPub, new byte[16]))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void publicKeys_roundTripThroughTheRawForm_andBadOnesAreRefused() {
        KeyPair kp = WebPushCrypto.newKeyPair();
        byte[] raw = WebPushCrypto.rawPublicKey((ECPublicKey) kp.getPublic());
        assertThat(raw).hasSize(65);
        assertThat(raw[0]).isEqualTo((byte) 4);
        assertThat(WebPushCrypto.publicKeyFromRaw(raw).getW()).isEqualTo(((ECPublicKey) kp.getPublic()).getW());
        assertThat(WebPushCrypto.fromB64(WebPushCrypto.b64url(raw) + "=")).isEqualTo(raw);
        assertThatThrownBy(() -> WebPushCrypto.publicKeyFromRaw(new byte[65])).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> WebPushCrypto.publicKeyFromRaw(new byte[33])).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void vapidAuthorization_isAnEs256TokenForThePushServiceOrigin() throws Exception {
        KeyPair server = WebPushCrypto.newKeyPair();
        byte[] pub = WebPushCrypto.rawPublicKey((ECPublicKey) server.getPublic());
        String h = WebPushCrypto.vapidAuthorization("https://fcm.googleapis.com/fcm/send/abc123", (ECPrivateKey) server.getPrivate(),
            pub, "https://tradevision360.in", 1_800_000_000L);

        assertThat(h).startsWith("vapid t=").endsWith(", k=" + WebPushCrypto.b64url(pub));
        String jwt = h.substring("vapid t=".length(), h.indexOf(", k="));
        String[] parts = jwt.split("\\.");
        assertThat(parts).hasSize(3);
        String claims = new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8);
        assertThat(claims).contains("\"aud\":\"https://fcm.googleapis.com\"").contains("\"exp\":" + (1_800_000_000L + 43_200))
            .contains("\"sub\":\"https://tradevision360.in\"");
        Signature v = Signature.getInstance("SHA256withECDSAinP1363Format");
        v.initVerify(server.getPublic());
        v.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
        assertThat(v.verify(Base64.getUrlDecoder().decode(parts[2]))).isTrue();
    }

    private static KeyPair keyPair(String privB64, String pubB64) throws Exception {
        ECPublicKey pub = WebPushCrypto.publicKeyFromRaw(WebPushCrypto.fromB64(pubB64));
        java.security.spec.ECPrivateKeySpec spec = new java.security.spec.ECPrivateKeySpec(
            new java.math.BigInteger(1, WebPushCrypto.fromB64(privB64)), pub.getParams());
        return new KeyPair(pub, java.security.KeyFactory.getInstance("EC").generatePrivate(spec));
    }

    @Test
    void encrypt_matchesTheRfc8291Example() throws Exception {
        // RFC 8291 Appendix A.
        KeyPair as = keyPair("yfWPiYE-n46HLnH0KqZOF1fJJU3MYrct3AELtAQ-oRw",
            "BP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27mlmlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A8");
        byte[] uaPublic = WebPushCrypto.fromB64("BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4");
        byte[] body = WebPushCrypto.encrypt("When I grow up, I want to be a watermelon".getBytes(StandardCharsets.US_ASCII),
            uaPublic, WebPushCrypto.fromB64("BTBZMqHH6r4Tts7J_aSIgg"), as, WebPushCrypto.fromB64("DGv6ra1nlYgDCS1FRnbzlw"));
        assertThat(WebPushCrypto.b64url(body)).isEqualTo(
            "DGv6ra1nlYgDCS1FRnbzlwAAEABBBP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27mlmlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A_"
            + "yl95bQpu6cVPTpK4Mqgkf1CXztLVBSt2Ks3oZwbuwXPXLWyouBWLVWGNWQexSgSxsj_Qulcy4a-fN");
    }
}
