package com.onebuild.trigger;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 触发步骤定义。
 *
 * delete_batch_id 为软删除批次（0 表示活跃），与唯一索引共同避免回收站占用唯一键。
 */
@Entity
@Table(name = "trigger_step")
@Getter
@Setter
@NoArgsConstructor
public class TriggerStep {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    private Long triggerConfigId;
    private Integer stepIndex;
    /** 1 预处理 / 2 自动处理 / 3 自定义步骤 / 4 结束前步骤。 */
    private Integer stepCategory;
    /** 排序值 0..1000；缺省 0。 */
    private Integer sortValue;
    /** 非空表示系统内置自动步骤。 */
    private String builtinKey;
    private String name;
    private String stepType;
    @Column(columnDefinition = "CLOB")
    private String configJson;
    private String workdir;
    @Column(columnDefinition = "CLOB")
    private String envJson;
    private Integer timeoutSeconds;
    private Integer pollIntervalSeconds;
    private Boolean enabled;
    /** 资源归属（2.7 启用过滤；0=超管/系统占位值）。 */
    private Long ownerId = 0L;
    private Long deleteBatchId;
    private LocalDateTime deletedAt;
    private String createdBy;
    private String updatedBy;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
