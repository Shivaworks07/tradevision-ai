package com.tradevision.controller;

import com.tradevision.dto.ApiResponse;
import com.tradevision.service.push.WebPushService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/** Alerts while the app is closed: the key to subscribe with, saving and removing this device, and a test alert. */
@RestController
@RequestMapping("/api/push")
@RequiredArgsConstructor
public class PushController {

    private final WebPushService push;

    public record SubscribeRequest(String endpoint, Keys keys, String device) {
        public record Keys(String p256dh, String auth) {}
    }
    public record UnsubscribeRequest(String endpoint) {}

    @GetMapping("/public-key")
    public ResponseEntity<?> publicKey(@AuthenticationPrincipal String userId) {
        return ResponseEntity.ok(ApiResponse.ok("OK", Map.of("publicKey", push.publicKey(), "devices", push.deviceCount(userId))));
    }

    @PostMapping("/subscriptions")
    public ResponseEntity<?> subscribe(@AuthenticationPrincipal String userId, @RequestBody SubscribeRequest req) {
        if (req == null || req.endpoint() == null || req.keys() == null || req.keys().p256dh() == null || req.keys().auth() == null) {
            return ResponseEntity.badRequest().body(ApiResponse.error("The browser didn't send a complete subscription."));
        }
        try {
            push.subscribe(userId, req.endpoint(), req.keys().p256dh(), req.keys().auth(), req.device());
            return ResponseEntity.ok(ApiResponse.ok("Alerts are on for this device.", Map.of("devices", push.deviceCount(userId))));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    @DeleteMapping("/subscriptions")
    public ResponseEntity<?> unsubscribe(@AuthenticationPrincipal String userId, @RequestBody UnsubscribeRequest req) {
        if (req != null && req.endpoint() != null) push.unsubscribe(userId, req.endpoint());
        return ResponseEntity.ok(ApiResponse.ok("Alerts are off for this device.", Map.of("devices", push.deviceCount(userId))));
    }

    @PostMapping("/test")
    public ResponseEntity<?> test(@AuthenticationPrincipal String userId) {
        int sent = push.sendToUserNow(userId, "🔔 TradeVision 360", "Test alert: alerts reach this device even when the app is closed.", "/app/alerts", "test");
        return sent > 0
            ? ResponseEntity.ok(ApiResponse.ok("Test alert sent to " + sent + (sent == 1 ? " device." : " devices."), Map.of("sent", sent)))
            : ResponseEntity.ok(ApiResponse.ok("No device took the test alert. Turn alerts on again on this device.", Map.of("sent", 0)));
    }
}
