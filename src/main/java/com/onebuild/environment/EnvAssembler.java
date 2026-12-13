package com.onebuild.environment;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.onebuild.project.Project;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 步骤环境变量组装器（不接收步骤自定义变量，由调用方在最后覆盖）。
 *
 * <p>输出优先级（低→高）：env={key} → 环境默认 → 个人变量 → OB_* 系统注入。
 */
@Component
public class EnvAssembler {

    /**
     * 组装执行环境变量。
     *
     * @param project 项目
     * @param environment 环境，可空
     * @param personalEnv 个人环境变量（当前用户 + 当前环境），可空
     * @param autoBranch 目标分支
     * @param sourceBranches 来源分支（逗号分隔）
     * @param taskId 任务 ID
     * @param workspace 工作空间
     * @param commitSha 目标提交
     * @param attempt 尝试次数
     * @return 环境变量
     */
    public Map<String, String> assemble(Project project, Environment environment,
                                        Map<String, String> personalEnv, String autoBranch,
                                        String sourceBranches, Long taskId, Path workspace,
                                        String commitSha, String attempt) {
        Map<String, String> env = new LinkedHashMap<>();
        if (environment != null) {
            env.put("env", environment.getEnvKey() == null ? "" : environment.getEnvKey());
            env.putAll(parseEnv(environment.getEnvJson()));
        }
        if (personalEnv != null) {
            env.putAll(personalEnv);
        }
        env.put("OB_PROJECT", project.getName());
        env.put("OB_REPO_URL", project.getRepoUrl());
        env.put("OB_BASE_BRANCH", project.getBaseBranch());
        env.put("OB_AUTO_BRANCH", autoBranch == null ? "" : autoBranch);
        env.put("OB_SOURCE_BRANCHES", sourceBranches == null ? "" : sourceBranches);
        env.put("OB_ENV", environment == null ? "" : environment.getName());
        env.put("OB_TASK_ID", String.valueOf(taskId));
        env.put("OB_WORKSPACE", workspace == null ? "" : workspace.toString());
        env.put("OB_COMMIT_SHA", commitSha == null ? "" : commitSha);
        env.put("OB_ATTEMPT", attempt == null ? "1" : attempt);
        if (environment != null) {
            env.put("OB_TARGET_HOST", environment.getTargetHost() == null ? "" : environment.getTargetHost());
            Integer targetPort = environment.getTargetPort();
            env.put("OB_TARGET_PORT", targetPort == null || targetPort == 0 ? "22" : String.valueOf(targetPort));
            env.put("OB_TARGET_USER", environment.getTargetUser() == null ? "" : environment.getTargetUser());
            env.put("OB_KNOWN_HOSTS", environment.getKnownHostsPolicy() == null
                    ? "" : environment.getKnownHostsPolicy());
            // OB_SSH_KEY_PATH 私钥落盘属 S3，顺延；本波仅注入空串占位，避免半成品路径被脚本误用
            env.put("OB_SSH_KEY_PATH", "");
        }
        return env;
    }

    private Map<String, String> parseEnv(String json) {
        Map<String, String> env = new LinkedHashMap<>();
        if (json == null || json.isBlank()) {
            return env;
        }
        try {
            JSONObject obj = JSONUtil.parseObj(json);
            for (String key : obj.keySet()) {
                env.put(key, obj.getStr(key));
            }
        } catch (Exception ignored) {
            return env;
        }
        return env;
    }
}
