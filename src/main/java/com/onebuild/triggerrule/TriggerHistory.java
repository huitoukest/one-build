package com.onebuild.triggerrule;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/** 触发历史（2.5）；主键雪花 ID，非自增。 */
@Entity
@Table(name = "trigger_history")
@Getter
@Setter
@NoArgsConstructor
public class TriggerHistory {

    @Id
    private Long id;
    private Long ruleId;
    private String ruleName;
    private Long projectId;
    private Long environmentId;
    private String source;
    private String eventType;
    private String eventSummary;
    private String deliveryId;
    private String result;
    private String errorMsg;
    private Long taskId;
    private String actor;
    @Column(name = "created_at")
    private LocalDateTime createdAt;
}
