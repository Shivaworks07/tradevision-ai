package com.tradevision.service;

import com.tradevision.model.BrokerMode;
import com.tradevision.model.Position;
import com.tradevision.service.broker.BrokerAdapter;
import com.tradevision.service.broker.dto.OcoOrderResult;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ProtectionOrdersTest {
    private final BrokerAdapter adapter = mock(BrokerAdapter.class);

    private void place(Integer bips, String currentPrice) {
        Position position = new Position();
        position.setSymbol("BTCUSDT");
        position.setQuantity(BigDecimal.ONE);
        position.setAvgEntryPrice(new BigDecimal("100"));
        position.setTrailingDeltaBips(bips);
        when(adapter.getCurrentPrice(any(), any())).thenReturn(new BigDecimal(currentPrice));
        when(adapter.placeTrailingExitOco(any(), any(), any(), any(), any(), any(), any(), any(), any(), anyInt()))
            .thenReturn(new BrokerAdapter.TrailingOco(mock(OcoOrderResult.class), true));
        ProtectionOrders.place(adapter, "k", "s", BrokerMode.PAPER, position,
            new BigDecimal("120"), new BigDecimal("95"), new BigDecimal("94"), "id");
    }

    private void verifyTrailing(boolean trailing) {
        verify(adapter, times(trailing ? 1 : 0)).placeTrailingExitOco(any(), any(), any(), any(), any(), any(), any(), any(), any(), eq(500));
        verify(adapter, times(trailing ? 0 : 1)).placeExitOco(any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test void keepsTheTrailAtOrAboveEntry() { place(500, "110"); verifyTrailing(true); }
    @Test void usesTheOriginalStopBelowEntry() { place(500, "97"); verifyTrailing(false); }
    @Test void fixedStopStaysFixed() { place(null, "110"); verifyTrailing(false); }
}
