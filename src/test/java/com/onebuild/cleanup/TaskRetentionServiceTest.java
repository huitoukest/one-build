package com.onebuild.cleanup;

import com.onebuild.config.AppProperties;
import com.onebuild.task.MergeTask;
import com.onebuild.task.MergeTaskRepository;
import com.onebuild.task.TaskLog;
import com.onebuild.task.TaskLogRepository;
import com.onebuild.task.TaskStep;
import com.onebuild.task.TaskStepRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TaskRetentionServiceTest {

    private MergeTaskRepository taskRepository;
    private TaskLogRepository logRepository;
    private TaskStepRepository stepRepository;
    private TaskRetentionService service;

    @BeforeEach
    void setUp() {
        taskRepository = mock(MergeTaskRepository.class);
        logRepository = mock(TaskLogRepository.class);
        stepRepository = mock(TaskStepRepository.class);
        service = new TaskRetentionService(taskRepository, logRepository, stepRepository, new AppProperties());
    }

    private static MergeTask task(Long id, String status, LocalDateTime finishedAt, LocalDateTime createdAt) {
        MergeTask task = new MergeTask();
        task.setId(id);
        task.setStatus(status);
        task.setFinishedAt(finishedAt);
        task.setCreatedAt(createdAt);
        return task;
    }

    @Test
    void disabledWhenDaysNotPositive() {
        assertEquals(0, service.purgeExpired(0));
        verify(taskRepository, never()).findAll();
    }

    @Test
    void purgesOnlyExpiredTerminalTasksWithCascade() {
        LocalDateTime now = LocalDateTime.now(ZoneId.of("Asia/Shanghai"));
        MergeTask oldSuccess = task(1L, "SUCCESS", now.minusDays(200), now.minusDays(201));
        MergeTask oldFailedFallback = task(2L, "FAILED", null, now.minusDays(190));
        MergeTask recentSuccess = task(3L, "SUCCESS", now.minusDays(10), now.minusDays(11));
        MergeTask oldRunning = task(4L, "EXECUTING", null, now.minusDays(300));
        when(taskRepository.findAll()).thenReturn(List.of(oldSuccess, oldFailedFallback, recentSuccess, oldRunning));
        when(stepRepository.findByTaskIdOrderByStepIndexAsc(anyLong())).thenReturn(List.of());
        TaskLog log = new TaskLog();
        log.setTaskId(1L);
        when(logRepository.findAll()).thenReturn(List.of(log));

        assertEquals(2, service.purgeExpired(180));
        verify(taskRepository).deleteById(1L);
        verify(taskRepository).deleteById(2L);
        verify(taskRepository, never()).deleteById(3L);
        verify(taskRepository, never()).deleteById(4L);
        verify(logRepository).deleteAll(List.of(log));
    }

    @Test
    void perTaskFailureDoesNotBlockRemainingTasks() {
        LocalDateTime now = LocalDateTime.now(ZoneId.of("Asia/Shanghai"));
        when(taskRepository.findAll()).thenReturn(List.of(
                task(10L, "TIMEOUT", now.minusDays(200), now.minusDays(200)),
                task(11L, "CANCELLED", now.minusDays(200), now.minusDays(200))));
        doThrow(new IllegalStateException("db error")).when(taskRepository).deleteById(10L);
        when(stepRepository.findByTaskIdOrderByStepIndexAsc(anyLong())).thenReturn(List.of());
        when(logRepository.findAll()).thenReturn(List.of());

        assertEquals(1, service.purgeExpired(180));
        verify(taskRepository, times(1)).deleteById(11L);
    }
}
