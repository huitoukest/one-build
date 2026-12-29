package com.onebuild.token;

import cn.hutool.json.JSONUtil;
import com.onebuild.environment.EnvironmentRepository;
import com.onebuild.project.Project;
import com.onebuild.project.ProjectRepository;
import com.onebuild.trigger.TriggerConfig;
import com.onebuild.trigger.TriggerConfigRepository;
import com.onebuild.triggerrule.TriggerRule;
import com.onebuild.triggerrule.TriggerRuleRepository;
import com.onebuild.webhook.WebhookSignatures;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 令牌「复制为」快捷 curl 生成：按平台生成含正确鉴权头/签名与示例负载的 Linux 换行 curl 命令。
 * 仅 ADMIN 经 /api/trigger-tokens/{id}/snippets 调用，不落日志/审计。
 */
@Service
public class TriggerTokenSnippetService {

    private static final String SAMPLE_BRANCH = "feature/demo";
    private static final String SAMPLE_COMMIT = "a1b2c3d4e5";
    private static final String SAMPLE_ACTOR = "ci-bot";

    private final TriggerTokenService tokenService;
    private final ProjectRepository projectRepository;
    private final EnvironmentRepository environmentRepository;
    private final TriggerConfigRepository configRepository;
    private final TriggerRuleRepository ruleRepository;

    public TriggerTokenSnippetService(TriggerTokenService tokenService, ProjectRepository projectRepository,
                                      EnvironmentRepository environmentRepository,
                                      TriggerConfigRepository configRepository,
                                      TriggerRuleRepository ruleRepository) {
        this.tokenService = tokenService;
        this.projectRepository = projectRepository;
        this.environmentRepository = environmentRepository;
        this.configRepository = configRepository;
        this.ruleRepository = ruleRepository;
    }

    public Map<String, String> buildSnippets(Long id, String origin) {
        TriggerToken token = tokenService.requireToken(id);
        String raw = tokenService.decrypt(token);
        Sample sample = sample(token);
        String delivery = "demo-" + System.currentTimeMillis();

        String githubBody = githubBody(sample);
        String gitlabBody = gitlabBody(sample);
        String giteeBody = giteeBody(sample);
        String giteaBody = giteaBody(sample);
        String genericBody = genericBody(sample, delivery);
        String openApiBody = openApiBody(token, sample);

        Map<String, String> snippets = new LinkedHashMap<>();
        snippets.put("github", curl(origin, "/api/webhooks/github", List.of(
                header("Content-Type", "application/json"),
                header("X-GitHub-Event", "push"),
                header("X-GitHub-Delivery", delivery),
                header("X-Hub-Signature-256", "sha256=" + WebhookSignatures.hmacSha256Hex(raw, githubBody))),
                githubBody));
        snippets.put("gitlab", curl(origin, "/api/webhooks/gitlab", List.of(
                header("Content-Type", "application/json"),
                header("X-Gitlab-Event", "Push Hook"),
                header("X-Gitlab-Event-UUID", delivery),
                header("X-Gitlab-Token", raw)),
                gitlabBody));
        snippets.put("gitee", curl(origin, "/api/webhooks/gitee", List.of(
                header("Content-Type", "application/json"),
                header("X-Gitee-Event", "Push Hook"),
                header("X-Gitee-Delivery", delivery),
                header("X-Gitee-Token", raw)),
                giteeBody));
        snippets.put("gitea", curl(origin, "/api/webhooks/gitea", List.of(
                header("Content-Type", "application/json"),
                header("X-Gitea-Event", "push"),
                header("X-Gitea-Delivery", delivery),
                header("X-Gitea-Signature", WebhookSignatures.hmacSha256Hex(raw, giteaBody))),
                giteaBody));
        snippets.put("generic", curl(origin, "/api/webhooks/generic", List.of(
                header("Content-Type", "application/json"),
                header("Authorization", "Bearer " + raw)),
                genericBody));
        snippets.put("openapi", curl(origin, "/api/open/trigger", List.of(
                header("Content-Type", "application/json"),
                header("Authorization", "Bearer " + raw)),
                openApiBody));
        return snippets;
    }

    private Sample sample(TriggerToken token) {
        Project project = null;
        if (TriggerTokenFormat.SCOPE_PROJECT.equals(token.getScopeType()) && token.getScopeId() != null) {
            project = projectRepository.findById(token.getScopeId())
                    .filter(p -> p.getDeletedAt() == null).orElse(null);
        } else if (TriggerTokenFormat.SCOPE_ENVIRONMENT.equals(token.getScopeType())
                && token.getScopeId() != null) {
            for (TriggerConfig config : configRepository
                    .findByEnvironmentIdAndDeleteBatchIdOrderByIdAsc(token.getScopeId(), 0L)) {
                Project candidate = projectRepository.findById(config.getProjectId())
                        .filter(p -> p.getDeletedAt() == null).orElse(null);
                if (candidate != null) {
                    project = candidate;
                    break;
                }
            }
        }
        if (project == null) {
            List<Project> projects = projectRepository.findByDeletedAtIsNullOrderByIdDesc();
            if (!projects.isEmpty()) {
                project = projects.get(0);
            }
        }
        if (project == null) {
            return new Sample(null, "https://github.com/example/repo", "example/repo");
        }
        return new Sample(project.getId(), project.getRepoUrl(), "group/" + project.getName());
    }

    private String githubBody(Sample sample) {
        Map<String, Object> repo = new LinkedHashMap<>();
        repo.put("html_url", sample.repoUrl);
        repo.put("clone_url", sample.repoUrl);
        repo.put("full_name", sample.repoName);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ref", "refs/heads/" + SAMPLE_BRANCH);
        body.put("after", SAMPLE_COMMIT);
        body.put("repository", repo);
        body.put("pusher", Map.of("name", SAMPLE_ACTOR));
        body.put("sender", Map.of("login", SAMPLE_ACTOR));
        return JSONUtil.toJsonStr(body);
    }

    private String gitlabBody(Sample sample) {
        Map<String, Object> project = new LinkedHashMap<>();
        project.put("web_url", sample.repoUrl);
        project.put("path_with_namespace", sample.repoName);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("object_kind", "push");
        body.put("ref", "refs/heads/" + SAMPLE_BRANCH);
        body.put("after", SAMPLE_COMMIT);
        body.put("user", Map.of("username", SAMPLE_ACTOR));
        body.put("project", project);
        return JSONUtil.toJsonStr(body);
    }

    private String giteeBody(Sample sample) {
        Map<String, Object> project = new LinkedHashMap<>();
        project.put("html_url", sample.repoUrl);
        project.put("path_with_namespace", sample.repoName);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ref", "refs/heads/" + SAMPLE_BRANCH);
        body.put("after", SAMPLE_COMMIT);
        body.put("project", project);
        body.put("pusher", Map.of("name", SAMPLE_ACTOR));
        body.put("user", Map.of("name", SAMPLE_ACTOR));
        return JSONUtil.toJsonStr(body);
    }

    private String giteaBody(Sample sample) {
        Map<String, Object> repo = new LinkedHashMap<>();
        repo.put("html_url", sample.repoUrl);
        repo.put("full_name", sample.repoName);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ref", "refs/heads/" + SAMPLE_BRANCH);
        body.put("after", SAMPLE_COMMIT);
        body.put("repository", repo);
        body.put("pusher", Map.of("username", SAMPLE_ACTOR));
        body.put("sender", Map.of("login", SAMPLE_ACTOR));
        return JSONUtil.toJsonStr(body);
    }

    private String genericBody(Sample sample, String delivery) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("projectId", sample.projectId == null ? 0L : sample.projectId);
        body.put("eventType", "PUSH");
        body.put("branch", SAMPLE_BRANCH);
        body.put("commit", SAMPLE_COMMIT);
        body.put("actor", SAMPLE_ACTOR);
        body.put("deliveryId", delivery);
        return JSONUtil.toJsonStr(body);
    }

    private String openApiBody(TriggerToken token, Sample sample) {
        Long ruleId = sampleRuleId(token, sample);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ruleId", ruleId == null ? "<ruleId>" : String.valueOf(ruleId));
        if (ruleId == null && sample.projectId != null) {
            body.put("projectId", sample.projectId);
        }
        body.put("branch", SAMPLE_BRANCH);
        body.put("commit", SAMPLE_COMMIT);
        body.put("actor", SAMPLE_ACTOR);
        body.put("params", Map.of("source", "copy-as"));
        return JSONUtil.toJsonStr(body);
    }

    private Long sampleRuleId(TriggerToken token, Sample sample) {
        List<Long> restrictedEnvIds = TriggerTokenService.parseEnvironmentIds(token.getEnvironmentIds());
        List<TriggerRule> rules = ruleRepository.findByEnabledTrueOrderByIdAsc();
        for (TriggerRule rule : rules) {
            if (rule.getProjectId() == null || rule.getEnvironmentId() == null) {
                continue;
            }
            if (sample.projectId != null && !sample.projectId.equals(rule.getProjectId())) {
                continue;
            }
            if (TriggerTokenFormat.SCOPE_ENVIRONMENT.equals(token.getScopeType())
                    && token.getScopeId() != null && !token.getScopeId().equals(rule.getEnvironmentId())) {
                continue;
            }
            if (!restrictedEnvIds.isEmpty() && !restrictedEnvIds.contains(rule.getEnvironmentId())) {
                continue;
            }
            if (environmentRepository.findByIdAndDeletedAtIsNull(rule.getEnvironmentId()).isEmpty()) {
                continue;
            }
            return rule.getId();
        }
        return null;
    }

    private static String curl(String origin, String path, List<String[]> headers, String body) {
        StringBuilder sb = new StringBuilder("curl -X POST ").append(shellQuote(origin + path));
        for (String[] header : headers) {
            sb.append(" \\\n  -H ").append(shellQuote(header[0] + ": " + header[1]));
        }
        sb.append(" \\\n  -d ").append(shellQuote(body));
        return sb.toString();
    }

    private static String[] header(String name, String value) {
        return new String[]{name, value};
    }

    private static String shellQuote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }

    private record Sample(Long projectId, String repoUrl, String repoName) {
    }
}
