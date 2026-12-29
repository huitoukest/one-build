package com.onebuild.triggerrule;

import com.onebuild.common.ApiException;
import com.onebuild.common.ApiResponse;
import com.onebuild.common.PageResult;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** 触发历史查询（仅 ADMIN）。 */
@RestController
@RequestMapping("/api/trigger-histories")
public class TriggerHistoryController {

    private final TriggerHistoryService service;

    public TriggerHistoryController(TriggerHistoryService service) {
        this.service = service;
    }

    @GetMapping
    public ApiResponse<PageResult<Map<String, Object>>> list(
            @RequestParam(required = false) String ruleId,
            @RequestParam(required = false) String source,
            @RequestParam(required = false) String eventType,
            @RequestParam(required = false) String result,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        Long rule = null;
        if (ruleId != null && !ruleId.isBlank()) {
            try {
                rule = Long.parseLong(ruleId.trim());
            } catch (NumberFormatException e) {
                throw ApiException.badRequest("ruleId 必须为数字字符串");
            }
        }
        return ApiResponse.ok(service.list(rule, source, eventType, result, keyword, from, to, page, size));
    }
}
