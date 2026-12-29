package com.onebuild.webhook;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;

/** 归一化 Webhook 事件（provider 差异在解析器中消化）。 */
public record WebhookEvent(String provider, String deliveryId, String eventType, String repoUrl,
                           String repoName, String branch, String tag, String commitSha, String actor,
                           String mrId, String mrSource, String mrTarget, Long projectId,
                           String summary, String paramsJson) {
}
