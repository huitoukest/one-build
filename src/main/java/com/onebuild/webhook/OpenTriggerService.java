package com.onebuild.webhook;

import com.onebuild.common.ApiException;
import com.onebuild.project.ProjectRepository;
import com.onebuild.task.TriggerParamsService;
import com.onebuild.token.TriggerToken;
import com.onebuild.token.TriggerTokenService;
import com.onebuild.triggerrule.TriggerEventContext;
import com.onebuild.triggerrule.TriggerExecutionService;
import com.onebuild.triggerrule.TriggerHistory;
import com.onebuild.triggerrule.TriggerHistoryService;
import com.onebuild.triggerrule.TriggerRule;
import com.onebuild.triggerrule.TriggerRuleMatcher;
import com.onebuild.triggerrule.TriggerRuleRepository;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;

/** 开放触发 API（Bearer + 雪花 ruleId 字符串 → 唯一规则 → TRIGGER 任务）。 */
@Service
public class OpenTriggerService {

    private final TriggerTokenService tokenService;
    private final TriggerRuleRepository ruleRepository;
    private final ProjectRepository projectRepository;
    private final TriggerExecutionService executionService;
    private final TriggerHistoryService historyService;
    private final TriggerParamsService triggerParamsService;

    public OpenTriggerService(TriggerTokenService tokenService, TriggerRuleRepository ruleRepository,
                              ProjectRepository projectRepository, TriggerExecutionService executionService,
                              TriggerHistoryService historyService, TriggerParamsService triggerParamsService) {
        this.tokenService = tokenService;
        this.ruleRepository = ruleRepository;
        this.projectRepository = projectRepository;
        this.executionService = executionService;
        this.historyService = historyService;
        this.triggerParamsService = triggerParamsService;
    }

    public record OpenRequest(String ruleId, Long projectId, String branch, String tag, String commit,
                              String actor, String mrId, String deliveryId, Object params) {
    }

    public Map<String, Object> trigger(String authorization, OpenRequest request) {
        TriggerToken token;
        try {
            token = tokenService.authenticateBearer(authorization);
        } catch (ApiException e) {
            TriggerHistory h = historyService.record(null, null, null, "OPEN_API", null, null,
                    request == null ? null : request.deliveryId(), "AUTH_FAILED", e.getMessage(), null, null);
            throw new ApiException(e.getHttpStatus(), e.getCode(), e.getMessage(), historyService.view(h));
        }
        if (request == null) {
            throw ApiException.badRequest("请求体不能为空");
        }
        String ruleIdRaw = request.ruleId() == null ? "" : request.ruleId().trim();
        if (!ruleIdRaw.matches("\\d{1,19}")) {
            throw failure(token, null, null, null, null, request, "ERROR", 400, "BAD_REQUEST",
                    "ruleId 必须为雪花 ID 数字字符串");
        }
        long ruleId;
        try {
            ruleId = Long.parseLong(ruleIdRaw);
        } catch (NumberFormatException e) {
            throw failure(token, null, null, null, null, request, "ERROR", 400, "BAD_REQUEST",
                    "ruleId 非法");
        }
        TriggerRule rule = ruleRepository.findById(ruleId).orElse(null);
        if (rule == null) {
            throw failure(token, null, null, null, null, request, "UNMATCHED", 404, "NOT_FOUND",
                    "触发规则不存在");
        }
        if (!Boolean.TRUE.equals(rule.getEnabled())) {
            throw failure(token, rule, rule.getProjectId(), rule.getEnvironmentId(), rule.getEventType(),
                    request, "ERROR", 400, "BAD_REQUEST", "触发规则已停用");
        }
        Long projectId = rule.getProjectId();
        if (projectId == null) {
            if (request.projectId() == null) {
                throw failure(token, rule, null, rule.getEnvironmentId(), rule.getEventType(), request,
                        "ERROR", 400, "BAD_REQUEST", "规则未绑定项目，请求需提供 projectId");
            }
            projectId = request.projectId();
        } else if (request.projectId() != null && !projectId.equals(request.projectId())) {
            throw failure(token, rule, projectId, rule.getEnvironmentId(), rule.getEventType(), request,
                    "ERROR", 400, "BAD_REQUEST", "projectId 与规则绑定项目不一致");
        }
        final Long resolvedProjectId = projectId;
        boolean projectExists = projectRepository.findById(projectId)
                .filter(p -> p.getDeletedAt() == null).isPresent();
        if (!projectExists) {
            throw failure(token, rule, projectId, rule.getEnvironmentId(), rule.getEventType(), request,
                    "ERROR", 400, "BAD_REQUEST", "项目不存在");
        }
        if (!tokenService.isEffectiveFor(token, projectId, rule.getEnvironmentId())) {
            throw failure(token, rule, projectId, rule.getEnvironmentId(), rule.getEventType(), request,
                    "AUTH_FAILED", 403, "FORBIDDEN", "令牌作用域或生效层级不符");
        }
        String mismatch = filterMismatch(rule, request);
        if (mismatch != null) {
            throw failure(token, rule, projectId, rule.getEnvironmentId(), rule.getEventType(), request,
                    "ERROR", 400, "BAD_REQUEST", mismatch);
        }
        String actor = request.actor() != null && !request.actor().isBlank()
                ? request.actor().trim() : token.getName();
        String paramsJson;
        try {
            paramsJson = triggerParamsService.normalize(request.params());
        } catch (ApiException e) {
            throw failure(token, rule, resolvedProjectId, rule.getEnvironmentId(), rule.getEventType(),
                    request, "ERROR", 400, "BAD_REQUEST", e.getMessage());
        }
        String summary = openSummary(rule, request, actor);
        TriggerEventContext ctx = new TriggerEventContext(resolvedProjectId, request.branch(), request.tag(),
                request.commit(), actor, request.mrId(), paramsJson, summary);
        TriggerHistory history = executionService.execute(rule, "OPEN_API", ctx, actor, request.deliveryId());
        if ("BUSY_SKIPPED".equals(history.getResult())) {
            Map<String, Object> data = responseData(history, rule);
            throw new ApiException(409, "PROJECT_BUSY", "项目存在运行中任务", data);
        }
        if (!"TASK_CREATED".equals(history.getResult())) {
            throw new ApiException(400, "BAD_REQUEST",
                    history.getErrorMsg() == null ? "触发失败" : history.getErrorMsg(),
                    historyService.view(history));
        }
        return responseData(history, rule);
    }

    /** 请求参数不得绕过规则过滤：提供的 branch/tag 必须匹配规则事件过滤（不匹配 400 并记历史）。 */
    private static String filterMismatch(TriggerRule rule, OpenRequest request) {
        String branch = request.branch() == null ? null : request.branch().trim();
        String tag = request.tag() == null ? null : request.tag().trim();
        return switch (rule.getEventType()) {
            case "PUSH" -> pushFilterMismatch(rule, branch);
            case "TAG" -> tag != null && !tag.isEmpty()
                    && !TriggerRuleMatcher.glob(rule.getTagFilter(), tag)
                    ? "tag 不匹配规则标签过滤" : null;
            case "MR_MERGED" -> branch != null && !branch.isEmpty()
                    && rule.getMrSourceFilter() != null && !rule.getMrSourceFilter().isBlank()
                    && !TriggerRuleMatcher.glob(rule.getMrSourceFilter(), branch)
                    ? "branch 不匹配规则 MR 来源过滤" : null;
            default -> null;
        };
    }

    private static String pushFilterMismatch(TriggerRule rule, String branch) {
        if (branch == null || branch.isEmpty()) {
            return null;
        }
        String filter = rule.getBranchFilter();
        if (filter != null && !filter.isBlank()) {
            return TriggerRuleMatcher.glob(filter, branch) ? null : "branch 不匹配规则分支过滤";
        }
        return TriggerRuleMatcher.sourceBranches(rule).contains(branch)
                ? null : "branch 不在规则来源分支集合中";
    }

    private ApiException failure(TriggerToken token, TriggerRule rule, Long projectId, Long environmentId,
                                 String eventType, OpenRequest request, String result,
                                 int status, String code, String message) {
        TriggerHistory h = historyService.record(rule, projectId, environmentId, "OPEN_API", eventType,
                rule == null ? null : "OPEN_API rule=" + rule.getId(), request.deliveryId(),
                result, message, null, token.getName());
        return new ApiException(status, code, message, historyService.view(h));
    }

    private Map<String, Object> responseData(TriggerHistory history, TriggerRule rule) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("historyId", String.valueOf(history.getId()));
        map.put("status", history.getResult());
        map.put("taskId", history.getTaskId());
        map.put("ruleId", String.valueOf(rule.getId()));
        map.put("source", "OPEN_API");
        return map;
    }

    private static String openSummary(TriggerRule rule, OpenRequest request, String actor) {
        StringBuilder sb = new StringBuilder("OPEN_API rule=").append(rule.getId());
        if (request.branch() != null && !request.branch().isBlank()) {
            sb.append(" · branch=").append(request.branch().trim());
        }
        if (request.tag() != null && !request.tag().isBlank()) {
            sb.append(" · tag=").append(request.tag().trim());
        }
        if (request.commit() != null && !request.commit().isBlank()) {
            sb.append(" · commit=").append(request.commit().trim());
        }
        if (actor != null && !actor.isBlank()) {
            sb.append(" · actor=").append(actor);
        }
        return sb.toString();
    }
}
