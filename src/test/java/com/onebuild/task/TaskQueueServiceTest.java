package com.onebuild.task;

import com.onebuild.common.ApiException;
import com.onebuild.config.AppProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.core.task.TaskRejectedException;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 队列服务单元测试：同步拒绝回退、同入口互斥、假锁兼容、上限、终态提升。 */
class TaskQueueServiceTest {

    private MergeTaskRepository taskRepository;
    private ProjectLockRepository lockRepository;
    private ProjectLockService projectLockService;
    private TaskOrchestrator orchestrator;
    private AppProperties props;
    private TaskQueueService queue;

    private static final long PROJECT_ID = 100L;

    @BeforeEach
    void setUp() {
        taskRepository = mock(MergeTaskRepository.class);
        lockRepository = mock(ProjectLockRepository.class);
        projectLockService = mock(ProjectLockService.class);
        orchestrator = mock(TaskOrchestrator.class);
        props = new AppProperties();
        queue = new TaskQueueService(taskRepository, lockRepository, projectLockService, orchestrator, props);
        when(taskRepository.saveAndFlush(any(MergeTask.class))).thenAnswer(inv -> {
            MergeTask t = inv.getArgument(0);
            if (t.getId() == null) {
                t.setId(1000L + t.getEnvironmentId());
            }
            return t;
        });
    }

    @Test
    void rejectedSubmissionFallsBackToQueuedAndReleasesLock() {
        MergeTask task = task(2001L, 10L, "PENDING");
        org.mockito.Mockito.doThrow(new TaskRejectedException("pool full"))
                .when(orchestrator).runTriggerAsync(2001L);
        when(projectLockService.revertQueued(2001L)).thenReturn(true);

        queue.tryDispatch(task);

        assertEquals("QUEUED", task.getStatus());
        verify(projectLockService).revertQueued(2001L);
        verify(orchestrator).runTriggerAsync(2001L);
    }

    @Test
    void submitSameEntranceThrowsBusyWithOccupyingTaskData() {
        MergeTask running = task(101L, 10L, "EXECUTING");
        running.setCreatedByName("worker");
        running.setStartedAt(LocalDateTime.now());
        when(lockRepository.findById(PROJECT_ID)).thenReturn(Optional.of(lockFor(running.getId())));
        when(taskRepository.findById(running.getId())).thenReturn(Optional.of(running));
        when(taskRepository.findByProjectIdAndStatusInOrderByIdAsc(eq(PROJECT_ID), anyCollection()))
                .thenReturn(List.of(running));

        MergeTask incoming = task(null, 10L, "PENDING");
        ApiException ex = assertThrows(ApiException.class, () -> queue.submit(incoming, 1L));

        assertEquals("PROJECT_BUSY", ex.getCode());
        assertEquals(4001, ex.getCodeInt());
        Map<?, ?> data = (Map<?, ?>) ex.getData();
        assertEquals(101L, ((Number) data.get("taskId")).longValue());
        assertEquals("worker", data.get("operator"));
        assertEquals(10L, ((Number) data.get("environmentId")).longValue());
        assertEquals("EXECUTING", data.get("status"));
        assertEquals(false, data.get("queued"));
        verify(taskRepository, never()).saveAndFlush(any(MergeTask.class));
    }

    @Test
    void fakeLockKeepsLegacyBusyContract() {
        ProjectLock fake = new ProjectLock();
        fake.setProjectId(PROJECT_ID);
        fake.setTaskId(888888L);
        fake.setAcquiredAt(LocalDateTime.now());
        when(lockRepository.findById(PROJECT_ID)).thenReturn(Optional.of(fake));
        when(taskRepository.findById(888888L)).thenReturn(Optional.empty());

        MergeTask incoming = task(null, 10L, "PENDING");
        ApiException ex = assertThrows(ApiException.class, () -> queue.submit(incoming, 1L));

        assertEquals("PROJECT_BUSY", ex.getCode());
        assertEquals(888888L, ((Number) ((Map<?, ?>) ex.getData()).get("taskId")).longValue());
    }

    @Test
    void differentEntranceQueuesAndTerminalEventPromotesHead() {
        MergeTask running = task(101L, 10L, "EXECUTING");
        when(lockRepository.findById(PROJECT_ID)).thenReturn(Optional.of(lockFor(running.getId())));
        when(taskRepository.findById(running.getId())).thenReturn(Optional.of(running));
        when(taskRepository.findByProjectIdAndStatusInOrderByIdAsc(eq(PROJECT_ID), anyCollection()))
                .thenReturn(List.of(running));

        MergeTask queued = task(null, 20L, "PENDING");
        MergeTask saved = queue.submit(queued, 1L);
        assertEquals("QUEUED", saved.getStatus());
        assertEquals(1020L, saved.getId());
        verify(orchestrator, never()).runTriggerAsync(anyLong());

        when(lockRepository.findById(PROJECT_ID)).thenReturn(Optional.empty());
        when(taskRepository.findByProjectIdAndStatusInOrderByIdAsc(eq(PROJECT_ID), anyCollection()))
                .thenReturn(List.of(saved));
        when(projectLockService.promoteQueued(1020L)).thenReturn(true);
        queue.onTaskTerminal(new TaskTerminalEvent(101L, PROJECT_ID));

        assertEquals("PENDING", saved.getStatus());
        verify(projectLockService).promoteQueued(1020L);
        verify(orchestrator).runTriggerAsync(1020L);
    }

    @Test
    void queueLimitRejectsWithProjectQueueFull() {
        props.getTask().setProjectQueueLimit(2);
        MergeTask q1 = task(201L, 10L, "QUEUED");
        MergeTask q2 = task(202L, 20L, "QUEUED");
        when(lockRepository.findById(PROJECT_ID)).thenReturn(Optional.empty());
        when(taskRepository.findByProjectIdAndStatusInOrderByIdAsc(eq(PROJECT_ID), anyCollection()))
                .thenReturn(List.of(q1, q2));

        ApiException ex = assertThrows(ApiException.class,
                () -> queue.submit(task(null, 30L, "PENDING"), 1L));
        assertEquals("PROJECT_QUEUE_FULL", ex.getCode());
        assertEquals(4014, ex.getCodeInt());
        Map<?, ?> data = (Map<?, ?>) ex.getData();
        assertEquals(2, ((Number) data.get("queuedCount")).intValue());
        assertEquals(2, ((Number) data.get("limit")).intValue());
    }

    @Test
    void resumeQueuedTasksDispatchesHeadOfEachProject() {
        MergeTask q1 = task(301L, 10L, "QUEUED");
        MergeTask q2 = task(302L, 20L, "QUEUED");
        when(taskRepository.findByStatusOrderByIdAsc("QUEUED")).thenReturn(List.of(q1, q2));
        when(lockRepository.findById(anyLong())).thenReturn(Optional.empty());
        when(taskRepository.findByProjectIdAndStatusInOrderByIdAsc(eq(PROJECT_ID), anyCollection()))
                .thenReturn(List.of(q1));
        when(projectLockService.promoteQueued(301L)).thenReturn(true);

        queue.resumeQueuedTasks();

        ArgumentCaptor<Long> dispatched = ArgumentCaptor.forClass(Long.class);
        verify(orchestrator).runTriggerAsync(dispatched.capture());
        assertEquals(301L, dispatched.getValue());
    }

    @Test
    void queuePositionIsOneBasedOnlyForQueued() {
        MergeTask q1 = task(401L, 10L, "QUEUED");
        MergeTask q2 = task(402L, 20L, "QUEUED");
        when(taskRepository.findByProjectIdAndStatusOrderByIdAsc(PROJECT_ID, "QUEUED"))
                .thenReturn(List.of(q1, q2));

        assertEquals(1, queue.queuePosition(q1));
        assertEquals(2, queue.queuePosition(q2));
        assertNull(queue.queuePosition(task(403L, 30L, "PENDING")));
        when(lockRepository.findById(PROJECT_ID)).thenReturn(Optional.empty());
        when(taskRepository.existsByProjectIdAndStatusIn(eq(PROJECT_ID), anyCollection())).thenReturn(true);
        assertEquals(true, queue.isProjectBusy(PROJECT_ID));
        assertEquals(false, queue.isProjectBusy(999L));
    }

    private static ProjectLock lockFor(Long taskId) {
        ProjectLock lock = new ProjectLock();
        lock.setProjectId(PROJECT_ID);
        lock.setTaskId(taskId);
        lock.setAcquiredAt(LocalDateTime.now());
        return lock;
    }

    private static MergeTask task(Long id, Long env, String status) {
        MergeTask task = new MergeTask();
        task.setId(id);
        task.setProjectId(PROJECT_ID);
        task.setEnvironmentId(env);
        task.setTaskType("TRIGGER");
        task.setStatus(status);
        task.setCreatedAt(LocalDateTime.now());
        task.setCreatedByName("admin");
        return task;
    }
}
