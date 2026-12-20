package com.tradevision.service;

import com.tradevision.model.ExecutionContext;
import com.tradevision.model.TradeCallRecord;
import com.tradevision.repository.ExecutionContextRepository;
import com.tradevision.repository.TradeCallRepository;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class BotDecisionServiceTest {

    private static ExecutionContext ctx(String signalId, String status, String reason, int minutesAgo) {
        ExecutionContext c = new ExecutionContext();
        c.setExecutionId(signalId + status + minutesAgo);
        c.setSignalId(signalId);
        c.setCredentialId("cred");
        c.setUserId("u1");
        c.setStatus(status);
        c.setTerminalReason(reason);
        c.setUpdatedAt(LocalDateTime.of(2026, 12, 21, 10, 0).minusMinutes(minutesAgo));
        return c;
    }

    private static TradeCallRecord call(String id, String symbol) {
        TradeCallRecord r = new TradeCallRecord();
        r.setId(id);
        r.setSymbol(symbol);
        return r;
    }

    @Test
    void putsEachOutcomeInPlainWordsOncePerCoinNewestFirst() {
        ExecutionContextRepository contexts = mock(ExecutionContextRepository.class);
        TradeCallRepository calls = mock(TradeCallRepository.class);
        when(contexts.findTop200ByCredentialIdAndUserIdOrderByCreatedAtDesc("cred", "u1")).thenReturn(List.of(
            ctx("s1", "REJECTED_MIN_CONFIDENCE", "Server-computed confidence 52.0 is below the effective minimum 60%.", 1),
            ctx("s2", "REJECTED_RISK_ENGINE", "Daily loss limit reached.", 2),
            ctx("s3", "STARTED", null, 3),
            ctx("s4", "PROTECTED", null, 4),
            ctx("s5", "REJECTED_MIN_CONFIDENCE", "Server-computed confidence 50 is below the effective minimum 60%.", 5)));
        when(calls.findAllById(any())).thenReturn(List.of(call("s1", "BTCUSDT"), call("s2", "ETHUSDT"),
            call("s3", "SOLUSDT"), call("s4", "BNBUSDT"), call("s5", "BTCUSDT")));

        var out = new BotDecisionService(contexts, calls).recent("u1", "cred", 10);

        assertThat(out).extracting(BotDecisionService.Decision::symbol, BotDecisionService.Decision::level, BotDecisionService.Decision::text)
            .containsExactly(
                tuple("BTCUSDT", "SKIP", "Confidence 52% is under your minimum 60%."),
                tuple("ETHUSDT", "BLOCK", "Risk check: Daily loss limit reached."),
                tuple("BNBUSDT", "TRADE", "Bought; the stop-loss and target are set."));
    }

    @Test
    void marksLimitsAndSafetyChecksAsBlocksAndKeepsUnknownReasons() {
        assertThat(BotDecisionService.level("REJECTED_SLOT_CAP_ACCOUNT")).isEqualTo("BLOCK");
        assertThat(BotDecisionService.level("FAILED")).isEqualTo("BLOCK");
        assertThat(BotDecisionService.level("REJECTED_SYMBOL_NOT_ENABLED")).isEqualTo("SKIP");
        assertThat(BotDecisionService.text("REJECTED_SOMETHING_NEW", "Exact reason.")).isEqualTo("Exact reason.");
        // Seen live: XRP at 79% was skipped with no numbers shown.
        assertThat(BotDecisionService.text("REJECTED_CLIENT_PRICE_DEVIATION",
            "Claimed entry price deviates 1.42% from live price (max allowed 1.0%)."))
            .isEqualTo("The price had moved 1.42% from the call; your limit is 1%.");
        assertThat(BotDecisionService.text("REJECTED_SERVER_PRICE_DEVIATION", "something else"))
            .isEqualTo("The price moved too far from the call.");
        assertThat(BotDecisionService.text("REJECTED_NO_TRADE_FILTER", "x".repeat(400))).hasSize(240);
    }
}
