package com.tradevision.service;

import com.tradevision.model.BrokerMode;
import com.tradevision.model.Position;
import com.tradevision.service.broker.BrokerAdapter;
import com.tradevision.service.broker.dto.OcoOrderResult;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.math.BigDecimal;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ProtectionOrdersTest {
    private final BrokerAdapter adapter = mock(BrokerAdapter.class);

    private final MongoTemplate mongo = mock(MongoTemplate.class);
    private final Position position = new Position();

    private void place(Integer bips, String currentPrice) {
        position.setSymbol("BTCUSDT");
        position.setQuantity(BigDecimal.ONE);
        position.setAvgEntryPrice(new BigDecimal("100"));
        position.setTrailingDeltaBips(bips);
        when(adapter.getCurrentPrice(any(), any())).thenReturn(new BigDecimal(currentPrice));
        when(adapter.placeTrailingExitOco(any(), any(), any(), any(), any(), any(), any(), any(), any(), anyInt()))
            .thenReturn(new BrokerAdapter.TrailingOco(mock(OcoOrderResult.class), true));
        ProtectionOrders.place(mongo, adapter, "k", "s", BrokerMode.PAPER, position,
            new BigDecimal("120"), new BigDecimal("95"), new BigDecimal("94"), "id");
    }

    private void verifyTrailing(boolean trailing) {
        verify(adapter, times(trailing ? 1 : 0)).placeTrailingExitOco(any(), any(), any(), any(), any(), any(), any(), any(), any(), eq(500));
        verify(adapter, times(trailing ? 0 : 1)).placeExitOco(any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test void holdsTheOldTrailLevelWhenPriceHasComeBackFromThePeak() {
        position.setPeakPrice(new BigDecimal("120"));
        when(adapter.placeExitOco(any(), any(), any(), any(), any(), any(), any(), any(), any()))
            .thenReturn(OcoOrderResult.failure("x", null));
        place(500, "116");

        var trigger = org.mockito.ArgumentCaptor.forClass(BigDecimal.class);
        var limit = org.mockito.ArgumentCaptor.forClass(BigDecimal.class);
        verify(adapter).placeExitOco(any(), any(), any(), any(), any(), any(), trigger.capture(), limit.capture(), any());
        assertEquals(0, new BigDecimal("114").compareTo(trigger.getValue()));
        assertEquals(0, new BigDecimal("112.8").compareTo(limit.getValue()));   // same 94/95 gap as the original
    }

    @Test void trailsFromThePriceAgainOnceItIsBackAtThePeak() {
        position.setPeakPrice(new BigDecimal("110"));
        place(500, "112");
        verifyTrailing(true);
    }

    @Test void remembersOnlyHigherPrices() {
        position.setTrailingDeltaBips(500);
        ProtectionOrders.recordPeak(mongo, position, new BigDecimal("110"));
        ProtectionOrders.recordPeak(mongo, position, new BigDecimal("105"));
        assertEquals(new BigDecimal("110"), position.getPeakPrice());
        verify(mongo, times(1)).updateFirst(any(org.springframework.data.mongodb.core.query.Query.class),
            any(org.springframework.data.mongodb.core.query.Update.class), eq(Position.class));
    }

    @Test void keepsTheTrailAtOrAboveEntry() { place(500, "110"); verifyTrailing(true); }
    @Test void usesTheOriginalStopBelowEntry() { place(500, "97"); verifyTrailing(false); }
    @Test void fixedStopStaysFixed() { place(null, "110"); verifyTrailing(false); }
}
