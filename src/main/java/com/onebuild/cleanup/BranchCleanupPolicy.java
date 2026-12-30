package com.onebuild.cleanup;

import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/** 项目级清理策略覆盖（无记录时读取全局默认）。 */
@Entity
@Table(name = "branch_cleanup_policy")
@Getter
@Setter
@NoArgsConstructor
public class BranchCleanupPolicy {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    private Long projectId;
    /** 归属（2.7 启用过滤；0=超管/系统占位值）。 */
    private Long ownerId = 0L;
    private Boolean enabled;
    private Integer retentionDays;
    private String timeBasis;
    private String includeRegex;
    private String excludeRegex;
    /** 逗号分隔的 CleanupTriggerEvent 名称。 */
    private String triggerEvents;
    private Integer keepLatestCount;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
    private String updatedBy;
}
