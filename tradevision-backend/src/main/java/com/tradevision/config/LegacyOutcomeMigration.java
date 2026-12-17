package com.tradevision.config;

import com.tradevision.model.TradeCallRecord;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.List;

/**
 * Real trades used to be stored with their close reason as the result, which no statistic counts.
 * Rewrites those rows once; on later starts the query finds nothing.
 */
@Component
@RequiredArgsConstructor
public class LegacyOutcomeMigration implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(LegacyOutcomeMigration.class);

    private final MongoTemplate mongoTemplate;

    @Override
    public void run(ApplicationArguments args) {
        try {
            List<TradeCallRecord> calls = mongoTemplate.find(new Query(Criteria.where("outcome.result")
                .in("TAKE_PROFIT", "STOP_LOSS", "EMERGENCY_FLATTEN")), TradeCallRecord.class);
            for (TradeCallRecord call : calls) {
                String reason = call.getOutcome().getResult();
                mongoTemplate.updateFirst(new Query(Criteria.where("id").is(call.getId()).and("outcome.result").is(reason)),
                    new Update().set("outcome.result", resultFor(reason, call.getOutcome().getPnlPct()))
                        .set("outcome.closeReason", reason),
                    TradeCallRecord.class);
            }
            if (!calls.isEmpty()) log.info("Recorded win/loss for {} earlier real trade(s).", calls.size());
        } catch (Exception e) {
            log.warn("Could not update earlier trade outcomes (will retry on next start): {}", e.getMessage());
        }
    }

    static String resultFor(String closeReason, Double pnlPct) {
        if (pnlPct != null) return com.tradevision.model.TradeOutcome.resultForPnl(BigDecimal.valueOf(pnlPct));
        return switch (closeReason) {
            case "TAKE_PROFIT" -> "HIT_T1";
            case "STOP_LOSS" -> "HIT_SL";
            default -> "UNKNOWN";
        };
    }
}
