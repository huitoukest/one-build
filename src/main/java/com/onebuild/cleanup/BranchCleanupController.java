package com.onebuild.cleanup;

import com.onebuild.common.ApiResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** 项目分支清理策略与手动清理/dry-run 接口（仅 ADMIN，安全规则见 SecurityConfig）。 */
@RestController
@RequestMapping("/api/projects/{projectId}")
public class BranchCleanupController {

    private final BranchCleanupPolicyService policyService;
    private final BranchCleanupService cleanupService;

    public BranchCleanupController(BranchCleanupPolicyService policyService,
                                   BranchCleanupService cleanupService) {
        this.policyService = policyService;
        this.cleanupService = cleanupService;
    }

    public record CleanupRunRequest(Boolean dryRun, String triggerEvent) {
    }

    @GetMapping("/cleanup-policy")
    public ApiResponse<Map<String, Object>> getPolicy(@PathVariable Long projectId) {
        return ApiResponse.ok(policyService.getPolicy(projectId));
    }

    @PutMapping("/cleanup-policy")
    public ApiResponse<Map<String, Object>> savePolicy(@PathVariable Long projectId,
                                                        @RequestBody(required = false) Map<String, Object> request) {
        return ApiResponse.ok(policyService.savePolicy(projectId, request));
    }

    @PostMapping("/cleanup/run")
    public ApiResponse<CleanupRunResult> run(@PathVariable Long projectId,
                                             @RequestBody(required = false) CleanupRunRequest request) {
        boolean dryRun = request == null || request.dryRun() == null || request.dryRun();
        String event = request == null || request.triggerEvent() == null || request.triggerEvent().isBlank()
                ? "MANUAL" : request.triggerEvent();
        return ApiResponse.ok(cleanupService.runManual(projectId, dryRun, event));
    }
}
