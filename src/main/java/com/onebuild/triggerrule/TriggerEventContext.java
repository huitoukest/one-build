package com.onebuild.triggerrule;

/** 归一化触发事件上下文（Webhook / Cron / 开放 API / 手动立即执行 → 执行服务）。 */
public record TriggerEventContext(Long projectId, String branch, String tag, String commitSha,
                                  String actor, String mrId, String paramsJson, String summary) {
}
