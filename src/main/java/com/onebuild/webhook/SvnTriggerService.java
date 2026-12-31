package com.onebuild.webhook;

import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.onebuild.common.ApiException;
import com.onebuild.common.Masking;
import com.onebuild.common.SnowflakeIdGenerator;
import com.onebuild.config.AppProperties;
import com.onebuild.project.Project;
import com.onebuild.project.ProjectRepository;
import com.onebuild.project.RepoType;
import com.onebuild.svn.SvnChangedPath;
import com.onebuild.svn.SvnPaths;
import com.onebuild.svn.SvnRevision;
import com.onebuild.svn.SvnService;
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

/** SVN 触发事件：post-commit hook 入站与修订轮询共用的规则匹配/令牌校验/去重/历史/任务创建逻辑。 */
@Service
public class SvnTriggerService {

    private final SvnService svnService;
    private final TriggerTokenService tokenService;
    private final TriggerRuleRepository ruleRepository;
    private final ProjectRepository projectRepository;
    private final TriggerHistoryService historyService;
    private final TriggerExecutionService executionService;
    private final WebhookDeliveryRepository deliveryRepository;
    private final SnowflakeIdGenerator idGenerator;
    private final AppProperties props;
    private final TriggerParamsService triggerParamsService;

    public SvnTriggerService(SvnService svnService, TriggerTokenService tokenService,
                             TriggerRuleRepository ruleRepository, ProjectRepository projectRepository,
                             TriggerHistoryService historyService, TriggerExecutionService executionService,
                             WebhookDeliveryRepository deliveryRepository,
                             SnowflakeIdGenerator idGenerator, AppProperties props,
                             TriggerParamsService triggerParamsService) {
        this.svnService = svnService;
        this.tokenService = tokenService;
        this.ruleRepository = ruleRepository;
        this.projectRepository = projectRepository;
        this.historyService = historyService;
        this.executionService = executionService;
        this.deliveryRepository = deliveryRepository;
        this.idGenerator = idGenerator;
        this.props = props;
        this.triggerParamsService = triggerParamsService;
    }

    /** POST /api/webhooks/svn：Bearer 令牌校验 → 项目/修订解析 → 规则匹配/鉴权/去重/执行。 */
    public Map<String, Object> handleHook(Map<String, String> headers, String body) {
        String authorization = header(headers, "Authorization");
        TriggerToken token;
        try {
            token = tokenService.authenticateBearer(authorization);
        } catch (ApiException e) {
            TriggerHistory h = historyService.record(null, null, null, "WEBHOOK", "SVN_COMMIT", null,
                    null, "AUTH_FAILED", e.getMessage(), null, null);
            throw new ApiException(e.getHttpStatus(), e.getCode(), e.getMessage(), historyService.view(h));
        }
        JSONObject root;
        try {
            root = JSONUtil.parseObj(body == null || body.isBlank() ? "{}" : body);
        } catch (Exception e) {
            throw ApiException.badRequest("SVN hook JSON 解析失败");
        }
        Long projectId = parseOptionalLong(root.get("projectId"));
        String repository = text(root.get("repository"));
        Project project = resolveProject(projectId, repository, token);
        if (project == null) {
            TriggerHistory h = historyService.record(null, projectId, null, "WEBHOOK", "SVN_COMMIT",
                    "repository=" + (repository == null ? "" : Masking.mask(repository)), null,
                    "UNMATCHED", "未匹配到 SVN 项目", null, null);
            throw new ApiException(400, "BAD_REQUEST", "未匹配到 SVN 项目", historyService.view(h));
        }
        Long revision = parseRevision(root.get("revision"));
        if (revision == null) {
            TriggerHistory h = historyService.record(null, project.getId(), null, "WEBHOOK", "SVN_COMMIT",
                    "invalid revision", null, "ERROR", "revision 必须为正整数", null, null);
            throw new ApiException(400, "BAD_REQUEST", "revision 必须为正整数", historyService.view(h));
        }
        SvnRevision revisionInfo;
        try {
            revisionInfo = svnService.logRevision(project, revision);
        } catch (ApiException e) {
            TriggerHistory h = historyService.record(null, project.getId(), null, "WEBHOOK", "SVN_COMMIT",
                    "revision=r" + revision, String.valueOf(revision), "ERROR", e.getMessage(), null, null);
            throw new ApiException(400, "BAD_REQUEST", e.getMessage(), historyService.view(h));
        }
        if (revisionInfo == null) {
            TriggerHistory h = historyService.record(null, project.getId(), null, "WEBHOOK", "SVN_COMMIT",
                    "revision=r" + revision, String.valueOf(revision), "UNMATCHED",
                    "SVN 修订不存在: r" + revision, null, null);
            throw new ApiException(400, "BAD_REQUEST", "SVN 修订不存在: r" + revision, historyService.view(h));
        }
        List<Map<String, Object>> histories = matchAndExecute(project, revisionInfo, "WEBHOOK", token);
        if (histories.isEmpty()) {
            return accepted("UNMATCHED", null, histories);
        }
        String status = String.valueOf(histories.get(0).get("result"));
        Map<String, Object> result = accepted(status, histories.get(0), histories);
        boolean allBusy = histories.stream().allMatch(h -> "BUSY_SKIPPED".equals(h.get("result")));
        if (allBusy) {
            throw ApiException.conflict("PROJECT_BUSY", "项目存在运行中任务", result);
        }
        return result;
    }

    /** 轮询兜底：内部触发，不要求外部令牌；与 hook 共用规则/去重/历史/忙碌跳过逻辑。 */
    public List<Map<String, Object>> processPolledRevision(Project project, SvnRevision revisionInfo) {
        return matchAndExecute(project, revisionInfo, "SVN_POLL", null);
    }

    private List<Map<String, Object>> matchAndExecute(Project project, SvnRevision revisionInfo,
                                                      String source, TriggerToken bearer) {
        String autoTargetPrefix = SvnPaths.targetPrefixDir(
                props.getSvn() == null ? null : props.getSvn().getBranchesRoot(),
                props.getMerge().getBranchPrefix());
        List<SvnChangedPath> changedPaths = revisionInfo.changedPaths() == null
                ? List.of() : revisionInfo.changedPaths();
        String summary = summary(revisionInfo);
        List<TriggerRule> candidates = new ArrayList<>();
        for (TriggerRule rule : ruleRepository.findByEnabledTrueOrderByIdAsc()) {
            if (!"SVN_COMMIT".equals(rule.getEventType())) {
                continue;
            }
            if (rule.getProjectId() != null && !rule.getProjectId().equals(project.getId())) {
                continue;
            }
            if (rule.getProjectId() == null && !TriggerRuleMatcher.unboundRuleAllowed(rule, project)) {
                continue;
            }
            if (TriggerRuleMatcher.svnMatches(rule, changedPaths, autoTargetPrefix)) {
                candidates.add(rule);
            }
        }
        if (candidates.isEmpty()) {
            TriggerHistory h = historyService.record(null, project.getId(), null, source, "SVN_COMMIT",
                    summary, deliveryId(project, revisionInfo), "UNMATCHED", "未匹配到触发规则",
                    null, revisionInfo.author());
            List<Map<String, Object>> list = new ArrayList<>();
            list.add(historyService.view(h));
            return list;
        }
        List<TriggerRule> authorized = new ArrayList<>();
        if (bearer == null) {
            authorized.addAll(candidates);
        } else {
            for (TriggerRule rule : candidates) {
                List<TriggerToken> effective = tokenService.effectiveTokens(project.getId(),
                        rule.getEnvironmentId());
                if (effective.stream().anyMatch(t -> t.getId().equals(bearer.getId()))) {
                    authorized.add(rule);
                }
            }
            if (authorized.isEmpty()) {
                TriggerHistory h = historyService.record(null, project.getId(), null, source,
                        "SVN_COMMIT", summary, deliveryId(project, revisionInfo), "SIGNATURE_FAILED",
                        "令牌作用域或生效层级不符", null, revisionInfo.author());
                throw new ApiException(403, "FORBIDDEN", "令牌作用域或生效层级不符",
                        historyService.view(h));
            }
        }
        String deliveryId = deliveryId(project, revisionInfo);
        boolean duplicate = deliveryRepository.existsByProviderAndDeliveryId("svn", deliveryId);
        if (!duplicate) {
            try {
                WebhookDelivery delivery = new WebhookDelivery();
                delivery.setId(idGenerator.nextId());
                delivery.setProvider("svn");
                delivery.setDeliveryId(deliveryId);
                delivery.setReceivedAt(LocalDateTime.now());
                deliveryRepository.saveAndFlush(delivery);
            } catch (DataIntegrityViolationException e) {
                duplicate = true;
            }
        }
        if (duplicate) {
            TriggerRule first = authorized.get(0);
            TriggerHistory h = historyService.record(first, project.getId(), first.getEnvironmentId(),
                    source, "SVN_COMMIT", summary, deliveryId, "DEDUP_SKIPPED", "重复投递已忽略",
                    null, revisionInfo.author());
            List<Map<String, Object>> list = new ArrayList<>();
            list.add(historyService.view(h));
            return list;
        }
        // 基线为 null 时首次 hook 建立基线；此后仅连续修订推进，避免乱序 hook 跳过中间修订；重复投递不推进。
        advanceLastRevision(project, revisionInfo.revision());
        List<Map<String, Object>> histories = new ArrayList<>();
        String changedPathsJson = changedPathsJson(changedPaths);
        String paramsJson = triggerParamsService.normalize(Map.of(
                "revision", revisionInfo.revision(),
                "changedPaths", changedPathsJson == null ? List.of() : changedPaths.stream()
                        .map(SvnChangedPath::path).toList()));
        for (TriggerRule rule : authorized) {
            String matchedPath = TriggerRuleMatcher.firstMatchedSvnPath(rule, changedPaths, autoTargetPrefix);
            TriggerEventContext ctx = new TriggerEventContext(project.getId(), matchedPath, null, null,
                    revisionInfo.author(), null, paramsJson, summary, revisionInfo.revision(), changedPathsJson);
            TriggerHistory history = executionService.execute(rule, source, ctx, revisionInfo.author(),
                    deliveryId);
            histories.add(historyService.view(history));
        }
        return histories;
    }

    private void advanceLastRevision(Project project, long revision) {
        try {
            Long current = project.getSvnLastRevision();
            if (current == null || revision == current + 1) {
                project.setSvnLastRevision(revision);
                projectRepository.save(project);
            }
        } catch (Exception ignored) {
        }
    }

    private Project resolveProject(Long projectId, String repository, TriggerToken token) {
        if (projectId != null) {
            return projectRepository.findById(projectId)
                    .filter(p -> p.getDeletedAt() == null)
                    .filter(p -> RepoType.of(p.getRepoType()) == RepoType.SVN)
                    .orElse(null);
        }
        if (repository != null && !repository.isBlank()) {
            String target = normalizeRepoCompare(repository);
            for (Project project : projectRepository.findByDeletedAtIsNullOrderByIdDesc()) {
                if (RepoType.of(project.getRepoType()) != RepoType.SVN) {
                    continue;
                }
                if (target.equals(normalizeRepoCompare(project.getRepoUrl()))) {
                    return project;
                }
            }
        }
        if (token != null && "PROJECT".equals(token.getScopeType()) && token.getScopeId() != null) {
            return projectRepository.findById(token.getScopeId())
                    .filter(p -> p.getDeletedAt() == null)
                    .filter(p -> RepoType.of(p.getRepoType()) == RepoType.SVN)
                    .orElse(null);
        }
        return null;
    }

    private static String normalizeRepoCompare(String raw) {
        String value = raw == null ? "" : raw.trim().replace('\\', '/');
        if (value.toLowerCase(Locale.ROOT).startsWith("file:///")) {
            value = value.substring("file://".length());
        }
        if (value.matches("^/[A-Za-z]:.*")) {
            value = value.substring(1);
        }
        while (value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        return value.toLowerCase(Locale.ROOT);
    }

    private static Long parseOptionalLong(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number n) {
            return n.longValue();
        }
        String text = String.valueOf(value).trim();
        if (text.isEmpty()) {
            return null;
        }
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Long parseRevision(Object value) {
        Long parsed = parseOptionalLong(value);
        if (parsed == null || parsed <= 0) {
            return null;
        }
        if (value instanceof Number n && n.doubleValue() != n.longValue()) {
            return null;
        }
        return parsed;
    }

    private static String text(Object value) {
        if (value == null) {
            return null;
        }
        String s = String.valueOf(value).trim();
        return s.isEmpty() ? null : s;
    }

    private static String header(Map<String, String> headers, String name) {
        if (headers == null) {
            return null;
        }
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(name)) {
                String v = entry.getValue();
                return v == null || v.isBlank() ? null : v.trim();
            }
        }
        return null;
    }

    private static String deliveryId(Project project, SvnRevision revision) {
        return project.getId() + ":" + revision.revision();
    }

    private static String changedPathsJson(List<SvnChangedPath> paths) {
        List<String> list = new ArrayList<>();
        for (SvnChangedPath path : paths) {
            if (path != null && path.path() != null) {
                list.add(path.path());
                if (list.size() >= 200) {
                    break;
                }
            }
        }
        return JSONUtil.toJsonStr(list);
    }

    private static String summary(SvnRevision revision) {
        List<String> parts = new ArrayList<>();
        parts.add("SVN_COMMIT");
        parts.add("revision=r" + revision.revision());
        if (revision.author() != null && !revision.author().isBlank()) {
            parts.add("actor=" + revision.author());
        }
        List<SvnChangedPath> paths = revision.changedPaths() == null ? List.of() : revision.changedPaths();
        if (!paths.isEmpty()) {
            List<String> names = new ArrayList<>();
            for (SvnChangedPath p : paths) {
                if (names.size() >= 5) {
                    break;
                }
                if (p != null && p.path() != null) {
                    names.add(p.path());
                }
            }
            String pathsText = String.join(",", names) + (paths.size() > 5 ? ",..." : "");
            parts.add("paths=" + pathsText);
        }
        return String.join(" · ", parts);
    }

    private static Map<String, Object> accepted(String status, Object first,
                                                List<Map<String, Object>> histories) {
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
