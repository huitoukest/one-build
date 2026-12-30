package com.onebuild.token;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/** 触发令牌（2.5）；主键使用雪花 ID，非自增。 */
@Entity
@Table(name = "trigger_token")
@Getter
@Setter
@NoArgsConstructor
public class TriggerToken {

    @Id
    private Long id;
    private String name;
    private String scopeType;
    private Long scopeId;
    /** 仅 PROJECT 作用域可选限定环境（规范化升序环境 ID，逗号分隔；空/ null = 项目全部环境可用）。 */
    @Column(name = "environment_ids")
    private String environmentIds;
    private String tokenHash;
    @Column(columnDefinition = "CLOB")
    private String tokenCipher;
    private LocalDateTime expiresAt;
    private LocalDateTime revokedAt;
    private Long ownerId = 0L;
    private String createdBy;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
