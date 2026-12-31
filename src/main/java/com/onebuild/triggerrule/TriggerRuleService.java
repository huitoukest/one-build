package com.onebuild.triggerrule;

import com.onebuild.audit.AuditService;
import com.onebuild.common.ApiException;
import com.onebuild.common.CurrentUser;
import com.onebuild.common.OwnerService;
import com.onebuild.common.PageResult;
import com.onebuild.common.Sha256Util;
import com.onebuild.common.SnowflakeIdGenerator;
import com.onebuild.config.AppProperties;
import com.onebuild.environment.Environment;
import com.onebuild.environment.EnvironmentRepository;
import com.onebuild.project.Project;
import com.onebuild.project.ProjectRepository;
import com.onebuild.project.RepoType;
import com.onebuild.svn.SvnPaths;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** 统一触发规则 CRUD、唯一条件防重、Cron 预览与立即执行。 */
@Service
public class TriggerRuleService {

    private static final DateTimeFormatter SPACE_DATE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final int MAX_NAME_LENGTH = 128;
    private static final int MAX_PAGE_SIZE = 100;

    private final TriggerRuleRepository repository;
    private final TriggerHistoryRepository historyRepository;
    private final EnvironmentRepository environmentRepository;
    private final ProjectRepository projectRepository;
    private final AppProperties props;
    private final SnowflakeIdGenerator idGenerator;
    private final OwnerService ownerService;
    private final AuditService auditService;
    private final TriggerExecutionService executionService;
    private final TriggerScheduler scheduler;

    public TriggerRuleService(TriggerRuleRepository repository, TriggerHistoryRepository historyRepository,
                              EnvironmentRepository environmentRepository, ProjectRepository projectRepository,
                              AppProperties props, SnowflakeIdGenerator idGenerator, OwnerService ownerService,
                              AuditService auditService, TriggerExecutionService executionService,
                              TriggerScheduler scheduler) {
        this.repository = repository;
        this.historyRepository = historyRepository;
        this.environmentRepository = environmentRepository;
        this.projectRepository = projectRepository;
        this.props = props;
        this.idGenerator = idGenerator;
        this.ownerService = ownerService;
        this.auditService = auditService;
        this.executionService = executionService;
        this.scheduler = scheduler;
    }

    public record RuleInput(String name, Long environmentId, Long projectId, List<String> sourceBranches,
                            String eventType, String branchFilter, String tagFilter,
                            String mrSourceFilter, String mrTargetFilter, String pathFilter,
                            String cronExpression, Boolean enabled) {

        /** 兼容 2.5 调用方（无 pathFilter）。 */
        public RuleInput(String name, Long environmentId, Long projectId, List<String> sourceBranches,
                         String eventType, String branchFilter, String tagFilter,
                         String mrSourceFilter, String mrTargetFilter, String cronExpression,
                         Boolean enabled) {
            this(name, environmentId, projectId, sourceBranches, eventType, branchFilter, tagFilter,
                    mrSourceFilter, mrTargetFilter, null, cronExpression, enabled);
        }
    }

    public Map<String, Object> create(RuleInput input) {
        Normalized n = validate(input);
        if (repository.existsByConditionKey(n.conditionKey())) {
            throw ApiException.conflict("RULE_EXISTS", "相同唯一条件的触发规则已存在", null);
        }
        LocalDateTime now = LocalDateTime.now();
        TriggerRule rule = new TriggerRule();
        rule.setId(idGenerator.nextId());
        apply(rule, input, n);
        rule.setOwnerId(ownerService.currentOwnerId());
        rule.setCreatedBy(CurrentUser.username());
        rule.setCreatedAt(now);
        rule.setUpdatedAt(now);
        TriggerRule saved;
        try {
            saved = repository.save(rule);
        } catch (DataIntegrityViolationException e) {
            throw ApiException.conflict("RULE_EXISTS", "相同唯一条件的触发规则已存在", null);
        }
        auditService.record("CREATE", "TRIGGER_RULE", String.valueOf(saved.getId()),
                "创建触发规则 " + saved.getName() + "（" + saved.getEventType() + "，"
                        + n.conditionKey().substring(0, 8) + "）");
        reloadScheduler();
        return view(saved);
    }

    public Map<String, Object> update(Long id, RuleInput input) {
        TriggerRule rule = requireRule(id);
        Normalized n = validate(input);
        TriggerRule existing = repository.findByConditionKey(n.conditionKey()).orElse(null);
        if (existing != null && !existing.getId().equals(id)) {
            throw ApiException.conflict("RULE_EXISTS", "相同唯一条件的触发规则已存在", null);
        }
        apply(rule, input, n);
        rule.setUpdatedAt(LocalDateTime.now());
        TriggerRule saved;
        try {
            saved = repository.save(rule);
        } catch (DataIntegrityViolationException e) {
            throw ApiException.conflict("RULE_EXISTS", "相同唯一条件的触发规则已存在", null);
        }
        auditService.record("UPDATE", "TRIGGER_RULE", String.valueOf(saved.getId()),
                "更新触发规则 " + saved.getName());
        reloadScheduler();
        return view(saved);
    }

    public Map<String, Object> setEnabled(Long id, Boolean enabled) {
        if (enabled == null) {
            throw ApiException.badRequest("enabled 不能为空");
        }
        TriggerRule rule = requireRule(id);
        rule.setEnabled(enabled);
        rule.setUpdatedAt(LocalDateTime.now());
        TriggerRule saved = repository.save(rule);
        auditService.record("TOGGLE", "TRIGGER_RULE", String.valueOf(saved.getId()),
                (enabled ? "启用" : "停用") + "触发规则 " + saved.getName());
        reloadScheduler();
        return view(saved);
    }

    public void delete(Long id) {
        TriggerRule rule = requireRule(id);
        repository.delete(rule);
        auditService.record("DELETE", "TRIGGER_RULE", String.valueOf(rule.getId()),
                "删除触发规则 " + rule.getName());
        reloadScheduler();
    }

    public PageResult<Map<String, Object>> list(String keyword, Long environmentId, Long projectId,
                                                String eventType, Boolean enabled, int page, int size) {
        int safePage = Math.max(0, page);
        int safeSize = size < 1 ? 20 : Math.min(size, MAX_PAGE_SIZE);
        String kw = keyword == null ? "" : keyword.trim().toLowerCase(Locale.ROOT);
        List<TriggerRule> rules = repository.findAllByOrderByIdDesc();
        if (CurrentUser.isAdmin() && !CurrentUser.isSuperAdmin()) {
            rules = rules.stream().filter(r -> ownerService.canManageOwned(r.getOwnerId())).toList();
        }
        List<TriggerRule> filtered = new ArrayList<>();
        for (TriggerRule rule : rules) {
            if (environmentId != null && !environmentId.equals(rule.getEnvironmentId())) continue;
            if (projectId != null && !projectId.equals(rule.getProjectId())) continue;
            if (enabled != null && !enabled.equals(Boolean.TRUE.equals(rule.getEnabled()))) continue;
            if (eventType != null && !eventType.isBlank()
                    && !eventType.trim().equalsIgnoreCase(rule.getEventType())) continue;
            if (!kw.isEmpty()) {
                String hay = (rule.getName() + " " + rule.getEventType() + " " + nvl(rule.getSourceBranches())
                        + " " + nvl(rule.getBranchFilter()) + " " + nvl(rule.getTagFilter())
                        + " " + nvl(rule.getMrSourceFilter()) + " " + nvl(rule.getMrTargetFilter())
                        + " " + nvl(rule.getPathFilter())
                        + " " + nvl(rule.getCronExpression())).toLowerCase(Locale.ROOT);
                if (!hay.contains(kw)) continue;
            }
            filtered.add(rule);
        }
        long total = filtered.size();
        int from = Math.min(filtered.size(), safePage * safeSize);
        int to = Math.min(filtered.size(), from + safeSize);
        List<Map<String, Object>> items = filtered.subList(from, to).stream().map(this::view).toList();
        return new PageResult<>(total, safePage, safeSize, items);
    }

    public Map<String, Object> cronPreview(String expression) {
        String value = expression == null ? "" : expression.trim();
        if (value.isEmpty()) {
            throw ApiException.badRequest("Cron 表达式不能为空");
        }
        CronExpression cron;
        try {
            cron = CronExpression.parse(value);
        } catch (Exception e) {
            throw ApiException.badRequest("Cron 表达式非法（Spring 6 段：秒 分 时 日 月 周）");
        }
        ZoneId zone = ZoneId.systemDefault();
        LocalDateTime cursor = LocalDateTime.now(zone);
        List<String> next = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            cursor = cron.next(cursor);
            if (cursor == null) break;
            next.add(cursor.format(SPACE_DATE_TIME));
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("valid", true);
        result.put("expression", value);
        result.put("timezone", zone.getId());
        result.put("next", next);
        return result;
    }

    public Map<String, Object> runNow(Long id) {
        TriggerRule rule = requireRule(id);
        if (rule.getProjectId() == null) {
            throw ApiException.badRequest("规则未绑定项目，无法立即执行");
        }
        if (!Boolean.TRUE.equals(rule.getEnabled())) {
            throw ApiException.badRequest("规则已停用");
        }
        String branch = null;
        String tag = null;
        if ("PUSH".equals(rule.getEventType())) {
            String filter = rule.getBranchFilter();
            if (filter != null && !filter.contains("*") && !filter.contains("?")) {
                branch = filter;
            } else if (filter == null || filter.isBlank()) {
                List<String> sources = TriggerRuleMatcher.sourceBranches(rule);
                if (sources.size() == 1) {
                    branch = sources.get(0);
                }
            }
        } else if ("TAG".equals(rule.getEventType()) && rule.getTagFilter() != null
                && !rule.getTagFilter().contains("*") && !rule.getTagFilter().contains("?")) {
            tag = rule.getTagFilter();
        } else if ("MR_MERGED".equals(rule.getEventType()) && rule.getMrSourceFilter() != null
                && !rule.getMrSourceFilter().contains("*") && !rule.getMrSourceFilter().contains("?")) {
            branch = rule.getMrSourceFilter();
        } else if ("SVN_COMMIT".equals(rule.getEventType())) {
            List<String> sources = TriggerRuleMatcher.sourceBranches(rule);
            if (sources.size() == 1) {
                branch = sources.get(0);
            }
        }
        TriggerEventContext ctx = new TriggerEventContext(rule.getProjectId(), branch, tag, null,
                CurrentUser.username(), null, null, "MANUAL " + rule.getEventType());
        TriggerHistory history = executionService.execute(rule, "MANUAL", ctx, CurrentUser.username(), null);
        return historyView(history);
    }

    public TriggerRule requireRule(Long id) {
        if (id == null) {
            throw ApiException.notFound("触发规则不存在");
        }
        TriggerRule rule = repository.findById(id)
                .orElseThrow(() -> ApiException.notFound("触发规则不存在"));
        if (CurrentUser.isAdmin() && !CurrentUser.isSuperAdmin()
                && !ownerService.canManageOwned(rule.getOwnerId())) {
            throw ApiException.forbidden("无权限访问该触发规则");
        }
        return rule;
    }

    private Map<String, Object> historyView(TriggerHistory h) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", String.valueOf(h.getId()));
        map.put("ruleId", h.getRuleId() == null ? null : String.valueOf(h.getRuleId()));
        map.put("ruleName", h.getRuleName());
        map.put("source", h.getSource());
        map.put("eventType", h.getEventType());
        map.put("eventSummary", h.getEventSummary());
        map.put("result", h.getResult());
        map.put("errorMsg", h.getErrorMsg());
        map.put("taskId", h.getTaskId());
        map.put("actor", h.getActor());
        map.put("createdAt", h.getCreatedAt());
        return map;
    }

    private void reloadScheduler() {
        try {
            scheduler.reload();
        } catch (Exception e) {
            // 调度刷新失败不影响规则保存
        }
    }

    private record Normalized(List<String> sources, String eventType, String branchFilter, String tagFilter,
                              String mrSourceFilter, String mrTargetFilter, String pathFilter,
                              String cronExpression, String conditionKey) {
    }

    private Normalized validate(RuleInput input) {
        if (input == null) {
            throw ApiException.badRequest("请求体不能为空");
        }
        String name = input.name() == null ? "" : input.name().trim();
        if (name.isEmpty() || name.length() > MAX_NAME_LENGTH) {
            throw ApiException.badRequest("规则名称必填且不超过 " + MAX_NAME_LENGTH + " 字符");
        }
        if (input.environmentId() == null) {
            throw ApiException.badRequest("环境必选");
        }
        Environment environment = environmentRepository.findByIdAndDeletedAtIsNull(input.environmentId())
                .orElseThrow(() -> ApiException.badRequest("环境不存在"));
        if (CurrentUser.isAdmin() && !CurrentUser.isSuperAdmin()
                && !ownerService.canManageOwned(environment.getOwnerId())) {
            throw ApiException.forbidden("普通管理员仅可绑定归属本人的环境");
        }
        Project project = null;
        if (input.projectId() != null) {
            project = projectRepository.findById(input.projectId())
                    .filter(p -> p.getDeletedAt() == null)
                    .orElseThrow(() -> ApiException.badRequest("项目不存在"));
            if (CurrentUser.isAdmin() && !CurrentUser.isSuperAdmin()
                    && !ownerService.canManageOwned(project.getOwnerId())) {
                throw ApiException.forbidden("无权限使用该项目");
            }
        }
        if (project == null && CurrentUser.isAdmin() && !CurrentUser.isSuperAdmin()) {
            throw ApiException.forbidden("普通管理员创建的触发规则必须绑定归属本人的项目");
        }
        TriggerEventType type = TriggerEventType.parse(input.eventType());
        boolean svnProject = project != null && RepoType.of(project.getRepoType()) == RepoType.SVN;
        if (type == TriggerEventType.SVN_COMMIT && project != null && !svnProject) {
            throw ApiException.badRequest("SVN_COMMIT 规则仅支持 SVN 项目");
        }
        if (svnProject && type != TriggerEventType.SVN_COMMIT && type != TriggerEventType.CRON) {
            throw ApiException.badRequest("SVN 项目仅支持 SVN_COMMIT 或 CRON 触发规则");
        }
        List<String> sources;
        if (type == TriggerEventType.SVN_COMMIT) {
            sources = normalizeSvnSources(input.sourceBranches());
        } else {
            sources = normalizeSources(input.sourceBranches());
        }
        if (sources.size() > props.getMerge().getMaxBranches()) {
            throw ApiException.badRequest((type == TriggerEventType.SVN_COMMIT ? "来源路径" : "来源分支")
                    + "数量超过上限: " + props.getMerge().getMaxBranches());
        }
        if (project != null) {
            String base = svnProject ? safeSvnPath(project.getBaseBranch()) : project.getBaseBranch();
            if (base != null && sources.contains(base)) {
                throw ApiException.badRequest(svnProject ? "基准路径不能作为来源路径" : "基准分支不能作为来源分支");
            }
        }
        if (project == null && sources.isEmpty()) {
            throw ApiException.badRequest("项目与来源分支/路径集合至少选择一个");
        }
        String branchFilter = trimToNull(input.branchFilter());
        String tagFilter = trimToNull(input.tagFilter());
        String mrSource = trimToNull(input.mrSourceFilter());
        String mrTarget = trimToNull(input.mrTargetFilter());
        String pathFilter = trimToNull(input.pathFilter());
        String cron = trimToNull(input.cronExpression());
        switch (type) {
            case PUSH -> {
                if (branchFilter == null && sources.isEmpty()) {
                    throw ApiException.badRequest("PUSH 事件必须填写分支过滤或来源分支集合");
                }
                if (branchFilter != null && branchFilter.length() > 256) {
                    throw ApiException.badRequest("分支过滤不能超过 256 字符");
                }
                tagFilter = null; mrSource = null; mrTarget = null; pathFilter = null; cron = null;
            }
            case TAG -> {
                if (tagFilter == null) throw ApiException.badRequest("TAG 事件必须填写 Tag 过滤");
                if (tagFilter.length() > 256) throw ApiException.badRequest("Tag 过滤不能超过 256 字符");
                branchFilter = null; mrSource = null; mrTarget = null; pathFilter = null; cron = null;
            }
            case MR_MERGED -> {
                if (mrSource == null && mrTarget == null) {
                    throw ApiException.badRequest("MR_MERGED 事件至少填写来源分支或目标分支过滤");
                }
                if ((mrSource != null && mrSource.length() > 256)
                        || (mrTarget != null && mrTarget.length() > 256)) {
                    throw ApiException.badRequest("MR 分支过滤不能超过 256 字符");
                }
                branchFilter = null; tagFilter = null; pathFilter = null; cron = null;
            }
            case SVN_COMMIT -> {
                if (pathFilter == null && sources.isEmpty()) {
                    throw ApiException.badRequest("SVN_COMMIT 事件来源路径集合为空时必须填写路径过滤");
                }
                if (pathFilter != null && pathFilter.length() > 256) {
                    throw ApiException.badRequest("路径过滤不能超过 256 字符");
                }
                branchFilter = null; tagFilter = null; mrSource = null; mrTarget = null; cron = null;
            }
            case CRON -> {
                if (project == null) throw ApiException.badRequest("CRON 规则必须绑定项目");
                if (cron == null) throw ApiException.badRequest("CRON 规则必须填写 Cron 表达式");
                if (cron.length() > 128) throw ApiException.badRequest("Cron 表达式不能超过 128 字符");
                try {
                    CronExpression.parse(cron);
                } catch (Exception e) {
                    throw ApiException.badRequest("Cron 表达式非法（Spring 6 段：秒 分 时 日 月 周）");
                }
                branchFilter = null; tagFilter = null; mrSource = null; mrTarget = null; pathFilter = null;
            }
            default -> throw ApiException.badRequest("不支持的事件类型");
        }
        String canonical = environment.getId() + "|" + (project == null ? "" : project.getId()) + "|"
                + String.join(",", sources) + "|" + type.name() + "|" + nvl(branchFilter) + "|"
                + nvl(tagFilter) + "|" + nvl(mrSource) + "|" + nvl(mrTarget) + "|" + nvl(cron)
                + (pathFilter == null ? "" : "|" + pathFilter);
        String key = Sha256Util.hex(canonical);
        return new Normalized(sources, type.name(), branchFilter, tagFilter, mrSource, mrTarget,
                pathFilter, cron, key);
    }

    private void apply(TriggerRule rule, RuleInput input, Normalized n) {
        rule.setName(input.name().trim());
        rule.setEnvironmentId(input.environmentId());
        rule.setProjectId(input.projectId());
        rule.setSourceBranches(String.join(",", n.sources()));
        rule.setEventType(n.eventType());
        rule.setBranchFilter(n.branchFilter());
        rule.setTagFilter(n.tagFilter());
        rule.setMrSourceFilter(n.mrSourceFilter());
        rule.setMrTargetFilter(n.mrTargetFilter());
        rule.setPathFilter(n.pathFilter());
        rule.setCronExpression(n.cronExpression());
        rule.setConditionKey(n.conditionKey());
        rule.setEnabled(input.enabled() == null ? Boolean.TRUE : input.enabled());
    }

    private List<String> normalizeSources(List<String> raw) {
        if (raw == null) {
            return List.of();
        }
        return raw.stream().filter(s -> s != null && !s.isBlank())
                .map(String::trim).distinct().sorted().toList();
    }

    private List<String> normalizeSvnSources(List<String> raw) {
        if (raw == null) {
            return List.of();
        }
        return raw.stream().filter(s -> s != null && !s.isBlank())
                .map(SvnPaths::normalize).distinct().sorted().toList();
    }

    private static String safeSvnPath(String raw) {
        try {
            return SvnPaths.normalize(raw);
        } catch (Exception e) {
            return raw == null ? null : raw.trim();
        }
    }

    private Map<String, Object> view(TriggerRule rule) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", String.valueOf(rule.getId()));
        map.put("name", rule.getName());
        map.put("environmentId", rule.getEnvironmentId());
        map.put("environmentName", environmentRepository.findById(rule.getEnvironmentId())
                .map(Environment::getName).orElse(null));
        map.put("projectId", rule.getProjectId());
        map.put("projectName", rule.getProjectId() == null ? null : projectRepository.findById(rule.getProjectId())
                .filter(p -> p.getDeletedAt() == null).map(Project::getName).orElse(null));
        List<String> sources = new ArrayList<>();
        if (rule.getSourceBranches() != null && !rule.getSourceBranches().isBlank()) {
            for (String part : rule.getSourceBranches().split(",")) {
                if (!part.isBlank()) sources.add(part.trim());
            }
        }
        map.put("sourceBranches", sources);
        map.put("sourceBranchesText", String.join(", ", sources));
        map.put("eventType", rule.getEventType());
        map.put("branchFilter", rule.getBranchFilter());
        map.put("tagFilter", rule.getTagFilter());
        map.put("mrSourceFilter", rule.getMrSourceFilter());
        map.put("mrTargetFilter", rule.getMrTargetFilter());
        map.put("pathFilter", rule.getPathFilter());
        map.put("cronExpression", rule.getCronExpression());
        map.put("filterText", filterText(rule));
        map.put("enabled", Boolean.TRUE.equals(rule.getEnabled()));
        map.put("ownerId", rule.getOwnerId() == null ? OwnerService.SYSTEM_OWNER_ID : rule.getOwnerId());
        map.put("ownerName", ownerService.ownerName(rule.getOwnerId()));
        map.put("createdBy", rule.getCreatedBy());
        map.put("createdAt", rule.getCreatedAt());
        map.put("updatedAt", rule.getUpdatedAt());
        TriggerHistory last = historyRepository.findFirstByRuleIdOrderByCreatedAtDescIdDesc(rule.getId())
                .orElse(null);
        if (last == null) {
            map.put("lastTrigger", null);
        } else {
            Map<String, Object> lt = new LinkedHashMap<>();
            lt.put("createdAt", last.getCreatedAt());
            lt.put("result", last.getResult());
            lt.put("taskId", last.getTaskId());
            map.put("lastTrigger", lt);
        }
        return map;
    }

    private String filterText(TriggerRule rule) {
        return switch (rule.getEventType()) {
            case "PUSH" -> rule.getBranchFilter() != null && !rule.getBranchFilter().isBlank()
                    ? "branch=" + rule.getBranchFilter() : "按来源分支匹配";
            case "TAG" -> "tag=" + nvl(rule.getTagFilter());
            case "MR_MERGED" -> {
                List<String> parts = new ArrayList<>();
                if (rule.getMrSourceFilter() != null) parts.add("source=" + rule.getMrSourceFilter());
                if (rule.getMrTargetFilter() != null) parts.add("target=" + rule.getMrTargetFilter());
                yield String.join(", ", parts);
            }
            case "SVN_COMMIT" -> rule.getPathFilter() != null && !rule.getPathFilter().isBlank()
                    ? "path=" + rule.getPathFilter() : "按来源路径匹配";
            case "CRON" -> nvl(rule.getCronExpression());
            default -> "";
        };
    }

    private static String trimToNull(String value) {
        if (value == null) return null;
        String t = value.trim();
        return t.isEmpty() ? null : t;
    }

    private static String nvl(String value) {
        return value == null ? "" : value;
    }
}
