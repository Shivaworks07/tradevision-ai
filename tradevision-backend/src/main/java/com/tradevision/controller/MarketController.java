package com.tradevision.controller;

import com.tradevision.dto.ApiResponse;
import com.tradevision.service.MarketContextService;
import com.tradevision.service.MarketEvents;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The market around a call, for the screens: NIFTY's and BTC's daily trend (each read at most
 * every 30 minutes for the whole server) and the next scheduled event days. Read only; requires
 * login (the security default).
 */
@RestController
@RequestMapping("/api/market")
public class MarketController {

    private final MarketContextService market;

    public MarketController(MarketContextService market) { this.market = market; }

    @GetMapping("/context")
    public ResponseEntity<?> context() {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("nifty", market.nifty().orElse(null));
        v.put("btc", market.btc().orElse(null));
        v.put("events", MarketEvents.upcoming(LocalDate.now(ZoneId.of("Asia/Kolkata")), 6));
        return ResponseEntity.ok(ApiResponse.ok("OK", v));
    }
}
