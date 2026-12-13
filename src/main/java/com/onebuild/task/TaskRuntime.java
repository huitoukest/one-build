package com.onebuild.task;

import com.onebuild.exec.ProcessTreeKiller;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class TaskRuntime {

    private final Map<Long, Boolean> cancelled = new ConcurrentHashMap<>();
    private final Map<Long, Long> cancelTimes = new ConcurrentHashMap<>();
    private final Map<Long, Process> processes = new ConcurrentHashMap<>();

    public void markCancel(Long taskId) {
        cancelTimes.putIfAbsent(taskId, System.currentTimeMillis());
        cancelled.put(taskId, Boolean.TRUE);
    }

    public boolean isCancelled(Long taskId) {
        return Boolean.TRUE.equals(cancelled.get(taskId));
    }

    /**
     * 判断取消是否早于给定截止时间（先到先判；相等视为超时优先）。
     *
     * @param taskId 任务ID
     * @param deadlineMillis 截止时间（Epoch 毫秒）
     * @return 取消早于截止时间返回 true
     */
    public boolean isCancelledBefore(Long taskId, long deadlineMillis) {
        Long at = cancelTimes.get(taskId);
        return at != null && at < deadlineMillis;
    }

    public void register(Long taskId, Process process) {
        processes.put(taskId, process);
    }

    public void unregister(Long taskId, Process process) {
        if (process != null) {
            processes.remove(taskId, process);
        }
    }

    public void kill(Long taskId) {
        Process process = processes.get(taskId);
        if (process != null) {
            ProcessTreeKiller.kill(process);
        }
    }

    public void clear(Long taskId) {
        cancelled.remove(taskId);
        cancelTimes.remove(taskId);
        processes.remove(taskId);
    }
}
