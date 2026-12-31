package com.onebuild.trigger;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.onebuild.audit.AuditService;
import com.onebuild.common.ApiException;
import com.onebuild.common.CurrentUser;
import com.onebuild.common.OwnerService;
import com.onebuild.common.PathGuard;
import com.onebuild.config.AppProperties;
import com.onebuild.environment.EnvAssembler;
import com.onebuild.environment.Environment;
import com.onebuild.environment.EnvironmentRepository;
import com.onebuild.environment.PersonalEnvService;
import com.onebuild.exec.ScriptExecutor;
import com.onebuild.exec.StepExpressionEvaluator;
import com.onebuild.exec.StepExpressionRoot;
import com.onebuild.git.GitCommandRunner;
import com.onebuild.git.GitResult;
import com.onebuild.git.GitService;
import com.onebuild.project.Project;
import com.onebuild.project.ProjectRepository;
import com.onebuild.project.RepoType;
import com.onebuild.svn.SvnService;
import com.onebuild.task.MergeTaskRepository;
import com.onebuild.task.ProjectLockRepository;
import com.onebuild.task.TaskEnums;
import com.onebuild.task.TaskStep;
import com.onebuild.verify.VerificationConfig;
import com.onebuild.verify.VerificationService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 触发配置与统一步骤服务（INIT 单钩子已移除，类型 1/3/4 统一 CRUD，类型 2 系统内置）。 */
@Service
public class TriggerService {

    private static final Long ACTIVE_BATCH = 0L;

    private final TriggerConfigRepository configRepository;
    private final TriggerStepRepository stepRepository;
    private final StepCatalogService stepCatalogService;
    private final ProjectRepository projectRepository;
    private final EnvironmentRepository environmentRepository;
    private final MergeTaskRepository mergeTaskRepository;
    private final ProjectLockRepository lockRepository;
    private final GitService gitService;
    private final SvnService svnService;
    private final GitCommandRunner runner;
    private final ScriptExecutor scriptExecutor;
    private final StepExpressionEvaluator expressionEvaluator;
    private final EnvAssembler envAssembler;
    private final PersonalEnvService personalEnvService;
    private final VerificationService verificationService;
    private final AuditService auditService;
    private final OwnerService ownerService;
    private final AppProperties props;

    public TriggerService(TriggerConfigRepository configRepository, TriggerStepRepository stepRepository,
                          StepCatalogService stepCatalogService,
                          ProjectRepository projectRepository, EnvironmentRepository environmentRepository,
                          MergeTaskRepository mergeTaskRepository, ProjectLockRepository lockRepository,
                          GitService gitService, SvnService svnService, GitCommandRunner runner,
                          ScriptExecutor scriptExecutor,
                          StepExpressionEvaluator expressionEvaluator,
                          EnvAssembler envAssembler, PersonalEnvService personalEnvService,
                          VerificationService verificationService, AuditService auditService,
                          OwnerService ownerService, AppProperties props) {
        this.configRepository = configRepository;
        this.stepRepository = stepRepository;
        this.stepCatalogService = stepCatalogService;
        this.projectRepository = projectRepository;
        this.environmentRepository = environmentRepository;
        this.mergeTaskRepository = mergeTaskRepository;
        this.lockRepository = lockRepository;
        this.gitService = gitService;
        this.svnService = svnService;
        this.runner = runner;
        this.scriptExecutor = scriptExecutor;
        this.expressionEvaluator = expressionEvaluator;
        this.envAssembler = envAssembler;
        this.personalEnvService = personalEnvService;
        this.verificationService = verificationService;
        this.auditService = auditService;
        this.ownerService = ownerService;
        this.props = props;
    }

    /** 统一步骤请求；stepCategory/sortValue 缺省兼容旧客户端；mode/verify 用于部署后验证步骤。 */
    public record StepRequest(String name, Integer stepCategory, Integer sortValue, String stepType,
                              String command, String shell, String workdir, Map<String, String> env,
                              Integer timeoutSeconds, Integer pollIntervalSeconds, Boolean enabled,
                              String mode, VerifyRequest verify) {
    }

    public record VerifyRequest(String url, String method, Integer expectedStatus, String expectedContent,
                                Integer delaySeconds, Integer timeoutSeconds, Integer intervalSeconds,
                                Integer requestTimeoutSeconds, List<HeaderRequest> headers) {
    }

    public record HeaderRequest(String key, String value, Boolean secret) {
    }

    public record CopyRequest(Long targetEnvironmentId) {
    }

    public Map<String, Object> getConfig(Long projectId, Long environmentId) {
        projectRepository.findById(projectId).ifPresent(this::requireProjectAccess);
        Optional<TriggerConfig> config = configRepository
                .findByProjectIdAndEnvironmentIdAndDeleteBatchId(projectId, environmentId, ACTIVE_BATCH);
        if (config.isPresent()) {
            requireConfigAccess(config.get());
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("config", config.map(this::configView).orElse(null));
        if (config.isPresent()) {
            stepCatalogService.ensureBuiltins(config.get().getId());
            Project project = projectRepository.findById(config.get().getProjectId()).orElse(null);
            result.put("steps", listStepsInternal(config.get().getId(), project));
        } else {
            result.put("steps", List.of());
        }
        return result;
    }

    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> saveConfig(Long id, Long projectId, Long environmentId,
                                          Integer overallTimeoutSeconds, Boolean enabled) {
        if (projectId == null || environmentId == null) {
            throw ApiException.badRequest("projectId 与 environmentId 不能为空");
        }
        Project project = projectRepository.findById(projectId)
                .orElseThrow(() -> ApiException.badRequest("项目不存在"));
        if (project.getDeletedAt() != null) {
            throw ApiException.badRequest("项目已在回收站");
        }
        requireProjectAccess(project);
        Environment environment = environmentRepository
                .findByIdAndDeletedAtIsNull(environmentId)
                .orElseThrow(() -> ApiException.badRequest("环境不存在"));
        requireEnvironmentAccess(environment);
        TriggerConfig config;
        if (id != null) {
            config = getActiveConfig(id);
            if (!config.getProjectId().equals(projectId)
                    || !config.getEnvironmentId().equals(environmentId)) {
                throw ApiException.badRequest("禁止修改配置所属的项目与环境");
            }
        } else {
            config = configRepository
                    .findByProjectIdAndEnvironmentIdAndDeleteBatchId(projectId, environmentId, ACTIVE_BATCH)
                    .orElseGet(TriggerConfig::new);
        }
        String operator = CurrentUser.username();
        config.setProjectId(projectId);
        config.setEnvironmentId(environmentId);
        int overall = overallTimeoutSeconds == null
                ? props.getTrigger().getDefaultOverallTimeoutSeconds() : overallTimeoutSeconds;
        if (overall <= 0) {
            throw ApiException.badRequest("整体超时必须 > 0");
        }
        config.setOverallTimeoutSeconds(overall);
        if (enabled != null) {
            config.setEnabled(enabled);
        } else if (config.getEnabled() == null) {
            config.setEnabled(true);
        }
        config.setDeleteBatchId(ACTIVE_BATCH);
        config.setDeletedAt(null);
        Long ownerId = project.getOwnerId() == null ? OwnerService.SYSTEM_OWNER_ID : project.getOwnerId();
        boolean creating = config.getId() == null;
        if (creating) {
            config.setOwnerId(ownerId);
            config.setCreatedAt(LocalDateTime.now());
            config.setCreatedBy(operator);
        }
        config.setUpdatedBy(operator);
        config.setUpdatedAt(LocalDateTime.now());
        config = configRepository.save(config);
        stepCatalogService.ensureBuiltins(config.getId(),
                config.getOwnerId() == null ? OwnerService.SYSTEM_OWNER_ID : config.getOwnerId());
        auditService.record(creating ? "CREATE" : "UPDATE", "CONFIG", String.valueOf(config.getId()),
                "保存触发配置：项目 " + projectId + "，环境 " + environmentId);
        return configView(config);
    }

    /** 复制配置：复制全部用户步骤并在目标配置补齐内置行（不重复插入内置行）。 */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> copyConfig(Long id, Long targetEnvironmentId) {
        TriggerConfig source = getActiveConfig(id);
        Project project = projectRepository.findById(source.getProjectId())
                .orElseThrow(() -> ApiException.badRequest("项目不存在"));
        if (project.getDeletedAt() != null) {
            throw ApiException.badRequest("项目已在回收站");
        }
        if (targetEnvironmentId == null
                || !environmentRepository.existsByIdAndDeletedAtIsNull(targetEnvironmentId)) {
            throw ApiException.badRequest("目标环境不存在");
        }
        requireProjectAccess(project);
        Environment targetEnvironment = environmentRepository
                .findByIdAndDeletedAtIsNull(targetEnvironmentId).orElse(null);
        if (targetEnvironment != null) {
            requireEnvironmentAccess(targetEnvironment);
        }
        boolean exists = configRepository
                .findByProjectIdAndEnvironmentIdAndDeleteBatchId(
                        source.getProjectId(), targetEnvironmentId, ACTIVE_BATCH)
                .isPresent();
        if (exists) {
            throw ApiException.conflict("CONFIG_EXISTS", "目标环境已存在该项目配置", null);
        }
        String operator = CurrentUser.username();
        LocalDateTime now = LocalDateTime.now();
        TriggerConfig target = new TriggerConfig();
        target.setProjectId(source.getProjectId());
        target.setEnvironmentId(targetEnvironmentId);
        target.setEnabled(true);
        target.setDisabledByProject(false);
        target.setOverallTimeoutSeconds(source.getOverallTimeoutSeconds());
        Long targetOwnerId = project.getOwnerId() == null ? OwnerService.SYSTEM_OWNER_ID : project.getOwnerId();
        target.setOwnerId(targetOwnerId);
        target.setDeleteBatchId(ACTIVE_BATCH);
        target.setCreatedBy(operator);
        target.setUpdatedBy(operator);
        target.setCreatedAt(now);
        target.setUpdatedAt(now);
        target = configRepository.save(target);
        int idx = 0;
        // 同事务内复制全部活跃步骤（含内置行，保留 builtinKey，不重复插入）：避免 REQUIRES_NEW 嵌套挂起当前事务
        for (TriggerStep step : stepCatalogService.activeSorted(id)) {
            TriggerStep copy = new TriggerStep();
            copy.setTriggerConfigId(target.getId());
            copy.setStepIndex(idx++);
            copy.setStepCategory(step.getStepCategory());
            copy.setSortValue(step.getSortValue());
            copy.setBuiltinKey(step.getBuiltinKey());
            copy.setName(step.getName());
            copy.setStepType(step.getStepType());
            copy.setConfigJson(step.getConfigJson());
            copy.setWorkdir(step.getWorkdir());
            copy.setEnvJson(step.getEnvJson());
            copy.setTimeoutSeconds(step.getTimeoutSeconds());
            copy.setPollIntervalSeconds(step.getPollIntervalSeconds());
            copy.setEnabled(step.getEnabled());
            copy.setDeleteBatchId(ACTIVE_BATCH);
            copy.setOwnerId(targetOwnerId);
            copy.setCreatedBy(operator);
            copy.setUpdatedBy(operator);
            copy.setCreatedAt(now);
            copy.setUpdatedAt(now);
            stepRepository.save(copy);
        }
        auditService.record("CREATE", "CONFIG", String.valueOf(target.getId()),
                "复制触发配置：来源 " + id + "，目标环境 " + targetEnvironmentId);
        return configView(target);
    }

    public List<Map<String, Object>> listConfigs(Long projectId, Long environmentId, String keyword) {
        List<TriggerConfig> configs;
        if (projectId != null) {
            configs = configRepository.findByProjectIdAndDeleteBatchIdOrderByIdAsc(projectId, ACTIVE_BATCH);
        } else if (environmentId == null) {
            configs = configRepository.findAll().stream()
                    .filter(c -> ACTIVE_BATCH.equals(c.getDeleteBatchId())).toList();
        } else {
            configs = configRepository.findByEnvironmentIdAndDeleteBatchIdOrderByIdAsc(
                    environmentId, ACTIVE_BATCH);
        }
        if (CurrentUser.isAdmin() && !CurrentUser.isSuperAdmin()) {
            configs = configs.stream()
                    .filter(config -> ownerService.canManageOwned(config.getOwnerId()))
                    .toList();
        }
        String keywordLower = keyword == null ? null : keyword.trim().toLowerCase();
        List<Map<String, Object>> result = new ArrayList<>();
        for (TriggerConfig config : configs) {
            if (environmentId != null && !environmentId.equals(config.getEnvironmentId())) {
                continue;
            }
            Project project = projectRepository.findById(config.getProjectId()).orElse(null);
            if (project == null || project.getDeletedAt() != null) {
                continue;
            }
            if (keywordLower != null && !keywordLower.isBlank()
                    && !project.getName().toLowerCase().contains(keywordLower)) {
                continue;
            }
            Environment environment = environmentRepository
                    .findByIdAndDeletedAtIsNull(config.getEnvironmentId()).orElse(null);
            if (environment == null) {
                continue;
            }
            stepCatalogService.ensureBuiltins(config.getId());
            long stepCount = stepCatalogService.resolvePlan(config, project, true).size();
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", config.getId());
            item.put("projectId", project.getId());
            item.put("projectName", project.getName());
            item.put("environmentId", environment.getId());
            item.put("environmentName", environment.getName());
            item.put("environmentKey", environment.getEnvKey());
            item.put("enabled", config.getEnabled());
            item.put("overallTimeoutSeconds", config.getOverallTimeoutSeconds());
            item.put("stepCount", stepCount);
            item.put("updatedAt", config.getUpdatedAt());
            result.add(item);
        }
        return result;
    }

    @Transactional(rollbackFor = Exception.class)
    public void deleteConfig(Long id) {
        TriggerConfig config = getActiveConfig(id);
        if (mergeTaskRepository.existsByProjectIdAndEnvironmentId(
                config.getProjectId(), config.getEnvironmentId())) {
            throw ApiException.conflict("CONFIG_IN_USE", "存在历史任务引用，禁止删除触发配置", null);
        }
        stepRepository.deleteAll(stepRepository.findByTriggerConfigIdOrderByStepIndexAsc(id));
        configRepository.deleteById(id);
        auditService.record("DELETE", "CONFIG", String.valueOf(id),
                "删除触发配置：项目 " + config.getProjectId() + "，环境 " + config.getEnvironmentId());
    }

    public List<Map<String, Object>> listSteps(Long configId) {
        TriggerConfig config = getActiveConfig(configId);
        stepCatalogService.ensureBuiltins(configId);
        Project project = projectRepository.findById(config.getProjectId()).orElse(null);
        return listStepsInternal(configId, project);
    }

    private List<Map<String, Object>> listStepsInternal(Long configId, Project project) {
        return stepCatalogService.activeSorted(configId).stream()
                .map(s -> stepView(s, project)).toList();
    }

    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> addStep(Long configId, StepRequest request) {
        TriggerConfig config = getActiveConfig(configId);
        stepCatalogService.ensureBuiltins(configId);
        int category = stepCatalogService.validateUserCategory(
                request.stepCategory(), TaskEnums.StepCategory.CUSTOM.code());
        int sort = stepCatalogService.validateSortValue(request.sortValue(), 0);
        List<TriggerStep> active = stepCatalogService.activeSorted(configId);
        int next = active.stream().mapToInt(s -> s.getStepIndex() == null ? 0 : s.getStepIndex())
                .max().orElse(-1) + 1;
        TriggerStep step = new TriggerStep();
        step.setTriggerConfigId(configId);
        step.setStepIndex(next);
        step.setDeleteBatchId(ACTIVE_BATCH);
        step.setOwnerId(config.getOwnerId() == null ? OwnerService.SYSTEM_OWNER_ID : config.getOwnerId());
        step.setCreatedAt(LocalDateTime.now());
        step.setCreatedBy(CurrentUser.username());
        applyStep(step, request, category, sort, true);
        stepRepository.save(step);
        stepCatalogService.recomputeStepIndex(configId);
        auditService.record("CREATE", "STEP", String.valueOf(step.getId()),
                "新增步骤「" + step.getName() + "」：配置 " + configId + "，模式 "
                        + (verificationService.isVerify(step.getConfigJson()) ? "VERIFY_HTTP" : "SCRIPT"));
        return stepView(reload(step.getId()), projectOf(configId));
    }

    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> updateStep(Long configId, Integer stepIndex, StepRequest request) {
        TriggerStep step = getActiveStep(configId, stepIndex);
        Project project = projectOf(configId);
        if (step.getBuiltinKey() != null) {
            ensureBuiltinImmutable(step, request);
            stepCatalogService.updateBuiltin(configId, step, request.sortValue());
        } else {
            int category = stepCatalogService.validateUserCategory(
                    request.stepCategory(),
                    step.getStepCategory() == null ? TaskEnums.StepCategory.CUSTOM.code()
                            : step.getStepCategory());
            int sort = stepCatalogService.validateSortValue(
                    request.sortValue(), step.getSortValue() == null ? 0 : step.getSortValue());
            applyStep(step, request, category, sort, false);
            stepRepository.save(step);
            stepCatalogService.recomputeStepIndex(configId);
        }
        auditService.record("UPDATE", "STEP", String.valueOf(step.getId()),
                "更新步骤「" + step.getName() + "」：配置 " + configId + "，模式 "
                        + (verificationService.isVerify(step.getConfigJson()) ? "VERIFY_HTTP" : "SCRIPT"));
        return stepView(reload(step.getId()), project);
    }

    @Transactional(rollbackFor = Exception.class)
    public void deleteStep(Long configId, Integer stepIndex) {
        TriggerStep step = getActiveStep(configId, stepIndex);
        if (step.getBuiltinKey() != null) {
            throw ApiException.badRequest("BUILTIN_STEP_IMMUTABLE: 内置自动步骤不可删除");
        }
        stepRepository.delete(step);
        stepCatalogService.recomputeStepIndex(configId);
        auditService.record("DELETE", "STEP", String.valueOf(step.getId()),
                "删除步骤「" + step.getName() + "」：配置 " + configId);
    }

    /** 内置步骤仅接受 sortValue；其余任一非空且与现值不同 → 400。 */
    private void ensureBuiltinImmutable(TriggerStep step, StepRequest request) {
        if (request.name() != null && !request.name().equals(step.getName())
                || request.stepCategory() != null
                || request.stepType() != null && !TaskEnums.StepType.AUTO.name().equals(request.stepType())
                || request.command() != null
                || request.shell() != null
                || request.workdir() != null
                || request.env() != null && !request.env().isEmpty()
                || request.timeoutSeconds() != null
                || request.pollIntervalSeconds() != null
                || request.enabled() != null
                || request.mode() != null
                || request.verify() != null) {
            throw ApiException.badRequest("BUILTIN_STEP_IMMUTABLE: 内置自动步骤仅允许调整排序值");
        }
    }

    /** 分类型单步测试：验证步骤单次 HTTP 探测；类型 1 initDir；类型 3/4 按项目类型；内置 400。 */
    public Map<String, Object> testStep(Long configId, Integer stepIndex) {
        TriggerStep step = getActiveStep(configId, stepIndex);
        if (step.getBuiltinKey() != null) {
            throw ApiException.badRequest("内置自动步骤不支持单步测试");
        }
        TriggerConfig config = getActiveConfig(configId);
        Project project = projectRepository.findById(config.getProjectId())
                .orElseThrow(() -> ApiException.badRequest("项目不存在"));
        if (project.getDeletedAt() != null) {
            throw ApiException.badRequest("项目已在回收站");
        }
        if (lockRepository.findById(project.getId()).isPresent()
                || mergeTaskRepository.existsByProjectIdAndStatusIn(
                        project.getId(), TaskEnums.ACTIVE_STATUSES)) {
            throw ApiException.conflict("PROJECT_BUSY", "项目忙碌，无法执行单步测试", null);
        }
        if (verificationService.isVerify(step.getConfigJson())) {
            Map<String, Object> result = verificationService.test(step.getConfigJson());
            auditService.record("TEST_STEP", "STEP", String.valueOf(step.getId()),
                    "验证步骤单步测试：" + (Boolean.TRUE.equals(result.get("success")) ? "成功" : "失败")
                            + " · " + result.get("message"));
            return result;
        }
        int category = step.getStepCategory() == null ? TaskEnums.StepCategory.CUSTOM.code()
                : step.getStepCategory();
        Path initDir = initDir(project.getId(), config.getEnvironmentId());
        Path root;
        Path temp = null;
        boolean remoteTemp = false;
        try {
            if (category == TaskEnums.StepCategory.PRE.code()) {
                Files.createDirectories(initDir);
                root = initDir;
            } else if (RepoType.of(project.getRepoType()) == RepoType.SVN) {
                Files.createDirectories(gitService.home().resolve("tmp"));
                temp = gitService.home().resolve("tmp")
                        .resolve("test-" + project.getId() + "-" + System.nanoTime());
                svnService.checkoutBaseForTest(project, temp);
                root = temp;
                remoteTemp = true;
            } else if (gitService.isRemote(project)) {
                Files.createDirectories(gitService.home().resolve("tmp"));
                temp = gitService.home().resolve("tmp")
                        .resolve("test-" + project.getId() + "-" + System.nanoTime());
                gitService.fetchPrune(project);
                GitResult clone = runner.run(null, "test:" + project.getId(),
                        "git", "clone", gitService.barePath(project.getId()).toString(), temp.toString());
                if (!clone.ok()) {
                    return Map.of("success", false, "exitCode", clone.exitCode(), "excerpt", clone.output());
                }
                GitResult checkout = runner.run(temp, "test:" + project.getId(),
                        "git", "checkout", project.getBaseBranch());
                if (!checkout.ok()) {
                    return Map.of("success", false, "exitCode", checkout.exitCode(), "excerpt", checkout.output());
                }
                root = temp;
                remoteTemp = true;
            } else {
                root = gitService.repoPath(project); // FILE_PATH 直连当前工作树，不重置
            }
            JSONObject cfg = parse(step.getConfigJson());
            String command = cfg.getStr("command", "");
            String shell = cfg.getStr("shell", props.getStep().getShell());
            Environment environment = environmentRepository
                    .findByIdAndDeletedAtIsNull(config.getEnvironmentId()).orElse(null);
            Map<String, String> personalEnv = personalEnvService.loadForUser(
                    CurrentUser.username(), config.getEnvironmentId());
            Map<String, String> env = envAssembler.assemble(project, environment,
                    personalEnv, null, "", -1L, root, "", "1");
            env.put("OB_INIT_DIR", initDir.toString());
            env.putAll(parseEnv(step.getEnvJson()));
            try {
                command = expressionEvaluator.renderCommand(command, env,
                        new StepExpressionRoot(List.of(),
                                new com.onebuild.exec.TaskExpressionView(-1L, project.getId(),
                                        environment == null ? null : environment.getId(),
                                        project.getBaseBranch(), "", null, ""), env));
            } catch (Exception e) {
                throw ApiException.badRequest("单步测试无前序步骤结果，" + e.getMessage());
            }
            TaskStep transientStep = new TaskStep();
            transientStep.setTaskId(-1L);
            transientStep.setStepIndex(stepIndex);
            transientStep.setName(step.getName());
            long deadline = System.currentTimeMillis()
                    + (step.getTimeoutSeconds() == null ? props.getStep().getDefaultTimeoutSeconds()
                    : step.getTimeoutSeconds()) * 1000L;
            Path workDir = PathGuard.resolveWithin(root,
                    step.getWorkdir() == null ? "." : step.getWorkdir());
            ScriptExecutor.AttemptResult result = scriptExecutor.runOnce(workDir, -1L, transientStep,
                    step.getName(), command, shell, deadline, env);
            auditService.record("TEST_STEP", "STEP", String.valueOf(step.getId()),
                    "单步测试「" + step.getName() + "」：退出码 " + result.exitCode());
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("success", result.exitCode() == 0);
            response.put("exitCode", result.exitCode());
            response.put("timedOut", result.timedOut());
            response.put("excerpt", result.excerpt());
            return response;
        } catch (java.io.IOException e) {
            throw new IllegalStateException("准备单步测试目录失败", e);
        } finally {
            if (remoteTemp && temp != null) {
                gitService.deleteRecursively(temp);
            }
        }
    }

    private void applyStep(TriggerStep step, StepRequest request, int category, int sort,
                           boolean create) {
        if (request.stepType() != null
                && !TaskEnums.StepType.SCRIPT.name().equals(request.stepType())) {
            throw ApiException.badRequest("Sprint1 仅支持 SCRIPT 步骤（HTTP/JENKINS/AUTO 见 Sprint3/系统内置）");
        }
        if (!TaskEnums.StepCategory.isUserEditable(category)) {
            throw ApiException.badRequest("步骤类别必须为 1/3/4（自动处理仅系统内置）");
        }
        Integer poll = create
                ? (request.pollIntervalSeconds() == null
                        ? props.getStep().getDefaultPollIntervalSeconds() : request.pollIntervalSeconds())
                : (request.pollIntervalSeconds() == null
                        ? step.getPollIntervalSeconds() : request.pollIntervalSeconds());
        if (poll == null) {
            poll = props.getStep().getDefaultPollIntervalSeconds();
        }
        if (poll < 0) {
            throw ApiException.badRequest("轮询间隔必须 >= 0");
        }
        Integer timeout = create
                ? (request.timeoutSeconds() == null
                        ? props.getStep().getDefaultTimeoutSeconds() : request.timeoutSeconds())
                : (request.timeoutSeconds() == null
                        ? step.getTimeoutSeconds() : request.timeoutSeconds());
        if (timeout == null) {
            timeout = props.getStep().getDefaultTimeoutSeconds();
        }
        if (timeout <= 0) {
            throw ApiException.badRequest("单步超时必须 > 0");
        }
        Map<String, String> env = request.env() == null
                ? (create ? Map.of() : parseEnv(step.getEnvJson())) : request.env();
        for (Map.Entry<String, String> entry : env.entrySet()) {
            if (entry.getValue() != null && entry.getValue().contains("${secret.")) {
                throw ApiException.badRequest("Sprint1 不支持 ${secret.*} 引用（Sprint3 提供）");
            }
        }
        String workdir = request.workdir() == null
                ? (create ? "." : step.getWorkdir()) : request.workdir();
        try {
            PathGuard.resolveWithin(Path.of(".").toAbsolutePath().normalize(),
                    workdir == null || workdir.isBlank() ? "." : workdir);
        } catch (Exception e) {
            throw ApiException.badRequest("工作目录非法: " + e.getMessage());
        }
        String previousJson = step.getConfigJson();
        String requestedMode = request.mode() == null ? null : request.mode().trim().toUpperCase();
        if (requestedMode != null && !VerificationConfig.MODE_SCRIPT.equals(requestedMode)
                && !VerificationConfig.MODE_VERIFY_HTTP.equals(requestedMode)) {
            throw ApiException.badRequest("步骤模式仅支持 SCRIPT / VERIFY_HTTP");
        }
        String mode;
        if (requestedMode != null) {
            mode = requestedMode;
        } else if (request.verify() != null) {
            mode = VerificationConfig.MODE_VERIFY_HTTP;
        } else if (!create && verificationService.isVerify(previousJson)) {
            mode = VerificationConfig.MODE_VERIFY_HTTP;
        } else {
            mode = VerificationConfig.MODE_SCRIPT;
        }
        if (VerificationConfig.MODE_VERIFY_HTTP.equals(mode)
                && category == TaskEnums.StepCategory.PRE.code()) {
            throw ApiException.badRequest("仅自定义步骤或结束前步骤支持部署后验证模式");
        }
        String name = create
                ? (request.name() == null || request.name().isBlank() ? "step" : request.name())
                : (request.name() == null ? step.getName() : request.name());
        step.setName(name);
        step.setStepCategory(category);
        step.setSortValue(sort);
        step.setStepType(TaskEnums.StepType.SCRIPT.name());
        if (VerificationConfig.MODE_VERIFY_HTTP.equals(mode)) {
            VerifyRequest verify = request.verify();
            if (verify == null) {
                throw ApiException.badRequest("部署后验证步骤缺少 verify 配置");
            }
            List<VerificationService.HeaderInput> headers = new ArrayList<>();
            if (verify.headers() != null) {
                for (HeaderRequest h : verify.headers()) {
                    if (h != null) {
                        headers.add(new VerificationService.HeaderInput(h.key(), h.value(), h.secret()));
                    }
                }
            }
            String stored = verificationService.store(previousJson, new VerificationService.Input(
                    verify.url(), verify.method(), verify.expectedStatus(), verify.expectedContent(),
                    verify.delaySeconds(), verify.timeoutSeconds(), verify.intervalSeconds(),
                    verify.requestTimeoutSeconds(), headers));
            step.setConfigJson(stored);
            step.setWorkdir(".");
            step.setEnvJson("{}");
            step.setTimeoutSeconds(verify.timeoutSeconds() == null
                    ? props.getVerify().getDefaultTimeoutSeconds() : verify.timeoutSeconds());
            step.setPollIntervalSeconds(verify.intervalSeconds() == null
                    ? props.getVerify().getDefaultIntervalSeconds() : verify.intervalSeconds());
        } else {
            step.setConfigJson(JSONUtil.createObj()
                    .set("mode", VerificationConfig.MODE_SCRIPT)
                    .set("command", request.command() == null
                            ? (create ? "" : parse(step.getConfigJson()).getStr("command", ""))
                            : request.command())
                    .set("shell", request.shell() == null ? props.getStep().getShell() : request.shell())
                    .toString());
            step.setWorkdir(workdir == null ? "." : workdir);
            step.setEnvJson(JSONUtil.toJsonStr(env));
            step.setTimeoutSeconds(timeout);
            step.setPollIntervalSeconds(poll);
        }
        step.setEnabled(create
                ? request.enabled() == null || request.enabled()
                : request.enabled() == null ? step.getEnabled() : request.enabled());
        step.setUpdatedAt(LocalDateTime.now());
        if (step.getCreatedAt() == null) {
            step.setCreatedAt(LocalDateTime.now());
        }
    }

    private TriggerStep reload(Long id) {
        return stepRepository.findById(id).orElseThrow(() -> ApiException.notFound("步骤不存在"));
    }

    private Project projectOf(Long configId) {
        TriggerConfig config = getActiveConfig(configId);
        return projectRepository.findById(config.getProjectId()).orElse(null);
    }

    private TriggerConfig getActiveConfig(Long id) {
        TriggerConfig config = configRepository.findById(id)
                .orElseThrow(() -> ApiException.notFound("触发配置不存在"));
        if (!ACTIVE_BATCH.equals(config.getDeleteBatchId())) {
            throw ApiException.notFound("触发配置不存在");
        }
        requireConfigAccess(config);
        return config;
    }

    private void requireConfigAccess(TriggerConfig config) {
        if (CurrentUser.isAdmin() && !CurrentUser.isSuperAdmin()
                && !ownerService.canManageOwned(config.getOwnerId())) {
            throw ApiException.forbidden("无权限访问该触发配置");
        }
    }

    private void requireProjectAccess(Project project) {
        if (CurrentUser.isAdmin() && !CurrentUser.isSuperAdmin()
                && !ownerService.canManageOwned(project.getOwnerId())) {
            throw ApiException.forbidden("无权限访问该项目");
        }
    }

    private void requireEnvironmentAccess(Environment environment) {
        if (CurrentUser.isAdmin() && !CurrentUser.isSuperAdmin()
                && !ownerService.canManageOwned(environment.getOwnerId())) {
            throw ApiException.forbidden("普通管理员仅可绑定归属本人的环境");
        }
    }

    private TriggerStep getActiveStep(Long configId, Integer stepIndex) {
        getActiveConfig(configId);
        stepCatalogService.ensureBuiltins(configId);
        return stepRepository.findByTriggerConfigIdAndStepIndexAndDeleteBatchId(
                        configId, stepIndex, ACTIVE_BATCH)
                .orElseThrow(() -> ApiException.notFound("步骤不存在"));
    }

    private Map<String, Object> configView(TriggerConfig config) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", config.getId());
        map.put("projectId", config.getProjectId());
        map.put("environmentId", config.getEnvironmentId());
        map.put("enabled", config.getEnabled());
        map.put("overallTimeoutSeconds", config.getOverallTimeoutSeconds());
        map.put("ownerId", config.getOwnerId() == null ? OwnerService.SYSTEM_OWNER_ID : config.getOwnerId());
        map.put("ownerName", ownerService.ownerName(config.getOwnerId()));
        map.put("createdBy", config.getCreatedBy());
        map.put("updatedBy", config.getUpdatedBy());
        map.put("createdAt", config.getCreatedAt());
        map.put("updatedAt", config.getUpdatedAt());
        return map;
    }

    private Map<String, Object> stepView(TriggerStep step, Project project) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", step.getId());
        map.put("stepIndex", step.getStepIndex());
        map.put("stepCategory", step.getStepCategory());
        TaskEnums.StepCategory category = TaskEnums.StepCategory.fromCode(step.getStepCategory());
        map.put("categoryLabel", category == null ? null : category.label());
        map.put("sortValue", step.getSortValue());
        map.put("name", step.getName());
        map.put("stepType", step.getStepType());
        map.put("builtinKey", step.getBuiltinKey());
        boolean builtin = step.getBuiltinKey() != null;
        map.put("systemManaged", builtin);
        BuiltinStepKeys.Builtin info = builtin ? BuiltinStepKeys.byKey(step.getBuiltinKey()) : null;
        map.put("description", info == null ? null : info.description());
        map.put("workdir", step.getWorkdir());
        map.put("timeoutSeconds", step.getTimeoutSeconds());
        map.put("pollIntervalSeconds", step.getPollIntervalSeconds());
        map.put("enabled", step.getEnabled());
        map.put("effectiveEnabled", project == null
                ? !Boolean.FALSE.equals(step.getEnabled())
                : stepCatalogService.effectiveEnabled(step, project));
        map.put("editable", true);
        map.put("deletable", !builtin);
        map.put("toggleable", !builtin);
        map.put("ownerId", step.getOwnerId() == null ? OwnerService.SYSTEM_OWNER_ID : step.getOwnerId());
        map.put("ownerName", ownerService.ownerName(step.getOwnerId()));
        map.put("createdBy", step.getCreatedBy());
        map.put("updatedBy", step.getUpdatedBy());
        map.put("createdAt", step.getCreatedAt());
        map.put("updatedAt", step.getUpdatedAt());
        JSONObject cfg = parse(step.getConfigJson());
        boolean verify = verificationService.isVerify(step.getConfigJson());
        map.put("mode", verify ? VerificationConfig.MODE_VERIFY_HTTP : VerificationConfig.MODE_SCRIPT);
        map.put("verify", verify ? verificationService.view(step.getConfigJson()) : null);
        map.put("command", cfg.getStr("command", ""));
        map.put("shell", cfg.getStr("shell", "auto"));
        map.put("env", parseEnv(step.getEnvJson()));
        return map;
    }

    private Path initDir(Long projectId, Long environmentId) {
        return gitService.home().resolve(props.getInit().getDir())
                .resolve(String.valueOf(projectId))
                .resolve(String.valueOf(environmentId));
    }

    private JSONObject parse(String json) {
        if (json == null || json.isBlank()) {
            return new JSONObject();
        }
        try {
            return JSONUtil.parseObj(json);
        } catch (Exception e) {
            return new JSONObject();
        }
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
