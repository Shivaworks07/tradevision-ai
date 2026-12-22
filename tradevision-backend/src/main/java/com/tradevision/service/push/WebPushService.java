package com.tradevision.service.push;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tradevision.model.PushSubscription;
import com.tradevision.model.PushVapidKey;
import com.tradevision.repository.PushSubscriptionRepository;
import com.tradevision.repository.PushVapidKeyRepository;
import com.tradevision.service.CredentialEncryptionService;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Alerts that reach a phone or computer while the app is closed: the browser subscribes with this
 * server's VAPID public key, and each alert is encrypted to that browser and posted to its push
 * service. Delivery is best effort and never blocks the caller (a price check, an incident):
 * sends run on their own small pool, and a failure is logged, not thrown.
 *
 * <p>The endpoint a browser hands over is user-supplied, so it is only ever posted to when it is an
 * https URL on a known browser push service (Google, Mozilla, Apple, Microsoft); anything else is
 * refused at subscribe time, which keeps this from being a way to make the server call other hosts.
 */
@Service
public class WebPushService {

    private static final Logger log = LoggerFactory.getLogger(WebPushService.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String KEY_CONTEXT = "push-vapid-key";
    /** More devices than this per account replace the oldest. */
    static final int MAX_DEVICES_PER_USER = 10;

    /** The push services of Chrome/Edge/Opera/Samsung (FCM), Firefox, Safari and Windows. */
    private static final List<String> PUSH_HOSTS = List.of(
        "fcm.googleapis.com", "updates.push.services.mozilla.com", "push.services.mozilla.com",
        "web.push.apple.com", ".push.apple.com", ".notify.windows.com");

    private final PushSubscriptionRepository subscriptions;
    private final PushVapidKeyRepository keys;
    private final CredentialEncryptionService encryption;
    private final String subject;
    private final HttpClient http = HttpClient.newBuilder()
        .followRedirects(HttpClient.Redirect.NEVER)
        .connectTimeout(Duration.ofSeconds(10))
        .build();
    private final ExecutorService pool = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "web-push");
        t.setDaemon(true);
        return t;
    });

    private volatile ECPrivateKey privateKey;
    private volatile byte[] publicKey;

    public WebPushService(PushSubscriptionRepository subscriptions, PushVapidKeyRepository keys,
                          CredentialEncryptionService encryption,
                          @Value("${app.push.subject:https://tradevision360.in}") String subject) {
        this.subscriptions = subscriptions;
        this.keys = keys;
        this.encryption = encryption;
        this.subject = subject;
    }

    @PreDestroy
    void shutdown() { pool.shutdownNow(); }

    /** The VAPID public key browsers subscribe with, base64url. Made and stored on first use. */
    public String publicKey() {
        loadKeys();
        return WebPushCrypto.b64url(publicKey);
    }

    private synchronized void loadKeys() {
        if (publicKey != null) return;
        PushVapidKey stored = keys.findById(PushVapidKey.ID).orElseGet(this::createKeys);
        publicKey = WebPushCrypto.fromB64(stored.getPublicKey());
        privateKey = WebPushCrypto.privateKeyFromPkcs8(
            Base64.getDecoder().decode(encryption.decrypt(stored.getPrivateKeyEncrypted(), KEY_CONTEXT)));
    }

    private PushVapidKey createKeys() {
        KeyPair kp = WebPushCrypto.newKeyPair();
        PushVapidKey k = new PushVapidKey();
        k.setId(PushVapidKey.ID);
        k.setPublicKey(WebPushCrypto.b64url(WebPushCrypto.rawPublicKey((ECPublicKey) kp.getPublic())));
        k.setPrivateKeyEncrypted(encryption.encrypt(Base64.getEncoder().encodeToString(kp.getPrivate().getEncoded()), KEY_CONTEXT));
        k.setCreatedAt(Instant.now());
        try {
            // insert, not save: a second server starting at the same time must not overwrite the first's key.
            return keys.insert(k);
        } catch (DuplicateKeyException e) {
            return keys.findById(PushVapidKey.ID).orElseThrow();
        }
    }

    /** True for an https URL on a known browser push service. */
    static boolean isPushServiceUrl(String endpoint) {
        if (endpoint == null || endpoint.length() > 1024) return false;
        try {
            URI u = URI.create(endpoint);
            if (!"https".equals(u.getScheme()) || u.getHost() == null || u.getUserInfo() != null) return false;
            if (u.getPort() != -1 && u.getPort() != 443) return false;
            String host = u.getHost().toLowerCase(Locale.ROOT);
            return PUSH_HOSTS.stream().anyMatch(h -> h.startsWith(".") ? host.endsWith(h) : host.equals(h));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /** Saves (or moves to this user) a browser's subscription. */
    public void subscribe(String userId, String endpoint, String p256dh, String auth, String device) {
        if (!isPushServiceUrl(endpoint)) throw new IllegalArgumentException("This browser's push service isn't supported.");
        byte[] key, secret;
        try {
            key = WebPushCrypto.fromB64(p256dh);
            secret = WebPushCrypto.fromB64(auth);
            WebPushCrypto.publicKeyFromRaw(key);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("The browser sent an invalid push key.");
        }
        if (secret.length != 16) throw new IllegalArgumentException("The browser sent an invalid push key.");

        PushSubscription s = subscriptions.findByEndpoint(endpoint).orElseGet(PushSubscription::new);
        if (s.getId() == null) s.setCreatedAt(Instant.now());
        s.setUserId(userId);
        s.setEndpoint(endpoint);
        s.setP256dh(WebPushCrypto.b64url(key));
        s.setAuth(WebPushCrypto.b64url(secret));
        s.setDevice(device == null ? null : device.substring(0, Math.min(60, device.length())));
        subscriptions.save(s);

        List<PushSubscription> mine = new ArrayList<>(subscriptions.findByUserId(userId));
        if (mine.size() > MAX_DEVICES_PER_USER) {
            mine.sort(Comparator.comparing(PushSubscription::getCreatedAt, Comparator.nullsFirst(Comparator.naturalOrder())));
            mine.subList(0, mine.size() - MAX_DEVICES_PER_USER).forEach(subscriptions::delete);
        }
    }

    /** Removes this browser's subscription, if it is the user's own. */
    public void unsubscribe(String userId, String endpoint) {
        subscriptions.findByEndpoint(endpoint).filter(s -> userId.equals(s.getUserId())).ifPresent(subscriptions::delete);
    }

    public long deviceCount(String userId) { return subscriptions.countByUserId(userId); }

    /**
     * Sends one alert to every device of a user, in the background. {@code url} is the app page a
     * tap opens; {@code tag} makes a newer alert replace an older one with the same tag.
     */
    public void sendToUser(String userId, String title, String body, String url, String tag) {
        if (userId == null) return;
        List<PushSubscription> devices = subscriptions.findByUserId(userId);
        if (devices.isEmpty()) return;
        byte[] payload = payload(title, body, url, tag);
        for (PushSubscription d : devices) pool.submit(() -> deliver(d, payload));
    }

    /** Sends to every device now and returns how many accepted it; for the "send a test" button. */
    public int sendToUserNow(String userId, String title, String body, String url, String tag) {
        byte[] payload = payload(title, body, url, tag);
        int ok = 0;
        for (PushSubscription d : subscriptions.findByUserId(userId)) if (deliver(d, payload)) ok++;
        return ok;
    }

    static byte[] payload(String title, String body, String url, String tag) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("title", cut(title, 120));
        m.put("body", cut(body, 400));
        m.put("url", url != null && url.startsWith("/") && !url.startsWith("//") ? url : "/app");
        if (tag != null) m.put("tag", cut(tag, 64));
        try { return JSON.writeValueAsBytes(m); } catch (Exception e) { throw new IllegalStateException(e); }
    }

    private static String cut(String s, int n) { return s == null ? "" : s.length() <= n ? s : s.substring(0, n - 1) + "…"; }

    boolean deliver(PushSubscription d, byte[] payload) {
        if (!isPushServiceUrl(d.getEndpoint())) { subscriptions.delete(d); return false; }
        try {
            loadKeys();
            byte[] body = WebPushCrypto.encrypt(payload, WebPushCrypto.fromB64(d.getP256dh()), WebPushCrypto.fromB64(d.getAuth()));
            HttpRequest req = HttpRequest.newBuilder(URI.create(d.getEndpoint()))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/octet-stream")
                .header("Content-Encoding", "aes128gcm")
                .header("TTL", "86400")
                .header("Urgency", "high")
                .header("Authorization", WebPushCrypto.vapidAuthorization(d.getEndpoint(), privateKey, publicKey, subject, Instant.now().getEpochSecond()))
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            int code = resp.statusCode();
            if (code >= 200 && code < 300) {
                d.setLastSentAt(Instant.now());
                subscriptions.save(d);
                return true;
            }
            if (code == 404 || code == 410) {
                // The browser unsubscribed or the subscription expired: it will never work again.
                subscriptions.delete(d);
                log.info("[PUSH] Removed an expired subscription for user {}", d.getUserId());
            } else {
                log.warn("[PUSH] Push service answered {} for user {}", code, d.getUserId());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.warn("[PUSH] Send failed for user {}: {}", d.getUserId(), e.getMessage());
        }
        return false;
    }
}
