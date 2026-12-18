package com.tradevision.controller;

import com.tradevision.dto.ApiResponse;
import com.tradevision.service.PositionDashboardService;
import com.tradevision.service.TaxExportService;
import com.tradevision.service.TradingPerformanceService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

/**
 * Exposes a user's open/closed positions, manual emergency-flatten and reconcile-now actions,
 * and unresolved incidents for a credential. Kept thin: ownership checks and what's safe to
 * expose as a manual action live in PositionDashboardService.
 */
@RestController
@RequestMapping("/api/positions")
@RequiredArgsConstructor
public class PositionController {

    private final PositionDashboardService dashboardService;
    private final TradingPerformanceService performanceService;
    private final TaxExportService taxExportService;

    @GetMapping("/{credentialId}")
    public ResponseEntity<?> list(@AuthenticationPrincipal String userId, @PathVariable String credentialId,
                                   @RequestParam(required = false) String status,
                                   // Paginated so a credential with a long history of closed
                                   // positions doesn't return thousands of records in one
                                   // response; callers that need more than the first page must
                                   // page through explicitly.
                                   @RequestParam(required = false, defaultValue = "0") int page,
                                   @RequestParam(required = false, defaultValue = "20") int size) {
        try {
            var items = dashboardService.listPositions(userId, credentialId, status, page, size);
            return ResponseEntity.ok(ApiResponse.ok("OK", new PositionPage(items, Math.max(0, page), Math.min(Math.max(1, size), 200),
                dashboardService.countPositions(userId, credentialId, status))));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(ApiResponse.error(e.getMessage()));
        }
    }

    public record PositionPage(java.util.List<?> items, int page, int size, long total) {}

    @PostMapping("/{positionId}/emergency-flatten")
    public ResponseEntity<?> emergencyFlatten(@AuthenticationPrincipal String userId, @PathVariable String positionId) {
        try {
            dashboardService.emergencyFlattenPosition(userId, positionId);
            return ResponseEntity.ok(ApiResponse.ok("Emergency flatten requested — check the position status shortly for the outcome.", null));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(ApiResponse.error(e.getMessage()));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(ApiResponse.error(e.getMessage()));
        } catch (Exception e) {
            String refId = "TV-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
            org.slf4j.LoggerFactory.getLogger(PositionController.class)
                .error("Manual emergency flatten failed [{}]: {}", refId, e.getMessage(), e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(ApiResponse.error("Emergency flatten request failed. Reference ID: " + refId));
        }
    }

    @PostMapping("/credential/{credentialId}/close-all")
    public ResponseEntity<?> closeAll(@AuthenticationPrincipal String userId, @PathVariable String credentialId) {
        try {
            var result = dashboardService.closeAll(userId, credentialId);
            String message = result.notClosed().isEmpty()
                ? "Closed " + result.closed() + " of " + result.total() + " position(s)."
                : "Closed " + result.closed() + " of " + result.total() + ". Still open: " + String.join(", ", result.notClosed())
                    + ". Check them on your exchange.";
            if (!result.halted()) message += " Auto-trading could NOT be halted.";
            return ResponseEntity.ok(ApiResponse.ok(message, result));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(ApiResponse.error(e.getMessage()));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(ApiResponse.error(e.getMessage()));
        }
    }

    @PostMapping("/credential/{credentialId}/reconcile-now")
    public ResponseEntity<?> reconcileNow(@AuthenticationPrincipal String userId, @PathVariable String credentialId) {
        try {
            dashboardService.reconcileNow(userId, credentialId);
            return ResponseEntity.ok(ApiResponse.ok("Reconciliation triggered — refresh shortly to see updated status.", null));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(ApiResponse.error(e.getMessage()));
        } catch (Exception e) {
            String refId = "TV-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
            org.slf4j.LoggerFactory.getLogger(PositionController.class)
                .error("Manual reconcile failed [{}]: {}", refId, e.getMessage(), e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(ApiResponse.error("Reconcile request failed. Reference ID: " + refId));
        }
    }

    /** Net results of this connection's closed positions: profit after fees, win rate, drawdown. */
    @GetMapping("/credential/{credentialId}/performance")
    public ResponseEntity<?> performance(@AuthenticationPrincipal String userId, @PathVariable String credentialId) {
        try {
            return ResponseEntity.ok(ApiResponse.ok("OK", performanceService.performance(userId, credentialId)));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(ApiResponse.error(e.getMessage()));
        }
    }

    /** Closed trades of one Indian financial year as CSV, e.g. fy=2025 for 1 April 2025 to 31 March 2026. */
    @GetMapping("/credential/{credentialId}/tax-export")
    public ResponseEntity<?> taxExport(@AuthenticationPrincipal String userId, @PathVariable String credentialId,
                                       @RequestParam int fy) {
        if (fy < 2017 || fy > java.time.LocalDate.now().getYear()) {
            return ResponseEntity.badRequest().body(ApiResponse.error("Choose a financial year from 2017 to this year."));
        }
        try {
            var export = taxExportService.export(userId, credentialId, fy);
            return ResponseEntity.ok()
                .contentType(new org.springframework.http.MediaType("text", "csv", java.nio.charset.StandardCharsets.UTF_8))
                .header(org.springframework.http.HttpHeaders.CONTENT_DISPOSITION,
                    org.springframework.http.ContentDisposition.attachment().filename(export.fileName()).build().toString())
                .header("X-Inr-Rates", export.inrRatesAvailable() ? "available" : "unavailable")
                // Spreadsheet apps detect UTF-8 from the byte order mark.
                .body("\uFEFF" + export.csv());
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(ApiResponse.error(e.getMessage()));
        }
    }

    @GetMapping("/credential/{credentialId}/incidents")
    public ResponseEntity<?> unresolvedIncidents(@AuthenticationPrincipal String userId, @PathVariable String credentialId) {
        try {
            return ResponseEntity.ok(ApiResponse.ok("OK", dashboardService.unresolvedIncidents(userId, credentialId)));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(ApiResponse.error(e.getMessage()));
        }
    }

    @PostMapping("/incidents/{incidentId}/resolve")
    public ResponseEntity<?> resolveIncident(@AuthenticationPrincipal String userId, @PathVariable String incidentId,
                                             @RequestBody(required = false) java.util.Map<String, String> body) {
        try {
            dashboardService.resolveIncident(userId, incidentId, body == null ? null : body.get("note"));
            return ResponseEntity.ok(ApiResponse.ok("Incident marked resolved.", null));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(ApiResponse.error(e.getMessage()));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(ApiResponse.error(e.getMessage()));
        }
    }
}
