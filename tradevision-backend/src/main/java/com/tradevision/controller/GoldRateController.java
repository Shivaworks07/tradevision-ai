package com.tradevision.controller;

import com.tradevision.dto.ApiResponse;
import com.tradevision.service.GoldRateService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/gold-rate")
@RequiredArgsConstructor
public class GoldRateController {

    private final GoldRateService goldRate;

    /** India's published gold rate for the first page; data is null when none can be shown. */
    @GetMapping
    public ResponseEntity<?> latest() {
        return ResponseEntity.ok(ApiResponse.ok("OK", goldRate.latest()));
    }
}
