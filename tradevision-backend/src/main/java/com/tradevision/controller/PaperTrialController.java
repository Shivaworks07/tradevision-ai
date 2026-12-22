package com.tradevision.controller;

import com.tradevision.dto.ApiResponse;
import com.tradevision.service.PaperTrialService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** The breakout rule's paper trial, for any signed-in user. Read-only. */
@RestController
@RequiredArgsConstructor
public class PaperTrialController {

    private final PaperTrialService trial;

    @GetMapping("/api/paper-trial")
    public ResponseEntity<ApiResponse<PaperTrialService.View>> view() {
        return ResponseEntity.ok(ApiResponse.ok("OK", trial.view()));
    }
}
