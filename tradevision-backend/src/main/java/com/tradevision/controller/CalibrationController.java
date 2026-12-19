package com.tradevision.controller;

import com.tradevision.dto.ApiResponse;
import com.tradevision.service.CallCalibrationService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The call engine's measured record on past candles: read by any signed-in user, run again on
 * demand by an admin (the security rules restrict /api/admin/** to admins).
 */
@RestController
public class CalibrationController {

    private final CallCalibrationService calibration;

    public CalibrationController(CallCalibrationService calibration) { this.calibration = calibration; }

    @GetMapping("/api/calibration")
    public ResponseEntity<?> latest() {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("running", calibration.isRunning());
        v.put("result", calibration.latest().orElse(null));
        return ResponseEntity.ok(ApiResponse.ok("OK", v));
    }

    @PostMapping("/api/admin/calibration/run")
    public ResponseEntity<?> run() {
        boolean started = calibration.start();
        return ResponseEntity.ok(ApiResponse.ok(started
            ? "Measuring past calls in the background; it takes a few minutes."
            : "A measurement is already running.", Map.of("running", true)));
    }
}
