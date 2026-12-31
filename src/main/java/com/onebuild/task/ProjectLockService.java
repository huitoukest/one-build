package com.onebuild.task;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

@Service
public class ProjectLockService {

    private static final Logger log = LoggerFactory.getLogger(ProjectLockService.class);

    private final MergeTaskRepository taskRepository;
    private final ProjectLockRepository lockRepository;

    public ProjectLockService(MergeTaskRepository taskRepository,
                              ProjectLockRepository lockRepository) {
        this.taskRepository = taskRepository;
        this.lockRepository = lockRepository;
    }

    @Transactional
    public MergeTask createWithLock(MergeTask task, Long operatorId) {
        taskRepository.save(task);
        ProjectLock lock = new ProjectLock();
        lock.setProjectId(task.getProjectId());
        lock.setTaskId(task.getId());
        lock.setAcquiredBy(operatorId);
        lock.setAcquiredAt(LocalDateTime.now());
        lockRepository.saveAndFlush(lock);
        return task;
    }

    @Transactional
    public void release(Long projectId, Long taskId) {
        lockRepository.deleteByProjectIdAndTaskId(projectId, taskId);
    }

    /**
     * 行锁校验队头任务仍为 QUEUED 且项目无锁后，原子提升为 PENDING 并占有项目锁。
     *
     * <p>项目锁是唯一占用依据（配合项目内存 monitor 串行化）；无锁残留的历史 RUNNING 孤儿任务
     * 不应永久阻塞队列提升。</p>
     *
     * @return true 表示提升成功，调用方可随后派发异步执行
     */
    @Transactional
    public boolean promoteQueued(Long taskId) {
        MergeTask task = taskRepository.findByIdForUpdate(taskId).orElse(null);
        if (task == null || task.getProjectId() == null
                || !TaskEnums.TaskStatus.QUEUED.name().equals(task.getStatus())) {
            return false;
        }
        Long projectId = task.getProjectId();
        if (lockRepository.findById(projectId).isPresent()) {
            return false;
        }
        task.setStatus(TaskEnums.TaskStatus.PENDING.name());
        taskRepository.saveAndFlush(task);
        ProjectLock lock = new ProjectLock();
        lock.setProjectId(projectId);
        lock.setTaskId(taskId);
        lock.setAcquiredBy(task.getCreatedBy() == null ? 0L : task.getCreatedBy());
        lock.setAcquiredAt(LocalDateTime.now());
        try {
            lockRepository.saveAndFlush(lock);
        } catch (DataIntegrityViolationException e) {
            log.debug("队头提升时项目锁已被占用: project={}, task={}", projectId, taskId);
            return false;
        }
        return true;
    }

    /**
     * 线程池拒绝等同步失败时：把 PENDING 任务回退至 QUEUED 并释放其项目锁。
     *
     * @return true 表示回退成功
     */
    @Transactional
    public boolean revertQueued(Long taskId) {
        MergeTask task = taskRepository.findByIdForUpdate(taskId).orElse(null);
        if (task == null || task.getProjectId() == null
                || !TaskEnums.TaskStatus.PENDING.name().equals(task.getStatus())) {
            return false;
        }
        task.setStatus(TaskEnums.TaskStatus.QUEUED.name());
        taskRepository.saveAndFlush(task);
        lockRepository.deleteByProjectIdAndTaskId(task.getProjectId(), taskId);
        return true;
    }
}
