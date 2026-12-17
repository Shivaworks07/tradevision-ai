package com.tradevision.service;

import com.tradevision.model.BrokerMode;
import com.tradevision.model.Position;
import com.tradevision.service.broker.BrokerAdapter;
import com.tradevision.service.broker.dto.OcoOrderResult;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;

/** Places a position's exit orders again, keeping the trailing stop it was opened with and what that stop had gained. */
@Slf4j
final class ProtectionOrders {
    private ProtectionOrders() {}

    /** Remembers the highest price seen for a trailing position. */
    static void recordPeak(MongoTemplate mongo, Position position, BigDecimal price) {
        if (position.getTrailingDeltaBips() == null || price == null) return;
        if (position.getPeakPrice() != null && price.compareTo(position.getPeakPrice()) <= 0) return;
        position.setPeakPrice(price);
        set(mongo, position, "peakPrice", price);
    }

    /**
     * A new trailing stop starts from the current price. If the price has come back from its peak,
     * that would give away what the old trail had gained, so a fixed stop is placed at the old
     * trail's level instead. Below the entry price with nothing gained, or with no current price,
     * the original fixed stop is used.
     */
    static OcoOrderResult place(MongoTemplate mongo, BrokerAdapter adapter, String apiKey, String apiSecret, BrokerMode mode,
                                Position position, BigDecimal takeProfit, BigDecimal stopTrigger, BigDecimal stopLimit,
                                String listClientOrderId) {
        Integer bips = position.getTrailingDeltaBips();
        BigDecimal locked = null;
        if (bips != null && bips > 0) {
            BigDecimal price = currentPrice(adapter, mode, position);
            BigDecimal peak = position.getPeakPrice();
            BigDecimal level = peak == null ? null : peak.multiply(BigDecimal.valueOf(10_000 - bips))
                .divide(BigDecimal.valueOf(10_000), 8, RoundingMode.DOWN);
            if (price != null && level != null && level.compareTo(stopTrigger) > 0
                    && price.compareTo(peak) < 0 && price.compareTo(level) > 0) {
                locked = level;
            } else if (price != null && position.getAvgEntryPrice() != null && price.compareTo(position.getAvgEntryPrice()) >= 0) {
                clearLocked(mongo, position);
                return adapter.placeTrailingExitOco(apiKey, apiSecret, mode, position.getSymbol(), position.getQuantity(),
                    takeProfit, stopTrigger, stopLimit, listClientOrderId, bips).result();
            }
        }
        if (locked == null) {
            clearLocked(mongo, position);
            return adapter.placeExitOco(apiKey, apiSecret, mode, position.getSymbol(), position.getQuantity(),
                takeProfit, stopTrigger, stopLimit, listClientOrderId);
        }
        // Keep the same proportional gap between trigger and limit as the original stop had.
        BigDecimal lockedLimit = locked.multiply(stopLimit).divide(stopTrigger, MathContext.DECIMAL64);
        OcoOrderResult result = adapter.placeExitOco(apiKey, apiSecret, mode, position.getSymbol(), position.getQuantity(),
            takeProfit, locked, lockedLimit, listClientOrderId);
        if (result.success()) {
            position.setLockedStopPrice(locked);
            set(mongo, position, "lockedStopPrice", locked);
        }
        return result;
    }

    private static void clearLocked(MongoTemplate mongo, Position position) {
        if (position.getLockedStopPrice() == null) return;
        position.setLockedStopPrice(null);
        set(mongo, position, "lockedStopPrice", null);
    }

    private static void set(MongoTemplate mongo, Position position, String field, Object value) {
        mongo.updateFirst(new Query(Criteria.where("id").is(position.getId())), new Update().set(field, value), Position.class);
    }

    private static BigDecimal currentPrice(BrokerAdapter adapter, BrokerMode mode, Position position) {
        try {
            return adapter.getCurrentPrice(position.getSymbol(), mode);
        } catch (Exception e) {
            log.warn("No current price for {} -- placing a fixed stop: {}", position.getSymbol(), e.getMessage());
            return null;
        }
    }
}
