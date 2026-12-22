package com.tradevision.controller;

import com.tradevision.dto.ApiResponse;
import com.tradevision.service.StockRuleTrialService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** The monthly stock rules' paper trial, for any signed-in user. Read-only. */
@RestController
@RequiredArgsConstructor
public class StockRuleTrialController {

    private final StockRuleTrialService trial;

    @GetMapping("/api/stock-rule-trial")
    public ResponseEntity<ApiResponse<StockRuleTrialService.View>> view() {
        return ResponseEntity.ok(ApiResponse.ok("OK", trial.view()));
    }
}
