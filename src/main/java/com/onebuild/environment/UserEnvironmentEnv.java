package com.onebuild.environment;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 个人环境变量：每用户、每环境一套。
 */
@Entity
@Table(name = "user_environment_env", uniqueConstraints =
        @UniqueConstraint(name = "uk_user_env", columnNames = {"username", "environment_id"}))
@Getter
@Setter
@NoArgsConstructor
public class UserEnvironmentEnv {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    private String username;
    @Column(name = "environment_id")
    private Long environmentId;
    @Column(name = "env_json", columnDefinition = "CLOB")
    private String envJson;
    @Column(name = "updated_at")
    private LocalDateTime updatedAt;
}
