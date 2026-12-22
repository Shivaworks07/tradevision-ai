package com.tradevision.service.push;

import com.tradevision.model.PushSubscription;
import com.tradevision.repository.PushSubscriptionRepository;
import com.tradevision.repository.PushVapidKeyRepository;
import com.tradevision.service.CredentialEncryptionService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.interfaces.ECPublicKey;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class WebPushServiceTest {

    private final PushSubscriptionRepository subs = mock(PushSubscriptionRepository.class);
    private final WebPushService svc = new WebPushService(subs, mock(PushVapidKeyRepository.class), mock(CredentialEncryptionService.class), "https://tradevision360.in");

    private static String browserKey() {
        KeyPair kp = WebPushCrypto.newKeyPair();
        return WebPushCrypto.b64url(WebPushCrypto.rawPublicKey((ECPublicKey) kp.getPublic()));
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource({
        "https://fcm.googleapis.com/fcm/send/abc:APA91b, true",
        "https://updates.push.services.mozilla.com/wpush/v2/gAAAA, true",
        "https://web.push.apple.com/QGuQyavXutnMH, true",
        "https://wns2-par02p.notify.windows.com/w/?token=AwYAAA, true",
        "http://fcm.googleapis.com/fcm/send/abc, false",
        "https://fcm.googleapis.com:8443/fcm/send/abc, false",
        "https://evil.example.com/fcm.googleapis.com, false",
        "https://fcm.googleapis.com.evil.example.com/x, false",
        "https://user@fcm.googleapis.com/x, false",
        "https://169.254.169.254/latest/meta-data, false",
        "https://localhost:8080/actuator, false",
    })
    void onlyKnownBrowserPushServicesAreAccepted(String url, boolean ok) {
        assertThat(WebPushService.isPushServiceUrl(url)).isEqualTo(ok);
    }

    @Test
    void subscribe_refusesOtherHostsAndBadKeys() {
        String key = browserKey();
        String auth = WebPushCrypto.b64url(new byte[16]);
        assertThatThrownBy(() -> svc.subscribe("u1", "https://internal.example/x", key, auth, "Chrome"))
            .hasMessageContaining("isn't supported");
        assertThatThrownBy(() -> svc.subscribe("u1", "https://fcm.googleapis.com/fcm/send/a", "bm90LWEta2V5", auth, "Chrome"))
            .hasMessageContaining("invalid push key");
        assertThatThrownBy(() -> svc.subscribe("u1", "https://fcm.googleapis.com/fcm/send/a", key, WebPushCrypto.b64url(new byte[8]), "Chrome"))
            .hasMessageContaining("invalid push key");
        verify(subs, never()).save(any());
    }

    @Test
    void subscribe_savesTheDevice_andKeepsAtMostTenPerUser() {
        when(subs.findByEndpoint(any())).thenReturn(Optional.empty());
        List<PushSubscription> existing = new ArrayList<>();
        for (int i = 0; i < 11; i++) {
            PushSubscription s = new PushSubscription();
            s.setId("s" + i);
            s.setUserId("u1");
            s.setCreatedAt(Instant.ofEpochSecond(1_000 + i));
            existing.add(s);
        }
        when(subs.findByUserId("u1")).thenReturn(existing);

        svc.subscribe("u1", "https://fcm.googleapis.com/fcm/send/new", browserKey(), WebPushCrypto.b64url(new byte[16]), "Chrome on Android");

        verify(subs).save(argThat(s -> "u1".equals(s.getUserId()) && s.getEndpoint().endsWith("/new") && "Chrome on Android".equals(s.getDevice())));
        verify(subs).delete(existing.get(0)); // the oldest one goes
        verify(subs, times(1)).delete(any(PushSubscription.class));
    }

    @Test
    void unsubscribe_removesOnlyTheUsersOwnDevice() {
        PushSubscription theirs = new PushSubscription();
        theirs.setUserId("someone-else");
        when(subs.findByEndpoint("https://fcm.googleapis.com/fcm/send/x")).thenReturn(Optional.of(theirs));
        svc.unsubscribe("u1", "https://fcm.googleapis.com/fcm/send/x");
        verify(subs, never()).delete(any(PushSubscription.class));
    }

    @Test
    void payload_keepsTapLinksInsideTheApp() {
        assertThat(new String(WebPushService.payload("t", "b", "/app/crypto?coin=BTC", "x"), StandardCharsets.UTF_8)).contains("\"url\":\"/app/crypto?coin=BTC\"");
        assertThat(new String(WebPushService.payload("t", "b", "https://evil.example", null), StandardCharsets.UTF_8)).contains("\"url\":\"/app\"");
        assertThat(new String(WebPushService.payload("t", "b", "//evil.example", null), StandardCharsets.UTF_8)).contains("\"url\":\"/app\"");
        assertThat(WebPushService.payload("x".repeat(500), "y".repeat(5000), "/app", null).length).isLessThan(WebPushCrypto.MAX_PLAINTEXT);
    }
}
