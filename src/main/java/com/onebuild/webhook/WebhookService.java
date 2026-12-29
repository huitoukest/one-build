package com.onebuild.webhook;

import com.onebuild.common.ApiException;
import com.onebuild.common.SnowflakeIdGenerator;
import com.onebuild.config.AppProperties;
import com.onebuild.project.Project;
import com.onebuild.project.ProjectRepository;
import com.onebuild.token.TriggerToken;
import com.onebuild.token.TriggerTokenService;
import com.onebuild.triggerrule.TriggerEventContext;
import com.onebuild.triggerrule.TriggerExecutionService;
import com.onebuild.triggerrule.TriggerHistory;
import com.onebuild.triggerrule.TriggerHistoryService;
import com.onebuild.triggerrule.TriggerRule;
import com.onebuild.triggerrule.TriggerRuleMatcher;
import com.onebuild.triggerrule.TriggerRuleRepository;
import com.onebuild.triggerrule.WebhookDelivery;
import com.onebuild.triggerrule.WebhookDeliveryRepository;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Webhook 统一处理：解析、项目/规则匹配、平台验签/令牌校验、delivery 去重、执行并写历史。 */
@Service
public class WebhookService {

    private final WebhookPayloadParser parser;
    private final TriggerTokenService tokenService;
    private final TriggerRuleRepository ruleRepository;
    private final ProjectRepository projectRepository;
    private final TriggerHistoryService historyService;
    private final TriggerExecutionService executionService;
    private final WebhookDeliveryRepository deliveryRepository;
    private final SnowflakeIdGenerator idGenerator;
    private final AppProperties props;

    public WebhookService(WebhookPayloadParser parser, TriggerTokenService tokenService,
                          TriggerRuleRepository ruleRepository, ProjectRepository projectRepository,
                          TriggerHistoryService historyService, TriggerExecutionService executionService,
                          WebhookDeliveryRepository deliveryRepository, SnowflakeIdGenerator idGenerator,
                          AppProperties props) {
        this.parser = parser;
        this.tokenService = tokenService;
        this.ruleRepository = ruleRepository;
        this.projectRepository = projectRepository;
        this.historyService = historyService;
        this.executionService = executionService;
        this.deliveryRepository = deliveryRepository;
        this.idGenerator = idGenerator;
        this.props = props;
    }

    public Map<String, Object> handle(String rawProvider, Map<String, String> headers, String body) {
        String provider = rawProvider == null ? "" : rawProvider.trim().toLowerCase(Locale.ROOT);
        if (!List.of("github", "gitlab", "gitee", "gitea", "generic").contains(provider)) {
            throw ApiException.notFound("不支持的 Webhook 平台");
        }
        WebhookEvent event = parser.parse(provider, headers, body);
        if (event.eventType() == null) {
            return accepted("IGNORED", null, List.of());
        }
        String prefix = props.getMerge().getBranchPrefix();
        if (event.branch() != null && ((prefix != null && !prefix.isBlank() && event.branch().startsWith(prefix))
                || event.branch().startsWith("auto_merge/"))) {
            return accepted("IGNORED", null, List.of());
        }

        TriggerToken bearer = null;
        if ("generic".equals(provider)) {
            try {
                bearer = tokenService.authenticateBearer(WebhookSignatures.header(headers, "Authorization"));
            } catch (ApiException e) {
                TriggerHistory h = historyService.record(null, event.projectId(), null, "WEBHOOK",
                        event.eventType(), event.summary(), event.deliveryId(), "AUTH_FAILED",
                        e.getMessage(), null, event.actor());
                throw new ApiException(e.getHttpStatus(), e.getCode(), e.getMessage(), historyService.view(h));
            }
        }
        Long resolutionProjectId = event.projectId();
        if (resolutionProjectId == null && bearer != null) {
            if ("PROJECT".equals(bearer.getScopeType())) {
                resolutionProjectId = bearer.getScopeId();
            }
        }
        Project project = resolutionProjectId != null
                ? projectRepository.findById(resolutionProjectId).filter(p -> p.getDeletedAt() == null).orElse(null)
                : resolveProject(event);
        if (project == null) {
            TriggerHistory history = historyService.record(null, resolutionProjectId, null, "WEBHOOK",
                    event.eventType(), event.summary(), event.deliveryId(), "UNMATCHED",
                    "未匹配到项目", null, event.actor());
            if ("generic".equals(provider)) {
                throw new ApiException(400, "BAD_REQUEST", "通用 Webhook 需提供 projectId 或使用项目令牌",
                        historyService.view(history));
            }
            return accepted("UNMATCHED", historyService.view(history), List.of(historyService.view(history)));
        }

        List<TriggerRule> candidates = new ArrayList<>();
        for (TriggerRule rule : ruleRepository.findByEnabledTrueOrderByIdAsc()) {
            if (!event.eventType().equals(rule.getEventType())) continue;
            if (rule.getProjectId() != null && !rule.getProjectId().equals(project.getId())) continue;
            if (!matches(rule, event)) continue;
            candidates.add(rule);
        }
        if (candidates.isEmpty()) {
            TriggerHistory history = historyService.record(null, project.getId(), null, "WEBHOOK",
                    event.eventType(), event.summary(), event.deliveryId(), "UNMATCHED",
                    "未匹配到触发规则", null, event.actor());
            return accepted("UNMATCHED", historyService.view(history), List.of(historyService.view(history)));
        }

        List<TriggerRule> authorized = new ArrayList<>();
        for (TriggerRule rule : candidates) {
            if (authorize(provider, headers, body, bearer, project.getId(), rule, event)) {
                authorized.add(rule);
            }
        }
        if (authorized.isEmpty()) {
            String message = "验签或令牌校验失败";
            TriggerHistory history = historyService.record(null, project.getId(), null, "WEBHOOK",
                    event.eventType(), event.summary(), event.deliveryId(), "SIGNATURE_FAILED",
                    message, null, event.actor());
            if (bearer != null) {
                throw new ApiException(403, "FORBIDDEN", "令牌作用域或生效层级不符", historyService.view(history));
            }
            throw new ApiException(401, "UNAUTHORIZED", message, historyService.view(history));
        }

        if (event.deliveryId() != null && !event.deliveryId().isBlank()) {
            boolean duplicate = false;
            if (deliveryRepository.existsByProviderAndDeliveryId(provider, event.deliveryId())) {
                duplicate = true;
            } else {
                try {
                    WebhookDelivery delivery = new WebhookDelivery();
                    delivery.setId(idGenerator.nextId());
                    delivery.setProvider(provider);
                    delivery.setDeliveryId(event.deliveryId());
                    delivery.setReceivedAt(LocalDateTime.now());
                    deliveryRepository.saveAndFlush(delivery);
                } catch (DataIntegrityViolationException e) {
                    duplicate = true;
                }
            }
            if (duplicate) {
                TriggerRule firstRule = authorized.get(0);
                TriggerHistory history = historyService.record(firstRule, project.getId(),
                        firstRule.getEnvironmentId(), "WEBHOOK", event.eventType(), event.summary(),
                        event.deliveryId(), "DEDUP_SKIPPED", "重复投递已忽略", null, event.actor());
                Map<String, Object> view = historyService.view(history);
                return accepted("DEDUP_SKIPPED", view, List.of(view));
            }
        }

        List<Map<String, Object>> histories = new ArrayList<>();
        for (TriggerRule rule : authorized) {
            TriggerEventContext ctx = new TriggerEventContext(project.getId(), event.branch(), event.tag(),
                    event.commitSha(), event.actor(), event.mrId(), event.paramsJson(), event.summary());
            TriggerHistory history = executionService.execute(rule, "WEBHOOK", ctx, event.actor(),
                    event.deliveryId());
            histories.add(historyService.view(history));
        }
        String status = String.valueOf(histories.get(0).get("result"));
        Map<String, Object> result = accepted(status, histories.get(0), histories);
        boolean allBusy = histories.stream().allMatch(h -> "BUSY_SKIPPED".equals(h.get("result")));
        if (allBusy) {
            throw ApiException.conflict("PROJECT_BUSY", "项目存在运行中任务", result);
        }
        return result;
    }

    private boolean authorize(String provider, Map<String, String> headers, String body, TriggerToken bearer,
                              Long projectId, TriggerRule rule, WebhookEvent event) {
        List<TriggerToken> effective = tokenService.effectiveTokens(projectId, rule.getEnvironmentId());
        if (effective.isEmpty()) {
            return false;
        }
        return switch (provider) {
            case "generic" -> bearer != null && effective.stream()
                    .anyMatch(t -> t.getId().equals(bearer.getId()));
            case "github" -> {
                String signature = WebhookSignatures.header(headers, "X-Hub-Signature-256");
                boolean ok = false;
                for (TriggerToken token : effective) {
                    if (WebhookSignatures.githubValid(signature, tokenService.decrypt(token), body)) {
                        ok = true;
                        break;
                    }
                }
                yield ok;
            }
            case "gitlab" -> {
                String auth = WebhookSignatures.header(headers, "Authorization");
                if (auth != null && auth.regionMatches(true, 0, "Bearer ", 0, 7)) {
                    try {
                        TriggerToken t = tokenService.authenticateBearer(auth);
                        if (effective.stream().anyMatch(x -> x.getId().equals(t.getId()))) {
                            yield true;
                        }
                    } catch (ApiException ignored) {
                        // 无效 Bearer 时继续尝试 X-Gitlab-Token
                    }
                }
                String provided = WebhookSignatures.header(headers, "X-Gitlab-Token");
                boolean ok = false;
                for (TriggerToken token : effective) {
                    if (WebhookSignatures.constantEquals(provided, tokenService.decrypt(token))) {
                        ok = true;
                        break;
                    }
                }
                yield ok;
            }
            case "gitee" -> {
                boolean ok = false;
                for (TriggerToken token : effective) {
                    if (WebhookSignatures.giteeValid(headers, tokenService.decrypt(token), body)) {
                        ok = true;
                        break;
                    }
                }
                yield ok;
            }
            case "gitea" -> {
                String auth = WebhookSignatures.header(headers, "Authorization");
                if (auth != null && auth.regionMatches(true, 0, "Bearer ", 0, 7)) {
                    try {
                        TriggerToken t = tokenService.authenticateBearer(auth);
                        if (effective.stream().anyMatch(x -> x.getId().equals(t.getId()))) {
                            yield true;
                        }
                    } catch (ApiException ignored) {
                        // 无效 Bearer 时继续尝试 X-Gitea-Signature
                    }
                }
                String signature = WebhookSignatures.header(headers, "X-Gitea-Signature");
                boolean ok = false;
                for (TriggerToken token : effective) {
                    if (WebhookSignatures.giteaValid(signature, tokenService.decrypt(token), body)) {
                        ok = true;
                        break;
                    }
                }
                yield ok;
            }
            default -> false;
        };
    }

    private Project resolveProject(WebhookEvent event) {
        String repoUrl = normalizeRepo(event.repoUrl());
        String repoName = event.repoName() == null ? null : event.repoName().trim().toLowerCase(Locale.ROOT);
        if (repoUrl == null && repoName == null) {
            return null;
        }
        for (Project project : projectRepository.findByDeletedAtIsNullOrderByIdDesc()) {
            String projectUrl = normalizeRepo(project.getRepoUrl());
            if (repoUrl != null && repoUrl.equals(projectUrl)) {
                return project;
            }
            if (repoName != null) {
                if (projectUrl != null && (projectUrl.equals(repoName)
                        || projectUrl.endsWith("/" + repoName)
                        || projectUrl.endsWith(":" + repoName))) {
                    return project;
                }
                if (project.getName() != null && project.getName().equalsIgnoreCase(repoName)) {
                    return project;
                }
            }
        }
        return null;
    }

    private static String normalizeRepo(String url) {
        if (url == null || url.isBlank()) return null;
        String value = url.trim().toLowerCase(Locale.ROOT);
        if (value.endsWith(".git")) value = value.substring(0, value.length() - 4);
        while (value.endsWith("/")) value = value.substring(0, value.length() - 1);
        return value;
    }

    private static boolean matches(TriggerRule rule, WebhookEvent event) {
        return switch (rule.getEventType()) {
            case "PUSH" -> TriggerRuleMatcher.pushMatches(rule, event.branch());
            case "TAG" -> event.tag() != null && TriggerRuleMatcher.glob(rule.getTagFilter(), event.tag());
            case "MR_MERGED" -> {
                String source = event.mrSource() != null ? event.mrSource() : event.branch();
                boolean sourceOk = rule.getMrSourceFilter() == null || rule.getMrSourceFilter().isBlank()
                        || (source != null && TriggerRuleMatcher.glob(rule.getMrSourceFilter(), source));
                boolean targetOk = rule.getMrTargetFilter() == null || rule.getMrTargetFilter().isBlank()
                        || (event.mrTarget() != null && TriggerRuleMatcher.glob(rule.getMrTargetFilter(), event.mrTarget()));
                yield sourceOk && targetOk;
            }
            default -> false;
        };
    }

    private static Map<String, Object> accepted(String status, Object first, List<Map<String, Object>> histories) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("accepted", true);
        map.put("status", status);
        if (first != null) {
            map.put("history", first);
        }
        map.put("histories", histories);
        return map;
    }
}
