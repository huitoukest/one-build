package com.onebuild.task;

/** 任务进入终态并释放项目锁后发布，驱动按项目队列派发下一个任务。 */
public record TaskTerminalEvent(Long taskId, Long projectId) {
}
