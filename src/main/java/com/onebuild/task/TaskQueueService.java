package com.onebuild.task;

import com.onebuild.common.ApiException;
import com.onebuild.config.AppProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * 项目级互斥与按项目 FIFO 任务队列（2.8）。
 *
 * <p>入口 = 项目 + 环境（纯 MERGE 环境视为 null）。同入口已有活跃任务 → 409 PROJECT_BUSY；
 * 不同入口且项目已有活跃任务/锁 → 入 QUEUED；当前任务终态释放锁后按 id 顺序提升。</p>
 *
 * <p>每个项目使用独立内存 monitor 串行化入队/调度，DB（merge_task + project_lock）为权威数据。</p>
 */
@Service
public class TaskQueueService {

    private static final Logger log = LoggerFactory.getLogger(TaskQueueService.class);
    private static final Collection<String> ACTIVE = TaskEnums.ACTIVE_STATUSES;
    private static final Collection<String> RUNNING = TaskEnums.RUNNING_STATUSES;
    private static final String QUEUED = TaskEnums.TaskStatus.QUEUED.name();
    private static final String PENDING = TaskEnums.TaskStatus.PENDING.name();

    private final ConcurrentHashMap<Long, Object> projectMonitors = new ConcurrentHashMap<>();
    private final MergeTaskRepository taskRepository;
    private final ProjectLockRepository lockRepository;
    private final ProjectLockService projectLockService;
    private final TaskOrchestrator orchestrator;
    private final AppProperties props;

    public TaskQueueService(MergeTaskRepository taskRepository, ProjectLockRepository lockRepository,
                            ProjectLockService projectLockService, TaskOrchestrator orchestrator,
                            AppProperties props) {
        this.taskRepository = taskRepository;
        this.lockRepository = lockRepository;
        this.projectLockService = projectLockService;
        this.orchestrator = orchestrator;
        this.props = props;
    }

    /** 入队或直接启动任务；同入口忙碌 409，项目忙碌且不同入口则排队。 */
    public MergeTask submit(MergeTask task, Long operatorId) {
        Long projectId = task.getProjectId();
        Object monitor = monitor(projectId);
        synchronized (monitor) {
            ProjectLock lock = lockRepository.findById(projectId).orElse(null);
            if (lock != null) {
                Long lockedTaskId = lock.getTaskId();
                MergeTask lockedTask = lockedTaskId == null ? null
                        : taskRepository.findById(lockedTaskId).orElse(null);
                if (lockedTask == null || !RUNNING.contains(lockedTask.getStatus())) {
                    // 历史/清理系统锁/测试假锁：无法判定占用任务，整体忙碌以兼容旧契约
                    throw ApiException.conflict("PROJECT_BUSY",
                            "项目存在运行中任务，请勿重复触发", busyData(lock, null, false));
                }
            }
            List<MergeTask> active = effectiveActive(projectId, lock);
            MergeTask sameEntrance = active.stream()
                    .filter(t -> Objects.equals(t.getEnvironmentId(), task.getEnvironmentId()))
                    .findFirst().orElse(null);
            if (sameEntrance != null) {
                log.warn("同入口任务忙碌，拒绝重复触发: project={}, env={}, lock={}, occupying={}, status={}",
                        projectId, task.getEnvironmentId(), lock != null,
                        sameEntrance.getId(), sameEntrance.getStatus());
                throw ApiException.conflict("PROJECT_BUSY",
                        "项目正在部署，请勿重复触发", busyData(lock, sameEntrance,
                                QUEUED.equals(sameEntrance.getStatus())));
            }
            boolean hasRunningTask = active.stream().anyMatch(t -> RUNNING.contains(t.getStatus()));
            if (lock != null || hasRunningTask || !active.isEmpty()) {
                long queuedCount = active.stream().filter(t -> QUEUED.equals(t.getStatus())).count();
                int limit = queueLimit();
                if (queuedCount >= limit) {
                    Map<String, Object> data = new LinkedHashMap<>();
                    data.put("queuedCount", queuedCount);
                    data.put("limit", limit);
                    throw ApiException.conflict("PROJECT_QUEUE_FULL",
                            "项目排队任务已达上限 " + limit, data);
                }
                task.setStatus(QUEUED);
                MergeTask saved = taskRepository.saveAndFlush(task);
                task.setId(saved.getId());
                return saved;
            }
            task.setStatus(PENDING);
            try {
                projectLockService.createWithLock(task, operatorId == null ? 0L : operatorId);
            } catch (DataIntegrityViolationException e) {
                ProjectLock current = lockRepository.findById(projectId).orElse(null);
                throw ApiException.conflict("PROJECT_BUSY",
                        "项目存在运行中任务，请勿重复触发", busyData(current, null, false));
            }
        }
        tryDispatch(task);
        return task;
    }

    /** 异步派发；线程池拒绝等同步失败回退 QUEUED 并释放该任务的项目锁，不外抛。 */
    public void tryDispatch(MergeTask task) {
        if (task == null || task.getId() == null || task.getProjectId() == null) {
            return;
        }
        if (!PENDING.equals(task.getStatus())) {
            return;
        }
        try {
            if (TaskEnums.TaskType.MERGE.name().equals(task.getTaskType())) {
                orchestrator.runMergeAsync(task.getId());
            } else {
                orchestrator.runTriggerAsync(task.getId());
            }
        } catch (RuntimeException e) {
            log.warn("任务提交线程池被拒绝，回退排队: task={}, project={}",
                    task.getId(), task.getProjectId(), e);
            try {
                if (projectLockService.revertQueued(task.getId())) {
                    task.setStatus(QUEUED);
                }
            } catch (Exception ex) {
                log.error("任务回退排队失败: task={}", task.getId(), ex);
            }
        }
    }

    /** 当前任务终态后按项目 FIFO 提升队头。 */
    @EventListener
    public void onTaskTerminal(TaskTerminalEvent event) {
        if (event == null || event.projectId() == null) {
            return;
        }
        try {
            dispatchNext(event.projectId());
        } catch (Exception e) {
            log.warn("任务终态后队列派发失败: project={}", event.projectId(), e);
        }
    }

    public void dispatchNext(Long projectId) {
        if (projectId == null) {
            return;
        }
        MergeTask head;
        Object monitor = monitor(projectId);
        synchronized (monitor) {
            ProjectLock lock = lockRepository.findById(projectId).orElse(null);
            if (lock != null) {
                return;
            }
            List<MergeTask> active = effectiveActive(projectId, lock);
            if (active.stream().anyMatch(t -> RUNNING.contains(t.getStatus()))) {
                return;
            }
            head = active.stream().filter(t -> QUEUED.equals(t.getStatus())).findFirst().orElse(null);
            if (head == null) {
                return;
            }
            if (!projectLockService.promoteQueued(head.getId())) {
                return;
            }
            head.setStatus(PENDING);
        }
        tryDispatch(head);
    }

    /** 定时兜底重试：扫描 QUEUED 任务并按项目去重派发，逐项目隔离异常。 */
    @Scheduled(fixedDelayString = "${one-build.task.queue-retry-millis:2000}")
    public void retryQueued() {
        dispatchQueuedProjects();
    }

    /** 启动恢复后调用：恢复保留的 QUEUED 任务。 */
    public void resumeQueuedTasks() {
        dispatchQueuedProjects();
    }

    private void dispatchQueuedProjects() {
        List<MergeTask> queued = taskRepository.findByStatusOrderByIdAsc(QUEUED);
        Set<Long> projectIds = queued.stream().map(MergeTask::getProjectId)
                .filter(Objects::nonNull)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        for (Long projectId : projectIds) {
            try {
                dispatchNext(projectId);
            } catch (Exception e) {
                log.warn("队列重试派发失败: project={}", projectId, e);
            }
        }
    }

    public boolean isProjectBusy(Long projectId) {
        if (projectId == null) {
            return false;
        }
        return lockRepository.findById(projectId).isPresent()
                || taskRepository.existsByProjectIdAndStatusIn(projectId, ACTIVE);
    }

    public List<MergeTask> activeTasks(Long projectId) {
        return taskRepository.findByProjectIdAndStatusInOrderByIdAsc(projectId, ACTIVE);
    }

    public List<MergeTask> queuedTasks(Long projectId) {
        return taskRepository.findByProjectIdAndStatusOrderByIdAsc(projectId, QUEUED);
    }

    /** 排队位置（1 基）；非 QUEUED 或不存在返回 null。 */
    public Integer queuePosition(MergeTask task) {
        if (task == null || !QUEUED.equals(task.getStatus()) || task.getProjectId() == null
                || task.getId() == null) {
            return null;
        }
        List<MergeTask> queued = queuedTasks(task.getProjectId());
        for (int i = 0; i < queued.size(); i++) {
            if (task.getId().equals(queued.get(i).getId())) {
                return i + 1;
            }
        }
        return null;
    }

    private Object monitor(Long projectId) {
        return projectMonitors.computeIfAbsent(projectId, ignored -> new Object());
    }

    /**
     * 有效活跃任务：持锁时全部活跃任务参与互斥/排队；无锁时仅 QUEUED 任务有效。
     *
     * <p>2.8 原子创建/提升保证每个非 QUEUED 活跃任务必持有 project_lock；
     * 无锁残留的运行态是外部释放锁造成的历史孤儿，忽略以免队列永久死锁并兼容旧测试夹具。</p>
     */
    private List<MergeTask> effectiveActive(Long projectId, ProjectLock lock) {
        List<MergeTask> active = activeTasks(projectId);
        if (lock != null) {
            return active;
        }
        return active.stream().filter(t -> QUEUED.equals(t.getStatus())).toList();
    }

    private int queueLimit() {
        AppProperties.Task task = props == null ? null : props.getTask();
        return task == null ? 20 : Math.max(0, task.getProjectQueueLimit());
    }

    private Map<String, Object> busyData(ProjectLock lock, MergeTask occupying, boolean queued) {
        Map<String, Object> data = new LinkedHashMap<>();
        Long taskId = occupying != null ? occupying.getId() : (lock == null ? null : lock.getTaskId());
        String operator = occupying != null && occupying.getCreatedByName() != null
                ? occupying.getCreatedByName()
                : (taskId == null ? "system" : taskRepository.findById(taskId)
                        .map(MergeTask::getCreatedByName).orElse("system"));
        LocalDateTime startedAt = occupying != null
                ? (occupying.getStartedAt() == null ? occupying.getCreatedAt() : occupying.getStartedAt())
                : (lock == null ? null : lock.getAcquiredAt());
        data.put("taskId", taskId);
        data.put("operator", operator);
        data.put("startedAt", startedAt);
        data.put("environmentId", occupying != null ? occupying.getEnvironmentId() : null);
        data.put("status", occupying != null ? occupying.getStatus() : null);
        data.put("queued", queued);
        return data;
    }
}
