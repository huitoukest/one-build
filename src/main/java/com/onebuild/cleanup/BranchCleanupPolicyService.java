package com.onebuild.cleanup;

import com.onebuild.common.ApiException;
import com.onebuild.common.CurrentUser;
import com.onebuild.common.Masking;
import com.onebuild.common.OwnerService;
import com.onebuild.config.AppProperties;
import com.onebuild.project.Project;
import com.onebuild.project.ProjectRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/** 清理策略查询、校验与保存（项目覆盖 + 全局默认）。 */
@Service
public class BranchCleanupPolicyService {

    private static final DateTimeFormatter DISPLAY = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final int MAX_REGEX_LENGTH = 512;

    private final BranchCleanupPolicyRepository policyRepository;
    private final ProjectRepository projectRepository;
    private final AppProperties props;
    private final ApplicationContext context;
    private final OwnerService ownerService;

    public BranchCleanupPolicyService(BranchCleanupPolicyRepository policyRepository,
                                      ProjectRepository projectRepository,
                                      AppProperties props) {
        this(policyRepository, projectRepository, props, null, null);
    }

    @Autowired
    public BranchCleanupPolicyService(BranchCleanupPolicyRepository policyRepository,
                                      ProjectRepository projectRepository,
                                      AppProperties props,
                                      ApplicationContext context,
                                      OwnerService ownerService) {
        this.policyRepository = policyRepository;
        this.projectRepository = projectRepository;
        this.props = props;
        this.context = context;
        this.ownerService = ownerService;
    }

    /** 已解析且编译好正则的有效策略。 */
    public record EffectivePolicy(
            boolean enabled, int retentionDays, CleanupTimeBasis timeBasis,
            String includeRegex, String excludeRegex,
            List<CleanupTriggerEvent> triggerEvents,
            int keepLatestCount, String dailyCron, boolean configured,
            String effectiveIncludeRegex, Pattern includePattern, Pattern excludePattern) {

        public boolean matchesInclude(String branch) {
            return includePattern.matcher(branch).find();
        }

        public boolean matchesExclude(String branch) {
            return excludePattern != null && excludePattern.matcher(branch).find();
        }

        public boolean hasEvent(String event) {
            try {
                return triggerEvents.contains(CleanupTriggerEvent.parse(event));
            } catch (ApiException e) {
                return false;
            }
        }
    }

    /** 保存请求；缺失字段沿用当前有效值。 */
    public record PolicyRequest(Boolean enabled, Integer retentionDays, String timeBasis,
                                String includeRegex, String excludeRegex, Object triggerEvents,
                                Integer keepLatestCount) {
        public static PolicyRequest from(Map<String, ?> map) {
            if (map == null) {
                return new PolicyRequest(null, null, null, null, null, null, null);
            }
            return new PolicyRequest(
                    bool(map.get("enabled")),
                    integer(map.get("retentionDays")),
                    string(map.get("timeBasis")),
                    string(map.get("includeRegex")),
                    string(map.get("excludeRegex")),
                    map.get("triggerEvents"),
                    integer(map.get("keepLatestCount")));
        }
    }

    /** 返回项目有效策略视图（未配置时返回全局默认 configured=false）。 */
    public Map<String, Object> getPolicy(Long projectId) {
        Project project = requireActiveProject(projectId);
        BranchCleanupPolicy override = policyRepository.findByProjectId(projectId).orElse(null);
        return view(projectId, resolve(project, override), override);
    }

    /** 校验并保存项目级覆盖策略；返回有效策略视图。 */
    public Map<String, Object> savePolicy(Long projectId, Map<String, ?> request) {
        return savePolicy(projectId, PolicyRequest.from(request));
    }

    public Map<String, Object> savePolicy(Long projectId, PolicyRequest request) {
        Project project = requireActiveProject(projectId);
        BranchCleanupPolicy entity = policyRepository.findByProjectId(projectId).orElse(null);
        EffectivePolicy current = resolve(project, entity);
        PolicyRequest req = request == null ? new PolicyRequest(null, null, null, null, null, null, null) : request;
        LocalDateTime now = LocalDateTime.now();
        boolean created = entity == null;
        if (created) {
            entity = new BranchCleanupPolicy();
            entity.setProjectId(projectId);
            entity.setOwnerId(project.getOwnerId() == null ? OwnerService.SYSTEM_OWNER_ID : project.getOwnerId());
            entity.setCreatedAt(now);
        }
        boolean enabled = req.enabled() != null ? req.enabled() : current.enabled();
        int retentionDays = req.retentionDays() != null ? req.retentionDays() : current.retentionDays();
        String timeBasis = req.timeBasis() != null ? req.timeBasis() : current.timeBasis().name();
        String includeRegex = req.includeRegex() != null ? req.includeRegex() : current.includeRegex();
        String excludeRegex = req.excludeRegex() != null ? req.excludeRegex() : current.excludeRegex();
        Object triggerEvents = req.triggerEvents() != null
                ? req.triggerEvents() : CleanupTriggerEvent.join(current.triggerEvents());
        int keepLatestCount = req.keepLatestCount() != null
                ? req.keepLatestCount() : current.keepLatestCount();

        EffectivePolicy validated = validate(enabled, retentionDays, timeBasis,
                includeRegex, excludeRegex, triggerEvents, keepLatestCount, project);

        entity.setEnabled(validated.enabled());
        entity.setRetentionDays(validated.retentionDays());
        entity.setTimeBasis(validated.timeBasis().name());
        entity.setIncludeRegex(normalizeRegex(validated.includeRegex()));
        entity.setExcludeRegex(normalizeRegex(validated.excludeRegex()));
        entity.setTriggerEvents(CleanupTriggerEvent.join(validated.triggerEvents()));
        entity.setKeepLatestCount(validated.keepLatestCount());
        entity.setUpdatedAt(now);
        entity.setUpdatedBy(CurrentUser.username());
        policyRepository.save(entity);

        CleanupAuditBridge.record(context, "UPDATE", "CLEANUP_POLICY", String.valueOf(projectId),
                "保存清理策略: enabled=" + validated.enabled()
                        + ", retentionDays=" + validated.retentionDays()
                        + ", timeBasis=" + validated.timeBasis()
                        + ", triggerEvents=" + CleanupTriggerEvent.join(validated.triggerEvents())
                        + ", keepLatestCount=" + validated.keepLatestCount()
                        + (created ? ", created=true" : ""));
        return view(projectId, validated, entity);
    }

    /** 解析有效策略（供清理服务与调度器复用）。 */
    public EffectivePolicy resolve(Long projectId) {
        return resolve(projectRepository.findById(projectId).orElse(null),
                policyRepository.findByProjectId(projectId).orElse(null));
    }

    public EffectivePolicy resolve(Project project) {
        Long projectId = project == null ? null : project.getId();
        return resolve(project, projectId == null ? null
                : policyRepository.findByProjectId(projectId).orElse(null));
    }

    public EffectivePolicy resolve(BranchCleanupPolicy override) {
        return resolve(null, override);
    }

    public EffectivePolicy resolve(Project project, BranchCleanupPolicy override) {
        CleanupDefaults.CleanupConfig defaults = CleanupDefaults.from(props);
        boolean enabled = override != null && override.getEnabled() != null
                ? override.getEnabled() : defaults.enabled();
        int retentionDays = override != null && override.getRetentionDays() != null
                ? override.getRetentionDays() : defaults.retentionDays();
        CleanupTimeBasis timeBasis = override != null && override.getTimeBasis() != null
                ? CleanupTimeBasis.parse(override.getTimeBasis()) : defaults.timeBasis();
        String includeRegex = override != null && override.getIncludeRegex() != null
                ? override.getIncludeRegex() : defaults.includeRegex();
        String excludeRegex = override != null && override.getExcludeRegex() != null
                ? override.getExcludeRegex() : defaults.excludeRegex();
        List<CleanupTriggerEvent> events = override != null && override.getTriggerEvents() != null
                ? CleanupTriggerEvent.parseList(override.getTriggerEvents()) : defaults.triggerEvents();
        int keepLatestCount = override != null && override.getKeepLatestCount() != null
                ? override.getKeepLatestCount() : defaults.keepLatestCount();
        return build(project, enabled, retentionDays, timeBasis, normalizeRegex(includeRegex),
                normalizeRegex(excludeRegex), events, keepLatestCount, defaults.dailyCron(), override != null);
    }

    /** 纯校验入口：范围、枚举、正则合法性与长度；非法返回 400。 */
    public EffectivePolicy validate(boolean enabled, int retentionDays, String timeBasis,
                                    String includeRegex, String excludeRegex,
                                    Object triggerEvents, int keepLatestCount) {
        return validate(enabled, retentionDays, timeBasis, includeRegex, excludeRegex,
                triggerEvents, keepLatestCount, null);
    }

    public EffectivePolicy validate(boolean enabled, int retentionDays, String timeBasis,
                                    String includeRegex, String excludeRegex,
                                    Object triggerEvents, int keepLatestCount, Project project) {
        if (retentionDays < 1 || retentionDays > 3650) {
            throw ApiException.badRequest("保留天数必须在 1–3650 之间");
        }
        if (keepLatestCount < 0 || keepLatestCount > 1000) {
            throw ApiException.badRequest("保留最近分支数量必须在 0–1000 之间");
        }
        CleanupTimeBasis basis = CleanupTimeBasis.parse(timeBasis);
        String include = normalizeRegex(includeRegex);
        String exclude = normalizeRegex(excludeRegex);
        checkRegex(include, "包含正则");
        checkRegex(exclude, "排除正则");
        List<CleanupTriggerEvent> events = CleanupTriggerEvent.parseList(triggerEvents);
        CleanupDefaults.CleanupConfig defaults = CleanupDefaults.from(props);
        return build(project, enabled, retentionDays, basis, include, exclude, events,
                keepLatestCount, defaults.dailyCron(), true);
    }

    private EffectivePolicy build(Project project, boolean enabled, int retentionDays,
                                  CleanupTimeBasis timeBasis,
                                  String includeRegex, String excludeRegex,
                                  List<CleanupTriggerEvent> events, int keepLatestCount,
                                  String dailyCron, boolean configured) {
        if (events.isEmpty()) {
            throw ApiException.badRequest("清理触发事件不能为空");
        }
        String prefix = defaultIncludePrefix(project);
        String effectiveInclude = includeRegex == null || includeRegex.isBlank()
                ? "^" + Pattern.quote(prefix == null ? "" : prefix) + ".*"
                : includeRegex;
        Pattern includePattern = compilePattern(effectiveInclude, "包含正则");
        Pattern excludePattern = compilePattern(excludeRegex, "排除正则");
        return new EffectivePolicy(enabled, retentionDays, timeBasis, includeRegex, excludeRegex,
                List.copyOf(events), keepLatestCount, dailyCron, configured,
                effectiveInclude, includePattern, excludePattern);
    }

    private String defaultIncludePrefix(Project project) {
        if (project != null
                && com.onebuild.project.RepoType.of(project.getRepoType())
                == com.onebuild.project.RepoType.SVN) {
            String root = props.getSvn() == null ? null : props.getSvn().getBranchesRoot();
            String dir = com.onebuild.svn.SvnPaths.targetPrefixDir(root, props.getMerge().getBranchPrefix());
            return dir + "/";
        }
        return props.getMerge().getBranchPrefix();
    }

    private static void checkRegex(String regex, String label) {
        if (regex != null && !regex.isBlank()) {
            if (regex.length() > MAX_REGEX_LENGTH) {
                throw ApiException.badRequest(label + "长度不能超过 " + MAX_REGEX_LENGTH);
            }
            try {
                Pattern.compile(regex);
            } catch (PatternSyntaxException e) {
                throw ApiException.badRequest(label + "不是合法正则: "
                        + Masking.mask(e.getDescription()));
            }
        }
    }

    private static Pattern compilePattern(String regex, String label) {
        if (regex == null || regex.isBlank()) {
            return null;
        }
        try {
            return Pattern.compile(regex);
        } catch (PatternSyntaxException e) {
            throw ApiException.badRequest(label + "不是合法正则: " + Masking.mask(e.getDescription()));
        }
    }

    private Project requireActiveProject(Long projectId) {
        if (projectId == null) {
            throw ApiException.badRequest("项目 ID 不能为空");
        }
        Project project = projectRepository.findById(projectId)
                .orElseThrow(() -> ApiException.notFound("项目不存在"));
        if (project.getDeletedAt() != null) {
            throw ApiException.notFound("项目不存在或已删除");
        }
        if (ownerService != null && CurrentUser.isAdmin() && !CurrentUser.isSuperAdmin()
                && !ownerService.canManageOwned(project.getOwnerId())) {
            throw ApiException.forbidden("无权限访问该项目清理策略");
        }
        return project;
    }

    public Map<String, Object> view(Long projectId, EffectivePolicy policy, BranchCleanupPolicy raw) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("projectId", projectId);
        result.put("configured", policy.configured());
        result.put("enabled", policy.enabled());
        result.put("retentionDays", policy.retentionDays());
        result.put("timeBasis", policy.timeBasis().name());
        result.put("includeRegex", policy.includeRegex());
        result.put("excludeRegex", policy.excludeRegex());
        List<String> events = new ArrayList<>();
        for (CleanupTriggerEvent event : policy.triggerEvents()) {
            events.add(event.name());
        }
        result.put("triggerEvents", events);
        result.put("triggerEventsText", CleanupTriggerEvent.join(policy.triggerEvents()));
        result.put("keepLatestCount", policy.keepLatestCount());
        result.put("effectiveIncludeRegex", policy.effectiveIncludeRegex());
        result.put("dailyCron", policy.dailyCron());
        if (raw != null) {
            result.put("ownerId", raw.getOwnerId() == null ? OwnerService.SYSTEM_OWNER_ID : raw.getOwnerId());
            result.put("ownerName", ownerService == null ? null : ownerService.ownerName(raw.getOwnerId()));
            result.put("createdAt", format(raw.getCreatedAt()));
            result.put("updatedAt", format(raw.getUpdatedAt()));
            result.put("updatedBy", raw.getUpdatedBy());
        }
        return result;
    }

    static String format(LocalDateTime time) {
        return time == null ? null : DISPLAY.format(time);
    }

    private static String normalizeRegex(String value) {
        return value == null || value.isBlank() ? "" : value.trim();
    }

    private static Boolean bool(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Boolean bool) {
            return bool;
        }
        return Boolean.valueOf(String.valueOf(value).trim());
    }

    private static Integer integer(Object value) {
        if (value == null || (value instanceof String text && text.isBlank())) {
            return null;
        }
        if (value instanceof Number number) {
            return number.intValue();
        }
        try {
            return Integer.valueOf(String.valueOf(value).trim());
        } catch (NumberFormatException e) {
            throw ApiException.badRequest("数值字段非法: " + Masking.mask(String.valueOf(value)));
        }
    }

    private static String string(Object value) {
        return value == null ? null : String.valueOf(value);
    }
}
