package com.tradevision.model;

import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;

/**
 * This server's own Web Push (VAPID) key pair, made once on first use. Browsers subscribe to the
 * public key, so it must stay the same; the private key is kept encrypted with the credential key.
 */
@Data
@NoArgsConstructor
@Document(collection = "push_keys")
public class PushVapidKey {
    public static final String ID = "vapid";
    @Id private String id;
    /** The 65-byte uncompressed P-256 point, base64url. */
    private String publicKey;
    /** PKCS#8 private key, base64, encrypted by CredentialEncryptionService. */
    private String privateKeyEncrypted;
    private Instant createdAt;
}
