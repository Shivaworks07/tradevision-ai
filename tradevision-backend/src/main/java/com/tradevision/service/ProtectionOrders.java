package com.tradevision.service;

import com.tradevision.model.BrokerMode;
import com.tradevision.model.Position;
import com.tradevision.service.broker.BrokerAdapter;
import com.tradevision.service.broker.dto.OcoOrderResult;
import lombok.extern.slf4j.Slf4j;

import java.math.BigDecimal;

/** Places a position's exit orders again, keeping the trailing stop it was opened with. */
@Slf4j
final class ProtectionOrders {
    private ProtectionOrders() {}

    /**
     * A new trailing stop starts from the current price. Below the entry price it would sit lower
     * than the original stop, so the original fixed stop is used there instead.
     */
    static OcoOrderResult place(BrokerAdapter adapter, String apiKey, String apiSecret, BrokerMode mode, Position position,
                                BigDecimal takeProfit, BigDecimal stopTrigger, BigDecimal stopLimit, String listClientOrderId) {
        Integer bips = position.getTrailingDeltaBips();
        if (bips != null && bips > 0 && atOrAboveEntry(adapter, mode, position)) {
            return adapter.placeTrailingExitOco(apiKey, apiSecret, mode, position.getSymbol(), position.getQuantity(),
                takeProfit, stopTrigger, stopLimit, listClientOrderId, bips).result();
        }
        return adapter.placeExitOco(apiKey, apiSecret, mode, position.getSymbol(), position.getQuantity(),
            takeProfit, stopTrigger, stopLimit, listClientOrderId);
    }

    private static boolean atOrAboveEntry(BrokerAdapter adapter, BrokerMode mode, Position position) {
        try {
            BigDecimal price = adapter.getCurrentPrice(position.getSymbol(), mode);
            return price != null && position.getAvgEntryPrice() != null && price.compareTo(position.getAvgEntryPrice()) >= 0;
        } catch (Exception e) {
            log.warn("No current price for {} -- placing a fixed stop: {}", position.getSymbol(), e.getMessage());
            return false;
        }
    }
}
