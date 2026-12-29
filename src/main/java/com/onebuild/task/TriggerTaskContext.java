package com.onebuild.task;

/** 触发来源上下文（事件/规则/开放 API 触发 TRIGGER 任务时注入任务与 OB_TRIGGER_* 变量）。 */
public record TriggerTaskContext(String source, Long ruleId, String ruleName, String eventType,
                                 String branch, String tag, String commitSha, String actor,
                                 String mrId, String deliveryId, String paramsJson) {
}
