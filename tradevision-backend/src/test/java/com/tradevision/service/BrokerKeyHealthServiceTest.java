package com.tradevision.service;

import com.mongodb.client.result.UpdateResult;
import com.tradevision.model.BrokerCredential;
import com.tradevision.model.BrokerMode;
import com.tradevision.model.BrokerType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class BrokerKeyHealthServiceTest {

    @Mock MongoTemplate mongoTemplate;
    @Mock IncidentService incidentService;
    @InjectMocks BrokerKeyHealthService service;

    private BrokerCredential credential;

    @BeforeEach
    void setUp() {
        credential = new BrokerCredential();
        credential.setId("cred1");
        credential.setUserId("user1");
        credential.setBroker(BrokerType.BINANCE);
        credential.setMode(BrokerMode.TESTNET);
        credential.setKeyHint("nU3k");
    }

    @Test
    void keyRejectedReason_onlyForKeyRefusals_lookingThroughCauses() {
        assertThat(BrokerKeyHealthService.keyRejectedReason(
            new RuntimeException("Binance error -2015: Invalid API-key, IP, or permissions for action."))).contains("IP addresses");
        assertThat(BrokerKeyHealthService.keyRejectedReason(
            new IllegalStateException("wrapped", new RuntimeException("Binance error -1022: Signature for this request is not valid.")))).contains("secret");
        assertThat(BrokerKeyHealthService.keyRejectedReason(new RuntimeException("Binance error -2014: API-key format invalid."))).contains("deleted");
        assertThat(BrokerKeyHealthService.keyRejectedReason(new RuntimeException("Binance error -1003: Too many requests."))).isNull();
        assertThat(BrokerKeyHealthService.keyRejectedReason(new RuntimeException("I/O error: connection reset"))).isNull();
        assertThat(BrokerKeyHealthService.keyRejectedReason(new RuntimeException((String) null))).isNull();
    }

    @Test
    void refusedKey_savedAndOwnerToldOnce() {
        when(mongoTemplate.updateFirst(any(Query.class), any(Update.class), eq(BrokerCredential.class)))
            .thenReturn(UpdateResult.acknowledged(1, 1L, null));

        service.reconcileFailed(credential, new RuntimeException("Binance error -2015: Invalid API-key, IP, or permissions for action."));
        service.reconcileFailed(credential, new RuntimeException("Binance error -2015: Invalid API-key, IP, or permissions for action."));

        assertThat(credential.getKeyProblem()).contains("refused this API key");
        assertThat(credential.getKeyProblemSince()).isNotNull();
        verify(mongoTemplate, times(1)).updateFirst(any(Query.class), any(Update.class), eq(BrokerCredential.class));
        verify(incidentService, times(1)).raiseCritical(eq("user1"), eq("cred1"), isNull(), isNull(), isNull(),
            eq(BrokerKeyHealthService.INCIDENT_TYPE), argThat(m -> m.contains("key ending nU3k") && m.contains("connect a new key or remove this one")));
    }

    @Test
    void anotherInstanceFlaggedItFirst_noSecondEmail() {
        when(mongoTemplate.updateFirst(any(Query.class), any(Update.class), eq(BrokerCredential.class)))
            .thenReturn(UpdateResult.acknowledged(0, 0L, null));

        service.reconcileFailed(credential, new RuntimeException("Binance error -2015: Invalid API-key, IP, or permissions for action."));

        verifyNoInteractions(incidentService);
    }

    @Test
    void networkFailure_isNotAKeyProblem() {
        service.reconcileFailed(credential, new RuntimeException("I/O error: connection reset"));

        verifyNoInteractions(mongoTemplate, incidentService);
        assertThat(credential.getKeyProblem()).isNull();
    }

    @Test
    void keyWorksAgain_problemCleared() {
        credential.setKeyProblem("refused");
        credential.setKeyProblemSince(Instant.now());

        service.reconcileSucceeded(credential);

        verify(mongoTemplate).updateFirst(any(Query.class), any(Update.class), eq(BrokerCredential.class));
        assertThat(credential.getKeyProblem()).isNull();
        assertThat(credential.getKeyProblemSince()).isNull();
        verify(mongoTemplate).updateMulti(any(Query.class), any(Update.class), eq(com.tradevision.model.TradingIncident.class));
    }

    @Test
    void keyWasFine_nothingWritten() {
        service.reconcileSucceeded(credential);
        verifyNoInteractions(mongoTemplate);
    }
}
