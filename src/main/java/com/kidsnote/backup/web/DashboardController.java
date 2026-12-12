package com.kidsnote.backup.web;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import com.kidsnote.backup.security.SecurityUtils;
import com.kidsnote.backup.service.DashboardService;
import com.kidsnote.backup.web.dto.DashboardResponse;

/**
 * {@code GET /api/dashboard}: owner-scoped summary of the logged-in user's
 * sources, targets, recent photos and job counters (SPEC.md 6.2).
 */
@RestController
public class DashboardController {

    private final DashboardService dashboardService;

    public DashboardController(DashboardService dashboardService) {
        this.dashboardService = dashboardService;
    }

    @GetMapping("/api/dashboard")
    public DashboardResponse dashboard() {
        return dashboardService.dashboard(SecurityUtils.currentUser().getUserId());
    }
}
