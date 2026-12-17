package com.tradevision.controller;

import com.tradevision.dto.ApiResponse;
import com.tradevision.service.HistoricalReplayService;
import com.tradevision.service.broker.dto.Candle;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Objects;

/**
 * Runs the live signal engine over candles the caller supplies. Read-only and stateless: it places
 * no order, reads no account data and fetches nothing. Requires login (the security default).
 */
@RestController
@RequestMapping("/api/backtest")
@RequiredArgsConstructor
public class BacktestController {

    /** Bounds the CPU one request can use; the browser sends longer histories in pieces. */
    static final int MAX_CANDLES = 2500;

    private final HistoricalReplayService replayService;

    public record SignalsRequest(List<Candle> candles, double minConfidence) {}

    @PostMapping("/signals")
    public ResponseEntity<ApiResponse<List<HistoricalReplayService.TradableSignal>>> signals(@RequestBody SignalsRequest request) {
        List<Candle> candles = request.candles();
        if (candles == null || candles.size() < HistoricalReplayService.SCAN_WINDOW || candles.size() > MAX_CANDLES
                || candles.stream().anyMatch(Objects::isNull)) {
            return ResponseEntity.badRequest().body(ApiResponse.error("Send between "
                + HistoricalReplayService.SCAN_WINDOW + " and " + MAX_CANDLES + " candles."));
        }
        return ResponseEntity.ok(ApiResponse.ok("Signals computed",
            replayService.tradableSignals(candles, request.minConfidence())));
    }
}
