package com.tradevision.controller;

import com.tradevision.service.HistoricalReplayService;
import com.tradevision.service.broker.dto.Candle;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class BacktestControllerTest {

    private final HistoricalReplayService replay = mock(HistoricalReplayService.class);
    private final BacktestController controller = new BacktestController(replay);

    private static List<Candle> candles(int n) {
        return Collections.nCopies(n, new Candle(1, 1, 1, 1, 1, 1));
    }

    @Test
    void refusesTooFewOrTooManyCandlesWithoutRunningTheEngine() {
        for (List<Candle> bad : java.util.Arrays.asList(null, candles(298), candles(BacktestController.MAX_CANDLES + 1))) {
            assertThat(controller.signals(new BacktestController.SignalsRequest(bad, 60)).getStatusCode().value()).isEqualTo(400);
        }
        verifyNoInteractions(replay);
    }

    @Test
    void runsTheEngineForAValidRequest() {
        assertThat(controller.signals(new BacktestController.SignalsRequest(candles(299), 65)).getStatusCode().value()).isEqualTo(200);
        verify(replay).tradableSignals(any(), anyDouble());
    }
}
