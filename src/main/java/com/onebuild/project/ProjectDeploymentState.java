package com.onebuild.project;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 项目当前选中的部署环境指针。
 *
 * <p>一个项目仍可对应多个环境；本表只保存“当前选中的部署环境”，所有用户共享。
 */
@Entity
@Table(name = "project_deployment_state")
@Getter
@Setter
@NoArgsConstructor
public class ProjectDeploymentState {

    @Id
    private Long projectId;
    private Long currentEnvironmentId;
    private String updatedBy;
    private LocalDateTime updatedAt;
}
