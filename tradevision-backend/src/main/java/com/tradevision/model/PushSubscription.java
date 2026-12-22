package com.tradevision.model;

import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;

/** One browser or installed app that asked for alerts while the app is closed (Web Push). */
@Data
@NoArgsConstructor
@Document(collection = "push_subscriptions")
public class PushSubscription {
    @Id private String id;
    @Indexed private String userId;
    /** The push service URL the browser gave; unique per browser profile. */
    @Indexed(unique = true) private String endpoint;
    /** The browser's P-256 public key and auth secret, base64url, as PushSubscription.toJSON() gives them. */
    private String p256dh;
    private String auth;
    /** A short description of the device ("Chrome on Android"), so the user can tell them apart. */
    private String device;
    private Instant createdAt;
    private Instant lastSentAt;
}
