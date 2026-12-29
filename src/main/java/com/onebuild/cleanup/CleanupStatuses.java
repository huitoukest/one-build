package com.onebuild.cleanup;

import com.onebuild.task.TaskEnums;

import java.util.Arrays;
import java.util.List;

/** 终态/非终态任务状态分组，供清理保护与保留清理共用。 */
public final class CleanupStatuses {

    public static final List<String> TERMINAL = List.of(
            "MERGED", "SUCCESS", "FAILED", "TIMEOUT", "CONFLICT", "CANCELLED", "INTERRUPTED");

    public static final List<String> NON_TERMINAL = Arrays.stream(TaskEnums.TaskStatus.values())
            .map(Enum::name)
            .filter(name -> !TERMINAL.contains(name))
            .toList();

    private CleanupStatuses() {
    }
}
