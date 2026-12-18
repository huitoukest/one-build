package com.onebuild.task;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.onebuild.common.Masking;
import com.onebuild.common.PathGuard;
import com.onebuild.config.AppProperties;
import com.onebuild.environment.EnvAssembler;
import com.onebuild.environment.Environment;
import com.onebuild.environment.EnvironmentRepository;
import com.onebuild.environment.PersonalEnvService;
import com.onebuild.exec.ScriptExecutor;
import com.onebuild.exec.StepExpressionEvaluator;
import com.onebuild.exec.StepExpressionRoot;
import com.onebuild.exec.StepResultView;
import com.onebuild.exec.TaskExpressionView;
import com.onebuild.git.AutoBranch;
import com.onebuild.git.AutoBranchRepository;
import com.onebuild.git.MergeOutcome;
import com.onebuild.git.MergeService;
import com.onebuild.git.WorkspaceService;
import com.onebuild.project.Project;
import com.onebuild.project.ProjectRepository;
import com.onebuild.trigger.TriggerConfig;
import com.onebuild.trigger.TriggerConfigRepository;
import com.onebuild.trigger.TriggerInitHook;
import com.onebuild.trigger.TriggerInitHookRepository;
import com.onebuild.trigger.TriggerStep;
import com.onebuild.trigger.TriggerStepRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

@Service
public class TaskOrchestrator {

    private static final Logger log = LoggerFactory.getLogger(TaskOrchestrator.class);

    private final MergeTaskRepository taskRepository;
    private final TaskStepRepository taskStepRepository;
    private final ProjectRepository projectRepository;
    private final EnvironmentRepository environmentRepository;
    private final TriggerConfigRepository configRepository;
    private final TriggerStepRepository triggerStepRepository;
    private final TriggerInitHookRepository initRepository;
    private final AutoBranchRepository autoBranchRepository;
    private final MergeService mergeService;
    private final WorkspaceService workspaceService;
    private final ScriptExecutor scriptExecutor;
    private final StepExpressionEvaluator expressionEvaluator;
    private final EnvAssembler envAssembler;
    private final PersonalEnvService personalEnvService;
    private final TaskRuntime runtime;
    private final TaskLogWriter logWriter;
    private final ProjectLockService lockService;
    private final AppProperties props;

    public TaskOrchestrator(MergeTaskRepository taskRepository, TaskStepRepository taskStepRepository,
                            ProjectRepository projectRepository, EnvironmentRepository environmentRepository,
                            TriggerConfigRepository configRepository, TriggerStepRepository triggerStepRepository,
                            TriggerInitHookRepository initRepository,
                            AutoBranchRepository autoBranchRepository, MergeService mergeService,
                             WorkspaceService workspaceService, ScriptExecutor scriptExecutor,
                             StepExpressionEvaluator expressionEvaluator,
                             EnvAssembler envAssembler, PersonalEnvService personalEnvService, TaskRuntime runtime, TaskLogWriter logWriter,
                             ProjectLockService lockService, AppProperties props) {
        this.taskRepository = taskRepository;
        this.taskStepRepository = taskStepRepository;
        this.projectRepository = projectRepository;
        this.environmentRepository = environmentRepository;
        this.configRepository = configRepository;
        this.triggerStepRepository = triggerStepRepository;
        this.initRepository = initRepository;
        this.autoBranchRepository = autoBranchRepository;
        this.mergeService = mergeService;
        this.workspaceService = workspaceService;
        this.scriptExecutor = scriptExecutor;
        this.expressionEvaluator = expressionEvaluator;
        this.envAssembler = envAssembler;
        this.personalEnvService = personalEnvService;
        this.runtime = runtime;
        this.logWriter = logWriter;
        this.lockService = lockService;
        this.props = props;
    }

    @Async("taskExecutor")
    public void runMergeAsync(Long taskId) {
        MergeTask task = taskRepository.findById(taskId).orElse(null);
        if (task == null) {
            return;
        }
        try {
            long overallDeadline = overallDeadline(task);
            if (abortIfNeeded(task, overallDeadline, TaskEnums.TaskStage.MERGE)) {
                return;
            }
            Project project = loadProject(task);
            MergeOutcome outcome = doMerge(task, project, overallDeadline);
            if (abortIfNeeded(task, overallDeadline, TaskEnums.TaskStage.MERGE)) {
                return;
            }
            applyMergeTerminal(task, outcome);
        } catch (Exception e) {
            log.error("合并任务 {} 执行异常", taskId, e);
            fail(task, TaskEnums.TaskStage.MERGE.name(), null,
                    "执行异常: " + Masking.mask(e.getMessage()));
        } finally {
            release(task);
            runtime.clear(taskId);
            logWriter.clear(taskId);
        }
    }

    @Async("taskExecutor")
    public void runTriggerAsync(Long taskId) {
        MergeTask task = taskRepository.findById(taskId).orElse(null);
        if (task == null) {
            return;
        }
        List<TaskStep> taskSteps = new ArrayList<>();
        try {
            long overallDeadline = overallDeadline(task);
            if (abortIfNeeded(task, overallDeadline, TaskEnums.TaskStage.MERGE)) {
                return;
            }
            Project project = loadProject(task);
            TriggerConfig config = configRepository
                    .findByProjectIdAndEnvironmentIdAndDeleteBatchId(
                            task.getProjectId(), task.getEnvironmentId(), 0L)
                    .orElseThrow(() -> new IllegalStateException("触发配置不存在"));
            // INIT 先于自动合并、工作空间准备与全部业务步骤；停用/未配置时原流程不变
            TriggerInitHook initHook = initRepository.findByTriggerConfigId(config.getId()).orElse(null);
            if (initHook != null && Boolean.TRUE.equals(initHook.getEnabled())) {
                if (!runInit(task, project, config, initHook, overallDeadline)) {
                    return;
                }
            }
            MergeOutcome outcome;
            if (isEmptySources(task)) {
                // 无来源分支：直接使用基分支（master），跳过合并与推送
                if (task.getStartedAt() == null) {
                    task.setStartedAt(LocalDateTime.now());
                }
                task.setMergeFinishedAt(LocalDateTime.now());
                task.setMessage("无来源分支，使用基分支");
                save(task);
                String message = "无来源分支，使用基分支 " + project.getBaseBranch();
                logWriter.log(taskId, null, "MERGE", "INFO", message);
                outcome = new MergeOutcome(MergeOutcome.Outcome.SUCCESS, project.getBaseBranch(),
                        List.of(), null, null, null, message);
            } else {
                outcome = doMerge(task, project, overallDeadline);
            }
            if (abortIfNeeded(task, overallDeadline, TaskEnums.TaskStage.MERGE)) {
                return;
            }
            if (!outcome.success()) {
                applyMergeTerminal(task, outcome);
                return;
            }
            upsertAutoBranch(task);
            task.setStatus(TaskEnums.TaskStatus.PREPARING.name());
            task.setStage(TaskEnums.TaskStage.PREPARE.name());
            task.setMessage("准备工作空间");
            save(task);
            logWriter.log(taskId, null, "PREPARE", "INFO", "准备工作空间: " + task.getAutoBranch());
            if (abortIfNeeded(task, overallDeadline, TaskEnums.TaskStage.PREPARE)) {
                return;
            }
            BooleanSupplier cancelCheck = () -> runtime.isCancelled(taskId);
            Path workspace = workspaceService.prepare(project, task.getAutoBranch(), taskId,
                    cancelCheck, overallDeadline);
            if (abortIfNeeded(task, overallDeadline, TaskEnums.TaskStage.PREPARE)) {
                return;
            }
            logWriter.log(taskId, null, "PREPARE", "INFO", "工作空间就绪: " + workspace);

            List<TriggerStep> steps = triggerStepRepository
                    .findByTriggerConfigIdAndDeleteBatchIdOrderByStepIndexAsc(config.getId(), 0L)
                    .stream().filter(s -> Boolean.TRUE.equals(s.getEnabled())).toList();
            task.setStepTotal(steps.size());
            save(task);
            for (TriggerStep step : steps) {
                TaskStep taskStep = new TaskStep();
                taskStep.setTaskId(taskId);
                taskStep.setStepIndex(step.getStepIndex());
                taskStep.setName(step.getName());
                taskStep.setStepType(step.getStepType());
                taskStep.setStatus(TaskEnums.StepStatus.PENDING.name());
                taskStep.setAttempts(0);
                taskStep.setLogSize(0L);
                taskSteps.add(taskStepRepository.save(taskStep));
            }
            task.setStatus(TaskEnums.TaskStatus.EXECUTING.name());
            task.setStage(TaskEnums.TaskStage.EXECUTE.name());
            save(task);

            Environment environment = task.getEnvironmentId() == null ? null
                    : environmentRepository.findById(task.getEnvironmentId()).orElse(null);
            int index = 0;
            List<StepResultView> priorSteps = new ArrayList<>();
            for (TriggerStep step : steps) {
                index++;
                if (runtime.isCancelled(taskId)) {
                    markStep(taskSteps, step.getStepIndex(), TaskEnums.StepStatus.SKIPPED.name());
                    markRemaining(taskSteps, step.getStepIndex(), TaskEnums.StepStatus.SKIPPED.name());
                    finishCancelled(task);
                    return;
                }
                if (System.currentTimeMillis() >= overallDeadline) {
                    markStep(taskSteps, step.getStepIndex(), TaskEnums.StepStatus.TIMEOUT.name());
                    markRemaining(taskSteps, step.getStepIndex(), TaskEnums.StepStatus.SKIPPED.name());
                    task.setStatus(TaskEnums.TaskStatus.TIMEOUT.name());
                    task.setFailedStage(TaskEnums.TaskStage.EXECUTE.name());
                    task.setFailedStepIndex(step.getStepIndex());
                    task.setErrorMsg("整体超时");
                    task.setFinishedAt(LocalDateTime.now());
                    save(task);
                    return;
                }
                task.setStepCurrent(index);
                save(task);

                TaskStep taskStep = taskSteps.stream()
                        .filter(s -> s.getStepIndex().equals(step.getStepIndex()))
                        .findFirst().orElseThrow();
                taskStep.setStatus(TaskEnums.StepStatus.RUNNING.name());
                taskStep.setStartedAt(LocalDateTime.now());
                taskStepRepository.save(taskStep);

                JSONObject cfg = parse(step.getConfigJson());
                String command = cfg.getStr("command", "");
                String shell = cfg.getStr("shell", props.getStep().getShell());
                Map<String, String> personalEnv = personalEnvService.loadForUser(
                        task.getCreatedByName(), task.getEnvironmentId());
                Map<String, String> env = envAssembler.assemble(project, environment,
                        personalEnv, task.getAutoBranch(), task.getSourceBranches(),
                        task.getId(), workspace, task.getAutoCommitSha(), "1");
                env.put("OB_INIT_DIR", initDir(task).toString());
                injectStepResults(env, priorSteps);
                env.putAll(parseEnv(step.getEnvJson()));
                try {
                    StepExpressionRoot root = new StepExpressionRoot(priorSteps,
                            taskContext(task), env);
                    command = expressionEvaluator.renderCommand(command, env, root);
                } catch (Exception e) {
                    markStep(taskSteps, step.getStepIndex(), TaskEnums.StepStatus.FAILED.name());
                    markRemaining(taskSteps, step.getStepIndex(), TaskEnums.StepStatus.SKIPPED.name());
                    task.setStatus(TaskEnums.TaskStatus.FAILED.name());
                    task.setFailedStage(TaskEnums.TaskStage.EXECUTE.name());
                    task.setFailedStepIndex(step.getStepIndex());
                    task.setErrorMsg("步骤 " + step.getName() + " "
                            + Masking.mask(e.getMessage()));
                    task.setFinishedAt(LocalDateTime.now());
                    save(task);
                    logWriter.log(taskId, step.getStepIndex(), step.getName(), "ERROR",
                            task.getErrorMsg());
                    return;
                }
                Path workDir = PathGuard.resolveWithin(workspace,
                        step.getWorkdir() == null ? "." : step.getWorkdir());
                long stepDeadline = System.currentTimeMillis()
                        + (step.getTimeoutSeconds() == null ? props.getStep().getDefaultTimeoutSeconds()
                        : step.getTimeoutSeconds()) * 1000L;
                long effectiveDeadline = Math.min(stepDeadline, overallDeadline);
                int pollSeconds = step.getPollIntervalSeconds() == null
                        ? props.getStep().getDefaultPollIntervalSeconds()
                        : step.getPollIntervalSeconds();

                // 每步至少记录命令与结果，静默命令（如 javac 成功）也能在步骤日志中看到
                String commandLine = command == null ? ""
                        : command.replace("\r\n", " ; ").replace("\n", " ; ");
                logWriter.log(taskId, step.getStepIndex(), step.getName(), "INFO", "$ " + commandLine);
                StepOutcome result = executeStep(task, taskStep, step, command, shell, workDir,
                        env, effectiveDeadline, pollSeconds);
                if (result == StepOutcome.SUCCESS) {
                    logWriter.log(taskId, step.getStepIndex(), step.getName(), "INFO",
                            "步骤成功，退出码=0");
                } else if (result == StepOutcome.FAILED) {
                    logWriter.log(taskId, step.getStepIndex(), step.getName(), "ERROR",
                            "步骤失败，退出码=" + taskStep.getExitCode());
                } else if (result == StepOutcome.TIMEOUT) {
                    logWriter.log(taskId, step.getStepIndex(), step.getName(), "ERROR", "步骤超时");
                } else if (result == StepOutcome.CANCELLED) {
                    logWriter.log(taskId, step.getStepIndex(), step.getName(), "WARN", "步骤已取消");
                }
                taskStep.setLogSize(logWriter.size(taskId, step.getStepIndex()));
                taskStepRepository.save(taskStep);

                if (result == StepOutcome.CANCELLED) {
                    markRemaining(taskSteps, step.getStepIndex(), TaskEnums.StepStatus.SKIPPED.name());
                    finishCancelled(task);
                    return;
                }
                if (result == StepOutcome.TIMEOUT) {
                    markRemaining(taskSteps, step.getStepIndex(), TaskEnums.StepStatus.SKIPPED.name());
                    boolean overall = System.currentTimeMillis() >= overallDeadline;
                    task.setStatus(overall ? TaskEnums.TaskStatus.TIMEOUT.name()
                            : TaskEnums.TaskStatus.FAILED.name());
                    task.setFailedStage(TaskEnums.TaskStage.EXECUTE.name());
                    task.setFailedStepIndex(step.getStepIndex());
                    task.setErrorMsg(overall ? "整体超时" : "步骤超时: " + step.getName());
                    task.setFinishedAt(LocalDateTime.now());
                    save(task);
                    return;
                }
                if (result == StepOutcome.FAILED) {
                    markRemaining(taskSteps, step.getStepIndex(), TaskEnums.StepStatus.SKIPPED.name());
                    task.setStatus(TaskEnums.TaskStatus.FAILED.name());
                    task.setFailedStage(TaskEnums.TaskStage.EXECUTE.name());
                    task.setFailedStepIndex(step.getStepIndex());
                    task.setErrorMsg("步骤失败: " + step.getName()
                            + " 退出码=" + taskStep.getExitCode());
                    task.setFinishedAt(LocalDateTime.now());
                    save(task);
                    return;
                }
                priorSteps.add(new StepResultView(step.getStepIndex(), step.getName(),
                        TaskEnums.StepStatus.SUCCESS.name(), taskStep.getExitCode(),
                        taskStep.getLastBodyExcerpt(), taskStep.getStartedAt(),
                        taskStep.getFinishedAt()));
            }
            task.setStatus(TaskEnums.TaskStatus.SUCCESS.name());
            task.setStage(null);
            task.setStepCurrent(steps.size());
            task.setMessage("全部步骤成功");
            task.setFinishedAt(LocalDateTime.now());
            save(task);
        } catch (Exception e) {
            log.error("触发任务 {} 执行异常", taskId, e);
            fail(task, task.getStage() == null ? TaskEnums.TaskStage.MERGE.name() : task.getStage(),
                    task.getStepCurrent(), "执行异常: " + Masking.mask(e.getMessage()));
        } finally {
            release(task);
            runtime.clear(taskId);
            logWriter.clear(taskId);
        }
    }

    /**
     * 执行初始化钩子：先于合并/工作空间/全部业务步骤。
     *
     * @return true 表示成功可继续原流程；false 表示已写入终态，调用方应 return
     */
    private boolean runInit(MergeTask task, Project project, TriggerConfig config,
                            TriggerInitHook hook, long overallDeadline) {
        Long taskId = task.getId();
        String name = hook.getName() == null || hook.getName().isBlank() ? "初始化" : hook.getName();
        if (abortIfNeeded(task, overallDeadline, TaskEnums.TaskStage.INIT)) {
            return false;
        }
        task.setStatus(TaskEnums.TaskStatus.INITIALIZING.name());
        task.setStage(TaskEnums.TaskStage.INIT.name());
        task.setMessage("初始化环境");
        if (task.getStartedAt() == null) {
            task.setStartedAt(LocalDateTime.now());
        }
        save(task);

        TaskStep taskStep = taskStepRepository.findByTaskIdAndStepIndex(taskId, -1)
                .orElseGet(TaskStep::new);
        taskStep.setTaskId(taskId);
        taskStep.setStepIndex(-1);
        taskStep.setStepType("INIT");
        taskStep.setName(name);
        taskStep.setStatus(TaskEnums.StepStatus.RUNNING.name());
        taskStep.setAttempts(0);
        taskStep.setLogSize(0L);
        taskStep.setStartedAt(LocalDateTime.now());
        taskStep.setFinishedAt(null);
        taskStep.setResultCode(null);
        taskStep.setExitCode(null);
        taskStep = taskStepRepository.save(taskStep);

        logWriter.log(taskId, -1, "INIT", "INFO", "开始初始化钩子: " + name);
        try {
            Long environmentId = task.getEnvironmentId() != null
                    ? task.getEnvironmentId() : config.getEnvironmentId();
            Path initDir = homeDir().resolve(props.getInit().getDir())
                    .resolve(String.valueOf(task.getProjectId()))
                    .resolve(String.valueOf(environmentId));
            Files.createDirectories(initDir);
            Path workDir = PathGuard.resolveWithin(initDir, hook.getWorkdir());
            Environment environment = task.getEnvironmentId() == null ? null
                    : environmentRepository.findById(task.getEnvironmentId()).orElse(null);
            Map<String, String> personalEnv = personalEnvService.loadForUser(
                    task.getCreatedByName(), task.getEnvironmentId());
            Map<String, String> env = envAssembler.assemble(project, environment, personalEnv,
                    task.getAutoBranch(), task.getSourceBranches(), taskId, initDir, "", "1");
            env.put("OB_INIT_DIR", initDir.toString());
            env.putAll(parseEnv(hook.getEnvJson()));

            JSONObject cfg = parse(hook.getConfigJson());
            String command = cfg.getStr("command", "");
            String shell = cfg.getStr("shell", props.getStep().getShell());
            try {
                command = expressionEvaluator.renderCommand(command, env,
                        new StepExpressionRoot(List.of(), taskContext(task), env));
            } catch (Exception e) {
                return failInit(task, taskStep, "初始化脚本渲染失败: " + Masking.mask(e.getMessage()));
            }
            String commandLine = command == null ? ""
                    : command.replace("\r\n", " ; ").replace("\n", " ; ");
            logWriter.log(taskId, -1, "INIT", "INFO", "$ " + commandLine);

            long timeout = hook.getTimeoutSeconds() == null
                    ? props.getInit().getDefaultTimeoutSeconds() : hook.getTimeoutSeconds();
            if (timeout <= 0) {
                timeout = props.getInit().getDefaultTimeoutSeconds();
            }
            long initDeadline = System.currentTimeMillis() + timeout * 1000L;
            long effectiveDeadline = Math.min(initDeadline, overallDeadline);
            ScriptExecutor.AttemptResult result = scriptExecutor.runOnce(
                    workDir, taskId, taskStep, "INIT", command, shell, effectiveDeadline, env);
            taskStep.setExitCode(result.exitCode());
            taskStep.setLastBodyExcerpt(truncate(result.excerpt()));
            taskStep.setLogSize(logWriter.size(taskId, -1));
            if (result.cancelled()) {
                taskStep.setStatus(TaskEnums.StepStatus.CANCELLED.name());
                taskStep.setFinishedAt(LocalDateTime.now());
                taskStepRepository.save(taskStep);
                logWriter.log(taskId, -1, "INIT", "WARN", "初始化钩子已取消");
                finishCancelled(task);
                return false;
            }
            if (result.timedOut()) {
                taskStep.setStatus(TaskEnums.StepStatus.TIMEOUT.name());
                taskStep.setResultCode(-1);
                taskStep.setFinishedAt(LocalDateTime.now());
                taskStepRepository.save(taskStep);
                boolean overall = System.currentTimeMillis() >= overallDeadline;
                task.setStatus(overall ? TaskEnums.TaskStatus.TIMEOUT.name()
                        : TaskEnums.TaskStatus.FAILED.name());
                task.setFailedStage(TaskEnums.TaskStage.INIT.name());
                task.setErrorMsg(overall ? "整体超时" : "初始化钩子超时: " + name);
                task.setMessage(overall ? "整体超时" : "初始化钩子超时");
                task.setFinishedAt(LocalDateTime.now());
                save(task);
                logWriter.log(taskId, -1, "INIT", "ERROR", "初始化钩子超时");
                return false;
            }
            if (result.exitCode() == 0) {
                taskStep.setStatus(TaskEnums.StepStatus.SUCCESS.name());
                taskStep.setResultCode(0);
                taskStep.setFinishedAt(LocalDateTime.now());
                taskStepRepository.save(taskStep);
                logWriter.log(taskId, -1, "INIT", "INFO", "初始化钩子成功，退出码=0");
                return true;
            }
            taskStep.setStatus(TaskEnums.StepStatus.FAILED.name());
            taskStep.setResultCode(result.exitCode());
            taskStep.setFinishedAt(LocalDateTime.now());
            taskStepRepository.save(taskStep);
            task.setStatus(TaskEnums.TaskStatus.FAILED.name());
            task.setFailedStage(TaskEnums.TaskStage.INIT.name());
            task.setErrorMsg("初始化钩子失败: " + name + " 退出码=" + result.exitCode());
            task.setMessage("初始化失败");
            task.setFinishedAt(LocalDateTime.now());
            save(task);
            logWriter.log(taskId, -1, "INIT", "ERROR", "初始化钩子失败，退出码=" + result.exitCode());
            return false;
        } catch (Exception e) {
            return failInit(task, taskStep, "初始化钩子异常: " + Masking.mask(e.getMessage()));
        }
    }

    /** INIT 失败/渲染/目录异常统一写终态：任务 FAILED、failed_stage=INIT、step(-1) FAILED。 */
    private boolean failInit(MergeTask task, TaskStep taskStep, String message) {
        taskStep.setStatus(TaskEnums.StepStatus.FAILED.name());
        taskStep.setFinishedAt(LocalDateTime.now());
        taskStep.setLogSize(logWriter.size(task.getId(), -1));
        taskStepRepository.save(taskStep);
        task.setStatus(TaskEnums.TaskStatus.FAILED.name());
        task.setFailedStage(TaskEnums.TaskStage.INIT.name());
        task.setErrorMsg(message);
        task.setMessage("初始化失败");
        task.setFinishedAt(LocalDateTime.now());
        save(task);
        logWriter.log(task.getId(), -1, "INIT", "ERROR", message);
        return false;
    }

    /** INIT 持久目录与业务步骤共用：<home>/<init.dir>/<projectId>/<environmentId>。 */
    private Path initDir(MergeTask task) {
        return homeDir().resolve(props.getInit().getDir())
                .resolve(String.valueOf(task.getProjectId()))
                .resolve(String.valueOf(task.getEnvironmentId()));
    }

    private Path homeDir() {
        String home = props.getHome();
        Path base = home == null || home.isBlank() ? Paths.get("") : Paths.get(home);
        return base.toAbsolutePath().normalize();
    }

    private StepOutcome executeStep(MergeTask task, TaskStep taskStep, TriggerStep step, String command,
                                    String shell, Path workDir, Map<String, String> env,
                                    long effectiveDeadline, int pollSeconds) {
        int attempts = 0;
        long minPoll = props.getStep().getMinPollIntervalMillis();
        while (true) {
            if (runtime.isCancelled(task.getId())) {
                taskStep.setStatus(TaskEnums.StepStatus.CANCELLED.name());
                taskStep.setFinishedAt(LocalDateTime.now());
                taskStepRepository.save(taskStep);
                return StepOutcome.CANCELLED;
            }
            if (System.currentTimeMillis() >= effectiveDeadline) {
                taskStep.setStatus(TaskEnums.StepStatus.TIMEOUT.name());
                taskStep.setFinishedAt(LocalDateTime.now());
                taskStepRepository.save(taskStep);
                return StepOutcome.TIMEOUT;
            }
            attempts++;
            taskStep.setAttempts(attempts);
            taskStep.setStatus(TaskEnums.StepStatus.RUNNING.name());
            env.put("OB_ATTEMPT", String.valueOf(attempts));
            taskStepRepository.save(taskStep);

            ScriptExecutor.AttemptResult result = scriptExecutor.runOnce(workDir, task.getId(), taskStep,
                    step.getName(), command, shell, effectiveDeadline, env);
            taskStep.setExitCode(result.exitCode());
            taskStep.setLastBodyExcerpt(truncate(result.excerpt()));

            if (result.cancelled()) {
                taskStep.setStatus(TaskEnums.StepStatus.CANCELLED.name());
                taskStep.setFinishedAt(LocalDateTime.now());
                taskStepRepository.save(taskStep);
                return StepOutcome.CANCELLED;
            }
            if (result.timedOut()) {
                taskStep.setStatus(TaskEnums.StepStatus.TIMEOUT.name());
                taskStep.setResultCode(-1);
                taskStep.setFinishedAt(LocalDateTime.now());
                taskStepRepository.save(taskStep);
                return StepOutcome.TIMEOUT;
            }
            if (result.exitCode() == 0) {
                taskStep.setStatus(TaskEnums.StepStatus.SUCCESS.name());
                taskStep.setResultCode(0);
                taskStep.setFinishedAt(LocalDateTime.now());
                taskStepRepository.save(taskStep);
                return StepOutcome.SUCCESS;
            }
            if (result.exitCode() == 1 && pollsOnExitOne(step)) {
                // 仅 HTTP/JENKINS 保留 exitCode==1 轮询重试（异步任务未完成）。
                taskStep.setResultCode(1);
                taskStepRepository.save(taskStep);
                long wait = Math.max(minPoll, pollSeconds * 1000L);
                if (!sleepWithCancel(task.getId(), wait, effectiveDeadline)) {
                    boolean cancelled = runtime.isCancelled(task.getId());
                    taskStep.setStatus(cancelled ? TaskEnums.StepStatus.CANCELLED.name()
                            : TaskEnums.StepStatus.TIMEOUT.name());
                    taskStep.setFinishedAt(LocalDateTime.now());
                    taskStepRepository.save(taskStep);
                    return cancelled ? StepOutcome.CANCELLED : StepOutcome.TIMEOUT;
                }
                continue;
            }
            // SCRIPT 任何非 0 退出码立即失败，不重试、不等到整体超时。
            taskStep.setStatus(TaskEnums.StepStatus.FAILED.name());
            taskStep.setResultCode(result.exitCode());
            taskStep.setFinishedAt(LocalDateTime.now());
            taskStepRepository.save(taskStep);
            return StepOutcome.FAILED;
        }
    }

    /**
     * 仅 HTTP/JENKINS 步骤对 exitCode==1 保留轮询重试语义。
     *
     * <p>SCRIPT 步骤（Sprint1 唯一脚本类型）任何非 0 退出码都应立即失败，
     * 避免 Maven BUILD FAILURE 被当成“可重试”直到整体超时。
     */
    private boolean pollsOnExitOne(TriggerStep step) {
        return TaskEnums.StepType.HTTP.name().equals(step.getStepType())
                || TaskEnums.StepType.JENKINS.name().equals(step.getStepType());
    }

    private MergeOutcome doMerge(MergeTask task, Project project, long overallDeadline) {
        task.setStatus(TaskEnums.TaskStatus.MERGING.name());
        task.setStage(TaskEnums.TaskStage.MERGE.name());
        if (task.getStartedAt() == null) {
            task.setStartedAt(LocalDateTime.now());
        }
        save(task);
        logWriter.log(task.getId(), null, "MERGE", "INFO",
                "开始合并 " + project.getBaseBranch() + " + " + task.getSourceBranches());
        List<String> sources = task.getSourceBranches() == null ? List.of()
                : List.of(task.getSourceBranches().split(","));
        BooleanSupplier cancelCheck = () -> runtime.isCancelled(task.getId());
        MergeOutcome outcome = mergeService.merge(task.getId(), project, sources, task.getAutoBranch(),
                cancelCheck, overallDeadline);
        task.setMergeFinishedAt(LocalDateTime.now());
        logWriter.log(task.getId(), null, "MERGE",
                outcome.success() ? "INFO" : "ERROR", outcome.log());
        if (outcome.autoBranch() != null) {
            task.setAutoBranch(outcome.autoBranch());
        }
        task.setBaseCommitSha(outcome.baseCommitSha());
        task.setAutoCommitSha(outcome.autoCommitSha());
        save(task);
        return outcome;
    }

    private void applyMergeTerminal(MergeTask task, MergeOutcome outcome) {
        task.setFinishedAt(LocalDateTime.now());
        switch (outcome.outcome()) {
            case SUCCESS -> {
                upsertAutoBranch(task);
                task.setStatus(TaskEnums.TaskStatus.MERGED.name());
                task.setStage(null);
                task.setMessage("合并成功");
            }
            case CONFLICT -> {
                task.setStatus(TaskEnums.TaskStatus.CONFLICT.name());
                task.setFailedStage(TaskEnums.TaskStage.MERGE.name());
                task.setErrorMsg("冲突分支: " + outcome.conflictBranch()
                        + " 冲突文件: " + String.join(", ", outcome.conflictFiles()));
                task.setMessage("合并冲突");
            }
            case FAILED -> {
                task.setStatus(TaskEnums.TaskStatus.FAILED.name());
                task.setFailedStage(TaskEnums.TaskStage.MERGE.name());
                task.setErrorMsg(Masking.mask(tail(outcome.log())));
                task.setMessage("合并失败");
            }
            default -> {
            }
        }
        save(task);
    }

    private boolean isEmptySources(MergeTask task) {
        return task.getSourceBranches() == null || task.getSourceBranches().isBlank();
    }

    private void upsertAutoBranch(MergeTask task) {
        // 无来源或目标即基分支时，不写入 auto_branch 表
        if (task.getAutoBranch() == null || isEmptySources(task)
                || task.getAutoBranch().equals(task.getBaseBranch())) {
            return;
        }
        AutoBranch branch = autoBranchRepository
                .findByProjectIdAndBranchName(task.getProjectId(), task.getAutoBranch())
                .orElseGet(AutoBranch::new);
        branch.setProjectId(task.getProjectId());
        branch.setBranchName(task.getAutoBranch());
        branch.setBaseBranch(task.getBaseBranch());
        branch.setSourceBranches(task.getSourceBranches());
        int idx = task.getAutoBranch().lastIndexOf('_');
        branch.setSuffix(idx >= 0 ? task.getAutoBranch().substring(idx + 1) : "");
        branch.setLastCommitAt(LocalDateTime.now());
        branch.setLastUsedAt(LocalDateTime.now());
        branch.setDeleted(false);
        if (branch.getCreatedAt() == null) {
            branch.setCreatedAt(LocalDateTime.now());
        }
        autoBranchRepository.save(branch);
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
        }
        return env;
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

    private long overallDeadline(MergeTask task) {
        ZoneId zone = ZoneId.of(props.getScheduler().getTimezone());
        int seconds = task.getOverallTimeoutSeconds() == null
                ? props.getTrigger().getDefaultOverallTimeoutSeconds() : task.getOverallTimeoutSeconds();
        LocalDateTime start = task.getStartedAt() == null ? LocalDateTime.now() : task.getStartedAt();
        return start.atZone(zone).toInstant().toEpochMilli() + seconds * 1000L;
    }

    private boolean sleepWithCancel(Long taskId, long millis, long deadline) {
        long end = System.currentTimeMillis() + millis;
        while (System.currentTimeMillis() < end) {
            if (runtime.isCancelled(taskId) || System.currentTimeMillis() >= deadline) {
                return false;
            }
            try {
                Thread.sleep(Math.min(200, Math.max(1, end - System.currentTimeMillis())));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return true;
    }

    private void markStep(List<TaskStep> steps, Integer stepIndex, String status) {
        steps.stream().filter(s -> s.getStepIndex().equals(stepIndex)).findFirst().ifPresent(s -> {
            s.setStatus(status);
            s.setFinishedAt(LocalDateTime.now());
            taskStepRepository.save(s);
        });
    }

    private void markRemaining(List<TaskStep> steps, Integer currentIndex, String status) {
        steps.stream().filter(s -> s.getStepIndex() > currentIndex
                && TaskEnums.StepStatus.PENDING.name().equals(s.getStatus())).forEach(s -> {
            s.setStatus(status);
            s.setFinishedAt(LocalDateTime.now());
            taskStepRepository.save(s);
        });
    }

    /**
     * 阶段边界的取消/整体超时判定：先到先判，同到以 TIMEOUT 优先，命中即写终态。
     *
     * @param task 任务
     * @param deadline 整体截止时间（Epoch 毫秒）
     * @param stage 当前阶段
     * @return 已写入终态返回 true
     */
    private boolean abortIfNeeded(MergeTask task, long deadline, TaskEnums.TaskStage stage) {
        Long taskId = task.getId();
        boolean cancelled = runtime.isCancelled(taskId);
        boolean timedOut = System.currentTimeMillis() >= deadline;
        if (timedOut && (!cancelled || !runtime.isCancelledBefore(taskId, deadline))) {
            finishTimeout(task, stage);
            return true;
        }
        if (cancelled) {
            finishCancelled(task);
            return true;
        }
        return false;
    }

    /**
     * 写入整体超时终态（项目锁由 finally 统一释放，不在此重复释放）。
     *
     * @param task 任务
     * @param stage 失败阶段
     */
    private void finishTimeout(MergeTask task, TaskEnums.TaskStage stage) {
        task.setStatus(TaskEnums.TaskStatus.TIMEOUT.name());
        task.setFailedStage(stage.name());
        task.setErrorMsg("整体超时");
        task.setMessage("整体超时");
        task.setFinishedAt(LocalDateTime.now());
        save(task);
        logWriter.log(task.getId(), null, stage.name(), "WARN", "整体超时");
    }

    private void finishCancelled(MergeTask task) {
        task.setStatus(TaskEnums.TaskStatus.CANCELLED.name());
        task.setFinishedAt(LocalDateTime.now());
        task.setMessage("已取消");
        save(task);
        logWriter.log(task.getId(), null, "CANCEL", "WARN", "任务已取消");
    }

    private void fail(MergeTask task, String failedStage, Integer failedStepIndex, String message) {
        task.setStatus(TaskEnums.TaskStatus.FAILED.name());
        task.setFailedStage(failedStage);
        task.setFailedStepIndex(failedStepIndex);
        task.setErrorMsg(message);
        task.setFinishedAt(LocalDateTime.now());
        save(task);
    }

    private Project loadProject(MergeTask task) {
        return projectRepository.findById(task.getProjectId())
                .orElseThrow(() -> new IllegalStateException("项目不存在"));
    }

    private void save(MergeTask task) {
        taskRepository.save(task);
    }

    private void release(MergeTask task) {
        try {
            if (task != null && task.getProjectId() != null && task.getId() != null) {
                lockService.release(task.getProjectId(), task.getId());
            }
        } catch (Exception e) {
            log.warn("释放项目锁失败: task={}", task == null ? null : task.getId(), e);
        }
    }

    private String tail(String text) {
        if (text == null) {
            return "";
        }
        String t = text.strip();
        return t.length() > 1000 ? t.substring(t.length() - 1000) : t;
    }

    private String truncate(String text) {
        if (text == null) {
            return null;
        }
        int max = Math.max(2000, props.getStep().getExcerptMaxChars());
        return text.length() > max ? text.substring(text.length() - max) : text;
    }

    /**
     * 注入前序步骤结果环境变量。
     *
     * @param env 环境变量
     * @param priorSteps 已完成步骤
     */
    private void injectStepResults(Map<String, String> env, List<StepResultView> priorSteps) {
        env.put("OB_STEP_COUNT", String.valueOf(priorSteps.size()));
        int budget = Math.max(0, props.getStep().getEnvOutputTotalMaxChars());
        int perVar = Math.max(0, props.getStep().getEnvOutputMaxChars());
        for (StepResultView step : priorSteps) {
            String prefix = "OB_STEP_" + step.getIndex();
            env.put(prefix + "_NAME", nullToEmpty(step.getName()));
            env.put(prefix + "_STATUS", nullToEmpty(step.getStatus()));
            env.put(prefix + "_EXIT_CODE",
                    step.getExitCode() == null ? "" : String.valueOf(step.getExitCode()));
            String output = nullToEmpty(step.getOutput());
            int max = Math.min(perVar, budget);
            if (output.length() > max) {
                output = output.substring(output.length() - max);
            }
            budget -= output.length();
            env.put(prefix + "_OUTPUT", output);
        }
    }

    private TaskExpressionView taskContext(MergeTask task) {
        return new TaskExpressionView(task.getId(), task.getProjectId(), task.getEnvironmentId(),
                task.getBaseBranch(), task.getSourceBranches(), task.getAutoBranch(),
                task.getAutoCommitSha());
    }

    private String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private enum StepOutcome {
        SUCCESS, FAILED, TIMEOUT, CANCELLED
    }
}
