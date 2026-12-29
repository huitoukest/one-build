package com.onebuild.audit;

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
 * 审计日志（映射既有 audit_log 表）。
 *
 * <p>详情统一脱敏后落库，不记录口令、私钥或令牌明文。</p>
 */
@Entity
@Table(name = "audit_log")
@Getter
@Setter
@NoArgsConstructor
public class AuditLog {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    private String actor;
    private String action;
    private String targetType;
    private String targetId;
    @Column(columnDefinition = "CLOB")
    private String detail;
    private String ip;
    private LocalDateTime createdAt;
}
