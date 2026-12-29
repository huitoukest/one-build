package com.onebuild.cleanup;

import com.onebuild.config.AppProperties;
import com.onebuild.task.MergeTask;
import com.onebuild.task.MergeTaskRepository;
import com.onebuild.task.TaskLogRepository;
import com.onebuild.task.TaskStepRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

/** 终态任务及其日志/步骤的保留清理；按单任务事务隔离，失败不中断其余。 */
@Service
public class TaskRetentionService {

    private static final Logger log = LoggerFactory.getLogger(TaskRetentionService.class);

    private final MergeTaskRepository taskRepository;
    private final TaskLogRepository taskLogRepository;
    private final TaskStepRepository taskStepRepository;
    private final AppProperties props;
    private final PlatformTransactionManager txManager;
    private final ApplicationContext context;

    @PersistenceContext
    private EntityManager entityManager;

    public TaskRetentionService(MergeTaskRepository taskRepository,
                                TaskLogRepository taskLogRepository,
                                TaskStepRepository taskStepRepository,
                                AppProperties props) {
        this(taskRepository, taskLogRepository, taskStepRepository, props, null, null);
    }

    @Autowired
    public TaskRetentionService(MergeTaskRepository taskRepository,
                                TaskLogRepository taskLogRepository,
                                TaskStepRepository taskStepRepository,
                                AppProperties props,
                                PlatformTransactionManager txManager,
                                ApplicationContext context) {
        this.taskRepository = taskRepository;
        this.taskLogRepository = taskLogRepository;
        this.taskStepRepository = taskStepRepository;
        this.props = props;
        this.txManager = txManager;
        this.context = context;
    }

    /** 清理超过 days 天的终态任务及 task_log/task_step；days<=0 关闭；返回成功删除数量。 */
    public int purgeExpired(int days) {
        if (days <= 0) {
            log.info("任务保留清理已关闭（taskDays={}）", days);
            return 0;
        }
        ZoneId zone = zone();
        LocalDateTime cutoff = LocalDateTime.now(zone).minusDays(days);
        List<MergeTask> expired = new ArrayList<>();
        for (MergeTask task : taskRepository.findAll()) {
            if (task == null || task.getId() == null
                    || !CleanupStatuses.TERMINAL.contains(task.getStatus())) {
                continue;
            }
            LocalDateTime time = task.getFinishedAt() != null ? task.getFinishedAt() : task.getCreatedAt();
            if (time != null && time.isBefore(cutoff)) {
                expired.add(task);
            }
        }
        int deleted = 0;
        int failed = 0;
        TransactionTemplate template = txManager == null ? null : new TransactionTemplate(txManager);
        for (MergeTask task : expired) {
            Long taskId = task.getId();
            try {
                if (template == null) {
                    deleteTaskCascade(taskId);
                } else {
                    template.executeWithoutResult(status -> deleteTaskCascade(taskId));
                }
                deleted++;
            } catch (Exception e) {
                failed++;
                log.warn("清理超期任务 {} 失败（已跳过）: {}", taskId,
                        com.onebuild.common.Masking.mask(e.getMessage()));
            }
        }
        if (deleted > 0 || failed > 0) {
            log.info("任务保留清理完成: days={}, deleted={}, failed={}", days, deleted, failed);
            CleanupAuditBridge.record(context, "CLEANUP", "TASK", "system",
                    "任务与日志保留清理: days=" + days + ", deleted=" + deleted + ", failed=" + failed);
        }
        return deleted;
    }

    /** 单任务级联删除（事务内执行）。 */
    public void deleteTaskCascade(Long taskId) {
        if (entityManager != null) {
            entityManager.createQuery("delete from TaskLog l where l.taskId = :taskId")
                    .setParameter("taskId", taskId).executeUpdate();
            entityManager.createQuery("delete from TaskStep s where s.taskId = :taskId")
                    .setParameter("taskId", taskId).executeUpdate();
        } else {
            List<com.onebuild.task.TaskLog> logs = taskLogRepository.findAll().stream()
                    .filter(item -> taskId.equals(item.getTaskId()))
                    .toList();
            if (!logs.isEmpty()) {
                taskLogRepository.deleteAll(logs);
            }
            taskStepRepository.deleteAll(taskStepRepository.findByTaskIdOrderByStepIndexAsc(taskId));
        }
        taskRepository.deleteById(taskId);
    }

    private ZoneId zone() {
        try {
            return ZoneId.of(props.getScheduler().getTimezone());
        } catch (Exception e) {
            return ZoneId.systemDefault();
        }
    }
}
