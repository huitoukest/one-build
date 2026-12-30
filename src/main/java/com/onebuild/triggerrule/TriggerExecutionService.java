package com.onebuild.triggerrule;

import com.onebuild.common.ApiException;
import com.onebuild.task.TaskService;
import com.onebuild.task.TriggerTaskContext;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 把命中的触发规则落入统一 TRIGGER 任务创建链，并写触发历史（忙碌跳过不抛上层）。 */
@Service
public class TriggerExecutionService {

    private final TaskService taskService;
    private final TriggerHistoryService historyService;

    public TriggerExecutionService(TaskService taskService, TriggerHistoryService historyService) {
        this.taskService = taskService;
        this.historyService = historyService;
    }

    public TriggerHistory execute(TriggerRule rule, String source, TriggerEventContext ctx,
                                  String actor, String deliveryId) {
        String summary = ctx.summary() != null && !ctx.summary().isBlank()
                ? ctx.summary() : buildSummary(rule, ctx);
        String effectiveActor = actor != null && !actor.isBlank() ? actor : ctx.actor();
        Long projectId = rule.getProjectId() != null ? rule.getProjectId() : ctx.projectId();
        if (projectId == null) {
            return historyService.record(rule, null, rule.getEnvironmentId(), source, rule.getEventType(),
                    summary, deliveryId, "UNMATCHED", "规则未绑定项目且事件未解析到项目", null, effectiveActor);
        }
        List<String> sources = resolveSources(rule, ctx);
        TriggerTaskContext taskContext = new TriggerTaskContext(source, rule.getId(), rule.getName(),
                rule.getEventType(), ctx.branch(), ctx.tag(), ctx.commitSha(), effectiveActor,
                ctx.mrId(), deliveryId, ctx.paramsJson(), ctx.revision(), ctx.changedPathsJson());
        try {
            Map<String, Object> task = taskService.createTriggerTaskFromRule(projectId,
                    rule.getEnvironmentId(), sources, taskContext);
            Long taskId = task.get("id") instanceof Number n ? n.longValue() : null;
            return historyService.record(rule, projectId, rule.getEnvironmentId(), source,
                    rule.getEventType(), summary, deliveryId, "TASK_CREATED", null, taskId, effectiveActor);
        } catch (ApiException e) {
            if ("PROJECT_BUSY".equals(e.getCode())) {
                return historyService.record(rule, projectId, rule.getEnvironmentId(), source,
                        rule.getEventType(), summary, deliveryId, "BUSY_SKIPPED", e.getMessage(),
                        null, effectiveActor);
            }
            return historyService.record(rule, projectId, rule.getEnvironmentId(), source,
                    rule.getEventType(), summary, deliveryId, "ERROR", e.getMessage(),
                    null, effectiveActor);
        } catch (Exception e) {
            return historyService.record(rule, projectId, rule.getEnvironmentId(), source,
                    rule.getEventType(), summary, deliveryId, "ERROR",
                    "执行异常: " + e.getMessage(), null, effectiveActor);
        }
    }

    private List<String> resolveSources(TriggerRule rule, TriggerEventContext ctx) {
        List<String> sources = new ArrayList<>();
        if (rule.getSourceBranches() != null && !rule.getSourceBranches().isBlank()) {
            for (String part : rule.getSourceBranches().split(",")) {
                if (!part.isBlank()) {
                    sources.add(part.trim());
                }
            }
            return sources;
        }
        String type = rule.getEventType();
        if (ctx.branch() != null && !ctx.branch().isBlank()
                && ("PUSH".equals(type) || "TAG".equals(type) || "MR_MERGED".equals(type))) {
            sources.add(ctx.branch().trim());
        }
        return sources;
    }

    private String buildSummary(TriggerRule rule, TriggerEventContext ctx) {
        List<String> parts = new ArrayList<>();
        parts.add(rule.getEventType());
        if (ctx.revision() != null) parts.add("revision=r" + ctx.revision());
        if (hasText(ctx.branch())) parts.add("branch=" + ctx.branch());
        if (hasText(ctx.tag())) parts.add("tag=" + ctx.tag());
        if (hasText(ctx.commitSha())) parts.add("commit=" + ctx.commitSha());
        if (hasText(ctx.actor())) parts.add("actor=" + ctx.actor());
        if (hasText(ctx.mrId())) parts.add("mr=" + ctx.mrId());
        if (hasText(ctx.changedPathsJson())) {
            String paths = ctx.changedPathsJson();
            parts.add("paths=" + (paths.length() > 200 ? paths.substring(0, 200) + "..." : paths));
        }
        return String.join(" · ", parts);
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
