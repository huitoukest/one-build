package com.onebuild.auth;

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
 * 持久化用户/管理员账号。
 *
 * <p>{@code session_version} 递增用于使旧会话失效；唯一超管账号由 application.yml 启动配置同步。</p>
 */
@Entity
@Table(name = "app_user")
@Getter
@Setter
@NoArgsConstructor
public class AppUser {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    private String username;
    @Column(name = "password_hash")
    private String passwordHash;
    private String role;
    private Boolean enabled;
    @Column(name = "session_version")
    private Integer sessionVersion;
    /** 用户归属（2.7）：0=超管/系统占位值，普通管理员 id 表示归属该管理员。 */
    @Column(name = "owner_id")
    private Long ownerId = 0L;
    @Column(name = "created_by")
    private Long createdBy;
    @Column(name = "created_at")
    private LocalDateTime createdAt;
    @Column(name = "updated_at")
    private LocalDateTime updatedAt;
}
