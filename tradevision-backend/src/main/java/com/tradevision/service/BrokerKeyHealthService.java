package com.tradevision.service;

import com.tradevision.model.BrokerCredential;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Notices when the exchange refuses a connection's key outright, so the owner finds out: the key
 * was deleted or reset (Binance resets testnet keys), it only allows other IP addresses, or it
 * lacks a permission. Until now this only showed in the server log, while that connection stayed
 * paused and health stayed DOWN.
 *
 * The problem is saved on the credential (shown on Bot connection) and raised once as a critical
 * incident, which emails the owner and posts to their alert webhook. It clears by itself as soon
 * as the key works again. Network errors and rate limits are not key problems and are ignored.
 */
@Service
@RequiredArgsConstructor
public class BrokerKeyHealthService {

    private static final Logger log = LoggerFactory.getLogger(BrokerKeyHealthService.class);
    static final String INCIDENT_TYPE = "BROKER_KEY_REJECTED";
    // Binance's codes for a key it won't accept: -2015 invalid key, IP or permissions; -2014 bad
    // key format; -2008 unknown key id; -1022 signature doesn't match (the secret changed).
    private static final Pattern REJECTED = Pattern.compile("Binance error (-2015|-2014|-2008|-1022)\\b");

    private final MongoTemplate mongoTemplate;
    private final IncidentService incidentService;

    /** The reason in plain words when the exchange refused the key itself; null for any other failure. */
    static String keyRejectedReason(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
            Matcher m = t.getMessage() == null ? null : REJECTED.matcher(t.getMessage());
            if (m != null && m.find()) {
                return switch (m.group(1)) {
                    case "-1022" -> "Binance rejected the key's signature: the secret saved here no longer matches this key.";
                    case "-2014", "-2008" -> "Binance doesn't recognise this API key: it may have been deleted or reset.";
                    default -> "Binance refused this API key: it may have been deleted or reset, it may only allow "
                        + "certain IP addresses, or it may be missing a permission.";
                };
            }
        }
        return null;
    }

    public void reconcileFailed(BrokerCredential credential, Exception e) {
        try {
            String reason = keyRejectedReason(e);
            if (reason == null || credential.getKeyProblemSince() != null) return; // not a key problem, or the owner was already told
            Instant now = Instant.now();
            // Only the first instance to flag it raises the incident.
            var result = mongoTemplate.updateFirst(
                Query.query(Criteria.where("_id").is(credential.getId()).and("keyProblemSince").is(null)),
                new Update().set("keyProblem", reason).set("keyProblemSince", now), BrokerCredential.class);
            if (result.getModifiedCount() == 0) return;
            credential.setKeyProblem(reason);
            credential.setKeyProblemSince(now);
            incidentService.raiseCritical(credential.getUserId(), credential.getId(), null, null, null, INCIDENT_TYPE,
                "Your " + credential.getBroker() + " " + credential.getMode() + " connection (key ending "
                    + credential.getKeyHint() + ") has stopped working. " + reason
                    + " The bot can't check or trade on this connection until it's fixed. On Bot connection, connect a new key or remove this one.");
        } catch (Exception ex) {
            log.warn("Could not record the key problem for credential {}: {}", credential.getId(), ex.getMessage());
        }
    }

    public void reconcileSucceeded(BrokerCredential credential) {
        if (credential.getKeyProblemSince() == null) return;
        try {
            mongoTemplate.updateFirst(Query.query(Criteria.where("_id").is(credential.getId())),
                new Update().unset("keyProblem").unset("keyProblemSince"), BrokerCredential.class);
            credential.setKeyProblem(null);
            credential.setKeyProblemSince(null);
            mongoTemplate.updateMulti(Query.query(Criteria.where("credentialId").is(credential.getId())
                    .and("type").is(INCIDENT_TYPE).and("resolvedAt").is(null)),
                new Update().set("resolvedAt", java.time.LocalDateTime.now()).set("resolution", "The key works again."),
                com.tradevision.model.TradingIncident.class);
            log.info("Credential {} works again: cleared its key problem.", credential.getId());
        } catch (Exception ex) {
            log.warn("Could not clear the key problem for credential {}: {}", credential.getId(), ex.getMessage());
        }
    }
}
