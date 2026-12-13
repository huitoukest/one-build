package com.onebuild.project;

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
 * 项目+环境联合键下的选入分支。
 *
 * <p>所有用户共享；不同项目+环境分别配置，互不影响。
 */
@Entity
@Table(name = "project_env_selection")
@Getter
@Setter
@NoArgsConstructor
public class ProjectEnvironmentSelection {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    private Long projectId;
    private Long environmentId;
    @Column(columnDefinition = "CLOB")
    private String sourceBranches;
    private String updatedBy;
    private LocalDateTime updatedAt;
}
