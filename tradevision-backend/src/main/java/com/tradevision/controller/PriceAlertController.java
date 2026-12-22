package com.tradevision.controller;

import com.tradevision.dto.ApiResponse;
import com.tradevision.service.PriceAlertService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

/** The signed-in user's own price alerts: list, add, delete. */
@RestController
@RequestMapping("/api/price-alerts")
@RequiredArgsConstructor
public class PriceAlertController {

    private final PriceAlertService alerts;

    @GetMapping
    public ResponseEntity<?> list(@AuthenticationPrincipal String userId) {
        return ResponseEntity.ok(ApiResponse.ok("OK", alerts.list(userId)));
    }

    @PostMapping
    public ResponseEntity<?> create(@AuthenticationPrincipal String userId, @RequestBody PriceAlertService.CreateRequest req) {
        try {
            return ResponseEntity.ok(ApiResponse.ok("Alert set.", alerts.create(userId, req)));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<?> delete(@AuthenticationPrincipal String userId, @PathVariable String id) {
        return alerts.delete(userId, id)
            ? ResponseEntity.ok(ApiResponse.ok("Alert deleted."))
            : ResponseEntity.status(404).body(ApiResponse.error("No such alert."));
    }
}
