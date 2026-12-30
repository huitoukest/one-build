package com.onebuild.trigger;

import com.onebuild.common.ApiException;
import com.onebuild.git.GitService;
import com.onebuild.project.Project;
import com.onebuild.task.TaskEnums;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 统一步骤目录服务：统一排序、step_index 重算、内置自动步骤种子/不可变、执行计划解析。
 *
 * <p>单一事实源：所有步骤（用户 + 内置）都在 trigger_step；排序键 (stepCategory, sortValue, id)；
 * 并发 ensureBuiltins 采用 spike gate 验证的「独立新事务插入 + 冲突后新事务重读」语义。</p>
 */
@Service
public class StepCatalogService {

    private static final Logger log = LoggerFactory.getLogger(StepCatalogService.class);
    private static final Long ACTIVE_BATCH = 0L;
    /** 内置行插入临时 step_index 区间（-200000..），与迁移(-300000..)/重算(-100000..)不重叠。 */
    private static final int BUILTIN_TEMP_BASE = -200000;
    private static final int RECOMPUTE_TEMP_BASE = -100000;

    public static final Comparator<TriggerStep> SORT = Comparator
            .comparing(TriggerStep::getStepCategory, Comparator.nullsLast(Integer::compareTo))
            .thenComparing(TriggerStep::getSortValue, Comparator.nullsLast(Integer::compareTo))
            .thenComparing(TriggerStep::getId, Comparator.nullsLast(Long::compareTo));

    private final TriggerStepRepository stepRepository;
    private final TriggerConfigRepository configRepository;
    private final GitService gitService;
    private final TransactionTemplate txTemplate;

    public StepCatalogService(TriggerStepRepository stepRepository,
                              TriggerConfigRepository configRepository,
                              GitService gitService,
                              PlatformTransactionManager transactionManager) {
        this.stepRepository = stepRepository;
        this.configRepository = configRepository;
        this.gitService = gitService;
        this.txTemplate = new TransactionTemplate(transactionManager);
        this.txTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** 一个计划执行单元：executionIndex 为统一 0 基执行序号。 */
    public record PlannedStep(int executionIndex, TriggerStep step, int stepCategory,
                              String builtinKey, int configStepIndex, boolean effectiveEnabled) {
    }

    /**
     * 幂等补齐每个活跃配置的 3 个内置自动步骤，并重算 step_index。
     * 并发冲突时捕获唯一约束异常后在新事务重读校验（spike gate 结论）。
     */
    public void ensureBuiltins(Long configId) {
        ensureBuiltins(configId, null);
    }

    /** 补齐内置步骤并显式指定归属（用于配置刚创建、独立事务尚不可见配置行的场景）。 */
    public void ensureBuiltins(Long configId, Long ownerIdHint) {
        try {
            txTemplate.executeWithoutResult(status -> doEnsureBuiltins(configId, ownerIdHint));
        } catch (DataIntegrityViolationException e) {
            long builtins = countBuiltins(configId);
            if (builtins < BuiltinStepKeys.ALL.size()) {
                log.warn("补齐内置步骤并发冲突且校验不完整 config={} builtins={}", configId, builtins, e);
                throw e;
            }
            log.debug("补齐内置步骤并发冲突，新事务重读确认已完整 config={}", configId);
        }
    }

    /** 在调用方现有事务内补齐内置步骤（供 @Transactional 服务调用，避免 REQUIRES_NEW 嵌套挂起）。 */
    public void ensureBuiltinsInCurrentTx(Long configId) {
        doEnsureBuiltins(configId, null);
    }

    /** 在调用方现有事务内重算 step_index（供 @Transactional 服务调用）。 */
    public void recomputeStepIndexInCurrentTx(Long configId) {
        recomputeStepIndexInternal(configId);
    }

    private void doEnsureBuiltins(Long configId, Long ownerIdHint) {
        List<TriggerStep> active = activeSorted(configId);
        Set<String> present = new HashSet<>();
        for (TriggerStep step : active) {
            if (step.getBuiltinKey() != null) {
                present.add(step.getBuiltinKey());
            }
        }
        int k = 0;
        LocalDateTime now = LocalDateTime.now();
        Long configOwnerId = ownerIdHint != null ? ownerIdHint
                : (configRepository == null ? null
                : configRepository.findById(configId).map(TriggerConfig::getOwnerId).orElse(null));
        Long ownerId = configOwnerId == null ? 0L : configOwnerId;
        for (BuiltinStepKeys.Builtin builtin : BuiltinStepKeys.ALL) {
            if (present.contains(builtin.key())) {
                continue;
            }
            TriggerStep step = new TriggerStep();
            step.setTriggerConfigId(configId);
            step.setOwnerId(ownerId);
            step.setStepIndex(BUILTIN_TEMP_BASE - k);
            step.setStepCategory(TaskEnums.StepCategory.AUTO.code());
            step.setSortValue(builtin.defaultSortValue());
            step.setBuiltinKey(builtin.key());
            step.setName(builtin.name());
            step.setStepType(TaskEnums.StepType.AUTO.name());
            step.setConfigJson("{}");
            step.setWorkdir(".");
            step.setEnvJson("{}");
            step.setTimeoutSeconds(null);
            step.setPollIntervalSeconds(0);
            step.setEnabled(true);
            step.setDeleteBatchId(ACTIVE_BATCH);
            step.setCreatedBy("system");
            step.setUpdatedBy("system");
            step.setCreatedAt(now);
            step.setUpdatedAt(now);
            stepRepository.saveAndFlush(step);
            k++;
        }
        if (k > 0) {
            recomputeStepIndexInternal(configId);
        }
    }

    /** 按统一排序公式把活跃行 step_index 两阶段重写为 0..N-1（幂等）。 */
    public void recomputeStepIndex(Long configId) {
        txTemplate.executeWithoutResult(status -> recomputeStepIndexInternal(configId));
    }

    private void recomputeStepIndexInternal(Long configId) {
        List<TriggerStep> active = activeSorted(configId);
        boolean change = false;
        for (int i = 0; i < active.size(); i++) {
            if (!Integer.valueOf(i).equals(active.get(i).getStepIndex())) {
                change = true;
                break;
            }
        }
        if (!change) {
            return;
        }
        for (int i = 0; i < active.size(); i++) {
            active.get(i).setStepIndex(RECOMPUTE_TEMP_BASE - i);
        }
        stepRepository.saveAllAndFlush(active);
        for (int i = 0; i < active.size(); i++) {
            active.get(i).setStepIndex(i);
        }
        stepRepository.saveAllAndFlush(active);
    }

    /** 活跃行按统一排序键读取。 */
    public List<TriggerStep> activeSorted(Long configId) {
        List<TriggerStep> steps = new ArrayList<>(stepRepository
                .findByTriggerConfigIdAndDeleteBatchIdOrderByStepCategoryAscSortValueAscIdAsc(
                        configId, ACTIVE_BATCH));
        steps.sort(SORT);
        return steps;
    }

    private long countBuiltins(Long configId) {
        return stepRepository
                .findByTriggerConfigIdAndDeleteBatchIdAndBuiltinKeyIsNotNull(configId, ACTIVE_BATCH)
                .stream().filter(s -> BuiltinStepKeys.isBuiltinKey(s.getBuiltinKey())).count();
    }

    /**
     * 解析任务执行计划：统一排序、过滤/适用性判定、生成连续执行序号。
     *
     * @param hasSources 来源分支是否非空（AUTO3 适用条件之一）
     */
    public List<PlannedStep> resolvePlan(TriggerConfig config, Project project, boolean hasSources) {
        ensureBuiltins(config.getId());
        List<PlannedStep> plans = new ArrayList<>();
        for (TriggerStep step : activeSorted(config.getId())) {
            boolean builtin = step.getBuiltinKey() != null;
            if (builtin) {
                if (BuiltinStepKeys.AUTO_PUSH_REMOTE.equals(step.getBuiltinKey())) {
                    boolean applicable = effectiveEnabled(step, project) && hasSources;
                    if (!applicable) {
                        continue;
                    }
                }
            } else if (!Boolean.TRUE.equals(step.getEnabled())) {
                continue;
            }
            int idx = step.getStepIndex() == null ? plans.size() : step.getStepIndex();
            plans.add(new PlannedStep(plans.size(), step,
                    step.getStepCategory() == null ? TaskEnums.StepCategory.CUSTOM.code()
                            : step.getStepCategory(),
                    step.getBuiltinKey(), idx, effectiveEnabled(step, project)));
        }
        return plans;
    }

    /** 内置步骤有效启用：AUTO1/AUTO2 true；AUTO3 由项目 autoPush + 远程决定。 */
    public boolean effectiveEnabled(TriggerStep step, Project project) {
        if (step.getBuiltinKey() == null) {
            return !Boolean.FALSE.equals(step.getEnabled());
        }
        if (BuiltinStepKeys.AUTO_PUSH_REMOTE.equals(step.getBuiltinKey())) {
            com.onebuild.project.RepoType type = com.onebuild.project.RepoType.of(project.getRepoType());
            boolean remoteGit = type == com.onebuild.project.RepoType.GIT_HTTP
                    || type == com.onebuild.project.RepoType.GIT_SSH;
            return remoteGit && !Boolean.FALSE.equals(project.getAutoPush());
        }
        return true;
    }

    /** 校验 sortValue：null→default；否则必须 0..1000 整数。 */
    public int validateSortValue(Integer value, int defaultIfNull) {
        if (value == null) {
            return defaultIfNull;
        }
        if (value < 0 || value > 1000) {
            throw ApiException.badRequest("排序值必须为 0-1000 的整数");
        }
        return value;
    }

    /** 校验用户步骤类别：null→3；仅 1/3/4。 */
    public int validateUserCategory(Integer value, int defaultIfNull) {
        if (value == null) {
            return defaultIfNull;
        }
        if (!TaskEnums.StepCategory.isUserEditable(value)) {
            throw ApiException.badRequest("步骤类别必须为 1/3/4（自动处理仅系统内置）");
        }
        return value;
    }

    /**
     * 内置步骤仅允许调整 sortValue，并校验 AUTO1 &lt;= AUTO2 &lt;= AUTO3。
     *
     * @return 更新后的内置步骤
     */
    public TriggerStep updateBuiltin(Long configId, TriggerStep builtin, Integer newSortValue) {
        if (newSortValue == null) {
            return builtin;
        }
        int value = validateSortValue(newSortValue, builtin.getSortValue() == null ? 0 : builtin.getSortValue());
        long v1 = sortValueOf(configId, BuiltinStepKeys.AUTO_CHECK_OR_PULL, builtin, value);
        long v2 = sortValueOf(configId, BuiltinStepKeys.AUTO_MERGE_LOCAL, builtin, value);
        long v3 = sortValueOf(configId, BuiltinStepKeys.AUTO_PUSH_REMOTE, builtin, value);
        if (v1 > v2 || v2 > v3) {
            throw ApiException.badRequest("BUILTIN_ORDER_INVALID: 内置步骤排序值必须满足 AUTO1<=AUTO2<=AUTO3");
        }
        builtin.setSortValue(value);
        builtin.setUpdatedAt(LocalDateTime.now());
        TriggerStep saved = stepRepository.save(builtin);
        recomputeStepIndex(configId);
        return saved;
    }

    private int sortValueOf(Long configId, String key, TriggerStep current, int currentNewValue) {
        if (key.equals(current.getBuiltinKey())) {
            return currentNewValue;
        }
        return stepRepository.findByTriggerConfigIdAndBuiltinKeyAndDeleteBatchId(configId, key, ACTIVE_BATCH)
                .map(s -> s.getSortValue() == null ? 0 : s.getSortValue())
                .orElseGet(() -> BuiltinStepKeys.byKey(key).defaultSortValue());
    }
}
