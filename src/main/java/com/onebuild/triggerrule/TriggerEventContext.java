package com.onebuild.triggerrule;

/** 归一化触发事件上下文（Webhook / Cron / 开放 API / 手动立即执行 / SVN 提交 → 执行服务）。 */
public record TriggerEventContext(Long projectId, String branch, String tag, String commitSha,
                                  String actor, String mrId, String paramsJson, String summary,
                                  Long revision, String changedPathsJson) {

    /** 兼容 2.5 调用方：无 SVN 修订/变更路径。 */
    public TriggerEventContext(Long projectId, String branch, String tag, String commitSha,
                               String actor, String mrId, String paramsJson, String summary) {
        this(projectId, branch, tag, commitSha, actor, mrId, paramsJson, summary, null, null);
    }
}
