package com.onebuild.task;

public final class TaskEnums {

    private TaskEnums() {
    }

    public enum TaskType {
        MERGE, TRIGGER, REVERIFY
    }

    public enum TaskStatus {
        PENDING, INITIALIZING, MERGING, PUSHING, MERGED, PREPARING, EXECUTING, VERIFYING,
        SUCCESS, FAILED, TIMEOUT, CONFLICT, CANCELLED, INTERRUPTED
    }

    public enum TaskStage {
        INIT, MERGE, PUSH, PREPARE, EXECUTE, VERIFY
    }

    public enum StepType {
        SCRIPT, HTTP, JENKINS, AUTO
    }

    public enum StepStatus {
        PENDING, RUNNING, SUCCESS, FAILED, SKIPPED, CANCELLED, TIMEOUT
    }

    /** 统一步骤类别：1 预处理 / 2 自动处理 / 3 自定义步骤 / 4 结束前步骤。 */
    public enum StepCategory {
        PRE(1, "预处理"),
        AUTO(2, "自动处理"),
        CUSTOM(3, "自定义步骤"),
        POST(4, "结束前步骤");

        private final int code;
        private final String label;

        StepCategory(int code, String label) {
            this.code = code;
            this.label = label;
        }

        public int code() {
            return code;
        }

        public String label() {
            return label;
        }

        public static StepCategory fromCode(Integer code) {
            if (code == null) {
                return null;
            }
            for (StepCategory value : values()) {
                if (value.code == code) {
                    return value;
                }
            }
            return null;
        }

        /** 用户可创建/编辑的类别（自动处理仅系统内置）。 */
        public static boolean isUserEditable(Integer code) {
            return code != null && (code == PRE.code || code == CUSTOM.code || code == POST.code);
        }
    }
}
