package com.onebuild.triggerrule;

import com.onebuild.common.ApiResponse;
import com.onebuild.common.PageResult;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** 统一触发规则接口（仅 ADMIN，规则见 SecurityConfig）。 */
@RestController
@RequestMapping("/api/trigger-rules")
public class TriggerRuleController {

    private final TriggerRuleService service;

    public TriggerRuleController(TriggerRuleService service) {
        this.service = service;
    }

    public record EnabledRequest(Boolean enabled) {
    }

    public record CronPreviewRequest(String expression) {
    }

    @GetMapping
    public ApiResponse<PageResult<Map<String, Object>>> list(
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) Long environmentId,
            @RequestParam(required = false) Long projectId,
            @RequestParam(required = false) String eventType,
            @RequestParam(required = false) Boolean enabled,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        return ApiResponse.ok(service.list(keyword, environmentId, projectId, eventType, enabled, page, size));
    }

    @PostMapping
    public ApiResponse<Map<String, Object>> create(@RequestBody TriggerRuleService.RuleInput input) {
        return ApiResponse.ok(service.create(input));
    }

    @PutMapping("/{id}")
    public ApiResponse<Map<String, Object>> update(@PathVariable Long id,
                                                   @RequestBody TriggerRuleService.RuleInput input) {
        return ApiResponse.ok(service.update(id, input));
    }

    @PutMapping("/{id}/enabled")
    public ApiResponse<Map<String, Object>> setEnabled(@PathVariable Long id,
                                                       @RequestBody(required = false) EnabledRequest request) {
        return ApiResponse.ok(service.setEnabled(id, request == null ? null : request.enabled()));
    }

    @DeleteMapping("/{id}")
    public ApiResponse<Void> delete(@PathVariable Long id) {
        service.delete(id);
        return ApiResponse.ok();
    }

    @PostMapping("/{id}/run")
    public ApiResponse<Map<String, Object>> run(@PathVariable Long id) {
        return ApiResponse.ok(service.runNow(id));
    }

    @PostMapping("/cron-preview")
    public ApiResponse<Map<String, Object>> cronPreview(@RequestBody(required = false) CronPreviewRequest request) {
        return ApiResponse.ok(service.cronPreview(request == null ? null : request.expression()));
    }
}
