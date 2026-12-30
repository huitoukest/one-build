package com.onebuild.triggerrule;

import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Entity;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/** 统一触发规则（2.5）；主键雪花 ID，非自增。 */
@Entity
@Table(name = "trigger_rule")
@Getter
@Setter
@NoArgsConstructor
public class TriggerRule {

    @Id
    private Long id;
    private String name;
    private Long environmentId;
    private Long projectId;
    private String sourceBranches;
    private String eventType;
    private String branchFilter;
    private String tagFilter;
    private String mrSourceFilter;
    private String mrTargetFilter;
    private String pathFilter;
    private String cronExpression;
    private String conditionKey;
    private Boolean enabled;
    private Long ownerId = 0L;
    private String createdBy;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
