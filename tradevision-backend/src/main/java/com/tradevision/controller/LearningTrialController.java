package com.tradevision.controller;

import com.tradevision.dto.ApiResponse;
import com.tradevision.service.LearningTrialService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** The learning model's paper trial, for any signed-in user. Read-only. */
@RestController
@RequiredArgsConstructor
public class LearningTrialController {

    private final LearningTrialService trial;

    @GetMapping("/api/learning-trial")
    public ResponseEntity<ApiResponse<LearningTrialService.View>> view() {
        return ResponseEntity.ok(ApiResponse.ok("OK", trial.view()));
    }
}
