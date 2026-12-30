package com.onebuild.task;

import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Entity
@Table(name = "merge_task")
@Getter
@Setter
@NoArgsConstructor
public class MergeTask {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    private String taskType;
    private Long parentTaskId;
    private Long projectId;
    private Long environmentId;
    private Integer overallTimeoutSeconds;
    private String baseBranch;
    private String sourceBranches;
    private String autoBranch;
    private String baseCommitSha;
    private String autoCommitSha;
    private String status;
    private String stage;
    private String failedStage;
    private Integer failedStepIndex;
    private Integer stepTotal;
    private Integer stepCurrent;
    private Integer callbackTotalSteps;
    private Integer callbackCurrentStep;
    private Integer verifyAttempts;
    private String lastVerifyStatus;
    private String lastVerifyMessage;
    private String detailUrl;
    private String message;
    private String callbackToken;
    private Boolean forceCancelled;
    private Long triggerRuleId;
    private String triggerRuleName;
    private String triggerSource;
    private String triggerEventType;
    private String triggerBranch;
    private String triggerTag;
    private String triggerCommitSha;
    private String triggerActor;
    private String triggerMrId;
    private String triggerDeliveryId;
    private String triggerParams;
    private Long triggerRevision;
    private String triggerChangedPaths;
    private Long baseRevision;
    private Long targetRevision;
    private String errorMsg;
    private String conflictBranch;
    private String conflictSource;
    private String conflictFiles;
    private Long createdBy;
    private String createdByName;
    private LocalDateTime createdAt;
    private LocalDateTime startedAt;
    private LocalDateTime mergeFinishedAt;
    private LocalDateTime finishedAt;

    private static final Pattern CONFLICT_BRANCH_PATTERN =
            Pattern.compile("合并冲突[:：]\\s*(?:冲突(?:分支|来源路径)\\s*)?([^\\s]+)");

    /** 冲突分支/来源路径：优先取结构化字段（SVN 用 conflictSource），兼容旧任务从 error_msg 解析。 */
    public String resolvedConflictBranch() {
        if (conflictSource != null && !conflictSource.isBlank()) {
            return conflictSource;
        }
        if (conflictBranch != null && !conflictBranch.isBlank()) {
            return conflictBranch;
        }
        if (!"CONFLICT".equals(status) || errorMsg == null || errorMsg.isBlank()) {
            return conflictBranch;
        }
        Matcher matcher = CONFLICT_BRANCH_PATTERN.matcher(errorMsg);
        return matcher.find() ? matcher.group(1) : conflictBranch;
    }
}
