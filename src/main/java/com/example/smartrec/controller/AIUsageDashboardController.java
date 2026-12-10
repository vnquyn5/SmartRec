package com.example.smartrec.controller;

import java.util.List;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.example.smartrec.model.dto.AiUsageDashboardEntry;
import com.example.smartrec.service.AIUsageDashboardService;

import lombok.RequiredArgsConstructor;

@RestController
@RequestMapping("/admin/ai-usage")
@RequiredArgsConstructor
public class AIUsageDashboardController {
    private final AIUsageDashboardService dashboardService;

    /** Returns real usage events belonging to the authenticated user's workspace. */
    @GetMapping
    public ResponseEntity<List<AiUsageDashboardEntry>> getUsage() {
        return ResponseEntity.ok(dashboardService.getCurrentUserUsage());
    }
}
