package com.onebuild.environment;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 环境实体。
 *
 * key 为环境唯一标识，用于注入环境变量 env={key}；引用后不可修改。
 */
@Entity
@Table(name = "environment")
@Getter
@Setter
@NoArgsConstructor
public class Environment {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    private String name;
    private String envKey;
    private String description;
    @Column(columnDefinition = "CLOB")
    private String envJson;
    private Integer sortNo;
    private Boolean enabled;
    /** 仅管理员可见/可部署（2.8；普通用户不可见/不可触发，自动化系统上下文仍可执行）。 */
    private Boolean adminOnly = false;
    private String targetHost;
    private Integer targetPort;
    private String targetUser;
    private Long targetCredentialId;
    private String knownHostsPolicy;
    /** 资源归属（2.7 启用过滤；0=超管/系统占位值）。 */
    private Long ownerId = 0L;
    /** 归属展示名（非持久化，仅响应）。 */
    @Transient
    private String ownerName;
    private LocalDateTime deletedAt;
    private Long deleteBatchId;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
