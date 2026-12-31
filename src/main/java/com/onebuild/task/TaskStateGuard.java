package com.onebuild.task;

import com.onebuild.common.ApiException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Set;

/**
 * 任务终态并发保护：通过数据库行锁串行化编排器保存与强制取消。
 *
 * <p>编排器终态写入与强制取消都先 {@code select ... for update} 锁定任务行，
 * 避免“读库检查 force_cancelled → 写库”之间的非原子窗口覆盖强制取消终态。</p>
 */
@Component
public class TaskStateGuard {

    private static final Set<String> TERMINAL = TaskEnums.TERMINAL_STATUSES;

    private final MergeTaskRepository taskRepository;

    public TaskStateGuard(MergeTaskRepository taskRepository) {
        this.taskRepository = taskRepository;
    }

    public record ForceCancelResult(Long projectId, String previousStatus) {
    }

    /**
     * 在行锁内检查是否已被强制取消；若是则把库中强制终态复制回内存对象且不覆盖库；
     * 否则保存内存任务。
     *
     * @return true 表示已保存；false 表示已强制取消、本次保存被抑制
     */
    @Transactional
    public boolean saveUnlessForced(MergeTask task) {
        if (task.getId() != null) {
            MergeTask latest = taskRepository.findByIdForUpdate(task.getId()).orElse(null);
            if (isForceCancelled(latest)) {
                copyForcedState(task, latest);
                return false;
            }
        }
        taskRepository.save(task);
        return true;
    }

    /**
     * 行锁内强制取消：任务不存在 404、已终态 400；写入 CANCELLED + forceCancelled=true。
     */
    @Transactional
    public ForceCancelResult forceCancel(Long taskId, String message, LocalDateTime finishedAt) {
        MergeTask task = taskRepository.findByIdForUpdate(taskId)
                .orElseThrow(() -> ApiException.notFound("任务不存在"));
        if (TERMINAL.contains(task.getStatus())) {
            throw ApiException.badRequest("任务已处于终态，无法取消");
        }
        String previous = task.getStatus();
        task.setStatus(TaskEnums.TaskStatus.CANCELLED.name());
        task.setForceCancelled(true);
        task.setStage(null);
        task.setFailedStage(null);
        task.setFailedStepIndex(null);
        task.setErrorMsg(null);
        task.setMessage(message);
        task.setFinishedAt(finishedAt);
        taskRepository.save(task);
        return new ForceCancelResult(task.getProjectId(), previous);
    }

    /** 排队中任务直接取消：行锁校验非终态，置 CANCELLED；不触碰运行任务与项目锁。 */
    @Transactional
    public void cancelQueued(Long taskId, LocalDateTime finishedAt) {
        MergeTask task = taskRepository.findByIdForUpdate(taskId)
                .orElseThrow(() -> ApiException.notFound("任务不存在"));
        if (TERMINAL.contains(task.getStatus())) {
            throw ApiException.badRequest("任务已处于终态，无法取消");
        }
        task.setStatus(TaskEnums.TaskStatus.CANCELLED.name());
        task.setMessage("已取消（排队中）");
        task.setFinishedAt(finishedAt);
        taskRepository.save(task);
    }

    private static boolean isForceCancelled(MergeTask latest) {
        return latest != null
                && TaskEnums.TaskStatus.CANCELLED.name().equals(latest.getStatus())
                && Boolean.TRUE.equals(latest.getForceCancelled());
    }

    private static void copyForcedState(MergeTask target, MergeTask latest) {
        target.setStatus(latest.getStatus());
        target.setForceCancelled(true);
        target.setMessage(latest.getMessage());
        target.setErrorMsg(latest.getErrorMsg());
        target.setFailedStage(latest.getFailedStage());
        target.setFailedStepIndex(latest.getFailedStepIndex());
        target.setStage(latest.getStage());
        target.setFinishedAt(latest.getFinishedAt());
    }
}
